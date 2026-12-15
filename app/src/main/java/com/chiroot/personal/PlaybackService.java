package com.chiroot.personal;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

/**
 * Foreground playback service.
 *
 * <p>Keeps Chiroot audio alive while the app is backgrounded or the screen is
 * locked by (a) running as a started {@code mediaPlayback} foreground service
 * so the process is not cached/frozen, and (b) exposing a {@link MediaSession}
 * with a MediaStyle notification (play/pause/next/prev + tap-to-open).
 *
 * <p>The audio itself is still rendered by the website inside the WebView —
 * this service never duplicates the audio engine. It forwards transport
 * commands to the page through {@link CommandHandler} and mirrors playback
 * state pushed from the page via MainActivity's JS bridge.
 *
 * <p>A partial wake lock and high-perf WiFi lock are held ONLY while media is
 * actively playing and are released on pause/stop. Headphones/Bluetooth
 * disconnect ({@code ACTION_AUDIO_BECOMING_NOISY}) pauses cleanly.
 *
 * <p><b>This service must never request Android audio focus.</b> The sound is
 * produced by Chromium's media pipeline inside the WebView, which already owns
 * system audio focus for the page's {@code <audio>} element
 * ({@code org.chromium.content.browser.AudioFocusDelegate}). Audio focus is
 * device-wide and "last request wins", so a second request from this service
 * revokes focus from the WebView; Chromium answers a focus loss by pausing the
 * page media. The app would then report "paused", release the locks, abandon
 * focus, the WebView would regain focus and the page would stay paused - i.e.
 * every Play press paused itself a fraction of a second later. Pause-on-call,
 * ducking and post-call resume are Chromium's job for page media, so this
 * service only mirrors state, keeps the process alive, and forwards transport
 * commands the page cannot handle by itself.
 */
public class PlaybackService extends Service {

    /** Notification / transport callbacks delivered to the bound activity. */
    public interface CommandHandler {
        void onMediaCommand(String command);
    }

    public class LocalBinder extends Binder {
        public PlaybackService getService() {
            return PlaybackService.this;
        }
    }

    private static final String TAG = "ChirootPlayback";
    private static final String CHANNEL_ID = "chiroot_playback";
    private static final int NOTIFICATION_ID = 42;
    private static final long UNBIND_STOP_DELAY_MS = 3000L;

    static final String ACTION_START = "com.chiroot.personal.action.START";
    private static final String ACTION_PLAY = "com.chiroot.personal.action.PLAY";
    private static final String ACTION_PAUSE = "com.chiroot.personal.action.PAUSE";
    private static final String ACTION_TOGGLE = "com.chiroot.personal.action.TOGGLE";
    private static final String ACTION_NEXT = "com.chiroot.personal.action.NEXT";
    private static final String ACTION_PREV = "com.chiroot.personal.action.PREV";
    private static final String ACTION_STOP = "com.chiroot.personal.action.STOP";

    private static final long SUPPORTED_ACTIONS = PlaybackState.ACTION_PLAY
            | PlaybackState.ACTION_PAUSE
            | PlaybackState.ACTION_PLAY_PAUSE
            | PlaybackState.ACTION_STOP
            | PlaybackState.ACTION_SKIP_TO_NEXT
            | PlaybackState.ACTION_SKIP_TO_PREVIOUS;

    private final IBinder binder = new LocalBinder();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final PlaybackStateTracker stateTracker = new PlaybackStateTracker();

    private NotificationManager notificationManager;
    private PowerManager.WakeLock wakeLock;
    private android.net.wifi.WifiManager.WifiLock wifiLock;
    private MediaSession mediaSession;
    private Bitmap artwork;

    private CommandHandler commandHandler;
    private boolean foregroundStarted;
    private boolean noisyReceiverRegistered;
    private Runnable pendingStop;

