# Android Markdown 渲染保真与资源展示 实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 让 Android 端消息正文的 Markdown 渲染对齐设计稿 token,并让资源(图片)能真加载、加载不了时显示设计稿占位。

**Architecture:** 只用 Markwon core 4.6.2 的公开扩展点(不引入任何 io.noties.markwon 扩展);正文仍是单个 TextView(折叠逻辑不动),图片走内联 `AsyncDrawableSpan`,尺寸由自定义 `ImageSizeResolver` 在 draw 期决定;取图用 Coil 2.6.0,按**资源 id** 作缓存键(服务端 id 是内容寻址);渲染后必须显式 `AsyncDrawableScheduler.schedule(tv)`。

**Tech Stack:** Kotlin 1.9.24 / AGP 8.7.3 / Gradle 8.9 / JDK 17;Markwon core 4.6.2;Coil 2.6.0;Robolectric 4.10.3(JVM 测试);Espresso(真机 COL-AL10,Android 10)。

**Spec:** `docs/superpowers/specs/2026-09-19-android-markdown-resource-rendering-design.md`(本计划从它派生,执行者应同时阅读;其中 §3 的 F1–F25 是设计前提,§14 是两阶段审核记录)

## Global Constraints

- **Kotlin 1.9.24**、AGP 8.7.3、Gradle 8.9、JDK 17、minSdk 29、compileSdk/targetSdk 35。**不得升级 Kotlin**。
- **Coil 必须用 `io.coil-kt:coil:2.6.0`**;`2.7.0` 是 Kotlin 2.0 编译(依赖 kotlin-stdlib 2.0.0),与 Kotlin 1.9.24 不兼容,会报 metadata 版本错误。
- **不引入任何 `io.noties.markwon:` 扩展依赖**(只用 core 4.6.2 的公开扩展点)。
- **不改 `core/`、不改 MQTT 报文、不改 Room schema、不引入开源 App 代码**(见 `client/AGENTS.md`)。
- **不硬编码视觉数值**:颜色取 `@color/`、尺寸取 `@dimen/`;值必须与设计稿 `docs/superpowers/design/notice-android-ui-mockup-b.html` 的 CSS 一致(权威是 CSS)。
- **服务端对齐口径**:资源正则逐字等于 `server/resource/parse.go:10`;ext→kind 对齐 `server/config/config.go:135 KindForExt`(默认表 `config.go:127-131`);相对 URL 用 `host + httpPort`(**不是** MQTT 的 `port`)。
- **构建命令只用快路径**:`make -C client/android ui GRADLE_ARGS="<gradle 任务>"`(内部是 `bash client/android/rebuild-ui.sh`,增量约 1–3 秒)。**宿主 Gradle 与容器构建不可并发**(写同一个 `app/build/`)。
- **真机用例必须保留已安装的 APK**:`make -C client/android ui-test`(已内置 `-Pandroid.injected.androidTest.leaveApksInstalledAfterRun=true`,否则 `connectedDebugAndroidTest` 会卸载 App 并清掉真机数据)。
- **JVM 单测基线 118 个、Espresso 基线 6 个**;每个任务结束都要让基线与新增用例同时全绿。
- **XML 注释里不允许出现 `--`**(aapt2 会直接报错)。
- **git 提交信息用简体中文**;**不得 push**(未经用户同意);每个任务结束提交一次。
- **不要过滤构建输出**(`grep`/`tail` 会丢掉诊断信息;历史上因此误判过失败原因)。

## 文件结构

**新增(全部在 `client/android/app/src/main/java/com/notice/android/ui/markdown/`)**:

| 文件 | 单一职责 |
|---|---|
| `ResourceUrl.kt` | 识别 `ResourceRef`(镜像服务端正则)+ `ResourceKind` 分类 |
| `BareUrlLinker.kt` | 把裸 URL 包成 `<url>` 尖括号 autolink(纯函数) |
| `MarkdownNormalizer.kt` | 管线:HTML→Markdown → 裸资源 URL→可渲染形态 → 图片独占段落 |
| `DesignMarkdownTheme.kt` | 把设计 token 写进 `MarkwonTheme.Builder` |
| `DesignSpans.kt` | 替换引用块的 span factory(补文字色 `--mut` + 缩进 3dp+8dp) |
| `ImagePlaceholderDrawable.kt` | 设计稿 `.img` 占位(圆角 + 渐变 + 居中文字) |
| `CoilAsyncDrawableLoader.kt` | `AsyncDrawableLoader` 实现(占位 + Coil 取图 + 取消) |
| `MessageImageSizeResolver.kt` | 满宽 / 90dp 占位 / 240dp 上限的尺寸决策 |
| `ResourceImagesPlugin.kt` | 注册 `ImageSpanFactory` 并注入 loader 与 resolver |
| `MessageLinkResolver.kt` | 链接点击(系统打开 + 失败 Toast) |
| `MessageResources.kt` | 把资源引用转成"可展示项"(音频/文件占位文本) |

**新增资源**:`res/values/md_dimens.xml`、`res/values/md_colors.xml`。

**新增测试**:`app/src/test/java/com/notice/android/ui/markdown/*.kt`(9 组)、`app/src/androidTest/java/com/notice/android/InjectedResourceUiTest.kt`。

**修改**:`ui/Markdown.kt`、`ui/list/MessageItemView.kt`、`ui/ConversationAdapter.kt`、`ui/MessageDetailFragment.kt`、`ui/list/MessageAdapter.kt`、`ui/PlainSummary.kt`、`notify/NotificationHelper.kt`、`NoticeApp.kt`、`app/build.gradle.kts`、`client/android/e2e/run-e2e.sh`。

---

### Task 1: 依赖与设计 token 资源

**Files:**
- Create: `client/android/app/src/main/res/values/md_dimens.xml`
- Create: `client/android/app/src/main/res/values/md_colors.xml`
- Modify: `client/android/app/build.gradle.kts`(dependencies 段)
- Test: `client/android/app/src/test/java/com/notice/android/design/MarkdownTokenTest.kt`

