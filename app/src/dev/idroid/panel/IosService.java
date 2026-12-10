// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.os.IBinder;

/**
 * Keeps iOS alive while the app is not on the screen: a foreground service, so that Android
 * (HyperOS's freezer above all) neither freezes nor kills the app's process group, which holds
 * every iOS process, and so that iOS's sound plays on in the background. Its notification's
 * action powers iOS off.
 */
public final class IosService extends Service {
    private static final String CHANNEL = "ios";
    private static final String STOP = "dev.idroid.panel.STOP";
    private static final int NOTIFICATION = 2;
    private AudioLink sound;

    static void start(Context c) {
        c.startForegroundService(new Intent(c, IosService.class));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && STOP.equals(intent.getAction())) {
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            new Thread(Kernel::shutdown, "shutdown").start();
            return START_NOT_STICKY;
        }
        startForeground(NOTIFICATION, notification());
        if (sound == null) {
            sound = new AudioLink(this);
            sound.start();
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        if (sound != null) sound.stop();
        sound = null;
        super.onDestroy();
    }

    private Notification notification() {
        getSystemService(NotificationManager.class).createNotificationChannel(new NotificationChannel(CHANNEL,
                getString(R.string.ios_channel), NotificationManager.IMPORTANCE_MIN));
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, IosService.class).setAction(STOP),
                PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_launcher_monochrome)
                .setContentTitle(getString(R.string.ios_running))
                .setOngoing(true)
                .setContentIntent(open)
                .addAction(new Notification.Action.Builder(
                        Icon.createWithResource(this, R.drawable.ic_launcher_monochrome),
                        getString(R.string.ios_power_off), stop).build())
                .build();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
