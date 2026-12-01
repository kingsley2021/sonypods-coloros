package io.github.nicochanyo.sonypods;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

/**
 * Receives theme selection payloads from hooked OPPO Melody ({@code com.oplus.melody}),
 * downloads/imports assets in the background, updates RemotePreferences, and notifies
 * {@code com.heytap.mydevices} to refresh its local theme cache.
 */
public final class PopupThemeReceiver extends BroadcastReceiver {
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null
                || !ConfigStore.ACTION_APPLY_POPUP_THEME.equals(intent.getAction())) {
            return;
        }
        final Context appCtx = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        boolean hasLocalUri = intent.hasExtra(ConfigStore.EXTRA_THEME_LIGHT_ZIP_URI)
                || intent.hasExtra(ConfigStore.EXTRA_THEME_DARK_ZIP_URI)
                || intent.hasExtra(ConfigStore.EXTRA_THEME_LOCAL_URI)
                || intent.hasExtra(ConfigStore.EXTRA_THEME_TONE_LOCAL_URI);
        if (!hasLocalUri) {
            try {
                Intent svc = new Intent(intent);
                svc.setClass(appCtx, PopupThemeService.class);
                if (android.os.Build.VERSION.SDK_INT >= 26) {
                    appCtx.startForegroundService(svc);
                } else {
                    appCtx.startService(svc);
                }
                return;
            } catch (Throwable ignored) {
            }
        }
        final PendingResult pr = goAsync();
        final Intent copy = new Intent(intent);

        new Thread(() -> {
            try {
                PopupThemeManager.InstallResult res =
                        PopupThemeManager.installFromMelodyPayloadBlocking(appCtx, copy);
                String msg = res.ok
                        ? appCtx.getString(R.string.toast_popup_theme_applied, res.title)
                        : appCtx.getString(R.string.toast_popup_theme_failed, res.error);
                MAIN_HANDLER.post(() -> Toast.makeText(appCtx, msg, Toast.LENGTH_SHORT).show());
            } finally {
                if (pr != null) {
                    pr.finish();
                }
            }
        }, "SonyPods-ThemeRecv").start();
    }
}
