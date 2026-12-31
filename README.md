# cx-imgfix

独立的 Xposed / LSPosed（兼容 Vector）临时补丁模块，用于修复闭源版 `com.yinshibai.chaoxingx`（`2.1.9` / `2.1.10`）在学习通（`7.1.0`）作业页面开启「图片直发主 API（跳过 OCR）」时公式图片无法正确识别的问题。

关联上游 Issue：[Dingtaiqi/Zygisk-fxxkchaoxing#70](https://github.com/Dingtaiqi/Zygisk-fxxkchaoxing/issues/70)

## 解决的问题

1. **相对路径未补全**：学习通公式图使用站内相对路径（`/ananas/latex/p/<id>`），原模块直接交给 OkHttp 下载会抛 `IllegalArgumentException: Expected URL scheme 'http' or 'https'` 导致全部跳过。
2. **透明底 PNG 被误标为 `image/jpeg`**：`/ananas/latex/p/<id>` 实际返回 RGB 全为 `(0,0,0)`、笔画全在 Alpha 通道的 RGBA PNG，但服务端响应头错标为 `Content-Type: image/jpeg;charset=UTF-8`。原模块直接采信该 `Content-Type` 封装 `data:image/jpeg;base64,...`，视觉模型看到的是纯黑方块。
3. **极小公式图 & 缺少位置锚点**：原图仅 `8×11` ~ `83×43` px，且题干/选项中的 `<img>` 被抽成空白没有对应编号，模型很难把公式对回正确位置。

## 实现原理

仅作用域勾选 `com.chaoxing.mobile`，**不修改、不触碰 `com.yinshibai.chaoxingx` APK**：

- Hook 系统类 `android.webkit.WebView.evaluateJavascript(String, ValueCallback)`；
- 仅在 `chaoxing.com` 页面且回调包含相关路径时介入：
  1. 补全 `/` 站内相对路径与 `//` 协议相对路径；
  2. 对 `/ananas/latex/p/<id>` 在后台线程池下载（带 `Referer` 与 `CookieManager` Cookie），用 `Canvas` 铺纯白背景、留白 `8px`、按高度 ≥ `96px`（最大 `4x`）等比放大，重编码为正确的 `data:image/png;base64,...` 并做 LRU 内存缓存；
  3. 按题目容器（`singleQuesId` / `questionLi` / `Py-mian1` / `questionWrap`）重置编号，在每张公式图后插入 `[图1]`、`[图2]`… 位置锚点（带防重复插入保护）。
- 无匹配内容时原样透传；不在 `<clinit>` 中调用 `Looper.getMainLooper()`，避免 Zygote 阶段加载异常。

## 使用方法

1. 安装 `cx-imgfix-v1.1.1.apk`；
2. 在 LSPosed / Vector 中启用 **`cx-imgfix`**，作用域**只勾选学习通（`com.chaoxing.mobile`）**；
3. 从最近任务划掉学习通后重新打开；
4. 在 `chaoxing Config` 中开启「图片直发主 API（跳过 OCR）」与「下载并转 base64」。

上游修复 Issue #70 后，直接在管理器中关闭/卸载本模块即可。

> 若使用 Gemini OpenAI 兼容网关且日志出现 `Function call is missing a thought_signature`，请同时关闭「联网搜索」。

## 从源码构建

需要 JDK 11+ 与 Android SDK（`build-tools`、`platforms`），无需 Gradle：

```bash
JAVA_HOME=/path/to/jdk ANDROID_HOME=/path/to/android-sdk ./build.sh
```

默认使用 `$HOME/.android/debug.keystore` 签名，可通过 `KEYSTORE_PATH` / `KEY_ALIAS` / `KEYSTORE_PASS` / `KEY_PASS` 覆盖。

`libs/XposedBridgeApi-82.jar` 为 compileOnly 依赖（不会打进 APK `classes.dex`）。

## License

MIT
