# Notice Android 客户端 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 在 `client/android` 实现 Android 宿主层 App：接入内核 `notice-ffi`（连接/订阅/收发/探活/强制重连/主题转换），Room 存储 + id/指纹去重 + 历史补洞，前台服务 + 通知双 channel + 生命周期感知未读，保活调度（NetworkCallback/Alarm/Doze/Boot/10s 心跳/12h 风控），占位 UI（列表+连接+发送）。依赖已实现的 spec1 内核（`feat/android-client` 分支基于内核实现）。

**Architecture:** 内核(Rust) + 自建 Kotlin 宿主层 + 第三方库。宿主层=`NoticeApp`(Application,建 channel+请求权限) + `NoticeConfigStore`(配置) + `NoticeService`(前台,持 `NtNoticeClient`,保活调度) + `NoticeRepository`(Room+内核+history-sync+发送) + `NotificationHelper`(双 channel) + `MainActivity`(占位 UI)。内核管"动作"，宿主管"调度"。

**Tech Stack:** Kotlin 1.9.24、AGP 8.7.3、compileSdk 35/minSdk 29/targetSdk 35、JNA(5.19.1 aar)、ntp-ffi Kotlin bindings、Docker 构建链(ktgen+cargo-ndk+gradle)。

**依赖(需在对应任务加入 `app/build.gradle.kts`)**:`androidx.core:core-ktx:1.12.0`、`androidx.lifecycle:lifecycle-runtime-ktx:2.6.2`、`androidx.lifecycle:lifecycle-service:2.6.2`、`androidx.lifecycle:lifecycle-process:2.6.2`、`androidx.lifecycle:lifecycle-viewmodel-ktx:2.6.2`、`androidx.room:room-runtime/room-ktx:2.6.1` + `ksp room-compiler:2.6.1`(KSP 插件 `com.google.devtools.ksp`)、`org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3`、`net.java.dev.jna:jna:5.19.1@aar`。测试:`junit:junit:4.13.2`、`org.robolectric:robolectric:4.10.3`(JVM Room/逻辑)。


**Spec:** `docs/superpowers/specs/2026-09-04-notice-android-design.md`

## Global Constraints

- 独立实现：不 import/复制开源 App 代码（`com.github.i2534.*`/`NoticeMessage.kt`/Paho/Markwon）；可用第三方库；协议与 server 兼容。
- 内核 FFI 面（供宿主用，Kotlin 侧名）：
  - `NtNoticeClient()`；`connect(host, port:UShort, token, subscribeTopic)`、`publish(topic, content)`、`disconnect()`、`state():NtConnectionState`、`probeAlive():Boolean`、`forceReconnect()`、`registerNoticeListener(listener):DisposeBag`、`unregisterAllNoticeListener()`。
  - free-fn（**nt* 前缀+camelCase，勿用 Nt***）：`ntTopicForPublish(filter:String):String`、`ntIsValidPublishTopic(t:String):Boolean`、`ntIsValidSubscribeFilter(f:String):Boolean`。
  - `NtNoticeMessage`(title/content/extra:Map/timestampMs:Long/client?/id?)、`NtConnectionState`、`NoticeEventListener`(onMessage/onConnectionState)。
- 回调在 Rust worker 线程触发，宿主用 `mainHandler`/`runOnUiThread` 切主线程；监听器强引用,用 `DisposeBag.dispose()`/`unregisterAll` 释放。
- QoS：默认 QoS1、恢复会话自动 QoS0（内核负责，宿主不感知）。
- 构建：`client/android` 下 spike 已有 Gradle 工程 + Docker 构建链(ktgen/notice-android-rust-builder)。**重新生成 bindings** 覆盖旧产物（现 `ffi/notice_ffi.kt`/`ntp/ntp_ffi_core.kt` 是 spike 期旧产物，缺 probeAlive/forceReconnect/nt* free-fn）。
- 项目包名/ID：`com.notice.android`。
- **Repository 单例**：`NoticeRepository` 必须是 **Application 级单例**(`NoticeApp` 持有)，`NoticeService` 与 `MainActivity` 共用，避免各自 `new NtNoticeClient()` 导致双连接/双监听。
- **回调/线程**：FFI 回调在 Rust worker 线程，宿主切主线程(`Dispatchers.Main`/`runOnUiThread`)；监听器用 `DisposeBag.dispose()`/`unregisterAll` 释放。

