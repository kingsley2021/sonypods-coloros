package io.github.nicochanyo.sonypods;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.Application;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.ImageDecoder;
import android.graphics.Matrix;
import android.graphics.PorterDuff;
import android.graphics.RenderEffect;
import android.graphics.Shader;
import android.graphics.SurfaceTexture;
import android.graphics.drawable.AnimatedImageDrawable;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Native ColorOS 16/17 integration hook inside {@code com.heytap.mydevices}.
 *
 * <p>Enables ColorOS's dormant {@code AirpodsPlugin} for Sony headphones, routes
 * Sony MACs in {@code PluginPanelHostActivity} directly to {@code BT_AIRPODS},
 * supplies official transparent Sony catalog artwork (with vector fallback),
 * and gates Fluid Cloud capsule creation via {@link ConfigStore.HookConfig}.</p>
 */
public final class ColorOsMyDevicesHook {
    private static final class SonyCtx {
        final String mac;
        final String model;
        final int colorCode;

        SonyCtx(String mac, String model, int colorCode) {
            this.mac = mac;
            this.model = model;
            this.colorCode = colorCode;
        }
    }

    private static final ThreadLocal<SonyCtx> TLS_SONY = new ThreadLocal<>();
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final ConcurrentHashMap<String, Boolean> BG_DARK_CACHE = new ConcurrentHashMap<>();
    private static final long POPUP_LAUNCH_CACHE_TTL_MS = 30_000L;

    private static volatile Context sAppContext;
    private static volatile ConfigStore.HookConfig sCfg;
    private static volatile Object sSuccessResultLf;
    private static volatile String sBtAirpodsTypeName;
    private static volatile boolean sOpenPopupReceiverRegistered;
    private static volatile String sLastLaunchedPopupMac = "";
    private static volatile String sLastLaunchedPopupModel = "";
    private static volatile boolean sLastLaunchedPopupConnected;
    private static volatile long sLastLaunchedPopupMs;
    private static volatile long sLastUnpairedLaunchMs;
    private static volatile String sLastUnpairedLaunchKey = "";
    private static volatile Object sLastCapsuleHelper;
    private static volatile String sLastCapsuleMac = "";
    private static volatile String sLastCapsuleModel = "";
    private static volatile String sLastCapsuleName = "";
    private static volatile long sLastCapsuleMs;
    private static volatile boolean sLastCapsuleBothEars;
    private static final Map<Object, BroadcastReceiver> POPUP_RECEIVERS =
            Collections.synchronizedMap(new IdentityHashMap<>());
    private static final Map<ImageView, String> LAST_APPLIED_ART_TAG = new WeakHashMap<>();
    private static final Map<Object, PopupThemeHandle> POPUP_THEME_HANDLES =
            Collections.synchronizedMap(new IdentityHashMap<>());

    private ColorOsMyDevicesHook() {
    }

    public static void install(ClassLoader cl, ConfigStore.HookConfig cfg) {
        sCfg = cfg;

        hookApplicationContext();
        hookAirpodsFeatureFlag(cl);
        hookAirpodsBluetoothGateway(cl);
        hookPluginPanelHostActivity(cl);
        hookDeviceInfoConverter(cl);
        hookCapsuleHelper(cl);
        hookIconHelper(cl);
        hookBlueToothCardView(cl);
        hookDetailViewModel(cl);
        hookDetailPreferencesFragment(cl);
        hookSettingActivity(cl);
        hookOpenCasePopup(cl);
        ColorOsNativeExtraPrefsHelper.install(cl, cfg);

        XposedCompat.log("ColorOsMyDevicesHook (native AirpodsPlugin) installed");
    }

    private static void hookApplicationContext() {
        XposedCompat.hookAllMethods(Application.class, "onCreate", new XposedCompat.XC_MethodHook() {
            @Override
            protected void afterHookedMethod(XposedCompat.MethodHookParam param) {
                if (param.thisObject instanceof Application) {
                    sAppContext = ((Application) param.thisObject).getApplicationContext();
                    if ("com.heytap.mydevices".equals(Application.getProcessName())) {
                        ensureOpenPopupReceiver(sAppContext);
                    }
                }
            }
        });
    }

