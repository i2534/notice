package com.notice.android.data

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 后台冻结/恢复的统计与 D6 续传状态。
 *
 * 失败策略:**损坏/缺失一律降级为默认值** —— 语义是「**多补一次**」,绝不为「不补」。
 * ⚠️ AOSP `SharedPreferences.getLong/getInt/getString` 遇类型不符会**抛 `ClassCastException`**
 * (**不是**返回默认值),故 [PrefsFreezeStats] 的所有读都经 `safeXxx` 包装 `runCatching`。
 *
 * 注意:进程内的 `lastSeenElapsed`/`lastSeenUptime` **不属于本接口** —— 它们由 watchdog
 * 持有、**不落盘**,进程重启即失效,自然落到跨进程分支([readLastSeenAtMs] 的墙钟)。
 */
interface FreezeStats {

    /** 上次「真的跑到代码」的墙钟时刻;**0 = 无记录**(全新安装/数据被清)。 */
    fun readLastSeenAtMs(): Long

    /** 写入上次存活时刻;**调用方必须先读后写**(冷启动判定依赖旧值,写早了会把证据覆盖掉)。 */
    fun writeLastSeenAtMs(nowMs: Long)

    /** 记一次挂起:24h 窗口计数 + 记录最近一次 gap。kind 仅供调用方打点,判据以原始数字为准。 */
    fun markSuspend(gapMs: Long, kind: SuspendKind, nowMs: Long)

    /** 记一次恢复时刻(设置页状态行「上次挂起」用)。 */
    fun noteResume(nowMs: Long)

    /** 记一次补洞插入条数(设置页状态行「上次补回」用)。 */
    fun noteBackfillInserted(n: Int, nowMs: Long)

    /** 近 24h 内的挂起次数(窗口外的历史条目在写入时清理)。 */
    fun suspendCountIn24h(nowMs: Long): Int

    /** 最近一次挂起的 gap(毫秒);0 = 无记录。 */
    fun lastGapMs(): Long

    /** 最近一次恢复时刻;0 = 无记录。 */
    fun lastResumeAtMs(): Long

    /** 最近一次补洞插入的条数;0 = 无记录。 */
    fun lastInsertedCount(): Int

    /** 今天(本地日)是否已提示过(D3-C3 的「同日最多一次」)。 */
    fun hintShownToday(nowMs: Long): Boolean

    /** 标记今天已提示。 */
    fun markHintShown(nowMs: Long)

    // —— D6:下面两个字段**语义不同,别混** ——

    /** 断点 = 服务端 `next_id`(**续传游标**,下次往更旧翻的起点);null = 无断点(未在补或已补完)。 */
    fun resumeCursor(): String?

    /** 写/清断点;cursor = null 表示清除。 */
    fun setResumeCursor(cursor: String?, nowMs: Long)

    /** 水位线 = **已见过的最大数值 id**(**终止边界**,Phase 1 只读一次);null = 还没有见过数值 id。
     *  ⚠️ 不是「本地最新的数值 id」:它只由**入库成功**推进(见 `NoticeRepository.observeWatermark`;
     *  补洞路径是整批 `upsertAll` **成功之后**逐行推进 —— 崩溃方向必须落在「水位线偏低」的安全侧),
     *  删掉本地最新行不会让它下降;唯一允许写低值的地方是补洞首页的 id 重置检测(服务端 id 回退)。 */
    fun watermarkId(): String?

    /** 写/清水位线;id = null 表示清除。写入方只有 `observeWatermark`(只升不降)与 id 重置检测。 */
    fun setWatermarkId(id: String?)

    /** 补完 ⇒ 清断点(**水位线不动** —— 它是终止边界,不是进度)。 */
    fun finishBackfill()

    // —— D1 令牌桶 ——

    /** 本小时已消费页数(跨小时自动归零)。 */
    fun pagesThisHour(nowMs: Long): Int

    /** 记 n 页消费(同一小时累加)。 */
    fun recordPages(n: Int, nowMs: Long)
}

/**
 * [FreezeStats] 的 SharedPreferences 实现(prefs 名 `notice_freeze_stats`)。
 *
 * 只持有 applicationContext 的 prefs(D3 的验收判据:不持有 Activity 引用)。
 * 读时代码一律走 [safeLong]/[safeInt]/[safeString],把类型不符的损坏值降级为默认值。
 */
class PrefsFreezeStats(context: Context) : FreezeStats {

    private val prefs = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    override fun readLastSeenAtMs(): Long = safeLong(KEY_LAST_SEEN_AT, 0L)

    override fun writeLastSeenAtMs(nowMs: Long) {
        // Wave 2 Batch 3 节流:10s 心跳经 watchdog 每 tick 调本方法,距上次**落盘** < 60s 时
        // 跳过 SharedPreferences 写入(减少约 83% 磁盘写入)。跨进程/冷启动判定依赖的
        // 墙钟证据最多滞后 60s,远小于 SUSPEND_THRESHOLD_MS(10min),判定语义不变。
        // 无记录(prev == 0)恒写:首个存活时刻必须落盘。
        val prev = safeLong(KEY_LAST_SEEN_AT, 0L)
        if (prev != 0L && nowMs - prev < LAST_SEEN_MIN_INTERVAL_MS) return
        prefs.edit().putLong(KEY_LAST_SEEN_AT, nowMs).apply()
    }

