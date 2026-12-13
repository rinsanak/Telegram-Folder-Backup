package com.rinsanak.folderbackup;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import java.io.File;
import java.nio.file.Files;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.drinkless.tdlib.Client;
import org.drinkless.tdlib.TdApi;

final class Telegram {
    private static Telegram instance;
    static synchronized Telegram get(Context context) {
        if (instance == null) instance = new Telegram(context.getApplicationContext());
        return instance;
    }

    private final Context context;
    private volatile Client client;
    private final ConcurrentHashMap<String, CompletableFuture<TdApi.Message>> uploads =
        new ConcurrentHashMap<>();
    volatile TdApi.AuthorizationState state;
    volatile String error = "";
    volatile Runnable stateListener = () -> {};

    private Telegram(Context context) {
        this.context = context;
        try {
            Client.execute(new TdApi.SetLogVerbosityLevel(0));
        } catch (Client.ExecutionException ignored) {
            // TDLib can still open the session with the default log settings.
        }
        restart();
    }

    synchronized void restart() {
        loggingOut = false;
        client = Client.create(this::onUpdate, null, null);
    }

    static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences("telegram", Context.MODE_PRIVATE);
    }

    SharedPreferences settings() {
        return preferences(context);
    }

    boolean ready() { return state instanceof TdApi.AuthorizationStateReady; }

    void authorize(TdApi.Function<?> function) {
        error = "";
        client.send(function, result -> {
            if (result instanceof TdApi.Error e) error = e.message;
            stateListener.run();
        });
    }

    void setCredentials(int id, String hash) {
        settings().edit().putInt("id", id).putString("hash", hash).commit();
        submitParameters();
    }

    private synchronized void submitParameters() {
        int id = settings().getInt("id", 0);
        if (id == 0) return;
        try {
            File secret = new File(context.getNoBackupFilesDir(), "tdlib-key");
            if (!secret.exists()) {
                byte[] key = new byte[32];
                new SecureRandom().nextBytes(key);
                Files.write(secret.toPath(), key);
            }
            authorize(new TdApi.SetTdlibParameters(false,
                new File(context.getFilesDir(), "telegram-db").getPath(),
                new File(context.getFilesDir(), "telegram-files").getPath(),
                Files.readAllBytes(secret.toPath()), true, true, true, false,
                id, settings().getString("hash", ""),
                Locale.getDefault().getLanguage(), Build.MODEL, Build.VERSION.RELEASE,
                BuildConfig.VERSION_NAME));
        } catch (Exception e) {
            error = "Unable to open the Telegram session.";
            stateListener.run();
        }
    }

    private void onUpdate(TdApi.Object update) {
        if (update instanceof TdApi.UpdateAuthorizationState auth) {
            state = auth.authorizationState;
            error = "";
            if (state instanceof TdApi.AuthorizationStateWaitTdlibParameters) submitParameters();
            if (state instanceof TdApi.AuthorizationStateClosed && !loggingOut) {
                state = null;
                error = "Telegram session closed. Reopen the app.";
            }
            stateListener.run();
        } else if (update instanceof TdApi.UpdateFile fileUpdate) {
            UploadProgress active = progress.get(fileUpdate.file.id);
            long now = android.os.SystemClock.elapsedRealtime();
            if (active != null && now - active.last >= 750) {
                active.last = now;
                try { active.consumer.accept(fileUpdate.file.remote.uploadedSize); }
                catch (RuntimeException ignored) { /* Progress is advisory. */ }
            }
        } else if (update instanceof TdApi.UpdateMessageSendSucceeded success) {
            complete(success.message, null);
        } else if (update instanceof TdApi.UpdateMessageSendFailed failure) {
            complete(failure.message, new ApiException(failure.error));
        }
    }

    private static final class UploadProgress {
        final java.util.function.LongConsumer consumer;
        volatile long last;
        UploadProgress(java.util.function.LongConsumer consumer) { this.consumer = consumer; }
    }

    private final java.util.concurrent.ConcurrentHashMap<Integer, UploadProgress> progress =
        new java.util.concurrent.ConcurrentHashMap<>();

    private volatile boolean loggingOut;

    void logOut() {
        loggingOut = true;
        authorize(new TdApi.LogOut());
    }

    private void complete(TdApi.Message message, Exception error) {
        String marker = BackupStore.markerOf(message);
        if (marker == null) return;
        CompletableFuture<TdApi.Message> result = uploads.get(message.chatId + "/" + marker);
        if (result == null) return;
        if (error == null) result.complete(message);
        else result.completeExceptionally(error);
    }

    <T extends TdApi.Object> T request(TdApi.Function<T> operation, int timeoutSeconds) throws Exception {
        CompletableFuture<T> future = new CompletableFuture<>();
        client.send(operation, result -> {
            if (result instanceof TdApi.Error e) future.completeExceptionally(new ApiException(e));
            else {
                @SuppressWarnings("unchecked") T value = (T) result;
                future.complete(value);
            }
        });
        return future.get(timeoutSeconds, TimeUnit.SECONDS);
    }

    TdApi.Message sendDocument(long chat, String marker, String caption, TdApi.InputFile source,
                               TdApi.InputThumbnail thumbnail, long previous,
                               java.util.function.LongConsumer recordPending) throws Exception {
        return sendDocument(chat, marker, caption, source, thumbnail, previous, recordPending, null);
    }

    TdApi.Message sendDocument(long chat, String marker, String caption, TdApi.InputFile source,
                               TdApi.InputThumbnail thumbnail, long previous,
                               java.util.function.LongConsumer recordPending,
                               java.util.function.LongConsumer onProgress) throws Exception {
        CompletableFuture<TdApi.Message> future = new CompletableFuture<>();
        String key = chat + "/" + marker;
        if (uploads.putIfAbsent(key, future) != null) throw new IllegalStateException("Already uploading");
        int observedFile = 0;
        UploadProgress observation = onProgress == null ? null : new UploadProgress(onProgress);
        try {
            TdApi.Message pending = null;
            if (previous != 0) {
                try {
                    pending = request(new TdApi.GetMessage(chat, previous), 30);
                } catch (java.util.concurrent.ExecutionException e) {
                    if (!(e.getCause() instanceof ApiException api) || api.code != 404) throw e;
                }
            }
            if (pending != null && pending.sendingState == null) return pending;
            if (pending != null && pending.sendingState instanceof TdApi.MessageSendingStateFailed failed) {
                if (!failed.canRetry || failed.retryAfter > 0 || failed.requiredPaidMessageStarCount > 0) {
                    throw new ApiException(failed.error);
                }
                TdApi.Messages resent = request(new TdApi.ResendMessages(chat,
                    new long[]{previous}, null, 0), 45);
                if (resent.messages.length == 0 || resent.messages[0] == null) {
                    throw new IllegalStateException("Telegram could not retry this file.");
                }
                pending = resent.messages[0];
            }
            if (pending == null) {
                TdApi.MessageSendOptions options = new TdApi.MessageSendOptions();
                options.disableNotification = true;
                options.fromBackground = true;
                pending = request(new TdApi.SendMessage(chat, null, null, options, null,
                    new TdApi.InputMessageDocument(new TdApi.InputDocument(
                        source, thumbnail, true),
                        new TdApi.FormattedText(caption, new TdApi.TextEntity[0]))), 45);
            }
            recordPending.accept(pending.id);
            if (pending.sendingState == null) return pending;
            if (observation != null && pending.content instanceof TdApi.MessageDocument data) {
                observedFile = data.document.document.id;
                progress.put(observedFile, observation);
            }
            return future.get(40, TimeUnit.MINUTES);
        } finally {
            if (observedFile != 0) progress.remove(observedFile, observation);
            uploads.remove(key, future);
        }
    }

    static final class ApiException extends Exception {
        final int code;
        ApiException(TdApi.Error error) {
            super(error.message);
            code = error.code;
        }
    }
}
