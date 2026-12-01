package io.github.nicochanyo.sonypods;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.util.LruCache;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Exported read-only ContentProvider serving cached official Sony PNG artwork
 * and optional user-picked custom PNG overrides across SELinux boundaries to
 * {@code com.heytap.mydevices} without filesystem permission issues.
 */
public final class SonyAssetProvider extends ContentProvider {
    public static final String AUTHORITY = ConfigStore.PKG_NAME + ".assets";
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final ExecutorService DIRECT_FETCH_EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "SonyPods-DirectArt");
        t.setDaemon(true);
        return t;
    });
    private static final Map<String, Boolean> DIRECT_IN_FLIGHT = new ConcurrentHashMap<>();
    private static final LruCache<String, Bitmap> MEM_CACHE = new LruCache<String, Bitmap>(8 * 1024 * 1024) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
            return value != null ? value.getAllocationByteCount() : 1;
        }
    };

    public static Uri buildArtworkUri(String modelName, int colorCode) {
        String safe = (modelName == null || modelName.trim().isEmpty())
                ? "Sony"
                : SonyDeviceDetector.normalizeModelName(modelName);
        return new Uri.Builder()
                .scheme("content")
                .authority(AUTHORITY)
                .appendPath("artwork")
                .appendPath(safe)
                .appendQueryParameter("color", String.valueOf(colorCode))
                .build();
    }

    public static Uri buildCustomUri() {
        return new Uri.Builder()
                .scheme("content")
                .authority(AUTHORITY)
                .appendPath("custom")
                .build();
    }

    public static Uri buildThemeSlotUri(String slot) {
        return new Uri.Builder()
                .scheme("content")
                .authority(AUTHORITY)
                .appendPath("theme")
                .appendPath(slot != null ? slot : "meta")
                .build();
    }

    /**
     * Loads official cached PNG or custom PNG via ContentProvider IPC / caller cache / CDN,
     * falling back to transparent {@link SonyArtworkFallback} if unavailable synchronously.
     */
    public static Bitmap loadBitmap(
            Context ctx,
            String modelName,
            int colorCode,
            String customUriStr,
            int targetSizePx
    ) {
        return loadBitmap(ctx, modelName, colorCode, customUriStr, targetSizePx, null);
    }

    /**
     * Official-first artwork loader:
     * 1) Custom PNG override (if configured),
     * 2) Caller-local cached official PNG,
     * 3) SonyAssetProvider Binder IPC -> persist locally,
     * 4) Direct Sony CDN fetch via bundled catalog (sync off main thread, or async + callback on main thread),
     * 5) Vector fallback placeholder only when offline / fetch pending.
     */
    public static Bitmap loadBitmap(
            Context ctx,
            String modelName,
            int colorCode,
            String customUriStr,
            int targetSizePx,
            Runnable onOfficialCached
    ) {
        if (ctx != null) {
            boolean onMainThread = Looper.myLooper() == Looper.getMainLooper();
            boolean wantCustom = customUriStr != null && !customUriStr.trim().isEmpty();
            if (wantCustom) {
                String customMemKey = "custom:" + targetSizePx;
                Bitmap memCustom = getMemCached(customMemKey);
                if (memCustom != null) {
                    return memCustom;
                }
                File customCache = getCallerCacheFile(ctx, modelName, colorCode, true);
                if (onMainThread) {
                    Bitmap cachedCustom = decodeCallerCacheFile(customCache);
                    if (cachedCustom != null) {
                        putMemCached(customMemKey, cachedCustom);
                        return cachedCustom;
                    }
                    scheduleAsyncCustomFetch(ctx, targetSizePx, customCache, customMemKey, onOfficialCached);
                } else {
                    Bitmap custom = decodeFromProviderUri(ctx, buildCustomUri(), targetSizePx);
                    if (custom != null) {
                        writeCallerCacheBitmap(customCache, custom);
                        putMemCached(customMemKey, custom);
                        return custom;
                    }
                    Bitmap cachedCustom = decodeCallerCacheFile(customCache);
                    if (cachedCustom != null) {
                        putMemCached(customMemKey, cachedCustom);
                        return cachedCustom;
                    }
                }
            }

            String safeModelKey = buildSafeModelKey(modelName);
            String officialMemKey = "art:" + safeModelKey + ":" + colorCode + ":" + targetSizePx;
            Bitmap memOfficial = getMemCached(officialMemKey);
            if (memOfficial != null) {
                return memOfficial;
            }

            File officialCache = getCallerCacheFile(ctx, modelName, colorCode, false);
            Bitmap cachedOfficial = decodeCallerCacheFile(officialCache);
            if (cachedOfficial != null) {
                putMemCached(officialMemKey, cachedOfficial);
                return cachedOfficial;
            }
            if (colorCode < 0) {
                File anyColorCache = findAnyCachedModelFile(ctx, modelName);
                Bitmap anyCached = decodeCallerCacheFile(anyColorCache);
                if (anyCached != null) {
                    putMemCached(officialMemKey, anyCached);
                    return anyCached;
                }
            }

            if (onMainThread) {
                scheduleAsyncOfficialFetch(ctx, modelName, colorCode, targetSizePx,
                        officialCache, officialMemKey, onOfficialCached);
            } else {
                Bitmap fromIpc = decodeFromProviderUri(ctx, buildArtworkUri(modelName, colorCode), targetSizePx);
                if (fromIpc != null) {
                    writeCallerCacheBitmap(officialCache, fromIpc);
                    putMemCached(officialMemKey, fromIpc);
                    return fromIpc;
                }
                Bitmap direct = SonyModelImageManager.downloadOfficialBitmapDirect(
                        ctx, modelName, colorCode, targetSizePx);
                if (direct != null) {
                    writeCallerCacheBitmap(officialCache, direct);
                    putMemCached(officialMemKey, direct);
                    return direct;
                }
            }
        }
        return SonyArtworkFallback.createFallbackBitmap(modelName, colorCode, targetSizePx);
    }

    private static Bitmap getMemCached(String key) {
        if (key == null) return null;
        Bitmap bmp = MEM_CACHE.get(key);
        if (bmp != null && bmp.isRecycled()) {
            MEM_CACHE.remove(key);
            return null;
        }
        return bmp;
    }

    private static void putMemCached(String key, Bitmap bmp) {
        if (key != null && bmp != null && !bmp.isRecycled()) {
            MEM_CACHE.put(key, bmp);
        }
    }

    private static void scheduleAsyncCustomFetch(
            Context ctx,
            int targetSizePx,
            File cacheFile,
            String memKey,
            Runnable onOfficialCached
    ) {
        if (ctx == null || cacheFile == null) {
            return;
        }
        String key = "custom:" + cacheFile.getAbsolutePath();
        if (DIRECT_IN_FLIGHT.putIfAbsent(key, Boolean.TRUE) != null) {
            return;
        }
        final Context appCtx = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        DIRECT_FETCH_EXEC.execute(() -> {
            try {
                Bitmap bmp = decodeFromProviderUri(appCtx, buildCustomUri(), targetSizePx);
                if (bmp != null) {
                    writeCallerCacheBitmap(cacheFile, bmp);
                    putMemCached(memKey, bmp);
                    if (onOfficialCached != null) {
                        MAIN_HANDLER.post(onOfficialCached);
                    }
                }
            } finally {
                DIRECT_IN_FLIGHT.remove(key);
            }
        });
    }

    private static void scheduleAsyncOfficialFetch(
            Context ctx,
            String modelName,
            int colorCode,
            int targetSizePx,
            File cacheFile,
            String memKey,
            Runnable onOfficialCached
    ) {
        if (ctx == null || modelName == null || modelName.trim().isEmpty() || cacheFile == null) {
            return;
        }
        String key = cacheFile.getAbsolutePath();
        if (DIRECT_IN_FLIGHT.putIfAbsent(key, Boolean.TRUE) != null) {
            return;
        }
        final Context appCtx = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        DIRECT_FETCH_EXEC.execute(() -> {
            try {
                Bitmap bmp = decodeFromProviderUri(appCtx, buildArtworkUri(modelName, colorCode), targetSizePx);
                if (bmp == null) {
                    bmp = SonyModelImageManager.downloadOfficialBitmapDirect(
                            appCtx, modelName, colorCode, targetSizePx);
                }
                if (bmp != null) {
                    writeCallerCacheBitmap(cacheFile, bmp);
                    putMemCached(memKey, bmp);
                    if (onOfficialCached != null) {
                        MAIN_HANDLER.post(onOfficialCached);
                    }
                }
            } finally {
                DIRECT_IN_FLIGHT.remove(key);
            }
        });
    }

    private static String buildSafeModelKey(String modelName) {
        String norm = (modelName == null || modelName.trim().isEmpty())
                ? "sony"
                : SonyDeviceDetector.normalizeModelName(modelName);
        String safe = norm.toLowerCase(Locale.US).replaceAll("[^a-z0-9]+", "_");
        return safe.isEmpty() ? "sony" : safe;
    }

    private static File findAnyCachedModelFile(Context ctx, String modelName) {
        try {
            File dir = new File(ctx.getCacheDir(), "sonypods_art");
            File[] files = dir.listFiles();
            if (files == null || files.length == 0) {
                return null;
            }
            String prefix = "art_" + buildSafeModelKey(modelName) + "_";
            for (File f : files) {
                if (f != null && f.isFile() && f.length() > 0) {
                    String n = f.getName();
                    if (n.startsWith(prefix) && n.endsWith(".png") && !n.endsWith(".tmp")) {
                        return f;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static File getCallerCacheFile(Context ctx, String modelName, int colorCode, boolean isCustom) {
        try {
            File dir = new File(ctx.getCacheDir(), "sonypods_art");
            if (isCustom) {
                return new File(dir, "custom.png");
            }
            String safe = buildSafeModelKey(modelName);
            return new File(dir, "art_" + safe + "_" + colorCode + ".png");
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void writeCallerCacheBitmap(File file, Bitmap bmp) {
        if (file == null || bmp == null) return;
        try {
            File parent = file.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            File tmp = new File(parent, file.getName() + ".tmp");
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                bmp.compress(Bitmap.CompressFormat.PNG, 100, fos);
                fos.flush();
            }
            if (!tmp.renameTo(file)) {
                tmp.delete();
            }
        } catch (Throwable ignored) {
        }
    }

    private static Bitmap decodeCallerCacheFile(File file) {
        if (file == null || !file.exists() || file.length() <= 0) {
            return null;
        }
        try {
            return BitmapFactory.decodeFile(file.getAbsolutePath());
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Bitmap decodeFromProviderUri(Context ctx, Uri uri, int targetSizePx) {
        try (InputStream is = ctx.getContentResolver().openInputStream(uri)) {
            if (is == null) return null;
            Bitmap decoded = BitmapFactory.decodeStream(is);
            if (decoded == null) return null;
            int maxDim = Math.max(decoded.getWidth(), decoded.getHeight());
            int cap = Math.max(256, Math.min(768, targetSizePx));
            if (maxDim > cap) {
                float scale = (float) cap / (float) maxDim;
                int w = Math.max(1, Math.round(decoded.getWidth() * scale));
                int h = Math.max(1, Math.round(decoded.getHeight() * scale));
                Bitmap scaled = Bitmap.createScaledBitmap(decoded, w, h, true);
                if (scaled != decoded) {
                    decoded.recycle();
                }
                return scaled;
            }
            return decoded;
        } catch (Throwable ignored) {
            return null;
        }
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (uri == null || (mode != null && !"r".equals(mode))) {
            throw new FileNotFoundException("Read-only provider");
        }
        Context ctx = getContext();
        if (ctx == null) {
            throw new FileNotFoundException("No context");
        }
        List<String> segs = uri.getPathSegments();
        if (segs.isEmpty()) {
            throw new FileNotFoundException("Empty path");
        }
        String kind = segs.get(0);
        if ("custom".equals(kind)) {
            File f = SonyModelImageManager.getCustomOverrideFile(ctx);
            if (f.exists() && f.length() > 0) {
                return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
            }
            throw new FileNotFoundException("No custom image");
        }
        if ("theme".equals(kind) && segs.size() >= 2) {
            String slot = segs.get(1);
            File f = PopupThemeManager.getActiveSlotFile(ctx, slot);
            if (f != null && f.exists() && f.length() > 0) {
                return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
            }
            throw new FileNotFoundException("Theme slot unavailable: " + slot);
        }
        if ("artwork".equals(kind) && segs.size() >= 2) {
            String model = segs.get(1);
            int color = -1;
            String rawColor = uri.getQueryParameter("color");
            if (rawColor != null) {
                try {
                    color = Integer.parseInt(rawColor);
                } catch (NumberFormatException ignored) {
                }
            }
            File f = SonyModelImageManager.getCachedModelFile(ctx, model, color);
            if (f.exists() && f.length() > 0) {
                return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
            }
            if (SonyModelImageManager.downloadOfficialModelBlocking(ctx, model, color)) {
                f = SonyModelImageManager.getCachedModelFile(ctx, model, color);
                if (f.exists() && f.length() > 0) {
                    return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
                }
            }
            throw new FileNotFoundException("Artwork unavailable");
        }
        throw new FileNotFoundException("Unsupported path: " + uri);
    }

    @Override
    public String getType(Uri uri) {
        if (uri != null) {
            List<String> segs = uri.getPathSegments();
            if (segs.size() >= 2 && "theme".equals(segs.get(0))) {
                String slot = segs.get(1);
                if ("meta".equals(slot)) return "application/json";
                Context ctx = getContext();
                File f = ctx != null ? PopupThemeManager.getActiveSlotFile(ctx, slot) : null;
                if (f != null) {
                    String n = f.getName().toLowerCase(Locale.US);
                    if (n.endsWith(".mp4")) return "video/mp4";
                    if (n.endsWith(".mp3")) return "audio/mpeg";
                    if (n.endsWith(".json")) return "application/json";
                    if (n.endsWith(".webp")) return "image/webp";
                    if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
                }
            }
        }
        return "image/png";
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        if (uri == null) return null;
        List<String> segs = uri.getPathSegments();
        Context ctx = getContext();
        if (ctx != null && segs.size() >= 2 && "theme".equals(segs.get(0)) && "status".equals(segs.get(1))) {
            PopupThemeManager.PopupThemeMeta meta = PopupThemeManager.readActiveMeta(ctx);
            ConfigStore.SettingsData sd = ConfigStore.loadFromPrefs(ConfigStore.openAppPrefs(ctx).prefs);
            String themeId = (meta != null && meta.themeId != null) ? meta.themeId : "";
            String title = (meta != null && meta.title != null) ? meta.title : "";
            long versionTs = meta != null ? meta.versionTs : sd.popupThemeVersion;
            android.database.MatrixCursor mc = new android.database.MatrixCursor(
                    new String[]{"themeId", "title", "versionTs", "renderMode", "sound"});
            mc.addRow(new Object[]{
                    themeId,
                    title,
                    versionTs,
                    ConfigStore.normalizePopupThemeRenderMode(sd.popupThemeRenderMode),
                    sd.popupThemeSound ? 1 : 0
            });
            return mc;
        }
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
