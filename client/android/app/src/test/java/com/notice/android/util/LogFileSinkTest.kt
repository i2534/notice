package com.notice.android.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** LogFileSink 纯 JVM 单测(不依赖 Android/Robolectric):轮转、读取上限、清空。 */
class LogFileSinkTest {

    @get:Rule val tmp = TemporaryFolder()

    private fun sink(maxBytes: Long = 100, maxFiles: Int = 3) =
        LogFileSink(tmp.root, maxBytes = maxBytes, maxFiles = maxFiles)

    @Test fun writesLineWithNewline() {
        val s = sink()
        s.write("hello")
        // write() 异步投递:直读文件前先 flush 确定性等待落盘。
        s.flush()
        assertTrue(File(tmp.root, "app.log").readText().contains("hello"))
    }

    @Test fun rotatesWhenExceedingMaxBytes() {
        val s = sink(maxBytes = 20)
        repeat(5) { s.write("0123456789") }
        s.flush()
        assertTrue("应产生 app.log.1", File(tmp.root, "app.log.1").exists())
        assertTrue(File(tmp.root, "app.log").length() <= 20)
    }

    @Test fun keepsAtMostMaxFilesAndDropsOldest() {
        val s = sink(maxBytes = 12, maxFiles = 3)
        repeat(10) { s.write("line-x") }
        s.flush()
        val files = tmp.root.listFiles()!!.map { it.name }.sorted()
        assertEquals(listOf("app.log", "app.log.1", "app.log.2"), files)
    }

    @Test fun readAllKeepsNewestLinesWhenTruncated() {
        val s = sink(maxBytes = 24)                       // 每行 17B(含换行),隔次写入即轮转
        repeat(6) { i -> s.write("MSG-" + i + "-xxxxxxxxxx") }
        val text = s.readAll(maxChars = 40)
        assertTrue("截断后必须保留最新日志", text.contains("MSG-5"))
        assertFalse("不应保留最旧日志", text.contains("MSG-0"))
        assertTrue(text.length <= 40)
    }

    @Test fun clearRemovesEverything() {
        val s = sink()
        s.write("x")
        s.clear()
        s.flush()
        assertFalse(File(tmp.root, "app.log").exists())
        assertEquals("", s.readAll())
    }

    @Test fun readAllOrdersRotationFilesNumericallyNotLexicographically() {
        // maxFiles >= 10 时字典序会失真("app.log.9" 排在 "app.log.10" 之后,而 .10 才是更旧的)。
        File(tmp.root, "app.log").writeText("NEW\n")
        File(tmp.root, "app.log.9").writeText("NINE\n")
        File(tmp.root, "app.log.10").writeText("TEN\n")     // 数字上最旧
        assertEquals("TEN\nNINE\nNEW\n", LogFileSink(tmp.root).readAll())
    }

    @Test fun clearKeepsLookalikeFiles() {
        val s = sink()
        s.write("x")
        s.flush()
        File(tmp.root, "app.log.1").writeText("rot\n")
        File(tmp.root, "app.log.bak").writeText("keep\n")
        File(tmp.root, "app.logger").writeText("keep2\n")
        s.clear()
        s.flush()
        assertFalse("app.log 应删除", File(tmp.root, "app.log").exists())
        assertFalse("app.log.1 应删除", File(tmp.root, "app.log.1").exists())
        assertTrue("app.log.bak 不得误删", File(tmp.root, "app.log.bak").exists())
        assertTrue("app.logger 不得误删", File(tmp.root, "app.logger").exists())
    }

    @Test fun readAllStopsOnceMaxCharsReachedAndNeverOpensOlderFiles() {
        val old = File(tmp.root, "app.log.10")
        old.writeText("OLD".repeat(300_000))                 // 900KB 旧文件:全量读会白读
        File(tmp.root, "app.log").writeText("NEWEST-TAIL")
        val opened = mutableListOf<String>()
        val s = LogFileSink(tmp.root, reader = { f -> opened += f.name; f.readText() })

        val text = s.readAll(maxChars = 11)

        assertEquals("NEWEST-TAIL", text)
        assertEquals("最新文件已够 maxChars → 不该再打开更旧的(大)文件", listOf("app.log"), opened)
        assertTrue("旧文件确实远大于 maxChars(证明'够数即停'有实际意义)", old.length() > 11)
    }

    @Test fun readAllFallsBackToOlderFilesWhenNewestIsShort() {
        File(tmp.root, "app.log").writeText("NEW\n")
        File(tmp.root, "app.log.1").writeText("OLDER\n")
        val opened = mutableListOf<String>()
        val s = LogFileSink(tmp.root, reader = { f -> opened += f.name; f.readText() })
        assertEquals("OLDER\nNEW\n", s.readAll(maxChars = 100))
        assertEquals("不够长时应继续往前读", listOf("app.log", "app.log.1"), opened)
    }

    @Test fun readAllKeepsOnlyNeededTailOfSingleFile() {
        File(tmp.root, "app.log").writeText("A".repeat(1000) + "TAIL")
        val text = LogFileSink(tmp.root).readAll(maxChars = 4)
        assertEquals("TAIL", text)
        assertEquals(4, text.length)
    }

    /** 异步写盘:write() 只入队,readAll 经同一队列有序执行 —— 读到的必然包含先投递的写入。 */
    @Test fun readAllSeesWritesEnqueuedBeforeIt() {
        val s = sink()
        s.write("first")
        s.write("second")
        assertEquals("first\nsecond\n", s.readAll())
    }

    /** 写入顺序 = 投递顺序(单线程 FIFO):轮转边界也不得乱序。 */
    @Test fun writesLandInEnqueueOrder() {
        val s = sink(maxBytes = 1_000)
        repeat(20) { i -> s.write("line-$i") }
        s.flush()
        assertEquals((0 until 20).joinToString("\n") { "line-$it" } + "\n", File(tmp.root, "app.log").readText())
    }
}
