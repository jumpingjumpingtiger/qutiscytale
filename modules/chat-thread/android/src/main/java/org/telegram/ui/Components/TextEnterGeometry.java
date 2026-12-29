/*
 * Adapted from Telegram Android TextMessageEnterTransition.onDraw.
 * Copyright Telegram FZ-LLC. Licensed under GNU GPL v2 or later.
 * See third_party/telegram-ui/COPYING and NOTICE.md.
 */
package org.telegram.ui.Components;

import android.graphics.RectF;

/** Geometry of the sending bubble in host coordinates. */
public final class TextEnterGeometry {
    private TextEnterGeometry() {}

    // TextMessageEnterTransition.onDraw uses the first 40% of the
    // transition for the source/destination crossfade.
    public static float alphaProgress(float progress) {
        return progress > .4f ? 1f : Math.max(0f, progress / .4f);
    }

    public static void interpolate(RectF from, RectF to, float progress,
                                   float horizontal, RectF out) {
        float p = Math.max(0f, Math.min(1f, progress));
        float x = Math.max(0f, Math.min(1f, horizontal));
        out.set(from.left + (to.left - from.left) * x,
                from.top * (1f - p) + to.top * p,
                from.right + (to.right - from.right) * x,
                from.bottom * (1f - p) + to.bottom * p);
    }
}