    private final BroadcastReceiver noisyReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())
                    && stateTracker.isPlaying()) {
                Log.i(TAG, "audio becoming noisy; pausing playback");
                handleUserPause();
            }
        }
    };

    /**
     * Promotes the service to a started foreground service when playback begins
     * (pairing with {@code bindService} in {@link MainActivity}). Safe to call
     * multiple times; catches background-start restrictions on Android 12+.
     */
    static void ensureStarted(Context context) {
        Intent intent = new Intent(context, PlaybackService.class).setAction(ACTION_START);
        try {
            context.startForegroundService(intent);
        } catch (RuntimeException e) {
            Log.e(TAG, "startForegroundService failed: " + e.getClass().getSimpleName()
                    + ": " + e.getMessage());
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        notificationManager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);

        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW);
        channel.setDescription(getString(R.string.notification_channel_description));
        channel.setShowBadge(false);
        notificationManager.createNotificationChannel(channel);

        mediaSession = new MediaSession(this, "Chiroot");
        mediaSession.setSessionActivity(openAppIntent());
        mediaSession.setCallback(new MediaSession.Callback() {
            @Override
            public void onPlay() {
                handleUserPlay();
            }

            @Override
            public void onPause() {
                handleUserPause();
            }

            @Override
            public void onStop() {
                handleUserStop();
            }

            @Override
            public void onSkipToNext() {
                dispatch("next");
            }

            @Override
            public void onSkipToPrevious() {
                dispatch("prev");
            }
        });
        // Volume keys raised/lowered by the media session target the music
        // stream (no focus involvement: the stream is simply played to).
        // Note: this is not an audio-focus request - it only declares which
        // attributes the system should use for local playback control.
        mediaSession.setPlaybackToLocal(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build());
        mediaSession.setPlaybackState(buildPlaybackState(PlaybackState.STATE_PAUSED));

        wakeLock = powerManager().newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Chiroot:playback");
        wakeLock.setReferenceCounted(false);

        // Keep WiFi out of power-save while streaming so the buffer does not
        // run dry when the screen turns off (held only while playing).
        try {
            android.net.wifi.WifiManager wifiManager =
                    (android.net.wifi.WifiManager) getApplicationContext()
                            .getSystemService(Context.WIFI_SERVICE);
            if (wifiManager != null) {
                @SuppressWarnings("deprecation")
                android.net.wifi.WifiManager.WifiLock lock = wifiManager.createWifiLock(
                        android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF,
                        "Chiroot:stream");
                lock.setReferenceCounted(false);
                wifiLock = lock;
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "WifiLock unavailable: " + e.getClass().getSimpleName());
        }
    }

    private PowerManager powerManager() {
        return (PowerManager) getSystemService(Context.POWER_SERVICE);
    }

    private PlaybackState buildPlaybackState(int state) {
        // The page reports position/duration; without them the lock screen can
        // only show 00:00 (the bug this replaces). MediaSession extrapolates the
        // position itself from the speed and the update timestamp.
        long position = stateTracker.getPositionMs();
        return new PlaybackState.Builder()
                .setActions(SUPPORTED_ACTIONS)
                .setState(state,
                        position,
                        state == PlaybackState.STATE_PLAYING ? 1f : 0f,
                        SystemClock.elapsedRealtime())
                .build();
    }

    /**
     * Official Chiroot logo, used as the notification large icon and as the
     * MediaSession artwork (lock screen / Android 13 media player, Bluetooth
     * displays). It is a real bitmap on purpose: {@code R.mipmap.ic_launcher} is
     * an adaptive-icon XML on API 26+, which BitmapFactory cannot decode.
     */
    private Bitmap artwork() {
        if (artwork == null) {
            try {
                artwork = BitmapFactory.decodeResource(getResources(), R.drawable.ic_media_art);
            } catch (RuntimeException e) {
                Log.w(TAG, "artwork unavailable: " + e.getClass().getSimpleName());
            }
        }
        return artwork;
    }

    private MediaMetadata buildMetadata(PlaybackStateTracker.MediaStateResult result) {
        String title = result.title.isEmpty()
                ? getString(R.string.notification_title) : result.title;
        MediaMetadata.Builder builder = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, getString(R.string.notification_title))
                .putLong(MediaMetadata.METADATA_KEY_DURATION, result.durationMs);
        // Only publish the artist when the page actually knows it, so the widget
        // never shows an empty line instead of the track name.
        if (!result.artist.isEmpty()) {
            builder.putString(MediaMetadata.METADATA_KEY_ARTIST, result.artist);
        }
        Bitmap art = artwork();
        if (art != null) {
            builder.putBitmap(MediaMetadata.METADATA_KEY_ART, art)
                    .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, art)
                    .putBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON, art);
        }
        return builder.build();
    }

    // ---------------------------------------------------------------- binding

    @Override
    public IBinder onBind(Intent intent) {
        cancelPendingStop();
        return binder;
    }

    @Override
    public boolean onUnbind(Intent intent) {
        // The activity owns the WebView. If it goes away, playback dies with it;
        // give a short grace period so a quick recreation (config/runtime change)
        // can rebind before the service shuts down.
        cancelPendingStop();
        pendingStop = () -> {
            Log.d(TAG, "activity unbound; stopping service");
            stopSelf();
        };
        mainHandler.postDelayed(pendingStop, UNBIND_STOP_DELAY_MS);
        return true;
    }

    @Override
    public void onRebind(Intent intent) {
        super.onRebind(intent);
        cancelPendingStop();
    }

    private void cancelPendingStop() {
        if (pendingStop != null) {
            mainHandler.removeCallbacks(pendingStop);
            pendingStop = null;
        }
    }

    public void setCommandHandler(CommandHandler handler) {
        this.commandHandler = handler;
        if (handler != null) {
            cancelPendingStop();
        }
    }

    public boolean isForegroundStarted() {
        return foregroundStarted;
    }

    // -------------------------------------------------------- state from page

    /** Called (on the main thread) whenever the page reports playback state. */
    public void updateState(boolean nowPlaying, String newTitle, String newArtist,
                            long positionMs, long durationMs) {
        PlaybackStateTracker.MediaStateResult result = stateTracker.onMediaState(
                nowPlaying, newTitle, newArtist, positionMs, durationMs, foregroundStarted);
        if (!result.applied) {
            return;
        }

        if (result.nowPlaying) {
            if (result.acquireLocks) {
                acquireLocks();
                registerNoisyReceiver();
            }
            if (result.updateSessionAndNotification) {
                mediaSession.setMetadata(buildMetadata(result));
            }
            // Position/duration are pushed on every report so the lock-screen
            // seek bar tracks the page instead of sitting at 00:00.
            mediaSession.setPlaybackState(buildPlaybackState(PlaybackState.STATE_PLAYING));
            mediaSession.setActive(true);
            ensureForeground(false);
        } else {
            if (result.releaseLocks) {
                releaseLocks();
                unregisterNoisyReceiver();
            }
            if (result.updateSessionAndNotification) {
                mediaSession.setMetadata(buildMetadata(result));
            }
            if (foregroundStarted) {
                mediaSession.setPlaybackState(buildPlaybackState(PlaybackState.STATE_PAUSED));
            }
        }

        if (result.updateSessionAndNotification && foregroundStarted) {
            notificationManager.notify(NOTIFICATION_ID, buildNotification());
        }
    }

    private void acquireLocks() {
        if (wakeLock != null && !wakeLock.isHeld()) {
            wakeLock.acquire();
        }
        if (wifiLock != null && !wifiLock.isHeld()) {
            wifiLock.acquire();
        }
    }

    private void releaseLocks() {
        if (wakeLock != null && wakeLock.isHeld()) {
            wakeLock.release();
        }
        if (wifiLock != null && wifiLock.isHeld()) {
            wifiLock.release();
        }
    }

    private void registerNoisyReceiver() {
        if (noisyReceiverRegistered) {
            return;
        }
        IntentFilter filter = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(noisyReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(noisyReceiver, filter);
        }
        noisyReceiverRegistered = true;
    }

    private void unregisterNoisyReceiver() {
        if (!noisyReceiverRegistered) {
            return;
        }
        try {
            unregisterReceiver(noisyReceiver);
        } catch (IllegalArgumentException ignored) {
            // Already unregistered.
        }
        noisyReceiverRegistered = false;
    }

    /**
     * Promotes the service to the foreground with the {@code mediaPlayback}
     * service type (API 29+). Called on {@code ACTION_START} (from
     * {@code startForegroundService}) and on playing state reports.
     */
    private void ensureForeground(boolean force) {
        if (foregroundStarted && !force) {
            return;
        }
        try {
            Notification notification = buildNotification();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
            foregroundStarted = true;
            Log.i(TAG, "foreground service active (mediaPlayback notification)");
        } catch (RuntimeException e) {
            Log.e(TAG, "startForeground failed: " + e.getClass().getSimpleName()
                    + ": " + e.getMessage());
        }
    }

    // --------------------------------------------------------------- commands

    private void handleUserPlay() {
        dispatch("play");
    }

    private void handleUserPause() {
        dispatch("pause");
    }

    private void handleUserStop() {
        handleUserPause();
        if (commandHandler == null) {
            stopSelf();
        }
    }

    private void dispatch(String command) {
        CommandHandler h = commandHandler;
        if (h == null) {
            // Activity gone: nothing can render audio, so there is nobody to
            // send the transport command to.
            Log.w(TAG, "command '" + command + "' dropped: no activity bound");
            return;
        }
        Log.d(TAG, "command -> page: " + command);
        h.onMediaCommand(command);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_START.equals(action)) {
            // Always satisfy startForegroundService()'s startForeground() contract.
            ensureForeground(true);
            return START_NOT_STICKY;
        }
        if (action != null) {
            // Notification actions use PendingIntent.getForegroundService(), so
            // ensure startForeground() is called if the service wasn't promoted yet.
            ensureForeground(false);
            switch (action) {
                case ACTION_PLAY:
                    handleUserPlay();
                    break;
                case ACTION_PAUSE:
                    handleUserPause();
                    break;
                case ACTION_STOP:
                    handleUserStop();
                    break;
                case ACTION_TOGGLE:
                    if (stateTracker.isPlaying()) {
                        handleUserPause();
                    } else {
                        handleUserPlay();
                    }
                    break;
                case ACTION_NEXT:
                    dispatch("next");
                    break;
                case ACTION_PREV:
                    dispatch("prev");
                    break;
                default:
                    break;
            }
        }
        // NOT_STICKY: if the system kills the service there is no safe way to
        // restart it in the foreground (restart happens from the background,
        // which Android 12+ forbids for FGS). The activity rebinds and re-pushes
        // state whenever it is alive.
        return START_NOT_STICKY;
    }

    // ----------------------------------------------------------- notification

    private PendingIntent openAppIntent() {
        Intent i = new Intent(this, MainActivity.class);
        i.setFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(this, 1, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private PendingIntent actionIntent(String action, int requestCode) {
        Intent i = new Intent(this, PlaybackService.class);
        i.setAction(action);
        return PendingIntent.getForegroundService(this, requestCode, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private Notification buildNotification() {
        boolean showPause = stateTracker.isPlaying();
        String currentTitle = stateTracker.getTitle();
        String currentArtist = stateTracker.getArtist();
        // "Tidak ada lagu diputar" is only right when nothing is loaded at all;
        // a playing track with an unknown artist must not print it.
        String contentTitle = currentTitle.isEmpty()
                ? getString(R.string.notification_title) : currentTitle;
        String contentText = currentArtist.isEmpty()
                ? (currentTitle.isEmpty() ? getString(R.string.notification_idle) : "")
                : currentArtist;
        Notification.Builder builder = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setLargeIcon(artwork())
                .setContentTitle(contentTitle)
                .setContentText(contentText)
                .setContentIntent(openAppIntent())
                .setOngoing(showPause)
                .setOnlyAlertOnce(true)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setShowWhen(false)
                .addAction(new Notification.Action.Builder(
                        showPause ? R.drawable.ic_pause : R.drawable.ic_play,
                        getString(showPause ? R.string.action_pause : R.string.action_play),
                        actionIntent(showPause ? ACTION_PAUSE : ACTION_PLAY, 10))
                        .build())
                .addAction(new Notification.Action.Builder(
                        R.drawable.ic_prev,
                        getString(R.string.action_previous),
                        actionIntent(ACTION_PREV, 11)).build())
                .addAction(new Notification.Action.Builder(
                        R.drawable.ic_next,
                        getString(R.string.action_next),
                        actionIntent(ACTION_NEXT, 12)).build());

        builder.setStyle(new Notification.MediaStyle()
                .setMediaSession(mediaSession.getSessionToken())
                .setShowActionsInCompactView(0, 1, 2));

        return builder.build();
    }

    // --------------------------------------------------------------- teardown

    @Override
    public void onDestroy() {
        cancelPendingStop();
        unregisterNoisyReceiver();
        releaseLocks();
        if (mediaSession != null) {
            mediaSession.setActive(false);
            mediaSession.release();
            mediaSession = null;
        }
        if (foregroundStarted) {
            stopForeground(Service.STOP_FOREGROUND_REMOVE);
            foregroundStarted = false;
        }
        super.onDestroy();
    }
}
