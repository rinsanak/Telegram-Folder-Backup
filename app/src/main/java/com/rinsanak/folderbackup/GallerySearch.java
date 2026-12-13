package com.rinsanak.folderbackup;

import android.app.DatePickerDialog;
import android.content.Context;
import android.graphics.Color;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.format.DateFormat;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.TextView;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Future;
import java.util.function.Consumer;
import org.drinkless.tdlib.TdApi;

final class GallerySearch {
    private static final BigDecimal MEBIBYTE = BigDecimal.valueOf(1024L * 1024);
    private static final int PAGE_SIZE = 25;

    private record DateRange(LocalDate from, LocalDate through, ZoneId zone) {
        boolean includes(long millis) {
            if (from == null && through == null) return true;
            if (millis <= 0) return false;
            LocalDate date = new Date(millis).toInstant().atZone(zone).toLocalDate();
            return (from == null || !date.isBefore(from)) && (through == null || !date.isAfter(through));
        }
    }

    private record Filters(String query, String type, Long album, DateRange uploaded, DateRange captured,
                           BigDecimal minimumBytes, BigDecimal maximumBytes) {
        boolean matches(Result entry) {
            if (type != null && !type.equals(entry.media().type())) return false;
            if (!uploaded.includes(entry.uploaded()) || !captured.includes(entry.captured())) return false;
            if (minimumBytes != null || maximumBytes != null) {
                if (entry.media().size() <= 0) return false;
                BigDecimal bytes = BigDecimal.valueOf(entry.media().size());
                if (minimumBytes != null && bytes.compareTo(minimumBytes) < 0
                        || maximumBytes != null && bytes.compareTo(maximumBytes) > 0) return false;
            }
            return query.isEmpty() || contains(entry.media().document().fileName, query)
                || contains(entry.path(), query) || contains(entry.media().album(), query);
        }

        private static boolean contains(String value, String query) {
            return value != null && value.toLowerCase(Locale.ROOT).contains(query);
        }
    }

    private record Result(AlbumFiles.Media media, String path, long uploaded, long captured) {}

    static void show(MainActivity activity, LinearLayout body, int token, long owner,
                     Map<Long, String> albums, AlbumFiles files, Consumer<TdApi.Document> open) {
        new GallerySearch(activity, body, token, owner, albums, files, open);
    }

    private final MainActivity activity;
    private final int token;
    private final long owner;
    private final Map<Long, String> albums;
    private final AlbumFiles files;
    private final Consumer<TdApi.Document> open;
    private final LinearLayout results;
    private final TextView status;
    private final EditText query;
    private final Spinner type;
    private final Spinner album;
    private final List<Long> albumIds;
    private final EditText minimum;
    private final EditText maximum;
    private final DateFields uploaded;
    private final DateFields captured;
    private Future<?> search;
    private int request;

    private GallerySearch(MainActivity activity, LinearLayout body, int token, long owner,
                          Map<Long, String> albums, AlbumFiles files, Consumer<TdApi.Document> open) {
        this.activity = activity;
        this.token = token;
        this.owner = owner;
        this.albums = new LinkedHashMap<>(albums);
        this.files = files;
        this.open = open;

        LinearLayout controls = activity.card();
        body.addView(controls);
        controls.addView(activity.text("Search gallery", 23, MainActivity.INK, true));
        query = field("Filename, source path or album", InputType.TYPE_CLASS_TEXT);
        query.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        query.setOnEditorActionListener((view, action, event) -> {
            if (action != EditorInfo.IME_ACTION_SEARCH) return false;
            start();
            return true;
        });
        controls.addView(query);
        controls.addView(activity.button("Search", MainActivity.BLUE, Color.WHITE, this::start));
        LinearLayout filters = activity.column();
        filters.setVisibility(View.GONE);
        Button toggle = activity.button("Show filters", MainActivity.TINT, MainActivity.BLUE, () -> {});
        toggle.setOnClickListener(view -> {
            boolean visible = filters.getVisibility() == View.VISIBLE;
            filters.setVisibility(visible ? View.GONE : View.VISIBLE);
            toggle.setText(visible ? "Show filters" : "Hide filters");
        });
        controls.addView(toggle);
        controls.addView(filters);
        type = selector(filters, "Media type", Arrays.asList("Photos and videos", "Photos", "Videos"));
        albumIds = new ArrayList<>(this.albums.keySet());
        List<String> albumNames = new ArrayList<>();
        albumNames.add("All albums");
        albumNames.addAll(this.albums.values());
        album = selector(filters, "Album", albumNames);
        uploaded = new DateFields(filters, "Upload date");
        captured = new DateFields(filters, "Capture date");
        int decimal = InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL;
        minimum = field("Minimum file size (MiB)", decimal);
        maximum = field("Maximum file size (MiB)", decimal);
        filters.addView(minimum);
        filters.addView(maximum);
        filters.addView(activity.button("Clear filters", MainActivity.TINT, MainActivity.BLUE, () -> {
            type.setSelection(0);
            album.setSelection(0);
            uploaded.clear();
            captured.clear();
            minimum.setText("");
            maximum.setText("");
        }));
        status = activity.text("", 14, MainActivity.MUTED, false);
        body.addView(status);
        results = activity.column();
        body.addView(results);
    }

