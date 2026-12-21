package com.cassette.recorder;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.KeyguardManager;
import android.app.role.RoleManager;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.SpannableString;
import android.text.format.Formatter;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.BaseAdapter;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

public class DeckActivity extends Activity {

    public static final String EXTRA_AUTOSTART = "com.cassette.recorder.AUTOSTART";
    private static final int REQ_PERMS = 7;

    private DeckView deck;
    private TextView keyRec, keyPause, keyStop, keyPlay, setupBtn, emptyView, lockedView;
    private ListView list;
    private TapeAdapter adapter;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Random rnd = new Random();
    private KeyguardManager keyguard;

    private MediaPlayer player;
    private File playingFile;
    private boolean playerPaused;
    private boolean pendingStart;
    private boolean locked;
    private float fakeLevel;
    private int tick;
    private RecorderService.State lastState = RecorderService.State.IDLE;

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            updateUi();
            handler.postDelayed(this, 33);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        } else {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                    | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
        }
        setContentView(R.layout.activity_deck);
        keyguard = getSystemService(KeyguardManager.class);

        deck = findViewById(R.id.deck);
        keyRec = findViewById(R.id.key_rec);
        keyPause = findViewById(R.id.key_pause);
        keyStop = findViewById(R.id.key_stop);
        keyPlay = findViewById(R.id.key_play);
        setupBtn = findViewById(R.id.setup);
        list = findViewById(R.id.list);
        emptyView = findViewById(R.id.empty);
        lockedView = findViewById(R.id.locked);

        setKey(keyRec, "●", getString(R.string.key_rec), 0xFFD8352A);
        setKey(keyPause, "❚❚", getString(R.string.key_pause), 0);
        setKey(keyStop, "■", getString(R.string.key_stop), 0);
        setKey(keyPlay, "▶︎", getString(R.string.key_play), 0);

        keyRec.setOnClickListener(v -> startOrResume());
        keyPause.setOnClickListener(v -> onPauseKey());
        keyStop.setOnClickListener(v -> onStopKey());
        keyPlay.setOnClickListener(v -> onPlayKey());
        setupBtn.setOnClickListener(v -> showSetup());

        adapter = new TapeAdapter();
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, view, pos, id) -> togglePlay(adapter.getItem(pos)));
        list.setOnItemLongClickListener((parent, view, pos, id) -> {
            showTapeMenu(adapter.getItem(pos));
            return true;
        });

        if (savedInstanceState == null) handleIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    /** Запуск из ассистента (кнопка питания) — сразу пишем. Из иконки — просто открываем деку. */
    private void handleIntent(Intent i) {
        if (i == null) return;
        boolean auto = Intent.ACTION_ASSIST.equals(i.getAction())
                || i.getBooleanExtra(EXTRA_AUTOSTART, false);
        if (auto) {
            i.removeExtra(EXTRA_AUTOSTART);
            i.setAction(Intent.ACTION_MAIN);
            startOrResume();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshLibrary();
        updateSetupButton();
        handler.removeCallbacks(ticker);
        handler.post(ticker);
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(ticker);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        stopPlayback();
        super.onDestroy();
    }

    // ------------------------------------------------------------------ клавиши

    private void setKey(TextView v, String sym, String text, int symColor) {
        SpannableString s = new SpannableString(sym + "\n" + text);
        s.setSpan(new RelativeSizeSpan(1.7f), 0, sym.length(), 0);
        if (symColor != 0) s.setSpan(new ForegroundColorSpan(symColor), 0, sym.length(), 0);
        v.setText(s);
    }

    private void startOrResume() {
        if (!hasMic()) {
            pendingStart = true;
            requestPerms();
            return;
        }
        stopPlayback();
        send(RecorderService.ACTION_RECORD, true);
    }

    private void onPauseKey() {
        RecorderService.State st = RecorderService.getState();
        if (st == RecorderService.State.RECORDING) {
            send(RecorderService.ACTION_PAUSE, false);
        } else if (st == RecorderService.State.PAUSED) {
            send(RecorderService.ACTION_RESUME, false);
        } else if (player != null) {
            try {
                if (playerPaused) player.start(); else player.pause();
                playerPaused = !playerPaused;
            } catch (IllegalStateException ignored) {
            }
        }
    }

    private void onStopKey() {
        if (RecorderService.getState() != RecorderService.State.IDLE) {
            send(RecorderService.ACTION_STOP, false);
        } else {
            stopPlayback();
        }
    }

    private void onPlayKey() {
        if (RecorderService.getState() != RecorderService.State.IDLE) {
            toast(R.string.stop_rec_first);
            return;
        }
        if (locked) {
            toast(R.string.locked);
            return;
        }
        if (player != null) {
            if (playerPaused) onPauseKey(); else stopPlayback();
            return;
        }
        if (adapter.getCount() == 0) {
            toast(R.string.empty_short);
            return;
        }
        play(adapter.getItem(0));
    }

    private void send(String action, boolean foreground) {
        Intent i = new Intent(this, RecorderService.class).setAction(action);
        if (foreground) startForegroundService(i); else startService(i);
    }

    // ------------------------------------------------------------------ разрешения

    private boolean hasMic() {
        return checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestPerms() {
        List<String> req = new ArrayList<>();
        req.add(Manifest.permission.RECORD_AUDIO);
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            req.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        requestPermissions(req.toArray(new String[0]), REQ_PERMS);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_PERMS) return;
        if (hasMic()) {
            if (pendingStart) {
                pendingStart = false;
                handler.post(this::startOrResume);
            }
        } else {
            pendingStart = false;
            Toast.makeText(this, R.string.need_mic, Toast.LENGTH_LONG).show();
        }
    }

    // ------------------------------------------------------------------ цикл UI

    private void updateUi() {
        RecorderService.State st = RecorderService.getState();
        int mode;
        long el;
        float amp;
        if (st == RecorderService.State.RECORDING) {
            mode = DeckView.MODE_REC;
            el = RecorderService.getElapsedMs();
            amp = RecorderService.pollAmplitude();
        } else if (st == RecorderService.State.PAUSED) {
            mode = DeckView.MODE_PAUSE;
            el = RecorderService.getElapsedMs();
            amp = 0f;
        } else if (player != null) {
            mode = playerPaused ? DeckView.MODE_PAUSE : DeckView.MODE_PLAY;
            el = playerPosition();
            amp = playerPaused ? 0f : fakeLevel();
        } else {
            mode = DeckView.MODE_IDLE;
            el = 0;
            amp = 0f;
        }
        deck.setState(mode, el, amp);

        if (st != RecorderService.State.IDLE) deck.setLabel(RecorderService.getLabel());
        else if (playingFile != null) deck.setLabel(Tapes.title(playingFile));
        else deck.setLabel(getString(R.string.default_label));

        keyRec.setActivated(st != RecorderService.State.IDLE);
        keyPause.setActivated(st == RecorderService.State.PAUSED || (player != null && playerPaused));
        keyPlay.setActivated(player != null && !playerPaused);
        keyPlay.setEnabled(st == RecorderService.State.IDLE);

        if (lastState != RecorderService.State.IDLE && st == RecorderService.State.IDLE) refreshLibrary();
        else if (lastState == RecorderService.State.IDLE && st != RecorderService.State.IDLE) refreshLibrary();
        lastState = st;

        if (++tick % 15 == 0) updateLockState();
    }

    private float fakeLevel() {
        // Во время воспроизведения стрелка «живёт» по псевдо-сигналу
        fakeLevel += (rnd.nextFloat() * 0.6f - fakeLevel) * 0.35f;
        return 0.04f + fakeLevel * 0.5f;
    }

    private long playerPosition() {
        try {
            return player.getCurrentPosition();
        } catch (IllegalStateException e) {
            return 0;
        }
    }

    // ------------------------------------------------------------------ библиотека

    private void refreshLibrary() {
        adapter.setItems(Tapes.list(this, RecorderService.getCurrentFile()));
        updateLockState();
    }

    private void updateLockState() {
        locked = keyguard != null && keyguard.isKeyguardLocked();
        if (locked) {
            list.setVisibility(View.GONE);
            emptyView.setVisibility(View.GONE);
            lockedView.setVisibility(View.VISIBLE);
            if (player != null) stopPlayback();
        } else {
            lockedView.setVisibility(View.GONE);
            boolean empty = adapter.getCount() == 0;
            list.setVisibility(empty ? View.GONE : View.VISIBLE);
            emptyView.setVisibility(empty ? View.VISIBLE : View.GONE);
        }
    }

    private void togglePlay(File f) {
        if (f.equals(playingFile)) {
            stopPlayback();
        } else if (RecorderService.getState() == RecorderService.State.IDLE) {
            play(f);
        } else {
            toast(R.string.stop_rec_first);
        }
    }

    private void play(File f) {
        stopPlayback();
        try {
            player = new MediaPlayer();
            player.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build());
            player.setDataSource(f.getAbsolutePath());
            player.prepare();
            player.setOnCompletionListener(mp -> stopPlayback());
            player.start();
            playingFile = f;
            playerPaused = false;
            adapter.notifyDataSetChanged();
        } catch (Exception e) {
            stopPlayback();
            toast(R.string.err_play);
        }
    }

    private void stopPlayback() {
        if (player != null) {
            try {
                player.stop();
            } catch (IllegalStateException ignored) {
            }
            player.release();
            player = null;
        }
        playingFile = null;
        playerPaused = false;
        if (adapter != null) adapter.notifyDataSetChanged();
    }

    private void showTapeMenu(File f) {
        if (locked) return;
        String[] items = {getString(R.string.share), getString(R.string.delete)};
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle(Tapes.title(f))
                .setItems(items, (d, which) -> {
                    if (which == 0) share(f); else confirmDelete(f);
                })
                .show();
    }

    private void share(File f) {
        Uri uri = TapeProvider.uriFor(f);
        Intent s = new Intent(Intent.ACTION_SEND)
                .setType("audio/mp4")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        s.setClipData(ClipData.newRawUri("", uri));
        try {
            startActivity(Intent.createChooser(s, getString(R.string.share)));
        } catch (ActivityNotFoundException e) {
            toast(R.string.err_share);
        }
    }

    private void confirmDelete(File f) {
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle(R.string.delete_confirm)
                .setMessage(Tapes.title(f))
                .setPositiveButton(R.string.delete, (d, w) -> {
                    if (f.equals(playingFile)) stopPlayback();
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                    refreshLibrary();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    // ------------------------------------------------------------------ настройка ассистента

    private boolean isAssistant() {
        if (Build.VERSION.SDK_INT >= 29) {
            RoleManager rm = getSystemService(RoleManager.class);
            return rm != null && rm.isRoleAvailable(RoleManager.ROLE_ASSISTANT)
                    && rm.isRoleHeld(RoleManager.ROLE_ASSISTANT);
        }
        return false;
    }

    private void updateSetupButton() {
        setupBtn.setText(isAssistant() ? R.string.setup_done : R.string.setup_short);
    }

    private void showSetup() {
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle(R.string.setup_title)
                .setMessage(R.string.setup_steps)
                .setPositiveButton(R.string.setup_open, (d, w) -> {
                    try {
                        startActivity(new Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS));
                    } catch (ActivityNotFoundException e) {
                        startActivity(new Intent(Settings.ACTION_SETTINGS));
                    }
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void toast(int res) {
        Toast.makeText(this, res, Toast.LENGTH_SHORT).show();
    }

    // ------------------------------------------------------------------ адаптер

    private class TapeAdapter extends BaseAdapter {
        private List<File> items = new ArrayList<>();

        void setItems(List<File> l) {
            items = l;
            notifyDataSetChanged();
        }

        @Override
        public int getCount() {
            return items.size();
        }

        @Override
        public File getItem(int position) {
            return items.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            View v = convertView != null ? convertView
                    : getLayoutInflater().inflate(R.layout.item_tape, parent, false);
            File f = items.get(position);
            TextView title = v.findViewById(R.id.title);
            TextView meta = v.findViewById(R.id.meta);
            TextView state = v.findViewById(R.id.state);
            title.setText(Tapes.title(f));
            meta.setText(Tapes.formatMs(Tapes.durationMs(f)) + "  ·  "
                    + Formatter.formatShortFileSize(DeckActivity.this, f.length()));
            boolean playing = f.equals(playingFile);
            v.setActivated(playing);
            state.setText(playing ? "▶︎" : "");
            return v;
        }
    }
}
