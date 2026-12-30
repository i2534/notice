# Notice Android 客户端总体接入设计 — inner-source

- 日期:2026-09-04
- 状态:设计草稿(基于与用户逐步对齐的结论,见 `client/AGENTS.md`;UI/Markdown 为独立后续设计)
- 关联:
  - 已固化决策 `client/AGENTS.md`(本 spec 与之严格一致;侧内核支持见 spec1)
  - 内核支撑 spec `docs/superpowers/specs/2026-09-04-notice-core-android-support-design.md`
  - spike 报告 `client/android/docs/spike-report.md`(构建链与可行性已验证)
- 范围:**Android 宿主层总体接入设计**——kernel 边界、宿主骨架、收发数据流、存储去重、未读、通知、保活、构建链。**UI 框架/形态与 Markdown 渲染不在本期**(另单独设计);语音/媒体缓存亦跳过(后续里程碑)。

## 1. 定位

Android App = **内核(Rust) + 内源自建 Kotlin 宿主层 + 第三方开源库**。内核只做「协议 + MQTT」;其余(存储/通知/保活/补洞/UI)全部留 Kotlin 宿主。**协议保持现状并兼容**(与 `server` 互通);项目代码**不依赖开源 App**(不 import/复制其任何类)。

## 2. 内核边界(复用,见 core spec/AGENTS §2)

- **Rust 内核**:`notice-protocol`(wire 模型/编解码/归一/topic 纯函数)、`notice-mqtt`(连接/重连/发布/订阅/状态机)、`notice-ffi`(prefix=Nt 导出面)。
- **Kotlin 宿主**:Room 存储、通知、保活调度、历史补洞、日志、UI;媒体 URL 识别/上传/缓存、内容分块渲染(后续)。

## 3. FFI 接口(宿主拿到的 API;见 core spec §5/AGENTS §7)

- 动作原语(`NtNoticeClient`):`connect(host, port: UShort, token, subscribeTopic)`、`publish(topic, content)`(默认 QoS1、恢复会话语 QoS0)、`disconnect()`、`state() -> NtConnectionState`、`probe_alive() -> Boolean`(恢复会话跳过返回 true)、`force_reconnect()`、`registerNoticeListener(handler)`、`unregisterAllNoticeListener()`。
- 协议纯函数:`topic_for_publish(filter)`、`is_valid_publish_topic`、`is_valid_subscribe_filter`(宿主发消息校验/取发布主题)。
- DTO/类型:`NtNoticeMessage`(title/content/extra/timestampMs/client?/id?)、`NtConnectionState`、错误异常、`NoticeEventListener`(onMessage/onConnectionState)。
- **无 `on_network_changed`**:网络变化由宿主决定(见 §8)。
- **回调线程**:在 Rust worker 线程触发,宿主切主线程(Handler/runOnUiThread/主 dispatcher)。

## 4. 宿主骨架

- **`NoticeApp`(Application)**:启动时**创建双通知 channel** + **请求通知运行时权限**(见 §7/§H1)。
- **`NoticeConfigStore`(配置存储)**:持久化 `host`/`port`(MQTT)、`httpPort`(补洞/上传)、`token`、`subscribeTopic`;建议 `EncryptedSharedPreferences`;补洞的 HTTP 基址需独立于 MQTT host:port 给出(见 §M9)。
- **`NoticeService`(前台服务)**:持有内核 `NtNoticeClient`;负责连接生命周期 + 保活调度;`startForeground` + 前台通知(`foregroundServiceType="dataSync"`,`START_STICKY`)。
- **`NoticeRepository`(数据层)**:封装 Room(`messages`)+ 内核调用 + history-sync;UI/通知只面向 repository;**Room 读写走 IO,回调切主线程后仅投递,不阻塞/不在主线程做重活**(见 §L7)。
- **`NotificationHelper`**:双 channel(见 §7)。
- **`MainActivity`(+占位 UI)**:本期简单显示(连接状态 + 收到的消息列表 + 基本发送);完整 UI/Markdown 渲染**另行设计**。
- 后台组件:`BootReceiver`、`KeepAliveReceiver`(见 §8)。

## 5. 接收数据流 + 历史补洞

