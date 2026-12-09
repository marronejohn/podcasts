package au.com.jmarrone.podcasts;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.TextView;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.PowerManager;

public class PlaybackService extends Service {
    public static final String ACTION_PLAY = "au.com.jmarrone.podcasts.PLAY";
    public static final String ACTION_PAUSE = "au.com.jmarrone.podcasts.PAUSE";
    public static final String ACTION_RESUME = "au.com.jmarrone.podcasts.RESUME";
    public static final String ACTION_STOP = "au.com.jmarrone.podcasts.STOP";
    public static final String ACTION_SKIP = "au.com.jmarrone.podcasts.SKIP";
    public static final String ACTION_SPEED = "au.com.jmarrone.podcasts.SPEED";
    public static final String ACTION_SLEEP = "au.com.jmarrone.podcasts.SLEEP";
    public static final String ACTION_MINI = "au.com.jmarrone.podcasts.MINI";
    public static final String ACTION_RESTORE = "au.com.jmarrone.podcasts.RESTORE";
    public static final String ACTION_NOTIF_PAUSE = "au.com.jmarrone.podcasts.NOTIFPAUSE";
    public static final String ACTION_NOTIF_RESUME = "au.com.jmarrone.podcasts.NOTIFRESUME";
    public static final String FEED = "feed";
    public static volatile boolean alive = false;
    public static final String PATH = "path";
    public static final String TITLE = "title";
    public static final String SKIP = "skip";
    public static final String SPEEDV = "speed";
    public static final String SLEEP = "sleep";
    public static final String PREFS = "playback";
    private MediaPlayer mp;
    private PowerManager.WakeLock wl;
    private String curPath;
    private boolean fg = false;
    private boolean transientLoss = false;   // lost focus to a short sound -> auto-resume when it's free
    private AudioManager am;
    private AudioFocusRequest afr;
    private android.widget.LinearLayout mini = null;
    private WindowManager wm;
    private WindowManager.LayoutParams miniParams;
    private boolean miniDrag = false;
    private float miniDownRawX, miniDownRawY;
    private int miniStartX, miniStartY;
    private Runnable miniLongPress;
    private Handler h = new Handler();
    private Runnable saver = new Runnable() {
        public void run() { savePos(); h.postDelayed(this, 5000); }
    };
    // keeps the "time remaining" on the notification current while playing
    private Runnable tick = new Runnable() {
        public void run() {
            try {
                if (mp != null && mp.isPlaying()) {
                    goFg(prefs().getString("np_title", ""));
                    h.postDelayed(this, 30000);
                }
            } catch (Throwable t) { }
        }
    };
    private Runnable sleeper = new Runnable() {
        public void run() { pauseNow(); }
    };
    // keeps the floating bubble's "minutes remaining" counting down live
    private Runnable miniTick = new Runnable() {
        public void run() {
            if (mini != null && mp != null && isPlayingSafe()) { updateMiniText(); h.postDelayed(this, 1000); }
        }
    };

