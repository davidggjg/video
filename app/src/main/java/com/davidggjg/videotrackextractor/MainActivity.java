package com.davidggjg.videotrackextractor;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.UriPermission;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.arthenica.ffmpegkit.FFmpegKit;
import com.arthenica.ffmpegkit.FFmpegKitConfig;
import com.arthenica.ffmpegkit.FFmpegSession;
import com.arthenica.ffmpegkit.FFprobeKit;
import com.arthenica.ffmpegkit.FFprobeSession;
import com.arthenica.ffmpegkit.ReturnCode;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * מחלץ רצועות וידאו — Video Track Extractor
 *
 * Pick any video file (MKV, MP4, TS, AVI, MOV, WebM, ...), see every track
 * inside it, choose subtitle and/or audio tracks, and extract them to a
 * folder you pick — either as separate files or packed into one ZIP.
 * Audio tracks can be converted to MP3.
 *
 * The input file is read in place through the Storage Access Framework
 * (FFmpegKit SAF protocol), so multi-gigabyte files are never copied.
 */
public class MainActivity extends Activity {

    private static final int REQ_PICK_FILE = 1001;
    private static final int REQ_PICK_FOLDER = 1002;

    private static final int COLOR_BG = 0xFF101418;
    private static final int COLOR_CARD = 0xFF1B222B;
    private static final int COLOR_TEXT = 0xFFF3F6F8;
    private static final int COLOR_MUTED = 0xFF9FB0BE;
    private static final int COLOR_ACCENT = 0xFF2DD4BF;
    private static final int COLOR_ACCENT_DARK = 0xFF0F766E;
    private static final int COLOR_BUTTON = 0xFF27313D;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final List<Track> tracks = new ArrayList<>();

    private Uri inputUri;
    private String inputName = "";
    private String inputPath;
    private ParcelFileDescriptor inputPfd;
    private Uri outputTreeUri;
    private boolean pendingExtractAfterFolder;
    private volatile boolean working;

    private TextView fileInfoText;
    private TextView folderInfoText;
    private TextView statusText;
    private LinearLayout tracksLayout;
    private Button pickFileButton;
    private Button pickFolderButton;
    private Button extractButton;
    private Button cancelButton;
    private Button openFolderButton;
    private ProgressBar progressBar;

    private RadioGroup modeGroup;
    private RadioGroup subtitleFormatGroup;
    private RadioGroup audioFormatGroup;
    private int modeSeparateId;
    private int modeZipId;
    private int subOriginalId;
    private int subSrtId;
    private int audioSpeechId;
    private int audioMp3_128Id;
    private int audioMp3_192Id;
    private int audioMp3_320Id;
    private int audioOriginalId;

    private static class Track {
        int index;
        String type = "";      // video / audio / subtitle / other
        String codec = "";
        String language = "";
        String title = "";
        String details = "";
        CheckBox checkBox;     // null for video/other tracks
    }

