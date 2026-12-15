package com.chiroot.personal;

/**
 * Pure-Java state machine for {@link PlaybackService}.
 *
 * <p>Tracks playback state, deduplicates repeated reports (while still retrying
 * a failed foreground-service promotion), and coordinates audio-focus handling
 * so transient focus loss (phone call, brief interruption) pauses without
 * abandoning audio focus and resumes automatically on focus gain.
 */
final class PlaybackStateTracker {

    /** AudioFocus constants mirrored so unit tests run without Android stubs. */
    static final int FOCUS_GAIN = 1;
    static final int FOCUS_LOSS = -1;
    static final int FOCUS_LOSS_TRANSIENT = -2;
    static final int FOCUS_LOSS_TRANSIENT_CAN_DUCK = -3;

    enum Command {
        NONE,
        PLAY,
        PAUSE
    }

    static final class MediaStateResult {
        final boolean applied;
        final boolean requestFocus;
        final boolean abandonFocus;
        final boolean acquireLocks;
        final boolean releaseLocks;
        final boolean ensureForeground;
        final boolean updateSessionAndNotification;
        final boolean nowPlaying;
        final String title;
        final String artist;

        MediaStateResult(boolean applied,
                         boolean requestFocus,
                         boolean abandonFocus,
                         boolean acquireLocks,
                         boolean releaseLocks,
                         boolean ensureForeground,
                         boolean updateSessionAndNotification,
                         boolean nowPlaying,
                         String title,
                         String artist) {
            this.applied = applied;
            this.requestFocus = requestFocus;
            this.abandonFocus = abandonFocus;
            this.acquireLocks = acquireLocks;
            this.releaseLocks = releaseLocks;
            this.ensureForeground = ensureForeground;
            this.updateSessionAndNotification = updateSessionAndNotification;
            this.nowPlaying = nowPlaying;
            this.title = title;
            this.artist = artist;
        }
    }

    static final class FocusResult {
        final Command command;
        final boolean abandonFocus;

        FocusResult(Command command, boolean abandonFocus) {
            this.command = command;
            this.abandonFocus = abandonFocus;
        }
    }

    private boolean playing;
    private boolean pushedPlaying;
    private String title = "";
    private String artist = "";
    private String pushedTitle = "";
    private String pushedArtist = "";
    private boolean resumeOnFocusGain;
    private boolean hasAudioFocus;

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
            return new MediaStateResult(false, false, false, false, false,
                    false, false, playing, title, artist);
        }

        pushedPlaying = nowPlaying;
        pushedTitle = title;
        pushedArtist = artist;

        boolean wasPlaying = playing;
        playing = nowPlaying;

        if (nowPlaying) {
            boolean transitionToPlaying = !wasPlaying;
            if (transitionToPlaying) {
                resumeOnFocusGain = false;
            }
            boolean needFocus = transitionToPlaying || !hasAudioFocus;
            return new MediaStateResult(
                    true,
                    needFocus,
                    false,
                    transitionToPlaying,
                    false,
                    true,
                    true,
                    true,
                    title,
                    artist);
        }

        // Only abandon audio focus when NOT paused for a transient focus loss;
        // abandoning it would prevent Android from delivering AUDIOFOCUS_GAIN.
        boolean abandon = wasPlaying && !resumeOnFocusGain && hasAudioFocus;
        if (wasPlaying && !resumeOnFocusGain) {
            resumeOnFocusGain = false;
        }
        return new MediaStateResult(
                true,
                false,
                abandon,
                false,
                wasPlaying,
                false,
                foregroundStarted,
                false,
                title,
                artist);
    }

    /** Records the outcome of {@code AudioManager.requestAudioFocus}. */
    void onFocusRequestResult(boolean granted) {
        hasAudioFocus = granted;
    }

    /** Records that audio focus was abandoned explicitly. */
    void onFocusAbandoned() {
        hasAudioFocus = false;
    }

    /**
     * Explicit user-initiated pause/stop (notification, headset, becoming noisy).
     * Clears any pending transient-focus auto-resume so playback will not restart
     * unexpectedly later.
     */
    boolean onExplicitPauseOrStop() {
        resumeOnFocusGain = false;
        boolean abandon = hasAudioFocus;
        hasAudioFocus = false;
        return abandon;
    }

    /** Explicit user-initiated play command. */
    void onExplicitPlay() {
        resumeOnFocusGain = false;
    }

    /** Handles an {@code AudioManager.OnAudioFocusChangeListener} callback. */
    FocusResult onAudioFocusChange(int focusChange) {
        switch (focusChange) {
            case FOCUS_LOSS:
                resumeOnFocusGain = false;
                boolean abandon = hasAudioFocus;
                hasAudioFocus = false;
                return new FocusResult(playing ? Command.PAUSE : Command.NONE, abandon);
            case FOCUS_LOSS_TRANSIENT:
            case FOCUS_LOSS_TRANSIENT_CAN_DUCK:
                if (playing) {
                    resumeOnFocusGain = true;
                    return new FocusResult(Command.PAUSE, false);
                }
                return new FocusResult(Command.NONE, false);
            case FOCUS_GAIN:
                hasAudioFocus = true;
                if (resumeOnFocusGain) {
                    resumeOnFocusGain = false;
                    return new FocusResult(Command.PLAY, false);
                }
                return new FocusResult(Command.NONE, false);
            default:
                return new FocusResult(Command.NONE, false);
        }
    }

    boolean isPlaying() {
        return playing;
    }

    boolean isResumeOnFocusGain() {
        return resumeOnFocusGain;
    }

    boolean hasAudioFocus() {
        return hasAudioFocus;
    }

    String getTitle() {
        return title;
    }

    String getArtist() {
        return artist;
    }
}
