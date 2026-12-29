/*
 * Adapted from Telegram Android MessageDrawable.generatePath.
 * GNU GPL v2. See third_party/telegram-ui/COPYING and NOTICE.md.
 * Upstream revision 4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7.
 */
package org.telegram.ui.ActionBar;

import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;

/** Telegram bubble path geometry for a fully visible local message cell. */
public final class TelegramBubblePath {
    private static final int TYPE_MEDIA = 1, TYPE_PREVIEW = 2;
    private final RectF rect = new RectF();
    private final Rect bounds = new Rect();
    private final float density;
    private boolean isOut, isTopNear, isBottomNear, botButtonsBottom;
    private boolean drawFullBubble = true;
    private int currentType, topY, currentBackgroundHeight;

    public TelegramBubblePath(float density) {
        this.density = density;
    }

    private int dp(float value) {
        return (int) Math.ceil(density * value);
    }

    /** Bounds describe the body, excluding the optional tail. Reuse the output path. */
    public void build(Path output, RectF body, boolean outgoing, boolean media,
                      boolean joinedTop, boolean joinedBottom) {
        output.rewind();
        if (body.isEmpty()) return;
        isOut = outgoing;
        isTopNear = joinedTop;
        isBottomNear = joinedBottom;
        botButtonsBottom = false;
        currentType = media || joinedBottom ? TYPE_MEDIA : 0;
        int padding = dp(2);
        int tail = currentType == TYPE_MEDIA ? padding : dp(8);
        bounds.set(
            (int) Math.floor(body.left) - (outgoing ? padding : tail),
            (int) Math.floor(body.top) - padding,
            (int) Math.ceil(body.right) + (outgoing ? tail : padding),
            (int) Math.ceil(body.bottom) + padding);
        generatePath(output, bounds, padding, dp(17), dp(6), dp(6),
            Math.max(bounds.top, 0), true, true, true);
    }

    /** Interpolate the two sender-side corners and the tail independently.
     * Both sides use mirrored coordinates. At rest use the original path. */
    public void morph(Path path, RectF body, boolean outgoing, boolean media,
                      float topJoin, float bottomJoin) {
        if ((topJoin == 0 || topJoin == 1) && (bottomJoin == 0 || bottomJoin == 1)) {
            build(path, body, outgoing, media, topJoin == 1, bottomJoin == 1);
            return;
        }
        float r = Math.min(dp(17), Math.min(body.width(), body.height()) / 2f);
        float small = Math.min(dp(6), r);
        float rt = r + (small - r) * topJoin;
        float rb = small + (r - small) * (media ? 1f - bottomJoin : 0f);
        float tail = media ? 0f : 1f - bottomJoin;
        float x = outgoing ? body.right : body.left;
        float far = outgoing ? body.left : body.right;
        float d = outgoing ? 1f : -1f;
        float y = body.bottom, top = body.top;
        float end = x + d * (dp(5.4f) * tail - rb * (1 - tail));
        path.rewind();
        path.moveTo(end, y);
        path.lineTo(far + d * r, y);
        path.quadTo(far, y, far, y - r);
        path.lineTo(far, top + r);
        path.quadTo(far, top, far + d * r, top);
        path.lineTo(x - d * rt, top);
        path.quadTo(x, top, x, top + rt);
        path.lineTo(x, y - rb - dp(3) * tail);
        path.cubicTo(x, y - rb * .45f, end + d * rb * (.55f - 1.1f * tail), y, end, y);
        path.close();
    }

