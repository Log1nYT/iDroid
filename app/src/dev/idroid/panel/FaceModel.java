// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;

import org.tensorflow.lite.Interpreter;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.HashMap;
import java.util.Map;

/**
 * Face recognition from the phone's camera (Daily's face unlock for iOS), on the phone only:
 * a face detector (RetinaFace, 640x640, five landmarks) finds the face, which is aligned to
 * the usual 112x112 template and turned by MobileFaceNet into 128 numbers. Two pictures of
 * the same person give close numbers (cosine near 1), of different people far ones. Both
 * models come from Qualcomm AI Hub's MobileFaceNet (Apache-2.0), run by TensorFlow Lite
 * (Apache-2.0); scripts/fetch-faceid-ml.sh fetches them for the build, as assets/faceid.
 *
 * A camera sees no depth: a photo of the face can pass where Face ID's sensor would not. So
 * this is a convenience lock, as the phone's own camera face unlock is.
 */
final class FaceModel implements AutoCloseable {
    static final int SIZE = 640;   // the detector's square input
    static final int FACE = 112;   // the recognizer's
    static final int DIM = 128;
    private static final int ANCHORS = 16800;
    // The five landmarks (eyes, nose, mouth corners) of the 112x112 template faces are aligned to.
    private static final float[] REF = {38.2946f, 51.6963f, 73.5318f, 51.5014f, 56.0252f, 71.7366f,
            41.5493f, 92.3655f, 70.7299f, 92.2041f};

    private static float[] priors;

    private final Interpreter detector, recognizer;
    private final ByteBuffer detIn = ByteBuffer.allocateDirect(SIZE * SIZE * 3 * 4).order(ByteOrder.nativeOrder());
    private final ByteBuffer recA = ByteBuffer.allocateDirect(3 * FACE * FACE * 4).order(ByteOrder.nativeOrder());
    private final ByteBuffer recB = ByteBuffer.allocateDirect(3 * FACE * FACE * 4).order(ByteOrder.nativeOrder());
    private final float[][][] boxes = new float[1][ANCHORS][4];
    private final float[][][] scores = new float[1][ANCHORS][2];
    private final float[][][] marks = new float[1][ANCHORS][10];
    private final float[][] embeddings = new float[2][DIM];
    private final int[] pixels = new int[SIZE * SIZE];
    private final int[] facePixels = new int[FACE * FACE];
    private final Bitmap face = Bitmap.createBitmap(FACE, FACE, Bitmap.Config.ARGB_8888);
    private final Canvas faceCanvas = new Canvas(face);
    private final Paint filter = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final int detBoxes, detScores, detMarks;

    /** A face found in a frame: its box and five landmarks, in the frame's pixels. */
    static final class Found {
        float score, left, top, right, bottom;
        final float[] marks = new float[10];

        float width() {
            return right - left;
        }
    }

    FaceModel(Context c) throws IOException {
        Interpreter.Options o = new Interpreter.Options().setNumThreads(2);
        detector = new Interpreter(asset(c, "faceid/face_detector.tflite"), o);
        recognizer = new Interpreter(asset(c, "faceid/face_recognizer.tflite"), o);
        int b = 0, s = 1, m = 2;
        for (int i = 0; i < detector.getOutputTensorCount(); i++) {
            String n = detector.getOutputTensor(i).name();
            if (n.contains("bbox")) b = i;
            else if (n.contains("class")) s = i;
            else if (n.contains("landmark")) m = i;
        }
        detBoxes = b;
        detScores = s;
        detMarks = m;
        if (priors == null) priors = makePriors();
    }

    private static ByteBuffer asset(Context c, String name) throws IOException {
        try (InputStream in = c.getAssets().open(name)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(4 << 20);
            byte[] buf = new byte[1 << 16];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            byte[] all = out.toByteArray();
            ByteBuffer bb = ByteBuffer.allocateDirect(all.length).order(ByteOrder.nativeOrder());
            bb.put(all).rewind();
            return bb;
        }
    }

    // RetinaFace's anchors for a 640x640 input: steps 8, 16, 32 with two sizes each.
    private static float[] makePriors() {
        float[] p = new float[ANCHORS * 4];
        int[] steps = {8, 16, 32};
        int[][] sizes = {{16, 32}, {64, 128}, {256, 512}};
        int k = 0;
        for (int l = 0; l < 3; l++) {
            int f = (SIZE + steps[l] - 1) / steps[l];
            for (int i = 0; i < f; i++)
                for (int j = 0; j < f; j++)
                    for (int m : sizes[l]) {
                        p[k++] = (j + 0.5f) * steps[l] / SIZE;
                        p[k++] = (i + 0.5f) * steps[l] / SIZE;
                        p[k++] = (float) m / SIZE;
                        p[k++] = (float) m / SIZE;
                    }
        }
        return p;
    }

