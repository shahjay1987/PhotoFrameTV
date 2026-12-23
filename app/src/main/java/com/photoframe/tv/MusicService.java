package com.photoframe.tv;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.MediaPlayer;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Foreground background music player for Photo Frame Android TV.
 * Streams audio directly from the Photo Frame server so music continues seamlessly
 * when the screensaver (PhotoDream) or MainActivity closes, with smooth equal-power
 * crossfading between songs.
 */
public class MusicService extends Service {
    private static final String CHANNEL_ID = "photoframe_music";
    private static final int NOTIF_ID = 4107;

    private static final String ACTION_START = "com.photoframe.tv.music.START";
    private static final String ACTION_PLAY_PAUSE = "com.photoframe.tv.music.PLAY_PAUSE";
    private static final String ACTION_PREV = "com.photoframe.tv.music.PREV";
    private static final String ACTION_NEXT = "com.photoframe.tv.music.NEXT";
    private static final String ACTION_STOP = "com.photoframe.tv.music.STOP";

    private static final long POLL_INTERVAL_MS = 1500L;
    private static final long REPORT_INTERVAL_MS = 2000L;

    // Crossfade timings
    private static final long AUTO_CROSSFADE_MS = 4000L;
    private static final long MANUAL_CROSSFADE_MS = 1200L;
    private static final long PRELOAD_BEFORE_END_MS = 8500L;
    private static final long MIN_TRACK_FOR_CROSSFADE_MS = 12000L;
    private static final long FADE_STEP_MS = 50L;

    // In-process state handoff avoids Intent/Binder size limits on large queues
    private static volatile MusicService instance;
    private static volatile boolean currentlyPlaying = false;
    private static volatile long currentPositionMs = 0L;
    private static volatile long currentDurationMs = 0L;
    private static volatile String pendingStateJson = null;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService net = Executors.newSingleThreadExecutor();

    private MediaPlayer player;
    private MediaPlayer nextPlayer;
    private MediaPlayer fadingOutPlayer;
    private MediaSession mediaSession;
    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private boolean hasAudioFocus = false;
    private float duckFactor = 1.0f;

    private boolean isPrepared = false;
    private boolean isPreparing = false;
    private boolean nextIsPrepared = false;
    private boolean nextIsPreparing = false;
    private boolean pendingFadeInOnPrepare = false;
    private boolean destroyed = false;

    // Active crossfade loop state
    private boolean fadeActive = false;
    private long fadeStartMs = 0L;
    private long fadeDurationMs = AUTO_CROSSFADE_MS;

    private int tv = 1;
    private String baseUrl = "";

    private String loadedKey = "";
    private String currentTrackId = "";
    private String currentTitle = "Photo Frame Music";
    private String currentArtist = "";
    private String currentAlbum = "";
    private String repeatMode = "all";
    private int queueIndex = -1;
    private int queueLength = 0;
    private int playVersion = 0;
    private int lastSeekVersion = -1;
    private boolean wantPlaying = false;
    private boolean initialRestorePending = true;
    private long pendingSeekMs = -1L;
    private int consecutiveErrors = 0;
    private String lastScrobbleKey = "";
    private long lastReportMs = 0L;
    private long localActionHoldUntilMs = 0L;
    private int lastAppliedVolPct = -1;
    private int lastAppliedMuted = -1;
    private int lastSeenHwPct = -1;

    // Preloaded next-track metadata for seamless auto-crossfade
    private String nextTrackId = "";
    private int nextTrackIndex = -1;
    private String nextTrackTitle = "";
    private String nextTrackArtist = "";
    private String nextTrackAlbum = "";
    private long nextTrackDurationMs = 0L;
    private String preloadedTrackId = "";
    private int preloadedTrackIndex = -1;

    // Tracks a promoted nextPlayer so the server's `next` response adopts playVersion without reload
    private String adoptedTrackId = "";
    private int adoptedQueueIndex = -1;
    private long adoptedExpectedUntilMs = 0L;

    private final AudioManager.OnAudioFocusChangeListener focusListener = focusChange -> {
        if (destroyed) return;
        if (focusChange == AudioManager.AUDIOFOCUS_GAIN) {
            hasAudioFocus = true;
            duckFactor = 1.0f;
            if (!fadeActive && player != null) {
                setPlayerGain(player, 1.0f);
            }
        } else if (focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
            duckFactor = 0.25f;
            if (!fadeActive && player != null) {
                setPlayerGain(player, 1.0f);
            }
        } else if (focusChange == AudioManager.AUDIOFOCUS_LOSS
                || focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            // Pause cleanly when another app (e.g. YouTube, Netflix) takes audio focus
            hasAudioFocus = false;
            duckFactor = 1.0f;
            if (wantPlaying || (player != null && isPlayerPlayingSafe(player))) {
                pauseFromLocalAction();
            }
        }
    };