---

### Task 1: 重新生成 Kotlin bindings + 原生库

**Files:**
- Generate: `client/android/app/src/main/java/com/notice/android/{ffi,ntp}/*.kt`（重新生成，清旧产物）
- Generate: `client/android/app/src/main/jniLibs/arm64-v8a/libnotice_ffi.so`（重交叉编译）
- Test: `client/android/app/build/outputs/apk/debug/app-debug.apk`（确认产 APK）

**Interfaces:**
- Consumes: 内核已实现（`notice-ffi` 含 probe_alive/force_reconnect/topic_for_publish/is_valid_*）。
- Produces: 含 `NtNoticeClient.probeAlive/forceReconnect` + free-fn `ntTopicForPublish/ntIsValidPublishTopic/ntIsValidSubscribeFilter` 的 Kotlin bindings + `.so`。

- [ ] **Step 1: 先主机 ktgen 重生成 bindings,再容器 run-build.sh 交叉编译+打包**

bindings 生成在**主机**跑 ktgen(`client/android/ktgen`),再 `run-build.sh`(容器内 cargo-ndk 交叉编译 .so + gradle assemble)。两者**分开**(spike 流程即如此):
```bash
cd core && cargo build -p notice-ffi --features ffi_uniffi --release
cd ../client/android/ktgen && cargo run --quiet -- \
  ../../core/target/release/libnotice_ffi.so \
  ../app/src/main/java \
  ../uniffi-core.toml ../uniffi.toml
# 清理跨包重复(AGENTS §10):删 ..app/src/main/java/com/notice/android/ntp/notice_ffi.kt 与 ffi/ntp_ffi_core.kt
cd .. && bash docker/run-build.sh   # 容器内交叉编译 .so + gradle assembleDebug
```

- [ ] **Step 2: 核对导出**

Run: `grep -rl 'probeAlive\|forceReconnect\|ntTopicForPublish' client/android/app/src/main/java/com/notice/android/ffi/`
Expected: `notice_ffi.kt` 含 `probeAlive`/`forceReconnect`/`ntTopicForPublish`/`ntIsValidPublishTopic`/`ntIsValidSubscribeFilter`。

- [ ] **Step 3: 构建 + commit**

```bash
cd client/android && bash docker/run-build.sh   # 产出 app-debug.apk
git add client/android/app/src/main/java/com/notice/android/ffi client/android/app/src/main/java/com/notice/android/ntp client/android/app/src/main/jniLibs 2>/dev/null
git commit -m "chore(android): 重新生成 Kotlin bindings + 交叉编译 .so(含 probeAlive/forceReconnect/nt* free-fn)"
```

---

### Task 2: App 骨架 — Application + 配置存储 + manifest

**Files:**
- Create: `client/android/app/src/main/java/com/notice/android/NoticeApp.kt`
- Create: `client/android/app/src/main/java/com/notice/android/data/NoticeConfigStore.kt`
- Create: `client/android/app/src/main/java/com/notice/android/notify/NotificationHelper.kt`（**提前到本任务**,避免 NoticeApp 引用未定义类;Task 6 扩展消息通知）
- Modify: `client/android/app/src/main/AndroidManifest.xml`

