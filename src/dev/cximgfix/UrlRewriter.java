package dev.cximgfix;

import java.net.URI;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.json.JSONObject;
import org.json.JSONTokener;

/**
 * 将 WebView.evaluateJavascript 返回值中的超星相对图片路径补全为绝对 URL，
 * 并支持：
 * 1) 按题目容器对 /ananas/latex/p/... 公式图插入 [图1]、[图2]… 位置锚点
 * 2) 通过 ImageResolver 将公式图 src 替换为白底放大 data:image/png;base64,...
 */
public final class UrlRewriter {

    public static final String DEFAULT_ORIGIN = "https://mooc1-api.chaoxing.com";

    public interface ImageResolver {
        /** 返回替换后的 data URI，或 null 表示保留绝对 URL。 */
        String resolve(String absUrl);
    }

    // 匹配引号起始的 /ananas/... 相对路径（已带 http(s):// 的地址前不是引号，不会误伤）
    private static final Pattern REL_ANANAS_PATTERN = Pattern.compile(
            "([\"'])(/ananas/[^\"'\\s>\\\\]+)");

    // 匹配 HTML 图片属性里的协议相对路径 //xxx
    private static final Pattern PROTO_REL_IMG_PATTERN = Pattern.compile(
            "(?i)\\b(src|data-original|data-src|original)(\\s*=\\s*)([\"'])(//[^\"'\\s>\\\\]+)");

    // 匹配 <img ...> 标签（含其 src/data-original），用于提取公式图 URL 与插入 [图k] 锚点
    private static final Pattern IMG_TAG_PATTERN = Pattern.compile(
            "(?is)<img\\b[^>]*>");

    private static final Pattern IMG_SRC_ATTR_PATTERN = Pattern.compile(
            "(?is)\\b(src)(\\s*=\\s*)([\"'])([^\"']+)\\3");

    private static final Pattern LATEX_URL_PATTERN = Pattern.compile(
            "(?i)^(?:https?://[^/\"'\\s>]+)?/ananas/latex/p/\\d+(?:\\?[^\"'\\s>]*)?$");

    // 常见超星题目容器起始标记，用于重置每道题的 [图k] 编号（避免整页全局编号导致错位）
    private static final Pattern QUESTION_BOUNDARY_PATTERN = Pattern.compile(
            "(?is)<div\\b[^>]*class\\s*=\\s*[\"'][^\"']*(?:singleQuesId|questionLi|Py-mian1|questionWrap)[^\"']*[\"'][^>]*>");

    private UrlRewriter() {
    }

    public static final class Result {
        public final String value;
        public final int replacedCount;
        public final int anchorCount;
        public final int inlinedCount;

        Result(String value, int replacedCount, int anchorCount, int inlinedCount) {
            this.value = value;
            this.replacedCount = replacedCount;
            this.anchorCount = anchorCount;
            this.inlinedCount = inlinedCount;
        }
    }

