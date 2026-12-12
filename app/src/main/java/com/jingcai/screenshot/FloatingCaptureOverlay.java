package com.jingcai.screenshot;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.view.Display;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.window.OnBackInvokedDispatcher;

final class FloatingCaptureOverlay {
    private static final int TYPE = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
    private static final int ACCENT = 0xFFB7F397;
    private static final int BACKGROUND = 0xFF171D1B;
    private static final int TEXT = 0xFFF2F5EF;
    private static final int BORDER = 0xFF3C4B43;

    private final Context context;
    private final WindowManager windows;
    private final int ballSize;
    private final Point position = new Point(-1, -1);
    private View attached;
    private WindowManager.LayoutParams layout;
    private ImageView image;
    private TextView status;
    private Button earlier;
    private Button later;
    private Button delete;
    private Bitmap preview;

    FloatingCaptureOverlay(Context service) {
        Display screen = service.getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
        Context displayContext = service.createDisplayContext(screen);
        context = Build.VERSION.SDK_INT >= 30 ? displayContext.createWindowContext(TYPE, null) : displayContext;
        windows = context.getSystemService(WindowManager.class);
        ballSize = dp(56);
    }

    @SuppressLint({"ClickableViewAccessibility", "RtlHardcoded"})
    void showBall(Runnable single, Runnable doubleTap) {
        hide();
        ImageButton ball = new ImageButton(context);
        ball.setImageResource(R.drawable.ic_launcher_foreground);
        ball.setScaleType(ImageView.ScaleType.FIT_CENTER);
        ball.setPadding(0, 0, 0, 0);
        ball.setBackground(background(0xFF203529, ACCENT, 28));
        ball.setContentDescription("净裁悬浮球");
        ball.setOnClickListener(v -> { if (attached == ball) single.run(); });
        GestureDetector detector = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent event) { return true; }
            @Override public boolean onSingleTapConfirmed(MotionEvent event) { return ball.performClick(); }
            @Override public boolean onDoubleTapEvent(MotionEvent event) {
                if (attached == ball && event.getActionMasked() == MotionEvent.ACTION_UP) doubleTap.run();
                return true;
            }
        });
        detector.setIsLongpressEnabled(false);
        int touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        ball.setOnTouchListener(new View.OnTouchListener() {
            float downX, downY;
            int startX, startY;
            boolean dragging;

            @Override
            public boolean onTouch(View view, MotionEvent event) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN -> {
                        downX = event.getRawX();
                        downY = event.getRawY();
                        startX = position.x;
                        startY = position.y;
                        dragging = false;
                    }
                    case MotionEvent.ACTION_MOVE -> {
                        int dx = Math.round(event.getRawX() - downX);
                        int dy = Math.round(event.getRawY() - downY);
                        if (!dragging && Math.hypot(dx, dy) > touchSlop) {
                            dragging = true;
                            MotionEvent cancel = MotionEvent.obtain(event);
                            cancel.setAction(MotionEvent.ACTION_CANCEL);
                            detector.onTouchEvent(cancel);
                            cancel.recycle();
                        }
                        if (dragging && attached == ball) {
                            position.set(startX + dx, startY + dy);
                            placeBall();
                            windows.updateViewLayout(ball, layout);
                        }
                    }
                }
                if (!dragging) detector.onTouchEvent(event);
                return true;
            }
        });
        layout = params(ballSize, ballSize, Gravity.TOP | Gravity.LEFT);
        Point space = availableSize();
        if (position.x == -1) position.set(space.x - ballSize - dp(10), space.y * 2 / 5);
        placeBall();
        add(ball);
    }

    void showPanel(Runnable close, Runnable previous, Runnable next, Runnable remove, Runnable stop) {
        hide();
        LinearLayout panel = new LinearLayout(context);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(12), dp(9), dp(12), dp(9));
        panel.setBackground(background(BACKGROUND, BORDER, 18));
        panel.setFocusableInTouchMode(true);
        if (Build.VERSION.SDK_INT < 33) {
            panel.setOnKeyListener((view, key, event) -> {
                if (key != KeyEvent.KEYCODE_BACK) return false;
                if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()) close.run();
                return true;
            });
        }

        LinearLayout titleRow = new LinearLayout(context);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = text("悬浮截图", 18);
        titleRow.addView(title, new LinearLayout.LayoutParams(0, dp(44), 1));
        titleRow.addView(button("关闭预览", close), new LinearLayout.LayoutParams(-2, dp(44)));
        panel.addView(titleRow);

        image = new ImageView(context);
        image.setContentDescription("悬浮截图预览");
        image.setBackgroundColor(0xFF0E1213);
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        panel.addView(image, new LinearLayout.LayoutParams(-1, previewHeight()));
        status = text("", 14);
        status.setGravity(Gravity.CENTER);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        panel.addView(status, new LinearLayout.LayoutParams(-1, dp(40)));

        LinearLayout navigation = new LinearLayout(context);
        earlier = button("上一张", previous);
        later = button("下一张", next);
        delete = button("删除", remove);
        for (Button control : new Button[]{earlier, later, delete}) {
            LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(0, dp(44), 1);
            if (control != delete) size.setMarginEnd(dp(6));
            navigation.addView(control, size);
        }
        panel.addView(navigation);
        LinearLayout.LayoutParams stopSize = new LinearLayout.LayoutParams(-1, dp(44));
        stopSize.topMargin = dp(6);
        panel.addView(button("停止悬浮截图", stop), stopSize);
        layout = params(panelWidth(), -2, Gravity.CENTER);
        layout.flags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL;
        add(panel);
        if (Build.VERSION.SDK_INT >= 33) {
            OnBackInvokedDispatcher dispatcher = panel.findOnBackInvokedDispatcher();
            if (dispatcher != null) dispatcher.registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, close::run);
        }
        panel.requestFocus();
    }

    void render(Bitmap bitmap, String message, boolean hasPrevious, boolean hasNext,
                boolean canDelete, boolean confirmDelete) {
        if (image == null) {
            if (bitmap != null) bitmap.recycle();
            return;
        }
        image.setImageBitmap(bitmap);
        // Hardware-accelerated ImageView may still be drawing the old bitmap.
        preview = bitmap;
        status.setText(message);
        earlier.setEnabled(hasPrevious);
        later.setEnabled(hasNext);
        delete.setEnabled(canDelete);
        delete.setText(confirmDelete ? "确认删除" : "删除");
    }

    Bitmap preview() {
        return preview;
    }

    void reposition() {
        if (attached == null) return;
        if (image == null) placeBall();
        else {
            layout.width = panelWidth();
            image.getLayoutParams().height = previewHeight();
            image.requestLayout();
        }
        windows.updateViewLayout(attached, layout);
    }

    void hide() {
        if (attached != null) windows.removeViewImmediate(attached);
        attached = null;
        image = null;
        preview = null;
    }

    private void add(View view) {
        windows.addView(view, layout);
        attached = view;
    }

    private void placeBall() {
        Point space = availableSize();
        position.x = Math.max(0, Math.min(position.x, space.x - ballSize));
        position.y = Math.max(0, Math.min(position.y, space.y - ballSize));
        layout.x = position.x;
        layout.y = position.y;
    }

    @SuppressWarnings("deprecation")
    Point screenSize() {
        if (Build.VERSION.SDK_INT >= 30) {
            Rect bounds = windows.getMaximumWindowMetrics().getBounds();
            return new Point(bounds.width(), bounds.height());
        }
        Point size = new Point();
        windows.getDefaultDisplay().getRealSize(size);
        return size;
    }

    @SuppressWarnings("deprecation")
    private Point availableSize() {
        if (Build.VERSION.SDK_INT >= 30) {
            var metrics = windows.getCurrentWindowMetrics();
            Rect bounds = metrics.getBounds();
            var insets = metrics.getWindowInsets().getInsetsIgnoringVisibility(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            return new Point(bounds.width() - insets.left - insets.right,
                    bounds.height() - insets.top - insets.bottom);
        }
        Point size = new Point();
        windows.getDefaultDisplay().getSize(size);
        return size;
    }

    private int previewHeight() {
        return Math.max(dp(48), Math.min(dp(290), availableSize().y - dp(198)));
    }

    private int panelWidth() {
        return Math.max(dp(220), Math.min(dp(390), availableSize().x - dp(24)));
    }

    private WindowManager.LayoutParams params(int width, int height, int gravity) {
        var params = new WindowManager.LayoutParams(width, height, TYPE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT);
        params.gravity = gravity;
        return params;
    }

    private TextView text(String value, int size) {
        TextView view = new TextView(context);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(TEXT);
        view.setGravity(Gravity.CENTER_VERTICAL);
        return view;
    }

    private Button button(String label, Runnable action) {
        Button button = new Button(context);
        button.setText(label);
        button.setTextSize(14);
        button.setAllCaps(false);
        button.setTextColor(new ColorStateList(new int[][]{
                {-android.R.attr.state_enabled}, {}
        }, new int[]{0xFF849187, ACCENT}));
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33B7F397),
                background(0xFF25342B, BORDER, 9), null));
        button.setPadding(dp(10), 0, dp(10), 0);
        button.setOnClickListener(v -> action.run());
        return button;
    }

    private GradientDrawable background(int color, int stroke, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(radius));
        shape.setStroke(dp(1), stroke);
        return shape;
    }

    private int dp(float value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }
}
