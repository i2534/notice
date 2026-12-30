package com.notice.android.util

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** NoticeLog 门面(Robolectric):级别过滤、文件落盘、脱敏、清空。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NoticeLogTest {

    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()

    @Before fun setUp() {
        NoticeLog.resetForTest()
        NoticeLog.init(ctx, debug = true)
        NoticeLog.clear()
    }

    @Test fun writesInfoToFile() {
        NoticeLog.i("TAG", "connected")
        assertTrue(NoticeLog.readAll().contains("I [TAG] connected"))
    }

    @Test fun filtersBelowMinLevel() {
        NoticeLog.resetForTest()
        NoticeLog.init(ctx, debug = false)
        NoticeLog.d("TAG", "noisy")
        assertEquals("", NoticeLog.readAll())
    }

    @Test fun redactsTokenAndPassword() {
        NoticeLog.i("AUTH", "token=notice123 password: s3cr3t authorization=Bearer.abcdef")
        val text = NoticeLog.readAll()
        assertTrue(text.contains("***"))
        assertTrue("不得出现明文 token", !text.contains("notice123"))
        assertTrue(!text.contains("s3cr3t"))
        assertTrue(!text.contains("Bearer.abcdef"))
    }

    @Test fun clearEmptiesFile() {
        NoticeLog.i("TAG", "x")
        NoticeLog.clear()
        assertEquals("", NoticeLog.readAll())
    }
}