    public static String extractOrigin(String pageUrl) {
        if (pageUrl == null || pageUrl.isEmpty()) {
            return DEFAULT_ORIGIN;
        }
        try {
            URI uri = URI.create(pageUrl);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null) {
                return DEFAULT_ORIGIN;
            }
            String lowerScheme = scheme.toLowerCase();
            String lowerHost = host.toLowerCase();
            if (!("http".equals(lowerScheme) || "https".equals(lowerScheme))) {
                return DEFAULT_ORIGIN;
            }
            if (!lowerHost.endsWith("chaoxing.com")) {
                return DEFAULT_ORIGIN;
            }
            int port = uri.getPort();
            if (port > 0) {
                return lowerScheme + "://" + host + ":" + port;
            }
            return lowerScheme + "://" + host;
        } catch (Throwable ignored) {
            return DEFAULT_ORIGIN;
        }
    }

    /** 解包 JSON 字符串（若外层为 "..."）；非 JSON 字符串返回原串。 */
    public static String decodeIfJsonString(String rawValue) {
        if (rawValue == null || rawValue.length() < 2
                || rawValue.charAt(0) != '"'
                || rawValue.charAt(rawValue.length() - 1) != '"') {
            return rawValue;
        }
        try {
            Object parsed = new JSONTokener(rawValue).nextValue();
            if (parsed instanceof String) {
                return (String) parsed;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    public static boolean isJsonQuoted(String rawValue) {
        return rawValue != null && rawValue.length() >= 2
                && rawValue.charAt(0) == '"'
                && rawValue.charAt(rawValue.length() - 1) == '"';
    }

    /**
     * 收集回调值里出现的所有公式图片绝对 URL（/ananas/latex/p/<id>），用于后台预取。
     */
    public static Set<String> collectLatexImageUrls(String rawValue, String origin) {
        Set<String> urls = new LinkedHashSet<>();
        if (rawValue == null || rawValue.isEmpty() || !rawValue.contains("latex")) {
            return urls;
        }
        String decoded = decodeIfJsonString(rawValue);
        if (decoded == null || !decoded.contains("/ananas/latex/p/")) {
            return urls;
        }
        String safeOrigin = (origin == null || origin.isEmpty()) ? DEFAULT_ORIGIN : origin;
        Matcher imgMatcher = IMG_TAG_PATTERN.matcher(decoded);
        while (imgMatcher.find()) {
            String tag = imgMatcher.group(0);
            Matcher srcMatcher = IMG_SRC_ATTR_PATTERN.matcher(tag);
            if (srcMatcher.find()) {
                String src = srcMatcher.group(4);
                if (LATEX_URL_PATTERN.matcher(src).matches()) {
                    urls.add(src.startsWith("/") ? (safeOrigin + src) : src);
                }
            }
        }
        return urls;
    }

    public static Result rewriteCallbackValue(String rawValue, String origin) {
        return rewriteCallbackValue(rawValue, origin, null, false);
    }

    public static Result rewriteCallbackValue(String rawValue,
                                              String origin,
                                              ImageResolver resolver,
                                              boolean insertAnchors) {
        if (rawValue == null || rawValue.isEmpty() || "null".equals(rawValue)) {
            return new Result(rawValue, 0, 0, 0);
        }
        if (!rawValue.contains("ananas") && !rawValue.contains("data-original") && !rawValue.contains("//")) {
            return new Result(rawValue, 0, 0, 0);
        }

        String safeOrigin = (origin == null || origin.isEmpty()) ? DEFAULT_ORIGIN : origin;
        boolean quoted = isJsonQuoted(rawValue);
        String decoded = quoted ? decodeIfJsonString(rawValue) : rawValue;
        if (decoded == null) {
            return new Result(rawValue, 0, 0, 0);
        }

        Result inner = rewriteDecoded(decoded, safeOrigin, resolver, insertAnchors);
        if (inner.replacedCount == 0 && inner.anchorCount == 0 && inner.inlinedCount == 0) {
            return new Result(rawValue, 0, 0, 0);
        }
        return quoted
                ? new Result(JSONObject.quote(inner.value), inner.replacedCount, inner.anchorCount, inner.inlinedCount)
                : inner;
    }

    public static Result rewriteDecoded(String text, String origin) {
        return rewriteDecoded(text, origin, null, false);
    }

    public static Result rewriteDecoded(String text,
                                        String origin,
                                        ImageResolver resolver,
                                        boolean insertAnchors) {
        if (text == null || text.isEmpty()) {
            return new Result(text, 0, 0, 0);
        }
        int urlCount = 0;
        int anchorCount = 0;
        int inlinedCount = 0;
        String current = text;

        // 1) 补全所有相对 /ananas/... 路径（包括非公式图和 JSON 数组里的路径）
        if (current.contains("/ananas/")) {
            Matcher m = REL_ANANAS_PATTERN.matcher(current);
            StringBuffer sb = new StringBuffer(current.length() + 128);
            while (m.find()) {
                String quote = m.group(1);
                String path = m.group(2);
                if (path.endsWith("/")) {
                    m.appendReplacement(sb, Matcher.quoteReplacement(m.group(0)));
                    continue;
                }
                urlCount++;
                m.appendReplacement(sb, Matcher.quoteReplacement(quote + origin + path));
            }
            m.appendTail(sb);
            current = sb.toString();
        }

        // 2) 补全协议相对路径 //xxx
        if (current.contains("//")) {
            Matcher m2 = PROTO_REL_IMG_PATTERN.matcher(current);
            StringBuffer sb2 = new StringBuffer(current.length() + 64);
            boolean hit = false;
            while (m2.find()) {
                hit = true;
                urlCount++;
                String replacement = m2.group(1) + m2.group(2) + m2.group(3) + "https:" + m2.group(4);
                m2.appendReplacement(sb2, Matcher.quoteReplacement(replacement));
            }
            if (hit) {
                m2.appendTail(sb2);
                current = sb2.toString();
            }
        }

        // 3) 对 <img src=".../ananas/latex/p/..."> 插入每题独立编号 [图k] 并替换为白底放大 PNG data URI
        if ((resolver != null || insertAnchors) && current.contains("/ananas/latex/p/")) {
            int[] counts = new int[2]; // [0]=anchorCount, [1]=inlinedCount
            current = rewriteLatexImgTags(current, origin, resolver, insertAnchors, counts);
            anchorCount = counts[0];
            inlinedCount = counts[1];
        }

        if (urlCount == 0 && anchorCount == 0 && inlinedCount == 0) {
            return new Result(text, 0, 0, 0);
        }
        return new Result(current, urlCount, anchorCount, inlinedCount);
    }

    private static String rewriteLatexImgTags(String html,
                                              String origin,
                                              ImageResolver resolver,
                                              boolean insertAnchors,
                                              int[] counts) {
        // 找出所有题目容器起始位置，按区间重置图编号（1..N）
        Matcher bm = QUESTION_BOUNDARY_PATTERN.matcher(html);
        StringBuilder out = new StringBuilder(html.length() + 1024);
        int segStart = 0;
        while (bm.find()) {
            if (bm.start() > segStart) {
                out.append(rewriteLatexSegment(html.substring(segStart, bm.start()), origin, resolver, insertAnchors, counts));
            }
            segStart = bm.start();
        }
        out.append(rewriteLatexSegment(html.substring(segStart), origin, resolver, insertAnchors, counts));
        return out.toString();
    }

    private static String rewriteLatexSegment(String segment,
                                              String origin,
                                              ImageResolver resolver,
                                              boolean insertAnchors,
                                              int[] counts) {
        if (!segment.contains("/ananas/latex/p/")) {
            return segment;
        }
        Matcher imgMatcher = IMG_TAG_PATTERN.matcher(segment);
        StringBuffer sb = new StringBuffer(segment.length() + 512);
        int figIdx = 0;
        boolean changed = false;
        while (imgMatcher.find()) {
            String tag = imgMatcher.group(0);
            if (!tag.contains("/ananas/latex/p/")) {
                imgMatcher.appendReplacement(sb, Matcher.quoteReplacement(tag));
                continue;
            }
            // 避免重复注入 [图k]
            Matcher srcMatcher = IMG_SRC_ATTR_PATTERN.matcher(tag);
            if (!srcMatcher.find()) {
                imgMatcher.appendReplacement(sb, Matcher.quoteReplacement(tag));
                continue;
            }
            String src = srcMatcher.group(4);
            if (!LATEX_URL_PATTERN.matcher(src).matches()) {
                imgMatcher.appendReplacement(sb, Matcher.quoteReplacement(tag));
                continue;
            }
            figIdx++;
            String newTag = tag;
            String absUrl = src.startsWith("/") ? (origin + src) : src;
            if (resolver != null) {
                String dataUri = resolver.resolve(absUrl);
                if (dataUri != null && !dataUri.isEmpty()) {
                    String attrRepl = srcMatcher.group(1) + srcMatcher.group(2)
                            + srcMatcher.group(3) + dataUri + srcMatcher.group(3);
                    newTag = tag.substring(0, srcMatcher.start())
                            + attrRepl
                            + tag.substring(srcMatcher.end());
                    counts[1]++;
                    changed = true;
                }
            }
            String replacement = newTag;
            if (insertAnchors) {
                // 检查紧随其后是否已经带 [图 标记（防二次回调重复插入）
                int tailStart = imgMatcher.end();
                int tailEnd = Math.min(segment.length(), tailStart + 8);
                String after = segment.substring(tailStart, tailEnd);
                if (!after.contains("[图")) {
                    replacement = newTag + " [图" + figIdx + "] ";
                    counts[0]++;
                    changed = true;
                }
            }
            imgMatcher.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        if (!changed) {
            return segment;
        }
        imgMatcher.appendTail(sb);
        return sb.toString();
    }
}
