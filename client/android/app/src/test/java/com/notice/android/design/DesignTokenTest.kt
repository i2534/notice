package com.notice.android.design

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * 设计令牌断言测试 —— 把 mockup-b.html 的 CSS 数值与 Android 资源配置做**机器比对**,
 * 让"视觉一致性"里可量化的部分不再依赖人眼。
 *
 * 覆盖三块:
 *  1. **颜色令牌**:CSS 变量(:root 浅色 / html[data-theme=dark] 深色) ↔ colors.xml / values-night/colors.xml
 *  2. **尺寸令牌**:关键选择器的 padding / font-size / gap / height ↔ dimens.xml
 *  3. **使用断言**:布局确实引用了对应 @dimen(防"定义了令牌却把数值硬编码回布局")
 *
 * 不在覆盖内(仍需人眼或 golden-image):位置/层级/对齐/留白节奏等审美判断。
 *
 * 依赖:仅 JDK 自带 XML 解析 + 正则;不引入任何新依赖, 不需要 Robolectric/设备。
 */
class DesignTokenTest {

    // ---------- 定位仓库与读取源文件 ----------

    private val repoRoot: File = locateRepoRoot()
    private val mockup: String by lazy {
        File(repoRoot, "docs/superpowers/design/notice-android-ui-mockup-b.html").readText()
    }
    private val resDir: File = File(repoRoot, "client/android/app/src/main/res")

    private val lightVars: Map<String, String> by lazy { cssVars(":root") }
    private val darkVars: Map<String, String> by lazy { cssVars("html[data-theme=\"dark\"]") }
    private val lightColors: Map<String, String> by lazy { androidColors("values/colors.xml") }
    private val darkColors: Map<String, String> by lazy { androidColors("values-night/colors.xml") }
    private val dimens: Map<String, Double> by lazy { androidDimens("values/dimens.xml") }

    private fun locateRepoRoot(): File {
        val startDir = System.getProperty("user.dir") ?: "."
        var cur: File? = File(startDir).absoluteFile
        var depth = 0
        while (cur != null && depth < 8) {
            if (File(cur, "docs/superpowers/design/notice-android-ui-mockup-b.html").exists() &&
                File(cur, "client/android/app").exists()
            ) return cur
            cur = cur.parentFile
            depth++
        }
        error("找不到仓库根(从 user.dir=" + System.getProperty("user.dir") + " 向上 8 层)")
    }

    // ---------- 解析 mockup CSS ----------

    /** 取某个 CSS 块的变量表, 例如 cssVars(":root")。 */
    private fun cssVars(selector: String): Map<String, String> {
        val re = Regex("(?s)" + Regex.escape(selector) + "\\s*\\{([^}]*)}")
        val body = re.find(mockup)?.groupValues?.get(1)
            ?: error("mockup 里找不到 CSS 块: " + selector)
        return Regex("--([a-z0-9]+)\\s*:\\s*(#[0-9a-fA-F]{3,8})").findAll(body)
            .associate { it.groupValues[1] to normalizeHex(it.groupValues[2]) }
    }

    /** 把 #fff / #FFFFFF 统一成 6 位大写, 便于与 colors.xml 直接比对。 */
    private fun normalizeHex(raw: String): String {
        val h = raw.removePrefix("#").uppercase()
        val full = when (h.length) {
            3 -> h.map { "" + it + it }.joinToString("")
            6 -> h
            else -> h
        }
        return "#" + full
    }

    /** 取某个选择器块里的属性值, 例如 cssProp(".msgf", "padding") -> "10px 12px"。 */
    private fun cssProp(selector: String, prop: String): String {
        val re = Regex("(?m)^\\s*" + Regex.escape(selector) + "\\s*\\{([^}]*)}")
        val body = re.find(mockup)?.groupValues?.get(1)
            ?: error("mockup 里找不到选择器: " + selector)
        val p = Regex("(?:^|;)\\s*" + Regex.escape(prop) + "\\s*:\\s*([^;}]+)").find(body)
            ?: error(selector + " 里找不到属性 " + prop)
        return p.groupValues[1].trim()
    }

