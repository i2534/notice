package com.notice.android.notify

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.notice.android.MainActivity
import com.notice.android.R
import com.notice.android.data.NoticeMessageEntity
import com.notice.android.ui.markdown.PreviewText
import com.notice.android.ui.plainSummary
import com.notice.android.util.NoticeLog

/**
 * 通知助手:建「前台服务」+「消息」双 channel。
 * - [serviceNotification]:前台服务常驻通知(配合 startForeground);
 * - [messageNotification]:消息通知(单条;BigTextStyle + setNumber(1) + 点跳 MainActivity);
 * - [summaryNotification]:后台批量补回 N>1 的**汇总**通知(固定 id [NOTIFICATION_ID_SUMMARY],只覆盖自身);
 * - [clearMessage]:进入前台未读清零时取消全部消息通知(不影响前台服务常驻通知)。
 *
 * **角标口径(MIUI/HyperOS)**:小米桌面角标会对同一 App 下所有活跃通知的 `number`
 * (及 `extraNotification.messageCount`)**求和**,故每条通知只报**自身代表的条数**:
 * 常驻服务/再提醒报 0、单条消息报 1、汇总报 `count`;且 [CH_SERVICE]/[CH_REMINDER]
 * 关闭 `showBadge`。绝不能把全局未读数塞进每条独立通知的 `number`。
 *
 * 通知发射集中在宿主 NoticeService(repository 只负责数据/未读,见 client/AGENTS §7/§9)。
 */
object NotificationHelper {

    /** 前台服务 channel:常驻通知,IMPORTANCE_LOW(不打扰)。 */
    const val CH_SERVICE = "notice_service"

    /** 消息 channel:收到通知消息时弹出,IMPORTANCE_HIGH(响铃/震动)。 */
    const val CH_MESSAGE = "notice_message"

    const val NOTIFICATION_ID_SERVICE = 1001

    /**
     * 汇总通知固定 id(D7②):后台一次补回 **N>1** 时只发一条,多次触发只覆盖自身、不叠加。
     * 与前台服务常驻通知([NOTIFICATION_ID_SERVICE])隔离;**必须登记进 [activeMessageIds]** ——
     * [clearMessage] 只取消集合内的 id,否则回前台时汇总通知会残留。
     */
    const val NOTIFICATION_ID_SUMMARY = 1002

    /** 汇总通知正文最多列出的会话名个数,超出加「等」。 */
    const val MAX_SUMMARY_TOPICS = 3

    /**
     * 再提醒 channel(spec §3.5):与消息 channel **分开** —— 用户可单独静音"再提醒"而保留新消息通知。
     * ⚠️ channel 一旦发布**不可改**(声音/重要性):将来只能新建 `notice_reminder_v2`(spec §5 K1)。
     */
    const val CH_REMINDER = "notice_reminder"

    /**
     * 再提醒固定 id:与 1001/1002 隔离,**不登记进 [activeMessageIds]** ——
     * [clearMessage] 被 NoticeService 的 ON_START **无条件**调用,一登记就会每次回前台被清掉。
     * 退场**只**由再提醒检查器负责(spec §3.5)。
     */
    const val NOTIFICATION_ID_REMINDER = 1003

    /** 深链:点提醒通知要打开的消息 id(R6 并入时由 MainActivity 消费)。 */
    const val EXTRA_OPEN_MESSAGE_ID = "notice_open_message_id"

    /** 当前在通知栏的消息通知 id 集合([clearMessage] 用;与前台服务常驻通知隔离)。 */
    private val activeMessageIds = java.util.Collections.synchronizedSet(mutableSetOf<Int>())