    private BroadcastReceiver noisy = new BroadcastReceiver() {
        public void onReceive(Context c, Intent i) {
            if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(i.getAction())) pauseNow();
        }
    };

    @Override
    public IBinder onBind(Intent i) { return null; }

    @Override
    public void onCreate() {
        super.onCreate();
        alive = true;
        am = (AudioManager) getSystemService(AUDIO_SERVICE);
        try {
            registerReceiver(noisy, new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY));
        } catch (Throwable t) { }
    }

    @Override
    public void onDestroy() {
        alive = false;
        try { unregisterReceiver(noisy); } catch (Throwable t) { }
        stop();
        super.onDestroy();
    }

    private AudioManager.OnAudioFocusChangeListener focusL = new AudioManager.OnAudioFocusChangeListener() {
        public void onAudioFocusChange(int what) {
            if (what == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
                    || what == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
                // another app (watch alert, navigation, ringtone...) needs the audio: pause and wait
                if (mp != null && isPlayingSafe()) {
                    transientLoss = true;
                    pauseNow();
                }
            } else if (what == AudioManager.AUDIOFOCUS_LOSS) {
                transientLoss = false;
                pauseNow();
            } else if (what == AudioManager.AUDIOFOCUS_GAIN) {
                if (transientLoss && mp != null && !isPlayingSafe()) {
                    transientLoss = false;
                    try {
                        mp.start(); setState("playing");
                        startTicks();
                        goFg(prefs().getString("np_title", ""));
                    } catch (Throwable t) { }
                }
            }
        }
    };

    private boolean isPlayingSafe() { try { return mp != null && mp.isPlaying(); } catch (Throwable t) { return false; } }

    private void requestFocus() {
        try {
            if (am == null) return;
            if (Build.VERSION.SDK_INT >= 26) {
                if (afr == null) {
                    afr = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                        .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build())
                        .setOnAudioFocusChangeListener(focusL)
                        .build();
                }
                am.requestAudioFocus(afr);
            } else {
                am.requestAudioFocus(focusL, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
            }
        } catch (Throwable t) { }
    }

    private void abandonFocus() {
        try {
            if (am == null) return;
            if (Build.VERSION.SDK_INT >= 26 && afr != null) am.abandonAudioFocusRequest(afr);
            else am.abandonAudioFocus(focusL);
        } catch (Throwable t) { }
    }

    // pause, save position, no auto-resume flag cleared (manual pause)
    private void pauseNow() {
        try {
            if (mp != null && mp.isPlaying()) {
                mp.pause(); savePos(); setState("paused");
                h.removeCallbacks(saver);
                goFg(prefs().getString("np_title", ""));
            }
        } catch (Throwable t) { }
    }

    private void applySpeed() {
        try {
            if (mp != null && Build.VERSION.SDK_INT >= 23) {
                float sp = prefs().getFloat("speed", 1.0f);
                if (sp != 1.0f) mp.setPlaybackParams(mp.getPlaybackParams().setSpeed(sp));
            }
        } catch (Throwable t) { }
    }

    private void goFg(String title) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(new NotificationChannel("pb", "Playback", NotificationManager.IMPORTANCE_LOW));
            }
            Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, "pb") : new Notification.Builder(this);
            boolean playing = isPlayingSafe();
            String npTitle = prefs().getString("np_title", "");
            String t = (title == null || title.length() == 0) ? npTitle : title;
            String rem = remainingText();
            String speed = prefs().getFloat("speed", 1.0f) != 1.0f
                ? ("  " + prefs().getFloat("speed", 1.0f) + "x") : "";
            Intent open = new Intent(this, MainActivity.class);
            PendingIntent piOpen = PendingIntent.getActivity(this, 1, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Intent pa = new Intent(this, PlaybackService.class).setAction(playing ? ACTION_PAUSE : ACTION_RESUME);
            PendingIntent piPa = PendingIntent.getService(this, 2, pa, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Intent sk = new Intent(this, PlaybackService.class).setAction(ACTION_SKIP).putExtra(SKIP, 30);
            PendingIntent piSk = PendingIntent.getService(this, 4, sk, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Intent st = new Intent(this, PlaybackService.class).setAction(ACTION_STOP);
            PendingIntent piSt = PendingIntent.getService(this, 3, st, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            String text = (playing ? "Playing" : "Paused") + (rem.length() > 0 ? " - " + rem + " left" : "") + speed;
            Notification n = b.setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle(t == null || t.length() == 0 ? "Podcasts" : t)
                .setContentText(text)
                .setOngoing(true)
                .setContentIntent(piOpen)
                .addAction(0, playing ? "Pause" : "Play", piPa)
                .addAction(0, "+30 sec", piSk)
                .addAction(0, "Stop", piSt)
                .build();
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(1, n);
            }
            fg = true;
            syncMini();
        } catch (Throwable t) { }
    }

    // remaining playback time, from the live player or the saved prefs when paused
    public static String remainingFrom(long durMs, long posMs) {
        if (durMs <= 0) return "";
        long rem = durMs - posMs;
        if (rem < 0) rem = 0;
        long s = rem / 1000;
        if (s >= 3600) return String.format("%d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60);
        return String.format("%d:%02d", s / 60, s % 60);
    }

    private String remainingText() {
        try {
            long dur = 0, pos = 0;
            if (mp != null) { dur = mp.getDuration(); pos = mp.getCurrentPosition(); }
            SharedPreferences p = prefs();
            String np = curPath != null ? curPath : p.getString("np_path", "");
            if (dur <= 0 && np != null && np.length() > 0) {
                dur = p.getLong("dur:" + np, 0);
                pos = p.getLong("pos:" + np, 0);
            }
            return remainingFrom(dur, pos);
        } catch (Throwable t) { return ""; }
    }

    // ---- floating mini-player (over other apps; needs "Display over other apps" once) ----

    private SharedPreferences appPrefs() { return Pod.prefs(this); }

    private void syncMini() {
        try {
            boolean want = appPrefs().getBoolean("miniPlayer", false);
            boolean hasLast = prefs().getString("np_title", "").length() > 0;
            if (want && (mp != null || hasLast)) {
                if (mini == null) createMini();
                if (mini != null) updateMiniText();
            } else {
                removeMini();
            }
        } catch (Throwable t) { }
    }

    private void createMini() {
        try {
            wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            float d = getResources().getDisplayMetrics().density;
            int pad = (int) (d * 9);
            mini = new android.widget.LinearLayout(this);
            mini.setOrientation(android.widget.LinearLayout.VERTICAL);
            mini.setPadding(pad, pad / 2, pad, pad / 2);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(0xdd20242b);
            bg.setCornerRadius(d * 12);
            mini.setBackground(bg);
            TextView t1 = new TextView(this);
            t1.setId(11); t1.setTextColor(0xffffffff); t1.setTextSize(12);
            t1.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            t1.setMaxLines(1); t1.setEllipsize(TextUtils.TruncateAt.END);
            t1.setMaxWidth((int) (d * 190));
            TextView t2 = new TextView(this);
            t2.setId(13); t2.setTextColor(0xffb8c0cc); t2.setTextSize(10);
            t2.setMaxLines(1); t2.setEllipsize(TextUtils.TruncateAt.END);
            t2.setMaxWidth((int) (d * 190));
            TextView t3 = new TextView(this);
            t3.setId(12); t3.setTextColor(0xffe8ecf2); t3.setTextSize(10);
            mini.addView(t1); mini.addView(t2); mini.addView(t3);
            miniParams = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                Build.VERSION.SDK_INT >= 26 ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                                            : WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT);
            miniParams.gravity = Gravity.TOP | Gravity.START;
            miniParams.x = appPrefs().getInt("miniX", 40);
            miniParams.y = appPrefs().getInt("miniY", 160);
            mini.setOnTouchListener(new View.OnTouchListener() {
                public boolean onTouch(View v, MotionEvent ev) {
                    switch (ev.getActionMasked()) {
                        case MotionEvent.ACTION_DOWN:
                            miniDownRawX = ev.getRawX(); miniDownRawY = ev.getRawY();
                            miniStartX = miniParams.x; miniStartY = miniParams.y;
                            miniDrag = false;
                            scheduleMiniLongPress();
                            return true;
                        case MotionEvent.ACTION_MOVE:
                            float dx = ev.getRawX() - miniDownRawX, dy = ev.getRawY() - miniDownRawY;
                            if (!miniDrag && (Math.abs(dx) > 12 || Math.abs(dy) > 12)) {
                                miniDrag = true;
                                cancelMiniLongPress();
                            }
                            if (miniDrag) {
                                miniParams.x = Math.max(0, miniStartX + (int) dx);
                                miniParams.y = Math.max(0, miniStartY + (int) dy);
                                try { wm.updateViewLayout(mini, miniParams); } catch (Throwable t) { }
                            }
                            return true;
                        case MotionEvent.ACTION_UP:
                        case MotionEvent.ACTION_CANCEL:
                            cancelMiniLongPress();
                            if (!miniDrag) {
                                togglePlayPause();
                            } else {
                                appPrefs().edit().putInt("miniX", miniParams.x).putInt("miniY", miniParams.y).commit();
                            }
                            return true;
                    }
                    return false;
                }
            });
            wm.addView(mini, miniParams);
        } catch (Throwable t) {
            mini = null;
        }
    }

    private void scheduleMiniLongPress() {
        cancelMiniLongPress();
        miniLongPress = new Runnable() {
            public void run() {
                appPrefs().edit().putBoolean("miniPlayer", false).commit();
                removeMini();
                try { android.widget.Toast.makeText(PlaybackService.this, "Mini-player off", android.widget.Toast.LENGTH_SHORT).show(); } catch (Throwable t) { }
            }
        };
        h.postDelayed(miniLongPress, 700);
    }

    private void cancelMiniLongPress() {
        if (miniLongPress != null) { h.removeCallbacks(miniLongPress); miniLongPress = null; }
    }

    private void togglePlayPause() {
        try {
            if (mp == null) {
                SharedPreferences sp = prefs();
                String path = sp.getString("np_path", "");
                if (path.length() == 0) return;
                startService(new Intent(this, PlaybackService.class).setAction(ACTION_PLAY)
                    .putExtra(PATH, path).putExtra(TITLE, sp.getString("np_title", "")).putExtra(FEED, sp.getString("np_feed", "")));
                return;
            }
            if (mp.isPlaying()) {
                mp.pause(); savePos(); setState("paused");
            } else {
                requestFocus();
                mp.start(); applySpeed(); setState("playing");
                startTicks();
            }
            goFg(prefs().getString("np_title", ""));
        } catch (Throwable t) { }
    }

    private void updateMiniText() {
        try {
            if (mini == null) return;
            SharedPreferences p = prefs();
            TextView t1 = (TextView) mini.findViewById(11);
            TextView t2 = (TextView) mini.findViewById(13);
            TextView t3 = (TextView) mini.findViewById(12);
            String fd = p.getString("np_feed", "");
            t1.setText(fd == null || fd.length() == 0 ? "Podcasts" : fd);
            String np = p.getString("np_title", "");
            if (np != null && fd.length() > 0 && np.startsWith(fd + " - ")) np = np.substring(fd.length() + 3);
            t2.setText(np == null || np.length() == 0 ? " " : np);
            float sp = p.getFloat("speed", 1.0f);
            String speed = sp != 1.0f ? (" " + sp + "x") : "";
            String lbl = isPlayingSafe() ? "Playing" + speed : (mp != null ? "Paused" + speed : "Paused - tap to resume");
            t3.setText(lbl + (remainingText().length() > 0 ? " \u00b7 " + remainingText() + " left" : ""));
        } catch (Throwable t) { }
    }

    private void removeMini() {
        try { if (mini != null && wm != null) wm.removeView(mini); } catch (Throwable t) { }
        mini = null;
        cancelMiniLongPress();
    }

    private void endFg() {
        try { stopForeground(true); } catch (Throwable t) { }
        fg = false;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) { stop(); stopSelf(); return START_NOT_STICKY; }
        String a = intent.getAction();
        if (ACTION_STOP.equals(a)) { stop(); prefs().edit().putBoolean("np_notifPaused", false).commit(); setState("stopped"); stopSelf(); return START_NOT_STICKY; }
        if (ACTION_PAUSE.equals(a)) {
            try { if (mp != null && mp.isPlaying()) { mp.pause(); savePos(); setState("paused"); h.removeCallbacks(saver); goFg(prefs().getString("np_title", "")); } } catch (Throwable t) { }
            return START_STICKY;
        }
        if (ACTION_RESUME.equals(a)) {
            try {
                prefs().edit().putBoolean("np_notifPaused", false).commit();
                if (mp != null && !mp.isPlaying()) {
                    requestFocus();
                    mp.start(); applySpeed(); setState("playing");
                    startTicks();
                    goFg(prefs().getString("np_title", ""));
                }
            } catch (Throwable t) { }
            return START_STICKY;
        }
        // fitness-alert pause from PodNotifListener: pause and remember it was
        // ours, so a user pause is never overridden on resume
        if (ACTION_NOTIF_PAUSE.equals(a)) {
            try {
                if (mp != null && mp.isPlaying()) {
                    mp.pause(); savePos(); setState("paused");
                    prefs().edit().putBoolean("np_notifPaused", true).commit();
                    h.removeCallbacks(saver);
                    goFg(prefs().getString("np_title", ""));
                }
            } catch (Throwable t) { }
            return START_STICKY;
        }
        if (ACTION_NOTIF_RESUME.equals(a)) {
            try {
                SharedPreferences p = prefs();
                boolean wasAuto = p.getBoolean("np_notifPaused", false);
                p.edit().putBoolean("np_notifPaused", false).commit();
                if (wasAuto && mp != null && !mp.isPlaying()) {
                    requestFocus();
                    mp.start(); applySpeed(); setState("playing");
                    startTicks();
                    goFg(p.getString("np_title", ""));
                }
            } catch (Throwable t) { }
            return START_STICKY;
        }
        if (ACTION_SKIP.equals(a)) {
            try {
                if (mp != null) {
                    int sec = intent.getIntExtra(SKIP, 30);
                    int dur = mp.getDuration();
                    int target = mp.getCurrentPosition() + sec * 1000;
                    if (target < 0) target = 0;
                    if (dur > 0 && target > dur - 500) target = dur - 500;
                    mp.seekTo(target);
                    savePos();
                    goFg(prefs().getString("np_title", ""));
                }
            } catch (Throwable t) { }
            return START_STICKY;
        }
        if (ACTION_SPEED.equals(a)) {
            try {
                float sp = intent.getFloatExtra(SPEEDV, 1.0f);
                prefs().edit().putFloat("speed", sp).commit();
                if (mp != null && Build.VERSION.SDK_INT >= 23) {
                    mp.setPlaybackParams(mp.getPlaybackParams().setSpeed(sp));
                }
                goFg(prefs().getString("np_title", ""));
            } catch (Throwable t) { }
            return START_STICKY;
        }
        if (ACTION_SLEEP.equals(a)) {
            h.removeCallbacks(sleeper);
            int mins = intent.getIntExtra(SLEEP, 0);
            if (mins > 0 && isPlayingSafe()) {
                h.postDelayed(sleeper, mins * 60L * 1000L);
            }
            return START_STICKY;
        }
        if (ACTION_MINI.equals(a)) { syncMini(); return START_STICKY; }
        if (ACTION_RESTORE.equals(a)) { restoreSession(); return START_STICKY; }
        if (ACTION_PLAY.equals(a)) {
            String path = intent.getStringExtra(PATH);
            String title = intent.getStringExtra(TITLE);
            String feed = intent.getStringExtra(FEED);
            if (path == null) { stopSelf(); return START_NOT_STICKY; }
            stop();
            prefs().edit().putBoolean("np_notifPaused", false).commit();
            try {
                mp = new MediaPlayer();
                mp.setAudioStreamType(AudioManager.STREAM_MUSIC);
                mp.setDataSource(path);
                mp.prepare();
                SharedPreferences p = prefs();
                long saved = p.getLong("pos:" + path, 0);
                if (saved > 1000 && saved < mp.getDuration() - 2000) mp.seekTo((int) saved);
                p.edit().putLong("dur:" + path, mp.getDuration()).commit();
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "JMarronePods");
                wl.acquire();
                curPath = path;
                String keepFeed = feed == null || feed.length() == 0 ? p.getString("np_feed", "") : feed;
                p.edit().putString("np_path", path).putString("np_title", title == null ? "" : title).putString("np_feed", keepFeed).putString("np_state", "playing").commit();
                mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                    public void onCompletion(MediaPlayer m) {
                        try { prefs().edit().putLong("pos:" + curPath, 0).putString("np_state", "stopped").putBoolean("done:" + curPath, true).commit(); } catch (Throwable t) { }
                        removeMini();
                        h.removeCallbacks(saver); h.removeCallbacks(tick); h.removeCallbacks(sleeper); h.removeCallbacks(miniTick);
                        abandonFocus();
                        try { if (mp != null) { mp.release(); } } catch (Throwable t) { }
                        mp = null;
                        try { if (wl != null && wl.isHeld()) wl.release(); } catch (Throwable t) { }
                        wl = null;
                        endFg();
                        stopSelf();
                    }
                });
                requestFocus();
                mp.start();
                applySpeed();
                goFg(title);
                startTicks();
            } catch (Throwable t) {
                stop(); stopSelf();
            }
            return START_STICKY;
        }
        return START_NOT_STICKY;
    }

    private void startTicks() {
        h.removeCallbacks(saver); h.postDelayed(saver, 5000);
        h.removeCallbacks(tick); h.postDelayed(tick, 1000);
        h.removeCallbacks(miniTick); h.postDelayed(miniTick, 1000);
    }

    // explicit Stop (notification button, app menu): forget the session so nothing restores
    private void clearNowPlaying() {
        try { prefs().edit().remove("np_path").remove("np_title").remove("np_feed").putString("np_state", "stopped").commit(); } catch (Throwable t) { }
    }

    // app reopened after the system killed the service: come back on the same episode
    // at the same timepoint, playing again if it was playing, paused if it was paused
    private void restoreSession() {
        SharedPreferences p = prefs();
        String path = p.getString("np_path", "");
        String state = p.getString("np_state", "stopped");
        if (path.length() == 0 || "stopped".equals(state)) return;
        if (mp != null) return;
        try {
            if (!new java.io.File(path).exists()) { clearNowPlaying(); stopSelf(); return; }
            mp = new MediaPlayer();
            mp.setAudioStreamType(AudioManager.STREAM_MUSIC);
            mp.setDataSource(path);
            mp.prepare();
            long saved = p.getLong("pos:" + path, 0);
            if (saved > 1000 && saved < mp.getDuration() - 2000) mp.seekTo((int) saved);
            curPath = path;
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "JMarronePods");
            wl.acquire();
            mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                public void onCompletion(MediaPlayer m) {
                    try { prefs().edit().putLong("pos:" + curPath, 0).putString("np_state", "stopped").putBoolean("done:" + curPath, true).commit(); } catch (Throwable t) { }
                    removeMini();
                    h.removeCallbacks(saver); h.removeCallbacks(tick); h.removeCallbacks(sleeper); h.removeCallbacks(miniTick);
                    abandonFocus();
                    try { if (mp != null) { mp.release(); } } catch (Throwable t) { }
                    mp = null;
                    try { if (wl != null && wl.isHeld()) wl.release(); } catch (Throwable t) { }
                    wl = null;
                    endFg();
                    stopSelf();
                }
            });
            if ("playing".equals(state)) {
                requestFocus();
                mp.start();
                applySpeed();
            }
            goFg(p.getString("np_title", ""));
            startTicks();
            syncMini();
        } catch (Throwable t) {
            stop(); stopSelf();
        }
    }

    private SharedPreferences prefs() { return getSharedPreferences(PREFS, MODE_PRIVATE); }

    private void savePos() {
        try { if (mp != null && curPath != null) prefs().edit().putLong("pos:" + curPath, mp.getCurrentPosition()).commit(); } catch (Throwable t) { }
    }

    private void setState(String s) {
        try { prefs().edit().putString("np_state", s).commit(); } catch (Throwable t) { }
    }

    private void stop() {
        savePos();
        h.removeCallbacks(saver); h.removeCallbacks(tick); h.removeCallbacks(sleeper); h.removeCallbacks(miniTick);
        abandonFocus();
        try { if (mp != null) { if (mp.isPlaying()) mp.stop(); mp.release(); } } catch (Throwable t) { }
        mp = null;
        try { if (wl != null && wl.isHeld()) wl.release(); } catch (Throwable t) { }
        wl = null;
        endFg();
        removeMini();
    }
}
