// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.net.Uri;
import android.provider.ContactsContract;
import android.provider.Telephony;
import android.telephony.SmsManager;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The phone's SMS in iOS: the app's end of Daily SMS's link (guest/sms/link.h), a stream
 * socket at /private/var/idroid/sms.sock inside the root. It reads Android's SMS store (with
 * READ_SMS), sends through the SIM (SEND_SMS; Android files a sent message in the store itself
 * for an app that is not the default SMS app) and tells watching connections of each message
 * that arrives (SmsReceiver, RECEIVE_SMS). One line a message, fields split by tabs, as
 * link.h describes them.
 */
final class SmsLink {
    private static final String TAG = "iDroid";
    private static final List<OutputStream> watchers = new CopyOnWriteArrayList<>();
    private static final Map<String, String> names = new HashMap<>();
    private static Context app;
    private static Thread thread;

    private SmsLink() { }

    static final String[] PERMISSIONS = {
            Manifest.permission.RECEIVE_SMS, Manifest.permission.READ_SMS, Manifest.permission.SEND_SMS,
            Manifest.permission.READ_CONTACTS,
    };

    /** Listens while iOS runs and the setting is on. */
    static synchronized void start(Context c, File root) {
        if (thread != null || !Daily.iosSms(c)) return;
        app = c.getApplicationContext();
        File socket = new File(root, "private/var/idroid/sms.sock");
        thread = new Thread(() -> serve(socket), "SmsLink");
        thread.setDaemon(true);
        thread.start();
    }

    private static void serve(File socket) {
        File dir = socket.getParentFile();
        dir.mkdirs();
        dir.setReadable(true, false);
        dir.setExecutable(true, false);
        socket.delete();
        LocalSocket bound = new LocalSocket();
        LocalServerSocket server;
        try {
            bound.bind(new LocalSocketAddress(socket.getPath(), LocalSocketAddress.Namespace.FILESYSTEM));
            socket.setReadable(true, false);
            socket.setWritable(true, false);
            server = new LocalServerSocket(bound.getFileDescriptor());
        } catch (IOException e) {
            Log.w(TAG, "SMS link: cannot listen at " + socket, e);
            return;
        }
        while (true) {
            try {
                LocalSocket s = server.accept();
                Thread t = new Thread(() -> handle(s), "SmsLink-peer");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                Log.w(TAG, "SMS link: " + e.getMessage());
                try { Thread.sleep(1000); } catch (InterruptedException ie) { return; }
            }
        }
    }

    private static void handle(LocalSocket s) {
        OutputStream out = null;
        boolean watching = false;
        try {
            InputStream in = s.getInputStream();
            out = s.getOutputStream();
            String line = readLine(in);
            if (line == null) return;
            String[] f = split(line);
            switch (f[0]) {
                case "threads": write(out, threads()); break;
                case "messages": write(out, f.length > 1 ? messages(f[1]) : "end\n"); break;
                case "send": write(out, f.length > 2 ? send(f[1], f[2]) : "err\tНемає номера або тексту\n"); break;
                case "watch":
                    watching = true;
                    watchers.add(out);
                    while (in.read() >= 0) { }  // until the guest lets go
                    break;
                default: break;
            }
        } catch (IOException | RuntimeException e) {
            Log.i(TAG, "SMS link: " + e.getMessage());
        } finally {
            if (watching) watchers.remove(out);
            try { s.close(); } catch (IOException ignored) { }
        }
    }

    /** A message that just arrived (SmsReceiver): to every watching connection. */
    static void incoming(Context c, String address, String body) {
        if (watchers.isEmpty()) return;
        if (app == null) app = c.getApplicationContext();
        String thread = "";
        try {
            thread = Long.toString(Telephony.Threads.getOrCreateThreadId(app, address));
        } catch (RuntimeException ignored) { }
        String line = "new\t" + esc(thread) + "\t" + esc(address) + "\t" + esc(name(address)) + "\t" + esc(body) + "\n";
        byte[] bytes = line.getBytes(StandardCharsets.UTF_8);
        for (OutputStream o : watchers) {
            try {
                synchronized (o) { o.write(bytes); o.flush(); }
            } catch (IOException e) {
                watchers.remove(o);
            }
        }
    }

