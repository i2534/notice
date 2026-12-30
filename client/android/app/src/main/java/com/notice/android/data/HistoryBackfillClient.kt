package com.notice.android.data

import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONArray
import org.json.JSONObject

/**
 * 历史补洞(HTTP 取页 + 响应解析 + 模型 → 实体映射)。
 *
 * Wave 3 Batch 2:从 [NoticeRepository] 顶层**原样迁出**(同包 `com.notice.android.data`),
 * 既有单测与调用点的 import / 签名 / 可见性 100% 不变:
 * - [HISTORY_WINDOW_MS] / [parseRfc3339ToMillis] / [shouldIncludeInHistory]:补洞时间窗纯函数;
 * - [HistoryMessage] / [HistoryPage]:补洞响应模型([NoticeRepository] 的 public 构造器暴露了
 *   `(String, String, String?) -> HistoryPage?` 参数类型,故两者必须保持 public);
 * - [parseExtraObject] / [parseHistoryPage] / [HistoryMessage.toEntity]:响应解析与入库映射;
 * - [fetchHistoryPageHttp]:`GET /messages?page_size=50[&before_id=cursor]`(Bearer 认证,
 *   阻塞调用,须在 IO 调度器上执行;失败返回 null)。
 */
/** 历史补洞时间窗:仅补最近 24h(server 无时间参数,客户端按历史 timestamp 判定)。 */
const val HISTORY_WINDOW_MS = 24 * 60 * 60 * 1000L


/** RFC3339 时间戳 → epoch millis;解析失败返回 null。 */
fun parseRfc3339ToMillis(s: String): Long? = try {
    java.time.OffsetDateTime.parse(s).toInstant().toEpochMilli()
} catch (e: Exception) {
    null
}

/**
 * 历史补洞 24h 时间窗判定:消息时间戳是否落在最近 [HISTORY_WINDOW_MS] 内。
 * server 无时间参数,客户端按历史 timestamp 判定:早于 `now - 24h` 的消息不补。
 */
fun shouldIncludeInHistory(ts: Long, now: Long): Boolean = ts >= now - HISTORY_WINDOW_MS


/**
 * 补洞单条消息(服务端 `/messages` 的一条)。
 *
 * 可见性(Task 3):原为 `internal`,但 [NoticeRepository] 的 **public 构造器**把
 * `(String, String, String?) -> HistoryPage?` 作为参数类型暴露 ⇒ 编译器报
 * `EXPOSED_PARAMETER_TYPE`(原文见 Task 3 报告),故提升为 public。
 */
data class HistoryMessage(
    val id: String,
    val topic: String,
    val title: String,
    val content: String,
    val timestampMs: Long,
    val client: String? = null,
    /** 载荷 extra(Task 4):服务端 /messages 逐条透传;缺键/非对象 ⇒ 空表(不是 null)。 */
    val extra: Map<String, String> = emptyMap(),
)

/** 补洞一页:[messages] 为本页消息,[nextId] 非空时表示还有下一页。可见性同 [HistoryMessage](Task 3 暴露检查)。 */
data class HistoryPage(val messages: List<HistoryMessage>, val nextId: String?)


/**
 * 把一条记录里的 extra 归一成 Map<String, String>(Task 4)。
 *
 * 口径与内核 DTO 一致(core/notice-ffi/src/dto.rs):标量取字符串、嵌套对象/数组序列化成 JSON 文本。
 * **非对象**(数字/字符串/数组/缺键)一律给空表 —— **不抛**:解析失败会让 parseHistoryPage 返回 null,
 * 一条脏记录就会丢掉**整页**(比丢一条 extra 严重得多)。
 */
internal fun parseExtraObject(o: JSONObject?): Map<String, String> {
    if (o == null) return emptyMap()
    val out = LinkedHashMap<String, String>(o.length())
    for (key in o.keys()) {
        val v = o.opt(key) ?: continue
        out[key] = v.toString()
    }
    return out
}

