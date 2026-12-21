package com.cassette.recorder;

import android.app.Activity;
import android.content.Intent;
import android.content.IntentSender;
import android.content.SharedPreferences;
import android.hardware.Sensor;
import android.hardware.SensorManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.view.View;
import android.widget.EditText;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import com.google.android.gms.auth.api.identity.AuthorizationResult;
import com.google.android.gms.auth.api.identity.Identity;
import com.google.android.gms.auth.api.signin.GoogleSignInAccount;
import com.google.android.gms.common.api.ApiException;

/** Настройки: качество записи, перемотка вращением, облако, кнопка питания. */
public class SettingsActivity extends Activity {

    private static final int REQ_DRIVE = 11;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private SharedPreferences sp;

    private RadioGroup quality, cloud;
    private Switch gyro, wifiOnly, dropSilent;
    private View driveBox, davBox, syncBox;
    private TextView driveStatus, driveConnect, davResult, syncStatus, assistant;
    private EditText driveFolder, davUrl, davUser, davPass, davFolder;

    private final Runnable statusTicker = new Runnable() {
        @Override
        public void run() {
            updateSyncStatus();
            handler.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_settings);
        sp = Prefs.of(this);

        findViewById(R.id.back).setOnClickListener(v -> finish());

        // --- запись
        quality = findViewById(R.id.quality);
        boolean opus = Prefs.opusSupported();
        option(R.id.q_eco, R.string.q_eco, opus ? R.string.q_eco_desc : R.string.q_eco_desc_aac);
        option(R.id.q_voice, R.string.q_voice, opus ? R.string.q_voice_desc : R.string.q_voice_desc_aac);
        option(R.id.q_music, R.string.q_music, R.string.q_music_desc);
        int q = Prefs.quality(this);
        quality.check(q == Prefs.QUALITY_ECO ? R.id.q_eco : q == Prefs.QUALITY_MUSIC ? R.id.q_music : R.id.q_voice);
        quality.setOnCheckedChangeListener((g, id) -> sp.edit().putInt(Prefs.K_QUALITY,
                id == R.id.q_eco ? Prefs.QUALITY_ECO : id == R.id.q_music ? Prefs.QUALITY_MUSIC
                        : Prefs.QUALITY_VOICE).apply());

        dropSilent = findViewById(R.id.drop_silent);
        dropSilent.setChecked(Prefs.dropSilent(this));
        dropSilent.setOnCheckedChangeListener((b, on) -> sp.edit().putBoolean(Prefs.K_DROP_SILENT, on).apply());

        // --- перемотка
        gyro = findViewById(R.id.gyro);
        SensorManager sm = getSystemService(SensorManager.class);
        boolean hasGyro = sm != null && sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null;
        gyro.setChecked(hasGyro && Prefs.gyro(this));
        gyro.setEnabled(hasGyro);
        if (!hasGyro) ((TextView) findViewById(R.id.gyro_hint)).setText(R.string.gyro_absent);
        gyro.setOnCheckedChangeListener((b, on) -> sp.edit().putBoolean(Prefs.K_GYRO, on).apply());

        // --- облако
        cloud = findViewById(R.id.cloud);
        driveBox = findViewById(R.id.drive_box);
        davBox = findViewById(R.id.dav_box);
        syncBox = findViewById(R.id.sync_box);
        driveStatus = findViewById(R.id.drive_status);
        driveConnect = findViewById(R.id.drive_connect);
        driveFolder = findViewById(R.id.drive_folder);
        davUrl = findViewById(R.id.dav_url);
        davUser = findViewById(R.id.dav_user);
        davPass = findViewById(R.id.dav_pass);
        davFolder = findViewById(R.id.dav_folder);
        davResult = findViewById(R.id.dav_result);
        syncStatus = findViewById(R.id.sync_status);
        wifiOnly = findViewById(R.id.wifi_only);

        driveFolder.setText(Prefs.str(this, Prefs.K_DRIVE_FOLDER, Prefs.DEFAULT_FOLDER));
        davUrl.setText(Prefs.str(this, Prefs.K_DAV_URL, Prefs.DEFAULT_DAV_URL));
        davUser.setText(Prefs.str(this, Prefs.K_DAV_USER, ""));
        davPass.setText(sp.getString(Prefs.K_DAV_PASS, ""));
        davFolder.setText(Prefs.str(this, Prefs.K_DAV_FOLDER, Prefs.DEFAULT_FOLDER));
        wifiOnly.setChecked(Prefs.wifiOnly(this));

        String c = Prefs.cloud(this);
        cloud.check(Prefs.CLOUD_DRIVE.equals(c) ? R.id.c_drive : Prefs.CLOUD_WEBDAV.equals(c) ? R.id.c_dav : R.id.c_off);
        cloud.setOnCheckedChangeListener((g, id) -> {
            saveFields();
            sp.edit().putString(Prefs.K_CLOUD, id == R.id.c_drive ? Prefs.CLOUD_DRIVE
                    : id == R.id.c_dav ? Prefs.CLOUD_WEBDAV : Prefs.CLOUD_OFF).apply();
            updateCloudUi();
            Sync.retry(this);
        });
        wifiOnly.setOnCheckedChangeListener((b, on) -> {
            sp.edit().putBoolean(Prefs.K_WIFI_ONLY, on).apply();
            Sync.retry(this); // перепланировать с новым требованием к сети
        });

        driveConnect.setOnClickListener(v -> {
            if (sp.getBoolean(Prefs.K_DRIVE_OK, false)) {
                sp.edit().putBoolean(Prefs.K_DRIVE_OK, false).remove(Prefs.K_DRIVE_ACCOUNT).apply();
                updateCloudUi();
            } else {
                connectDrive();
            }
        });
        findViewById(R.id.dav_check).setOnClickListener(v -> checkDav());
        findViewById(R.id.sync_now).setOnClickListener(v -> {
            saveFields();
            Sync.retry(this);
            updateSyncStatus();
        });
        findViewById(R.id.upload_all).setOnClickListener(v -> {
            saveFields();
            int n = Sync.enqueueAll(this);
            Toast.makeText(this, getString(R.string.sync_added, n), Toast.LENGTH_SHORT).show();
            updateSyncStatus();
        });

        // --- ассистент
        assistant = findViewById(R.id.assistant);
        assistant.setOnClickListener(v -> DeckActivity.showSetup(this));

        updateCloudUi();
    }

