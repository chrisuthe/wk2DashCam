package com.chrisuthe.dashcam;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.Locale;

/**
 * Full settings screen, grouped into areas. Each row shows its setting name, current value,
 * and cycles to the next option on tap. To add a setting: put it in DvrSettings (key + option
 * list), add it to its area in ROWS here, and add its caption + value format to the two
 * helpers below.
 * Values re-read from prefs on every resume, so any future change source stays visible.
 */
public class SettingsActivity extends Activity {

    /** Sentinel row that runs an action instead of cycling a setting. */
    private static final int ACTION_TEST_OVERLAY = 100;
    /** Rows edited as text rather than cycled. */
    private static final int TEXT_UPLOAD_URL = 101;
    private static final int TEXT_UPLOAD_TOKEN = 102;
    /** Read-only; tapping it re-reads the uploader's last report. */
    private static final int INFO_UPLOAD_STATUS = 103;
    /** Area titles; anything from here up is a heading, not a setting. */
    private static final int AREA_RECORDING = 200;
    private static final int AREA_VIDEO_OVERLAY = 201;
    private static final int AREA_REVERSE = 202;
    private static final int AREA_UPLOAD = 203;
    private static final int AREA_CAMERAS = 204;
    private static final int REQ_LOCATION = 1;

    /** One entry per row, in display order. */
    private static final int[] ROWS = {
            AREA_RECORDING,
            DvrSettings.SEGMENT,
            DvrSettings.CODEC,
            DvrSettings.TESLACAM,
            DvrSettings.DRIVE_DATA,
            DvrSettings.STORAGE,
            DvrSettings.QUOTA,
            DvrSettings.AUTOSTART,
            AREA_CAMERAS,
            DvrSettings.ROTATE_FRONT,
            DvrSettings.ROTATE_REAR,
            DvrSettings.ROTATE_LEFT,
            DvrSettings.ROTATE_RIGHT,
            AREA_VIDEO_OVERLAY,
            DvrSettings.STAMP_TIME,
            DvrSettings.STAMP_SPEED,
            DvrSettings.STAMP_POSITION,
            AREA_REVERSE,
            DvrSettings.REVERSE,
            DvrSettings.REVERSE_LAYOUT,
            DvrSettings.REVERSE_HOLD,
            ACTION_TEST_OVERLAY,
            AREA_UPLOAD,
            DvrSettings.UPLOAD,
            DvrSettings.UPLOAD_NETWORK,
            TEXT_UPLOAD_URL,
            TEXT_UPLOAD_TOKEN,
            INFO_UPLOAD_STATUS,
    };

