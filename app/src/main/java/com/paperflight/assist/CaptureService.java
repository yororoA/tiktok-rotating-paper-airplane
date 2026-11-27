package com.paperflight.assist;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.app.Activity;
import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import android.view.WindowManager;
import java.util.concurrent.atomic.AtomicBoolean;

public final class CaptureService extends Service {
    private static final String STOP = "com.paperflight.assist.STOP";
    private static final String CHANNEL = "flight_tracking";
    private static final int NOTIFICATION_ID = 17;
    private static volatile CaptureService active;
    private static volatile String status = "";
    private static volatile String lastReport = "";
    private static volatile int tapCount;
    private static volatile int leadMs = 28;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final FlightTracker tracker = new FlightTracker();
    private final TrackingStats stats = new TrackingStats();
    private HandlerThread thread;
    private Handler worker;
    private volatile boolean closing;
    // Main-thread lifecycle. Keep active until BOTH the service and its projection have closed.
    private boolean cleanupStarted, resourcesReleased, destroyed;
    private Intent deferredStart;
    private DisplayManager displays;
    private KeyguardManager keyguard;
    private PowerManager power;
    // Projection, reader and tracker are accessed exclusively on the capture thread.
    private MediaProjection projection;
    private VirtualDisplay mirror;
    private ImageReader reader;
    private int displayWidth, displayHeight, rotation, capturedWidth, capturedHeight;
    private boolean contentVisible = true;
    private boolean surfaceAttached, captureReady;
    private final AtomicBoolean focusCheckQueued = new AtomicBoolean();
    private volatile long windowVersion;
    private PlannedTap plannedTap;
    private GestureAttempt pendingGesture;
    private int trackingRevision;
    private long lastDetectionMs;
    private long nextFrameMs;
    private long lastUsableFrameAt, lastImageStamp, nextReaderRepairAt;
    private long repairBackoffMs = 1000;
    private int usableFramesSinceRepair;
    private long clockOffsetMs = Long.MAX_VALUE;
    private int[] pixels;
    private Context windowContext;

