// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.location.LocationRequest;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * iOS's location from Android's: each fix Android gives this app goes to the location daemon
 * (guest/location) over the socket it serves in the root
 * (/private/var/mobile/idroid-location.sock), and from there to every iOS app that asks.
 *
 * Light on the battery: Android's location is asked for only while iOS is on the screen, at
 * the balanced quality (Wi-Fi and cell towers every few seconds) unless the precise setting is
 * on (GPS every second), and the passive provider brings in the GPS fixes other apps ask for
 * at no cost. With iOS off the screen nothing is asked for; iOS keeps the last fix.
 */
final class LocationLink {
    private static final String TAG = "iDroid";
    private static final long RETRY_MS = 5000, BALANCED_MS = 5000, PRECISE_MS = 1000, FRESH_MS = 120_000;
    private static Handler handler;
    private static Context app;
    private static File socket;
    private static LocalSocket link;
    private static OutputStream out;
    private static LocationListener listener;
    private static boolean wanted;

    private LocationLink() { }

    /** iOS came on the screen. */
    static synchronized void resume(Context c, File root) {
        app = c.getApplicationContext();
        socket = new File(root, "private/var/mobile/idroid-location.sock");
        if (handler == null) {
            HandlerThread t = new HandlerThread("LocationLink");
            t.start();
            handler = new Handler(t.getLooper());
        }
        wanted = true;
        handler.removeCallbacksAndMessages(null);
        handler.post(LocationLink::start);
    }

    /** iOS went off the screen: Android's location is no longer asked for. */
    static synchronized void pause() {
        wanted = false;
        if (handler == null) return;
        handler.removeCallbacksAndMessages(null);
        handler.post(LocationLink::stopListening);
    }

    /** The precise setting changed: asked for again at the new quality. */
    static synchronized void settingsChanged() {
        if (handler == null || !wanted) return;
        handler.post(() -> {
            stopListening();
            start();
        });
    }

    // On the handler's thread from here on.

    private static void start() {
        if (!wanted || !Daily.iosLocation(app) || !allowed()) {
            stopListening();
            return;
        }
        if (out == null && !connect()) {
            handler.postDelayed(LocationLink::start, RETRY_MS);  // iOS is still starting
            return;
        }
        if (listener == null) listen();
    }

    private static boolean allowed() {
        return app.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                || app.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private static boolean connect() {
        if (!socket.exists()) return false;
        LocalSocket s = new LocalSocket();
        try {
            s.connect(new LocalSocketAddress(socket.getPath(), LocalSocketAddress.Namespace.FILESYSTEM));
            link = s;
            out = s.getOutputStream();
            return true;
        } catch (IOException e) {
            try { s.close(); } catch (IOException ignored) { }
            return false;
        }
    }

    private static void disconnect() {
        out = null;
        if (link != null) try { link.close(); } catch (IOException ignored) { }
        link = null;
    }

    @SuppressWarnings("MissingPermission")
    private static void listen() {
        LocationManager lm = app.getSystemService(LocationManager.class);
        if (lm == null) return;
        boolean precise = Daily.preciseLocation(app);
        listener = LocationLink::send;
        try {
            send(newest(lm));
            if (Build.VERSION.SDK_INT >= 31) {
                String provider = precise && lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ? LocationManager.GPS_PROVIDER
                        : lm.hasProvider(LocationManager.FUSED_PROVIDER) ? LocationManager.FUSED_PROVIDER : LocationManager.NETWORK_PROVIDER;
                LocationRequest r = new LocationRequest.Builder(precise ? PRECISE_MS : BALANCED_MS)
                        .setQuality(precise ? LocationRequest.QUALITY_HIGH_ACCURACY : LocationRequest.QUALITY_BALANCED_POWER_ACCURACY)
                        .setMinUpdateIntervalMillis(precise ? PRECISE_MS : BALANCED_MS / 2)
                        .build();
                if (lm.hasProvider(provider)) lm.requestLocationUpdates(provider, r, handler::post, listener);
                LocationRequest passive = new LocationRequest.Builder(LocationRequest.PASSIVE_INTERVAL).setMinUpdateIntervalMillis(1000).build();
                lm.requestLocationUpdates(LocationManager.PASSIVE_PROVIDER, passive, handler::post, listener);
            } else {
                String provider = precise ? LocationManager.GPS_PROVIDER : LocationManager.NETWORK_PROVIDER;
                if (lm.getAllProviders().contains(provider))
                    lm.requestLocationUpdates(provider, precise ? PRECISE_MS : BALANCED_MS, 0, listener, handler.getLooper());
                lm.requestLocationUpdates(LocationManager.PASSIVE_PROVIDER, 1000, 0, listener, handler.getLooper());
            }
            Log.i(TAG, "iOS location from Android: " + (precise ? "precise" : "balanced"));
        } catch (RuntimeException e) {  // a provider gone, or the permission taken back
            Log.w(TAG, "iOS location from Android", e);
            stopListening();
        }
    }

    private static void stopListening() {
        if (listener == null) return;
        LocationManager lm = app.getSystemService(LocationManager.class);
        try {
            if (lm != null) lm.removeUpdates(listener);
        } catch (RuntimeException ignored) { }
        listener = null;
    }

    /** The freshest fix Android already has, if it is recent: iOS gets a place at once. */
    @SuppressWarnings("MissingPermission")
    private static Location newest(LocationManager lm) {
        Location best = null;
        for (String p : lm.getProviders(true)) {
            Location l;
            try {
                l = lm.getLastKnownLocation(p);
            } catch (RuntimeException e) {
                continue;
            }
            if (l == null) continue;
            long age = (SystemClock.elapsedRealtimeNanos() - l.getElapsedRealtimeNanos()) / 1_000_000;
            if (age > FRESH_MS) continue;
            if (best == null || l.getElapsedRealtimeNanos() > best.getElapsedRealtimeNanos()) best = l;
        }
        return best;
    }

    private static void send(Location l) {
        if (l == null || out == null) return;
        double vacc = l.hasAltitude() && Build.VERSION.SDK_INT >= 26 && l.hasVerticalAccuracy() ? l.getVerticalAccuracyMeters() : -1;
        String line = String.format(Locale.ROOT, "IDLC1\t%.7f\t%.7f\t%.1f\t%.1f\t%.1f\t%.1f\t%.2f\t%d\n",
                l.getLatitude(), l.getLongitude(), l.hasAltitude() ? l.getAltitude() : 0.0,
                l.hasAccuracy() ? Math.max(1f, l.getAccuracy()) : 65.0, vacc,
                l.hasBearing() ? l.getBearing() : -1.0, l.hasSpeed() ? l.getSpeed() : -1.0, l.getTime());
        try {
            out.write(line.getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (IOException e) {
            // iOS restarted (a new daemon serves the socket): connected again on the next start.
            disconnect();
            stopListening();
            if (wanted) handler.postDelayed(LocationLink::start, RETRY_MS);
        }
    }
}
