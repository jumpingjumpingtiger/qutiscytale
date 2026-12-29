/*
 * Adapted from Telegram Android ChatMessageCell.calcBackgroundWidth.
 * GPL v2. See third_party/telegram-ui/NOTICE.md and COPYING.
 * The local path excludes shadow and tail, so the caller supplies its padding.
 */
package org.telegram.ui.Cells;

public final class ChatMessageCellLayout {
    public final int backgroundWidth;
    public final boolean newLineForTime;

    public ChatMessageCellLayout(int maxWidth, int timeMore, int maxChildWidth,
                                 int lastLineWidth, int padding, boolean hasRtl, boolean hasLinkPreview) {
        newLineForTime = timeMore > 0 && (hasLinkPreview || maxWidth - lastLineWidth < timeMore || hasRtl);
        int width;
        if (newLineForTime) {
            width = Math.max(maxChildWidth, lastLineWidth);
            width = Math.max(width, timeMore);
        } else {
            int diff = maxChildWidth - lastLineWidth;
            if (diff >= 0 && diff <= timeMore) {
                width = maxChildWidth + timeMore - diff;
            } else {
                width = Math.max(maxChildWidth, lastLineWidth + timeMore);
            }
        }
        backgroundWidth = Math.min(maxWidth, width) + padding;
    }
}
