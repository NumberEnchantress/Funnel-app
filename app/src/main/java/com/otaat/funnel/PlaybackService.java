package com.otaat.funnel;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.Icon;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONObject;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Background play: while a video is open, a media notification (and the lock screen) shows what is playing,
 * with back 10 s / play-pause / forward 10 s / sleep timer, and Android keeps the app alive with the screen off or in
 * another app. The video itself stays in the WebView; every button is passed on to MainActivity.
 */
public class PlaybackService extends Service {
    static final String ACTION_UPDATE = "com.otaat.funnel.playback.UPDATE";
    static final String ACTION_PLAY = "com.otaat.funnel.playback.PLAY";
    static final String ACTION_PAUSE = "com.otaat.funnel.playback.PAUSE";
    static final String ACTION_BACK = "com.otaat.funnel.playback.BACK";
    static final String ACTION_FORWARD = "com.otaat.funnel.playback.FORWARD";
    static final String ACTION_CLOSE = "com.otaat.funnel.playback.CLOSE";
    static final String ACTION_SLEEP = "com.otaat.funnel.playback.SLEEP";

    private static final String CHANNEL = "playback";
    private static final int NOTIFICATION_ID = 7;
    private static final int SEEK_SECONDS = 10;
    private static final String CUSTOM_BACK = "back10", CUSTOM_FORWARD = "forward10", CUSTOM_SLEEP = "sleep";
    /** The sleep timer's steps, in minutes; each tap on the moon goes to the next (after the last: off). */
    static final int[] SLEEP_MINUTES = {15, 30, 60};

    /** The running service, if any (one process, main thread only). */
    private static PlaybackService running;
    /** The newest state from the page, kept for a service that is just starting. */
    private static JSONObject latest = new JSONObject();

    private MediaSession session;
    private String artVideo = "";
    private Bitmap art;
    private boolean foreground;
    private boolean everForeground;
    /** Sleep timer: the step chosen (-1: off) and when it ends (elapsedRealtime). */
    private int sleepStep = -1;
    private long sleepAt;
    private final Runnable sleepTick = this::sleepTick;

    // ------------------------------------------------------------------ called by MainActivity

    /** The page's newest media state. Starts the service if a video is playing (only call this while visible). */
    static void update(Context c, JSONObject state, boolean mayStart) {
        latest = state == null ? new JSONObject() : state;
        if (running != null) {
            running.apply();
        } else if (mayStart && latest.optBoolean("watch") && latest.optBoolean("playing")) {
            Intent i = new Intent(c, PlaybackService.class).setAction(ACTION_UPDATE);
            try {
                c.startForegroundService(i);
            } catch (RuntimeException e) { // not allowed from the background on this Android version
                Log.w(App.TAG, "background play not started", e);
            }
        }
    }

    static void stop() {
        if (running != null) running.shutDown();
    }

    static boolean isRunning() {
        return running != null;
    }

    // ------------------------------------------------------------------ service

