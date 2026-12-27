package com.midori.quadsplit;

import static com.midori.quadsplit.MainHook.log;

import android.app.ActivityManager.RunningTaskInfo;
import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.TimeInterpolator;
import android.animation.ValueAnimator;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.PointF;
import android.graphics.Rect;
import android.view.SurfaceControl;
import android.view.animation.PathInterpolator;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;

/** The surfaces of the grid: places the cells, moves the lines and plays the animations. */
final class Board implements HandleWindow.Listener {
    interface Owner {
        /** The surfaces show a new arrangement: resize the apps to match. */
        void onArranged(List<Cell> cells, PointF split, boolean mirrored);

        /** The line was let go at the edge: these cells are to close. */
        void onDismissed(List<Cell> gone);

        /** Null if the task is not in the grid. */
        SurfaceControl leashOf(int taskId);
    }

    private static final int GAP_DP = 6;
    private static final int GAP_LAYER = -100;
    private static final float MIN_SHARE = 0.2f;
    private static final float DISMISS_SHARE = 0.12f;
    private static final float DISMISS_SHADE = 0.6f;
    private static final float EDGE_SHARE = 0.04f;
    private static final float[] SNAP_SHARES = {1 / 3f, 1 / 2f, 2 / 3f};
    private static final float SNAP_RANGE = 0.03f;
    private static final int FLING_DP = 600;
    private static final int SNAP_MS = 250;
    private static final int SWAP_MS = 500;
    private static final int FILL_MS = 350;
    private static final TimeInterpolator SNAP = new PathInterpolator(0.4f, 0f, 0.2f, 1f);

    private final Context context;
    private final ClassLoader loader;
    private final Object iconProvider;
    private final TimeInterpolator emphasized;
    private final Owner owner;
    private int gapColor;
    private final List<HandleWindow> handles = new ArrayList<>();
    private SurfaceControl root;
    private SurfaceControl gap;
    private Rect area = new Rect();
    private List<Cell> cells = List.of();
    private PointF split = new PointF(0.5f, 0.5f);
    private PointF dragStart = split;
    private boolean mirrored;
    private Layout layout;
    /** The sizes the apps have now, while the surfaces may already show others. */
    private Rect[] placed;
    private ValueAnimator animation;
    private boolean dragging;
    private boolean moving;
    private boolean recentsOpen;
    private boolean typing;
    private int lift;

    Board(Context context, ClassLoader loader, Object iconProvider, Owner owner) throws ReflectiveOperationException {
        this.context = context;
        this.loader = loader;
        this.iconProvider = iconProvider;
        this.owner = owner;
        emphasized = (TimeInterpolator) Reflect.field(
                loader.loadClass("com.android.wm.shell.shared.animation.Interpolators"), "EMPHASIZED").get(null);
    }

    void setRoot(SurfaceControl leash, Rect bounds) {
        root = leash;
        area = bounds;
    }

    PointF split() {
        return dragging ? dragStart : split;
    }

    boolean mirrored() {
        return mirrored;
    }

    Layout layout() {
        return layout;
    }

    /** Takes over a new arrangement at once and returns the place of each cell. */
    Rect[] arrange(List<Cell> next, PointF nextSplit, boolean nextMirrored) throws ReflectiveOperationException {
        stopAnimation();
        if (gap == null) {
            int color = context.getResources().getIdentifier("split_divider_background", "color", context.getPackageName());
            gapColor = color == 0 ? Color.BLACK : context.getColor(color);
            gap = CellDecor.colorLayer("QuadSplitGap", root, gapColor);
        }
        for (Cell cell : cells) if (!next.contains(cell)) cell.releaseDecor();
        cells = next;
        split = nextSplit;
        mirrored = nextMirrored;
        lift = 0;
        layout = layout(split);
        placed = layout.cells;
        for (Cell cell : cells) {
            if (cell.decor == null) {
                cell.decor = new CellDecor(context, loader, iconProvider,
                        Reflect.<Configuration>get(cell.info, "configuration"), cell.leash, gapColor);
            }
        }
        boolean same = handles.size() == layout.handles.size();
        for (int i = 0; same && i < handles.size(); i++) same = handles.get(i).grip() == layout.handles.get(i).grip();
        if (!same) {
            releaseHandles();
            for (Layout.Handle handle : layout.handles) handles.add(new HandleWindow(context, root, handle, this));
        }
        try (SurfaceControl.Transaction t = new SurfaceControl.Transaction()) {
            for (int i = 0; i < cells.size(); i++) {
                cells.get(i).decor.fit(t, placed[i].width(), placed[i].height());
                cells.get(i).decor.setShade(t, 0);
            }
            t.setLayer(gap, GAP_LAYER);
            crop(t, gap, area);
            moveHandles(t);
            updateVisibility(t);
            t.apply();
        }
        return placed;
    }

