/*
 * Adapted from Telegram Android DialogCell.onMeasure/buildLayout.
 * Copyright Telegram FZ-LLC. GNU GPL v2 or later, see third_party/telegram-ui/COPYING.
 */
package org.telegram.ui.Components;

public final class DialogCellMetrics {
    private DialogCellMetrics() {}

    public static int dp(float density, int value) {
        return (int) Math.ceil(density * value);
    }

    public static int height(float density, boolean threeLines) {
        return dp(density, threeLines ? 76 : 70) + 1;
    }

    public static int avatarTop(float density, boolean threeLines) {
        return dp(density, threeLines ? 11 : 9);
    }

    public static int nameTop(float density, boolean threeLines) {
        return dp(density, threeLines ? 10 : 14);
    }

    public static int messageTop(float density, boolean threeLines) {
        return dp(density, threeLines ? 32 : 39);
    }

    // DialogCell.onDraw positions nameLayout separately from messageNameLayout.
    // Grow the two-line cell when font scaling exceeds the default line boxes.
    public static int[] twoLines(float density, int header, int preview) {
        int first = Math.max(header / 2, nameTop(density, false) + dp(density, 10));
        int second = Math.max(messageTop(density, false) + dp(density, 9),
                first + (header + preview + 1) / 2);
        int height = Math.max(height(density, false), second + (preview + 1) / 2 + dp(density, 6));
        return new int[] {first, second, height};
    }

    public static int timeTop(float density, boolean threeLines) {
        return dp(density, threeLines ? 13 : 16);
    }
}
