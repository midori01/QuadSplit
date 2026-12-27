package android.window;
public final class WindowContainerTransaction {
    public WindowContainerTransaction setBounds(WindowContainerToken t, android.graphics.Rect r) { return this; }
    public WindowContainerTransaction setScreenSizeDp(WindowContainerToken t, int w, int h) { return this; }
    public WindowContainerTransaction setExcludeImeInsets(WindowContainerToken t, boolean v) { return this; }
    public WindowContainerTransaction reorder(WindowContainerToken t, boolean onTop) { return this; }
    public WindowContainerTransaction reparent(WindowContainerToken t, WindowContainerToken parent, boolean onTop) { return this; }
    public WindowContainerTransaction reparentTasks(WindowContainerToken from, WindowContainerToken to, int[] modes, int[] types, boolean onTop) { return this; }
    public WindowContainerTransaction startTask(int taskId, android.os.Bundle options) { return this; }
    public WindowContainerTransaction sendPendingIntent(android.app.PendingIntent sender, android.content.Intent fillIn, android.os.Bundle options) { return this; }
    public WindowContainerTransaction setAdjacentRoots(WindowContainerToken... roots) { return this; }
    public WindowContainerTransaction clearAdjacentRoots(WindowContainerToken t) { return this; }
    public WindowContainerTransaction setDisallowOverrideBoundsForChildren(WindowContainerToken t, boolean v) { return this; }
    public WindowContainerTransaction setDisallowOverrideWindowingModeForChildren(WindowContainerToken t, boolean v) { return this; }
    public WindowContainerTransaction setInterceptBackPressedOnTaskRoot(WindowContainerToken t, boolean v) { return this; }
}
