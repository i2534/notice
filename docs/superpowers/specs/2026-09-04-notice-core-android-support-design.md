# Notice 内核（core）Android 接入支撑设计 — inner-source

- 日期:2026-09-04
- 状态:设计草稿(基于与用户逐步对齐的结论,见 `client/AGENTS.md`)
- 关联:
  - 总体设计 `docs/superpowers/specs/2026-09-01-notice-ntp-ffi-internal-design.md` §4/§5/§10(M5 Android)
  - 已固化决策 `client/AGENTS.md`(本节结论与该文件一致)
  - Android 侧设计(另文,`2026-09-04-notice-android-design.md`)
- 范围:仅**共享内核 `core/`** 为支撑 Android 所需的改动;Android 宿主层设计在另一份 spec。

## 1. 背景与目标

spike(见 `client/android/docs/spike-report.md`)已在真机验证:Rust 内核 `notice-ffi` 经 ntp-ffi Kotlin bindings 在 Android 上可连接/订阅/接收/解码。本 spec 把「为支撑 Android(及 GUI/CLI 复用)而需在内核补的能力 + 一处行为改正」定下来。**改动均在共享内核,利好所有端复用**(「改造就是为了尽量复用」)。

- **目标**:内核补 `topic_for_publish` / `probe_alive` / `force_reconnect`,发布升 QoS1,并把协议纯函数/动作原语经 `notice-ffi` 导出给 Android。
- **非目标**:不动 server(`server/`);不动 Android 宿主层(归 Android spec);不引入可配置 QoS(YAGNI,固定);不做内核级「网络感知」(`on_network_changed` 已否决,见 AGENTS.md §7)。

## 2. 关键决策(已确认)

| # | 决策 | 结论 |
|---|---|---|
| D1 | 主题转换 | 内核统一纯函数 `notice_protocol::topic::topic_for_publish(filter)`;语义严格对齐 server Go `webhook.go:topicForPublish` 与开源 Android `MqttConnectionManager.topicForPublish`(二者一致;`TopicResolver.convertSubscribeToPublish` 弃用) |
| D2 | 发布 QoS | 发布**默认 QoS1(至少一次)**;**broker-only 会话恢复(session_present=true)时自动降级 QoS0**(自动判定,非用户可配置)。订阅保持 QoS1。理由:通知可靠 + 离线期间 broker 可排队 + 对齐开源 Android;CLI(`send` 走 HTTP)/Web(发送走 HTTP)不受影响。**约束(已源码证实)**:rumqttc 在 `AllowBrokerOnly` 恢复模式下会拒绝需 client packet-id 的请求,故恢复路径 QoS1 不可用(普通 publish 甚至静默丢失),须降级 QoS0 |
| D3 | 探活 | 内核提供 `probe_alive() -> bool`(发 `$notice/ping` QoS1、等 PUBACK、超时→false);宿主调度何时调用 |
| D4 | 强制重连 | 内核 `force_reconnect()`(断开旧事件循环并全新 connect);宿主在假活/场景兜底时调用 |
| D5 | FFI 导出 | `notice-ffi` 导出动作原语(`probe_alive`/`force_reconnect`)+ 协议纯函数(`topic_for_publish` 等);**无 `on_network_changed`** |
| D6 | extra | 内核已透传(`NtNoticeMessage.extra` Map),Android 暂不消费(见 AGENTS.md §4) |

## 3. 改动一:`notice-protocol` 主题转换纯函数

新增到 `core/notice-protocol/src/topic.rs`:

```rust
/// 订阅过滤器 → 可发布主题(MQTT 禁止向含 #/+ 主题发布)。语义严格对齐 server/开源 Android。
pub fn topic_for_publish(filter: &str) -> String {
    let mut t = filter.trim().to_string();
    if let Some(i) = t.find('#') {
        // 与 Go strings.TrimSpace(topic[:i]) + strings.TrimSuffix("/") 一致:先 trim,再去【一个】尾斜杠。
        let s = t[..i].trim();
        t = s.strip_suffix('/').unwrap_or(s).to_string();
        if t.is_empty() {
            t = "notice".into();
        }
    }
    if t.contains('+') {
        t = t.split('/').map(|s| if s == "+" { "reply" } else { s }).collect::<Vec<_>>().join("/");
    }
    t
}
```