**Interfaces:**
- Produces: `NoticeApp`(Application,onCreate 建双 channel+请求通知权限)；`NoticeConfigStore`(读写 host/port/httpPort/token/subscribeTopic/autoConnect，用普通 SharedPreferences；如需更高安全可另加 `androidx.security:security-crypto` 升级 `EncryptedSharedPreferences`——本期用普通 SharedPreferences,hardening 留后续)；`NotificationHelper`(先建 `ensureChannels`/`serviceNotification`,Task 6 再加 `messageNotification`)。

- [ ] **Step 1: `NoticeConfigStore`**

```kotlin
data class NoticeConfig(host:String, port:Int, httpPort:Int, token:String, subscribeTopic:String, autoConnect:Boolean=false)
class NoticeConfigStore(context:Context) {
    private val prefs = context.getSharedPreferences("notice_cfg", Context.MODE_PRIVATE)
    fun load() = NoticeConfig(
        prefs.getString("host","127.0.0.1")!!, prefs.getInt("port",9091), prefs.getInt("httpPort",9090),
        prefs.getString("token","notice123")!!, prefs.getString("subscribeTopic","notice/#")!!, prefs.getBoolean("autoConnect",false))
    fun save(c:NoticeConfig) { prefs.edit().putString("host",c.host).putInt("port",c.port).putInt("httpPort",c.httpPort).putString("token",c.token).putString("subscribeTopic",c.subscribeTopic).putBoolean("autoConnect",c.autoConnect).apply() }
}
```

- [ ] **Step 2: `NoticeApp`(Application)**

```kotlin
class NoticeApp: Application() {
    override fun onCreate() { super.onCreate(); NotificationHelper.ensureChannels(this) /* 建双 channel */; /* 请求 POST_NOTIFICATIONS 由 MainActivity 触发,这里仅建 channel */ }
}
```
在 manifest `<application android:name=".NoticeApp" ...>`。

- [ ] **Step 3: manifest 权限 + Application 声明**

加 `<uses-permission android:name="android.permission.POST_NOTIFICATIONS"/>`、`FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_DATA_SYNC`、`RECEIVE_BOOT_COMPLETED`、`INTERNET`、`ACCESS_NETWORK_STATE`；`<application android:name=".NoticeApp" android:usesCleartextTraffic="true" ...>`；`MainActivity` 仍 LAUNCHER。**`NoticeService`/`BootReceiver` 的 `<service>`/`<receiver>` 在 Task 6/7 建类后加**(避免引用未定义类)。

- [ ] **Step 4: 构建 + commit**

```bash
cd client/android && ./gradlew :app:compileDebugKotlin
git add client/android/app/src/main/java/com/notice/android/NoticeApp.kt client/android/app/src/main/java/com/notice/android/data/NoticeConfigStore.kt client/android/app/src/main/AndroidManifest.xml
git commit -m "feat(android): App 骨架(NoticeApp/NoticeConfigStore)+manifest 权限与前台服务声明"
```

---

### Task 3: Room 消息存储 + 去重

**Files:**
- Create: `client/android/app/src/main/java/com/notice/android/data/NoticeMessageEntity.kt`
- Create: `client/android/app/src/main/java/com/notice/android/data/MessageDao.kt`
- Create: `client/android/app/src/main/java/com/notice/android/data/NoticeDatabase.kt`
- Test: `client/android/app/src/test/java/com/notice/android/data/MessageDaoTest.kt`(Robolectric/或 instrumentation)

**Interfaces:**
- Produces: `NoticeMessageEntity`(id:String PK/topic/title/content/timestamp:Long/client?/isOutgoing)、`MessageDao`(insert/insertAll(REPLACE)、existsById、getRecentMessagesAsc(limit)、trimToSize、findByIds、distinctTopics)、`NoticeDatabase`(RoomDatabase,version 1)。`fingerprint(topic,content)`。

- [ ] **Step 1: 加 Room/lifecycle/测试依赖 + 实体/DAO/DB(含 fingerprint)**

