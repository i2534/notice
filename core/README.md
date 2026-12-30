# notice-core

`notice` 的 Rust 内核 workspace,三个 crate:

| crate | 职责 |
|---|---|
| `notice-protocol` | wire 模型、gzip+base64 编解码、嵌套展开、topic 常量/校验(零 IO) |
| `notice-mqtt` | MQTT 客户端:**默认后端 rust-mqtt**(原生与浏览器 wasm 同一实现),可选后端 `backend-rumqtt`(rumqttc-v5-next);连接/重连/发布/订阅/状态机(原生为进程级 tokio Runtime) |
| `notice-ffi` | UniFFI 导出面:内置 `uniffi-bindgen` 生成 Kotlin/Web bindings |

设计见 `../docs/superpowers/specs/` 下的设计规格。

## 客户端 MQTT 库统一约定(单一权威定义)

> 全仓库关于「各客户端用哪个 MQTT 库」以本节为准;其它文档(含历史 spec/plan/note)如有冲突,以本节为准。

- **唯一实现**:`core/notice-mqtt`(本 workspace 的 crate),对外提供 `MqttClient` 与 `trait MqttBackend`;
  各端只依赖该 crate,不直接依赖任何 MQTT 库。
- **默认且唯一启用的底层库**:`rust-mqtt 0.5.1`(`default = ["backend-rustmqtt"]`)。
- **传输能力**:`notice-mqtt` 原生侧支持 `tcp` / `tls`(mqtts)/ `ws` / `wss`,由 `MqttConfig.transport`(`MqttTransport`,默认 `Tcp`)选择;浏览器 wasm 侧恒为 WS(按 `location.protocol` 选 `ws`/`wss`);`backend-rumqtt` 与 wasm 分支**忽略**该字段。

| 端 | 依赖链 | 底层 MQTT 库 |
|---|---|---|
| CLI(`listen`) | `client/cli` → `notice-mqtt` | `rust-mqtt 0.5.1` |
| Android | `client/android` → `libnotice_ffi.so`(`notice-ffi`)→ `notice-mqtt` | `rust-mqtt 0.5.1` |
| Web(主路径) | wasm(`notice-mqtt` backend-rustmqtt)→ `WasmMqttClient` | `rust-mqtt 0.5.1` |
| Web(降级路径) | `server/web/src/lib/mqtt.js` | MQTT.js(`mqtt ^5.15.1`) |

**例外与边界**

1. Web 保留 **MQTT.js 降级**:仅当 wasm 产物加载/init 失败、或 brokerUrl 非 ws/wss 时启用;
   两条路径共用同一归一/去重/通知链路(详见 `../server/web/README.md`)。
2. `backend-rumqtt`(`rumqttc-v5-next 0.34.0`)是**非默认可选后端**,仅用于行为等价回归/对照(本机手动跑;平台 CI 已停用),
   任何客户端的默认构建都不启用;两后端互斥,不支持 `--all-features`。
3. CLI 的 `send` 走 **HTTP webhook**,不经 MQTT;只有 `listen` 使用内核 `MqttClient`。
4. 服务端 `../server/` 内嵌 **mochi-mqtt**,是 broker(消息中枢),不是客户端库。

**自查方式(可复现)**

```bash
grep -n 'default = \["backend-rustmqtt"\]' core/notice-mqtt/Cargo.toml
grep -n 'name = "rust-mqtt"' -A1 core/Cargo.lock client/cli/Cargo.lock
grep -rn 'backend-rumqtt' core/notice-mqtt/          # 仅可选后端,默认不启用
```

## 测试

先起本地 broker(mochi-mqtt),再跑全量测试:

```bash
cd ../server && go run . &   # 本地 broker(mochi-mqtt,仓库内 server)
cd ../core && cargo test --workspace
```

契约测试见 `notice-protocol/tests/contract.rs`;认证:username=token、不设 password(mochi 拒绝空 password)。

断线重连验收为半自动测试(`notice-mqtt/tests/mqtt_integration.rs` 中 `#[ignore]`),运行方式:

```bash
cd ../core && NOTICE_TEST_RECONNECT=1 cargo test -p notice-mqtt --test mqtt_integration reconnect_after_broker_restart -- --ignored --nocapture
```

按提示在窗口期内手动重启 broker 后观察重连;详细步骤见测试代码注释。
