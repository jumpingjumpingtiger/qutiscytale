/*
 * Adapted from Telegram Android ui/recyclerview/ChatListItemAnimator.java
 * (runMessageEnterTransition, animateAddImpl, animateMoveImpl, endAnimation).
 * GPL v2. See third_party/telegram-ui/NOTICE.md and COPYING.
 */
package org.telegram.ui.recyclerview;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.view.View;
import android.view.animation.Interpolator;
import android.view.animation.LinearInterpolator;
import androidx.recyclerview.widget.RecyclerView;
import androidx.recyclerview.widget.RecyclerView.ViewHolder;
import androidx.recyclerview.widget.SimpleItemAnimator;
import org.telegram.ui.Components.CubicBezierInterpolator;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;

/** Forward layout, one holder per album. History hydration and page navigation never opt in. */
public final class ChatListItemAnimator extends SimpleItemAnimator {
    public static final long DEFAULT_DURATION = 250;
    public static final Interpolator DEFAULT_INTERPOLATOR = new CubicBezierInterpolator(0.19919472913616398, 0.010644531250000006, 0.27920937042459737, 0.91025390625);

    public interface Frame { void draw(float fraction, float arrivalOffset); }
    // Like Telegram's MoveInfoExtended, keep content, geometry and holder
    // animations separate. A receipt must not fade the entire message.
    public interface Cell {
        void captureChange();
        void changeProgress(float progress);
    }
    private boolean updating, anchoring;
    private final HashSet<Cell> changed = new HashSet<>();
    private final ArrayList<Effect> effects = new ArrayList<>();
    private static final int MOVE = 0, REMOVE = 1, OLD = 2, NEW = 3;
    private static class Effect {
        final ViewHolder holder;
        final int kind;
        final float dx, dy;
        Effect(ViewHolder h, int type, float x, float y) {
            holder = h; kind = type; dx = x; dy = y;
        }
    }

    public void beginUpdate() { updating = true; }

    public void captureChange(View child) {
        if (!updating || !(child instanceof Cell)) return;
        Cell cell = (Cell) child;
        for (Batch batch : running) batch.changed.remove(cell);
        if (changed.add(cell)) cell.captureChange();
    }

    private final HashMap<Long, Integer> before = new HashMap<>();
    private final HashSet<Long> arrivals = new HashSet<>();
    private final HashSet<ViewHolder> pending = new HashSet<>();
    private final ArrayList<Batch> running = new ArrayList<>();
    private static class Batch {
        final HashSet<Cell> changed = new HashSet<>();
        final ArrayList<Effect> effects = new ArrayList<>();
        final HashMap<ViewHolder, Float> offsets = new HashMap<>();
        final HashSet<ViewHolder> additions = new HashSet<>();
        final ValueAnimator clock = ValueAnimator.ofFloat(0f, 1f);
        float remaining = 1f;
    }

    public ChatListItemAnimator() {
        setSupportsChangeAnimations(false);
        setMoveDuration(DEFAULT_DURATION);
        setAddDuration(DEFAULT_DURATION);
    }

    // Capture layout coordinates, not translated coordinates. An earlier batch
    // keeps its own remaining motion when a second send lands mid-flight.
    public void prepare(RecyclerView list, long id) {
        prepareAnchor(list);
        arrivals.add(id);
    }

    public void prepareAnchor(RecyclerView list) {
        if (!anchoring) {
            anchoring = true;
            for (int i = 0; i < list.getChildCount(); i++) {
                View child = list.getChildAt(i);
                before.put(list.getChildViewHolder(child).getItemId(), child.getTop());
            }
        }
    }

    public boolean hasBatch() { return anchoring; }

    @Override public boolean animateAdd(ViewHolder holder) {
        if (arrivals.contains(holder.getItemId()) && pending.add(holder)) return true;
        dispatchAddFinished(holder);
        return false;
    }