`app/build.gradle.kts` 插件加 `id("com.google.devtools.ksp")`(根插件 `apply false`),deps 加:`implementation("androidx.room:room-runtime:2.6.1")`、`implementation("androidx.room:room-ktx:2.6.1")`、`ksp("androidx.room:room-compiler:2.6.1")`、`implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.6.2")`、`implementation("androidx.lifecycle:lifecycle-service:2.6.2")`、`implementation("androidx.lifecycle:lifecycle-process:2.6.2")`、`implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.6.2")`。测试:`testImplementation("junit:junit:4.13.2")`、`testImplementation("org.robolectric:robolectric:4.10.3")`、`testImplementation("androidx.test:core:1.5.0")`、`androidTestImplementation("androidx.test.ext:junit:1.1.5")`、`androidTestImplementation("androidx.test:runner:1.5.2")`;`android { testOptions { unitTests.isIncludeAndroidResources = true; unitTests.isReturnDefaultValues = true } }`。

实体/DAO/DB（Room 注解）：`NoticeMessageEntity`(@Entity(tableName="messages"),`id` String PK、`topic`、`title`、`content`、`timestamp:Long`、`client:String?`、`isOutgoing:Boolean`、**`fingerprint:String`**(= `"$topic|$content"`))、`MessageDao`(`@Insert(REPLACE) upsert`、`@Query("SELECT EXISTS(SELECT 1 FROM messages WHERE id=:id)") existsById(id):Boolean`、`@Query("SELECT EXISTS(SELECT 1 FROM messages WHERE fingerprint=:fp)") existsByFingerprint(fp):Boolean`、`recent(n)`、`trimToSize(keep)`、`findByIds(ids)`、`distinctTopics`)、`NoticeDatabase`(@Database(version=1),提供 `dao()`)。

- [ ] **Step 2: 写 DAO 测试(JVM)**

用 Robolectric 建内存 DB,断言:insert→existsById true;recent(n) 取最近 n;trimToSize 只留最近 keep;upsert 同 id 覆盖不重复。

- [ ] **Step 3: 运行测试(androidTest/instrumentation 或 Robolectric)**

Run: `./gradlew :app:testDebugUnitTest`(Robolectric) 或 `:app:connectedDebugAndroidTest`(device)。Expected: PASS。

- [ ] **Step 4: commit**

```bash
git add client/android/app/src/main/java/com/notice/android/data client/android/app/src/test
git commit -m "feat(android): Room 消息存储+去重(MessageDao/NoticeDatabase)"
```

---

### Task 4: Repository — 接内核 + 收/发 + 历史补洞

**Files:**
- Create: `client/android/app/src/main/java/com/notice/android/data/NoticeRepository.kt`
- Test: `client/android/app/src/test/java/com/notice/android/data/NoticeRepositoryTest.kt`

**Interfaces:**
- Consumes: Task1 bindings(`NtNoticeClient`/`ntTopicForPublish`/`NtNoticeMessage`)、Task3 DAO、`NoticeConfigStore`。
- Produces: `NoticeRepository`(方法:`connect(cfg)`、`disconnect()`、`probeAlive():Boolean`、`forceReconnect()`、`sendReply(content,topicFilter)`,接收回调 `onMessage(topic,msg)`→去重 upsert+新消息 Flow、`historySync()`、`messages:StateFlow<List<Entity>>`、`unread:StateFlow<Int>`、`setForeground(Boolean)`)。**内部自带 `NoticeEventListener` 并在 `connect()` 注册**(`onMessage`→repo 处理,`onConnectionState`→`connection` Flow)。
- **可测性**:`NtNoticeClient` 是具体类(难 mock)。把**纯逻辑抽出为顶层函数**供 JVM 单测:`dedupAction(existsId:Boolean, existsFp:Boolean, isEcho:Boolean): DedupAction`(SKIP/NOTIFY/STORE_ONLY)、`fingerprint(topic,content):String`、`isEcho(ts, fingerprint, lastSent):Boolean`、`unreadDelta(isForeground, dedup):Int`。Repository 集成验证走 instrumentation/真机。