    void clear() {
        stopAnimation();
        for (Cell cell : cells) cell.releaseDecor();
        try (SurfaceControl.Transaction t = new SurfaceControl.Transaction()) {
            for (int i = 0; i < cells.size(); i++) {
                Cell cell = cells.get(i);
                if (cell.leash.isValid()) t.setLayer(cell.leash, i);
                for (int id : cell.children.keySet()) {
                    SurfaceControl app = owner.leashOf(id);
                    if (app != null && app.isValid()) t.setPosition(app, 0, 0);
                }
            }
            if (gap != null) t.reparent(gap, null);
            t.apply();
        }
        cells = List.of();
        releaseHandles();
        if (gap == null) return;
        gap.release();
        gap = null;
    }

    private void releaseHandles() {
        dragging = false;
        handles.forEach(HandleWindow::release);
        handles.clear();
    }

    private Layout layout(PointF shares) {
        return new Layout(area, cells.size(), dp(GAP_DP), shares, mirrored);
    }

    /** Puts the surfaces where the current layout wants them. */
    void show(SurfaceControl.Transaction t) throws ReflectiveOperationException {
        for (int i = 0; i < cells.size(); i++) fit(t, cells.get(i), layout.cells[i], layout.isInRow(i) ? lift : 0);
        moveHandles(t);
    }

    private void fit(SurfaceControl.Transaction t, Cell cell, Rect rect, int offsetY)
            throws ReflectiveOperationException {
        t.setPosition(cell.leash, rect.left - area.left, rect.top - area.top + offsetY);
        crop(t, cell.leash, rect);
        if (cell.decor != null) cell.decor.fit(t, rect.width(), rect.height());
    }

    private static void crop(SurfaceControl.Transaction t, SurfaceControl surface, Rect size)
            throws ReflectiveOperationException {
        Reflect.method(t.getClass(), "setWindowCrop", SurfaceControl.class, int.class, int.class)
                .invoke(t, surface, size.width(), size.height());
    }

    /** Keeps the app in the middle of a cell that shrinks, like the stock split screen. */
    private void center(SurfaceControl.Transaction t, int cell) throws ReflectiveOperationException {
        RunningTaskInfo app = cells.get(cell).app();
        SurfaceControl leash = app == null ? null : owner.leashOf(app.taskId);
        if (leash == null) return;
        int x = Math.min(0, layout.cells[cell].width() - placed[cell].width()) / 2;
        int y = Math.min(0, layout.cells[cell].height() - placed[cell].height()) / 2;
        t.setPosition(leash, x, y);
    }

    private void moveHandles(SurfaceControl.Transaction t) {
        for (int i = 0; i < handles.size(); i++) {
            handles.get(i).place(t, layout.handles.get(i), -area.left, -area.top + lift);
        }
    }

    private void updateVisibility(SurfaceControl.Transaction t) {
        for (HandleWindow handle : handles) handle.setVisible(t, !recentsOpen && !typing && !moving);
        for (Cell cell : cells) if (cell.decor != null) cell.decor.setCornersVisible(t, !recentsOpen);
        if (gap != null) t.setVisibility(gap, !recentsOpen);
    }

