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
                tracker.onMediaState(true, "Day 1", "Honne", 0L, 0L, false);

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
        tracker.onMediaState(true, "Song", "Artist", 0L, 0L, false);

        // Foreground promotion failed earlier: identical report MUST retry.
        PlaybackStateTracker.MediaStateResult retry =
                tracker.onMediaState(true, "Song", "Artist", 0L, 0L, false);
        assertTrue(retry.applied);
        assertTrue(retry.ensureForeground);
        assertFalse(retry.acquireLocks);
        assertFalse(retry.releaseLocks);

        // Once foreground is started, identical report is deduped.
        PlaybackStateTracker.MediaStateResult dup =
                tracker.onMediaState(true, "Song", "Artist", 0L, 0L, true);
        assertFalse(dup.applied);
        assertTrue(dup.nowPlaying);
    }

    @Test
    public void trackMetadataChangeWhilePlayingUpdatesNotificationWithoutDroppingLocks() {
        PlaybackStateTracker tracker = new PlaybackStateTracker();
        tracker.onMediaState(true, "Track 1", "Artist A", 0L, 0L, true);

        PlaybackStateTracker.MediaStateResult next =
                tracker.onMediaState(true, "Track 2", "Artist B", 0L, 0L, true);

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
        tracker.onMediaState(true, "Song", "Artist", 0L, 0L, true);

        PlaybackStateTracker.MediaStateResult paused =
                tracker.onMediaState(false, "Song", "Artist", 0L, 0L, true);
        assertTrue(paused.applied);
        assertTrue(paused.releaseLocks);
        assertFalse(paused.acquireLocks);
        assertFalse(paused.ensureForeground);
        assertTrue(paused.updateSessionAndNotification);
        assertFalse(tracker.isPlaying());

        // Repeated pause reports must not churn locks/notification.
        PlaybackStateTracker.MediaStateResult secondPause =
                tracker.onMediaState(false, "Song", "Artist", 0L, 0L, true);
        assertFalse(secondPause.applied);

        // Still paused but the foreground service is gone: notification skipped.
        PlaybackStateTracker.MediaStateResult noForeground =
                tracker.onMediaState(false, "Song", "Artist", 0L, 0L, false);
        assertFalse(noForeground.applied);
    }

    @Test
    public void pauseBeforeAnyPlayNeverReleasesLocks() {
        PlaybackStateTracker tracker = new PlaybackStateTracker();

        // A page can report "paused" before it ever played (page load, track
        // switch). No locks are held yet, so nothing may be released.
        PlaybackStateTracker.MediaStateResult res =
                tracker.onMediaState(false, "Day 1", "Honne", 0L, 0L, false);

        assertTrue(res.applied);
        assertFalse(res.releaseLocks);
        assertFalse(res.acquireLocks);
        assertFalse(res.ensureForeground);
        assertFalse(res.nowPlaying);

        // The very first report of the session is remembered, so a byte-for-byte
        // identical repeat is deduplicated.
        PlaybackStateTracker.MediaStateResult repeat =
                tracker.onMediaState(false, "Day 1", "Honne", 0L, 0L, false);
        assertFalse(repeat.applied);
    }

    @Test
    public void resumeAfterPauseAcquiresLocksAgain() {
        PlaybackStateTracker tracker = new PlaybackStateTracker();
        tracker.onMediaState(true, "Song", "Artist", 0L, 0L, true);
        tracker.onMediaState(false, "Song", "Artist", 0L, 0L, true);

        PlaybackStateTracker.MediaStateResult resumed =
                tracker.onMediaState(true, "Song", "Artist", 0L, 0L, true);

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
                tracker.onMediaState(true, null, null, 0L, 0L, false);
        assertEquals("", res.title);
        assertEquals("", res.artist);
        assertEquals("", tracker.getTitle());
        assertEquals("", tracker.getArtist());
    }

    @Test
    public void positionUpdatesRefreshTheLockScreenWithoutRebuildingTheNotification() {
        PlaybackStateTracker tracker = new PlaybackStateTracker();
        tracker.onMediaState(true, "Day 1", "Honne", 1200L, 214000L, true);

        // Same track, one second later: the seek bar must move, the notification
        // must not be rebuilt on every tick.
        PlaybackStateTracker.MediaStateResult tick =
                tracker.onMediaState(true, "Day 1", "Honne", 2200L, 214000L, true);

        assertTrue(tick.applied);
        assertTrue(tick.nowPlaying);
        assertFalse("a plain position tick must not churn the notification",
                tick.updateSessionAndNotification);
        assertFalse(tick.acquireLocks);
        assertFalse(tick.releaseLocks);
        assertEquals(2200L, tick.positionMs);
        assertEquals(214000L, tick.durationMs);
        assertEquals(2200L, tracker.getPositionMs());
        assertEquals(214000L, tracker.getDurationMs());
    }

    @Test
    public void durationIsPublishedAsSoonAsThePageKnowsIt() {
        PlaybackStateTracker tracker = new PlaybackStateTracker();
        // Metadata event often arrives before the media element knows its length.
        tracker.onMediaState(true, "Day 1", "Honne", 0L, 0L, true);

        PlaybackStateTracker.MediaStateResult withDuration =
                tracker.onMediaState(true, "Day 1", "Honne", 0L, 214000L, true);

        assertTrue(withDuration.applied);
        assertTrue("duration is metadata: it must refresh the session",
                withDuration.updateSessionAndNotification);
        assertEquals(214000L, withDuration.durationMs);
    }

    @Test
    public void identicalProgressTickIsDeduplicated() {
        PlaybackStateTracker tracker = new PlaybackStateTracker();
        tracker.onMediaState(true, "Day 1", "Honne", 5000L, 214000L, true);

        PlaybackStateTracker.MediaStateResult duplicate =
                tracker.onMediaState(true, "Day 1", "Honne", 5000L, 214000L, true);

        assertFalse(duplicate.applied);
    }

    @Test
    public void positionReportsWhilePausedAreIgnored() {
        PlaybackStateTracker tracker = new PlaybackStateTracker();
        tracker.onMediaState(true, "Day 1", "Honne", 5000L, 214000L, true);
        tracker.onMediaState(false, "Day 1", "Honne", 5000L, 214000L, true);

        PlaybackStateTracker.MediaStateResult pausedTick =
                tracker.onMediaState(false, "Day 1", "Honne", 9000L, 214000L, true);

        assertFalse(pausedTick.applied);
        assertEquals(5000L, tracker.getPositionMs());
    }

    @Test
    public void negativePositionAndDurationAreClampedToZero() {
        PlaybackStateTracker tracker = new PlaybackStateTracker();

        PlaybackStateTracker.MediaStateResult res =
                tracker.onMediaState(true, "Day 1", "Honne", -5L, -1L, false);

        assertEquals(0L, res.positionMs);
        assertEquals(0L, res.durationMs);
    }
}
