package com.midori.quadsplit;

import android.content.Context;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import android.util.Log;
import android.view.Display;

import io.github.libxposed.api.XposedInterface.HookHandle;
import io.github.libxposed.api.XposedModule;

public final class MainHook extends XposedModule {
    static final String ACTION_START = "com.midori.quadsplit.START";
    static final String ACTION_PICK = "com.midori.quadsplit.PICK";
    static final String EXTRA_TASKS = "tasks";
    /** What to start where the task id is -1. */
    static final String EXTRA_INTENTS = "intents";
    static final int MIN_WIDTH_DP = 600;
    static final String PERMISSION = "android.permission.MANAGE_ACTIVITY_TASKS";

    private static final String TAG = "QuadSplit";
    private static final String SYSTEM_UI = "com.android.systemui";
    static final String LAUNCHER = "com.google.android.apps.nexuslauncher";

    private static MainHook module;

    private ClassLoader loader;
    private SplitHost host;
    private RecentsMenu menu;

    static void log(String message, Throwable t) {
        module.log(t == null ? Log.INFO : Log.WARN, TAG, message, t);
    }

    /** The grid is for the unfolded built-in screen only. */
    static boolean fits(Context context) {
        return context.getResources().getConfiguration().smallestScreenWidthDp >= MIN_WIDTH_DP
                && context.getDisplay().getDisplayId() == Display.DEFAULT_DISPLAY;
    }

    static Resources strings(Context context) {
        try {
            return context.getPackageManager().getResourcesForApplication(module.getModuleApplicationInfo());
        } catch (PackageManager.NameNotFoundException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void onPackageReady(PackageReadyParam param) {
        if (param.isFirstPackage()) install(param.getPackageName(), param.getClassLoader(), null);
    }

    private void install(String packageName, ClassLoader loader, Object coordinator) {
        module = this;
        this.loader = loader;
        try {
            switch (packageName) {
                case SYSTEM_UI -> host = new SplitHost(this, loader, coordinator);
                case LAUNCHER -> menu = new RecentsMenu(this, loader);
                default -> { }
            }
        } catch (Throwable t) {
            log("Not available in " + packageName, t);
        }
    }

    /** Lets an update take over without restarting SystemUI or the launcher. */
    @Override
    public boolean onHotReloading(HotReloadingParam param) {
        if (host != null) {
            if (!host.shutDown()) return false;
            param.setSavedInstanceState(new Object[] {SYSTEM_UI, loader, host.coordinator()});
        } else if (menu != null) {
            if (!menu.shutDown()) return false;
            param.setSavedInstanceState(new Object[] {LAUNCHER, loader, null});
        } else {
            return false;
        }
        return true;
    }

    @Override
    public void onHotReloaded(HotReloadedParam param) {
        param.getOldHookHandles().forEach(HookHandle::unhook);
        Object[] state = (Object[]) param.getSavedInstanceState();
        install((String) state[0], (ClassLoader) state[1], state[2]);
    }
}
