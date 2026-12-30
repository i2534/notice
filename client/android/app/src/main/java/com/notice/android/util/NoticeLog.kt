package com.notice.android.util

import android.content.Context
import android.util.Log
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/** 日志级别;落盘/过滤按 ordinal 比较。 */
enum class LogLevel { DEBUG, INFO, WARN, ERROR }

/**
 * 统一日志门面(自研,不复制开源 App 的 AppLogger/LogsActivity 实现):
 * - 出口一:logcat(TAG 固定 Notice,行内含业务 tag);
 * - 出口二:环形文件 filesDir/logs/app.log(debug 默认 DEBUG 起,release 默认 INFO 起);
 * - 脱敏:token / password / authorization / secret 的值一律写成 ***;
 * - [init] 由 NoticeApp.onCreate 调用;未 init 时只走 logcat。
 */
object NoticeLog {

    private const val LOGCAT_TAG = "Notice"
    private const val MAX_EXPORT_CHARS = 100_000   // 分享走 EXTRA_TEXT,受 Binder 1MB 事务上限约束

    // DateTimeFormatter 线程安全(SimpleDateFormat 不是;日志点跨 Main/IO/原生回调线程)
    private val FMT = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss.SSS")
    private val REDACT = Regex("(?i)(token|password|authorization|secret)\\s*[=:]\\s*\\S+")

    @Volatile private var minLevel = LogLevel.INFO
    @Volatile private var sink: LogFileSink? = null

    fun init(context: Context, debug: Boolean) {
        minLevel = if (debug) LogLevel.DEBUG else LogLevel.INFO
        sink = LogFileSink(File(context.filesDir, "logs"))
    }

    fun d(tag: String, msg: String) = log(LogLevel.DEBUG, tag, msg)
    fun i(tag: String, msg: String) = log(LogLevel.INFO, tag, msg)
    fun w(tag: String, msg: String) = log(LogLevel.WARN, tag, msg)
    fun e(tag: String, msg: String, t: Throwable? = null) =
        log(LogLevel.ERROR, tag, if (t == null) msg else msg + " : " + t.javaClass.simpleName + ": " + t.message)

    fun readAll(maxChars: Int = MAX_EXPORT_CHARS): String = sink?.readAll(maxChars) ?: ""
    fun clear() { sink?.clear() }

    internal fun resetForTest() { minLevel = LogLevel.INFO; sink = null }

    private fun log(level: LogLevel, tag: String, msg: String) {
        if (level.ordinal < minLevel.ordinal) return
        val line = redact("[" + tag + "] " + msg)   // 两个出口都脱敏:logcat 同样不许出现 token 明文
        when (level) {
            LogLevel.DEBUG -> Log.d(LOGCAT_TAG, line)
            LogLevel.INFO -> Log.i(LOGCAT_TAG, line)
            LogLevel.WARN -> Log.w(LOGCAT_TAG, line)
            LogLevel.ERROR -> Log.e(LOGCAT_TAG, line)
        }
        // 日志不得反过来影响业务:I/O 失败只降级,不抛异常(调用点未包 try)
        runCatching { sink?.write(LocalDateTime.now().format(FMT) + " " + level.name.first() + " " + line) }
    }

    /** 脱敏:保留字段名与分隔符,值替换为 ***。 */
    internal fun redact(msg: String): String = REDACT.replace(msg, "$1=***")
}