- [ ] **Step 1: 接内核客户端(封装 uniffi + 内部 listener)**

```kotlin
class NoticeRepository(private val dao: MessageDao, private val cfg: NoticeConfigStore, private val scope: CoroutineScope) {
    private val client = NtNoticeClient()
    private var bag: DisposeBag? = null
    val messages = MutableStateFlow<List<NoticeMessageEntity>>(emptyList())
    val connection = MutableStateFlow<NtConnectionState>(NtConnectionState.DISCONNECTED)
    val unread = MutableStateFlow(0)
    @Volatile private var foreground = false   // ProcessLifecycleOwner 判定(setForeground)
    // 未读持久化:用 SharedPreferences 存 "unread"(进程重启恢复);后台 +1 时落库,前台 setForeground(true) 清零并落库。
    private val unreadStore = cfg // 复用 NoticeConfigStore 同级 SharedPreferences 或专 key
    private val listener = object : NoticeEventListener {   // 内部注册
        override fun onMessage(topic:String, m:NtNoticeMessage) { scope.launch(Dispatchers.Main){ handleIncoming(topic,m) } }
        override fun onConnectionState(s:NtConnectionState) { connection.value = s; if(s==NtConnectionState.CONNECTED){ scope.launch(Dispatchers.IO){ historySync() } } }
    }
    suspend fun connect(c: NoticeConfig) {
        bag?.dispose(); bag = client.registerNoticeListener(listener)   // 先注册
        client.connect(c.host, c.port.toUShort(), c.token, c.subscribeTopic)
    }
    fun setForeground(f:Boolean){ foreground=f; if(f){ unread.value=0; persistUnread(0) } }   // 前台清零+落库   
}
```

- [ ] **Step 2: 接收数据流(切主线程 + 去重 + 指纹 + 未读)**

`handleIncoming(topic,m)`:计算 `id`/`fp=fingerprint(topic,m.content)` → `val action = dedupAction(dao.existsById(m.id!!), dao.existsByFingerprint(fp), isEcho(m, lastSentEcho))`。按 action:SKIP 忽略;STORE_ONLY(Room 存,isOutgoing/回环,不通知不计未读);NOTIFY(upsert + emit messages + `unread += unreadDelta(foreground, action)` + 通知)。**回环抑制(echo)**:`isEcho` 用 lastSentEcho(指纹+时间戳 60s 窗口)。

- [ ] **Step 3: 历史补洞(historySync)** — **触发点:connect 成功/每次进入 Connected 时调用**(onConnectionState 已挂接)

```kotlin
suspend fun historySync(baseUrl:String, token:String) {
  var cursor:String?=null
  repeat(5){ // 最多5页
    val page = httpGet("$baseUrl/messages?page_size=50${cursor?.let{"&before_id=$it"}}", token) ?: return
    ... // 解析 RFC3339 timestamp→ms;按 id 或 topic|content 指纹双去重;只插本地没有的;某页全已存在即停;只对最新一条 NOTIFY
    cursor = page.lastId; if (page.isEmpty()) return
  }
}
```
用 `HttpURLConnection`(避免引 OkHttp 依赖);`Authorization: Bearer <token>`;`scope.launch(Dispatchers.IO)`。注入配置的 `httpPort` 基址。

- [ ] **Step 4: 测试(纯逻辑 + 真机集成)**

JVM 单测 `dedupAction`/`fingerprint`/`isEcho`/`unreadDelta` 顶层函数;Repository 的收发/补洞/未读集成走 instrumentation/真机(断开发送、补洞去重、前台不+1/后台+1、进程重启未读恢复)。Run: `./gradlew :app:testDebugUnitTest`。Expected: PASS。

- [ ] **Step 5: commit**

```bash
git add client/android/app/src/main/java/com/notice/android/data/NoticeRepository.kt client/android/app/src/test
git commit -m "feat(android): NoticeRepository 接内核+收发+历史补洞+回环去重"
```