    @Override
    public void onCreate() {
        super.onCreate();
        running = this;
        NotificationManager nm = getSystemService(NotificationManager.class);
        NotificationChannel ch = new NotificationChannel(CHANNEL, "Playing video", NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("What's playing, with play, pause and skip");
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);

        session = new MediaSession(this, "Funnel");
        session.setCallback(new MediaSession.Callback() {
            @Override
            public void onPlay() {
                send("play", 0);
            }

            @Override
            public void onPause() {
                send("pause", 0);
            }

            @Override
            public void onFastForward() {
                send("seek", SEEK_SECONDS);
            }

            @Override
            public void onRewind() {
                send("seek", -SEEK_SECONDS);
            }

            /** The ten-second buttons in Android's media controls (shade, lock screen). */
            @Override
            public void onCustomAction(String action, Bundle extras) {
                if (CUSTOM_BACK.equals(action)) send("seek", -SEEK_SECONDS);
                else if (CUSTOM_FORWARD.equals(action)) send("seek", SEEK_SECONDS);
                else if (CUSTOM_SLEEP.equals(action)) nextSleepStep();
            }

            @Override
            public void onSkipToNext() {
                send("seek", SEEK_SECONDS);
            }

            @Override
            public void onSkipToPrevious() {
                send("seek", -SEEK_SECONDS);
            }

            @Override
            public void onSeekTo(long pos) {
                long now = latest.optLong("position") * 1000;
                send("seek", (int) ((pos - now) / 1000));
            }

            @Override
            public void onStop() {
                send("pause", 0);
                shutDown();
            }
        });
        Intent open = new Intent(this, MainActivity.class).setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        session.setSessionActivity(PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE));
        session.setActive(true);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String a = intent == null ? ACTION_UPDATE : String.valueOf(intent.getAction());
        // Every start must reach startForeground quickly, whatever the action.
        apply();
        switch (a) {
            case ACTION_PLAY:
                send("play", 0);
                break;
            case ACTION_PAUSE:
                send("pause", 0);
                break;
            case ACTION_BACK:
                send("seek", -SEEK_SECONDS);
                break;
            case ACTION_FORWARD:
                send("seek", SEEK_SECONDS);
                break;
            case ACTION_CLOSE:
                send("pause", 0);
                shutDown();
                break;
            case ACTION_SLEEP:
                nextSleepStep();
                break;
            default:
                break;
        }
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // Swiped away from Recents: the video goes with it.
        shutDown();
    }

    @Override
    public void onDestroy() {
        if (running == this) running = null;
        if (session != null) {
            session.setActive(false);
            session.release();
        }
        super.onDestroy();
    }

    private void shutDown() {
        App.get().main.removeCallbacks(sleepTick);
        sleepStep = -1;
        stopForeground(STOP_FOREGROUND_REMOVE);
        // While paused the notification is detached from the service, and stopForeground leaves it up.
        getSystemService(NotificationManager.class).cancel(NOTIFICATION_ID);
        foreground = false;
        stopSelf();
        if (running == this) {
            running = null;
            // The page no longer needs to be kept awake out of sight.
            MainActivity m = App.get().youtube;
            if (m != null) m.playbackStopped();
        }
    }

    /** Pass a button on to the page. */
    private void send(String action, int by) {
        MainActivity m = App.get().youtube;
        if (m != null) m.mediaCommand(action, by);
    }

    // ------------------------------------------------------------------ sleep timer

    /** Off → 15 → 30 → 60 minutes → off, each counted from the tap. */
    private void nextSleepStep() {
        sleepStep = sleepStep + 1 >= SLEEP_MINUTES.length ? -1 : sleepStep + 1;
        App.get().main.removeCallbacks(sleepTick);
        if (sleepStep >= 0) {
            sleepAt = SystemClock.elapsedRealtime() + SLEEP_MINUTES[sleepStep] * 60_000L;
            App.get().main.postDelayed(sleepTick, 1000);
        }
        apply();
    }

    /** Minutes left, rounded up (0 when the timer is off). */
    private long sleepMinutesLeft() {
        if (sleepStep < 0) return 0;
        return Math.max(1, (sleepAt - SystemClock.elapsedRealtime() + 59_999) / 60_000);
    }

    /** Once a minute while the timer runs (the notification shows what's left); at the end the video stops. */
    private void sleepTick() {
        if (sleepStep < 0 || running != this) return;
        long left = sleepAt - SystemClock.elapsedRealtime();
        if (left <= 0) {
            Log.i(App.TAG, "sleep timer: stopping the video");
            send("pause", 0);
            shutDown();
            return;
        }
        apply();
        // The next whole minute, so "12 min" turns into "11 min" on time.
        long next = left % 60_000;
        App.get().main.postDelayed(sleepTick, next == 0 ? 60_000 : next);
    }

    /** The notification's second line: the channel, and the time left when the sleep timer runs. */
    private String subtitle(String base) {
        if (sleepStep < 0) return base;
        String t = "stops in " + sleepMinutesLeft() + " min";
        return base.isEmpty() ? t : base + " · " + t;
    }

    private String sleepLabel() {
        return sleepStep < 0 ? "Sleep timer" : "Sleep timer: " + sleepMinutesLeft() + " min left (tap for more or off)";
    }

    // ------------------------------------------------------------------ notification

    private void apply() {
        JSONObject s = latest;
        if (!s.optBoolean("watch")) {
            shutDown();
            return;
        }
        boolean playing = s.optBoolean("playing");
        String title = s.optString("title", "");
        String channel = s.optString("channel", "");
        long duration = s.optLong("duration") * 1000;
        long position = s.optLong("position") * 1000;
        String video = s.optString("videoId", "");
        if (!video.equals(artVideo)) {
            artVideo = video;
            art = null;
            if (!video.isEmpty()) loadArt(video);
        }

        MediaMetadata.Builder md = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title.isEmpty() ? "YouTube" : title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, channel)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, duration);
        if (art != null) md.putBitmap(MediaMetadata.METADATA_KEY_ART, art);
        session.setMetadata(md.build());
        long actions = PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                | PlaybackState.ACTION_STOP | PlaybackState.ACTION_REWIND | PlaybackState.ACTION_FAST_FORWARD;
        if (!s.optBoolean("ad")) actions |= PlaybackState.ACTION_SEEK_TO;
        // Not "skip to next / previous": Android draws those as track buttons. Ten seconds back and on.
        session.setPlaybackState(new PlaybackState.Builder()
                .setActions(actions)
                .addCustomAction(new PlaybackState.CustomAction.Builder(CUSTOM_BACK, "Back 10 seconds", R.drawable.ic_replay_10).build())
                .addCustomAction(new PlaybackState.CustomAction.Builder(CUSTOM_FORWARD, "Forward 10 seconds", R.drawable.ic_forward_10).build())
                .addCustomAction(new PlaybackState.CustomAction.Builder(CUSTOM_SLEEP, sleepLabel(), R.drawable.ic_sleep).build())
                .setState(playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED, position, playing ? 1f : 0f,
                        SystemClock.elapsedRealtime())
                .build());

        Notification.Builder n = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_play)
                .setContentTitle(title.isEmpty() ? "YouTube" : title)
                .setContentText(subtitle(s.optBoolean("ad") ? "Ad" : channel))
                .setContentIntent(session.getController().getSessionActivity())
                .setDeleteIntent(action(ACTION_CLOSE, 5))
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_TRANSPORT)
                .addAction(new Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_replay_10), "Back 10 seconds", action(ACTION_BACK, 1)).build())
                .addAction(playing
                        ? new Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_pause), "Pause", action(ACTION_PAUSE, 2)).build()
                        : new Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_play), "Play", action(ACTION_PLAY, 3)).build())
                .addAction(new Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_forward_10), "Forward 10 seconds", action(ACTION_FORWARD, 4)).build())
                .addAction(new Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_sleep),
                        sleepStep < 0 ? "Sleep timer" : sleepMinutesLeft() + " min", action(ACTION_SLEEP, 6)).build())
                .setStyle(new Notification.MediaStyle().setMediaSession(session.getSessionToken()).setShowActionsInCompactView(0, 1, 2));
        if (art != null) n.setLargeIcon(art);
        // Ongoing (can't be swiped away) only while playing; paused, it can be dismissed, which stops it.
        n.setOngoing(playing);
        Notification notification = n.build();

        // The first update always goes to the foreground (Android requires it of a service started that way).
        if (playing || !everForeground) {
            try {
                if (Build.VERSION.SDK_INT >= 29) {
                    startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
                } else {
                    startForeground(NOTIFICATION_ID, notification);
                }
                foreground = true;
                everForeground = true;
                if (!playing) {
                    stopForeground(STOP_FOREGROUND_DETACH);
                    foreground = false;
                }
            } catch (RuntimeException e) { // e.g. not allowed from the background on this Android version
                Log.w(App.TAG, "startForeground refused", e);
                getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, notification);
            }
        } else {
            if (foreground) {
                stopForeground(STOP_FOREGROUND_DETACH);
                foreground = false;
            }
            getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, notification);
        }
    }

    private PendingIntent action(String a, int code) {
        Intent i = new Intent(this, PlaybackService.class).setAction(a);
        return PendingIntent.getService(this, code, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    /** The video's thumbnail for the notification and lock screen, from YouTube's own image server. */
    private void loadArt(String video) {
        if (!video.matches("[A-Za-z0-9_-]{11}")) return;
        App.get().io.execute(() -> {
            Bitmap b = null;
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL("https://i.ytimg.com/vi/" + video + "/mqdefault.jpg").openConnection();
                c.setConnectTimeout(8000);
                c.setReadTimeout(8000);
                try (InputStream in = c.getInputStream()) {
                    b = BitmapFactory.decodeStream(in);
                }
            } catch (Exception e) {
                Log.i(App.TAG, "no thumbnail for the notification: " + e);
            } finally {
                if (c != null) c.disconnect();
            }
            Bitmap got = b;
            App.get().main.post(() -> {
                if (running == this && video.equals(artVideo) && got != null) {
                    art = got;
                    apply();
                }
            });
        });
    }
}