    // ------------------------------------------------------------------ UI

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        installCrashRecorder();
        buildUi();
        restoreOutputFolder();
        showPreviousCrashIfAny();
        checkFfmpegEngine();
        handleIncomingIntent(getIntent());
    }

    /** Saves any crash so it can be shown (and screenshotted) next launch. */
    private void installCrashRecorder() {
        final Thread.UncaughtExceptionHandler previous =
                Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            try {
                getSharedPreferences("settings", MODE_PRIVATE).edit()
                        .putString("lastCrash", stackTrace(error)).commit();
            } catch (Throwable ignored) {
            }
            if (previous != null) {
                previous.uncaughtException(thread, error);
            }
        });
    }

    private void showPreviousCrashIfAny() {
        SharedPreferences prefs = getSharedPreferences("settings", MODE_PRIVATE);
        String crash = prefs.getString("lastCrash", null);
        if (crash != null && !crash.isEmpty()) {
            prefs.edit().remove("lastCrash").apply();
            setStatus("האפליקציה קרסה בהפעלה הקודמת. זה הפירוט — צלם מסך ושלח לי:\n\n" + crash);
        }
    }

    /** Loads the native FFmpeg libraries early, reporting instead of crashing. */
    private void checkFfmpegEngine() {
        executor.execute(() -> {
            try {
                String version = FFmpegKitConfig.getFFmpegVersion();
                runOnUiThread(() -> {
                    if (statusText.getText().length() == 0) {
                        setStatus("מנוע FFmpeg מוכן (גרסה " + version + "). בחר קובץ וידאו כדי להתחיל.");
                    }
                });
            } catch (Throwable error) {
                setStatus("שגיאה בטעינת מנוע FFmpeg — צלם מסך ושלח לי:\n\n" + stackTrace(error));
            }
        });
    }

    private String stackTrace(Throwable error) {
        java.io.StringWriter writer = new java.io.StringWriter();
        error.printStackTrace(new java.io.PrintWriter(writer));
        return tail(writer.toString(), 2500);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIncomingIntent(intent);
    }

    @Override
    protected void onDestroy() {
        if (working) {
            try {
                FFmpegKit.cancel();
            } catch (Throwable ignored) {
            }
        }
        if (inputPfd != null) {
            try {
                inputPfd.close();
            } catch (Exception ignored) {
            }
        }
        executor.shutdownNow();
        super.onDestroy();
    }

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(COLOR_BG);
        scroll.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(18), dp(22), dp(18), dp(28));
        scroll.addView(root, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView title = text("מחלץ רצועות וידאו", 28, COLOR_TEXT, true);
        root.addView(title);
        TextView subtitle = text(
                "בחר קובץ וידאו מכל סוג (MKV, MP4, TS, AVI, MOV, WebM ועוד), "
                        + "סמן את רצועות הכתוביות ו/או האודיו, וחלץ אותן לתיקייה שתבחר — "
                        + "כקבצים נפרדים או כקובץ ZIP אחד. אודיו אפשר להמיר ל־MP3.",
                15, COLOR_MUTED, false);
        subtitle.setPadding(0, dp(6), 0, dp(16));
        root.addView(subtitle);

        // Step 1: file
        LinearLayout card1 = card(root);
        card1.addView(text("1. בחירת קובץ וידאו", 18, COLOR_TEXT, true));
        pickFileButton = button("בחר קובץ וידאו", true);
        pickFileButton.setOnClickListener(v -> pickFile());
        card1.addView(pickFileButton, spacedParams());
        fileInfoText = text("עדיין לא נבחר קובץ.", 14, COLOR_MUTED, false);
        fileInfoText.setPadding(0, dp(10), 0, 0);
        card1.addView(fileInfoText);

        // Step 2: tracks
        LinearLayout card2 = card(root);
        card2.addView(text("2. בחירת רצועות לחילוץ", 18, COLOR_TEXT, true));

        LinearLayout selectRow = new LinearLayout(this);
        selectRow.setOrientation(LinearLayout.HORIZONTAL);
        Button selectAllSubs = smallButton("סמן כל הכתוביות");
        selectAllSubs.setOnClickListener(v -> setChecked("subtitle", true));
        Button clearSubs = smallButton("נקה כתוביות");
        clearSubs.setOnClickListener(v -> setChecked("subtitle", false));
        Button selectAllAudio = smallButton("סמן כל האודיו");
        selectAllAudio.setOnClickListener(v -> setChecked("audio", true));
        selectRow.addView(selectAllSubs, rowParams());
        selectRow.addView(clearSubs, rowParams());
        selectRow.addView(selectAllAudio, rowParams());
        card2.addView(selectRow, spacedParams());

        tracksLayout = new LinearLayout(this);
        tracksLayout.setOrientation(LinearLayout.VERTICAL);
        tracksLayout.setPadding(0, dp(8), 0, 0);
        tracksLayout.addView(text("הרצועות יופיעו כאן אחרי בחירת קובץ.", 14, COLOR_MUTED, false));
        card2.addView(tracksLayout);

        // Step 3: output
        LinearLayout card3 = card(root);
        card3.addView(text("3. תיקיית יעד ואפשרויות", 18, COLOR_TEXT, true));
        pickFolderButton = button("בחר תיקיית יעד", false);
        pickFolderButton.setOnClickListener(v -> pickFolder());
        card3.addView(pickFolderButton, spacedParams());
        folderInfoText = text("עדיין לא נבחרה תיקייה.", 14, COLOR_MUTED, false);
        folderInfoText.setPadding(0, dp(10), 0, dp(4));
        card3.addView(folderInfoText);

        card3.addView(label("אופן השמירה:"));
        modeGroup = new RadioGroup(this);
        modeSeparateId = addRadio(modeGroup, "קבצים נפרדים", true);
        modeZipId = addRadio(modeGroup, "קובץ ZIP אחד", false);
        card3.addView(modeGroup);

        card3.addView(label("פורמט כתוביות:"));
        subtitleFormatGroup = new RadioGroup(this);
        subOriginalId = addRadio(subtitleFormatGroup, "מקורי (SRT / ASS / VTT / SUP לפי הרצועה)", true);
        subSrtId = addRadio(subtitleFormatGroup, "המרה ל־SRT (לכתוביות טקסט בלבד)", false);
        card3.addView(subtitleFormatGroup);

        card3.addView(label("פורמט אודיו:"));
        audioFormatGroup = new RadioGroup(this);
        audioSpeechId = addRadio(audioFormatGroup,
                "MP3 לדיבור/תמלול: מונו, 16kHz, 32kbps (קובץ קטן)", true);
        audioMp3_128Id = addRadio(audioFormatGroup, "איכות 128kbps (MP3 סטריאו)", false);
        audioMp3_192Id = addRadio(audioFormatGroup, "איכות 192kbps (MP3 סטריאו)", false);
        audioMp3_320Id = addRadio(audioFormatGroup, "איכות 320kbps (MP3 סטריאו)", false);
        audioOriginalId = addRadio(audioFormatGroup, "מקורי, ללא המרה (העתקה כמו שהוא)", false);
        card3.addView(audioFormatGroup);

        // Extract
        extractButton = button("חלץ את הרצועות המסומנות", true);
        extractButton.setTextSize(18);
        extractButton.setOnClickListener(v -> startExtraction());
        LinearLayout.LayoutParams extractParams = spacedParams();
        extractParams.topMargin = dp(18);
        root.addView(extractButton, extractParams);

        cancelButton = button("בטל חילוץ", false);
        cancelButton.setVisibility(View.GONE);
        cancelButton.setOnClickListener(v -> {
            FFmpegKit.cancel();
            setStatus("מבטל…");
        });
        root.addView(cancelButton, spacedParams());

        progressBar = new ProgressBar(this);
        progressBar.setIndeterminate(true);
        progressBar.setVisibility(View.GONE);
        LinearLayout.LayoutParams progressParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        progressParams.gravity = Gravity.CENTER_HORIZONTAL;
        progressParams.topMargin = dp(14);
        root.addView(progressBar, progressParams);

        statusText = text("", 15, COLOR_TEXT, false);
        statusText.setTextIsSelectable(true);
        statusText.setPadding(0, dp(14), 0, 0);
        root.addView(statusText);

        openFolderButton = button("פתח את תיקיית היעד", false);
        openFolderButton.setVisibility(View.GONE);
        openFolderButton.setOnClickListener(v -> openOutputFolder());
        root.addView(openFolderButton, spacedParams());

        setContentView(scroll);
    }

    private LinearLayout card(LinearLayout parent) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(16), dp(16), dp(16), dp(16));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(COLOR_CARD);
        bg.setCornerRadius(dp(16));
        card.setBackground(bg);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.bottomMargin = dp(14);
        parent.addView(card, params);
        return card;
    }

    private TextView text(String value, int sizeSp, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(sizeSp);
        view.setTextColor(color);
        if (bold) {
            view.setTypeface(Typeface.DEFAULT_BOLD);
        }
        view.setLineSpacing(0, 1.15f);
        return view;
    }

    private TextView label(String value) {
        TextView view = text(value, 15, COLOR_TEXT, true);
        view.setPadding(0, dp(14), 0, dp(2));
        return view;
    }

    private Button button(String value, boolean primary) {
        Button button = new Button(this);
        button.setText(value);
        button.setTextSize(16);
        button.setAllCaps(false);
        button.setTextColor(primary ? Color.WHITE : COLOR_TEXT);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(primary ? COLOR_ACCENT_DARK : COLOR_BUTTON);
        bg.setCornerRadius(dp(12));
        button.setBackground(bg);
        button.setPadding(dp(16), dp(12), dp(16), dp(12));
        return button;
    }

    private Button smallButton(String value) {
        Button button = button(value, false);
        button.setTextSize(13);
        button.setPadding(dp(8), dp(8), dp(8), dp(8));
        return button;
    }

    private int addRadio(RadioGroup group, String value, boolean checked) {
        RadioButton radio = new RadioButton(this);
        radio.setId(View.generateViewId());
        radio.setText(value);
        radio.setTextSize(15);
        radio.setTextColor(COLOR_TEXT);
        radio.setButtonTintList(ColorStateList.valueOf(COLOR_ACCENT));
        radio.setChecked(checked);
        group.addView(radio);
        return radio.getId();
    }

    private LinearLayout.LayoutParams spacedParams() {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(10);
        return params;
    }

    private LinearLayout.LayoutParams rowParams() {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        params.setMarginStart(dp(4));
        params.setMarginEnd(dp(4));
        return params;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void setStatus(String value) {
        runOnUiThread(() -> statusText.setText(value));
    }

    private void setWorking(boolean value) {
        working = value;
        runOnUiThread(() -> {
            progressBar.setVisibility(value ? View.VISIBLE : View.GONE);
            cancelButton.setVisibility(value ? View.VISIBLE : View.GONE);
            extractButton.setEnabled(!value);
            pickFileButton.setEnabled(!value);
            pickFolderButton.setEnabled(!value);
        });
    }

    // ------------------------------------------------------------- picking

    private void pickFile() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        // Every extension is allowed (mkv, ts, mp4, avi, mov, webm, m4v,
        // mpg, wmv, flv, 3gp, ...). FFprobe decides what is really inside.
        intent.setType("*/*");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startActivityForResult(intent, REQ_PICK_FILE);
    }

    private void pickFolder() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        startActivityForResult(intent, REQ_PICK_FOLDER);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) {
            pendingExtractAfterFolder = false;
            return;
        }
        Uri uri = data.getData();
        if (requestCode == REQ_PICK_FILE) {
            try {
                getContentResolver().takePersistableUriPermission(
                        uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception ignored) {
                // Temporary permission is enough for this session.
            }
            loadFile(uri);
        } else if (requestCode == REQ_PICK_FOLDER) {
            try {
                getContentResolver().takePersistableUriPermission(uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            } catch (Exception ignored) {
                // Fall through; writing will report a clear error if denied.
            }
            outputTreeUri = uri;
            getSharedPreferences("settings", MODE_PRIVATE).edit()
                    .putString("outputTree", uri.toString()).apply();
            updateFolderInfo();
            if (pendingExtractAfterFolder) {
                pendingExtractAfterFolder = false;
                startExtraction();
            }
        }
    }

    private void handleIncomingIntent(Intent intent) {
        if (intent == null) {
            return;
        }
        Uri uri = null;
        if (Intent.ACTION_VIEW.equals(intent.getAction())) {
            uri = intent.getData();
        } else if (Intent.ACTION_SEND.equals(intent.getAction())) {
            uri = intent.getParcelableExtra(Intent.EXTRA_STREAM);
        }
        if (uri != null) {
            loadFile(uri);
        }
    }

    private void restoreOutputFolder() {
        SharedPreferences prefs = getSharedPreferences("settings", MODE_PRIVATE);
        String saved = prefs.getString("outputTree", null);
        if (saved == null) {
            return;
        }
        Uri uri = Uri.parse(saved);
        for (UriPermission permission : getContentResolver().getPersistedUriPermissions()) {
            if (permission.getUri().equals(uri) && permission.isWritePermission()) {
                outputTreeUri = uri;
                break;
            }
        }
        updateFolderInfo();
    }

    private void updateFolderInfo() {
        if (outputTreeUri == null) {
            folderInfoText.setText("עדיין לא נבחרה תיקייה. אם תלחץ על חילוץ, תתבקש לבחור תיקייה קודם.");
            return;
        }
        folderInfoText.setText("תיקיית יעד: " + folderDisplayName(outputTreeUri));
    }

    private String folderDisplayName(Uri treeUri) {
        try {
            String documentId = DocumentsContract.getTreeDocumentId(treeUri);
            String name = documentId;
            int colon = documentId.lastIndexOf(':');
            if (colon >= 0 && colon + 1 < documentId.length()) {
                name = documentId.substring(colon + 1);
            }
            int slash = name.lastIndexOf('/');
            if (slash >= 0 && slash + 1 < name.length()) {
                name = name.substring(slash + 1);
            }
            return name.isEmpty() ? documentId : name;
        } catch (Exception e) {
            return treeUri.toString();
        }
    }

    private void openOutputFolder() {
        if (outputTreeUri == null) {
            return;
        }
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(outputTreeUri, DocumentsContract.Document.MIME_TYPE_DIR);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            startActivity(intent);
        } catch (Exception e) {
            Toast.makeText(this, "לא נמצאה אפליקציית קבצים לפתיחת התיקייה", Toast.LENGTH_LONG).show();
        }
    }

    // --------------------------------------------------------------- probe

    private void loadFile(Uri uri) {
        inputUri = uri;
        inputName = displayName(uri);
        tracks.clear();
        runOnUiThread(() -> {
            fileInfoText.setText("קובץ: " + inputName + "\nקורא את הרצועות…");
            tracksLayout.removeAllViews();
            tracksLayout.addView(text("קורא רצועות…", 14, COLOR_MUTED, false));
            openFolderButton.setVisibility(View.GONE);
            setStatus("");
        });
        setWorking(true);

        executor.execute(() -> {
            try {
                // Read the file in place through an open file descriptor;
                // the file itself is never copied, which matters for
                // 1-4 GB movies.
                inputPath = openInputPath(uri);
                ProbeResult probe = probeTracks(inputPath);
                List<Track> found = probe.tracks;
                if (found.isEmpty()) {
                    runOnUiThread(() -> {
                        fileInfoText.setText("קובץ: " + inputName
                                + "\nלא הצלחתי לקרוא רצועות מהקובץ הזה. ודא שזה קובץ וידאו תקין.");
                        tracksLayout.removeAllViews();
                    });
                    return;
                }

                StringBuilder summary = new StringBuilder();
                summary.append("קובץ: ").append(inputName);
                if (probe.format != null && !probe.format.isEmpty()) {
                    summary.append("\nפורמט: ").append(probe.format);
                }
                String duration = formatDuration(probe.duration);
                if (!duration.isEmpty()) {
                    summary.append("\nמשך: ").append(duration);
                }
                long size = fileSize(uri);
                if (size > 0) {
                    summary.append("\nגודל: ").append(formatSize(size));
                }
                int subs = 0;
                int audios = 0;
                for (Track track : found) {
                    if ("subtitle".equals(track.type)) subs++;
                    if ("audio".equals(track.type)) audios++;
                }
                summary.append("\nנמצאו ").append(subs).append(" רצועות כתוביות ו־")
                        .append(audios).append(" רצועות אודיו.");
                final int subtitleCount = subs;
                final int audioCount = audios;

                runOnUiThread(() -> {
                    tracks.clear();
                    tracks.addAll(found);
                    fileInfoText.setText(summary.toString());
                    rebuildTracksUi();
                    if (subtitleCount == 0 && audioCount == 0) {
                        setStatus("בקובץ הזה אין רצועות כתוביות או אודיו נפרדות לחילוץ.");
                    } else {
                        setStatus("כל הכתוביות מסומנות מראש. סמן גם אודיו אם אתה רוצה MP3, ואז לחץ על חילוץ.");
                    }
                });
            } catch (Throwable e) {
                runOnUiThread(() -> {
                    fileInfoText.setText("קובץ: " + inputName + "\nשגיאה בקריאת הקובץ.");
                    tracksLayout.removeAllViews();
                    setStatus(stackTrace(e));
                });
            } finally {
                setWorking(false);
            }
        });
    }

    private static class ProbeResult {
        final List<Track> tracks = new ArrayList<>();
        String format = "";
        String duration = "";
    }

    /**
     * Returns a path FFmpeg can read for the picked file.
     * FFmpegKit's SAF protocol opens the document through the content
     * resolver on demand, so the file is read in place and never copied,
     * even for 1-4 GB movies. (Reopening /proc/self/fd/<fd> is denied by
     * SELinux for documents picked through the storage framework.)
     */
    private String openInputPath(Uri uri) {
        return FFmpegKitConfig.getSafParameterForRead(this, uri);
    }

    private ProbeResult probeTracks(String path) throws Exception {
        FFprobeSession session = FFprobeKit.executeWithArguments(new String[]{
                "-v", "error",
                "-show_streams",
                "-show_format",
                "-of", "json",
                path
        });
        String output = session.getOutput();
        if (!ReturnCode.isSuccess(session.getReturnCode())
                || output == null || output.trim().isEmpty()) {
            throw new IllegalStateException("FFprobe נכשל:\n"
                    + tail(session.getLogsAsString(), 900));
        }
        org.json.JSONObject root = new org.json.JSONObject(output);
        ProbeResult result = new ProbeResult();
        org.json.JSONObject format = root.optJSONObject("format");
        if (format != null) {
            result.format = format.optString("format_name", "");
            result.duration = format.optString("duration", "");
        }
        org.json.JSONArray streams = root.optJSONArray("streams");
        if (streams != null) {
            for (int i = 0; i < streams.length(); i++) {
                org.json.JSONObject stream = streams.optJSONObject(i);
                if (stream != null) {
                    result.tracks.add(toTrack(stream, i));
                }
            }
        }
        return result;
    }

    private Track toTrack(org.json.JSONObject stream, int position) {
        Track track = new Track();
        track.index = stream.optInt("index", position);
        track.type = stream.optString("codec_type", "other");
        track.codec = stream.optString("codec_name", "");
        org.json.JSONObject tags = stream.optJSONObject("tags");
        if (tags != null) {
            track.language = firstTag(tags, "language");
            track.title = firstTag(tags, "title");
        }

        StringBuilder details = new StringBuilder();
        details.append("#").append(track.index).append(" \u00b7 ").append(track.codec);
        if ("video".equals(track.type)
                && stream.optInt("width", 0) > 0 && stream.optInt("height", 0) > 0) {
            details.append(" \u00b7 ").append(stream.optInt("width"))
                    .append("\u00d7").append(stream.optInt("height"));
        }
        if ("audio".equals(track.type)) {
            String layout = stream.optString("channel_layout", "");
            if (!layout.isEmpty()) {
                details.append(" \u00b7 ").append(layout);
            } else if (stream.optInt("channels", 0) > 0) {
                details.append(" \u00b7 ").append(stream.optInt("channels")).append(" ערוצים");
            }
            String sampleRate = stream.optString("sample_rate", "");
            if (!sampleRate.isEmpty()) {
                details.append(" \u00b7 ").append(sampleRate).append(" Hz");
            }
        }
        long bitrate = parseLong(stream.optString("bit_rate", ""));
        if (bitrate > 0) {
            details.append(" \u00b7 ").append(bitrate / 1000).append(" kbps");
        }
        track.details = details.toString();
        return track;
    }

    private String firstTag(org.json.JSONObject tags, String key) {
        java.util.Iterator<String> keys = tags.keys();
        while (keys.hasNext()) {
            String candidate = keys.next();
            if (candidate != null && candidate.equalsIgnoreCase(key)) {
                String value = tags.optString(candidate, "");
                if (value != null) {
                    return value.trim();
                }
            }
        }
        return "";
    }

    private long parseLong(String value) {
        if (value == null) {
            return -1;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private void rebuildTracksUi() {
        tracksLayout.removeAllViews();
        addTrackSection("כתוביות", "subtitle");
        addTrackSection("אודיו", "audio");
        addTrackSection("רצועות נוספות (מידע בלבד)", "other");
    }

    private void addTrackSection(String heading, String wantedType) {
        List<Track> section = new ArrayList<>();
        for (Track track : tracks) {
            boolean match = "other".equals(wantedType)
                    ? !("subtitle".equals(track.type) || "audio".equals(track.type))
                    : wantedType.equals(track.type);
            if (match) {
                section.add(track);
            }
        }
        if (section.isEmpty()) {
            return;
        }
        TextView headingView = text(heading + " (" + section.size() + ")", 16, COLOR_ACCENT, true);
        headingView.setPadding(0, dp(12), 0, dp(4));
        tracksLayout.addView(headingView);

        for (Track track : section) {
            StringBuilder label = new StringBuilder();
            label.append(trackLabel(track));
            label.append("\n").append(track.details);
            if ("subtitle".equals(track.type) || "audio".equals(track.type)) {
                CheckBox box = new CheckBox(this);
                box.setText(label.toString());
                box.setTextSize(15);
                box.setTextColor(COLOR_TEXT);
                box.setButtonTintList(ColorStateList.valueOf(COLOR_ACCENT));
                box.setPadding(dp(6), dp(8), dp(6), dp(8));
                // Subtitles are checked by default; audio is opt-in so an
                // MP3 is only made when the user actually asks for one.
                box.setChecked("subtitle".equals(track.type));
                track.checkBox = box;
                tracksLayout.addView(box);
            } else {
                TextView view = text(label.toString(), 14, COLOR_MUTED, false);
                view.setPadding(dp(6), dp(6), dp(6), dp(6));
                tracksLayout.addView(view);
            }
        }
    }

    private String trackLabel(Track track) {
        StringBuilder label = new StringBuilder();
        if ("subtitle".equals(track.type)) {
            label.append("כתוביות");
        } else if ("audio".equals(track.type)) {
            label.append("אודיו");
        } else if ("video".equals(track.type)) {
            label.append("וידאו");
        } else {
            label.append(track.type);
        }
        String language = languageName(track.language);
        if (!language.isEmpty()) {
            label.append(" · ").append(language);
        }
        if (!track.title.isEmpty()) {
            label.append(" · ").append(track.title);
        }
        return label.toString();
    }

    private String languageName(String code) {
        if (code == null || code.trim().isEmpty() || "und".equalsIgnoreCase(code.trim())) {
            return "שפה לא ידועה";
        }
        String normalized = code.trim().toLowerCase(Locale.ROOT);
        switch (normalized) {
            case "he": case "heb": case "iw": return "עברית (" + code + ")";
            case "en": case "eng": return "אנגלית (" + code + ")";
            case "ar": case "ara": return "ערבית (" + code + ")";
            case "ru": case "rus": return "רוסית (" + code + ")";
            case "fr": case "fra": case "fre": return "צרפתית (" + code + ")";
            case "es": case "spa": return "ספרדית (" + code + ")";
            case "de": case "deu": case "ger": return "גרמנית (" + code + ")";
            case "it": case "ita": return "איטלקית (" + code + ")";
            case "pt": case "por": return "פורטוגזית (" + code + ")";
            case "tr": case "tur": return "טורקית (" + code + ")";
            case "fa": case "fas": case "per": return "פרסית (" + code + ")";
            case "am": case "amh": return "אמהרית (" + code + ")";
            case "yi": case "yid": return "יידיש (" + code + ")";
            default: return code;
        }
    }

    private void setChecked(String type, boolean checked) {
        for (Track track : tracks) {
            if (type.equals(track.type) && track.checkBox != null) {
                track.checkBox.setChecked(checked);
            }
        }
    }

    // ---------------------------------------------------------- extraction

    private void startExtraction() {
        if (working) {
            return;
        }
        if (inputUri == null || inputPath == null) {
            Toast.makeText(this, "קודם בחר קובץ וידאו", Toast.LENGTH_LONG).show();
            return;
        }
        List<Track> selected = selectedTracks();
        if (selected.isEmpty()) {
            Toast.makeText(this, "סמן לפחות רצועת כתוביות או אודיו אחת", Toast.LENGTH_LONG).show();
            return;
        }
        if (outputTreeUri == null) {
            pendingExtractAfterFolder = true;
            Toast.makeText(this, "בחר תיקיית יעד והחילוץ יתחיל מיד אחר כך", Toast.LENGTH_LONG).show();
            pickFolder();
            return;
        }

        boolean zipMode = modeGroup.getCheckedRadioButtonId() == modeZipId;
        boolean subtitlesToSrt = subtitleFormatGroup.getCheckedRadioButtonId() == subSrtId;
        int audioChoice = audioFormatGroup.getCheckedRadioButtonId();
        String mp3Bitrate = null;
        boolean speechPreset = audioChoice == audioSpeechId;
        if (speechPreset) mp3Bitrate = "32k";
        else if (audioChoice == audioMp3_128Id) mp3Bitrate = "128k";
        else if (audioChoice == audioMp3_192Id) mp3Bitrate = "192k";
        else if (audioChoice == audioMp3_320Id) mp3Bitrate = "320k";
        // audioOriginalId -> mp3Bitrate stays null, meaning stream copy.

        final String finalMp3Bitrate = mp3Bitrate;
        final boolean finalSpeechPreset = speechPreset;
        final Uri destinationTree = outputTreeUri;
        final Uri sourceUri = inputUri;
        final String baseName = baseName(inputName);

        setWorking(true);
        runOnUiThread(() -> openFolderButton.setVisibility(View.GONE));
        setStatus("מתחיל חילוץ של " + selected.size() + " רצועות…");

        executor.execute(() -> {
            File tempDir = new File(getCacheDir(), "extract-" + System.currentTimeMillis());
            List<File> produced = new ArrayList<>();
            List<String> failures = new ArrayList<>();
            List<String> notes = new ArrayList<>();
            try {
                if (!tempDir.mkdirs() && !tempDir.isDirectory()) {
                    throw new IllegalStateException("לא הצלחתי ליצור תיקייה זמנית");
                }

                int done = 0;
                for (Track track : selected) {
                    done++;
                    setStatus("מחלץ רצועה " + done + " מתוך " + selected.size()
                            + ": " + trackLabel(track) + "…");
                    try {
                        File output = extractTrack(track, sourceUri, baseName, tempDir,
                                subtitlesToSrt, finalMp3Bitrate, finalSpeechPreset, notes);
                        produced.add(output);
                    } catch (Exception e) {
                        failures.add(trackLabel(track) + " — " + e.getMessage());
                    }
                }

                if (produced.isEmpty()) {
                    setStatus("החילוץ נכשל.\n" + joinLines(failures));
                    return;
                }

                List<String> savedNames = new ArrayList<>();
                if (zipMode) {
                    setStatus("אורז " + produced.size() + " קבצים ל־ZIP…");
                    File zipFile = new File(tempDir, sanitize(baseName) + "_extracted.zip");
                    zipFiles(produced, zipFile);
                    savedNames.add(copyToDestination(zipFile, destinationTree));
                } else {
                    for (File file : produced) {
                        setStatus("שומר " + file.getName() + "…");
                        savedNames.add(copyToDestination(file, destinationTree));
                    }
                }

                StringBuilder result = new StringBuilder();
                result.append("הסתיים בהצלחה. נשמר בתיקייה ")
                        .append(folderDisplayName(destinationTree)).append(":\n");
                for (String name : savedNames) {
                    result.append("• ").append(name).append("\n");
                }
                if (!notes.isEmpty()) {
                    result.append("\nהערות:\n").append(joinLines(notes)).append("\n");
                }
                if (!failures.isEmpty()) {
                    result.append("\nרצועות שנכשלו:\n").append(joinLines(failures));
                }
                setStatus(result.toString().trim());
                runOnUiThread(() -> {
                    openFolderButton.setVisibility(View.VISIBLE);
                    Toast.makeText(this, "החילוץ הסתיים", Toast.LENGTH_LONG).show();
                });
            } catch (Throwable e) {
                setStatus("שגיאה בחילוץ: " + stackTrace(e)
                        + (failures.isEmpty() ? "" : "\n" + joinLines(failures)));
            } finally {
                deleteRecursively(tempDir);
                setWorking(false);
            }
        });
    }

    private List<Track> selectedTracks() {
        List<Track> selected = new ArrayList<>();
        for (Track track : tracks) {
            if (track.checkBox != null && track.checkBox.isChecked()) {
                selected.add(track);
            }
        }
        return selected;
    }

    private File extractTrack(Track track, Uri sourceUri, String baseName, File tempDir,
                              boolean subtitlesToSrt, String mp3Bitrate, boolean speechPreset,
                              List<String> notes) throws Exception {
        String extension;
        // A fresh SAF parameter for every command: reusing the probe's
        // saf: id reopens the document at the wrong offset and FFmpeg
        // then fails to parse the container header.
        String sourcePath = FFmpegKitConfig.getSafParameterForRead(this, sourceUri);
        List<String> args = new ArrayList<>();
        args.add("-hide_banner");
        args.add("-loglevel");
        args.add("error");
        args.add("-y");
        args.add("-i");
        args.add(sourcePath);
        args.add("-map");
        args.add("0:" + track.index);

        if ("subtitle".equals(track.type)) {
            String codec = track.codec.toLowerCase(Locale.ROOT);
            if (subtitlesToSrt && isTextSubtitle(codec)) {
                extension = "srt";
                args.add("-c:s");
                args.add("srt");
            } else {
                if (subtitlesToSrt && !isTextSubtitle(codec)) {
                    notes.add(trackLabel(track)
                            + ": כתוביות תמונה (" + codec + ") אי אפשר להמיר ל־SRT בלי OCR, "
                            + "אז הן חולצו בפורמט המקורי.");
                }
                switch (codec) {
                    case "ass":
                    case "ssa":
                        extension = "ass";
                        args.add("-c:s");
                        args.add("copy");
                        break;
                    case "subrip":
                    case "srt":
                        extension = "srt";
                        args.add("-c:s");
                        args.add("copy");
                        break;
                    case "webvtt":
                        extension = "vtt";
                        args.add("-c:s");
                        args.add("copy");
                        break;
                    case "mov_text":
                    case "tx3g":
                    case "text":
                        // MP4 timed text has no standalone file format;
                        // SRT is the faithful text equivalent.
                        extension = "srt";
                        args.add("-c:s");
                        args.add("srt");
                        break;
                    case "hdmv_pgs_subtitle":
                        extension = "sup";
                        args.add("-c:s");
                        args.add("copy");
                        break;
                    default:
                        // dvd_subtitle, dvbsub, xsub and anything unusual:
                        // an .mks (Matroska subtitles) container preserves
                        // the track exactly.
                        extension = "mks";
                        args.add("-c:s");
                        args.add("copy");
                        break;
                }
            }
        } else if ("audio".equals(track.type)) {
            args.add("-vn");
            if (mp3Bitrate != null) {
                extension = "mp3";
                args.add("-c:a");
                args.add("libmp3lame");
                args.add("-b:a");
                args.add(mp3Bitrate);
                if (speechPreset) {
                    // The user's usual command for transcription audio:
                    // -ac 1 -ar 16000 -b:a 32k -c:a libmp3lame
                    args.add("-ac");
                    args.add("1");
                    args.add("-ar");
                    args.add("16000");
                } else {
                    args.add("-ac");
                    args.add("2");
                }
                args.add("-id3v2_version");
                args.add("3");
                args.add("-metadata");
                args.add("title=" + baseName);
            } else {
                extension = originalAudioExtension(track.codec);
                args.add("-c:a");
                args.add("copy");
            }
        } else {
            throw new IllegalStateException("סוג רצועה לא נתמך לחילוץ: " + track.type);
        }

        String fileName = outputFileName(baseName, track, extension);
        File output = uniqueFile(tempDir, fileName);
        args.add(output.getAbsolutePath());

        FFmpegSession session = FFmpegKit.executeWithArguments(args.toArray(new String[0]));
        ReturnCode returnCode = session.getReturnCode();
        if (!ReturnCode.isSuccess(returnCode) || !output.isFile() || output.length() == 0) {
            String reason = ReturnCode.isCancel(returnCode)
                    ? "בוטל על ידי המשתמש"
                    : tail(session.getLogsAsString(), 400);
            //noinspection ResultOfMethodCallIgnored
            output.delete();
            throw new IllegalStateException(reason);
        }
        return output;
    }

    private boolean isTextSubtitle(String codec) {
        switch (codec) {
            case "ass":
            case "ssa":
            case "subrip":
            case "srt":
            case "webvtt":
            case "mov_text":
            case "tx3g":
            case "text":
            case "microdvd":
            case "mpl2":
            case "pjs":
            case "realtext":
            case "sami":
            case "stl":
            case "subviewer":
            case "subviewer1":
            case "vplayer":
                return true;
            default:
                return false;
        }
    }

    private String originalAudioExtension(String codec) {
        switch (codec.toLowerCase(Locale.ROOT)) {
            case "aac": return "m4a";
            case "mp3": return "mp3";
            case "ac3": return "ac3";
            case "eac3": return "eac3";
            case "dts": return "dts";
            case "flac": return "flac";
            case "opus": return "opus";
            case "vorbis": return "ogg";
            case "alac": return "m4a";
            case "mp2": return "mp2";
            default:
                // truehd, pcm_*, wmav*, ... keep exact stream in Matroska audio.
                return "mka";
        }
    }

    private String outputFileName(String baseName, Track track, String extension) {
        StringBuilder name = new StringBuilder(sanitize(baseName));
        if (!track.language.isEmpty() && !"und".equalsIgnoreCase(track.language)) {
            name.append(".").append(sanitize(track.language));
        }
        if (!track.title.isEmpty()) {
            name.append(".").append(sanitize(track.title));
        }
        name.append(".track").append(track.index);
        name.append(".").append(extension);
        return name.toString();
    }

    private File uniqueFile(File dir, String fileName) {
        File file = new File(dir, fileName);
        if (!file.exists()) {
            return file;
        }
        String stem = fileName;
        String extension = "";
        int dot = fileName.lastIndexOf('.');
        if (dot > 0) {
            stem = fileName.substring(0, dot);
            extension = fileName.substring(dot);
        }
        for (int i = 2; ; i++) {
            File candidate = new File(dir, stem + " (" + i + ")" + extension);
            if (!candidate.exists()) {
                return candidate;
            }
        }
    }

    private void zipFiles(List<File> files, File zipFile) throws Exception {
        try (ZipOutputStream zip = new ZipOutputStream(
                new BufferedOutputStream(new FileOutputStream(zipFile)))) {
            byte[] buffer = new byte[64 * 1024];
            for (File file : files) {
                zip.putNextEntry(new ZipEntry(file.getName()));
                try (InputStream in = new BufferedInputStream(new FileInputStream(file))) {
                    int read;
                    while ((read = in.read(buffer)) != -1) {
                        zip.write(buffer, 0, read);
                    }
                }
                zip.closeEntry();
            }
        }
    }

    /** Copies a finished file into the user-chosen folder. Returns saved name. */
    private String copyToDestination(File file, Uri treeUri) throws Exception {
        String parentDocumentId = DocumentsContract.getTreeDocumentId(treeUri);
        Uri parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocumentId);
        Uri created = DocumentsContract.createDocument(
                getContentResolver(), parentUri, mimeType(file.getName()), file.getName());
        if (created == null) {
            throw new IllegalStateException("לא הצלחתי ליצור קובץ בתיקיית היעד: " + file.getName());
        }
        try (InputStream in = new BufferedInputStream(new FileInputStream(file));
             OutputStream out = getContentResolver().openOutputStream(created, "w")) {
            if (out == null) {
                throw new IllegalStateException("לא הצלחתי לפתוח את קובץ היעד לכתיבה: " + file.getName());
            }
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            out.flush();
        }
        String savedName = displayName(created);
        return savedName.isEmpty() ? file.getName() : savedName;
    }

    private String mimeType(String fileName) {
        String lower = fileName.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".zip")) return "application/zip";
        if (lower.endsWith(".srt")) return "application/x-subrip";
        if (lower.endsWith(".ass") || lower.endsWith(".ssa")) return "text/x-ssa";
        if (lower.endsWith(".vtt")) return "text/vtt";
        if (lower.endsWith(".mp3")) return "audio/mpeg";
        if (lower.endsWith(".m4a")) return "audio/mp4";
        if (lower.endsWith(".aac")) return "audio/aac";
        if (lower.endsWith(".flac")) return "audio/flac";
        if (lower.endsWith(".ogg") || lower.endsWith(".opus")) return "audio/ogg";
        if (lower.endsWith(".ac3")) return "audio/ac3";
        if (lower.endsWith(".eac3")) return "audio/eac3";
        if (lower.endsWith(".mka") || lower.endsWith(".mks")) return "application/x-matroska";
        return "application/octet-stream";
    }

    // -------------------------------------------------------------- helpers

    private String displayName(Uri uri) {
        try (Cursor cursor = getContentResolver().query(
                uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                String name = cursor.getString(0);
                if (name != null && !name.trim().isEmpty()) {
                    return name.trim();
                }
            }
        } catch (Exception ignored) {
            // Fall back to the URI segment below.
        }
        String segment = uri.getLastPathSegment();
        return segment != null ? segment : "video";
    }

    private long fileSize(Uri uri) {
        try (Cursor cursor = getContentResolver().query(
                uri, new String[]{OpenableColumns.SIZE}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) {
                return cursor.getLong(0);
            }
        } catch (Exception ignored) {
            // Size is only informational.
        }
        return -1;
    }

    private String baseName(String fileName) {
        String name = fileName != null ? fileName : "video";
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        int dot = name.lastIndexOf('.');
        if (dot > 0) {
            name = name.substring(0, dot);
        }
        return name.trim().isEmpty() ? "video" : name.trim();
    }

    private String sanitize(String value) {
        String cleaned = value.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").trim();
        cleaned = cleaned.replaceAll("^\\.+", "").replaceAll("\\.+$", "").trim();
        if (cleaned.length() > 120) {
            cleaned = cleaned.substring(0, 120).trim();
        }
        return cleaned.isEmpty() ? "video" : cleaned;
    }

    private String formatDuration(String secondsValue) {
        if (secondsValue == null) {
            return "";
        }
        try {
            long totalSeconds = Math.round(Double.parseDouble(secondsValue));
            long hours = totalSeconds / 3600;
            long minutes = (totalSeconds % 3600) / 60;
            long seconds = totalSeconds % 60;
            if (hours > 0) {
                return String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds);
            }
            return String.format(Locale.US, "%d:%02d", minutes, seconds);
        } catch (NumberFormatException e) {
            return "";
        }
    }

    private String formatSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        double kb = bytes / 1024.0;
        if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb);
        double mb = kb / 1024.0;
        if (mb < 1024) return String.format(Locale.US, "%.1f MB", mb);
        return String.format(Locale.US, "%.2f GB", mb / 1024.0);
    }

    private String joinLines(List<String> lines) {
        StringBuilder joined = new StringBuilder();
        for (String line : lines) {
            if (joined.length() > 0) {
                joined.append("\n");
            }
            joined.append("• ").append(line);
        }
        return joined.toString();
    }

    private String tail(String value, int maxChars) {
        if (value == null) {
            return "";
        }
        String trimmed = value.trim();
        if (trimmed.length() <= maxChars) {
            return trimmed;
        }
        return "…" + trimmed.substring(trimmed.length() - maxChars);
    }

    private void deleteRecursively(File file) {
        if (file == null || !file.exists()) {
            return;
        }
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                deleteRecursively(child);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }
}
