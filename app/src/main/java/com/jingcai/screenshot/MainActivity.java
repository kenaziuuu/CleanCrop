package com.jingcai.screenshot;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.provider.Settings;
import android.util.Log;
import android.util.LruCache;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends Activity {
    private static final String TAG = "CleanCrop";
    private static final int PICK_IMAGES = 100;
    private static final int PICK_FOLDER = 101;
    private static final int ALLOW_FLOATING = 102;
    private static final int ALLOW_CAPTURE = 103;
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final int BACKGROUND = 0xFF111516;
    private static final int SURFACE = 0xFF1A2020;
    private static final int DEEP = 0xFF0E1213;
    private static final int BORDER = 0xFF343E3A;
    private static final int TEXT = 0xFFF2F5EF;
    private static final int MUTED = 0xFFAEBBB4;
    private static final int ACCENT = 0xFFB7F397;
    private static final int ACCENT_DARK = 0xFF182B1E;
    private static final int AMBER = 0xFFFFD491;

    private enum Screen { HOME, QUEUE, REVIEW, LOCAL, CONFIRMING, SUMMARY, EXPORT, COMPLETE, LIBRARY, RESULT }
    private enum Decision { REVIEW, KEEP, SKIP }

    private static final class Item {
        final Uri uri;
        int width;
        int height;
        Rect automatic;
        Rect crop;
        Rect zoomArea;
        boolean suggested;
        boolean unreadable;
        Decision decision = Decision.REVIEW;
        Uri saved;

        Item(Uri uri) {
            this.uri = uri;
        }

        Item(Bundle state) {
            this(Uri.parse(state.getString("uri")));
            width = state.getInt("width");
            height = state.getInt("height");
            automatic = state.getParcelable("automatic");
            crop = state.getParcelable("crop");
            zoomArea = state.getParcelable("zoomArea");
            suggested = state.getBoolean("suggested");
            unreadable = state.getBoolean("unreadable");
            decision = Decision.valueOf(state.getString("decision"));
            String output = state.getString("saved");
            saved = output == null ? null : Uri.parse(output);
        }

        Bundle state() {
            Bundle state = new Bundle();
            state.putString("uri", uri.toString());
            state.putInt("width", width);
            state.putInt("height", height);
            state.putParcelable("automatic", automatic);
            state.putParcelable("crop", crop);
            state.putParcelable("zoomArea", zoomArea);
            state.putBoolean("suggested", suggested);
            state.putBoolean("unreadable", unreadable);
            state.putString("decision", decision.name());
            state.putString("saved", saved == null ? null : saved.toString());
            return state;
        }

        Rect viewport() {
            return zoomArea == null ? new Rect(0, 0, width, height) : zoomArea;
        }
    }

    private record Export(Item item, Rect crop, String filename) {}

    private final ExecutorService work = Executors.newSingleThreadExecutor();
    private final ExecutorService thumbnails = Executors.newFixedThreadPool(2);
    private final LruCache<Uri, Bitmap> thumbnailCache = new LruCache<>(12 * 1024 * 1024) {
        @Override
        protected int sizeOf(Uri uri, Bitmap bitmap) {
            return bitmap.getAllocationByteCount();
        }
    };
    private final List<Item> items = new ArrayList<>();
    private ImageStore store;
    private SaveFolders folders;
    private FloatingCaptureQueue captureQueue;
    private final Runnable queueListener = this::refreshCaptureQueue;
    private Button queueButton;
    private LinearLayout queueRows;
    private TextView queueStatus;
    private SaveFolders.Folder batchFolder = SaveFolders.ALBUM;
    private boolean pickingDefaultFolder;
    private FrameLayout root;
    private LinearLayout page;
    private Screen screen = Screen.HOME;
    private boolean picking;
    private String batchName;
    private int current;
    private int viewVersion;
    private int exportIndex;
    private int exportSize;
    private ProgressBar exportProgress;
    private TextView exportStatus;
    private int progressMessage;
    private CropBoard board;
    private TextView dimensions;
    private TextView cropStatus;
    private TextView precisionValue;
    private int precisionEdge;
    private boolean showEffect;
    private boolean fromSummary;
    private Bitmap reviewBitmap;
    private Item loadedItem;
    private Rect loadedArea;
    private Rect draftArea;
    private int localRequest;
    private boolean recognizingArea;
    private boolean localPreviewFailed;
    private ImageStore.Result openedResult;

    @Override
    protected void onCreate(Bundle savedState) {
        super.onCreate(savedState);
        store = new ImageStore(getContentResolver());
        folders = new SaveFolders(this);
        captureQueue = FloatingCaptureQueue.get(this);
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
        } else {
            getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }
        getWindow().setStatusBarContrastEnforced(false);
        getWindow().setNavigationBarContrastEnforced(false);
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::handleBack);
        }
        if (savedState != null) {
            ArrayList<Bundle> states = savedState.getParcelableArrayList("items");
            if (states != null) {
                for (Bundle state : states) items.add(new Item(state));
            }
            batchName = savedState.getString("batch");
            current = savedState.getInt("current");
            showEffect = savedState.getBoolean("effect");
            fromSummary = savedState.getBoolean("fromSummary");
            picking = savedState.getBoolean("picking");
            batchFolder = folders.folder(savedState.getString("folder"));
            pickingDefaultFolder = savedState.getBoolean("pickingDefaultFolder");
            draftArea = savedState.getParcelable("draftArea");
            screen = Screen.valueOf(savedState.getString("screen", Screen.HOME.name()));
            if (screen == Screen.EXPORT) screen = Screen.SUMMARY;
            if (screen == Screen.CONFIRMING) screen = Screen.REVIEW;
            if (screen == Screen.RESULT) screen = Screen.LIBRARY;
        }
        show(screen);
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        ArrayList<Bundle> states = new ArrayList<>();
        for (Item item : items) states.add(item.state());
        out.putParcelableArrayList("items", states);
        out.putString("batch", batchName);
        out.putInt("current", current);
        out.putBoolean("effect", showEffect);
        out.putBoolean("fromSummary", fromSummary);
        out.putBoolean("picking", picking);
        out.putString("folder", SaveFolders.key(batchFolder));
        out.putBoolean("pickingDefaultFolder", pickingDefaultFolder);
        out.putParcelable("draftArea", draftArea);
        out.putString("screen", screen.name());
    }

    @Override
    protected void onStart() {
        super.onStart();
        captureQueue.addListener(queueListener);
        refreshCaptureQueue();
    }

    @Override
    protected void onStop() {
        captureQueue.removeListener(queueListener);
        super.onStop();
    }

    @Override
    public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        show(screen);
    }

    @Override
    protected void onDestroy() {
        work.shutdown();
        thumbnails.shutdownNow();
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        handleBack();
    }

    private void handleBack() {
        switch (screen) {
            case HOME -> finish();
            case REVIEW -> {
                if (precisionEdge != 0) {
                    precisionEdge = 0;
                    showReview();
                } else if (fromSummary) {
                    show(Screen.SUMMARY);
                } else {
                    confirmDiscard();
                }
            }
            case LOCAL -> closeLocal();
            case SUMMARY -> {
                int unresolved = firstUnreviewed();
                if (unresolved >= 0) openReview(unresolved, false);
                else confirmDiscard();
            }
            case CONFIRMING -> toast("正在确认裁剪范围，请稍等");
            case EXPORT -> toast("正在保存，请稍等");
            case COMPLETE -> {
                clearBatch();
                show(Screen.HOME);
            }
            case LIBRARY, QUEUE -> show(Screen.HOME);
            case RESULT -> show(Screen.LIBRARY);
        }
    }

    private void show(Screen target) {
        screen = target;
        switch (target) {
            case HOME -> showHome();
            case QUEUE -> showCaptureQueue();
            case REVIEW -> showReview();
            case LOCAL -> showLocal();
            case CONFIRMING -> showProgress("全部确认", "正在确认裁剪范围", R.string.confirm_progress);
            case SUMMARY -> showSummary();
            case EXPORT -> showExport();
            case COMPLETE -> showComplete();
            case LIBRARY -> showLibrary();
            case RESULT -> showResult();
        }
    }

    private void startPage() {
        viewVersion++;
        queueButton = null;
        queueRows = null;
        queueStatus = null;
        dimensions = null;
        cropStatus = null;
        precisionValue = null;
        board = null;
        root = new FrameLayout(this);
        root.setBackgroundColor(BACKGROUND);
        page = vertical();
        FrameLayout.LayoutParams layout = new FrameLayout.LayoutParams(MATCH, MATCH, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        root.addView(page, layout);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets safe = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout());
                view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
            } else {
                view.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                        insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            }
            return insets;
        });
        LinearLayout currentPage = page;
        root.addOnLayoutChangeListener((view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            int available = right - left - view.getPaddingLeft() - view.getPaddingRight();
            int target = Math.min(available, dp(560));
            FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) currentPage.getLayoutParams();
            if (target > 0 && params.width != target) {
                params.width = target;
                currentPage.setLayoutParams(params);
            }
        });
        setContentView(root);
        root.requestApplyInsets();
    }

    private void showHome() {
        startPage();
        LinearLayout top = row();
        top.setPadding(dp(22), dp(10), dp(22), dp(8));
        ImageView mark = new ImageView(this);
        mark.setImageResource(R.drawable.ic_launcher_foreground);
        mark.setScaleType(ImageView.ScaleType.CENTER_CROP);
        mark.setBackground(surface(ACCENT_DARK, BORDER, 12));
        add(top, mark, 44, 44);
        TextView name = label("净裁", 21, TEXT, true);
        name.setPadding(dp(12), 0, 0, 0);
        weight(top, name, WRAP);
        Button history = button("裁剪成果", false, () -> show(Screen.LIBRARY));
        add(top, history, WRAP, 44);
        add(page, top, MATCH, WRAP);

        LinearLayout content = scroller(page);
        content.setPadding(dp(22), dp(24), dp(22), dp(24));
        add(content, label("截图裁剪", 36, TEXT, true), MATCH, WRAP);
        space(content, 8);
        add(content, label("自动识别图片边缘，逐张确认后批量保存。", 15, MUTED, false), MATCH, WRAP);
        space(content, 26);
        CropArtwork artwork = new CropArtwork(this);
        artwork.setBackground(surface(SURFACE, BORDER, 22));
        add(content, artwork, MATCH, 224);
        space(content, 20);
        Button choose = button("＋  选择截图", true, this::pickImages);
        choose.setEnabled(!picking);
        add(content, choose, MATCH, 58);
        space(content, 10);
        LinearLayout floatingActions = row();
        weight(floatingActions, button("悬浮截图", false, this::showFloatingCaptureOptions), 50);
        gap(floatingActions, 8);
        queueButton = button("裁剪队列", false, () -> show(Screen.QUEUE));
        weight(floatingActions, queueButton, 50);
        add(content, floatingActions, MATCH, WRAP);
        refreshCaptureQueue();
        space(content, 22);
        LinearLayout folder = row();
        folder.setPadding(dp(14), dp(12), dp(14), dp(12));
        folder.setBackground(clickSurface(SURFACE, BORDER, 15));
        folder.setOnClickListener(v -> chooseSaveFolder(true));
        folder.setFocusable(true);
        TextView marker = label("↳", 22, ACCENT, true);
        marker.setGravity(Gravity.CENTER);
        marker.setBackground(surface(ACCENT_DARK, 0, 10));
        add(folder, marker, 38, 38);
        LinearLayout details = vertical();
        details.setPadding(dp(12), 0, 0, 0);
        add(details, label("默认保存位置", 13, MUTED, false), MATCH, WRAP);
        add(details, label(folders.defaultFolder().label(), 15, TEXT, true), MATCH, WRAP);
        weight(folder, details, WRAP);
        add(folder, label("›", 21, ACCENT, true), WRAP, WRAP);
        add(content, folder, MATCH, WRAP);
    }

    private void showFloatingCaptureOptions() {
        if (FloatingCaptureService.isRunning()) {
            new AlertDialog.Builder(this)
                    .setTitle("悬浮截图已开启")
                    .setMessage("双击小球自动裁剪，单击小球查看最近的悬浮截图。")
                    .setNegativeButton("关闭悬浮截图", (dialog, which) ->
                            stopService(new Intent(this, FloatingCaptureService.class)))
                    .setPositiveButton("继续使用", null)
                    .show();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("开启悬浮截图")
                .setMessage("请允许净裁显示在其他应用上层，并在系统提示中允许捕获屏幕。双击小球可把当前画面加入裁剪队列。")
                .setNegativeButton("取消", null)
                .setPositiveButton("开启", (dialog, which) -> {
                    if (Settings.canDrawOverlays(this)) {
                        requestScreenCapture();
                        return;
                    }
                    try {
                        startActivityForResult(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:" + getPackageName())), ALLOW_FLOATING);
                    } catch (ActivityNotFoundException ex) {
                        toast("请在系统设置中允许净裁显示在其他应用上层");
                    }
                })
                .show();
    }

    private void showCaptureQueue() {
        startPage();
        header("裁剪队列", "", this::handleBack);
        queueStatus = label("", 14, MUTED, false);
        queueStatus.setPadding(dp(18), dp(2), dp(18), dp(10));
        queueStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        add(page, queueStatus, MATCH, WRAP);
        queueRows = scroller(page);
        queueRows.setPadding(dp(18), dp(2), dp(18), dp(12));
        refreshCaptureQueue();
    }

    private void refreshCaptureQueue() {
        int pending = captureQueue.pendingCount();
        if (queueButton != null) queueButton.setText(pending == 0 ? "裁剪队列" : "裁剪队列 · " + pending);
        if (queueRows == null) return;
        List<FloatingCaptureQueue.Task> tasks = captureQueue.tasks();
        queueStatus.setText(pending == 0 ? "没有待裁剪的截图" : "还有 " + pending + " 张待处理");
        queueRows.removeAllViews();
        if (tasks.isEmpty()) {
            space(queueRows, 20);
            add(queueRows, label("双击悬浮球即可添加截图", 16, TEXT, true), MATCH, WRAP);
            return;
        }
        SimpleDateFormat time = new SimpleDateFormat("HH:mm:ss", Locale.getDefault());
        for (int i = tasks.size() - 1; i >= 0; i--) {
            FloatingCaptureQueue.Task task = tasks.get(i);
            LinearLayout card = row();
            card.setGravity(Gravity.CENTER_VERTICAL);
            card.setPadding(dp(8), dp(8), dp(8), dp(8));
            card.setBackground(surface(SURFACE, BORDER, 14));
            ImageView thumbnail = new ImageView(this);
            if (task.state == FloatingCaptureQueue.State.SAVED) {
                loadThumbnail(thumbnail, task.capture.output().uri());
            } else thumbnail.setImageBitmap(task.thumbnail);
            thumbnail.setScaleType(ImageView.ScaleType.FIT_CENTER);
            thumbnail.setBackground(surface(DEEP, 0, 6));
            thumbnail.setClipToOutline(true);
            thumbnail.setContentDescription("预览截图 " + task.number);
            thumbnail.setFocusable(true);
            thumbnail.setOnClickListener(view -> previewQueueTask(task));
            add(card, thumbnail, 55, 61);
            gap(card, 9);
            LinearLayout detail = vertical();
            add(detail, label("截图 " + task.number + " · " + time.format(new Date(task.time)),
                    14, TEXT, true), MATCH, WRAP);
            String state = switch (task.state) {
                case WAITING -> "等待裁剪";
                case CROPPING -> "正在裁剪和保存";
                case SAVED -> task.deleteFailed ? "删除失败，可重试"
                        : task.capture.suggested() ? "已保存裁剪图" : "已保存整张截图";
                case FAILED -> "处理失败";
                case REMOVING -> "正在移除";
            };
            add(detail, label(state, 13, task.state == FloatingCaptureQueue.State.FAILED
                    || task.deleteFailed ? AMBER : MUTED, false), MATCH, WRAP);
            weight(card, detail, WRAP);
            Button delete = button("删除", false, () -> removeQueueTask(task));
            delete.setContentDescription("删除截图 " + task.number);
            delete.setEnabled(task.state != FloatingCaptureQueue.State.REMOVING);
            add(card, delete, WRAP, 44);
            add(queueRows, card, MATCH, WRAP);
            space(queueRows, 7);
        }
    }

    private void previewQueueTask(FloatingCaptureQueue.Task task) {
        ImageView original = new ImageView(this);
        original.setImageBitmap(task.thumbnail);
        original.setScaleType(ImageView.ScaleType.FIT_CENTER);
        original.setContentDescription("原截图");
        FrameLayout display = new FrameLayout(this);
        display.setBackgroundColor(DEEP);
        display.addView(original, new FrameLayout.LayoutParams(MATCH, MATCH));
        int height = Math.max(120, Math.min(380, getResources().getConfiguration().screenHeightDp - 225));
        LinearLayout content = vertical();
        content.setPadding(dp(16), 0, dp(16), 0);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("截图 " + task.number)
                .setView(content).setPositiveButton("关闭", null).create();
        if (task.state != FloatingCaptureQueue.State.SAVED) {
            add(content, display, MATCH, height);
            dialog.show();
            return;
        }

        ImageStore.Capture capture = task.capture;
        String resultLabel = capture.suggested() ? "裁剪图" : "保存图";
        ImageView result = new ImageView(this);
        result.setScaleType(ImageView.ScaleType.FIT_CENTER);
        result.setContentDescription(capture.suggested() ? "裁剪后的图片" : "已保存的图片");
        TextView status = label("正在读取已保存的图片…", 14, MUTED, false);
        status.setGravity(Gravity.CENTER);
        FrameLayout resultPanel = new FrameLayout(this);
        resultPanel.addView(result, new FrameLayout.LayoutParams(MATCH, MATCH));
        resultPanel.addView(status, new FrameLayout.LayoutParams(MATCH, MATCH));
        display.addView(resultPanel, new FrameLayout.LayoutParams(MATCH, MATCH));

        RadioGroup choices = new RadioGroup(this);
        choices.setOrientation(LinearLayout.HORIZONTAL);
        RadioButton resultChoice = new RadioButton(this);
        resultChoice.setId(View.generateViewId());
        resultChoice.setText(resultLabel);
        RadioButton originalChoice = new RadioButton(this);
        originalChoice.setId(View.generateViewId());
        originalChoice.setText("原图");
        for (RadioButton choice : new RadioButton[]{resultChoice, originalChoice}) {
            choices.addView(choice, new RadioGroup.LayoutParams(0, dp(44), 1));
        }
        choices.setOnCheckedChangeListener((group, checked) -> {
            boolean showResult = checked == resultChoice.getId();
            original.setVisibility(showResult ? View.GONE : View.VISIBLE);
            resultPanel.setVisibility(showResult ? View.VISIBLE : View.GONE);
        });
        choices.check(resultChoice.getId());
        add(content, choices, MATCH, WRAP);
        add(content, display, MATCH, height);
        dialog.show();

        thumbnails.execute(() -> {
            try {
                Bitmap bitmap = store.preview(capture.output().uri());
                runOnUiThread(() -> {
                    if (!isDestroyed() && dialog.isShowing()) {
                        result.setImageBitmap(bitmap);
                        status.setVisibility(View.GONE);
                    }
                });
            } catch (Exception | OutOfMemoryError ex) {
                Log.w(TAG, "Could not preview queued result", ex);
                runOnUiThread(() -> {
                    if (!isDestroyed() && dialog.isShowing()) status.setText("无法读取已保存的图片");
                });
            }
        });
    }

    private void removeQueueTask(FloatingCaptureQueue.Task task) {
        if (task.state != FloatingCaptureQueue.State.SAVED) {
            captureQueue.remove(task);
            return;
        }
        new AlertDialog.Builder(this).setTitle("删除截图 " + task.number)
                .setMessage("这张图已经保存。删除后，保存位置中的图片也会移除。")
                .setNegativeButton("取消", null)
                .setPositiveButton("删除图片", (dialog, which) -> captureQueue.remove(task))
                .show();
    }

    private void requestScreenCapture() {
        MediaProjectionManager manager = getSystemService(MediaProjectionManager.class);
        if (manager == null) {
            toast("当前设备无法开启屏幕捕获");
            return;
        }
        try {
            Intent consent = Build.VERSION.SDK_INT >= 34
                    ? manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                    : manager.createScreenCaptureIntent();
            startActivityForResult(consent, ALLOW_CAPTURE);
        } catch (ActivityNotFoundException ex) {
            toast("当前设备无法开启屏幕捕获");
        }
    }

    private void pickImages() {
        if (picking) return;
        picking = true;
        showHome();
        startActivityForResult(new Intent(this, PickerActivity.class), PICK_IMAGES);
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == ALLOW_FLOATING) {
            if (Settings.canDrawOverlays(this)) requestScreenCapture();
            else toast("尚未允许净裁显示在其他应用上层");
            return;
        }
        if (request == ALLOW_CAPTURE) {
            if (result == RESULT_OK && data != null && Settings.canDrawOverlays(this)) {
                try {
                    startForegroundService(new Intent(this, FloatingCaptureService.class)
                            .putExtra(FloatingCaptureService.CONSENT, data));
                } catch (RuntimeException ex) {
                    Log.w(TAG, "Could not start floating capture", ex);
                    toast("无法开启悬浮截图，请重试");
                }
            }
            return;
        }
        if (request == PICK_FOLDER) {
            if (result == RESULT_OK && data != null && data.getData() != null) receiveFolder(data);
            return;
        }
        if (request != PICK_IMAGES) return;
        picking = false;
        LinkedHashSet<Uri> selected = new LinkedHashSet<>();
        if (result == RESULT_OK && data != null) {
            ClipData clip = data.getClipData();
            if (clip != null) {
                for (int i = 0; i < clip.getItemCount(); i++) {
                    Uri uri = clip.getItemAt(i).getUri();
                    if (uri != null) selected.add(uri);
                }
            }
            if (data.getData() != null) selected.add(data.getData());
        }
        if (selected.isEmpty()) {
            show(Screen.HOME);
            return;
        }
        clearBatch();
        for (Uri uri : selected) {
            if (items.size() >= PickerActivity.LIMIT) break;
            try {
                getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (SecurityException ignored) {
                // This provider only granted temporary access.
            }
            items.add(new Item(uri));
        }
        batchFolder = folders.defaultFolder();
        batchName = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(new Date())
                + "_" + UUID.randomUUID().toString().substring(0, 8);
        openReview(0, false);
    }

    private void chooseSaveFolder(boolean forDefault) {
        List<SaveFolders.Folder> choices = folders.choices();
        SaveFolders.Folder current = forDefault ? folders.defaultFolder() : batchFolder;
        String[] labels = new String[choices.size() + 1];
        int checked = 0;
        for (int i = 0; i < choices.size(); i++) {
            SaveFolders.Folder folder = choices.get(i);
            labels[i] = folder.label();
            if (folder.equals(current)) checked = i;
        }
        labels[choices.size()] = "选择新文件夹…";
        int[] selection = {checked};
        AlertDialog.Builder dialog = new AlertDialog.Builder(this)
                .setTitle(forDefault ? "默认保存位置" : "本次保存位置")
                .setSingleChoiceItems(labels, checked, (window, which) -> selection[0] = which)
                .setNegativeButton("取消", null)
                .setPositiveButton(forDefault ? "设为默认" : "本次使用",
                        (window, which) -> applyFolderChoice(choices, selection[0], forDefault));
        if (!forDefault) {
            dialog.setNeutralButton("同时设为默认", (window, which) -> applyFolderChoice(choices, selection[0], true));
        }
        dialog.show();
    }

    private void applyFolderChoice(List<SaveFolders.Folder> choices, int index, boolean setDefault) {
        if (index == choices.size()) {
            pickingDefaultFolder = setDefault;
            Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                            | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
            if (screen == Screen.SUMMARY && batchFolder.tree() != null) {
                pick.putExtra(DocumentsContract.EXTRA_INITIAL_URI, batchFolder.tree());
            }
            try {
                startActivityForResult(pick, PICK_FOLDER);
            } catch (ActivityNotFoundException ex) {
                toast("找不到系统文件夹选择器");
            }
            return;
        }
        applySaveFolder(choices.get(index), setDefault);
    }

    private void receiveFolder(Intent data) {
        Uri tree = data.getData();
        int required = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
        if (!DocumentsContract.isTreeUri(tree) || (data.getFlags() & required) != required) {
            toast("请选择可读写的文件夹");
            return;
        }
        try {
            getContentResolver().takePersistableUriPermission(tree, required);
            applySaveFolder(folders.remember(tree), pickingDefaultFolder);
        } catch (IllegalArgumentException | SecurityException ex) {
            toast("无法保留该文件夹的访问权限");
        }
    }

    private void applySaveFolder(SaveFolders.Folder folder, boolean setDefault) {
        if (setDefault) folders.setDefault(folder);
        if (screen == Screen.SUMMARY) batchFolder = folder;
        show(screen);
    }

    private void openReview(int index, boolean summary) {
        current = index;
        fromSummary = summary;
        precisionEdge = 0;
        showEffect = false;
        if (loadedItem != items.get(index)) {
            reviewBitmap = null;
            loadedItem = null;
        }
        show(Screen.REVIEW);
    }

    private void showReview() {
        if (items.isEmpty()) {
            show(Screen.HOME);
            return;
        }
        startPage();
        Item item = items.get(current);
        boolean ready = hasPreview(item, item.zoomArea);
        header("检查裁剪", (current + 1) + " / " + items.size(), this::handleBack, this::showPending,
                firstUnreviewed() < 0 ? null : this::confirmAll);
        LinearLayout content = scroller(page);
        content.setPadding(dp(18), dp(5), dp(18), dp(10));
        space(content, 5);

        LinearLayout modes = row();
        modes.setPadding(dp(3), dp(3), dp(3), dp(3));
        modes.setBackground(surface(SURFACE, BORDER, 13));
        Button frame = segment("裁剪框", !showEffect, () -> {
            if (showEffect) precisionEdge = 0;
            showEffect = false;
            showReview();
        });
        Button effect = segment("裁剪效果", showEffect, () -> {
            showEffect = true;
            precisionEdge = 0;
            showReview();
        });
        frame.setEnabled(ready);
        effect.setEnabled(ready);
        weight(modes, frame, 40);
        weight(modes, effect, 40);
        add(content, modes, MATCH, 46);
        space(content, 10);

        FrameLayout panel = cropPanel();
        int panelHeight = Math.max(168, Math.min(430,
                getResources().getConfiguration().screenHeightDp - (precisionEdge == 0 ? 321 : 406)));
        if (ready) {
            board = new CropBoard(this, reviewBitmap, item.viewport(), item.crop, false,
                    changed -> updateCrop(item, changed));
            board.setShowResult(showEffect);
            board.highlight(precisionEdge);
            panel.addView(board, new FrameLayout.LayoutParams(MATCH, MATCH));
        } else {
            panelMessage(panel, item.unreadable ? "无法读取这张截图" : "正在读取裁剪预览…");
            if (!item.unreadable) loadReview(item, item.zoomArea);
        }
        add(content, panel, MATCH, panelHeight);
        space(content, 9);

        LinearLayout info = row();
        info.setPadding(dp(2), 0, dp(2), 0);
        cropStatus = label("", 13, ACCENT, true);
        dimensions = label("", 13, MUTED, false);
        weight(info, cropStatus, WRAP);
        add(info, dimensions, WRAP, WRAP);
        add(content, info, MATCH, 30);
        refreshCropLabels(item);

        if (board != null) {
            LinearLayout tools = row();
            String adjustLabel = showEffect
                    ? (precisionEdge == 0 ? "修剪边缘" : "收起修剪")
                    : (precisionEdge == 0 ? "微调边缘" : "收起微调");
            Button adjust = button(adjustLabel, false, () -> {
                precisionEdge = precisionEdge == 0 ? CropBoard.TOP : 0;
                showReview();
            });
            add(tools, adjust, WRAP, 44);
            gap(tools, 8);
            add(tools, button("重置", false, () -> updateCrop(item, item.automatic)), WRAP, 44);
            weight(tools, new View(this), 1);
            gap(tools, 8);
            if (item.zoomArea == null) {
                add(tools, button("局部重识别", false, this::openLocal), WRAP, 44);
            } else {
                add(tools, button("查看全图", false, () -> {
                    item.zoomArea = null;
                    showReview();
                }), WRAP, 44);
            }
            add(content, tools, MATCH, 46);
            if (precisionEdge != 0) {
                addPrecision(content, item);
            } else if (!showEffect) {
                space(content, 6);
                add(content, label("拖动绿框可调整裁剪范围。", 13, MUTED, false), MATCH, WRAP);
            }
        } else if (item.unreadable) {
            add(content, button("重新读取", false, () -> {
                item.unreadable = false;
                showReview();
            }), WRAP, 44);
        }

        LinearLayout actions = footer();
        if (current > 0 && !fromSummary) {
            Button previous = button("上一张", false, () -> openReview(current - 1, false));
            add(actions, previous, WRAP, 50);
            gap(actions, 8);
        }
        Button skip = button("跳过", false, () -> decide(item, Decision.SKIP));
        skip.setEnabled(item.unreadable || board != null);
        add(actions, skip, WRAP, 50);
        gap(actions, 8);
        Button keep = button("确认这张", true, () -> decide(item, Decision.KEEP));
        keep.setEnabled(board != null);
        weight(actions, keep, 50);
    }

    private FrameLayout cropPanel() {
        FrameLayout panel = new FrameLayout(this);
        panel.setBackground(surface(DEEP, BORDER, 16));
        panel.setClipToOutline(true);
        return panel;
    }

    private void panelMessage(FrameLayout panel, String message) {
        TextView label = label(message, 15, MUTED, false);
        label.setGravity(Gravity.CENTER);
        panel.addView(label, new FrameLayout.LayoutParams(MATCH, MATCH));
    }

    private boolean hasPreview(Item item, Rect area) {
        return reviewBitmap != null && loadedItem == item && Objects.equals(loadedArea, area);
    }

    private void setPreview(Item item, Rect area, Bitmap bitmap) {
        loadedItem = item;
        loadedArea = area;
        reviewBitmap = bitmap;
    }

    private void openLocal() {
        draftArea = null;
        localPreviewFailed = false;
        precisionEdge = 0;
        showEffect = false;
        show(Screen.LOCAL);
    }

    private void closeLocal() {
        localRequest++;
        recognizingArea = false;
        draftArea = null;
        show(Screen.REVIEW);
    }

    private void showLocal() {
        startPage();
        Item item = items.get(current);
        header("框选局部", "", this::closeLocal);
        LinearLayout content = scroller(page);
        content.setPadding(dp(18), dp(8), dp(18), dp(10));
        add(content, label("从一个角拖到对角，框住目标和少量周围背景。", 14, MUTED, false), MATCH, WRAP);
        space(content, 10);

        boolean ready = hasPreview(item, null) && !recognizingArea;
        Button apply = button("放大并识别", true, () -> recognizeArea(item));
        apply.setEnabled(ready && draftArea != null);
        TextView areaSize = label(draftArea == null ? "" : sizeText(draftArea.width(), draftArea.height()),
                13, MUTED, false);
        areaSize.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        FrameLayout panel = cropPanel();
        if (ready) {
            board = new CropBoard(this, reviewBitmap, new Rect(0, 0, item.width, item.height), draftArea, true,
                    area -> {
                        draftArea = new Rect(area);
                        areaSize.setText(sizeText(area.width(), area.height()));
                        apply.setEnabled(true);
                    });
            panel.addView(board, new FrameLayout.LayoutParams(MATCH, MATCH));
        } else if (recognizingArea) {
            panelMessage(panel, "正在识别所选区域…");
        } else if (localPreviewFailed) {
            panelMessage(panel, "无法打开全图");
        } else {
            panelMessage(panel, "正在读取全图…");
            loadReview(item, null);
        }
        int panelHeight = Math.max(168, Math.min(550, getResources().getConfiguration().screenHeightDp - 228));
        add(content, panel, MATCH, panelHeight);
        if (localPreviewFailed) {
            add(content, button("重新读取", false, () -> {
                localPreviewFailed = false;
                showLocal();
            }), WRAP, 44);
        } else {
            add(content, areaSize, MATCH, 31);
        }
        LinearLayout actions = footer();
        add(actions, button("取消", false, this::closeLocal), WRAP, 50);
        gap(actions, 8);
        weight(actions, apply, 50);
    }

    private void recognizeArea(Item item) {
        if (draftArea == null || recognizingArea) return;
        Rect area = new Rect(draftArea);
        int request = ++localRequest;
        recognizingArea = true;
        showLocal();
        work.execute(() -> {
            try {
                ImageStore.Review review = store.review(item.uri, true, area);
                runOnUiThread(() -> {
                    if (isDestroyed() || localRequest != request) {
                        review.bitmap().recycle();
                        return;
                    }
                    setAutomatic(item, review);
                    item.zoomArea = area;
                    item.decision = Decision.REVIEW;
                    setPreview(item, area, review.bitmap());
                    closeLocal();
                });
            } catch (Exception | OutOfMemoryError ex) {
                Log.w(TAG, "Could not analyze the selected region", ex);
                runOnUiThread(() -> {
                    if (!isDestroyed() && localRequest == request) {
                        recognizingArea = false;
                        toast("无法识别所选区域");
                        showLocal();
                    }
                });
            }
        });
    }

    private void loadReview(Item item, Rect area) {
        int version = viewVersion;
        boolean wholeImageForSelection = screen == Screen.LOCAL;
        boolean detect = !wholeImageForSelection && item.automatic == null;
        work.execute(() -> {
            try {
                ImageStore.Review review = store.review(item.uri, detect, area);
                runOnUiThread(() -> {
                    if (!isCurrent(version)) {
                        review.bitmap().recycle();
                        return;
                    }
                    if (detect) setAutomatic(item, review);
                    setPreview(item, area, review.bitmap());
                    show(screen);
                });
            } catch (Exception | OutOfMemoryError ex) {
                Log.w(TAG, "Could not read source image", ex);
                runOnUiThread(() -> {
                    if (isCurrent(version)) {
                        if (wholeImageForSelection) localPreviewFailed = true;
                        else item.unreadable = true;
                        show(screen);
                    }
                });
            }
        });
    }

    private static void setAutomatic(Item item, ImageStore.Review review) {
        item.width = review.size().getWidth();
        item.height = review.size().getHeight();
        item.automatic = review.crop();
        item.crop = new Rect(item.automatic);
        item.suggested = review.suggested();
    }

    private void showPending() {
        List<Integer> pending = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            if (items.get(i).decision == Decision.REVIEW) pending.add(i);
        }
        if (pending.isEmpty()) {
            toast("没有待确认的截图");
            return;
        }
        GridView grid = new GridView(this);
        grid.setNumColumns(3);
        grid.setPadding(dp(16), dp(4), dp(16), dp(8));
        grid.setHorizontalSpacing(dp(6));
        grid.setVerticalSpacing(dp(6));
        grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        grid.setAdapter(new BaseAdapter() {
            @Override public int getCount() { return pending.size(); }
            @Override public Integer getItem(int position) { return pending.get(position); }
            @Override public long getItemId(int position) { return getItem(position); }

            @Override
            public View getView(int position, View old, ViewGroup parent) {
                FrameLayout tile;
                if (old == null) {
                    tile = new FrameLayout(MainActivity.this);
                    tile.setLayoutParams(new android.widget.AbsListView.LayoutParams(MATCH, dp(102)));
                    tile.setBackground(surface(SURFACE, BORDER, 9));
                    tile.setClipToOutline(true);
                    ImageView image = new ImageView(MainActivity.this);
                    image.setScaleType(ImageView.ScaleType.CENTER_CROP);
                    tile.addView(image, new FrameLayout.LayoutParams(MATCH, MATCH));
                    TextView number = label("", 13, ACCENT, true);
                    number.setGravity(Gravity.CENTER);
                    number.setPadding(dp(7), 0, dp(7), 0);
                    number.setBackground(surface(0xDB182B1E, 0, 7));
                    FrameLayout.LayoutParams corner = new FrameLayout.LayoutParams(WRAP, dp(27),
                            Gravity.BOTTOM | Gravity.START);
                    corner.setMargins(dp(5), 0, 0, dp(5));
                    tile.addView(number, corner);
                } else tile = (FrameLayout) old;
                int index = getItem(position);
                ((TextView) tile.getChildAt(1)).setText(String.format(Locale.ROOT, "%02d", index + 1));
                tile.setContentDescription("待确认第 " + (index + 1) + " 张");
                loadThumbnail((ImageView) tile.getChildAt(0), items.get(index).uri);
                return tile;
            }
        });
        FrameLayout frame = new FrameLayout(this);
        int height = Math.min(((pending.size() + 2) / 3) * 109 + 12,
                Math.min(430, getResources().getConfiguration().screenHeightDp * 2 / 3));
        frame.addView(grid, new FrameLayout.LayoutParams(MATCH, dp(height)));
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("待确认 · " + pending.size() + " 张")
                .setView(frame)
                .setNegativeButton("关闭", null).create();
        grid.setOnItemClickListener((parent, tile, position, id) -> {
            dialog.dismiss();
            openReview(pending.get(position), fromSummary);
        });
        dialog.show();
    }

    private void confirmAll() {
        List<Item> pending = new ArrayList<>();
        for (Item item : items) {
            if (item.decision == Decision.REVIEW) pending.add(item);
        }
        if (pending.isEmpty()) return;
        reviewBitmap = null;
        loadedItem = null;
        exportIndex = 0;
        exportSize = pending.size();
        show(Screen.CONFIRMING);
        work.execute(() -> {
            for (Item item : pending) {
                ImageStore.Review match = null;
                if (item.crop == null && !item.unreadable) {
                    try {
                        match = store.review(item.uri, true);
                        match.bitmap().recycle();
                    } catch (Exception | OutOfMemoryError ex) {
                        Log.w(TAG, "Could not detect a crop in this screenshot", ex);
                    }
                }
                ImageStore.Review detected = match;
                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    if (detected != null) setAutomatic(item, detected);
                    item.unreadable = item.crop == null || item.unreadable;
                    item.decision = item.unreadable ? Decision.SKIP : Decision.KEEP;
                    exportIndex++;
                    updateExportStatus();
                });
            }
            runOnUiThread(() -> {
                if (!isDestroyed()) show(Screen.SUMMARY);
            });
        });
    }

    private void addPrecision(LinearLayout content, Item item) {
        space(content, 7);
        LinearLayout panel = vertical();
        panel.setPadding(dp(8), dp(6), dp(8), dp(6));
        panel.setBackground(surface(SURFACE, BORDER, 13));
        LinearLayout edges = row();
        int[] keys = {CropBoard.LEFT, CropBoard.TOP, CropBoard.RIGHT, CropBoard.BOTTOM};
        String[] names = {"左边", "上边", "右边", "下边"};
        for (int i = 0; i < keys.length; i++) {
            int edge = keys[i];
            weight(edges, segment(names[i], precisionEdge == edge, () -> {
                precisionEdge = edge;
                showReview();
            }), 43);
        }
        add(panel, edges, MATCH, 43);
        LinearLayout steps = row();
        if (showEffect) {
            int inward = (precisionEdge == CropBoard.RIGHT || precisionEdge == CropBoard.BOTTOM) ? -1 : 1;
            weight(steps, segment("外扩 1 px", false, () -> nudge(item, -inward)), 44);
            weight(steps, segment("内收 1 px", false, () -> nudge(item, inward)), 44);
            weight(steps, segment("内收 3 px", false, () -> nudge(item, inward * 3)), 44);
        } else {
            for (int step : new int[]{-5, -1, 0, 1, 5}) {
                if (step == 0) {
                    precisionValue = label("", 13, TEXT, true);
                    precisionValue.setGravity(Gravity.CENTER);
                    weight(steps, precisionValue, 44);
                } else {
                    Button adjust = segment(step > 0 ? "+" + step : "−" + (-step), false,
                            () -> nudge(item, step));
                    adjust.setContentDescription((step > 0 ? "增加 " : "减少 ") + Math.abs(step) + " 像素");
                    weight(steps, adjust, 44);
                }
            }
        }
        add(panel, steps, MATCH, 44);
        add(content, panel, MATCH, WRAP);
        refreshCropLabels(item);
    }

    private void nudge(Item item, int step) {
        Rect crop = new Rect(item.crop);
        Rect viewport = item.viewport();
        switch (precisionEdge) {
            case CropBoard.LEFT -> crop.left = clamp(crop.left + step, viewport.left, crop.right - 1);
            case CropBoard.TOP -> crop.top = clamp(crop.top + step, viewport.top, crop.bottom - 1);
            case CropBoard.RIGHT -> crop.right = clamp(crop.right + step, crop.left + 1, viewport.right);
            case CropBoard.BOTTOM -> crop.bottom = clamp(crop.bottom + step, crop.top + 1, viewport.bottom);
        }
        updateCrop(item, crop);
    }

    private void updateCrop(Item item, Rect crop) {
        if (item.crop.equals(crop)) return;
        item.crop.set(crop);
        item.decision = Decision.REVIEW;
        if (board != null) board.setCrop(crop);
        refreshCropLabels(item);
    }

    private void refreshCropLabels(Item item) {
        if (item.crop == null || item.unreadable) {
            cropStatus.setText(item.unreadable ? "读取失败" : "");
            cropStatus.setTextColor(AMBER);
            return;
        }
        boolean adjusted = !item.crop.equals(item.automatic);
        String detected = item.zoomArea == null ? "已识别裁剪框" : "已识别局部边界";
        cropStatus.setText(adjusted ? "已微调" : item.suggested ? detected : "未识别到明显边界");
        cropStatus.setTextColor(adjusted || item.suggested ? ACCENT : AMBER);
        dimensions.setText(sizeText(item.crop.width(), item.crop.height()));
        if (precisionValue != null) {
            int coordinate = switch (precisionEdge) {
                case CropBoard.LEFT -> item.crop.left;
                case CropBoard.TOP -> item.crop.top;
                case CropBoard.RIGHT -> item.crop.right;
                default -> item.crop.bottom;
            };
            precisionValue.setText(getString(R.string.pixel_position, coordinate));
        }
    }

    private void decide(Item item, Decision decision) {
        item.decision = decision;
        if (fromSummary) {
            show(Screen.SUMMARY);
            return;
        }
        int index = current + 1;
        while (index < items.size() && items.get(index).decision != Decision.REVIEW) index++;
        if (index >= items.size()) index = firstUnreviewed();
        if (index < 0) show(Screen.SUMMARY);
        else openReview(index, false);
    }

    private int firstUnreviewed() {
        for (int i = 0; i < items.size(); i++) {
            if (items.get(i).decision == Decision.REVIEW) return i;
        }
        return -1;
    }

    private int count(Decision decision) {
        int total = 0;
        for (Item item : items) {
            if (item.decision == decision) total++;
        }
        return total;
    }

    private int savedCount() {
        int total = 0;
        for (Item item : items) {
            if (item.saved != null) total++;
        }
        return total;
    }

    private void showSummary() {
        startPage();
        header("确认保存", "", this::confirmDiscard);
        int selected = count(Decision.KEEP);
        int saved = savedCount();
        int unreviewed = count(Decision.REVIEW);
        LinearLayout content = scroller(page);
        content.setPadding(dp(20), dp(16), dp(20), dp(12));
        add(content, label("已确认 " + selected + " 张", 29, TEXT, true), MATCH, WRAP);
        space(content, 7);
        String description = unreviewed > 0 ? "还有 " + unreviewed + " 张待检查"
                : "跳过 " + count(Decision.SKIP) + " 张";
        add(content, label(description, 14, MUTED, false), MATCH, WRAP);
        space(content, 14);
        LinearLayout location = row();
        location.setPadding(dp(14), dp(9), dp(13), dp(9));
        location.setBackground(clickSurface(SURFACE, BORDER, 13));
        location.setOnClickListener(v -> chooseSaveFolder(false));
        location.setFocusable(true);
        LinearLayout path = vertical();
        add(path, label("保存位置", 13, MUTED, false), MATCH, WRAP);
        add(path, label(batchFolder.label(), 15, TEXT, true), MATCH, WRAP);
        weight(location, path, WRAP);
        add(location, label("更改  ›", 13, ACCENT, true), WRAP, WRAP);
        add(content, location, MATCH, WRAP);
        space(content, 14);
        for (int i = 0; i < items.size(); i++) {
            Item item = items.get(i);
            final int index = i;
            LinearLayout line = row();
            line.setPadding(dp(14), dp(6), dp(14), dp(6));
            line.setBackground(clickSurface(SURFACE, BORDER, 13));
            line.setEnabled(item.saved == null);
            if (item.saved == null) {
                line.setOnClickListener(v -> openReview(index, true));
                line.setFocusable(true);
            }
            LinearLayout title = vertical();
            add(title, label(String.format(Locale.ROOT, "截图 %02d", i + 1), 15, TEXT, true), MATCH, WRAP);
            if (item.crop != null) {
                add(title, label(sizeText(item.crop.width(), item.crop.height()), 12, MUTED, false), MATCH, WRAP);
            }
            weight(line, title, WRAP);
            String status = item.saved != null ? "已保存" : switch (item.decision) {
                case REVIEW -> "待检查";
                case KEEP -> "已确认";
                case SKIP -> item.unreadable ? "读取失败，已跳过" : "已跳过";
            };
            add(line, label(status + (item.saved == null ? "  ›" : ""), 13,
                    item.decision == Decision.KEEP ? ACCENT : MUTED, false), WRAP, WRAP);
            add(content, line, MATCH, 58);
            space(content, 7);
        }
        LinearLayout actions = footer();
        String action = selected == 0 ? "返回首页"
                : saved == selected ? "查看成果" : "开始保存 · " + (selected - saved) + " 张";
        if (unreviewed > 0) action = "继续检查";
        weight(actions, button(action, true, () -> {
            if (unreviewed > 0) openReview(firstUnreviewed(), false);
            else if (selected == 0) {
                clearBatch();
                show(Screen.HOME);
            } else if (saved == selected) {
                clearBatch();
                show(Screen.LIBRARY);
            } else {
                startExport();
            }
        }), 52);
    }

    private void startExport() {
        List<Export> exports = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            Item item = items.get(i);
            if (item.decision == Decision.KEEP && item.crop != null && item.saved == null) {
                String filename = String.format(Locale.ROOT, "净裁_%s_%03d.png", batchName, i + 1);
                exports.add(new Export(item, new Rect(item.crop), filename));
            }
        }
        if (exports.isEmpty()) return;
        reviewBitmap = null;
        loadedItem = null;
        exportIndex = 0;
        exportSize = exports.size();
        SaveFolders.Folder destination = batchFolder;
        show(Screen.EXPORT);
        work.execute(() -> {
            for (Export export : exports) {
                Uri saved = null;
                try {
                    saved = store.save(export.item.uri, export.crop, export.filename, destination);
                } catch (Exception | OutOfMemoryError ex) {
                    Log.w(TAG, "Could not save cropped image", ex);
                }
                Uri result = saved;
                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    export.item.saved = result;
                    exportIndex++;
                    updateExportStatus();
                });
            }
            runOnUiThread(() -> {
                if (!isDestroyed()) show(Screen.COMPLETE);
            });
        });
    }

    private void showExport() {
        showProgress("批量保存", "正在保存图片", R.string.export_progress);
    }

    private void showProgress(String title, String message, int progressText) {
        startPage();
        header(title, "", null);
        LinearLayout center = centeredContent();
        add(center, label(message, 25, TEXT, true), MATCH, WRAP);
        space(center, 12);
        progressMessage = progressText;
        exportStatus = label("", 14, MUTED, false);
        add(center, exportStatus, MATCH, WRAP);
        space(center, 18);
        exportProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        exportProgress.setMax(exportSize);
        exportProgress.setProgressTintList(ColorStateList.valueOf(ACCENT));
        exportProgress.setProgressBackgroundTintList(ColorStateList.valueOf(BORDER));
        add(center, exportProgress, MATCH, 12);
        updateExportStatus();
    }

    private void updateExportStatus() {
        exportStatus.setText(getString(progressMessage, exportIndex, exportSize));
        exportProgress.setProgress(exportIndex);
    }

    private void showComplete() {
        startPage();
        header("保存结果", "", this::handleBack);
        LinearLayout content = centeredContent();
        int saved = savedCount();
        int failed = count(Decision.KEEP) - saved;
        add(content, label(saved == 0 ? "保存失败" : "已保存 " + saved + " 张", 29, TEXT, true), MATCH, WRAP);
        space(content, 9);
        if (failed > 0) {
            add(content, label(failed + " 张保存失败，可重试。", 15, AMBER, false), MATCH, WRAP);
        } else {
            add(content, label("已保存到 " + batchFolder.label(), 14, MUTED, false), MATCH, WRAP);
        }
        LinearLayout actions = footer();
        if (failed > 0) {
            Button retry = button("重试失败项", saved == 0, this::startExport);
            if (saved == 0) {
                weight(actions, retry, 52);
            } else {
                add(actions, retry, WRAP, 52);
                gap(actions, 8);
            }
        }
        if (saved > 0) {
            weight(actions, button("查看成果", true, () -> {
                clearBatch();
                show(Screen.LIBRARY);
            }), 52);
        }
    }

    private void showLibrary() {
        startPage();
        header("裁剪成果", "", this::handleBack);
        TextView loading = label("正在读取成果…", 15, MUTED, false);
        loading.setGravity(Gravity.CENTER);
        page.addView(loading, new LinearLayout.LayoutParams(MATCH, 0, 1));
        int version = viewVersion;
        work.execute(() -> {
            try {
                List<ImageStore.Result> results = store.results(folders.choices());
                runOnUiThread(() -> {
                    if (!isCurrent(version)) return;
                    page.removeView(loading);
                    if (results.isEmpty()) {
                        LinearLayout empty = centeredContent();
                        add(empty, label("还没有裁剪成果", 23, TEXT, true), MATCH, WRAP);
                        space(empty, 8);
                        add(empty, label("保存的图片会显示在这里。", 14, MUTED, false), MATCH, WRAP);
                        weight(footer(), button("选择截图", true, () -> {
                            show(Screen.HOME);
                            pickImages();
                        }), 52);
                        return;
                    }
                    GridView grid = new GridView(this);
                    grid.setNumColumns(2);
                    grid.setPadding(dp(18), dp(2), dp(18), dp(14));
                    grid.setHorizontalSpacing(dp(10));
                    grid.setVerticalSpacing(dp(10));
                    grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
                    grid.setAdapter(new ResultsAdapter(results));
                    grid.setOnItemClickListener((parent, view, position, id) -> {
                        openedResult = results.get(position);
                        show(Screen.RESULT);
                    });
                    page.addView(grid, new LinearLayout.LayoutParams(MATCH, 0, 1));
                });
            } catch (RuntimeException ex) {
                Log.w(TAG, "Could not list saved images", ex);
                runOnUiThread(() -> {
                    if (isCurrent(version)) loading.setText("暂时无法读取成果");
                });
            }
        });
    }

    private final class ResultsAdapter extends BaseAdapter {
        private final List<ImageStore.Result> results;

        ResultsAdapter(List<ImageStore.Result> results) {
            this.results = results;
        }

        @Override public int getCount() { return results.size(); }
        @Override public ImageStore.Result getItem(int index) { return results.get(index); }
        @Override public long getItemId(int index) { return index; }

        @Override
        public View getView(int position, View previous, ViewGroup parent) {
            ImageView tile = previous == null ? new ImageView(MainActivity.this) : (ImageView) previous;
            if (previous == null) {
                tile.setLayoutParams(new android.widget.AbsListView.LayoutParams(MATCH, dp(146)));
                tile.setScaleType(ImageView.ScaleType.CENTER_CROP);
                tile.setBackground(surface(SURFACE, BORDER, 13));
                tile.setClipToOutline(true);
            }
            ImageStore.Result result = getItem(position);
            tile.setContentDescription("成果 " + (position + 1) + (result.width() > 0
                    ? "，" + sizeText(result.width(), result.height()) : ""));
            loadThumbnail(tile, result.uri());
            return tile;
        }
    }

    private void loadThumbnail(ImageView tile, Uri uri) {
        tile.setTag(uri);
        Bitmap cached = thumbnailCache.get(uri);
        tile.setImageBitmap(cached);
        if (cached != null) return;
        thumbnails.execute(() -> {
            try {
                Bitmap bitmap = store.thumbnail(uri, dp(165));
                thumbnailCache.put(uri, bitmap);
                runOnUiThread(() -> {
                    if (!isDestroyed() && uri.equals(tile.getTag())) tile.setImageBitmap(bitmap);
                });
            } catch (Exception ex) {
                Log.w(TAG, "Could not load thumbnail", ex);
            }
        });
    }

    private void showResult() {
        ImageStore.Result result = openedResult;
        if (result == null) {
            show(Screen.LIBRARY);
            return;
        }
        startPage();
        header("裁剪成果", result.width() > 0 ? sizeText(result.width(), result.height()) : "", this::handleBack);
        FrameLayout panel = new FrameLayout(this);
        panel.setBackgroundColor(DEEP);
        ImageView image = new ImageView(this);
        image.setContentDescription("已保存的图片");
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        TextView loading = label("正在读取图片…", 14, MUTED, false);
        loading.setGravity(Gravity.CENTER);
        panel.addView(image, new FrameLayout.LayoutParams(MATCH, MATCH));
        panel.addView(loading, new FrameLayout.LayoutParams(MATCH, MATCH));
        page.addView(panel, new LinearLayout.LayoutParams(MATCH, 0, 1));
        weight(footer(), button("分享图片", true, () -> share(result.uri())), 52);
        int version = viewVersion;
        work.execute(() -> {
            try {
                Bitmap bitmap = store.preview(result.uri());
                runOnUiThread(() -> {
                    if (isCurrent(version)) {
                        image.setImageBitmap(bitmap);
                        loading.setVisibility(View.GONE);
                    }
                });
            } catch (Exception | OutOfMemoryError ex) {
                Log.w(TAG, "Could not open saved image", ex);
                runOnUiThread(() -> {
                    if (isCurrent(version)) loading.setText("无法读取这张成果");
                });
            }
        });
    }

    private void share(Uri uri) {
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("image/png");
        send.putExtra(Intent.EXTRA_STREAM, uri);
        send.setClipData(ClipData.newRawUri("净裁", uri));
        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(Intent.createChooser(send, "分享图片"));
        } catch (ActivityNotFoundException ex) {
            toast("找不到可以分享图片的应用");
        }
    }

    private void confirmDiscard() {
        new AlertDialog.Builder(this)
                .setTitle("结束本次裁剪？")
                .setMessage("尚未保存的裁剪范围会丢失。")
                .setNegativeButton("继续检查", null)
                .setPositiveButton("结束", (dialog, which) -> {
                    clearBatch();
                    show(Screen.HOME);
                })
                .show();
    }

    private void clearBatch() {
        for (Item item : items) {
            try {
                getContentResolver().releasePersistableUriPermission(item.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (SecurityException ignored) {
                // No persistent grant from this provider.
            }
        }
        items.clear();
        reviewBitmap = null;
        loadedItem = null;
        loadedArea = null;
        draftArea = null;
        precisionEdge = 0;
        current = 0;
        fromSummary = false;
        batchName = null;
        batchFolder = SaveFolders.ALBUM;
    }

    private boolean isCurrent(int version) {
        return !isDestroyed() && viewVersion == version;
    }

    private void header(String title, String suffix, Runnable back) {
        header(title, suffix, back, null, null);
    }

    private void header(String title, String suffix, Runnable back, Runnable suffixAction, Runnable confirm) {
        LinearLayout bar = row();
        bar.setPadding(dp(18), dp(7), dp(18), dp(7));
        if (back != null) {
            Button arrow = button("‹", false, back);
            arrow.setTextSize(28);
            arrow.setContentDescription("返回");
            add(bar, arrow, 46, 46);
            gap(bar, 11);
        }
        weight(bar, label(title, 21, TEXT, true), WRAP);
        if (confirm != null) {
            add(bar, button("全部确认", false, confirm), WRAP, 44);
            gap(bar, 6);
        }
        if (suffixAction != null) {
            Button count = button(suffix, false, suffixAction);
            count.setContentDescription(suffix + "，查看待确认截图");
            add(bar, count, WRAP, 44);
        } else if (!suffix.isEmpty()) {
            add(bar, label(suffix, 14, ACCENT, true), WRAP, WRAP);
        }
        add(page, bar, MATCH, WRAP);
    }

    private LinearLayout footer() {
        LinearLayout actions = row();
        actions.setPadding(dp(18), dp(8), dp(18), dp(10));
        add(page, actions, MATCH, WRAP);
        return actions;
    }

    private LinearLayout centeredContent() {
        LinearLayout content = scroller(page);
        content.setGravity(Gravity.CENTER_VERTICAL);
        content.setPadding(dp(25), dp(24), dp(25), dp(24));
        return content;
    }

    private LinearLayout scroller(LinearLayout parent) {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout content = vertical();
        scroll.addView(content, new ScrollView.LayoutParams(MATCH, WRAP));
        parent.addView(scroll, new LinearLayout.LayoutParams(MATCH, 0, 1));
        return content;
    }

    private Button segment(String name, boolean selected, Runnable action) {
        Button segment = makeButton(name, action);
        segment.setTextSize(13);
        segment.setTextColor(selected ? ACCENT : MUTED);
        segment.setPadding(dp(3), 0, dp(3), 0);
        segment.setBackground(clickSurface(selected ? ACCENT_DARK : Color.TRANSPARENT, 0, 10));
        segment.setSelected(selected);
        return segment;
    }

    private Button button(String name, boolean primary, Runnable action) {
        Button button = makeButton(name, action);
        button.setTextSize(primary ? 16 : 14);
        button.setPadding(dp(primary ? 14 : 12), 0, dp(primary ? 14 : 12), 0);
        button.setTextColor(new ColorStateList(new int[][]{new int[]{-android.R.attr.state_enabled}, new int[0]},
                new int[]{0xFF8B978F, primary ? 0xFF13271A : TEXT}));
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{-android.R.attr.state_enabled}, surface(SURFACE, BORDER, 13));
        states.addState(new int[0], surface(primary ? ACCENT : SURFACE, primary ? 0 : BORDER, 13));
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(primary ? 0x22000000 : 0x1EFFFFFF),
                states, surface(Color.WHITE, 0, 13)));
        return button;
    }

    private Button makeButton(String name, Runnable action) {
        Button button = new Button(this);
        button.setText(name);
        button.setAllCaps(false);
        button.setMinHeight(0);
        button.setMinimumHeight(0);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setIncludeFontPadding(false);
        button.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        button.setStateListAnimator(null);
        button.setOnClickListener(view -> action.run());
        return button;
    }

    private TextView label(String text, float size, int color, boolean medium) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setTypeface(Typeface.create(medium ? "sans-serif-medium" : "sans-serif", Typeface.NORMAL));
        view.setLineSpacing(dp(2), 1);
        return view;
    }

    private RippleDrawable clickSurface(int fill, int stroke, int radius) {
        return new RippleDrawable(ColorStateList.valueOf(0x1EFFFFFF), surface(fill, stroke, radius),
                surface(Color.WHITE, 0, radius));
    }

    private GradientDrawable surface(int fill, int stroke, int radius) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(fill);
        drawable.setCornerRadius(dp(radius));
        if (stroke != 0) drawable.setStroke(dp(1), stroke);
        return drawable;
    }

    private LinearLayout row() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.HORIZONTAL);
        layout.setGravity(Gravity.CENTER_VERTICAL);
        return layout;
    }

    private LinearLayout vertical() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private void add(LinearLayout parent, View child, int width, int height) {
        parent.addView(child, new LinearLayout.LayoutParams(dp(width), dp(height)));
    }

    private void weight(LinearLayout parent, View child, int height) {
        parent.addView(child, new LinearLayout.LayoutParams(0, dp(height), 1));
    }

    private void space(LinearLayout parent, int height) {
        add(parent, new View(this), 1, height);
    }

    private void gap(LinearLayout parent, int width) {
        add(parent, new View(this), width, 1);
    }

    private int dp(int size) {
        return size < 0 ? size : Math.round(size * getResources().getDisplayMetrics().density);
    }

    private static int clamp(int value, int minimum, int maximum) {
        return Math.max(minimum, Math.min(maximum, value));
    }

    private static String sizeText(int width, int height) {
        return width + " × " + height + " px";
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }
}
