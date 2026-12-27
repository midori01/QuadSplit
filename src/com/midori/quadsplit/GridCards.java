package com.midori.quadsplit;

import static com.midori.quadsplit.MainHook.log;

import android.app.TaskInfo;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import io.github.libxposed.api.XposedModule;

/** Runs in the launcher: shows the apps of the open grid on one card, as Recents does for a stock pair. */
final class GridCards {
    private static final int WINDOWING_MODE_MULTI_WINDOW = 6;
    private static final int EMPTY = 0xFF202020;
    private static final String THUMBNAIL = "com.android.quickstep.task.thumbnail.TaskThumbnail";

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Class<?> singleTask;
    private final Class<?> snapshot;
    private final Class<?> background;
    private final Method apply;
    private final Method remove;
    /** Off while apps are picked, so that each has a card to tap. */
    private final BooleanSupplier separate;
    /** Where the apps are that were in a cell when their task was last loaded. */
    private final Map<Integer, Rect> places = new ConcurrentHashMap<>();
    /** The windows the launcher moves itself while Recents opens or closes. */
    private final Map<Object, Rect> windows = Collections.synchronizedMap(new WeakHashMap<>());
    private List<?> loaded;
    private int loadedId;
    private Grid grid;
    /** Its card is gone already, but the launcher may close the apps only after that. */
    private Grid recycled;

    /** The apps on the shared card, which belongs to the shown one as far as the launcher knows. */
    private record Grid(int shown, Map<Integer, Object> groups, Picture picture, View chip) {}

