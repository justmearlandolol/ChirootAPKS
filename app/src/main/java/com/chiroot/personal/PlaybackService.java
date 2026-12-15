package com.chiroot.personal;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

/**
 * Foreground playback service.
 *
 * <p>Keeps Chiroot audio alive while the app is backgrounded or the screen is
 * locked by (a) running as a mediaPlayback foreground service so the process
 * is not cached/frozen, and (b) exposing a {@link MediaSession} with a
 * MediaStyle notification (play/pause/next/prev + tap-to-open).
 *
 * <p>The audio itself is still rendered by the website inside the WebView —
 * this service never duplicates the audio engine. It forwards transport
 * commands to the page through {@link CommandHandler} and mirrors playback
 * state pushed from the page via MainActivity's JS bridge.
 *
 * <p>A partial wake lock is held ONLY while media is actively playing and is
 * released on pause/stop. Audio focus is requested on play, abandoned on
 * pause; a transient loss (call/other app) pauses and auto-resumes on gain.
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

    private static final String ACTION_PLAY = "com.chiroot.personal.action.PLAY";
    private static final String ACTION_PAUSE = "com.chiroot.personal.action.PAUSE";
    private static final String ACTION_TOGGLE = "com.chiroot.personal.action.TOGGLE";
    private static final String ACTION_NEXT = "com.chiroot.personal.action.NEXT";
    private static final String ACTION_PREV = "com.chiroot.personal.action.PREV";
    private static final String ACTION_STOP = "com.chiroot.personal.action.STOP";

    private final IBinder binder = new LocalBinder();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private NotificationManager notificationManager;
    private AudioManager audioManager;
    private PowerManager.WakeLock wakeLock;
    private MediaSession mediaSession;
    private AudioFocusRequest focusRequest;

    private CommandHandler commandHandler;
    private boolean foregroundStarted;
    private boolean playing;
    private boolean resumeOnFocusGain;
    private String title = "";
    private String artist = "";
    private Runnable pendingStop;

    // Last state actually pushed to the notification/session (dedupe + retry).
    private boolean pushedPlaying;
    private String pushedTitle = "";
    private String pushedArtist = "";

    private android.net.wifi.WifiManager.WifiLock wifiLock;
    private final AudioManager.OnAudioFocusChangeListener focusListener =
            this::onAudioFocusChange;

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
        mediaSession.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS
                | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        mediaSession.setSessionActivity(openAppIntent());
        mediaSession.setCallback(new MediaSession.Callback() {
            @Override
            public void onPlay() {
                dispatch("play");
            }

            @Override
            public void onPause() {
                dispatch("pause");
            }

            @Override
            public void onStop() {
                dispatch("pause");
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
        mediaSession.setPlaybackState(new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY
                        | PlaybackState.ACTION_PAUSE
                        | PlaybackState.ACTION_PLAY_PAUSE
                        | PlaybackState.ACTION_STOP
                        | PlaybackState.ACTION_SKIP_TO_NEXT
                        | PlaybackState.ACTION_SKIP_TO_PREVIOUS)
                .setState(PlaybackState.STATE_PAUSED,
                        PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f)
                .build());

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

    // -------------------------------------------------------- state from page

    /** Called (on the main thread) whenever the page reports playback state. */
    public void updateState(boolean nowPlaying, String newTitle, String newArtist) {
        title = newTitle == null ? "" : newTitle;
        artist = newArtist == null ? "" : newArtist;

        // Deduplicate identical reports, but never skip a retry of a failed
        // foreground start while we believe audio is playing.
        boolean unchanged = nowPlaying == pushedPlaying
                && title.equals(pushedTitle) && artist.equals(pushedArtist);
        if (unchanged && (!nowPlaying || foregroundStarted)) {
            return;
        }
        pushedPlaying = nowPlaying;
        pushedTitle = title;
        pushedArtist = artist;

        boolean wasPlaying = playing;
        playing = nowPlaying;

        if (nowPlaying) {
            if (!wasPlaying) {
                requestAudioFocus();
                if (!wakeLock.isHeld()) {
                    wakeLock.acquire();
                }
                if (wifiLock != null && !wifiLock.isHeld()) {
                    wifiLock.acquire();
                }
                resumeOnFocusGain = false;
            }
            mediaSession.setMetadata(new MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE,
                            title.isEmpty() ? getString(R.string.notification_title) : title)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST,
                            artist.isEmpty() ? getString(R.string.notification_idle) : artist)
                    .build());
            mediaSession.setPlaybackState(new PlaybackState.Builder()
                    .setActions(PlaybackState.ACTION_PLAY
                            | PlaybackState.ACTION_PAUSE
                            | PlaybackState.ACTION_PLAY_PAUSE
                            | PlaybackState.ACTION_STOP
                            | PlaybackState.ACTION_SKIP_TO_NEXT
                            | PlaybackState.ACTION_SKIP_TO_PREVIOUS)
                    .setState(PlaybackState.STATE_PLAYING,
                            PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f)
                    .build());
            mediaSession.setActive(true);
            ensureForeground();
        } else {
            if (wasPlaying) {
                resumeOnFocusGain = false;
                abandonAudioFocus();
            }
            if (wakeLock.isHeld()) {
                wakeLock.release();
            }
            if (wifiLock != null && wifiLock.isHeld()) {
                wifiLock.release();
            }
            if (foregroundStarted) {
                mediaSession.setPlaybackState(new PlaybackState.Builder()
                        .setActions(PlaybackState.ACTION_PLAY
                                | PlaybackState.ACTION_PAUSE
                                | PlaybackState.ACTION_PLAY_PAUSE
                                | PlaybackState.ACTION_STOP
                                | PlaybackState.ACTION_SKIP_TO_NEXT
                                | PlaybackState.ACTION_SKIP_TO_PREVIOUS)
                        .setState(PlaybackState.STATE_PAUSED,
                                PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f)
                        .build());
            }
        }

        if (foregroundStarted) {
            notificationManager.notify(NOTIFICATION_ID, buildNotification());
        }
    }

    /**
     * Promotes the service to the foreground. Called on the first playing state,
     * which can only originate from an explicit user gesture while the activity
     * is visible — satisfying Android 12+ background FGS-start restrictions.
     */
    private void ensureForeground() {
        if (foregroundStarted) {
            return;
        }
        try {
            startForeground(NOTIFICATION_ID, buildNotification());
            foregroundStarted = true;
            Log.i(TAG, "foreground service started (media notification active)");
        } catch (RuntimeException e) {
            // Should not happen (first play always comes from a visible UI),
            // but never crash the app over a notification. updateState() will
            // retry on the next state report.
            Log.e(TAG, "startForeground failed: " + e.getClass().getSimpleName()
                    + ": " + e.getMessage());
        }
    }

    // --------------------------------------------------------------- commands

    private void dispatch(String command) {
        CommandHandler h = commandHandler;
        if (h != null) {
            h.onMediaCommand(command);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (action != null) {
            switch (action) {
                case ACTION_PLAY:
                    dispatch("play");
                    break;
                case ACTION_PAUSE:
                case ACTION_STOP:
                    dispatch("pause");
                    break;
                case ACTION_TOGGLE:
                    dispatch(playing ? "pause" : "play");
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
        audioManager.requestAudioFocus(focusRequest);
    }

    private void abandonAudioFocus() {
        if (audioManager == null || focusRequest == null) {
            return;
        }
        audioManager.abandonAudioFocusRequest(focusRequest);
    }

    private void onAudioFocusChange(int focusChange) {
        switch (focusChange) {
            case AudioManager.AUDIOFOCUS_LOSS:
                resumeOnFocusGain = false;
                if (playing) {
                    dispatch("pause");
                }
                break;
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT:
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK:
                // Phone call / other transient interruption: pause, resume after.
                if (playing) {
                    resumeOnFocusGain = true;
                    dispatch("pause");
                }
                break;
            case AudioManager.AUDIOFOCUS_GAIN:
                if (resumeOnFocusGain) {
                    resumeOnFocusGain = false;
                    dispatch("play");
                }
                break;
            default:
                break;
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
        return PendingIntent.getService(this, requestCode, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private Notification buildNotification() {
        boolean showPause = playing;
        Notification.Builder builder = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title.isEmpty() ? getString(R.string.notification_title) : title)
                .setContentText(artist.isEmpty() ? getString(R.string.notification_idle) : artist)
                .setContentIntent(openAppIntent())
                .setOngoing(playing)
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
        if (wakeLock != null && wakeLock.isHeld()) {
            wakeLock.release();
        }
        if (wifiLock != null && wifiLock.isHeld()) {
            wifiLock.release();
        }
        abandonAudioFocus();
        if (mediaSession != null) {
            mediaSession.setActive(false);
            mediaSession.release();
            mediaSession = null;
        }
        if (foregroundStarted) {
            stopForeground(true);
        }
        super.onDestroy();
    }
}
