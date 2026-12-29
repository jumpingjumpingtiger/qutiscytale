/*
 * Adapted from Telegram Android DialogsActivity.setDialogsListFrozen.
 * GPL v2. See third_party/telegram-ui/NOTICE.md and COPYING.
 * The adapter keeps its immutable displayed list. Only the latest prepared
 * update is retained while the native window moves over it.
 */
package org.telegram.ui;

import java.util.HashSet;

public final class DialogsListFreeze {
    private final HashSet<Object> owners = new HashSet<>();
    private Runnable pending;
    private long revision;

    // An update delayed by RecyclerView layout must re-check both ownership
    // and the freeze state before it can replace a newer pending snapshot.
    public void submitWhenReady(java.util.function.BooleanSupplier busy,
                                java.util.function.Consumer<Runnable> post, Runnable publish) {
        final long token = ++revision;
        class Attempt implements Runnable {
            @Override public void run() {
                if (token != revision) return;
                submit(() -> {
                    if (token != revision) return;
                    if (busy.getAsBoolean()) post.accept(this);
                    else publish.run();
                });
            }
        }
        new Attempt().run();
    }

    public void setDialogsListFrozen(Object owner, boolean frozen) {
        if (frozen) {
            owners.add(owner);
        } else if (owners.remove(owner) && owners.isEmpty()) {
            Runnable notify = pending;
            pending = null;
            if (notify != null) notify.run();
        }
    }

    public void submit(Runnable notify) {
        if (owners.isEmpty()) notify.run();
        else pending = notify;
    }

    public boolean isFrozen() { return !owners.isEmpty(); }

    public void clear() {
        revision++;
        owners.clear();
        pending = null;
    }
}
