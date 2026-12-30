package com.notice.android.data

import android.content.Context
import com.notice.android.util.NoticeLog

/**
 * Notice 客户端连接/通知配置。
 *
 * 字段含义:
 * - [brokerUrl]   MQTT broker 端点,带白名单 scheme(tcp/tls/ws/wss),如 `tcp://127.0.0.1:9091`
 * - [httpUrl]     HTTP 基址(webhook/历史补洞/资源补全),http 或 https,如 `https://9e6.myds.me:7777`
 * - [token]       broker 认证 token
 * - [subscribeTopic]  订阅过滤器(默认 notice/#)
 * - [autoConnect]  是否开机/启动后自动连接
 */
data class NoticeConfig(
    val brokerUrl: String,
    val httpUrl: String,
    val token: String,
    val subscribeTopic: String,
    val autoConnect: Boolean = false,
)

/**
 * 用 SharedPreferences 持久化 [NoticeConfig]。
 *
 * token 不再以明文落盘:经 [cipher] 加密后存于 token_enc(默认 [KeystoreConfigCipher] =
 * AndroidKeyStore AES-256-GCM);旧 token 明文键在首次 [load] 时自动迁移为密文并删除。
 * 单测通过构造器注入 [FakeConfigCipher](Robolectric 无 AndroidKeyStore)。
 *
 * 失败策略:[save] 加密失败**直接抛异常,绝不降级写明文**;调用点自行容错(见 MainActivity.saveConnection)。
 */
