package com.midori.quadsplit;

import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.res.Resources;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.content.res.ColorStateList;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.OvershootInterpolator;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Stream;

/** The apps picked so far, with a badge on each card and a bar like the hint of the stock split screen. */
final class Selection {
    private static final int MAX = 4;
    private static final int FLY_MS = 400;
    private static final int FADE_MS = 150;
    private static final int UNFOLD_MS = 300;
    private static final int HOP_MS = 125;
    private static final PathInterpolator DECELERATE = new PathInterpolator(0.05f, 0.7f, 0.1f, 1);

    final ViewGroup recents;

    private final Context context;
    private final int light;
    private final int dark;
    private final Resources strings;
    private final Consumer<List<App>> start;
    private final LinearLayout bar;
    private final TextView hint;
    private final TextView startButton;
    private final LinearLayout icons;
    private final Runnable findCards = this::findCards;
    private final List<Pick> picked = new ArrayList<>();

    /** A task, or an intent if the task is -1. The name is the user and the activity, or null for a shortcut. */
    record App(int task, PendingIntent intent, String name) {}

    /** The view with the badge is the card itself or an icon in the bar. The card is null if there is none. */
    private record Pick(View view, View card, List<App> apps, Badge badge) {}

    /** The card was dismissed, or Recents loaded its cards again. Either way it reuses the views for other apps. */
    private final View.OnAttachStateChangeListener cardGone = new View.OnAttachStateChangeListener() {
        @Override
        public void onViewAttachedToWindow(View card) {}

        @Override
        public void onViewDetachedFromWindow(View card) {
            recents.removeCallbacks(findCards);
            recents.post(findCards);
        }
    };

