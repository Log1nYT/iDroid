// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * Setting up face recognition for iOS's lock screen: the front camera takes a few views of
 * the face while the user turns their head slowly, and keeps their numbers (FaceTemplates),
 * never a picture. The frames shown are the ones the recognizer looks at, mirrored.
 */
public final class FaceEnrollActivity extends Activity {
    private static final String TAG = "DailyFace";
    private static final int NEED = 6;
    private static final long TIME_MS = 45_000;
    private static final int REQUEST_CAMERA = 74;

    private final List<float[]> views = new ArrayList<>();
    private FaceCamera camera;
    private FaceRing ring;
    private TextView hint;
    private long until;
    private volatile boolean finished;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        float dp = getResources().getDisplayMetrics().density;
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        root.setBackgroundColor(Color.BLACK);
        root.setPadding((int) (24 * dp), (int) (56 * dp), (int) (24 * dp), (int) (32 * dp));
        TextView title = new TextView(this);
        title.setText(R.string.face_enroll_title);
        title.setTextColor(0xFFF5F5F7);
        title.setTextSize(24);
        title.setGravity(Gravity.CENTER);
        root.addView(title);
        ring = new FaceRing(this);
        LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams((int) (280 * dp), (int) (280 * dp));
        rp.topMargin = (int) (32 * dp);
        rp.bottomMargin = (int) (24 * dp);
        root.addView(ring, rp);
        hint = new TextView(this);
        hint.setText(R.string.face_enroll_hint);
        hint.setTextColor(0xFFAEAEB2);
        hint.setTextSize(16);
        hint.setGravity(Gravity.CENTER);
        root.addView(hint);
        View space = new View(this);
        root.addView(space, new LinearLayout.LayoutParams(1, 0, 1));
        TextView cancel = new TextView(this);
        cancel.setText(R.string.face_enroll_cancel);
        cancel.setTextColor(0xFF0A84FF);
        cancel.setTextSize(17);
        cancel.setPadding((int) (24 * dp), (int) (12 * dp), (int) (24 * dp), (int) (12 * dp));
        cancel.setOnClickListener(v -> finish());
        root.addView(cancel);
        setContentView(root);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (finished) return;
        if (checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{android.Manifest.permission.CAMERA}, REQUEST_CAMERA);
            return;
        }
        startCamera();
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        if (request != REQUEST_CAMERA) return;
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) startCamera();
        else hint.setText(R.string.face_enroll_no_camera);
    }

    private void startCamera() {
        if (camera != null) return;
        views.clear();
        until = SystemClock.uptimeMillis() + TIME_MS;
        camera = new FaceCamera(this, null, 150, new FaceCamera.Frames() {
            @Override
            public void frame(Bitmap upright) {
                onFrame(upright);
            }

            @Override
            public void failed(String why) {
                runOnUiThread(() -> hint.setText(getString(R.string.face_enroll_camera_failed, why)));
            }
        });
        camera.open();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (camera != null) camera.close();
        camera = null;
    }

    private void onFrame(Bitmap upright) {
        if (finished) return;
        if (SystemClock.uptimeMillis() > until) {
            runOnUiThread(() -> {
                hint.setText(R.string.face_enroll_timeout);
                ring.progress(0);
            });
            views.clear();
            until = SystemClock.uptimeMillis() + TIME_MS;
            return;
        }
        int hintId = R.string.face_enroll_hint;
        try {
            FaceModel m = FaceScan.model(this);
            Bitmap[] frame = {upright};
            FaceModel.Found f = FaceScan.find(m, frame, 0.9f);
            Bitmap shown = mirroredCrop(frame[0], f);
            if (f == null) hintId = R.string.face_enroll_no_face;
            else if (f.width() < 140) hintId = R.string.face_enroll_closer;
            else {
                float[] e = m.embed(frame[0], f);
                if (e != null && fits(e)) views.add(e);
            }
            final int h = hintId;
            final float done = Math.min(1f, views.size() / (float) NEED);
            runOnUiThread(() -> {
                ring.frame(shown);
                ring.progress(done);
                hint.setText(h);
            });
            if (views.size() >= NEED) {
                finished = true;
                boolean ok = FaceTemplates.save(this, views);
                runOnUiThread(() -> {
                    hint.setText(ok ? R.string.face_enroll_done : R.string.face_enroll_save_failed);
                    if (ok) {
                        setResult(RESULT_OK);
                        ring.postDelayed(this::finish, 1200);
                    }
                });
                if (camera != null) camera.close();
            }
        } catch (Exception | LinkageError e) {
            Log.w(TAG, "face enrollment failed", e);
            runOnUiThread(() -> hint.setText(getString(R.string.face_enroll_camera_failed, String.valueOf(e.getMessage()))));
        }
    }

    // A new view is kept if it is the same person as the first and not just the same view again.
    private boolean fits(float[] e) {
        if (views.isEmpty()) return true;
        if (FaceModel.cosine(views.get(0), e) < FaceScan.MATCH) return false;
        for (float[] v : views) if (FaceModel.cosine(v, e) > 0.93f) return false;
        return true;
    }

    // The face's square (or the frame's middle), mirrored as a selfie, for the ring.
    private static Bitmap mirroredCrop(Bitmap frame, FaceModel.Found f) {
        int w = frame.getWidth(), h = frame.getHeight();
        float cx = f != null ? (f.left + f.right) / 2 : w / 2f, cy = f != null ? (f.top + f.bottom) / 2 : h / 2f;
        float side = f != null ? Math.max(f.width(), f.bottom - f.top) * 1.6f : Math.min(w, h);
        side = Math.min(side, Math.min(w, h));
        int left = (int) Math.max(0, Math.min(w - side, cx - side / 2));
        int top = (int) Math.max(0, Math.min(h - side, cy - side / 2));
        Matrix m = new Matrix();
        m.postScale(-1, 1);
        return Bitmap.createBitmap(frame, left, top, (int) side, (int) side, m, true);
    }

    /** The camera's view in a circle, with the progress drawn around it (our own drawing). */
    private static final class FaceRing extends View {
        private final Paint track = new Paint(Paint.ANTI_ALIAS_FLAG), done = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint image = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
        private final Path clip = new Path();
        private final RectF oval = new RectF();
        private Bitmap frame;
        private float progress;

        FaceRing(Activity a) {
            super(a);
            float dp = a.getResources().getDisplayMetrics().density;
            track.setStyle(Paint.Style.STROKE);
            track.setStrokeWidth(6 * dp);
            track.setColor(0xFF3A3A3C);
            done.setStyle(Paint.Style.STROKE);
            done.setStrokeWidth(6 * dp);
            done.setStrokeCap(Paint.Cap.ROUND);
            done.setColor(0xFF30D158);
        }

        void frame(Bitmap b) {
            frame = b;
            invalidate();
        }

        void progress(float p) {
            progress = p;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas c) {
            float s = Math.min(getWidth(), getHeight()), pad = track.getStrokeWidth() * 2;
            oval.set(pad, pad, s - pad, s - pad);
            if (frame != null) {
                c.save();
                clip.reset();
                clip.addOval(oval, Path.Direction.CW);
                c.clipPath(clip);
                c.drawBitmap(frame, null, oval, image);
                c.restore();
            }
            c.drawOval(oval, track);
            c.drawArc(oval, -90, 360 * progress, false, done);
        }
    }
}
