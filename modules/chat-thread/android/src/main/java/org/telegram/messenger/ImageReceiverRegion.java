/*
 * Trimmed from Telegram Android ImageReceiver.drawDrawable.
 * GPL v2. See third_party/telegram-ui/NOTICE.md and COPYING.
 * Local bitmaps have already been corrected for EXIF rotation.
 */
package org.telegram.messenger;

import android.graphics.RectF;

public final class ImageReceiverRegion {
    public float left, top, right, bottom;

    public boolean calculate(float bitmapW, float bitmapH, float imageX, float imageY,
                             float imageW, float imageH, boolean isAspectFit) {
        if (bitmapW <= 0 || bitmapH <= 0 || imageW <= 0 || imageH <= 0) return false;
        float scaleW = bitmapW / imageW;
        float scaleH = bitmapH / imageH;
        if (isAspectFit) {
            float scale = Math.max(scaleW, scaleH);
            bitmapW /= scale;
            bitmapH /= scale;
        } else if (Math.abs(scaleW - scaleH) > 0.0005f) {
            if (bitmapW / scaleH > imageW) {
                bitmapW /= scaleH;
                bitmapH = imageH;
            } else {
                bitmapH /= scaleW;
                bitmapW = imageW;
            }
        } else {
            bitmapW = imageW;
            bitmapH = imageH;
        }
        left = imageX + (imageW - bitmapW) / 2;
        top = imageY + (imageH - bitmapH) / 2;
        right = imageX + (imageW + bitmapW) / 2;
        bottom = imageY + (imageH + bitmapH) / 2;
        return true;
    }

    public boolean set(int width, int height, RectF bounds, boolean fit, RectF drawRegion) {
        if (!calculate(width, height, bounds.left, bounds.top, bounds.width(), bounds.height(), fit)) return false;
        drawRegion.set(left, top, right, bottom);
        return true;
    }
}
