package com.midori.quadsplit;

import android.os.Handler;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

final class Threads {
    private Threads() {}

    interface Action {
        void run() throws Exception;
    }

    /** Runs the action on the handler's thread and waits for it; false if it did not finish. */
    static boolean runAndWait(Handler handler, Action action) {
        FutureTask<Void> task = new FutureTask<>(() -> {
            action.run();
            return null;
        });
        if (handler.getLooper().isCurrentThread()) task.run();
        else handler.post(task);
        try {
            task.get(3, TimeUnit.SECONDS);
            return true;
        } catch (ExecutionException e) {
            MainHook.log("Incomplete shutdown", e);
            return true;
        } catch (InterruptedException | TimeoutException e) {
            handler.removeCallbacks(task);
            MainHook.log("Cannot shut down", e);
            return false;
        }
    }
}