- 内核 `on_message(topic, NtNoticeMessage)` → 宿主**切主线程** → repository(重活/Room IO 移到 IO 线程,见 §4)。
- repository **先写 Room**(`upsert`:按 `id` 或 `topic|content` 指纹去重;`id` 为 server 注入稳定 id,本地 outgoing 用 UUID)→ 触发通知 + UI 刷新。
- **去重(实时)**:插入前 `existsById(id)` **或** `id`+`topic|content` 指纹双查(QoS1 重复/重连补发/补洞重复都走它)。**含发送回环**(见 §6/H2):自己 `publish` 到 `notice` 后,mochi 默认**回环给自己订阅**;该消息带 server 注入的稳定数字 id,与本地 `isOutgoing`(UUID id)不同 → 须按「id 或指纹」去重识别为回环,否则重复入库 + 自己弹通知 + 未读+1。
- **历史补洞**(关键兜底):**每次进入 Connected(含恢复会话)** 后拉 `GET /messages?page_size=50&before_id=…`(**Bearer token 认证**;server 仅 `before_id`/`page_size`,**无时间参数**),**客户端按历史 timestamp 判定最近 24h**;游标分页、最多 5 页;与本地按 `id` + `topic|content` 指纹**双去重**,只插本地没有的;**某页全部已存在即提前停止**。→ 即使 MQTT 恢复会话丢了 QoS0 消息,也由此补回。

> **补洞节流与未读**:① 距上次补洞 ≥60s 才触发(弱网反复重连不刷);② **补洞批量入库**——后台仅**对最新一条 +1 未读并弹通知**,前台**不 +1 不弹**,与实时收包规则对齐(§9);③ 历史 `timestamp` 为 RFC3339,入库前统一转**毫秒 Long**(与实时 `timestampMs` 一致);④ 补洞 base:`httpPort` 与 MQTT host:port 独立(§4/M9)。

## 6. 发送数据流(文本)

- 回复:取 `topic_for_publish(订阅主题)` 得可发布主题 → `client.publish(topic, content)`(内核选 QoS)→ 本地插入 `isOutgoing=true` 记录(Room)。
- 校验:`is_valid_publish_topic`(发布前)/`is_valid_subscribe_filter`(订阅配置)。
- **回环抑制(H2)**:发布后记录 `lastSent{content,timestamp}`(如 30s 窗口);收到同内容/同 topic 的消息,若命中**指纹或时间窗**视为**自己发送的回环**:**不弹通知、不 +1 未读**(仅保留本地 `isOutgoing` 记录),统一走 §5 的「id/指纹双去重」。
- **送达语义(L2)**:普通 `publish` 内核只在**入队成功**时返回(不等待 PUBACK);故「发送成功」不代表对方已收到,投递保障由 QoS1(全新会话)/QoS0(恢复会话)+ 补洞兜底。若需送达感知,走 `probe_alive`(tracked)或后续 tracked 发送接口。
- 语音/媒体:跳过,后续里程碑(`POST /api/res` 上传 + 签名 URL 下载缓存;见 `2026-09-16-server-resource-gateway-design.md`)。

## 7. 通知

- **运行时权限(H1)**:targetSdk=35 → Android 13(API33)+ 消息通知与前台服务通知都需 **`POST_NOTIFICATIONS`** 运行时权限。`NoticeApp` 首启请求;用户拒绝则降级(service channel 低姿态、消息通知静默),并给引导。
- **channel 创建(M4)**:Android 8+ 需在发通知前创建 channel → `NoticeApp.onCreate` 创建双 channel。
- **双 channel**:
  - `CHANNEL_SERVICE`(IMPORTANCE_LOW,无声无角标)——前台服务常驻。
  - `CHANNEL_MESSAGE`(IMPORTANCE_HIGH,灯/震动/角标)——消息通知。
- 消息通知:`NotificationCompat` + `BigTextStyle`、`PRIORITY_HIGH`/`DEFAULT_ALL`/`VISIBILITY_PUBLIC`;`setNumber(未读)`;点跳 `MainActivity`(SINGLE_TOP)。`notificationId = id.hashCode()&0x7fffffff`(同 id 不叠加;理论碰撞覆盖概率极低,可接受)。
- **不做 MIUI 角标**。

## 7a. Manifest 权限清单(M5)

`INTERNET`、`ACCESS_NETWORK_STATE`、`RECEIVE_BOOT_COMPLETED`、`FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_DATA_SYNC`(Android 14+ 强制)、`POST_NOTIFICATIONS`;前台服务 `foregroundServiceType="dataSync"`。

## 8. 保活 / 重连调度

**触发集**(宿主):
- `NetworkCallback`(Wi-Fi↔蜂窝/断网恢复)。
- `AlarmManager` 周期(5min;Android12+ 无 `SCHEDULE_EXACT_ALARM` 时降级 `setAndAllowWhileIdle`——**注意 Doze 下该系统会把间隔拉长到约 15min**,5min 不保证,按此预期设计)。
- `Doze` 广播(退出 Doze 检查)。
- `BootReceiver`(开机自启,`autoConnect` 时 `startForegroundService`)。
- **前台服务 10s 心跳 = 轻量状态观察/刷新前台通知打点**(非 log;`probe` 走 5min Alarm/NetworkCallback,不 10s 一次)。
- **12h 风控**(连接过久仍 Connected → force_reconnect)。

