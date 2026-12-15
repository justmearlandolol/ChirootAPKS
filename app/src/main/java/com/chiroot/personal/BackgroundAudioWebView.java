package com.chiroot.personal;

import android.content.Context;
import android.util.AttributeSet;
import android.view.View;
import android.webkit.WebView;

/**
 * WebView subclass that keeps Chromium's window visibility set to
 * {@link View#VISIBLE} while audio is actively playing, preventing Android
 * WebView from suspending {@code AudioContext}, timers, or media playback when
 * the screen turns off or the app moves to the background.
 *
 * <p>When playback pauses or the activity is finishing, the real window
 * visibility is forwarded immediately so Chromium does not keep resources
 * awake unnecessarily.
 */
public class BackgroundAudioWebView extends WebView {

    private final BackgroundAudioPolicy policy = new BackgroundAudioPolicy(View.VISIBLE);

    public BackgroundAudioWebView(Context context) {
        super(context);
    }

    public BackgroundAudioWebView(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    public BackgroundAudioWebView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(policy.onWindowVisibilityChanged(visibility));
    }

    /** Called on the main thread when playback state or teardown state changes. */
    public void setKeepAwakeForAudio(boolean active) {
        Integer effective = policy.setKeepAwake(active);
        if (effective != null) {
            super.onWindowVisibilityChanged(effective);
        }
    }
}
