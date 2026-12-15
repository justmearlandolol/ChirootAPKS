package com.chiroot.personal;

/**
 * Pure-Java policy deciding what window visibility to report to Chromium's
 * {@code WebView} while audio is playing.
 *
 * <p>When the screen turns off or the user switches apps, Android dispatches
 * {@code onWindowVisibilityChanged(View.GONE/INVISIBLE)} to the WebView.
 * Chromium WebView treats that as the page becoming hidden and can suspend
 * Web Audio ({@code AudioContext}), throttle timers, or interrupt background
 * playback. While audio is actively playing (and the activity is not
 * finishing), this policy keeps the reported visibility at {@code VISIBLE};
 * once playback pauses or the activity finishes, it forwards the real
 * visibility so Chromium releases background resources normally.
 */
final class BackgroundAudioPolicy {

    private final int visibleValue;
    private int lastRealVisibility;
    private boolean keepAwake;

    BackgroundAudioPolicy(int visibleValue) {
        this.visibleValue = visibleValue;
        this.lastRealVisibility = visibleValue;
    }

    /**
     * Records a real window visibility event from Android and returns the
     * visibility value that should be forwarded to {@code super.onWindowVisibilityChanged}.
     */
    int onWindowVisibilityChanged(int realVisibility) {
        lastRealVisibility = realVisibility;
        if (keepAwake && realVisibility != visibleValue) {
            return visibleValue;
        }
        return realVisibility;
    }

    /**
     * Updates whether background audio needs the WebView window to stay marked
     * visible. Returns the visibility value to dispatch to
     * {@code super.onWindowVisibilityChanged}, or {@code null} if no update
     * should be dispatched right now.
     */
    Integer setKeepAwake(boolean active) {
        if (keepAwake == active) {
            return null;
        }
        keepAwake = active;
        if (lastRealVisibility == visibleValue) {
            return null;
        }
        return active ? visibleValue : lastRealVisibility;
    }

    boolean isKeepAwake() {
        return keepAwake;
    }

    int getLastRealVisibility() {
        return lastRealVisibility;
    }
}
