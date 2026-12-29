package org.telegram.ui.recyclerview;

/** Distances are relative to final layout. Never add the list overflow twice. */
public final class TailOffset {
    private TailOffset() {}
    public static int distance(Integer oldTop, int top, boolean arrival, int height, int viewport) {
        if (oldTop != null) return oldTop - top;
        return arrival ? Math.min(height, viewport) : 0;
    }
}