- **语义对照**(金样本):
  - `notice/#` → `notice`(截 `#` 前 `notice/` → 去一个尾斜杠 → `notice`)
  - `notice/+` → `notice/reply`
  - `notice/alert` → `notice/alert`
  - `notice/foo/#` → `notice/foo`
  - `notice/foo/+` → `notice/foo/reply`
  - `#` → `notice`(取空 → 回退 `notice`)
  - `notice//#` → `notice/`(只去一个尾斜杠,与 Go `TrimSuffix` 一致;多斜杠边界用例须覆盖)
  - 前后空白 trim;`$notice/ping` 不含 `#`/`+` → 原样返回
- 注意:用 `strip_suffix('/')`(仅去一个)严格对齐 Go `strings.TrimSuffix("/")`,而非 `trim_end_matches('/')`(去全部);`notice//` 类边界补用例。
- 结果保证:返回主题不含 `#`/`+`(可由 `is_valid_publish_topic` 校验为真)。

## 4. 改动二:`notice-mqtt` 行为 + 新动作原语

### 4.1 `publish` 选 QoS(默认 QoS1;broker-only 恢复会话降级 QoS0)

`core/notice-mqtt/src/lib.rs`:新增 `Inner` 字段 `session_present: bool`(由 ConnAck 写入,见 §4.4),`publish` 据此选 QoS:
```rust
pub async fn publish(&self, topic: &str, content: String) -> Result<(), MqttError> {
    validate_publish_topic(topic).map_err(|_| MqttError::Publish)?;
    let client = self.inner.client.lock().unwrap().clone().ok_or(MqttError::NotConnected)?;
    let (payload, encoding) = encode_content(&content, DEFAULT_GZIP_MIN_CHARS);
    let mut body = NoticeMessage::new(payload);
    body.content_encoding = encoding;
    let json = serde_json::to_string(&body).map_err(|_| MqttError::Publish)?;
    // 选 QoS:broker-only 恢复会话(session_present=true)降级 QoS0 —— 因 rumqttc 在恢复模式下会拒绝
    // 需 client packet-id 的 QoS1 publish(普通 publish 甚至静默丢弃);非恢复会话固定 QoS1。
    let opts = if self.inner.session_present.load(Ordering::SeqCst) {
        PublishOptions::at_most_once()
    } else {
        PublishOptions::at_least_once()
    };
    client.publish(topic, json, opts).await.map_err(|_| MqttError::Publish)
}
```
- **注意(送达语义)**:rumqttc 普通 `publish()` 的 future 只在「入队成功」时返回 `Ok`(官方文档 `Queues an MQTT Publish`),**不等待 PUBACK**;因此「失败(如僵尸连接)」在普通 publish 上是**入队失败**才返回 `Err`;真正的送达确认(PUBACK)不在普通 publish 契约内。若宿主需要送达感知,走 `probe_alive`(tracked)或增加 tracked 发送接口(见 M3)。
- **影响**:仅 GUI/Android 经内核 `publish` 的发消息默认变 QoS1(更可靠);CLI(`send` 走 HTTP)/Web(发送走 HTTP)不受影响;恢复瞬间降 QoS0,接收/订阅不受影响。

### 4.2 `probe_alive()`