    /** The last apps are looked up again on the tap, since cards can be dismissed meanwhile. */
    Selection(Object container, ViewGroup recents, Resources strings, Supplier<List<App>> last, Consumer<List<App>> start,
            Runnable cancel) throws ReflectiveOperationException {
        this.context = recents.getContext();
        this.recents = recents;
        this.strings = strings;
        this.start = start;
        light = themeColor("colorAccentPrimary");
        dark = themeColor("textColorOnAccent");
        hint = text(dark);
        startButton = button(strings.getString(R.string.start), dark, light);
        startButton.setOnClickListener(v -> start.accept(apps().toList()));
        TextView cancelButton = button(strings.getString(R.string.cancel), Color.TRANSPARENT, dark);
        cancelButton.setOnClickListener(v -> cancel.run());

        bar = new LinearLayout(context);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(24), dp(4), dp(4), dp(4));
        bar.setElevation(dp(1));
        bar.setBackground(pill(light));
        bar.setClickable(true);
        hint.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams gap = new LinearLayout.LayoutParams(-2, -2, 1);
        gap.setMarginEnd(dp(8));
        icons = new LinearLayout(context);
        icons.setClipChildren(false);
        bar.setClipChildren(false);
        bar.setClipToPadding(false);
        bar.addView(icons);
        bar.addView(hint, gap);
        bar.addView(cancelButton);
        if (last.get() != null) {
            TextView lastButton = button(strings.getString(R.string.last), Color.TRANSPARENT, dark);
            lastButton.setOnClickListener(v -> {
                List<App> apps = last.get();
                if (apps != null) start.accept(apps);
                else bar.removeView(v);
            });
            bar.addView(lastButton);
        }
        bar.addView(startButton);
        ViewGroup content = recents.getRootView().findViewById(android.R.id.content);
        FrameLayout.LayoutParams place =
                new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        place.bottomMargin = Reflect.call(Reflect.call(container, "getDeviceProfile"),
                "getOverviewActionsClaimedSpaceBelow");
        place.setMargins(dp(16), 0, dp(16), place.bottomMargin);
        content.addView(bar, place);
        // The icons fly in from outside the bar.
        content.setClipChildren(false);
        bar.setAlpha(0);
        bar.setScaleY(0.1f);
        bar.animate().alpha(1).scaleY(1).setDuration(UNFOLD_MS).setInterpolator(DECELERATE);
        refresh();
    }

    private void findCards() {
        for (Pick pick : List.copyOf(picked)) {
            if (pick.card == null) continue;
            View first = cardOf(pick.apps.get(0).task);
            // The apps of a stock pair can have got cards of their own.
            View card = pick.apps.stream().allMatch(app -> cardOf(app.task) == first) ? first : null;
            if (card == pick.card) continue;
            int index = picked.indexOf(pick);
            boolean isCard = pick.view == pick.card;
            if (card == null || isCard) pick.view.getOverlay().remove(pick.badge);
            pick.card.removeOnAttachStateChangeListener(cardGone);
            if (card == null) {
                icons.removeView(pick.view);
                picked.remove(index);
                continue;
            }
            card.addOnAttachStateChangeListener(cardGone);
            if (isCard) {
                if (card.getWidth() > 0) pick.badge.setBounds(0, 0, card.getWidth(), card.getHeight());
                card.getOverlay().add(pick.badge);
            }
            picked.set(index, new Pick(isCard ? card : pick.view, card, pick.apps, pick.badge));
        }
        refresh();
    }

    View cardOf(int task) {
        try {
            return (View) Reflect.method(recents.getClass(), "getTaskViewByTaskId", int.class).invoke(recents, task);
        } catch (ReflectiveOperationException e) {
            MainHook.log("Cannot find the card", e);
            return null;
        }
    }

    void toggle(ViewGroup card) throws ReflectiveOperationException {
        List<App> apps = new ArrayList<>();
        for (Object container : Reflect.<List<?>>call(card, "getTaskContainers")) {
            Object task = Reflect.call(container, "getTask");
            if (!Reflect.<Boolean>get(task, "isDockable")) {
                reject(R.string.unsupported);
                return;
            }
            apps.add(app(task));
        }
        List<Pick> same = picked.stream().filter(p -> p.apps.stream().anyMatch(apps::contains)).toList();
        if (same.isEmpty()) {
            if (apps.isEmpty() || !hasRoomFor(apps.size())) return;
            Badge badge = new Badge(dp(28), light, dark);
            badge.setBounds(new Rect(0, 0, card.getWidth(), card.getHeight()));
            add(new Pick(card, card, apps, badge));
        } else {
            drop(same);
            refresh();
        }
    }

    /** An app from the taskbar or the app drawer. A tap on its icon in the bar takes it back. */
    void add(App app, Drawable icon, CharSequence label, View card, int[] from) {
        if (app.task != -1 && tasks().contains(app.task)) {
            reject(R.string.duplicate);
            return;
        }
        // Shortcuts of an app can share one intent, the later one replaces its extras.
        if (app.intent != null) drop(picked.stream().filter(p -> app.intent.equals(p.apps.get(0).intent)).toList());
        if (!hasRoomFor(1)) return;
        ImageView view = new ImageView(context);
        view.setImageDrawable(icon);
        view.setContentDescription(label);
        int size = dp(40), badgeSize = dp(18);
        LinearLayout.LayoutParams place = new LinearLayout.LayoutParams(size, size);
        place.setMarginEnd(dp(12));
        icons.addView(view, place);
        Badge badge = new Badge(dp(9), dark, light);
        badge.setBounds(size - badgeSize, size - badgeSize, size, size);
        Pick pick = new Pick(view, card, List.of(app), badge);
        view.setOnClickListener(v -> {
            drop(picked.stream().filter(p -> p.view == v).toList());
            refresh();
        });
        view.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
                v.removeOnLayoutChangeListener(this);
                int[] to = center(v);
                v.setTranslationX(from[0] - to[0]);
                v.setTranslationY(from[1] - to[1]);
                v.animate().translationX(0).translationY(0).setDuration(FLY_MS).setInterpolator(DECELERATE);
            }
        });
        add(pick);
    }

    static int[] center(View view) {
        int[] center = new int[2];
        view.getLocationOnScreen(center);
        center[0] += view.getWidth() / 2;
        center[1] += view.getHeight() / 2;
        return center;
    }

    boolean hasRoomFor(int apps) {
        boolean fits = count() + apps <= MAX;
        if (!fits) hop();
        return fits;
    }

    void reject(int reason) {
        hint.setText(strings.getString(reason));
        hop();
    }

    /** Like the hint of the stock split screen after a wrong tap. */
    private void hop() {
        bar.animate().translationY(-dp(20)).setDuration(HOP_MS).setInterpolator(DECELERATE)
                .withEndAction(() -> bar.animate().translationY(0).setDuration(2 * HOP_MS)
                        .setInterpolator(new OvershootInterpolator()));
    }

    private void add(Pick pick) {
        picked.add(pick);
        pick.view.getOverlay().add(pick.badge);
        if (pick.card != null) pick.card.addOnAttachStateChangeListener(cardGone);
        if (count() == MAX) start.accept(apps().toList());
        else refresh();
    }

    private void drop(List<Pick> picks) {
        for (Pick pick : picks) {
            if (pick.card != null) pick.card.removeOnAttachStateChangeListener(cardGone);
            pick.view.getOverlay().remove(pick.badge);
            icons.removeView(pick.view);
            picked.remove(pick);
        }
    }

    static App app(Object task) throws ReflectiveOperationException {
        Object key = Reflect.get(task, "key");
        ComponentName component = Reflect.call(key, "getComponent");
        return new App(Reflect.get(key, "id"), null, name(Reflect.get(key, "userId"), component));
    }

    static String name(int user, ComponentName component) {
        return component == null ? null : user + "/" + component.flattenToShortString();
    }

    Set<Integer> tasks() {
        Set<Integer> tasks = new HashSet<>();
        apps().forEach(app -> tasks.add(app.task));
        return tasks;
    }

    /** Whether an activity of the same package is picked already. */
    boolean has(String name) {
        String owner = name.substring(0, name.lastIndexOf('/') + 1);
        return apps().anyMatch(app -> app.name != null && app.name.startsWith(owner));
    }

    void close() {
        recents.removeCallbacks(findCards);
        for (int i = 0; i < bar.getChildCount(); i++) bar.getChildAt(i).setOnClickListener(null);
        drop(List.copyOf(picked));
        bar.animate().alpha(0).setDuration(FADE_MS).setInterpolator(null).withEndAction(() -> {
            if (bar.getParent() instanceof ViewGroup parent) parent.removeView(bar);
        });
    }

    private void refresh() {
        int next = 1;
        for (Pick pick : picked) {
            int last = next + pick.apps.size() - 1;
            pick.badge.setText(last == next ? "" + next : next + "–" + last);
            next = last + 1;
        }
        hint.setText(strings.getString(R.string.picked, count(), MAX));
        boolean ready = count() >= 2;
        startButton.setEnabled(ready);
        startButton.setAlpha(ready ? 1f : 0.4f);
    }

    private int count() {
        return (int) apps().count();
    }

    private Stream<App> apps() {
        return picked.stream().flatMap(p -> p.apps.stream());
    }

    private int themeColor(String name) {
        TypedValue value = new TypedValue();
        int attribute = context.getResources().getIdentifier(name, "attr", "android");
        context.getTheme().resolveAttribute(attribute, value, true);
        return value.resourceId != 0 ? context.getColor(value.resourceId) : value.data;
    }

    private TextView text(int color) {
        TextView view = new TextView(context);
        view.setTextColor(color);
        view.setTextSize(14);
        view.setSingleLine();
        return view;
    }

    private TextView button(String label, int background, int foreground) {
        TextView view = text(foreground);
        view.setText(label);
        view.setTypeface(null, Typeface.BOLD);
        view.setGravity(Gravity.CENTER);
        view.setMinHeight(dp(40));
        view.setPadding(dp(16), 0, dp(16), 0);
        view.setBackground(new RippleDrawable(ColorStateList.valueOf(foreground & 0xFFFFFF | 0x33000000),
                pill(background), pill(Color.WHITE)));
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