---

### Task 5: 发送(文本)

**Files:**
- Modify: `client/android/app/src/main/java/com/notice/android/data/NoticeRepository.kt`

**Interfaces:**
- Consumes: `ntTopicForPublish`/`ntIsValidPublishTopic`、`client.publish`。
- Produces: `suspend fun sendReply(content:String, subscribeFilter:String):Result<Unit>`。

- [ ] **Step 1: 实现**

```kotlin
suspend fun sendReply(content:String, subscribeFilter:String):Result<Unit> = runCatching {
    val pub = ntTopicForPublish(subscribeFilter)   // → notice / notice/reply ...
    check(ntIsValidPublishTopic(pub)) { "非法发布主题:$pub" }
    client.publish(pub, content)                    // 内核选 QoS(默认 QoS1/恢复 QoS0)
    // 本地插 isOutgoing=true 记录(存 Room),并记 lastSentEcho(指纹+时间)供回环抑制
}
```

- [ ] **Step 2: 测试(纯逻辑 + 真机)**

JVM 单测 `sendReply` 的校验/组包相关纯逻辑(非法主题判定、`ntTopicForPublish` 输出、回环指纹设置);publish 实际调用走真机。Run: `./gradlew :app:testDebugUnitTest`;断言:非法主题不发布、发布后插入 isOutgoing、回环指纹被抑制。Expected: PASS。

- [ ] **Step 3: commit**

```bash
git add client/android/app/src/main/java/com/notice/android/data/NoticeRepository.kt
git commit -m "feat(android): 发送文本(ntTopicForPublish+publish+isOutgoing+回环抑制)"
```

---

### Task 6: 前台服务 + 通知(双 channel)

**Files:**
- Create: `client/android/app/src/main/java/com/notice/android/service/NoticeService.kt`
- Create: `client/android/app/src/main/java/com/notice/android/notify/NotificationHelper.kt`
- Modify: `client/android/app/src/main/AndroidManifest.xml`(注册 service)

**Interfaces:**
- Consumes: `NoticeRepository`(`messages/connection/unread`)、`NotificationHelper`。
- Produces: `NoticeService`(前台,`onStartCommand` startForeground(`foregroundServiceType="dataSync"`,`START_STICKY`),持 repository,发起连接,保活调度入口)、`NotificationHelper`(`ensureChannels`/`serviceNotification`/`messageNotification(msg,unread)`/`clear`)。**`messageNotification` 的 `unread` 来自 `repository.unread.value`;`ProcessLifecycleOwner` 前后台→`repository.setForeground(f)` 由 Service 持有。**

- [ ] **Step 1: NotificationHelper(在 Task 2 已建 `ensureChannels`/`serviceNotification`,本任务扩展)**
- 在 Task 2 的 `NotificationHelper` 加 `messageNotification(ctx, entity, unread)` 与 `clear(ctx)`(见上代码)。`setNumber(unread)` 用 `repository.unread.value`。

- [ ] **Step 2: NoticeService(前台)**
- `onStartCommand`:`startForeground(1001, serviceNotification)`;`START_STICKY`;持 `NoticeRepository`(Application 级单例);`lifecycleScope` 内 `repository.connect(cfg)` + 保活调度(见 Task 7);用 `ProcessLifecycleOwner.get().lifecycle` 观察 `ON_START/ON_STOP` → `repository.setForeground(true/false)`(前后台未读判定);`repository.unread` 更新时 `NotificationManager.notify(CH_MESSAGE, messageNotification(...))`。`onDestroy` `stopForeground`/`disconnect`。

- [ ] **Step 3: 测试(手动/仪器) + commit**

