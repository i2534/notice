# Notice Web 端接入 WASM MQTT（M4/Phase 3/Phase 4）设计计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans. Steps use checkbox (`- [ ]`).

**Goal:** 让浏览器端用 **rust-mqtt WASM 后端**（Phase 2 的 `RustmqttBackend` wasm 分支）做真实 MQTT 连接（替换 `server/web` 里当前的 `mqtt.js`），实现在浏览器里「连接+协议」都用 Rust 内核。

**Architecture:** ① 补完 Phase 2 的 wasm 后端 M4 backlog（deadline/keepalive 用 `web_sys::Window::set_timeout`、wasm client_id 随机源、`connect_ws` 失败 `force_close`、`sleep_ms` 闭包 drop 修复）；② 暴露 `notice_mqtt::MqttClient` 到浏览器（wasm-bindgen 薄包一层 `#[wasm_bindgen]` 门面，或复用 uniffi——见 K-M1 决策）；③ `server/web` 前端把 `mqtt.js` 换成该 wasm 客户端；④ 构建 wasm + 起 broker + 真浏览器 E2E；⑤ 配置（ws/wss URL、token）+ CI wasm 构建。

**Tech Stack:** Rust (workspace `core`)、`rust-mqtt 0.5.1`(wasm)、`wasm-bindgen`/`wasm-bindgen-futures`/`web-sys`/`js-sys`、`wasm-bindgen-cli`、`vite`(前端)、`mochi` broker(server/)。。

**Spec:** `docs/superpowers/specs/2026-09-03-notice-web-wasm.md`(M4 旧方案：协议入 WASM+连接留 mqtt.js——本计划把它**推进到「连接也在 WASM」**，需要时修订该 spec)、`docs/superpowers/specs/2026-09-08-notice-mqtt-backend-abstract-design.md`(§4.4 rustmqtt 后端)。

## Global Constraints

- **前置**：依赖 Phase 1 + Phase 2（`feat/notice-mqtt-backend`）——建议先合 master 再立本分支；或在本分支续做。
- wasm 后端要求：编译到 `wasm32-unknown-unknown`；**不带 tokio**（被门控）；无网络 socket 用 `web_sys::WebSocket`；无线程用 `wasm_bindgen_futures::spawn_local`；无原生定时器用 `web_sys::Window::set_timeout`。
- 契约 deadline / keepalive 用 setTimeout（wasm）；wss vs ws（http 页面用 ws，https 用 wss；`CheckOrigin:true`）；wasm client_id 需随机源（`js_sys::Math`/`crypto.randomUUID`，勿依赖 `std::process::id()`=0）。
- 前端接入后**保留 JS 降级**（`mqtt.js` 作为 fallback，wasm 加载失败则走 JS）——沿用 M4 旧 spec 的 K8 降级设计。
- **构建前置**：本机需 `rustup target add wasm32-unknown-unknown`（simple-notice 使用系统工具链）。
- 浏览器连接测试用真实 broker（`cd server && go run .`，TCP:9091/WS:9092）+ 真浏览器（playwright/chrome-devtools）。
- broker WS 端点：`ws://127.0.0.1:9092/`（mochi，子协议 `mqtt`，token=`notice123`，username-only）。

## 文件结构与关键决策

```
core/notice-mqtt/src/backend/rustmqtt.rs   # 改：wasm 分支 + setTimeout deadline/keepalive + client_id 随机 + connect_ws force_close + sleep_ms 闭包修复
core/notice-mqtt/src/backend/ws_transport.rs  # 改：wss 支持、失败 force_close
core/notice-web/   # 可选：若走 uniffi 导出，把 MqttClient 加入导出面；否则新增 wasm-bindgen 包层
server/web/        # 改：src/lib/mqtt.js 换 wasm 客户端（含降级）；scripts/gen-wasm.sh；package.json 引 wasm 产物；vite 配置
rust-toolchain.toml / Cargo.toml   # wasm-bindgen-cli 版本匹配；wasm32 target
.gitlab-ci.yml    # wasm 构建冒烟阶段
```

**K-M1（关键决策）：如何把 `notice_mqtt::MqttClient` 暴露给浏览器？** —— A) `wasm-bindgen` 薄门面包一层（`#[wasm_bindgen] pub struct WasmMqttClient` 包装 MqttClient，暴露 connect/publish/state/session_resumed/set_listener 回调；订阅由 cfg.subscribe_topic 在 connect 时自动完成，门面无独立 subscribe，不单独暴露）；B) 复用 uniffi/ubrn 导出（需把 MqttClient 的 async+回调做成 uniffi 友好面，改动大）。**建议 A**（简单、直接、无 uniffi async/回调复杂性；M4 旧 spec 的 ubrn 路线是给 `notice-web` protocol 面的，MQTT 连接面用 wasm-bindgen 更贴切）。
## Task M4-1: wasm 后端补全（deadline/keepalive 定时器 + client_id 随机 + connect_ws 修复 + sleep_ms 闭包）

