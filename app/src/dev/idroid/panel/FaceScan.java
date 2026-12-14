// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

/**
 * One look at the user's face (FaceLock): the front camera for at most a few seconds, until
 * the face matches the enrolled one in two frames, or time runs out. The camera is off again
 * either way. Results come on the main thread.
 */
final class FaceScan {
    interface Result {
        void matched();

        /** No match in time (noFace: no face was seen at all), or the camera failed. */
        void missed(boolean noFace, String why);
    }

    static final float MATCH = 0.55f;   // cosine to an enrolled view; other people stay well under
    private static final long TIME_MS = 5000;
    private static final String TAG = "DailyFace";
    private static FaceModel model;
    private static boolean flipped;      // the camera's frames come upside down on this phone

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Context context;
    private final Result result;
    private FaceCamera camera;
    private long until;
    private int hits;
    private volatile boolean sawFace, done;

    private FaceScan(Context c, Result r) {
        context = c.getApplicationContext();
        result = r;
    }

    static FaceScan start(Context c, Result r) {
        FaceScan s = new FaceScan(c, r);
        s.until = SystemClock.uptimeMillis() + TIME_MS;
        s.camera = new FaceCamera(c, null, 120, new FaceCamera.Frames() {
            @Override
            public void frame(Bitmap upright) {
                s.onFrame(upright);
            }

            @Override
            public void failed(String why) {
                s.finish(false, false, why);
            }
        });
        s.camera.open();
        // Also when no frame comes at all (a camera that opens and shows nothing).
        s.main.postDelayed(() -> s.finish(false, !s.sawFace, "time"), TIME_MS + 1500);
        return s;
    }

    /** The model, loaded once (on the first scan's camera thread). */
    static synchronized FaceModel model(Context c) throws java.io.IOException {
        if (model == null) model = new FaceModel(c.getApplicationContext());
        return model;
    }

    /** Detects a face, trying the frame turned over too where the camera's rotation is off. */
    static synchronized FaceModel.Found find(FaceModel m, Bitmap[] frame, float minScore) {
        Bitmap f = flipped ? turned(frame[0]) : frame[0];
        FaceModel.Found found = m.detect(f, minScore);
        if (found == null) {
            Bitmap other = flipped ? frame[0] : turned(frame[0]);
            found = m.detect(other, minScore);
            if (found != null) {
                flipped = !flipped;
                f = other;
            }
        }
        frame[0] = f;
        return found;
    }

    private static Bitmap turned(Bitmap b) {
        Matrix m = new Matrix();
        m.postRotate(180);
        return Bitmap.createBitmap(b, 0, 0, b.getWidth(), b.getHeight(), m, false);
    }

    private void onFrame(Bitmap upright) {
        if (done) return;
        if (SystemClock.uptimeMillis() > until) {
            finish(false, !sawFace, "time");
            return;
        }
        try {
            FaceModel m = model(context);
            Bitmap[] frame = {upright};
            FaceModel.Found f = find(m, frame, 0.8f);
            if (f == null || f.width() < 90) { hits = 0; return; }  // no face, or too far away
            sawFace = true;
            float[] e = m.embed(frame[0], f);
            float score = e == null ? -1 : FaceTemplates.best(context, e);
            hits = score >= MATCH ? hits + 1 : 0;
            if (hits >= 2) finish(true, false, null);
        } catch (Exception | LinkageError e) {
            Log.w(TAG, "face recognition failed", e);
            finish(false, false, String.valueOf(e.getMessage()));
        }
    }

    private synchronized void finish(boolean matched, boolean noFace, String why) {
        if (done) return;
        done = true;
        Log.i(TAG, matched ? "face matched" : "no match: " + why);
        camera.close(() -> {  // the camera is free again before anything else asks for it
            if (matched) result.matched();
            else result.missed(noFace, why);
        });
    }

    /** Stops the look early: the app went away. Nothing is reported. */
    synchronized void cancel() {
        done = true;
        camera.close();
    }
}
