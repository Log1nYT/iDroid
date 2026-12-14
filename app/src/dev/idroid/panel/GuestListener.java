// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.util.Log;

import java.io.File;
import java.io.IOException;

/**
 * A stream socket the app listens on inside the root, for a daemon in iOS to connect to by
 * its path (CallLink, SmsLink). It keeps the bound socket referenced: once nothing referred to
 * it, its finalizer closed the descriptor the server accepts on, and every accept after that
 * failed at once (EBADF), in a loop that kept a core busy and filled the log. After an accept
 * fails it binds again, waiting longer each time (up to 10 s).
 */
final class GuestListener {
    private static final String TAG = "iDroid";
    private final File path;
    private final String what;
    private LocalSocket bound;
    private LocalServerSocket server;
    private long wait;

    GuestListener(File path, String what) {
        this.path = path;
        this.what = what;
    }

    /** The next connection, binding again first where the last accept failed. */
    LocalSocket accept() throws InterruptedException {
        while (true) {
            try {
                if (server == null) bind();
                LocalSocket s = server.accept();
                wait = 0;
                return s;
            } catch (IOException e) {
                Log.w(TAG, what + ": " + e.getMessage());
                close();
                wait = Math.min(wait == 0 ? 250 : wait * 2, 10_000);
                Thread.sleep(wait);
            }
        }
    }

    private void bind() throws IOException {
        File dir = path.getParentFile();
        dir.mkdirs();
        dir.setReadable(true, false);
        dir.setExecutable(true, false);
        path.delete();
        LocalSocket b = new LocalSocket();
        try {
            b.bind(new LocalSocketAddress(path.getPath(), LocalSocketAddress.Namespace.FILESYSTEM));
            path.setReadable(true, false);
            path.setWritable(true, false);
            server = new LocalServerSocket(b.getFileDescriptor());
            bound = b;
        } catch (IOException e) {
            try { b.close(); } catch (IOException ignored) { }
            throw e;
        }
    }

    private void close() {
        try { if (server != null) server.close(); } catch (IOException ignored) { }
        try { if (bound != null) bound.close(); } catch (IOException ignored) { }
        server = null;
        bound = null;
    }
}