    @Override public void runPendingAnimations() {
        // A live append must wait for the final anchor. The pre-draw callback
        // also handles same-holder payload updates with no AndroidX movement.
        if (hasBatch()) return;
        updating = false;
        if (effects.isEmpty() && changed.isEmpty()) return;
        start(new Batch(), (fraction, distance) -> {}, 0);
    }

    private void enqueue(ViewHolder h, int kind, float dx, float dy) {
        Effect effect = new Effect(h, kind, dx, dy);
        effects.add(effect);
        apply(effect, 0f);
    }

    private void apply(Effect e, float p) {
        View v = e.holder.itemView;
        if (e.kind == REMOVE || e.kind == OLD) v.setAlpha(1f - p);
        if (e.kind == NEW) v.setAlpha(p);
        if (e.kind != REMOVE && (e.dx != 0 || e.dy != 0)) {
            float f = e.kind == OLD ? p : 1f - p;
            v.setTranslationX(e.dx * f);
            v.setTranslationY(e.dy * f);
        }
    }

    private void finish(Effect e) {
        View v = e.holder.itemView;
        v.setAlpha(1f);
        v.setTranslationX(0f);
        applyOffset(e.holder);
        if (e.kind == MOVE) dispatchMoveFinished(e.holder);
        else if (e.kind == REMOVE) dispatchRemoveFinished(e.holder);
        else dispatchChangeFinished(e.holder, e.kind == OLD);
    }

    public void runMessageEnterTransition(RecyclerView list, Frame frame) {
        Batch batch = new Batch();
        int addedHeight = 0;
        for (int i = 0; i < list.getChildCount(); i++) {
            View child = list.getChildAt(i);
            if (arrivals.contains(list.getChildViewHolder(child).getItemId())) {
                addedHeight += child.getHeight();
            }
        }
        for (int i = 0; i < list.getChildCount(); i++) {
            View child = list.getChildAt(i);
            ViewHolder holder = list.getChildViewHolder(child);
            Integer oldTop = before.get(holder.getItemId());
            float delta = TailOffset.distance(oldTop, child.getTop(),
                    arrivals.contains(holder.getItemId()), addedHeight, list.getHeight());
            if (delta != 0f) batch.offsets.put(holder, delta);
        }
        final int distance = Math.min(addedHeight, list.getHeight());
        before.clear();
        arrivals.clear();
        anchoring = false;
        batch.additions.addAll(pending);
        pending.clear();
        start(batch, frame, distance);
    }

