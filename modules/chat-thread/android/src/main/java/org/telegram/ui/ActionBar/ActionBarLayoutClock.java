/*
 * Trimmed from Telegram Android ActionBarLayout.startLayoutAnimation.
 * GPL v2. See third_party/telegram-ui/NOTICE.md and COPYING.
 * Android Choreographer provides the frame timestamps.
 */
package org.telegram.ui.ActionBar;

public final class ActionBarLayoutClock {
    private long lastFrameTime;
    private float animationProgress;
    private boolean first = true;
    private final float duration;

    public ActionBarLayoutClock(long now, float duration) {
        lastFrameTime = now;
        this.duration = duration;
    }

    public float advance(long newTime) {
        long dt = Math.max(0L, newTime - lastFrameTime);
        if (dt > 40 && first) {
            dt = 0;
        } else if (dt > 18) {
            dt = 18;
        }
        first = false;
        lastFrameTime = Math.max(lastFrameTime, newTime);
        if (duration <= 0) return 1f;
        animationProgress += dt / duration;
        if (animationProgress > 1.0f) animationProgress = 1.0f;
        return animationProgress;
    }
}
