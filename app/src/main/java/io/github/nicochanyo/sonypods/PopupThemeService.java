package io.github.nicochanyo.sonypods;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.widget.Toast;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Short-lived {@code dataSync} foreground service that downloads and unpacks
 * popup themes without being frozen after 5s by ColorOS HANS in background.
 */
public final class PopupThemeService extends Service {
    private static final String CHANNEL_ID = "sonypods_theme_sync";
    private static final int NOTIF_ID = 1051;

    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "SonyPods-ThemeSvc");
        t.setDaemon(false);
        return t;
    });
    private final AtomicInteger activeJobs = new AtomicInteger(0);
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final IBinder localBinder = new Binder();

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        promoteToForeground();
        if (intent == null || !ConfigStore.ACTION_APPLY_POPUP_THEME.equals(intent.getAction())) {
            if (activeJobs.get() == 0) {
                stopForegroundCompat();
                stopSelf(startId);
            }
            return START_NOT_STICKY;
        }
        final Context appCtx = getApplicationContext() != null ? getApplicationContext() : this;
        final Intent copy = new Intent(intent);
        activeJobs.incrementAndGet();
        worker.execute(() -> {
            try {
                PopupThemeManager.InstallResult res =
                        PopupThemeManager.installFromMelodyPayloadBlocking(appCtx, copy);
                String msg = res.ok
                        ? appCtx.getString(R.string.toast_popup_theme_applied, res.title)
                        : appCtx.getString(R.string.toast_popup_theme_failed, res.error);
                mainHandler.post(() -> Toast.makeText(appCtx, msg, Toast.LENGTH_SHORT).show());
            } finally {
                if (activeJobs.decrementAndGet() <= 0) {
                    activeJobs.set(0);
                    mainHandler.post(() -> {
                        if (activeJobs.get() <= 0) {
                            stopForegroundCompat();
                            stopSelf();
                        }
                    });
                }
            }
        });
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return localBinder;
    }

    @Override
    public void onDestroy() {
        worker.shutdown();
        super.onDestroy();
    }

    private void promoteToForeground() {
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationManager nm = getSystemService(NotificationManager.class);
                if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
                    NotificationChannel ch = new NotificationChannel(
                            CHANNEL_ID, "Popup Theme Sync", NotificationManager.IMPORTANCE_LOW);
                    ch.setShowBadge(false);
                    nm.createNotificationChannel(ch);
                }
            }
            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(this, CHANNEL_ID)
                    : new Notification.Builder(this);
            Notification notif = b
                    .setSmallIcon(android.R.drawable.stat_sys_download)
                    .setContentTitle(getString(R.string.app_name))
                    .setContentText("正在套用彈窗主題…")
                    .setOngoing(true)
                    .build();
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(NOTIF_ID, notif);
            }
        } catch (Throwable ignored) {
        }
    }

    private void stopForegroundCompat() {
        try {
            if (Build.VERSION.SDK_INT >= 24) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                //noinspection deprecation
                stopForeground(true);
            }
        } catch (Throwable ignored) {
        }
    }
}