    private void start(Batch batch, Frame frame, int distance) {
        updating = false;
        batch.changed.addAll(changed);
        changed.clear();
        batch.effects.addAll(effects);
        effects.clear();
        running.add(batch);
        for (Effect e : batch.effects) {
            if (e.kind == MOVE) dispatchMoveStarting(e.holder);
            else if (e.kind == REMOVE) dispatchRemoveStarting(e.holder);
            else dispatchChangeStarting(e.holder, e.kind == OLD);
        }
        for (ViewHolder holder : batch.additions) dispatchAddStarting(holder);
        for (ViewHolder holder : batch.offsets.keySet()) applyOffset(holder);
        for (Cell cell : batch.changed) cell.changeProgress(0f);
        batch.clock.setDuration(getMoveDuration());
        batch.clock.setInterpolator(new LinearInterpolator());
        batch.clock.addUpdateListener(animation -> {
            float fraction = animation.getAnimatedFraction();
            batch.remaining = 1f - DEFAULT_INTERPOLATOR.getInterpolation(fraction);
            for (ViewHolder holder : batch.offsets.keySet()) applyOffset(holder);
            for (Effect e : batch.effects) apply(e, 1f - batch.remaining);
            for (Cell cell : batch.changed) cell.changeProgress(1f - batch.remaining);
            frame.draw(fraction, distance * batch.remaining);
        });
        batch.clock.addListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(Animator animation) {
                running.remove(batch);
                for (ViewHolder holder : batch.offsets.keySet()) applyOffset(holder);
                for (Cell cell : batch.changed) cell.changeProgress(1f);
                frame.draw(1f, 0f);
                for (Effect e : batch.effects) finish(e);
                for (ViewHolder holder : batch.additions) dispatchAddFinished(holder);
                if (!isRunning()) dispatchAnimationsFinished();
            }
        });
        frame.draw(0f, distance);
        batch.clock.start();
    }

    private void applyOffset(ViewHolder holder) {
        float y = 0f;
        for (int i = 0; i < running.size(); i++) {
            Batch batch = running.get(i);
            Float offset = batch.offsets.get(holder);
            if (offset != null) y += offset * batch.remaining;
        }
        holder.itemView.setTranslationY(y);
    }

    @Override public boolean animateMove(ViewHolder h, int x, int y, int toX, int toY) {
        // Layout moves and the final tail scroll are combined in the pre-draw delta.
        if (updating && !hasBatch() && (x != toX || y != toY)) {
            float dx = x - toX + h.itemView.getTranslationX();
            float dy = y - toY + h.itemView.getTranslationY();
            boolean captured = changed.remove(h.itemView);
            endAnimation(h);
            if (captured) changed.add((Cell) h.itemView);
            enqueue(h, MOVE, dx, dy);
            return true;
        }
        dispatchMoveFinished(h);
        return false;
    }
    @Override public boolean animateRemove(ViewHolder h) {
        endAnimation(h);
        if (updating) {
            enqueue(h, REMOVE, 0, 0);
            return true;
        }
        dispatchRemoveFinished(h);
        return false;
    }
    @Override public boolean animateChange(ViewHolder from, ViewHolder to, int x, int y, int tx, int ty) {
        if (from == to) return animateMove(from, x, y, tx, ty);
        if (updating) {
            endAnimation(from);
            enqueue(from, OLD, tx - x, ty - y);
            if (to != null) {
                boolean captured = changed.remove(to.itemView);
                endAnimation(to);
                if (captured) changed.add((Cell) to.itemView);
                enqueue(to, NEW, hasBatch() ? 0 : x - tx, hasBatch() ? 0 : y - ty);
            }
            return true;
        }
        dispatchChangeFinished(from, true);
        if (to != null && from != to) dispatchChangeFinished(to, false);
        return false;
    }

    private void release(ViewHolder holder, ArrayList<Effect> list) {
        for (int i = list.size() - 1; i >= 0; i--) {
            if (list.get(i).holder == holder) finish(list.remove(i));
        }
    }

    @Override public void endAnimation(ViewHolder holder) {
        release(holder, effects);
        if (changed.remove(holder.itemView)) ((Cell) holder.itemView).changeProgress(1f);
        boolean finished = pending.remove(holder);
        for (Batch batch : running) {
            release(holder, batch.effects);
            if (batch.changed.remove(holder.itemView)) ((Cell) holder.itemView).changeProgress(1f);
            if (batch.offsets.remove(holder) != null) holder.itemView.setTranslationY(0f);
            finished |= batch.additions.remove(holder);
        }
        if (finished) dispatchAddFinished(holder);
    }

    @Override public void endAnimations() {
        boolean notify = isRunning() && running.isEmpty();
        updating = false;
        for (Cell cell : changed) cell.changeProgress(1f);
        changed.clear();
        while (!effects.isEmpty()) finish(effects.remove(effects.size() - 1));
        before.clear();
        arrivals.clear();
        anchoring = false;
        for (ViewHolder holder : new ArrayList<>(pending)) endAnimation(holder);
        for (Batch batch : new ArrayList<>(running)) batch.clock.cancel();
        if (notify && !isRunning()) dispatchAnimationsFinished();
    }

    @Override public boolean isRunning() { return !running.isEmpty() || !pending.isEmpty() || !effects.isEmpty() || !changed.isEmpty(); }
}