**Files:** `core/notice-mqtt/src/backend/rustmqtt.rs`、`core/notice-mqtt/src/backend/ws_transport.rs`、`core/notice-mqtt/src/lib.rs`（Step 2 的 `make_client_id` 位于 lib.rs，wasm 随机源必须改那里）

- [ ] **Step 1**：给 wasm 主循环加契约 deadline + keepalive，用 `web_sys::Window::set_timeout`（原生用 tokio `sleep`）。**主循环 `main_loop` 的 `select` 必须增第三分支**：`sleep` 到 `min(next_ping, 最早 contract deadline)`；醒来后 ① `sweep_contracts()`——deadline 已过的契约回 Err/false 但**保留连接**（与 native `sweep_contracts` 语义一致，不回退状态）；② `maybe_ping()`——发 PINGREQ，失败走 `on_connection_lost()`。`Contract` 枚举需补 `deadline` 字段。
  `sleep_ms` 修复：**必须保存 `set_timeout` 返回的 handle，并在 future 被 drop 时 `clear_timeout_with_handle` 取消定时器**——现有 bug 是自动重连分支 `select(cmd_rx.next(), sleep_ms(...))` 中 cmd_rx 先到会 drop sleep_ms future（内部 `Closure`），但 JS 定时器已注册，之后触发抛 「closure invoked after being dropped」；仅「触发后再释放」不够，必须可取消。
- [ ] **Step 2**：`make_client_id` 在 wasm 下用随机源（`js_sys::Math::random()` / `crypto.randomUUID`），勿依赖 `std::process::id()`=0；`RustmqttBackend::new` 在 wasm 传随机+前缀 client_id。
- [ ] **Step 3**：`WsTransport::connect` **失败路径内部**清理（`ws.close()` + 清 `onopen/onmessage/onerror/onclose` handler）——注意失败时 `WsTransport` 未构造，actor 侧没有 client 可 `force_close`，清理必须在 `connect` 内做；支持 wss（https 页面用 `wss://`，http 用 `ws://`，据 `window.location.protocol` 或配置）。
- [ ] **Step 4**：编译冒烟：`cargo build -p notice-mqtt --no-default-features --features backend-rustmqtt --target wasm32-unknown-unknown`（应零警告）。commit。

## Task M4-2: 暴露 `notice_mqtt::MqttClient` 到浏览器（wasm-bindgen 薄门面，K-M1=A）

**Files:** 新增 `core/notice-mqtt/src/wasm.rs`；`core/notice-mqtt/src/lib.rs`（挂 `mod wasm;`）；`Cargo.toml` 加 `wasm-bindgen` 依赖 + `[lib] crate-type` 补 `cdylib`（注：**`wasm-bindgen` 0.2.118 无 `async` feature**——`#[wasm_bindgen] async fn` 是它内建能力，依赖 `wasm-bindgen-futures`，后者已在 `backend-rustmqtt` 依赖中）

**接口契约（JS 侧，M4-3 按此消费，不得漂移）：**
- `new(host, port, token, topic, client_id_prefix)` → `WasmMqttClient`
- `await connect()` / `await disconnect()` / `await publish(topic, content)` → Promise<boolean>
- `state()` → string（`disconnected`/`connecting`/`connected`/`reconnecting:<n>`）
- `session_resumed()` → boolean
- `set_listener(on_message, on_state)`：`on_message(topic, messageJson, rawText)`、`on_state(state)`（JS 回调；内部 adapter impl `MqttEventListener`）

- [ ] **Step 1**：`#[wasm_bindgen] pub struct WasmMqttClient` 包装 `MqttClient`（Arc/Clone）；暴露 `new(host, port, token, topic, client_id_prefix)`、`connect()/disconnect()/publish(topic, content)/state()/session_resumed()`；**门面 async 方法用 `#[wasm_bindgen] async fn`（返回 Promise；wasm-bindgen 内建支持、无需 feature，依赖 `wasm-bindgen-futures`——已在 `backend-rustmqtt` 依赖中）**；`set_listener` 用 JS 回调（`js_sys::Function`/Closure）把 on_message/on_state 回调到 JS；`notice-mqtt` 的 `[lib] crate-type` 需补 `cdylib`（当前为纯 rlib，wasm-bindgen 导出前提）。
- [ ] **Step 2**：`cargo build --target wasm32-unknown-unknown --no-default-features --features backend-rustmqtt`；`wasm-bindgen --target web --out-dir ...`（版本匹配 0.2.118）；产出 `.wasm`+`.js`。集成到 `server/web` 构建链（`scripts/gen-wasm.sh`）。

