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
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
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
 * actively playing and are released on pause/stop. Audio focus is requested on
 * play and preserved across transient focus losses (calls/short interruptions)
 * so playback auto-resumes on {@code AUDIOFOCUS_GAIN}. Headphones/Bluetooth
 * disconnect ({@code ACTION_AUDIO_BECOMING_NOISY}) pauses cleanly.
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
    private AudioManager audioManager;
    private PowerManager.WakeLock wakeLock;
    private android.net.wifi.WifiManager.WifiLock wifiLock;
    private MediaSession mediaSession;
    private AudioFocusRequest focusRequest;

    private CommandHandler commandHandler;
    private boolean foregroundStarted;
    private boolean noisyReceiverRegistered;
    private Runnable pendingStop;

    private final AudioManager.OnAudioFocusChangeListener focusListener =
            this::onAudioFocusChange;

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
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);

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

        AudioAttributes attrs = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build();
        focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setWillPauseWhenDucked(true)
                .setOnAudioFocusChangeListener(focusListener)
                .build();
    }

    private PowerManager powerManager() {
        return (PowerManager) getSystemService(Context.POWER_SERVICE);
    }

    private PlaybackState buildPlaybackState(int state) {
        return new PlaybackState.Builder()
                .setActions(SUPPORTED_ACTIONS)
                .setState(state,
                        PlaybackState.PLAYBACK_POSITION_UNKNOWN,
                        state == PlaybackState.STATE_PLAYING ? 1f : 0f,
                        SystemClock.elapsedRealtime())
                .build();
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
    public void updateState(boolean nowPlaying, String newTitle, String newArtist) {
        PlaybackStateTracker.MediaStateResult result =
                stateTracker.onMediaState(nowPlaying, newTitle, newArtist, foregroundStarted);
        if (!result.applied) {
            return;
        }

        if (result.nowPlaying) {
            if (result.requestFocus) {
                requestAudioFocus();
            }
            if (result.acquireLocks) {
                acquireLocks();
                registerNoisyReceiver();
            }
            mediaSession.setMetadata(new MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE,
                            result.title.isEmpty() ? getString(R.string.notification_title) : result.title)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST,
                            result.artist.isEmpty() ? getString(R.string.notification_idle) : result.artist)
                    .build());
            mediaSession.setPlaybackState(buildPlaybackState(PlaybackState.STATE_PLAYING));
            mediaSession.setActive(true);
            ensureForeground(false);
        } else {
            if (result.abandonFocus) {
                abandonAudioFocus();
            }
            if (result.releaseLocks) {
                releaseLocks();
                unregisterNoisyReceiver();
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
        stateTracker.onExplicitPlay();
        dispatch("play");
    }

    private void handleUserPause() {
        boolean abandon = stateTracker.onExplicitPauseOrStop();
        if (abandon) {
            abandonAudioFocus();
        }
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
        if (h != null) {
            h.onMediaCommand(command);
        }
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

    // ------------------------------------------------------------ audio focus

    private void requestAudioFocus() {
        if (audioManager == null || focusRequest == null) {
            return;
        }
        int res = audioManager.requestAudioFocus(focusRequest);
        boolean granted = res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        stateTracker.onFocusRequestResult(granted);
        if (!granted) {
            Log.w(TAG, "requestAudioFocus returned " + res);
        }
    }

    private void abandonAudioFocus() {
        if (audioManager == null || focusRequest == null) {
            return;
        }
        audioManager.abandonAudioFocusRequest(focusRequest);
        stateTracker.onFocusAbandoned();
    }

    private void onAudioFocusChange(int focusChange) {
        PlaybackStateTracker.FocusResult res = stateTracker.onAudioFocusChange(focusChange);
        if (res.abandonFocus) {
            abandonAudioFocus();
        }
        if (res.command == PlaybackStateTracker.Command.PAUSE) {
            dispatch("pause");
        } else if (res.command == PlaybackStateTracker.Command.PLAY) {
            dispatch("play");
        }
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
        Notification.Builder builder = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(currentTitle.isEmpty() ? getString(R.string.notification_title) : currentTitle)
                .setContentText(currentArtist.isEmpty() ? getString(R.string.notification_idle) : currentArtist)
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
        abandonAudioFocus();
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
