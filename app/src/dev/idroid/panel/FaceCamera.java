// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Surface;
import android.view.WindowManager;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * The phone's front camera for face recognition (FaceScan, FaceEnrollActivity): 640x480
 * frames, turned upright for the phone's current rotation, as a 480x640 (or 640x480) bitmap
 * on the camera's own thread, at most every minGapMs. Optionally a preview surface as well.
 */
final class FaceCamera {
    interface Frames {
        /** An upright frame; called on the camera's thread. */
        void frame(Bitmap upright);

        /** The camera could not be had (in use, no permission, none in front). */
        void failed(String why);
    }

    private static final String TAG = "DailyFaceCamera";
    private static final int W = 640, H = 480;
    private final Context context;
    private final Frames frames;
    private final Surface preview;
    private final long minGapMs;
    private HandlerThread thread;
    private Handler handler;
    private CameraDevice device;
    private CameraCaptureSession session;
    private ImageReader reader;
    private volatile boolean busy, closed;
    private boolean opening;      // openCamera was called and no callback came yet (camera thread)
    private Runnable afterClose;  // runs on the main thread once the camera is let go
    private long last;
    private int rotation;
    private int[] argb;
    private Bitmap bitmap;

    FaceCamera(Context c, Surface preview, long minGapMs, Frames frames) {
        context = c.getApplicationContext();
        this.preview = preview;
        this.minGapMs = minGapMs;
        this.frames = frames;
    }

    /** The front camera's rotation to upright, for a display turned displayDegrees. */
    private static int uprightRotation(int sensor, int displayDegrees) {
        return (sensor + displayDegrees) % 360;
    }