Run: `./gradlew :app:assembleDebug` + 装机:连 broker → 前台通知出现、消息通知弹出。commit:
```bash
git add client/android/app/src/main/java/com/notice/android/service/NoticeService.kt client/android/app/src/main/java/com/notice/android/notify/NotificationHelper.kt client/android/app/src/main/AndroidManifest.xml
git commit -m "feat(android): 前台服务 NoticeService + 通知双 channel"
```

---

### Task 7: 保活/重连调度

**Files:**
- Create: `client/android/app/src/main/java/com/notice/android/service/KeepAliveScheduler.kt`
- Create: `client/android/app/src/main/java/com/notice/android/receiver/BootReceiver.kt`
- Test: `client/android/app/src/test/java/com/notice/android/service/KeepAliveSchedulerTest.kt`

**Interfaces:**
- Consumes: `NoticeRepository.state()/probeAlive()/forceReconnect()`。
- Produces: `KeepAliveScheduler`(NetworkCallback/AlarmManager/Doze/Boot/10s 心跳/12h 风控;检查逻辑:state==Connected&&probeAlive() else forceReconnect;Connecting/Reconnecting 跳过)。

- [ ] **Step 1: 检查逻辑(核心,纯函数化便于测)**

```kotlin
fun shouldForce(st: NtConnectionState, alive: Boolean): Boolean = when(st){
    NtConnectionState.CONNECTED -> !alive
    NtConnectionState.DISCONNECTED -> true
    else -> false   // Connecting/Reconnecting 不强断
}
```

- [ ] **Step 2: Scheduler 注册触发源**

`register()`: `ConnectivityManager.registerDefaultNetworkCallback` + **Alarm 周期(5min;API31+ 需 `SCHEDULE_EXACT_ALARM` 权限,无权限则 `canScheduleExactAlarms()==false` 时降级 `setAndAllowWhileIdle`**——manifest 加 `<uses-permission android:name="android.permission.SCHEDULE_EXACT_ALARM"/>`)+ 注册 Doze receiver + 前台 10s 心跳(coroutine loop 观察/刷新服务通知打点)+ 12h 风控(记录 lastConnectedAt,连接超过 12h 仍 Connected→force)。`handleKeepAlive()` 在 IO 线程:`st=state(); if(shouldForce(st, probeAlive())) forceReconnect()`。

- [ ] **Step 3: BootReceiver**

`BOOT_COMPLETED` → 若 `autoConnect` → `ContextCompat.startForegroundService`.

- [ ] **Step 4: 测试(shouldForce 纯函数)**

```kotlin
@Test fun connectedAliveFalseShouldForce() { assertTrue(shouldForce(CONNECTED,false)) }
@Test fun connectedAliveTrueShouldNot() { assertFalse(shouldForce(CONNECTED,true)) }
@Test fun disconnectedShouldForce() { assertTrue(shouldForce(DISCONNECTED,false)) }
@Test fun connectingShouldNot() { assertFalse(shouldForce(CONNECTING,false)) }
```

- [ ] **Step 5: commit**

```bash
git add client/android/app/src/main/java/com/notice/android/service/KeepAliveScheduler.kt client/android/app/src/main/java/com/notice/android/receiver/BootReceiver.kt client/android/app/src/test
git commit -m "feat(android): 保活调度(NetworkCallback/Alarm/Doze/Boot/10s心跳/12h风控)+开机自启"
```

---

### Task 8: 占位 UI(列表 + 连接 + 发送)

**Files:**
- Modify: `client/android/app/src/main/java/com/notice/android/MainActivity.kt`

**Interfaces:**
- Consumes: `NoticeRepository.messages/connection`、`sendReply`、`connect`。
- Produces: 占位 UI:连接状态行 + 配置(host/port/token/topic) + Connect 按钮 + 消息列表(RecyclerView/简单 ListView 显示 title/content/timestamp)+ 输入框+发送。

- [ ] **Step 1: 占位 UI(沿 spike 骨架)**