新增方法(非阻塞 async,在宿主调度时调用)。**关键**:rumqttc 普通 `publish()` 的 future 只在「入队成功」时 resolve,**不等待 PUBACK**(官方文档明言 `Queues an MQTT Publish`);要等 PUBACK(判定真活/僵尸)必须用 **`publish_tracked` + `PublishNotice::wait_completion_async()`**:
```rust
pub async fn probe_alive(&self) -> bool {
    let Some(client) = self.inner.client.lock().unwrap().clone() else { return false; };
    if *self.inner.state.lock().unwrap() != ConnectionState::Connected { return false; }
    // broker-only 恢复会话:QoS1 publish 会被 rumqttc 拒绝(broker_only_session_resume),探活不可用。
    // 此时连接刚被 ConnAck 确认存活(否则不是恢复会话),直接跳过探活返回 true,避免
    // probe→false→force_reconnect→(仍恢复)→probe→false 的死循环。宿主此时依赖其它保活信号。
    if self.inner.session_present.load(Ordering::SeqCst) { return true; }
    // QoS1 发布需等 PUBACK:用 publish_tracked 拿 PublishNotice,再等 completion(超时判定假活)。
    let notice = match client.publish_tracked(PROBE_TOPIC, b"\0".to_vec(), PublishOptions::at_least_once()) {
        Ok(n) => n,
        Err(_) => return false,
    };
    matches!(
        tokio::time::timeout(PROBE_TIMEOUT, notice.wait_completion_async()).await,
        Ok(Ok(()))
    )
}
```
- 常量 `PROBE_TOPIC = "$notice/ping"`、`PROBE_TIMEOUT=10s` 为**新增**,定义于 crate。
- `publish_tracked`/`PublishNotice::wait_completion_async`(`PublishResult::Qos1(puback)`)在 QoS1 下等 PUBACK;`AsyncClientBuilder::build()` 默认 `RequestSender::WithNotice`,tracked 路径可用。
- 专跑在进程级 tokio runtime(`Handle::spawn` 驱动);不阻塞 poll 循环。
- 返回 `bool`——宿主据此决定是否 `force_reconnect()`。
- 注:发布 `$notice/ping`(无订阅者)broker 收到即回 PUBACK;`b"\0"` 无实义。可行性依赖 mochi-mqtt 放行 `$` 主题(开源版如此用),集成测试覆盖。

### 4.3 `force_reconnect()`

强制重建连接(断开旧事件循环 + 全新 connect):
```rust
pub async fn force_reconnect(&self) -> Result<(), MqttError> {
    let _ = self.disconnect().await;   // 置 shutdown、取走 client、状态置 Disconnected、允许全新启动
    self.connect().await               // 新 loop_gen、新事件循环
}
```
- 依赖现有 `disconnect()`(shutdown=true → 事件循环 break)+ `connect()`(shutdown=false, `loop_gen` 递增, 防旧代覆写)。设计注释已保证「disconnect 后允许再次 connect 全新启动」。
- 语义:纠正状态为 Disconnected 后重建;适用于假活/探活失败/周期兜底,不依赖 rumqttc 的 connectionLost 回调。
- **约定**:宿主应先查 `state()==Connected` 且 `probe_alive()==false` 再调用,避免真活时误触发不必要重建。

### 4.4 记录 `session_present`(供选 QoS / probe 跳过)

`Inner` 增字段 `session_present: AtomicBool`;事件循环 ConnAck 分支(现 `connack.session_present`)写入:
```rust
inner.session_present.store(connack.session_present, Ordering::SeqCst);
```
- `session_present=true` ⟺ 本次连接为 broker-only 会话恢复(rumqttc `broker_only_session_resume`,即 `runable` 期间 QoS1 publish 被拒)。`publish` 据此降 QoS0;`probe_alive` 据此跳过(返回 true)。
- 新 connect(全新会话)会重置为对应 ConnAck 的 session_present。

## 5. 改动三:`notice-ffi` 导出面

`core/notice-ffi`(prefix=`Nt`)新增导出,供 Kotlin/各端复用:

### 5.1 客户端动作原语(加在 `NoticeClient` 对象方法)