    /** 创建三个 channel(前台服务/消息/再提醒;幂等,重复调用无害)。 */
    fun ensureChannels(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(
                CH_SERVICE,
                "前台服务",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "保持后台连接的前台服务通知"
                // 常驻通知恒在栏上 ⇒ 若 showBadge 开启,小米角标会恒 +1;关掉。
                setShowBadge(false)
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(
                CH_MESSAGE,
                "消息通知",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply { description = "收到订阅消息时弹出的通知" }
        )
        nm.createNotificationChannel(
            NotificationChannel(
                CH_REMINDER,
                context.getString(R.string.reminder_channel_name),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "重要消息长时间未读时的再次提醒"
                // 再提醒是对已有未读的重复提醒,不得再给桌面角标叠加计数。
                setShowBadge(false)
            }
        )
    }

    /**
     * 前台服务常驻通知(配合 startForeground 使用)。
     *
     * @param statusText 可选状态文本(保活 10s 心跳打点:连接状态变化时刷新通知内容,非 log);
     *                   为 null 时用默认「正在后台监听消息」。
     */
    fun serviceNotification(context: Context, statusText: String? = null): Notification =
        applyMiuiBadgeCount(
            NotificationCompat.Builder(context, CH_SERVICE)
            .setSmallIcon(R.drawable.ic_stat_notice)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(statusText ?: "正在后台监听消息")
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            // 常驻通知不代表新消息:报 0,避免小米角标求和时恒 +1(兼容已存在的旧 channel)。
            .setNumber(0)
            .build(),
            0,
        )

    /**
     * MIUI/HyperOS 角标计数反射写入(安全版):尝试调用
     * `notification.extraNotification.setMessageCount(count)`。
     *
     * 非 MIUI 设备上 `extraNotification` 字段/方法不存在 —— 全程 `runCatching` 吞掉
     * `NoSuchFieldException` / `NoSuchMethodException` 等异常,绝不影响通知本身的发出。
     */
    internal fun applyMiuiBadgeCount(notification: Notification, count: Int): Notification {
        runCatching {
            val field = Notification::class.java.getDeclaredField("extraNotification")
            field.isAccessible = true
            val extra = field.get(notification)
            if (extra != null) {
                extra.javaClass.getMethod("setMessageCount", Int::class.javaPrimitiveType)
                    .invoke(extra, count)
            }
        }
        return notification
    }

    /**
     * 消息通知 id:按消息 id 哈希(同 id 不叠加,重复投递覆盖更新;碰撞概率极低可接受)。
     * 对齐 spec §7:`notificationId = id.hashCode() & 0x7fffffff`。
     */
    fun messageIdFor(entity: NoticeMessageEntity): Int = entity.id.hashCode() and 0x7fffffff

    /**
     * 消息通知(CH_MESSAGE):BigTextStyle + setNumber(1) + 点跳 MainActivity(SINGLE_TOP)。
     *
     * @param entity 新消息实体(标题/正文来自 entity.title / entity.content)
     */
    fun messageNotification(context: Context, entity: NoticeMessageEntity): Notification {
        activeMessageIds += messageIdFor(entity)
        NoticeLog.i("NOTIFY", "notify id=" + messageIdFor(entity))
        val contentIntent = Intent(context, MainActivity::class.java).apply {
            // MainActivity 已声明 launchMode="singleTop";SINGLE_TOP+CLEAR_TOP 保证点跳复用栈顶实例
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            0,
            contentIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return applyMiuiBadgeCount(
            NotificationCompat.Builder(context, CH_MESSAGE)
            .setSmallIcon(R.drawable.ic_stat_notice)
            .setContentTitle(entity.title)
            // A1(2026-10-22):正文先截到预览长度(500)再纯文本化 —— 240 KB 正文跑整篇正则只为
            // 取开头一行是纯浪费。**两处口径必须分开**:内容行走 [bodyPreview](120),
            // 展开态仍用 `plainSummary(PreviewText.plain(...), 200)` —— **不能**复用 bodyPreview,
            // 否则 200 会先被 120 截掉(由 PreviewWiringTest#notificationBodyUsesTruncatedPreview 守)。
            .setContentText(bodyPreview(entity.content))
            .setStyle(NotificationCompat.BigTextStyle().bigText(plainSummary(PreviewText.plain(entity.content), 200)))
            // 每条独立通知只代表 1 条新消息:报 1(小米角标对所有活跃通知求和,
            // 若每条都报全局未读数,3 条会叠成 1+2+3=6)。
            .setNumber(1)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(pendingIntent)
            .build(),
            1,
        )
    }

    /**
     * 单条消息通知**内容行**的正文口径(具名接缝,便于 JVM 单测断言等式):先截到预览长度再做纯文本化。
     *
     * 与 BigTextStyle 那一处**刻意不同**:展开态的上限是 200,若复用本函数会先被 120 截掉。
     * 故展开态写 `plainSummary(PreviewText.plain(content), 200)`,两处不可合并(见 [messageNotification])。
     */
    internal fun bodyPreview(content: String): String = plainSummary(PreviewText.plain(content))

    /** 汇总通知标题(D7②):「收到 N 条消息」。 */
    fun summaryTitle(count: Int): String = "收到 $count 条消息"

    /**
     * 汇总通知正文:列出会话名,**最多 [MAX_SUMMARY_TOPICS] 个**,超出加「等」;无会话名返回 null(正文留空)。
     * 例:listOf("a","b","c","d") ⇒ "a、b、c 等"。
     */
    fun summaryText(topics: List<String>): String? {
        if (topics.isEmpty()) return null
        val head = topics.take(MAX_SUMMARY_TOPICS).joinToString("、")
        return if (topics.size > MAX_SUMMARY_TOPICS) "$head 等" else head
    }

    /**
     * 后台批量补回的**汇总通知**(D7②):后台一次补回 N>1 时只发这一条。
     *
     * - 标题 = [summaryTitle](「收到 N 条消息」);正文 = [summaryText](会话名最多 3 个 + 「等」);
     * - **必须带 contentIntent**(点开进会话列表 MainActivity),否则通知不可点;
     * - 与 [messageNotification] 一样登记进 [activeMessageIds],[clearMessage] 回前台时才会取消它。
     */
    fun summaryNotification(context: Context, count: Int, topics: List<String>): Notification {
        activeMessageIds += NOTIFICATION_ID_SUMMARY
        NoticeLog.i("NOTIFY", "notify id=" + NOTIFICATION_ID_SUMMARY + " count=" + count)
        val contentIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            0,
            contentIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val badgeCount = count.coerceAtLeast(1)
        return applyMiuiBadgeCount(
            NotificationCompat.Builder(context, CH_MESSAGE)
            .setSmallIcon(R.drawable.ic_stat_notice)
            .setContentTitle(summaryTitle(count))
            .setContentText(summaryText(topics))
            // 汇总通知代表本批 count 条新消息:报 count(不是全局未读数)。
            .setNumber(badgeCount)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(pendingIntent)
            .build(),
            badgeCount,
        )
    }


    /**
     * 再提醒通知(spec §3.5):**聚合**成一条 —— 同一时刻到期的多条只响一次,正文列会话名。
     *
     * - 固定 id [NOTIFICATION_ID_REMINDER],**不登记** [activeMessageIds];
     * - [messageId] 非空时带 [EXTRA_OPEN_MESSAGE_ID](R6 深链);
     * - requestCode 用 1003,避免与消息通知的 PendingIntent(requestCode 0)互相覆盖(FLAG_UPDATE_CURRENT)。
     */
    fun reminderNotification(
        context: Context,
        count: Int,
        lines: List<String>,
        messageId: String? = null,
    ): Notification {
        val title = if (count <= 1) {
            context.getString(R.string.reminder_title_one)
        } else {
            context.getString(R.string.reminder_title_many, count)
        }
        // F6:复用 summaryText 的口径(最多 MAX_SUMMARY_TOPICS 个 + 「等」),不要另写一套拼接。
        val text = summaryText(lines) ?: context.getString(R.string.reminder_text_fallback)
        val contentIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            if (messageId != null) putExtra(EXTRA_OPEN_MESSAGE_ID, messageId)
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID_REMINDER,
            contentIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return applyMiuiBadgeCount(
            NotificationCompat.Builder(context, CH_REMINDER)
            .setSmallIcon(R.drawable.ic_stat_notice)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            // 再提醒是对已有未读的重复提醒,不得再叠加角标计数。
            .setNumber(0)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(pendingIntent)
            .build(),
            0,
        )
    }

    /** 发提醒通知(出口经 [notifySafely]:权限被拒/channel 被关时不崩)。 */
    fun postReminder(context: Context, count: Int, lines: List<String>, messageId: String? = null): Boolean {
        val ok = notifySafely("post") {
            NotificationManagerCompat.from(context).notify(
                NOTIFICATION_ID_REMINDER,
                reminderNotification(context, count, lines, messageId),
            )
        } != null
        // F5:成功也要留一行 —— 权限被拒/channel 被关时 notify 是**静默 no-op**(不抛异常),
        // 只有这行日志能说明"检查器确实尝试发了"。
        NoticeLog.i("REMIND", "post id=" + NOTIFICATION_ID_REMINDER + " count=" + count + " ok=" + ok)
        return ok
    }

    /** 撤提醒通知(检查器判定"没有未读重要行"时调用;同样不抛)。 */
    fun cancelReminder(context: Context) {
        notifySafely("cancel") { NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID_REMINDER) }
    }

    /**
     * 通知出口的**统一容错**(Review Focus #5):权限被拒 / channel 被用户关闭 / 系统服务异常都**不许崩**,
     * 只留一行日志;返回 null 表示这次通知动作失败。
     */
    internal inline fun <T> notifySafely(what: String, block: () -> T): T? =
        runCatching(block).onFailure {
            NoticeLog.w("REMIND", what + " failed: " + it.javaClass.simpleName + ": " + it.message)
        }.getOrNull()

    /** 取消全部消息通知(进入前台未读清零时调用;不碰前台服务常驻通知)。 */
    @Synchronized
    fun clearMessage(context: Context) {
        if (activeMessageIds.isEmpty()) return
        val nm = NotificationManagerCompat.from(context)
        activeMessageIds.forEach { nm.cancel(it) }
        activeMessageIds.clear()
    }
}