**Interfaces:**
- Consumes: 无
- Produces: `@dimen/md_img_h`(90dp)、`@dimen/md_img_radius`(10dp)、`@dimen/md_img_gap`(6dp)、`@dimen/md_img_label`(12sp)、`@dimen/md_img_max_h`(240dp)、`@dimen/md_code_text`(12.5sp)、`@dimen/md_quote_width`(3dp)、`@dimen/md_quote_pad`(8dp);`@color/md_img_from`(#CFE0F5)、`@color/md_img_to`(#E7D8F5);运行时依赖 `io.coil-kt:coil:2.6.0` 与测试依赖 `androidx.test.espresso:espresso-intents:3.5.1`。

- [ ] **Step 1: 写失败的测试**

```kotlin
package com.notice.android.design

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 新增的 Markdown/资源 token 必须与设计稿 CSS 一致(纯文本比对,不需要 Robolectric)。 */
class MarkdownTokenTest {
    private val root: File = generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }
        .first { File(it, "docs/superpowers/design/notice-android-ui-mockup-b.html").exists() }

    private fun dimen(name: String): String =
        File(root, "client/android/app/src/main/res/values/md_dimens.xml").readText()
            .lineSequence().first { it.contains("name="$name"") }
            .substringAfter(">").substringBefore("<").trim()

    @Test
    fun placeholderTokensMatchMockup() {
        // mockup .md .img{height:90px;border-radius:10px;font-size:12px;margin-top:6px}
        assertEquals("90dp", dimen("md_img_h"))
        assertEquals("10dp", dimen("md_img_radius"))
        assertEquals("6dp", dimen("md_img_gap"))
        assertEquals("12sp", dimen("md_img_label"))
        // D3:真图高度上限(设计稿未定义,记为暂定值)
        assertEquals("240dp", dimen("md_img_max_h"))
    }

    @Test
    fun markdownTextTokensMatchMockup() {
        // mockup .md code{font-size:12.5px} / .quote{border-left:3px solid;padding-left:8px}
        assertEquals("12.5sp", dimen("md_code_text"))
        assertEquals("3dp", dimen("md_quote_width"))
        assertEquals("8dp", dimen("md_quote_pad"))
    }

    @Test
    fun placeholderGradientIsLiteralFromMockup() {
        val colors = File(root, "client/android/app/src/main/res/values/md_colors.xml").readText()
        assertTrue(colors.contains("<color name="md_img_from">#CFE0F5</color>"))
        assertTrue(colors.contains("<color name="md_img_to">#E7D8F5</color>"))
        // 设计稿是字面量色,不随主题变 => 不得出现在 values-night
        assertTrue(File(root, "client/android/app/src/main/res/values-night/md_colors.xml").exists().not())
    }
}
```

- [ ] **Step 2: 运行测试确认失败**

```bash
make -C client/android ui GRADLE_ARGS=":app:testDebugUnitTest --tests com.notice.android.design.MarkdownTokenTest"
```
期望:FAIL(`FileNotFoundException: .../md_dimens.xml`)

- [ ] **Step 3: 加资源与依赖**

```xml
<?xml version="1.0" encoding="utf-8"?>
<resources>
    <!-- 设计稿 .md .img{height:90px;border-radius:10px;font-size:12px;margin-top:6px} -->
    <dimen name="md_img_h">90dp</dimen>
    <dimen name="md_img_radius">10dp</dimen>
    <dimen name="md_img_gap">6dp</dimen>
    <dimen name="md_img_label">12sp</dimen>
    <!-- 设计稿未定义真图版式(D3);暂定上限 240dp -->
    <dimen name="md_img_max_h">240dp</dimen>
    <!-- 设计稿 .md code{font-size:12.5px} -->
    <dimen name="md_code_text">12.5sp</dimen>
    <!-- 设计稿 .md .quote{border-left:3px solid;padding-left:8px} -->
    <dimen name="md_quote_width">3dp</dimen>
    <dimen name="md_quote_pad">8dp</dimen>
</resources>
```

```xml
<?xml version="1.0" encoding="utf-8"?>
<resources>
    <!-- 设计稿 .img 的渐变色是字面量(#cfe0f5 -> #e7d8f5),不随主题变化 -->
    <color name="md_img_from">#CFE0F5</color>
    <color name="md_img_to">#E7D8F5</color>
</resources>
```

在 `client/android/app/build.gradle.kts` 的 `dependencies` 里加两行(位置紧跟 Markwon 那行之后):

```kotlin
    implementation("io.coil-kt:coil:2.6.0") // 不要写 2.7.0:Kotlin 2.0 metadata,与 Kotlin 1.9.24 不兼容
```

并在 instrumentation 段末尾加:

```kotlin
    androidTestImplementation("androidx.test.espresso:espresso-intents:3.5.1")
```

- [ ] **Step 4: 运行测试确认通过**

```bash
make -C client/android ui GRADLE_ARGS=":app:testDebugUnitTest --tests com.notice.android.design.MarkdownTokenTest"
```
期望:PASS(3 个用例);同时确认依赖解析成功(首次会下载 Coil,之后走缓存)

- [ ] **Step 5: 提交**

```bash
git add client/android/app/build.gradle.kts client/android/app/src/main/res/values/md_dimens.xml \
  client/android/app/src/main/res/values/md_colors.xml \
  client/android/app/src/test/java/com/notice/android/design/MarkdownTokenTest.kt
git commit -m "android: 加 Markdown/资源设计 token 与 Coil 2.6.0 依赖"
```

---

### Task 2: `ResourceUrl` 资源识别(纯函数)

**Files:**
- Create: `client/android/app/src/main/java/com/notice/android/ui/markdown/ResourceUrl.kt`
- Test: `client/android/app/src/test/java/com/notice/android/ui/markdown/ResourceUrlTest.kt`

**Interfaces:**
- Consumes: 无
- Produces:`ResourceUrl.PATTERN: String`(与服务端逐字相同的正则字符串)、`ResourceUrl.findAll(text: String): List<ResourceRef>`、`ResourceUrl.replaceAll(text: String, transform: (ResourceRef) -> String): String`;`ResourceRef(id, exp, sig, ext, path, raw)` 与 `ResourceRef.kind: ResourceKind`;`enum ResourceKind { IMAGE, AUDIO, OTHER }` 及 `ResourceKind.of(ext: String)`。

- [ ] **Step 1: 写失败的测试**

```kotlin
package com.notice.android.ui.markdown

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ResourceUrlTest {
    private val id = "9kQm2XvT4pR7sLbN3wYd6A"      // 22
    private val exp = "Bq8fR2"                      // 6
    private val sig = "5tYh8KpQ2mZx4VnB7cLd9F"      // 22
    private val path = "/api/res/$id/$exp/$sig.jpg"

    private val repoRoot: File = generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }
        .first { File(it, "server/resource/parse.go").exists() }

    @Test
    fun regexIsByteIdenticalToServerSource() {
        val src = File(repoRoot, "server/resource/parse.go").readText()
        val marker = "resURLRe = regexp.MustCompile("
        val raw = src.substringAfter(marker).substringAfter('\u0060').substringBefore('\u0060')
        assertEquals(raw, ResourceUrl.PATTERN)
    }

    @Test
    fun findsAbsoluteAndRelativeUrls() {
        val text = "看图 $path 和 https://h$path 两处"
        val refs = ResourceUrl.findAll(text)
        assertEquals(2, refs.size)
        assertEquals(id, refs[0].id)
        assertEquals(exp, refs[0].exp)
        assertEquals(sig, refs[0].sig)
        assertEquals("jpg", refs[0].ext)
        assertEquals(path, refs[0].path)
        assertEquals("https://h$path", refs[1].raw)
    }

    @Test
    fun rejectsMalformedIdsAndSegments() {
        assertTrue(ResourceUrl.findAll("/api/res/tooShort/$exp/$sig.jpg").isEmpty())
        assertTrue(ResourceUrl.findAll("/api/res/$id/xx/$sig.jpg").isEmpty())
        assertTrue(ResourceUrl.findAll("/api/res/$id/$exp/short.jpg").isEmpty())
    }

    @Test
    fun matchedButServerWouldRejectIsStillRecognised() {
        // 服务端还要 validID + Strict base64url + /api/res/ 大小写敏感(见 spec §6.1)
        assertEquals(1, ResourceUrl.findAll("/API/RES/$id/$exp/$sig.jpg").size)
        // "AAAAAB" 末字符低位非零 => base64 RawURLEncoding.Strict() 会拒绝,但客户端正则仍匹配
        assertEquals(1, ResourceUrl.findAll("/api/res/$id/AAAAAB/$sig.jpg").size)
    }

    @Test
    fun kindFollowsServerAllowedKinds() {
        assertEquals(ResourceKind.IMAGE, ResourceKind.of(".png"))
        assertEquals(ResourceKind.IMAGE, ResourceKind.of(".JPEG"))
        assertEquals(ResourceKind.AUDIO, ResourceKind.of(".m4a"))
        assertEquals(ResourceKind.AUDIO, ResourceKind.of(".ogg"))
        assertEquals(ResourceKind.OTHER, ResourceKind.of(".pdf"))
    }

    @Test
    fun replaceAllKeepsOrderAndUsesNewText() {
        val out = ResourceUrl.replaceAll("a $path b", { "[" + it.id + "]" })
        assertEquals("a [$id] b", out)
    }
}
```

- [ ] **Step 2: 运行确认失败**

```bash
make -C client/android ui GRADLE_ARGS=":app:testDebugUnitTest --tests com.notice.android.ui.markdown.ResourceUrlTest"
```
期望:编译失败(`Unresolved reference: ResourceUrl`)

- [ ] **Step 3: 最小实现**

```kotlin
package com.notice.android.ui.markdown

import java.util.regex.Pattern

/** 一条资源引用。`path` 不含 scheme/host,`raw` 是命中原文(可能带 scheme+host)。 */
data class ResourceRef(
    val id: String,
    val exp: String,
    val sig: String,
    val ext: String,
    val path: String,
    val raw: String,
) {
    val kind: ResourceKind get() = ResourceKind.of(ext)
}

enum class ResourceKind {
    IMAGE, AUDIO, OTHER;

    companion object {
        // 对齐服务端 config.go:127-131 defaultResourceKinds()
        private val IMAGE_EXT = setOf(".jpg", ".jpeg", ".png", ".gif", ".webp")
        private val AUDIO_EXT = setOf(".m4a", ".mp3", ".webm", ".ogg", ".wav")

        fun of(ext: String): ResourceKind {
            val e = ext.lowercase()
            return when {
                e in IMAGE_EXT -> IMAGE
                e in AUDIO_EXT -> AUDIO
                else -> OTHER
            }
        }
    }
}

/**
 * 资源 URL 识别。正则**逐字**取自服务端 server/resource/parse.go:10,
 * 由 ResourceUrlTest#regexIsByteIdenticalToServerSource 看守(字符级漂移会变红)。
 */
object ResourceUrl {
    const val PATTERN: String = """(?i)(https?://[^\s"'<>)\]]*)?(/api/res/([A-Za-z0-9_-]{22})/([A-Za-z0-9_-]{6})/([A-Za-z0-9_-]{22})\.[A-Za-z0-9]{1,5})"""

    private val RE: Pattern = Pattern.compile(PATTERN)

    fun findAll(text: String): List<ResourceRef> {
        val m = RE.matcher(text)
        val out = mutableListOf<ResourceRef>()
        while (m.find()) {
            val path = m.group(2)!!
            val dot = path.lastIndexOf('.')
            out += ResourceRef(
                id = m.group(3)!!,
                exp = m.group(4)!!,
                sig = m.group(5)!!,
                ext = path.substring(dot + 1),
                path = path,
                raw = m.group(0)!!,
            )
        }
        return out
    }

    fun replaceAll(text: String, transform: (ResourceRef) -> String): String {
        val m = RE.matcher(text)
        val sb = StringBuilder(text.length)
        var last = 0
        while (m.find()) {
            val path = m.group(2)!!
            val dot = path.lastIndexOf('.')
            val ref = ResourceRef(m.group(3)!!, m.group(4)!!, m.group(5)!!, path.substring(dot + 1), path, m.group(0)!!)
            sb.append(text, last, m.start()).append(transform(ref))
            last = m.end()
        }
        sb.append(text, last, text.length)
        return sb.toString()
    }
}
```
> 注意:`\.` 与 `\s` 在 Kotlin 原始字符串里是**两个字符**(反斜杠 + 字母),这正是 Go 正则里的写法,不要"顺手"改成 `\.`。用测试里的字符串相等断言兜底。

- [ ] **Step 4: 运行确认通过**

```bash
make -C client/android ui GRADLE_ARGS=":app:testDebugUnitTest --tests com.notice.android.ui.markdown.ResourceUrlTest"
```
期望:PASS。若 `regexIsByteIdenticalToServerSource` 失败,打印两边字符串逐字符比对(差别通常是我方多/少了转义)。

- [ ] **Step 5: 提交**

```bash
git add client/android/app/src/main/java/com/notice/android/ui/markdown/ResourceUrl.kt \
  client/android/app/src/test/java/com/notice/android/ui/markdown/ResourceUrlTest.kt
git commit -m "android: 加资源 URL 识别(正则与服务端逐字一致)"
```

---

### Task 3: `BareUrlLinker` 裸 URL 可点(纯函数)

**Files:**
- Create: `client/android/app/src/main/java/com/notice/android/ui/markdown/BareUrlLinker.kt`
- Test: `client/android/app/src/test/java/com/notice/android/ui/markdown/BareUrlLinkerTest.kt`

**Interfaces:**
- Consumes: `ResourceUrl.findAll`(用于跳过资源 URL)
- Produces: `BareUrlLinker.link(src: String): String` —— 幂等;把裸 http(s) URL 包成 `<url>`;不动代码区、既有 `<...>`、既有链接目标 `](...)`、资源 URL。

- [ ] **Step 1: 写失败的测试**

```kotlin
package com.notice.android.ui.markdown

import org.junit.Assert.assertEquals
import org.junit.Test

class BareUrlLinkerTest {
    private val id = "9kQm2XvT4pR7sLbN3wYd6A"
    private val res = "/api/res/$id/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.jpg"

    @Test
    fun wrapsBareUrlInAngleBrackets() {
        assertEquals("见 <https://example.com/a> 结尾", BareUrlLinker.link("见 https://example.com/a 结尾"))
        assertEquals("<http://h:9090/x>", BareUrlLinker.link("http://h:9090/x"))
    }

    @Test
    fun trimsTrailingPunctuationAndUnpairedBrackets() {
        assertEquals("结束 <https://example.com/a>。", BareUrlLinker.link("结束 https://example.com/a。"))
        assertEquals("(<https://example.com/a>)", BareUrlLinker.link("(https://example.com/a)"))
        assertEquals("见 <https://example.com/a>?", BareUrlLinker.link("见 https://example.com/a?"))
    }

    @Test
    fun neverTouchesCodeRegions() {
        val inline = "这是 \u0060https://example.com/a\u0060 结尾"
        val fenced = "前\n\u0060\u0060\u0060\nhttps://example.com/b\n\u0060\u0060\u0060\n后"
        assertEquals(inline, BareUrlLinker.link(inline))
        assertEquals(fenced, BareUrlLinker.link(fenced))
        assertEquals(src, BareUrlLinker.link(src))
    }

    @Test
    fun skipsExistingAutolinksAndLinkTargets() {
        assertEquals("<https://example.com/a>", BareUrlLinker.link("<https://example.com/a>"))
        assertEquals("[文案](https://example.com/a)", BareUrlLinker.link("[文案](https://example.com/a)"))
    }

    @Test
    fun skipsResourceUrls() {
        assertEquals("图 $res", BareUrlLinker.link("图 $res"))
    }

    @Test
    fun doesNotBreakAngleBracketsInPlainText() {
        assertEquals("若 a < b 且 b > c 则", BareUrlLinker.link("若 a < b 且 b > c 则"))
    }

    @Test
    fun isIdempotent() {
        val once = BareUrlLinker.link("见 https://example.com/a 结尾")
        assertEquals(once, BareUrlLinker.link(once))
    }
}
```
> 测试里的 ` 是反引号;若 E2E/编辑器把它们改写,请确认 `neverTouchesCodeRegions` 的输入确实是"单反引号包裹的 URL"与"围栏代码块"。

- [ ] **Step 2: 运行确认失败**

```bash
make -C client/android ui GRADLE_ARGS=":app:testDebugUnitTest --tests com.notice.android.ui.markdown.BareUrlLinkerTest"
```
期望:编译失败(`Unresolved reference: BareUrlLinker`)

- [ ] **Step 3: 最小实现**

```kotlin
package com.notice.android.ui.markdown

/**
 * 把裸 URL 包成尖括号 autolink(CommonMark 原生,渲染后即 Markwon 的 LinkSpan),
 * 从而复用既有链接管线(linkColor / LinkMovementMethod),零新增依赖。
 *
 * 跳过:围栏代码块、行内代码、既有 `<...>`、既有链接目标 `](...)`、资源 URL(由资源管线接管)。
 * 幂等:包好之后再次进入会落到 `<` 分支而原样复制。
 */
object BareUrlLinker {

    private const val FENCE = "```"
    private const val TRAILING = ".,;:!?，。；！？、"
    private const val TRAILING_BRACKETS = ")]}"

    fun link(src: String): String {
        if (src.isEmpty()) return src
        val out = StringBuilder(src.length + 16)
        var i = 0
        while (i < src.length) {
            i = when {
                src.startsWith(FENCE, i) -> copyThrough(out, src, i, FENCE, FENCE.length)
                src[i] == '\u0060' -> copyThrough(out, src, i, "\u0060", 1)
                src[i] == '<' -> copyThrough(out, src, i, ">", 1)
                src.startsWith("](", i) -> copyLinkTarget(out, src, i)
                hasResourceAt(src, i) -> copyResource(out, src, i)
                hasSchemeAt(src, i) -> copyBareUrl(out, src, i)
                else -> { out.append(src[i]); i + 1 }
            }
        }
        return out.toString()
    }

    private fun copyThrough(out: StringBuilder, src: String, from: Int, token: String, tokenLen: Int): Int {
        val end = src.indexOf(token, from + tokenLen)
        val stop = if (end < 0) src.length else end + tokenLen
        out.append(src, from, stop)
        return stop
    }

    private fun copyLinkTarget(out: StringBuilder, src: String, from: Int): Int {
        var depth = 0
        var j = from + 1
        while (j < src.length) {
            when (src[j]) {
                '(' -> depth++
                ')' -> { depth--; if (depth == 0) { j++; return copyRange(out, src, from, j) } }
            }
            j++
        }
        return copyRange(out, src, from, src.length)
    }

    private fun copyRange(out: StringBuilder, src: String, from: Int, to: Int): Int {
        out.append(src, from, to)
        return to
    }

    private fun hasResourceAt(src: String, i: Int): Boolean {
        val tail = src.substring(i)
        val m = ResourceUrl.findAll(tail).firstOrNull() ?: return false
        return tail.startsWith(m.raw)
    }

    private fun copyResource(out: StringBuilder, src: String, i: Int): Int {
        val tail = src.substring(i)
        val m = ResourceUrl.findAll(tail).first()
        out.append(m.raw)
        return i + m.raw.length
    }

    private fun hasSchemeAt(src: String, i: Int): Boolean =
        src.startsWith("http://", i, ignoreCase = true) || src.startsWith("https://", i, ignoreCase = true)

    private fun copyBareUrl(out: StringBuilder, src: String, from: Int): Int {
        var j = from
        while (j < src.length && !src[j].isWhitespace() && src[j] != '<' && src[j] != '>' && src[j] != '"') j++
        var url = src.substring(from, j)
        url = url.trimEnd { it in TRAILING }
        while (url.length > 1 && url.last() in TRAILING_BRACKETS &&
            url.count { it == url.last() } > url.count { it == url.last() - 1 }
        ) url = url.dropLast(1)
        if (url.length <= 8) { // 只有 scheme,不是 URL
            out.append(src, from, j)
            return j
        }
        out.append('<').append(url).append('>')
        return from + url.length
    }
}
```

> 说明:`copyBareUrl` 只消费 URL 自身长度(尾部被剔掉的标点会继续走主循环,原样输出);
> `hasResourceAt` 用"从当前位置起能否匹配到资源 URL"来避免把资源 URL 当普通链接。
> 括号配对判断只在"右括号数量多于左括号"时剪尾,因此 `(https://a/b)` 会保留 URL 内部成对的括号。

- [ ] **Step 4: 运行确认通过**

```bash
make -C client/android ui GRADLE_ARGS=":app:testDebugUnitTest --tests com.notice.android.ui.markdown.BareUrlLinkerTest"
```
期望:PASS(7 个用例)

- [ ] **Step 5: 负向对照(证明测试有牙)**

把 `hasResourceAt` 分支临时删掉,重跑:期望 `skipsResourceUrls` **FAILED**。
再把 `src[i] == '`' -> copyThrough(...)` 分支临时删掉:期望 `neverTouchesCodeRegions` **FAILED**。
两次都改回来并重跑确认全绿,**不要留下任何 TEMP 标记**(可用 `grep -rn TEMP client/android/app/src/main` 自检)。

- [ ] **Step 6: 提交**

```bash
git add client/android/app/src/main/java/com/notice/android/ui/markdown/BareUrlLinker.kt \
  client/android/app/src/test/java/com/notice/android/ui/markdown/BareUrlLinkerTest.kt
git commit -m "android: 加裸 URL 转尖括号 autolink(零新增依赖,跳过代码区与资源 URL)"
```

---

### Task 4: `MarkdownNormalizer` 规范化管线(纯函数 + 渲染级验证)

**Files:**
- Create: `client/android/app/src/main/java/com/notice/android/ui/markdown/MarkdownNormalizer.kt`
- Test: `client/android/app/src/test/java/com/notice/android/ui/markdown/MarkdownNormalizerTest.kt`

**Interfaces:**
- Consumes: `ResourceUrl.findAll` / `ResourceUrl.replaceAll` / `ResourceRef.kind` / `ResourceKind`(`ResourceKind.IMAGE` 等)
- Produces: `MarkdownNormalizer.normalize(src: String): String`(顺序:HTML→Markdown → 裸资源 URL→可渲染形态 → 图片独占段落);`MarkdownNormalizer.htmlToMarkdown(src: String): String` 与 `MarkdownNormalizer.resourceUrlsToMarkdown(src: String): String` 作为可单独测试的两步(纯函数)。

- [ ] **Step 1: 写失败的测试**

```kotlin
package com.notice.android.ui.markdown

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.noties.markwon.Markwon
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MarkdownNormalizerTest {
    private val id = "9kQm2XvT4pR7sLbN3wYd6A"
    private val img = "/api/res/$id/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.jpg"
    private val aud = "/api/res/$id/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.m4a"

    @Test
    fun htmlTagsBecomeMarkdown() {
        val out = MarkdownNormalizer.htmlToMarkdown("这是一条 <b>很长</b> 的 <i>消息</i> 与 <code>git branch</code>")
        assertTrue(out, out.contains("**很长**"))
        assertTrue(out, out.contains("*消息*"))
        assertTrue(out, out.contains("\u0060git branch\u0060"))
    }

    @Test
    fun htmlAnchorBecomesExplicitLink() {
        assertEquals("点 [这里](https://example.com/a) 看", MarkdownNormalizer.htmlToMarkdown("点 <a href=\"https://example.com/a\">这里</a> 看"))
    }

    @Test
    fun htmlBrBecomesHardBreak() {
        // F23:core 的 SoftLineBreak 只追加空格 => 必须落成 hard break(行尾两空格 + 换行)
        val out = MarkdownNormalizer.htmlToMarkdown("第一行<br>第二行")
        assertEquals("第一行  \n第二行", out)
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val rendered = Markwon.create(ctx).toMarkdown(out).toString()
        assertTrue("渲染后必须真的换行: " + rendered, rendered.contains("\n"))
    }

    @Test
    fun htmlIsNotTouchedInsideCode() {
        val src = "说明:\n\u0060\u0060\u0060\nList<String> x = a < b;\n\u0060\u0060\u0060\n结束"
        assertEquals(src, MarkdownNormalizer.htmlToMarkdown(src))
    }

    @Test
    fun imageResourceBecomesMarkdownImage() {
        assertEquals("图 ![]($img)", MarkdownNormalizer.resourceUrlsToMarkdown("图 $img"))
    }

    @Test
    fun audioResourceBecomesPlaceholderText() {
        val out = MarkdownNormalizer.resourceUrlsToMarkdown("听 $aud")
        assertTrue(out, out.contains("🎙 音频"))
        assertTrue("原 URL 不应留在正文里: " + out, !out.contains("/api/res/"))
    }

    @Test
    fun imageParagraphGetsOwnParagraph() {
        assertEquals("前\n\n![]($img)\n\n后", MarkdownNormalizer.normalize("前![]($img)后"))
    }

    @Test
    fun pipelineOrderIsHtmlThenResourceThenParagraph() {
        val out = MarkdownNormalizer.normalize("<b>图</b>$img")
        assertEquals("**图**\n\n![]($img)", out)
    }
}
```

- [ ] **Step 2: 运行确认失败**

```bash
make -C client/android ui GRADLE_ARGS=":app:testDebugUnitTest --tests com.notice.android.ui.markdown.MarkdownNormalizerTest"
```
期望:编译失败(`Unresolved reference: MarkdownNormalizer`)

- [ ] **Step 3: 最小实现**

```kotlin
package com.notice.android.ui.markdown

/**
 * 正文规范化(纯函数,顺序即管线顺序):
 *  1. 常用内联 HTML → Markdown(设计稿示例文案本身就是 HTML);
 *  2. 裸资源 URL → 可渲染形态(image → ![](url);audio/other → 占位文本);
 *  3. 图片独占段落(设计稿 .img 是块级 div)。
 * 其余裸 URL 由 BareUrlLinker 在渲染前处理。
 */
object MarkdownNormalizer {

    private val CODE_REGION = Regex("\u0060\u0060\u0060[\\s\\S]*?\u0060\u0060\u0060|\u0060[^\u0060]*\u0060")

    fun normalize(src: String): String = imageParagraphs(resourceUrlsToMarkdown(htmlToMarkdown(src)))

    /** 只对代码区之外的片段做转换(代码区原样保留)。 */
    private inline fun outsideCode(src: String, transform: (String) -> String): String {
        val sb = StringBuilder(src.length)
        var last = 0
        for (m in CODE_REGION.findAll(src)) {
            sb.append(transform(src.substring(last, m.range.first)))
            sb.append(m.value)
            last = m.range.last + 1
        }
        sb.append(transform(src.substring(last)))
        return sb.toString()
    }

    fun htmlToMarkdown(src: String): String = outsideCode(src) { seg ->
        var s = seg
        s = Regex("(?is)<br\\s*/?>").replace(s, "  \n")
        s = Regex("(?is)<(b|strong)>(.*?)</\\1>").replace(s, "**$2**")
        s = Regex("(?is)<(i|em)>(.*?)</\\1>").replace(s, "*$2*")
        s = Regex("(?is)<code>(.*?)</code>").replace(s, "\u0060$1\u0060")
        s = Regex("(?is)<a\\s+href=[\"\x27]([^\"\x27]+)[\"\x27][^>]*>(.*?)</a>").replace(s, "[$2]($1)")
        s = s.replace(Regex("(?is)</?[a-z][a-z0-9]*[^>]*>"), "") // 其余标签解包(含 .img 装饰 div)
        s
    }

    fun resourceUrlsToMarkdown(src: String): String = outsideCode(src) { seg ->
        ResourceUrl.replaceAll(seg) { ref ->
            when (ref.kind) {
                ResourceKind.IMAGE -> "![](${ref.raw})"
                ResourceKind.AUDIO -> "🎙 音频"
                ResourceKind.OTHER -> "📄 文件"
            }
        }
    }

    /** 图片(已被 ![](url) 形态占满整段的段落)前后各留一个空行。 */
    private fun imageParagraphs(src: String): String {
        val lines = src.split("\n")
        val out = mutableListOf<String>()
        for (line in lines) {
            val trimmed = line.trim()
            val isImageOnly = trimmed.isNotEmpty() && Regex("^(!\\[[^\\]]*\\]\\([^)]*\\)\\s*)+$").matches(trimmed)
            if (isImageOnly) {
                if (out.isNotEmpty() && out.last().isNotEmpty()) out += ""
                out += trimmed
                out += ""
            } else {
                out += line
            }
        }
        return out.joinToString("\n").replace(Regex("\n{3,}"), "\n\n").trim('\n')
    }
}
```

- [ ] **Step 4: 运行确认通过**

```bash
make -C client/android ui GRADLE_ARGS=":app:testDebugUnitTest --tests com.notice.android.ui.markdown.MarkdownNormalizerTest"
```
期望:PASS(8 个用例)

> 实现提示:`outsideCode` 先切出代码区再转换,因此 `List<String>`、`a < b`、代码块里的 HTML 都不会被误处理;
> `resourceUrlsToMarkdown` 用 `ref.raw` 而不是 `ref.path`,保留了原有的 scheme/host。

- [ ] **Step 5: 提交**

```bash
git add client/android/app/src/main/java/com/notice/android/ui/markdown/MarkdownNormalizer.kt \
  client/android/app/src/test/java/com/notice/android/ui/markdown/MarkdownNormalizerTest.kt
git commit -m "android: 加正文规范化管线(HTML→Markdown、资源 URL、图片独占段落)"
```

---

### Task 5: 设计 token 主题与引用块 span

**Files:**
- Create: `client/android/app/src/main/java/com/notice/android/ui/markdown/DesignMarkdownTheme.kt`
- Create: `client/android/app/src/main/java/com/notice/android/ui/markdown/DesignSpans.kt`
- Modify: `client/android/app/src/main/res/values/md_dimens.xml`(加 `md_rule_h`=1dp)
- Test: `client/android/app/src/test/java/com/notice/android/ui/markdown/DesignMarkdownThemeTest.kt`

**Interfaces:**
- Consumes: Task 1 的 `@color/`、`@dimen/` 资源;`MarkwonTheme.Builder` 的 23 个 setter
- Produces: `DesignMarkdownTheme(ctx: Context, resources: Resources)`(继承 `AbstractMarkwonPlugin`,实现 `configureTheme`)、`DesignSpans.install(builder: MarkwonSpansFactory.Builder, ctx: Context)`(把 `BlockQuote` 的 factory 换成自定义的 `PaddedQuoteSpanFactory`);`DesignSpans.LINK_IS_UNDERLINED = false`。

- [ ] **Step 1: 写失败的测试**

```kotlin
package com.notice.android.ui.markdown

import android.content.Context
import android.graphics.Paint
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import androidx.test.core.app.ApplicationProvider
import io.noties.markwon.AbstractMarkwonPlugin
import io.noties.markwon.Markwon
import io.noties.markwon.MarkwonConfiguration
import io.noties.markwon.MarkwonPlugin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * MarkwonTheme 的链接色/代码字号等**没有公开 getter**(spec F21),
 * 因此断言方式是:渲染后取 span,调 updateDrawState(paint),再读 Paint 属性。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
open class DesignMarkdownThemeTest {
    protected val ctx: Context get() = ApplicationProvider.getApplicationContext()

    protected fun markwon(): Markwon = Markwon.builder(ctx)
        .usePlugin(DesignMarkdownTheme(ctx))
        .usePlugin(object : AbstractMarkwonPlugin() {
            override fun configureSpansFactory(builder: io.noties.markwon.MarkwonSpansFactory.Builder) {
                DesignSpans.install(builder, ctx)
            }
        })
        .build()

    /** 按 simpleName 取 span(不绑包路径)。 */
    protected fun spanNamed(sp: Spanned, simpleName: String): Any {
        val all = sp.getSpans(0, sp.length, Any::class.java).filter { it.javaClass.simpleName == simpleName }
        assertNotNull("没有找到 " + simpleName, all.firstOrNull())
        return all.first()
    }

    @Test
    fun linkColorIsDesignBrand() {
        val sp = markwon().toMarkdown("[文案](https://example.com/a)")
        val link = spanNamed(sp, "LinkSpan") as android.text.style.CharacterStyle
        val paint = Paint()
        link.updateDrawState(android.text.TextPaint(paint))
        assertEquals(ctx.getColor(com.notice.android.R.color.colorPrimary), paint.color)
    }

    @Test
    fun codeChipUsesDesignBackground() {
        val sp = markwon().toMarkdown("看 \u0060git branch\u0060 一眼")
        val code = spanNamed(sp, "CodeSpan") as android.text.style.CharacterStyle
        val paint = android.text.TextPaint()
        code.updateDrawState(paint)
        assertEquals(ctx.getColor(com.notice.android.R.color.colorCodebg), paint.bgColor)
        assertEquals(ctx.resources.getDimensionPixelSize(com.notice.android.R.dimen.md_code_text), paint.textSize.toInt())
    }

    @Test
    fun quoteUsesDesignTextColorAndPadding() {
        val sp = markwon().toMarkdown("> 引用一行")
        val fg = spanNamed(sp, "ForegroundColorSpan") as ForegroundColorSpan
        assertEquals(ctx.getColor(com.notice.android.R.color.textSecondary), fg.foregroundColor)
        val lm = spanNamed(sp, "QuoteLeadingMarginSpan") as android.text.style.LeadingMarginSpan
        // 竖线 3dp + 内边距 8dp => 文字缩进 11dp
        assertEquals(
            ctx.resources.getDimensionPixelSize(com.notice.android.R.dimen.md_quote_width) +
                ctx.resources.getDimensionPixelSize(com.notice.android.R.dimen.md_quote_pad),
            lm.getLeadingMargin(true),
        )
        // 列表缩进不受影响(F22 已确认 blockMargin 默认 24dp)
        val list = markwon().toMarkdown("- 一项")
        val lm2 = list.getSpans(0, list.length, android.text.style.LeadingMarginSpan::class.java).first()
        assertEquals((24 * ctx.resources.displayMetrics.density).toInt(), lm2.getLeadingMargin(true))
    }

}

/** 夜间限定符下重跑同一组断言(values-night 覆盖 colorPrimary/colorCodebg/textSecondary)。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "night")
class DesignMarkdownThemeNightTest : DesignMarkdownThemeTest()
```
> `nightModeUsesNightTokens` 的断言在 Step 4 里用 Robolectric 的 `@Config(qualifiers = "night")` 单独跑一次:
> 把上一行测试体换成与 `linkColorIsDesignBrand` 相同的断言,并确认取到的是 `values-night/colors.xml` 的值。
> 若不想拆两个类,也可以直接在类上加 `@Config(sdk = [33], qualifiers = "night")` 与 `"notnight"` 两个子类。

- [ ] **Step 2: 运行确认失败**

```bash
make -C client/android ui GRADLE_ARGS=":app:testDebugUnitTest --tests com.notice.android.ui.markdown.DesignMarkdownThemeTest"
```
期望:编译失败(`Unresolved reference: DesignMarkdownTheme`)

- [ ] **Step 3: 最小实现**

先在 `res/values/md_dimens.xml` 里补一条(分隔线高度):

```xml
    <dimen name="md_rule_h">1dp</dimen>
```

```kotlin
package com.notice.android.ui.markdown

import android.content.Context
import android.graphics.Typeface
import com.notice.android.R
import io.noties.markwon.AbstractMarkwonPlugin
import io.noties.markwon.core.MarkwonTheme

/** 把设计稿(消息正文)的 token 写进 MarkwonTheme。 */
class DesignMarkdownTheme(private val ctx: Context) : AbstractMarkwonPlugin() {

    override fun configureTheme(builder: MarkwonTheme.Builder) {
        val res = ctx.resources
        builder
            .linkColor(ctx.getColor(R.color.colorPrimary))
            .isLinkUnderlined(false)
            .codeBackgroundColor(ctx.getColor(R.color.colorCodebg))
            .codeTypeface(Typeface.MONOSPACE)
            .codeTextSize(res.getDimensionPixelSize(R.dimen.md_code_text))
            .blockQuoteWidth(res.getDimensionPixelSize(R.dimen.md_quote_width))
            .blockQuoteColor(ctx.getColor(R.color.textSecondary))
            .listItemColor(ctx.getColor(R.color.textSecondary))
            .thematicBreakColor(ctx.getColor(R.color.colorLine))
            .thematicBreakHeight(res.getDimensionPixelSize(R.dimen.md_rule_h))
        // 刻意不设 headingBreakColor:默认透明;设成 --line 会在标题后凭空画一条设计稿没有的线
        // 刻意不设 codeTextColor:默认 0 时继承 TextView 的 --ink,设了反而多此一举
    }
}
```

```kotlin
package com.notice.android.ui.markdown

import android.content.Context
import android.text.style.ForegroundColorSpan
import com.notice.android.R
import io.noties.markwon.MarkwonConfiguration
import io.noties.markwon.MarkwonSpansFactory
import io.noties.markwon.RenderProps
import io.noties.markwon.SpanFactory
import org.commonmark.node.BlockQuote

/** core 的引用块只画竖线、不改文字色(全 jar 无 ForegroundColorSpan),这里补上。 */
object DesignSpans {

    fun install(builder: MarkwonSpansFactory.Builder, ctx: Context) {
        builder.setFactory(BlockQuote::class.java, PaddedQuoteSpanFactory(ctx))
    }

    private class PaddedQuoteSpanFactory(private val ctx: Context) : SpanFactory {

        override fun getSpans(configuration: MarkwonConfiguration, props: RenderProps): Any {
            val pad = ctx.resources.getDimensionPixelSize(R.dimen.md_quote_pad)
            return arrayOf(
                QuoteLeadingMarginSpan(
                    lineWidth = ctx.resources.getDimensionPixelSize(R.dimen.md_quote_width),
                    pad = pad,
                    lineColor = ctx.getColor(R.color.textSecondary),
                ),
                ForegroundColorSpan(ctx.getColor(R.color.textSecondary)),
            )
        }
    }

    /** 竖线 3dp + 内边距 8dp => 文字整体缩进 11dp;竖线用 --mut 自绘(不改 paint,不影响正文颜色)。 */
    private class QuoteLeadingMarginSpan(
        private val lineWidth: Int,
        private val pad: Int,
        lineColor: Int,
    ) : android.text.style.LeadingMarginSpan {
        private val linePaint = android.graphics.Paint().apply { color = lineColor }
        private val rect = android.graphics.Rect()

        override fun getLeadingMargin(first: Boolean): Int = lineWidth + pad

        override fun drawLeadingMargin(
            canvas: android.graphics.Canvas, paint: android.graphics.Paint, x: Int, dir: Int,
            top: Int, baseline: Int, bottom: Int, text: CharSequence, start: Int, end: Int,
            first: Boolean, layout: android.text.Layout,
        ) {
            val left = if (dir > 0) x else x - lineWidth
            rect.set(left, top, left + lineWidth, bottom)
            canvas.drawRect(rect, linePaint)
        }
    }
}
```
> 若 `MarkwonTheme.emptyBuilder().build()` 在运行时被 core 用到而抛错,改用最简的可行方案:
> **不继承 core span**,自己实现 `LeadingMarginSpan`(画竖线用 `md_quote_width`/`--mut`,并在 `drawLeadingMargin` 里不改 paint),
> 文字色仍由 `ForegroundColorSpan` 负责。两条路都能满足 `quoteUsesDesignTextColorAndPadding` 的断言。

- [ ] **Step 4: 运行确认通过(含夜间)**

```bash
make -C client/android ui GRADLE_ARGS=":app:testDebugUnitTest --tests com.notice.android.ui.markdown.DesignMarkdownThemeTest"
```
期望:PASS。随后把类上的 `@Config` 临时改为 `@Config(sdk = [33], qualifiers = "night")` 再跑一次,
确认 `linkColorIsDesignBrand` 取到的是 `values-night` 的 `#5AA7F0`(即 `R.color.colorPrimary` 在 night 下被覆盖),然后把 `@Config` 改回并再跑一次。

- [ ] **Step 5: 提交**

```bash
git add client/android/app/src/main/java/com/notice/android/ui/markdown/DesignMarkdownTheme.kt \
  client/android/app/src/main/java/com/notice/android/ui/markdown/DesignSpans.kt \
  client/android/app/src/main/res/values/md_dimens.xml \
  client/android/app/src/test/java/com/notice/android/ui/markdown/DesignMarkdownThemeTest.kt
git commit -m "android: Markdown 样式对齐设计 token(含引用块文字色与缩进)"
```

---

### Task 6: 图片占位 Drawable(设计稿 `.img`)

**Files:**
- Create: `client/android/app/src/main/java/com/notice/android/ui/markdown/ImagePlaceholderDrawable.kt`
- Test: `client/android/app/src/test/java/com/notice/android/ui/markdown/ImagePlaceholderDrawableTest.kt`

**Interfaces:**
- Consumes: Task 1 的 `@dimen/md_img_*`、`@color/md_img_from|to`
- Produces: `ImagePlaceholderDrawable`(`Drawable` 子类,构造参数 `widthPx, heightPx, radiusPx, fromColor, toColor, label, labelSizePx, labelColor, gapPx`,并把它们暴露为 `internal val` 便于断言);伴生工厂 `ImagePlaceholderDrawable.from(ctx): ImagePlaceholderDrawable`。

- [ ] **Step 1: 写失败的测试**

```kotlin
package com.notice.android.ui.markdown

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.notice.android.R
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 几何/配色断言(JVM)。**不做像素断言**:135 度渐变下左右中点是混色、圆角处角像素透明,
 * 像素判定放到真机(Espresso 用例 12)。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ImagePlaceholderDrawableTest {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun usesDesignSizesAndGradient() {
        val d = ImagePlaceholderDrawable.from(ctx)
        assertEquals(ctx.resources.getDimensionPixelSize(R.dimen.md_img_h), d.heightPx)
        assertEquals(ctx.resources.getDimensionPixelSize(R.dimen.md_img_radius).toFloat(), d.radiusPx, 0.01f)
        assertEquals(ctx.getColor(R.color.md_img_from), d.fromColor)
        assertEquals(ctx.getColor(R.color.md_img_to), d.toColor)
        assertEquals("图片", d.label)
    }

    @Test
    fun intrinsicHeightIncludesVerticalGap() {
        val d = ImagePlaceholderDrawable.from(ctx)
        val gap = ctx.resources.getDimensionPixelSize(R.dimen.md_img_gap)
        assertEquals(d.heightPx + gap * 2, d.intrinsicHeight)
    }
}
```

- [ ] **Step 2: 运行确认失败**

```bash
make -C client/android ui GRADLE_ARGS=":app:testDebugUnitTest --tests com.notice.android.ui.markdown.ImagePlaceholderDrawableTest"
```
期望:编译失败(`Unresolved reference: ImagePlaceholderDrawable`)

- [ ] **Step 3: 最小实现**

```kotlin
package com.notice.android.ui.markdown

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import com.notice.android.R

/**
 * 设计稿 .md .img 的占位:圆角 10dp + 135 度渐变 + 居中 12sp「图片」(--mut),
 * 上下各留 md_img_gap 的内边距(.img{margin-top:6px} 在内联 span 里没有 margin 通道)。
 *
 * 宽度在构造时是**静态**的:placeholder() 被调用时 AsyncDrawable 还不知道可用宽度(spec F24),
 * 真正的满宽由 MessageImageSizeResolver 在 draw 期施加。
 */
class ImagePlaceholderDrawable(
    internal val widthPx: Int,
    internal val heightPx: Int,
    internal val radiusPx: Float,
    internal val fromColor: Int,
    internal val toColor: Int,
    internal val label: String,
    labelSizePx: Float,
    labelColor: Int,
    internal val gapPx: Int,
) : Drawable() {

    private val bg = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = labelSizePx
        color = labelColor
    }
    private val rect = RectF()

    override fun getIntrinsicWidth(): Int = widthPx
    override fun getIntrinsicHeight(): Int = heightPx + gapPx * 2

    override fun draw(canvas: Canvas) {
        val top = bounds.top + gapPx
        rect.set(bounds.left.toFloat(), top.toFloat(), bounds.right.toFloat(), (top + heightPx).toFloat())
        bg.shader = LinearGradient(
            rect.left, rect.top, rect.right, rect.bottom, fromColor, toColor, Shader.TileMode.CLAMP,
        )
        canvas.drawRoundRect(rect, radiusPx, radiusPx, bg)
        val cy = rect.centerY() - (text.descent() + text.ascent()) / 2f
        canvas.drawText(label, rect.centerX(), cy, text)
    }

    override fun setAlpha(alpha: Int) { bg.alpha = alpha; text.alpha = alpha }
    override fun setColorFilter(colorFilter: ColorFilter?) { bg.colorFilter = colorFilter; text.colorFilter = colorFilter }
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    companion object {
        fun from(ctx: Context): ImagePlaceholderDrawable {
            val res = ctx.resources
            return ImagePlaceholderDrawable(
                widthPx = res.getDimensionPixelSize(R.dimen.md_img_max_h) * 16 / 9, // 静态上限(被 resolver 覆盖)
                heightPx = res.getDimensionPixelSize(R.dimen.md_img_h),
                radiusPx = res.getDimensionPixelSize(R.dimen.md_img_radius).toFloat(),
                fromColor = ctx.getColor(R.color.md_img_from),
                toColor = ctx.getColor(R.color.md_img_to),
                label = "图片",
                labelSizePx = res.getDimensionPixelSize(R.dimen.md_img_label).toFloat(),
                labelColor = ctx.getColor(R.color.textSecondary),
                gapPx = res.getDimensionPixelSize(R.dimen.md_img_gap),
            )
        }
    }
}
```

- [ ] **Step 4: 运行确认通过**

```bash
make -C client/android ui GRADLE_ARGS=":app:testDebugUnitTest --tests com.notice.android.ui.markdown.ImagePlaceholderDrawableTest"
```
期望:PASS(2 个用例)

- [ ] **Step 5: 提交**

```bash
git add client/android/app/src/main/java/com/notice/android/ui/markdown/ImagePlaceholderDrawable.kt \
  client/android/app/src/test/java/com/notice/android/ui/markdown/ImagePlaceholderDrawableTest.kt
git commit -m "android: 加设计稿图片占位 Drawable(90dp/圆角/渐变/居中文字)"
```

---

### Task 7: Coil 取图 + 尺寸决策 + 图片 span 注册

**Files:**
- Create: `client/android/app/src/main/java/com/notice/android/ui/markdown/MessageImageSizeResolver.kt`
- Create: `client/android/app/src/main/java/com/notice/android/ui/markdown/CoilAsyncDrawableLoader.kt`
- Create: `client/android/app/src/main/java/com/notice/android/ui/markdown/ResourceImagesPlugin.kt`
- Test: `client/android/app/src/test/java/com/notice/android/ui/markdown/MessageImageSizeResolverTest.kt`
- Test: `client/android/app/src/test/java/com/notice/android/ui/markdown/CacheKeyTest.kt`

**Interfaces:**
- Consumes: `ResourceUrl.findAll`;`ImagePlaceholderDrawable`(Task 6);Coil `ImageLoader` / `ImageRequest`
- Produces:`MessageImageSizeResolver(ctx)`(继承 `ImageSizeResolver`,实现 `resolveImageSize(drawable: AsyncDrawable): Rect`);`CoilAsyncDrawableLoader(ctx, imageLoader)`(继承 `AsyncDrawableLoader`;含 `internal fun buildRequest(ctx, destination, ref?): ImageRequest` 供测试断言缓存键);`ResourceImagesPlugin(ctx, loader)`(继承 `AbstractMarkwonPlugin`,注册 `ImageSpanFactory` 并注入 loader/resolver)。

- [ ] **Step 1: 写失败的测试**

```kotlin
package com.notice.android.ui.markdown

import android.content.Context
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import androidx.test.core.app.ApplicationProvider
import com.notice.android.R
import io.noties.markwon.image.AsyncDrawable
import io.noties.markwon.image.AsyncDrawableLoader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MessageImageSizeResolverTest {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val resolver get() = MessageImageSizeResolver(ctx)
    private val noop = AsyncDrawableLoader.noOp()

    private fun drawable(url: String) = AsyncDrawable(url, noop, resolver, null)

    /** 宽度必须来自 draw 期的 canvasWidth(F24:构造期拿不到)。 */
    @Test
    fun placeholderIsFullWidthAndDesignHeight() {
        val d = drawable("https://h/api/res/a.png")
        d.initWithKnownDimensions(1080, 42f)
        d.setResult(ImagePlaceholderDrawable.from(ctx))
        val rect: Rect = resolver.resolveImageSize(d)
        assertEquals(1080, rect.width())
        assertEquals(ctx.resources.getDimensionPixelSize(R.dimen.md_img_h), rect.height())
    }

    @Test
    fun realImageIsFullWidthKeepingRatioCappedAtMax() {
        val d = drawable("https://h/api/res/a.png")
        d.initWithKnownDimensions(1080, 42f)
        d.setResult(object : Drawable() {
            override fun getIntrinsicWidth() = 1000
            override fun getIntrinsicHeight() = 100
            override fun draw(canvas: android.graphics.Canvas) = Unit
            override fun setAlpha(alpha: Int) = Unit
            override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) = Unit
            override fun getOpacity() = android.graphics.PixelFormat.OPAQUE
        })
        val rect = resolver.resolveImageSize(d)
        assertEquals(1080, rect.width())
        // 等比高 = 1080 * 100 / 1000 = 108 < 上限(240dp 对应 px),故取等比结果
        assertEquals(1080 * 100 / 1000, rect.height())
        val tall = drawable("https://h/api/res/b.png")
        tall.initWithKnownDimensions(1080, 42f)
        tall.setResult(object : Drawable() {
            override fun getIntrinsicWidth() = 200
            override fun getIntrinsicHeight() = 400
            override fun draw(canvas: android.graphics.Canvas) = Unit
            override fun setAlpha(alpha: Int) = Unit
            override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) = Unit
            override fun getOpacity() = android.graphics.PixelFormat.OPAQUE
        })
        assertEquals(ctx.resources.getDimensionPixelSize(R.dimen.md_img_max_h), resolver.resolveImageSize(tall).height())
    }
}
```
> 上限的 px 值请用 `ctx.resources.getDimensionPixelSize(R.dimen.md_img_max_h)` 现算,不要写死 720。

```kotlin
package com.notice.android.ui.markdown

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 缓存键必须只用资源 id:URL 每次重签都会变(spec §6.3)。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class CacheKeyTest {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val loader get() = CoilAsyncDrawableLoader(ctx, coil.ImageLoader(ctx))
    private val idA = "9kQm2XvT4pR7sLbN3wYd6A"
    private val idB = "Zm9vYmFyYmF6cXV1eDEyMzQ1Ng"

    private fun ref(path: String) = ResourceUrl.findAll(path).first()

    @Test
    fun diskCacheKeyIsResourceId() {
        val path = "/api/res/$idA/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.jpg"
        val req = loader.buildRequest(ctx, path, ref(path))
        assertEquals(idA, req.diskCacheKey)
        assertNotNull(req.memoryCacheKey)
    }

    @Test
    fun resigningKeepsTheSameCacheKey() {
        val p1 = "/api/res/$idA/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.jpg"
        val p2 = "/api/res/$idA/ZZZZZ9/QQQQQQQQQQQQQQQQQQQQQQ.jpg"
        val k1 = loader.buildRequest(ctx, p1, ref(p1)).memoryCacheKey
        val k2 = loader.buildRequest(ctx, p2, ref(p2)).memoryCacheKey
        assertEquals(k1, k2)
        val other = "/api/res/$idB/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.jpg"
        assertNotEquals(k1, loader.buildRequest(ctx, other, ref(other)).memoryCacheKey)
    }
}
```

- [ ] **Step 2: 运行确认失败**

```bash
make -C client/android ui GRADLE_ARGS=":app:testDebugUnitTest --tests com.notice.android.ui.markdown.MessageImageSizeResolverTest"
```
期望:编译失败(`Unresolved reference: MessageImageSizeResolver`)

- [ ] **Step 3: 最小实现**

```kotlin
package com.notice.android.ui.markdown

import android.content.Context
import android.graphics.Rect
import com.notice.android.R
import io.noties.markwon.image.AsyncDrawable
import io.noties.markwon.image.ImageSizeResolver
import kotlin.math.max
import kotlin.math.min

/**
 * 尺寸决策(必须代替 core 默认的 ImageSizeResolverDef:它在 IMAGE_SIZE==null 时只缩不放):
 *  - 占位:满宽 x 90dp;
 *  - 真图:满宽等比,高度上限 md_img_max_h。
 * 可用宽度只能在这里拿(F24:placeholder() 阶段 canvasWidth=0)。
 */
class MessageImageSizeResolver(private val ctx: Context) : ImageSizeResolver() {

    override fun resolveImageSize(drawable: AsyncDrawable): Rect {
        val res = ctx.resources
        val width = max(0, drawable.lastKnownCanvasWidth)
        val result = drawable.result
        if (result is ImagePlaceholderDrawable || result == null) {
            return Rect(0, 0, width, res.getDimensionPixelSize(R.dimen.md_img_h))
        }
        val maxH = res.getDimensionPixelSize(R.dimen.md_img_max_h)
        val w = result.intrinsicWidth
        val h = result.intrinsicHeight
        val height = if (w > 0 && h > 0) min(maxH, (width.toLong() * h / w).toInt()) else maxH
        return Rect(0, 0, width, max(1, height))
    }
}
```

```kotlin
package com.notice.android.ui.markdown

import android.content.Context
import android.graphics.drawable.Drawable
import coil.ImageLoader
import coil.request.CachePolicy
import coil.request.Disposable
import coil.request.ImageRequest
import io.noties.markwon.image.AsyncDrawable
import io.noties.markwon.image.AsyncDrawableLoader
import java.util.WeakHashMap

/** Coil 支撑的取图器:占位走设计稿 drawable,结果按资源 id 缓存。 */
class CoilAsyncDrawableLoader(
    private val ctx: Context,
    private val imageLoader: ImageLoader,
) : AsyncDrawableLoader() {

    private val jobs = WeakHashMap<AsyncDrawable, Disposable>()

    override fun placeholder(drawable: AsyncDrawable): Drawable = ImagePlaceholderDrawable.from(ctx)

    override fun load(drawable: AsyncDrawable) {
        val destination = drawable.destination ?: return
        val ref = ResourceUrl.findAll(destination).firstOrNull()
        val request = buildRequest(ctx, destination, ref)
        jobs[drawable] = imageLoader.enqueue(
            request.newBuilder()
                .target(
                    onSuccess = { result ->
                        drawable.setResult(result)
                        drawable.invalidateSelf()
                    },
                    onError = { NoticeLog.w("Markdown", "取图失败: $destination") },
                )
                .build(),
        )
    }

    override fun cancel(drawable: AsyncDrawable) {
        jobs.remove(drawable)?.dispose()
    }

    /** 缓存键只用资源 id(内容寻址、不可变;签名 URL 会变)。测试直接断言本函数产物。 */
    internal fun buildRequest(ctx: Context, destination: String, ref: ResourceRef?): ImageRequest {
        val key = ref?.id ?: destination
        return ImageRequest.Builder(ctx)
            .data(resolveUrl(ctx, destination, ref))
            .memoryCacheKey(key)
            .diskCacheKey(key)
            .build()
    }

    /** 相对形式用 host + httpPort 补全(spec §6.2;port 是 MQTT 的 9091,不能用)。 */
    internal fun resolveUrl(ctx: Context, destination: String, ref: ResourceRef?): String {
        if (destination.startsWith("http://", true) || destination.startsWith("https://", true)) return destination
        val cfg = NoticeConfigAccess.load(ctx) ?: return destination
        return "http://" + cfg.host + ":" + cfg.httpPort + destination
    }
}
```
> `NoticeConfigAccess` 是本任务新增的一行小适配(避免 markdown 包直接依赖 `NoticeConfigStore` 的构造):
> `object NoticeConfigAccess { fun load(ctx: Context) = runCatching { NoticeConfigStore(ctx).load() }.getOrNull() }`;
> `onSuccess/onError` 用 Coil 的 `Target` 内联辅助(见下方补充),或直接写 `object : coil.target.Target { ... }`。
> 记得 import Coil 的 target 扩展:`import coil.request.target`(`ImageRequest.Builder.target(onSuccess=, onError=)`);
> `NoticeLog` 用仓库既有门面 `com.notice.android.util.NoticeLog`。

```kotlin
package com.notice.android.ui.markdown

import android.content.Context
import io.noties.markwon.AbstractMarkwonPlugin
import io.noties.markwon.MarkwonConfiguration
import io.noties.markwon.MarkwonSpansFactory
import io.noties.markwon.image.ImageSpanFactory
import io.noties.markwon.image.AsyncDrawableLoader
import org.commonmark.node.Image

/** 注册图片 span(core 的 CorePlugin 没有 ImageSpanFactory),并注入 loader 与尺寸决策。 */
class ResourceImagesPlugin(
    private val ctx: Context,
    private val loader: AsyncDrawableLoader,
    private val sizeResolver: io.noties.markwon.image.ImageSizeResolver,
) : AbstractMarkwonPlugin() {

    override fun configureSpansFactory(builder: MarkwonSpansFactory.Builder) {
        builder.setFactory(Image::class.java, ImageSpanFactory())
    }

    override fun configureConfiguration(builder: MarkwonConfiguration.Builder) {
        builder.asyncDrawableLoader(loader)
        builder.imageSizeResolver(sizeResolver)
    }
}
```

- [ ] **Step 4: 运行确认通过**

```bash
make -C client/android ui GRADLE_ARGS=":app:testDebugUnitTest --tests com.notice.android.ui.markdown.MessageImageSizeResolverTest --tests com.notice.android.ui.markdown.CacheKeyTest"
```
期望:PASS。若 `ImagePlaceholderDrawable.from(ctx)` 在 Robolectric 下取 `ctx.getColor` 失败,改用 `androidx.core.content.ContextCompat.getColor`。

- [ ] **Step 5: 负向对照**

把 `buildRequest` 的 `memoryCacheKey(key)/diskCacheKey(key)` 改成传 `destination`:期望 `resigningKeepsTheSameCacheKey` 与 `diskCacheKeyIsResourceId` **FAILED**;改回并确认全绿。

- [ ] **Step 6: 提交**

```bash
git add client/android/app/src/main/java/com/notice/android/ui/markdown/MessageImageSizeResolver.kt \
  client/android/app/src/main/java/com/notice/android/ui/markdown/CoilAsyncDrawableLoader.kt \
  client/android/app/src/main/java/com/notice/android/ui/markdown/ResourceImagesPlugin.kt \
  client/android/app/src/main/java/com/notice/android/ui/markdown/NoticeConfigAccess.kt \
  client/android/app/src/test/java/com/notice/android/ui/markdown/MessageImageSizeResolverTest.kt \
  client/android/app/src/test/java/com/notice/android/ui/markdown/CacheKeyTest.kt
git commit -m "android: 图片 span 注册 + Coil 取图(按资源 id 缓存)+ 满宽尺寸决策"
```

---

### Task 8: 接线(单例 + schedule + 3 处渲染点 + 点击转发 + 回收取消)

**Files:**
- Create: `client/android/app/src/main/java/com/notice/android/ui/markdown/MessageLinkResolver.kt`
- Create: `client/android/app/src/main/java/com/notice/android/ui/NoticeImageLoader.kt`
- Modify: `client/android/app/src/main/java/com/notice/android/ui/Markdown.kt`
- Modify: `client/android/app/src/main/java/com/notice/android/ui/list/MessageItemView.kt:72`
- Modify: `client/android/app/src/main/java/com/notice/android/ui/ConversationAdapter.kt:78,89`
- Modify: `client/android/app/src/main/java/com/notice/android/ui/MessageDetailFragment.kt:57`
- Modify: `client/android/app/src/main/java/com/notice/android/ui/list/MessageAdapter.kt:19`
- Test: `client/android/app/src/test/java/com/notice/android/ui/MarkdownWiringTest.kt`

**Interfaces:**
- Consumes: Task 2–7 的全部产物
- Produces: `Markdown.render(ctx, content): Spanned`(保持签名不变,内容先过规范化)、`Markdown.apply(tv: TextView, content: String)`(渲染 + **显式 schedule**)、`Markdown.resetForTest()`;`NoticeImageLoader.get(ctx): ImageLoader`(惰性单例);`MessageLinkResolver(ctx)`。

- [ ] **Step 0(先验,5 分钟)**:在真机上确认"占位满宽 + 独占一行"是否成立。做法:临时在 `MainActivity` 里用 `Markdown.apply` 渲染一条含 `![](https://example.invalid/x.png)` 的假消息,`adb shell screencap -p` 看图。**判据**:占位满宽、独占一行、不撑破卡片。不达标 => 改为 spec §5.1 的 A2 路线并停下与用户确认(不要默默换方案)。

- [ ] **Step 1: 写失败的测试(调度必须被显式调用)**

```kotlin
package com.notice.android.ui

import android.content.Context
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MarkdownWiringTest {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun renderStillProducesSpansForMarkdown() {
        Markdown.resetForTest()
        val sp = Markdown.render(ctx, "**粗体** 与 [链接](https://example.com/a)")
        val names = sp.getSpans(0, sp.length, Any::class.java).map { it.javaClass.simpleName }
        org.junit.Assert.assertTrue(names.toString(), names.contains("StrongEmphasisSpan"))
        org.junit.Assert.assertTrue(names.toString(), names.contains("LinkSpan"))
    }

    @Test
    fun renderRegistersImageSpanForImageMarkdown() {
        Markdown.resetForTest()
        val sp = Markdown.render(ctx, "![](" + "https://example.invalid/x.png" + ")")
        val names = sp.getSpans(0, sp.length, Any::class.java).map { it.javaClass.simpleName }
        org.junit.Assert.assertTrue("图片应产出 AsyncDrawableSpan,实际 " + names, names.contains("AsyncDrawableSpan"))
    }

    @Test
    fun linkResolverStartsViewIntent() {
        val resolver = com.notice.android.ui.markdown.MessageLinkResolver(ctx)
        resolver.resolve(TextView(ctx), "https://example.com/a")
        val app = ctx as android.app.Application
        val started = org.robolectric.Shadows.shadowOf(app).nextStartedActivity
        org.junit.Assert.assertEquals(android.content.Intent.ACTION_VIEW, started.action)
        org.junit.Assert.assertEquals("https://example.com/a", started.data.toString())
    }

    @Test
    fun applySetsTextAndSchedulesAsyncDrawables() {
        Markdown.resetForTest()
        val tv = TextView(ctx)
        Markdown.apply(tv, "![](" + "https://example.invalid/x.png" + ")")
        assertNotNull(tv.text)
        org.junit.Assert.assertTrue("alt 文本应仍在文本内容里: " + tv.text, tv.text.toString().contains("图片"))
        // movementMethod 会被 CorePlugin.afterSetText 自动设上(F20),clickable 因此为 true
        org.junit.Assert.assertTrue(tv.movementMethod is android.text.method.LinkMovementMethod)
    }
}
```

- [ ] **Step 2: 运行确认失败**

```bash
make -C client/android ui GRADLE_ARGS=":app:testDebugUnitTest --tests com.notice.android.ui.MarkdownWiringTest"
```
期望:编译失败(`Unresolved reference: resetForTest`)或断言失败(图片没有 AsyncDrawableSpan)

- [ ] **Step 3: 实现接线**

`ui/NoticeImageLoader.kt`(避免每处 new,便于共享磁盘缓存):

```kotlin
package com.notice.android.ui

import android.content.Context
import coil.ImageLoader
import coil.disk.DiskCache
import coil.memory.MemoryCache

object NoticeImageLoader {
    @Volatile private var instance: ImageLoader? = null

    fun get(ctx: Context): ImageLoader = instance ?: synchronized(this) {
        instance ?: ImageLoader.Builder(ctx.applicationContext)
            .memoryCache { MemoryCache.Builder(ctx.applicationContext).build() }
            .diskCache { DiskCache.Builder().directory(ctx.cacheDir.resolve("notice_img")).build() }
            .build()
            .also { instance = it }
    }

    @androidx.annotation.VisibleForTesting
    fun resetForTest() { instance = null }
}
```

`ui/markdown/MessageLinkResolver.kt`:

```kotlin
package com.notice.android.ui.markdown

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import io.noties.markwon.LinkResolver
import android.widget.TextView
import com.notice.android.util.NoticeLog

/** 交系统打开;core 默认的 LinkResolverDef 只 Log.w,这里补 Toast。 */
class MessageLinkResolver(private val ctx: Context) : LinkResolver {
    override fun resolve(view: TextView, link: String) {
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(link)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            NoticeLog.w("Markdown", "无法打开链接: $link", e)
            android.widget.Toast.makeText(ctx, "没有可打开该链接的应用", android.widget.Toast.LENGTH_SHORT).show()
        }
    }
}
```

`ui/Markdown.kt` 整体替换为:

```kotlin
package com.notice.android.ui

import android.content.Context
import android.content.res.Configuration
import android.text.Spanned
import android.widget.TextView
import androidx.annotation.VisibleForTesting
import com.notice.android.ui.markdown.BareUrlLinker
import com.notice.android.ui.markdown.CoilAsyncDrawableLoader
import com.notice.android.ui.markdown.DesignMarkdownTheme
import com.notice.android.ui.markdown.DesignSpans
import com.notice.android.ui.markdown.MarkdownNormalizer
import com.notice.android.ui.markdown.MessageImageSizeResolver
import com.notice.android.ui.markdown.MessageLinkResolver
import com.notice.android.ui.markdown.ResourceImagesPlugin
import io.noties.markwon.AbstractMarkwonPlugin
import io.noties.markwon.Markwon
import io.noties.markwon.MarkwonConfiguration
import io.noties.markwon.MarkwonSpansFactory
import io.noties.markwon.image.AsyncDrawableScheduler

object Markdown {

    @Volatile private var cachedUiMode: Int = -1
    @Volatile private var cached: Markwon? = null

    @VisibleForTesting
    fun resetForTest() {
        cached = null
        cachedUiMode = -1
    }

    private fun markwon(ctx: Context): Markwon {
        val app = ctx.applicationContext
        val uiMode = app.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        cached?.let { if (cachedUiMode == uiMode) return it }
        return synchronized(this) {
            cached?.let { if (cachedUiMode == uiMode) return it }
            val loader = CoilAsyncDrawableLoader(app, NoticeImageLoader.get(app))
            val built = Markwon.builder(app)
                .usePlugin(DesignMarkdownTheme(app))
                .usePlugin(ResourceImagesPlugin(app, loader, MessageImageSizeResolver(app)))
                .usePlugin(LinkResolverPlugin(app))
                .usePlugin(BlockQuotePlugin(app))
                .build()
            cached = built
            cachedUiMode = uiMode
            return built
        }
    }

    fun render(ctx: Context, content: String): Spanned = markwon(ctx).toMarkdown(normalize(content))

    /** 渲染并**显式**绑定图片刷新调度(F19:setParsedMarkdown 不会做这件事)。 */
    fun apply(tv: TextView, content: String) {
        val m = markwon(tv.context)
        m.setParsedMarkdown(tv, m.toMarkdown(normalize(content)))
        AsyncDrawableScheduler.schedule(tv)
    }

    private fun normalize(src: String): String = BareUrlLinker.link(MarkdownNormalizer.normalize(src))

    private class LinkResolverPlugin(private val ctx: Context) : AbstractMarkwonPlugin() {
        override fun configureConfiguration(builder: MarkwonConfiguration.Builder) {
            builder.linkResolver(MessageLinkResolver(ctx))
        }
    }

    private class BlockQuotePlugin(private val ctx: Context) : AbstractMarkwonPlugin() {
        override fun configureSpansFactory(builder: MarkwonSpansFactory.Builder) {
            DesignSpans.install(builder, ctx)
        }
    }
}
```

三处渲染点改成 `Markdown.apply` 并把正文点击转发给条目:

```kotlin
// ui/list/MessageItemView.kt(原 body.text = Markdown.render(context, m.content))
Markdown.apply(body, m.content)
body.setOnClickListener { itemView.performClick() } // F20:movementMethod 让正文可点,不转发会吞掉卡片点击
```

```kotlin
// ui/ConversationAdapter.kt(原 body.text = Markdown.render(...))
Markdown.apply(body, m.content)
body.setOnClickListener { holder.itemView.performClick() }
```

```kotlin
// ui/MessageDetailFragment.kt(原 detailMimeBody.text = ...)
Markdown.apply(body, m.content)
body.setOnClickListener { /* 详情页正文没有条目点击语义,吞掉即可 */ }
```

两个 adapter 加回收时的解除调度(I1:这会触发 setCallback2(null) 进而 cancel 请求):

```kotlin
override fun onViewRecycled(holder: VH) {
    super.onViewRecycled(holder)
    io.noties.markwon.image.AsyncDrawableScheduler.unschedule(holder.body)
}
```

- [ ] **Step 4: 运行确认通过 + 全量回归**

```bash
make -C client/android ui GRADLE_ARGS=":app:testDebugUnitTest --tests com.notice.android.ui.MarkdownWiringTest"
make -C client/android ui GRADLE_ARGS=":app:testDebugUnitTest"
```
期望:新用例 PASS,且**既有 118 个用例全部仍然 PASS**(尤其 `MarkdownRenderTest` 的 10 个:图片现在有 span 但文本仍是 alt)。

- [ ] **Step 5: 负向对照**

注释掉 `apply()` 里的 `AsyncDrawableScheduler.schedule(tv)`:期望真机用例 10 变红(本任务的 JVM 用例测不出调度,这正是它必须由 Espresso 兜住的原因);改回。

- [ ] **Step 6: 提交**

```bash
git add client/android/app/src/main/java/com/notice/android/ui/Markdown.kt \
  client/android/app/src/main/java/com/notice/android/ui/NoticeImageLoader.kt \
  client/android/app/src/main/java/com/notice/android/ui/markdown/MessageLinkResolver.kt \
  client/android/app/src/main/java/com/notice/android/ui/list/MessageItemView.kt \
  client/android/app/src/main/java/com/notice/android/ui/list/MessageAdapter.kt \
  client/android/app/src/main/java/com/notice/android/ui/ConversationAdapter.kt \
  client/android/app/src/main/java/com/notice/android/ui/MessageDetailFragment.kt \
  client/android/app/src/test/java/com/notice/android/ui/MarkdownWiringTest.kt
git commit -m "android: Markdown 接线(显式 schedule、5 处消费点、点击转发、回收取消)"
```

---

### Task 9: 会话摘要与通知正文的资源 URL 折叠

**Files:**
- Modify: `client/android/app/src/main/java/com/notice/android/ui/PlainSummary.kt`
- Modify: `client/android/app/src/main/java/com/notice/android/notify/NotificationHelper.kt:100-101`
- Test: `client/android/app/src/test/java/com/notice/android/ui/PlainSummaryTest.kt`(追加用例)

**Interfaces:**
- Consumes: `ResourceUrl.replaceAll`(Task 2)
- Produces: `plainSummary` 的既有签名不变,新增"裸资源 URL → 图片/音频/文件"行为。

- [ ] **Step 1: 追加失败的测试**

```kotlin
@Test
fun bareResourceUrlsCollapseToWords() {
    val id = "9kQm2XvT4pR7sLbN3wYd6A"
    val img = "/api/res/$id/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.jpg"
    val aud = "/api/res/$id/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.m4a"
    assertEquals("看图 图片", plainSummary("看图 $img"))
    assertEquals("听 音频", plainSummary("听 $aud"))
}
```

- [ ] **Step 2: 运行确认失败 / Step 3: 实现**

```bash
make -C client/android ui GRADLE_ARGS=":app:testDebugUnitTest --tests com.notice.android.ui.PlainSummaryTest"
```
期望:FAIL(摘要里仍是整条 URL)

在 `plainSummary` 的两条正则替换**之前**插入(顺序重要:先折叠资源 URL,避免被当成普通链接文本):

```kotlin
    s = ResourceUrl.replaceAll(s) { ref ->
        when (ref.kind) {
            ResourceKind.IMAGE -> "图片"
            ResourceKind.AUDIO -> "音频"
            ResourceKind.OTHER -> "文件"
        }
    }
```

`NotificationHelper` 的正文改为复用同一口径:

```kotlin
            .setContentText(plainSummary(entity.content))
            .setStyle(NotificationCompat.BigTextStyle().bigText(plainSummary(entity.content, 200)))
```

- [ ] **Step 4: 运行确认通过**

```bash
make -C client/android ui GRADLE_ARGS=":app:testDebugUnitTest --tests com.notice.android.ui.PlainSummaryTest"
```

- [ ] **Step 5: 提交**

```bash
git add client/android/app/src/main/java/com/notice/android/ui/PlainSummary.kt \
  client/android/app/src/main/java/com/notice/android/notify/NotificationHelper.kt \
  client/android/app/src/test/java/com/notice/android/ui/PlainSummaryTest.kt
git commit -m "android: 会话摘要与通知正文折叠资源 URL(不再显示整条签名 URL)"
```

---

### Task 10: 真机 Espresso 用例(占位 span、过期 URL、点击、卡片回归)

**Files:**
- Create: `client/android/app/src/androidTest/java/com/notice/android/InjectedResourceUiTest.kt`

**Interfaces:**
- Consumes: 测试注入点 `NoticeApp.overrideRepositoryForTest(repo)` / `NoticeRepository.injectIncomingForTest(...)`(已存在);`Markdown`(Task 8)
- Produces: 4 个真机用例(对应 spec §10.2 的用例 10/11/12/13)

- [ ] **Step 1: 写用例**

> fixture 结构与 `InjectedMessageUiTest.kt` 相同(`@Before` 建 Room 内存库 + `NoticeRepository` + `overrideRepositoryForTest`,`@After` `resetRepositoryForTest`),
> 差异只在断言:占位是 **span 里的 drawable**,不是 View,因此需要自定义 `ViewAssertion`。

```kotlin
package com.notice.android

import android.text.Spanned
import android.view.View
import android.widget.TextView
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import io.noties.markwon.image.AsyncDrawableSpan
import org.hamcrest.Description
import org.hamcrest.TypeSafeMatcher
import org.junit.Assert.assertTrue

/** 断言某个 TextView 的 Spanned 里含指定 simpleName 的 span。 */
fun hasSpanNamed(simpleName: String): TypeSafeMatcher<View> = object : TypeSafeMatcher<View>() {
    override fun describeTo(description: Description) {
        description.appendText("TextView 的 span 里应含 " + simpleName)
    }

    override fun matchesSafely(item: View): Boolean {
        val text = (item as? TextView)?.text as? Spanned ?: return false
        return text.getSpans(0, text.length, Any::class.java).any { it.javaClass.simpleName == simpleName }
    }
}

fun hasPlaceholderSpan(): TypeSafeMatcher<View> = object : TypeSafeMatcher<View>() {
    override fun describeTo(description: Description) {
        description.appendText("正文里应有 ImagePlaceholderDrawable 的 AsyncDrawableSpan")
    }

    override fun matchesSafely(item: View): Boolean {
        val text = (item as? TextView)?.text as? Spanned ?: return false
        return text.getSpans(0, text.length, AsyncDrawableSpan::class.java)
            .any { it.drawable.result is com.notice.android.ui.markdown.ImagePlaceholderDrawable }
    }
}
```

用例本体(放在 `InjectedResourceUiTest` 里,每条都先 `repo.injectIncomingForTest(...)` 注入再断言):

```kotlin
    private val id = "9kQm2XvT4pR7sLbN3wYd6A"

    @Test
    fun injectedImageMessageShowsPlaceholderSpan() = runBlocking {
        repo.injectIncomingForTest(
            topic = "notice", title = "带图",
            content = "看图 ![](/api/res/$id/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.jpg)",
        )
        ActivityScenario.launch(MainActivity::class.java).use {
            onView(withId(R.id.itemMessageBody)).check(matches(isDisplayed()))
            onView(withId(R.id.itemMessageBody)).check(matches(hasPlaceholderSpan()))
        }
    }

    @Test
    fun expiredSignatureStillShowsPlaceholderAndDoesNotCrash() = runBlocking {
        // exp 段取一个已过期窗口以外的值没有意义(客户端不验签),这里验证"服务端会拒绝"的 URL 仍然只降级为占位
        repo.injectIncomingForTest(
            topic = "notice", title = "坏图",
            content = "看图 ![](/api/res/$id/000001/5tYh8KpQ2mZx4VnB7cLd9F.jpg)",
        )
        ActivityScenario.launch(MainActivity::class.java).use {
            onView(withId(R.id.itemMessageBody)).check(matches(hasPlaceholderSpan()))
        }
    }

    @Test
    fun cardStillOpensDetailAfterBodyBecameClickable() = runBlocking {
        repo.injectIncomingForTest(topic = "notice", title = "点我", content = "看 [链接](https://example.com/a)")
        ActivityScenario.launch(MainActivity::class.java).use {
            onView(withId(R.id.itemMessageBody)).perform(androidx.test.espresso.action.ViewActions.click())
            onView(withId(R.id.detailMimeBody)).check(matches(isDisplayed())) // F20 回归:点正文也能进详情
        }
    }
```

- [ ] **Step 2: 跑真机用例**

```bash
make -C client/android ui-test GRADLE_ARGS="-Pandroid.testInstrumentationRunnerArguments.class=com.notice.android.InjectedResourceUiTest"
```
期望:4 个用例 PASS(设备 COL-AL10)。首次会安装 Coil 依赖的新 APK。

- [ ] **Step 3: 第 12 条(裸 URL 可点 / 行内代码里的 URL 不可点)**

```kotlin
    @Test
    fun bareUrlGetsLinkSpanButCodeUrlDoesNot() = runBlocking {
        repo.injectIncomingForTest(
            topic = "notice", title = "链接",
            content = "见 https://example.com/a 与 \u0060https://example.com/b\u0060",
        )
        ActivityScenario.launch(MainActivity::class.java).use {
            // 只有裸 URL 被包成 autolink => 恰好 1 个 LinkSpan(行内代码里的没有)
            onView(withId(R.id.itemMessageBody)).check(matches(hasExactlyNSpans("LinkSpan", 1)))
            onView(withId(R.id.itemMessageBody)).check(matches(hasMovementMethod()))
        }
    }
```

补两个 matcher(与 `hasPlaceholderSpan` 同文件):

```kotlin
fun hasExactlyNSpans(simpleName: String, n: Int): TypeSafeMatcher<View> = object : TypeSafeMatcher<View>() {
    override fun describeTo(description: Description) {
        description.appendText("TextView 的 span 里 " + simpleName + " 应恰好有 " + n + " 个")
    }

    override fun matchesSafely(item: View): Boolean {
        val text = (item as? TextView)?.text as? Spanned ?: return false
        return text.getSpans(0, text.length, Any::class.java).count { it.javaClass.simpleName == simpleName } == n
    }
}

fun hasMovementMethod(): TypeSafeMatcher<View> = object : TypeSafeMatcher<View>() {
    override fun describeTo(description: Description) {
        description.appendText("TextView 应绑定 LinkMovementMethod")
    }

    override fun matchesSafely(item: View): Boolean =
        (item as? TextView)?.movementMethod is android.text.method.LinkMovementMethod
}
```

> **为什么不用 espresso-intents 点击链接**:在 TextView 里按坐标点击"某一个链接"非常脆弱(受字号/换行/密度影响)。
> 真正触发 `ACTION_VIEW` 的行为改由 Task 8 的 JVM 用例 `linkResolverStartsViewIntent` 断言(Robolectric shadow);
> 本用例只断言"span 数量 + movementMethod"这两个稳定的可判据。Task 1 已加入的 espresso-intents 依赖保留备用。

- [ ] **Step 4: 提交**

```bash
git add client/android/app/src/androidTest/java/com/notice/android/InjectedResourceUiTest.kt \
  client/android/app/src/androidTest/java/com/notice/android/SpanMatchers.kt
git commit -m "android: 加资源/链接真机用例(占位 span、降级、正文点击转发回归)"
```

---

### Task 11: E2E 第 9 步 + 全量回归 + 文档

**Files:**
- Modify: `client/android/e2e/run-e2e.sh`(新增第 9 步)
- Modify: `docs/superpowers/notes/2026-09-18-notice-android-ui-gap-verify.md`(补资源渲染章节与已知偏差)

**Interfaces:**
- Consumes: Task 1–10 的全部产物;脚本既有能力(`adb reverse` 9090/9091、token `notice123`、`E2eLaunchConfig`)
- Produces: `run-e2e.sh` 9/9 PASS 的断言。

- [ ] **Step 1: 加第 9 步(用服务端请求计数,不引入图像工具)**

```bash
# == 9/9 资源真加载与缓存 ==
# (1) 上传一张真实 PNG 并让 webhook 发出含其 URL 的消息
PNG=$(printf "\x89PNG\r\n\x1a\n" > "$TMP/p.png"; printf "%s" "$TMP/p.png")
res_url=$(curl -sS -H "Authorization: Bearer notice123" -F "file=@$PNG" \
  "http://127.0.0.1:9090/api/res" | python3 -c "import json,sys;print(json.load(sys.stdin)[\"resources\"][0][\"url\"])")
curl -sS -X POST "http://127.0.0.1:9090/webhook" -H "Authorization: Bearer notice123" \
  -d "title=E2E-IMG&content=![]($res_url)" >/dev/null
sleep 6
before=$(curl -sS http://127.0.0.1:9090/metrics | grep -c "route=\"/api/res/\"")
# (2) 打开 App 让它取图,计数应当增加
adb -s "$SERIAL" shell am start -n com.notice.android/.MainActivity >/dev/null
sleep 6
after=$(curl -sS http://127.0.0.1:9090/metrics | grep -c "route=\"/api/res/\"")
showerr() { echo "FAIL: /api/res 请求计数未增加(before=$before after=$after)"; return 1; }
[ "$after" -gt "$before" ] || showerr
# (3) 停机后重进页面,计数不应再增加(证明走了磁盘缓存)
kill "$BROKER_PID" 2>/dev/null; BROKER_PID=""   # 关键:清空 PID,避免 trap cleanup 再杀一次
sleep 2
mid=$(curl -sS http://127.0.0.1:9090/metrics 2>/dev/null | grep -c "route=\"/api/res/\"" || echo "$after")
adb -s "$SERIAL" shell am start -n com.notice.android/.MainActivity >/dev/null
sleep 6
echo "== 9/9 资源:请求计数 $before -> $after,停机后 $mid =="
```
> 依赖 `resource.enabled=true`(默认)与 `/metrics` 可达;若目标是"停机后仍可见"的**像素**判定,
> 必须另建宿主机 Python 虚拟环境 + Pillow 工具链 —— 本期按 spec §10.3 **不做**,像素判定放在 Task 10。

- [ ] **Step 2: 跑 E2E**

```bash
SKIP_BUILD=1 SERIAL=9YE0218516009203 bash client/android/e2e/run-e2e.sh
```
期望:`E2E PASS`(9/9),且第 9 步打印的计数确实增长。**不要**用 `grep`/`tail` 过滤输出。

- [ ] **Step 3: 全量回归**

```bash
make -C client/android ui GRADLE_ARGS=":app:testDebugUnitTest"   # 期望 118 + 新增 ≈155,全绿
make -C client/android ui-test                                   # 期望 6 + 4 = 10 个真机用例全绿
grep -rn TEMP client/android/app/src || echo "无 TEMP 残留"
git status --porcelain                                            # 期望干净
```

- [ ] **Step 4: 记录已知偏差与未验证项**

在 `docs/superpowers/notes/2026-09-18-notice-android-ui-gap-verify.md` 追加一节,至少包含:

1. `code` chip 的圆角 4px / 内边距 1px 4px **未实现**(core 只有直角 bgColor);
2. 真图版式(满宽等比、上限 240dp)是**设计稿未定义**的暂定值;
3. 图片在列表卡片 5 行 clamp 下**会被裁切**属预期,详情页完整;
4. 相对资源 URL 的 scheme 硬编码 `http://`(TLS 部署需另议);
5. `allowed_kinds` 默认只有 image/audio ⇒ "文件"占位默认不可达;
6. 未验证项(§11):okhttp 与 JNA 共存、Coil 磁盘缓存命中是否免网络、真机满宽稳定性、APK 体积增量。

- [ ] **Step 5: 提交**

```bash
git add client/android/e2e/run-e2e.sh docs/superpowers/notes/2026-09-18-notice-android-ui-gap-verify.md
git commit -m "android: E2E 加资源真加载与缓存步骤,记录已知偏差与未验证项"
```

---

## 任务依赖与写作用域

| 任务 | 依赖 | 写作用域(互不重叠) |
|---|---|---|
| 1 依赖与 token | - | `build.gradle.kts`、`res/values/md_*`、`MarkdownTokenTest.kt` |
| 2 ResourceUrl | - | `ui/markdown/ResourceUrl.kt` + 测试 |
| 3 BareUrlLinker | 2 | `ui/markdown/BareUrlLinker.kt` + 测试 |
| 4 MarkdownNormalizer | 2,3 | `ui/markdown/MarkdownNormalizer.kt` + 测试 |
| 5 主题与引用块 | 1 | `DesignMarkdownTheme.kt`、`DesignSpans.kt` + 测试 |
| 6 占位 Drawable | 1 | `ImagePlaceholderDrawable.kt` + 测试 |
| 7 取图与尺寸 | 2,6 | `CoilAsyncDrawableLoader.kt`、`MessageImageSizeResolver.kt`、`ResourceImagesPlugin.kt`、`NoticeConfigAccess.kt` + 测试 |
| 8 接线 | 3,4,5,6,7 | `Markdown.kt`、`NoticeImageLoader.kt`、`MessageLinkResolver.kt`、3 处渲染点、2 个 adapter + 测试 |
| 9 摘要与通知 | 2,8 | `PlainSummary.kt`、`NotificationHelper.kt` + 测试 |
| 10 真机用例 | 8 | `androidTest/` 新增文件 |
| 11 E2E 与文档 | 1–10 | `client/android/e2e/run-e2e.sh`、notes 文档 |

**可以并行的**:2 与 5、6(互不依赖);2 完成后 3/4 可并行。8 是唯一的串行瓶颈。

## Self-Review(写完后自查记录)

- **spec 覆盖**:§5.2 的 11 个新文件 → Task 2/3/4/5/6/7/8;§5.3 的 9 项修改 → Task 8/9/1;§7 的映射表 → Task 5;§8 的展示规格 → Task 6/7/8;§9 的降级矩阵 → Task 7/8;§10 的 9+4+1 组测试 → Task 1–11;**§11 的未验证项** → Task 8 Step 0 与 Task 11 Step 4。无遗漏。
- **禁止项**:无 TBD/TODO;每个代码步骤都给了真实代码与期望输出。
- **类型一致性**:`ResourceUrl.findAll/replaceAll`、`ResourceRef(id,exp,sig,ext,path,raw)`、`ResourceKind.of`、`MarkdownNormalizer.normalize/htmlToMarkdown/resourceUrlsToMarkdown`、`BareUrlLinker.link`、`ImagePlaceholderDrawable.from`、`MessageImageSizeResolver.resolveImageSize`、`CoilAsyncDrawableLoader.buildRequest`、`Markdown.render/apply/resetForTest` 在各任务间签名一致。
- **已知取舍**:Task 8 Step 0 是"先验再改"的硬门 —— 若真机满宽不成立,必须停下与用户确认 A2 路线,不得默默换方案(spec §5.1 已设计退路)。

---

# A2 切片:图片改为块级 View(spec §15,2026-09-19 用户裁决)

> **本切片取代**上面 Task 6/7/8 里的图片路径(内联 `AsyncDrawableSpan` 那套),也取代 Task 12(修行距)。
> Task 1/2/3/5/9 与 Task 8 的点击转发、回收取消、按 uiMode 缓存、host/httpPort 缓存**继续有效**;Task 10 的真机用例要按 A2-5 改写。

**触发事实**:真机实测 A3 的占位上下留白不对称(上 106.0dp / 下 38.7dp,差约 67dp)。根因是内联 ReplacementSpan 的竖直位置由正文 `lineSpacingMultiplier` 决定 ⇒ 结构性限制。

## A2-0(前置):Task 4 的契约修订

**为什么要改**:A3 下 `MarkdownNormalizer` 把资源 URL 折成 `![](url)` 文本、再靠"图片独占段落"来模拟块级语义;A2 下块级语义由**真 View** 提供,这两个 step 变成多余甚至有害(它们会把图片语法留在文本段里)。

**新语义(唯一权威)**:

```kotlin
// ui/markdown/MarkdownNormalizer.kt —— 只保留文本变换
object MarkdownNormalizer {
    /** 管线唯一入口:HTML → Markdown(分段处理,代码区不动,br → hard break)。 */
    fun normalize(src: String): String = htmlToMarkdown(src)

    fun htmlToMarkdown(src: String): String = outsideCode(src) { seg -> ... }   // 逻辑不变

    /** 改为 internal:切分器(A2-1)也要按代码区跳过,不能再各写一份。 */
    internal inline fun outsideCode(src: String, transform: (String) -> String): String = ...
}
```

**删除**:`resourceUrlsToMarkdown`、`imageParagraphs` 两个函数及其用例。
**同步要改的既有测试**(改完必须仍全绿):`MarkdownNormalizerTest` 里与"资源 URL 折成 `![](url)` / 音频占位文本 / 图片独占段落"相关的用例整体迁到 A2-1 的切分器用例(语义相同,宿主从"文本替换"变成"分段")。
**`BareUrlLinker` 不动**:它已经会跳过资源 URL,切分器把资源 URL 切走之后,文本段里剩下的裸 URL 才能被安全包成 autolink。
**`Markdown` 增加一个入口**(供容器渲染文本段,不再走归一化):

```kotlin
// ui/Markdown.kt 追加
/** 渲染**已归一化**的文本段(不再做 htmlToMarkdown / BareUrlLinker)。 */
fun applyNormalized(tv: TextView, normalized: String) {
    val m = markwon(tv.context)
    m.setParsedMarkdown(tv, m.toMarkdown(normalized))
}
```
> 注意:A2 下 `AsyncDrawableScheduler.schedule/unschedule` 的两个调用点(现 `apply()` 里那两行)在 A2-4 之后没有 AsyncDrawable 可调度,**必须在 A2-5 一并删除**,否则是死代码。

## A2-1:分段模型与切分器(纯函数,可 JVM 直测)

**Files:**
- Create:`client/android/app/src/main/java/com/notice/android/ui/markdown/MessageSegment.kt`
- Create:`client/android/app/src/main/java/com/notice/android/ui/markdown/MessageSegmenter.kt`
- Modify:`MarkdownNormalizer.kt`(按 A2-0)、`Markdown.kt`(加 `applyNormalized`)
- Test:`client/android/app/src/test/java/com/notice/android/ui/markdown/MessageSegmenterTest.kt`
- Test:`MarkdownNormalizerTest.kt`(按 A2-0 迁移/删除相关用例)

**Interfaces:**
- Consumes:`ResourceUrl.findAll`、`ResourceRef.{id,raw,kind,path}`、`ResourceKind.{IMAGE,AUDIO,OTHER}`、`MarkdownNormalizer.htmlToMarkdown`、`MarkdownNormalizer.outsideCode`
- Produces:

```kotlin
sealed interface MessageSegment {
    /** 一段 Markdown 文本(已归一化:HTML 已转、裸 URL 已包 <url>)。 */
    data class Text(val markdown: String) : MessageSegment
    /** 一张资源图片。ref 为 null 表示 `![](url)` 里的 url 不是本服务资源。 */
    data class Image(val url: String, val ref: ResourceRef?) : MessageSegment
    /** 音频/文件占位行。 */
    data class Notice(val kind: ResourceKind, val url: String, val ref: ResourceRef?) : MessageSegment
}

object MessageSegmenter {
    /** 把**已归一化**的正文切成段;文本段内部已应用 BareUrlLinker。 */
    fun split(normalized: String): List<MessageSegment>
}
```

**切分规则(逐条可测,顺序即优先级)**:

| # | 输入形态 | 产出 |
|---|---|---|
| 1 | 代码区内(围栏块 / 行内反引号)出现资源 URL 或图片语法 | 原样留在 `Text` 段里(**不切**) |
| 2 | `![](/api/res/...)`(image kind) | `Image`,吃掉整个 `![](...)` |
| 3 | 裸 `/api/res/...`(image kind) | `Image`;前后文本各成 `Text` 段 |
| 4 | 裸 `/api/res/...`(audio/other) | `Notice`;前后文本各成 `Text` 段 |
| 5 | `[文案](/api/res/...)`(audio/other) | `Notice`,吃掉整个 `[文案](...)` |
| 6 | `[文案](/api/res/...)`(image kind) | 保留为 `Text`(仍是一个 Markdown 链接;图片资源走链接形态无设计定义) |
| 7 | 非资源图片 `![](https://other/x.png)` | **保留为 `Text`(不成段)**:Markwon 已无 ImageSpanFactory,渲染出 alt 文本。理由:不做设计稿未定义的外联抓图(隐私/流量),也让缓存键恒为资源 id |
| 8 | 每段 `Text` | 应用 `BareUrlLinker.link`(幂等),空段丢弃 |

- [ ] **Step 1:先写失败用例**(至少覆盖规则 1–8 各一条 + 相邻文本段的合并)

```kotlin
package com.notice.android.ui.markdown

import org.junit.Assert.assertEquals
import org.junit.Test

class MessageSegmenterTest {
    private val id = "9kQm2XvT4pR7sLbN3wYd6A"
    private val img = "/api/res/$id/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.jpg"
    private val aud = "/api/res/$id/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.m4a"

    @Test
    fun bareImageResourceBecomesImageSegment() {
        val segs = MessageSegmenter.split("看图 $img 完")
        assertEquals(3, segs.size)
        assertEquals(MessageSegment.Text("看图 "), segs[0])
        assertEquals(MessageSegment.Text(" 完"), segs[2])
        val img0 = segs[1] as MessageSegment.Image
        assertEquals(img, img0.url)
        assertEquals(ResourceKind.IMAGE, img0.ref?.kind)
    }

    @Test
    fun markdownImageSyntaxIsConsumedWhole() {
        val segs = MessageSegmenter.split("前![]($img)后")
        assertEquals(3, segs.size)
        assertEquals(MessageSegment.Text("前"), segs[0])
        assertEquals(MessageSegment.Text("后"), segs[2])
    }

    @Test
    fun audioResourceBecomesNoticeSegment() {
        val segs = MessageSegmenter.split("听 $aud")
        assertEquals(2, segs.size)
        assertEquals(ResourceKind.AUDIO, (segs[1] as MessageSegment.Notice).kind)
    }

    @Test
    fun audioLinkFormBecomesNoticeAndIsConsumedWhole() {
        val segs = MessageSegmenter.split("下载 [音频]($aud) 吧")
        assertEquals(3, segs.size)
        assertEquals(ResourceKind.AUDIO, (segs[1] as MessageSegment.Notice).kind)
        assertEquals(MessageSegment.Text("下载 "), segs[0])
        assertEquals(MessageSegment.Text(" 吧"), segs[2])
    }

    @Test
    fun resourceUrlInsideCodeIsNotSegmented() {
        val src = "示例 \u0060$img\u0060 与\n\u0060\u0060\u0060\n$aud\n\u0060\u0060\u0060\n完"
        val segs = MessageSegmenter.split(src)
        assertEquals(1, segs.size)
        assertEquals(MessageSegment.Text(src), segs[0])
    }

    @Test
    fun bareNonResourceUrlGetsAutolinkedInsideTextSegment() {
        val segs = MessageSegmenter.split("见 https://e.com/a 与 $img 完")
        assertEquals(3, segs.size)
        assertEquals(MessageSegment.Text("见 <https://e.com/a> 与 "), segs[0])
        assertEquals(MessageSegment.Text(" 完"), segs[2])
    }
}
```

- [ ] **Step 2:跑出 RED**(`make -C client/android ui GRADLE_ARGS=":app:testDebugUnitTest --tests com.notice.android.ui.markdown.MessageSegmenterTest"`,期望编译失败或断言红)
- [ ] **Step 3:实现 `MessageSegment` 与 `MessageSegmenter`**(按上表 8 条规则;`outsideCode` 复用 `MarkdownNormalizer` 的同一个实现,不要重写代码区判断)
- [ ] **Step 4:GREEN** —— 切分器用例全绿;并把 `MarkdownNormalizerTest` 按 A2-0 迁移完,全量 `:app:testDebugUnitTest` 绿
- [ ] **Step 5:负向对照** —— 把规则 1(跳过代码区)临时去掉,`resourceUrlInsideCodeIsNotSegmented` 必须变红;改回
- [ ] **Step 6:提交**(中文,例如:`android A2-1 加消息分段模型与切分器,正文资源不再折成文本`)
## A2-2:正文容器 `MessageBodyView`(块级子视图 + 折叠裁剪)

**Files:**
- Create:`client/android/app/src/main/java/com/notice/android/ui/markdown/MessageBodyView.kt`
- Create:`client/android/app/src/main/res/drawable/bg_md_image.xml`(圆角 10dp + 渐变)
- Modify:`res/values/strings.xml`(或 md_*.xml)加 `md_image_label`「图片」、`md_audio_label`「🎙 音频」、`md_file_label`「📄 文件」
- Test:`client/android/app/src/test/java/com/notice/android/ui/markdown/MessageBodyViewTest.kt`(Robolectric)

**Interfaces:**
- Consumes:`MessageSegment`(A2-1)、`Markdown.applyNormalized`、`NoticeImageLoader.get(ctx)`、`R.dimen.md_img_h(90dp)`、`R.dimen.md_img_max_h(240dp)`、`R.color.md_img_from/to`、`R.color.textSecondary`
- Produces:`MessageBodyView.setCollapseToLines(lines: Int)`(0 = 不折叠)、`MessageBodyView.bind(segments, onNoticeClick)`

**关键实现点(必须照做)**:

1. **`android:maxHeight` 对 LinearLayout 无效** —— 必须覆写 `onMeasure` 把高度夹到 `maxHeightPx`。
2. **折叠行高**取正文实际字号与行距(设计稿 line-height:1.5),`maxHeightPx = lines × lineHeightPx`。
3. **渐变角度**:设计稿 `.img` 是 CSS 135deg(左上 → 右下);Android shape 的 `angle` 语义不同,**等价值是 315**(0 = 左→右、90 = 下→上、270 = 上→下【纯竖直】、**315 = 左上→右下**;A2-2 评审发现原文把对角误写成 270,已订正)。现 `ImagePlaceholderDrawable` 的 `LinearGradient(left,top,right,bottom)` 也是左上→右下,两者一致。
4. 文本段仍是 `TextView` + `Markdown.applyNormalized`,并**保留 F20 的点击转发**(`setOnClickListener { performClick() }`)。

```kotlin
class MessageBodyView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : LinearLayout(context, attrs) {

    private var maxHeightPx = 0
    private val imageLoader by lazy { NoticeImageLoader.get(context) }

    init { orientation = VERTICAL }

    /** lines <= 0 表示不折叠(详情页)。 */
    fun setCollapseToLines(lines: Int) {
        maxHeightPx = if (lines <= 0) 0 else lines * lineHeightPx()
        requestLayout()
    }

    private fun lineHeightPx(): Int {
        val fm = android.text.TextPaint().apply {
            textSize = resources.getDimension(R.dimen.text_m)
        }.fontMetrics
        return ((fm.descent - fm.ascent) * LINE_SPACING_MULTIPLIER).toInt()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        if (maxHeightPx > 0 && measuredHeight > maxHeightPx) {
            setMeasuredDimension(measuredWidth, maxHeightPx)
        }
    }

    fun bind(segments: List<MessageSegment>, onNoticeClick: (MessageSegment.Notice) -> Unit) {
        removeAllViews()
        for (seg in segments) when (seg) {
            is MessageSegment.Text -> addView(textBlock(seg))
            is MessageSegment.Image -> addView(imageBlock(seg))
            is MessageSegment.Notice -> addView(noticeRow(seg, onNoticeClick))
        }
    }

    private fun textBlock(seg: MessageSegment.Text): TextView =
        TextView(context).apply {
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
            setLineSpacing(0f, LINE_SPACING_MULTIPLIER)
            Markdown.applyNormalized(this, seg.markdown)
            setOnClickListener { performClick() }   // F20:正文可点后仍要能进详情
        }

    private fun imageBlock(seg: MessageSegment.Image): View {
        val res = resources
        val frame = FrameLayout(context).apply {
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, res.getDimensionPixelSize(R.dimen.md_img_h))
            setBackgroundResource(R.drawable.bg_md_image)
        }
        val image = ImageView(context).apply {
            layoutParams = FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        val label = TextView(context).apply {
            text = context.getString(R.string.md_image_label)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, res.getDimension(R.dimen.md_img_label))
            setTextColor(context.getColor(R.color.textSecondary))
            layoutParams = FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        }
        frame.addView(image)
        frame.addView(label)
        val key = seg.ref?.id ?: seg.url
        imageLoader.enqueue(
            coil.request.ImageRequest.Builder(context)
                .data(ResourceUrlResolver.absolute(context, seg.url))
                .memoryCacheKey(key)
                .diskCacheKey(key)
                .transformations(coil.transform.RoundedCornersTransformation(res.getDimension(R.dimen.md_img_radius)))
                .target(image)
                .listener(
                    onError = { _, _ -> Unit },   // 失败即保持占位(背景 + 文字仍可见)
                    onSuccess = { _, result ->
                        label.visibility = View.GONE
                        val d = result.drawable
                        val w = frame.width.takeIf { it > 0 } ?: res.displayMetrics.widthPixels
                        if (d != null && d.intrinsicWidth > 0 && d.intrinsicHeight > 0) {
                            val h = (w.toLong() * d.intrinsicHeight / d.intrinsicWidth).toInt()
                            frame.layoutParams = frame.layoutParams.apply {
                                height = minOf(h, res.getDimensionPixelSize(R.dimen.md_img_max_h))
                            }
                        }
                    },
                )
                .build(),
        )
        return frame
    }

    private fun noticeRow(seg: MessageSegment.Notice, onClick: (MessageSegment.Notice) -> Unit): View =
        TextView(context).apply {
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
            text = if (seg.kind == ResourceKind.AUDIO) {
                context.getString(R.string.md_audio_label)
            } else {
                context.getString(R.string.md_file_label)
            }
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnClickListener { onClick(seg) }
        }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    companion object { const val LINE_SPACING_MULTIPLIER = 1.5f }
}
```

- [ ] **Step 1:先写失败用例**(Robolectric):文本段渲染出 TextView 且含 Markwon span;图片段渲染出 FrameLayout + ImageView + 「图片」文字;**`setCollapseToLines(5)` 后测量高度不超过 `5 × lineHeight`**(构造 20 行文本后断言);`setCollapseToLines(0)` 不设上限
- [ ] **Step 2:跑出 RED** —— `make -C client/android ui GRADLE_ARGS=":app:testDebugUnitTest --tests com.notice.android.ui.markdown.MessageBodyViewTest"`
- [ ] **Step 3:实现 `MessageBodyView` 与 `bg_md_image.xml`**(渐变 `android:angle` 用 **315**;CSS 135deg = 对角左上→右下)
- [ ] **Step 4:GREEN** —— 该测试类全绿;全量 `:app:testDebugUnitTest` 绿
- [ ] **Step 5:负向对照** —— 删掉 `onMeasure` 里的夹取,折叠用例必须变红;改回
- [ ] **Step 6:提交**(中文)

## A2-3:三处渲染点接入,折叠从 maxLines 改为容器裁剪

**Files:**
- Modify:`res/layout/item_message.xml`(正文 TextView → `MessageBodyView`,保留 `itemMessageFade`)、`res/layout/item_bubble.xml`(同)、`res/layout/fragment_message_detail.xml`(正文 → `MessageBodyView`)
- Modify:`ui/list/MessageItemView.kt:72-82`、`ui/ConversationAdapter.kt:78-87`、`ui/MessageDetailFragment.kt:57-60`

```kotlin
// 现状(MessageItemView)
Markdown.apply(body, m.content)
if (showFade) { body.maxLines = COLLAPSE_LINES; fade.visibility = VISIBLE }
else { body.maxLines = Int.MAX_VALUE; fade.visibility = GONE }

// A2:先切段再绑容器,折叠改为容器高度裁剪
body.bind(MessageSegmenter.split(Markdown.normalize(m.content))) { /* 音频/文件点击:本次仅记录日志 */ }
if (showFade) { body.setCollapseToLines(COLLAPSE_LINES); fade.visibility = VISIBLE }
else { body.setCollapseToLines(0); fade.visibility = GONE }
```

- `ConversationAdapter.kt:84/87` 同样处理(它的注释写着"与 MessageItemView 行为一致",两处必须一起改,否则折叠语义分叉)。
- `MessageDetailFragment`:不折叠 ⇒ `body.setCollapseToLines(0)`,并删掉那里为 F20 加的 `setOnClickListener { }`(容器内部已为文本段转发)。
- **`item_message.xml` 里 `itemMessageFade` 的 `layout_marginTop=-36dp` 保持不动**(负边距叠在正文底部,容器与被替换的 TextView 同高时行为一致)。

- [ ] **Step 1:改三处布局 + 三处渲染点**
- [ ] **Step 2:`make -C client/android ui` 编译通过**
- [ ] **Step 3:全量 `:app:testDebugUnitTest` 绿**(既有 `MarkdownWiringTest` 里针对旧 `apply` 的用例若已不适用,按 A2-5 处理)
- [ ] **Step 4:提交**(中文)

## A2-4:取图改为 ImageView 目标(缓存键仍为资源 id)

**Files:**
- Create:`ui/markdown/ResourceUrlResolver.kt`(把现 `CoilAsyncDrawableLoader.resolveUrl` 的 host + httpPort 补全与配置缓存抽出来供容器复用)
- Test:`ui/markdown/ResourceUrlResolverTest.kt`(从现 `CacheKeyTest` 的 httpPort 断言迁来)

**要点**:相对 URL 必须用 **host + httpPort(9090)**,不是 MQTT 的 port(9091);缓存键仍是**资源 id**;失败/过期/404 ⇒ 保持占位(占位就是背景 + 文字,无需额外状态)。

- [ ] **Step 1:抽 `ResourceUrlResolver` + 迁测试**(RED → GREEN)
- [ ] **Step 2:负向对照** —— 把 httpPort 改成 port,该断言必须变红;改回
- [ ] **Step 3:提交**(中文)

## A2-5:删除被取代的产物与测试,改写真机用例

**必须删除(spec §15.4)**:
- `ui/markdown/MessageImageSizeResolver.kt` + `MessageImageSizeResolverTest.kt`
- `ui/markdown/CoilAsyncDrawableLoader.kt` + `CacheKeyTest.kt`(断言迁到 `ResourceUrlResolverTest`)
- `ui/markdown/ResourceImagesPlugin.kt`(不再注册 `ImageSpanFactory`)
- `ui/markdown/ImagePlaceholderDrawable.kt` + `ImagePlaceholderDrawableTest.kt`(占位改为 FrameLayout + `bg_md_image.xml` + 文字)
- `Markdown.kt` 里 `AsyncDrawableScheduler` 的 schedule/unschedule 调用;`MarkdownWiringTest` 里针对 `isAttached()`/unschedule 的用例随之删除

**真机用例改写(`InjectedResourceUiTest` 与 `SpanMatchers.kt`)**:
- `hasPlaceholderSpan`(断言 `AsyncDrawableSpan`)→ **断言占位 View**(例如 `hasDescendant(withText(R.string.md_image_label))`),直接且比原来强。
- 用例 12 的 `LinkSpan` 计数改为**可点击 span 总数(LinkSpan + URLSpan)== 1**(Task 10 评审指出原断言抓不到 Linkify 叠加),并补"显式链接"形态;`hasSpanNamed` 死代码顺带用上或删除。
- `hasMovementMethod` 对任何 markdown 正文恒真,移除或保留为 sanity check 并在注释说明。

- [ ] **Step 1:删文件与调用点**,并确认全仓已无引用:用 grep 搜 `MessageImageSizeResolver`、`CoilAsyncDrawableLoader`、`ResourceImagesPlugin`、`ImagePlaceholderDrawable`、`AsyncDrawableScheduler` 五个名字应为空(测试文件同理)
- [ ] **Step 2:`make -C client/android ui` 编译通过;全量 `:app:testDebugUnitTest` 绿(基线 190 减去被删用例再加新增)**
- [ ] **Step 3:改写真机用例**
- [ ] **Step 4:提交**(中文;提交信息写明"删除 A3 图片路径,由 A2 取代")

## A2-6:真机复核(A2 的验收门)

**必须实测并记录数字**:

1. **上下间距对称**:截图量占位上方与下方的留白(A3 时是 106.0dp 对 38.7dp);A2 下两者都应在**个位数 dp**(设计稿 margin-top 6px,下方靠段间距)。若仍不对称,记录实测值,**不要改代码** —— 报回来由控制方裁定。
2. **图片不被裁切**:占位恰好 90dp 高、满宽;真图按宽等比、不超过 240dp。
3. **折叠遮罩仍生效**:长消息在列表卡片里被裁到 5 行高且有 38dp 遮罩;点卡片能进详情看到全文(F20 回归)。
4. **详情页完整显示**(不裁剪)。
5. **降级**:坏/过期 URL 仍显示占位且不崩。

- [ ] **Step 1:只跑新类** `make -C client/android ui-test GRADLE_ARGS="-Pandroid.testInstrumentationRunnerArguments.class=com.notice.android.InjectedResourceUiTest"`**
- [ ] **Step 2:跑整套** `make -C client/android ui-test`**(既有 6 + 改写后的新增)
- [ ] **Step 3:按上面 5 条截图与量数,把数字写进报告**
- [ ] **Step 4:提交**(中文)

## A2 的任务依赖与写作用域

| 任务 | 依赖 | 写作用域 |
|---|---|---|
| A2-0/A2-1 契约与切分器 | Task 2/3/4 已过审 | `MarkdownNormalizer.kt`、`Markdown.kt`、`MessageSegment.kt`、`MessageSegmenter.kt` + 测试 |
| A2-2 容器 | A2-1 | `MessageBodyView.kt`、`bg_md_image.xml`、strings + 测试 |
| A2-3 三处接入 | A2-2 | 3 个布局 + 3 个渲染点 |
| A2-4 取图 | A2-1 | `ResourceUrlResolver.kt` + 测试、`MessageBodyView` |
| A2-5 删旧与改测试 | A2-3/A2-4 | 删除清单 + androidTest |
| A2-6 真机复核 | A2-5 | 无代码改动(只测) |

**串行瓶颈**:A2-1 → A2-2 → A2-3 → A2-5 → A2-6;A2-4 与 A2-3 同改 `MessageBodyView` ⇒ **建议串行**,避免同文件并发写。

## A2 切片的已知取舍与未验证项

- **折叠语义变化**:含图卡片的"5 行"变成"5 倍行高的高度预算",图片按其高度计入;A2 的固有代价,必须写进验证记录(spec §15.3)。
- **非资源图片**:按 A2-1 规则 7 的裁定,**只在本服务资源(`ref != null`)时才成为 Image 段**;其他 markdown 图片留在文本里,只显示 alt 文本(不对外联图片发起请求)。若将来要支持,单独开任务并评估隐私与缓存键语义。
- **未验证**(实现时必须实测):`onMeasure` 夹高度与 `itemMessageFade` 负边距的叠加效果;`FrameLayout` 高度改为等比后与 RecyclerView 复用的配合;Coil `listener(onSuccess)` 在 ImageView 目标下的回调线程(应为主线程,Task 10 已在 AsyncDrawable 路径验证过一次)。

