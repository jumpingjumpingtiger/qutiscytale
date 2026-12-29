/*
 * Trimmed from Telegram Android ChatActivityEnterView.sendMessageInternal
 * and startMessageTransition. GPL v2, see third_party/telegram-ui/NOTICE.md.
 * The local editor clears immediately. Only the size change waits for the list.
 */
package org.telegram.ui.Components;

public final class ChatActivityEnterTransition {
    public interface Scheduler {
        void post(Runnable action, long delay);
        void cancel(Runnable action);
    }
    private final Scheduler scheduler;
    private Runnable moveToSendStateRunnable;

    public ChatActivityEnterTransition(Scheduler scheduler) {
        this.scheduler = scheduler;
    }

    public void prepare(Runnable release, long delay) {
        startMessageTransition();
        moveToSendStateRunnable = new Runnable() {
            @Override public void run() {
                if (moveToSendStateRunnable != this) return;
                moveToSendStateRunnable = null;
                release.run();
            }
        };
        scheduler.post(moveToSendStateRunnable, delay);
    }

    public void startMessageTransition() {
        if (moveToSendStateRunnable != null) {
            scheduler.cancel(moveToSendStateRunnable);
            moveToSendStateRunnable.run();
        }
    }
}
