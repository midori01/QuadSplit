package com.midori.quadsplit;

import static com.midori.quadsplit.MainHook.log;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction;
import android.widget.TextView;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;

import io.github.libxposed.api.XposedModule;

/** Runs in the launcher: adds the menu item in Recents and lets the user pick the apps. */
final class RecentsMenu {
    private static final int MIN_WIDTH_DP = 600;
    private static final String VIEWS = "com.android.quickstep.views.";

    private final XposedModule module;
    private final Set<Object> items = Collections.newSetFromMap(new WeakHashMap<>());
    private final Constructor<?> newItem;
    private final Object launcherEvent;
    private Selection selection;

    RecentsMenu(XposedModule module, ClassLoader loader) throws ReflectiveOperationException {
        this.module = module;
        Class<?> taskView = loader.loadClass(VIEWS + "TaskView");
        Class<?> taskContainer = loader.loadClass(VIEWS + "TaskContainer");
        Class<?> container = loader.loadClass(VIEWS + "RecentsViewContainer");
        Class<?> recents = loader.loadClass(VIEWS + "RecentsView");
        Class<?> shortcut = loader.loadClass("com.android.launcher3.popup.SystemShortcut");
        Class<?> freeform = loader.loadClass("com.android.quickstep.TaskShortcutFactory$FreeformSystemShortcut");
        Class<?> split = loader.loadClass("com.android.quickstep.TaskShortcutFactory$SplitSelectSystemShortcut");
        Class<?> event = loader.loadClass("com.android.launcher3.logging.StatsLogManager$LauncherEvent");
        newItem = freeform.getDeclaredConstructor(int.class, int.class, container, taskContainer, event);
        newItem.setAccessible(true);
        launcherEvent = event.getEnumConstants()[0];

        Method label = Reflect.method(shortcut, "setIconAndLabelFor", View.class, TextView.class);
        Method click = Reflect.method(freeform, "onClick", View.class);
        Method pick = Reflect.method(taskView, "confirmSecondSplitSelectApp");
        Method shortcuts = Reflect.method(loader.loadClass("com.android.quickstep.TaskOverlayFactory"),
                "getEnabledShortcuts", taskView, taskContainer);
        for (Method m : loader.loadClass(VIEWS + "TaskMenuView").getDeclaredMethods()) {
            if (m.getName().equals("addMenuOption")) module.deoptimize(m);
        }
        module.deoptimize(Reflect.method(taskView, "onClick"));

        module.hook(shortcuts).intercept(chain -> {
            Object result = chain.proceed();
            try {
                return withItem((List<?>) result, chain.getArg(0), chain.getArg(1), split);
            } catch (Throwable t) {
                log("Cannot add the menu item", t);
                return result;
            }
        });
        module.hook(label).intercept(chain -> {
            if (!items.contains(chain.getThisObject())) return chain.proceed();
            View icon = (View) chain.getArg(0);
            icon.setBackground(new GridIcon());
            ((TextView) chain.getArg(1)).setText(strings(icon.getContext()).getString(R.string.menu_item));
            return null;
        });
        module.hook(Reflect.method(shortcut, "createAccessibilityAction", Context.class)).intercept(chain -> {
            AccessibilityAction action = (AccessibilityAction) chain.proceed();
            if (!items.contains(chain.getThisObject())) return action;
            return new AccessibilityAction(action.getId(),
                    strings((Context) chain.getArg(0)).getString(R.string.menu_item));
        });
        module.hook(click).intercept(chain -> {
            Object item = chain.getThisObject();
            if (!items.contains(item)) return chain.proceed();
            Reflect.call(item, "dismissTaskMenuView");
            begin(Reflect.get(item, "mTarget"), Reflect.get(item, "mTaskContainer"));
            return null;
        });
        module.hook(pick).intercept(chain -> {
            if (selection == null) return chain.proceed();
            try {
                selection.toggle((ViewGroup) chain.getThisObject());
            } catch (Throwable t) {
                log("Cannot pick the app", t);
                end();
            }
            return true;
        });
        for (Method m : recents.getDeclaredMethods()) {
            if (!m.getName().equals("reset") && !m.getName().equals("initiateSplitSelect")) continue;
            module.hook(m).intercept(chain -> {
                end();
                return chain.proceed();
            });
        }
        log("Ready in the launcher", null);
    }

    boolean shutDown() {
        return Threads.runAndWait(new Handler(Looper.getMainLooper()), this::end);
    }

    private List<?> withItem(List<?> shortcuts, Object taskView, Object container, Class<?> split)
            throws ReflectiveOperationException {
        Context context = ((View) taskView).getContext();
        if (context.getResources().getConfiguration().smallestScreenWidthDp < MIN_WIDTH_DP) return shortcuts;
        int index = -1;
        for (int i = 0; i < shortcuts.size(); i++) if (split.isInstance(shortcuts.get(i))) index = i;
        if (index < 0) return shortcuts;
        Object target = Reflect.get(shortcuts.get(index), "mTarget");
        Object item = newItem.newInstance(android.R.drawable.ic_menu_view, android.R.string.ok,
                target, container, launcherEvent);
        items.add(item);
        List<Object> list = new ArrayList<>(shortcuts);
        list.add(index + 1, item);
        return list;
    }

    private void begin(Object target, Object container) throws ReflectiveOperationException {
        end();
        ViewGroup recents = Reflect.call(target, "getOverviewPanel");
        selection = new Selection(recents, strings(recents.getContext()), tasks -> launch(target, recents, tasks),
                this::end);
        selection.toggle(Reflect.call(container, "getTaskView"));
    }

    private void end() {
        if (selection == null) return;
        Selection old = selection;
        selection = null;
        old.close();
    }

    /** Leaves Recents the way the stock freeform item does, then asks SystemUI to show the apps. */
    private void launch(Object target, View recents, int[] tasks) {
        end();
        Runnable send = () -> recents.getContext().sendBroadcast(new Intent(MainHook.ACTION_START)
                .setPackage("com.android.systemui")
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                .putExtra(MainHook.EXTRA_TASKS, tasks));
        Runnable home = guarded(() -> {
            Reflect.method(target.getClass(), "returnToHomescreenAfterFreeformShortcut").invoke(target);
            recents.post(send);
        });
        Runnable finish = guarded(() -> Reflect.method(recents.getClass(), "finishRecentsAnimation",
                boolean.class, boolean.class, Runnable.class).invoke(recents, true, false, home));
        guarded(() -> Reflect.method(recents.getClass(), "switchToScreenshot", Runnable.class)
                .invoke(recents, finish)).run();
    }

    private interface Action {
        void run() throws ReflectiveOperationException;
    }

    private static Runnable guarded(Action action) {
        return () -> {
            try {
                action.run();
            } catch (ReflectiveOperationException e) {
                log("Cannot leave Recents", e);
            }
        };
    }

    private Resources strings(Context context) {
        try {
            return context.getPackageManager().getResourcesForApplication(module.getModuleApplicationInfo());
        } catch (PackageManager.NameNotFoundException e) {
            throw new IllegalStateException(e);
        }
    }
}
