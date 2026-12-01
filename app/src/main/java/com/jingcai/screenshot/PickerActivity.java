package com.jingcai.screenshot;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.util.LruCache;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class PickerActivity extends Activity {
    static final int LIMIT = 99;
    private static final int ACCESS_REQUEST = 41;
    private static final int IMPORT_REQUEST = 42;
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final int BG = 0xFF111516;
    private static final int SURFACE = 0xFF1A2020;
    private static final int BORDER = 0xFF343E3A;
    private static final int TEXT = 0xFFF2F5EF;
    private static final int MUTED = 0xFFAEBBB4;
    private static final int MINT = 0xFFB7F397;
    private static final int INK = 0xFF182B1E;

    private final ExecutorService library = Executors.newSingleThreadExecutor();
    private final ExecutorService thumbnails = Executors.newFixedThreadPool(3);
    private final ExecutorService previewWorker = Executors.newSingleThreadExecutor();
    private final LruCache<Uri, Bitmap> cache = new LruCache<>(16 * 1024 * 1024) {
        @Override protected int sizeOf(Uri uri, Bitmap image) { return image.getAllocationByteCount(); }
    };
    private final List<Uri> selected = new ArrayList<>();
    private final Set<Uri> imported = new LinkedHashSet<>();
    private final Map<Uri, Set<Tile>> thumbnailRequests = new HashMap<>();
    private List<ImageStore.Photo> photos = Collections.emptyList();
    private List<ImageStore.Photo> visible = Collections.emptyList();
    private List<Uri> preview = Collections.emptyList();
    private String album;
    private int previewIndex = -1;
    private boolean selectedPreview;
    private boolean requestingAccess;
    private boolean asked;
    private boolean loading;
    private int libraryRevision;
    private volatile int previewRevision;
    private int firstTile;
    private int firstTileOffset;
    private ImageStore store;
    private PickerSurface picker;
    private Button continueButton;
    private Button previewBadge;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        store = new ImageStore(getContentResolver());
        if (Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);
        else getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        getWindow().setStatusBarContrastEnforced(false);
        getWindow().setNavigationBarContrastEnforced(false);
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::goBack);
        }
        if (state != null) {
            restoreUris(state.getStringArrayList("selected"), selected);
            restoreUris(state.getStringArrayList("imported"), imported);
            album = state.getString("album");
            firstTile = state.getInt("tile");
            firstTileOffset = state.getInt("tileOffset");
            asked = state.getBoolean("asked");
        }
        renderPicker();
        if (!asked && !canReadGallery()) {
            getWindow().getDecorView().post(this::requestGallery);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshGallery();
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        rememberPosition();
        state.putStringArrayList("selected", uriStrings(selected));
        state.putStringArrayList("imported", uriStrings(imported));
        state.putString("album", album);
        state.putInt("tile", firstTile);
        state.putInt("tileOffset", firstTileOffset);
        state.putBoolean("asked", asked);
    }

    private static void restoreUris(List<String> values, java.util.Collection<Uri> target) {
        if (values != null) for (String value : values) target.add(Uri.parse(value));
    }

    private static ArrayList<String> uriStrings(Iterable<Uri> uris) {
        ArrayList<String> values = new ArrayList<>();
        for (Uri uri : uris) values.add(uri.toString());
        return values;
    }

    @Override
    public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        if (previewIndex >= 0) renderPreview();
        else {
            rememberPosition();
            renderPicker();
        }
    }

    @Override
    protected void onDestroy() {
        if (picker != null) picker.cancelCallbacks();
        library.shutdownNow();
        thumbnails.shutdownNow();
        previewWorker.shutdownNow();
        super.onDestroy();
    }

    @Override public void onBackPressed() { goBack(); }

    private void goBack() {
        if (previewIndex >= 0) {
            previewIndex = -1;
            previewRevision++;
            preview = Collections.emptyList();
            renderPicker();
            return;
        }
        releaseImportsNotIn(Collections.emptyList());
        finish();
    }

    private String galleryPermission() {
        return Build.VERSION.SDK_INT >= 33 ? Manifest.permission.READ_MEDIA_IMAGES
                : Manifest.permission.READ_EXTERNAL_STORAGE;
    }

    private boolean fullAccess() {
        return checkSelfPermission(galleryPermission()) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean canReadGallery() {
        return fullAccess() || (Build.VERSION.SDK_INT >= 34
                && checkSelfPermission(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
                == PackageManager.PERMISSION_GRANTED);
    }

    private void requestGallery() {
        if (requestingAccess || fullAccess() || isFinishing()) return;
        asked = true;
        requestingAccess = true;
        String[] permissions = Build.VERSION.SDK_INT >= 34
                ? new String[]{galleryPermission(), Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED}
                : new String[]{galleryPermission()};
        requestPermissions(permissions, ACCESS_REQUEST);
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(request, permissions, grants);
        if (request != ACCESS_REQUEST) return;
        requestingAccess = false;
        refreshGallery();
    }

    private void refreshGallery() {
        if (requestingAccess || isFinishing()) return;
        int revision = ++libraryRevision;
        loading = canReadGallery();
        if (!loading) {
            applyGallery(Collections.emptyList());
            return;
        }
        if (previewIndex < 0 && photos.isEmpty()) renderPicker();
        library.execute(() -> {
            List<ImageStore.Photo> result;
            try {
                result = store.photos();
            } catch (RuntimeException ex) {
                Log.w("CleanCrop", "Could not query the image library", ex);
                result = Collections.emptyList();
            }
            List<ImageStore.Photo> images = result;
            runOnUiThread(() -> {
                if (!isDestroyed() && revision == libraryRevision) {
                    loading = false;
                    applyGallery(images);
                }
            });
        });
    }

    private void applyGallery(List<ImageStore.Photo> images) {
        photos = images;
        if (previewIndex >= 0) return;
        rememberPosition();
        renderPicker();
    }

    private void importFiles() {
        Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        pick.addCategory(Intent.CATEGORY_OPENABLE);
        pick.setType("image/*");
        pick.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        try {
            startActivityForResult(pick, IMPORT_REQUEST);
        } catch (ActivityNotFoundException ex) {
            toast("找不到系统文件选择器");
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != IMPORT_REQUEST || result != RESULT_OK || data == null) return;
        ClipData clip = data.getClipData();
        Set<Uri> uris = new LinkedHashSet<>();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) uris.add(clip.getItemAt(i).getUri());
        }
        if (data.getData() != null) uris.add(data.getData());
        for (Uri uri : uris) {
            if (uri == null || selected.contains(uri)) continue;
            if (selected.size() == LIMIT) {
                toast("最多选择 99 张");
                break;
            }
            try {
                getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (SecurityException ignored) {
                // The document remains available through its temporary grant.
            }
            imported.add(uri);
            selected.add(uri);
        }
        album = null;
        firstTile = firstTileOffset = 0;
        renderPicker();
    }

    private void finishSelection() {
        if (selected.isEmpty()) return;
        ClipData clip = ClipData.newRawUri("截图", selected.get(0));
        for (int i = 1; i < selected.size(); i++) clip.addItem(new ClipData.Item(selected.get(i)));
        releaseImportsNotIn(selected);
        Intent result = new Intent().addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        result.setClipData(clip);
        setResult(RESULT_OK, result);
        finish();
    }

    private void releaseImportsNotIn(List<Uri> keep) {
        for (Uri uri : imported) {
            if (keep.contains(uri)) continue;
            try {
                getContentResolver().releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (SecurityException ignored) {
                // This source only supplied temporary access.
            }
        }
    }

    private List<ImageStore.Photo> displayedPhotos() {
        List<ImageStore.Photo> rows = new ArrayList<>();
        if (album == null || album.equals("从文件导入")) {
            int i = 0;
            for (Uri uri : imported) rows.add(new ImageStore.Photo(uri, "导入图片 " + ++i, "从文件导入"));
        }
        if (album == null) rows.addAll(photos);
        else for (ImageStore.Photo photo : photos) if (album.equals(photo.album())) rows.add(photo);
        return rows;
    }

    private void chooseAlbum() {
        Set<String> matching = new LinkedHashSet<>();
        if (!imported.isEmpty()) matching.add("从文件导入");
        for (ImageStore.Photo photo : photos) matching.add(photo.album());
        List<String> albums = new ArrayList<>(matching);
        albums.add(0, "全部图片");
        new AlertDialog.Builder(this)
                .setTitle("相册")
                .setSingleChoiceItems(albums.toArray(new String[0]), album == null ? 0 : albums.indexOf(album),
                        (dialog, index) -> {
                            dialog.dismiss();
                            album = index == 0 ? null : albums.get(index);
                            firstTile = firstTileOffset = 0;
                            renderPicker();
                        }).show();
    }

    private void renderPicker() {
        if (picker != null) picker.cancelCallbacks();
        visible = displayedPhotos();
        LinearLayout page = page();
        LinearLayout header = row();
        Button back = button("‹", false, this::goBack);
        back.setContentDescription("返回");
        back.setTextSize(25);
        add(header, back, 44, 46);
        TextView title = text("选择截图", 21, TEXT, true);
        title.setPadding(dp(10), 0, 0, 0);
        header.addView(title, new LinearLayout.LayoutParams(0, WRAP, 1));
        add(header, button("从文件选图", false, this::importFiles), WRAP, 44);
        withPadding(page, header, 15, 6, 15, 8);

        LinearLayout filters = row();
        Button albumButton = button((album == null ? "全部图片" : album) + " ▾", false, this::chooseAlbum);
        albumButton.setMaxWidth(dp(205));
        albumButton.setSingleLine();
        albumButton.setEllipsize(android.text.TextUtils.TruncateAt.END);
        add(filters, albumButton, WRAP, 42);
        filters.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));
        if (!fullAccess()) {
            add(filters, button(canReadGallery() ? "扩大照片权限" : "允许访问照片", false, this::requestGallery),
                    WRAP, 42);
        }
        withPadding(page, filters, 15, 0, 15, 8);
        if (!visible.isEmpty()) {
            TextView hint = text("按住圆圈滑选，长按图片拖动", 12, MUTED, false);
            hint.setPadding(dp(15), 0, dp(15), dp(7));
            add(page, hint, MATCH, WRAP);
        }

        picker = new PickerSurface();
        page.addView(picker, new LinearLayout.LayoutParams(MATCH, 0, 1));
        if (visible.isEmpty()) {
            TextView empty = text(loading ? "正在读取图片…" : canReadGallery() ? "这个相册还没有图片"
                    : "允许访问照片，或从文件选图", 15, MUTED, false);
            empty.setGravity(Gravity.CENTER);
            FrameLayout.LayoutParams notice = new FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER);
            picker.addView(empty, notice);
        }
        LinearLayout bottom = row();
        continueButton = button("", true, this::finishSelection);
        add(bottom, continueButton, MATCH, 52);
        withPadding(page, bottom, 15, 8, 15, 10);
        updateSelection();
        if (firstTile < visible.size()) picker.grid.setSelectionFromTop(firstTile, firstTileOffset);
    }

    private void rememberPosition() {
        if (previewIndex >= 0 || picker == null || !picker.isAttachedToWindow() || picker.grid.getChildCount() == 0) {
            return;
        }
        firstTile = picker.grid.getFirstVisiblePosition();
        firstTileOffset = picker.grid.getChildAt(0).getTop() - picker.grid.getPaddingTop();
    }

    private void updateSelection() {
        if (previewIndex < 0 && picker != null) {
            picker.refreshSelection();
        }
        if (continueButton != null) {
            continueButton.setText(getString(R.string.selection_count, selected.size(), LIMIT));
            continueButton.setEnabled(!selected.isEmpty());
        }
        if (previewIndex >= 0 && previewBadge != null && !selectedPreview) {
            int order = selected.indexOf(preview.get(previewIndex)) + 1;
            previewBadge.setText(order == 0 ? "勾选" : "已选 " + order);
        }
    }

    private boolean addPhoto(Uri uri, boolean showLimit) {
        if (selected.contains(uri)) return true;
        if (selected.size() == LIMIT) {
            if (showLimit) toast("最多选择 99 张");
            return false;
        }
        selected.add(uri);
        updateSelection();
        return true;
    }

    private void togglePhoto(Uri uri) {
        if (selected.remove(uri)) updateSelection();
        else addPhoto(uri, true);
    }

    private void openPreview(Uri uri, boolean fromRail) {
        rememberPosition();
        selectedPreview = fromRail;
        List<Uri> swipe = new ArrayList<>();
        if (fromRail) swipe.addAll(selected);
        else for (ImageStore.Photo photo : visible) swipe.add(photo.uri());
        int index = swipe.indexOf(uri);
        if (index < 0) return;
        preview = swipe;
        previewIndex = index;
        renderPreview();
    }

    private void movePreview(int delta) {
        int next = previewIndex + delta;
        if (next < 0 || next >= preview.size()) return;
        previewIndex = next;
        renderPreview();
    }

    private void renderPreview() {
        if (picker != null) picker.cancelCallbacks();
        LinearLayout page = page();
        LinearLayout header = row();
        Button back = button("‹", false, this::goBack);
        back.setTextSize(25);
        back.setContentDescription("返回图库");
        add(header, back, 44, 46);
        TextView number = text((previewIndex + 1) + " / " + preview.size(), 18, TEXT, true);
        number.setGravity(Gravity.CENTER);
        header.addView(number, new LinearLayout.LayoutParams(0, WRAP, 1));
        Uri uri = preview.get(previewIndex);
        previewBadge = null;
        if (selectedPreview) {
            add(header, text("已选图片", 13, MUTED, false), 76, WRAP);
        } else {
            previewBadge = button("", false, () -> togglePhoto(uri));
            add(header, previewBadge, 76, 44);
        }
        withPadding(page, header, 15, 6, 15, 8);

        FrameLayout panel = new FrameLayout(this) {
            @Override public boolean performClick() { return super.performClick(); }
        };
        panel.setBackgroundColor(0xFF0E1213);
        ImageView image = new ImageView(this);
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        image.setContentDescription("图片预览");
        panel.addView(image, new FrameLayout.LayoutParams(MATCH, MATCH));
        TextView status = text("正在载入…", 14, MUTED, false);
        status.setGravity(Gravity.CENTER);
        panel.addView(status, new FrameLayout.LayoutParams(MATCH, MATCH));
        panel.setOnTouchListener(new View.OnTouchListener() {
            private float x;
            private float y;
            @Override public boolean onTouch(View view, MotionEvent event) {
                if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                    x = event.getX();
                    y = event.getY();
                } else if (event.getActionMasked() == MotionEvent.ACTION_UP) {
                    float dx = event.getX() - x;
                    if (Math.abs(dx) > dp(32) && Math.abs(dx) > Math.abs(event.getY() - y)) {
                        movePreview(dx < 0 ? 1 : -1);
                    } else view.performClick();
                }
                return true;
            }
        });
        page.addView(panel, new LinearLayout.LayoutParams(MATCH, 0, 1));
        LinearLayout controls = row();
        Button previous = button("‹  上一张", false, () -> movePreview(-1));
        Button next = button("下一张  ›", false, () -> movePreview(1));
        previous.setEnabled(previewIndex > 0);
        next.setEnabled(previewIndex + 1 < preview.size());
        controls.addView(previous, new LinearLayout.LayoutParams(0, dp(46), 1));
        add(controls, new View(this), 8, 1);
        controls.addView(next, new LinearLayout.LayoutParams(0, dp(46), 1));
        withPadding(page, controls, 15, 8, 15, 10);
        updateSelection();

        int revision = ++previewRevision;
        previewWorker.execute(() -> {
            if (revision != previewRevision) return;
            try {
                Bitmap bitmap = store.preview(uri);
                runOnUiThread(() -> {
                    if (revision == previewRevision && !isDestroyed()) {
                        image.setImageBitmap(bitmap);
                        status.setVisibility(View.GONE);
                    } else bitmap.recycle();
                });
            } catch (Exception | OutOfMemoryError ex) {
                runOnUiThread(() -> {
                    if (revision == previewRevision && !isDestroyed()) status.setText("无法读取这张图片");
                });
            }
        });
    }

    private final class PickerSurface extends FrameLayout {
        private enum Drag { NONE, SELECT, DROP }
        private final GridView grid;
        private final ListView rail;
        private final LinearLayout tray;
        private final Tiles trayAdapter;
        private final ImageView ghost;
        private final int slop = ViewConfiguration.get(PickerActivity.this).getScaledTouchSlop();
        private final Runnable longPress = this::startLongPress;
        private final Runnable scroll = this::scrollDuringDrag;
        private Drag drag = Drag.NONE;
        private Uri source;
        private boolean fromBadge;
        private boolean limitShown;
        private float downX;
        private float downY;
        private float x;
        private float y;
        private long downTime;

        PickerSurface() {
            super(PickerActivity.this);
            setPadding(dp(9), 0, dp(9), 0);
            LinearLayout horizontal = row();
            horizontal.setGravity(Gravity.TOP);
            tray = new LinearLayout(PickerActivity.this);
            tray.setOrientation(LinearLayout.VERTICAL);
            tray.setBackground(shape(SURFACE, BORDER, 12));
            tray.setPadding(dp(4), dp(4), dp(4), dp(4));
            TextView title = text("已选", 12, MINT, true);
            title.setGravity(Gravity.CENTER);
            add(tray, title, MATCH, 24);
            rail = new ListView(PickerActivity.this);
            rail.setDivider(null);
            rail.setDividerHeight(dp(5));
            rail.setVerticalScrollBarEnabled(false);
            rail.setSelector(android.R.color.transparent);
            trayAdapter = new Tiles(true);
            rail.setAdapter(trayAdapter);
            tray.addView(rail, new LinearLayout.LayoutParams(MATCH, 0, 1));
            LinearLayout.LayoutParams trayLayout = new LinearLayout.LayoutParams(dp(78), MATCH);
            trayLayout.rightMargin = dp(6);
            horizontal.addView(tray, trayLayout);

            grid = new GridView(PickerActivity.this);
            grid.setNumColumns(3);
            grid.setHorizontalSpacing(dp(5));
            grid.setVerticalSpacing(dp(5));
            grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
            grid.setSelector(android.R.color.transparent);
            grid.setAdapter(new Tiles(false));
            horizontal.addView(grid, new LinearLayout.LayoutParams(0, MATCH, 1));
            addView(horizontal, new FrameLayout.LayoutParams(MATCH, MATCH));

            ghost = new ImageView(PickerActivity.this);
            ghost.setScaleType(ImageView.ScaleType.CENTER_CROP);
            ghost.setAlpha(0.87f);
            ghost.setElevation(dp(12));
            ghost.setBackground(shape(SURFACE, MINT, 8));
            ghost.setClipToOutline(true);
            ghost.setVisibility(GONE);
            addView(ghost, new FrameLayout.LayoutParams(dp(58), dp(58)));
            refreshSelection();
        }

        void refreshSelection() {
            // Preserve the initial grid geometry until a selection swipe has finished.
            if (drag != Drag.SELECT || tray.getVisibility() == VISIBLE) {
                tray.setVisibility(selected.isEmpty() ? GONE : VISIBLE);
            }
            trayAdapter.notifyDataSetChanged();
            for (int i = 0; i < grid.getChildCount(); i++) {
                if (grid.getChildAt(i) instanceof Tile tile) tile.refreshBadge();
            }
        }

        @Override
        public boolean dispatchTouchEvent(MotionEvent event) {
            float nextX = event.getRawX();
            float nextY = event.getRawY();
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN -> {
                    Tile tile = tileAt(rail, nextX, nextY);
                    if (tile == null) tile = tileAt(grid, nextX, nextY);
                    fromBadge = tile != null && !tile.inTray && contains(tile.badge, nextX, nextY);
                    if (tile != null && (tile.inTray || !contains(tile.expand, nextX, nextY))) {
                        source = tile.uri;
                        downX = x = nextX;
                        downY = y = nextY;
                        downTime = event.getDownTime();
                        postDelayed(longPress, 330);
                    } else source = null;
                }
                case MotionEvent.ACTION_MOVE -> {
                    if (drag == Drag.NONE && source != null && Math.hypot(nextX - downX, nextY - downY) > slop) {
                        removeCallbacks(longPress);
                        if (fromBadge) beginDrag(Drag.SELECT);
                        else source = null;
                    }
                    if (drag != Drag.NONE) {
                        if (drag == Drag.SELECT) {
                            float distance = (float) Math.hypot(nextX - x, nextY - y);
                            int steps = Math.max(1, (int) Math.ceil(distance / dp(12)));
                            for (int step = 1; step <= steps; step++) {
                                float progress = (float) step / steps;
                                selectAt(x + (nextX - x) * progress, y + (nextY - y) * progress);
                            }
                        }
                        x = nextX;
                        y = nextY;
                        if (drag == Drag.DROP) moveGhost();
                        return true;
                    }
                }
                case MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (drag != Drag.NONE) {
                        if (event.getActionMasked() == MotionEvent.ACTION_UP) {
                            if (drag == Drag.DROP && overTray(nextX, nextY)) drop(nextY);
                            if (drag == Drag.SELECT) selectAt(nextX, nextY);
                        }
                        cancelCallbacks();
                        refreshSelection();
                        return true;
                    }
                    cancelCallbacks();
                }
            }
            return super.dispatchTouchEvent(event);
        }

        private void startLongPress() {
            if (source != null) beginDrag(fromBadge ? Drag.SELECT : Drag.DROP);
        }

        private void beginDrag(Drag action) {
            Bitmap preview = cache.get(source);
            MotionEvent cancel = MotionEvent.obtain(downTime, android.os.SystemClock.uptimeMillis(),
                    MotionEvent.ACTION_CANCEL, 0, 0, 0);
            super.dispatchTouchEvent(cancel);
            cancel.recycle();
            drag = action;
            performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
            if (action == Drag.SELECT) selectAt(downX, downY);
            else {
                ghost.setImageBitmap(preview);
                ghost.setVisibility(VISIBLE);
                moveGhost();
            }
            post(scroll);
        }

        private void selectAt(float x, float y) {
            Tile tile = tileAt(grid, x, y);
            if (tile != null && !addPhoto(tile.uri, !limitShown)) limitShown = true;
        }

        private void moveGhost() {
            int[] location = new int[2];
            getLocationOnScreen(location);
            ghost.setTranslationX(x - location[0] - dp(29));
            ghost.setTranslationY(y - location[1] - dp(29));
            tray.setBackground(shape(SURFACE, overTray(x, y) ? MINT : BORDER, 12));
        }

        private boolean overTray(float rawX, float rawY) {
            if (tray.isShown()) return contains(tray, rawX, rawY);
            int[] location = new int[2];
            getLocationOnScreen(location);
            return rawX >= location[0] && rawX < location[0] + dp(80)
                    && rawY >= location[1] && rawY < location[1] + getHeight();
        }

        private void drop(float rawY) {
            Uri uri = source;
            int existing = selected.indexOf(uri);
            if (existing < 0 && selected.size() == LIMIT) {
                toast("最多选择 99 张");
                return;
            }
            int destination = 0;
            if (rail.isShown()) {
                int[] location = new int[2];
                rail.getLocationOnScreen(location);
                float y = rawY - location[1];
                int match = rail.pointToPosition(rail.getWidth() / 2, (int) y);
                if (match != INVALID_POSITION) {
                    View tile = rail.getChildAt(match - rail.getFirstVisiblePosition());
                    destination = match + (tile != null && y > (tile.getTop() + tile.getBottom()) / 2f ? 1 : 0);
                } else if (y >= 0) {
                    destination = Math.min(selected.size(), rail.getLastVisiblePosition() + 1);
                }
            }
            if (existing >= 0) {
                selected.remove(existing);
                if (existing < destination) destination--;
            }
            selected.add(Math.max(0, Math.min(destination, selected.size())), uri);
            updateSelection();
        }

        private void scrollDuringDrag() {
            if (drag == Drag.NONE) return;
            AbsListView list = drag == Drag.SELECT ? grid : rail;
            if (contains(list, x, y)) {
                int[] location = new int[2];
                list.getLocationOnScreen(location);
                float offset = y - location[1];
                int step = offset < dp(34) ? -dp(20) : offset > list.getHeight() - dp(34) ? dp(20) : 0;
                if (step != 0) {
                    list.scrollListBy(step);
                    if (drag == Drag.SELECT) selectAt(x, y);
                }
            }
            postDelayed(scroll, 50);
        }

        private void cancelCallbacks() {
            removeCallbacks(longPress);
            removeCallbacks(scroll);
            source = null;
            drag = Drag.NONE;
            limitShown = false;
            ghost.setVisibility(GONE);
            tray.setBackground(shape(SURFACE, BORDER, 12));
        }

        private Tile tileAt(AbsListView list, float x, float y) {
            if (!contains(list, x, y)) return null;
            int[] origin = new int[2];
            list.getLocationOnScreen(origin);
            int position = list.pointToPosition((int) (x - origin[0]), (int) (y - origin[1]));
            if (position == INVALID_POSITION) return null;
            View child = list.getChildAt(position - list.getFirstVisiblePosition());
            return child instanceof Tile tile ? tile : null;
        }
    }

    private static final int INVALID_POSITION = AbsListView.INVALID_POSITION;

    private static boolean contains(View view, float x, float y) {
        if (!view.isShown()) return false;
        int[] location = new int[2];
        view.getLocationOnScreen(location);
        return x >= location[0] && x < location[0] + view.getWidth()
                && y >= location[1] && y < location[1] + view.getHeight();
    }

    private final class Tiles extends BaseAdapter {
        private final boolean tray;
        Tiles(boolean tray) { this.tray = tray; }
        @Override public int getCount() { return tray ? selected.size() : visible.size(); }
        @Override public Uri getItem(int position) { return tray ? selected.get(position) : visible.get(position).uri(); }
        @Override public long getItemId(int position) { return position; }
        @Override public View getView(int position, View convert, ViewGroup parent) {
            Tile tile = convert == null ? new Tile(tray) : (Tile) convert;
            tile.bind(getItem(position), tray ? null : visible.get(position).name(), position);
            return tile;
        }
    }

    private final class Tile extends FrameLayout {
        final boolean inTray;
        final ImageView photo;
        final TextView badge;
        final ImageButton expand;
        Uri uri;

        Tile(boolean inTray) {
            super(PickerActivity.this);
            this.inTray = inTray;
            setLayoutParams(new AbsListView.LayoutParams(MATCH, WRAP));
            setBackground(shape(SURFACE, 0, 8));
            setClipToOutline(true);
            setOnClickListener(view -> openPreview(uri, inTray));
            photo = new ImageView(PickerActivity.this);
            photo.setScaleType(ImageView.ScaleType.CENTER_CROP);
            addView(photo, new FrameLayout.LayoutParams(MATCH, MATCH));
            badge = text("", inTray ? 12 : 14, Color.WHITE, true);
            badge.setGravity(Gravity.CENTER);
            FrameLayout.LayoutParams corner = new FrameLayout.LayoutParams(dp(inTray ? 24 : 34), dp(inTray ? 24 : 34),
                    Gravity.TOP | Gravity.START);
            corner.setMargins(dp(4), dp(4), 0, 0);
            addView(badge, corner);
            if (inTray) badge.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            else badge.setOnClickListener(view -> togglePhoto(uri));

            expand = new ImageButton(PickerActivity.this);
            expand.setImageResource(R.drawable.ic_expand);
            expand.setBackground(new RippleDrawable(ColorStateList.valueOf(0x44FFFFFF),
                    shape(0xB3111516, 0, 8), null));
            expand.setContentDescription("放大预览");
            expand.setOnClickListener(view -> openPreview(uri, false));
            if (!inTray) {
                FrameLayout.LayoutParams bottom = new FrameLayout.LayoutParams(dp(32), dp(32),
                        Gravity.BOTTOM | Gravity.END);
                bottom.setMargins(0, 0, dp(3), dp(3));
                addView(expand, bottom);
            }
        }

        @Override
        protected void onMeasure(int widthSpec, int heightSpec) {
            int width = MeasureSpec.getSize(widthSpec);
            super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY));
        }

        void bind(Uri uri, String name, int position) {
            this.uri = uri;
            setContentDescription(inTray ? "已选 " + (position + 1)
                    : "图片 " + (position + 1) + (name == null ? "" : "，" + name));
            refreshBadge();
            Bitmap cached = cache.get(uri);
            photo.setImageBitmap(cached);
            if (cached != null) return;
            Set<Tile> waiting = thumbnailRequests.get(uri);
            if (waiting != null) {
                waiting.add(this);
                return;
            }
            Set<Tile> subscribers = new LinkedHashSet<>();
            subscribers.add(this);
            thumbnailRequests.put(uri, subscribers);
            thumbnails.execute(() -> {
                try {
                    Bitmap thumbnail = store.thumbnail(uri, dp(125));
                    cache.put(uri, thumbnail);
                    runOnUiThread(() -> {
                        Set<Tile> listeners = thumbnailRequests.remove(uri);
                        if (!isDestroyed() && listeners != null) {
                            for (Tile tile : listeners) {
                                if (uri.equals(tile.uri)) tile.photo.setImageBitmap(thumbnail);
                            }
                        }
                    });
                } catch (Exception ignored) {
                    runOnUiThread(() -> thumbnailRequests.remove(uri));
                }
            });
        }

        void refreshBadge() {
            int number = selected.indexOf(uri) + 1;
            badge.setText(number == 0 ? "" : Integer.toString(number));
            badge.setBackground(shape(number == 0 ? 0x83111516 : MINT, number == 0 ? Color.WHITE : 0, 100));
            badge.setTextColor(number == 0 ? Color.WHITE : INK);
            badge.setContentDescription(number == 0 ? "勾选图片" : "取消勾选，顺序 " + number);
        }
    }

    private LinearLayout page() {
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setBackgroundColor(BG);
        page.setOnApplyWindowInsetsListener((view, insets) -> {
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
        setContentView(page);
        page.requestApplyInsets();
        return page;
    }

    private LinearLayout row() {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        return row;
    }

    private void withPadding(LinearLayout page, LinearLayout row, int left, int top, int right, int bottom) {
        row.setPadding(dp(left), dp(top), dp(right), dp(bottom));
        add(page, row, MATCH, WRAP);
    }

    private void add(LinearLayout parent, View child, int width, int height) {
        parent.addView(child, new LinearLayout.LayoutParams(dp(width), dp(height)));
    }

    private int dp(int size) {
        return size < 0 ? size : Math.round(size * getResources().getDisplayMetrics().density);
    }

    private TextView text(String value, int size, int color, boolean bold) {
        TextView label = new TextView(this);
        label.setText(value);
        label.setTextSize(size);
        label.setTextColor(color);
        if (bold) label.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return label;
    }

    private Button button(String value, boolean primary, Runnable click) {
        Button button = new Button(this);
        button.setText(value);
        button.setAllCaps(false);
        button.setTextSize(primary ? 16 : 14);
        button.setTextColor(primary ? INK : TEXT);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinHeight(0);
        button.setMinimumHeight(0);
        button.setPadding(dp(11), 0, dp(11), 0);
        button.setStateListAnimator(null);
        android.graphics.drawable.StateListDrawable state = new android.graphics.drawable.StateListDrawable();
        state.addState(new int[]{-android.R.attr.state_enabled}, shape(primary ? 0xFF64796B : SURFACE, BORDER, 11));
        state.addState(new int[0], shape(primary ? MINT : SURFACE, primary ? 0 : BORDER, 11));
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), state, null));
        button.setOnClickListener(view -> click.run());
        return button;
    }

    private GradientDrawable shape(int color, int border, int radius) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(color);
        background.setCornerRadius(dp(radius));
        if (border != 0) background.setStroke(dp(1), border);
        return background;
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }
}