    private final Runnable fadeRunnable = new Runnable() {
        @Override
        public void run() {
            if (destroyed || !fadeActive) return;
            long elapsed = System.currentTimeMillis() - fadeStartMs;
            float t = fadeDurationMs > 0 ? Math.min(1.0f, Math.max(0.0f, (float) elapsed / fadeDurationMs)) : 1.0f;
            // Equal-power curve avoids volume dip in the middle of the transition
            float inGain = (float) Math.sin(t * (Math.PI * 0.5));
            float outGain = (float) Math.cos(t * (Math.PI * 0.5));

            if (fadingOutPlayer != null) {
                setPlayerGain(fadingOutPlayer, outGain);
            }
            if (player != null && isPrepared) {
                setPlayerGain(player, inGain);
            }

            if (t >= 1.0f) {
                fadeActive = false;
                releaseFadingOutPlayer();
                if (player != null && isPrepared) {
                    setPlayerGain(player, 1.0f);
                }
            } else {
                main.postDelayed(this, FADE_STEP_MS);
            }
        }
    };

    private final Runnable tickRunnable = new Runnable() {
        @Override
        public void run() {
            if (destroyed) return;
            if (player != null && isPrepared) {
                try {
                    currentPositionMs = Math.max(0L, player.getCurrentPosition());
                    long dur = player.getDuration();
                    if (dur > 0) currentDurationMs = dur;
                    currentlyPlaying = player.isPlaying();
                } catch (Exception ignored) {
                }
            } else {
                currentlyPlaying = false;
            }

            // Preload next track and trigger equal-power auto-crossfade near song end
            maybePreloadOrCrossfadeNext();

            // Scrobble once per track after min(240s, 50% duration)
            if (currentlyPlaying && currentTrackId.length() > 0 && currentDurationMs > 0) {
                String scKey = currentTrackId + ":" + playVersion;
                long thresholdMs = Math.min(240000L, currentDurationMs / 2L);
                if (!scKey.equals(lastScrobbleKey) && currentPositionMs >= thresholdMs) {
                    lastScrobbleKey = scKey;
                    postScrobbleAsync(currentTrackId);
                }
            }

            // Mirror physical TV remote volume changes back to Phone Remote
            int hwPct = Web.getMusicVolume(MusicService.this);
            if (hwPct >= 0 && hwPct <= 100) {
                if (lastSeenHwPct == -1) {
                    lastSeenHwPct = hwPct;
                } else if (hwPct != lastSeenHwPct) {
                    lastSeenHwPct = hwPct;
                    lastAppliedVolPct = hwPct;
                    lastAppliedMuted = hwPct == 0 ? 1 : 0;
                    postVolumeReportAsync(hwPct / 100.0, hwPct == 0);
                }
            }

            long now = System.currentTimeMillis();
            if (currentlyPlaying && now - lastReportMs >= REPORT_INTERVAL_MS) {
                reportStateAsync(false);
            }

            updateMediaSessionState();
            main.postDelayed(this, 250L);
        }
    };

    private final Runnable pollRunnable = new Runnable() {
        @Override
        public void run() {
            if (destroyed) return;
            pollServerStateAsync();
            main.postDelayed(this, POLL_INTERVAL_MS);
        }
    };

    public static boolean isRunning() {
        return instance != null && !instance.destroyed;
    }

    public static boolean isPlayingNow() {
        return currentlyPlaying && instance != null && !instance.destroyed;
    }

    public static long getCurrentPositionMs() {
        return Math.max(0L, currentPositionMs);
    }