    private static void hookAirpodsFeatureFlag(ClassLoader cl) {
        Class<?> helperCls = XposedCompat.findClassIfExists("aa.b2$a", cl);
        if (helperCls == null) {
            XposedCompat.log("MyDevices aa.b2$a not found");
            return;
        }
        // Enable dormant persist.bluetooth.airpods_support feature gate
        XposedCompat.hookAllMethods(helperCls, "r", new XposedCompat.XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(XposedCompat.MethodHookParam param) {
                if (isPanelEnabled()) {
                    param.setResult(Boolean.TRUE);
                }
            }
        });
        // Treat over-ear Sony headphones (e.g. WH-1000XM5) as headset form factor
        XposedCompat.hookAllMethods(helperCls, "s", new XposedCompat.XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(XposedCompat.MethodHookParam param) {
                if (!isPanelEnabled() || param.args == null || param.args.length < 1) return;
                if (param.args[0] instanceof String) {
                    String model = (String) param.args[0];
                    if (SonyDeviceDetector.isOverEarModel(model)) {
                        param.setResult(Boolean.TRUE);
                    }
                }
            }
        });
    }

    private static void hookAirpodsBluetoothGateway(ClassLoader cl) {
        Class<?> gwCls = XposedCompat.findClassIfExists(
                "com.heytap.mydevices.plugin.airpods.core.AirpodsBluetoothGateway", cl);
        if (gwCls == null) {
            XposedCompat.log("AirpodsBluetoothGateway not found");
            return;
        }
        XposedCompat.hookAllMethods(gwCls, "f", new XposedCompat.XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(XposedCompat.MethodHookParam param) {
                if (!isPanelEnabled() || param.args == null || param.args.length < 1) return;
                if (param.args[0] instanceof BluetoothDevice) {
                    BluetoothDevice dev = (BluetoothDevice) param.args[0];
                    if (isSonyDeviceOrState(sAppContext, dev)) {
                        Object ok = getSuccessResultLf(cl);
                        if (ok != null) {
                            param.setResult(ok);
                        }
                    }
                }
            }
        });
        XposedCompat.hookAllMethods(gwCls, "g", new XposedCompat.XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(XposedCompat.MethodHookParam param) {
                if (!isPanelEnabled() || param.args == null || param.args.length < 1) return;
                if (param.args[0] instanceof String) {
                    String mac = (String) param.args[0];
                    if (isSonyMac(sAppContext, mac)) {
                        Object ok = getSuccessResultLf(cl);
                        if (ok != null) {
                            param.setResult(ok);
                        }
                    }
                }
            }
        });
        XposedCompat.hookAllMethods(gwCls, "e", new XposedCompat.XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(XposedCompat.MethodHookParam param) {
                if (!isPanelEnabled() || param.args == null || param.args.length < 1) return;
                if (param.args[0] instanceof BluetoothDevice) {
                    BluetoothDevice dev = (BluetoothDevice) param.args[0];
                    if (isSonyDeviceOrState(sAppContext, dev)) {
                        String model = resolveSonyModel(sAppContext, dev, safeAddress(dev));
                        if (!model.isEmpty()) {
                            param.setResult(model);
                        }
                    }
                }
            }
        });
    }

    private static void hookPluginPanelHostActivity(ClassLoader cl) {
        Class<?> hostCls = XposedCompat.findClassIfExists(
                "com.oplus.mydevices.bluetooth.PluginPanelHostActivity", cl);
        if (hostCls == null) {
            return;
        }
        XposedCompat.hookAllMethods(hostCls, "a0", new XposedCompat.XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(XposedCompat.MethodHookParam param) {
                if (!isPanelEnabled() || param.args == null || param.args.length < 1) return;
                Context ctx = (param.thisObject instanceof Context) ? (Context) param.thisObject : sAppContext;
                if (param.args[0] instanceof String && isSonyMac(ctx, (String) param.args[0])) {
                    String typeName = getBtAirpodsTypeName(cl);
                    if (typeName != null) {
                        param.setResult(typeName);
                    }
                }
            }
        });
        XposedCompat.hookAllMethods(hostCls, "b0", new XposedCompat.XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(XposedCompat.MethodHookParam param) {
                if (!isPanelEnabled() || param.args == null || param.args.length < 1) return;
                if (!(param.args[0] instanceof Intent)) return;
                Intent intent = (Intent) param.args[0];
                Context ctx = (param.thisObject instanceof Context) ? (Context) param.thisObject : sAppContext;
                if (isSonyIntent(ctx, intent)) {
                    String typeName = getBtAirpodsTypeName(cl);
                    if (typeName != null) {
                        param.setResult(typeName);
                    }
                }
            }
        });
        XposedCompat.hookAllMethods(hostCls, "c0", new XposedCompat.XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(XposedCompat.MethodHookParam param) {
                if (!isPanelEnabled() || param.args == null || param.args.length < 2) return;
                Context ctx = (param.thisObject instanceof Context) ? (Context) param.thisObject : sAppContext;
                String devId = (param.args[0] instanceof String) ? (String) param.args[0] : "";
                String mac = (param.args[1] instanceof String) ? (String) param.args[1] : "";
                if (isSonyMac(ctx, mac) || isSonyMac(ctx, devId)) {
                    String typeName = getBtAirpodsTypeName(cl);
                    if (typeName != null) {
                        param.setResult(typeName);
                    }
                }
            }
        });
    }

    private static void hookDeviceInfoConverter(ClassLoader cl) {
        Class<?> convCls = XposedCompat.findClassIfExists(
                "com.heytap.mydevices.plugin.airpods.core.a", cl);
        if (convCls == null) {
            return;
        }
        Constructor<?> resolvedCtor = null;
        Object resolvedSingleType = null;
        Object resolvedLeftType = null;
        Object resolvedRightType = null;
        Class<?> batteryInfoCls = XposedCompat.findClassIfExists(
                "com.oplus.mydevices.domain.entities.device.BatteryInfo", cl);
        Class<?> batteryTypeCls = XposedCompat.findClassIfExists(
                "com.oplus.mydevices.domain.entities.device.BatteryType", cl);
        if (batteryInfoCls != null && batteryTypeCls != null && batteryTypeCls.isEnum()) {
            try {
                resolvedCtor = batteryInfoCls.getDeclaredConstructor(batteryTypeCls, int.class, boolean.class);
                resolvedCtor.setAccessible(true);
                Object[] enumConstants = batteryTypeCls.getEnumConstants();
                if (enumConstants != null) {
                    for (Object c : enumConstants) {
                        if (!(c instanceof Enum<?>)) continue;
                        String name = ((Enum<?>) c).name();
                        if ("SINGLE".equals(name)) {
                            resolvedSingleType = c;
                        } else if ("LEFT".equals(name)) {
                            resolvedLeftType = c;
                        } else if ("RIGHT".equals(name)) {
                            resolvedRightType = c;
                        }
                    }
                }
            } catch (Throwable t) {
                XposedCompat.debug("Resolve BatteryInfo/BatteryType failed: " + t.getMessage());
            }
        }
        final Constructor<?> batteryInfoCtor = resolvedCtor;
        final Object singleTypeEnum = resolvedSingleType;
        final Object leftTypeEnum = resolvedLeftType;
        final Object rightTypeEnum = resolvedRightType;

        XposedCompat.hookAllMethods(convCls, "p", new XposedCompat.XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(XposedCompat.MethodHookParam param) {
                if (!isPanelEnabled() || param.args == null || param.args.length < 1) return;
                if (param.args[0] instanceof BluetoothDevice) {
                    BluetoothDevice dev = (BluetoothDevice) param.args[0];
                    if (isSonyDeviceOrState(sAppContext, dev)) {
                        TLS_SONY.set(buildSonyCtx(sAppContext, dev, safeAddress(dev), null));
                    }
                }
            }

            @Override
            protected void afterHookedMethod(XposedCompat.MethodHookParam param) {
                TLS_SONY.remove();
            }
        });

        XposedCompat.hookAllMethods(convCls, "n", new XposedCompat.XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(XposedCompat.MethodHookParam param) {
                if (TLS_SONY.get() != null || !isPanelEnabled()
                        || param.args == null || param.args.length < 3
                        || !(param.args[2] instanceof String)) {
                    return;
                }
                String addr = (String) param.args[2];
                if (isSonyMac(sAppContext, addr)) {
                    TLS_SONY.set(buildSonyCtx(sAppContext, null, addr, null));
                    param.setObjectExtra("tls_n_owned", Boolean.TRUE);
                }
            }

            @Override
            protected void afterHookedMethod(XposedCompat.MethodHookParam param) {
                if (Boolean.TRUE.equals(param.getObjectExtra("tls_n_owned"))) {
                    TLS_SONY.remove();
                }
            }
        });

        if (batteryInfoCtor != null && singleTypeEnum != null && leftTypeEnum != null && rightTypeEnum != null) {
            XposedCompat.hookAllMethods(convCls, "f", new XposedCompat.XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(XposedCompat.MethodHookParam param) {
                    SonyCtx sc = TLS_SONY.get();
                    if (sc == null || !isPanelEnabled()) {
                        return;
                    }
                    int secType = (param.args != null && param.args.length >= 1 && param.args[0] instanceof Integer)
                            ? (Integer) param.args[0] : 2001;
                    int[] bat = (param.args != null && param.args.length >= 2 && param.args[1] instanceof int[])
                            ? (int[]) param.args[1] : null;
                    bat = resolveSonyBatteryArray(bat, sc);
                    if (bat == null || bat.length < 3) {
                        return;
                    }
                    try {
                        if (secType == 2000 || SonyDeviceDetector.isOverEarModel(sc.model)) {
                            int[] minPair = computeMinEarbudBattery(bat);
                            if (minPair == null) {
                                param.setResult(Collections.emptyList());
                            } else {
                                Object singleInfo = batteryInfoCtor.newInstance(
                                        singleTypeEnum, minPair[0], minPair[1] != 0);
                                param.setResult(Collections.singletonList(singleInfo));
                                XposedCompat.debug("a.f -> SINGLE battery=" + minPair[0] + "% for " + sc.model);
                            }
                            return;
                        }
                        List<Object> twsList = new ArrayList<>(2);
                        boolean hasL = bat.length >= 4 && bat[0] > 0 && bat[0] <= 100 && bat[3] != 4;
                        boolean hasR = bat.length >= 5 && bat[1] > 0 && bat[1] <= 100 && bat[4] != 4;
                        if (hasL) {
                            twsList.add(batteryInfoCtor.newInstance(leftTypeEnum, bat[0], bat[3] == 1));
                        }
                        if (hasR) {
                            twsList.add(batteryInfoCtor.newInstance(rightTypeEnum, bat[1], bat[4] == 1));
                        }
                        if (!twsList.isEmpty()) {
                            param.setResult(twsList);
                            XposedCompat.debug("a.f -> TWS battery L=" + (hasL ? bat[0] : -1)
                                    + " R=" + (hasR ? bat[1] : -1) + " (BOX stripped) for " + sc.model);
                        }
                    } catch (Throwable t) {
                        XposedCompat.debug("a.f hook failed: " + t.getMessage());
                    }
                }
            });

            XposedCompat.XC_MethodHook scanPolicyLambdaHook = new XposedCompat.XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(XposedCompat.MethodHookParam param) {
                    if (TLS_SONY.get() != null || !isPanelEnabled() || param.thisObject == null) {
                        return;
                    }
                    SonyCtx resolved = resolveSonyCtxFromLambda(param.thisObject);
                    if (resolved != null) {
                        TLS_SONY.set(resolved);
                        param.setObjectExtra("tls_scan_owned", Boolean.TRUE);
                    }
                }

                @Override
                protected void afterHookedMethod(XposedCompat.MethodHookParam param) {
                    if (Boolean.TRUE.equals(param.getObjectExtra("tls_scan_owned"))) {
                        TLS_SONY.remove();
                    }
                }
            };
            String[] scanLambdaNames = {
                    "com.heytap.mydevices.plugin.airpods.core.AirpodsScanPolicy$onBatteryLevelChanged$1",
                    "com.heytap.mydevices.plugin.airpods.core.AirpodsScanPolicy$onNoiseModeChanged$1"
            };
            for (String clsName : scanLambdaNames) {
                Class<?> lambdaCls = XposedCompat.findClassIfExists(clsName, cl);
                if (lambdaCls != null) {
                    XposedCompat.hookAllMethods(lambdaCls, "invoke", scanPolicyLambdaHook);
                }
            }

            Class<?> deviceInfoCls = XposedCompat.findClassIfExists(
                    "com.oplus.mydevices.domain.entities.device.DeviceInfo", cl);
            if (deviceInfoCls != null) {
                XposedCompat.hookAllMethods(deviceInfoCls, "setBatteryList", new XposedCompat.XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(XposedCompat.MethodHookParam param) {
                        if (!isPanelEnabled() || param.thisObject == null
                                || param.args == null || param.args.length < 1
                                || !(param.args[0] instanceof List)) {
                            return;
                        }
                        String mac = resolveDeviceInfoMac(param.thisObject);
                        if (!isSonyMac(sAppContext, mac)) {
                            return;
                        }
                        List<?> raw = (List<?>) param.args[0];
                        List<?> stripped = stripBoxFromBatteryInfoList(raw);
                        if (stripped != null) {
                            param.args[0] = stripped;
                            XposedCompat.log("DeviceInfo.setBatteryList -> kept L/R, stripped BOX for " + mac);
                        }
                    }
                });
            }

            // Home screen widget circular progress ring (aa.Zg.e) only looks for SINGLE/BOX
            Class<?> widgetHelperCls = XposedCompat.findClassIfExists("aa.Zg", cl);
            if (widgetHelperCls != null) {
                XposedCompat.hookAllMethods(widgetHelperCls, "e", new XposedCompat.XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(XposedCompat.MethodHookParam param) {
                        if (!isPanelEnabled() || param.args == null || param.args.length < 3) {
                            return;
                        }
                        Object coder = param.args[0];
                        if (coder == null || !(param.args[1] instanceof String) || param.args[2] == null) {
                            return;
                        }
                        String viewId = (String) param.args[1];
                        Object device = param.args[2];
                        String mac = resolveDeviceInfoMac(device);
                        if (!isSonyMac(sAppContext, mac) || !isDeviceConnected(device)) {
                            return;
                        }
                        try {
                            Method getBatList = findMethod(device.getClass(), "getBatteryList");
                            Object listObj = getBatList != null ? getBatList.invoke(device) : null;
                            if (!(listObj instanceof List)) {
                                return;
                            }
                            int[] minPair = computeMinFromBatteryInfoListIfDualWithoutSingleOrBox((List<?>) listObj);
                            if (minPair == null) {
                                return;
                            }
                            JSONObject json = new JSONObject();
                            json.put("value", minPair[0]);
                            json.put("charge", minPair[1] != 0);
                            json.put("hasBattery", true);
                            Method setCustom = findMethod(coder.getClass(), "setCustomData",
                                    String.class, String.class, Object.class);
                            if (setCustom != null) {
                                setCustom.invoke(coder, viewId, "batteryProgress", json);
                                XposedCompat.debug("Zg.e -> batteryProgress=" + minPair[0] + "% for " + mac);
                            }
                        } catch (Throwable t) {
                            XposedCompat.debug("Zg.e hook failed: " + t.getMessage());
                        }
                    }
                });
            }
        }

        // a.a(List, int[]) maps idx 0/3 -> 1281 (L), 1/4 -> 1282 (R), 2/5 -> 1280 (Main/Box)
        XposedCompat.hookAllMethods(convCls, "a", new XposedCompat.XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(XposedCompat.MethodHookParam param) {
                SonyCtx sc = TLS_SONY.get();
                if (sc == null || !isPanelEnabled() || param.args == null || param.args.length < 2) {
                    return;
                }
                int[] bat = (param.args[1] instanceof int[]) ? (int[]) param.args[1] : null;
                bat = resolveSonyBatteryArray(bat, sc);
                if (bat == null || bat.length < 6) {
                    return;
                }
                if (SonyDeviceDetector.isOverEarModel(sc.model)) {
                    int[] minPair = computeMinEarbudBattery(bat);
                    param.args[1] = (minPair != null)
                            ? new int[]{ -1, -1, minPair[0], 4, 4, (minPair[1] != 0) ? 1 : 2 }
                            : new int[]{ -1, -1, -1, 4, 4, 4 };
                    return;
                }
                boolean hasL = bat[0] > 0 && bat[0] <= 100 && bat[3] != 4;
                boolean hasR = bat[1] > 0 && bat[1] <= 100 && bat[4] != 4;
                if (hasL || hasR) {
                    param.args[1] = new int[]{
                            bat[0], bat[1], -1,
                            bat[3], bat[4], 4
                    };
                }
            }
        });

        // a.b(List, int[]) maps idx 0/3 -> 1280 (Main) for single-battery / over-ear form factor
        XposedCompat.hookAllMethods(convCls, "b", new XposedCompat.XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(XposedCompat.MethodHookParam param) {
                SonyCtx sc = TLS_SONY.get();
                if (sc == null || !isPanelEnabled() || param.args == null || param.args.length < 2) {
                    return;
                }
                int[] bat = (param.args[1] instanceof int[]) ? (int[]) param.args[1] : null;
                bat = resolveSonyBatteryArray(bat, sc);
                int[] minPair = computeMinEarbudBattery(bat);
                param.args[1] = (minPair != null)
                        ? new int[]{ minPair[0], -1, -1, (minPair[1] != 0) ? 1 : 2, 4, 4 }
                        : new int[]{ -1, -1, -1, 4, 4, 4 };
            }
        });
    }

    private static void hookCapsuleHelper(ClassLoader cl) {
        Class<?> capCls = XposedCompat.findClassIfExists(
                "com.heytap.mydevices.plugin.airpods.core.AirpodsCapsuleHelper", cl);
        if (capCls != null) {
            XposedCompat.hookAllMethods(capCls, "b", new XposedCompat.XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(XposedCompat.MethodHookParam param) {
                    if (!isPanelEnabled() || param.args == null || param.args.length < 2) return;
                    String mac = (param.args[0] instanceof String) ? (String) param.args[0] : "";
                    String model = (param.args[1] instanceof String) ? (String) param.args[1] : "";
                    if (isSonyMac(sAppContext, mac) || isLikelySonyModelName(model)) {
                        TLS_SONY.set(buildSonyCtx(sAppContext, null, mac, model));
                    }
                }

                @Override
                protected void afterHookedMethod(XposedCompat.MethodHookParam param) {
                    SonyCtx sc = TLS_SONY.get();
                    if (sc != null && param.getResult() instanceof String) {
                        XposedCompat.log("Fluid Cloud capsule JSON for " + sc.model + ": " + param.getResult());
                    }
                    TLS_SONY.remove();
                }
            });

            XposedCompat.hookAllMethods(capCls, "f", new XposedCompat.XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(XposedCompat.MethodHookParam param) {
                    if (param.args == null || param.args.length < 1) return;
                    String mac = (param.args[0] instanceof String) ? (String) param.args[0] : "";
                    String model = (param.args.length > 1 && param.args[1] instanceof String)
                            ? (String) param.args[1] : "";
                    String name = (param.args.length > 2 && param.args[2] instanceof String)
                            ? (String) param.args[2] : model;
                    if (!isSonyMac(sAppContext, mac) && !isLikelySonyModelName(model)) {
                        return;
                    }
                    if (!isFluidCloudEnabled()) {
                        param.setResult(null);
                        return;
                    }
                    int[] bat = (param.args.length > 3 && param.args[3] instanceof int[])
                            ? (int[]) param.args[3] : null;
                    boolean valid = isValidBatteryArray(bat);
                    if (sAppContext != null) {
                        ConfigStore.HeadsetState st = ConfigStore.readGlobalState(sAppContext);
                        if (st.connected && (st.leftBattery > 0 || st.rightBattery > 0 || st.singleBattery > 0)) {
                            String effectiveModel = !model.isEmpty() ? model : st.effectiveModelName();
                            boolean missingSecondEar = !SonyDeviceDetector.isOverEarModel(effectiveModel)
                                    && st.leftBattery > 0 && st.rightBattery > 0
                                    && (bat == null || bat.length < 2 || bat[0] <= 0 || bat[1] <= 0);
                            if (!valid || missingSecondEar) {
                                bat = buildBatteryArrayFromState(st, effectiveModel);
                                param.args[3] = bat;
                                valid = isValidBatteryArray(bat);
                            }
                        }
                    }
                    if (!valid) {
                        XposedCompat.debug("Suppressed empty-battery Fluid Cloud capsule for " + model);
                        param.setResult(null);
                        return;
                    }
                    sLastCapsuleHelper = param.thisObject;
                    sLastCapsuleMac = mac;
                    sLastCapsuleModel = model;
                    sLastCapsuleName = name;
                    sLastCapsuleMs = SystemClock.elapsedRealtime();
                    sLastCapsuleBothEars = SonyDeviceDetector.isOverEarModel(model)
                            || (bat != null && bat.length >= 2 && bat[0] > 0 && bat[1] > 0);
                }
            });
        }

        Class<?> capabilityCls = XposedCompat.findClassIfExists("aa.M1", cl);
        if (capabilityCls != null) {
            XposedCompat.hookAllMethods(capabilityCls, "supports", new XposedCompat.XC_MethodHook() {
                @Override
                protected void afterHookedMethod(XposedCompat.MethodHookParam param) {
                    if (Boolean.TRUE.equals(param.getResult()) || !isPanelEnabled()
                            || param.args == null || param.args.length < 1 || param.args[0] == null) {
                        return;
                    }
                    try {
                        Method getDeviceModel = findMethod(param.args[0].getClass(), "getDeviceModel");
                        Object res = getDeviceModel != null ? getDeviceModel.invoke(param.args[0]) : null;
                        if (res instanceof String && SonyDeviceDetector.isOverEarModel((String) res)) {
                            param.setResult(Boolean.TRUE);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
        }
    }

    private static void hookIconHelper(ClassLoader cl) {
        Class<?> iconCls = XposedCompat.findClassIfExists(
                "com.heytap.mydevices.plugin.airpods.core.AirpodsIconHelper", cl);
        if (iconCls == null) {
            return;
        }
        final Field ctxField = findField(iconCls, "a");
        final Method saveUriMethod = findMethod(iconCls, "c", Bitmap.class, String.class);

        XposedCompat.XC_MethodHook uriHook = new XposedCompat.XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(XposedCompat.MethodHookParam param) {
                SonyCtx sc = TLS_SONY.get();
                if (sc == null || !isArtworkEnabled() || param.thisObject == null || saveUriMethod == null) {
                    return;
                }
                Context ctx = safeContext(ctxField, param.thisObject);
                if (ctx == null) return;
                boolean isCapsule = param.method != null && param.method.getName().contains("Capsule");
                int sizePx = isCapsule ? 256 : 512;
                String customUri = sCfg != null ? sCfg.customArtworkUri : "";
                Bitmap bmp = SonyAssetProvider.loadBitmap(ctx, sc.model, sc.colorCode, customUri, sizePx);
                if (bmp == null) return;
                try {
                    String safeName = buildWebpFileName(sc.model, sc.colorCode, isCapsule);
                    Uri out = (Uri) saveUriMethod.invoke(param.thisObject, bmp, safeName);
                    if (out != null) {
                        param.setResult(out.toString());
                    }
                } catch (Throwable t) {
                    XposedCompat.debug("AirpodsIconHelper URI injection failed: " + t.getMessage());
                }
            }
        };
        XposedCompat.hookAllMethods(iconCls, "getHomeIconUri", uriHook);
        XposedCompat.hookAllMethods(iconCls, "getCapsuleIconUri", uriHook);
    }

    private static void hookBlueToothCardView(ClassLoader cl) {
        Class<?> cardCls = XposedCompat.findClassIfExists(
                "com.oplus.mydevices.bluetooth.BlueToothCardView", cl);
        if (cardCls == null) {
            return;
        }
        final Field addrField = findField(cardCls, "c");
        XposedCompat.hookAllMethods(cardCls, "g", new XposedCompat.XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(XposedCompat.MethodHookParam param) {
                if (!isPanelEnabled() || !isArtworkEnabled() || !(param.thisObject instanceof View)) {
                    return;
                }
                View cardView = (View) param.thisObject;
                String mac = safeStringField(addrField, cardView);
                Context ctx = cardView.getContext() != null ? cardView.getContext() : sAppContext;
                if (!isSonyMac(ctx, mac)) {
                    return;
                }
                SonyCtx sc = buildSonyCtx(ctx, null, mac, null);
                String customUri = sCfg != null ? sCfg.customArtworkUri : "";
                Bitmap bmp = SonyAssetProvider.loadBitmap(ctx, sc.model, sc.colorCode, customUri, 512);
                if (bmp != null && param.args != null && param.args.length >= 1) {
                    param.args[0] = new BitmapDrawable(cardView.getResources(), bmp);
                }
            }
        });
    }

    private static void hookDetailViewModel(ClassLoader cl) {
        Class<?> vmCls = XposedCompat.findClassIfExists(
                "com.heytap.mydevices.plugin.airpods.viewmodel.AirpodsDetailViewModel", cl);
        if (vmCls == null) {
            return;
        }
        final Field macField = findField(vmCls, "e");
        XposedCompat.hookAllMethods(vmCls, "o", new XposedCompat.XC_MethodHook() {
            @Override
            protected void afterHookedMethod(XposedCompat.MethodHookParam param) {
                if (!isPanelEnabled() || param.thisObject == null) return;
                Object res = param.getResult();
                if (res instanceof String && !((String) res).trim().isEmpty()) {
                    return;
                }
                String mac = safeStringField(macField, param.thisObject);
                if (isSonyMac(sAppContext, mac)) {
                    String model = buildSonyCtx(sAppContext, null, mac, null).model;
                    if (!model.isEmpty()) {
                        param.setResult(model);
                    }
                }
            }
        });
        XposedCompat.hookAllMethods(vmCls, "s", new XposedCompat.XC_MethodHook() {
            @Override
            protected void afterHookedMethod(XposedCompat.MethodHookParam param) {
                if (!isPanelEnabled() || param.thisObject == null) return;
                String mac = safeStringField(macField, param.thisObject);
                if (isSonyMac(sAppContext, mac)) {
                    String model = buildSonyCtx(sAppContext, null, mac, null).model;
                    param.setResult(SonyDeviceDetector.isOverEarModel(model) ? 2000 : 2001);
                }
            }
        });
        XposedCompat.hookAllMethods(vmCls, "q", new XposedCompat.XC_MethodHook() {
            @Override
            protected void afterHookedMethod(XposedCompat.MethodHookParam param) {
                if (!isPanelEnabled() || param.thisObject == null) return;
                Object res = param.getResult();
                if (res instanceof Integer && ((Integer) res) > 0) {
                    return;
                }
                String mac = safeStringField(macField, param.thisObject);
                if (isSonyMac(sAppContext, mac)) {
                    String model = buildSonyCtx(sAppContext, null, mac, null).model;
                    param.setResult(SonyDeviceDetector.isOverEarModel(model) ? 0x2E17 : 0x2E15);
                }
            }
        });
    }

    private static void hookDetailPreferencesFragment(ClassLoader cl) {
        Class<?> fragCls = XposedCompat.findClassIfExists(
                "com.heytap.mydevices.plugin.airpods.fragment.AirpodsDetailPreferencesFragment", cl);
        if (fragCls == null) {
            return;
        }
        final Field macField = findField(fragCls, "mMac");
        final Field bindingField = findField(fragCls, "mHostBinding");
        final Field vmField = findField(fragCls, "viewModel");
        final Method getContextMethod = findMethod(fragCls, "getContext");

        XposedCompat.hookAllMethods(fragCls, "initAirpodsCardAppearance", new XposedCompat.XC_MethodHook() {
            @Override
            protected void afterHookedMethod(XposedCompat.MethodHookParam param) {
                if (!isPanelEnabled() || param.thisObject == null) {
                    return;
                }
                String mac = safeStringField(macField, param.thisObject);
                Context ctx = sAppContext;
                if (getContextMethod != null) {
                    try {
                        Object c = getContextMethod.invoke(param.thisObject);
                        if (c instanceof Context) ctx = (Context) c;
                    } catch (Throwable ignored) {
                    }
                }
                if (!isSonyMac(ctx, mac)) {
                    return;
                }
                try {
                    Object binding = bindingField != null ? bindingField.get(param.thisObject) : null;
                    if (binding == null) return;
                    Field cardField = findField(binding.getClass(), "c");
                    Object cardObj = cardField != null ? cardField.get(binding) : null;
                    if (!(cardObj instanceof View)) return;
                    View cardView = (View) cardObj;

                    SonyCtx sc = buildSonyCtx(ctx, null, mac, null);
                    String vmName = "";
                    try {
                        Object vmObj = vmField != null ? vmField.get(param.thisObject) : null;
                        if (vmObj != null) {
                            Method getNameM = findMethod(vmObj.getClass(), "o");
                            Object res = getNameM != null ? getNameM.invoke(vmObj) : null;
                            if (res instanceof String) vmName = ((String) res).trim();
                        }
                    } catch (Throwable ignored) {
                    }
                    if (vmName.isEmpty() && !sc.model.isEmpty()) {
                        Method setName = findMethod(cardView.getClass(), "setDeviceName", String.class);
                        if (setName != null) {
                            setName.invoke(cardView, sc.model);
                        }
                    }

                    if (!isArtworkEnabled()) return;
                    final Method setHero = findMethod(cardView.getClass(), "g", Drawable.class);
                    if (setHero == null) return;
                    final String customUri = sCfg != null ? sCfg.customArtworkUri : "";
                    final View targetCard = cardView;
                    final SonyCtx targetCtx = sc;
                    final Context appCtx = ctx;
                    Runnable refreshHero = () -> targetCard.post(() -> {
                        if (!targetCard.isAttachedToWindow()) return;
                        Bitmap fresh = SonyAssetProvider.loadBitmap(
                                appCtx, targetCtx.model, targetCtx.colorCode, customUri, 512);
                        if (fresh != null) {
                            try {
                                setHero.invoke(targetCard, new BitmapDrawable(targetCard.getResources(), fresh));
                            } catch (Throwable ignored) {
                            }
                        }
                    });
                    Bitmap bmp = SonyAssetProvider.loadBitmap(
                            ctx, sc.model, sc.colorCode, customUri, 512, refreshHero);
                    if (bmp != null) {
                        setHero.invoke(cardView, new BitmapDrawable(cardView.getResources(), bmp));
                    }
                } catch (Throwable t) {
                    XposedCompat.debug("initAirpodsCardAppearance hero inject failed: " + t.getMessage());
                }
            }
        });
    }

    private static void hookSettingActivity(ClassLoader cl) {
        Class<?> actCls = XposedCompat.findClassIfExists(
                "com.heytap.mydevices.plugin.airpods.ui.AirpodsSettingActivity", cl);
        if (actCls == null) {
            return;
        }
        final Field devField = findField(actCls, "mBluetoothDevice");
        final Method getImgPoster = findMethod(actCls, "getImgPoster");

        XposedCompat.hookAllMethods(actCls, "showAirpodsPosterFromDeviceModel", new XposedCompat.XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(XposedCompat.MethodHookParam param) {
                if (!isPanelEnabled() || !isArtworkEnabled() || !(param.thisObject instanceof Context)) {
                    return;
                }
                Context ctx = (Context) param.thisObject;
                BluetoothDevice dev = null;
                try {
                    if (devField != null) {
                        Object o = devField.get(param.thisObject);
                        if (o instanceof BluetoothDevice) dev = (BluetoothDevice) o;
                    }
                } catch (Throwable ignored) {
                }
                String modelArg = (param.args != null && param.args.length >= 1 && param.args[0] instanceof String)
                        ? (String) param.args[0]
                        : "";
                if (!isSonyDeviceOrState(ctx, dev) && !isLikelySonyModelName(modelArg)) {
                    return;
                }
                final SonyCtx sc = buildSonyCtx(ctx, dev, safeAddress(dev), modelArg);
                final String customUri = sCfg != null ? sCfg.customArtworkUri : "";
                if (getImgPoster == null) {
                    return;
                }
                final Object targetAct = param.thisObject;
                final Context appCtx = ctx;
                Runnable refreshPoster = () -> {
                    try {
                        Object ivAsync = getImgPoster.invoke(targetAct);
                        if (ivAsync instanceof ImageView && ((ImageView) ivAsync).isAttachedToWindow()) {
                            Bitmap fresh = SonyAssetProvider.loadBitmap(
                                    appCtx, sc.model, sc.colorCode, customUri, 640);
                            if (fresh != null) {
                                ((ImageView) ivAsync).setImageBitmap(fresh);
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                };
                Bitmap bmp = SonyAssetProvider.loadBitmap(ctx, sc.model, sc.colorCode, customUri, 640, refreshPoster);
                if (bmp == null) {
                    return;
                }
                try {
                    Object ivObj = getImgPoster.invoke(param.thisObject);
                    if (ivObj instanceof ImageView) {
                        ((ImageView) ivObj).setImageBitmap(bmp);
                        param.setResult(null);
                    }
                } catch (Throwable t) {
                    XposedCompat.debug("AirpodsSettingActivity poster inject failed: " + t.getMessage());
                }
            }
        });
    }

    private static Object getSuccessResultLf(ClassLoader cl) {
        if (sSuccessResultLf != null) {
            return sSuccessResultLf;
        }
        try {
            Class<?> lfCls = Class.forName("aa.lF", false, cl);
            Field compField = lfCls.getField("c");
            Object comp = compField.get(null);
            if (comp != null) {
                Method cMethod = comp.getClass().getMethod("c");
                sSuccessResultLf = cMethod.invoke(comp);
                return sSuccessResultLf;
            }
        } catch (Throwable t) {
            XposedCompat.debug("aa.lF.c.c() resolve failed: " + t.getMessage());
        }
        return null;
    }

    private static String getBtAirpodsTypeName(ClassLoader cl) {
        if (sBtAirpodsTypeName != null) {
            return sBtAirpodsTypeName;
        }
        try {
            Class<?> enumCls = Class.forName("com.oplus.mydevices.domain.entities.device.DeviceType", false, cl);
            Object btAirpods = enumCls.getField("BT_AIRPODS").get(null);
            if (btAirpods != null) {
                Method getTypeName = enumCls.getMethod("getTypeName");
                Object res = getTypeName.invoke(btAirpods);
                if (res instanceof String) {
                    sBtAirpodsTypeName = (String) res;
                    return sBtAirpodsTypeName;
                }
            }
        } catch (Throwable t) {
            XposedCompat.debug("DeviceType.BT_AIRPODS resolve failed: " + t.getMessage());
        }
        return null;
    }

    private static synchronized void ensureOpenPopupReceiver(Context ctx) {
        if (sOpenPopupReceiverRegistered || ctx == null) {
            return;
        }
        sOpenPopupReceiverRegistered = true;
        IntentFilter filter = new IntentFilter();
        filter.addAction(ConfigStore.ACTION_SHOW_OPEN_POPUP);
        filter.addAction(ConfigStore.ACTION_STATE_CHANGED);
        filter.addAction(ConfigStore.ACTION_POPUP_THEME_UPDATED);
        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (intent == null || intent.getAction() == null) {
                    return;
                }
                if (ConfigStore.ACTION_POPUP_THEME_UPDATED.equals(intent.getAction())) {
                    PopupThemeManager.checkAndSyncFromProviderAsync(context, true, null);
                    return;
                }
                if (ConfigStore.ACTION_STATE_CHANGED.equals(intent.getAction())) {
                    maybeRefreshCapsuleWhenSecondEarJoins(context);
                    return;
                }
                if (!ConfigStore.ACTION_SHOW_OPEN_POPUP.equals(intent.getAction())) {
                    return;
                }
                ConfigStore.HookConfig cfg = sCfg;
                if (cfg != null) {
                    cfg.reload(false);
                    if (!cfg.openCasePopup) {
                        return;
                    }
                }
                BluetoothDevice dev = intent.getParcelableExtra(ConfigStore.EXTRA_DEVICE);
                String model = intent.getStringExtra(ConfigStore.EXTRA_MODEL);
                String rawMac = intent.getStringExtra(ConfigStore.EXTRA_MAC);
                boolean hasExplicitConn = intent.hasExtra(ConfigStore.EXTRA_IS_CONNECTED);
                boolean explicitConn = intent.getBooleanExtra(ConfigStore.EXTRA_IS_CONNECTED, false);
                if (dev == null) {
                    if (rawMac != null && !rawMac.trim().isEmpty()) {
                        String normMac = rawMac.trim().toUpperCase(Locale.US);
                        try {
                            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
                            if (adapter != null && BluetoothAdapter.checkBluetoothAddress(normMac)) {
                                dev = adapter.getRemoteDevice(normMac);
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                    if (dev == null && hasExplicitConn && !explicitConn) {
                        try {
                            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
                            if (adapter != null) {
                                dev = adapter.getRemoteDevice("02:00:00:00:00:01");
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                    if (dev == null) {
                        dev = resolveFallbackSonyDevice(context);
                    }
                }
                if (dev == null) {
                    XposedCompat.log("Open-case popup ignored: no Sony BluetoothDevice resolved");
                    return;
                }
                String devMac = safeAddress(dev);
                boolean isConnected;
                if (hasExplicitConn) {
                    isConnected = explicitConn;
                } else {
                    ConfigStore.HeadsetState st = ConfigStore.readGlobalState(context);
                    isConnected = st.connected && !devMac.isEmpty()
                            && devMac.equalsIgnoreCase(st.mac);
                }
                int bondState;
                if (intent.hasExtra(ConfigStore.EXTRA_BOND_STATE)) {
                    bondState = intent.getIntExtra(ConfigStore.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE);
                } else {
                    int defaultBond = BluetoothDevice.BOND_NONE;
                    try {
                        defaultBond = dev.getBondState();
                    } catch (Throwable ignored) {
                    }
                    bondState = defaultBond;
                }
                String finalModel;
                if (model != null && !model.trim().isEmpty() && !isConnected) {
                    finalModel = sanitizeModel(model, "Sony");
                } else {
                    SonyCtx sc = buildSonyCtx(context, dev, devMac, model);
                    finalModel = sanitizeModel(
                            (model != null && !model.trim().isEmpty()) ? model : sc.model,
                            sc.model);
                }

                long now = SystemClock.elapsedRealtime();
                String launchKey = (devMac != null && !devMac.isEmpty()) ? devMac : finalModel;
                if (isConnected) {
                    sLastUnpairedLaunchMs = 0L;
                    sLastUnpairedLaunchKey = "";
                } else if (launchKey != null
                        && launchKey.equalsIgnoreCase(sLastUnpairedLaunchKey)
                        && sLastUnpairedLaunchMs != 0L
                        && (now - sLastUnpairedLaunchMs) < 18_000L) {
                    return;
                } else {
                    sLastUnpairedLaunchMs = now;
                    sLastUnpairedLaunchKey = launchKey != null ? launchKey : "";
                }

                sLastLaunchedPopupMac = devMac;
                sLastLaunchedPopupModel = finalModel;
                sLastLaunchedPopupConnected = isConnected;
                sLastLaunchedPopupMs = now;

                Intent launch = new Intent();
                launch.setClassName("com.heytap.mydevices",
                        "com.heytap.mydevices.plugin.airpods.ui.AirpodsDiscoveryActivity");
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_CLEAR_TASK);
                launch.putExtra("bluetooth_device", dev);
                launch.putExtra("device_model", finalModel);
                launch.putExtra("sonypods_model", finalModel);
                launch.putExtra("sonypods_bond_state", bondState);
                launch.putExtra("sonypods_is_connected", isConnected);
                try {
                    context.startActivity(launch);
                    XposedCompat.log("Launched ColorOS open-case popup for " + finalModel
                            + " [" + devMac + "] bonded=" + (bondState == BluetoothDevice.BOND_BONDED)
                            + " connected=" + isConnected);
                } catch (Throwable t) {
                    XposedCompat.log("Failed to launch AirpodsDiscoveryActivity: " + t.getMessage());
                }
            }
        };
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                ctx.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                ctx.registerReceiver(receiver, filter);
            }
        } catch (Throwable t) {
            sOpenPopupReceiverRegistered = false;
            XposedCompat.log("ensureOpenPopupReceiver failed: " + t.getMessage());
        }
    }

    private static BluetoothDevice resolveFallbackSonyDevice(Context ctx) {
        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter == null) {
                return null;
            }
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            if (bonded != null) {
                for (BluetoothDevice d : bonded) {
                    if (d != null && SonyDeviceDetector.isSonyDevice(d)) {
                        return d;
                    }
                }
            }
            if (ctx != null) {
                ConfigStore.HeadsetState st = ConfigStore.readGlobalState(ctx);
                if (st.mac != null && BluetoothAdapter.checkBluetoothAddress(st.mac)) {
                    return adapter.getRemoteDevice(st.mac);
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void hookOpenCasePopup(ClassLoader cl) {
        Class<?> vmCls = XposedCompat.findClassIfExists(
                "com.heytap.mydevices.plugin.airpods.ui.viewmodel.AirpodsDiscoveryViewModel", cl);
        if (vmCls != null) {
            XposedCompat.hookAllMethods(vmCls, "getDeviceName", new XposedCompat.XC_MethodHook() {
                @Override
                protected void afterHookedMethod(XposedCompat.MethodHookParam param) {
                    if (!isOpenPopupHookEnabled()) return;
                    BluetoothDevice dev = getPopupBluetoothDevice(param.thisObject);
                    String devMac = safeAddress(dev);
                    String recentModel = lookupRecentLaunchedModel(devMac);
                    if (!recentModel.isEmpty()) {
                        param.setResult(recentModel);
                        return;
                    }
                    Context ctx = (param.args != null && param.args.length > 0 && param.args[0] instanceof Context)
                            ? (Context) param.args[0] : sAppContext;
                    if (dev != null && isSonyDeviceOrState(ctx, dev)) {
                        SonyCtx sc = buildSonyCtx(ctx, dev, devMac, null);
                        String modelName = sanitizeModel(sc.model, "");
                        if (!modelName.isEmpty()) {
                            param.setResult(modelName);
                        }
                    }
                }
            });
            XposedCompat.hookAllMethods(vmCls, "startGetDeviceInfo", new XposedCompat.XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(XposedCompat.MethodHookParam param) {
                    if (!isOpenPopupHookEnabled()) return;
                    BluetoothDevice dev = getPopupBluetoothDevice(param.thisObject);
                    String devMac = safeAddress(dev);
                    if (!devMac.isEmpty() && sLastLaunchedPopupMs != 0L
                            && (SystemClock.elapsedRealtime() - sLastLaunchedPopupMs) <= POPUP_LAUNCH_CACHE_TTL_MS
                            && devMac.equalsIgnoreCase(sLastLaunchedPopupMac)
                            && !sLastLaunchedPopupConnected) {
                        param.setResult(null);
                    }
                }
            });
        }

        Class<?> contentCls = XposedCompat.findClassIfExists(
                "com.heytap.mydevices.plugin.airpods.ui.AirPodsDialogFragment$AirPodsDialogContentFragment", cl);
        if (contentCls != null) {
            XposedCompat.XC_MethodHook artworkHook = new XposedCompat.XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(XposedCompat.MethodHookParam param) {
                    if (!isOpenPopupHookEnabled() || !isArtworkEnabled()) {
                        return;
                    }
                    SonyCtx sony = resolvePopupSonyCtx(param.thisObject);
                    if (sony == null) {
                        return;
                    }
                    if (applySonyPopupArtwork(param.thisObject, sony)) {
                        param.setResult(null);
                    }
                }
            };
            XposedCompat.hookAllMethods(contentCls, "m0", artworkHook);
            XposedCompat.hookAllMethods(contentCls, "o0", artworkHook);
            XposedCompat.hookAllMethods(contentCls, "p0", artworkHook);
            XposedCompat.hookAllMethods(contentCls, "a", artworkHook);

            XposedCompat.hookAllMethods(contentCls, "t0", new XposedCompat.XC_MethodHook() {
                @Override
                protected void afterHookedMethod(XposedCompat.MethodHookParam param) {
                    if (!isOpenPopupHookEnabled()) return;
                    SonyCtx sony = resolvePopupSonyCtx(param.thisObject);
                    if (sony == null) return;
                    Intent actIntent = resolvePopupActivityIntent(param.thisObject);
                    if (actIntent != null && actIntent.hasExtra("sonypods_is_connected")
                            && !actIntent.getBooleanExtra("sonypods_is_connected", true)) {
                        Class<?> c = param.thisObject.getClass();
                        setFieldViewVisibility(c, param.thisObject, "j", View.GONE);
                        setFieldViewVisibility(c, param.thisObject, "k", View.GONE);
                        setFieldViewVisibility(c, param.thisObject, "l", View.GONE);
                        setFieldViewVisibility(c, param.thisObject, "i", View.GONE);
                        return;
                    }
                    if (SonyDeviceDetector.isOverEarModel(sony.model)) {
                        reapplyPopupContrastIfThemed(param.thisObject);
                        return;
                    }
                    int[] bat = (param.args != null && param.args.length > 0 && param.args[0] instanceof int[])
                            ? (int[]) param.args[0] : null;
                    applyTwsBatteryLabelsAndSpacing(param.thisObject, bat);
                }
            });

            XposedCompat.XC_MethodHook popupBindHook = new XposedCompat.XC_MethodHook() {
                @Override
                protected void afterHookedMethod(XposedCompat.MethodHookParam param) {
                    if (!isOpenPopupHookEnabled()) return;
                    SonyCtx sony = resolvePopupSonyCtx(param.thisObject);
                    if (sony == null) return;
                    configurePopupState(param.thisObject, sony);
                    applyPopupThemeToFragment(param.thisObject, sony);
                }
            };
            XposedCompat.hookAllMethods(contentCls, "Q", popupBindHook);
            XposedCompat.hookAllMethods(contentCls, "N", popupBindHook);

            XposedCompat.hookAllMethods(contentCls, "j0", new XposedCompat.XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(XposedCompat.MethodHookParam param) {
                    if (!isOpenPopupHookEnabled() || param.args == null || param.args.length == 0
                            || !(param.args[0] instanceof Long)) {
                        return;
                    }
                    long requested = (Long) param.args[0];
                    if (requested <= 0L) return;
                    SonyCtx sony = resolvePopupSonyCtx(param.thisObject);
                    if (sony == null) return;
                    Context ctx = resolveFragmentContext(param.thisObject);
                    PopupThemeManager.PopupThemeMeta meta = ctx != null
                            ? PopupThemeManager.readMyDevicesCachedTheme(ctx, 0L) : null;
                    if (meta == null || meta.themeId == null || meta.themeId.isEmpty()
                            || !hasActiveVideoBackdrop(ctx, meta)) {
                        return;
                    }
                    long minDismiss = computeVideoPopupDismissMs(meta);
                    if (requested < minDismiss) {
                        param.args[0] = minDismiss;
                    }
                }
            });

            XposedCompat.hookAllMethods(contentCls, "onDestroyView", new XposedCompat.XC_MethodHook() {
                @Override
                protected void afterHookedMethod(XposedCompat.MethodHookParam param) {
                    sLastUnpairedLaunchMs = 0L;
                    sLastUnpairedLaunchKey = "";
                    unregisterPopupReceiver(param.thisObject);
                    releasePopupThemeHandle(param.thisObject);
                }
            });
        }
    }

    private static void configurePopupState(Object fragment, SonyCtx sony) {
        Context ctx = resolveFragmentContext(fragment);
        if (ctx == null) return;

        BluetoothDevice dev = resolvePopupBluetoothDevice(fragment);
        String mac = safeAddress(dev);
        String recentModel = lookupRecentLaunchedModel(mac);
        String safeModel = sanitizeModel(sony.model, !recentModel.isEmpty() ? recentModel : "Sony");
        final SonyCtx finalSony = safeModel.equals(sony.model)
                ? sony : new SonyCtx(sony.mac, safeModel, sony.colorCode);

        ConfigStore.HeadsetState st = ConfigStore.readGlobalState(ctx);
        boolean stateConnected = st.connected && !mac.isEmpty() && mac.equalsIgnoreCase(st.mac);
        boolean connected = stateConnected;
        boolean bonded = false;
        if (dev != null) {
            try {
                bonded = dev.getBondState() == BluetoothDevice.BOND_BONDED;
            } catch (Throwable ignored) {
            }
        }
        Intent actIntent = resolvePopupActivityIntent(fragment);
        if (actIntent != null) {
            if (actIntent.hasExtra("sonypods_is_connected")) {
                connected = actIntent.getBooleanExtra("sonypods_is_connected", stateConnected);
            }
            if (actIntent.hasExtra("sonypods_bond_state")) {
                bonded = actIntent.getIntExtra("sonypods_bond_state", BluetoothDevice.BOND_NONE)
                        == BluetoothDevice.BOND_BONDED;
            }
        }
        if (connected) {
            final String connTitle = ColorOsNativeExtraPrefsHelper.locText(
                    ctx,
                    "已連線 " + safeModel,
                    "已连接 " + safeModel,
                    "Connected to " + safeModel);
            applySonyPopupArtwork(fragment, finalSony);
            setPopupTitleText(fragment, connTitle);
            applyInstantPopupBattery(fragment, finalSony);
            registerPopupBatteryReceiver(fragment, ctx, finalSony);
            MAIN_HANDLER.post(() -> {
                if (!isFragmentAlive(fragment)) return;
                applySonyPopupArtwork(fragment, finalSony);
                setPopupTitleText(fragment, connTitle);
                applyInstantPopupBattery(fragment, finalSony);
            });
            return;
        }

        // Unpaired or disconnected: NEVER show "已連線 ..." or fake battery bars; show actionable "連線" button
        try {
            Class<?> cls = fragment.getClass();
            setFieldViewVisibility(cls, fragment, "j", View.GONE);
            setFieldViewVisibility(cls, fragment, "k", View.GONE);
            setFieldViewVisibility(cls, fragment, "l", View.GONE);
            setFieldViewVisibility(cls, fragment, "i", View.GONE);

            schedulePopupDismiss(fragment, 20_000L);
            applySonyPopupArtwork(fragment, finalSony);
            setPopupTitleText(fragment, safeModel);
            MAIN_HANDLER.post(() -> {
                if (!isFragmentAlive(fragment) || POPUP_RECEIVERS.containsKey(fragment)) {
                    return;
                }
                applySonyPopupArtwork(fragment, finalSony);
                setPopupTitleText(fragment, safeModel);
            });

            View leftBtn = getFieldView(cls, fragment, "z");
            if (leftBtn instanceof TextView) {
                ((TextView) leftBtn).setText(ColorOsNativeExtraPrefsHelper.locText(
                        ctx, "關閉", "关闭", "Close"));
                leftBtn.setVisibility(View.VISIBLE);
                leftBtn.setEnabled(true);
                final BluetoothDevice targetDevForDismiss = dev;
                leftBtn.setOnClickListener(v -> {
                    sendDismissPairingCommand(ctx, targetDevForDismiss, finalSony);
                    dismissPopupFragment(fragment);
                });
            }

            View rightBtn = getFieldView(cls, fragment, "n");
            if (rightBtn instanceof TextView) {
                TextView connectBtn = (TextView) rightBtn;
                connectBtn.setText(ColorOsNativeExtraPrefsHelper.locText(
                        ctx, "連線", "连接", "Connect"));
                connectBtn.setVisibility(View.VISIBLE);
                connectBtn.setEnabled(true);
                final boolean isBonded = bonded;
                final BluetoothDevice targetDev = dev;
                connectBtn.setOnClickListener(v ->
                        startPopupPairOrConnect(fragment, targetDev, finalSony, isBonded));
            }
        } catch (Throwable t) {
            XposedCompat.debug("configurePopupState(disconnected) failed: " + t.getMessage());
        }
    }

    private static void startPopupPairOrConnect(
            Object fragment,
            BluetoothDevice dev,
            SonyCtx sony,
            boolean bonded
    ) {
        Context ctx = resolveFragmentContext(fragment);
        if (ctx == null) return;
        Class<?> cls = fragment.getClass();

        schedulePopupDismiss(fragment, 20_000L);
        setPopupTitleText(fragment, ColorOsNativeExtraPrefsHelper.locText(
                ctx,
                (bonded ? "正在連線 " : "正在配對 ") + sony.model,
                (bonded ? "正在连接 " : "正在配对 ") + sony.model,
                (bonded ? "Connecting " : "Pairing ") + sony.model));

        View rightBtn = getFieldView(cls, fragment, "n");
        if (rightBtn instanceof TextView) {
            ((TextView) rightBtn).setText(ColorOsNativeExtraPrefsHelper.locText(
                    ctx,
                    bonded ? "連線中…" : "配對中…",
                    bonded ? "连接中…" : "配对中…",
                    bonded ? "Connecting…" : "Pairing…"));
            rightBtn.setEnabled(false);
        }

        final String targetMac = safeAddress(dev);
        registerPopupConnectReceiver(fragment, ctx, targetMac, sony);

        Intent cmd = new Intent(ConfigStore.ACTION_COMMAND);
        cmd.setPackage("com.android.bluetooth");
        cmd.addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
        cmd.putExtra(ConfigStore.EXTRA_CMD, ConfigStore.CMD_PAIR_AND_CONNECT);
        if (!targetMac.isEmpty()) {
            cmd.putExtra(ConfigStore.EXTRA_MAC, targetMac);
        }
        cmd.putExtra(ConfigStore.EXTRA_MODEL, sony.model);
        try {
            ctx.sendBroadcast(cmd);
        } catch (Throwable t) {
            XposedCompat.log("Send CMD_PAIR_AND_CONNECT failed: " + t.getMessage());
        }
    }

    private static void registerPopupConnectReceiver(
            Object fragment,
            Context ctx,
            String targetMac,
            SonyCtx sony
    ) {
        unregisterPopupReceiver(fragment);
        Context appCtx = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        IntentFilter filter = new IntentFilter();
        filter.addAction(ConfigStore.ACTION_PAIR_STATUS);
        filter.addAction(ConfigStore.ACTION_STATE_CHANGED);
        BroadcastReceiver rec = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (intent == null || !isFragmentAlive(fragment)) {
                    unregisterPopupReceiver(fragment);
                    return;
                }
                String action = intent.getAction();
                if (ConfigStore.ACTION_STATE_CHANGED.equals(action)) {
                    String raw = intent.getStringExtra(ConfigStore.EXTRA_STATE_SERIALIZED);
                    ConfigStore.HeadsetState st = (raw != null && !raw.isEmpty())
                            ? ConfigStore.HeadsetState.deserialize(raw)
                            : ConfigStore.readGlobalState(context);
                    if (st.connected && matchesTargetHeadset(st.mac, st.effectiveModelName(), targetMac, sony.model)) {
                        transitionPopupToConnected(fragment, sony, null);
                    }
                    return;
                }
                if (ConfigStore.ACTION_PAIR_STATUS.equals(action)) {
                    String state = intent.getStringExtra(ConfigStore.EXTRA_PAIR_STATE);
                    String evMac = intent.getStringExtra(ConfigStore.EXTRA_MAC);
                    String evModel = intent.getStringExtra(ConfigStore.EXTRA_MODEL);
                    if (!matchesTargetHeadset(evMac, evModel, targetMac, sony.model)) {
                        return;
                    }
                    if ("connecting".equals(state)) {
                        schedulePopupDismiss(fragment, 15_000L);
                        setPopupTitleText(fragment, ColorOsNativeExtraPrefsHelper.locText(
                                context,
                                "正在連線 " + sony.model,
                                "正在连接 " + sony.model,
                                "Connecting " + sony.model));
                        View rb = getFieldView(fragment.getClass(), fragment, "n");
                        if (rb instanceof TextView) {
                            ((TextView) rb).setText(ColorOsNativeExtraPrefsHelper.locText(
                                    context, "連線中…", "连接中…", "Connecting…"));
                        }
                    } else if ("connected".equals(state)) {
                        BluetoothDevice evDev = intent.getParcelableExtra(ConfigStore.EXTRA_DEVICE);
                        transitionPopupToConnected(fragment, sony, evDev);
                    } else if ("failed".equals(state)) {
                        unregisterPopupReceiver(fragment);
                        schedulePopupDismiss(fragment, 15_000L);
                        setPopupTitleText(fragment, ColorOsNativeExtraPrefsHelper.locText(
                                context,
                                "連線失敗，請長按耳機進入配對模式",
                                "连接失败，请长按耳机进入配对模式",
                                "Connection failed. Hold buds to pair."));
                        View rb = getFieldView(fragment.getClass(), fragment, "n");
                        if (rb instanceof TextView) {
                            ((TextView) rb).setText(ColorOsNativeExtraPrefsHelper.locText(
                                    context, "重試", "重试", "Retry"));
                            rb.setEnabled(true);
                        }
                    }
                }
            }
        };
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                appCtx.registerReceiver(rec, filter, Context.RECEIVER_EXPORTED);
            } else {
                appCtx.registerReceiver(rec, filter);
            }
            POPUP_RECEIVERS.put(fragment, rec);
        } catch (Throwable t) {
            XposedCompat.debug("registerPopupConnectReceiver failed: " + t.getMessage());
        }
    }

    private static void registerPopupBatteryReceiver(
            Object fragment,
            Context ctx,
            SonyCtx sony
    ) {
        if (fragment == null || ctx == null) return;
        unregisterPopupReceiver(fragment);
        Context appCtx = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        IntentFilter filter = new IntentFilter(ConfigStore.ACTION_STATE_CHANGED);
        BroadcastReceiver rec = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (!isFragmentAlive(fragment)) {
                    unregisterPopupReceiver(fragment);
                    return;
                }
                ConfigStore.HeadsetState parsed = null;
                if (intent != null) {
                    String raw = intent.getStringExtra(ConfigStore.EXTRA_STATE_SERIALIZED);
                    if (raw != null && !raw.isEmpty()) {
                        parsed = ConfigStore.HeadsetState.deserialize(raw);
                    }
                }
                applyInstantPopupBattery(fragment, sony, parsed);
            }
        };
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                appCtx.registerReceiver(rec, filter, Context.RECEIVER_EXPORTED);
            } else {
                appCtx.registerReceiver(rec, filter);
            }
            POPUP_RECEIVERS.put(fragment, rec);
        } catch (Throwable t) {
            XposedCompat.debug("registerPopupBatteryReceiver failed: " + t.getMessage());
        }
    }

    private static void unregisterPopupReceiver(Object fragment) {
        if (fragment == null) return;
        BroadcastReceiver rec = POPUP_RECEIVERS.remove(fragment);
        if (rec == null) return;
        Context ctx = resolveFragmentContext(fragment);
        Context appCtx = (ctx != null && ctx.getApplicationContext() != null)
                ? ctx.getApplicationContext() : sAppContext;
        if (appCtx != null) {
            try {
                appCtx.unregisterReceiver(rec);
            } catch (Throwable ignored) {
            }
        }
    }

    private static void transitionPopupToConnected(
            Object fragment,
            SonyCtx sony,
            BluetoothDevice newDev
    ) {
        unregisterPopupReceiver(fragment);
        Context ctx = resolveFragmentContext(fragment);
        if (ctx == null || !isFragmentAlive(fragment)) return;

        try {
            if (newDev != null) {
                Method getVm = findMethod(fragment.getClass(), "getViewModel");
                Object vm = getVm != null ? getVm.invoke(fragment) : null;
                if (vm != null) {
                    Method setBackLink = findMethod(vm.getClass(), "setBluetoothDeviceForBackLink",
                            BluetoothDevice.class, String.class);
                    if (setBackLink != null) {
                        setBackLink.invoke(vm, newDev, sony.model);
                    }
                }
            }

            setPopupTitleText(fragment, ColorOsNativeExtraPrefsHelper.locText(
                    ctx,
                    "已連線 " + sony.model,
                    "已连接 " + sony.model,
                    "Connected to " + sony.model));

            View leftBtn = getFieldView(fragment.getClass(), fragment, "z");
            if (leftBtn instanceof TextView) {
                ((TextView) leftBtn).setText(ColorOsNativeExtraPrefsHelper.locText(
                        ctx, "設定", "设置", "Settings"));
                leftBtn.setEnabled(true);
                leftBtn.setOnClickListener(v -> invokePopupSettingsAction(fragment, ctx));
            }

            View rightBtn = getFieldView(fragment.getClass(), fragment, "n");
            if (rightBtn instanceof TextView) {
                ((TextView) rightBtn).setText(ColorOsNativeExtraPrefsHelper.locText(
                        ctx, "完成", "完成", "Done"));
                rightBtn.setEnabled(true);
                rightBtn.setOnClickListener(v -> dismissPopupFragment(fragment));
            }

            applyInstantPopupBattery(fragment, sony);
            schedulePopupDismiss(fragment, 5_000L);
        } catch (Throwable t) {
            XposedCompat.debug("transitionPopupToConnected failed: " + t.getMessage());
        }
    }

    private static void applyTwsBatteryLabelsAndSpacing(Object fragment, int[] bat) {
        if (fragment == null) return;
        Context ctx = resolveFragmentContext(fragment);
        if (ctx == null) return;
        Class<?> cls = fragment.getClass();

        // Spread the 3 vertical Guidelines evenly across 20% / 50% / 80%
        View leftContainer = getFieldView(cls, fragment, "j");
        if (leftContainer != null && leftContainer.getParent() instanceof ViewGroup) {
            ViewGroup parent = (ViewGroup) leftContainer.getParent();
            float[] percents = new float[]{0.20f, 0.50f, 0.80f};
            int gIdx = 0;
            for (int i = 0; i < parent.getChildCount() && gIdx < percents.length; i++) {
                View child = parent.getChildAt(i);
                if (child != null && child.getClass().getName().endsWith("Guideline")) {
                    try {
                        Method setPct = child.getClass().getMethod("setGuidelinePercent", float.class);
                        setPct.invoke(child, percents[gIdx]);
                    } catch (Throwable ignored) {
                    }
                    gIdx++;
                }
            }
        }

        if (bat == null || bat.length < 3) return;
        String[] fieldNames = new String[]{"p", "t", "w"};
        String[] labels = new String[]{
                ColorOsNativeExtraPrefsHelper.locText(ctx, "左耳 ", "左耳 ", "L "),
                ColorOsNativeExtraPrefsHelper.locText(ctx, "右耳 ", "右耳 ", "R "),
                ColorOsNativeExtraPrefsHelper.locText(ctx, "充電盒 ", "充电盒 ", "Case ")
        };
        for (int i = 0; i < 3; i++) {
            int val = bat[i];
            if (val < 0 || val > 100) continue;
            View tv = getFieldView(cls, fragment, fieldNames[i]);
            if (tv instanceof TextView) {
                TextView textView = (TextView) tv;
                textView.setSingleLine(true);
                textView.setText(labels[i] + val + "%");
            }
        }
        reapplyPopupContrastIfThemed(fragment);
    }

    private static boolean matchesTargetHeadset(
            String candidateMac,
            String candidateModel,
            String targetMac,
            String targetModel
    ) {
        if (targetMac != null && !targetMac.isEmpty() && candidateMac != null
                && !candidateMac.isEmpty() && targetMac.equalsIgnoreCase(candidateMac)) {
            return true;
        }
        if (targetModel != null && !targetModel.isEmpty() && !"Sony".equalsIgnoreCase(targetModel)
                && candidateModel != null && !candidateModel.isEmpty()) {
            String tNorm = SonyDeviceDetector.normalizeModelName(targetModel);
            String cNorm = SonyDeviceDetector.normalizeModelName(candidateModel);
            return tNorm.equalsIgnoreCase(cNorm);
        }
        return false;
    }

    private static BluetoothDevice resolvePopupBluetoothDevice(Object fragment) {
        try {
            Method getVm = findMethod(fragment.getClass(), "getViewModel");
            Object vm = getVm != null ? getVm.invoke(fragment) : null;
            return getPopupBluetoothDevice(vm);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean isBluetoothDeviceConnected(BluetoothDevice dev) {
        if (dev == null) return false;
        try {
            Method m = dev.getClass().getMethod("isConnected");
            return Boolean.TRUE.equals(m.invoke(dev));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isFragmentAlive(Object fragment) {
        if (fragment == null) return false;
        try {
            Method isAdded = findMethod(fragment.getClass(), "isAdded");
            Method getAct = findMethod(fragment.getClass(), "getActivity");
            return (isAdded == null || Boolean.TRUE.equals(isAdded.invoke(fragment)))
                    && (getAct == null || getAct.invoke(fragment) != null);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void setPopupTitleText(Object fragment, CharSequence title) {
        View tv = getFieldView(fragment.getClass(), fragment, "m");
        if (tv instanceof TextView) {
            ((TextView) tv).setText(title);
        }
    }

    private static void schedulePopupDismiss(Object fragment, long delayMs) {
        try {
            Method j0 = findMethod(fragment.getClass(), "j0", long.class);
            if (j0 != null) j0.invoke(fragment, delayMs);
        } catch (Throwable ignored) {
        }
    }

    private static void invokePopupSettingsAction(Object fragment, Context ctx) {
        try {
            Method r0 = findMethod(fragment.getClass(), "r0");
            if (r0 != null) {
                r0.invoke(fragment);
                return;
            }
        } catch (Throwable ignored) {
        }
        try {
            Intent i = new Intent("com.oplus.mydevices.AIRPODS_SETTING");
            i.putExtra("device", resolvePopupBluetoothDevice(fragment));
            ctx.startActivity(i);
        } catch (Throwable ignored) {
        }
        dismissPopupFragment(fragment);
    }

    private static void sendDismissPairingCommand(Context ctx, BluetoothDevice dev, SonyCtx sony) {
        sLastUnpairedLaunchMs = 0L;
        sLastUnpairedLaunchKey = "";
        if (ctx == null) return;
        try {
            Intent cmd = new Intent(ConfigStore.ACTION_COMMAND);
            cmd.setPackage("com.android.bluetooth");
            cmd.addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
            cmd.putExtra(ConfigStore.EXTRA_CMD, ConfigStore.CMD_DISMISS_PAIRING);
            String mac = safeAddress(dev);
            if (!mac.isEmpty()) {
                cmd.putExtra(ConfigStore.EXTRA_MAC, mac);
            }
            if (sony != null && sony.model != null && !sony.model.isEmpty()) {
                cmd.putExtra(ConfigStore.EXTRA_MODEL, sony.model);
            }
            ctx.sendBroadcast(cmd);
        } catch (Throwable t) {
            XposedCompat.debug("Send CMD_DISMISS_PAIRING failed: " + t.getMessage());
        }
    }

    private static void dismissPopupFragment(Object fragment) {
        try {
            Method getAct = findMethod(fragment.getClass(), "getActivity");
            Object act = getAct != null ? getAct.invoke(fragment) : null;
            if (act != null) {
                try {
                    act.getClass().getMethod("dismissDialog").invoke(act);
                    return;
                } catch (Throwable ignored) {
                }
                if (act instanceof android.app.Activity) {
                    ((android.app.Activity) act).finish();
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static View getFieldView(Class<?> cls, Object target, String fieldName) {
        try {
            Field f = findField(cls, fieldName);
            Object v = f != null ? f.get(target) : null;
            return v instanceof View ? (View) v : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean isValidBatteryArray(int[] bat) {
        return bat != null && bat.length >= 6 && (bat[0] > 0 || bat[1] > 0 || bat[2] > 0);
    }

    private static int[] resolveSonyBatteryArray(int[] bat, SonyCtx sc) {
        if (bat != null && isValidBatteryArray(bat)) {
            return bat;
        }
        if (sAppContext != null) {
            ConfigStore.HeadsetState st = ConfigStore.readGlobalState(sAppContext);
            if (st.connected && (sc == null || sc.mac.isEmpty() || sc.mac.equalsIgnoreCase(st.mac))) {
                String model = (sc != null && !sc.model.isEmpty()) ? sc.model : st.effectiveModelName();
                return buildBatteryArrayFromState(st, model);
            }
        }
        return bat;
    }

    /**
     * Returns {@code { minVal, minCharging ? 1 : 0 }} from the lowest active earbud
     * (L / R), falling back to case battery only when neither earbud has a valid reading.
     */
    private static int[] computeMinEarbudBattery(int[] bat) {
        if (bat == null || bat.length < 3) {
            return null;
        }
        int l = (bat[0] > 0 && bat[0] <= 100 && (bat.length <= 3 || bat[3] != 4)) ? bat[0] : -1;
        int r = (bat[1] > 0 && bat[1] <= 100 && (bat.length <= 4 || bat[4] != 4)) ? bat[1] : -1;
        boolean lChg = bat.length > 3 && bat[3] == 1;
        boolean rChg = bat.length > 4 && bat[4] == 1;
        int minVal = -1;
        boolean minChg = false;
        if (l > 0 && r > 0) {
            if (l < r) {
                minVal = l;
                minChg = lChg;
            } else if (r < l) {
                minVal = r;
                minChg = rChg;
            } else {
                minVal = l;
                minChg = lChg || rChg;
            }
        } else if (l > 0) {
            minVal = l;
            minChg = lChg;
        } else if (r > 0) {
            minVal = r;
            minChg = rChg;
        } else if (bat[2] > 0 && bat[2] <= 100 && (bat.length <= 5 || bat[5] != 4)) {
            minVal = bat[2];
            minChg = bat.length > 5 && bat[5] == 1;
        }
        if (minVal <= 0) {
            return null;
        }
        return new int[]{ minVal, minChg ? 1 : 0 };
    }

    private static SonyCtx resolveSonyCtxFromLambda(Object lambdaObj) {
        if (lambdaObj == null) {
            return null;
        }
        BluetoothDevice foundDev = null;
        String foundMac = "";
        try {
            for (Field f : lambdaObj.getClass().getDeclaredFields()) {
                f.setAccessible(true);
                Object val = f.get(lambdaObj);
                if (val instanceof BluetoothDevice && foundDev == null) {
                    foundDev = (BluetoothDevice) val;
                } else if (val instanceof String) {
                    String s = ((String) val).trim();
                    if (BluetoothAdapter.checkBluetoothAddress(s)) {
                        foundMac = s;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        if (foundDev != null && isSonyDeviceOrState(sAppContext, foundDev)) {
            String mac = !foundMac.isEmpty() ? foundMac : safeAddress(foundDev);
            return buildSonyCtx(sAppContext, foundDev, mac, null);
        }
        if (!foundMac.isEmpty() && isSonyMac(sAppContext, foundMac)) {
            return buildSonyCtx(sAppContext, null, foundMac, null);
        }
        return null;
    }

    private static String resolveDeviceInfoMac(Object deviceInfo) {
        if (deviceInfo == null) {
            return "";
        }
        String[] getters = { "getMacAddress", "getMac" };
        for (String name : getters) {
            try {
                Method m = findMethod(deviceInfo.getClass(), name);
                Object v = m != null ? m.invoke(deviceInfo) : null;
                if (v instanceof String) {
                    String s = ((String) v).trim();
                    if (!s.isEmpty() && !"null".equalsIgnoreCase(s)) {
                        return s;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return "";
    }

    private static List<?> stripBoxFromBatteryInfoList(List<?> raw) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        List<Object> filtered = new ArrayList<>(raw.size());
        boolean hasEarbud = false;
        boolean hasBox = false;
        for (Object item : raw) {
            if (item == null) continue;
            try {
                Method getType = findMethod(item.getClass(), "getBatteryType");
                Method getVal = findMethod(item.getClass(), "getValue");
                Object typeObj = getType != null ? getType.invoke(item) : null;
                Object valObj = getVal != null ? getVal.invoke(item) : null;
                String typeName = (typeObj instanceof Enum<?>) ? ((Enum<?>) typeObj).name() : "";
                int val = (valObj instanceof Integer) ? (Integer) valObj : -1;
                if ("BOX".equals(typeName)) {
                    hasBox = true;
                    continue;
                }
                if (("LEFT".equals(typeName) || "RIGHT".equals(typeName)) && val > 0 && val <= 100) {
                    hasEarbud = true;
                }
                filtered.add(item);
            } catch (Throwable ignored) {
                filtered.add(item);
            }
        }
        return (hasEarbud && hasBox && !filtered.isEmpty()) ? filtered : null;
    }

    private static boolean isDeviceConnected(Object device) {
        if (device == null) {
            return false;
        }
        try {
            Method m = findMethod(device.getClass(), "isConnected");
            Object v = m != null ? m.invoke(device) : null;
            if (v instanceof Boolean) {
                return (Boolean) v;
            }
        } catch (Throwable ignored) {
        }
        try {
            Method m = findMethod(device.getClass(), "getDeviceConnectState");
            Object v = m != null ? m.invoke(device) : null;
            if (v instanceof Enum<?>) {
                return "CONNECTED".equals(((Enum<?>) v).name());
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static int[] computeMinFromBatteryInfoListIfDualWithoutSingleOrBox(List<?> raw) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        int left = -1, right = -1;
        boolean lChg = false, rChg = false;
        for (Object item : raw) {
            if (item == null) continue;
            try {
                Method getType = findMethod(item.getClass(), "getBatteryType");
                Method getVal = findMethod(item.getClass(), "getValue");
                Method getChg = findMethod(item.getClass(), "getCharge");
                Object typeObj = getType != null ? getType.invoke(item) : null;
                Object valObj = getVal != null ? getVal.invoke(item) : null;
                Object chgObj = getChg != null ? getChg.invoke(item) : null;
                if (!(typeObj instanceof Enum<?>) || !(valObj instanceof Integer)) {
                    continue;
                }
                String typeName = ((Enum<?>) typeObj).name();
                int val = (Integer) valObj;
                boolean chg = Boolean.TRUE.equals(chgObj);
                if ("SINGLE".equals(typeName) || "BOX".equals(typeName)) {
                    return null;
                }
                if ("LEFT".equals(typeName) && val > 0 && val <= 100) {
                    left = val;
                    lChg = chg;
                } else if ("RIGHT".equals(typeName) && val > 0 && val <= 100) {
                    right = val;
                    rChg = chg;
                }
            } catch (Throwable ignored) {
            }
        }
        if (left > 0 && right > 0) {
            if (left < right) return new int[]{ left, lChg ? 1 : 0 };
            if (right < left) return new int[]{ right, rChg ? 1 : 0 };
            return new int[]{ left, (lChg || rChg) ? 1 : 0 };
        }
        if (left > 0) return new int[]{ left, lChg ? 1 : 0 };
        if (right > 0) return new int[]{ right, rChg ? 1 : 0 };
        return null;
    }

    private static void maybeRefreshCapsuleWhenSecondEarJoins(Context ctx) {
        if (ctx == null || sLastCapsuleBothEars || sLastCapsuleHelper == null) {
            return;
        }
        if ((SystemClock.elapsedRealtime() - sLastCapsuleMs) > 12_000L || !isFluidCloudEnabled()) {
            return;
        }
        ConfigStore.HeadsetState st = ConfigStore.readGlobalState(ctx);
        if (!st.connected || st.leftBattery <= 0 || st.rightBattery <= 0) {
            return;
        }
        String model = !sLastCapsuleModel.isEmpty() ? sLastCapsuleModel : st.effectiveModelName();
        if (SonyDeviceDetector.isOverEarModel(model)) {
            return;
        }
        sLastCapsuleBothEars = true;
        String mac = !sLastCapsuleMac.isEmpty() ? sLastCapsuleMac : st.mac;
        String name = !sLastCapsuleName.isEmpty() ? sLastCapsuleName : model;
        int[] fullBat = buildBatteryArrayFromState(st, model);
        Object helper = sLastCapsuleHelper;
        try {
            Field debounceField = findField(helper.getClass(), "b");
            if (debounceField != null && debounceField.getType() == long.class) {
                debounceField.setLong(helper, 0L);
            }
            Method buildJson = findMethod(helper.getClass(), "b",
                    String.class, String.class, String.class, int[].class, boolean.class);
            if (buildJson != null) {
                Object jsonObj = buildJson.invoke(helper, mac, model, name, fullBat, false);
                if (jsonObj instanceof String && !((String) jsonObj).isEmpty()) {
                    try {
                        Class<?> actionCls = Class.forName(
                                "com.oplus.mydevices.seedling.CoreSeedlingAction",
                                false, helper.getClass().getClassLoader());
                        Object inst = actionCls.getField("INSTANCE").get(null);
                        Method updateM = findMethod(actionCls, "updateCapsule", String.class);
                        if (inst != null && updateM != null) {
                            updateM.invoke(inst, (String) jsonObj);
                            XposedCompat.log("Updated live Fluid Cloud capsule to dual-earbud battery for " + model);
                            return;
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
            Method showM = findMethod(helper.getClass(), "f",
                    String.class, String.class, String.class, int[].class, boolean.class, boolean.class);
            if (showM != null) {
                showM.invoke(helper, mac, model, name, fullBat, false, false);
                XposedCompat.log("Re-dispatched Fluid Cloud capsule with dual-earbud battery for " + model);
            }
        } catch (Throwable t) {
            XposedCompat.debug("maybeRefreshCapsuleWhenSecondEarJoins failed: " + t.getMessage());
        }
    }

    private static int[] buildBatteryArrayFromState(ConfigStore.HeadsetState st, String model) {
        if (SonyDeviceDetector.isOverEarModel(model) && !st.hasMultiBattery()) {
            int single = st.singleBattery > 0 ? st.singleBattery : Math.max(st.leftBattery, st.rightBattery);
            boolean chg = st.singleCharging || st.leftCharging || st.rightCharging;
            return new int[]{
                    single,
                    -1,
                    -1,
                    single > 0 ? (chg ? 1 : 2) : 4,
                    4,
                    4
            };
        }
        int l = st.leftBattery > 0 ? st.leftBattery : (st.singleBattery > 0 ? st.singleBattery : -1);
        int r = st.rightBattery > 0 ? st.rightBattery : -1;
        int box = st.caseBattery > 0 ? st.caseBattery : -1;
        boolean lChg = st.leftBattery > 0 ? st.leftCharging : st.singleCharging;
        return new int[]{
                l,
                r,
                box,
                l > 0 ? (lChg ? 1 : 2) : 4,
                r > 0 ? (st.rightCharging ? 1 : 2) : 4,
                box > 0 ? (st.caseCharging ? 1 : 2) : 4
        };
    }

    private static void applyInstantPopupBattery(Object fragment, SonyCtx sony) {
        applyInstantPopupBattery(fragment, sony, null);
    }

    private static void applyInstantPopupBattery(
            Object fragment,
            SonyCtx sony,
            ConfigStore.HeadsetState preParsed
    ) {
        if (fragment == null) return;
        Context ctx = resolveFragmentContext(fragment);
        if (ctx == null) return;
        ConfigStore.HeadsetState st = (preParsed != null) ? preParsed : ConfigStore.readGlobalState(ctx);
        if (!st.connected) return;
        if (st.leftBattery < 0 && st.rightBattery < 0 && st.singleBattery < 0) return;

        int[] bat = buildBatteryArrayFromState(st, sony.model);
        try {
            Method t0 = findMethod(fragment.getClass(), "t0", int[].class);
            if (t0 != null) {
                t0.invoke(fragment, (Object) bat);
            }
        } catch (Throwable t) {
            XposedCompat.debug("applyInstantPopupBattery failed: " + t.getMessage());
        }
    }

    private static Context resolveFragmentContext(Object fragment) {
        try {
            Method getCtx = findMethod(fragment.getClass(), "getContext");
            Object c = getCtx != null ? getCtx.invoke(fragment) : null;
            if (c instanceof Context) return (Context) c;
        } catch (Throwable ignored) {
        }
        return sAppContext;
    }

    private static BluetoothDevice getPopupBluetoothDevice(Object vm) {
        if (vm == null) return null;
        try {
            Method m = findMethod(vm.getClass(), "getBluetoothDevice");
            if (m != null) {
                Object res = m.invoke(vm);
                return res instanceof BluetoothDevice ? (BluetoothDevice) res : null;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Intent resolvePopupActivityIntent(Object fragment) {
        if (fragment == null) return null;
        try {
            Method getAct = findMethod(fragment.getClass(), "getActivity");
            Object act = getAct != null ? getAct.invoke(fragment) : null;
            if (act instanceof Activity) {
                return ((Activity) act).getIntent();
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static SonyCtx resolvePopupSonyCtx(Object fragment) {
        if (fragment == null) return null;
        try {
            Method getVm = findMethod(fragment.getClass(), "getViewModel");
            Object vm = getVm != null ? getVm.invoke(fragment) : null;
            if (vm == null) return null;

            Context ctx = sAppContext;
            try {
                Method getCtx = findMethod(fragment.getClass(), "getContext");
                Object c = getCtx != null ? getCtx.invoke(fragment) : null;
                if (c instanceof Context) ctx = (Context) c;
            } catch (Throwable ignored) {
            }

            Intent actIntent = resolvePopupActivityIntent(fragment);
            String intentModel = actIntent != null ? actIntent.getStringExtra("sonypods_model") : null;
            if ((intentModel == null || intentModel.trim().isEmpty()) && actIntent != null) {
                intentModel = actIntent.getStringExtra("device_model");
            }

            BluetoothDevice dev = getPopupBluetoothDevice(vm);
            String mac = safeAddress(dev);
            String cleanIntent = sanitizeModel(intentModel, "");
            if (cleanIntent.isEmpty()) {
                cleanIntent = lookupRecentLaunchedModel(mac);
            }
            if (!cleanIntent.isEmpty() && isLikelySonyModelName(cleanIntent)) {
                String cleanModel = sanitizeModel(SonyDeviceDetector.normalizeModelName(cleanIntent), "Sony");
                boolean allowColor = true;
                if (actIntent != null && actIntent.hasExtra("sonypods_is_connected")
                        && !actIntent.getBooleanExtra("sonypods_is_connected", false)) {
                    allowColor = false;
                }
                int color = -1;
                if (allowColor && ctx != null) {
                    ConfigStore.HeadsetState st = ConfigStore.readGlobalState(ctx);
                    if (st.connected && !mac.isEmpty() && mac.equalsIgnoreCase(st.mac)) {
                        color = st.colorCode;
                    }
                }
                return new SonyCtx(mac, cleanModel, color);
            }

            String devType = "";
            try {
                Method getType = findMethod(vm.getClass(), "getDeviceType");
                Object t = getType != null ? getType.invoke(vm) : null;
                if (t instanceof String) devType = (String) t;
            } catch (Throwable ignored) {
            }

            if ((dev != null && isSonyDeviceOrState(ctx, dev)) || isLikelySonyModelName(devType)) {
                return buildSonyCtx(ctx, dev, mac, devType);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String lookupRecentLaunchedModel(String mac) {
        if (mac == null || mac.isEmpty() || sLastLaunchedPopupMs == 0L) {
            return "";
        }
        if ((SystemClock.elapsedRealtime() - sLastLaunchedPopupMs) > POPUP_LAUNCH_CACHE_TTL_MS) {
            return "";
        }
        if (mac.equalsIgnoreCase(sLastLaunchedPopupMac)) {
            return sanitizeModel(sLastLaunchedPopupModel, "");
        }
        return "";
    }

    private static String sanitizeModel(String raw, String fallback) {
        if (raw != null) {
            String trimmed = raw.trim();
            if (!trimmed.isEmpty() && !"null".equalsIgnoreCase(trimmed)) {
                return trimmed;
            }
        }
        return fallback != null ? fallback : "";
    }

    private static boolean applySonyPopupArtwork(Object fragment, SonyCtx sony) {
        Context ctx = resolveFragmentContext(fragment);
        if (ctx == null) return false;

        boolean suppressSonyHero = shouldHideSonyArtworkForTheme(ctx, fragment);
        if (suppressSonyHero) {
            try {
                Class<?> cls = fragment.getClass();
                setFieldViewVisibility(cls, fragment, "A", View.INVISIBLE);
                setFieldViewVisibility(cls, fragment, "e", View.GONE);
                setFieldViewVisibility(cls, fragment, "f", View.GONE);
                setFieldViewVisibility(cls, fragment, "g", View.GONE);
                setFieldViewVisibility(cls, fragment, "h", View.INVISIBLE);
                setFieldViewVisibility(cls, fragment, "B", View.INVISIBLE);
            } catch (Throwable ignored) {
            }
            applyPopupThemeToFragment(fragment, sony);
            return true;
        }

        final String customUri = sCfg != null ? sCfg.customArtworkUri : "";
        Runnable onCached = () -> {
            try {
                Method isAdded = findMethod(fragment.getClass(), "isAdded");
                if (isAdded != null && !Boolean.TRUE.equals(isAdded.invoke(fragment))) {
                    return;
                }
                applySonyPopupArtwork(fragment, sony);
            } catch (Throwable ignored) {
            }
        };
        Bitmap bmp = SonyAssetProvider.loadBitmap(ctx, sony.model, sony.colorCode, customUri, 600, onCached);
        if (bmp == null) return false;

        try {
            Class<?> cls = fragment.getClass();
            setFieldViewVisibility(cls, fragment, "A", View.INVISIBLE);
            setFieldViewVisibility(cls, fragment, "e", View.GONE);
            setFieldViewVisibility(cls, fragment, "f", View.GONE);
            setFieldViewVisibility(cls, fragment, "g", View.GONE);

            boolean overEar = SonyDeviceDetector.isOverEarModel(sony.model);
            String targetField = overEar ? "B" : "h";
            String otherField = overEar ? "h" : "B";
            setFieldViewVisibility(cls, fragment, otherField, View.GONE);

            Field ivField = findField(cls, targetField);
            Object ivObj = ivField != null ? ivField.get(fragment) : null;
            if (ivObj instanceof ImageView) {
                ImageView iv = (ImageView) ivObj;
                String artTag = sony.model + "|" + sony.colorCode + "|" + System.identityHashCode(bmp);
                if (!artTag.equals(LAST_APPLIED_ART_TAG.get(iv)) || iv.getVisibility() != View.VISIBLE) {
                    float density = ctx.getResources().getDisplayMetrics().density;
                    ViewGroup.LayoutParams rawLp = iv.getLayoutParams();
                    if (rawLp instanceof ViewGroup.MarginLayoutParams) {
                        ViewGroup.MarginLayoutParams lp = (ViewGroup.MarginLayoutParams) rawLp;
                        if (!overEar) {
                            lp.width = Math.round(210f * density);
                            lp.height = Math.round(155f * density);
                            lp.topMargin = Math.round(20f * density);
                        } else {
                            lp.width = Math.round(220f * density);
                            lp.height = Math.round(175f * density);
                        }
                        iv.setLayoutParams(lp);
                    }
                    iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
                    iv.setVisibility(View.VISIBLE);
                    iv.setImageBitmap(bmp);
                    LAST_APPLIED_ART_TAG.put(iv, artTag);
                    iv.requestLayout();
                }
                applyPopupThemeToFragment(fragment, sony);
                return true;
            }
        } catch (Throwable t) {
            XposedCompat.debug("applySonyPopupArtwork failed: " + t.getMessage());
        }
        return false;
    }

    private static final class PopupThemeHandle {
        ViewGroup themeLayer;
        View bottomScrimView;
        Runnable contrastTransitionTask;
        ValueAnimator contrastAnimator;
        final List<Object> mediaViews = new ArrayList<>();
        final List<AnimatedImageDrawable> animDrawables = new ArrayList<>();
        MediaPlayer soundPlayer;
        String appliedKey = "";
        boolean soundPlayed;
        boolean lastInfoDark;
        int lastExplicitTitleColor;
        int lastExplicitBatteryTextColor;
        int lastExplicitBatteryFgColor;

        void releaseMedia() {
            Runnable pendingTask = contrastTransitionTask;
            contrastTransitionTask = null;
            if (pendingTask != null) {
                MAIN_HANDLER.removeCallbacks(pendingTask);
            }
            ValueAnimator anim = contrastAnimator;
            contrastAnimator = null;
            if (anim != null) {
                try {
                    anim.cancel();
                } catch (Throwable ignored) {
                }
            }
            bottomScrimView = null;
            for (Object pv : mediaViews) {
                if (pv == null) continue;
                if (pv instanceof ThemeLoopVideoView) {
                    ((ThemeLoopVideoView) pv).release();
                    continue;
                }
                try {
                    pv.getClass().getMethod("pause").invoke(pv);
                } catch (Throwable ignored) {
                }
                for (String relMethod : new String[]{"release", "cancelAnimation", "stop"}) {
                    try {
                        pv.getClass().getMethod(relMethod).invoke(pv);
                    } catch (Throwable ignored) {
                    }
                }
                try {
                    pv.getClass().getMethod("releaseMediaPlayer", int.class).invoke(pv, 0);
                } catch (Throwable ignored) {
                }
            }
            mediaViews.clear();
            for (AnimatedImageDrawable d : animDrawables) {
                if (d != null && Build.VERSION.SDK_INT >= 28) {
                    try {
                        d.stop();
                    } catch (Throwable ignored) {
                    }
                }
            }
            animDrawables.clear();
            MediaPlayer mp = soundPlayer;
            soundPlayer = null;
            if (mp != null) {
                try {
                    mp.stop();
                } catch (Throwable ignored) {
                }
                try {
                    mp.release();
                } catch (Throwable ignored) {
                }
            }
        }

        void clearAll() {
            releaseMedia();
            if (themeLayer != null) {
                themeLayer.removeAllViews();
                themeLayer.setVisibility(View.GONE);
            }
            appliedKey = "";
        }
    }

    private static final class ThemeLoopVideoView extends TextureView implements TextureView.SurfaceTextureListener {
        private final File videoFile;
        private final boolean centerCrop;
        private final boolean fullLoop;
        private final int startMs;
        private final int endMs;
        private final int loopMs;
        private final Handler mainHandler = new Handler(Looper.getMainLooper());
        private Runnable segmentEndTask;
        private MediaPlayer mp;
        private Surface surface;
        private int videoW;
        private int videoH;
        private boolean released;

        ThemeLoopVideoView(Context ctx, File videoFile, boolean centerCrop, boolean looping) {
            this(ctx, videoFile, centerCrop, looping, 0, -1, -1);
        }

        ThemeLoopVideoView(
                Context ctx,
                File videoFile,
                boolean centerCrop,
                boolean fullLoop,
                int startMs,
                int endMs,
                int loopMs
        ) {
            super(ctx);
            this.videoFile = videoFile;
            this.centerCrop = centerCrop;
            this.fullLoop = fullLoop;
            this.startMs = Math.max(0, startMs);
            this.endMs = endMs;
            this.loopMs = loopMs;
            setOpaque(false);
            setSurfaceTextureListener(this);
        }

        @Override
        public void onSurfaceTextureAvailable(SurfaceTexture st, int width, int height) {
            if (released || videoFile == null || !videoFile.isFile()) return;
            try {
                surface = new Surface(st);
                MediaPlayer player = new MediaPlayer();
                mp = player;
                player.setDataSource(videoFile.getAbsolutePath());
                player.setSurface(surface);
                player.setLooping(false);
                player.setVolume(0f, 0f);
                player.setOnVideoSizeChangedListener((p, vw, vh) -> {
                    videoW = vw;
                    videoH = vh;
                    applyTransform(getWidth(), getHeight());
                });
                player.setOnPreparedListener(p -> {
                    if (released || mp != p) return;
                    applyTransform(getWidth(), getHeight());
                    startOfficialPlayback(p);
                });
                player.prepareAsync();
            } catch (Throwable t) {
                XposedCompat.debug("ThemeLoopVideoView start failed: " + t.getMessage());
            }
        }

        private void startOfficialPlayback(MediaPlayer p) {
            int dur = 0;
            try {
                dur = p.getDuration();
            } catch (Throwable ignored) {
            }
            int effStart = (startMs > 0 && (dur <= 0 || startMs < dur - 120)) ? startMs : 0;
            int effLoop = (loopMs >= 0 && (dur <= 0 || loopMs < dur - 120)) ? loopMs : -1;
            int restingEnd = (dur > 160) ? (dur - 80) : dur;
            int effEnd = (endMs > effStart && (dur <= 0 || endMs < restingEnd)) ? endMs : restingEnd;

            if (effLoop >= 0) {
                p.setLooping(false);
                p.setOnCompletionListener(mp1 -> {
                    if (released || mp != mp1) return;
                    cancelSegmentTask();
                    seekExact(mp1, effLoop, () -> {
                        if (released || mp != mp1) return;
                        try {
                            if (!mp1.isPlaying()) mp1.start();
                        } catch (Throwable ignored) {
                        }
                        scheduleLoopSegment(mp1, effLoop, effEnd, effLoop);
                    });
                });
                if (effStart > 0) {
                    seekExact(p, effStart, () -> {
                        if (released || mp != p) return;
                        try {
                            p.start();
                        } catch (Throwable ignored) {
                        }
                        scheduleLoopSegment(p, effStart, effEnd, effLoop);
                    });
                } else {
                    try {
                        p.start();
                    } catch (Throwable ignored) {
                    }
                    scheduleLoopSegment(p, effStart, effEnd, effLoop);
                }
                return;
            }

            if (fullLoop) {
                p.setLooping(true);
                if (effStart > 0) {
                    seekExact(p, effStart, () -> {
                        if (released || mp != p) return;
                        try {
                            p.start();
                        } catch (Throwable ignored) {
                        }
                    });
                } else {
                    try {
                        p.start();
                    } catch (Throwable ignored) {
                    }
                }
                return;
            }

            // Official one-shot theme playback (e.g. 1016, 1012, 1013, 1014):
            // play cleanly to effEnd and hold paused on its resting frame.
            p.setLooping(false);
            p.setOnCompletionListener(mp1 -> {
                if (released || mp != mp1) return;
                cancelSegmentTask();
            });
            Runnable pauseAtRestingFrame = () -> {
                if (released || mp != p) return;
                try {
                    if (p.isPlaying()) {
                        p.pause();
                    }
                } catch (Throwable ignored) {
                }
            };
            if (effStart > 0) {
                seekExact(p, effStart, () -> {
                    if (released || mp != p) return;
                    try {
                        p.start();
                    } catch (Throwable ignored) {
                    }
                    if (effEnd > effStart) {
                        scheduleOneShotHold(pauseAtRestingFrame, effEnd - effStart);
                    }
                });
            } else {
                try {
                    p.start();
                } catch (Throwable ignored) {
                }
                if (effEnd > effStart) {
                    scheduleOneShotHold(pauseAtRestingFrame, effEnd - effStart);
                }
            }
        }

        private void scheduleLoopSegment(MediaPlayer p, int fromMs, int toMs, int loopTargetMs) {
            cancelSegmentTask();
            if (toMs <= fromMs) return;
            segmentEndTask = () -> {
                if (released || mp != p) return;
                seekExact(p, loopTargetMs, () -> {
                    if (released || mp != p) return;
                    try {
                        if (!p.isPlaying()) {
                            p.start();
                        }
                    } catch (Throwable ignored) {
                    }
                    scheduleLoopSegment(p, loopTargetMs, toMs, loopTargetMs);
                });
            };
            mainHandler.postDelayed(segmentEndTask, Math.max(150L, (long) toMs - fromMs));
        }

        private void scheduleOneShotHold(Runnable holdTask, int delayMs) {
            cancelSegmentTask();
            segmentEndTask = holdTask;
            mainHandler.postDelayed(segmentEndTask, Math.max(100L, delayMs));
        }

        private void cancelSegmentTask() {
            Runnable prev = segmentEndTask;
            if (prev != null) {
                mainHandler.removeCallbacks(prev);
                segmentEndTask = null;
            }
        }

        private void seekExact(MediaPlayer p, int ms, Runnable afterSeek) {
            final int targetMs = Math.max(0, ms);
            final AtomicBoolean fired = new AtomicBoolean(false);
            final Runnable fire = () -> {
                if (fired.compareAndSet(false, true) && !released && mp == p) {
                    try {
                        afterSeek.run();
                    } catch (Throwable ignored) {
                    }
                }
            };
            try {
                p.setOnSeekCompleteListener(mp1 -> fire.run());
                if (Build.VERSION.SDK_INT >= 26) {
                    p.seekTo(targetMs, MediaPlayer.SEEK_CLOSEST);
                } else {
                    p.seekTo(targetMs);
                }
                mainHandler.postDelayed(fire, 300L);
            } catch (Throwable t) {
                fire.run();
            }
        }

        @Override
        public void onSurfaceTextureSizeChanged(SurfaceTexture st, int width, int height) {
            applyTransform(width, height);
        }

        @Override
        public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
            release();
            return true;
        }

        @Override
        public void onSurfaceTextureUpdated(SurfaceTexture st) {
        }

        private void applyTransform(int viewW, int viewH) {
            if (viewW <= 0 || viewH <= 0 || videoW <= 0 || videoH <= 0) return;
            float sx = (float) viewW / (float) videoW;
            float sy = (float) viewH / (float) videoH;
            float scale = centerCrop ? Math.max(sx, sy) : Math.min(sx, sy);
            float scaledX = (videoW * scale) / (float) viewW;
            float scaledY = (videoH * scale) / (float) viewH;
            Matrix m = new Matrix();
            m.setScale(scaledX, scaledY, viewW * 0.5f, viewH * 0.5f);
            setTransform(m);
        }

        void release() {
            released = true;
            mainHandler.removeCallbacksAndMessages(null);
            segmentEndTask = null;
            MediaPlayer p = mp;
            mp = null;
            if (p != null) {
                try {
                    p.stop();
                } catch (Throwable ignored) {
                }
                try {
                    p.release();
                } catch (Throwable ignored) {
                }
            }
            Surface s = surface;
            surface = null;
            if (s != null) {
                try {
                    s.release();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static PopupThemeManager.PopupThemeMeta resolveReadyThemeMeta(Context ctx, Object fragment, SonyCtx sony) {
        PopupThemeManager.checkAndSyncFromProviderAsync(ctx, false, () -> {
            MAIN_HANDLER.post(() -> {
                if (isFragmentAlive(fragment)) {
                    applySonyPopupArtwork(fragment, sony);
                }
            });
        });
        PopupThemeManager.PopupThemeMeta meta = PopupThemeManager.readMyDevicesCachedTheme(ctx, 0L);
        return (meta != null && meta.themeId != null && !meta.themeId.isEmpty()) ? meta : null;
    }

    private static boolean shouldHideSonyArtworkForTheme(Context ctx, Object fragment) {
        return false;
    }

    private static void releasePopupThemeHandle(Object fragment) {
        if (fragment == null) return;
        PopupThemeHandle handle = POPUP_THEME_HANDLES.remove(fragment);
        if (handle != null) {
            handle.clearAll();
        }
        resetPopupContrast(fragment);
    }

    private static boolean isNightMode(Context ctx) {
        if (ctx == null) return false;
        int mask = ctx.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        return mask == Configuration.UI_MODE_NIGHT_YES;
    }

    private static boolean hasActiveVideoBackdrop(Context ctx, PopupThemeManager.PopupThemeMeta meta) {
        if (ctx == null || meta == null) return false;
        boolean night = isNightMode(ctx);
        String bgExt = (night && !meta.darkBgFile.isEmpty()) ? meta.darkBgExt : meta.lightBgExt;
        return "mp4".equalsIgnoreCase(bgExt);
    }

    private static long computeVideoPopupDismissMs(PopupThemeManager.PopupThemeMeta meta) {
        if (meta != null && meta.closeDelayMs > 0) {
            return Math.max(3000L, Math.min(12000L, (long) meta.closeDelayMs));
        }
        return 6000L;
    }

    private static void applyPopupThemeToFragment(Object fragment, SonyCtx sony) {
        Context ctx = resolveFragmentContext(fragment);
        if (ctx == null) return;

        PopupThemeManager.PopupThemeMeta meta = resolveReadyThemeMeta(ctx, fragment, sony);
        if (meta == null) {
            PopupThemeHandle existing = POPUP_THEME_HANDLES.get(fragment);
            if (existing != null) existing.clearAll();
            resetPopupContrast(fragment);
            return;
        }

        ViewGroup cardRoot = resolvePopupCardRoot(fragment);
        if (cardRoot == null) return;

        boolean night = isNightMode(ctx);
        String renderKey = meta.themeId + "|" + meta.versionTs + "|" + (night ? "dark" : "light")
                + "|" + (meta.bgLoop ? "loop" : "once")
                + "|" + meta.videoStartMs + "|" + meta.videoEndMs + "|" + meta.videoLoopMs;
        PopupThemeHandle handle = POPUP_THEME_HANDLES.get(fragment);
        if (handle == null) {
            handle = new PopupThemeHandle();
            POPUP_THEME_HANDLES.put(fragment, handle);
        }
        if (renderKey.equals(handle.appliedKey)
                && handle.themeLayer != null
                && handle.themeLayer.getParent() == cardRoot
                && handle.themeLayer.getVisibility() == View.VISIBLE) {
            applyPopupContrastForTheme(fragment, ctx,
                    handle.lastInfoDark,
                    handle.lastExplicitTitleColor,
                    handle.lastExplicitBatteryTextColor,
                    handle.lastExplicitBatteryFgColor);
            return;
        }

        handle.releaseMedia();
        FrameLayout themeLayer = ensureThemeLayerView(cardRoot, handle);
        themeLayer.removeAllViews();
        themeLayer.setVisibility(View.VISIBLE);
        cardRoot.setClipToOutline(true);

        String bgName = (night && !meta.darkBgFile.isEmpty()) ? meta.darkBgFile : meta.lightBgFile;
        String bgExt = (night && !meta.darkBgFile.isEmpty()) ? meta.darkBgExt : meta.lightBgExt;
        String animName = (night && !meta.darkAnimFile.isEmpty()) ? meta.darkAnimFile : meta.lightAnimFile;
        String animExt = (night && !meta.darkAnimFile.isEmpty()) ? meta.darkAnimExt : meta.lightAnimExt;
        File bgFile = PopupThemeManager.getMyDevicesCachedSlotFile(ctx, bgName);
        File animFile = PopupThemeManager.getMyDevicesCachedSlotFile(ctx, animName);

        String bgHex = (night && !meta.bgColorDark.isEmpty()) ? meta.bgColorDark : meta.bgColorLight;
        int parsedBgColor = parseColorSafe(bgHex);
        if (parsedBgColor != 0) {
            themeLayer.setBackgroundColor(parsedBgColor);
        } else {
            themeLayer.setBackground(null);
        }

        // Layer 0: Theme background (pure backdrop matching official start/end/loop timing)
        boolean isVideoBackdrop = bgFile != null && "mp4".equalsIgnoreCase(bgExt);
        if (bgFile != null) {
            if (isVideoBackdrop) {
                ThemeLoopVideoView bgVid = new ThemeLoopVideoView(
                        ctx, bgFile, true, meta.bgLoop,
                        meta.videoStartMs, meta.videoEndMs, meta.videoLoopMs);
                handle.mediaViews.add(bgVid);
                themeLayer.addView(bgVid, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            } else {
                ImageView bgIv = buildThemeImageView(
                        ctx, bgFile, meta.blurRadius, ImageView.ScaleType.CENTER_CROP, handle);
                themeLayer.addView(bgIv, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            }
        }

        if (isVideoBackdrop) {
            Intent actIntent = resolvePopupActivityIntent(fragment);
            BluetoothDevice dev = resolvePopupBluetoothDevice(fragment);
            String mac = safeAddress(dev);
            ConfigStore.HeadsetState st = ConfigStore.readGlobalState(ctx);
            boolean isConnectedPopup = st.connected && !mac.isEmpty() && mac.equalsIgnoreCase(st.mac);
            if (actIntent != null && actIntent.hasExtra("sonypods_is_connected")) {
                isConnectedPopup = actIntent.getBooleanExtra("sonypods_is_connected", isConnectedPopup);
            }
            if (isConnectedPopup) {
                schedulePopupDismiss(fragment, computeVideoPopupDismissMs(meta));
            }
        }

        boolean introIsDark = resolveThemeInfoIsDark(meta, night, bgFile, parsedBgColor, true);
        boolean endIsDark = resolveThemeInfoIsDark(meta, night, bgFile, parsedBgColor, false);
        String titleHex = (night && !meta.textColorDark.isEmpty()) ? meta.textColorDark : meta.textColorLight;
        String batTextHex = (night && !meta.batteryTextColorDark.isEmpty()) ? meta.batteryTextColorDark : meta.batteryTextColorLight;
        String batFgHex = (night && !meta.batteryFgColorDark.isEmpty()) ? meta.batteryFgColorDark : meta.batteryFgColorLight;
        final int parsedTitleColor = parseColorSafe(titleHex);
        final int parsedBatTextColor = parseColorSafe(batTextHex);
        final int parsedBatFgColor = parseColorSafe(batFgHex);
        handle.lastInfoDark = introIsDark;
        handle.lastExplicitTitleColor = parsedTitleColor;
        handle.lastExplicitBatteryTextColor = parsedBatTextColor;
        handle.lastExplicitBatteryFgColor = parsedBatFgColor;

        // Layer 1: Official maskColor (when present in dark mode / uiMode==2) or subtle bottom info scrim on dark backdrops
        boolean hasLottieFg = animFile != null && "json".equalsIgnoreCase(animExt);
        int parsedMaskColor = parseColorSafe(meta.maskColor);
        if (parsedMaskColor != 0 && (meta.componentUiMode == 2 || (meta.componentUiMode == 0 && night))) {
            View maskView = new View(ctx);
            maskView.setBackgroundColor(parsedMaskColor);
            themeLayer.addView(maskView, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        } else if ((bgFile != null || parsedBgColor != 0 || hasLottieFg) && (introIsDark || endIsDark)) {
            float density = ctx.getResources().getDisplayMetrics().density;
            View botScrim = new View(ctx);
            botScrim.setBackground(new GradientDrawable(
                    GradientDrawable.Orientation.TOP_BOTTOM,
                    new int[]{0x00000000, 0x52000000}));
            botScrim.setAlpha(introIsDark ? 1f : 0f);
            FrameLayout.LayoutParams bLp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Math.round(140f * density));
            bLp.gravity = Gravity.BOTTOM;
            themeLayer.addView(botScrim, bLp);
            handle.bottomScrimView = botScrim;
        }

        // Layer 2: Only allow custom Lottie (.json) overlays, never hardware-specific OPPO renders
        if (hasLottieFg) {
            View lottieView = createPopupThemeLottieView(fragment, ctx, animFile, renderKey);
            if (lottieView != null) {
                handle.mediaViews.add(lottieView);
                FrameLayout.LayoutParams lLp = new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
                lLp.gravity = Gravity.CENTER;
                themeLayer.addView(lottieView, lLp);
            }
        }

        applyPopupContrastForTheme(fragment, ctx,
                introIsDark,
                parsedTitleColor, parsedBatTextColor, parsedBatFgColor);

        if (isVideoBackdrop && introIsDark != endIsDark) {
            final PopupThemeHandle targetHandle = handle;
            final String expectedKey = renderKey;
            final boolean targetFromDark = introIsDark;
            final boolean targetEndDark = endIsDark;
            long transitionMs = (meta.infoFadeInDelayMs > 0) ? ((long) meta.infoFadeInDelayMs + 200L) : 3650L;
            Runnable task = () -> {
                if (!isFragmentAlive(fragment) || !expectedKey.equals(targetHandle.appliedKey)) {
                    return;
                }
                Context c = resolveFragmentContext(fragment);
                if (c != null) {
                    animatePopupContrastTransition(
                            fragment, c, targetHandle,
                            targetFromDark, targetEndDark,
                            parsedTitleColor, parsedBatTextColor, parsedBatFgColor,
                            800L);
                }
            };
            handle.contrastTransitionTask = task;
            MAIN_HANDLER.postDelayed(task, transitionMs);
        }

        PopupThemeManager.CallerThemePrefs cp = PopupThemeManager.readMyDevicesCallerPrefs(ctx);
        if (cp.sound && !handle.soundPlayed && !meta.toneFile.isEmpty()) {
            File toneFile = PopupThemeManager.getMyDevicesCachedSlotFile(ctx, meta.toneFile);
            if (toneFile != null) {
                handle.soundPlayed = true;
                playOpenToneAsync(ctx, handle, toneFile);
            }
        }
        handle.appliedKey = renderKey;
    }

    private static boolean resolveThemeInfoIsDark(
            PopupThemeManager.PopupThemeMeta meta, boolean night, File bgFile, int parsedBgColor, boolean introPhase) {
        if (meta.componentUiMode == 2) {
            return true;
        }
        if (meta.componentUiMode == 1) {
            return false;
        }
        int persisted = introPhase
                ? ((night && !meta.darkBgFile.isEmpty()) ? meta.darkIntroDark : meta.lightIntroDark)
                : ((night && !meta.darkBgFile.isEmpty()) ? meta.darkBgDark : meta.lightBgDark);
        if (persisted >= 0) {
            return persisted == 1;
        }
        if (bgFile != null && bgFile.isFile()) {
            String cacheKey = bgFile.getAbsolutePath() + "|" + meta.versionTs + "|" + (introPhase ? "intro" : "end");
            Boolean cached = BG_DARK_CACHE.get(cacheKey);
            if (cached != null) {
                return cached;
            }
            int detected = PopupThemeManager.detectFileInfoZoneIsDark(bgFile, introPhase);
            if (detected >= 0) {
                boolean isDark = (detected == 1);
                BG_DARK_CACHE.put(cacheKey, isDark);
                return isDark;
            }
        }
        if (parsedBgColor != 0) {
            double lum = 0.299 * Color.red(parsedBgColor)
                    + 0.587 * Color.green(parsedBgColor)
                    + 0.114 * Color.blue(parsedBgColor);
            return lum < 140.0;
        }
        return night;
    }

    private static void reapplyPopupContrastIfThemed(Object fragment) {
        if (fragment == null) return;
        PopupThemeHandle handle = POPUP_THEME_HANDLES.get(fragment);
        if (handle == null || handle.appliedKey.isEmpty()) return;
        if (handle.contrastAnimator != null && handle.contrastAnimator.isRunning()) {
            return;
        }
        Context ctx = resolveFragmentContext(fragment);
        if (ctx == null) return;
        applyPopupContrastForTheme(fragment, ctx,
                handle.lastInfoDark,
                handle.lastExplicitTitleColor,
                handle.lastExplicitBatteryTextColor,
                handle.lastExplicitBatteryFgColor);
    }

    private static void animatePopupContrastTransition(
            Object fragment,
            Context ctx,
            PopupThemeHandle handle,
            boolean fromDark,
            boolean toDark,
            int explicitTitleColor,
            int explicitBatTextColor,
            int explicitBatFgColor,
            long durationMs
    ) {
        if (fragment == null || ctx == null || handle == null) return;
        if (handle.contrastAnimator != null) {
            try {
                handle.contrastAnimator.cancel();
            } catch (Throwable ignored) {
            }
            handle.contrastAnimator = null;
        }
        final int startTitle = explicitTitleColor != 0 ? explicitTitleColor : (fromDark ? 0xFFFFFFFF : 0xFF1A1A1A);
        final int endTitle = explicitTitleColor != 0 ? explicitTitleColor : (toDark ? 0xFFFFFFFF : 0xFF1A1A1A);
        final int startBat = explicitBatTextColor != 0 ? explicitBatTextColor : (fromDark ? 0xF2FFFFFF : 0xFF1A1A1A);
        final int endBat = explicitBatTextColor != 0 ? explicitBatTextColor : (toDark ? 0xF2FFFFFF : 0xFF1A1A1A);
        final int startFill = explicitBatFgColor != 0 ? explicitBatFgColor : startBat;
        final int endFill = explicitBatFgColor != 0 ? explicitBatFgColor : endBat;
        final int startRed = fromDark ? 0xFFFF453A : 0xFFE53935;
        final int endRed = toDark ? 0xFFFF453A : 0xFFE53935;
        final float startScrimAlpha = fromDark ? 1f : 0f;
        final float endScrimAlpha = toDark ? 1f : 0f;

        ValueAnimator anim = ValueAnimator.ofFloat(0f, 1f);
        anim.setDuration(Math.max(150L, durationMs));
        anim.setInterpolator(new PathInterpolator(0.4f, 0f, 0.2f, 1f));
        anim.addUpdateListener(a -> {
            if (!isFragmentAlive(fragment)) {
                a.cancel();
                return;
            }
            float f = (Float) a.getAnimatedValue();
            int curTitle = lerpArgb(startTitle, endTitle, f);
            int curBat = lerpArgb(startBat, endBat, f);
            int curFill = lerpArgb(startFill, endFill, f);
            int curRed = lerpArgb(startRed, endRed, f);
            float darkWeight = fromDark ? (1f - f) : f;
            applyPopupContrastColors(fragment, curTitle, curBat, curFill, curRed, darkWeight);
            if (handle.bottomScrimView != null) {
                handle.bottomScrimView.setAlpha(startScrimAlpha + (endScrimAlpha - startScrimAlpha) * f);
            }
        });
        anim.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(android.animation.Animator animation) {
                handle.lastInfoDark = toDark;
                if (handle.contrastAnimator == animation) {
                    handle.contrastAnimator = null;
                }
            }
        });
        handle.contrastAnimator = anim;
        anim.start();
    }

    private static int lerpArgb(int c0, int c1, float t) {
        float k = Math.max(0f, Math.min(1f, t));
        int a0 = Color.alpha(c0), r0 = Color.red(c0), g0 = Color.green(c0), b0 = Color.blue(c0);
        int a1 = Color.alpha(c1), r1 = Color.red(c1), g1 = Color.green(c1), b1 = Color.blue(c1);
        int a = Math.round(a0 + (a1 - a0) * k);
        int r = Math.round(r0 + (r1 - r0) * k);
        int g = Math.round(g0 + (g1 - g0) * k);
        int b = Math.round(b0 + (b1 - b0) * k);
        return Color.argb(a, r, g, b);
    }

    private static void applyPopupContrastForTheme(
            Object fragment,
            Context ctx,
            boolean infoIsDark,
            int explicitTitleColor,
            int explicitBatTextColor,
            int explicitBatFgColor
    ) {
        if (fragment == null || ctx == null) return;
        int titleColor = explicitTitleColor != 0
                ? explicitTitleColor
                : (infoIsDark ? 0xFFFFFFFF : 0xFF1A1A1A);
        int batColor = explicitBatTextColor != 0
                ? explicitBatTextColor
                : (infoIsDark ? 0xF2FFFFFF : 0xFF1A1A1A);
        int batFillColor = explicitBatFgColor != 0 ? explicitBatFgColor : batColor;
        int lowRedColor = infoIsDark ? 0xFFFF453A : 0xFFE53935;
        applyPopupContrastColors(fragment, titleColor, batColor, batFillColor, lowRedColor, infoIsDark ? 1f : 0f);
    }

    private static void applyPopupContrastColors(
            Object fragment,
            int titleColor,
            int batColor,
            int batFillColor,
            int lowRedColor,
            float darkShadowWeight
    ) {
        if (fragment == null) return;
        Class<?> cls = fragment.getClass();
        float w = Math.max(0f, Math.min(1f, darkShadowWeight));
        int shadowAlpha = Math.round(0x80 * w);
        int shadowColor = shadowAlpha > 0 ? Color.argb(shadowAlpha, 0, 0, 0) : Color.TRANSPARENT;

        View titleView = getFieldView(cls, fragment, "m");
        if (titleView instanceof TextView) {
            TextView tv = (TextView) titleView;
            tv.setTextColor(titleColor);
            tv.setShadowLayer(
                    w > 0.02f ? 3.5f * w : 0f,
                    0f, w > 0.02f ? w : 0f,
                    shadowColor);
        }

        // Keep battery containers transparent (zero white boxes) like official OPPO Melody
        for (String cName : new String[]{"i", "j", "k", "l"}) {
            View container = getFieldView(cls, fragment, cName);
            if (container != null) {
                container.setBackground(null);
            }
        }

        ColorStateList shellCsl = ColorStateList.valueOf(batColor);
        ColorStateList normalFillCsl = ColorStateList.valueOf(batFillColor);
        ColorStateList lowFillCsl = ColorStateList.valueOf(lowRedColor);

        String[][] batTuples = new String[][]{
                {"C", "D", "E"},
                {"o", "p", "r"},
                {"s", "t", "u"},
                {"v", "w", "x"}
        };
        for (String[] tuple : batTuples) {
            View pbView = getFieldView(cls, fragment, tuple[0]);
            if (pbView instanceof ProgressBar) {
                ProgressBar pb = (ProgressBar) pbView;
                pb.setForegroundTintMode(PorterDuff.Mode.SRC_IN);
                pb.setForegroundTintList(shellCsl);
                pb.setProgressTintMode(PorterDuff.Mode.SRC_IN);
                pb.setProgressTintList(pb.getProgress() <= 20 ? lowFillCsl : normalFillCsl);
            }
            View tvView = getFieldView(cls, fragment, tuple[1]);
            if (tvView instanceof TextView) {
                TextView tv = (TextView) tvView;
                tv.setTextColor(batColor);
                tv.setShadowLayer(
                        w > 0.02f ? 2.5f * w : 0f,
                        0f, w > 0.02f ? w : 0f,
                        shadowColor);
            }
            View chgView = getFieldView(cls, fragment, tuple[2]);
            if (chgView instanceof ImageView) {
                ImageView chgIv = (ImageView) chgView;
                chgIv.setImageTintMode(PorterDuff.Mode.SRC_IN);
                chgIv.setImageTintList(shellCsl);
            }
        }
    }

    private static void resetPopupContrast(Object fragment) {
        if (fragment == null) return;
        Class<?> cls = fragment.getClass();
        View titleView = getFieldView(cls, fragment, "m");
        if (titleView instanceof TextView) {
            ((TextView) titleView).setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT);
        }
        for (String cName : new String[]{"i", "j", "k", "l"}) {
            View container = getFieldView(cls, fragment, cName);
            if (container != null) {
                container.setBackground(null);
            }
        }
        for (String pbName : new String[]{"C", "o", "s", "v"}) {
            View pbView = getFieldView(cls, fragment, pbName);
            if (pbView instanceof ProgressBar) {
                ProgressBar pb = (ProgressBar) pbView;
                pb.setForegroundTintList(null);
                pb.setProgressTintList(null);
            }
        }
        for (String chgName : new String[]{"E", "r", "u", "x"}) {
            View chgView = getFieldView(cls, fragment, chgName);
            if (chgView instanceof ImageView) {
                ((ImageView) chgView).setImageTintList(null);
            }
        }
        for (String tvName : new String[]{"D", "p", "t", "w"}) {
            View tvView = getFieldView(cls, fragment, tvName);
            if (tvView instanceof TextView) {
                ((TextView) tvView).setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT);
            }
        }
    }

    private static ViewGroup resolvePopupCardRoot(Object fragment) {
        Class<?> cls = fragment.getClass();
        View anchor = getFieldView(cls, fragment, "m");
        if (anchor == null) anchor = getFieldView(cls, fragment, "h");
        if (anchor == null) anchor = getFieldView(cls, fragment, "B");
        if (anchor != null && anchor.getParent() instanceof ViewGroup) {
            return (ViewGroup) anchor.getParent();
        }
        try {
            Method gv = findMethod(cls, "getView");
            Object v = gv != null ? gv.invoke(fragment) : null;
            if (v instanceof ViewGroup) {
                return (ViewGroup) v;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static FrameLayout ensureThemeLayerView(ViewGroup cardRoot, PopupThemeHandle handle) {
        for (int i = 0; i < cardRoot.getChildCount(); i++) {
            View ch = cardRoot.getChildAt(i);
            if ("sonypods_theme_bg_layer".equals(ch.getTag()) && ch instanceof FrameLayout) {
                handle.themeLayer = (FrameLayout) ch;
                return (FrameLayout) ch;
            }
        }
        FrameLayout layer = new FrameLayout(cardRoot.getContext());
        layer.setTag("sonypods_theme_bg_layer");
        ViewGroup.LayoutParams lp = null;
        try {
            Class<?> clLpCls = Class.forName(
                    "androidx.constraintlayout.widget.ConstraintLayout$LayoutParams",
                    false,
                    cardRoot.getClass().getClassLoader());
            Constructor<?> ctor = clLpCls.getConstructor(int.class, int.class);
            lp = (ViewGroup.LayoutParams) ctor.newInstance(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            for (String fName : new String[]{"leftToLeft", "rightToRight", "topToTop", "bottomToBottom"}) {
                try {
                    Field f = clLpCls.getField(fName);
                    f.setInt(lp, 0);
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
        if (lp == null) {
            lp = new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        }
        cardRoot.addView(layer, 0, lp);
        handle.themeLayer = layer;
        return layer;
    }

    private static ImageView buildThemeImageView(
            Context ctx, File imgFile, int blurRadius, ImageView.ScaleType scaleType, PopupThemeHandle handle) {
        ImageView iv = new ImageView(ctx);
        iv.setScaleType(scaleType != null ? scaleType : ImageView.ScaleType.CENTER_CROP);
        try {
            if (Build.VERSION.SDK_INT >= 28) {
                ImageDecoder.Source src = ImageDecoder.createSource(imgFile);
                Drawable d = ImageDecoder.decodeDrawable(src);
                iv.setImageDrawable(d);
                if (d instanceof AnimatedImageDrawable) {
                    AnimatedImageDrawable aid = (AnimatedImageDrawable) d;
                    aid.setRepeatCount(AnimatedImageDrawable.REPEAT_INFINITE);
                    aid.start();
                    if (handle != null) {
                        handle.animDrawables.add(aid);
                    }
                }
            } else {
                iv.setImageURI(Uri.fromFile(imgFile));
            }
            if (blurRadius > 0 && Build.VERSION.SDK_INT >= 31) {
                float r = Math.max(1f, Math.min(45f, blurRadius * 0.9f));
                iv.setRenderEffect(RenderEffect.createBlurEffect(r, r, Shader.TileMode.CLAMP));
            }
        } catch (Throwable t) {
            XposedCompat.debug("buildThemeImageView failed: " + t.getMessage());
        }
        return iv;
    }

    private static View createPopupThemeVideoView(
            Object fragment, Context ctx, File videoFile, boolean useAlphaMovieView, boolean centerCrop) {
        if (!useAlphaMovieView) {
            return new ThemeLoopVideoView(ctx, videoFile, centerCrop, true);
        }
        ClassLoader cl = fragment.getClass().getClassLoader();
        try {
            Class<?> alphaCls = XposedCompat.findClassIfExists(
                    "com.heytap.mydevices.plugin.airpods.ui.view.AlphaMovieView", cl);
            if (alphaCls != null) {
                Constructor<?> ctor = alphaCls.getConstructor(Context.class);
                View v = (View) ctor.newInstance(ctx);
                alphaCls.getMethod("setMute", boolean.class).invoke(v, true);
                alphaCls.getMethod("setLooping", boolean.class).invoke(v, true);
                alphaCls.getMethod("setScaleType", int.class).invoke(v, 0);
                alphaCls.getMethod("setDataSource", Uri.class).invoke(v, Uri.fromFile(videoFile));
                alphaCls.getMethod("start").invoke(v);
                return v;
            }
        } catch (Throwable t) {
            XposedCompat.debug("AlphaMovieView init failed: " + t.getMessage());
        }
        return new ThemeLoopVideoView(ctx, videoFile, centerCrop, true);
    }

    private static View createPopupThemeLottieView(
            Object fragment, Context ctx, File jsonFile, String cacheKey) {
        try {
            ClassLoader cl = fragment.getClass().getClassLoader();
            Class<?> lottieCls = XposedCompat.findClassIfExists("com.airbnb.lottie.LottieAnimationView", cl);
            if (lottieCls == null) return null;
            Constructor<?> ctor = lottieCls.getConstructor(Context.class);
            View v = (View) ctor.newInstance(ctx);
            if (v instanceof ImageView) {
                ((ImageView) v).setScaleType(ImageView.ScaleType.CENTER_CROP);
            }
            try {
                lottieCls.getMethod("setRepeatCount", int.class).invoke(v, -1);
            } catch (Throwable ignored) {
            }
            try (InputStream is = new FileInputStream(jsonFile)) {
                lottieCls.getMethod("setAnimation", InputStream.class, String.class)
                        .invoke(v, is, cacheKey);
            }
            lottieCls.getMethod("playAnimation").invoke(v);
            return v;
        } catch (Throwable t) {
            XposedCompat.debug("LottieAnimationView init failed: " + t.getMessage());
            return null;
        }
    }

    private static int parseColorSafe(String hex) {
        if (hex == null || hex.trim().isEmpty()) return 0;
        try {
            String clean = hex.trim();
            if (!clean.startsWith("#")) clean = "#" + clean;
            return Color.parseColor(clean);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static void playOpenToneAsync(Context ctx, PopupThemeHandle handle, File toneFile) {
        try {
            AudioManager am = ctx.getSystemService(AudioManager.class);
            if (am != null && am.getRingerMode() != AudioManager.RINGER_MODE_NORMAL) {
                return;
            }
            MediaPlayer mp = new MediaPlayer();
            handle.soundPlayer = mp;
            mp.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build());
            mp.setDataSource(toneFile.getAbsolutePath());
            mp.setOnPreparedListener(MediaPlayer::start);
            mp.setOnCompletionListener(player -> {
                try {
                    player.release();
                } catch (Throwable ignored) {
                }
                if (handle.soundPlayer == player) {
                    handle.soundPlayer = null;
                }
            });
            mp.setOnErrorListener((player, what, extra) -> {
                try {
                    player.release();
                } catch (Throwable ignored) {
                }
                if (handle.soundPlayer == player) {
                    handle.soundPlayer = null;
                }
                return true;
            });
            mp.prepareAsync();
        } catch (Throwable t) {
            XposedCompat.debug("playOpenToneAsync failed: " + t.getMessage());
        }
    }

    private static void setFieldViewVisibility(Class<?> cls, Object target, String fieldName, int vis) {
        try {
            Field f = findField(cls, fieldName);
            Object v = f != null ? f.get(target) : null;
            if (v instanceof View) {
                ((View) v).setVisibility(vis);
            }
        } catch (Throwable ignored) {
        }
    }

    private static boolean isPanelEnabled() {
        ConfigStore.HookConfig cfg = sCfg;
        if (cfg == null) return true;
        cfg.reload(false);
        return cfg.myDevicesPanel;
    }

    private static boolean isOpenPopupHookEnabled() {
        ConfigStore.HookConfig cfg = sCfg;
        if (cfg == null) return true;
        cfg.reload(false);
        return cfg.openCasePopup || cfg.myDevicesPanel;
    }

    private static boolean isArtworkEnabled() {
        ConfigStore.HookConfig cfg = sCfg;
        if (cfg == null) return true;
        cfg.reload(false);
        return cfg.nativeArtwork;
    }

    private static boolean isFluidCloudEnabled() {
        ConfigStore.HookConfig cfg = sCfg;
        if (cfg == null) return true;
        cfg.reload(false);
        return cfg.fluidCloudCapsule;
    }

    private static boolean isSonyIntent(Context ctx, Intent intent) {
        if (intent == null) return false;
        try {
            BluetoothDevice dev = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
            if (isSonyDeviceOrState(ctx, dev)) return true;
        } catch (Throwable ignored) {
        }
        String[] keys = {
                "device_mac_info", "device_id",
                "device_address", "mac", "address", "bluetooth_address", "deviceAddress"
        };
        for (String k : keys) {
            try {
                String v = intent.getStringExtra(k);
                if (v != null && isSonyMac(ctx, v)) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    private static boolean isSonyDeviceOrState(Context ctx, BluetoothDevice dev) {
        if (dev == null) return false;
        if (SonyDeviceDetector.isSonyMacOrBonded(dev)) {
            return true;
        }
        String mac = safeAddress(dev);
        return !mac.isEmpty() && isSonyMac(ctx, mac);
    }

    private static boolean isSonyMac(Context ctx, String mac) {
        if (mac == null || mac.trim().isEmpty()) {
            return false;
        }
        String upper = mac.trim().toUpperCase(Locale.US);
        if (ctx != null) {
            ConfigStore.HeadsetState st = ConfigStore.readGlobalState(ctx);
            if (st.connected && st.mac != null && upper.equals(st.mac.toUpperCase(Locale.US))) {
                return true;
            }
        }
        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter != null && BluetoothAdapter.checkBluetoothAddress(upper)) {
                BluetoothDevice dev = adapter.getRemoteDevice(upper);
                if (SonyDeviceDetector.isSonyMacOrBonded(dev)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static boolean isLikelySonyModelName(String raw) {
        return SonyDeviceDetector.isSonyName(raw);
    }

    private static SonyCtx buildSonyCtx(Context ctx, BluetoothDevice dev, String mac, String fallbackModel) {
        int color = -1;
        String model = "";
        if (sCfg != null && sCfg.customModelOverride != null && !sCfg.customModelOverride.trim().isEmpty()) {
            model = sCfg.customModelOverride.trim();
        }
        if (ctx != null) {
            ConfigStore.HeadsetState st = ConfigStore.readGlobalState(ctx);
            if (st.connected && (mac == null || mac.isEmpty() || mac.equalsIgnoreCase(st.mac))) {
                color = st.colorCode;
                if (model.isEmpty()) {
                    model = st.effectiveModelName();
                }
            }
        }
        if (model.isEmpty() && dev != null) {
            try {
                String n = dev.getName();
                if (n != null && !"null".equalsIgnoreCase(n.trim()) && !n.trim().isEmpty()) {
                    model = SonyDeviceDetector.normalizeModelName(n);
                }
            } catch (Throwable ignored) {
            }
        }
        model = sanitizeModel(model, "");
        if (model.isEmpty() && fallbackModel != null && !fallbackModel.trim().isEmpty()) {
            model = sanitizeModel(SonyDeviceDetector.normalizeModelName(fallbackModel), "");
        }
        if (model.isEmpty()) {
            BluetoothDevice fallbackDev = resolveFallbackSonyDevice(ctx);
            if (fallbackDev != null) {
                try {
                    String n = fallbackDev.getName();
                    if (n != null && !n.trim().isEmpty() && !"null".equalsIgnoreCase(n.trim())) {
                        model = SonyDeviceDetector.normalizeModelName(n);
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        model = sanitizeModel(model, "Sony");
        return new SonyCtx(mac != null ? mac : "", model, color);
    }

    private static String resolveSonyModel(Context ctx, BluetoothDevice dev, String mac) {
        return buildSonyCtx(ctx, dev, mac, null).model;
    }

    private static String buildWebpFileName(String model, int colorCode, boolean isCapsule) {
        String safe = (model == null ? "sony" : model.toLowerCase(Locale.US).replaceAll("[^a-z0-9]+", "_"));
        if (safe.isEmpty()) safe = "sony";
        return "sony_" + safe + "_" + (colorCode >= 0 ? colorCode : "def") + (isCapsule ? "_cap" : "") + ".webp";
    }

    private static Context safeContext(Field ctxField, Object obj) {
        if (ctxField != null) {
            try {
                Object v = ctxField.get(obj);
                if (v instanceof Context) return (Context) v;
            } catch (Throwable ignored) {
            }
        }
        return sAppContext;
    }

    private static String safeStringField(Field f, Object obj) {
        if (f == null || obj == null) return "";
        try {
            Object v = f.get(obj);
            return v instanceof String ? (String) v : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String safeAddress(BluetoothDevice dev) {
        if (dev == null) return "";
        try {
            String a = dev.getAddress();
            return a != null ? a.trim() : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static Field findField(Class<?> cls, String name) {
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
            }
        }
        return null;
    }

    private static Method findMethod(Class<?> cls, String name, Class<?>... params) {
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            try {
                Method m = c.getDeclaredMethod(name, params);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
            }
        }
        return null;
    }
}
