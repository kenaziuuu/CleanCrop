package com.jingcai.screenshot;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.view.View;

final class CropArtwork extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();

    CropArtwork(Context context) {
        super(context);
        setContentDescription("示意图，从原截图中裁出中间的图片");
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float scale = Math.min(getWidth() / 326f, getHeight() / 214f);
        canvas.save();
        canvas.translate((getWidth() - 326 * scale) / 2, (getHeight() - 214 * scale) / 2);
        canvas.scale(scale, scale);

        paint.setColor(0xFF2E3B37);
        for (int y = 17; y < 200; y += 12) {
            for (int x = 13; x < 322; x += 12) {
                canvas.drawCircle(x, y, 0.8f, paint);
            }
        }
        rounded(canvas, 22, 17, 127, 187, 12, 0xFF0D1213);
        outline(canvas, 22.5f, 17.5f, 126.5f, 186.5f, 12, 0xFF465651);
        rounded(canvas, 31, 27, 53, 29, 1, 0xFF596662);
        rounded(canvas, 88, 27, 117, 29, 1, 0xFF596662);
        rounded(canvas, 31, 39, 118, 47, 3, 0xFF202827);
        photo(canvas, 31, 58, 118, 139);
        rounded(canvas, 31, 151, 100, 154, 1.5f, 0xFF52615B);
        rounded(canvas, 31, 161, 77, 163, 1, 0xFF34413D);
        rounded(canvas, 31, 170, 89, 172, 1, 0xFF34413D);

        paint.setColor(0xFFB7F397);
        paint.setStrokeWidth(2.4f);
        paint.setStrokeCap(Paint.Cap.ROUND);
        corner(canvas, 30, 57, 9, 9);
        corner(canvas, 119, 57, -9, 9);
        corner(canvas, 30, 140, 9, -9);
        corner(canvas, 119, 140, -9, -9);

        paint.setColor(0xFF344940);
        canvas.drawCircle(153, 98, 15, paint);
        paint.setColor(0xFFB7F397);
        paint.setStrokeWidth(1.6f);
        canvas.drawLine(147, 98, 159, 98, paint);
        canvas.drawLine(159, 98, 155, 94, paint);
        canvas.drawLine(159, 98, 155, 102, paint);

        rounded(canvas, 180, 44, 304, 157, 10, 0xFF0D1213);
        photo(canvas, 185, 49, 299, 152);
        outline(canvas, 180.5f, 44.5f, 303.5f, 156.5f, 10, 0xFF7AB580);
        label(canvas, "原截图", 75, 207);
        label(canvas, "裁剪结果", 242, 177);
        canvas.restore();
    }

    private void photo(Canvas canvas, float left, float top, float right, float bottom) {
        canvas.save();
        canvas.clipRect(left, top, right, bottom);
        canvas.translate(left, top);
        canvas.scale((right - left) / 100, (bottom - top) / 100);
        paint.setShader(new LinearGradient(0, 0, 88, 92,
                0xFF3B8C70, 0xFF9CC99A, Shader.TileMode.CLAMP));
        canvas.drawRect(0, 0, 100, 100, paint);
        paint.setShader(null);
        paint.setColor(0xFFF6E3A8);
        canvas.drawCircle(73, 27, 10, paint);
        mountain(canvas, 0xFF3E725D, 0, 71, 34, 29, 55, 58, 72, 46, 100, 68);
        mountain(canvas, 0xFF295347, 0, 81, 23, 60, 40, 73, 66, 65, 100, 81);
        mountain(canvas, 0xFF1F3D35, 0, 92, 28, 88, 54, 92, 83, 80, 100, 85);
        canvas.restore();
    }

    private void mountain(Canvas canvas, int color, float... points) {
        path.reset();
        path.moveTo(points[0], points[1]);
        for (int i = 2; i < points.length; i += 2) {
            path.lineTo(points[i], points[i + 1]);
        }
        path.lineTo(100, 100);
        path.lineTo(0, 100);
        path.close();
        paint.setColor(color);
        canvas.drawPath(path, paint);
    }

    private void rounded(Canvas canvas, float left, float top, float right, float bottom,
                         float radius, int color) {
        paint.setColor(color);
        canvas.drawRoundRect(left, top, right, bottom, radius, radius, paint);
    }

    private void outline(Canvas canvas, float left, float top, float right, float bottom,
                         float radius, int color) {
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(1);
        rounded(canvas, left, top, right, bottom, radius, color);
        paint.setStyle(Paint.Style.FILL);
    }

    private void corner(Canvas canvas, float x, float y, float dx, float dy) {
        canvas.drawLine(x, y, x + dx, y, paint);
        canvas.drawLine(x, y, x, y + dy, paint);
    }

    private void label(Canvas canvas, String text, int x, int y) {
        paint.setColor(0xFFB1BFB7);
        paint.setTextSize(10.5f);
        paint.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        paint.setTextAlign(Paint.Align.CENTER);
        canvas.drawText(text, x, y, paint);
    }
}
