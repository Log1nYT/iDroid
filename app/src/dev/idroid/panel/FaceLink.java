// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.net.LocalSocket;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * The face's link to iOS: a stream socket the app listens on inside the root, at
 * /private/var/idroid/face.sock, for the face set-up in iOS's Settings (guest/faceprefs). One
 * line a message, fields split by tabs.
 *
 * From iOS: "status", "enroll", "forget". To iOS: "enrolled 0|1"; for "enroll", lines of
 * "step kept need look|noface|closer" and then "done ok" or "done err why"; for "forget",
 * "ok". Settings closing the connection stops a setup that is under way.
 */
final class FaceLink {
    private static final String TAG = "DailyFace";
    private static final Handler main = new Handler(Looper.getMainLooper());
    private static Thread thread;
    private static Context app;

    private FaceLink() { }

    /** Listens while iOS runs and Face ID on iOS's lock screen is on. Main thread. */
    static synchronized void start(Context c, File root) {
        if (thread != null || !Daily.iosFaceId(c)) return;
        app = c.getApplicationContext();
        File socket = new File(root, "private/var/idroid/face.sock");
        thread = new Thread(() -> serve(socket), "FaceLink");
        thread.setDaemon(true);
        thread.start();
    }

    private static void serve(File socket) {
        GuestListener listener = new GuestListener(socket, "face link");
        while (true) {
            LocalSocket s;
            try {
                s = listener.accept();
            } catch (InterruptedException e) {
                return;
            }
            Thread t = new Thread(() -> handle(s), "FaceLink-peer");
            t.setDaemon(true);
            t.start();
        }
    }

    private static void handle(LocalSocket s) {
        try (LocalSocket c = s) {
            InputStream in = c.getInputStream();
            OutputStream out = c.getOutputStream();
            String line = readLine(in);
            if (line == null) return;
            switch (line) {
                case "status":
                    write(out, "enrolled\t" + (FaceTemplates.enrolled(app) ? 1 : 0) + "\n");
                    break;
                case "forget":
                    FaceTemplates.forget(app);
                    write(out, "ok\n");
                    break;
                case "enroll":
                    enroll(in, out);
                    break;
                default:
                    write(out, "err\tunknown\n");
            }
        } catch (IOException | RuntimeException e) {
            Log.i(TAG, "face link: " + e.getMessage());
        }
    }

    private static void enroll(InputStream in, OutputStream out) throws IOException {
        if (app.checkSelfPermission(android.Manifest.permission.CAMERA) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            write(out, "done\terr\tcamera-permission\n");
            return;
        }
        Object lock = new Object();
        boolean[] over = {false};
        FaceEnroller[] e = new FaceEnroller[1];
        main.post(() -> e[0] = FaceEnroller.start(app, new FaceEnroller.Listener() {
            @Override
            public void step(int kept, int need, String hint) {
                quiet(out, "step\t" + kept + "\t" + need + "\t" + hint + "\n");
            }

            @Override
            public void done(boolean ok, String why) {
                quiet(out, ok ? "done\tok\n" : "done\terr\t" + why + "\n");
                synchronized (lock) {
                    over[0] = true;
                    lock.notifyAll();
                }
            }
        }));
        // Until the setup ends, or Settings lets go (read returns -1): then stop it.
        Thread watch = new Thread(() -> {
            try {
                while (in.read() >= 0) { }
            } catch (IOException ignored) { }
            synchronized (lock) {
                if (!over[0]) {
                    over[0] = true;
                    main.post(() -> { if (e[0] != null) e[0].cancel(); });
                }
                lock.notifyAll();
            }
        }, "FaceLink-watch");
        watch.setDaemon(true);
        watch.start();
        synchronized (lock) {
            while (!over[0]) {
                try {
                    lock.wait();
                } catch (InterruptedException ie) {
                    return;
                }
            }
        }
    }

    private static void quiet(OutputStream out, String s) {
        try {
            write(out, s);
        } catch (IOException ignored) { }
    }

    private static void write(OutputStream out, String s) throws IOException {
        synchronized (out) {
            out.write(s.getBytes(StandardCharsets.UTF_8));
            out.flush();
        }
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder b = new StringBuilder();
        for (int ch; (ch = in.read()) >= 0; ) {
            if (ch == '\n') return b.toString();
            if (b.length() < 256) b.append((char) ch);
        }
        return b.length() > 0 ? b.toString() : null;
    }
}
