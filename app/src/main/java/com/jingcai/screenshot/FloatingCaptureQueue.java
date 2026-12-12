package com.jingcai.screenshot;

import android.content.Context;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Owns the captured frames independently of the overlay and activity lifecycles. */
final class FloatingCaptureQueue {
    private static final String TAG = "FloatingCaptureQueue";
    private static final int RECENT_LIMIT = 20;
    private static final long FRAME_BUDGET = Math.min(64L * 1024 * 1024,
            Runtime.getRuntime().maxMemory() / 4);
    private static FloatingCaptureQueue instance;

    enum State { WAITING, CROPPING, SAVED, FAILED, REMOVING }

    static final class Task {
        final long number;
        final long time;
        final Bitmap thumbnail;
        final SaveFolders.Folder folder;
        State state = State.WAITING;
        ImageStore.Capture capture;
        boolean deleteFailed;
        private Bitmap frame;
        private volatile boolean cancelled;

        Task(long number, Bitmap frame, Bitmap thumbnail, SaveFolders.Folder folder) {
            this.number = number;
            this.time = System.currentTimeMillis();
            this.frame = frame;
            this.thumbnail = thumbnail;
            this.folder = folder;
        }
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final ImageStore store;
    private final List<Task> tasks = new ArrayList<>();
    private final List<Runnable> listeners = new ArrayList<>();
    private Task active;
    private long sequence;
    private long frameBytes;

    private FloatingCaptureQueue(Context context) {
        store = new ImageStore(context.getApplicationContext().getContentResolver());
    }

    // The service, activity and queue transitions share the application main thread.
    static FloatingCaptureQueue get(Context context) {
        if (instance == null) instance = new FloatingCaptureQueue(context);
        return instance;
    }

    void addListener(Runnable listener) {
        listeners.add(listener);
    }

    void removeListener(Runnable listener) {
        listeners.remove(listener);
    }

    List<Task> tasks() {
        return new ArrayList<>(tasks);
    }

    int pendingCount() {
        int count = 0;
        for (Task task : tasks) if (task.frame != null) count++;
        return count;
    }

    boolean canAccept(long bytes) {
        return frameBytes == 0 || frameBytes + bytes <= FRAME_BUDGET;
    }

    /** Takes bitmap ownership only when it successfully adds the task. */
    boolean enqueue(Bitmap frame, SaveFolders.Folder folder) {
        if (!canAccept(frame.getAllocationByteCount())) return false;
        int longest = Math.max(frame.getWidth(), frame.getHeight());
        // A separate thumbnail remains readable after the original frame is recycled.
        Bitmap thumbnail = longest <= 380 ? frame.copy(Bitmap.Config.ARGB_8888, false)
                : Bitmap.createScaledBitmap(frame, Math.max(1, frame.getWidth() * 380 / longest),
                        Math.max(1, frame.getHeight() * 380 / longest), true);
        Task task = new Task(++sequence, frame, thumbnail, folder);
        tasks.add(task);
        frameBytes += frame.getAllocationByteCount();
        startNext();
        changed();
        return true;
    }

    void remove(Task task) {
        if (!tasks.contains(task) || task.state == State.REMOVING) return;
        if (task.state == State.SAVED) {
            deleteOutput(task);
        } else if (task == active) {
            task.cancelled = true;
            task.state = State.REMOVING;
            changed();
        } else {
            releaseFrame(task);
            tasks.remove(task);
            changed();
        }
    }

    void forgetDeleted(ImageStore.Result image) {
        if (tasks.removeIf(task -> task.state == State.SAVED && task.capture.output().uri().equals(image.uri()))) {
            changed();
        }
    }

    private void startNext() {
        if (active != null) return;
        for (Task task : tasks) {
            if (task.state != State.WAITING) continue;
            active = task;
            task.state = State.CROPPING;
            String captureId = task.time + "_" + UUID.randomUUID();
            worker.execute(() -> process(task, captureId));
            return;
        }
    }

    private void process(Task task, String captureId) {
        ImageStore.Capture capture = null;
        try {
            capture = store.saveCapture(task.frame, captureId, task.folder, () -> task.cancelled);
        } catch (Exception | OutOfMemoryError ex) {
            Log.w(TAG, "Could not process a queued screenshot", ex);
        }
        ImageStore.Capture result = capture;
        main.post(() -> complete(task, result));
    }

    private void complete(Task task, ImageStore.Capture capture) {
        releaseFrame(task);
        active = null;
        task.capture = capture;
        if (task.cancelled) {
            // A cancellation can arrive while the destination is finishing the write.
            if (capture == null) tasks.remove(task);
            else deleteOutput(task);
        } else task.state = capture == null ? State.FAILED : State.SAVED;
        startNext();
        changed();
    }

    private void deleteOutput(Task task) {
        task.state = State.REMOVING;
        task.deleteFailed = false;
        worker.execute(() -> {
            try {
                if (!store.deleteCapture(task.capture.output())) throw new IOException("Output was not deleted");
                main.post(() -> {
                    tasks.remove(task);
                    changed();
                });
            } catch (Exception ex) {
                Log.w(TAG, "Could not delete the saved screenshot", ex);
                main.post(() -> {
                    task.deleteFailed = true;
                    task.state = State.SAVED;
                    changed();
                });
            }
        });
        changed();
    }

    private void releaseFrame(Task task) {
        if (task.frame == null) return;
        frameBytes -= task.frame.getAllocationByteCount();
        task.frame.recycle();
        task.frame = null;
    }

    private void changed() {
        int recent = 0;
        for (int i = tasks.size() - 1; i >= 0; i--) {
            State state = tasks.get(i).state;
            if ((state == State.SAVED || state == State.FAILED) && ++recent > RECENT_LIMIT) tasks.remove(i);
        }
        main.removeCallbacks(notifyListeners);
        main.post(notifyListeners);
    }

    private final Runnable notifyListeners = () -> {
        for (Runnable listener : new ArrayList<>(listeners)) listener.run();
    };
}