| 方法 | 签名 | 说明 |
|---|---|---|
| `probe_alive` | `async fn probe_alive(&self) -> bool` | 经 runtime 驱动内核 `probe_alive()`,返回是否真活 |
| `force_reconnect` | `async fn force_reconnect(&self) -> Result<(), NoticeError>` | 驱动内核 `force_reconnect()`;失败映射 `ConnectFailed` |

> 实现注意:FFI 侧对 async 内核方法统一经进程级 runtime 的 `Handle::spawn` + oneshot/timeout 驱动(与 `connect`/`publish` 现方式一致);`probe_alive`/`force_reconnect` 同为 `async fn`,语义与现有对象方法一致。

### 5.2 协议纯函数(free-function 导出),与对象方法共存

按 AGENTS.md §7,以下三个协议纯函数**都**经 `notice-ffi` 导出供 Android 复用(均已在 `notice-protocol::topic` 存在,零成本):
```rust
#[final_export]
pub fn topic_for_publish(filter: String) -> String { notice_protocol::topic::topic_for_publish(&filter) }
#[final_export]
pub fn is_valid_publish_topic(t: String) -> bool { notice_protocol::topic::is_valid_publish_topic(&t) }
#[final_export]
pub fn is_valid_subscribe_filter(f: String) -> bool { notice_protocol::topic::is_valid_subscribe_filter(&f) }
```
- FFI 宏约束:参数一律 `String`(`&str` 不被 `#[final_export]` 接受,PoC 已验证)。
- FFI 导出名以生成器既定命名为准(对象为 PascalCase `NtNoticeClient`;free-fn 前缀按 `Nt` + 生成规则,如 `NtTopicForPublish`),在 FFI 冒烟测试中断言导出名,勿臆测 camelCase。
- 与 `notice-web` 的 `Ntw*` 前缀并存不冲突(不同 crate/前缀),在 bindings 生成测试中验证无跨 crate 重名。

## 6. 行为与数据流(不变部分)

- 接收:MQTT 消息 → 事件循环 `parse_payload`(decode + unfold + timestamp/id 归一)→ `on_message(topic, NoticeMessage, raw)` 回调宿主。**不变**。
- 发送:宿主 `publish(topic, content)` → 内核 `encode_content`(阈值压缩)→ JSON 信封 → **默认 QoS1**(**broker-only 恢复会话自动降 QoS0**)发布。
- 探活:宿主调 `probe_alive()`(内核发 `$notice/ping` QoS1 等 PUBACK;**恢复会话跳过返回 true**)→ 返回 bool → 宿主决定 `force_reconnect()`。
- 状态:`on_connection_state(Disconnected/Connecting/Connected/Reconnecting{attempt})` 上报;内核自动重连(指数退避+抖动)。

## 7. 错误处理

- 内部 `MqttError`(thiserror)。FFI 映射为既有 `NoticeError`(`ConnectFailed`/`PublishFailed`/`NotConnected` 等)。
- `probe_alive` 返回 bool 不抛错(失败视为「假活」);`force_reconnect` 失败映射 `ConnectFailed`。

## 8. 测试

- **`notice-protocol`**:`topic_for_publish` 契约单测(§3 金样本全覆盖;含 `notice//# → notice/`、`notice/foo//# → notice/foo/` 多斜杠边界对齐 Go) + `is_valid_publish_topic`/`is_valid_subscribe_filter` 回归。
- **`notice-mqtt`**:
  - `publish` 选 QoS:全新会话(session_present=false)发长/短文本 → QoS1 且订阅回读一致;broker-only 恢复会话(session_present=true)→ 自动降 QoS0(不丢失、可回读)。
  - `probe_alive`:全新会话连 broker 后 `probe_alive()==true`;断 broker 或在离线状态返回 false;**恢复会话时返回 true(跳过)**——验证不会因降级/拒绝而误判假活。
  - `force_reconnect`:断线后 force → 重新 Connected;旧代不覆写(复用现有代次守卫单测)。
