package com.paperflight.assist;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.accessibilityservice.GestureDescription;
import android.content.Intent;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.Region;
import android.os.Build;
import android.os.Handler;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import java.util.List;

public final class TapAccessibilityService extends AccessibilityService {
    private static volatile TapAccessibilityService connected;
    private volatile boolean watching;
    private long lastFocusRefreshMs;

    public static boolean isConnected() {
        return connected != null;
    }

    private static boolean isGame(CharSequence name) {
        if (name == null) return false;
        switch (name.toString()) {
            case "com.ss.android.ugc.aweme":
            case "com.ss.android.ugc.aweme.lite":
            case "com.zhiliaoapp.musically":
            case "com.ss.android.ugc.trill":
                return true;
            default:
                return false;
        }
    }

    @Override protected void onServiceConnected() {
        super.onServiceConnected();
        connected = this;
        setWatching(CaptureService.isRunning());
    }

    // Called on the main thread at the two session boundaries. The XML defaults
    // leave the service connected with no window subscriptions between sessions.
    static boolean setWatching(boolean enable) {
        TapAccessibilityService service = connected;
        if (service == null) return false;
        AccessibilityServiceInfo info = service.getServiceInfo();
        if (info == null) return false;
        info.eventTypes = enable ? AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                | AccessibilityEvent.TYPE_WINDOWS_CHANGED : 0;
        if (enable) info.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
        else info.flags &= ~AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
        service.setServiceInfo(info);
        if (Build.VERSION.SDK_INT >= 33) service.setCacheEnabled(enable);
        service.watching = enable;
        return true;
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        if (!watching) return;
        // Renaming an accessibility pane/window leaves its input region and
        // ownership unchanged. Mixed changes and older APIs stay conservative.
        if (Build.VERSION.SDK_INT >= 28
                && titleOnly(event.getEventType(), event.getWindowChanges(), event.getContentChangeTypes())) return;
        CaptureService.windowChanged();
    }

    static boolean titleOnly(int type, int windows, int content) {
        return (type == AccessibilityEvent.TYPE_WINDOWS_CHANGED && windows == AccessibilityEvent.WINDOWS_CHANGE_TITLE)
                || (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                && content == AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_TITLE);
    }

    static boolean gameInForeground() {
        TapAccessibilityService service = connected;
        if (service == null || !service.watching) return false;
        AccessibilityNodeInfo root = Build.VERSION.SDK_INT >= 33
                ? service.getRootInActiveWindow(0) : service.getRootInActiveWindow();
        try {
            if (root != null && isGame(root.getPackageName())) return true;
        } finally {
            if (root != null) root.recycle();
        }
        // Some overlays retain accessibility focus until the user's next touch.
        // Resolve the input-focused application independently when that happens.
        long now = SystemClock.uptimeMillis();
        if (Build.VERSION.SDK_INT >= 33 && now - service.lastFocusRefreshMs >= 2000) {
            service.lastFocusRefreshMs = now;
            service.clearCache();
        }
        List<AccessibilityWindowInfo> windows = service.getWindows();
        try {
            for (AccessibilityWindowInfo window : windows) {
                if (window.getType() == AccessibilityWindowInfo.TYPE_APPLICATION && window.isFocused()) {
                    return belongsToGame(window);
                }
            }
            return false;
        } finally {
            for (AccessibilityWindowInfo window : windows) window.recycle();
        }
    }

    private static boolean belongsToGame(AccessibilityWindowInfo window) {
        AccessibilityNodeInfo root = Build.VERSION.SDK_INT >= 33 ? window.getRoot(0) : window.getRoot();
        try {
            return root != null && isGame(root.getPackageName());
        } finally {
            if (root != null) root.recycle();
        }
    }

    // Window list is ordered front to back. Recheck the actual destination at injection time.
    static TrackingStats.TapOutcome tap(int x, int y, long deadlineMs, long windowVersion,
                                        GestureResultCallback callback, Handler handler) {
        TapAccessibilityService service = connected;
        if (service == null || !service.watching || !CaptureService.isRunning()) {
            return TrackingStats.TapOutcome.CONTEXT_CHANGED;
        }
        List<AccessibilityWindowInfo> windows = service.getWindows();
        Region region = new Region();
        boolean allowed = false;
        try {
            for (AccessibilityWindowInfo window : windows) {
                if (Build.VERSION.SDK_INT >= 30) {
                    window.getRegionInScreen(region);
                } else {
                    Rect bounds = new Rect();
                    window.getBoundsInScreen(bounds);
                    region.set(bounds);
                }
                if (!region.contains(x, y)) continue;
                if (window.getType() == AccessibilityWindowInfo.TYPE_APPLICATION
                        && (window.isActive() || window.isFocused())) allowed = belongsToGame(window);
                break;
            }
        } finally {
            for (AccessibilityWindowInfo window : windows) window.recycle();
        }
        if (!allowed || connected != service || !CaptureService.canDispatch(windowVersion)) {
            return TrackingStats.TapOutcome.CONTEXT_CHANGED;
        }
        if (System.nanoTime() / 1_000_000L > deadlineMs) return TrackingStats.TapOutcome.EXPIRED;
        Path path = new Path();
        path.moveTo(x, y);
        GestureDescription tap = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, 24))
                .build();
        return service.dispatchGesture(tap, callback, handler)
                ? TrackingStats.TapOutcome.ACCEPTED : TrackingStats.TapOutcome.REJECTED;
    }

    @Override public void onInterrupt() {
        if (watching) CaptureService.windowChanged();
    }

    private void disconnect() {
        if (connected == this) {
            connected = null;
            watching = false;
            CaptureService.accessibilityDisconnected();
        }
    }

    @Override public boolean onUnbind(Intent intent) {
        disconnect();
        return super.onUnbind(intent);
    }

    @Override public void onDestroy() {
        disconnect();
        super.onDestroy();
    }
}
