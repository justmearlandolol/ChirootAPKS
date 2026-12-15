package com.chiroot.personal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** Unit tests for {@link PlaybackStateTracker}. */
public class PlaybackStateTrackerTest {

    @Test
    public void initialPlayRequestsFocusAcquiresLocksAndStartsForeground() {
        PlaybackStateTracker tracker = new PlaybackStateTracker();

        PlaybackStateTracker.MediaStateResult res =
                tracker.onMediaState(true, "Day 1", "Honne", false);

        assertTrue(res.applied);
        assertTrue(res.nowPlaying);
        assertTrue(res.requestFocus);
        assertFalse(res.abandonFocus);
        assertTrue(res.acquireLocks);
        assertFalse(res.releaseLocks);
        assertTrue(res.ensureForeground);
        assertTrue(res.updateSessionAndNotification);
        assertTrue(tracker.isPlaying());
        assertEquals("Day 1", res.title);
        assertEquals("Honne", res.artist);
    }

    @Test
    public void duplicatePlayingReportDedupesWhenForegroundActiveButRetriesWhenNot() {
        PlaybackStateTracker tracker = new PlaybackStateTracker();
        tracker.onMediaState(true, "Song", "Artist", false);
        tracker.onFocusRequestResult(true);

        // Foreground promotion failed earlier: identical report MUST retry.
        PlaybackStateTracker.MediaStateResult retry =
                tracker.onMediaState(true, "Song", "Artist", false);
        assertTrue(retry.applied);
        assertTrue(retry.ensureForeground);
        assertFalse(retry.acquireLocks);

        // Once foreground is started, identical report is deduped.
        PlaybackStateTracker.MediaStateResult dup =
                tracker.onMediaState(true, "Song", "Artist", true);
        assertFalse(dup.applied);
    }

    @Test
    public void trackMetadataChangeWhilePlayingUpdatesNotificationWithoutDroppingLocks() {
        PlaybackStateTracker tracker = new PlaybackStateTracker();
        tracker.onMediaState(true, "Track 1", "Artist A", true);
        tracker.onFocusRequestResult(true);

        PlaybackStateTracker.MediaStateResult next =
                tracker.onMediaState(true, "Track 2", "Artist B", true);

        assertTrue(next.applied);
        assertTrue(next.nowPlaying);
        assertFalse(next.requestFocus);
        assertFalse(next.acquireLocks);
        assertFalse(next.releaseLocks);
        assertFalse(next.abandonFocus);
        assertTrue(next.updateSessionAndNotification);
        assertEquals("Track 2", next.title);
        assertEquals("Artist B", next.artist);
    }

    @Test
    public void transientFocusLossPausesKeepsFocusAndResumesOnFocusGain() {
        PlaybackStateTracker tracker = new PlaybackStateTracker();
        tracker.onMediaState(true, "Song", "Artist", true);
        tracker.onFocusRequestResult(true);

        PlaybackStateTracker.FocusResult loss =
                tracker.onAudioFocusChange(PlaybackStateTracker.FOCUS_LOSS_TRANSIENT);
        assertEquals(PlaybackStateTracker.Command.PAUSE, loss.command);
        assertFalse(loss.abandonFocus);
        assertTrue(tracker.isResumeOnFocusGain());

        // Page reports paused as a consequence of the transient loss: must NOT
        // abandon focus or clear resumeOnFocusGain, otherwise AUDIOFOCUS_GAIN
        // will never arrive to resume playback.
        PlaybackStateTracker.MediaStateResult paused =
                tracker.onMediaState(false, "Song", "Artist", true);
        assertTrue(paused.applied);
        assertTrue(paused.releaseLocks);
        assertFalse(paused.abandonFocus);
        assertTrue(tracker.isResumeOnFocusGain());
        assertTrue(tracker.hasAudioFocus());

        // Phone call ends -> AUDIOFOCUS_GAIN resumes playback.
        PlaybackStateTracker.FocusResult gain =
                tracker.onAudioFocusChange(PlaybackStateTracker.FOCUS_GAIN);
        assertEquals(PlaybackStateTracker.Command.PLAY, gain.command);
        assertFalse(tracker.isResumeOnFocusGain());
    }

    @Test
    public void transientCanDuckLossAlsoAutoResumesOnGain() {
        PlaybackStateTracker tracker = new PlaybackStateTracker();
        tracker.onMediaState(true, "Song", "Artist", true);
        tracker.onFocusRequestResult(true);

        PlaybackStateTracker.FocusResult duck =
                tracker.onAudioFocusChange(PlaybackStateTracker.FOCUS_LOSS_TRANSIENT_CAN_DUCK);
        assertEquals(PlaybackStateTracker.Command.PAUSE, duck.command);
        assertFalse(duck.abandonFocus);

        PlaybackStateTracker.MediaStateResult paused =
                tracker.onMediaState(false, "Song", "Artist", true);
        assertFalse(paused.abandonFocus);
        assertTrue(paused.releaseLocks);

        PlaybackStateTracker.FocusResult gain =
                tracker.onAudioFocusChange(PlaybackStateTracker.FOCUS_GAIN);
        assertEquals(PlaybackStateTracker.Command.PLAY, gain.command);
    }

