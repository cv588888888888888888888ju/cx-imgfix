package dev.cximgfix;

import android.os.Handler;
import android.os.Looper;
import android.webkit.ValueCallback;
import android.webkit.WebView;

import java.util.Set;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 独立 Xposed 补丁：仅作用域勾选 com.chaoxing.mobile，
 * 不修改、不触碰 com.yinshibai.chaoxingx APK，也不触发其完整性校验。
 *
 * v1.1.0:
 * 1) 补全 /ananas/... 与 // 协议相对图片路径
 * 2) 对 /ananas/latex/p/... 透明底公式 PNG 铺白底 + 放大并转为正确的 data:image/png;base64,...
 *    （解决服务端 Content-Type 误标 image/jpeg 导致模型看到纯黑方块的问题）
 * 3) 在每道题的公式图旁插入 [图1]、[图2]… 位置锚点
 */
public final class Entry implements IXposedHookLoadPackage {

    private static final String TAG = "[cx-imgfix] ";
    private static final String TARGET_PKG = "com.chaoxing.mobile";
    // 禁止在 <clinit> 里调 Looper.getMainLooper()：Zygote forkCommon 加载模块时主 Looper 尚未创建
    private static volatile Handler sMain;

    private static void postToMain(WebView wv, Runnable task) {
        Handler h = sMain;
        if (h == null) {
            Looper mainLooper = Looper.getMainLooper();
            if (mainLooper != null) {
                h = new Handler(mainLooper);
                sMain = h;
            }
        }
        if (h != null) {
            h.post(task);
        } else {
            wv.post(task);
        }
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!TARGET_PKG.equals(lpparam.packageName)) {
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(
                    WebView.class,
                    "evaluateJavascript",
                    String.class,
                    ValueCallback.class,
                    new XC_MethodHook() {
                        @Override
                        @SuppressWarnings("unchecked")
                        protected void beforeHookedMethod(MethodHookParam param) {
                            final ValueCallback<String> orig = (ValueCallback<String>) param.args[1];
                            if (orig == null) {
                                return;
                            }
                            final WebView wv = (WebView) param.thisObject;
                            String pageUrl = null;
                            try {
                                pageUrl = wv.getUrl();
                            } catch (Throwable ignored) {
                            }
                            if (pageUrl != null && !pageUrl.isEmpty()
                                    && !pageUrl.toLowerCase().contains("chaoxing.com")) {
                                return;
                            }
                            final String origin = UrlRewriter.extractOrigin(pageUrl);
                            final String referer = (pageUrl != null && !pageUrl.isEmpty())
                                    ? pageUrl
                                    : (origin + "/");

                            param.args[1] = new ValueCallback<String>() {
                                @Override
                                public void onReceiveValue(final String value) {
                                    try {
                                        if (value == null || value.isEmpty() || "null".equals(value)) {
                                            orig.onReceiveValue(value);
                                            return;
                                        }
                                        // 只有含公式图时才走缓存预取 + 白底 PNG 内联 + [图k] 锚点
                                        if (value.contains("latex")) {
                                            Set<String> latexUrls = UrlRewriter.collectLatexImageUrls(value, origin);
                                            if (!latexUrls.isEmpty() && !FormulaImageCache.allCached(latexUrls)) {
                                                FormulaImageCache.prefetchAsync(latexUrls, referer, () -> {
                                                    final String rewritten = applyRewrite(value, origin, true);
                                                    postToMain(wv, () -> orig.onReceiveValue(rewritten));
                                                });
                                                return;
                                            }
                                            orig.onReceiveValue(applyRewrite(value, origin, !latexUrls.isEmpty()));
                                            return;
                                        }
                                        orig.onReceiveValue(applyRewrite(value, origin, false));
                                    } catch (Throwable t) {
                                        XposedBridge.log(TAG + "rewrite error: " + t);
                                        orig.onReceiveValue(value);
                                    }
                                }
                            };
                        }
                    });
            XposedBridge.log(TAG + "v1.1.1 hooked WebView.evaluateJavascript in " + lpparam.processName);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "hook failed: " + t);
        }
    }

    private static String applyRewrite(String value, String origin, boolean hasLatex) {
        UrlRewriter.ImageResolver resolver = hasLatex ? FormulaImageCache::getCached : null;
        UrlRewriter.Result res = UrlRewriter.rewriteCallbackValue(value, origin, resolver, hasLatex);
        if (res.replacedCount > 0 || res.anchorCount > 0 || res.inlinedCount > 0) {
            XposedBridge.log(TAG + "rewrote urls=" + res.replacedCount
                    + " anchors=" + res.anchorCount
                    + " inlinedPng=" + res.inlinedCount
                    + " -> " + origin);
        }
        return res.value;
    }
}