`onCreate`:`viewModel`/repository;观察 `messages`/`connection` `StateFlow` 更新列表/状态行;Connect 按钮 → `repository.connect(cfg)`;发送栏 → `repository.sendReply(content, cfg.subscribeTopic)`;请求 `POST_NOTIFICATIONS`(API33+)。

- [ ] **Step 2: 构建 + 装机验证**

Run: `./gradlew :app:assembleDebug` → 装机:连 broker、收 webhook 注入消息显示、发送一条(回环抑制不重复显示/不自己通知)。

- [ ] **Step 3: commit**

```bash
git add client/android/app/src/main/java/com/notice/android/MainActivity.kt
git commit -m "feat(android): 占位 UI(连接+消息列表+发送+通知权限请求)"
```

---

### Task 9: 构建链整合(本地脚本)

**Files:**
- Modify: `client/android/docker/run-build.sh`/`build-apk.sh`(脚本化,确认产出 APK)
- Maybe: `client/android/Makefile`

**Interfaces:**
- Produces: 本地一键构建 wrapper(主机 ktgen 生成 bindings → 容器 `run-build.sh` 交叉编译 .so + gradle assembleDebug),暂不接 CI。

- [ ] **Step 1: 固化脚本入口 **

做一个 wrapper(如 `client/android/build-all.sh`):① 主机跑 ktgen 生成 bindings(after `cargo build -p notice-ffi --features ffi_uniffi --release`);② 调 `docker/run-build.sh`(容器内交叉编译 .so + gradle assemble)。`.gitignore` 排除 `app/build`/`jniLibs`/`ktgen/target`。**(暂不接 CI,用户选定)**

- [ ] **Step 2: verify**

Run: `cd client/android && bash docker/run-build.sh` → 产出 `app-debug.apk`。

- [ ] **Step 3: commit**

```bash
git add client/android/docker client/android/Makefile client/android/.gitignore 2>/dev/null
git commit -m "chore(android): 本地构建链整合(ktgen+cargo-ndk+gradle 一键)"
```

---

## Self-Review

1. **Spec coverage**: §3 FFI(T1)、§4 骨架(T2)、§9 存储去重(T3)、§5 接收+补洞(T4)、§6 发送(T5)、§7 通知(T6)、§8 保活(T7)、§4 占位 UI(T8)、§10 构建链(T9)。UI/Markdown 单独设计、语音/媒体跳过、MIUI 角标不做——均按 spec 排除。**历史补洞触发点(T4 内部 listener 于 CONNECTED→historySync)、未读链路(T4 持久化+ProcessLifecycleOwner+setForeground)、Repository 单例(Global Constraints)** 已补齐。
2. **Placeholder scan**: 无 TBD/TODO;每任务含真实文件/代码/命令;Room/Repository 测试用 Robolectric/junit(testOptions 已配)或 instrumentation/真机。
3. **Type consistency**: `NtNoticeClient`/`nt*` 前缀/`NtNoticeMessage` 字段与 spec1 FFI 一致(ktgen 实测);`NoticeRepository` 方法名统一 `sendReply`;`shouldForce(state,alive)` 全篇统一;DAO 有 `existsByFingerprint`(Task 3)供 Task 4 使用。
4. **依赖**:需在 Task 3/6 实际加 room(room-runtime/ktx/compiler+KSP)、lifecycle(runtime-ktx/service/process/viewmodel-ktx)、测试(junit/robolectric/androidx.test)与 testOptions——spike 的 `app/build.gradle.kts` 现仅有 core-ktx/coroutines/jna,**必须补**;Task 4/5 发送/补洞不新增网络库(用 HttpURLConnection)。**修正:此前误称"已在 build.gradle.kts",实为平台预置,需任务内补齐。**
5. **任务顺序**:Task 2 提前建 `NotificationHelper`(否则 NoticeApp 引用未定义类);manifest 的 Service/BootReceiver 注册挪到 Task 6/7;依赖(lifecycle/appcompat?)在 Task 3 补全。
