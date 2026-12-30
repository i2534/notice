package com.notice.android.ui.logs

/**
 * 一条日志(纯数据, 无 Android 依赖 → 可 JVM 单测)。
 *
 * 口径与 NoticeLog 落盘格式一致(MM-dd HH:mm:ss.SSS <L> [TAG] msg):
 *  - [day]  MM-dd(落盘不带年份);
 *  - [time] HH:mm:ss.SSS;
 *  - [level] 级别首字母 D/I/W/E;无法识别时为 null;
 *  - [tag]  [TAG] 里的 tag;没有方括号前缀时为 null;
 *  - [message] 正文;**多行日志的续行**用换行拼在同一条 message 内, 不拆成多条。
 */
data class LogEntry(
    val day: String,
    val time: String,
    val level: Char?,
    val tag: String?,
    val message: String,
)
