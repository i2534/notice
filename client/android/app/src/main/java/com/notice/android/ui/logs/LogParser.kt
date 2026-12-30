package com.notice.android.ui.logs

/**
 * 把 NoticeLog.readAll() 的**纯文本尾部**解析成 [LogEntry] 列表(纯函数, 可 JVM 单测)。
 *
 * 为什么需要它:落盘是「一行一条、行首时间戳」的文本, 日志页要按日期分组、按级别着色就必须先结构化;
 * 但**不能**改落盘格式(它既是既有数据又是脱敏出口), 只能解析。
 *
 * 三条容错口径(由 LogParserTest 钉住):
 *  1. readAll 只取尾部 ⇒ 首行几乎总是**半行**, 首个匹配时间戳的行之前的内容整段丢弃;
 *  2. 匹配不上时间戳的行是**上一条的续行**(日志正文本来就可能含换行), 追加到上一条 message;
 *  3. 通篇都不像日志(无任何时间戳行)时整体作为**一条** day/time/level/tag 为空的条目返回, 不丢内容。
 */
object LogParser {

    /** MM-dd HH:mm:ss.SSS <L> <正文>;L 只可能是 NoticeLog.LogLevel 的首字母。 */
    private val HEAD = Regex("""^(\d{2}-\d{2}) (\d{2}:\d{2}:\d{2}\.\d{3}) ([DIWE]) (.*)$""")

    /** 正文开头的 [TAG] (NoticeLog 拼接时固定一个空格);没有则整个正文原样保留。 */
    private val TAG = Regex("""^\[([^\]]+)\] (.*)$""", RegexOption.DOT_MATCHES_ALL)

    fun parse(text: String): List<LogEntry> {
        if (text.isBlank()) return emptyList()
        // CRLF 归一:先去掉末尾换行, 再按换行切分并逐行剥掉行尾 CR。兜底分支走同一条归一, 两条路径口径一致。
        val normalized = text.removeSuffix("\n").split('\n').joinToString("\n") { it.removeSuffix("\r") }
        val lines = normalized.split('\n')
        val first = lines.indexOfFirst { HEAD.matches(it) }
        if (first < 0) {
            // 通篇不可识别:整体作为一条兜底条目(宁可显示得难看,也不能静默丢日志)。
            // 口径与正常路径一致:用同一份 CRLF 归一后的 lines, 并整体回收(不裁尾部空白)。
            // 这里 first<0(无任何时间戳行), Kotlin 的 drop(-1) 会抛异常, 故按 0 处理。
            val message = lines.drop(first.coerceAtLeast(0)).joinToString("\n")
            return listOf(LogEntry(day = "", time = "", level = null, tag = null, message = message))
        }
        val out = ArrayList<LogEntry>(lines.size)
        var day = ""
        var time = ""
        var level: Char? = null
        var body = StringBuilder()
        fun flush() {
            if (day.isNotEmpty()) out += build(day, time, level, body.toString())
        }
        for (line in lines.drop(first)) {
            val m = HEAD.matchEntire(line)
            if (m != null) {
                flush()
                day = m.groupValues[1]
                time = m.groupValues[2]
                level = m.groupValues[3][0]
                body = StringBuilder(m.groupValues[4])
            } else {
                body.append('\n').append(line)
            }
        }
        flush()
        return out
    }

    private fun build(day: String, time: String, level: Char?, message: String): LogEntry {
        val m = TAG.matchEntire(message)
            ?: return LogEntry(day, time, level, null, message)
        return LogEntry(day, time, level, m.groupValues[1], m.groupValues[2])
    }
}
