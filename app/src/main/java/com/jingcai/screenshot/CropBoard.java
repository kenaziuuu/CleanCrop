package com.jingcai.screenshot;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;

@SuppressLint("ViewConstructor") // Constructed with the current image and crop.
final class CropBoard extends View {
    interface Listener {
        void onCropChanged(Rect crop);
    }

    static final int LEFT = 1;
    static final int TOP = 2;
    static final int RIGHT = 4;
    static final int BOTTOM = 8;
    private static final int MOVE = 16;
    private static final int DRAW = 32;
    private static final int ACCENT = 0xFFB7F397;
    private static final int EXCLUDED = 0xB7000000;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final RectF imageFrame = new RectF();
    private final RectF screenCrop = new RectF();
    private final Rect viewport;
    private final Rect crop = new Rect();
    private final Rect startCrop = new Rect();
    private final float density;
    private final Bitmap bitmap;
    private final Listener listener;
    private final boolean selectingArea;

    private float scale;
    private float startX;
    private float startY;
    private float touchX;
    private float touchY;
    private int dragMode;
    private int highlightedEdge;
    private boolean cornerPending;
    private boolean showResult;

    CropBoard(Context context, Bitmap bitmap, Rect viewport, Rect initial, boolean selectingArea,
              Listener listener) {
        super(context);
        density = getResources().getDisplayMetrics().density;
        this.bitmap = bitmap;
        this.viewport = new Rect(viewport);
        this.selectingArea = selectingArea;
        this.listener = listener;
        if (initial != null) crop.set(initial);
        setContentDescription(selectingArea ? "局部选区，从一个角拖到对角"
                : "裁剪框，可拖动边缘调整，也可使用微调边缘按钮");
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
    }

    void setCrop(Rect value) {
        crop.set(value);
        invalidate();
    }

    void setShowResult(boolean value) {
        showResult = value;
        setContentDescription(value ? "裁剪效果预览" : "裁剪框，可拖动边缘调整，也可使用微调边缘按钮");
        invalidate();
    }

    void highlight(int edge) {
        highlightedEdge = edge;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (getWidth() <= 28 * density || getHeight() <= 28 * density) {
            scale = 0;
            return;
        }
        if (showResult) {
            drawResult(canvas);
            return;
        }
        float width = viewport.width();
        float height = viewport.height();
        scale = Math.min((getWidth() - 28 * density) / width, (getHeight() - 28 * density) / height);
        float left = (getWidth() - width * scale) / 2;
        float top = (getHeight() - height * scale) / 2;
        imageFrame.set(left, top, left + width * scale, top + height * scale);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(Color.WHITE);
        canvas.drawBitmap(bitmap, null, imageFrame, paint);
        if (crop.isEmpty()) return;
        screenCrop.set(left + (crop.left - viewport.left) * scale,
                top + (crop.top - viewport.top) * scale,
                left + (crop.right - viewport.left) * scale,
                top + (crop.bottom - viewport.top) * scale);
        shadeExcluded(canvas, imageFrame, screenCrop);
        paint.setColor(ACCENT);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(density);
        canvas.drawRect(screenCrop, paint);
        paint.setStrokeWidth(3 * density);
        paint.setStrokeCap(Paint.Cap.ROUND);
        float handle = Math.min(13 * density, Math.min(screenCrop.width(), screenCrop.height()) / 2f);
        drawCorner(canvas, screenCrop.left, screenCrop.top, handle, handle);
        drawCorner(canvas, screenCrop.right, screenCrop.top, -handle, handle);
        drawCorner(canvas, screenCrop.left, screenCrop.bottom, handle, -handle);
        drawCorner(canvas, screenCrop.right, screenCrop.bottom, -handle, -handle);
        int edge = dragMode == 0 ? highlightedEdge : cornerPending ? 0 : dragMode;
        if ((edge & (LEFT | TOP | RIGHT | BOTTOM)) != 0) {
            drawHighlight(canvas, edge);
            drawLoupe(canvas, edge);
        }
    }

    private void shadeExcluded(Canvas canvas, RectF image, RectF kept) {
        canvas.save();
        canvas.clipOutRect(kept);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(EXCLUDED);
        canvas.drawRect(image, paint);
        canvas.restore();
    }