    private void updateVisibility() {
        try (SurfaceControl.Transaction t = new SurfaceControl.Transaction()) {
            updateVisibility(t);
            t.apply();
        }
    }

    void setRecentsOpen(boolean open) {
        recentsOpen = open;
        updateVisibility();
    }

    void setTyping(boolean typing) {
        this.typing = typing;
        updateVisibility();
    }

    /** Moves the rows up for the keyboard and shades the apps that are not typed in. */
    void setLift(int lift, float shade, Cell typedIn) throws ReflectiveOperationException {
        this.lift = lift;
        if (cells.isEmpty() || animation != null) return;
        try (SurfaceControl.Transaction t = new SurfaceControl.Transaction()) {
            show(t);
            for (Cell cell : cells) if (cell.decor != null) cell.decor.setShade(t, cell == typedIn ? 0 : shade);
            t.apply();
        }
    }

    @Override
    public boolean onDragStart() {
        if (moving || dragging) return false;
        endAnimation();
        dragging = true;
        dragStart = split;
        return true;
    }

    @Override
    public void onDrag(float dx, float dy) {
        if (dragging) preview(new PointF(clamp(dragStart.x + dx / area.width(), EDGE_SHARE),
                clamp(dragStart.y + dy / area.height(), EDGE_SHARE)));
    }

    @Override
    public void onDragEnd(PointF speed) {
        if (!dragging) return;
        dragging = false;
        List<Cell> gone = speed == null ? List.of()
                : cells.stream().filter(c -> isAtEdge(cells.indexOf(c))).toList();
        if (!gone.isEmpty()) {
            split = dragStart;
            owner.onDismissed(gone);
            return;
        }
        PointF from = split;
        PointF to = speed == null ? dragStart : new PointF(speed.x == 0 && split.x == dragStart.x ? split.x : snap(split.x, speed.x),
                speed.y == 0 && split.y == dragStart.y ? split.y : snap(split.y, speed.y));
        play(from.equals(to) ? 0 : SNAP_MS, SNAP, share ->
                preview(new PointF(from.x + (to.x - from.x) * share, from.y + (to.y - from.y) * share)),
                () -> owner.onArranged(cells, to, mirrored));
    }

    /** A line dragged this close to the edge closes the cells between them, like the stock divider. */
    private boolean isAtEdge(int cell) {
        Rect rect = layout.cells[cell];
        return rect.width() < area.width() * DISMISS_SHARE || rect.height() < area.height() * DISMISS_SHARE;
    }

    /** A cell that grows shows the veil, since its app has nothing to draw there yet. */
    private void preview(PointF shares) {
        split = shares;
        layout = layout(shares);
        try (SurfaceControl.Transaction t = new SurfaceControl.Transaction()) {
            show(t);
            for (int i = 0; i < cells.size(); i++) {
                center(t, i);
                cells.get(i).decor.setShade(t, isAtEdge(i) ? DISMISS_SHADE : 0);
                Rect now = layout.cells[i];
                if (now.width() > placed[i].width() || now.height() > placed[i].height()) {
                    cells.get(i).decor.drawVeil(t, cells.get(i).app(), now, false);
                } else {
                    cells.get(i).decor.fadeOutVeil();
                }
            }
            t.apply();
        } catch (ReflectiveOperationException e) {
            log("Cannot preview the new sizes", e);
        }
    }

    /** Swaps the two cells beside the line. On the crossing, turns 4 cells round or swaps the two sides of 3. */
    @Override
    public void onDoubleTap(Layout.Handle handle) {
        if (dragging || animation != null || cells.isEmpty()) return;
        List<Cell> next = new ArrayList<>(cells);
        PointF nextSplit = split;
        boolean nextMirrored = mirrored;
        if (handle.first() >= 0) {
            Collections.swap(next, handle.first(), handle.second());
            if (cells.size() == 2) nextSplit = turned();
        } else if (cells.size() == 4) {
            next = List.of(cells.get(2), cells.get(0), cells.get(3), cells.get(1));
        } else {
            nextMirrored = !mirrored;
            nextSplit = turned();
        }
        move(next, nextSplit, nextMirrored, SWAP_MS);
    }

