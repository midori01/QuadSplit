package com.midori.quadsplit;

import android.content.Context;
import android.content.res.Resources;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.content.res.ColorStateList;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** The apps picked so far, with a badge on each card and a bar at the top of Recents. */
final class Selection {
    private static final int MAX = 4;

    private final Context context;
    private final Resources strings;
    private final Consumer<int[]> start;
    private final LinearLayout bar;
    private final TextView hint;
    private final TextView startButton;
    private final Map<ViewGroup, List<Integer>> picked = new LinkedHashMap<>();
    private final Map<ViewGroup, Badge> badges = new LinkedHashMap<>();

    /** Recents reuses the view of a dismissed card for another app. */
    private final View.OnAttachStateChangeListener cardGone = new View.OnAttachStateChangeListener() {
        @Override
        public void onViewAttachedToWindow(View card) {}

        @Override
        public void onViewDetachedFromWindow(View card) {
            drop(card);
            refresh();
        }
    };

    /** The last apps are looked up again on the tap, since cards can be dismissed meanwhile. */
    Selection(ViewGroup recents, Resources strings, Supplier<int[]> last, Consumer<int[]> start, Runnable cancel) {
        this.context = recents.getContext();
        this.strings = strings;
        this.start = start;
        hint = text(android.R.color.system_on_surface_dark);
        startButton = button(strings.getString(R.string.start), android.R.color.system_primary_container_dark,
                android.R.color.system_on_primary_container_dark);
        startButton.setOnClickListener(v -> start.accept(tasks()));
        TextView cancelButton = button(strings.getString(R.string.cancel), android.R.color.transparent,
                android.R.color.system_on_surface_dark);
        cancelButton.setOnClickListener(v -> cancel.run());

        bar = new LinearLayout(context);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(24), dp(4), dp(4), dp(4));
        bar.setElevation(dp(6));
        bar.setBackground(pill(context.getColor(android.R.color.system_surface_container_high_dark)));
        bar.setClickable(true);
        LinearLayout.LayoutParams gap = new LinearLayout.LayoutParams(-2, -2);
        gap.setMarginEnd(dp(16));
        bar.addView(hint, gap);
        bar.addView(cancelButton);
        if (last.get() != null) {
            TextView lastButton = button(strings.getString(R.string.last), android.R.color.transparent,
                    android.R.color.system_on_surface_dark);
            lastButton.setOnClickListener(v -> {
                int[] tasks = last.get();
                if (tasks != null) start.accept(tasks);
                else bar.removeView(v);
            });
            bar.addView(lastButton);
        }
        bar.addView(startButton);
        ViewGroup content = recents.getRootView().findViewById(android.R.id.content);
        FrameLayout.LayoutParams place = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        place.topMargin = recents.getRootWindowInsets()
                .getInsetsIgnoringVisibility(WindowInsets.Type.statusBars()).top;
        content.addView(bar, place);
        refresh();
    }

    void toggle(ViewGroup card) throws ReflectiveOperationException {
        if (!picked.containsKey(card)) {
            List<Integer> ids = new ArrayList<>();
            for (Object container : Reflect.<List<?>>call(card, "getTaskContainers")) {
                Object task = Reflect.call(container, "getTask");
                if (!Reflect.<Boolean>get(task, "isDockable")) {
                    hint.setText(strings.getString(R.string.unsupported));
                    return;
                }
                ids.add(Reflect.get(Reflect.get(task, "key"), "id"));
            }
            if (ids.isEmpty() || count() + ids.size() > MAX) return;
            picked.put(card, ids);
            Badge badge = new Badge(dp(28), context.getColor(android.R.color.system_primary_container_dark),
                    context.getColor(android.R.color.system_on_primary_container_dark));
            badge.setBounds(new Rect(0, 0, card.getWidth(), card.getHeight()));
            badges.put(card, badge);
            card.getOverlay().add(badge);
            card.addOnAttachStateChangeListener(cardGone);
        } else {
            drop(card);
        }
        if (count() == MAX) {
            start.accept(tasks());
            return;
        }
        refresh();
    }

    private void drop(View card) {
        card.removeOnAttachStateChangeListener(cardGone);
        ((ViewGroup) card).getOverlay().remove(badges.remove(card));
        picked.remove(card);
    }

    void close() {
        new ArrayList<>(picked.keySet()).forEach(this::drop);
        if (bar.getParent() instanceof ViewGroup parent) parent.removeView(bar);
    }

    private void refresh() {
        int next = 1;
        for (Map.Entry<ViewGroup, List<Integer>> e : picked.entrySet()) {
            int last = next + e.getValue().size() - 1;
            badges.get(e.getKey()).setText(last == next ? "" + next : next + "–" + last);
            next = last + 1;
        }
        hint.setText(strings.getString(R.string.picked, count(), MAX));
        boolean ready = count() >= 2;
        startButton.setEnabled(ready);
        startButton.setAlpha(ready ? 1f : 0.4f);
    }

    private int count() {
        return picked.values().stream().mapToInt(List::size).sum();
    }

    private int[] tasks() {
        return picked.values().stream().flatMap(List::stream).mapToInt(Integer::intValue).toArray();
    }

    private TextView text(int color) {
        TextView view = new TextView(context);
        view.setTextColor(context.getColor(color));
        view.setTextSize(14);
        view.setSingleLine();
        return view;
    }

    private TextView button(String label, int background, int foreground) {
        TextView view = text(foreground);
        view.setText(label);
        view.setGravity(Gravity.CENTER);
        view.setMinHeight(dp(40));
        view.setPadding(dp(20), 0, dp(20), 0);
        view.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF),
                pill(context.getColor(background)), pill(0xFFFFFFFF)));
        return view;
    }

    private GradientDrawable pill(int color) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(32));
        return shape;
    }

    private int dp(int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    private static final class Badge extends Drawable {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int radius;
        private final int background;
        private final int foreground;
        private String text = "";

        Badge(int radius, int background, int foreground) {
            this.radius = radius;
            this.background = background;
            this.foreground = foreground;
            paint.setTextAlign(Paint.Align.CENTER);
            paint.setTextSize(radius);
            paint.setFakeBoldText(true);
        }

        void setText(String text) {
            this.text = text;
            invalidateSelf();
        }

        @Override
        public void draw(Canvas canvas) {
            float x = getBounds().exactCenterX(), y = getBounds().exactCenterY();
            paint.setColor(background);
            canvas.drawCircle(x, y, radius, paint);
            paint.setColor(foreground);
            canvas.drawText(text, x, y - (paint.ascent() + paint.descent()) / 2, paint);
        }

        @Override
        public void setAlpha(int alpha) {}

        @Override
        public void setColorFilter(ColorFilter filter) {}

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }
}