    private void generatePath(Path path, Rect bounds, int padding, int rad, int smallRad, int nearRad, int top, boolean drawFullBottom, boolean drawFullTop, boolean customPaint) {
        path.rewind();
        int heightHalf = (bounds.height() - padding) >> 1;
        if (rad > heightHalf) {
            rad = heightHalf;
        }
        if (isOut) {
            // LEFT-BOTTOM <- RIGHT-BOTTOM
            if (drawFullBubble || currentType == TYPE_PREVIEW || customPaint || drawFullBottom) {
                int radToUse = botButtonsBottom ? nearRad : rad;
                if (currentType == TYPE_MEDIA) {
                    path.moveTo(bounds.right - dp(8) - radToUse, bounds.bottom - padding);
                } else {
                    path.moveTo(bounds.right - dp(2.6f), bounds.bottom - padding);
                }
                path.lineTo(bounds.left + padding + radToUse, bounds.bottom - padding);
                rect.set(bounds.left + padding, bounds.bottom - padding - radToUse * 2, bounds.left + padding + radToUse * 2, bounds.bottom - padding);
                path.arcTo(rect, 90, 90, false);
            } else {
                path.moveTo(bounds.right - dp(8), top - topY + currentBackgroundHeight);
                path.lineTo(bounds.left + padding, top - topY + currentBackgroundHeight);
            }
            if (drawFullBubble || currentType == TYPE_PREVIEW || customPaint || drawFullTop) {
                // LEFT-BOTTOM -> LEFT-TOP
                path.lineTo(bounds.left + padding, bounds.top + padding + rad);
                rect.set(bounds.left + padding, bounds.top + padding, bounds.left + padding + rad * 2, bounds.top + padding + rad * 2);
                path.arcTo(rect, 180, 90, false);

                // LEFT-TOP -> RIGHT-TOP
                int radToUse = isTopNear ? nearRad : rad;
                if (currentType == TYPE_MEDIA) {
                    path.lineTo(bounds.right - padding - radToUse, bounds.top + padding);
                    rect.set(bounds.right - padding - radToUse * 2, bounds.top + padding, bounds.right - padding, bounds.top + padding + radToUse * 2);
                } else {
                    path.lineTo(bounds.right - dp(8) - radToUse, bounds.top + padding);
                    rect.set(bounds.right - dp(8) - radToUse * 2, bounds.top + padding, bounds.right - dp(8), bounds.top + padding + radToUse * 2);
                }
                path.arcTo(rect, 270, 90, false);
            } else {
                // LEFT-BOTTOM -> LEFT-TOP
                path.lineTo(bounds.left + padding, top - topY - dp(2));

                // LEFT-TOP -> RIGHT-TOP
                if (currentType == TYPE_MEDIA) {
                    path.lineTo(bounds.right - padding, top - topY - dp(2));
                } else {
                    path.lineTo(bounds.right - dp(8), top - topY - dp(2));
                }
            }
            // RIGHT-TOP -> RIGHT-BOTTOM
            if (currentType == TYPE_MEDIA) {
                if (customPaint || drawFullBottom) {
                    int radToUse = isBottomNear ? nearRad : rad;

                    path.lineTo(bounds.right - padding, bounds.bottom - padding - radToUse);
                    rect.set(bounds.right - padding - radToUse * 2, bounds.bottom - padding - radToUse * 2, bounds.right - padding, bounds.bottom - padding);
                    path.arcTo(rect, 0, 90, false);
                } else {
                    path.lineTo(bounds.right - padding, top - topY + currentBackgroundHeight);
                }
            } else {
                if (drawFullBubble || currentType == TYPE_PREVIEW || customPaint || drawFullBottom) {
                    path.lineTo(bounds.right - dp(8), bounds.bottom - padding - smallRad - dp(3));
                    rect.set(bounds.right - dp(8), bounds.bottom - padding - smallRad * 2 - dp(9), bounds.right - dp(7) + smallRad * 2, bounds.bottom - padding - dp(1));
                    path.arcTo(rect, 180, -83, false);
                } else {
                    path.lineTo(bounds.right - dp(8), top - topY + currentBackgroundHeight);
                }
            }
        } else {
            if (drawFullBubble || currentType == TYPE_PREVIEW || customPaint || drawFullBottom) {
                int radToUse = botButtonsBottom ? nearRad : rad;

                if (currentType == TYPE_MEDIA) {
                    path.moveTo(bounds.left + dp(8) + radToUse, bounds.bottom - padding);
                } else {
                    path.moveTo(bounds.left + dp(2.6f), bounds.bottom - padding);
                }
                path.lineTo(bounds.right - padding - radToUse, bounds.bottom - padding);
                rect.set(bounds.right - padding - radToUse * 2, bounds.bottom - padding - radToUse * 2, bounds.right - padding, bounds.bottom - padding);
                path.arcTo(rect, 90, -90, false);
            } else {
                path.moveTo(bounds.left + dp(8), top - topY + currentBackgroundHeight);
                path.lineTo(bounds.right - padding, top - topY + currentBackgroundHeight);
            }
            if (drawFullBubble || currentType == TYPE_PREVIEW || customPaint || drawFullTop) {
                path.lineTo(bounds.right - padding, bounds.top + padding + rad);
                rect.set(bounds.right - padding - rad * 2, bounds.top + padding, bounds.right - padding, bounds.top + padding + rad * 2);
                path.arcTo(rect, 0, -90, false);

                int radToUse = isTopNear ? nearRad : rad;
                if (currentType == TYPE_MEDIA) {
                    path.lineTo(bounds.left + padding + radToUse, bounds.top + padding);
                    rect.set(bounds.left + padding, bounds.top + padding, bounds.left + padding + radToUse * 2, bounds.top + padding + radToUse * 2);
                } else {
                    path.lineTo(bounds.left + dp(8) + radToUse, bounds.top + padding);
                    rect.set(bounds.left + dp(8), bounds.top + padding, bounds.left + dp(8) + radToUse * 2, bounds.top + padding + radToUse * 2);
                }
                path.arcTo(rect, 270, -90, false);
            } else {
                path.lineTo(bounds.right - padding, top - topY - dp(2));
                if (currentType == TYPE_MEDIA) {
                    path.lineTo(bounds.left + padding, top - topY - dp(2));
                } else {
                    path.lineTo(bounds.left + dp(8), top - topY - dp(2));
                }
            }
            if (currentType == TYPE_MEDIA) {
                if (customPaint || drawFullBottom) {
                    int radToUse = isBottomNear || botButtonsBottom ? nearRad : rad;

                    path.lineTo(bounds.left + padding, bounds.bottom - padding - radToUse);
                    rect.set(bounds.left + padding, bounds.bottom - padding - radToUse * 2, bounds.left + padding + radToUse * 2, bounds.bottom - padding);
                    path.arcTo(rect, 180, -90, false);
                } else {
                    path.lineTo(bounds.left + padding, top - topY + currentBackgroundHeight);
                }
            } else {
                if (drawFullBubble || currentType == TYPE_PREVIEW || customPaint || drawFullBottom) {
                    path.lineTo(bounds.left + dp(8), bounds.bottom - padding - smallRad - dp(3));
                    rect.set(bounds.left + dp(7) - smallRad * 2, bounds.bottom - padding - smallRad * 2 - dp(9), bounds.left + dp(8), bounds.bottom - padding - dp(1));
                    path.arcTo(rect, 0, 83, false);
                } else {
                    path.lineTo(bounds.left + dp(8), top - topY + currentBackgroundHeight);
                }
            }
        }
        path.close();
    }

}