    private static boolean granted(String permission) {
        return app.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    /** The latest message of each conversation, newest first. */
    private static String threads() {
        StringBuilder b = new StringBuilder();
        if (!granted(Manifest.permission.READ_SMS)) return "end\n";
        Map<String, String[]> latest = new LinkedHashMap<>();
        try (Cursor c = app.getContentResolver().query(Telephony.Sms.CONTENT_URI,
                new String[] {Telephony.Sms.THREAD_ID, Telephony.Sms.ADDRESS, Telephony.Sms.DATE, Telephony.Sms.BODY},
                null, null, Telephony.Sms.DATE + " DESC LIMIT 3000")) {
            while (c != null && c.moveToNext() && latest.size() < 200) {
                String thread = c.getString(0);
                if (thread == null || latest.containsKey(thread)) continue;
                latest.put(thread, new String[] {thread, nz(c.getString(1)), Long.toString(c.getLong(2)), nz(c.getString(3))});
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "SMS link: cannot read the conversations", e);
        }
        for (String[] t : latest.values()) {
            String snippet = t[3].length() > 140 ? t[3].substring(0, 140) : t[3];
            b.append("t\t").append(esc(t[0])).append('\t').append(esc(t[1])).append('\t').append(esc(name(t[1])))
                    .append('\t').append(t[2]).append('\t').append(esc(snippet)).append('\n');
        }
        return b.append("end\n").toString();
    }

    /** A conversation's last 300 messages, oldest first. */
    private static String messages(String thread) {
        if (!granted(Manifest.permission.READ_SMS)) return "end\n";
        long id;
        try { id = Long.parseLong(thread); } catch (NumberFormatException e) { return "end\n"; }
        List<String> rows = new ArrayList<>();
        try (Cursor c = app.getContentResolver().query(Telephony.Sms.CONTENT_URI,
                new String[] {Telephony.Sms._ID, Telephony.Sms.TYPE, Telephony.Sms.DATE, Telephony.Sms.BODY},
                Telephony.Sms.THREAD_ID + "=?", new String[] {Long.toString(id)},
                Telephony.Sms.DATE + " DESC LIMIT 300")) {
            while (c != null && c.moveToNext()) {
                int type = c.getInt(1);
                String dir = type == Telephony.Sms.MESSAGE_TYPE_INBOX ? "1" : "2";
                rows.add("m\t" + c.getLong(0) + "\t" + dir + "\t" + c.getLong(2) + "\t" + esc(nz(c.getString(3))) + "\n");
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "SMS link: cannot read a conversation", e);
        }
        StringBuilder b = new StringBuilder();
        for (int i = rows.size() - 1; i >= 0; i--) b.append(rows.get(i));
        return b.append("end\n").toString();
    }

    @SuppressWarnings("deprecation")
    private static String send(String address, String body) {
        if (!granted(Manifest.permission.SEND_SMS)) return "err\tAndroid не дав Daily OS надсилати SMS\n";
        address = address.trim();
        if (!address.matches("[+0-9 ()*#-]{2,32}")) return "err\tНеправильний номер\n";
        try {
            SmsManager sms = android.os.Build.VERSION.SDK_INT >= 31
                    ? app.getSystemService(SmsManager.class) : SmsManager.getDefault();
            ArrayList<String> parts = sms.divideMessage(body);
            if (parts.size() > 1) sms.sendMultipartTextMessage(address, null, parts, null, null);
            else sms.sendTextMessage(address, null, body, null, null);
            Log.i(TAG, "SMS link: sent a message from iOS (" + parts.size() + " part(s))");
            return "ok\n";
        } catch (RuntimeException e) {
            Log.w(TAG, "SMS link: cannot send", e);
            return "err\t" + esc(String.valueOf(e.getMessage())) + "\n";
        }
    }

    /** The contact's name for a number, or "". */
    private static String name(String address) {
        if (address == null || address.isEmpty() || !granted(Manifest.permission.READ_CONTACTS)) return "";
        synchronized (names) {
            String known = names.get(address);
            if (known != null) return known;
        }
        String found = "";
        Uri uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(address));
        try (Cursor c = app.getContentResolver().query(uri, new String[] {ContactsContract.PhoneLookup.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) found = nz(c.getString(0));
        } catch (RuntimeException ignored) { }
        synchronized (names) {
            if (names.size() > 500) names.clear();
            names.put(address, found);
        }
        return found;
    }

    private static void write(OutputStream out, String s) throws IOException {
        out.write(s.getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static String readLine(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
        for (int ch; (ch = in.read()) >= 0; ) {
            if (ch == '\n') return b.toString("UTF-8");
            if (b.size() > 64 * 1024) return null;
            b.write(ch);
        }
        return null;
    }

    private static String[] split(String line) {
        String[] f = line.split("\t", -1);
        for (int i = 0; i < f.length; i++) f[i] = unesc(f[i]);
        return f;
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    static String esc(String s) {
        StringBuilder b = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\') b.append("\\\\");
            else if (c == '\t') b.append("\\t");
            else if (c == '\n') b.append("\\n");
            else if (c != '\r') b.append(c);
        }
        return b.toString();
    }

    static String unesc(String s) {
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char n = s.charAt(++i);
                b.append(n == 't' ? '\t' : n == 'n' ? '\n' : n);
            } else b.append(c);
        }
        return b.toString();
    }
}