    override fun markSuspend(gapMs: Long, kind: SuspendKind, nowMs: Long) {
        // 24h 窗口清理在**写入时**完成,避免库随运行时长无限增长。
        val kept = readSuspendTimes().filter { nowMs - it <= WINDOW_24H_MS }
        prefs.edit()
            .putString(KEY_SUSPEND_AT, (kept + nowMs).joinToString(","))
            .putLong(KEY_LAST_GAP, gapMs)
            .apply()
    }

    override fun noteResume(nowMs: Long) {
        prefs.edit().putLong(KEY_LAST_RESUME_AT, nowMs).apply()
    }

    override fun noteBackfillInserted(n: Int, nowMs: Long) {
        prefs.edit().putInt(KEY_LAST_INSERTED, n).apply()
    }

    override fun suspendCountIn24h(nowMs: Long): Int =
        readSuspendTimes().count { nowMs - it <= WINDOW_24H_MS }

    override fun lastGapMs(): Long = safeLong(KEY_LAST_GAP, 0L)

    override fun lastResumeAtMs(): Long = safeLong(KEY_LAST_RESUME_AT, 0L)

    override fun lastInsertedCount(): Int = safeInt(KEY_LAST_INSERTED, 0)

    override fun hintShownToday(nowMs: Long): Boolean = safeString(KEY_HINT_DAY) == dayKey(nowMs)

    override fun markHintShown(nowMs: Long) {
        prefs.edit().putString(KEY_HINT_DAY, dayKey(nowMs)).apply()
    }

    override fun resumeCursor(): String? = safeString(KEY_RESUME_CURSOR)

    override fun setResumeCursor(cursor: String?, nowMs: Long) {
        val editor = prefs.edit()
        if (cursor == null) {
            editor.remove(KEY_RESUME_CURSOR).remove(KEY_RESUME_CURSOR_AT)
        } else {
            editor.putString(KEY_RESUME_CURSOR, cursor).putLong(KEY_RESUME_CURSOR_AT, nowMs)
        }
        editor.apply()
    }

    override fun watermarkId(): String? = safeString(KEY_WATERMARK_ID)

    override fun setWatermarkId(id: String?) {
        val editor = prefs.edit()
        if (id == null) editor.remove(KEY_WATERMARK_ID) else editor.putString(KEY_WATERMARK_ID, id)
        editor.apply()
    }

    override fun finishBackfill() {
        prefs.edit().remove(KEY_RESUME_CURSOR).remove(KEY_RESUME_CURSOR_AT).apply()
    }

    override fun pagesThisHour(nowMs: Long): Int =
        if (safeString(KEY_PAGES_HOUR_KEY) == hourKey(nowMs)) safeInt(KEY_PAGES, 0) else 0

    override fun recordPages(n: Int, nowMs: Long) {
        val key = hourKey(nowMs)
        val current = if (safeString(KEY_PAGES_HOUR_KEY) == key) safeInt(KEY_PAGES, 0) else 0
        prefs.edit().putString(KEY_PAGES_HOUR_KEY, key).putInt(KEY_PAGES, current + n).apply()
    }

    // ---- 防御性读取:类型不符(ClassCastException)一律降级为默认值 ----

    private fun safeLong(key: String, def: Long): Long =
        runCatching { prefs.getLong(key, def) }.getOrDefault(def)

    private fun safeInt(key: String, def: Int): Int =
        runCatching { prefs.getInt(key, def) }.getOrDefault(def)

    private fun safeString(key: String): String? =
        runCatching { prefs.getString(key, null) }.getOrNull()

    /** 逗号分隔的挂起时刻表;无法解析的项直接忽略(损坏时退化为空表 = 0 次)。 */
    private fun readSuspendTimes(): List<Long> =
        safeString(KEY_SUSPEND_AT)?.split(",")?.mapNotNull { it.trim().toLongOrNull() } ?: emptyList()

    /** 本地日期 yyyy-MM-dd(同日一次判定)。 */
    private fun dayKey(nowMs: Long): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(nowMs))

    /** 本地小时 yyyy-MM-dd-HH(页数令牌桶按小时翻转)。 */
    private fun hourKey(nowMs: Long): String = SimpleDateFormat("yyyy-MM-dd-HH", Locale.US).format(Date(nowMs))

    companion object {
        /** 专用 prefs 名(与 `notice_cfg` 分离,损坏互不影响)。 */
        const val PREF_NAME = "notice_freeze_stats"

        /** [writeLastSeenAtMs] 落盘节流下限:距上次落盘不足此值不写(10s 心跳 → 约每 6 次写 1 次)。 */
        const val LAST_SEEN_MIN_INTERVAL_MS = 60_000L

        private const val KEY_LAST_SEEN_AT = "lastSeenAtMs"
        private const val KEY_LAST_GAP = "lastGapMs"
        private const val KEY_LAST_RESUME_AT = "lastResumeAtMs"
        private const val KEY_LAST_INSERTED = "lastInsertedCount"
        private const val KEY_SUSPEND_AT = "suspendAtMs"
        private const val KEY_HINT_DAY = "hintDay"
        private const val KEY_RESUME_CURSOR = "resumeCursor"
        private const val KEY_RESUME_CURSOR_AT = "resumeCursorAtMs"
        private const val KEY_WATERMARK_ID = "watermarkId"
        private const val KEY_PAGES_HOUR_KEY = "pagesHourKey"
        private const val KEY_PAGES = "pagesThisHour"

        private const val WINDOW_24H_MS = 24L * 60 * 60 * 1000
    }
}
