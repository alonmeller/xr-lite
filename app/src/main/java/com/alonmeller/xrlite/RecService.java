package com.alonmeller.xrlite;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

/** Foreground service that keeps the app (and the recording) alive while the screen is off. */
public class RecService extends Service {
  private static final String CH = "xrlite-rec";

  @Override public int onStartCommand(Intent intent, int flags, int startId) {
    NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
    Notification.Builder b;
    if (Build.VERSION.SDK_INT >= 26) {
      if (nm != null) nm.createNotificationChannel(new NotificationChannel(CH, "XR-LITE recording", NotificationManager.IMPORTANCE_LOW));
      b = new Notification.Builder(this, CH);
    } else {
      b = new Notification.Builder(this);
    }
    Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
    PendingIntent pi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    Notification n = b.setContentTitle("XR·LITE ● REC")
        .setContentText("Recording the XR18…")
        .setSmallIcon(android.R.drawable.presence_audio_online)
        .setContentIntent(pi)
        .setOngoing(true)
        .build();
    if (Build.VERSION.SDK_INT >= 30) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
    else startForeground(1, n);
    return START_NOT_STICKY;
  }

  @Override public IBinder onBind(Intent intent) { return null; }
}
