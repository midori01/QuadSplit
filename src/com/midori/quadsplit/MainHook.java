package com.midori.quadsplit;

import android.util.Log;

import io.github.libxposed.api.XposedInterface.HookHandle;
import io.github.libxposed.api.XposedModule;

public final class MainHook extends XposedModule {
    static final String ACTION_START = "com.midori.quadsplit.START";
    static final String EXTRA_TASKS = "tasks";
    static final String PERMISSION = "android.permission.MANAGE_ACTIVITY_TASKS";

    private static final String TAG = "QuadSplit";
    private static final String SYSTEM_UI = "com.android.systemui";
    private static final String LAUNCHER = "com.google.android.apps.nexuslauncher";

    private static MainHook module;

    private ClassLoader loader;
    private SplitHost host;
    private RecentsMenu menu;

    static void log(String message, Throwable t) {
        module.log(t == null ? Log.INFO : Log.WARN, TAG, message, t);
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
