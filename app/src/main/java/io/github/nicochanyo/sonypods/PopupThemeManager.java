package io.github.nicochanyo.sonypods;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.webkit.MimeTypeMap;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Manages downloaded/local popup themes (`PersonalDress` official themes, Melody custom themes,
 * and local photos/videos) inside the module's private storage and syncs them safely via
 * {@link SonyAssetProvider} into {@code com.heytap.mydevices}'s local cache.
 */
public final class PopupThemeManager {
    private static final String DIR_ROOT = "popup_theme";
    private static final String DIR_ACTIVE = "active";
    private static final String DIR_STAGING = "staging";
    private static final String FILE_META = "meta.json";
    private static final String CACHE_DIR_MYDEVICES = "sonypods_theme";

    private static final ExecutorService SYNC_EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "SonyPods-ThemeSync");
        t.setDaemon(true);
        return t;
    });
    private static final ConcurrentHashMap<Long, Boolean> SYNC_IN_FLIGHT = new ConcurrentHashMap<>();

    private PopupThemeManager() {
    }

    public static final class PopupThemeMeta {
        public String themeId = "";
        public String title = "";
        public String source = "";
        public long versionTs = 0L;
        public String lightAnimFile = "";
        public String lightAnimExt = "";
        public String darkAnimFile = "";
        public String darkAnimExt = "";
        public String lightBgFile = "";
        public String lightBgExt = "";
        public String darkBgFile = "";
        public String darkBgExt = "";
        public String toneFile = "";
        public String previewFile = "";
        public String textColorLight = "";
        public String textColorDark = "";
        public String bgColorLight = "";
        public String bgColorDark = "";
        public int blurRadius = 0;
        public boolean hasForegroundMedia = true;
        public boolean isAlphaVideo = false;
        public boolean bgLoop = false;
        public int lightBgDark = -1;
        public int darkBgDark = -1;
        public int lightIntroDark = -1;
        public int darkIntroDark = -1;
        public int videoStartMs = 0;
        public int videoEndMs = -1;
        public int videoLoopMs = -1;
        public int closeDelayMs = 0;
        public int infoFadeInDelayMs = 0;
        public int componentUiMode = 0;
        public String maskColor = "";
        public String batteryTextColorLight = "";
        public String batteryTextColorDark = "";
        public String batteryFgColorLight = "";
        public String batteryFgColorDark = "";

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("themeId", nonNull(themeId));
                o.put("title", nonNull(title));
                o.put("source", nonNull(source));
                o.put("versionTs", versionTs);
                o.put("lightAnimFile", nonNull(lightAnimFile));
                o.put("lightAnimExt", nonNull(lightAnimExt));
                o.put("darkAnimFile", nonNull(darkAnimFile));
                o.put("darkAnimExt", nonNull(darkAnimExt));
                o.put("lightBgFile", nonNull(lightBgFile));
                o.put("lightBgExt", nonNull(lightBgExt));
                o.put("darkBgFile", nonNull(darkBgFile));
                o.put("darkBgExt", nonNull(darkBgExt));
                o.put("toneFile", nonNull(toneFile));
                o.put("previewFile", nonNull(previewFile));
                o.put("textColorLight", nonNull(textColorLight));
                o.put("textColorDark", nonNull(textColorDark));
                o.put("bgColorLight", nonNull(bgColorLight));
                o.put("bgColorDark", nonNull(bgColorDark));
                o.put("blurRadius", blurRadius);
                o.put("hasForegroundMedia", hasForegroundMedia);
                o.put("isAlphaVideo", isAlphaVideo);
                o.put("bgLoop", bgLoop);
                o.put("lightBgDark", lightBgDark);
                o.put("darkBgDark", darkBgDark);
                o.put("lightIntroDark", lightIntroDark);
                o.put("darkIntroDark", darkIntroDark);
                o.put("videoStartMs", videoStartMs);
                o.put("videoEndMs", videoEndMs);
                o.put("videoLoopMs", videoLoopMs);
                o.put("closeDelayMs", closeDelayMs);
                o.put("infoFadeInDelayMs", infoFadeInDelayMs);
                o.put("componentUiMode", componentUiMode);
                o.put("maskColor", nonNull(maskColor));
                o.put("batteryTextColorLight", nonNull(batteryTextColorLight));
                o.put("batteryTextColorDark", nonNull(batteryTextColorDark));
                o.put("batteryFgColorLight", nonNull(batteryFgColorLight));
                o.put("batteryFgColorDark", nonNull(batteryFgColorDark));
            } catch (Throwable ignored) {
            }
            return o;
        }

        public static PopupThemeMeta fromJson(String raw) {
            if (raw == null || raw.trim().isEmpty()) {
                return null;
            }
            try {
                JSONObject o = new JSONObject(raw);
                PopupThemeMeta m = new PopupThemeMeta();
                m.themeId = o.optString("themeId", "");
                m.title = o.optString("title", "");
                m.source = o.optString("source", "");
                m.versionTs = o.optLong("versionTs", 0L);
                m.lightAnimFile = o.optString("lightAnimFile", "");
                m.lightAnimExt = o.optString("lightAnimExt", "");
                m.darkAnimFile = o.optString("darkAnimFile", "");
                m.darkAnimExt = o.optString("darkAnimExt", "");
                m.lightBgFile = o.optString("lightBgFile", "");
                m.lightBgExt = o.optString("lightBgExt", "");
                m.darkBgFile = o.optString("darkBgFile", "");
                m.darkBgExt = o.optString("darkBgExt", "");
                m.toneFile = o.optString("toneFile", "");
                m.previewFile = o.optString("previewFile", "");
                m.textColorLight = o.optString("textColorLight", "");
                m.textColorDark = o.optString("textColorDark", "");
                m.bgColorLight = o.optString("bgColorLight", "");
                m.bgColorDark = o.optString("bgColorDark", "");
                m.blurRadius = o.optInt("blurRadius", 0);
                m.hasForegroundMedia = o.optBoolean("hasForegroundMedia", true);
                m.isAlphaVideo = o.optBoolean("isAlphaVideo", false);
                m.bgLoop = o.optBoolean("bgLoop", false);
                m.lightBgDark = o.optInt("lightBgDark", -1);
                m.darkBgDark = o.optInt("darkBgDark", -1);
                m.lightIntroDark = o.optInt("lightIntroDark", -1);
                m.darkIntroDark = o.optInt("darkIntroDark", -1);
                m.videoStartMs = o.optInt("videoStartMs", 0);
                m.videoEndMs = o.optInt("videoEndMs", -1);
                m.videoLoopMs = o.optInt("videoLoopMs", -1);
                m.closeDelayMs = o.optInt("closeDelayMs", 0);
                m.infoFadeInDelayMs = o.optInt("infoFadeInDelayMs", 0);
                m.componentUiMode = o.optInt("componentUiMode", 0);
                m.maskColor = o.optString("maskColor", "");
                m.batteryTextColorLight = o.optString("batteryTextColorLight", "");
                m.batteryTextColorDark = o.optString("batteryTextColorDark", "");
                m.batteryFgColorLight = o.optString("batteryFgColorLight", "");
                m.batteryFgColorDark = o.optString("batteryFgColorDark", "");
                return m;
            } catch (Throwable ignored) {
                return null;
            }
        }
    }

    public static final class InstallResult {
        public final boolean ok;
        public final String title;
        public final String error;

        public InstallResult(boolean ok, String title, String error) {
            this.ok = ok;
            this.title = nonNull(title);
            this.error = nonNull(error);
        }
    }

    public static File getActiveDir(Context ctx) {
        return new File(new File(ctx.getFilesDir(), DIR_ROOT), DIR_ACTIVE);
    }

    public static File getActiveSlotFile(Context ctx, String slot) {
        if (ctx == null || slot == null) {
            return null;
        }
        File dir = getActiveDir(ctx);
        if (!dir.isDirectory()) {
            return null;
        }
        if ("meta".equals(slot)) {
            File f = new File(dir, FILE_META);
            return f.isFile() ? f : null;
        }
        PopupThemeMeta meta = readMetaFromDir(dir);
        if (meta == null) {
            return null;
        }
        String fileName = resolveSlotFileName(meta, slot);
        if (fileName.isEmpty()) {
            return null;
        }
        File target = new File(dir, fileName);
        return (target.isFile() && target.length() > 0) ? target : null;
    }

    private static String resolveSlotFileName(PopupThemeMeta meta, String slot) {
        switch (slot) {
            case "light_anim":
                return nonNull(meta.lightAnimFile);
            case "dark_anim":
                return nonNull(meta.darkAnimFile);
            case "light_bg":
                return nonNull(meta.lightBgFile);
            case "dark_bg":
                return nonNull(meta.darkBgFile);
            case "tone":
                return nonNull(meta.toneFile);
            case "preview":
                return nonNull(meta.previewFile);
            default:
                return "";
        }
    }

    public static PopupThemeMeta readActiveMeta(Context ctx) {
        if (ctx == null) return null;
        return readMetaFromDir(getActiveDir(ctx));
    }

    private static PopupThemeMeta readMetaFromDir(File dir) {
        if (dir == null || !dir.isDirectory()) {
            return null;
        }
        File mf = new File(dir, FILE_META);
        if (!mf.isFile() || mf.length() <= 0) {
            return null;
        }
        try {
            byte[] data = readFileBytes(mf);
            return PopupThemeMeta.fromJson(new String(data, StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static InstallResult installFromMelodyPayloadBlocking(Context ctx, Intent payload) {
        if (ctx == null || payload == null) {
            return new InstallResult(false, "", "Invalid payload");
        }
        String themeId = nonNull(payload.getStringExtra(ConfigStore.EXTRA_THEME_ID));
        String title = nonNull(payload.getStringExtra(ConfigStore.EXTRA_THEME_TITLE));
        String source = nonNull(payload.getStringExtra(ConfigStore.EXTRA_THEME_SOURCE));
        if (source.isEmpty()) {
            source = "melody_official";
        }
        String animUrl = nonNull(payload.getStringExtra(ConfigStore.EXTRA_THEME_ANIM_URL));
        String darkAnimUrl = nonNull(payload.getStringExtra(ConfigStore.EXTRA_THEME_DARK_ANIM_URL));
        String previewUrl = nonNull(payload.getStringExtra(ConfigStore.EXTRA_THEME_PREVIEW_URL));
        String toneUrl = nonNull(payload.getStringExtra(ConfigStore.EXTRA_THEME_TONE_URL));
        String localUriStr = nonNull(payload.getStringExtra(ConfigStore.EXTRA_THEME_LOCAL_URI));
        String lightZipUriStr = nonNull(payload.getStringExtra(ConfigStore.EXTRA_THEME_LIGHT_ZIP_URI));
        String darkZipUriStr = nonNull(payload.getStringExtra(ConfigStore.EXTRA_THEME_DARK_ZIP_URI));
        String toneLocalUriStr = nonNull(payload.getStringExtra(ConfigStore.EXTRA_THEME_TONE_LOCAL_URI));
        if (localUriStr.isEmpty() && payload.getData() != null) {
            localUriStr = payload.getData().toString();
        }
        int blurRadius = Math.max(0, Math.min(50, payload.getIntExtra(ConfigStore.EXTRA_THEME_BLUR, 0)));

        if (title.isEmpty()) {
            title = !themeId.isEmpty() ? ("Theme #" + themeId) : "Custom Theme";
        }

        File rootDir = new File(ctx.getFilesDir(), DIR_ROOT);
        File staging = new File(rootDir, DIR_STAGING);
        deleteRecursive(staging);
        if (!staging.mkdirs() && !staging.isDirectory()) {
            return new InstallResult(false, title, "Cannot create staging directory");
        }

        PopupThemeMeta meta = new PopupThemeMeta();
        meta.themeId = themeId.isEmpty() ? ("theme_" + System.currentTimeMillis()) : themeId;
        meta.title = title;
        meta.source = source;
        meta.versionTs = System.currentTimeMillis();
        meta.blurRadius = blurRadius;

        try {
            if (!localUriStr.isEmpty()) {
                Uri localUri = Uri.parse(localUriStr);
                boolean imported = importLocalMediaToStaging(ctx, localUri, staging, meta);
                if (!imported) {
                    deleteRecursive(staging);
                    return new InstallResult(false, title, "Failed to read selected media");
                }
            } else {
                boolean hasAnyRemote = false;
                if (!lightZipUriStr.isEmpty() || !animUrl.isEmpty()) {
                    File rawLight = new File(staging, "raw_light.bin");
                    boolean okLight = (!lightZipUriStr.isEmpty() && copyUriToFile(ctx, lightZipUriStr, rawLight))
                            || (!animUrl.isEmpty() && downloadUrlToFile(animUrl, rawLight));
                    if (okLight) {
                        hasAnyRemote |= processDownloadedAsset(rawLight, false, staging, meta);
                        rawLight.delete();
                    }
                }
                if (!darkZipUriStr.isEmpty() || (!darkAnimUrl.isEmpty() && !darkAnimUrl.equals(animUrl))) {
                    File rawDark = new File(staging, "raw_dark.bin");
                    boolean okDark = (!darkZipUriStr.isEmpty() && copyUriToFile(ctx, darkZipUriStr, rawDark))
                            || (!darkAnimUrl.isEmpty() && !darkAnimUrl.equals(animUrl) && downloadUrlToFile(darkAnimUrl, rawDark));
                    if (okDark) {
                        hasAnyRemote |= processDownloadedAsset(rawDark, true, staging, meta);
                        rawDark.delete();
                    }
                }
                if (!hasAnyRemote && !previewUrl.isEmpty()) {
                    File rawPreview = new File(staging, "raw_preview.bin");
                    if (downloadUrlToFile(previewUrl, rawPreview)) {
                        hasAnyRemote |= processDownloadedAsset(rawPreview, false, staging, meta);
                        rawPreview.delete();
                    }
                }
                if (!toneLocalUriStr.isEmpty() || !toneUrl.isEmpty()) {
                    String toneExt = guessUrlExtension(!toneUrl.isEmpty() ? toneUrl : toneLocalUriStr, "mp3");
                    File tf = new File(staging, "tone." + toneExt);
                    boolean okTone = (!toneLocalUriStr.isEmpty() && copyUriToFile(ctx, toneLocalUriStr, tf))
                            || (!toneUrl.isEmpty() && downloadUrlToFile(toneUrl, tf));
                    if (okTone) {
                        meta.toneFile = tf.getName();
                    }
                }
                if (!hasAnyRemote) {
                    deleteRecursive(staging);
                    return new InstallResult(false, title, "Failed to download theme assets");
                }
            }

            if (meta.lightAnimFile.isEmpty() && !meta.darkAnimFile.isEmpty()) {
                meta.lightAnimFile = meta.darkAnimFile;
                meta.lightAnimExt = meta.darkAnimExt;
            }
            if (meta.lightBgFile.isEmpty() && !meta.darkBgFile.isEmpty()) {
                meta.lightBgFile = meta.darkBgFile;
                meta.lightBgExt = meta.darkBgExt;
            }

            File metaFile = new File(staging, FILE_META);
            writeFileBytes(metaFile, meta.toJson().toString(2).getBytes(StandardCharsets.UTF_8));

            File active = getActiveDir(ctx);
            deleteRecursive(active);
            if (!staging.renameTo(active)) {
                copyDirectory(staging, active);
                deleteRecursive(staging);
            }

            persistAppliedThemeConfig(ctx, meta);
            broadcastThemeUpdated(ctx, meta.themeId, meta.versionTs);
            return new InstallResult(true, meta.title, "");
        } catch (Throwable t) {
            deleteRecursive(staging);
            XposedCompat.log("PopupThemeManager install error: " + t.getMessage());
            return new InstallResult(false, title, String.valueOf(t.getMessage()));
        }
    }

    public static InstallResult installFromLocalUriBlocking(Context ctx, Uri uri, String displayTitle) {
        Intent i = new Intent(ConfigStore.ACTION_APPLY_POPUP_THEME);
        i.putExtra(ConfigStore.EXTRA_THEME_ID, "local_" + System.currentTimeMillis());
        i.putExtra(ConfigStore.EXTRA_THEME_TITLE, displayTitle != null ? displayTitle : "自訂彈窗主題");
        i.putExtra(ConfigStore.EXTRA_THEME_SOURCE, "local");
        i.putExtra(ConfigStore.EXTRA_THEME_LOCAL_URI, uri != null ? uri.toString() : "");
        return installFromMelodyPayloadBlocking(ctx, i);
    }

    public static void clearTheme(Context ctx) {
        if (ctx == null) return;
        deleteRecursive(getActiveDir(ctx));
        ConfigStore.AppPrefs ap = ConfigStore.openAppPrefs(ctx);
        ConfigStore.SettingsData sd = ConfigStore.loadFromPrefs(ap.prefs);
        sd.popupThemeId = "";
        sd.popupThemeTitle = "";
        sd.popupThemeVersion = System.currentTimeMillis();
        ConfigStore.saveLocal(ap.prefs, sd);
        ConfigStore.pushRemote(sd);
        broadcastThemeUpdated(ctx, "", sd.popupThemeVersion);
    }

    public static void updateToneOnlyIfActive(Context ctx, String themeId, String toneUrl) {
        if (ctx == null || toneUrl == null || toneUrl.trim().isEmpty()) return;
        File active = getActiveDir(ctx);
        PopupThemeMeta meta = readMetaFromDir(active);
        if (meta == null) return;
        if (themeId != null && !themeId.isEmpty() && !themeId.equals(meta.themeId)) return;
        String ext = guessUrlExtension(toneUrl, "mp3");
        File tf = new File(active, "tone." + ext);
        if (downloadUrlToFile(toneUrl, tf)) {
            meta.toneFile = tf.getName();
            meta.versionTs = System.currentTimeMillis();
            writeFileBytes(new File(active, FILE_META), meta.toJson().toString().getBytes(StandardCharsets.UTF_8));
            persistAppliedThemeConfig(ctx, meta);
            broadcastThemeUpdated(ctx, meta.themeId, meta.versionTs);
        }
    }

    private static void persistAppliedThemeConfig(Context ctx, PopupThemeMeta meta) {
        try {
            ConfigStore.AppPrefs ap = ConfigStore.openAppPrefs(ctx);
            ConfigStore.SettingsData sd = ConfigStore.loadFromPrefs(ap.prefs);
            sd.popupThemeId = meta.themeId;
            sd.popupThemeTitle = meta.title;
            sd.popupThemeVersion = meta.versionTs;
            ConfigStore.saveLocal(ap.prefs, sd);
            ConfigStore.pushRemote(sd);
        } catch (Throwable t) {
            XposedCompat.debug("persistAppliedThemeConfig failed: " + t.getMessage());
        }
    }

    private static void broadcastThemeUpdated(Context ctx, String themeId, long versionTs) {
        String[] slots = {"status", "meta", "light_anim", "dark_anim", "light_bg", "dark_bg", "tone", "preview"};
        for (String slot : slots) {
            try {
                ctx.grantUriPermission("com.heytap.mydevices",
                        SonyAssetProvider.buildThemeSlotUri(slot),
                        Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Throwable ignored) {
            }
        }
        String[] pkgs = {"com.heytap.mydevices", "com.oplus.melody", ctx.getPackageName()};
        for (String pkg : pkgs) {
            try {
                Intent i = new Intent(ConfigStore.ACTION_POPUP_THEME_UPDATED);
                i.setPackage(pkg);
                i.putExtra(ConfigStore.EXTRA_THEME_ID, nonNull(themeId));
                i.putExtra(ConfigStore.EXTRA_THEME_VERSION, versionTs);
                if ("com.heytap.mydevices".equals(pkg)) {
                    try {
                        i.setClipData(android.content.ClipData.newRawUri(
                                "theme", SonyAssetProvider.buildThemeSlotUri("status")));
                        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    } catch (Throwable ignored) {
                    }
                }
                ctx.sendBroadcast(i);
            } catch (Throwable ignored) {
            }
        }
    }

    // ==================== MyDevices Cross-Process Cache ====================

    public static File getMyDevicesCacheDir(Context ctx) {
        return new File(ctx.getCacheDir(), CACHE_DIR_MYDEVICES);
    }

    public static PopupThemeMeta readMyDevicesCachedTheme(Context ctx, long expectedVersion) {
        if (ctx == null) return null;
        File dir = getMyDevicesCacheDir(ctx);
        PopupThemeMeta meta = readMetaFromDir(dir);
        if (meta == null) return null;
        if (expectedVersion > 0L && meta.versionTs != expectedVersion) {
            return null;
        }
        return meta;
    }

    public static File getMyDevicesCachedSlotFile(Context ctx, String fileName) {
        if (ctx == null || fileName == null || fileName.isEmpty()) {
            return null;
        }
        File f = new File(getMyDevicesCacheDir(ctx), fileName);
        return (f.isFile() && f.length() > 0) ? f : null;
    }

    public static void clearMyDevicesCache(Context ctx) {
        if (ctx != null) {
            deleteRecursive(getMyDevicesCacheDir(ctx));
        }
    }

    private static volatile long sLastStatusPollMs = 0L;

    public static final class CallerThemePrefs {
        public String themeId = "";
        public long versionTs = 0L;
        public int renderMode = ConfigStore.POPUP_THEME_MODE_FULL;
        public boolean sound = true;
    }

    public static CallerThemePrefs readMyDevicesCallerPrefs(Context ctx) {
        CallerThemePrefs p = new CallerThemePrefs();
        if (ctx == null) return p;
        File pf = new File(getMyDevicesCacheDir(ctx), "prefs.json");
        if (pf.isFile() && pf.length() > 0) {
            try {
                JSONObject o = new JSONObject(new String(readFileBytes(pf), StandardCharsets.UTF_8));
                p.themeId = o.optString("themeId", "");
                p.versionTs = o.optLong("versionTs", 0L);
                p.renderMode = ConfigStore.normalizePopupThemeRenderMode(
                        o.optInt("renderMode", ConfigStore.POPUP_THEME_MODE_FULL));
                p.sound = o.optBoolean("sound", true);
            } catch (Throwable ignored) {
            }
        }
        return p;
    }

    private static void writeCallerPrefs(File dir, String themeId, long versionTs, int renderMode, boolean sound) {
        try {
            if (!dir.isDirectory()) dir.mkdirs();
            JSONObject o = new JSONObject();
            o.put("themeId", nonNull(themeId));
            o.put("versionTs", versionTs);
            o.put("renderMode", ConfigStore.normalizePopupThemeRenderMode(renderMode));
            o.put("sound", sound);
            writeFileBytes(new File(dir, "prefs.json"), o.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
        }
    }

    public static void checkAndSyncFromProviderAsync(Context ctx, boolean force, Runnable onChanged) {
        if (ctx == null) return;
        long now = android.os.SystemClock.elapsedRealtime();
        if (!force && sLastStatusPollMs != 0L && (now - sLastStatusPollMs) < 1500L) {
            return;
        }
        sLastStatusPollMs = now;
        final Context appCtx = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        if (SYNC_IN_FLIGHT.putIfAbsent(-1L, Boolean.TRUE) != null) {
            return;
        }
        SYNC_EXEC.execute(() -> {
            boolean changed = false;
            try {
                CallerThemePrefs remote = queryRemoteStatus(appCtx);
                if (remote == null) {
                    return;
                }
                CallerThemePrefs localPrefs = readMyDevicesCallerPrefs(appCtx);
                PopupThemeMeta localMeta = readMetaFromDir(getMyDevicesCacheDir(appCtx));
                if (remote.themeId.isEmpty()) {
                    if (localMeta != null || !localPrefs.themeId.isEmpty()) {
                        clearMyDevicesCache(appCtx);
                        changed = true;
                    }
                    return;
                }
                boolean needFullSync = (localMeta == null)
                        || !remote.themeId.equals(localMeta.themeId)
                        || (remote.versionTs > 0L && remote.versionTs != localMeta.versionTs);
                if (needFullSync) {
                    if (copyFullThemeFromProvider(appCtx, remote)) {
                        changed = true;
                    }
                } else if (remote.renderMode != localPrefs.renderMode || remote.sound != localPrefs.sound) {
                    writeCallerPrefs(getMyDevicesCacheDir(appCtx),
                            remote.themeId, remote.versionTs, remote.renderMode, remote.sound);
                    changed = true;
                }
            } catch (Throwable t) {
                XposedCompat.debug("checkAndSyncFromProviderAsync failed: " + t.getMessage());
            } finally {
                SYNC_IN_FLIGHT.remove(-1L);
                if (changed && onChanged != null) {
                    try {
                        onChanged.run();
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
    }

    private static CallerThemePrefs queryRemoteStatus(Context ctx) {
        try (android.database.Cursor c = ctx.getContentResolver().query(
                SonyAssetProvider.buildThemeSlotUri("status"), null, null, null, null)) {
            if (c == null || !c.moveToFirst()) return null;
            CallerThemePrefs p = new CallerThemePrefs();
            p.themeId = nonNull(c.getString(0));
            p.versionTs = c.getLong(2);
            p.renderMode = ConfigStore.normalizePopupThemeRenderMode(c.getInt(3));
            p.sound = c.getInt(4) != 0;
            return p;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean copyFullThemeFromProvider(Context appCtx, CallerThemePrefs remote) {
        PopupThemeMeta meta = fetchMetaViaProvider(appCtx);
        if (meta == null) {
            clearMyDevicesCache(appCtx);
            return false;
        }
        File staging = new File(appCtx.getCacheDir(), CACHE_DIR_MYDEVICES + "_tmp");
        deleteRecursive(staging);
        staging.mkdirs();
        String[][] slots = {
                {"light_anim", meta.lightAnimFile},
                {"dark_anim", meta.darkAnimFile},
                {"light_bg", meta.lightBgFile},
                {"dark_bg", meta.darkBgFile},
                {"tone", meta.toneFile},
                {"preview", meta.previewFile}
        };
        for (String[] pair : slots) {
            if (pair[1] != null && !pair[1].isEmpty()) {
                File dst = new File(staging, pair[1]);
                copyProviderSlotToFile(appCtx, pair[0], dst);
            }
        }
        writeFileBytes(new File(staging, FILE_META),
                meta.toJson().toString().getBytes(StandardCharsets.UTF_8));
        writeCallerPrefs(staging, meta.themeId, meta.versionTs, remote.renderMode, remote.sound);
        File target = getMyDevicesCacheDir(appCtx);
        deleteRecursive(target);
        if (!staging.renameTo(target)) {
            copyDirectory(staging, target);
            deleteRecursive(staging);
        }
        return true;
    }

    public static void syncThemeToCallerCacheAsync(Context ctx, long expectedVersion, Runnable onComplete) {
        checkAndSyncFromProviderAsync(ctx, true, onComplete);
    }

    private static PopupThemeMeta fetchMetaViaProvider(Context ctx) {
        try (InputStream is = ctx.getContentResolver().openInputStream(SonyAssetProvider.buildThemeSlotUri("meta"))) {
            if (is == null) return null;
            byte[] data = readAllBytes(is);
            return PopupThemeMeta.fromJson(new String(data, StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean copyProviderSlotToFile(Context ctx, String slot, File dst) {
        try (InputStream is = ctx.getContentResolver().openInputStream(SonyAssetProvider.buildThemeSlotUri(slot))) {
            if (is == null) return false;
            try (FileOutputStream fos = new FileOutputStream(dst)) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = is.read(buf)) > 0) {
                    fos.write(buf, 0, n);
                }
                fos.flush();
            }
            return dst.length() > 0;
        } catch (Throwable ignored) {
            dst.delete();
            return false;
        }
    }

    // ==================== Asset Unpacking & Classification ====================

    private static boolean importLocalMediaToStaging(
            Context ctx, Uri uri, File staging, PopupThemeMeta meta) {
        ContentResolver cr = ctx.getContentResolver();
        String mime = null;
        try {
            mime = cr.getType(uri);
        } catch (Throwable ignored) {
        }
        File temp = new File(staging, "local_import.tmp");
        try (InputStream is = cr.openInputStream(uri);
             FileOutputStream fos = new FileOutputStream(temp)) {
            if (is == null) return false;
            byte[] buf = new byte[16384];
            int n;
            while ((n = is.read(buf)) > 0) {
                fos.write(buf, 0, n);
            }
            fos.flush();
        } catch (Throwable t) {
            temp.delete();
            return false;
        }
        if (temp.length() <= 0) {
            temp.delete();
            return false;
        }
        String ext = sniffMediaExtension(temp, mime, uri.toString());
        if ("mp4".equals(ext)) {
            File dst = new File(staging, "light_bg.mp4");
            if (!temp.renameTo(dst)) return false;
            meta.lightBgFile = dst.getName();
            meta.lightBgExt = "mp4";
            meta.hasForegroundMedia = false;
            meta.isAlphaVideo = false;
            meta.bgLoop = true;
            meta.lightIntroDark = detectFileInfoZoneIsDark(dst, true);
            meta.lightBgDark = detectFileInfoZoneIsDark(dst, false);
            return true;
        }
        if ("json".equals(ext)) {
            File dst = new File(staging, "light_anim.json");
            if (!temp.renameTo(dst)) return false;
            meta.lightAnimFile = dst.getName();
            meta.lightAnimExt = "json";
            meta.hasForegroundMedia = true;
            return true;
        }
        File dst = new File(staging, "light_bg." + ext);
        if (!temp.renameTo(dst)) return false;
        meta.lightBgFile = dst.getName();
        meta.lightBgExt = ext;
        meta.hasForegroundMedia = false;
        meta.lightIntroDark = detectFileInfoZoneIsDark(dst, true);
        meta.lightBgDark = detectFileInfoZoneIsDark(dst, false);
        return true;
    }

    private static boolean processDownloadedAsset(
            File rawFile, boolean isDark, File staging, PopupThemeMeta meta) {
        if (rawFile == null || !rawFile.isFile() || rawFile.length() < 16) {
            return false;
        }
        if (isZipFile(rawFile)) {
            return unpackThemeZip(rawFile, isDark, staging, meta);
        }
        String ext = sniffMediaExtension(rawFile, null, rawFile.getName());
        String prefix = isDark ? "dark_" : "light_";
        if ("mp4".equals(ext) || "json".equals(ext) || "webp".equals(ext)) {
            File dst = new File(staging, prefix + "anim." + ext);
            if (!copyFile(rawFile, dst)) return false;
            if (isDark) {
                meta.darkAnimFile = dst.getName();
                meta.darkAnimExt = ext;
            } else {
                meta.lightAnimFile = dst.getName();
                meta.lightAnimExt = ext;
            }
            if ("mp4".equals(ext) && looksLikeAlphaSplitVideo(dst)) {
                meta.isAlphaVideo = true;
            }
            meta.hasForegroundMedia = true;
            return true;
        }
        File dst = new File(staging, prefix + "bg." + ext);
        if (!copyFile(rawFile, dst)) return false;
        if (isDark) {
            meta.darkBgFile = dst.getName();
            meta.darkBgExt = ext;
        } else {
            meta.lightBgFile = dst.getName();
            meta.lightBgExt = ext;
        }
        meta.hasForegroundMedia = false;
        return true;
    }

    private static boolean unpackThemeZip(
            File zipFile, boolean isDark, File staging, PopupThemeMeta meta) {
        String subName = isDark ? "unzip_dark" : "unzip_light";
        File unzipDir = new File(staging, subName);
        unzipDir.mkdirs();
        List<File> unpacked = new ArrayList<>();
        try {
            String baseCanon = unzipDir.getCanonicalPath() + File.separator;
            try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(new FileInputStream(zipFile)))) {
                ZipEntry entry;
                byte[] buf = new byte[65536];
                while ((entry = zis.getNextEntry()) != null) {
                    if (entry.isDirectory()) {
                        continue;
                    }
                    File out = new File(unzipDir, entry.getName());
                    String outCanon = out.getCanonicalPath();
                    if (!outCanon.startsWith(baseCanon)) {
                        continue;
                    }
                    File parent = out.getParentFile();
                    if (parent != null && !parent.exists()) {
                        parent.mkdirs();
                    }
                    try (FileOutputStream fos = new FileOutputStream(out)) {
                        int n;
                        while ((n = zis.read(buf)) > 0) {
                            fos.write(buf, 0, n);
                        }
                    }
                    unpacked.add(out);
                }
            }
        } catch (Throwable t) {
            XposedCompat.debug("unpackThemeZip failed: " + t.getMessage());
            deleteRecursive(unzipDir);
            return false;
        }
        if (unpacked.isEmpty()) {
            deleteRecursive(unzipDir);
            return false;
        }

        // Parse optional config.json (supports top-level and discoveryStates.connectedState wrapper)
        String cfgBgImagePath = "";
        String cfgBgVideoPath = "";
        String cfgFgAnimPath = "";
        for (File f : unpacked) {
            if ("config.json".equalsIgnoreCase(f.getName())) {
                try {
                    JSONObject cfg = new JSONObject(new String(readFileBytes(f), StandardCharsets.UTF_8));
                    parseConfigColors(cfg, meta);
                    JSONObject stateCfg = cfg;
                    JSONObject ds = cfg.optJSONObject("discoveryStates");
                    if (ds != null) {
                        JSONObject cs = ds.optJSONObject("connectedState");
                        if (cs != null) {
                            stateCfg = cs;
                            parseConfigColors(stateCfg, meta);
                        }
                    }
                    cfgBgImagePath = firstNonEmpty(
                            extractResPath(stateCfg.optJSONObject("bgImageRes")),
                            extractResPath(stateCfg.optJSONObject("backgroundDressImageRes")),
                            extractResPath(stateCfg.optJSONObject("mBgImageRes")));
                    JSONObject bgVidObj = stateCfg.optJSONObject("bgVideoRes");
                    if (bgVidObj == null) bgVidObj = stateCfg.optJSONObject("mBgVideoRes");
                    if (bgVidObj == null) bgVidObj = cfg.optJSONObject("videoRes");
                    if (bgVidObj == null) bgVidObj = cfg.optJSONObject("mVideoRes");
                    cfgBgVideoPath = extractResPath(bgVidObj);
                    if (!isDark) {
                        meta.bgLoop = bgVidObj != null
                                && (bgVidObj.optBoolean("loop", false) || bgVidObj.optBoolean("isLoop", false));
                        meta.videoStartMs = stateCfg.has("startTime")
                                ? stateCfg.optInt("startTime", 0)
                                : cfg.optInt("startTime", 0);
                        meta.videoEndMs = stateCfg.has("endTime")
                                ? stateCfg.optInt("endTime", -1)
                                : cfg.optInt("endTime", -1);
                        meta.videoLoopMs = stateCfg.has("loopTime")
                                ? stateCfg.optInt("loopTime", -1)
                                : cfg.optInt("loopTime", -1);
                        meta.closeDelayMs = stateCfg.has("closeDelay")
                                ? stateCfg.optInt("closeDelay", 0)
                                : cfg.optInt("closeDelay", 0);
                        meta.infoFadeInDelayMs = stateCfg.has("infoFadeInDelay")
                                ? stateCfg.optInt("infoFadeInDelay", 0)
                                : cfg.optInt("infoFadeInDelay", 0);
                        meta.componentUiMode = stateCfg.has("componentUiMode")
                                ? stateCfg.optInt("componentUiMode", 0)
                                : cfg.optInt("componentUiMode", 0);
                        String mask = firstNonEmpty(stateCfg.optString("maskColor", ""), cfg.optString("maskColor", ""));
                        if (!mask.isEmpty()) meta.maskColor = mask;
                    }
                    cfgFgAnimPath = firstNonEmpty(
                            extractResPath(stateCfg.optJSONObject("fgAnimRes")),
                            extractResPath(stateCfg.optJSONObject("foregroundDressImageRes")),
                            extractResPath(stateCfg.optJSONObject("capsuleVideoRes")),
                            extractResPath(stateCfg.optJSONObject("mFgAnimRes")));
                    if (stateCfg.has("showEarphoneImageRes") && !stateCfg.optBoolean("showEarphoneImageRes", true)) {
                        meta.hasForegroundMedia = true;
                    }
                } catch (Throwable ignored) {
                }
                break;
            }
        }

        File bgVideoFile = resolveExactZipPath(unzipDir, unpacked, cfgBgVideoPath, isDark);
        File bgImageFile = resolveExactZipPath(unzipDir, unpacked, cfgBgImagePath, isDark);
        File fgAnimFile = resolveExactZipPath(unzipDir, unpacked, cfgFgAnimPath, isDark);

        File chosenBg = bgVideoFile != null ? bgVideoFile : bgImageFile;
        File chosenAnim = (fgAnimFile != null && !fgAnimFile.equals(chosenBg)) ? fgAnimFile : null;
        if ("melody_official".equals(meta.source) && chosenAnim != null) {
            String animLow = chosenAnim.getName().toLowerCase(Locale.US);
            if (!animLow.endsWith(".json")) {
                // Official OPPO theme fgAnimRes bakes OPPO Enco X3 earbuds into connected_foreground.webp;
                // strip hardware-specific renders so SonyPods always displays Sony's own headset artwork.
                chosenAnim = null;
            }
        }

        if (chosenBg == null && chosenAnim == null) {
            // Fallback scan by role, keeping foreground/earbuds graphics out of background slots
            List<File> bgVideos = new ArrayList<>();
            List<File> bgImages = new ArrayList<>();
            List<File> fgAnims = new ArrayList<>();
            for (File f : unpacked) {
                String n = f.getName().toLowerCase(Locale.US);
                boolean isFgOrBuds = n.contains("fg") || n.contains("foreground") || n.contains("alpha")
                        || n.contains("box") || n.contains("buds") || n.contains("earphone") || n.contains("earbud");
                if (n.endsWith(".json") && !n.equals("config.json") && !n.equals("strings.json")) {
                    fgAnims.add(f);
                } else if (n.endsWith(".mp4")) {
                    if (isFgOrBuds) {
                        fgAnims.add(f);
                    } else {
                        bgVideos.add(f);
                    }
                } else if (n.endsWith(".webp") || n.endsWith(".png") || n.endsWith(".jpg") || n.endsWith(".jpeg")) {
                    if (isFgOrBuds) {
                        fgAnims.add(f);
                    } else {
                        bgImages.add(f);
                    }
                }
            }
            Comparator<File> bySizeDesc = (a, b) -> Long.compare(b.length(), a.length());
            Collections.sort(bgVideos, bySizeDesc);
            Collections.sort(bgImages, bySizeDesc);
            Collections.sort(fgAnims, bySizeDesc);
            if (!bgVideos.isEmpty()) {
                chosenBg = bgVideos.get(0);
            } else if (!bgImages.isEmpty()) {
                chosenBg = bgImages.get(0);
            }
            for (File f : fgAnims) {
                if (!f.equals(chosenBg)) {
                    chosenAnim = f;
                    break;
                }
            }
        }

        boolean saved = false;
        String prefix = isDark ? "dark_" : "light_";
        if (chosenBg != null && chosenBg.isFile()) {
            String ext = getFileExt(chosenBg.getName(), "png");
            File dst = new File(staging, prefix + "bg." + ext);
            if (copyFile(chosenBg, dst)) {
                int introDarkFlag = detectFileInfoZoneIsDark(dst, true);
                int bottomDarkFlag = detectFileInfoZoneIsDark(dst, false);
                if (isDark) {
                    meta.darkBgFile = dst.getName();
                    meta.darkBgExt = ext;
                    meta.darkIntroDark = introDarkFlag;
                    meta.darkBgDark = bottomDarkFlag;
                } else {
                    meta.lightBgFile = dst.getName();
                    meta.lightBgExt = ext;
                    meta.lightIntroDark = introDarkFlag;
                    meta.lightBgDark = bottomDarkFlag;
                }
                saved = true;
            }
        }
        if (chosenAnim != null && chosenAnim.isFile() && !chosenAnim.equals(chosenBg)) {
            String ext = getFileExt(chosenAnim.getName(), "mp4");
            File dst = new File(staging, prefix + "anim." + ext);
            if (copyFile(chosenAnim, dst)) {
                if (isDark) {
                    meta.darkAnimFile = dst.getName();
                    meta.darkAnimExt = ext;
                } else {
                    meta.lightAnimFile = dst.getName();
                    meta.lightAnimExt = ext;
                }
                if ("mp4".equals(ext) && (chosenAnim.getName().toLowerCase(Locale.US).contains("alpha")
                        || looksLikeAlphaSplitVideo(dst))) {
                    meta.isAlphaVideo = true;
                }
                meta.hasForegroundMedia = true;
                saved = true;
            }
        } else if (!isDark) {
            meta.hasForegroundMedia = false;
        }
        deleteRecursive(unzipDir);
        return saved;
    }

    private static File resolveExactZipPath(File root, List<File> all, String relPath, boolean isDark) {
        if (relPath == null || relPath.trim().isEmpty()) {
            return null;
        }
        String clean = relPath.trim().replace('\\', '/');
        while (clean.startsWith("/")) clean = clean.substring(1);
        String[] nightTokens = isDark ? new String[]{"-night", "_night", ""} : new String[]{"", "-night", "_night"};
        for (String tok : nightTokens) {
            String candidate = clean.contains("{NIGHT}") ? clean.replace("{NIGHT}", tok) : clean;
            File direct = new File(root, candidate);
            if (direct.isFile()) return direct;
            if (!clean.contains("{NIGHT}")) break;
        }
        String baseName = new File(clean.replace("{NIGHT}", "")).getName();
        for (File f : all) {
            if (baseName.equalsIgnoreCase(f.getName())) return f;
        }
        return null;
    }

    private static String extractResPath(JSONObject obj) {
        if (obj == null) return "";
        String p = obj.optString("path", "");
        if (p.isEmpty()) p = obj.optString("mPath", "");
        return p.trim();
    }

    private static void parseConfigColors(JSONObject cfg, PopupThemeMeta meta) {
        JSONObject titleRes = cfg.optJSONObject("titleRes");
        if (titleRes == null) titleRes = cfg.optJSONObject("mTitleRes");
        if (titleRes != null) {
            String tc = firstNonEmpty(titleRes.optString("textColor", ""), titleRes.optString("mTextColor", ""));
            String tcn = firstNonEmpty(titleRes.optString("textColorNight", ""), titleRes.optString("mTextColorNight", ""));
            if (!tc.isEmpty() && meta.textColorLight.isEmpty()) meta.textColorLight = tc;
            if (!tcn.isEmpty() && meta.textColorDark.isEmpty()) meta.textColorDark = tcn;
        }
        JSONObject batteriesRes = cfg.optJSONObject("batteriesRes");
        if (batteriesRes == null) batteriesRes = cfg.optJSONObject("mBatteriesRes");
        if (batteriesRes != null) {
            String btc = firstNonEmpty(batteriesRes.optString("textColor", ""), batteriesRes.optString("mTextColor", ""));
            String btcn = firstNonEmpty(batteriesRes.optString("textColorNight", ""), batteriesRes.optString("mTextColorNight", ""));
            String bfc = firstNonEmpty(batteriesRes.optString("foregroundColor", ""), batteriesRes.optString("mForegroundColor", ""));
            String bfcn = firstNonEmpty(batteriesRes.optString("foregroundColorNight", ""), batteriesRes.optString("mForegroundColorNight", ""));
            if (!btc.isEmpty() && meta.batteryTextColorLight.isEmpty()) meta.batteryTextColorLight = btc;
            if (!btcn.isEmpty() && meta.batteryTextColorDark.isEmpty()) meta.batteryTextColorDark = btcn;
            if (!bfc.isEmpty() && meta.batteryFgColorLight.isEmpty()) meta.batteryFgColorLight = bfc;
            if (!bfcn.isEmpty() && meta.batteryFgColorDark.isEmpty()) meta.batteryFgColorDark = bfcn;
        }
        JSONObject bgRes = cfg.optJSONObject("bgImageRes");
        if (bgRes == null) bgRes = cfg.optJSONObject("mBgImageRes");
        if (bgRes != null) {
            String bc = firstNonEmpty(bgRes.optString("backgroundColor", ""), bgRes.optString("mBackgroundColor", ""));
            String bcn = firstNonEmpty(
                    bgRes.optString("backgroundColorNight", ""),
                    bgRes.optString("nightBackgroundColor", ""),
                    bgRes.optString("mBackgroundColorNight", ""));
            if (!bc.isEmpty() && meta.bgColorLight.isEmpty()) meta.bgColorLight = bc;
            if (!bcn.isEmpty() && meta.bgColorDark.isEmpty()) meta.bgColorDark = bcn;
        }
        JSONObject vidRes = cfg.optJSONObject("videoRes");
        if (vidRes == null) vidRes = cfg.optJSONObject("mVideoRes");
        if (vidRes != null) {
            String vbc = firstNonEmpty(vidRes.optString("backgroundColor", ""), vidRes.optString("mBackgroundColor", ""));
            String vbcn = firstNonEmpty(
                    vidRes.optString("nightBackgroundColor", ""),
                    vidRes.optString("backgroundColorNight", ""),
                    vidRes.optString("mBackgroundColorNight", ""));
            if (!vbc.isEmpty() && meta.bgColorLight.isEmpty()) meta.bgColorLight = vbc;
            if (!vbcn.isEmpty() && meta.bgColorDark.isEmpty()) meta.bgColorDark = vbcn;
        }
    }

    public static int detectFileBottomIsDark(File mediaFile) {
        return detectFileInfoZoneIsDark(mediaFile, false);
    }

    public static int detectFileInfoZoneIsDark(File mediaFile, boolean introPhase) {
        if (mediaFile == null || !mediaFile.isFile() || mediaFile.length() <= 0) {
            return -1;
        }
        Bitmap bmp = null;
        MediaMetadataRetriever mmr = null;
        try {
            String low = mediaFile.getName().toLowerCase(Locale.US);
            if (low.endsWith(".mp4")) {
                mmr = new MediaMetadataRetriever();
                mmr.setDataSource(mediaFile.getAbsolutePath());
                long targetUs = introPhase ? 2_000_000L : 5_000_000L;
                try {
                    String durStr = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                    if (durStr != null) {
                        long durMs = Long.parseLong(durStr.trim());
                        if (durMs > 200L) {
                            // Sample intro phase (~35%) vs resting phase (~92%)
                            targetUs = Math.max(0L, introPhase ? (durMs * 350L) : (durMs * 920L));
                        }
                    }
                } catch (Throwable ignored) {
                }
                bmp = mmr.getFrameAtTime(targetUs, MediaMetadataRetriever.OPTION_CLOSEST);
                if (bmp == null) {
                    bmp = mmr.getFrameAtTime(targetUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                }
                if (bmp == null) {
                    bmp = mmr.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                }
            } else {
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inSampleSize = 8;
                bmp = BitmapFactory.decodeFile(mediaFile.getAbsolutePath(), opts);
            }
            if (bmp == null) {
                return -1;
            }
            int w = bmp.getWidth();
            int h = bmp.getHeight();
            if (w <= 0 || h <= 0) {
                return -1;
            }
            // Both battery row and title live inside the lower info band (y = 52%..86%)
            int startY = (h * 52) / 100;
            int endY = Math.max(startY + 1, (h * 86) / 100);
            int rows = 8;
            int cols = 16;
            double totalLum = 0.0;
            int count = 0;
            for (int r = 0; r < rows; r++) {
                int y = startY + ((endY - startY) * r) / Math.max(1, rows - 1);
                if (y < 0) y = 0;
                if (y >= h) y = h - 1;
                for (int c = 0; c < cols; c++) {
                    int x = ((w - 1) * (c + 1)) / (cols + 1);
                    int px = bmp.getPixel(x, y);
                    int rr = (px >> 16) & 0xFF;
                    int gg = (px >> 8) & 0xFF;
                    int bb = px & 0xFF;
                    totalLum += 0.299 * rr + 0.587 * gg + 0.114 * bb;
                    count++;
                }
            }
            if (count <= 0) {
                return -1;
            }
            return (totalLum / count) < 140.0 ? 1 : 0;
        } catch (Throwable ignored) {
            return -1;
        } finally {
            if (bmp != null) {
                try {
                    bmp.recycle();
                } catch (Throwable ignored) {
                }
            }
            if (mmr != null) {
                try {
                    mmr.release();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static boolean looksLikeAlphaSplitVideo(File mp4File) {
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            mmr.setDataSource(mp4File.getAbsolutePath());
            String wStr = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
            String hStr = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
            if (wStr != null && hStr != null) {
                int w = Integer.parseInt(wStr.trim());
                int h = Integer.parseInt(hStr.trim());
                if (w > 0 && h > 0) {
                    // Melody alpha-packed MP4s pack RGB + Alpha side-by-side (2:1) or stacked (~1:2)
                    float ratio = (float) w / (float) h;
                    return ratio >= 1.75f || ratio <= 0.65f;
                }
            }
        } catch (Throwable ignored) {
        } finally {
            try {
                mmr.release();
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    private static boolean isZipFile(File f) {
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] h = new byte[4];
            return fis.read(h) == 4 && h[0] == 0x50 && h[1] == 0x4B && h[2] == 0x03 && h[3] == 0x04;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String sniffMediaExtension(File f, String mime, String uriHint) {
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] h = new byte[16];
            int n = fis.read(h);
            if (n >= 12 && h[4] == 'f' && h[5] == 't' && h[6] == 'y' && h[7] == 'p') {
                return "mp4";
            }
            if (n >= 4 && h[0] == (byte) 0x89 && h[1] == 'P' && h[2] == 'N' && h[3] == 'G') {
                return "png";
            }
            if (n >= 3 && h[0] == (byte) 0xFF && h[1] == (byte) 0xD8 && h[2] == (byte) 0xFF) {
                return "jpg";
            }
            if (n >= 12 && h[0] == 'R' && h[1] == 'I' && h[2] == 'F' && h[3] == 'F'
                    && h[8] == 'W' && h[9] == 'E' && h[10] == 'B' && h[11] == 'P') {
                return "webp";
            }
            if (n >= 1 && (h[0] == '{' || h[0] == '[')) {
                return "json";
            }
        } catch (Throwable ignored) {
        }
        if (mime != null) {
            if (mime.contains("video")) return "mp4";
            if (mime.contains("webp")) return "webp";
            if (mime.contains("jpeg")) return "jpg";
            if (mime.contains("json")) return "json";
            String fromMime = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime);
            if (fromMime != null && !fromMime.isEmpty()) return fromMime.toLowerCase(Locale.US);
        }
        if (uriHint != null) {
            String low = uriHint.toLowerCase(Locale.US);
            if (low.contains(".mp4")) return "mp4";
            if (low.contains(".webp")) return "webp";
            if (low.contains(".jpg") || low.contains(".jpeg")) return "jpg";
            if (low.contains(".json")) return "json";
        }
        return "png";
    }

    private static String guessUrlExtension(String url, String def) {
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

    private static String getFileExt(String name, String def) {
        if (name == null) return def;
        int dot = name.lastIndexOf('.');
        if (dot > 0 && dot < name.length() - 1) {
            return name.substring(dot + 1).toLowerCase(Locale.US);
        }
        return def;
    }

    private static boolean copyUriToFile(Context ctx, String uriStr, File dst) {
        if (ctx == null || uriStr == null || uriStr.isEmpty() || dst == null) {
            return false;
        }
        try {
            Uri uri = Uri.parse(uriStr);
            InputStream rawIs;
            if ("file".equalsIgnoreCase(uri.getScheme()) && uri.getPath() != null) {
                rawIs = new FileInputStream(new File(uri.getPath()));
            } else {
                rawIs = ctx.getContentResolver().openInputStream(uri);
            }
            if (rawIs == null) {
                return false;
            }
            try (InputStream is = rawIs;
                 BufferedOutputStream bos = new BufferedOutputStream(new FileOutputStream(dst))) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = is.read(buf)) > 0) {
                    bos.write(buf, 0, n);
                }
                bos.flush();
            }
            return dst.exists() && dst.length() > 0;
        } catch (Throwable t) {
            dst.delete();
            XposedCompat.debug("copyUriToFile failed: " + t.getMessage());
            return false;
        }
    }

    private static boolean downloadUrlToFile(String urlStr, File dst) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(15_000);
            conn.setReadTimeout(20_000);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", "SonyPods-ColorOS/1.0");
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                return false;
            }
            try (InputStream is = conn.getInputStream();
                 BufferedOutputStream bos = new BufferedOutputStream(new FileOutputStream(dst))) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = is.read(buf)) > 0) {
                    bos.write(buf, 0, n);
                }
                bos.flush();
            }
            return dst.exists() && dst.length() > 0;
        } catch (Throwable t) {
            dst.delete();
            XposedCompat.debug("downloadUrlToFile failed: " + t.getMessage());
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static byte[] readFileBytes(File f) {
        try (FileInputStream fis = new FileInputStream(f)) {
            return readAllBytes(fis);
        } catch (Throwable ignored) {
            return new byte[0];
        }
    }

    private static byte[] readAllBytes(InputStream is) {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) {
                baos.write(buf, 0, n);
            }
            return baos.toByteArray();
        } catch (Throwable ignored) {
            return new byte[0];
        }
    }

    private static void writeFileBytes(File dst, byte[] data) {
        try (FileOutputStream fos = new FileOutputStream(dst)) {
            fos.write(data);
            fos.flush();
        } catch (Throwable ignored) {
        }
    }

    private static boolean copyFile(File src, File dst) {
        try (FileInputStream fis = new FileInputStream(src);
             FileOutputStream fos = new FileOutputStream(dst)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = fis.read(buf)) > 0) {
                fos.write(buf, 0, n);
            }
            fos.flush();
            return dst.length() > 0;
        } catch (Throwable ignored) {
            dst.delete();
            return false;
        }
    }

    private static void copyDirectory(File src, File dst) {
        if (!src.isDirectory()) return;
        dst.mkdirs();
        File[] files = src.listFiles();
        if (files == null) return;
        for (File f : files) {
            File out = new File(dst, f.getName());
            if (f.isDirectory()) {
                copyDirectory(f, out);
            } else {
                copyFile(f, out);
            }
        }
    }

    private static void deleteRecursive(File target) {
        if (target == null || !target.exists()) return;
        if (target.isDirectory()) {
            File[] children = target.listFiles();
            if (children != null) {
                for (File c : children) {
                    deleteRecursive(c);
                }
            }
        }
        target.delete();
    }

    private static String nonNull(String s) {
        return s != null ? s : "";
    }

    private static String firstNonEmpty(String... vals) {
        for (String v : vals) {
            if (v != null && !v.trim().isEmpty()) {
                return v.trim();
            }
        }
        return "";
    }
}