class NoticeConfigStore(
    context: Context,
    private val cipher: ConfigCipher = KeystoreConfigCipher(),
) {
    private val prefs = context.getSharedPreferences("notice_cfg", Context.MODE_PRIVATE)

    /**
     * 是否已由用户配置过:新键 `brokerUrl` **或**旧键 `host` 任一存在即算已配置
     * (升级安装可能只有旧键,只读迁移后仍要主动拨号;否则永远不连接)。
     * 全新安装两个键都没有 → 宿主层据此**不主动拨号**(见 NoticeService.connectIfConfigured)。
     */
    fun hasUserConfig(): Boolean = prefs.contains("brokerUrl") || prefs.contains("host")

    /** 旧键(host/port)→ `tcp://host:port`;host 缺失返回空串(视为未配置)。 */
    private fun migratedBrokerUrl(): String {
        val host = prefs.getString("host", null) ?: return ""
        return "tcp://" + host + ":" + prefs.getInt("port", 9091)
    }

    /** 旧键(host/httpPort)→ `http://host:httpPort`;host 缺失返回空串。 */
    private fun migratedHttpUrl(): String {
        val host = prefs.getString("host", null) ?: return ""
        return "http://" + host + ":" + prefs.getInt("httpPort", 9090)
    }

    /**
     * 读取当前配置。
     *
     * 迁移(spec §4.3):新键缺失时**在内存里**从旧键(host/port/httpPort)推导,**不落盘** ——
     * 落盘由下次 [save] 完成,旧键永不删除。
     * 非法/损坏值降级为**空串**(= 未配置),绝不抛;预填默认值只在 UI 层。
     */
    fun load(): NoticeConfig {
        val rawBroker = prefs.getString("brokerUrl", null) ?: migratedBrokerUrl()
        val rawHttp = prefs.getString("httpUrl", null) ?: migratedHttpUrl()
        val broker = if (BrokerEndpoint.parse(rawBroker) != null) rawBroker else ""
        val http = if (HttpEndpoint.parse(rawHttp) != null) rawHttp else ""
        return NoticeConfig(
            brokerUrl = broker,
            httpUrl = http,
            token = loadToken(),
            subscribeTopic = prefs.getString("subscribeTopic", "notice/#")!!,
            autoConnect = loadAutoConnect(),
        )
    }

    /**
     * 写入配置:先按 [BrokerEndpoint]/[HttpEndpoint] 校验,非法直接抛 [IllegalArgumentException]
     * (不用 `!!` 抛 NPE);合法则写新键 + 旧键镜像(host/port/httpPort,回滚兼容),旧键永不删除。
     */
    fun save(c: NoticeConfig) {
        val b = BrokerEndpoint.parse(c.brokerUrl)
            ?: throw IllegalArgumentException("Broker 地址非法: " + c.brokerUrl)
        val h = HttpEndpoint.parse(c.httpUrl)
            ?: throw IllegalArgumentException("HTTP 地址非法: " + c.httpUrl)
        prefs.edit()
            .putString("brokerUrl", c.brokerUrl)
            .putString("httpUrl", c.httpUrl)
            .putString("host", b.host)            // 旧键镜像(回滚兼容);旧键永不删除
            .putInt("port", b.port)
            .putInt("httpPort", h.port)
            .putString("token_enc", cipher.encrypt(c.token))
            .remove("token")                      // 明文 key 彻底退场
            .putString("subscribeTopic", c.subscribeTopic)
            .putBoolean("autoConnect", c.autoConnect)
            .apply()
    }

    /** 密文优先;读到旧明文则**迁移**为密文并删除明文;密文损坏/Keystore 异常 → 回落默认值并告警。 */
    private fun loadToken(): String {
        prefs.getString("token_enc", null)?.let { blob ->
            // 防御混合状态(历史迁移中断):密文已存在时明文键不应再留存,否则下次迁移会把它写回来。
            if (prefs.contains("token")) prefs.edit().remove("token").apply()
            // 非局部返回:decrypt 成功时直接从 loadToken 返回(不进下面的旧明文分支)。
            runCatching { return cipher.decrypt(blob) }
                .onFailure { NoticeLog.w("CFG", "token 解密失败,回落默认值: " + it.javaClass.simpleName) }
            return DEFAULT_TOKEN
        }
        val legacy = prefs.getString("token", null)
        if (legacy != null) {
            val encrypted = runCatching { cipher.encrypt(legacy) }.getOrNull()
            if (encrypted != null) {
                prefs.edit().putString("token_enc", encrypted).remove("token").apply()
            } else {
                // 迁移失败不能无声:明文会留在盘上(正是本改造要消除的状态),告警并保留待下次 load 重试。
                NoticeLog.w("CFG", "token 迁移加密失败,保留明文待下次重试")
            }
            return legacy
        }
        return DEFAULT_TOKEN
    }

    // ---- UI 偏好(Task 8):组织方式 / 主题;默认 "conv" / "system",与 spec §9 一致 ----

    fun loadOrganize(): String = prefs.getString("organize", "conv")!!
    fun saveOrganize(v: String) { prefs.edit().putString("organize", v).apply() }

    fun loadTheme(): String = prefs.getString("theme", "system")!!
    fun saveTheme(v: String) { prefs.edit().putString("theme", v).apply() }

    /**
     * G6 消息通知开关(应用内偏好, 默认 true)。
     * 语义:只抑制**消息通知**的发射, 不影响未读计数、也不影响前台服务常驻通知。
     * 不删除/重建系统 channel —— 那会被系统设置覆盖且难以回滚。
     */
    fun loadNotifyEnabled(): Boolean = prefs.getBoolean("notifyEnabled", true)
    fun saveNotifyEnabled(v: Boolean) { prefs.edit().putBoolean("notifyEnabled", v).apply() }

    /**
     * 开机自动连接(默认关)。
     * 语义:只决定 [com.notice.android.receiver.BootReceiver] 收到 BOOT_COMPLETED 后是否拉起前台服务;
     * 不影响"手动打开 App 时按已存配置连接"。与 [load] 共用同一 prefs 键 autoConnect。
     */
    fun loadAutoConnect(): Boolean = prefs.getBoolean("autoConnect", false)
    fun saveAutoConnect(v: Boolean) { prefs.edit().putBoolean("autoConnect", v).apply() }

    /**
     * R12 F7 精确闹钟引导是否**已经提示过**(默认 false)。
     *
     * 语义:未授予「闹钟与提醒」权限时只在**首次**提示一次(Toast + 跳系统授权页)——
     * [com.notice.android.MainActivity] 没有 `android:configChanges`(旋转/主题重建会重跑 `onCreate`),
     * 且 Android 14+ 默认不授予 SCHEDULE_EXACT_ALARM;若每次 `onCreate` 都提示+跳页,
     * 用户每次冷启/旋转都会被踢出 App。用户后来授权与否都不改写本标记(只记"提示过",不记"授权过")。
     */
    fun loadExactAlarmPromptedOnce(): Boolean = prefs.getBoolean("exactAlarmPromptedOnce", false)
    fun saveExactAlarmPromptedOnce(v: Boolean) { prefs.edit().putBoolean("exactAlarmPromptedOnce", v).apply() }

    companion object { const val DEFAULT_TOKEN = "notice123" }
}