    private void drawResult(Canvas canvas) {
        float factor = Math.min((getWidth() - 28 * density) / crop.width(),
                (getHeight() - 28 * density) / crop.height());
        float x = (getWidth() - crop.width() * factor) / 2;
        float y = (getHeight() - crop.height() * factor) / 2;
        int width = bitmap.getWidth();
        int height = bitmap.getHeight();
        float ratioX = (float) width / viewport.width();
        float ratioY = (float) height / viewport.height();
        int left = Math.min(width - 1, Math.round((crop.left - viewport.left) * ratioX));
        int top = Math.min(height - 1, Math.round((crop.top - viewport.top) * ratioY));
        Rect source = new Rect(left, top,
                Math.max(left + 1, Math.round((crop.right - viewport.left) * ratioX)),
                Math.max(top + 1, Math.round((crop.bottom - viewport.top) * ratioY)));
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(Color.WHITE);
        canvas.drawBitmap(bitmap, source,
                new RectF(x, y, x + crop.width() * factor, y + crop.height() * factor), paint);
    }

    private void drawCorner(Canvas canvas, float x, float y, float dx, float dy) {
        canvas.drawLine(x, y, x + dx, y, paint);
        canvas.drawLine(x, y, x, y + dy, paint);
    }

    private void drawHighlight(Canvas canvas, int edge) {
        if ((edge & LEFT) != 0) canvas.drawLine(screenCrop.left, screenCrop.top, screenCrop.left, screenCrop.bottom, paint);
        if ((edge & TOP) != 0) canvas.drawLine(screenCrop.left, screenCrop.top, screenCrop.right, screenCrop.top, paint);
        if ((edge & RIGHT) != 0) canvas.drawLine(screenCrop.right, screenCrop.top, screenCrop.right, screenCrop.bottom, paint);
        if ((edge & BOTTOM) != 0) canvas.drawLine(screenCrop.left, screenCrop.bottom, screenCrop.right, screenCrop.bottom, paint);
    }

    private void drawLoupe(Canvas canvas, int edge) {
        float side = 86 * density;
        if (getWidth() < side * 2 || getHeight() < side * 2) {
            return;
        }
        float inset = 8 * density;
        float focusX = dragMode == 0 ? screenCrop.centerX() : clamp(touchX, screenCrop.left, screenCrop.right);
        float focusY = dragMode == 0 ? screenCrop.centerY() : clamp(touchY, screenCrop.top, screenCrop.bottom);
        if ((edge & LEFT) != 0) focusX = screenCrop.left;
        if ((edge & RIGHT) != 0) focusX = screenCrop.right;
        if ((edge & TOP) != 0) focusY = screenCrop.top;
        if ((edge & BOTTOM) != 0) focusY = screenCrop.bottom;
        float left = focusX > getWidth() * 0.5f ? inset : getWidth() - side - inset;
        float top = focusY > getHeight() * 0.45f ? inset : getHeight() - side - inset;
        float centerX = left + side / 2;
        float centerY = top + side / 2;
        RectF window = new RectF(left, top, left + side, top + side);
        canvas.save();
        canvas.clipRect(window);
        canvas.drawColor(0xFF0C1010);
        float zoom = Math.max(3f, density / scale);
        RectF enlargedImage = magnify(imageFrame, focusX, focusY, centerX, centerY, zoom);
        RectF enlargedCrop = magnify(screenCrop, focusX, focusY, centerX, centerY, zoom);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(Color.WHITE);
        paint.setFilterBitmap(false);
        canvas.drawBitmap(bitmap, null, enlargedImage, paint);
        paint.setFilterBitmap(true);
        shadeExcluded(canvas, enlargedImage, enlargedCrop);
        canvas.restore();
        paint.setColor(Color.BLACK);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(3 * density);
        canvas.drawRect(window, paint);
        paint.setColor(ACCENT);
        paint.setStrokeWidth(density);
        canvas.drawRect(window, paint);
        if ((edge & (LEFT | RIGHT)) != 0) {
            canvas.drawLine(centerX, top, centerX, top + side, paint);
        }
        if ((edge & (TOP | BOTTOM)) != 0) {
            canvas.drawLine(left, centerY, left + side, centerY, paint);
        }
    }

