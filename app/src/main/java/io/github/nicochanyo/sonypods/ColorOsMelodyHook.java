package io.github.nicochanyo.sonypods;

import android.app.Activity;
import android.app.Application;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ComponentName;
import android.content.ContentProvider;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Hooks OPPO Melody ({@code com.oplus.melody} &amp; {@code com.oplus.melody:fg}) providers
 * and activities so connected Sony headphones integrate natively with ColorOS volume-slider
 * ANC controls, media output artwork, battery/wear queries, and PersonalDress popup themes.
 */
public final class ColorOsMelodyHook {
    private static final String SPOOF_OPPO_PRODUCT_ID = "067410"; // OPPO Enco X3 (0x067410 = 422928)
    private static final String SPOOF_OPPO_PRODUCT_COLOR = "2"; // OPPO Enco X3 retail colorway
    private static final String SYNTHETIC_SONY_MAC = "50:4E:59:00:00:01";
    private static final long SONY_DRESS_SESSION_TTL_MS = 15L * 60_000L;
    private static final String DRESS_SESSION_MARKER_FILE = "sonypods_dress_session.ts";

    private static final Uri URI_ACTIVE_DEVICE =
            Uri.parse("content://com.oplus.melody.provider.EarphoneControlProvider/melody_method_active_device");
    private static final Uri URI_NOISE_REDUCTION =
            Uri.parse("content://com.oplus.melody.provider.EarphoneControlProvider/melody_method_noise_reduction");
    private static final Uri URI_CONTROL_WEAR =
            Uri.parse("content://com.oplus.melody.provider.EarphoneControlProvider/melody_method_control_wear");

    private static volatile Context sAppContext;
    private static volatile ConfigStore.HookConfig sCfg;
    private static volatile boolean sReceiverRegistered;
    private static volatile String sSonyDressMac = "";
    private static volatile String sSonyDressName = "Sony Headphones";
    private static volatile long sSonyDressSessionUntilMs = 0L;
    private static volatile long sMarkerWallUntilMs = 0L;
    private static volatile long sMarkerLastReadMs = 0L;
    private static volatile String sAppliedSonyThemeId = "";
    private static volatile boolean sAppliedThemeInitialized = false;
    private static volatile Object sAppliedThemeLiveData;
    private static final Object LIVE_DATA_LOCK = new Object();
    private static volatile String sDownloadingThemeId = "";
    private static volatile int sDownloadingProgress = 0;
    private static volatile String sPendingThemeTitle = "";
    private static volatile WeakReference<Object> sActiveDetailFragment;
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final AtomicInteger sThemeFetchSeq = new AtomicInteger(0);
    private static final long SONY_APPLY_SUPPRESS_TTL_MS = 8_000L;
    private static volatile long sSonyApplySuppressUntilMs = 0L;
    private static final Set<Activity> sForegroundSonyActivities =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

    private ColorOsMelodyHook() {
    }

    public static void install(ClassLoader cl, ConfigStore.HookConfig cfg) {
        sCfg = cfg;

        hookApplicationContext();
        hookEarphoneControlProvider(cl);
        hookMelodyAliveProvider(cl);
        hookBatteryProvider(cl);
        hookDetailMainActivity(cl);
        hookPersonalDress(cl);

        XposedCompat.log("ColorOsMelodyHook installed in " + safeProcessName());
    }

    private static String safeProcessName() {
        try {
            String pn = Application.getProcessName();
            return pn != null ? pn : "com.oplus.melody";
        } catch (Throwable ignored) {
            return "com.oplus.melody";
        }
    }

