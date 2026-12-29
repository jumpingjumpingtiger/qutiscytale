/*
 * Adapted from Telegram Android ui/TextMessageEnterTransition.java, onDraw.
 * GPL v2. See third_party/telegram-ui/NOTICE.md and COPYING.
 * Local coordinates replace ChatActivity and the protocol-specific message view.
 */
package org.telegram.ui;

import android.graphics.*;
import org.telegram.ui.Components.CubicBezierInterpolator;
import org.telegram.ui.Components.TextEnterGeometry;
import org.telegram.ui.recyclerview.ChatListItemAnimator;

public final class TextMessageEnterTransition {
    public interface Cell {
        void draw(Canvas canvas, RectF bounds, RectF target, float vertical, float horizontal, float alpha);
    }

    private final Matrix gradientMatrix = new Matrix();
    private final Paint gradientPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final LinearGradient gradientShader;
    private final RectF bounds = new RectF();
    private final float density;

    public TextMessageEnterTransition(float density) {
        this.density = density;
        gradientPaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_IN));
        gradientShader = new LinearGradient(0, dp(12), 0, 0, 0, 0xFF000000, Shader.TileMode.CLAMP);
        gradientPaint.setShader(gradientShader);
    }

    private int dp(int value) { return (int) Math.ceil(density * value); }

    public void onDraw(Canvas canvas, Cell cell, RectF from, RectF target,
                       float fraction, int width, int height, float listTop, float listViewBottom) {
        float progress = ChatListItemAnimator.DEFAULT_INTERPOLATOR.getInterpolation(fraction);
        float alphaProgress = TextEnterGeometry.alphaProgress(fraction);
        float p2 = CubicBezierInterpolator.EASE_OUT_QUINT.getInterpolation(fraction);
        float progressX = CubicBezierInterpolator.EASE_OUT.getInterpolation(p2);
        int clipBottom = (int) (height * (1f - progressX) + listViewBottom * progressX);
        TextEnterGeometry.interpolate(from, target, progress, progressX, bounds);

        int checkpoint = canvas.save();
        canvas.clipRect(0, listTop, width, height);
        boolean clipBottomWithAlpha = target.bottom > listViewBottom + dp(4)
                && bounds.bottom > clipBottom && height > 0;
        if (clipBottomWithAlpha) {
            canvas.saveLayerAlpha(0, Math.max(0, bounds.top - dp(4)), width, height, 255);
        }
        cell.draw(canvas, bounds, target, progress, progressX, alphaProgress);
        if (clipBottomWithAlpha) {
            gradientMatrix.setTranslate(0, clipBottom);
            gradientShader.setLocalMatrix(gradientMatrix);
            canvas.drawRect(0, clipBottom, width, height, gradientPaint);
        }
        canvas.restoreToCount(checkpoint);
    }
}
