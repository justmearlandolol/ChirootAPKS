package com.chiroot.personal;

/**
 * Pure-Java state machine for {@link PlaybackService}.
 *
 * <p>Tracks playback state reported by the WebView media bridge and decides what
 * the service must do: keep/drop the wake locks, promote the foreground service,
 * and refresh the media notification. Duplicate reports are deduplicated, except
 * while playback is active and the foreground promotion has not succeeded yet -
 * that promotion is retried on every report until it works.
 *
 * <p><b>No audio-focus state lives here (on purpose).</b> The page's media is
 * rendered by Chromium inside the WebView, which owns system audio focus for it,
 * so this app must never request focus itself: two focus clients in one app
 * steal from each other and Chromium pauses the page on the resulting focus
 * loss (see {@link PlaybackService}). Pause-on-call, ducking and post-call
 * resume therefore stay with Chromium; this class only mirrors state.
 */
final class PlaybackStateTracker {

    static final class MediaStateResult {
        final boolean applied;
        final boolean acquireLocks;
        final boolean releaseLocks;
        final boolean ensureForeground;
        final boolean updateSessionAndNotification;
        final boolean nowPlaying;
        final String title;
        final String artist;
        final long positionMs;
        final long durationMs;

        MediaStateResult(boolean applied,
                         boolean acquireLocks,
                         boolean releaseLocks,
                         boolean ensureForeground,
                         boolean updateSessionAndNotification,
                         boolean nowPlaying,
                         String title,
                         String artist,
                         long positionMs,
                         long durationMs) {
            this.applied = applied;
            this.acquireLocks = acquireLocks;
            this.releaseLocks = releaseLocks;
            this.ensureForeground = ensureForeground;
            this.updateSessionAndNotification = updateSessionAndNotification;
            this.nowPlaying = nowPlaying;
            this.title = title;
            this.artist = artist;
            this.positionMs = positionMs;
            this.durationMs = durationMs;
        }
    }

    private boolean playing;
    private boolean pushedPlaying;
    private String title = "";
    private String artist = "";
    private String pushedTitle = "";
    private String pushedArtist = "";
    private long positionMs;
    private long durationMs;
    private long pushedPositionMs;
    private long pushedDurationMs;

    /**
     * Handles a media-state report from the WebView bridge.
     *
     * @param nowPlaying        whether media is actively playing
     * @param newTitle          current track title (nullable)
     * @param newArtist         current track artist (nullable)
     * @param newPositionMs     current playback position in ms (0 = unknown)
     * @param newDurationMs     track duration in ms (0 = unknown)
     * @param foregroundStarted whether the service is currently promoted
     */
    MediaStateResult onMediaState(boolean nowPlaying,
                                  String newTitle,
                                  String newArtist,
                                  long newPositionMs,
                                  long newDurationMs,
                                  boolean foregroundStarted) {
        title = newTitle == null ? "" : newTitle;
        artist = newArtist == null ? "" : newArtist;
        long position = Math.max(0L, newPositionMs);
        long duration = Math.max(0L, newDurationMs);

        boolean stateUnchanged = nowPlaying == pushedPlaying
                && title.equals(pushedTitle)
                && artist.equals(pushedArtist);
        boolean positionUnchanged = position == pushedPositionMs && duration == pushedDurationMs;
        // Duration is metadata (lock-screen length), so it refreshes the session
        // even when nothing else changed.
        boolean durationChanged = duration != pushedDurationMs;

        // While paused, a moved position changes nothing the user can see (the
        // next play report carries the fresh position again).
        if (!nowPlaying && stateUnchanged && !durationChanged) {
            return new MediaStateResult(false, false, false, false, false,
                    playing, title, artist, this.positionMs, this.durationMs);
        }

        // Deduplicate identical reports, but always retry promoting to the
        // foreground while media is playing and promotion has not succeeded.
        if (stateUnchanged && positionUnchanged && (!nowPlaying || foregroundStarted)) {
            return new MediaStateResult(false, false, false, false, false,
                    playing, title, artist, positionMs, durationMs);
        }

        pushedPlaying = nowPlaying;
        pushedTitle = title;
        pushedArtist = artist;
        pushedPositionMs = position;
        pushedDurationMs = duration;
        positionMs = position;
        durationMs = duration;

        boolean wasPlaying = playing;
        playing = nowPlaying;

        if (nowPlaying) {
            return new MediaStateResult(
                    true,
                    !wasPlaying,                      // acquire the wake/wifi locks on the transition
                    false,
                    true,                             // make sure the foreground service is up
                    !stateUnchanged || durationChanged, // metadata changed -> refresh session
                    true,
                    title,
                    artist,
                    position,
                    duration);
        }

        return new MediaStateResult(
                true,
                false,
                wasPlaying,               // release locks only if we were actually playing
                false,
                foregroundStarted && (!stateUnchanged || durationChanged),
                false,
                title,
                artist,
                position,
                duration);
    }

    long getPositionMs() {
        return positionMs;
    }

    long getDurationMs() {
        return durationMs;
    }

    boolean isPlaying() {
        return playing;
    }

    String getTitle() {
        return title;
    }

    String getArtist() {
        return artist;
    }
}