    private EditText field(String hint, int inputType) {
        EditText field = new EditText(activity);
        field.setHint(hint);
        field.setSingleLine(true);
        field.setInputType(inputType);
        return field;
    }

    private Spinner selector(LinearLayout parent, String label, List<String> values) {
        TextView heading = activity.text(label, 14, MainActivity.INK, true);
        Spinner spinner = new Spinner(activity);
        spinner.setId(View.generateViewId());
        spinner.setMinimumHeight(activity.dp(48));
        heading.setLabelFor(spinner.getId());
        ArrayAdapter<String> options = new ArrayAdapter<>(activity, android.R.layout.simple_spinner_item, values);
        options.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinner.setAdapter(options);
        parent.addView(heading);
        parent.addView(spinner);
        return spinner;
    }

    private final class DateFields {
        private final String label;
        private final Button start;
        private final Button end;
        private LocalDate from;
        private LocalDate through;

        DateFields(LinearLayout target, String label) {
            this.label = label;
            target.addView(activity.text(label, 14, MainActivity.INK, true));
            start = activity.button("", MainActivity.TINT, MainActivity.BLUE, () -> pick(true));
            end = activity.button("", MainActivity.TINT, MainActivity.BLUE, () -> pick(false));
            target.addView(start);
            target.addView(end);
            update();
        }

        void clear() {
            from = null;
            through = null;
            update();
        }

        DateRange range() {
            if (from != null && through != null && from.isAfter(through)) {
                throw new IllegalArgumentException(label + " end must be on or after the start.");
            }
            return new DateRange(from, through, ZoneId.systemDefault());
        }

        private void pick(boolean first) {
            LocalDate current = first ? from : through;
            if (current == null) current = LocalDate.now();
            DatePickerDialog dialog = new DatePickerDialog(activity, (view, year, month, day) -> {
                LocalDate date = LocalDate.of(year, month + 1, day);
                if (first) from = date;
                else through = date;
                update();
            }, current.getYear(), current.getMonthValue() - 1, current.getDayOfMonth());
            dialog.setButton(DatePickerDialog.BUTTON_NEUTRAL, "Clear", (view, which) -> {
                if (first) from = null;
                else through = null;
                update();
            });
            dialog.show();
        }

        private void update() {
            start.setText(from == null ? "From any date" : "From " + format(activity, from));
            end.setText(through == null ? "Through any date" : "Through " + format(activity, through));
            start.setContentDescription(label + " · " + start.getText());
            end.setContentDescription(label + " · " + end.getText());
        }
    }

    private static BigDecimal fileSize(EditText field) {
        String text = field.getText().toString().trim();
        if (text.isEmpty()) return null;
        try {
            BigDecimal size = new BigDecimal(text.replace(',', '.'));
            if (size.signum() < 0) throw new NumberFormatException();
            return size.multiply(MEBIBYTE);
        } catch (NumberFormatException e) {
            field.setError("Enter a nonnegative size in MiB.");
            throw new IllegalArgumentException("Check the file size filters.");
        }
    }

    private void start() {
        Filters active;
        try {
            BigDecimal min = fileSize(minimum);
            BigDecimal max = fileSize(maximum);
            if (min != null && max != null && min.compareTo(max) > 0) {
                throw new IllegalArgumentException("Maximum file size must be at least the minimum.");
            }
            String mediaType = switch (type.getSelectedItemPosition()) {
                case 1 -> "Photo";
                case 2 -> "Video";
                default -> null;
            };
            int position = album.getSelectedItemPosition();
            active = new Filters(query.getText().toString().trim().toLowerCase(Locale.ROOT), mediaType,
                position <= 0 ? null : albumIds.get(position - 1), uploaded.range(), captured.range(), min, max);
        } catch (IllegalArgumentException e) {
            activity.toast(e.getMessage());
            return;
        }
        var keyboard = activity.getSystemService(android.view.inputmethod.InputMethodManager.class);
        if (keyboard != null) keyboard.hideSoftInputFromWindow(query.getWindowToken(), 0);
        results.removeAllViews();
        if (search != null) search.cancel(true);
        int id = ++request;
        if (albums.isEmpty()) {
            status.setText("There are no albums to search.");
            return;
        }
        status.setText("Searching Telegram albums…");
        search = activity.io.submit(() -> scan(active, id));
        watchScreen(id, search);
    }