    private static void hookApplicationContext() {
        XposedCompat.hookAllMethods(Application.class, "onCreate", new XposedCompat.XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(XposedCompat.MethodHookParam param) {
                if (param.thisObject instanceof Application) {
                    Application app = (Application) param.thisObject;
                    Context appCtx = app.getApplicationContext();
                    sAppContext = appCtx != null ? appCtx : app;
                }
            }

            @Override
            protected void afterHookedMethod(XposedCompat.MethodHookParam param) {
                if (param.thisObject instanceof Application) {
                    Application app = (Application) param.thisObject;
                    Context appCtx = app.getApplicationContext();
                    sAppContext = appCtx != null ? appCtx : app;
                    String pn = safeProcessName();
                    if ("com.oplus.melody".equals(pn) || "com.oplus.melody:fg".equals(pn)) {
                        ensureStateReceiver(sAppContext);
                    }
                }
            }
        });
    }

    private static synchronized void ensureStateReceiver(Context ctx) {
        if (sReceiverRegistered || ctx == null) {
            return;
        }
        sReceiverRegistered = true;
        IntentFilter filter = new IntentFilter(ConfigStore.ACTION_STATE_CHANGED);
        filter.addAction(ConfigStore.ACTION_OPEN_MELODY_THEME);
        filter.addAction(ConfigStore.ACTION_POPUP_THEME_UPDATED);
        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (intent == null) {
                    return;
                }
                String action = intent.getAction();
                if (ConfigStore.ACTION_OPEN_MELODY_THEME.equals(action)) {
                    if ("com.oplus.melody".equals(safeProcessName())) {
                        String mac = intent.getStringExtra(ConfigStore.EXTRA_MAC);
                        String model = intent.getStringExtra(ConfigStore.EXTRA_MODEL);
                        launchPersonalDressActivity(context, mac, model);
                    }
                    return;
                }
                if (ConfigStore.ACTION_POPUP_THEME_UPDATED.equals(action)) {
                    String confirmedId = intent.getStringExtra(ConfigStore.EXTRA_THEME_ID);
                    if (sCfg != null) {
                        sCfg.reload(true);
                    }
                    String fallbackCfgId = (sCfg != null && sCfg.popupThemeId != null) ? sCfg.popupThemeId : "";
                    String finalApplied = confirmedId != null ? confirmedId.trim() : fallbackCfgId;
                    updateAppliedSonyThemeId(finalApplied);
                    if (!finalApplied.isEmpty() && finalApplied.equals(sDownloadingThemeId)) {
                        sDownloadingThemeId = "";
                        sDownloadingProgress = 0;
                        final String appliedLabel = !sPendingThemeTitle.isEmpty() ? sPendingThemeTitle : finalApplied;
                        MAIN_HANDLER.post(() -> {
                            refreshActiveDetailFragment();
                            try {
                                Toast.makeText(context, "已套用至 SonyPods 彈窗：" + appliedLabel, Toast.LENGTH_SHORT).show();
                            } catch (Throwable ignored) {
                            }
                        });
                    } else {
                        MAIN_HANDLER.post(ColorOsMelodyHook::refreshActiveDetailFragment);
                    }
                    return;
                }
                if (!isMelodyEnabled()) {
                    return;
                }
                notifyControlObservers(context);
            }
        };
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                ctx.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                ctx.registerReceiver(receiver, filter);
            }
        } catch (Throwable t) {
            sReceiverRegistered = false;
            XposedCompat.log("ColorOsMelodyHook receiver register failed: " + t.getMessage());
        }
    }

    private static void notifyControlObservers(Context ctx) {
        if (ctx == null) return;
        try {
            ctx.getContentResolver().notifyChange(URI_ACTIVE_DEVICE, null);
            ctx.getContentResolver().notifyChange(URI_NOISE_REDUCTION, null);
            ctx.getContentResolver().notifyChange(URI_CONTROL_WEAR, null);
        } catch (Throwable ignored) {
        }
    }

    private static void hookEarphoneControlProvider(ClassLoader cl) {
        Class<?> providerCls = XposedCompat.findClassIfExists(
                "com.oplus.melody.provider.EarphoneControlProvider", cl);
        if (providerCls == null) {
            XposedCompat.log("EarphoneControlProvider not found");
            return;
        }

        XposedCompat.hookAllMethods(providerCls, "query", new XposedCompat.XC_MethodHook() {
            @Override
            protected void afterHookedMethod(XposedCompat.MethodHookParam param) {
                if (!isMelodyEnabled() || param.args == null || param.args.length < 1
                        || !(param.args[0] instanceof Uri)) {
                    return;
                }
                Object orig = param.getResult();
                if (orig instanceof Cursor && ((Cursor) orig).getCount() > 0) {
                    return;
                }
                Context ctx = resolveProviderContext(param.thisObject);
                ConfigStore.HeadsetState st = ConfigStore.readGlobalState(ctx);
                if (!st.connected || st.mac == null || st.mac.isEmpty()) {
                    return;
                }

                Uri uri = (Uri) param.args[0];
                String path = uri.getPath();
                if (path == null) {
                    return;
                }
                String reqMac = extractFirstSelectionArg(param.args);
                MatrixCursor cursor = null;

                if (path.endsWith("melody_method_active_device")) {
                    cursor = new MatrixCursor(new String[]{"name", "address"});
                    cursor.addRow(new Object[]{st.name, st.mac});
                } else if (path.endsWith("melody_method_noise_reduction")) {
                    if ((reqMac == null || reqMac.equalsIgnoreCase(st.mac)) && st.supportsNcAsm) {
                        cursor = new MatrixCursor(new String[]{"name", "address", "type", "supports"});
                        cursor.addRow(new Object[]{
                                st.name,
                                st.mac,
                                ancToMelody(st.ancMode),
                                "[5,2,1]"
                        });
                    }
                } else if (path.endsWith("melody_method_control_wear")) {
                    if (reqMac == null || reqMac.equalsIgnoreCase(st.mac)) {
                        cursor = new MatrixCursor(new String[]{"name", "address", "ear_left", "ear_right"});
                        cursor.addRow(new Object[]{st.name, st.mac, 1, 1});
                    }
                }

                if (cursor != null) {
                    if (orig instanceof Cursor) {
                        try {
                            ((Cursor) orig).close();
                        } catch (Throwable ignored) {
                        }
                    }
                    param.setResult(cursor);
                }
            }
        });

        XposedCompat.hookAllMethods(providerCls, "call", new XposedCompat.XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(XposedCompat.MethodHookParam param) {
                if (!isMelodyEnabled() || param.args == null) {
                    return;
                }
                CallArgs callArgs = extractCallArgs(param.args);
                if (callArgs == null || callArgs.method == null || callArgs.extras == null) {
                    return;
                }
                Context ctx = resolveProviderContext(param.thisObject);
                ConfigStore.HeadsetState st = ConfigStore.readGlobalState(ctx);
                if (!st.connected || st.mac == null || st.mac.isEmpty()) {
                    return;
                }
                String addr = callArgs.extras.getString("address");
                if (addr != null && !addr.isEmpty() && !addr.equalsIgnoreCase(st.mac)) {
                    return;
                }

                if ("melody_method_noise_reduction".equals(callArgs.method)) {
                    int melodyType = callArgs.extras.getInt("type", 1);
                    ConfigStore.sendCommandBroadcast(
                            ctx,
                            ConfigStore.CMD_SET_ANC,
                            st.mac,
                            melodyToAnc(melodyType),
                            st.asmLevel,
                            st.voiceFocus,
                            false);
                    param.setResult(new Bundle());
                } else if ("melody_method_enable_speech_perception".equals(callArgs.method)) {
                    boolean sw = callArgs.extras.getBoolean("switch", false);
                    ConfigStore.sendCommandBroadcast(
                            ctx,
                            ConfigStore.CMD_SET_SPEAK_TO_CHAT,
                            st.mac,
                            st.ancMode,
                            st.asmLevel,
                            st.voiceFocus,
                            sw);
                    param.setResult(new Bundle());
                } else if ("melody_method_control_wear".equals(callArgs.method)) {
                    param.setResult(new Bundle());
                }
            }
        });
    }

    private static void hookMelodyAliveProvider(ClassLoader cl) {
        Class<?> aliveCls = XposedCompat.findClassIfExists(
                "com.oplus.melody.alive.provider.MelodyAliveProvider", cl);
        if (aliveCls == null) {
            return;
        }
        XposedCompat.hookAllMethods(aliveCls, "call", new XposedCompat.XC_MethodHook() {
            @Override
            protected void afterHookedMethod(XposedCompat.MethodHookParam param) {
                if (!isMelodyEnabled() || !isArtworkEnabled() || param.args == null) {
                    return;
                }
                CallArgs callArgs = extractCallArgs(param.args);
                if (callArgs == null || !"pick_equipment_image".equals(callArgs.method)
                        || callArgs.extras == null) {
                    return;
                }
                Object orig = param.getResult();
                if (orig instanceof Bundle) {
                    String existing = ((Bundle) orig).getString("uri");
                    if (existing != null && !existing.isEmpty()) {
                        return;
                    }
                }
                String addr = callArgs.extras.getString("address");
                Context ctx = resolveProviderContext(param.thisObject);
                ConfigStore.HeadsetState st = ConfigStore.readGlobalState(ctx);

                String model = "";
                int color = -1;
                if (st.connected && addr != null && addr.equalsIgnoreCase(st.mac)) {
                    model = st.effectiveModelName();
                    color = st.colorCode;
                } else {
                    BluetoothDevice bonded = SonyDeviceDetector.findBondedSonyDeviceByMac(addr);
                    if (bonded == null) {
                        return;
                    }
                    try {
                        model = SonyDeviceDetector.normalizeModelName(bonded.getName());
                    } catch (Throwable ignored) {
                        model = "Sony";
                    }
                }

                String customUri = (sCfg != null && sCfg.customArtworkUri != null)
                        ? sCfg.customArtworkUri.trim() : "";
                Uri artUri = !customUri.isEmpty()
                        ? Uri.parse(customUri)
                        : SonyAssetProvider.buildArtworkUri(model, color);
                Bundle out = orig instanceof Bundle ? new Bundle((Bundle) orig) : new Bundle();
                out.putString("uri", artUri.toString());
                param.setResult(out);
            }
        });
    }

    private static void hookBatteryProvider(ClassLoader cl) {
        Class<?> batCls = XposedCompat.findClassIfExists(
                "com.oplus.melody.provider.BatteryProvider", cl);
        if (batCls == null) {
            return;
        }
        XposedCompat.hookAllMethods(batCls, "query", new XposedCompat.XC_MethodHook() {
            @Override
            protected void afterHookedMethod(XposedCompat.MethodHookParam param) {
                if (!isMelodyEnabled()) {
                    return;
                }
                Object orig = param.getResult();
                if (orig instanceof Cursor && ((Cursor) orig).getCount() > 0) {
                    return;
                }
                Context ctx = resolveProviderContext(param.thisObject);
                ConfigStore.HeadsetState st = ConfigStore.readGlobalState(ctx);
                if (!st.connected || st.mac == null || st.mac.isEmpty()) {
                    return;
                }
                String reqMac = extractFirstSelectionArg(param.args);
                if (reqMac != null && !reqMac.equalsIgnoreCase(st.mac)) {
                    return;
                }
                int left = st.leftBattery >= 0 ? st.leftBattery : st.singleBattery;
                int right = st.rightBattery >= 0 ? st.rightBattery : st.singleBattery;
                if (left < 0 && right < 0) {
                    return;
                }
                MatrixCursor mc = new MatrixCursor(new String[]{
                        "macAddress", "headsetLeftBattery", "headsetRightBattery"
                });
                mc.addRow(new Object[]{st.mac, left, right});
                if (orig instanceof Cursor) {
                    try {
                        ((Cursor) orig).close();
                    } catch (Throwable ignored) {
                    }
                }
                param.setResult(mc);
            }
        });
    }

    private static void hookDetailMainActivity(ClassLoader cl) {
        Class<?> detailCls = XposedCompat.findClassIfExists(
                "com.oplus.melody.ui.component.detail.DetailMainActivity", cl);
        if (detailCls == null) {
            return;
        }
        XposedCompat.hookAllMethods(detailCls, "onCreate", new XposedCompat.XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(XposedCompat.MethodHookParam param) {
                if (!(param.thisObject instanceof Activity)) {
                    return;
                }
                Activity act = (Activity) param.thisObject;
                Intent in = act.getIntent();
                if (in != null && in.getBooleanExtra("sonypods_open_dress", false)) {
                    String mac = firstNonEmpty(
                            in.getStringExtra("device_mac_info"),
                            in.getStringExtra("device_id"),
                            in.getStringExtra("address"),
                            SYNTHETIC_SONY_MAC);
                    String name = firstNonEmpty(in.getStringExtra("device_name"), "Sony Headphones");
                    launchPersonalDressActivity(act, mac, name);
                    act.finish();
                    param.setResult(null);
                }
            }

            @Override
            protected void afterHookedMethod(XposedCompat.MethodHookParam param) {
                if (!isMelodyEnabled() || !(param.thisObject instanceof Activity)) {
                    return;
                }
                Activity act = (Activity) param.thisObject;
                Intent in = act.getIntent();
                if (in == null || in.getBooleanExtra("sonypods_open_dress", false)) {
                    return;
                }
                String mac = firstNonEmpty(
                        in.getStringExtra("device_id"),
                        in.getStringExtra("address"),
                        in.getStringExtra("mac"));
                String devName = in.getStringExtra("device_name");
                ConfigStore.HeadsetState st = ConfigStore.readGlobalState(act);

                boolean matchesState = st.connected && st.mac != null && mac.equalsIgnoreCase(st.mac);
                BluetoothDevice bonded = !mac.isEmpty() ? SonyDeviceDetector.findBondedSonyDeviceByMac(mac) : null;
                boolean matchesName = SonyDeviceDetector.isSonyName(devName);
                if (!matchesState && bonded == null && !matchesName) {
                    return;
                }

                String targetMac = !mac.isEmpty() ? mac : (st.mac != null ? st.mac : "");
                if (bonded == null && !targetMac.isEmpty()) {
                    try {
                        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
                        if (adapter != null && BluetoothAdapter.checkBluetoothAddress(targetMac)) {
                            bonded = adapter.getRemoteDevice(targetMac);
                        }
                    } catch (Throwable ignored) {
                    }
                }

                Intent panel = new Intent("com.oplus.mydevices.ACTION_DEVICE_DETAILED_PANEL");
                panel.setPackage("com.heytap.mydevices");
                panel.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                if (!targetMac.isEmpty()) {
                    panel.putExtra("device_mac_info", targetMac);
                    panel.putExtra("device_id", targetMac);
                }
                if (bonded != null) {
                    panel.putExtra(BluetoothDevice.EXTRA_DEVICE, bonded);
                }
                try {
                    act.startActivity(panel);
                    act.finish();
                } catch (Throwable t) {
                    XposedCompat.log("DetailMainActivity redirect failed: " + t.getMessage());
                }
            }
        });
    }

    private static void launchPersonalDressActivity(Context ctx, String rawMac, String rawName) {
        if (ctx == null) return;
        String mac = firstNonEmpty(rawMac, SYNTHETIC_SONY_MAC).toUpperCase();
        String name = firstNonEmpty(rawName, "Sony Headphones");
        markSonyDressSession(ctx, mac, name);
        refreshAppliedThemeFromProviderAsync(ctx);
        try {
            Intent i = new Intent();
            i.setClassName("com.oplus.melody",
                    "com.oplus.melody.ui.component.detail.dress.PersonalDressActivity");
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            i.putExtra("device_mac_info", mac);
            i.putExtra("product_id", SPOOF_OPPO_PRODUCT_ID);
            i.putExtra("device_name", name);
            i.putExtra("product_color", SPOOF_OPPO_PRODUCT_COLOR);
            i.putExtra("new_dress_mark", "false");
            i.putExtra("sonypods_dress_session", true);
            ctx.startActivity(i);
            XposedCompat.log("Launched Melody PersonalDressActivity for Sony (" + mac + ")");
        } catch (Throwable t) {
            XposedCompat.log("launchPersonalDressActivity failed: " + t.getMessage());
        }
    }

    private static void markSonyDressSession(String mac, String name) {
        markSonyDressSession(sAppContext, mac, name);
    }

    private static void markSonyDressSession(Context ctx, String mac, String name) {
        if (mac != null && !mac.trim().isEmpty()) {
            sSonyDressMac = mac.trim().toUpperCase();
        }
        if (name != null && !name.trim().isEmpty()) {
            sSonyDressName = name.trim();
        }
        sSonyDressSessionUntilMs = SystemClock.elapsedRealtime() + SONY_DRESS_SESSION_TTL_MS;
        Context markerCtx = ctx != null ? ctx : sAppContext;
        persistSonyDressSessionMarker(markerCtx, System.currentTimeMillis() + SONY_DRESS_SESSION_TTL_MS);
    }

    private static void persistSonyDressSessionMarker(Context ctx, long wallUntilMs) {
        sMarkerWallUntilMs = wallUntilMs;
        sMarkerLastReadMs = SystemClock.elapsedRealtime();
        if (ctx == null) return;
        try {
            File cacheDir = ctx.getCacheDir();
            if (cacheDir == null) return;
            File marker = new File(cacheDir, DRESS_SESSION_MARKER_FILE);
            try (FileOutputStream fos = new FileOutputStream(marker, false)) {
                fos.write(String.valueOf(wallUntilMs).getBytes(StandardCharsets.UTF_8));
                fos.flush();
            }
        } catch (Throwable ignored) {
        }
    }

    private static boolean isAnySonyDressSessionActive() {
        long elapsedNow = SystemClock.elapsedRealtime();
        if (elapsedNow <= sSonyDressSessionUntilMs) {
            return true;
        }
        long wallNow = System.currentTimeMillis();
        if (wallNow <= sMarkerWallUntilMs) {
            return true;
        }
        Context ctx = sAppContext;
        if (ctx != null && elapsedNow - sMarkerLastReadMs >= 250L) {
            sMarkerLastReadMs = elapsedNow;
            try {
                File cacheDir = ctx.getCacheDir();
                if (cacheDir != null) {
                    File marker = new File(cacheDir, DRESS_SESSION_MARKER_FILE);
                    if (marker.isFile() && marker.length() > 0L && marker.length() <= 64L) {
                        byte[] buf = new byte[(int) marker.length()];
                        int n;
                        try (FileInputStream fis = new FileInputStream(marker)) {
                            n = fis.read(buf);
                        }
                        if (n > 0) {
                            long parsed = Long.parseLong(new String(buf, 0, n, StandardCharsets.UTF_8).trim());
                            sMarkerWallUntilMs = parsed;
                            return wallNow <= parsed;
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    private static boolean isSonyDressSession(String mac) {
        if (mac == null || mac.trim().isEmpty()) {
            return false;
        }
        String norm = mac.trim().toUpperCase();
        if (SYNTHETIC_SONY_MAC.equals(norm)) {
            return true;
        }
        if (norm.equals(sSonyDressMac) && SystemClock.elapsedRealtime() <= sSonyDressSessionUntilMs) {
            return true;
        }
        Context ctx = sAppContext;
        if (ctx != null) {
            ConfigStore.HeadsetState st = ConfigStore.readGlobalState(ctx);
            if (st.connected && norm.equalsIgnoreCase(st.mac)) {
                return true;
            }
        }
        return SonyDeviceDetector.findBondedSonyDeviceByMac(norm) != null;
    }

    private static void hookDressHostActivity(Class<?> actCls) {
        if (actCls == null) return;
        XposedCompat.hookAllMethods(actCls, "onCreate", new XposedCompat.XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(XposedCompat.MethodHookParam param) {
                if (!(param.thisObject instanceof Activity)) return;
                Activity act = (Activity) param.thisObject;
                Intent in = act.getIntent();
                if (in == null) return;
                String mac = in.getStringExtra("device_mac_info");
                if (in.getBooleanExtra("sonypods_dress_session", false) || isSonyDressSession(mac)) {
                    ensureStateReceiver(act.getApplicationContext());
                    String resolvedMac = firstNonEmpty(mac, SYNTHETIC_SONY_MAC);
                    in.putExtra("device_mac_info", resolvedMac);
                    String curPid = in.getStringExtra("product_id");
                    if (curPid == null || curPid.isEmpty() || "422928".equals(curPid)) {
                        in.putExtra("product_id", SPOOF_OPPO_PRODUCT_ID);
                    }
                    String curColor = in.getStringExtra("product_color");
                    if (curColor == null || curColor.isEmpty() || "0".equals(curColor)) {
                        in.putExtra("product_color", SPOOF_OPPO_PRODUCT_COLOR);
                    }
                    markSonyDressSession(act, resolvedMac, in.getStringExtra("device_name"));
                    updateAppliedSonyThemeId(resolveAuthoritativeAppliedThemeId(act));
                }
            }
        });
        XposedCompat.hookAllMethods(actCls, "onResume", new XposedCompat.XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(XposedCompat.MethodHookParam param) {
                if (!(param.thisObject instanceof Activity)) return;
                Activity act = (Activity) param.thisObject;
                Intent in = act.getIntent();
                if (in == null) return;
                String mac = in.getStringExtra("device_mac_info");
                if (in.getBooleanExtra("sonypods_dress_session", false) || isSonyDressSession(mac)) {
                    ensureStateReceiver(act.getApplicationContext());
                    markSonyDressSession(act, firstNonEmpty(mac, SYNTHETIC_SONY_MAC), in.getStringExtra("device_name"));
                    refreshAppliedThemeFromProviderAsync(act);
                    sForegroundSonyActivities.add(act);
                } else if (isIntentNonSonyMac(in)) {
                    sForegroundSonyActivities.remove(act);
                    sSonyApplySuppressUntilMs = 0L;
                }
            }
        });
        XposedCompat.hookAllMethods(actCls, "onPause", new XposedCompat.XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(XposedCompat.MethodHookParam param) {
                if (param.thisObject instanceof Activity) {
                    sForegroundSonyActivities.remove((Activity) param.thisObject);
                }
            }
        });
        XposedCompat.hookAllMethods(actCls, "onDestroy", new XposedCompat.XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(XposedCompat.MethodHookParam param) {
                if (param.thisObject instanceof Activity) {
                    sForegroundSonyActivities.remove((Activity) param.thisObject);
                }
            }
        });
        XposedCompat.hookAllMethods(actCls, "onConnectionStateChange", new XposedCompat.XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(XposedCompat.MethodHookParam param) {
                if (param.thisObject instanceof Activity
                        && SystemClock.elapsedRealtime() <= sSonyDressSessionUntilMs
                        && isSonyDressSession(sSonyDressMac)) {
                    Intent in = ((Activity) param.thisObject).getIntent();
                    if (in != null && (in.getBooleanExtra("sonypods_dress_session", false)
                            || isSonyDressSession(in.getStringExtra("device_mac_info")))) {
                        param.setResult(null);
                    }
                }
            }
        });
    }

    private static void hookPersonalDress(ClassLoader cl) {
        // 1) Track active Sony dress session and prevent auto-finish when Sony MAC has no Melody EarphoneDTO
        hookDressHostActivity(XposedCompat.findClassIfExists(
                "com.oplus.melody.ui.component.detail.dress.PersonalDressActivity", cl));
        hookDressHostActivity(XposedCompat.findClassIfExists(
                "com.oplus.melody.ui.component.detail.dress.PersonalDressSeriesDetailActivity", cl));
        hookSonyChildDressForeground(XposedCompat.findClassIfExists(
                "com.oplus.melody.ui.component.detail.dress.PersonalDressDetailActivity", cl));

        // 2) Keep CustomDressActivity alive and seeded with spoofed product_id
        Class<?> customActCls = XposedCompat.findClassIfExists(
                "com.oplus.melody.ui.component.detail.dress.custom.CustomDressActivity", cl);
        if (customActCls != null) {
            hookSonyChildDressForeground(customActCls);
            XposedCompat.hookAllMethods(customActCls, "onCreate", new XposedCompat.XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(XposedCompat.MethodHookParam param) {
                    if (!(param.thisObject instanceof Activity)) return;
                    Activity act = (Activity) param.thisObject;
                    Intent in = act.getIntent();
                    if (in != null && isSonyDressSession(in.getStringExtra("device_mac_info"))) {
                        markSonyDressSession(act, in.getStringExtra("device_mac_info"), in.getStringExtra("device_name"));
                    }
                }
            });
        }

        // 3) Intercept PersonalDressDetailFragment theme apply & tone apply
        Class<?> detailFragCls = XposedCompat.findClassIfExists(
                "com.oplus.melody.ui.component.detail.dress.PersonalDressDetailFragment", cl);
        Class<?> dressDataCls = XposedCompat.findClassIfExists(
                "com.oplus.melody.model.repository.personaldress.PersonalDressDTO$PersonalDressData", cl);
        if (detailFragCls != null && dressDataCls != null) {
            for (Method m : detailFragCls.getDeclaredMethods()) {
                Class<?>[] pTypes = m.getParameterTypes();
                if (pTypes.length != 1 || pTypes[0] != dressDataCls) {
                    continue;
                }
                String mName = m.getName();
                if ("y".equals(mName) || "z".equals(mName)) {
                    final boolean isToneOnly = "z".equals(mName);
                    XposedCompat.hookMethod(m, new XposedCompat.XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(XposedCompat.MethodHookParam param) {
                            String activeMac = resolveFragmentSessionMac(param.thisObject);
                            if (!isSonyDressSession(activeMac)) {
                                return;
                            }
                            Object dataObj = param.args[0];
                            if (dataObj == null) {
                                return;
                            }
                            Context ctx = resolveFragmentContext(param.thisObject);
                            if (ctx == null) ctx = sAppContext;
                            if (isToneOnly || isToneOnlyDressData(dataObj)) {
                                showToneNotSupportedToast(ctx);
                                param.setResult(null);
                                return;
                            }
                            handleOfficialThemeSelected(ctx, dataObj, false, param.thisObject);
                            // Skip Melody duplicate download / OPPO SPP verification; our async worker updates button honestly
                            param.setResult(null);
                        }
                    });
                }
            }
            XposedCompat.hookAllMethods(detailFragCls, "C", new XposedCompat.XC_MethodHook() {
                @Override
                protected void afterHookedMethod(XposedCompat.MethodHookParam param) {
                    if (!isSonyDressSession(resolveFragmentSessionMac(param.thisObject))) {
                        return;
                    }
                    Object dataObj = resolveDetailFragmentDataObj(param.thisObject);
                    if (isToneOnlyDressData(dataObj)) {
                        applyDetailFragmentToneUnsupportedUi(param.thisObject);
                        return;
                    }
                    setDetailApplyButtonAlpha(param.thisObject, 1f);
                    if (isDualPopupAndToneData(dataObj)) {
                        updateDetailTipText(param.thisObject,
                                "本主題包含彈跳視窗與提示音，Sony 耳機僅支援套用開蓋彈窗（不支援耳機提示音）。");
                    }
                    String downloadingId = sDownloadingThemeId;
                    String fragThemeId = resolveDetailFragmentThemeId(param.thisObject);
                    if (!downloadingId.isEmpty() && downloadingId.equals(fragThemeId)) {
                        applyDetailFragmentDownloadingUi(param.thisObject, sDownloadingProgress);
                    } else {
                        setDetailApplyButtonEnabled(param.thisObject, true);
                    }
                }
            });
        }

        // 4) Intercept applyDress (o), getAppliedDressId (c), and getAppliedDressLiveData (d) in PersonalDressRepository
        String[] repoClassNames = {
                "com.oplus.melody.model.repository.personaldress.e",
                "com.oplus.melody.model.repository.personaldress.b"
        };
        for (String clsName : repoClassNames) {
            Class<?> repoCls = XposedCompat.findClassIfExists(clsName, cl);
            if (repoCls == null) continue;
            XposedCompat.hookAllMethods(repoCls, "c", new XposedCompat.XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(XposedCompat.MethodHookParam param) {
                    if (param.args == null || param.args.length < 1 || !(param.args[0] instanceof String)) {
                        return;
                    }
                    String addr = (String) param.args[0];
                    if (!isSonyDressSession(addr)) {
                        return;
                    }
                    if (!sAppliedThemeInitialized) {
                        updateAppliedSonyThemeId(resolveAuthoritativeAppliedThemeId(sAppContext));
                    }
                    param.setResult(sAppliedSonyThemeId);
                }
            });
            XposedCompat.hookAllMethods(repoCls, "d", new XposedCompat.XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(XposedCompat.MethodHookParam param) {
                    if (param.args == null || param.args.length < 1 || !(param.args[0] instanceof String)) {
                        return;
                    }
                    String addr = (String) param.args[0];
                    if (!isSonyDressSession(addr)) {
                        return;
                    }
                    Object ld = getOrCreateAppliedThemeLiveData(cl, sAppContext);
                    if (ld != null) {
                        param.setResult(ld);
                    }
                }
            });
            XposedCompat.hookAllMethods(repoCls, "o", new XposedCompat.XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(XposedCompat.MethodHookParam param) {
                    if (param.args == null || param.args.length < 2
                            || !(param.args[0] instanceof String)
                            || !(param.args[1] instanceof String)) {
                        return;
                    }
                    String addr = (String) param.args[0];
                    String themeId = (String) param.args[1];
                    if (!isSonyDressSession(addr)) {
                        return;
                    }
                    updateAppliedSonyThemeId(themeId);
                    sSonyApplySuppressUntilMs = SystemClock.elapsedRealtime() + SONY_APPLY_SUPPRESS_TTL_MS;
                    Context ctx = sAppContext;
                    if (themeId.startsWith("popup-") && ctx != null) {
                        forwardCustomDressToSonyPods(ctx, themeId);
                    }
                    // Report apply success immediately to Melody UI without querying OPPO SPP DB
                    param.setResult(Boolean.TRUE);
                }
            });
        }

        // 5) Allow Melody HTTP requests during an active Sony dress session even if privacy statement wasn't accepted
        hookNetworkPrivacyGate(cl);
        // 6) Normalize zh-* language for CN IoT cloud and trace IoT request/response during Sony dress sessions
        hookIotDressRequest(cl);
        // 7) Suppress Melody's blank OPPO DiscoveryDialogActivity preview after applying a theme
        hookSuppressDiscoveryDialog(cl);
    }

    private static String extractIntentMac(Intent intent) {
        if (intent == null) return "";
        String[] keys = {"device_mac_info", "device_id", "address", "mac", "device_address"};
        for (String k : keys) {
            try {
                String v = intent.getStringExtra(k);
                if (v != null && !v.trim().isEmpty()) {
                    return v.trim();
                }
            } catch (Throwable ignored) {
            }
        }
        return "";
    }

    private static boolean isIntentNonSonyMac(Intent intent) {
        String mac = extractIntentMac(intent);
        return !mac.isEmpty() && !isSonyDressSession(mac);
    }

    private static void hookSonyChildDressForeground(Class<?> actCls) {
        if (actCls == null) return;
        XposedCompat.hookAllMethods(actCls, "onResume", new XposedCompat.XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(XposedCompat.MethodHookParam param) {
                if (!(param.thisObject instanceof Activity)) return;
                Activity act = (Activity) param.thisObject;
                Intent in = act.getIntent();
                if (in != null && isIntentNonSonyMac(in)) {
                    sForegroundSonyActivities.remove(act);
                    return;
                }
                boolean explicitSony = in != null && (in.getBooleanExtra("sonypods_dress_session", false)
                        || isSonyDressSession(extractIntentMac(in)));
                if (explicitSony || isAnySonyDressSessionActive()) {
                    sForegroundSonyActivities.add(act);
                }
            }
        });
        XposedCompat.hookAllMethods(actCls, "onPause", new XposedCompat.XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(XposedCompat.MethodHookParam param) {
                if (param.thisObject instanceof Activity) {
                    sForegroundSonyActivities.remove((Activity) param.thisObject);
                }
            }
        });
        XposedCompat.hookAllMethods(actCls, "onDestroy", new XposedCompat.XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(XposedCompat.MethodHookParam param) {
                if (param.thisObject instanceof Activity) {
                    sForegroundSonyActivities.remove((Activity) param.thisObject);
                }
            }
        });
    }

    private static boolean shouldSuppressDiscoveryDialog(Intent intent) {
        String mac = extractIntentMac(intent);
        if (!mac.isEmpty() && !isSonyDressSession(mac)) {
            return false;
        }
        return !sForegroundSonyActivities.isEmpty()
                || SystemClock.elapsedRealtime() <= sSonyApplySuppressUntilMs;
    }

    private static boolean isMelodyDiscoveryDialogIntent(Intent intent) {
        if (intent == null) return false;
        ComponentName cn = intent.getComponent();
        String cls = cn != null ? cn.getClassName() : "";
        String action = intent.getAction() != null ? intent.getAction() : "";
        return cls.endsWith(".DiscoveryDialogActivity")
                || cls.contains("DiscoveryDialog")
                || action.contains("DISCOVERY_DIALOG");
    }

    private static void hookSuppressDiscoveryDialog(ClassLoader cl) {
        XposedCompat.hookAllMethods(Activity.class, "startActivityForResult", new XposedCompat.XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(XposedCompat.MethodHookParam param) {
                if (param.args != null && param.args.length > 0 && param.args[0] instanceof Intent) {
                    Intent in = (Intent) param.args[0];
                    if (isMelodyDiscoveryDialogIntent(in) && shouldSuppressDiscoveryDialog(in)) {
                        XposedCompat.log("Suppressed Melody DiscoveryDialogActivity launch (Activity) during Sony dress session");
                        param.setResult(null);
                    }
                }
            }
        });
        XposedCompat.hookAllMethods(android.content.ContextWrapper.class, "startActivity", new XposedCompat.XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(XposedCompat.MethodHookParam param) {
                if (param.args != null && param.args.length > 0 && param.args[0] instanceof Intent) {
                    Intent in = (Intent) param.args[0];
                    if (isMelodyDiscoveryDialogIntent(in) && shouldSuppressDiscoveryDialog(in)) {
                        XposedCompat.log("Suppressed Melody DiscoveryDialogActivity launch (Context) during Sony dress session");
                        param.setResult(null);
                    }
                }
            }
        });
        Class<?> dlgCls = XposedCompat.findClassIfExists(
                "com.oplus.melody.app.discovery.DiscoveryDialogActivity", cl);
        if (dlgCls != null) {
            XposedCompat.hookAllMethods(dlgCls, "onCreate", new XposedCompat.XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(XposedCompat.MethodHookParam param) {
                    finishIfSonySession(param.thisObject);
                }

                @Override
                protected void afterHookedMethod(XposedCompat.MethodHookParam param) {
                    finishIfSonySession(param.thisObject);
                }

                private void finishIfSonySession(Object target) {
                    if (target instanceof Activity) {
                        Activity act = (Activity) target;
                        if (shouldSuppressDiscoveryDialog(act.getIntent()) && !act.isFinishing()) {
                            act.finish();
                            act.overridePendingTransition(0, 0);
                        }
                    }
                }
            });
        }
    }

    private static void hookNetworkPrivacyGate(ClassLoader cl) {
        final StringBuilder hooked = new StringBuilder();
        Class<?> netGateCls = XposedCompat.findClassIfExists("y8.n", cl);
        if (netGateCls != null) {
            for (Method m : netGateCls.getDeclaredMethods()) {
                if ("c".equals(m.getName())
                        && Modifier.isStatic(m.getModifiers())
                        && m.getParameterTypes().length == 0
                        && m.getReturnType() == boolean.class) {
                    XposedCompat.hookMethod(m, new XposedCompat.XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(XposedCompat.MethodHookParam param) {
                            if (isAnySonyDressSessionActive()) {
                                param.setResult(Boolean.TRUE);
                            }
                        }
                    });
                    if (hooked.length() > 0) hooked.append(", ");
                    hooked.append("y8.n.c");
                }
            }
        }
        Class<?> statementCls = XposedCompat.findClassIfExists("e9.q", cl);
        if (statementCls != null) {
            for (Method m : statementCls.getDeclaredMethods()) {
                String mName = m.getName();
                if (("j".equals(mName) || "o".equals(mName))
                        && Modifier.isStatic(m.getModifiers())
                        && m.getParameterTypes().length == 0
                        && m.getReturnType() == boolean.class) {
                    XposedCompat.hookMethod(m, new XposedCompat.XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(XposedCompat.MethodHookParam param) {
                            if (isAnySonyDressSessionActive()) {
                                param.setResult(Boolean.TRUE);
                            }
                        }
                    });
                    if (hooked.length() > 0) hooked.append(", ");
                    hooked.append("e9.q.").append(mName);
                }
            }
        }
        if (hooked.length() > 0) {
            XposedCompat.log("Hooked Melody network/privacy gate in " + safeProcessName() + ": " + hooked);
        }
    }

    @SuppressWarnings("unchecked")
    private static void hookIotDressRequest(ClassLoader cl) {
        Class<?> iotHelperCls = XposedCompat.findClassIfExists("com.oplus.melody.model.net.D", cl);
        if (iotHelperCls != null) {
            for (Method m : iotHelperCls.getDeclaredMethods()) {
                Class<?>[] p = m.getParameterTypes();
                if ("p".equals(m.getName()) && p.length == 2 && java.util.Map.class.isAssignableFrom(p[0])) {
                    XposedCompat.hookMethod(m, new XposedCompat.XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(XposedCompat.MethodHookParam param) {
                            if (!isAnySonyDressSessionActive() || param.args == null || !(param.args[0] instanceof java.util.Map)) {
                                return;
                            }
                            try {
                                java.util.Map<String, Object> map = (java.util.Map<String, Object>) param.args[0];
                                Object langObj = map.get("language");
                                if (langObj instanceof String) {
                                    String lang = (String) langObj;
                                    if (lang.startsWith("zh") && !"zh-CN".equals(lang)) {
                                        map.put("language", "zh-CN");
                                    }
                                }
                                if (sCfg != null && sCfg.debugMode) {
                                    XposedCompat.log("Melody IoT req: pid=" + map.get("productId")
                                            + " color=" + map.get("color")
                                            + " lang=" + map.get("language"));
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    });
                }
            }
        }
        Class<?> baseNetCls = XposedCompat.findClassIfExists("com.oplus.melody.model.net.n", cl);
        if (baseNetCls != null) {
            for (Method m : baseNetCls.getDeclaredMethods()) {
                Class<?>[] p = m.getParameterTypes();
                if ("o".equals(m.getName())
                        && Modifier.isStatic(m.getModifiers())
                        && p.length == 2
                        && p[0] == Class.class
                        && p[1] == String.class) {
                    XposedCompat.hookMethod(m, new XposedCompat.XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(XposedCompat.MethodHookParam param) {
                            if (sCfg == null || !sCfg.debugMode
                                    || !isAnySonyDressSessionActive()
                                    || param.args == null
                                    || !(param.args[1] instanceof String)) {
                                return;
                            }
                            String s = (String) param.args[1];
                            XposedCompat.log("Melody IoT resp cls=" + param.args[0] + " len=" + s.length()
                                    + " head=" + s.substring(0, Math.min(220, s.length())));
                        }
                    });
                }
            }
        }
    }

    private static String resolveFragmentSessionMac(Object fragment) {
        if (fragment == null) return "";
        try {
            Field vmField = fragment.getClass().getDeclaredField("a");
            vmField.setAccessible(true);
            Object vm = vmField.get(fragment);
            if (vm != null) {
                Field gField = vm.getClass().getDeclaredField("g");
                gField.setAccessible(true);
                Object macObj = gField.get(vm);
                if (macObj instanceof String && !((String) macObj).trim().isEmpty()) {
                    return ((String) macObj).trim();
                }
            }
        } catch (Throwable ignored) {
        }
        return (SystemClock.elapsedRealtime() <= sSonyDressSessionUntilMs) ? sSonyDressMac : "";
    }

    private static Context resolveFragmentContext(Object fragment) {
        if (fragment == null) return null;
        try {
            Method getCtx = fragment.getClass().getMethod("getContext");
            Object res = getCtx.invoke(fragment);
            if (res instanceof Context) {
                return (Context) res;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void refreshDetailFragmentApplyState(Object fragment) {
        if (fragment == null) return;
        try {
            Method m = fragment.getClass().getDeclaredMethod("C");
            m.setAccessible(true);
            m.invoke(fragment);
        } catch (Throwable ignored) {
        }
    }

    private static void refreshActiveDetailFragment() {
        WeakReference<Object> ref = sActiveDetailFragment;
        if (ref != null) {
            refreshDetailFragmentApplyState(ref.get());
        }
    }

    private static String queryAppliedThemeIdFromProvider(Context ctx) {
        if (ctx == null) return null;
        try (Cursor c = ctx.getContentResolver().query(
                SonyAssetProvider.buildThemeSlotUri("status"), null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String activeId = c.getString(0);
                return activeId != null ? activeId.trim() : "";
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String resolveAuthoritativeAppliedThemeId(Context ctx) {
        String fromProvider = queryAppliedThemeIdFromProvider(ctx);
        if (fromProvider != null) {
            return fromProvider;
        }
        if (sCfg != null) {
            sCfg.reload(true);
            if (sCfg.popupThemeId != null) {
                return sCfg.popupThemeId.trim();
            }
        }
        return "";
    }

    private static void pushAppliedThemeLiveData(final String value) {
        final Object ld = sAppliedThemeLiveData;
        if (ld == null) return;
        Runnable applyUi = () -> {
            try {
                Method setVal = ld.getClass().getMethod("l", Object.class);
                setVal.invoke(ld, value);
                return;
            } catch (Throwable ignored) {
            }
            try {
                Method postVal = ld.getClass().getMethod("j", Object.class);
                postVal.invoke(ld, value);
            } catch (Throwable ignored) {
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            applyUi.run();
        } else {
            MAIN_HANDLER.post(applyUi);
        }
    }

    private static void updateAppliedSonyThemeId(String newThemeId) {
        String norm = newThemeId != null ? newThemeId.trim() : "";
        sAppliedSonyThemeId = norm;
        sAppliedThemeInitialized = true;
        pushAppliedThemeLiveData(norm);
    }

    private static Object getOrCreateAppliedThemeLiveData(ClassLoader cl, Context ctx) {
        synchronized (LIVE_DATA_LOCK) {
            if (!sAppliedThemeInitialized) {
                sAppliedSonyThemeId = resolveAuthoritativeAppliedThemeId(ctx);
                sAppliedThemeInitialized = true;
            }
            if (sAppliedThemeLiveData == null) {
                try {
                    Class<?> mutCls = XposedCompat.findClassIfExists("androidx.lifecycle.w", cl);
                    if (mutCls != null) {
                        sAppliedThemeLiveData = mutCls.getDeclaredConstructor().newInstance();
                    }
                } catch (Throwable t) {
                    XposedCompat.log("Create MutableLiveData failed: " + t.getMessage());
                }
            }
            if (sAppliedThemeLiveData != null) {
                pushAppliedThemeLiveData(sAppliedSonyThemeId);
            }
            return sAppliedThemeLiveData;
        }
    }

    private static void refreshAppliedThemeFromProviderAsync(Context ctx) {
        final Context appCtx = ctx != null
                ? (ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx)
                : sAppContext;
        if (appCtx == null) return;
        new Thread(() -> {
            String fromProvider = queryAppliedThemeIdFromProvider(appCtx);
            if (fromProvider != null && (!sAppliedThemeInitialized || !fromProvider.equals(sAppliedSonyThemeId))) {
                updateAppliedSonyThemeId(fromProvider);
                MAIN_HANDLER.post(ColorOsMelodyHook::refreshActiveDetailFragment);
            }
        }, "SonyPods-ThemeSync").start();
    }

    private static Object resolveDetailFragmentDataObj(Object fragment) {
        if (fragment == null) return null;
        try {
            Field eField = fragment.getClass().getDeclaredField("E");
            eField.setAccessible(true);
            return eField.get(fragment);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String resolveDetailFragmentThemeId(Object fragment) {
        Object dataObj = resolveDetailFragmentDataObj(fragment);
        return dataObj != null ? invokeStringGetter(dataObj, "getThemeId") : "";
    }

    private static boolean isToneOnlyDressData(Object dataObj) {
        if (dataObj == null) return false;
        int materialType = invokeIntGetter(dataObj, "getMaterialType", -1);
        if (materialType == 1) {
            return true;
        }
        String animUrl = invokeStringGetter(dataObj, "getAnimUrl");
        String toneUrl = invokeStringGetter(dataObj, "getToneUrl");
        String tonePreview = invokeStringGetter(dataObj, "getTonePreviewUrl");
        return animUrl.isEmpty() && (!toneUrl.isEmpty() || !tonePreview.isEmpty());
    }

    private static boolean isDualPopupAndToneData(Object dataObj) {
        if (dataObj == null) return false;
        int materialType = invokeIntGetter(dataObj, "getMaterialType", -1);
        return materialType == 2 && !invokeStringGetter(dataObj, "getAnimUrl").isEmpty();
    }

    private static void showToneNotSupportedToast(Context ctx) {
        final Context target = ctx != null ? ctx : sAppContext;
        if (target == null) return;
        Runnable show = () -> {
            try {
                Toast.makeText(target, "Sony 耳機不支援個人化提示音，僅支援開蓋彈窗主題", Toast.LENGTH_SHORT).show();
            } catch (Throwable ignored) {
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            show.run();
        } else {
            MAIN_HANDLER.post(show);
        }
    }

    private static void updateDetailTipText(Object fragment, String tipText) {
        if (fragment == null || tipText == null) return;
        try {
            Object rootObj = fragment.getClass().getMethod("getView").invoke(fragment);
            if (!(rootObj instanceof View)) return;
            View root = (View) rootObj;
            Context ctx = root.getContext();
            int tipId = ctx.getResources().getIdentifier("tv_personal_dress_detail_tip", "id", "com.oplus.melody");
            if (tipId != 0) {
                View tipView = root.findViewById(tipId);
                if (tipView instanceof TextView) {
                    ((TextView) tipView).setText(tipText);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static void setDetailApplyButtonAlpha(Object fragment, float alpha) {
        if (fragment == null) return;
        try {
            Field uField = fragment.getClass().getDeclaredField("u");
            uField.setAccessible(true);
            Object uObj = uField.get(fragment);
            if (uObj instanceof View) {
                ((View) uObj).setAlpha(alpha);
            }
        } catch (Throwable ignored) {
        }
    }

    private static void applyDetailFragmentToneUnsupportedUi(Object fragment) {
        if (fragment == null) return;
        updateDetailTipText(fragment,
                "此項目僅包含耳機提示音，Sony 耳機暫不支援提示音適配，請選擇標有「彈跳視窗」的主題。");
        try {
            Class<?> cls = fragment.getClass();
            Field tField = cls.getDeclaredField("t");
            Field uField = cls.getDeclaredField("u");
            Field vField = cls.getDeclaredField("v");
            tField.setAccessible(true);
            uField.setAccessible(true);
            vField.setAccessible(true);
            Object tObj = tField.get(fragment);
            Object uObj = uField.get(fragment);
            Object vObj = vField.get(fragment);
            if (tObj instanceof View) ((View) tObj).setVisibility(View.GONE);
            if (vObj instanceof View) ((View) vObj).setVisibility(View.GONE);
            if (uObj instanceof View) {
                View btn = (View) uObj;
                btn.setVisibility(View.VISIBLE);
                btn.setEnabled(true);
                btn.setAlpha(0.72f);
                if (btn instanceof TextView) {
                    ((TextView) btn).setText("不支援提示音");
                }
                btn.setOnClickListener(v -> showToneNotSupportedToast(v != null ? v.getContext() : sAppContext));
            }
        } catch (Throwable ignored) {
        }
    }

    private static void setDetailApplyButtonEnabled(Object fragment, boolean enabled) {
        if (fragment == null) return;
        try {
            Field uField = fragment.getClass().getDeclaredField("u");
            uField.setAccessible(true);
            Object uObj = uField.get(fragment);
            if (uObj instanceof View) {
                ((View) uObj).setEnabled(enabled);
            }
        } catch (Throwable ignored) {
        }
    }

    private static void applyDetailFragmentDownloadingUi(Object fragment, int progressPct) {
        if (fragment == null) return;
        int clamped = Math.max(1, Math.min(99, progressPct));
        try {
            Class<?> cls = fragment.getClass();
            Field tField = cls.getDeclaredField("t");
            Field uField = cls.getDeclaredField("u");
            Field vField = cls.getDeclaredField("v");
            tField.setAccessible(true);
            uField.setAccessible(true);
            vField.setAccessible(true);
            Object tObj = tField.get(fragment);
            Object uObj = uField.get(fragment);
            Object vObj = vField.get(fragment);
            if (vObj instanceof View) {
                if (tObj instanceof View) ((View) tObj).setVisibility(View.GONE);
                if (uObj instanceof View) ((View) uObj).setVisibility(View.GONE);
                View progView = (View) vObj;
                progView.setVisibility(View.VISIBLE);
                try {
                    progView.getClass().getMethod("setState", int.class).invoke(progView, 1);
                } catch (Throwable ignored) {
                }
                try {
                    progView.getClass().getMethod("setProgress", int.class).invoke(progView, clamped);
                } catch (Throwable ignored) {
                }
                try {
                    progView.getClass().getMethod("setText", String.class).invoke(progView, clamped + "%");
                } catch (Throwable ignored) {
                }
                return;
            }
            if (tObj instanceof View) ((View) tObj).setVisibility(View.GONE);
            if (uObj instanceof TextView) {
                TextView btn = (TextView) uObj;
                btn.setVisibility(View.VISIBLE);
                btn.setEnabled(false);
                btn.setText("下載中 " + clamped + "%");
            }
        } catch (Throwable ignored) {
        }
    }

    private static boolean confirmAppliedThemeFromProvider(Context ctx, String expectedThemeId) {
        String activeId = queryAppliedThemeIdFromProvider(ctx);
        return expectedThemeId != null && !expectedThemeId.isEmpty() && expectedThemeId.equals(activeId);
    }

    private static void scheduleApplyConfirmationCheck(
            Context appCtx, String themeId, String displayLabel, int fetchId, int attempt) {
        long delayMs = attempt == 0 ? 1200L : (attempt == 1 ? 1500L : 1800L);
        MAIN_HANDLER.postDelayed(() -> {
            if (sThemeFetchSeq.get() != fetchId || !themeId.equals(sDownloadingThemeId)) {
                return;
            }
            new Thread(() -> {
                boolean confirmed = confirmAppliedThemeFromProvider(appCtx, themeId);
                MAIN_HANDLER.post(() -> {
                    if (sThemeFetchSeq.get() != fetchId || !themeId.equals(sDownloadingThemeId)) {
                        return;
                    }
                    if (confirmed) {
                        updateAppliedSonyThemeId(themeId);
                        sDownloadingThemeId = "";
                        sDownloadingProgress = 0;
                        refreshActiveDetailFragment();
                        try {
                            Toast.makeText(appCtx, "已套用至 SonyPods 彈窗：" + displayLabel, Toast.LENGTH_SHORT).show();
                        } catch (Throwable ignored) {
                        }
                    } else if (attempt < 2) {
                        scheduleApplyConfirmationCheck(appCtx, themeId, displayLabel, fetchId, attempt + 1);
                    } else {
                        sDownloadingThemeId = "";
                        sDownloadingProgress = 0;
                        refreshActiveDetailFragment();
                        try {
                            Toast.makeText(appCtx, "主題套用超時，請重試", Toast.LENGTH_SHORT).show();
                        } catch (Throwable ignored) {
                        }
                    }
                });
            }, "SonyPods-ThemeConfirm").start();
        }, delayMs);
    }

    private interface DownloadProgressListener {
        void onProgress(int pct);
    }

    private static void handleOfficialThemeSelected(Context ctx, Object dataObj, boolean toneOnly, Object detailFragment) {
        if (ctx == null || dataObj == null) return;
        final Context appCtx = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        ensureStateReceiver(appCtx);
        final String themeId = invokeStringGetter(dataObj, "getThemeId");
        final String title = extractLocalizedBundleTitle(invokeGetter(dataObj, "getTitle"));
        final String animUrl = invokeStringGetter(dataObj, "getAnimUrl");
        final String darkAnimUrl = invokeStringGetter(dataObj, "getDarkAnimUrl");
        final String cardZipUrl = invokeStringGetter(dataObj, "getCardZipUrl");
        final String previewUrl = firstNonEmpty(
                invokeStringGetter(dataObj, "getPreviewAnim"),
                invokeStringGetter(dataObj, "getPreviewDetailImgUrl"),
                invokeStringGetter(dataObj, "getPreviewListImgUrl"));
        final String toneUrl = firstNonEmpty(
                invokeStringGetter(dataObj, "getTonePreviewUrl"),
                invokeStringGetter(dataObj, "getToneUrl"));

        final String displayLabel = title.isEmpty() ? themeId : title;
        sSonyApplySuppressUntilMs = SystemClock.elapsedRealtime() + SONY_APPLY_SUPPRESS_TTL_MS;
        sActiveDetailFragment = detailFragment != null ? new WeakReference<>(detailFragment) : null;
        if (!themeId.isEmpty()) {
            sDownloadingThemeId = themeId;
            sDownloadingProgress = 5;
            sPendingThemeTitle = displayLabel;
        }
        MAIN_HANDLER.post(() -> {
            Object f = sActiveDetailFragment != null ? sActiveDetailFragment.get() : null;
            if (f != null && !themeId.isEmpty() && themeId.equals(resolveDetailFragmentThemeId(f))) {
                applyDetailFragmentDownloadingUi(f, 5);
            }
        });

        String toastMsg = toneOnly
                ? "正在同步提示音至 SonyPods…"
                : "正在下載並套用至 SonyPods 彈窗：" + displayLabel;
        try {
            Toast.makeText(appCtx, toastMsg, Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) {
        }

        final Intent apply = new Intent(ConfigStore.ACTION_APPLY_POPUP_THEME);
        apply.setPackage(ConfigStore.PKG_NAME);
        apply.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES | Intent.FLAG_RECEIVER_FOREGROUND);
        apply.putExtra(ConfigStore.EXTRA_THEME_ID, themeId);
        apply.putExtra(ConfigStore.EXTRA_THEME_TITLE, title.isEmpty() ? ("主題 #" + themeId) : title);
        apply.putExtra(ConfigStore.EXTRA_THEME_SOURCE, "melody_official");
        apply.putExtra(ConfigStore.EXTRA_THEME_ANIM_URL, animUrl);
        apply.putExtra(ConfigStore.EXTRA_THEME_DARK_ANIM_URL, darkAnimUrl);
        apply.putExtra(ConfigStore.EXTRA_THEME_CARD_ZIP_URL, cardZipUrl);
        apply.putExtra(ConfigStore.EXTRA_THEME_PREVIEW_URL, previewUrl);
        apply.putExtra(ConfigStore.EXTRA_THEME_TONE_URL, toneUrl);

        final int fetchId = sThemeFetchSeq.incrementAndGet();
        final boolean hasSeparateDark = !darkAnimUrl.isEmpty() && !darkAnimUrl.equals(animUrl);
        Thread worker = new Thread(() -> {
            File lightFile = null;
            File darkFile = null;
            File toneFile = null;
            File previewFile = null;
            final long[] lastUiUpdateMs = new long[]{0L};
            final int[] lastReportedPct = new int[]{5};
            DownloadProgressListener reportRange = pct -> {
                if (sThemeFetchSeq.get() != fetchId) return;
                long now = SystemClock.elapsedRealtime();
                if (pct - lastReportedPct[0] >= 3 || now - lastUiUpdateMs[0] >= 120L) {
                    lastReportedPct[0] = pct;
                    lastUiUpdateMs[0] = now;
                    sDownloadingProgress = pct;
                    MAIN_HANDLER.post(() -> {
                        if (sThemeFetchSeq.get() != fetchId || !themeId.equals(sDownloadingThemeId)) {
                            return;
                        }
                        Object f = sActiveDetailFragment != null ? sActiveDetailFragment.get() : null;
                        if (f != null && themeId.equals(resolveDetailFragmentThemeId(f))) {
                            applyDetailFragmentDownloadingUi(f, pct);
                        }
                    });
                }
            };

            try {
                File tmpRoot = new File(new File(appCtx.getFilesDir(), "melody-model-download"), "sonypods_tmp");
                String keepCur = "f_" + fetchId;
                String keepPrev = "f_" + (fetchId - 1);
                File[] existing = tmpRoot.listFiles();
                if (existing != null) {
                    for (File child : existing) {
                        String n = child.getName();
                        if (!keepCur.equals(n) && !keepPrev.equals(n)) {
                            deleteDirQuietly(child);
                        }
                    }
                }
                File fetchDir = new File(tmpRoot, keepCur);
                fetchDir.mkdirs();

                if (!animUrl.isEmpty()) {
                    File f = new File(fetchDir, "light.zip");
                    final int lightSpan = hasSeparateDark ? 45 : 85;
                    if (downloadUrlWithRedirects(animUrl, f, subPct -> reportRange.onProgress(5 + (subPct * lightSpan) / 100))) {
                        lightFile = f;
                    }
                }
                if (hasSeparateDark) {
                    File f = new File(fetchDir, "dark.zip");
                    if (downloadUrlWithRedirects(darkAnimUrl, f, subPct -> reportRange.onProgress(50 + (subPct * 40) / 100))) {
                        darkFile = f;
                    }
                }
                if (!toneUrl.isEmpty()) {
                    File f = new File(fetchDir, "tone." + guessExt(toneUrl, "mp3"));
                    if (downloadUrlWithRedirects(toneUrl, f, null)) {
                        toneFile = f;
                    }
                }
                if (lightFile == null && darkFile == null && !previewUrl.isEmpty()) {
                    File f = new File(fetchDir, "preview." + guessExt(previewUrl, "png"));
                    if (downloadUrlWithRedirects(previewUrl, f, null)) {
                        previewFile = f;
                    }
                }

                if (sThemeFetchSeq.get() != fetchId) {
                    deleteDirQuietly(fetchDir);
                    return;
                }

                Class<?> fpCls = Class.forName("androidx.core.content.FileProvider", false, appCtx.getClassLoader());
                Method getUri = fpCls.getMethod("getUriForFile", Context.class, String.class, File.class);
                List<Uri> grantedUris = new ArrayList<>();

                if (lightFile != null) {
                    Uri u = (Uri) getUri.invoke(null, appCtx, "com.oplus.melody.fileProvider", lightFile);
                    if (u != null) {
                        try {
                            appCtx.grantUriPermission(ConfigStore.PKG_NAME, u, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        } catch (Throwable ignored) {
                        }
                        apply.putExtra(ConfigStore.EXTRA_THEME_LIGHT_ZIP_URI, u.toString());
                        grantedUris.add(u);
                    }
                }
                if (darkFile != null) {
                    Uri u = (Uri) getUri.invoke(null, appCtx, "com.oplus.melody.fileProvider", darkFile);
                    if (u != null) {
                        try {
                            appCtx.grantUriPermission(ConfigStore.PKG_NAME, u, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        } catch (Throwable ignored) {
                        }
                        apply.putExtra(ConfigStore.EXTRA_THEME_DARK_ZIP_URI, u.toString());
                        grantedUris.add(u);
                    }
                }
                if (toneFile != null) {
                    Uri u = (Uri) getUri.invoke(null, appCtx, "com.oplus.melody.fileProvider", toneFile);
                    if (u != null) {
                        try {
                            appCtx.grantUriPermission(ConfigStore.PKG_NAME, u, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        } catch (Throwable ignored) {
                        }
                        apply.putExtra(ConfigStore.EXTRA_THEME_TONE_LOCAL_URI, u.toString());
                        grantedUris.add(u);
                    }
                }
                if (lightFile == null && darkFile == null && previewFile != null) {
                    Uri u = (Uri) getUri.invoke(null, appCtx, "com.oplus.melody.fileProvider", previewFile);
                    if (u != null) {
                        try {
                            appCtx.grantUriPermission(ConfigStore.PKG_NAME, u, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        } catch (Throwable ignored) {
                        }
                        apply.putExtra(ConfigStore.EXTRA_THEME_LOCAL_URI, u.toString());
                        grantedUris.add(u);
                    }
                }

                if (!grantedUris.isEmpty()) {
                    ClipData clip = ClipData.newRawUri("melody_theme", grantedUris.get(0));
                    for (int i = 1; i < grantedUris.size(); i++) {
                        clip.addItem(new ClipData.Item(grantedUris.get(i)));
                    }
                    apply.setClipData(clip);
                    apply.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                }
            } catch (Throwable t) {
                Throwable cause = t.getCause() != null ? t.getCause() : t;
                XposedCompat.log("Melody foreground theme fetch failed: "
                        + cause.getClass().getSimpleName() + ": " + cause.getMessage());
            }

            if (sThemeFetchSeq.get() != fetchId) {
                return;
            }

            boolean hasAsset = (lightFile != null || darkFile != null || previewFile != null
                    || (toneOnly && toneFile != null));
            if (!hasAsset) {
                if (themeId.equals(sDownloadingThemeId)) {
                    sDownloadingThemeId = "";
                    sDownloadingProgress = 0;
                }
                MAIN_HANDLER.post(() -> {
                    refreshActiveDetailFragment();
                    try {
                        Toast.makeText(appCtx, "主題下載失敗，請檢查網路後重試", Toast.LENGTH_SHORT).show();
                    } catch (Throwable ignored) {
                    }
                });
                return;
            }

            sDownloadingProgress = 95;
            MAIN_HANDLER.post(() -> {
                if (sThemeFetchSeq.get() != fetchId || !themeId.equals(sDownloadingThemeId)) {
                    return;
                }
                Object f = sActiveDetailFragment != null ? sActiveDetailFragment.get() : null;
                if (f != null && themeId.equals(resolveDetailFragmentThemeId(f))) {
                    applyDetailFragmentDownloadingUi(f, 95);
                }
            });

            try {
                dispatchThemeToSonyPods(appCtx, apply);
                scheduleApplyConfirmationCheck(appCtx, themeId, displayLabel, fetchId, 0);
                XposedCompat.log("Dispatched Melody theme to SonyPods: id=" + themeId
                        + ", title=" + title
                        + ", lightLocal=" + apply.hasExtra(ConfigStore.EXTRA_THEME_LIGHT_ZIP_URI)
                        + ", darkLocal=" + apply.hasExtra(ConfigStore.EXTRA_THEME_DARK_ZIP_URI));
            } catch (Throwable t) {
                XposedCompat.log("handleOfficialThemeSelected dispatch failed: " + t.getMessage());
            }
        }, "SonyPods-MelodyFetch-" + fetchId);
        worker.start();
    }

    private static boolean downloadUrlWithRedirects(
            String urlStr, File dst, DownloadProgressListener progressListener) {
        if (urlStr == null || urlStr.isEmpty() || dst == null) {
            return false;
        }
        String current = urlStr;
        for (int hop = 0; hop < 6; hop++) {
            HttpURLConnection conn = null;
            try {
                URL url = new URL(current);
                conn = (HttpURLConnection) url.openConnection();
                conn.setConnectTimeout(15_000);
                conn.setReadTimeout(30_000);
                conn.setInstanceFollowRedirects(false);
                conn.setRequestProperty("User-Agent", "SonyPods-ColorOS/1.0");
                int code = conn.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String loc = conn.getHeaderField("Location");
                    if (loc == null || loc.trim().isEmpty()) {
                        return false;
                    }
                    current = new URL(url, loc.trim()).toString();
                    continue;
                }
                if (code < 200 || code >= 300) {
                    return false;
                }
                long totalLen = conn.getContentLengthLong();
                long downloaded = 0L;
                try (InputStream is = conn.getInputStream();
                     BufferedOutputStream bos = new BufferedOutputStream(new FileOutputStream(dst))) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = is.read(buf)) > 0) {
                        bos.write(buf, 0, n);
                        downloaded += n;
                        if (progressListener != null && totalLen > 0L) {
                            int pct = (int) Math.min(100L, (downloaded * 100L) / totalLen);
                            progressListener.onProgress(pct);
                        }
                    }
                    bos.flush();
                }
                return dst.exists() && dst.length() > 0;
            } catch (Throwable t) {
                dst.delete();
                XposedCompat.debug("downloadUrlWithRedirects failed: " + t.getMessage());
                return false;
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        }
        dst.delete();
        return false;
    }

    private static void deleteDirQuietly(File target) {
        if (target == null || !target.exists()) return;
        if (target.isDirectory()) {
            File[] children = target.listFiles();
            if (children != null) {
                for (File c : children) {
                    deleteDirQuietly(c);
                }
            }
        }
        target.delete();
    }

    private static String guessExt(String url, String def) {
        if (url == null) return def;
        String clean = url.split("\\?")[0].toLowerCase(Locale.US);
        int dot = clean.lastIndexOf('.');
        if (dot > 0 && dot < clean.length() - 1) {
            String ext = clean.substring(dot + 1);
            if (ext.length() <= 5 && ext.matches("[a-z0-9]+")) {
                return ext;
            }
        }
        return def;
    }

    private static void dispatchThemeToSonyPods(Context ctx, Intent apply) {
        final Context appCtx = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        try {
            Intent act = new Intent(apply);
            act.setAction(ConfigStore.ACTION_APPLY_POPUP_THEME);
            act.setPackage(ConfigStore.PKG_NAME);
            act.setClassName(ConfigStore.PKG_NAME, ConfigStore.PKG_NAME + ".PopupThemeApplyActivity");
            act.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_NO_ANIMATION
                    | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                    | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            Bundle opts = android.app.ActivityOptions.makeCustomAnimation(appCtx, 0, 0).toBundle();
            appCtx.startActivity(act, opts);
            return;
        } catch (Throwable t) {
            XposedCompat.log("startActivity PopupThemeApplyActivity failed, falling back to broadcast: " + t.getMessage());
        }
        try {
            appCtx.sendBroadcast(apply);
        } catch (Throwable t) {
            XposedCompat.log("dispatchThemeToSonyPods broadcast fallback failed: " + t.getMessage());
        }
    }

    private static boolean copyStreamToFile(File src, File dst) {
        if (src == null || !src.isFile() || dst == null) return false;
        try (FileInputStream fis = new FileInputStream(src);
             BufferedOutputStream bos = new BufferedOutputStream(new FileOutputStream(dst))) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = fis.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            bos.flush();
            return dst.exists() && dst.length() > 0;
        } catch (Throwable t) {
            dst.delete();
            return false;
        }
    }

    private static void forwardCustomDressToSonyPods(Context ctx, String themeId) {
        try {
            File baseDir = new File(new File(ctx.getFilesDir(), "custom-dress"), themeId);
            if (!baseDir.isDirectory()) {
                return;
            }
            String title = "自訂相簿彈窗";
            int blur = 0;
            File cfgFile = new File(baseDir, "config.json");
            if (cfgFile.isFile()) {
                try (FileInputStream fis = new FileInputStream(cfgFile)) {
                    byte[] raw = new byte[(int) Math.min(cfgFile.length(), 65536L)];
                    int read = fis.read(raw);
                    if (read > 0) {
                        JSONObject cfg = new JSONObject(new String(raw, 0, read, StandardCharsets.UTF_8));
                        String parsedName = cfg.optString("name", "");
                        if (!parsedName.isEmpty()) title = parsedName;
                        blur = cfg.optInt("blurProgress", 0);
                    }
                } catch (Throwable ignored) {
                }
            }
            File mediaFile = null;
            File mp4 = new File(baseDir, "custom_dress_no_audio.mp4");
            File crop = new File(baseDir, "custom_dress_crop.png");
            File cam = new File(baseDir, "custom_dress_camera.png");
            if (mp4.isFile() && mp4.length() > 0) {
                mediaFile = mp4;
            } else if (crop.isFile() && crop.length() > 0) {
                mediaFile = crop;
            } else if (cam.isFile() && cam.length() > 0) {
                mediaFile = cam;
            } else {
                File[] files = baseDir.listFiles();
                if (files != null) {
                    long bestLen = 0L;
                    for (File f : files) {
                        String n = f.getName().toLowerCase();
                        if (f.isFile() && (n.endsWith(".mp4") || n.endsWith(".png") || n.endsWith(".jpg") || n.endsWith(".webp"))) {
                            if (f.length() > bestLen) {
                                bestLen = f.length();
                                mediaFile = f;
                            }
                        }
                    }
                }
            }
            if (mediaFile == null) {
                return;
            }
            File shareDir = new File(new File(ctx.getFilesDir(), "melody-model-download"), "sonypods_custom");
            deleteDirQuietly(shareDir);
            shareDir.mkdirs();
            File shareFile = new File(shareDir, themeId + "_" + mediaFile.getName());
            if (!copyStreamToFile(mediaFile, shareFile)) {
                return;
            }
            Class<?> fpCls = Class.forName("androidx.core.content.FileProvider", false, ctx.getClassLoader());
            Method getUri = fpCls.getMethod("getUriForFile", Context.class, String.class, File.class);
            Uri uri = (Uri) getUri.invoke(null, ctx, "com.oplus.melody.fileProvider", shareFile);
            if (uri == null) {
                return;
            }
            try {
                ctx.grantUriPermission(ConfigStore.PKG_NAME, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Throwable ignored) {
            }
            Intent apply = new Intent(ConfigStore.ACTION_APPLY_POPUP_THEME);
            apply.setPackage(ConfigStore.PKG_NAME);
            apply.setClipData(ClipData.newRawUri("custom_dress", uri));
            apply.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_INCLUDE_STOPPED_PACKAGES
                    | Intent.FLAG_RECEIVER_FOREGROUND);
            apply.putExtra(ConfigStore.EXTRA_THEME_ID, themeId);
            apply.putExtra(ConfigStore.EXTRA_THEME_TITLE, title);
            apply.putExtra(ConfigStore.EXTRA_THEME_SOURCE, "melody_custom");
            apply.putExtra(ConfigStore.EXTRA_THEME_LOCAL_URI, uri.toString());
            apply.putExtra(ConfigStore.EXTRA_THEME_BLUR, blur);
            dispatchThemeToSonyPods(ctx, apply);
            Toast.makeText(ctx, "已將自訂裝扮套用至 SonyPods 彈窗", Toast.LENGTH_SHORT).show();
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            XposedCompat.log("forwardCustomDressToSonyPods failed: " + cause.getClass().getSimpleName() + ": " + cause.getMessage());
        }
    }

    private static Object invokeGetter(Object obj, String methodName) {
        try {
            Method m = obj.getClass().getMethod(methodName);
            return m.invoke(obj);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String invokeStringGetter(Object obj, String methodName) {
        Object res = invokeGetter(obj, methodName);
        return res instanceof String ? ((String) res).trim() : "";
    }

    private static int invokeIntGetter(Object obj, String methodName, int def) {
        Object res = invokeGetter(obj, methodName);
        return res instanceof Number ? ((Number) res).intValue() : def;
    }

    private static String extractLocalizedBundleTitle(Object raw) {
        if (raw instanceof String) return ((String) raw).trim();
        if (!(raw instanceof Bundle)) return "";
        Bundle b = (Bundle) raw;
        String[] keys = {"zh_TW", "zh-TW", "zh_CN", "zh-CN", "en_US", "en"};
        for (String k : keys) {
            String v = b.getString(k);
            if (v != null && !v.trim().isEmpty()) {
                return v.trim();
            }
        }
        for (String k : b.keySet()) {
            Object val = b.get(k);
            if (val instanceof String && !((String) val).trim().isEmpty()) {
                return ((String) val).trim();
            }
        }
        return "";
    }

    private static final class CallArgs {
        final String method;
        final Bundle extras;

        CallArgs(String method, Bundle extras) {
            this.method = method;
            this.extras = extras;
        }
    }

    private static CallArgs extractCallArgs(Object[] args) {
        if (args == null) return null;
        if (args.length == 3 && args[0] instanceof String) {
            return new CallArgs((String) args[0], args[2] instanceof Bundle ? (Bundle) args[2] : null);
        }
        if (args.length >= 4 && args[1] instanceof String) {
            return new CallArgs((String) args[1], args[3] instanceof Bundle ? (Bundle) args[3] : null);
        }
        return null;
    }

    private static String extractFirstSelectionArg(Object[] args) {
        if (args != null && args.length >= 4 && args[3] instanceof String[]) {
            String[] sel = (String[]) args[3];
            if (sel.length > 0 && sel[0] != null && !sel[0].trim().isEmpty()) {
                return sel[0].trim();
            }
        }
        return null;
    }

    private static Context resolveProviderContext(Object providerObj) {
        if (providerObj instanceof ContentProvider) {
            Context c = ((ContentProvider) providerObj).getContext();
            if (c != null) {
                return c;
            }
        }
        return sAppContext;
    }

    private static boolean isMelodyEnabled() {
        ConfigStore.HookConfig cfg = sCfg;
        if (cfg == null) return true;
        cfg.reload(false);
        return cfg.melodyChannel;
    }

    private static boolean isArtworkEnabled() {
        ConfigStore.HookConfig cfg = sCfg;
        if (cfg == null) return true;
        cfg.reload(false);
        return cfg.nativeArtwork;
    }

    public static int ancToMelody(int ancMode) {
        if (ancMode == ConfigStore.ANC_NC) return 5;
        if (ancMode == ConfigStore.ANC_AMBIENT) return 2;
        return 1;
    }

    public static int melodyToAnc(int melodyType) {
        if (melodyType == 5 || melodyType == 10) return ConfigStore.ANC_NC;
        if (melodyType == 2) return ConfigStore.ANC_AMBIENT;
        return ConfigStore.ANC_OFF;
    }

    private static String firstNonEmpty(String... vals) {
        if (vals == null) return "";
        for (String v : vals) {
            if (v != null && !v.trim().isEmpty()) {
                return v.trim();
            }
        }
        return "";
    }
}
