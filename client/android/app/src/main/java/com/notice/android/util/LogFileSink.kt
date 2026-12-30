package com.notice.android.util

import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 环形文件日志落地(纯 JVM,无 Android 依赖 → 可在宿主 JVM 单测)。
 *
 * 轮转:写前若 app.log 超 [maxBytes] → 从大到小先搬(app.log.1→app.log.2…),再 app.log→app.log.1;
 * 最多保留 [maxFiles] 个文件(含 app.log),更旧的被覆盖删除。
 * 时间戳由 [NoticeLog] 在行首拼装,本类只负责字节与轮转。
 *
 * [reader] 是给单测用的读取接缝(默认真读文件),生产路径不要传。
 *
 * ## 异步写盘(Wave 2 Batch 3)
 * [write] 只把行投递到单线程后台 executor,**绝不在调用线程做文件 I/O**
 * (日志点遍布 Main/IO/原生回调线程,主线程同步落盘会卡 UI)。
 * [readAll]/[clear] 经同一队列**有序**执行并阻塞等待结果:先投递的写入必然先落盘,
 * 读到的永远是写入序列的最新状态;队列满时丢行(日志不得反噬业务),不阻塞调用线程。
 * 单例生命周期内 executor 为守护线程,随进程退出;测试可用 [flush] 确定性等待排空。
 */
class LogFileSink(
    private val dir: File,
    private val maxBytes: Long = 512 * 1024,
    private val maxFiles: Int = 3,
    private val reader: (File) -> String = { runCatching { it.readText() }.getOrDefault("") },
) {
    private val current: File get() = File(dir, "app.log")

    private val workerThread = AtomicReference<Thread?>(null)

    private val executor = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS, LinkedBlockingQueue(WRITE_QUEUE_CAPACITY),
        ThreadFactory { r ->
            Thread(r, "notice-log-writer").apply {
                isDaemon = true
                workerThread.set(this)
            }
        },
        ThreadPoolExecutor.AbortPolicy(),
    )

    /** 把 [task] 排进写队列并阻塞等待结果;若已在写线程内则直接执行(防自死锁)。 */
    private fun <T> onWriter(task: () -> T): T =
        if (Thread.currentThread() === workerThread.get()) task()
        else executor.submit(task).get()

    /** 异步投递一行:只入队,不做任何文件 I/O。队列满时丢行,不阻塞调用线程。 */
    fun write(line: String) {
        try {
            executor.execute { doWrite(line) }
        } catch (e: RuntimeException) {
            // 队列满(AbortPolicy)或已 shutdown:日志丢失可接受,业务路径不得被日志拖住。
        }
    }

    /**
     * 等待已投递的写入全部落盘(单测确定性断言用;生产路径一般不需要)。
     * 实现 = 向队列尾追加一个空任务并等待其完成(单线程 FIFO 保证之前的写入已执行)。
     */
    fun flush() {
        onWriter { }
    }

    /**
     * 返回"最新尾部 [maxChars] 个字符"(与旧实现语义一致)。
     *
     * 实现改为**从最新文件往前读、累计够 [maxChars] 即停**:旧实现无论需要多少都把
     * 全部轮转文件读进内存再截断(最多 maxFiles × maxBytes ≈ 1.5MB 白读)。这里每个文件只留
     * 需要的那一段,够数后更旧的文件**不会被打开**。
     *
     * 经写队列有序执行(先投递的写入必然已落盘),调用线程阻塞等待结果。
     */
    fun readAll(maxChars: Int = 100_000): String = onWriter { doReadAll(maxChars) }

    fun clear() {
        onWriter { doClear() }
    }

    private fun doWrite(line: String) {
        if (!dir.exists()) dir.mkdirs()
        val bytes = (line + "\n").toByteArray()
        if (current.exists() && current.length() + bytes.size > maxBytes) rotate()
        current.appendBytes(bytes)
    }

    private fun doReadAll(maxChars: Int): String {
        if (maxChars <= 0) return ""
        val parts = ArrayList<String>()                 // 新 → 旧
        var total = 0
        for (f in rotationFilesNewestFirst()) {
            if (total >= maxChars) break
            val text = reader(f)
            if (text.isEmpty()) continue
            val need = maxChars - total
            val piece = if (text.length > need) text.takeLast(need) else text
            parts += piece
            total += piece.length
        }
        return parts.asReversed().joinToString("")      // 还原成 旧 → 新
    }

    private fun doClear() {
        // 只删自己的轮转文件(app.log 与 app.log.<数字>),不误删 app.log.bak / app.logger 等同前缀文件。
        rotationFilesNewestFirst().forEach { it.delete() }
    }

    /**
     * 轮转文件序号:app.log = -1(最新)、app.log.N = N;非本类文件返回 null。
     * 用**数字**比较而非文件名字典序 —— 否则 maxFiles ≥ 10 时 "app.log.9" 会被判成比 "app.log.10" 新。
     */
    private fun rotationIndex(f: File): Int? {
        val n = f.name
        if (n == "app.log") return -1
        if (!n.startsWith("app.log.")) return null
        return n.removePrefix("app.log.").toIntOrNull()
    }

    /** 本类管理的文件,按轮转序(新 → 旧):app.log, app.log.1, app.log.2, … */
    private fun rotationFilesNewestFirst(): List<File> =
        dir.listFiles { f -> f.isFile && rotationIndex(f) != null }
            ?.sortedBy { rotationIndex(it)!! }
            ?: emptyList()

    private fun rotate() {
        for (i in maxFiles - 1 downTo 1) {
            val src = if (i == 1) current else File(dir, "app.log." + (i - 1))
            if (!src.exists()) continue
            val dst = File(dir, "app.log." + i)
            if (dst.exists()) dst.delete()
            // rename 失败(文件被占用/跨卷)时只做诊断,不抛异常打断写入路径。
            // 用 System.err 保持本类无 Android 依赖(Android 侧 System.err 仍会进 logcat 的 W/System.err)。
            if (!src.renameTo(dst)) runCatching { System.err.println("[Notice] log rotate rename failed: " + src.name) }
        }
    }

    private companion object {
        /** 写队列上限:日志突发时丢行而非无限积压内存。 */
        const val WRITE_QUEUE_CAPACITY = 2048
    }
}