    private LinearLayout rowsContainer;
    private final TextView[] rowValues = new TextView[ROWS.length];

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        rowsContainer = new LinearLayout(this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#0A0C0F"));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setBackgroundColor(Color.parseColor("#161A20"));
        header.setPadding(20, 14, 20, 14);
        header.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(this);
        title.setTextColor(Color.parseColor("#E6EDF3"));
        title.setTextSize(15);
        title.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        title.setText("SETTINGS");
        header.addView(title, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        Button btnDone = makeBarButton("DONE");
        btnDone.setOnClickListener(v -> finish());
        header.addView(btnDone);

        root.addView(header, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        ScrollView scroll = new ScrollView(this);
        rowsContainer.setOrientation(LinearLayout.VERTICAL);
        rowsContainer.setPadding(8, 8, 8, 8);
        scroll.addView(rowsContainer);
        root.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);
        buildRows();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshValues();
    }

    private void buildRows() {
        for (int i = 0; i < ROWS.length; i++) {
            if (ROWS[i] >= AREA_RECORDING) {
                TextView area = new TextView(this);
                area.setTextColor(Color.parseColor("#58A6FF"));
                area.setTextSize(12);
                area.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
                area.setText(rowCaption(ROWS[i]));
                area.setPadding(16, i == 0 ? 14 : 34, 16, 10);
                rowsContainer.addView(area, new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
                continue;
            }
            if (ROWS[i - 1] < AREA_RECORDING) {
                View divider = new View(this);
                divider.setBackgroundColor(Color.parseColor("#20262E"));
                rowsContainer.addView(divider, new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, 1));
            }
            final int index = i;
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setPadding(16, 22, 16, 22);
            row.setGravity(Gravity.CENTER_VERTICAL);

            TextView name = new TextView(this);
            name.setTextColor(Color.parseColor("#9AA3AE"));
            name.setTextSize(14);
            name.setTypeface(Typeface.MONOSPACE);
            name.setText(rowCaption(ROWS[i]));
            row.addView(name, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

            TextView value = new TextView(this);
            value.setTextColor(Color.parseColor("#E6EDF3"));
            value.setTextSize(14);
            value.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            row.addView(value, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
            rowValues[i] = value;

            row.setOnClickListener(v -> onRowClicked(index));
            rowsContainer.addView(row, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        }
    }

    private void onRowClicked(int index) {
        int row = ROWS[index];
        if (row == ACTION_TEST_OVERLAY) {
            MainActivity.testOverlay(this);
            return;
        }
        if (row == TEXT_UPLOAD_URL || row == TEXT_UPLOAD_TOKEN) {
            editText(row);
            return;
        }
        if (row == INFO_UPLOAD_STATUS) {
            refreshValues();
            return;
        }
        DvrSettings.cycle(this, row);
        if (row >= DvrSettings.ROTATE_FRONT && row <= DvrSettings.ROTATE_RIGHT
                && DvrSettings.load(this).rotation(DvrSettings.rotationRole(row)) % 180 != 0) {
            // A sideways picture has another shape, which a clip cannot change part-way.
            Toast.makeText(this, "A camera that is recording turns sideways once recording stops",
                    Toast.LENGTH_SHORT).show();
        }
        if (row == DvrSettings.TESLACAM || row == DvrSettings.CODEC) {
            DvrSettings now = DvrSettings.load(this);
            if (now.teslaCam && now.hevc) {
                Toast.makeText(this, "Some TeslaCam tools can't play H.265; H.264 works in all of them",
                        Toast.LENGTH_LONG).show();
            } else if (row == DvrSettings.TESLACAM) {
                Toast.makeText(this, "Applies the next time recording starts", Toast.LENGTH_SHORT).show();
            }
        }
        if ((row == DvrSettings.STAMP_SPEED || row == DvrSettings.DRIVE_DATA)
                && DvrSettings.load(this).wantsGps() && !GpsSource.permitted(this)) {
            // Both come from GPS. The value row shows whether this was granted.
            requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION}, REQ_LOCATION);
        } else if (row == DvrSettings.DRIVE_DATA && DvrSettings.load(this).driveData) {
            Toast.makeText(this, DvrSettings.load(this).hevc
                    ? "Only H.264 clips carry drive data; switch the codec to use it"
                    : "Applies the next time recording starts", Toast.LENGTH_LONG).show();
        }
        if (row == DvrSettings.REVERSE && !Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Grant draw-over-apps permission to use the reverse overlay",
                    Toast.LENGTH_LONG).show();
        }
        refreshValues();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        if (requestCode != REQ_LOCATION) return;
        refreshValues();
        if (!GpsSource.permitted(this)) {
            Toast.makeText(this, "Without location permission there is no speed or position", Toast.LENGTH_LONG).show();
        }
    }

    private void editText(int row) {
        boolean url = row == TEXT_UPLOAD_URL;
        DvrSettings s = DvrSettings.load(this);
        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | (url
                ? InputType.TYPE_TEXT_VARIATION_URI : InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD));
        input.setHint(url ? "https://dashcam.example.com" : "Same value as DASHCAM_TOKEN on the server");
        input.setText(url ? s.uploadUrl : s.uploadToken);
        new AlertDialog.Builder(this)
                .setTitle(rowCaption(row))
                .setView(input)
                .setPositiveButton("Save", (d, w) -> {
                    String value = input.getText().toString();
                    if (url) DvrSettings.setUploadUrl(this, value);
                    else DvrSettings.setUploadToken(this, value);
                    refreshValues();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** Re-reads every setting from prefs so the page always reflects the stored state. */
    private void refreshValues() {
        DvrSettings s = DvrSettings.load(this);
        for (int i = 0; i < ROWS.length; i++) {
            if (rowValues[i] == null) continue;
            switch (ROWS[i]) {
                case DvrSettings.STAMP_TIME:
                    rowValues[i].setText(s.stampTime ? "ON" : "OFF");
                    break;
                case DvrSettings.DRIVE_DATA:
                    rowValues[i].setText((s.driveData ? "ON" : "OFF")
                            + (s.driveData && !GpsSource.permitted(this) ? " (no location permission)"
                                    : s.driveData && s.hevc ? " (needs H.264)" : ""));
                    break;
                case DvrSettings.STAMP_SPEED:
                    rowValues[i].setText(VideoStamp.SPEED_NAMES[s.stampSpeed]
                            + (s.stampSpeed != VideoStamp.SPEED_OFF && !GpsSource.permitted(this)
                                    ? " (no location permission)" : ""));
                    break;
                case DvrSettings.STAMP_POSITION:
                    rowValues[i].setText(VideoStamp.POSITION_NAMES[s.stampPosition]);
                    break;
                case DvrSettings.ROTATE_FRONT:
                case DvrSettings.ROTATE_REAR:
                case DvrSettings.ROTATE_LEFT:
                case DvrSettings.ROTATE_RIGHT: {
                    int degrees = s.rotation(DvrSettings.rotationRole(ROWS[i]));
                    rowValues[i].setText(degrees == 0 ? "OFF" : degrees + "°");
                    break;
                }
                case DvrSettings.SEGMENT:
                    // Show the window actually retained, which is rounded to whole clips.
                    rowValues[i].setText(String.format(Locale.US, "%d min / keep %s",
                            s.segmentMinutes,
                            cycleLabel(DvrSettings.effectiveCycleSeconds(
                                    DvrSettings.cycleSeconds(s.segmentMinutes), s.segmentMinutes))));
                    break;
                case DvrSettings.CODEC:
                    rowValues[i].setText(s.hevc ? "H.265 (HEVC)" : "H.264");
                    break;
                case DvrSettings.TESLACAM:
                    rowValues[i].setText(s.teslaCam ? "ON" : "OFF");
                    break;
                case DvrSettings.STORAGE:
                    rowValues[i].setText(s.storageLabel(this));
                    break;
                case DvrSettings.QUOTA:
                    rowValues[i].setText(String.format(Locale.US, "%d GB", s.quotaGb));
                    break;
                case DvrSettings.AUTOSTART:
                    rowValues[i].setText(s.autostart ? "ON" : "OFF");
                    break;
                case DvrSettings.REVERSE:
                    rowValues[i].setText(s.reverseOverlay ? "ON" : "OFF");
                    break;
                case DvrSettings.REVERSE_LAYOUT:
                    rowValues[i].setText(ReverseOverlay.LAYOUT_NAMES[s.reverseLayout]);
                    break;
                case DvrSettings.REVERSE_HOLD:
                    rowValues[i].setText(String.format(Locale.US, "%d s", s.reverseHoldSeconds));
                    break;
                case ACTION_TEST_OVERLAY:
                    rowValues[i].setText("›");
                    break;
                case DvrSettings.UPLOAD:
                    rowValues[i].setText(DvrSettings.UPLOAD_NAMES[s.uploadMode]);
                    break;
                case DvrSettings.UPLOAD_NETWORK:
                    rowValues[i].setText(s.uploadAnyNetwork ? "Any network" : "Unmetered only");
                    break;
                case TEXT_UPLOAD_URL:
                    rowValues[i].setText(s.uploadUrl.isEmpty() ? "Not set" : s.uploadUrl);
                    break;
                case TEXT_UPLOAD_TOKEN:
                    rowValues[i].setText(s.uploadToken.isEmpty() ? "Not set" : "Set");
                    break;
                case INFO_UPLOAD_STATUS:
                    rowValues[i].setText(DvrSettings.prefs(this).getString(UploadWorker.PREF_STATUS, "Not run yet"));
                    break;
                default:
                    break;
            }
        }
    }

    private static String rowCaption(int row) {
        switch (row) {
            case DvrSettings.SEGMENT: return "Segment / footage kept";
            case DvrSettings.CODEC: return "Codec";
            case DvrSettings.TESLACAM: return "TeslaCam format";
            case DvrSettings.DRIVE_DATA: return "GPS data in clips";
            case DvrSettings.STORAGE: return "Storage";
            case DvrSettings.QUOTA: return "Loop quota";
            case DvrSettings.AUTOSTART: return "Record on boot";
            case DvrSettings.REVERSE: return "Reverse overlay";
            case DvrSettings.REVERSE_LAYOUT: return "Reverse layout";
            case DvrSettings.REVERSE_HOLD: return "Hold after reverse";
            case ACTION_TEST_OVERLAY: return "Show overlay now (test)";
            case DvrSettings.UPLOAD: return "Upload to server";
            case DvrSettings.UPLOAD_NETWORK: return "Upload over";
            case TEXT_UPLOAD_URL: return "Server URL";
            case TEXT_UPLOAD_TOKEN: return "Upload token";
            case INFO_UPLOAD_STATUS: return "Upload status";
            case DvrSettings.STAMP_TIME: return "Date & time";
            case DvrSettings.STAMP_SPEED: return "Speed (GPS)";
            case DvrSettings.STAMP_POSITION: return "Position";
            case DvrSettings.ROTATE_FRONT: return "Rotate front";
            case DvrSettings.ROTATE_REAR: return "Rotate rear";
            case DvrSettings.ROTATE_LEFT: return "Rotate left";
            case DvrSettings.ROTATE_RIGHT: return "Rotate right";
            case AREA_CAMERAS: return "CAMERAS";
            case AREA_RECORDING: return "RECORDING";
            case AREA_VIDEO_OVERLAY: return "VIDEO OVERLAY";
            case AREA_REVERSE: return "REVERSE VIEW";
            case AREA_UPLOAD: return "UPLOAD";
            default: return "";
        }
    }

    /** e.g. 10800 -> "3 h", 360 -> "6 min". Never fractional, because the value is a whole-clip count. */
    private static String cycleLabel(int seconds) {
        if (seconds % 3600 == 0) return String.format(Locale.US, "%d h", seconds / 3600);
        return seconds % 60 == 0
                ? String.format(Locale.US, "%d min", seconds / 60)
                : seconds + "s";
    }

    private Button makeBarButton(String label) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextColor(Color.WHITE);
        b.setBackgroundColor(Color.parseColor("#252C37"));
        b.setTextSize(13);
        b.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(12, 0, 0, 0);
        b.setLayoutParams(lp);
        b.setPadding(20, 10, 20, 10);
        return b;
    }
}