    private void watchScreen(int id, Future<?> task) {
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            if (task.isDone() || request != id) return;
            if (!activity.visible(token)) task.cancel(true);
            else watchScreen(id, task);
        }, 500);
    }

    private void scan(Filters active, int id) {
        List<Result> matches = new ArrayList<>();
        List<String> issues = new ArrayList<>();
        for (var entry : albums.entrySet()) {
            if (active.album() != null && !active.album().equals(entry.getKey())) continue;
            if (Thread.currentThread().isInterrupted()) return;
            try {
                scanAlbum(entry.getKey(), entry.getValue(), active, matches);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                issues.add(entry.getValue() + " · " + MainActivity.error(e));
            }
        }
        matches.sort(Comparator.comparingLong(Result::uploaded).reversed()
            .thenComparing(result -> result.media().document().fileName, String.CASE_INSENSITIVE_ORDER));
        activity.runOnUiThread(() -> {
            if (!activity.visible(token) || id != request) return;
            status.setText(matches.isEmpty() ? (issues.isEmpty() ? "No matching media" : "No matches in the albums searched")
                : matches.size() + (matches.size() == 1 ? " match" : " matches"));
            if (!issues.isEmpty()) {
                results.addView(activity.text("Search incomplete\n" + String.join("\n", issues),
                    14, MainActivity.MUTED, false));
            }
            display(matches, 0);
        });
    }

    private void scanAlbum(long chat, String name, Filters active, List<Result> matches) throws Exception {
        HashSet<Long> cursors = new HashSet<>();
        HashSet<Long> matched = new HashSet<>();
        long from = 0;
        while (cursors.add(from)) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            TdApi.FoundChatMessages page = files.page(chat, owner, from);
            for (TdApi.Message message : page.messages) {
                AlbumFiles.Media item = AlbumFiles.media(message, name);
                if (item == null || (!"Photo".equals(item.type()) && !"Video".equals(item.type()))) continue;
                TdApi.MessageDocument document = (TdApi.MessageDocument) message.content;
                String caption = document.caption.text;
                Result entry = new Result(item, MediaCaption.path(caption), message.date * 1000L,
                    MediaCaption.capturedAt(caption));
                if (active.matches(entry) && matched.add(item.id())) matches.add(entry);
            }
            from = page.nextFromMessageId;
            if (from == 0) return;
        }
        throw new IllegalStateException("Telegram repeated a search page.");
    }

    private void display(List<Result> matches, int start) {
        int end = Math.min(start + PAGE_SIZE, matches.size());
        for (int index = start; index < end; index++) {
            Result result = matches.get(index);
            AlbumFiles.Media media = result.media();
            LinearLayout card = activity.card();
            card.addView(activity.text(media.document().fileName, 17, MainActivity.INK, true));
            card.addView(activity.text(media.album() + " · " + media.label(activity), 14, MainActivity.MUTED, false));
            if (result.path() != null && !result.path().trim().isEmpty()) {
                card.addView(activity.text(result.path(), 14, MainActivity.MUTED, false));
            }
            if (result.uploaded() > 0) card.addView(activity.text("Uploaded " + format(activity, result.uploaded()),
                14, MainActivity.MUTED, false));
            if (result.captured() > 0) card.addView(activity.text("Captured " + format(activity, result.captured()),
                14, MainActivity.MUTED, false));
            card.setOnClickListener(view -> open.accept(media.document()));
            results.addView(card);
        }
        if (end < matches.size()) {
            Button more = activity.button("Show more results", MainActivity.TINT, MainActivity.BLUE, () -> {});
            more.setOnClickListener(view -> {
                results.removeView(more);
                display(matches, end);
            });
            results.addView(more);
        }
    }

    private static String format(Context context, LocalDate date) {
        return format(context, date.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli());
    }

    private static String format(Context context, long millis) {
        return DateFormat.getMediumDateFormat(context).format(new Date(millis));
    }
}