## Task M4-3: `server/web` 前端把 `mqtt.js` 换成 wasm 客户端（含 JS 降级）

**Files:** `server/web/src/lib/mqtt.js`、新增 `server/web/src/lib/mqtt-wasm.js`（wasm 加载/降级）、`server/web/src/lib/store.js`（如需）、`package.json`、`vite.config.js`（**注意实际是 .js 不是 .ts**）、`scripts/gen-wasm.sh`（如需）

**M4-2 产出与集成方式（实测 index.d.ts，M4-3 按此消费）：**
- 产物：`server/web/generated/mqtt-wasm/{index.js, index_bg.wasm}`（已 gitignore）。
- 导出：`WasmMqttClient`（`new(host,port,token,topic,client_id_prefix)`、`connect()/disconnect()/publish(topic,content)` → `Promise<boolean>`、`state()` → `disconnected|connecting|connected|reconnecting:<n>`、`session_resumed()`、`set_listener(on_message,on_state)`）+ `default __wbg_init`。
- **init 必须显式传 wasm URL**（gen-wasm.sh 用了 `--omit-default-module-path`）：`import init,{WasmMqttClient} from "../../generated/mqtt-wasm/index.js"; import wasmUrl from "../../generated/mqtt-wasm/index_bg.wasm?url"; await init({module_or_path: wasmUrl})`（与现有 `wasm.js` 里 uniffi 的 `initAsync({module_or_path: wasmPath})` 同模式）。
- **`set_listener` 两个回调均必传**（契约钉死）：只关心消息时须传 no-op（如 `() => {}`），不要传 null/undefined 依赖宽容。
- **保留 JS 降级**：沿用 `src/lib/wasm.js` 既有模式（`ensureWasm`/`wasmReady`/`initFailed`）；wasm 加载或 init 失败则回退 `mqtt.js` 原实现。

- [ ] **Step 1**：`mqtt.js` 的 `connect/on_message/on_state` 改为调 `WasmMqttClient`；保留 `mqtt.js` 作为降级（`wasmReady` 标志；wasm 加载/初始化失败则回退 JS）。协议解码（`decodeNoticeMqttPayloadIfEncoded`/`normalizeMessagePayload`，M4 旧 spec 协议面）可复用/保留。
- [ ] **Step 2**：前端 `npm run build` 前先生成 wasm（`gen-wasm.sh`）；vite 正确 serve `.wasm`/`.js`（`.wasm` MIME `application/wasm`）。

## Task M4-4: 浏览器 E2E（真连 broker）

- [ ] **Step 1**：`cd server && go run . &`（TCP:9091 / WS:9092）；`npm run dev` 起前端。
- [ ] **Step 2**：用真浏览器打开页面：登录（token）→ 发布 → 订阅回调收到 → 状态 Connected/消息回调；断言无 「closure invoked after being dropped」 噪音、无 `mqtt.js` 降级（wasm 生效）。
- [ ] **Step 3**：验证会话恢复（断连重连后 session_present）；wss 在本地无 https 环境时**不做端到端**，仅验 `connect_ws` 的 URL 按 `window.location.protocol` 切换 ws/wss（单测/配置层面）。commit。

## Task M4-5: 配置 + CI + 降级 + 文档

- [ ] **Step 1**：`MqttConfig`/前端配置接入 broker URL（ws/wss）+ token + topic；wasm client_id 前缀。
- [ ] **Step 2**：`.gitlab-ci.yml` 加 wasm 构建冒烟阶段（`cargo build --target wasm32-unknown-unknown --no-default-features --features backend-rustmqtt`）。
- [ ] **Step 3**：保留 JS 降级；更新 README/接口；修订 2026-09-03 spec 或补充分册。

---
## 实施顺序 / 前置

- M4-1（补 wasm 后端）→ M4-2（wasm-bindgen 暴露）→ M4-3（前端接入）→ M4-4（浏览器 E2E）→ M4-5（配置/CI/降级/文档）。
- **前置依赖 Phase 1+2**；建议先合 `feat/notice-mqtt-backend` 再开本分支，或本分支续做。
- 关键决策 K-M1（wasm-bindgen vs uniffi）开工前确认；本计划按 「wasm-bindgen 薄门面」 写。
