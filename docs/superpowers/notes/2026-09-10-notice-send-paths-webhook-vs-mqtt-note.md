# notice 两条发送路径实测对比 —— webhook vs MQTT 直发

> 实测时间: 2026-09-10。回答「MQTT 本身就能收发，为什么 CLI `send` 走 webhook」并量化两者差异。
> **结论先行**: 两条路在**入库、历史时间戳、压缩**上完全等价；实质差异只在
> **title/client 标识、时间戳归属、topic 校验、`$` 主题、认证失败语义、依赖端口**六项。
> 把 CLI `send` 改成 MQTT 直发，落库与压缩行为不变，但会丢掉 title、client、服务端时钟、
> topic 白名单校验与 401 语义。

## 1. 问题背景

- 起因：讨论 CLI `send` 为何走 HTTP webhook 而不是 MQTT 发布（MQTT 本身双向）。
- 上游（硬分叉前）的答案在 `~/workspace/go/notice/AGENTS.md:8` 的架构约定里：
  ```
  外部系统 --POST /webhook--> Notice Server (Go) --MQTT--> 客户端
                                      |
                                内置 MQTT Broker
  ```
  即 **webhook 是外部系统/脚本的统一注入口，MQTT 是 server→客户端的单向分发通道**；
  上游 CLI 的 `send` 子命令（`client/cli/main.go` 的 `runSend`，不创建 mqtt.Client）扮演「外部系统」角色，
  默认订阅模式才连 broker。内源 CLI 的形态是照搬上游。
- 但既有结论只是**设计意图**，没有量化差异。本笔记补的是**实测数据**，供以后决策复用
  （不构成对上游设计的约束）。

## 2. 实验设置（可复现）

- broker：`cd server && go run .`（mochi-mqtt；HTTP 9090 / MQTT TCP 9091 / WS 9092，token `notice123`）
- 观测端：node `mqtt`（复用 `server/web/node_modules`）订阅 `notice/#` + `$notice/probe`，
  **原样打印载荷字节**，不做归一/解码（若用 `notice-cli listen` 会经过内核归一，看不到线上形态）
- webhook 路径：`client/cli/target/debug/notice-cli send`；CLI 未暴露的字段用 `curl` 直接 POST `/webhook`
- MQTT 路径：
  - **真实内核路径**：临时 crate 调 `MqttClient::publish(topic, content)`（等价于「把 CLI send 改成 MQTT 直发」）
  - **手工路径**：node 直接 publish 任意 JSON，用于探测服务端对客户端的字段如何处理
- 复现脚本见 §8

## 3. 结论表

| 维度 | webhook | MQTT 直发 | 是否实质差异 |
|---|---|---|---|
| 入库（`/messages`） | ✅ | ✅ | ❌ 无差异 |
| 服务端 id 注入 | ✅ | ✅ | ❌ 无差异 |
| 历史 timestamp | 服务端保存时间 | **同左**（客户端时间戳不进历史） | ❌ 无差异 |
| 长文本压缩 | `gzip+base64`（内核 `encode_content`，阈值 256） | 同左 | ❌ 无差异 |
| `title` | 可指定 | **恒为空串**（内核 publish 无此参数） | ✅ |
| `client` 标识 | 请求可带；缺省服务端填 `"webhook"` | **`null`**（内核不设） | ✅ |
| `timestamp` 来源 | 服务端时钟（且**请求体无该字段**，客户端无法指定） | **客户端时钟**，原样透传 | ✅ |
| topic 校验 | 白名单，非法返 **400** | 无校验（通配符 publish 直接**断连**） | ✅ |
| `$` 主题 | **400 拒绝** | 可发、可投递，但**不入库** | ✅ |
| 认证失败 | **401** JSON `{"success":false,"message":"认证失败"}` | **CONNACK `Not authorized`** | ✅ |
| 依赖端口 / 跳数 | HTTP 9090，多一跳 | MQTT 9091，直连 | ✅ |

## 4. 原始证据：同一主题、短内容的线上载荷

**webhook（CLI `send`，134 字节）**
```json
{"client":"cli","content":"webhook 短内容 EXP1A","id":952,"timestamp":"2026-09-10T16:24:59.988977339+08:00","title":"WEBHOOK-BASE"}
```

**MQTT 直发（内核 `MqttClient::publish`，137 字节）**
```json
{"client":null,"content":"mqtt 直发短内容 EXP1B","content_encoding":null,"extra":null,"id":953,"timestamp":1789028701576,"title":""}
```

要点：不只是取值不同，**序列化风格也不同** —— webhook 是服务端重组 `broker.Message` 后的
**稀疏 JSON**（`omitempty`，未用字段直接省略，timestamp 为 RFC3339 带纳秒+时区）；
内核 `NoticeMessage` 是**全字段**（显式 `null`，timestamp 为毫秒整数）。`id` 两条路都由服务端注入。

## 5. 逐项实验记录

### 5.1 timestamp 归属（判别性实验）

发送方都塞 `"timestamp": 1000000000000`（= 2001-09-09）：

| | webhook | MQTT 直发 |
|---|---|---|
| 请求体/载荷里的旧时间戳 | **被忽略**（`Request` 结构里根本没有 timestamp 字段） | **原样保留**，订阅端收到 `1000000000000` |
| 订阅端看到的 timestamp | `"2026-09-10T16:25:19.746806227+08:00"`（服务端当前时间） | `1000000000000` |
| `/messages` 里的 timestamp | `2026-09-10T16:25:19.746872789+08:00`（保存时间） | `2026-09-10T16:25:20.972154383+08:00`（保存时间） |

