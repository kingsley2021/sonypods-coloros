package io.github.nicochanyo.sonypods;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Toast;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Translucent trampoline Activity launched from foreground OPPO Melody so Android grants
 * {@code FileProvider} read permissions cleanly and ColorOS HANS does not freeze local
 * theme extraction mid-flight.
 */
public final class PopupThemeApplyActivity extends Activity {
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "SonyPods-ThemeApply");
        t.setDaemon(false);
        return t;
    });
    private final AtomicInteger activeJobs = new AtomicInteger(0);
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        configureInvisibleWindow();
        super.onCreate(savedInstanceState);
        suppressTransitions();
        handleIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    private void configureInvisibleWindow() {
        try {
            Window w = getWindow();
            if (w == null) return;
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            w.addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                    | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS);
            WindowManager.LayoutParams lp = w.getAttributes();
            lp.width = 1;
            lp.height = 1;
            lp.x = 0;
            lp.y = 0;
            lp.gravity = Gravity.TOP | Gravity.START;
            lp.alpha = 0f;
            lp.dimAmount = 0f;
            w.setAttributes(lp);
        } catch (Throwable ignored) {
        }
    }

    private void suppressTransitions() {
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0);
                overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0);
            } else {
                overridePendingTransition(0, 0);
            }
        } catch (Throwable ignored) {
        }
    }

    private void handleIntent(Intent intent) {
        if (intent == null || !ConfigStore.ACTION_APPLY_POPUP_THEME.equals(intent.getAction())) {
            if (activeJobs.get() <= 0) {
                finishQuietly();
            }
            return;
        }
        final Context appCtx = getApplicationContext() != null ? getApplicationContext() : this;
        final Intent copy = new Intent(intent);
        activeJobs.incrementAndGet();
        worker.execute(() -> {
            String toastMsg = "";
            try {
                PopupThemeManager.InstallResult res =
                        PopupThemeManager.installFromMelodyPayloadBlocking(appCtx, copy);
                toastMsg = res.ok
                        ? appCtx.getString(R.string.toast_popup_theme_applied, res.title)
                        : appCtx.getString(R.string.toast_popup_theme_failed, res.error);
            } catch (Throwable t) {
                toastMsg = appCtx.getString(R.string.toast_popup_theme_failed, String.valueOf(t.getMessage()));
            } finally {
                final String finalMsg = toastMsg;
                mainHandler.post(() -> {
                    if (!finalMsg.isEmpty()) {
                        try {
                            Toast.makeText(appCtx, finalMsg, Toast.LENGTH_SHORT).show();
                        } catch (Throwable ignored) {
                        }
                    }
                    if (activeJobs.decrementAndGet() <= 0) {
                        activeJobs.set(0);
                        finishQuietly();
                    }
                });
            }
        });
    }

    private void finishQuietly() {
        if (!isFinishing()) {
            finish();
            suppressTransitions();
        }
    }

    @Override
    protected void onDestroy() {
        worker.shutdown();
        super.onDestroy();
    }
}
