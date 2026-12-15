package com.chiroot.personal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** Unit tests for {@link BackgroundAudioPolicy}. */
public class BackgroundAudioPolicyTest {

    private static final int VISIBLE = 0;
    private static final int INVISIBLE = 4;
    private static final int GONE = 8;

    @Test
    public void screenOffWhileNotPlayingForwardsRealVisibility() {
        BackgroundAudioPolicy policy = new BackgroundAudioPolicy(VISIBLE);

        assertEquals(GONE, policy.onWindowVisibilityChanged(GONE));
        assertEquals(GONE, policy.getLastRealVisibility());
        assertEquals(INVISIBLE, policy.onWindowVisibilityChanged(INVISIBLE));
        assertEquals(VISIBLE, policy.onWindowVisibilityChanged(VISIBLE));
    }

    @Test
    public void screenOffWhilePlayingKeepsEffectiveVisibilityVisible() {
        BackgroundAudioPolicy policy = new BackgroundAudioPolicy(VISIBLE);
        assertNull(policy.setKeepAwake(true));

        assertEquals(VISIBLE, policy.onWindowVisibilityChanged(GONE));
        assertEquals(GONE, policy.getLastRealVisibility());
        assertEquals(VISIBLE, policy.onWindowVisibilityChanged(INVISIBLE));
        assertEquals(INVISIBLE, policy.getLastRealVisibility());
    }

    @Test
    public void pausingWhileScreenOffForwardsDeferredRealVisibility() {
        BackgroundAudioPolicy policy = new BackgroundAudioPolicy(VISIBLE);
        policy.setKeepAwake(true);
        policy.onWindowVisibilityChanged(GONE);

        assertEquals(Integer.valueOf(GONE), policy.setKeepAwake(false));
        assertFalse(policy.isKeepAwake());
        assertNull(policy.setKeepAwake(false)); // idempotent
    }

    @Test
    public void resumingFromLockScreenRestoresEffectiveVisible() {
        BackgroundAudioPolicy policy = new BackgroundAudioPolicy(VISIBLE);
        policy.onWindowVisibilityChanged(GONE);

        assertEquals(Integer.valueOf(VISIBLE), policy.setKeepAwake(true));
        assertTrue(policy.isKeepAwake());
        assertNull(policy.setKeepAwake(true)); // idempotent
    }

    @Test
    public void togglingKeepAwakeWhileWindowActuallyVisibleDispatchesNothing() {
        BackgroundAudioPolicy policy = new BackgroundAudioPolicy(VISIBLE);

        assertNull(policy.setKeepAwake(true));
        assertNull(policy.setKeepAwake(false));
    }

    @Test
    public void screenTurnsBackOnClearsDeferredState() {
        BackgroundAudioPolicy policy = new BackgroundAudioPolicy(VISIBLE);
        policy.setKeepAwake(true);
        policy.onWindowVisibilityChanged(GONE);

        assertEquals(VISIBLE, policy.onWindowVisibilityChanged(VISIBLE));
        assertEquals(VISIBLE, policy.getLastRealVisibility());
        assertNull(policy.setKeepAwake(false));
    }
}
