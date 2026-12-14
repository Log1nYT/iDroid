// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Log;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.List;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * The enrolled face (FaceModel's numbers, a few views of it) in the app's private files,
 * encrypted with a key that never leaves the phone's Android Keystore. Nothing else of the
 * face is kept: no picture.
 */
final class FaceTemplates {
    private static final String TAG = "DailyFace";
    private static final String KEY = "daily-face-templates";
    private static final String FILE = "face-templates.bin";
    private static List<float[]> cache;

    private FaceTemplates() { }

    static synchronized boolean enrolled(Context c) {
        return !load(c).isEmpty();
    }

    static synchronized List<float[]> load(Context c) {
        if (cache != null) return cache;
        List<float[]> out = new ArrayList<>();
        File f = new File(c.getFilesDir(), FILE);
        if (f.isFile()) {
            try (DataInputStream in = new DataInputStream(new FileInputStream(f))) {
                byte[] iv = new byte[in.readInt()];
                in.readFully(iv);
                byte[] body = new byte[in.readInt()];
                in.readFully(body);
                Cipher ci = Cipher.getInstance("AES/GCM/NoPadding");
                ci.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, iv));
                DataInputStream d = new DataInputStream(new ByteArrayInputStream(ci.doFinal(body)));
                int n = d.readInt(), dim = d.readInt();
                for (int i = 0; i < n; i++) {
                    float[] v = new float[dim];
                    for (int j = 0; j < dim; j++) v[j] = d.readFloat();
                    out.add(v);
                }
            } catch (Exception e) {
                Log.w(TAG, "the enrolled face cannot be read; enroll again", e);
                out.clear();
            }
        }
        cache = out;
        return out;
    }

    static synchronized boolean save(Context c, List<float[]> faces) {
        try {
            ByteArrayOutputStream plain = new ByteArrayOutputStream();
            DataOutputStream d = new DataOutputStream(plain);
            d.writeInt(faces.size());
            d.writeInt(faces.isEmpty() ? 0 : faces.get(0).length);
            for (float[] v : faces) for (float x : v) d.writeFloat(x);
            d.flush();
            Cipher ci = Cipher.getInstance("AES/GCM/NoPadding");
            ci.init(Cipher.ENCRYPT_MODE, key());
            byte[] body = ci.doFinal(plain.toByteArray()), iv = ci.getIV();
            File tmp = new File(c.getFilesDir(), FILE + ".new");
            try (DataOutputStream out = new DataOutputStream(new FileOutputStream(tmp))) {
                out.writeInt(iv.length);
                out.write(iv);
                out.writeInt(body.length);
                out.write(body);
            }
            if (!tmp.renameTo(new File(c.getFilesDir(), FILE))) return false;
            cache = new ArrayList<>(faces);
            return true;
        } catch (Exception e) {
            Log.w(TAG, "cannot keep the enrolled face", e);
            return false;
        }
    }

    static synchronized void forget(Context c) {
        //noinspection ResultOfMethodCallIgnored
        new File(c.getFilesDir(), FILE).delete();
        cache = new ArrayList<>();
        try {
            KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
            ks.load(null);
            ks.deleteEntry(KEY);
        } catch (Exception ignored) { }
    }

    /** The best match of a face against the enrolled ones (cosine, -1 with none enrolled). */
    static float best(Context c, float[] face) {
        float best = -1;
        for (float[] t : load(c)) best = Math.max(best, FaceModel.cosine(t, face));
        return best;
    }

    private static SecretKey key() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        KeyStore.Entry e = ks.getEntry(KEY, null);
        if (e instanceof KeyStore.SecretKeyEntry) return ((KeyStore.SecretKeyEntry) e).getSecretKey();
        KeyGenerator g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        g.init(new KeyGenParameterSpec.Builder(KEY, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return g.generateKey();
    }
}