    public static Intent createConsentIntent(Activity activity) {
        MediaProjectionManager manager = activity.getSystemService(MediaProjectionManager.class);
        if (Build.VERSION.SDK_INT >= 34) {
            return manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay());
        }
        return manager.createScreenCaptureIntent();
    }

    public static void start(Context context, int resultCode, Intent resultData) {
        if (resultCode != Activity.RESULT_OK || resultData == null || isRunning()) return;
        Intent request = new Intent(context, CaptureService.class)
                .putExtra("code", resultCode).putExtra("data", resultData);
        CaptureService previous = active;
        if (previous != null && previous.closing) previous.deferredStart = request;
        else context.startForegroundService(request);
    }

    public static void stop(Context context) {
        CaptureService service = active;
        if (service != null) {
            service.deferredStart = null;
            service.finish("辅助已停止");
        }
        else context.stopService(new Intent(context, CaptureService.class));
    }

    public static boolean isRunning() {
        CaptureService service = active;
        return service != null && !service.closing;
    }
    public static boolean isStopping() {
        CaptureService service = active;
        return service != null && service.closing;
    }
    public static String getStatus(Context context) { return status; }
    public static String getLastReport() { return lastReport; }
    public static int getTapCount() { return tapCount; }

    public static int getLeadMs(Context context) {
        return Math.max(0, Math.min(120, context.getSharedPreferences("flight", MODE_PRIVATE)
                .getInt("lead_ms", 28)));
    }

    public static void setLeadMs(Context context, int value) {
        leadMs = Math.max(0, Math.min(120, value));
        context.getSharedPreferences("flight", MODE_PRIVATE).edit().putInt("lead_ms", leadMs).apply();
    }

    static void accessibilityDisconnected() {
        CaptureService service = active;
        if (service != null) service.finish("无障碍服务已关闭，辅助已停止");
    }

    static void windowChanged() {
        CaptureService service = active;
        if (service != null && !service.closing) {
            service.windowVersion++;
            if (service.focusCheckQueued.compareAndSet(false, true)) service.worker.postDelayed(service.focusEvent, 75);
        }
    }

    static boolean canDispatch(long version) {
        CaptureService service = active;
        return service != null && !service.closing && service.windowVersion == version;
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        displays = getSystemService(DisplayManager.class);
        keyguard = getSystemService(KeyguardManager.class);
        power = getSystemService(PowerManager.class);
        thread = new HandlerThread("flight-capture", android.os.Process.THREAD_PRIORITY_DEFAULT);
        thread.start();
        worker = new Handler(thread.getLooper());
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(CHANNEL, "游戏识别", NotificationManager.IMPORTANCE_LOW));
        IntentFilter screen = new IntentFilter(Intent.ACTION_SCREEN_OFF);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(screenOff, screen, RECEIVER_NOT_EXPORTED);
        else registerReceiver(screenOff, screen);
    }

    private final BroadcastReceiver screenOff = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            finish("屏幕已关闭，辅助已停止");
        }
    };

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || STOP.equals(intent.getAction())) {
            if (active == null) active = this;
            deferredStart = null;
            finish("辅助已停止");
            return START_NOT_STICKY;
        }
        if (closing) {
            deferredStart = intent;
            return START_NOT_STICKY;
        }
        if (active == this) return START_NOT_STICKY;
        active = this;
        lastReport = "";
        tapCount = 0;
        leadMs = getLeadMs(this);
        try {
            Notification notification = buildNotification();
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
            Intent data = intent.getParcelableExtra("data");
            int code = intent.getIntExtra("code", Activity.RESULT_CANCELED);
            if (data == null || code != Activity.RESULT_OK) {
                finish("请重新授权屏幕共享");
                return START_NOT_STICKY;
            }
            if (!TapAccessibilityService.setWatching(true)) {
                finish("请先开启无障碍点击服务");
                return START_NOT_STICKY;
            }
            updateStatus("正在连接屏幕共享");
            worker.post(() -> begin(code, data));
        } catch (RuntimeException error) {
            fail("无法启动屏幕共享，请重新授权", error);
        }
        return START_NOT_STICKY;
    }

    private Notification buildNotification() {
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        PendingIntent open = PendingIntent.getActivity(this, 1,
                new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), flags);
        PendingIntent stop = PendingIntent.getService(this, 2, new Intent(this, CaptureService.class).setAction(STOP), flags);
        Notification.Builder builder = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle("纸飞机助手正在运行")
                .setContentText("在抖音或 TikTok 游戏画面中识别并点击")
                .setContentIntent(open)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "停止", stop).build());
        if (Build.VERSION.SDK_INT >= 31) builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        return builder.build();
    }

    private void begin(int code, Intent data) {
        if (closing) return;
        try {
            projection = getSystemService(MediaProjectionManager.class).getMediaProjection(code, data);
            if (projection == null) {
                finish("请重新授权屏幕共享");
                return;
            }
            projection.registerCallback(projectionEvents, worker);
            displays.registerDisplayListener(displayEvents, worker);
            configureSurface(false);
            pollFocus.run();
        } catch (RuntimeException error) {
            fail("屏幕共享启动失败，请重新授权", error);
        }
    }

    private final MediaProjection.Callback projectionEvents = new MediaProjection.Callback() {
        @Override public void onStop() { finish("屏幕共享已结束"); }
        @Override public void onCapturedContentResize(int width, int height) {
            capturedWidth = width;
            capturedHeight = height;
            refreshDisplay();
        }
        @Override public void onCapturedContentVisibilityChanged(boolean visible) {
            contentVisible = visible;
            refreshFocus();
        }
    };

    private final DisplayManager.DisplayListener displayEvents = new DisplayManager.DisplayListener() {
        @Override public void onDisplayAdded(int id) {}
        @Override public void onDisplayRemoved(int id) {
            if (id == Display.DEFAULT_DISPLAY) finish("屏幕连接已结束");
        }
        @Override public void onDisplayChanged(int id) {
            if (id == Display.DEFAULT_DISPLAY) refreshDisplay();
        }
    };

    private void refreshDisplay() {
        if (closing || projection == null) return;
        try {
            configureSurface(false);
            refreshFocus();
        } catch (RuntimeException error) {
            fail("显示尺寸已改变，请重新启动辅助", error);
        }
    }

    @SuppressWarnings("deprecation")
    private void configureSurface(boolean replaceReader) {
        Display display = displays.getDisplay(Display.DEFAULT_DISPLAY);
        if (display == null) throw new IllegalStateException("Default display unavailable");
        DisplayMetrics metrics = new DisplayMetrics();
        display.getRealMetrics(metrics);
        int width = metrics.widthPixels, height = metrics.heightPixels;
        if (Build.VERSION.SDK_INT >= 30) {
            if (windowContext == null) {
                windowContext = createDisplayContext(display)
                        .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null);
            }
            Rect bounds = windowContext.getSystemService(WindowManager.class).getMaximumWindowMetrics().getBounds();
            width = bounds.width();
            height = bounds.height();
        }
        boolean resized = width != displayWidth || height != displayHeight || display.getRotation() != rotation;
        if (!resized && !replaceReader) return;
        displayWidth = width;
        displayHeight = height;
        rotation = display.getRotation();
        resetTracking();
        int frameWidth = Math.min(360, width);
        int frameHeight = Math.max(1, Math.round((float) height * frameWidth / width));
        ImageReader previous = reader;
        reader = ImageReader.newInstance(frameWidth, frameHeight, PixelFormat.RGBA_8888, 3);
        try {
            pixels = new int[frameWidth * frameHeight];
            reader.setOnImageAvailableListener(this::onFrame, worker);
            if (mirror == null) {
                mirror = projection.createVirtualDisplay("Flight tracking", frameWidth, frameHeight,
                        metrics.densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.getSurface(), null, worker);
                if (mirror == null) throw new IllegalStateException("Virtual display unavailable");
                surfaceAttached = true;
            } else {
                if (resized) mirror.resize(frameWidth, frameHeight, metrics.densityDpi);
                if (surfaceAttached) mirror.setSurface(reader.getSurface());
            }
        } finally {
            if (previous != null) previous.close();
        }
    }

    private final Runnable focusEvent = () -> {
        focusCheckQueued.set(false);
        refreshFocus();
    };

    private final Runnable pollFocus = new Runnable() {
        @Override public void run() {
            refreshFocus();
            if (!closing) worker.postDelayed(this, 1000);
        }
    };

    private boolean unlocked() {
        return power.isInteractive() && !keyguard.isKeyguardLocked();
    }

    private void refreshFocus() {
        if (closing || mirror == null) return;
        try {
            if (!unlocked()) {
                finish("屏幕已锁定，辅助已停止");
                return;
            }
            boolean portrait = displayHeight > displayWidth;
            boolean attach = portrait && TapAccessibilityService.gameInForeground();
            if (attach != surfaceAttached) {
                mirror.setSurface(attach ? reader.getSurface() : null);
                surfaceAttached = attach;
            }
            String pause = null;
            if (!portrait) pause = "请将游戏切回竖屏";
            else if (!attach || !contentVisible) pause = "等待切换到抖音或 TikTok";
            else if (capturedWidth > 0 && (capturedWidth != displayWidth || capturedHeight != displayHeight)) {
                pause = "请停止辅助并选择共享整个屏幕";
            }
            if (captureReady != (pause == null)) {
                captureReady = pause == null;
                resetTracking();
                if (!captureReady) publishReport();
                worker.removeCallbacks(checkFrameFlow);
                if (captureReady) {
                    updateStatus("正在寻找飞机和绿块");
                    lastUsableFrameAt = System.nanoTime() / 1_000_000L;
                    stats.beginSegment(lastUsableFrameAt);
                    nextReaderRepairAt = 0;
                    repairBackoffMs = 1000;
                    worker.postDelayed(checkFrameFlow, 350);
                }
            }
            if (pause != null) updateStatus(pause);
        } catch (RuntimeException error) {
            fail("屏幕监测已中断，请重新启动辅助", error);
        }
    }

    private final Runnable checkFrameFlow = new Runnable() {
        @Override public void run() {
            if (closing || !captureReady) return;
            long now = System.nanoTime() / 1_000_000L;
            if (now - lastUsableFrameAt >= 350) {
                // Notifications and buffers have different lifetimes on some devices.
                // Acquire only a real, newly produced image if one is waiting.
                onFrame(reader);
                if (!closing && now - lastUsableFrameAt >= 350 && now >= nextReaderRepairAt) {
                    refreshFocus();
                    if (!closing && captureReady) {
                        try {
                            configureSurface(true);
                            usableFramesSinceRepair = 0;
                            nextReaderRepairAt = now + repairBackoffMs;
                            repairBackoffMs = Math.min(8000, repairBackoffMs * 2);
                        } catch (RuntimeException error) {
                            fail("屏幕画面已中断，请重新启动辅助", error);
                        }
                    }
                }
            }
            if (!closing && captureReady) worker.postDelayed(this, 350);
        }
    };

    private void onFrame(ImageReader source) {
        if (closing || source != reader) return;
        try (Image image = source.acquireLatestImage()) {
            if (image == null || closing || !captureReady) return;
            long now = System.nanoTime() / 1_000_000L;
            long stamp = image.getTimestamp();
            if (stamp != 0 && stamp == lastImageStamp) return;
            lastImageStamp = stamp;
            long frameTime = frameTimeMs(stamp, now);
            // An out-of-order buffer cannot contradict a plan based on a newer
            // game pose. The original plan still has its own deadline and checks.
            if (plannedTap != null && frameTime <= plannedTap.frameTime) return;
            if (now - frameTime > 95) {
                if (plannedTap != null) dropPlan(TrackingStats.TapOutcome.EXPIRED);
                return;
            }
            lastUsableFrameAt = now;
            if (usableFramesSinceRepair < 8 && ++usableFramesSinceRepair == 8) {
                repairBackoffMs = 1000;
                nextReaderRepairAt = 0;
            }
            if (pendingGesture != null) return;
            if (plannedTap != null && !canDispatch(plannedTap.version)) dropPlan(TrackingStats.TapOutcome.CONTEXT_CHANGED);
            if (plannedTap == null && frameTime < nextFrameMs) return;
            long version = windowVersion;
            unpack(image);
            long beforeAnalyze = System.nanoTime() / 1_000_000L;
            FlightTracker.Result result = tracker.analyzeAbgr(pixels, image.getWidth(), image.getHeight(),
                    frameTime, beforeAnalyze, leadMs);
            if (plannedTap != null) {
                // The tracker has already evaluated this image. Keep its new
                // prediction (including a reconfirmation of the same due time).
                stats.outcome(plannedTap.predictedAt, beforeAnalyze, result.shouldTap
                        ? TrackingStats.TapOutcome.REPLACED : TrackingStats.TapOutcome.NEW_FRAME);
                cancelPlannedTap();
            }
            stats.frame(beforeAnalyze, result.detected, result.shouldTap, result.sectorHalfWidth);
            if (result.detected) lastDetectionMs = beforeAnalyze;
            boolean tracking = lastDetectionMs != 0 && beforeAnalyze - lastDetectionMs < 240;
            long interval = tracking ? 17 : 72;
            // Advance from the last deadline so 90/120 Hz sources do not round the
            // tracking rate down to a fixed divisor of the display refresh rate.
            if (nextFrameMs <= frameTime) {
                nextFrameMs = nextFrameMs == 0 || frameTime - nextFrameMs > interval
                        ? frameTime + interval : nextFrameMs + interval;
            }
            if (result.shouldTap) {
                int x = Math.round(result.tapX * (displayWidth - 1));
                int y = Math.round(result.tapY * (displayHeight - 1));
                if (!canDispatch(version)) {
                    stats.outcome(beforeAnalyze, beforeAnalyze, TrackingStats.TapOutcome.CONTEXT_CHANGED);
                    if (result.delayMs == 0) tracker.tapNotDelivered();
                    else tracker.discardTapPrediction();
                } else if (result.delayMs == 0) dispatchTap(x, y, beforeAnalyze, beforeAnalyze + 28, version, false);
                else if (result.delayMs > 0 && result.delayMs <= 50) {
                    long due = beforeAnalyze + result.delayMs;
                    plannedTap = new PlannedTap(x, y, frameTime, beforeAnalyze, due, version);
                    worker.postDelayed(plannedTap, Math.max(0, due - System.nanoTime() / 1_000_000L));
                } else {
                    stats.outcome(beforeAnalyze, beforeAnalyze, TrackingStats.TapOutcome.EXPIRED);
                    tracker.discardTapPrediction();
                }
            }
            updateStatus(tracking ? "正在跟踪飞机和绿块" : "正在寻找飞机和绿块");
        } catch (RuntimeException error) {
            fail("画面读取失败，请重新启动辅助", error);
        }
    }

    private final class PlannedTap implements Runnable {
        final int x, y;
        final long frameTime, predictedAt, due, version;
        final int revision = trackingRevision;

        PlannedTap(int x, int y, long frameTime, long predictedAt, long due, long version) {
            this.x = x;
            this.y = y;
            this.frameTime = frameTime;
            this.predictedAt = predictedAt;
            this.due = due;
            this.version = version;
        }

        @Override public void run() {
            if (plannedTap != this) return;
            if (closing || !captureReady || revision != trackingRevision || !canDispatch(version)) {
                dropPlan(TrackingStats.TapOutcome.CONTEXT_CHANGED);
                return;
            }
            // If a producer submitted a newer buffer while this task was queued,
            // let its measured pose replace this prediction before dispatching.
            onFrame(reader);
            if (plannedTap != this) return;
            long deadline = due + 9;
            if (closing || !captureReady || !canDispatch(version)) {
                dropPlan(TrackingStats.TapOutcome.CONTEXT_CHANGED);
                return;
            }
            if (System.nanoTime() / 1_000_000L > deadline) {
                dropPlan(TrackingStats.TapOutcome.EXPIRED);
                return;
            }
            plannedTap = null;
            dispatchTap(x, y, predictedAt, deadline, version, true);
        }
    }

    private void cancelPlannedTap() {
        if (plannedTap == null) return;
        worker.removeCallbacks(plannedTap);
        plannedTap = null;
    }

    private void dropPlan(TrackingStats.TapOutcome cause) {
        if (plannedTap == null) return;
        stats.outcome(plannedTap.predictedAt, System.nanoTime() / 1_000_000L, cause);
        cancelPlannedTap();
        tracker.discardTapPrediction();
    }

    private void dispatchTap(int x, int y, long predictedAt, long deadline, long version, boolean delayed) {
        GestureAttempt attempt = new GestureAttempt();
        TrackingStats.TapOutcome outcome;
        try {
            if (!unlocked()) {
                stats.outcome(predictedAt, System.nanoTime() / 1_000_000L, TrackingStats.TapOutcome.CONTEXT_CHANGED);
                finish("屏幕已锁定，辅助已停止");
                return;
            }
            outcome = TapAccessibilityService.tap(x, y, deadline, version, attempt, worker);
        } catch (RuntimeException error) {
            stats.outcome(predictedAt, System.nanoTime() / 1_000_000L, TrackingStats.TapOutcome.ERROR);
            fail("系统点击服务已中断，请重新启动辅助", error);
            return;
        }
        long sentAt = System.nanoTime() / 1_000_000L;
        stats.outcome(predictedAt, sentAt, outcome);
        if (outcome == TrackingStats.TapOutcome.ACCEPTED) {
            if (delayed) tracker.delayedTapDispatched(sentAt);
            pendingGesture = attempt;
            worker.postDelayed(attempt, 600);
        } else if (!closing) {
            if (delayed) tracker.discardTapPrediction();
            else tracker.tapNotDelivered();
        }
    }

    private final class GestureAttempt extends AccessibilityService.GestureResultCallback implements Runnable {
        private final int revision = trackingRevision;
        private boolean clearPending() {
            if (pendingGesture != this) return false;
            pendingGesture = null;
            worker.removeCallbacks(this);
            return !closing;
        }
        @Override public void onCompleted(GestureDescription gesture) {
            if (clearPending()) tapCount++;
        }
        @Override public void onCancelled(GestureDescription gesture) {
            if (clearPending() && revision == trackingRevision) tracker.tapNotDelivered();
        }
        @Override public void run() {
            // Outcome unknown. Resume frame processing, preserving the tracker's
            // latch until the plane exits or the target changes. A late callback
            // belongs to this attempt and cannot clear its successor.
            clearPending();
        }
    }

    // Surface timestamps normally use CLOCK_MONOTONIC. Align a device-specific timebase
    // by its smallest observed arrival offset while preserving real inter-frame spacing.
    private long frameTimeMs(long stampNs, long now) {
        if (stampNs <= 0) return now;
        long stamp = stampNs / 1_000_000L;
        long offset = now - stamp;
        if (offset >= -2 && offset <= 5000) return Math.min(stamp, now);
        clockOffsetMs = Math.min(clockOffsetMs, offset);
        return stamp + clockOffsetMs;
    }

    private void unpack(Image image) {
        Image.Plane plane = image.getPlanes()[0];
        FramePixels.copyRgba(plane.getBuffer(), plane.getRowStride(), plane.getPixelStride(),
                image.getWidth(), image.getHeight(), pixels);
    }

    private void resetTracking() {
        dropPlan(TrackingStats.TapOutcome.CONTEXT_CHANGED);
        trackingRevision++;
        tracker.reset();
        nextFrameMs = 0;
        lastDetectionMs = 0;
        lastImageStamp = -1;
        clockOffsetMs = Long.MAX_VALUE;
    }

    private synchronized void updateStatus(String message) {
        if (active == this && !closing && !status.equals(message)) status = message;
    }

    private void fail(String message, RuntimeException error) {
        Log.w("FlightCapture", message, error);
        finish(message);
    }

    private synchronized void finish(String message) {
        if (closing) return;
        closing = true;
        status = message;
        if (Looper.myLooper() == Looper.getMainLooper()) beginShutdown();
        else main.post(this::beginShutdown);
    }

    @Override public void onTaskRemoved(Intent rootIntent) {
        deferredStart = null;
        finish("辅助已停止");
        super.onTaskRemoved(rootIntent);
    }

    private void beginShutdown() {
        if (cleanupStarted) return;
        cleanupStarted = true;
        try {
            if (active == this) TapAccessibilityService.setWatching(false);
        } catch (RuntimeException error) {
            Log.w("FlightCapture", "Disabling window subscriptions", error);
        }
        worker.removeCallbacksAndMessages(null);
        worker.postAtFrontOfQueue(this::releaseResources);
    }

    // Release from the same looper that receives frames. A new consent result
    // stays queued until every old projection operation, including stop(), returns.
    private void releaseResources() {
        dropPlan(TrackingStats.TapOutcome.CONTEXT_CHANGED);
        publishReport();
        try {
            displays.unregisterDisplayListener(displayEvents);
            if (projection != null) projection.unregisterCallback(projectionEvents);
        } catch (RuntimeException error) {
            Log.w("FlightCapture", "Unregistering projection callbacks", error);
        }
        try {
            if (mirror != null) mirror.release();
        } catch (RuntimeException error) {
            Log.w("FlightCapture", "Releasing virtual display", error);
        }
        try {
            if (reader != null) reader.close();
        } catch (RuntimeException error) {
            Log.w("FlightCapture", "Closing frame reader", error);
        }
        try {
            if (projection != null) projection.stop();
        } catch (RuntimeException error) {
            Log.w("FlightCapture", "Stopping projection", error);
        } finally {
            mirror = null;
            reader = null;
            projection = null;
            pendingGesture = null;
            pixels = null;
            thread.quit();
            main.post(() -> {
                resourcesReleased = true;
                if (destroyed) completeShutdown();
                else stopSelf();
            });
        }
    }

    private void publishReport() {
        String report = stats.finishSegment(System.nanoTime() / 1_000_000L);
        if (!report.isEmpty()) lastReport = report + "\n点击提前量　" + leadMs + " ms";
    }

    private void completeShutdown() {
        if (active != this) return;
        active = null;
        if (deferredStart != null) {
            Intent request = deferredStart;
            deferredStart = null;
            try {
                getApplicationContext().startForegroundService(request);
            } catch (RuntimeException error) {
                status = "请返回助手重新启动屏幕共享";
                Log.w("FlightCapture", "Starting the next session", error);
            }
        }
    }

    @Override public void onDestroy() {
        destroyed = true;
        if (!closing) {
            closing = true;
            if (active == this) status = "辅助已停止";
        }
        unregisterReceiver(screenOff);
        stopForeground(STOP_FOREGROUND_REMOVE);
        if (resourcesReleased) completeShutdown();
        else beginShutdown();
        super.onDestroy();
    }
}
