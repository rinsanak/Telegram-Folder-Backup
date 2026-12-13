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
    private final Object pacingLock = new Object();
    private long nextSend;
    private static final String WAIT_UNTIL = "upload_wait_until";
    private volatile Client client;
    private android.net.Network boundNetwork;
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
        NetworkPolicy.observe(context, () -> {
            if (applyNetwork(false)) stateListener.run();
        });
    }

    synchronized void restart() {
        loggingOut = false;
        client = Client.create(this::onUpdate, null, null);
        applyNetwork(true);
    }

    void networkPreferenceChanged() { applyNetwork(true); }

    private synchronized boolean applyNetwork(boolean resend) {
        var selected = NetworkPolicy.select(context);
        if (selected != null) {
            var manager = context.getSystemService(android.net.ConnectivityManager.class);
            if (manager == null || !manager.bindProcessToNetwork(selected)) selected = null;
        }
        if (!resend && java.util.Objects.equals(selected, boundNetwork)) return false;
        boundNetwork = selected;
        // A lost Wi-Fi binding stays in place. TDLib also closes its connections when offline.
        client.send(new TdApi.SetNetworkType(selected == null ? new TdApi.NetworkTypeNone()
            : new TdApi.NetworkTypeOther()), ignored -> {});
        return true;
    }

    static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences("telegram", Context.MODE_PRIVATE);
    }

    SharedPreferences settings() {
        return preferences(context);
    }

    boolean ready() { return state instanceof TdApi.AuthorizationStateReady; }

    static long waitSeconds(Context context) {
        long until = preferences(context).getLong(WAIT_UNTIL, 0);
        return Math.max(0, (until - System.currentTimeMillis() + 999) / 1000);
    }

    private void rememberRateLimit(TdApi.Error error) {
        long delay = TransferLimits.delaySeconds(error.code, error.message);
        if (delay <= 0) return;
        long until = System.currentTimeMillis() + delay * 1000;
        synchronized (pacingLock) {
            if (until > settings().getLong(WAIT_UNTIL, 0)) {
                settings().edit().putLong(WAIT_UNTIL, until).apply();
            }
        }
        DebugLog.event(context, DebugLog.Event.TELEGRAM_RATE_LIMIT, delay);
    }

    private void waitForSendSlot() throws Exception {
        for (;;) {
            long delay;
            synchronized (pacingLock) {
                long blocked = waitSeconds(context);
                if (blocked > 0) throw new RateWaitException(blocked);
                long now = android.os.SystemClock.elapsedRealtime();
                delay = nextSend - now;
                if (delay <= 0) {
                    nextSend = now + 1200;
                    return;
                }
            }
            Thread.sleep(delay);
        }
    }

    static final class RateWaitException extends Exception {
        RateWaitException(long seconds) {
            super("Telegram paused uploads. Retry after at least " + Math.max(1, (seconds + 59) / 60) + " min.");
        }
    }

    void authorize(TdApi.Function<?> function) {
        error = "";
        if (!(function instanceof TdApi.SetTdlibParameters) && NetworkPolicy.select(context) == null) {
            if (function instanceof TdApi.LogOut) loggingOut = false;
            error = NetworkPolicy.waitingMessage(context);
            stateListener.run();
            return;
        }
        DebugLog.telegram(context, DebugLog.Event.TELEGRAM_AUTH_REQUEST, function.getClass(), null);
        client.send(function, result -> {
            if (result instanceof TdApi.Error e) {
                error = e.message;
                DebugLog.telegram(context, DebugLog.Event.TELEGRAM_AUTH_FAILED, function.getClass(), new ApiException(e));
            }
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
            DebugLog.telegram(context, DebugLog.Event.TELEGRAM_AUTH_STATE, state.getClass(), null);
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
            DebugLog.event(context, DebugLog.Event.TELEGRAM_UPLOAD_SENT);
            complete(success.message, null);
        } else if (update instanceof TdApi.UpdateMessageSendFailed failure) {
            rememberRateLimit(failure.error);
            var rejected = new ApiException(failure.error);
            DebugLog.failure(context, DebugLog.Event.TELEGRAM_UPLOAD_FAILED, rejected);
            complete(failure.message, rejected);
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
        boolean local = operation instanceof TdApi.GetMe || operation instanceof TdApi.GetFile
            || operation instanceof TdApi.CancelDownloadFile || operation instanceof TdApi.DeleteFile;
        if (!local) requireNetwork();
        CompletableFuture<T> future = new CompletableFuture<>();
        if (operation instanceof TdApi.SendMessage || operation instanceof TdApi.ResendMessages) {
            waitForSendSlot();
            requireNetwork();
        }
        var operationType = operation.getClass();
        long started = android.os.SystemClock.elapsedRealtime();
        boolean download = operation instanceof TdApi.DownloadFile;
        if (!download) DebugLog.telegram(context, DebugLog.Event.TELEGRAM_REQUEST_STARTED, operationType, null);
        client.send(operation, result -> {
            if (result instanceof TdApi.Error e) {
                rememberRateLimit(e);
                future.completeExceptionally(new ApiException(e));
            } else {
                @SuppressWarnings("unchecked") T value = (T) result;
                future.complete(value);
            }
        });
        try {
            T value = future.get(timeoutSeconds, TimeUnit.SECONDS);
            long elapsed = android.os.SystemClock.elapsedRealtime() - started;
            if (!download || elapsed >= 1000) {
                DebugLog.telegram(context, DebugLog.Event.TELEGRAM_REQUEST_FINISHED, operationType, null, elapsed);
            }
            return value;
        } catch (Exception e) {
            DebugLog.telegram(context, DebugLog.Event.TELEGRAM_REQUEST_FAILED, operationType, e,
                android.os.SystemClock.elapsedRealtime() - started);
            throw e;
        }
    }

    private synchronized void requireNetwork() throws java.io.IOException {
        applyNetwork(false);
        if (boundNetwork == null) throw new java.io.IOException(NetworkPolicy.waitingMessage(context));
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
                    if (failed.retryAfter > 0) {
                        long until = System.currentTimeMillis() + (long) Math.ceil(failed.retryAfter * 1000);
                        synchronized (pacingLock) {
                            if (until > settings().getLong(WAIT_UNTIL, 0)) settings().edit().putLong(WAIT_UNTIL, until).apply();
                        }
                    }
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
                        MediaCaption.forTelegram(caption))), 45);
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