- **`notice-ffi`**:generate Kotlin bindings(demo 项目)后调 `probe_alive`/`force_reconnect`/`topic_for_publish`/`is_valid_publish_topic`/`is_valid_subscribe_filter` 冒烟;断言 free-fn 导出名;契约级编译 `--features ffi_uniffi`。

## 9. 风险与对策(**已确认**)

| 风险 | 结论/对策 |
|---|---|
| **QoS1 publish / `probe_alive` 与 `AllowBrokerOnly` 会话恢复冲突(已源码证实)** | rumqttc 在 broker-only 恢复会话(`broker_only_session_resume`=session_present∧无本地状态∧AllowBrokerOnly)拒绝所有需 client packet-id 的请求(QoS1/2 publish、SUBSCRIBE);非 tracked 普通 publish 被**静默丢弃**(仅 warn),tracked 报 `BrokerOnlySessionResume`。**对策(采纳 ①)**:内核记录 `session_present`(§4.4),`publish` 在恢复会话降 **QoS0**(不丢失)、`probe_alive` 在恢复会话**跳过返回 true**(避免 probe→force_reconnect→仍恢复→死循环)。`BrokerSessionResumePolicy` 仅 `Strict`/`AllowBrokerOnly` 两档(无 `AllowBrokerOrLocal`),`Strict` 会因无本地状态直接 `SessionStateMismatch` 断连、破坏 broker 队列,故不采用。 |
| `force_reconnect` 触发重连的并发/代次竞态 | 复用现有 `loop_gen`/`shutdown` 守卫(disconnect 旧代收尾不覆写新代);`force_reconnect`=disconnect+connect,天然递增代次;补并发用例。 |
| `probe_alive` 阻塞 | 仅在 `state()==Connected` 且 client 槽非空时执行;超时 10s;经 runtime 驱动,不阻塞 poll 循环。 |
| FFI `&str` 参数、free-fn 导出 | 参数一律 `String`,遵循已 PoC 验证的命名/形状。 |
| `topic_for_publish` trim 细节与 Go 差异 | 已改为 `strip_suffix('/')`(仅去一个)对齐 Go `TrimSuffix`;补多斜杠边界用例。 |

## 10. 交付物

- `core/notice-protocol/src/topic.rs`:+`topic_for_publish` + 单测
- `core/notice-mqtt/src/lib.rs`:Inner +`session_present`;`publish` 选 QoS(默认 QoS1、恢复会话语 QoS0);+`probe_alive`/`force_reconnect`(+`PROBE_TOPIC`/`PROBE_TIMEOUT` 常量)+ 集成/单测
- `core/notice-ffi/src/lib.rs`:+`probe_alive`/`force_reconnect`(对象方法)+ `topic_for_publish`/`is_valid_publish_topic`/`is_valid_subscribe_filter`(free fn)+ 契约实现
- 无需新增 DTO(`String→String`/`bool`/`Result<(),NoticeError>` 复用既有 `NoticeError`)
- 各 crate 单测/集成(spec §8);`CARGO_LOCK` 不变(无新依赖)

## 11. 遗留与后续

- `force_reconnect` 语义:恒为「断开重建」(供假活兜底);宿主应**先查 `state()==Connected` 且 `probe_alive()==false`** 再调用,避免误触发不必要重建(FFI 文档注明约定)。
- **注意(① 的边界)**:因内核用固定 ClientID(离线恢复)+ `AllowBrokerOnly`,重连多会走 broker-only 恢复会话 → 这些时刻 publish 为 QoS0、probe 跳过。QoS1 的可靠投递主要在**全新会话**(首次连接)生效;若后续要求「重连后仍 QoS1 / probe 可用」,需评估**② 增设内存 `SessionStore`**(让恢复不再是 broker-only,代价是更大的内核改动、且与现「不做本地会话存储」注释冲突)——属可选演进,不在本期范围。
- 其余按 §9 决策 / §3 边界用例在实现时落实并回写测试。
