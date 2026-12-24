package com.midori.quadsplit;

import static com.midori.quadsplit.MainHook.log;

import android.app.ActivityManager.RunningTaskInfo;
import android.content.Context;
import android.content.Intent;
import android.hardware.input.InputManager;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.View;
import android.widget.ImageButton;

import java.lang.reflect.Method;
import java.util.function.IntPredicate;

import io.github.libxposed.api.XposedInterface;

/** Runs in SystemUI: offers the grid in the stock menu under an app's handle, on the unused desktop button. */
final class HandleButton {
    private static final int DISABLED_ALPHA = 97;

    private HandleButton() {}

    static void install(XposedInterface xposed, ClassLoader loader, IntPredicate inGrid) throws ReflectiveOperationException {
        for (Method m : loader.loadClass("com.android.wm.shell.windowdecor.HandleMenu").getDeclaredMethods()) {
            if (m.getName().equals("show")) xposed.deoptimize(m);
        }
        Class<?> pill = loader.loadClass("com.android.wm.shell.windowdecor.WindowingPillView");
        xposed.hook(Reflect.method(pill, "bind", RunningTaskInfo.class, boolean.class)).intercept(chain -> {
            Object result = chain.proceed();
            try {
                show((View) chain.getThisObject(), (RunningTaskInfo) chain.getArg(0), inGrid);
            } catch (Throwable t) {
                log("Cannot add the handle menu button", t);
            }
            return result;
        });
    }

    private static void show(View pill, RunningTaskInfo app, IntPredicate inGrid) throws ReflectiveOperationException {
        ImageButton button = Reflect.get(pill, "desktopBtn");
        ImageButton split = Reflect.get(pill, "splitscreenBtn");
        Context context = pill.getContext();
        if (button.getVisibility() == View.VISIBLE || split.getVisibility() != View.VISIBLE
                || !MainHook.fits(context)) return;
        if (inGrid.test(app.taskId)) {
            split.setEnabled(false);
            split.setImageAlpha(DISABLED_ALPHA);
        }
        String label = MainHook.strings(context).getString(R.string.menu_item);
        button.setImageDrawable(new GridIcon(split.getDrawable().getIntrinsicWidth()));
        button.setAccessibilityDelegate(null);
        button.setContentDescription(label);
        button.setTooltipText(label);
        button.setSelected(false);
        button.setEnabled(true);
        button.setImageAlpha(255);
        button.setVisibility(View.VISIBLE);
        Object close = Reflect.get(pill, "onPillItemClicked");
        button.setOnClickListener(v -> {
            try {
                Reflect.call(close, "invoke");
                pickApps(context, app.taskId);
            } catch (Throwable t) {
                log("Cannot open Recents", t);
            }
        });
    }

    private static void pickApps(Context context, int taskId) throws ReflectiveOperationException {
        context.sendBroadcast(new Intent(MainHook.ACTION_PICK)
                .setPackage(MainHook.LAUNCHER)
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                .putExtra(MainHook.EXTRA_TASKS, new int[] {taskId}));
        InputManager input = context.getSystemService(InputManager.class);
        Method inject = Reflect.method(InputManager.class, "injectInputEvent", InputEvent.class, int.class);
        long now = SystemClock.uptimeMillis();
        for (int action : new int[] {KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP}) {
            inject.invoke(input, new KeyEvent(now, now, action, KeyEvent.KEYCODE_APP_SWITCH, 0, 0,
                    KeyCharacterMap.VIRTUAL_KEYBOARD, 0, KeyEvent.FLAG_FROM_SYSTEM, InputDevice.SOURCE_KEYBOARD), 0);
        }
    }
}