    /**
     * The most likely face in an upright frame no larger than 640x640 (the rest of the
     * square is black), or null under minScore.
     */
    Found detect(Bitmap frame, float minScore) {
        int w = Math.min(frame.getWidth(), SIZE), h = Math.min(frame.getHeight(), SIZE);
        java.util.Arrays.fill(pixels, 0);
        frame.getPixels(pixels, 0, SIZE, 0, 0, w, h);
        detIn.rewind();
        FloatBuffer f = detIn.asFloatBuffer();
        for (int px : pixels) {
            f.put(((px >> 16) & 0xff) / 255f);
            f.put(((px >> 8) & 0xff) / 255f);
            f.put((px & 0xff) / 255f);
        }
        Map<Integer, Object> outs = new HashMap<>();
        outs.put(detBoxes, boxes);
        outs.put(detScores, scores);
        outs.put(detMarks, marks);
        detector.runForMultipleInputsOutputs(new Object[]{detIn}, outs);
        int best = -1;
        float bestScore = minScore;
        float[][] sc = scores[0];
        for (int i = 0; i < ANCHORS; i++)
            if (sc[i][1] > bestScore) { bestScore = sc[i][1]; best = i; }
        if (best < 0) return null;
        float px = priors[best * 4], py = priors[best * 4 + 1], pw = priors[best * 4 + 2], ph = priors[best * 4 + 3];
        float[] l = boxes[0][best];
        float cx = px + l[0] * 0.1f * pw, cy = py + l[1] * 0.1f * ph;
        float bw = pw * (float) Math.exp(l[2] * 0.2f), bh = ph * (float) Math.exp(l[3] * 0.2f);
        Found r = new Found();
        r.score = bestScore;
        r.left = (cx - bw / 2) * SIZE;
        r.top = (cy - bh / 2) * SIZE;
        r.right = (cx + bw / 2) * SIZE;
        r.bottom = (cy + bh / 2) * SIZE;
        float[] m = marks[0][best];
        for (int i = 0; i < 5; i++) {
            r.marks[2 * i] = (px + m[2 * i] * 0.1f * pw) * SIZE;
            r.marks[2 * i + 1] = (py + m[2 * i + 1] * 0.1f * ph) * SIZE;
        }
        return r;
    }

    /** The face's 128 numbers (unit length): the aligned face and its mirror image, averaged. */
    float[] embed(Bitmap frame, Found found) {
        // The similarity (scale, turn, shift) that takes the landmarks onto the template's,
        // by least squares: as complex numbers, a = sum((q-qm)·conj(p-pm)) / sum|p-pm|².
        float pmx = 0, pmy = 0, qmx = 0, qmy = 0;
        for (int i = 0; i < 5; i++) {
            pmx += found.marks[2 * i]; pmy += found.marks[2 * i + 1];
            qmx += REF[2 * i]; qmy += REF[2 * i + 1];
        }
        pmx /= 5; pmy /= 5; qmx /= 5; qmy /= 5;
        double re = 0, im = 0, norm = 0;
        for (int i = 0; i < 5; i++) {
            double px = found.marks[2 * i] - pmx, py = found.marks[2 * i + 1] - pmy;
            double qx = REF[2 * i] - qmx, qy = REF[2 * i + 1] - qmy;
            re += qx * px + qy * py;
            im += qy * px - qx * py;
            norm += px * px + py * py;
        }
        if (norm <= 0) return null;
        float ar = (float) (re / norm), ai = (float) (im / norm);
        float tx = qmx - (ar * pmx - ai * pmy), ty = qmy - (ai * pmx + ar * pmy);
        Matrix mx = new Matrix();
        mx.setValues(new float[]{ar, -ai, tx, ai, ar, ty, 0, 0, 1});
        face.eraseColor(0xff000000);
        faceCanvas.drawBitmap(frame, mx, filter);
        face.getPixels(facePixels, 0, FACE, 0, 0, FACE, FACE);
        recA.rewind();
        recB.rewind();
        FloatBuffer a = recA.asFloatBuffer(), b = recB.asFloatBuffer();
        // NCHW, 0..1, RGB; b is the mirror image
        for (int ch = 0; ch < 3; ch++) {
            int shift = 16 - 8 * ch;
            for (int y = 0; y < FACE; y++)
                for (int x = 0; x < FACE; x++) {
                    a.put(((facePixels[y * FACE + x] >> shift) & 0xff) / 255f);
                    b.put(((facePixels[y * FACE + (FACE - 1 - x)] >> shift) & 0xff) / 255f);
                }
        }
        Map<Integer, Object> outs = new HashMap<>();
        outs.put(0, embeddings);
        recognizer.runForMultipleInputsOutputs(new Object[]{recA, recB}, outs);
        float[] e = new float[DIM];
        float[] e0 = unit(embeddings[0]), e1 = unit(embeddings[1]);
        for (int i = 0; i < DIM; i++) e[i] = e0[i] + e1[i];
        return unit(e);
    }

    private static float[] unit(float[] v) {
        double n = 0;
        for (float x : v) n += x * x;
        n = Math.sqrt(n);
        float[] r = new float[v.length];
        if (n > 0) for (int i = 0; i < v.length; i++) r[i] = (float) (v[i] / n);
        return r;
    }

    static float cosine(float[] a, float[] b) {
        float s = 0;
        for (int i = 0; i < a.length; i++) s += a[i] * b[i];
        return s;
    }

    @Override
    public void close() {
        detector.close();
        recognizer.close();
    }
}
