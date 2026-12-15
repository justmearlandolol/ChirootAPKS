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

        MediaStateResult(boolean applied,
                         boolean acquireLocks,
                         boolean releaseLocks,
                         boolean ensureForeground,
                         boolean updateSessionAndNotification,
                         boolean nowPlaying,
                         String title,
                         String artist) {
            this.applied = applied;
            this.acquireLocks = acquireLocks;
            this.releaseLocks = releaseLocks;
            this.ensureForeground = ensureForeground;
            this.updateSessionAndNotification = updateSessionAndNotification;
            this.nowPlaying = nowPlaying;
            this.title = title;
            this.artist = artist;
        }
    }

    private boolean playing;
    private boolean pushedPlaying;
    private String title = "";
    private String artist = "";
    private String pushedTitle = "";
    private String pushedArtist = "";

    /**
     * Handles a media-state report from the WebView bridge.
     *
     * @param nowPlaying        whether media is actively playing
     * @param newTitle          current track title (nullable)
     * @param newArtist         current track artist (nullable)
     * @param foregroundStarted whether the service is currently promoted
     */
    MediaStateResult onMediaState(boolean nowPlaying,
                                  String newTitle,
                                  String newArtist,
                                  boolean foregroundStarted) {
        title = newTitle == null ? "" : newTitle;
        artist = newArtist == null ? "" : newArtist;

        // Deduplicate identical reports, but always retry promoting to the
        // foreground while media is playing and promotion has not succeeded.
        boolean unchanged = nowPlaying == pushedPlaying
                && title.equals(pushedTitle)
                && artist.equals(pushedArtist);
        if (unchanged && (!nowPlaying || foregroundStarted)) {
            return new MediaStateResult(false, false, false, false,
                    false, playing, title, artist);
        }

        pushedPlaying = nowPlaying;
        pushedTitle = title;
        pushedArtist = artist;

        boolean wasPlaying = playing;
        playing = nowPlaying;

        if (nowPlaying) {
            return new MediaStateResult(
                    true,
                    !wasPlaying,   // acquire the wake/wifi locks on the transition
                    false,
                    true,
                    true,
                    true,
                    title,
                    artist);
        }

        return new MediaStateResult(
                true,
                false,
                wasPlaying,        // release locks only if we were actually playing
                false,
                foregroundStarted,
                false,
                title,
                artist);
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
