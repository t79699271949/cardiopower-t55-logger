package ru.cardiopower.logger;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

/**
 * Крошечный foreground-сервис: держит постоянное уведомление и не даёт системе выгрузить
 * процесс, пока идёт запись тренировки. Вся логика записи остаётся в MainActivity.
 */
public class KeepAliveService extends Service {

    private static final String CHANNEL = "rec";
    private static final int NOTIF_ID = 101;
    private static volatile boolean running = false;

    public static boolean isRunning() {
        return running;
    }

    public static void start(Context c, String text) {
        try {
            Intent i = new Intent(c, KeepAliveService.class);
            i.putExtra("text", text);
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
            else c.startService(i);
            running = true;
        } catch (Exception ignored) {
        }
    }

    public static void update(Context c, String text) {
        if (!running) return;
        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIF_ID, build(c, text));
        } catch (Exception ignored) {
        }
    }

    public static void stop(Context c) {
        running = false;
        try {
            c.stopService(new Intent(c, KeepAliveService.class));
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(NOTIF_ID);
        } catch (Exception ignored) {
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String text = "Запись тренировки";
        if (intent != null && intent.hasExtra("text")) {
            String t = intent.getStringExtra("text");
            if (t != null) text = t;
        }
        try {
            startForeground(NOTIF_ID, build(this, text));
            running = true;
        } catch (Exception ignored) {
        }
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private static Notification build(Context c, String text) {
        Intent open = new Intent(c, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(c, 0, open, PendingIntent.FLAG_UPDATE_CURRENT);

        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                NotificationChannel ch = new NotificationChannel(
                        CHANNEL, "Запись тренировки", NotificationManager.IMPORTANCE_LOW);
                ch.setShowBadge(false);
                ch.enableVibration(false);
                nm.createNotificationChannel(ch);
            }
            b = new Notification.Builder(c, CHANNEL);
        } else {
            b = new Notification.Builder(c);
            b.setPriority(Notification.PRIORITY_LOW);
        }

        return b.setSmallIcon(android.R.drawable.ic_menu_mylocation)
                .setContentTitle("CardioPower T55")
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(pi)
                .build();
    }
}
