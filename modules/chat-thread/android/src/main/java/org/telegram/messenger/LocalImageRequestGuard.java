/*
 * Adapted from the currentGuid and key checks in Telegram Android
 * ImageReceiver.setImageBitmapByKey. GNU GPL v2, see
 * third_party/telegram-ui/COPYING and NOTICE.md.
 * Upstream revision 4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7.
 */
package org.telegram.messenger;

/** Rejects late image results when a recycled cell has changed ownership. */
public final class LocalImageRequestGuard {
    private String messageId;
    private String imageKey;
    private long guid;

    public void bind(String messageId, String imageKey) {
        if (!java.util.Objects.equals(this.messageId, messageId)
                || !java.util.Objects.equals(this.imageKey, imageKey)) {
            this.messageId = messageId;
            this.imageKey = imageKey;
            guid++;
        }
    }

    public long getGuid() {
        return guid;
    }

    public boolean accepts(String key, long requestGuid) {
        return key != null && requestGuid == guid && key.equals(imageKey);
    }

    public void clear() {
        bind(null, null);
    }
}
