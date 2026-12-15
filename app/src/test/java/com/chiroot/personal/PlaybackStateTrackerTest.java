package com.chiroot.personal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** Unit tests for {@link PlaybackStateTracker}. */
public class PlaybackStateTrackerTest {

    @Test
    public void initialPlayAcquiresLocksStartsForegroundAndUpdatesMetadata() {
        PlaybackStateTracker tracker = new PlaybackStateTracker();

        PlaybackStateTracker.MediaStateResult res =
                tracker.onMediaState(true, "Day 1", "Honne", false);

        assertTrue(res.applied);
        assertTrue(res.nowPlaying);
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

        // Foreground promotion failed earlier: identical report MUST retry.
        PlaybackStateTracker.MediaStateResult retry =
                tracker.onMediaState(true, "Song", "Artist", false);
        assertTrue(retry.applied);
        assertTrue(retry.ensureForeground);
        assertFalse(retry.acquireLocks);
        assertFalse(retry.releaseLocks);

        // Once foreground is started, identical report is deduped.
        PlaybackStateTracker.MediaStateResult dup =
                tracker.onMediaState(true, "Song", "Artist", true);
        assertFalse(dup.applied);
        assertTrue(dup.nowPlaying);
    }

    @Test
    public void trackMetadataChangeWhilePlayingUpdatesNotificationWithoutDroppingLocks() {
        PlaybackStateTracker tracker = new PlaybackStateTracker();
        tracker.onMediaState(true, "Track 1", "Artist A", true);

        PlaybackStateTracker.MediaStateResult next =
                tracker.onMediaState(true, "Track 2", "Artist B", true);

        assertTrue(next.applied);
        assertTrue(next.nowPlaying);
        assertFalse(next.acquireLocks);
        assertFalse(next.releaseLocks);
        assertTrue(next.ensureForeground);
        assertTrue(next.updateSessionAndNotification);
        assertEquals("Track 2", next.title);
        assertEquals("Artist B", next.artist);
    }

    @Test
    public void pauseReleasesLocksOnceAndIsDedupedAfterwards() {
        PlaybackStateTracker tracker = new PlaybackStateTracker();
        tracker.onMediaState(true, "Song", "Artist", true);

        PlaybackStateTracker.MediaStateResult paused =
                tracker.onMediaState(false, "Song", "Artist", true);
        assertTrue(paused.applied);
        assertTrue(paused.releaseLocks);
        assertFalse(paused.acquireLocks);
        assertFalse(paused.ensureForeground);
        assertTrue(paused.updateSessionAndNotification);
        assertFalse(tracker.isPlaying());

        // Repeated pause reports must not churn locks/notification.
        PlaybackStateTracker.MediaStateResult secondPause =
                tracker.onMediaState(false, "Song", "Artist", true);
        assertFalse(secondPause.applied);

        // Still paused but the foreground service is gone: notification skipped.
        PlaybackStateTracker.MediaStateResult noForeground =
                tracker.onMediaState(false, "Song", "Artist", false);
        assertFalse(noForeground.applied);
    }

    @Test
    public void pauseBeforeAnyPlayNeverReleasesLocks() {
        PlaybackStateTracker tracker = new PlaybackStateTracker();

        // A page can report "paused" before it ever played (page load, track
        // switch). No locks are held yet, so nothing may be released.
        PlaybackStateTracker.MediaStateResult res =
                tracker.onMediaState(false, "Day 1", "Honne", false);

        assertTrue(res.applied);
        assertFalse(res.releaseLocks);
        assertFalse(res.acquireLocks);
        assertFalse(res.ensureForeground);
        assertFalse(res.nowPlaying);

        // The very first report of the session is remembered, so a byte-for-byte
        // identical repeat is deduplicated.
        PlaybackStateTracker.MediaStateResult repeat =
                tracker.onMediaState(false, "Day 1", "Honne", false);
        assertFalse(repeat.applied);
    }

    @Test
    public void resumeAfterPauseAcquiresLocksAgain() {
        PlaybackStateTracker tracker = new PlaybackStateTracker();
        tracker.onMediaState(true, "Song", "Artist", true);
        tracker.onMediaState(false, "Song", "Artist", true);

        PlaybackStateTracker.MediaStateResult resumed =
                tracker.onMediaState(true, "Song", "Artist", true);

        assertTrue(resumed.applied);
        assertTrue(resumed.acquireLocks);
        assertFalse(resumed.releaseLocks);
        assertTrue(resumed.nowPlaying);
        assertTrue(tracker.isPlaying());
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