**检查逻辑**(在 **IO 线程/协程**执行,`state`/`probe_alive` 都可能在 worker 线程/阻塞,勿在主线程):
```
st = client.state()
若 st == Connected:
    alive = client.probe_alive()   # 内核:恢复会话直接返回 true(跳过)
    若 alive == false → client.force_reconnect()
若 st == Disconnected:
    client.force_reconnect()        # 断开 → 重建
若 st == Connecting / Reconnecting:
    # 连接进行中/自动重连中,不强断,交给事件循环(避免打断进行中的 connect)
# 之后 scheduleKeepAliveAlarm() 排下一次
```
- 恢复会话(probe 跳过)时,连接刚被 ConnAck 确认存活;保活靠心跳/自动重连/12h 风控/补洞兜底。
- **12h 风控收益(L5)**:固定 ClientID 下重连多仍走 broker-only 恢复会话(force 后 QoS 仍降级、probe 仍跳过),其价值主要是**刷新 TCP/规避运营商 NAT 超时**,而非恢复 QoS1——按此预期。
- **厂商省电引导(M6)**:华为/小米等严格 ROM,**首启引导用户允许「自启动/后台运行/忽略电池优化」**(对应开源安卓的电池优化引导);否则后台连接易被杀。
- **Android 15 前台服务限时(H3)**:targetSdk=35 下,Android 15+ 对 `dataSync` 型前台服务有**6h 后台运行上限**,与「常驻保活+12h 风控」冲突。当前设备 API29 不受影响;对 API35 需评估:改用 `specialUse`(需声明/审核)、`foregroundServiceType` 组合、或接受保活退化为 Alarm/Doze 兜底。**列入 M3 真机验证项**。
- 每次真正进入 Connected(含恢复会话) → 触发一次 history-sync 补洞(§5,节流)。

## 9. 消息存储与去重(Room `messages`)

- 实体:`id`(String PK,server id 优先/UUID 兜底)、`topic`、`title`、`content`(明文)、`timestamp`(毫秒 Long)、`client`、`isOutgoing`。**`extra` 本期不持久化**(仅 FFI 透传;后续消费时再加列)——避免与 AGENTS §4「保留透传」歧义(M7)。
- 插入:`upsert` 按 `id` **或** `topic|content` 指纹去重;补洞/回环/补发均走它。
- 列表:取最近 500 条(`getRecentMessagesAsc`);插入侧每 50 条 `trimToSize(500)`。
- 未读:持久化;`ProcessLifecycleOwner` 判前后台;前台收消息**不 +1 不弹通知**(仅追加到列表;横幅/详情属 UI 设计,不在本期),后台**+1 + 通知**;**补洞批量入库:后台仅按最新一条 +1 并弹通知,前台不 +1 不弹**(与实时规则对齐,M3);后台→前台清零、前台→后台清零重建;进程被杀重启从持久化恢复。**全局单一未读数**(不做按 topic 细分)。
- 表结构仅 `messages`(媒体缓存表后续再加)。

## 10. 构建链(本地脚本,暂不接 CI)

- 三步:`ktgen`(host cdylib → Kotlin bindings)+ `cargo-ndk`(交叉编译 `.so`)+ `gradle assembleDebug`(打包)。
- 统一入口:`client/android/docker/run-build.sh`(调用容器内 `build-apk.sh`);镜像 `notice-android-rust-builder`(SDK+NDK+Rust+cargo-ndk)。
- 已知坑(见 spike 报告 §10 & AGENTS §10):bindings 跨包清理、`cargo-ndk -o` 追加 ABI、签名需固定、rsproxy 镜像、SSH key、AWS-LC 工具链、回调切主线程、`port` 为 `UShort`。
- **ABI(M10)**:本期 `arm64-v8a`(spike 实测);gradle `abiFilters` 与 cargo-ndk 目标对齐;32 位设备不支持(如需再扩 x86_64/armeabi)。
- 本期**本地脚本即可**(用户明确暂不接 CI)。

## 11. 范围与非目标

- **本期做**:文本收发、Room 存储去重、历史补洞、通知双 channel、前台服务 + 保活调度、简单占位 UI、构建链(本地)。
- **不做/延期**:UI 框架与 Markdown 渲染(单独设计)、语音/媒体上传与缓存(M4)、MIUI 角标、按 topic 未读细分、GitLab CI Android job(用户选项:暂不接 CI)。

## 12. 里程碑(与 AGENTS §9 一致)

- M1:工程 + 构建链 + 最小 App(连接/订阅/接收/显示,占位 UI)。
- M2:发送(文本)+ Room 存储 + 历史补洞。
- M3:通知 + 保活(10s 心跳/各触发源)+ 探活。
- M4:UI + Markdown 渲染(单独设计)+ 媒体缓存/渲染 + 设置/日志。