    public static void syncFromBridge(Context c, int tvNum, String json) {
        if (json == null || json.isEmpty()) return;
        boolean incomingPlaying = false;
        try {
            JSONObject obj = new JSONObject(json);
            incomingPlaying = obj.optBoolean("isPlaying", false);
        } catch (Exception ignored) {
        }

        MusicService svc = instance;
        if (svc != null && !svc.destroyed) {
            svc.tv = clampTv(tvNum);
            svc.main.post(() -> svc.applyStateJson(json, false));
            return;
        }

        // Never spin up a background foreground service on idle/paused startup
        if (!incomingPlaying) {
            return;
        }

        pendingStateJson = json;
        Intent intent = new Intent(c.getApplicationContext(), MusicService.class);
        intent.setAction(ACTION_START);
        intent.putExtra("tv", clampTv(tvNum));
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                c.getApplicationContext().startForegroundService(intent);
            } else {
                c.getApplicationContext().startService(intent);
            }
        } catch (Exception ignored) {
        }
    }

    public static void stopService(Context c) {
        MusicService svc = instance;
        if (svc != null && !svc.destroyed) {
            svc.main.post(svc::stopAndExit);
        } else {
            currentlyPlaying = false;
            pendingStateJson = null;
            try {
                c.getApplicationContext().stopService(new Intent(c.getApplicationContext(), MusicService.class));
            } catch (Exception ignored) {
            }
        }
    }

    private static int clampTv(int tvNum) {
        return Math.max(1, Math.min(8, tvNum));
    }

    private static String extractBaseUrl(String rawUrl) {
        try {
            URI u = URI.create(rawUrl);
            if (u.getScheme() != null && u.getRawAuthority() != null) {
                return u.getScheme() + "://" + u.getRawAuthority();
            }
        } catch (Exception ignored) {
        }
        return rawUrl.replaceAll("/+$", "");
    }

    private static int extractTvFromUrl(String rawUrl) {
        try {
            String query = URI.create(rawUrl).getRawQuery();
            if (query != null) {
                for (String part : query.split("&")) {
                    if (part.startsWith("tv=")) {
                        return clampTv(Integer.parseInt(part.substring(3)));
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return 1;
    }

    private void setPlayerGain(MediaPlayer mp, float gain) {
        if (mp == null) return;
        float g = Math.max(0.0f, Math.min(1.0f, gain * duckFactor));
        try {
            mp.setVolume(g, g);
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        destroyed = false;
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        baseUrl = extractBaseUrl(Config.URL);
        tv = extractTvFromUrl(Config.URL);

        createNotificationChannel();
        initMediaSession();
        startInForeground(buildNotification());

        main.postDelayed(tickRunnable, 250L);
        main.postDelayed(pollRunnable, POLL_INTERVAL_MS);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null) {
            if (intent.hasExtra("tv")) {
                tv = clampTv(intent.getIntExtra("tv", tv));
            }
            String action = intent.getAction();
            if (ACTION_STOP.equals(action)) {
                stopAndExit();
                return START_NOT_STICKY;
            } else if (ACTION_PLAY_PAUSE.equals(action)) {
                togglePlayPauseFromLocalAction();
                return START_STICKY;
            } else if (ACTION_NEXT.equals(action)) {
                sendControlFromLocalAction("next");
                return START_STICKY;
            } else if (ACTION_PREV.equals(action)) {
                sendControlFromLocalAction("prev");
                return START_STICKY;
            }
        }

        String pending = pendingStateJson;
        pendingStateJson = null;
        if (pending != null) {
            applyStateJson(pending, false);
        } else {
            pollServerStateAsync();
        }
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID,
                    "Photo Frame Music",
                    NotificationManager.IMPORTANCE_LOW
            );
            ch.setShowBadge(false);
            ch.setSound(null, null);
            nm.createNotificationChannel(ch);
        }
    }

    private void startInForeground(Notification notif) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } else {
            startForeground(NOTIF_ID, notif);
        }
    }

    private void initMediaSession() {
        mediaSession = new MediaSession(this, "PhotoFrameMusic");
        mediaSession.setCallback(new MediaSession.Callback() {
            @Override
            public void onPlay() {
                playFromLocalAction();
            }

            @Override
            public void onPause() {
                pauseFromLocalAction();
            }

            @Override
            public void onStop() {
                stopAndExit();
            }

            @Override
            public void onSkipToNext() {
                sendControlFromLocalAction("next");
            }

            @Override
            public void onSkipToPrevious() {
                sendControlFromLocalAction("prev");
            }

            @Override
            public void onSeekTo(long pos) {
                seekLocalAndReport(Math.max(0L, pos));
            }
        });
        mediaSession.setActive(true);
        updateMediaSessionState();
    }

    private void updateMediaSessionMetadata() {
        if (mediaSession == null) return;
        MediaMetadata.Builder mb = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, currentTitle)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, currentArtist)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, currentAlbum);
        if (currentDurationMs > 0) {
            mb.putLong(MediaMetadata.METADATA_KEY_DURATION, currentDurationMs);
        }
        mediaSession.setMetadata(mb.build());
    }

    private void updateMediaSessionState() {
        if (mediaSession == null) return;
        long actions = PlaybackState.ACTION_PLAY
                | PlaybackState.ACTION_PAUSE
                | PlaybackState.ACTION_PLAY_PAUSE
                | PlaybackState.ACTION_STOP
                | PlaybackState.ACTION_SKIP_TO_NEXT
                | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                | PlaybackState.ACTION_SEEK_TO;
        int state = isPreparing
                ? PlaybackState.STATE_BUFFERING
                : (currentlyPlaying ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED);
        PlaybackState ps = new PlaybackState.Builder()
                .setActions(actions)
                .setState(state, Math.max(0L, currentPositionMs), currentlyPlaying ? 1.0f : 0.0f)
                .build();
        mediaSession.setPlaybackState(ps);
    }

    private PendingIntent serviceActionIntent(String action, int reqCode) {
        Intent i = new Intent(this, MusicService.class);
        i.setAction(action);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        return PendingIntent.getService(this, reqCode, i, flags);
    }

    private Notification buildNotification() {
        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int openFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            openFlags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent contentPi = PendingIntent.getActivity(this, 10, openIntent, openFlags);

        int playPauseIcon = wantPlaying
                ? android.R.drawable.ic_media_pause
                : android.R.drawable.ic_media_play;
        String playPauseLabel = wantPlaying ? "Pause" : "Play";

        Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);

        String subtitle = currentArtist;
        if (!currentAlbum.isEmpty()) {
            subtitle = subtitle.isEmpty() ? currentAlbum : (subtitle + " · " + currentAlbum);
        }
        if (subtitle.isEmpty()) subtitle = "Photo Frame TV";

        b.setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle(currentTitle)
                .setContentText(subtitle)
                .setContentIntent(contentPi)
                .setOngoing(wantPlaying)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .addAction(android.R.drawable.ic_media_previous, "Previous", serviceActionIntent(ACTION_PREV, 1))
                .addAction(playPauseIcon, playPauseLabel, serviceActionIntent(ACTION_PLAY_PAUSE, 2))
                .addAction(android.R.drawable.ic_media_next, "Next", serviceActionIntent(ACTION_NEXT, 3))
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", serviceActionIntent(ACTION_STOP, 4));

        Notification.MediaStyle style = new Notification.MediaStyle()
                .setShowActionsInCompactView(0, 1, 2);
        if (mediaSession != null) {
            style.setMediaSession(mediaSession.getSessionToken());
        }
        b.setStyle(style);
        return b.build();
    }

    private void refreshNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null && !destroyed) {
            nm.notify(NOTIF_ID, buildNotification());
        }
    }

    private boolean requestAudioFocus() {
        if (audioManager == null) return true;
        if (hasAudioFocus) return true;
        int res;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (focusRequest == null) {
                AudioAttributes attrs = new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build();
                focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                        .setAudioAttributes(attrs)
                        .setOnAudioFocusChangeListener(focusListener, main)
                        .build();
            }
            res = audioManager.requestAudioFocus(focusRequest);
        } else {
            //noinspection deprecation
            res = audioManager.requestAudioFocus(
                    focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
        }
        hasAudioFocus = (res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED);
        return hasAudioFocus;
    }

    private void abandonAudioFocus() {
        if (audioManager == null || !hasAudioFocus) return;
        hasAudioFocus = false;
        duckFactor = 1.0f;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (focusRequest != null) {
                audioManager.abandonAudioFocusRequest(focusRequest);
            }
        } else {
            //noinspection deprecation
            audioManager.abandonAudioFocus(focusListener);
        }
    }

    private boolean isPlayerPlayingSafe(MediaPlayer mp) {
        try {
            return mp != null && mp.isPlaying();
        } catch (Exception e) {
            return false;
        }
    }

    private MediaPlayer createConfiguredPlayer() {
        MediaPlayer mp = new MediaPlayer();
        mp.setWakeMode(getApplicationContext(), PowerManager.PARTIAL_WAKE_LOCK);
        mp.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build());
        return mp;
    }

    private void attachActiveListeners(MediaPlayer mp) {
        mp.setOnPreparedListener(ready -> {
            if (destroyed || player != ready) return;
            isPreparing = false;
            isPrepared = true;
            consecutiveErrors = 0;
            int dur = ready.getDuration();
            if (dur > 0) currentDurationMs = dur;

            if (pendingSeekMs > 0) {
                int target = (int) Math.min(pendingSeekMs, currentDurationMs > 0 ? currentDurationMs : pendingSeekMs);
                pendingSeekMs = -1L;
                try {
                    ready.seekTo(target);
                    currentPositionMs = target;
                } catch (Exception ignored) {
                }
            }

            if (wantPlaying) {
                if (requestAudioFocus()) {
                    try {
                        if (pendingFadeInOnPrepare && fadingOutPlayer != null) {
                            pendingFadeInOnPrepare = false;
                            setPlayerGain(ready, 0.0f);
                            ready.start();
                            currentlyPlaying = true;
                            startCrossfadeLoop(MANUAL_CROSSFADE_MS);
                        } else {
                            pendingFadeInOnPrepare = false;
                            setPlayerGain(ready, 1.0f);
                            ready.start();
                            currentlyPlaying = true;
                        }
                    } catch (Exception ignored) {
                    }
                } else {
                    pendingFadeInOnPrepare = false;
                    wantPlaying = false;
                    currentlyPlaying = false;
                    cancelCrossfade();
                }
            } else {
                pendingFadeInOnPrepare = false;
                cancelCrossfade();
            }
            updateMediaSessionMetadata();
            updateMediaSessionState();
            refreshNotification();
            reportStateAsync(true);
        });

        mp.setOnCompletionListener(done -> {
            if (destroyed || player != done || !isPrepared) return;
            if ("one".equals(repeatMode)) {
                try {
                    done.seekTo(0);
                    currentPositionMs = 0L;
                    if (wantPlaying && requestAudioFocus()) {
                        setPlayerGain(done, 1.0f);
                        done.start();
                        currentlyPlaying = true;
                    }
                } catch (Exception ignored) {
                }
                reportStateAsync(true);
                return;
            }
            // If nextPlayer is already prepared, crossfade immediately instead of hard-cut
            if (canCrossfadeToNext() && nextIsPrepared && nextPlayer != null) {
                performAutoCrossfadeSwap();
                return;
            }
            currentlyPlaying = false;
            sendControlFromLocalAction("next");
        });

        mp.setOnErrorListener((errMp, what, extra) -> {
            if (destroyed || player != errMp) return true;
            isPreparing = false;
            isPrepared = false;
            currentlyPlaying = false;
            pendingFadeInOnPrepare = false;
            cancelCrossfade();
            if (!wantPlaying || currentTrackId.isEmpty()) return true;
            consecutiveErrors++;
            if (queueLength > 1 && consecutiveErrors < 5) {
                sendControlFromLocalAction("next");
            }
            return true;
        });
    }

    private void releasePlayerInstance(MediaPlayer mp) {
        if (mp == null) return;
        try {
            mp.setOnPreparedListener(null);
            mp.setOnCompletionListener(null);
            mp.setOnErrorListener(null);
        } catch (Exception ignored) {
        }
        try {
            mp.stop();
        } catch (Exception ignored) {
        }
        try {
            mp.reset();
        } catch (Exception ignored) {
        }
        try {
            mp.release();
        } catch (Exception ignored) {
        }
    }

    private void releaseFadingOutPlayer() {
        MediaPlayer out = fadingOutPlayer;
        fadingOutPlayer = null;
        if (out != null) {
            releasePlayerInstance(out);
        }
    }

    private void cancelCrossfade() {
        fadeActive = false;
        main.removeCallbacks(fadeRunnable);
        releaseFadingOutPlayer();
    }

    private void startCrossfadeLoop(long durationMs) {
        fadeActive = true;
        fadeStartMs = System.currentTimeMillis();
        fadeDurationMs = Math.max(100L, durationMs);
        main.removeCallbacks(fadeRunnable);
        main.post(fadeRunnable);
    }

    private void releaseNextPlayer() {
        nextIsPreparing = false;
        nextIsPrepared = false;
        preloadedTrackId = "";
        preloadedTrackIndex = -1;
        MediaPlayer np = nextPlayer;
        nextPlayer = null;
        if (np != null) {
            releasePlayerInstance(np);
        }
    }

    private void releaseAllPlayers() {
        cancelCrossfade();
        releaseNextPlayer();
        isPreparing = false;
        isPrepared = false;
        currentlyPlaying = false;
        pendingFadeInOnPrepare = false;
        MediaPlayer p = player;
        player = null;
        if (p != null) {
            releasePlayerInstance(p);
        }
    }

    private boolean canCrossfadeToNext() {
        return wantPlaying
                && queueLength > 1
                && !"one".equals(repeatMode)
                && !nextTrackId.isEmpty()
                && nextTrackIndex >= 0
                && !nextTrackId.equals(currentTrackId)
                && currentDurationMs >= MIN_TRACK_FOR_CROSSFADE_MS;
    }

    private void preloadNextTrack() {
        if (nextTrackId.isEmpty() || baseUrl.isEmpty()) return;
        if (nextTrackId.equals(preloadedTrackId) && nextTrackIndex == preloadedTrackIndex) {
            return;
        }
        releaseNextPlayer();
        preloadedTrackId = nextTrackId;
        preloadedTrackIndex = nextTrackIndex;
        nextIsPreparing = true;
        nextIsPrepared = false;

        try {
            String encodedId = URLEncoder.encode(nextTrackId, "UTF-8");
            String streamUrl = baseUrl + "/api/music/stream?id=" + encodedId + "&tv=" + tv;
            final MediaPlayer np = createConfiguredPlayer();
            nextPlayer = np;
            np.setOnPreparedListener(ready -> {
                if (destroyed || nextPlayer != ready) return;
                nextIsPreparing = false;
                nextIsPrepared = true;
            });
            np.setOnErrorListener((errMp, what, extra) -> {
                if (nextPlayer == errMp) {
                    releaseNextPlayer();
                }
                return true;
            });
            np.setDataSource(streamUrl);
            np.prepareAsync();
        } catch (Exception e) {
            releaseNextPlayer();
        }
    }

    private void performAutoCrossfadeSwap() {
        if (nextPlayer == null || !nextIsPrepared) return;
        if (!requestAudioFocus()) return;

        // Finish any older fade before starting a new one
        cancelCrossfade();

        MediaPlayer outgoing = player;
        MediaPlayer incoming = nextPlayer;
        nextPlayer = null;
        nextIsPreparing = false;
        nextIsPrepared = false;
        preloadedTrackId = "";
        preloadedTrackIndex = -1;

        fadingOutPlayer = outgoing;
        player = incoming;
        isPrepared = true;
        isPreparing = false;
        attachActiveListeners(incoming);

        // Promote track metadata right away so Notification & MediaSession switch cleanly
        currentTrackId = nextTrackId;
        queueIndex = nextTrackIndex;
        currentTitle = nextTrackTitle.isEmpty() ? "Unknown Track" : nextTrackTitle;
        currentArtist = nextTrackArtist;
        currentAlbum = nextTrackAlbum;
        int incomingDur = 0;
        try {
            incomingDur = incoming.getDuration();
        } catch (Exception ignored) {
        }
        currentDurationMs = incomingDur > 0 ? incomingDur : nextTrackDurationMs;
        currentPositionMs = 0L;
        consecutiveErrors = 0;

        // Clear stale next metadata until server returns the new queue window
        nextTrackId = "";
        nextTrackIndex = -1;
        nextTrackTitle = "";
        nextTrackArtist = "";
        nextTrackAlbum = "";
        nextTrackDurationMs = 0L;

        // Mark as adopted so server's `next` response bumps playVersion without reloading
        adoptedTrackId = currentTrackId;
        adoptedQueueIndex = queueIndex;
        adoptedExpectedUntilMs = System.currentTimeMillis() + 6000L;
        localActionHoldUntilMs = System.currentTimeMillis() + 2500L;

        try {
            setPlayerGain(incoming, 0.0f);
            incoming.start();
            currentlyPlaying = true;
        } catch (Exception e) {
            currentlyPlaying = false;
            cancelCrossfade();
            sendControlFromLocalAction("next");
            return;
        }

        startCrossfadeLoop(AUTO_CROSSFADE_MS);
        updateMediaSessionMetadata();
        updateMediaSessionState();
        refreshNotification();
        sendControlFromLocalAction("next");
    }

    private void maybePreloadOrCrossfadeNext() {
        if (!currentlyPlaying || !isPrepared || player == null || fadeActive) return;
        if (!canCrossfadeToNext() || currentDurationMs <= 0) return;

        long remainingMs = currentDurationMs - currentPositionMs;
        if (remainingMs <= PRELOAD_BEFORE_END_MS && !nextIsPreparing && !nextIsPrepared) {
            preloadNextTrack();
        }
        if (remainingMs <= AUTO_CROSSFADE_MS && remainingMs > 150L && nextIsPrepared && nextPlayer != null) {
            performAutoCrossfadeSwap();
        }
    }

    private void loadTrack(String trackId, String streamUrl, long restorePosMs, boolean crossfadeManual) {
        // Cancel any previous fading-out player before handing off
        cancelCrossfade();
        releaseNextPlayer();
        adoptedTrackId = "";
        adoptedQueueIndex = -1;
        adoptedExpectedUntilMs = 0L;

        if (crossfadeManual && player != null && isPrepared && isPlayerPlayingSafe(player) && wantPlaying) {
            fadingOutPlayer = player;
            player = null;
            pendingFadeInOnPrepare = true;
        } else {
            pendingFadeInOnPrepare = false;
            if (player != null) {
                releasePlayerInstance(player);
                player = null;
            }
        }

        isPrepared = false;
        isPreparing = true;
        currentlyPlaying = false;
        pendingSeekMs = restorePosMs > 1000L ? restorePosMs : -1L;
        currentPositionMs = restorePosMs > 0L ? restorePosMs : 0L;

        try {
            MediaPlayer mp = createConfiguredPlayer();
            player = mp;
            attachActiveListeners(mp);
            mp.setDataSource(streamUrl);
            mp.prepareAsync();
        } catch (Exception e) {
            isPreparing = false;
            pendingFadeInOnPrepare = false;
            cancelCrossfade();
            consecutiveErrors++;
            if (queueLength > 1 && consecutiveErrors < 5) {
                sendControlFromLocalAction("next");
            }
        }
        updateMediaSessionMetadata();
        updateMediaSessionState();
        refreshNotification();
    }

    private void applyVolumeFromServer(double volume, boolean muted) {
        int volPct = muted ? 0 : (int) Math.round(Math.max(0.0, Math.min(1.0, volume)) * 100.0);
        int mutedFlag = muted ? 1 : 0;
        if (lastAppliedVolPct == volPct && lastAppliedMuted == mutedFlag) {
            return;
        }
        lastAppliedVolPct = volPct;
        lastAppliedMuted = mutedFlag;
        int curHw = Web.getMusicVolume(this);
        if (curHw != volPct) {
            Web.setMusicVolume(this, volPct);
        }
        int afterHw = Web.getMusicVolume(this);
        if (afterHw >= 0 && afterHw <= 100) {
            lastSeenHwPct = afterHw;
        }
    }

    private void updateNextTrackMeta(JSONArray queue, int curIdx, String repeat) {
        int candidate = -1;
        if (queue != null && queue.length() > 1 && !"one".equals(repeat)) {
            if (curIdx + 1 < queue.length()) {
                candidate = curIdx + 1;
            } else if ("all".equals(repeat)) {
                candidate = 0;
            }
        }
        if (candidate < 0) {
            nextTrackId = "";
            nextTrackIndex = -1;
            nextTrackTitle = "";
            nextTrackArtist = "";
            nextTrackAlbum = "";
            nextTrackDurationMs = 0L;
            if (nextPlayer != null) {
                releaseNextPlayer();
            }
            return;
        }
        try {
            JSONObject nt = queue.getJSONObject(candidate);
            String newNextId = nt.optString("id", "");
            if (!newNextId.equals(preloadedTrackId) || candidate != preloadedTrackIndex) {
                if (nextPlayer != null) {
                    releaseNextPlayer();
                }
            }
            nextTrackId = newNextId;
            nextTrackIndex = candidate;
            nextTrackTitle = nt.optString("title", "Unknown Track");
            nextTrackArtist = nt.optString("artist", "");
            nextTrackAlbum = nt.optString("album", "");
            double nd = nt.optDouble("duration", 0.0);
            nextTrackDurationMs = nd > 0 ? Math.round(nd * 1000.0) : 0L;
        } catch (Exception ignored) {
            nextTrackId = "";
            nextTrackIndex = -1;
        }
    }

    private void applyStateJson(String json, boolean fromPoll) {
        if (destroyed || json == null || json.isEmpty()) return;
        try {
            JSONObject st = new JSONObject(json);
            JSONArray queue = st.optJSONArray("queue");
            queueLength = queue != null ? queue.length() : 0;
            int nextQueueIndex = st.optInt("queueIndex", -1);
            String nextRepeat = st.optString("repeat", "all");
            int nextPlayVersion = st.optInt("playVersion", 0);
            int nextSeekVersion = st.optInt("seekVersion", 0);
            double posSec = st.optDouble("positionSec", 0.0);
            double durSec = st.optDouble("durationSec", 0.0);
            double volume = st.optDouble("volume", 0.85);
            boolean muted = st.optBoolean("muted", false);
            boolean serverPlaying = st.optBoolean("isPlaying", false);

            applyVolumeFromServer(volume, muted);

            // Ignore stale poll packets while waiting for the server to confirm a crossfade swap
            if (fromPoll && !adoptedTrackId.isEmpty() && System.currentTimeMillis() < adoptedExpectedUntilMs) {
                if (nextPlayVersion <= playVersion && nextQueueIndex != adoptedQueueIndex) {
                    return;
                }
            }

            repeatMode = nextRepeat;
            boolean holdActive = fromPoll && System.currentTimeMillis() < localActionHoldUntilMs;
            if (!holdActive) {
                wantPlaying = serverPlaying;
            }

            if (queue == null || nextQueueIndex < 0 || nextQueueIndex >= queue.length()) {
                loadedKey = "";
                currentTrackId = "";
                queueIndex = -1;
                currentTitle = "Photo Frame Music";
                currentArtist = "";
                currentAlbum = "";
                currentDurationMs = 0L;
                currentPositionMs = 0L;
                wantPlaying = false;
                adoptedTrackId = "";
                adoptedQueueIndex = -1;
                updateNextTrackMeta(null, -1, nextRepeat);
                releaseAllPlayers();
                abandonAudioFocus();
                updateMediaSessionMetadata();
                updateMediaSessionState();
                refreshNotification();
                return;
            }

            JSONObject track = queue.getJSONObject(nextQueueIndex);
            String trackId = track.optString("id", "");

            // Adopt playVersion silently if this track was just promoted by auto-crossfade
            if (!adoptedTrackId.isEmpty()
                    && trackId.equals(adoptedTrackId)
                    && nextQueueIndex == adoptedQueueIndex) {
                adoptedTrackId = "";
                adoptedQueueIndex = -1;
                adoptedExpectedUntilMs = 0L;
                playVersion = nextPlayVersion;
                loadedKey = trackId + ":" + nextPlayVersion;
                lastSeekVersion = nextSeekVersion;
                updateNextTrackMeta(queue, nextQueueIndex, nextRepeat);
                updateMediaSessionMetadata();
                updateMediaSessionState();
                refreshNotification();
                return;
            }

            queueIndex = nextQueueIndex;
            currentTrackId = trackId;
            currentTitle = track.optString("title", "Unknown Track");
            currentArtist = track.optString("artist", "");
            currentAlbum = track.optString("album", "");
            double trackDur = track.optDouble("duration", durSec);
            if (trackDur > 0 && !isPrepared) {
                currentDurationMs = Math.round(trackDur * 1000.0);
            }

            updateNextTrackMeta(queue, nextQueueIndex, nextRepeat);

            if (lastSeekVersion < 0) {
                lastSeekVersion = nextSeekVersion;
            }

            String nextLoadKey = trackId + ":" + nextPlayVersion;
            if (!nextLoadKey.equals(loadedKey)) {
                boolean hadLoadedTrack = !loadedKey.isEmpty();
                loadedKey = nextLoadKey;
                playVersion = nextPlayVersion;
                consecutiveErrors = 0;
                long restoreMs = (initialRestorePending && posSec > 1.0) ? Math.round(posSec * 1000.0) : -1L;
                initialRestorePending = false;
                String encodedId = URLEncoder.encode(trackId, "UTF-8");
                String streamUrl = baseUrl + "/api/music/stream?id=" + encodedId + "&tv=" + tv;
                loadTrack(trackId, streamUrl, restoreMs, hadLoadedTrack);
                return;
            }
            initialRestorePending = false;
            playVersion = nextPlayVersion;

            if (nextSeekVersion > lastSeekVersion) {
                lastSeekVersion = nextSeekVersion;
                long targetMs = Math.round(Math.max(0.0, st.optDouble("seekTargetSec", 0.0)) * 1000.0);
                if (player != null && isPrepared) {
                    int clamped = (int) Math.min(targetMs, currentDurationMs > 0 ? currentDurationMs : targetMs);
                    try {
                        player.seekTo(clamped);
                        currentPositionMs = clamped;
                    } catch (Exception ignored) {
                    }
                } else {
                    pendingSeekMs = targetMs;
                }
            }

            if (player != null && isPrepared) {
                if (wantPlaying && !isPlayerPlayingSafe(player)) {
                    if (requestAudioFocus()) {
                        try {
                            setPlayerGain(player, 1.0f);
                            player.start();
                            currentlyPlaying = true;
                        } catch (Exception ignored) {
                        }
                    } else {
                        wantPlaying = false;
                    }
                } else if (!wantPlaying && isPlayerPlayingSafe(player)) {
                    cancelCrossfade();
                    try {
                        player.pause();
                    } catch (Exception ignored) {
                    }
                    currentlyPlaying = false;
                    abandonAudioFocus();
                }
            }

            updateMediaSessionMetadata();
            updateMediaSessionState();
            refreshNotification();
        } catch (Exception ignored) {
        }
    }

    private void playFromLocalAction() {
        if (currentTrackId.isEmpty()) return;
        localActionHoldUntilMs = System.currentTimeMillis() + 2000L;
        wantPlaying = true;
        if (player != null && isPrepared && !isPlayerPlayingSafe(player)) {
            if (requestAudioFocus()) {
                try {
                    setPlayerGain(player, 1.0f);
                    player.start();
                    currentlyPlaying = true;
                } catch (Exception ignored) {
                }
            }
        }
        updateMediaSessionState();
        refreshNotification();
        reportStateAsync(true);
    }

    private void pauseFromLocalAction() {
        localActionHoldUntilMs = System.currentTimeMillis() + 2000L;
        wantPlaying = false;
        cancelCrossfade();
        if (player != null && isPlayerPlayingSafe(player)) {
            try {
                player.pause();
                currentPositionMs = Math.max(0L, player.getCurrentPosition());
            } catch (Exception ignored) {
            }
        }
        currentlyPlaying = false;
        abandonAudioFocus();
        updateMediaSessionState();
        refreshNotification();
        reportStateAsync(true);
    }

    private void togglePlayPauseFromLocalAction() {
        if (wantPlaying || currentlyPlaying) {
            pauseFromLocalAction();
        } else {
            playFromLocalAction();
        }
    }

    private void seekLocalAndReport(long targetMs) {
        localActionHoldUntilMs = System.currentTimeMillis() + 2000L;
        if (player != null && isPrepared) {
            int clamped = (int) Math.min(targetMs, currentDurationMs > 0 ? currentDurationMs : targetMs);
            try {
                player.seekTo(clamped);
                currentPositionMs = clamped;
            } catch (Exception ignored) {
            }
        } else {
            pendingSeekMs = targetMs;
        }
        updateMediaSessionState();
        reportStateAsync(true);
    }

    private void sendControlFromLocalAction(String action) {
        localActionHoldUntilMs = System.currentTimeMillis() + 2000L;
        net.execute(() -> {
            try {
                JSONObject body = new JSONObject();
                body.put("action", action);
                String resp = httpRequest("POST", baseUrl + "/api/music/control/" + tv, body.toString());
                if (resp != null && !destroyed) {
                    main.post(() -> applyStateJson(resp, false));
                }
            } catch (Exception ignored) {
            }
        });
    }

    private void pollServerStateAsync() {
        if (baseUrl.isEmpty()) return;
        net.execute(() -> {
            if (destroyed) return;
            String resp = httpRequest("GET", baseUrl + "/api/music/state/" + tv, null);
            if (resp != null && !destroyed) {
                main.post(() -> applyStateJson(resp, true));
            }
        });
    }

    private void reportStateAsync(boolean forcePersist) {
        if (baseUrl.isEmpty()) return;
        lastReportMs = System.currentTimeMillis();
        final double posSec = Math.max(0.0, currentPositionMs / 1000.0);
        final double durSec = Math.max(0.0, currentDurationMs / 1000.0);
        final boolean playing = wantPlaying && currentlyPlaying;
        final int qIdx = queueIndex;
        final int pVer = playVersion;
        final int sVer = Math.max(0, lastSeekVersion);
        net.execute(() -> {
            try {
                JSONObject body = new JSONObject();
                body.put("positionSec", posSec);
                body.put("durationSec", durSec);
                body.put("isPlaying", playing);
                body.put("queueIndex", qIdx);
                body.put("playVersion", pVer);
                body.put("seekVersion", sVer);
                body.put("forcePersist", forcePersist);
                httpRequest("POST", baseUrl + "/api/music/report/" + tv, body.toString());
            } catch (Exception ignored) {
            }
        });
    }

    private void postVolumeReportAsync(double volume, boolean muted) {
        if (baseUrl.isEmpty()) return;
        net.execute(() -> {
            try {
                JSONObject body = new JSONObject();
                body.put("volume", volume);
                body.put("muted", muted);
                httpRequest("POST", baseUrl + "/api/music/report/" + tv, body.toString());
            } catch (Exception ignored) {
            }
        });
    }

    private void postScrobbleAsync(String trackId) {
        if (baseUrl.isEmpty()) return;
        net.execute(() -> {
            try {
                JSONObject body = new JSONObject();
                body.put("id", trackId);
                body.put("tv", tv);
                body.put("submission", true);
                httpRequest("POST", baseUrl + "/api/music/scrobble", body.toString());
            } catch (Exception ignored) {
            }
        });
    }

    private String httpRequest(String method, String urlStr, String jsonBody) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setRequestMethod(method);
            conn.setConnectTimeout(4000);
            conn.setReadTimeout(4000);
            conn.setUseCaches(false);
            if (jsonBody != null) {
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json");
                byte[] bytes = jsonBody.getBytes(StandardCharsets.UTF_8);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(bytes);
                }
            }
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) return null;
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    sb.append(line);
                }
            }
            return sb.toString();
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private void stopAndExit() {
        wantPlaying = false;
        currentlyPlaying = false;
        localActionHoldUntilMs = System.currentTimeMillis() + 3000L;
        if (player != null && isPrepared) {
            try {
                currentPositionMs = Math.max(0L, player.getCurrentPosition());
            } catch (Exception ignored) {
            }
        }
        reportStateAsync(true);
        releaseAllPlayers();
        abandonAudioFocus();
        stopForeground(true);
        stopSelf();
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        currentlyPlaying = false;
        main.removeCallbacksAndMessages(null);
        releaseAllPlayers();
        abandonAudioFocus();
        if (mediaSession != null) {
            try {
                mediaSession.setActive(false);
                mediaSession.release();
            } catch (Exception ignored) {
            }
            mediaSession = null;
        }
        net.shutdownNow();
        if (instance == this) {
            instance = null;
        }
        super.onDestroy();
    }
}
