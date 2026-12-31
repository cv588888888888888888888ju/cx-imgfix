package dev.cximgfix;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.util.Base64;
import android.webkit.CookieManager;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import de.robv.android.xposed.XposedBridge;

/**
 * 公式图片缓存与转换器：
 * 1) 下载 /ananas/latex/p/... 原图（RGBA 透明底黑字 PNG，服务端常误标 Content-Type: image/jpeg）
 * 2) 铺纯白背景 + 四周留白 + 放大到清晰分辨率
 * 3) 重新编码为正确的 data:image/png;base64,...，彻底绕开 JPEG 丢 Alpha 变纯黑方块的问题
 */
public final class FormulaImageCache {

    private static final String TAG = "[cx-imgfix] ";
    private static final int MAX_CACHE_ENTRIES = 256;
    private static final int MAX_DOWNLOAD_BYTES = 512 * 1024;
    private static final int CONNECT_TIMEOUT_MS = 2500;
    private static final int READ_TIMEOUT_MS = 2500;
    private static final long BATCH_WAIT_MS = 4000;
    private static final int PADDING_PX = 8;
    private static final int MIN_TARGET_HEIGHT_PX = 96;
    private static final int MAX_SCALE = 4;
    private static final int MAX_DIM_FOR_UPSCALE = 800;

    private static final Map<String, String> CACHE = Collections.synchronizedMap(
            new LinkedHashMap<String, String>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
                    return size() > MAX_CACHE_ENTRIES;
                }
            });

    private static final ExecutorService WORKER = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "cx-imgfix-dl");
        t.setDaemon(true);
        return t;
    });

    private FormulaImageCache() {
    }

    public static String getCached(String absUrl) {
        return CACHE.get(absUrl);
    }

    public static boolean allCached(Collection<String> absUrls) {
        for (String u : absUrls) {
            if (!CACHE.containsKey(u)) {
                return false;
            }
        }
        return true;
    }

    /**
     * 异步补齐未命中的 URL；完成后在工作线程调用 onDone（调用方负责切回主线程）。
     */
    public static void prefetchAsync(final Collection<String> absUrls,
                                     final String referer,
                                     final Runnable onDone) {
        WORKER.execute(() -> {
            try {
                final CountDownLatch latch = new CountDownLatch(absUrls.size());
                for (final String url : absUrls) {
                    if (CACHE.containsKey(url)) {
                        latch.countDown();
                        continue;
                    }
                    WORKER.execute(() -> {
                        try {
                            String dataUri = fetchAndRenderWhiteBgPng(url, referer);
                            if (dataUri != null) {
                                CACHE.put(url, dataUri);
                            }
                        } catch (Throwable t) {
                            XposedBridge.log(TAG + "fetch failed " + url + ": " + t);
                        } finally {
                            latch.countDown();
                        }
                    });
                }
                latch.await(BATCH_WAIT_MS, TimeUnit.MILLISECONDS);
            } catch (Throwable t) {
                XposedBridge.log(TAG + "prefetch wait error: " + t);
            } finally {
                onDone.run();
            }
        });
    }

    private static String fetchAndRenderWhiteBgPng(String urlStr, String referer) {
        byte[] bytes = downloadBytes(urlStr, referer);
        if (bytes == null || bytes.length == 0) {
            return null;
        }
        return renderBytesToWhiteBgPngDataUri(bytes);
    }

    private static byte[] downloadBytes(String urlStr, String referer) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
            conn.setInstanceFollowRedirects(true);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestProperty("User-Agent",
                    "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36");
            conn.setRequestProperty("Referer",
                    (referer == null || referer.isEmpty())
                            ? UrlRewriter.DEFAULT_ORIGIN + "/"
                            : referer);
            try {
                String cookie = CookieManager.getInstance().getCookie(urlStr);
                if (cookie != null && !cookie.isEmpty()) {
                    conn.setRequestProperty("Cookie", cookie);
                }
            } catch (Throwable ignored) {
            }
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                XposedBridge.log(TAG + "http " + code + " for " + urlStr);
                return null;
            }
            try (InputStream in = conn.getInputStream();
                 ByteArrayOutputStream out = new ByteArrayOutputStream(2048)) {
                byte[] buf = new byte[4096];
                int n;
                int total = 0;
                while ((n = in.read(buf)) != -1) {
                    total += n;
                    if (total > MAX_DOWNLOAD_BYTES) {
                        return null;
                    }
                    out.write(buf, 0, n);
                }
                return out.toByteArray();
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + "download error " + urlStr + ": " + t);
            return null;
        } finally {
            if (conn != null) {
                try {
                    conn.disconnect();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    static String renderBytesToWhiteBgPngDataUri(byte[] bytes) {
        Bitmap src = null;
        Bitmap dst = null;
        try {
            src = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
            if (src == null || src.getWidth() <= 0 || src.getHeight() <= 0) {
                return null;
            }
            int sw = src.getWidth();
            int sh = src.getHeight();
            int scale = 1;
            if (sh < MIN_TARGET_HEIGHT_PX && sw <= MAX_DIM_FOR_UPSCALE && sh <= MAX_DIM_FOR_UPSCALE) {
                scale = (int) Math.ceil((double) MIN_TARGET_HEIGHT_PX / sh);
                if (scale < 2) {
                    scale = 2;
                }
                if (scale > MAX_SCALE) {
                    scale = MAX_SCALE;
                }
            }
            int dw = sw * scale + PADDING_PX * 2;
            int dh = sh * scale + PADDING_PX * 2;
            dst = Bitmap.createBitmap(dw, dh, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(dst);
            canvas.drawColor(Color.WHITE);
            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            canvas.drawBitmap(src, null,
                    new Rect(PADDING_PX, PADDING_PX, PADDING_PX + sw * scale, PADDING_PX + sh * scale),
                    paint);

            ByteArrayOutputStream png = new ByteArrayOutputStream(Math.max(1024, bytes.length * 4));
            if (!dst.compress(Bitmap.CompressFormat.PNG, 100, png)) {
                return null;
            }
            String b64 = Base64.encodeToString(png.toByteArray(), Base64.NO_WRAP);
            return "data:image/png;base64," + b64;
        } finally {
            if (dst != null && dst != src) {
                dst.recycle();
            }
            if (src != null) {
                src.recycle();
            }
        }
    }
}