    GridCards(XposedModule module, ClassLoader loader, Class<?> recents, BooleanSupplier separate)
            throws ReflectiveOperationException {
        this.separate = separate;
        singleTask = loader.loadClass("com.android.quickstep.util.SingleTask");
        snapshot = loader.loadClass(THUMBNAIL + "UiState$SnapshotSplash");
        background = loader.loadClass(THUMBNAIL + "UiState$BackgroundOnly");
        apply = Reflect.method(recents, "applyLoadPlan", List.class, int.class);
        remove = Reflect.method(recents, "removeGroupTaskInternal", loader.loadClass("com.android.quickstep.util.GroupTask"));
        Class<?> task = loader.loadClass("com.android.systemui.shared.recents.model.Task");
        Class<?> key = loader.loadClass("com.android.systemui.shared.recents.model.Task$TaskKey");
        Class<?> data = loader.loadClass("com.android.systemui.shared.recents.model.ThumbnailData");
        Class<?> thumbnail = loader.loadClass(THUMBNAIL + "View");
        Class<?> chip = loader.loadClass("com.android.quickstep.views.IconAppChipView");
        Class<?> simulator = loader.loadClass("com.android.quickstep.util.TaskViewSimulator");

        module.hook(Reflect.method(task, "from", key, TaskInfo.class, boolean.class)).intercept(chain -> {
            TaskInfo info = (TaskInfo) chain.getArg(1);
            Rect place = placeOf(info);
            if (place == null) places.remove(info.taskId);
            else places.put(info.taskId, place);
            return chain.proceed();
        });
        module.hook(apply).intercept(chain -> {
            View view = (View) chain.getThisObject();
            List<?> groups = (List<?>) chain.getArg(0);
            // With an animation running, the launcher calls this again at its end.
            if (groups == null || Reflect.get(view, "mPendingAnimation") != null) return chain.proceed();
            loaded = groups;
            loadedId = (int) chain.getArg(1);
            clear();
            recycled = null;
            Map<Integer, Object> cells = separate.getAsBoolean() ? Map.of() : cells(groups);
            if (cells.size() < 2) return chain.proceed();
            int shown = shown(view, cells);
            List<Object> list = new ArrayList<>(groups);
            cells.forEach((id, group) -> {
                if (id != shown) list.remove(group);
            });
            Object result = chain.proceed(new Object[] {list, loadedId});
            try {
                join(view, shown, cells);
            } catch (ReflectiveOperationException | RuntimeException e) {
                log("Cannot show the grid on one card", e);
            }
            return result;
        });
        // Looks up the card of the app in use.
        module.hook(Reflect.method(recents, "getTaskViewByTaskIds", int[].class)).intercept(chain -> {
            Object card = chain.proceed();
            int[] ids = (int[]) chain.getArg(0);
            return card == null && ids != null && ids.length == 1 && isHidden(ids[0])
                    ? chain.proceed(new Object[] {new int[] {grid.shown}}) : card;
        });
        module.hook(remove).intercept(chain -> {
            Object result = chain.proceed();
            if (chain.getArg(0) == null) return result;
            int id = idOf(chain.getArg(0));
            Grid closed = grid != null ? grid : recycled;
            List<Object> gone = new ArrayList<>(List.of(id));
            if (closed != null && closed.shown == id) {
                recycled = null;
                gone.addAll(closed.groups.keySet());
                for (Map.Entry<Integer, Object> cell : closed.groups.entrySet()) {
                    if (cell.getKey() != id) remove.invoke(chain.getThisObject(), cell.getValue());
                }
            }
            if (loaded != null) {
                List<Object> rest = new ArrayList<>();
                for (Object group : loaded) if (!gone.contains(idOf(group))) rest.add(group);
                loaded = rest;
            }
            return result;
        });
        // The card can be used for another app next.
        module.hook(Reflect.method(thumbnail, "onRecycle")).intercept(chain -> {
            Object result = chain.proceed();
            if (grid != null && grid.picture.getParent() == chain.getThisObject()) {
                recycled = grid;
                clear();
            }
            return result;
        });
        for (Method m : thumbnail.getDeclaredMethods()) {
            if (!m.getName().equals("setState")) continue;
            module.hook(m).intercept(chain -> {
                Object result = chain.proceed();
                if (grid != null && grid.picture.getParent() == chain.getThisObject()) update(grid);
                return result;
            });
        }
        module.hook(Reflect.method(loader.loadClass("com.android.quickstep.RecentsModel"), "onTaskSnapshotChanged",
                int.class, data)).intercept(chain -> {
                    int id = (int) chain.getArg(0);
                    Object picture = chain.getArg(1);
                    handler.post(() -> {
                        if (grid != null) grid.picture.set(id, picture);
                    });
                    return chain.proceed();
                });
        module.hook(Reflect.method(chip, "setText", CharSequence.class)).intercept(chain -> {
            if (!isChip(chain.getThisObject()) || chain.getArg(0) == null) return chain.proceed();
            return chain.proceed(new Object[] {grid.picture.title});
        });
        module.hook(Reflect.method(chip, "setDrawable", Drawable.class)).intercept(chain -> {
            if (!isChip(chain.getThisObject()) || chain.getArg(0) == null) return chain.proceed();
            return chain.proceed(new Object[] {grid.picture.icon});
        });
        for (Method m : simulator.getDeclaredMethods()) {
            if (!m.getName().equals("setPreview")) continue;
            module.hook(m).intercept(chain -> {
                TaskInfo info = Reflect.get(chain.getArg(0), "taskInfo");
                Rect place = chain.getArg(1) != null || info == null ? null : placeOf(info);
                if (place == null) windows.remove(chain.getThisObject());
                else windows.put(chain.getThisObject(), place);
                return chain.proceed();
            });
        }
        // Otherwise the launcher moves all windows for each of them, and the last one decides.
        for (Method m : loader.loadClass("com.android.quickstep.RemoteTargetGluer").getDeclaredMethods()) {
            if (!m.getName().equals("setRemoteTargetHandle")) continue;
            module.hook(m).intercept(chain -> {
                Object target = chain.getArg(2);
                if (target == null || chain.getArg(3) != null || !isInCell(target)) return chain.proceed();
                List<Object> others = new ArrayList<>();
                for (Object app : Reflect.<Object[]>get(chain.getArg(1), "apps")) {
                    if (app != target && isInCell(app)) others.add(app);
                }
                Object[] args = chain.getArgs().toArray();
                args[3] = others;
                return chain.proceed(args);
            });
        }
        // Each window goes to its own part of the card. Stock knows this for pairs only.
        module.hook(Reflect.method(simulator, "calculateTaskSize")).intercept(chain -> {
            Object result = chain.proceed();
            Rect place = windows.get(chain.getThisObject());
            Object profile = place == null ? null : Reflect.get(chain.getThisObject(), "mDp");
            if (profile == null) return result;
            Object screen = Reflect.get(profile, "deviceProperties");
            RectF part = part(place, Reflect.<Integer>get(screen, "widthPx"), Reflect.<Integer>get(screen, "heightPx"),
                    Reflect.get(chain.getThisObject(), "mFullTaskSize"));
            part.round(Reflect.get(chain.getThisObject(), "mTaskRect"));
            return result;
        });
    }