/** 解析 `{"success":true,"data":{"messages":[...],"has_more":..,"next_id":..}}`。 */
internal fun parseHistoryPage(body: String): HistoryPage? {
    return try {
        val root = JSONObject(body)
        if (!root.optBoolean("success", false)) return null
        val data = root.optJSONObject("data") ?: return null
        val arr = data.optJSONArray("messages") ?: JSONArray()
        val msgs = (0 until arr.length()).mapNotNull { i ->
            val o = arr.getJSONObject(i)
            val ts = parseRfc3339ToMillis(o.optString("timestamp")) ?: return@mapNotNull null
            HistoryMessage(
                id = o.optString("id"),
                topic = o.optString("topic"),
                title = o.optString("title"),
                content = o.optString("content"),
                timestampMs = ts,
                // R10b:老记录没有该键 ⇒ optString 得 "";空串一律归一成 null,
                // 免得详情页出现「来源 」这种半截文案(MessageDetailView 只对 null/空串兜底成 "-",
                // 但归一成 null 语义更干净)。
                // ⚠ 只管「缺键」:org.json 的 optString 对**显式 null** 会返回字符串 "null"
                //   (JSONObject$1.toString() 返回字面量 "null"),届时会显示「来源 null」。
                //   当前不可达 —— 服务端是 Go string + omitempty,不会发出该键。
                client = o.optString("client").takeIf { it.isNotBlank() },
                extra = parseExtraObject(o.optJSONObject("extra")),
            )
        }
        val nextId = if (data.optBoolean("has_more", false)) {
            data.optString("next_id").takeIf { it.isNotBlank() }
        } else {
            null
        }
        HistoryPage(messages = msgs, nextId = nextId)
    } catch (e: Exception) {
        null
    }
}

/**
 * 补洞消息入库映射:[client] 原样透传(R10b 落库半边),补洞入库的一律非本机发出。
 *
 * nowMs 是"入库时刻"墙钟(Task 4):**顶层函数拿不到仓库构造器上的时钟接缝**,故显式传参;
 * 默认值让直接调用(单测/老调用点)零改动,生产调用点必须传注入时钟。
 */
internal fun HistoryMessage.toEntity(
    fp: String,
    storageId: String? = null,
    nowMs: Long = System.currentTimeMillis(),
) = NoticeMessageEntity(
    id = storageId ?: id,
    topic = topic,
    title = title,
    content = content,
    timestamp = timestampMs,
    client = client,
    isOutgoing = false,
    fingerprint = fp,
    priority = priorityOf(extra)?.name?.lowercase(),
    firstUnreadAtMs = nowMs,
)


/**
 * 拉取补洞一页(Task 3 从 [NoticeRepository] 的 private `fetchPage` **原样上提**为顶层)。
 * HTTP GET `/messages?page_size=50[&before_id=cursor]`,Bearer token 认证。
 * 网络/解析失败返回 null。**阻塞调用**,须在 IO 调度器上执行。
 *
 * 注:`PAGE_SIZE`/`HTTP_TIMEOUT_MS` 是 [NoticeRepository] 伴生对象常量(非顶层),
 * 故此处以 `NoticeRepository.` 限定;实现语义与原 private 版本逐字一致。
 */
internal fun fetchHistoryPageHttp(baseUrl: String, token: String, cursor: String?): HistoryPage? {
    val url = buildString {
        append(baseUrl).append("/messages?page_size=").append(NoticeRepository.PAGE_SIZE)
        cursor?.let { append("&before_id=").append(it) }
    }
    val conn = URL(url).openConnection() as HttpURLConnection
    return try {
        conn.requestMethod = "GET"
        conn.setRequestProperty("Authorization", "Bearer $token")
        conn.connectTimeout = NoticeRepository.HTTP_TIMEOUT_MS
        conn.readTimeout = NoticeRepository.HTTP_TIMEOUT_MS
        if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
        val body = conn.inputStream.bufferedReader().use { it.readText() }
        parseHistoryPage(body)
    } catch (e: Exception) {
        null
    } finally {
        conn.disconnect()
    }
}

