package com.notice.android.ui.markdown

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ResourceUrlTest {
    private val id = "9kQm2XvT4pR7sLbN3wYd6A"      // 22
    private val exp = "Bq8fR2"                      // 6
    private val sig = "5tYh8KpQ2mZx4VnB7cLd9F"      // 22
    private val path = "/api/res/$id/$exp/$sig.jpg"

    // System.getProperty 返回 String?(可能为 null),对齐 DesignTokenTest.kt:39 的 `?: "."` 写法,消掉类型告警。
    private val repoRoot: File = generateSequence(File(System.getProperty("user.dir") ?: ".")) { it.parentFile }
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

    /**
     * 修复轮(重开 Task 2):findAll 得到的 ResourceRef.ext **不带点**("jpg"),
     * 所以 ref.kind 也必须命中带点白名单。原实现 of("jpg") 恒为 OTHER,
     * 会让 Task 6/7 的图片识别与 Task 9 的音频/文件折叠全部走错分支。
     */
    @Test
    fun foundRefsKindFollowsServerAllowedKinds() {
        val cases = listOf(
            "jpg" to ResourceKind.IMAGE,
            "png" to ResourceKind.IMAGE,
            "m4a" to ResourceKind.AUDIO,
            "mp3" to ResourceKind.AUDIO,
            "pdf" to ResourceKind.OTHER,
        )
        for ((ext, expected) in cases) {
            val ref = ResourceUrl.findAll("/api/res/$id/$exp/$sig.$ext").first()
            assertEquals("ext=$ext", expected, ref.kind)
        }
    }

    /** 修复轮(重开 Task 2):of 必须同时接受带点(".jpg")与不带点("jpg")两种写法。 */
    @Test
    fun kindOfAcceptsDottedAndUndottedExtEqually() {
        for (ext in listOf("jpg", "png", "m4a", "mp3", "pdf")) {
            assertEquals("ext=$ext", ResourceKind.of("." + ext), ResourceKind.of(ext))
        }
    }

    @Test
    fun replaceAllKeepsOrderAndUsesNewText() {
        val out = ResourceUrl.replaceAll("a $path b", { "[" + it.id + "]" })
        assertEquals("a [$id] b", out)
    }

    /**
     * 2026-10-18(评审 F4):[ResourceUrl.Cursor] 是"零拷贝"修复的语义基石 —— matchAt(i) 必须与旧实现
     * 「findAll(text.substring(i)).firstOrNull() 且 raw 起于 i」逐字等价。本用例表驱动直接钉死,并覆盖
     * 空串 / from == len / from > len / 负索引 / 同一 cursor 连续复用(状态残留)/ 大写 scheme / 非 0 偏移。
     */
    @Test
    fun cursorMatchAtIsEquivalentToSubstringFindAllAndCoversBoundaries() {
        fun old(text: String, i: Int): ResourceRef? {
            val tail = text.substring(i)
            val m = ResourceUrl.findAll(tail).firstOrNull() ?: return null
            return if (tail.startsWith(m.raw)) m else null
        }

        val samples = listOf(
            "", "abc", path, "x$path", "$path y", path + path, "HTTPS://HOST" + path.uppercase(),
            "see $path and https://example.com/a", "[" + path + "]", "." + path + ".",
        )
        for (text in samples) {
            val cursor = ResourceUrl.cursor(text)
            for (i in -1..text.length + 1) {
                val expected = if (i < 0 || i > text.length) null else old(text, i)
                assertEquals("text=$text i=$i", expected, cursor.matchAt(i))
            }
        }
        assertNull("空串必须返回 null", ResourceUrl.cursor("").matchAt(0))

        // 非 0 偏移:命中必须**起于** i(不能"尾巴里有就返回")
        val shifted = "xx$path"
        assertNull(ResourceUrl.cursor(shifted).matchAt(0))
        assertNotNull(ResourceUrl.cursor(shifted).matchAt(2))

        // 同一 cursor 连续复用:问遍全串后,从 0 再问必须仍命中原位置(region 无状态残留)
        val reuse = path + " " + path
        val cursor = ResourceUrl.cursor(reuse)
        val atZero = cursor.matchAt(0)
        assertNotNull(atZero)
        for (i in 0..reuse.length) cursor.matchAt(i)
        assertEquals("复用后 0 处命中必须不变", atZero, cursor.matchAt(0))
    }
}