    /** Null unless the task is in a cell. Apps of a stock pair never get here alone. */
    private static Rect placeOf(TaskInfo info) throws ReflectiveOperationException {
        Object window = Reflect.field(Configuration.class, "windowConfiguration").get(Reflect.get(info, "configuration"));
        boolean inCell = Reflect.<Integer>call(window, "getWindowingMode") == WINDOWING_MODE_MULTI_WINDOW
                && Reflect.<Integer>get(info, "parentTaskId") != -1;
        return inCell ? new Rect(Reflect.<Rect>call(window, "getBounds")) : null;
    }

    private static boolean isInCell(Object target) throws ReflectiveOperationException {
        TaskInfo info = Reflect.get(target, "taskInfo");
        return info != null && placeOf(info) != null;
    }

    private static RectF part(Rect place, int width, int height, Rect card) {
        float x = (float) card.width() / width, y = (float) card.height() / height;
        RectF part = new RectF(place.left * x, place.top * y, place.right * x, place.bottom * y);
        part.offset(card.left, card.top);
        return part;
    }

    private static Object taskOf(Object group) throws ReflectiveOperationException {
        return Reflect.<List<?>>call(group, "getTasks").get(0);
    }

    private static int idOf(Object group) throws ReflectiveOperationException {
        List<?> tasks = Reflect.call(group, "getTasks");
        return tasks.isEmpty() ? -1 : Reflect.get(Reflect.get(tasks.get(0), "key"), "id");
    }

    private Map<Integer, Object> cells(List<?> groups) throws ReflectiveOperationException {
        Map<Integer, Object> cells = new HashMap<>();
        for (Object group : groups) {
            if (singleTask.isInstance(group) && places.containsKey(idOf(group))) cells.put(idOf(group), group);
        }
        return cells;
    }

    /** The app in use, so that Recents finds its card, or else the most recent one. */
    private static int shown(Object recents, Map<Integer, Object> cells) throws ReflectiveOperationException {
        Object running = Reflect.call(recents, "getRunningTaskView");
        if (running != null) {
            for (int id : Reflect.<int[]>call(running, "getTaskIds")) if (cells.containsKey(id)) return id;
        }
        int shown = -1;
        long latest = -1;
        for (Map.Entry<Integer, Object> cell : cells.entrySet()) {
            long active = Reflect.get(Reflect.get(taskOf(cell.getValue()), "key"), "lastActiveTime");
            if (active <= latest) continue;
            latest = active;
            shown = cell.getKey();
        }
        return shown;
    }

    private void join(View recents, int shown, Map<Integer, Object> cells) throws ReflectiveOperationException {
        Object card = Reflect.method(recents.getClass(), "getTaskViewByTaskId", int.class).invoke(recents, shown);
        if (card == null) return;
        Object container = Reflect.<List<?>>call(card, "getTaskContainers").get(0);
        ViewGroup thumbnail = Reflect.call(container, "getSnapshotView");
        Map<Integer, Rect> parts = new HashMap<>();
        for (int id : cells.keySet()) {
            Rect place = places.get(id);
            if (place != null) parts.put(id, place);
        }
        Picture picture = new Picture(recents.getContext(), parts);
        for (Map.Entry<Integer, Object> cell : cells.entrySet()) {
            Object task = taskOf(cell.getValue());
            if (Reflect.<Boolean>get(task, "isLocked") || Reflect.<Boolean>get(task, "isAppLockEnabled")) {
                picture.locked.add(cell.getKey());
            }
        }
        View image = Reflect.call(thumbnail, "getThumbnailView");
        thumbnail.addView(picture, thumbnail.indexOfChild(image) + 1, new ViewGroup.LayoutParams(-1, -1));
        View chip = Reflect.call(container, "getIconView");
        grid = new Grid(shown, cells, picture, chip);
        TextView title = Reflect.get(chip, "appTitle");
        if (title != null) picture.icon.setTint(title.getCurrentTextColor());
        Reflect.method(chip.getClass(), "setText", CharSequence.class).invoke(chip, picture.title);
        Reflect.method(chip.getClass(), "setDrawable", Drawable.class).invoke(chip, picture.icon);
        update(grid);
        Object cache = Reflect.call(Reflect.get(recents, "mRecentsModel"), "getThumbnailCache");
        for (Map.Entry<Integer, Object> cell : cells.entrySet()) {
            Object task = taskOf(cell.getValue());
            if (picture.locked.contains(cell.getKey())) continue;
            Consumer<Object> done = data -> picture.set(cell.getKey(), data);
            Reflect.method(cache.getClass(), "getThumbnailInBackground", task.getClass(), Consumer.class)
                    .invoke(cache, task, done);
        }
    }