    private PointF turned() {
        return Layout.isWide(area) ? new PointF(1 - split.x, split.y) : new PointF(split.x, 1 - split.y);
    }

    /** Lets the remaining cells grow into the places of those that are gone. */
    void fill(List<Cell> next, PointF nextSplit) {
        dragging = false;
        move(next, nextSplit, mirrored && next.size() == 3, FILL_MS);
    }

    private void move(List<Cell> next, PointF nextSplit, boolean nextMirrored, long duration) {
        moving = true;
        Layout target = new Layout(area, next.size(), dp(GAP_DP), nextSplit, nextMirrored);
        Rect[] from = new Rect[next.size()];
        for (int i = 0; i < from.length; i++) {
            int now = cells.indexOf(next.get(i));
            from[i] = now >= 0 ? layout.cells[now] : target.cells[i];
        }
        play(duration, emphasized, share -> {
            try (SurfaceControl.Transaction t = new SurfaceControl.Transaction()) {
                for (int i = 0; i < from.length; i++) {
                    Cell cell = next.get(i);
                    if (from[i].equals(target.cells[i])) continue;
                    Rect rect = between(from[i], target.cells[i], share);
                    fit(t, cell, rect, 0);
                    if (cell.decor != null) cell.decor.drawVeil(t, cell.app(), rect, i > 0);
                }
                t.apply();
            } catch (ReflectiveOperationException e) {
                log("Cannot move the cells", e);
            }
        }, () -> owner.onArranged(next, nextSplit, nextMirrored));
    }

    private static Rect between(Rect from, Rect to, float share) {
        int left = Math.round(from.left + (to.left - from.left) * share);
        int top = Math.round(from.top + (to.top - from.top) * share);
        return new Rect(left, top, left + Math.round(from.width() + (to.width() - from.width()) * share),
                top + Math.round(from.height() + (to.height() - from.height()) * share));
    }

    private void play(long duration, TimeInterpolator interpolator, Consumer<Float> frame, Runnable end) {
        ValueAnimator animator = ValueAnimator.ofFloat(0, 1).setDuration(duration);
        animator.setInterpolator(interpolator);
        animator.addUpdateListener(a -> frame.accept((float) a.getAnimatedValue()));
        animator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator done) {
                if (animation != done) return;
                animation = null;
                moving = false;
                end.run();
            }
        });
        animation = animator;
        updateVisibility();
        animator.start();
    }

    /** Jumps to the end of a running animation, which also resizes the apps. */
    void endAnimation() {
        if (animation != null) animation.end();
    }

    private void stopAnimation() {
        moving = false;
        ValueAnimator running = animation;
        animation = null;
        if (running != null) running.cancel();
    }

    /** The apps have their new sizes: the veils can go. */
    void onResized(SurfaceControl.Transaction t) throws ReflectiveOperationException {
        if (dragging || animation != null) return;
        for (int i = 0; i < cells.size(); i++) {
            Cell cell = cells.get(i);
            t.setLayer(cell.leash, i);
            if (cell.decor != null) cell.decor.onResized(t);
            center(t, i);
        }
    }

    private static float clamp(float share, float min) {
        return Math.max(min, Math.min(1 - min, share));
    }

    private float snap(float share, float speed) {
        if (Math.abs(speed) > dp(FLING_DP)) {
            for (int i = 0; i < SNAP_SHARES.length; i++) {
                float next = SNAP_SHARES[speed > 0 ? i : SNAP_SHARES.length - 1 - i];
                if (speed > 0 ? next > share : next < share) return next;
            }
        }
        for (float s : SNAP_SHARES) if (Math.abs(share - s) < SNAP_RANGE) return s;
        return clamp(share, MIN_SHARE);
    }

    private int dp(int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }
}