**推论**：客户端时间戳只影响**实时报文**，历史排序/展示一律用服务端保存时间
（`store.Manager.Save` 不接收 timestamp 参数）。

### 5.2 extra

| 方式 | 线上载荷 | 入库 |
|---|---|---|
| webhook 带 `extra` | 保留 ✅ | 保留 ✅ |
| MQTT 手工 JSON 带 `extra` | 保留 ✅（broker 不剥离） | 保留 ✅ |
| **内核 `publish`** | **无入口**（固定 `extra:null`） | — |

即：extra 的差异不在协议层，而在**内核 API 能力**（`publish(topic, content)` 只有 content）。

### 5.3 topic 校验

| 目标 topic | webhook | MQTT 直发 |
|---|---|---|
| `notice/alert` | 200 ✅ | ✅ |
| `notice/#` | **400 主题格式不合法** | **broker 立即断连**（`close` 事件，QoS1 publish 回调永不返回） |
| `$abc` | **400** | 可发 |
| 60 字节主题 | **400**（上限 50 字节） | 可发 |
| 含空格 | **400** | 可发 |

⚠️ **修正一个此前的推断**：曾以为「webhook 会把 `notice/#` 经 `topicForPublish` 转成 `notice` 再发」——
**实测是错的**。`ValidateTopic` 在校验阶段就 400 拒绝；`topicForPublish` 只对**已通过校验**的主题做兜底转换。

### 5.4 `$` 系统主题

- MQTT 直发 `$notice/probe` → **投递成功**（订阅者收到），但**不入库**
  （历史最近 5 条无此条），印证 `server/broker/broker.go:441` 的 `OnPublish` 跳过 `$` 开头主题。
- webhook：`$` 主题直接 400，发不出去。

### 5.5 压缩（300 runes > 阈值 256）

| 方式 | `content_encoding` | 载荷 |
|---|---|---|
| webhook（CLI 默认阈值 256） | `"gzip+base64"` | 204 字节 |
| MQTT 直发（内核 publish） | `"gzip+base64"` | 192 字节 |
| webhook + `--compress-min-runes 0` | 无该字段（omitempty） | 1010 字节明文 |

两边同源（都调内核 `encode_content`，阈值同为 `DEFAULT_GZIP_MIN_CHARS`=256）；
差异只是 CLI 有开关，内核 `publish` 阈值写死。

### 5.6 认证

| | webhook | MQTT |
|---|---|---|
| 正确 token | 200 | 连接成功 |
| 错误 token | **401** `{"success":false,"message":"认证失败"}` | **`Connection refused: Not authorized`** |
| 无 token | 401 | Connection refused |
| 限流 | IP + token 维度限流/封禁（`server/handlers/webhook.go:66-92`） | 连接级拒绝 |

## 6. 若把 CLI `send` 改成 MQTT 直发（影响面）

- **不变**：入库、历史 id、历史时间戳、压缩行为。
- **会丢**：`title`（需扩展内核 API）、`client` 标识、服务端时钟、topic 白名单校验、401/限流语义。
- **会得**：不依赖 server HTTP 端口、少一跳 HTTP。
- **需补**：内核 `publish` 若要支持 title/extra，需扩签名（当前 FFI/Android 也是同签名，改动会外溢到 Android）。

## 7. 附：复现脚本

**MQTT 直发探针（走真实内核）** —— `/tmp/mqttpub`
```toml
# Cargo.toml
[dependencies]
notice-mqtt = { path = "<repo>/core/notice-mqtt" }
tokio = { version = "1", features = ["rt-multi-thread", "macros", "time"] }
```
```rust
// src/main.rs —— 用法: mqttpub <host> <port> <token> <topic> <content>
use notice_mqtt::{MqttClient, MqttConfig};
#[tokio::main]
async fn main() {
    let a: Vec<String> = std::env::args().collect();
    let cfg = MqttConfig { host: a[1].clone(), port: a[2].parse().unwrap(), token: a[3].clone(),
        subscribe_topic: a[4].clone(), client_id: Some("mqttpub-probe".into()), ..Default::default() };
    let c = MqttClient::new(cfg);
    c.connect().await.unwrap();
    c.publish(&a[4], a[5].clone()).await.unwrap();
    tokio::time::sleep(std::time::Duration::from_millis(400)).await;
    let _ = c.disconnect().await;
}
```

**原始载荷抓包**（注意 `NODE_PATH` 指向 `server/web/node_modules`）
```js
const mqtt = require('mqtt')
const c = mqtt.connect('mqtt://127.0.0.1:9091', { username: 'notice123', clientId: 'probe-' + Date.now(), clean: true, reconnectPeriod: 0 })
c.on('message', (t, p, pk) => console.log(t, pk.qos, p.length, p.toString('utf8')))
c.on('connect', () => c.subscribe('notice/#', { qos: 1 }, () => console.log('sub ok')))
```
```bash
NODE_PATH=<repo>/server/web/node_modules node capture.cjs
```

**webhook 直测（含 CLI 未暴露的字段）**
```bash
curl -s -X POST http://localhost:9090/webhook \
  -H 'Authorization: Bearer notice123' -H 'Content-Type: application/json' \
  -d '{"title":"T","content":"C","timestamp":1000000000000,"extra":{"k":"v"}}'
```

**历史**
```bash
curl -s -H 'Authorization: Bearer notice123' 'http://localhost:9090/messages?page_size=5'
```

> 坑：node `mqtt` 客户端若不注册 `error` 处理器，broker 因通配符 publish 断连时会抛未捕获异常、
> 进程静默退出；且所有连接关闭后事件循环空转也会提前退出 —— 探针需 `c.on('error')` + 保活定时器。
