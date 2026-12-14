// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Build;
import android.text.TextPaint;
import android.view.DisplayCutout;
import android.view.View;
import android.view.WindowInsets;

/**
 * What the camera look of face unlock (FaceLock) shows: a black island that grows out of the
 * front camera's hole, as the top island does (Island), with a face frame drawn here (four
 * corners, eyes and a smile; nothing of Apple's). While it looks, an arc goes round the frame;
 * a match turns the frame green with a tick and the island goes back into the hole; a miss
 * shakes it and leaves a line under the frame that says what to do. Draws nothing while idle,
 * and every touch goes through it to the cover under it.
 */
final class FaceIsland extends View {
    static final int IDLE = 0, LOOKING = 1, MATCHED = 2, MISSED = 3, NOTE = 4;
    private static final int GREEN = 0xFF34C759, RED = 0xFFFF453A;

    private final float dp;
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint words = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final RectF hole = new RectF(), shape = new RectF(), from = new RectF(), to = new RectF();
    private final Path path = new Path();
    private int state = IDLE;
    private String text;
    private float grow;          // 0: the hole's pill, 1: the state's size
    private float shake;         // sideways, in px
    private float tick;          // 0..1 the tick being drawn
    private long lookingSince;
    private ValueAnimator sizing, extra;

    FaceIsland(Context c) {
        super(c);
        dp = c.getResources().getDisplayMetrics().density;
        fill.setColor(Color.BLACK);
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeCap(Paint.Cap.ROUND);
        line.setStrokeJoin(Paint.Join.ROUND);
        line.setStrokeWidth(3.2f * dp);
        words.setColor(0xFFF5F5F7);
        words.setTextSize(13.5f * dp);
        words.setTextAlign(Paint.Align.CENTER);
        setWillNotDraw(false);
        setClickable(false);
        setFocusable(false);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    @Override
    public boolean onTouchEvent(android.view.MotionEvent e) {
        return false;  // the cover under it takes every touch
    }

    /** Shows a state; text for MISSED and NOTE (null: none). Main thread. */
    void show(int s, String t) {
        if (s == state && (t == null ? text == null : t.equals(text))) return;
        int was = state;
        state = s;
        text = t;
        if (extra != null) extra.cancel();
        shake = 0;
        tick = 0;
        if (s == IDLE) {
            size(0, 160, null);
            return;
        }
        if (s == LOOKING) lookingSince = android.os.SystemClock.uptimeMillis();
        if (was == IDLE) grow = 0;
        size(1, 380, null);
        if (s == MATCHED) {
            extra = ValueAnimator.ofFloat(0, 1).setDuration(260);
            extra.addUpdateListener(a -> { tick = (float) a.getAnimatedValue(); invalidate(); });
            extra.start();
            postDelayed(() -> { if (state == MATCHED) show(IDLE, null); }, 650);
        } else if (s == MISSED) {
            extra = ValueAnimator.ofFloat(0, 1).setDuration(420);
            extra.addUpdateListener(a -> {
                float f = a.getAnimatedFraction();
                shake = (float) (Math.sin(f * Math.PI * 6) * (1 - f) * 9 * dp);
                invalidate();
            });
            extra.start();
        }
        invalidate();
    }

    private void size(float target, long ms, Runnable after) {
        if (sizing != null) sizing.cancel();
        sizing = ValueAnimator.ofFloat(grow, target).setDuration(ms);
        sizing.setInterpolator(target > grow ? Island.SPRING : new android.view.animation.AccelerateInterpolator());
        sizing.addUpdateListener(a -> { grow = (float) a.getAnimatedValue(); invalidate(); });
        sizing.start();
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        super.onLayout(changed, l, t, r, b);
        place();
    }

    /** The front camera's hole, from the display's cutout, as Island finds it. */
    private void place() {
        int w = getWidth();
        if (w == 0) return;
        float cx = w / 2f;
        hole.set(cx - 12 * dp, 10 * dp, cx + 12 * dp, 34 * dp);
        WindowInsets insets = getRootWindowInsets();
        if (Build.VERSION.SDK_INT >= 28 && insets != null) {
            DisplayCutout cutout = insets.getDisplayCutout();
            if (cutout != null) {
                Rect best = null;
                int[] at = new int[2];
                getLocationInWindow(at);
                for (Rect b : cutout.getBoundingRects())
                    if (b.top <= at[1] + 1 && (best == null || Math.abs(b.exactCenterX() - cx) < Math.abs(best.exactCenterX() - cx)))
                        best = b;
                if (best != null && best.width() < w / 2)
                    hole.set(best.left - at[0], best.top - at[1], best.right - at[0], best.bottom - at[1]);
            }
        }
    }

    @Override
    protected void onDraw(Canvas c) {
        if (state == IDLE && grow <= 0.001f) return;
        float h0 = Math.max(hole.height() + 10 * dp, 30 * dp);
        from.set(hole.centerX() - hole.width() / 2 - 20 * dp, hole.centerY() - h0 / 2,
                hole.centerX() + hole.width() / 2 + 20 * dp, hole.centerY() + h0 / 2);
        boolean line2 = text != null && (state == MISSED || state == NOTE);
        float glyph = state == NOTE ? 0 : 64 * dp;
        float width = line2 ? Math.min(getWidth() - 24 * dp, Math.max(150 * dp, words.measureText(text) + 40 * dp)) : 120 * dp;
        float height = (state == NOTE ? 44 * dp : 22 * dp + glyph + 18 * dp) + (line2 && state != NOTE ? 26 * dp : 0);
        float top = Math.max(2 * dp, hole.top - 4 * dp);
        to.set(hole.centerX() - width / 2, top, hole.centerX() + width / 2, top + height);
        float g = Math.max(0, grow);
        shape.set(mix(from.left, to.left, g) + shake, mix(from.top, to.top, g),
                mix(from.right, to.right, g) + shake, mix(from.bottom, to.bottom, g));
        float radius = Math.min(shape.height() / 2, mix(h0 / 2, 34 * dp, g));
        c.drawRoundRect(shape, radius, radius, fill);
        float show = clamp((g - 0.55f) / 0.45f);  // the contents come once it has room
        if (show <= 0) return;
        int alpha = (int) (255 * show);
        if (state == NOTE) {
            words.setAlpha(alpha);
            c.drawText(ellipsize(text, width - 28 * dp), shape.centerX(), shape.centerY() + words.getTextSize() / 3, words);
            return;
        }
        float cx = shape.centerX(), cy = shape.top + 22 * dp + glyph / 2;
        int color = state == MATCHED ? GREEN : state == MISSED ? RED : 0xFFF5F5F7;
        line.setColor(color);
        line.setAlpha(alpha);
        frame(c, cx, cy, glyph / 2);
        if (state == LOOKING) {
            float turn = (android.os.SystemClock.uptimeMillis() - lookingSince) % 1100 / 1100f * 360;
            line.setAlpha(alpha / 2);
            float r = glyph / 2 + 7 * dp;
            c.drawArc(cx - r, cy - r, cx + r, cy + r, turn - 90, 70, false, line);
            postInvalidateOnAnimation();
        }
        if (line2) {
            words.setAlpha(alpha);
            c.drawText(ellipsize(text, width - 28 * dp), cx, shape.bottom - 16 * dp, words);
        }
    }

    // Four corners, two eyes and a smile; a tick in place of the face once matched.
    private void frame(Canvas c, float cx, float cy, float half) {
        float k = half * 0.42f;
        for (int sx = -1; sx <= 1; sx += 2)
            for (int sy = -1; sy <= 1; sy += 2) {
                float x = cx + sx * half, y = cy + sy * half;
                path.reset();
                path.moveTo(x, y - sy * k);
                path.lineTo(x, y);
                path.lineTo(x - sx * k, y);
                c.drawPath(path, line);
            }
        if (state == MATCHED) {
            path.reset();
            float t = tick;
            float ax = cx - half * 0.42f, ay = cy + half * 0.02f, bx = cx - half * 0.1f, by = cy + half * 0.32f,
                    ex = cx + half * 0.45f, ey = cy - half * 0.3f;
            path.moveTo(ax, ay);
            if (t < 0.4f) path.lineTo(mix(ax, bx, t / 0.4f), mix(ay, by, t / 0.4f));
            else {
                path.lineTo(bx, by);
                path.lineTo(mix(bx, ex, (t - 0.4f) / 0.6f), mix(by, ey, (t - 0.4f) / 0.6f));
            }
            c.drawPath(path, line);
            return;
        }
        float eye = half * 0.3f;
        c.drawLine(cx - eye, cy - half * 0.28f, cx - eye, cy - half * 0.1f, line);
        c.drawLine(cx + eye, cy - half * 0.28f, cx + eye, cy - half * 0.1f, line);
        float m = half * 0.38f;
        c.drawArc(cx - m, cy - m * 0.6f, cx + m, cy + m * 1.0f, 25, 130, false, line);
    }

    private String ellipsize(String s, float w) {
        return android.text.TextUtils.ellipsize(s, words, w, android.text.TextUtils.TruncateAt.END).toString();
    }

    private static float mix(float a, float b, float t) { return a + (b - a) * t; }

    private static float clamp(float v) { return v < 0 ? 0 : v > 1 ? 1 : v; }
}