    /** The windows themselves are visible through the card while the launcher still holds them. */
    private void update(Grid grid) throws ReflectiveOperationException {
        ViewGroup thumbnail = (ViewGroup) grid.picture.getParent();
        Object state = Reflect.get(thumbnail, "uiState");
        boolean still = snapshot.isInstance(state) || background.isInstance(state);
        grid.picture.setVisibility(still ? View.VISIBLE : View.INVISIBLE);
        if (!still) return;
        thumbnail.setBackgroundColor(0);
        Reflect.<View>call(thumbnail, "getThumbnailView").setVisibility(View.INVISIBLE);
        if (snapshot.isInstance(state)) {
            grid.picture.setBitmap(grid.shown, Reflect.call(Reflect.call(state, "getSnapshot"), "getBitmap"));
        }
    }

    private static void showStock(View thumbnail) {
        try {
            Reflect.<View>call(thumbnail, "getThumbnailView").setVisibility(View.VISIBLE);
        } catch (ReflectiveOperationException e) {
            log("Cannot show the stock picture again", e);
        }
    }

    private boolean isHidden(int task) {
        return grid != null && task != grid.shown && grid.groups.containsKey(task);
    }

    private boolean isChip(Object view) {
        return grid != null && grid.chip == view;
    }

    void clear() {
        if (grid == null) return;
        if (grid.picture.getParent() instanceof ViewGroup parent) {
            if (grid.picture.getVisibility() == View.VISIBLE) showStock(parent);
            parent.removeView(grid.picture);
        }
        grid = null;
    }

    /** Whether the launcher still holds the windows of the grid. */
    boolean isLive(Object recents) throws ReflectiveOperationException {
        if (Reflect.get(recents, "mRecentsAnimationController") == null) return false;
        Object running = Reflect.call(recents, "getRunningTaskView");
        if (running == null) return false;
        for (int id : Reflect.<int[]>call(running, "getTaskIds")) if (places.containsKey(id)) return true;
        return false;
    }

    /** Builds the cards again after apps start or stop being picked. */
    void reload(Object recents) throws ReflectiveOperationException {
        if (loaded != null && (grid != null) == separate.getAsBoolean()) apply.invoke(recents, loaded, loadedId);
    }

    private static final class Picture extends View {
        final String title;
        final GridIcon icon = new GridIcon(-1);
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final Map<Integer, Rect> places;
        private final Map<Integer, Bitmap> bitmaps = new HashMap<>();
        private final List<Integer> locked = new ArrayList<>();
        private final Rect screen = new Rect();

        Picture(Context context, Map<Integer, Rect> places) {
            super(context);
            this.places = places;
            places.values().forEach(screen::union);
            title = MainHook.strings(context).getString(R.string.menu_item);
        }

        void set(int task, Object data) {
            try {
                if (data != null) setBitmap(task, Reflect.call(data, "getThumbnail"));
            } catch (ReflectiveOperationException e) {
                log("Cannot show the picture of an app", e);
            }
        }

        void setBitmap(int task, Bitmap bitmap) {
            if (bitmap == null || !places.containsKey(task) || locked.contains(task)) return;
            bitmaps.put(task, bitmap);
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float radius = radius();
            Rect card = new Rect(0, 0, getWidth(), getHeight());
            places.forEach((task, place) -> {
                Rect moved = new Rect(place);
                moved.offset(-screen.left, -screen.top);
                RectF part = part(moved, screen.width(), screen.height(), card);
                Bitmap bitmap = bitmaps.get(task);
                paint.setColor(EMPTY);
                paint.setShader(null);
                if (bitmap != null) {
                    BitmapShader shader = new BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
                    Matrix matrix = new Matrix();
                    matrix.setRectToRect(new RectF(0, 0, bitmap.getWidth(), bitmap.getHeight()), part,
                            Matrix.ScaleToFit.FILL);
                    shader.setLocalMatrix(matrix);
                    paint.setShader(shader);
                }
                canvas.drawRoundRect(part, radius, radius, paint);
            });
        }

        private float radius() {
            try {
                return Reflect.<float[]>call(getParent(), "getCornerRadii")[0]
                        / Reflect.<Float>call(getParent(), "getParentScaleX");
            } catch (ReflectiveOperationException e) {
                return 0;
            }
        }
    }
}