    @Test
    public void userPauseDuringTransientLossCancelsAutoResumeAndAbandonsFocus() {
        PlaybackStateTracker tracker = new PlaybackStateTracker();
        tracker.onMediaState(true, "Song", "Artist", true);
        tracker.onFocusRequestResult(true);

        tracker.onAudioFocusChange(PlaybackStateTracker.FOCUS_LOSS_TRANSIENT);
        tracker.onMediaState(false, "Song", "Artist", true);
        assertTrue(tracker.isResumeOnFocusGain());

        // User taps Pause on the notification while the call is active.
        assertTrue(tracker.onExplicitPauseOrStop());
        assertFalse(tracker.isResumeOnFocusGain());
        assertFalse(tracker.hasAudioFocus());

        // Call ends -> must NOT unexpectedly resume playback.
        PlaybackStateTracker.FocusResult gain =
                tracker.onAudioFocusChange(PlaybackStateTracker.FOCUS_GAIN);
        assertEquals(PlaybackStateTracker.Command.NONE, gain.command);
    }

    @Test
    public void permanentFocusLossAbandonsFocusAndDoesNotAutoResume() {
        PlaybackStateTracker tracker = new PlaybackStateTracker();
        tracker.onMediaState(true, "Song", "Artist", true);
        tracker.onFocusRequestResult(true);

        PlaybackStateTracker.FocusResult loss =
                tracker.onAudioFocusChange(PlaybackStateTracker.FOCUS_LOSS);
        assertEquals(PlaybackStateTracker.Command.PAUSE, loss.command);
        assertTrue(loss.abandonFocus);
        assertFalse(tracker.isResumeOnFocusGain());

        PlaybackStateTracker.MediaStateResult paused =
                tracker.onMediaState(false, "Song", "Artist", true);
        assertTrue(paused.releaseLocks);
        assertFalse(paused.abandonFocus); // already abandoned

        PlaybackStateTracker.FocusResult gain =
                tracker.onAudioFocusChange(PlaybackStateTracker.FOCUS_GAIN);
        assertEquals(PlaybackStateTracker.Command.NONE, gain.command);
    }

    @Test
    public void normalPauseReleasesLocksAndAbandonsFocusOnce() {
        PlaybackStateTracker tracker = new PlaybackStateTracker();
        tracker.onMediaState(true, "Song", "Artist", true);
        tracker.onFocusRequestResult(true);

        PlaybackStateTracker.MediaStateResult paused =
                tracker.onMediaState(false, "Song", "Artist", true);
        assertTrue(paused.applied);
        assertTrue(paused.releaseLocks);
        assertTrue(paused.abandonFocus);

        // Simulate service calling abandonAudioFocus().
        tracker.onFocusAbandoned();
        assertFalse(tracker.hasAudioFocus());

        // Subsequent pause report is deduped.
        PlaybackStateTracker.MediaStateResult secondPause =
                tracker.onMediaState(false, "Song", "Artist", true);
        assertFalse(secondPause.applied);
    }

    @Test
    public void explicitPauseWhilePlayingPreventsStaleAutoResume() {
        PlaybackStateTracker tracker = new PlaybackStateTracker();
        tracker.onMediaState(true, "Song", "Artist", true);
        tracker.onFocusRequestResult(true);

        assertTrue(tracker.onExplicitPauseOrStop());
        PlaybackStateTracker.MediaStateResult paused =
                tracker.onMediaState(false, "Song", "Artist", true);
        assertTrue(paused.releaseLocks);
        assertFalse(paused.abandonFocus); // already abandoned by explicit pause
        assertFalse(tracker.isResumeOnFocusGain());
    }

    @Test
    public void focusGainWhenNotWaitingIsIgnored() {
        PlaybackStateTracker tracker = new PlaybackStateTracker();
        PlaybackStateTracker.FocusResult gain =
                tracker.onAudioFocusChange(PlaybackStateTracker.FOCUS_GAIN);
        assertEquals(PlaybackStateTracker.Command.NONE, gain.command);
    }

    @Test
    public void nullTitleAndArtistNormalizeToEmptyStrings() {
        PlaybackStateTracker tracker = new PlaybackStateTracker();
        PlaybackStateTracker.MediaStateResult res =
                tracker.onMediaState(true, null, null, false);
        assertEquals("", res.title);
        assertEquals("", res.artist);
        assertEquals("", tracker.getTitle());
        assertEquals("", tracker.getArtist());
    }
}