    private void option(int id, int title, int desc) {
        RadioButton rb = findViewById(id);
        SpannableStringBuilder b = new SpannableStringBuilder(getString(title));
        int start = b.length();
        b.append("\n").append(getString(desc));
        b.setSpan(new RelativeSizeSpan(0.82f), start, b.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        b.setSpan(new ForegroundColorSpan(getColor(R.color.dim_text)), start, b.length(),
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        rb.setText(b);
    }

    @Override
    protected void onResume() {
        super.onResume();
        assistant.setText(DeckActivity.isAssistant(this) ? R.string.assistant_on : R.string.assistant_off);
        handler.post(statusTicker);
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(statusTicker);
        boolean changed = saveFields();
        if (changed) Sync.retry(this);
        super.onPause();
    }

    /** @return true, если что-то из облачных полей поменялось. */
    private boolean saveFields() {
        String before = sp.getString(Prefs.K_DRIVE_FOLDER, "") + "|" + sp.getString(Prefs.K_DAV_URL, "")
                + "|" + sp.getString(Prefs.K_DAV_USER, "") + "|" + sp.getString(Prefs.K_DAV_PASS, "")
                + "|" + sp.getString(Prefs.K_DAV_FOLDER, "");
        sp.edit()
                .putString(Prefs.K_DRIVE_FOLDER, folder(driveFolder))
                .putString(Prefs.K_DAV_URL, davUrl.getText().toString().trim())
                .putString(Prefs.K_DAV_USER, davUser.getText().toString().trim())
                .putString(Prefs.K_DAV_PASS, davPass.getText().toString())
                .putString(Prefs.K_DAV_FOLDER, folder(davFolder))
                .apply();
        String after = sp.getString(Prefs.K_DRIVE_FOLDER, "") + "|" + sp.getString(Prefs.K_DAV_URL, "")
                + "|" + sp.getString(Prefs.K_DAV_USER, "") + "|" + sp.getString(Prefs.K_DAV_PASS, "")
                + "|" + sp.getString(Prefs.K_DAV_FOLDER, "");
        return !before.equals(after);
    }

    private static String folder(EditText e) {
        String s = e.getText().toString().trim().replaceAll("/+", "/");
        while (s.startsWith("/")) s = s.substring(1);
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s.isEmpty() ? Prefs.DEFAULT_FOLDER : s;
    }

    private void updateCloudUi() {
        int id = cloud.getCheckedRadioButtonId();
        driveBox.setVisibility(id == R.id.c_drive ? View.VISIBLE : View.GONE);
        davBox.setVisibility(id == R.id.c_dav ? View.VISIBLE : View.GONE);
        syncBox.setVisibility(id == R.id.c_off ? View.GONE : View.VISIBLE);

        boolean ok = sp.getBoolean(Prefs.K_DRIVE_OK, false);
        String acc = sp.getString(Prefs.K_DRIVE_ACCOUNT, null);
        driveStatus.setText(ok ? getString(R.string.drive_connected, acc != null ? " · " + acc : "")
                : getString(R.string.drive_not_connected));
        driveConnect.setText(ok ? R.string.drive_disconnect : R.string.drive_connect);
        updateSyncStatus();
    }

    private void updateSyncStatus() {
        if (syncBox.getVisibility() != View.VISIBLE) return;
        String err = Sync.lastError(this);
        int pending = Sync.pendingCount(this);
        int errors = Sync.errorCount(this);
        StringBuilder b = new StringBuilder();
        if (err != null) b.append(getString(R.string.sync_error, err));
        else if (pending > 0) b.append(getString(R.string.sync_pending, pending));
        else b.append(getString(R.string.sync_idle));
        if (errors > 0) b.append(" · ").append(getString(R.string.sync_errors, errors));
        syncStatus.setText(b);
    }

    // ------------------------------------------------------------------ Google Drive

    private void connectDrive() {
        saveFields();
        Identity.getAuthorizationClient(this).authorize(DriveBackend.request())
                .addOnSuccessListener(this, r -> {
                    if (r.hasResolution() && r.getPendingIntent() != null) {
                        try {
                            startIntentSenderForResult(r.getPendingIntent().getIntentSender(),
                                    REQ_DRIVE, null, 0, 0, 0);
                        } catch (IntentSender.SendIntentException e) {
                            driveError(e);
                        }
                    } else {
                        driveAuthorized(r);
                    }
                })
                .addOnFailureListener(this, this::driveError);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_DRIVE || resultCode != RESULT_OK) return;
        try {
            driveAuthorized(Identity.getAuthorizationClient(this).getAuthorizationResultFromIntent(data));
        } catch (ApiException e) {
            driveError(e);
        }
    }

    private void driveAuthorized(AuthorizationResult r) {
        String email = null;
        try {
            @SuppressWarnings("deprecation")
            GoogleSignInAccount a = r.toGoogleSignInAccount();
            if (a != null) email = a.getEmail();
        } catch (RuntimeException ignored) {
        }
        SharedPreferences.Editor e = sp.edit().putBoolean(Prefs.K_DRIVE_OK, true);
        if (email != null) e.putString(Prefs.K_DRIVE_ACCOUNT, email);
        e.apply();
        updateCloudUi();
        Sync.retry(this);
    }

    private void driveError(Exception e) {
        String msg = e instanceof ApiException && ((ApiException) e).getStatusCode() == 10
                ? getString(R.string.err_drive_dev)
                : getString(R.string.err_drive, String.valueOf(e.getMessage()));
        driveStatus.setText(msg);
    }

    // ------------------------------------------------------------------ WebDAV

    private void checkDav() {
        saveFields();
        davResult.setText(R.string.dav_checking);
        WebDavBackend b = new WebDavBackend(Prefs.str(this, Prefs.K_DAV_URL, Prefs.DEFAULT_DAV_URL),
                Prefs.str(this, Prefs.K_DAV_USER, ""), sp.getString(Prefs.K_DAV_PASS, ""),
                Prefs.str(this, Prefs.K_DAV_FOLDER, Prefs.DEFAULT_FOLDER));
        new Thread(() -> {
            String res;
            boolean ok = false;
            try {
                b.check();
                res = getString(R.string.dav_ok);
                ok = true;
            } catch (Exception e) {
                res = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            }
            String text = res;
            boolean success = ok;
            runOnUiThread(() -> {
                if (isFinishing()) return;
                davResult.setText(text);
                if (success) Sync.retry(this);
            });
        }, "dav-check").start();
    }
}
