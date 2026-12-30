package com.notice.android.ui

import android.app.Application
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.test.core.app.ApplicationProvider
import com.notice.android.R
import com.notice.android.ui.logs.LogDayRange
import com.notice.android.util.NoticeLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import java.io.File
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * 运行日志页守卫(2026-09-20 重做)。
 *
 * 口径:**不只钉接线, 还要钉行为**。用户上一轮投诉的就是"按钮没有加上效果", 而只断言
 * hasOnClickListeners() 无法区分"接对了线"与"挂了个空 lambda"(把复制挂到 share() 也会绿)。
 * 所以每个入口都断言**可观察结果**:日期范围切换真的重算行数与元信息、复制真的写入剪贴板、
 * 分享真的发起 chooser、清空真的删掉日志文件。
 *
 * 造数:NoticeLog 落盘用的是 LocalDateTime.now(), 测试拿不到固定日期 ⇒ 直接往
 * filesDir/logs/app.log 写"日期可控"的文本(格式与 NoticeLog 完全相同), 再让页面去读它。
 * **不要**抽成全局 @Before 造数:那会打破 emptyLogShowsEmptyState(它要的就是"没有日志")。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LogsActivityTest {

    private val ctx: Application get() = ApplicationProvider.getApplicationContext()

    private val mmDd: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd", Locale.ROOT)

    /** 用运行时日期算 MM-dd, 避免把"今天"写死成某个具体日期(测试跨天仍然稳定)。 */
    private val today: String get() = mmDd.format(LocalDate.now())
    private val thirtyDaysAgo: String get() = mmDd.format(LocalDate.now().minusDays(30))

    private fun launch(): LogsActivity = Robolectric.buildActivity(LogsActivity::class.java).setup().get()

    /** 写一份日期可控的日志文件, 并让 NoticeLog 指向它。 */
    private fun seedLogs(vararg lines: String) {
        NoticeLog.resetForTest()
        NoticeLog.init(ctx, true)
        val dir = File(ctx.filesDir, "logs")
        assertTrue("日志目录创建失败: " + dir.absolutePath, dir.isDirectory || dir.mkdirs())
        File(dir, "app.log").writeText(lines.joinToString("") { it + "\n" })
    }

    /** 显式清空日志(sink=null ⇒ readAll() 返回空), 不依赖测试执行顺序。 */
    private fun noLogs() = NoticeLog.resetForTest()

    private fun LogsActivity.meta(): String = findViewById<TextView>(R.id.logsMeta).text as String
    private fun LogsActivity.chip(): String = findViewById<TextView>(R.id.logsDays).text as String

    /** reload() 现经 lifecycleScope + IO 读盘:轮询等待渲染落地(断言本身不变)。 */
    private fun idleUntil(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) break
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
    }

    @Test
    fun allFiveEntriesHaveClickListeners() {
        val activity = launch()
        for (id in listOf(R.id.logsBack, R.id.logsDays, R.id.logsCopy, R.id.logsShare, R.id.logsClear)) {
            assertTrue("日志页入口必须接监听: id=" + id, activity.findViewById<View>(id).hasOnClickListeners())
        }
    }

    /**
     * 日期选择入口必须**真的打开弹窗**:applyRange 用例直接调内部方法, 绕过 showRangePicker(),
     * 所以把 showRangePicker() 改成空实现时它们仍然全绿 —— 而"入口点了没反应"正是本次用户投诉的原点。
     * 这条用例钉的就是那一步接线。
     */
    @Test
    fun dateChipClickOpensRangePicker() {
        seedLogs(today + " 09:00:00.000 I [T] fresh")
        val activity = launch()
        activity.findViewById<View>(R.id.logsDays).performClick()
        val dialog = ShadowDialog.getLatestDialog()
        assertNotNull("点「📅 全部 ▾」必须弹出日期选择框(入口不能是空接线)", dialog)
        assertTrue("日期选择框必须可见", dialog.isShowing)
        assertTrue("日期选择应使用 AppCompat AlertDialog", dialog is AlertDialog)
    }

    @Test
    fun emptyLogShowsEmptyState() {
        noLogs()
        val activity = launch()
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.logsEmpty).visibility)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.logsList).visibility)
        assertEquals("无日志时不应有元信息", "", activity.meta())
    }

    /** 日期范围必须真的生效:这是裁定 2 的核心, 只断 chip 文案是假绿。 */
    @Test
    fun applyRangeReallyRecomputesRowsAndMeta() {
        seedLogs(
            thirtyDaysAgo + " 08:00:00.000 I [T] old",
            today + " 09:00:00.000 I [T] fresh",
        )
        val activity = launch()
        assertTrue("默认「全部」应看到两天两条, 实际: " + activity.meta(), activity.meta() == "共 2 条 · 2 个日期")
        assertEquals(View.GONE, activity.findViewById<View>(R.id.logsEmpty).visibility)

        activity.applyRange(LogDayRange.TODAY)
        idleUntil { activity.meta() == "共 1 条 · 1 个日期" }

        assertEquals("「今天」必须只留今天那条(范围真的生效)", "共 1 条 · 1 个日期", activity.meta())
        assertTrue("chip 文案必须跟随范围", activity.chip().contains(LogDayRange.TODAY.label))
    }

    @Test
    fun applyRangeToNothingShowsEmptyStateAndClearsMeta() {
        seedLogs(thirtyDaysAgo + " 08:00:00.000 I [T] old")
        val activity = launch()
        activity.applyRange(LogDayRange.TODAY)
        idleUntil {
            activity.findViewById<View>(R.id.logsEmpty).visibility == View.VISIBLE && activity.meta() == ""
        }
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.logsEmpty).visibility)
        assertEquals("过滤后为空时元信息必须清空", "", activity.meta())
    }

    @Test
    fun copyWithLogsWritesFilteredTextToClipboard() {
        seedLogs(today + " 09:00:00.000 I [T] fresh")
        val activity = launch()
        activity.findViewById<View>(R.id.logsCopy).performClick()
        assertEquals("已复制到剪贴板", ShadowToast.getTextOfLatestToast())
        val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        assertEquals(
            "剪贴板内容必须等于导出文本(未过期的行格式), 证明复制走的是真分支而不是空 lambda",
            today + " 09:00:00.000 I [T] fresh",
            clipboard.primaryClip?.getItemAt(0)?.text?.toString(),
        )
    }

    @Test
    fun copyWithEmptyLogsShowsToast() {
        noLogs()
        launch().findViewById<View>(R.id.logsCopy).performClick()
        assertEquals("暂无日志", ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun shareWithLogsStartsChooser() {
        seedLogs(today + " 09:00:00.000 I [T] fresh")
        val activity = launch()
        activity.findViewById<View>(R.id.logsShare).performClick()
        val started = shadowOf(activity).nextStartedActivity
        assertNotNull("分享必须真的发起 Intent", started)
        assertEquals(Intent.ACTION_CHOOSER, started.action)
    }

    /** 清空必须二次确认, 且确认后**真的删掉**日志(而不是只弹个框)。 */
    @Test
    fun clearAsksForConfirmationAndReallyClears() {
        seedLogs(today + " 09:00:00.000 I [T] fresh")
        val activity = launch()
        activity.findViewById<View>(R.id.logsClear).performClick()
        val dialog = ShadowDialog.getLatestDialog()
        assertNotNull("清空必须先弹二次确认框", dialog)
        assertTrue(dialog.isShowing)
        (dialog as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()          // 排空 AlertController.ButtonHandler 的消息
        assertEquals("已清空运行日志", ShadowToast.getTextOfLatestToast())
        assertEquals("确认后日志文件必须真的被删", "", NoticeLog.readAll())
        assertFalse("惯用法下框架会自动关框", dialog.isShowing)
    }

    @Test
    fun backChipFinishesActivity() {
        val controller = Robolectric.buildActivity(LogsActivity::class.java).setup()
        controller.get().findViewById<View>(R.id.logsBack).performClick()
        assertTrue(controller.get().isFinishing)
    }
}
