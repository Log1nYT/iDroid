// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.graphics.Bitmap;
import android.os.SystemClock;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;

/**
 * Setting up the face, with no screen of Android's: the front camera takes a few views of
 * the face while the user turns their head slowly, and keeps their numbers (FaceTemplates),
 * never a picture. iOS's Settings (guest/faceprefs) show the progress, through FaceLink.
 */
final class FaceEnroller {
    interface Listener {
        /** Views kept so far of need; hint: look (keep turning), noface, closer. Camera thread. */
        void step(int kept, int need, String hint);

        /** Finished: saved, or why not. Camera thread or the main thread. */
        void done(boolean ok, String why);
    }

    static final int NEED = 6;
    private static final long TIME_MS = 45_000;
    private static final String TAG = "DailyFace";

    private final Context context;
    private final Listener listener;
    private final List<float[]> views = new ArrayList<>();
    private FaceCamera camera;
    private long until;
    private volatile boolean finished;

    private FaceEnroller(Context c, Listener l) {
        context = c.getApplicationContext();
        listener = l;
    }

    static FaceEnroller start(Context c, Listener l) {
        FaceEnroller e = new FaceEnroller(c, l);
        e.until = SystemClock.uptimeMillis() + TIME_MS;
        e.camera = new FaceCamera(c, null, 150, new FaceCamera.Frames() {
            @Override
            public void frame(Bitmap upright) {
                e.onFrame(upright);
            }

            @Override
            public void failed(String why) {
                e.finish(false, "camera: " + why);
            }
        });
        e.camera.open();
        return e;
    }

    private void onFrame(Bitmap upright) {
        if (finished) return;
        if (SystemClock.uptimeMillis() > until) {
            finish(false, "time");
            return;
        }
        String hint = "look";
        try {
            FaceModel m = FaceScan.model(context);
            Bitmap[] frame = {upright};
            FaceModel.Found f = FaceScan.find(m, frame, 0.9f);
            if (f == null) hint = "noface";
            else if (f.width() < 140) hint = "closer";
            else {
                float[] e = m.embed(frame[0], f);
                if (e != null && fits(e)) views.add(e);
            }
            listener.step(views.size(), NEED, hint);
            if (views.size() >= NEED) {
                boolean ok = FaceTemplates.save(context, views);
                finish(ok, ok ? null : "save");
            }
        } catch (Exception | LinkageError e) {
            Log.w(TAG, "face enrollment failed", e);
            finish(false, String.valueOf(e.getMessage()));
        }
    }

    // A new view is kept if it is the same person as the first and not just the same view again.
    private boolean fits(float[] e) {
        if (views.isEmpty()) return true;
        if (FaceModel.cosine(views.get(0), e) < FaceScan.MATCH) return false;
        for (float[] v : views) if (FaceModel.cosine(v, e) > 0.93f) return false;
        return true;
    }

    private synchronized void finish(boolean ok, String why) {
        if (finished) return;
        finished = true;
        Log.i(TAG, ok ? "face set up" : "face setup ended: " + why);
        camera.close(() -> listener.done(ok, why));
    }

    /** Stops early (Settings let go); nothing is saved and nothing reported. */
    synchronized void cancel() {
        finished = true;
        camera.close();
    }
}