    /** 把 "10px 12px" / "12.5px" 里的第 idx 个数值取出来(单位必须是 px)。 */
    private fun cssPx(selector: String, prop: String, idx: Int = 0): Double {
        val v = cssProp(selector, prop)
        val nums = Regex("(\\d+(?:\\.\\d+)?)px").findAll(v).map { it.groupValues[1].toDouble() }.toList()
        assertTrue(selector + " " + prop + " 里没找到第 " + (idx + 1) + " 个 px 值: " + v, nums.size > idx)
        return nums[idx]
    }

    // ---------- 解析 Android 资源 ----------

    private fun androidColors(rel: String): Map<String, String> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File(resDir, rel))
        val nodes = doc.getElementsByTagName("color")
        return (0 until nodes.length).associate {
            val e = nodes.item(it)
            e.attributes.getNamedItem("name").nodeValue to
                e.textContent.trim().uppercase()
        }
    }

    private fun androidDimens(rel: String): Map<String, Double> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File(resDir, rel))
        val nodes = doc.getElementsByTagName("dimen")
        return (0 until nodes.length).mapNotNull {
            val e = nodes.item(it)
            val name = e.attributes.getNamedItem("name").nodeValue
            val m = Regex("^(\\d+(?:\\.\\d+)?)(dp|sp|px)$").find(e.textContent.trim()) ?: return@mapNotNull null
            name to m.groupValues[1].toDouble()
        }.toMap()
    }

    private fun resText(rel: String): String = File(resDir, rel).readText()

    // ---------- 1. 颜色令牌 ----------

    /** CSS 变量名(不含 '--' 前缀, 与 cssVars 返回的键一致) -> Android 颜色资源名。 */
    private val colorTokens = mapOf(
        "brand" to "colorPrimary",
        "card" to "surface",
        "ink" to "onSurface",
        "mut" to "textSecondary",
        "line" to "colorLine",
        "chip" to "colorChip",
        "softbg" to "colorSoftbg",
        "tray" to "colorTray",
        "codebg" to "colorCodebg",
        "green" to "colorGreen",
        "unread" to "colorUnread",
        "avbg" to "colorAvbg",
        "panel" to "colorPanel",
        "bub0" to "bubbleThem",
        "bub0border" to "bubbleThemBorder",
        "bub1" to "bubbleMe",
        "bub1border" to "bubbleMeBorder",
    )

    @Test
    fun lightColorTokensMatchMockupCss() {
        colorTokens.forEach { (cssVar, resName) ->
            val expect = lightVars[cssVar] ?: error("mockup :root 里缺 --" + cssVar)
            val actual = lightColors[resName] ?: error("values/colors.xml 里缺 " + resName)
            assertEquals("浅色令牌漂移: --" + cssVar + " -> @color/" + resName, expect, actual)
        }
    }

    @Test
    fun darkColorTokensMatchMockupCss() {
        colorTokens.forEach { (cssVar, resName) ->
            val expect = darkVars[cssVar] ?: error("mockup 深色块里缺 --" + cssVar)
            val actual = darkColors[resName] ?: error("values-night/colors.xml 里缺 " + resName)
            assertEquals("深色令牌漂移: --" + cssVar + " -> @color/" + resName, expect, actual)
        }
    }

    @Test
    fun nightColorsDefineEverySemanticColor() {
        // 深色必须覆盖浅色定义的全部语义色, 否则夜间会掉回浅色(白底黑字)
        val onlyLight = lightColors.keys - darkColors.keys
        assertEquals("values-night/colors.xml 未覆盖: " + onlyLight, emptySet<String>(), onlyLight)
    }

    // ---------- 2. 尺寸令牌 ----------

    /** (dimen 名, 选择器, 属性, 第几个 px 值, 相对 CSS 的缩放, 说明) */
    private data class DimenToken(
        val dimen: String,
        val selector: String,
        val prop: String,
        val idx: Int = 0,
        val scale: Double = 1.0,
        val note: String = "",
    )

    private val dimenTokens = listOf(
        DimenToken("msg_card_vpad", ".msgf", "padding", 0, note = "卡片上下内边距"),
        DimenToken("msg_card_vgap", ".flist", "gap", 0, 0.5, "列表卡片间距由条目上下各半构成"),
        DimenToken("msg_card_body_gap", ".msgf .md", "margin-top", note = "meta 与正文间距"),
        DimenToken("msg_card_fade_h", ".md .fade", "height", note = "折叠渐变遮罩高度"),
        DimenToken("msg_badge_text", ".msgf .badge", "font-size", note = "已发送 badge 字号"),
        DimenToken("bubble_vgap", ".dlist", "gap", 0, 0.5, "气泡条目间距由上下各半构成"),
        DimenToken("bubble_meta_text", ".msg .mmeta", "font-size", note = "气泡时间字号"),
        DimenToken("text_conv_topic", ".conv .cname", "font-size", note = "会话 topic 字号"),
        DimenToken("text_conv_summary", ".conv .csum", "font-size", note = "会话摘要字号"),
        DimenToken("radius_md", ".msgf", "border-radius", note = "卡片圆角"),
    )

    @Test
    fun dimensionTokensMatchMockupCss() {
        dimenTokens.forEach { t ->
            val expect = cssPx(t.selector, t.prop, t.idx) * t.scale
            val actual = dimens[t.dimen] ?: error("dimens.xml 里缺 " + t.dimen)
            assertEquals(
                "尺寸令牌漂移: " + t.dimen + "(" + (t.note.ifEmpty { t.selector + " " + t.prop }) + ")",
                expect, actual, 0.001,
            )
        }
    }

    // ---------- 3. 使用断言(防硬编码绕过令牌) ----------

    private val usageTokens = listOf(
        Triple("layout/item_message.xml", "@dimen/msg_card_vpad", "卡片上下内边距"),
        Triple("layout/item_message.xml", "@dimen/msg_card_vgap", "卡片间距"),
        Triple("layout/item_message.xml", "@dimen/msg_card_body_gap", "正文上间距"),
        Triple("layout/item_message.xml", "@dimen/msg_card_fade_h", "渐变遮罩高度"),
        Triple("layout/item_message.xml", "@dimen/msg_badge_text", "badge 字号"),
        Triple("layout/item_bubble.xml", "@dimen/bubble_vgap", "气泡条目间距"),
        Triple("layout/item_bubble.xml", "@dimen/msg_card_vpad", "气泡内边距"),
        Triple("layout/item_bubble.xml", "@dimen/bubble_meta_text", "气泡时间字号"),
        Triple("layout/item_session.xml", "@dimen/text_conv_topic", "会话 topic 字号"),
        Triple("layout/item_session.xml", "@dimen/text_conv_summary", "会话摘要字号"),
        Triple("layout/view_conversation_detail.xml", "@dimen/text_conv_topic", "会话详情标题字号"),
    )

    @Test
    fun layoutsActuallyUseTheTokens() {
        usageTokens.forEach { (rel, token, what) ->
            assertTrue(
                rel + " 未引用 " + token + "(" + what + ") —— 令牌被定义了却没用上, 数值可能已硬编码",
                resText(rel).contains(token),
            )
        }
    }

    @Test
    fun noHardcodedMessageCardSpacing() {
        // 反向断言:卡片的纵向内边距/间距必须来自设计令牌, 不得回退到通用 spacing 刻度。
        // (注:meta 行的 11sp == .msgf .meta font-size:11px, 用 @dimen/text_xs 是正确的, 不在此断言之列)
        val xml = resText("layout/item_message.xml")
        assertTrue("卡片上下内边距回退到 spacing_s", !xml.contains("paddingTop=\"@dimen/spacing_s\""))
        assertTrue("卡片上下内边距回退到 spacing_s", !xml.contains("paddingBottom=\"@dimen/spacing_s\""))
        assertTrue("卡片纵向间距回退到 spacing_2xs", !xml.contains("layout_marginTop=\"@dimen/spacing_2xs\""))
    }
}