    @SuppressLint("MissingPermission")
    void open() {
        if (context.checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            frames.failed("camera permission");
            return;
        }
        thread = new HandlerThread("face-camera");
        thread.start();
        handler = new Handler(thread.getLooper());
        CameraManager cm = context.getSystemService(CameraManager.class);
        try {
            String id = null;
            int sensor = 270;
            for (String c : cm.getCameraIdList()) {
                CameraCharacteristics ch = cm.getCameraCharacteristics(c);
                Integer facing = ch.get(CameraCharacteristics.LENS_FACING);
                if (facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT) {
                    id = c;
                    Integer o = ch.get(CameraCharacteristics.SENSOR_ORIENTATION);
                    if (o != null) sensor = o;
                    break;
                }
            }
            if (id == null) { frames.failed("no front camera"); return; }
            WindowManager wm = context.getSystemService(WindowManager.class);
            int r = wm != null ? wm.getDefaultDisplay().getRotation() : Surface.ROTATION_0;
            int display = r == Surface.ROTATION_90 ? 90 : r == Surface.ROTATION_180 ? 180 : r == Surface.ROTATION_270 ? 270 : 0;
            rotation = uprightRotation(sensor, display);
            reader = ImageReader.newInstance(W, H, ImageFormat.YUV_420_888, 2);
            reader.setOnImageAvailableListener(this::onImage, handler);
            opening = true;
            cm.openCamera(id, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice d) {
                    opening = false;
                    device = d;
                    if (closed) { d.close(); return; }  // onClosed lets the thread go
                    startSession();
                }

                @Override
                public void onDisconnected(CameraDevice d) {
                    opening = false;
                    device = d;
                    d.close();
                    if (!closed) frames.failed("camera taken");
                }

                @Override
                public void onError(CameraDevice d, int error) {
                    opening = false;
                    device = d;
                    d.close();
                    if (!closed) frames.failed("camera error " + error);
                }

                @Override
                public void onClosed(CameraDevice d) {
                    device = null;
                    if (closed) release();
                }
            }, handler);
        } catch (CameraAccessException | RuntimeException e) {
            Log.w(TAG, "cannot open the front camera", e);
            frames.failed(String.valueOf(e.getMessage()));
        }
    }

    @SuppressWarnings("deprecation")
    private void startSession() {
        try {
            List<Surface> targets = new ArrayList<>();
            targets.add(reader.getSurface());
            if (preview != null) targets.add(preview);
            device.createCaptureSession(targets, new CameraCaptureSession.StateCallback() {
                @Override
                public void onConfigured(CameraCaptureSession s) {
                    if (closed) { s.close(); return; }
                    session = s;
                    try {
                        CaptureRequest.Builder b = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                        for (Surface t : targets) b.addTarget(t);
                        b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
                        b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
                        s.setRepeatingRequest(b.build(), null, handler);
                    } catch (CameraAccessException | RuntimeException e) {
                        frames.failed(String.valueOf(e.getMessage()));
                    }
                }

                @Override
                public void onConfigureFailed(CameraCaptureSession s) {
                    frames.failed("camera session");
                }
            }, handler);
        } catch (CameraAccessException | RuntimeException e) {
            frames.failed(String.valueOf(e.getMessage()));
        }
    }

    private void onImage(ImageReader r) {
        Image img = r.acquireLatestImage();
        if (img == null) return;
        try {
            long now = android.os.SystemClock.uptimeMillis();
            if (busy || closed || now - last < minGapMs) return;
            last = now;
            busy = true;
            Bitmap b = upright(img);
            img.close();
            img = null;
            try {
                frames.frame(b);
            } finally {
                busy = false;
            }
        } finally {
            if (img != null) img.close();
        }
    }

    // YUV 4:2:0 to ARGB, turned upright (clockwise by `rotation`) in the same pass.
    private Bitmap upright(Image img) {
        int w = img.getWidth(), h = img.getHeight();
        boolean swap = rotation == 90 || rotation == 270;
        int ow = swap ? h : w, oh = swap ? w : h;
        if (argb == null || argb.length != ow * oh) argb = new int[ow * oh];
        if (bitmap == null || bitmap.getWidth() != ow || bitmap.getHeight() != oh)
            bitmap = Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888);
        Image.Plane[] p = img.getPlanes();
        ByteBuffer yb = p[0].getBuffer(), ub = p[1].getBuffer(), vb = p[2].getBuffer();
        int ys = p[0].getRowStride(), yp = p[0].getPixelStride();
        int us = p[1].getRowStride(), up = p[1].getPixelStride();
        int vs = p[2].getRowStride(), vp = p[2].getPixelStride();
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int Y = (yb.get(y * ys + x * yp) & 0xff) - 16;
                int U = (ub.get((y >> 1) * us + (x >> 1) * up) & 0xff) - 128;
                int V = (vb.get((y >> 1) * vs + (x >> 1) * vp) & 0xff) - 128;
                if (Y < 0) Y = 0;
                int c = 1192 * Y;
                int R = clamp((c + 1634 * V) >> 10), G = clamp((c - 833 * V - 400 * U) >> 10), B = clamp((c + 2066 * U) >> 10);
                int ox, oy;
                switch (rotation) {
                    case 90: ox = h - 1 - y; oy = x; break;
                    case 180: ox = w - 1 - x; oy = h - 1 - y; break;
                    case 270: ox = y; oy = w - 1 - x; break;
                    default: ox = x; oy = y;
                }
                argb[oy * ow + ox] = 0xff000000 | (R << 16) | (G << 8) | B;
            }
        }
        bitmap.setPixels(argb, 0, ow, 0, 0, ow, oh);
        return bitmap;
    }

    private static int clamp(int v) {
        return v < 0 ? 0 : v > 255 ? 255 : v;
    }

    void close() {
        close(null);
    }

    /**
     * Lets the camera go; then (on the main thread) runs after, once the camera is closed for
     * real, so that what comes next (the phone's own face unlock, iOS's camera) can open it.
     */
    void close(Runnable after) {
        closed = true;
        Handler h = handler;
        if (h == null) {
            if (after != null) new Handler(android.os.Looper.getMainLooper()).post(after);
            return;
        }
        h.post(() -> {
            afterClose = after;
            try {
                if (session != null) session.close();
            } catch (RuntimeException ignored) { }
            session = null;
            if (device != null) device.close();  // onClosed releases the rest
            else if (!opening) release();         // never opened, or already closed
        });
    }

    // Camera thread: the camera is closed; the reader and the thread go, and afterClose runs.
    private void release() {
        if (reader != null) reader.close();
        reader = null;
        Runnable after = afterClose;
        afterClose = null;
        if (thread != null) thread.quitSafely();
        if (after != null) new Handler(android.os.Looper.getMainLooper()).post(after);
    }
}
