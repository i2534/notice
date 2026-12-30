package com.notice.android.data

import com.notice.android.ffi.ConnectionState
import com.notice.android.ffi.NoticeClientInterface
import com.notice.android.ffi.NoticeEventListener
import com.notice.android.ffi.DisposeBag
import com.notice.android.ffi.NoHandle

/**
 * 测试替身:不起 MQTT、不触达 native 的内核客户端。
 *
 * 有了它, [NoticeRepository] 可以在纯 JVM(Robolectric)里被构造 —— 这正是
 * `client` 参数类型放宽到 [NoticeClientInterface] 的目的。
 */
class NoopKernelClient : NoticeClientInterface {
    var connectCalls = 0
        private set
    var publishCalls = 0
        private set

    /** 最近一次 connect/connectWith 记录的传输(便于断言宿主选对了传输)。 */
    var lastTransport: String? = null
        private set

    /** 最近一次 connect/connectWith 记录的 host。 */
    var lastHost: String? = null
        private set

    /** 最近一次 connect/connectWith 记录的端口(断言传输解析出的默认/显式端口)。 */
    var lastPort: UShort? = null
        private set

    /** 最近一次 connectWith 收到的 caPem(debug 构建下应来自 E2eTrustRoot.pem)。 */
    var lastCaPem: String? = null
        private set

    override suspend fun connect(host: String, port: UShort, token: String, subscribeTopic: String) {
        connectCalls++
        lastTransport = "tcp"
        lastHost = host
        lastPort = port
        lastCaPem = null
    }

    override suspend fun connectWith(
        transport: String,
        host: String,
        port: UShort,
        token: String,
        subscribeTopic: String,
        caPem: String?,
    ) {
        connectCalls++
        lastTransport = transport
        lastHost = host
        lastPort = port
        lastCaPem = caPem
    }

    override suspend fun disconnect() {}

    override suspend fun forceReconnect() {}

    override suspend fun probeAlive(): Boolean = true

    override suspend fun publish(topic: String, content: String) { publishCalls++ }

    // 用 uniffi 生成的「假对象」构造器:真实 DisposeBag() 会走 JNA 调 Rust,JVM 单测无 jnidispatch
    // 原生库会抛 UnsatisfiedLinkError;NoHandle 版 handle=0/无 cleanable,dispose() 安全空转。
    override fun registerNoticeListener(handler: NoticeEventListener): DisposeBag = DisposeBag(NoHandle)

    fun registerNoticeListenerInto(handler: NoticeEventListener, bag: DisposeBag): DisposeBag = bag

    override fun state(): ConnectionState = ConnectionState.DISCONNECTED

    override fun unregisterAllNoticeListener() {}
}
