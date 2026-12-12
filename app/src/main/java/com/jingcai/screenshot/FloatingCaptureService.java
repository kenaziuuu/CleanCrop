package com.jingcai.screenshot;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.widget.Toast;

import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class FloatingCaptureService extends Service {
    static final String CONSENT = "screen_capture_consent";
    private static final String STOP = "com.jingcai.screenshot.STOP_FLOATING_CAPTURE";
    private static final String CHANNEL = "floating_capture";
    private static final String TAG = "FloatingCapture";
    private static final int NOTIFICATION_ID = 21;
    private static boolean running;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService work = Executors.newSingleThreadExecutor();
    private final Runnable frameTimeout = () -> finishCapture("没有读到可截取的画面");
    private final Runnable queueListener = this::onQueueChanged;
    private FloatingCaptureOverlay overlay;
    private ImageStore store;
    private SaveFolders folders;
    private FloatingCaptureQueue queue;
    private MediaProjection projection;
    private VirtualDisplay display;
    private ImageReader reader;
    private Toast feedback;
    private int width;
    private int height;
    private boolean capturing;
    private boolean destroyed;
    private boolean panelOpen;
    private boolean loadingHistory;
    private boolean confirmDelete;
    private int historyRequest;
    private int index;
    private int lastPending;
    private List<ImageStore.Result> history = Collections.emptyList();

    private final MediaProjection.Callback projectionCallback = new MediaProjection.Callback() {
        @Override public void onStop() {
            stopSelf();
        }

        @Override public void onCapturedContentResize(int width, int height) {
            resize(width, height);
        }
    };

    static boolean isRunning() {
        return running;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (running) return START_NOT_STICKY;
        try {
            startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            if (!Settings.canDrawOverlays(this)) throw new IllegalStateException("Overlay permission revoked");
            @SuppressWarnings("deprecation")
            Intent consent = intent.getParcelableExtra(CONSENT);
            if (consent == null) throw new IllegalStateException("Missing screen capture consent");
            MediaProjectionManager manager = getSystemService(MediaProjectionManager.class);
            projection = manager.getMediaProjection(Activity.RESULT_OK, consent);
            if (projection == null) throw new IllegalStateException("Screen projection unavailable");
            projection.registerCallback(projectionCallback, main);
            overlay = new FloatingCaptureOverlay(this);
            Point size = overlay.screenSize();
            width = size.x;
            height = size.y;
            // Keep one authorized display, and attach a reader only for the requested frame.
            display = projection.createVirtualDisplay("Jingcai Screenshot", width, height, density(),
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, null, null, main);
            if (display == null) throw new IllegalStateException("Virtual display unavailable");
            store = new ImageStore(getContentResolver());
            folders = new SaveFolders(this);
            queue = FloatingCaptureQueue.get(this);
            lastPending = queue.pendingCount();
            queue.addListener(queueListener);
            overlay.showBall(this::openHistory, this::capture);
            running = true;
        } catch (RuntimeException ex) {
            Log.w(TAG, "Could not start screen capture", ex);
            toast("无法开启悬浮截图，请重新授权");
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    private Notification notification() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(
                CHANNEL, "悬浮截图", NotificationManager.IMPORTANCE_LOW));
        int immutable = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), immutable);
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, FloatingCaptureService.class).setAction(STOP), immutable);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle("净裁悬浮截图已开启")
                .setContentText("双击小球截图，单击查看成果")
                .setContentIntent(open)
                .addAction(new Notification.Action.Builder(null, "停止", stop).build())
                .setOngoing(true)
                .build();
    }

    @Override
    public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        if (overlay == null) return;
        overlay.reposition();
        if (Build.VERSION.SDK_INT < 34) {
            Point size = overlay.screenSize();
            resize(size.x, size.y);
        }
    }

    private void resize(int newWidth, int newHeight) {
        if (display == null || newWidth < 1 || newHeight < 1 || (width == newWidth && height == newHeight)) return;
        boolean waiting = reader != null;
        try {
            closeReader();
            display.resize(newWidth, newHeight, density());
            width = newWidth;
            height = newHeight;
            if (waiting) readFrame();
        } catch (RuntimeException ex) {
            Log.w(TAG, "Could not resize capture", ex);
            toast("屏幕捕获已结束，请重新开启");
            stopSelf();
        }
    }

    private int density() {
        return getResources().getConfiguration().densityDpi;
    }

    private void capture() {
        if (capturing || display == null || destroyed) return;
        if (!queue.canAccept((long) width * height * 4)) {
            toast("裁剪队列暂满，请稍后再试");
            return;
        }
        capturing = true;
        if (feedback != null) feedback.cancel();
        overlay.hide();
        // Let the compositor remove the overlay before mirroring a frame.
        main.postDelayed(this::readFrame, 140);
    }

    private void readFrame() {
        if (destroyed || !capturing) return;
        try {
            reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2);
            reader.setOnImageAvailableListener(this::imageAvailable, main);
            display.setSurface(reader.getSurface());
            main.postDelayed(frameTimeout, 2500);
        } catch (RuntimeException | OutOfMemoryError ex) {
            Log.w(TAG, "Could not attach capture surface", ex);
            finishCapture("截图失败，请重试");
        }
    }

    private void imageAvailable(ImageReader source) {
        if (source != reader) return;
        Bitmap frame;
        try (Image image = source.acquireLatestImage()) {
            if (image == null) return;
            frame = copyFrame(image);
            if (!hasVisibleContent(frame)) {
                frame.recycle();
                return;
            }
        } catch (RuntimeException | OutOfMemoryError ex) {
            Log.w(TAG, "Could not copy screenshot", ex);
            finishCapture("无法读取截图，请重试");
            return;
        }
        try {
            closeReader();
        } catch (RuntimeException ex) {
            frame.recycle();
            Log.w(TAG, "Could not detach screenshot reader", ex);
            finishCapture("屏幕捕获已结束，请重新开启");
            return;
        }
        String message = null;
        boolean added = false;
        try {
            added = queue.enqueue(frame, folders.defaultFolder());
            if (!added) message = "裁剪队列暂满，请稍后再试";
        } catch (OutOfMemoryError | RuntimeException ex) {
            Log.w(TAG, "Could not queue screenshot", ex);
            message = "无法加入裁剪队列，请重试";
        } finally {
            if (!added) frame.recycle();
        }
        finishCapture(message);
    }

    private static Bitmap copyFrame(Image image) {
        int width = image.getWidth(), height = image.getHeight();
        Image.Plane plane = image.getPlanes()[0];
        ByteBuffer pixels = plane.getBuffer();
        int rowBytes = width * 4;
        if (plane.getRowStride() != rowBytes) {
            ByteBuffer packed = ByteBuffer.allocateDirect(rowBytes * height);
            ByteBuffer row = pixels.duplicate();
            int start = pixels.position(), limit = pixels.limit();
            for (int y = 0; y < height; y++) {
                int offset = start + y * plane.getRowStride();
                row.limit(limit).position(offset).limit(offset + rowBytes);
                packed.put(row);
            }
            packed.flip();
            pixels = packed;
        }
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        try {
            bitmap.copyPixelsFromBuffer(pixels);
            bitmap.setHasAlpha(false);
            return bitmap;
        } catch (RuntimeException ex) {
            bitmap.recycle();
            throw ex;
        }
    }

    private static boolean hasVisibleContent(Bitmap frame) {
        // Some protected or unavailable surfaces yield a black frame with system bars.
        for (int row = 1; row <= 14; row++) {
            for (int col = 1; col <= 14; col++) {
                int pixel = frame.getPixel(frame.getWidth() * col / 15, frame.getHeight() * row / 15);
                if ((pixel & 0xFFFFFF) != 0) return true;
            }
        }
        return false;
    }

    private void closeReader() {
        main.removeCallbacks(frameTimeout);
        if (reader == null) return;
        try {
            display.setSurface(null);
        } finally {
            reader.close();
            reader = null;
        }
    }

    private void finishCapture(String message) {
        if (destroyed) return;
        try {
            closeReader();
            capturing = false;
            overlay.showBall(this::openHistory, this::capture);
            if (message != null) toast(message);
        } catch (RuntimeException ex) {
            Log.w(TAG, "Capture window is no longer available", ex);
            stopSelf();
        }
    }

    private void openHistory() {
        panelOpen = true;
        overlay.showPanel(this::closeHistory, () -> showHistoryImage(index + 1),
                () -> showHistoryImage(index - 1), this::deleteHistoryImage, this::stopSelf);
        loadHistory(0);
    }

    private void closeHistory() {
        historyRequest++;
        panelOpen = false;
        history = Collections.emptyList();
        overlay.showBall(this::openHistory, this::capture);
    }

    private void onQueueChanged() {
        int pending = queue.pendingCount();
        boolean finished = pending < lastPending;
        lastPending = pending;
        if (finished && panelOpen && history.isEmpty()) loadHistory(0);
    }

    private void loadHistory(int target) {
        int request = ++historyRequest;
        loadingHistory = true;
        confirmDelete = false;
        overlay.render(null, "正在读取截图…", false, false, false, false);
        work.execute(() -> {
            try {
                List<ImageStore.Result> results = store.floatingResults(folders.choices());
                main.post(() -> {
                    if (!isCurrent(request)) return;
                    history = results;
                    loadingHistory = false;
                    if (results.isEmpty()) {
                        String message = queue.pendingCount() == 0
                                ? "暂无截图，双击小球即可截取" : "正在裁剪，请稍候…";
                        overlay.render(null, message, false, false, false, false);
                    } else showHistoryImage(Math.min(target, results.size() - 1));
                });
            } catch (Exception ex) {
                Log.w(TAG, "Could not list floating screenshots", ex);
                main.post(() -> {
                    if (!isCurrent(request)) return;
                    loadingHistory = false;
                    overlay.render(null, "无法读取截图记录", false, false, false, false);
                });
            }
        });
    }

    private boolean isCurrent(int request) {
        return !destroyed && panelOpen && request == historyRequest;
    }

    private void showHistoryImage(int target) {
        if (loadingHistory || target < 0 || target >= history.size()) return;
        index = target;
        confirmDelete = false;
        int request = ++historyRequest;
        ImageStore.Result result = history.get(target);
        renderHistory(null, "正在加载…", false);
        work.execute(() -> {
            Bitmap preview = null;
            try {
                preview = store.preview(result.uri());
            } catch (Exception | OutOfMemoryError ex) {
                Log.w(TAG, "Could not load screenshot preview", ex);
            }
            Bitmap bitmap = preview;
            main.post(() -> {
                if (isCurrent(request)) renderHistory(bitmap, bitmap == null ? "无法预览这张图片" : "", true);
                else if (bitmap != null) bitmap.recycle();
            });
        });
    }

    private void renderHistory(Bitmap bitmap, String message, boolean canDelete) {
        String count = (index + 1) + " / " + history.size();
        overlay.render(bitmap, message.isEmpty() ? count : count + " · " + message,
                index + 1 < history.size(), index > 0, canDelete, confirmDelete);
    }

    private void deleteHistoryImage() {
        if (loadingHistory || history.isEmpty()) return;
        if (!confirmDelete) {
            confirmDelete = true;
            renderHistory(overlay.preview(), "再次点击以删除此图", true);
            return;
        }
        loadingHistory = true;
        confirmDelete = false;
        int target = index;
        int request = ++historyRequest;
        ImageStore.Result result = history.get(target);
        Bitmap preview = overlay.preview();
        overlay.render(preview, "正在删除…", false, false, false, false);
        work.execute(() -> {
            try {
                boolean removed = store.deleteCapture(result);
                main.post(() -> {
                    if (removed) queue.forgetDeleted(result);
                    if (!isCurrent(request)) return;
                    if (!removed) toast("无法删除这张图片");
                    loadHistory(target);
                });
            } catch (Exception ex) {
                Log.w(TAG, "Could not delete screenshot", ex);
                main.post(() -> {
                    if (!isCurrent(request)) return;
                    loadingHistory = false;
                    renderHistory(preview, "无法删除这张图片", true);
                });
            }
        });
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        running = false;
        if (queue != null) queue.removeListener(queueListener);
        main.removeCallbacksAndMessages(null);
        if (overlay != null) overlay.hide();
        try {
            closeReader();
        } catch (RuntimeException ex) {
            Log.w(TAG, "Could not detach capture surface", ex);
        }
        if (display != null) display.release();
        if (projection != null) {
            projection.unregisterCallback(projectionCallback);
            projection.stop();
        }
        work.shutdown();
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }

    private void toast(String message) {
        if (feedback != null) feedback.cancel();
        feedback = Toast.makeText(this, message, Toast.LENGTH_SHORT);
        feedback.show();
    }
}