    private static RectF magnify(RectF frame, float focusX, float focusY, float x, float y, float scale) {
        return new RectF(x + (frame.left - focusX) * scale, y + (frame.top - focusY) * scale,
                x + (frame.right - focusX) * scale, y + (frame.bottom - focusY) * scale);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (showResult || scale <= 0) {
            return false;
        }
        float x = event.getX();
        float y = event.getY();
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN -> {
                dragMode = selectingArea ? (imageFrame.contains(x, y) ? DRAW : 0) : hit(x, y);
                if (dragMode == 0) {
                    return false;
                }
                cornerPending = (dragMode & (LEFT | RIGHT)) != 0 && (dragMode & (TOP | BOTTOM)) != 0;
                getParent().requestDisallowInterceptTouchEvent(true);
                startX = touchX = x;
                startY = touchY = y;
                startCrop.set(crop);
                invalidate();
                return true;
            }
            case MotionEvent.ACTION_MOVE -> {
                if (dragMode == 0) return false;
                dragTo(x, y);
                return true;
            }
            case MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                boolean wasDragging = dragMode != 0;
                if (dragMode == DRAW && event.getActionMasked() == MotionEvent.ACTION_UP) dragTo(x, y);
                dragMode = 0;
                cornerPending = false;
                getParent().requestDisallowInterceptTouchEvent(false);
                invalidate();
                if (event.getActionMasked() == MotionEvent.ACTION_UP && wasDragging) {
                    performClick();
                }
                return wasDragging;
            }
            default -> {
                return dragMode != 0;
            }
        }
    }

    private int hit(float x, float y) {
        float reach = 19 * density;
        boolean nearX = x >= screenCrop.left - reach && x <= screenCrop.right + reach;
        boolean nearY = y >= screenCrop.top - reach && y <= screenCrop.bottom + reach;
        if (!nearX || !nearY) {
            return 0;
        }
        float left = Math.abs(x - screenCrop.left);
        float right = Math.abs(x - screenCrop.right);
        float top = Math.abs(y - screenCrop.top);
        float bottom = Math.abs(y - screenCrop.bottom);
        float distanceX = Math.min(left, right);
        float distanceY = Math.min(top, bottom);
        int horizontal = left <= right ? LEFT : RIGHT;
        int vertical = top <= bottom ? TOP : BOTTOM;
        float cornerReach = Math.min(8 * density, Math.min(screenCrop.width(), screenCrop.height()) / 4f);
        if (distanceX <= cornerReach && distanceY <= cornerReach) return horizontal | vertical;
        if (distanceX <= reach && distanceX <= distanceY) return horizontal;
        if (distanceY <= reach) return vertical;
        return MOVE;
    }

    private void dragTo(float x, float y) {
        touchX = x;
        touchY = y;
        float dx = x - startX;
        float dy = y - startY;
        if (dragMode == DRAW) {
            drawArea(dx, dy);
            return;
        }
        if (cornerPending) {
            if (Math.hypot(dx, dy) < 3 * density) return;
            if (Math.abs(dx) >= 1.6f * Math.abs(dy)) dragMode &= LEFT | RIGHT;
            else if (Math.abs(dy) >= 1.6f * Math.abs(dx)) dragMode &= TOP | BOTTOM;
            cornerPending = false;
        }
        drag(Math.round(dx / scale), Math.round(dy / scale));
    }

    private void drawArea(float dx, float dy) {
        if (Math.abs(dx) < 4 * density || Math.abs(dy) < 4 * density) return;
        int x1 = imageX(startX);
        int x2 = imageX(touchX);
        int y1 = imageY(startY);
        int y2 = imageY(touchY);
        Rect next = new Rect(Math.min(x1, x2), Math.min(y1, y2), Math.max(x1, x2), Math.max(y1, y2));
        if (!next.isEmpty()) publish(next);
    }

    private int imageX(float x) {
        return (int) clamp(viewport.left + Math.round((x - imageFrame.left) / scale), viewport.left, viewport.right);
    }

    private int imageY(float y) {
        return (int) clamp(viewport.top + Math.round((y - imageFrame.top) / scale), viewport.top, viewport.bottom);
    }

    private void drag(int dx, int dy) {
        Rect next = new Rect(startCrop);
        if (dragMode == MOVE) {
            next.offset((int) clamp(dx, viewport.left - next.left, viewport.right - next.right),
                    (int) clamp(dy, viewport.top - next.top, viewport.bottom - next.bottom));
        } else {
            if ((dragMode & LEFT) != 0) next.left = (int) clamp(next.left + dx, viewport.left, next.right - 1);
            if ((dragMode & TOP) != 0) next.top = (int) clamp(next.top + dy, viewport.top, next.bottom - 1);
            if ((dragMode & RIGHT) != 0) next.right = (int) clamp(next.right + dx, next.left + 1, viewport.right);
            if ((dragMode & BOTTOM) != 0) next.bottom = (int) clamp(next.bottom + dy, next.top + 1, viewport.bottom);
        }
        publish(next);
    }

    private void publish(Rect next) {
        if (!next.equals(crop)) {
            crop.set(next);
            listener.onCropChanged(next);
        }
        invalidate();
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }

    @Override
    public boolean performClick() {
        return super.performClick();
    }
}
