package com.chiroot.personal;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * Regression guards for the playback path.
 *
 * <p>These are source-level assertions on purpose: the two invariants they pin
 * cannot be exercised by a JVM unit test (they are about Android's audio-focus
 * arbitration and about the website's own player state), but both were the
 * cause of "play does nothing" and are easy to reintroduce by accident.
 */
public class PlaybackRegressionGuardTest {

    private static boolean exists(String relativePath) {
        for (String base : new String[]{"", "app/", "../"}) {
            if (new File(base + relativePath).isFile()) {
                return true;
            }
        }
        return false;
    }

    private static String read(String relativePath) throws IOException {
        // Gradle runs unit tests with the module directory (app/) as the
        // working directory; allow running from the repository root too.
        String[] bases = {"", "app/", "../"};
        for (String base : bases) {
            File file = new File(base + relativePath);
            if (file.isFile()) {
                return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            }
        }
        throw new IOException("not found: " + relativePath);
    }

    /**
     * The audio is rendered by Chromium inside the WebView, which already holds
     * system audio focus for the page's {@code <audio>} element. A second focus
     * request from our own service steals focus from Chromium, which pauses the
     * page on the resulting focus loss - the app then sees "paused", releases
     * its locks and abandons focus, and every Play press stops itself a fraction
     * of a second later.
     */
    @Test
    public void playbackServiceNeverTakesAudioFocusFromTheWebView() throws IOException {
        String source = read("src/main/java/com/chiroot/personal/PlaybackService.java");

        assertFalse("PlaybackService must not request audio focus",
                source.contains("requestAudioFocus"));
        assertFalse("PlaybackService must not abandon audio focus",
                source.contains("abandonAudioFocus"));
        assertFalse("PlaybackService must not build an AudioFocusRequest",
                source.contains("AudioFocusRequest"));
        assertFalse("PlaybackService must not listen for focus changes",
                source.contains("OnAudioFocusChangeListener"));
    }

    /**
     * The page keeps its own {@code isPlaying} flag and its Play button is a
     * toggle ({@code isPlaying ? pause() : play()}). Pausing the {@code <audio>}
     * element behind the page's back leaves that flag stale, so the page's own
     * Play button then pauses instead of playing: the first tap after a native
     * pause does nothing. The bridge must drive the site player API
     * ({@code window.__chirootPlayerNav}) before falling back to raw element
     * control.
     */
    @Test
    public void mediaBridgeDrivesTheSitePlayerApi() throws IOException {
        String bridge = read("src/main/assets/mediabridge.js");

        assertTrue("bridge must use the site player API",
                bridge.contains("__chirootPlayerNav"));
        assertTrue("bridge must fall back to the site's real control ids",
                bridge.contains("btn-play"));
        assertTrue("bridge must fall back to the site's real next control",
                bridge.contains("btn-next"));
        assertTrue("bridge must fall back to the site's real previous control",
                bridge.contains("btn-prev"));
    }

    /**
     * The media notification must show the official Chiroot logo, the real
     * track length and the real position. The old build showed the generic
     * star, "Tidak ada lagu diputar" and a permanent 00:00.
     */
    @Test
    public void mediaNotificationUsesOfficialArtworkAndRealProgress() throws IOException {
        String service = read("src/main/java/com/chiroot/personal/PlaybackService.java");

        assertTrue("notification must set the official logo as large icon",
                service.contains("setLargeIcon"));
        assertTrue("artwork must come from the logo bitmap",
                service.contains("R.drawable.ic_media_art"));
        assertTrue("lock-screen artwork must be attached to the session",
                service.contains("METADATA_KEY_ART"));
        assertTrue("session metadata must carry the track duration",
                service.contains("METADATA_KEY_DURATION"));
        assertTrue("playback state must use the reported position",
                service.contains("getPositionMs()"));
    }

    /** The small icon must be the Chiroot mark, not the old generic star. */
    @Test
    public void notificationSmallIconIsTheChirootMark() {
        for (String bucket : new String[]{"mdpi", "hdpi", "xhdpi", "xxhdpi", "xxxhdpi"}) {
            assertTrue("missing drawable-" + bucket + "/ic_notification.png",
                    exists("src/main/res/drawable-" + bucket + "/ic_notification.png"));
        }
        assertFalse("the generic 8-point star vector must not come back",
                exists("src/main/res/drawable/ic_notification.xml"));
    }

    /** Position, duration and real titles have to reach the native side. */
    @Test
    public void mediaBridgeReportsPositionDurationAndTrackInfo() throws IOException {
        String bridge = read("src/main/assets/mediabridge.js");

        assertTrue("bridge must report the element position",
                bridge.contains("secondsToMs(el.currentTime)"));
        assertTrue("bridge must report the element duration",
                bridge.contains("secondsToMs(el.duration)"));
        assertTrue("progress ticks must be reported",
                bridge.contains("'timeupdate'"));
        assertTrue("title/artist must come from the site's now-playing labels",
                bridge.contains("readTextById('song-title')")
                        && bridge.contains("readTextById('artist-name')"));
    }
}
