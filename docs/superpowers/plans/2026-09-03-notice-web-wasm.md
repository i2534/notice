# Notice Web 接入 WASM（M4）Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 在 `server/web/` 用 wasm（`notice-protocol` 内核）替换 `utils.js` 里三套重复的协议编解码/归一化逻辑（`decodeNoticeMqttPayloadIfEncoded`/`gzipBase64Encode`/`normalizeMessagePayload`），并保留 `mqtt.js` 作为 MQTT 传输层、以 wasm.js 内的 JS 实现作为 wasm 未就绪时的降级。

**Architecture:** `notice-web`（`core/notice-web`，protocol-only uniffi/ntp-ffi crate）经 `#[final_export]` 暴露协议自由函数（`ntwDecodePayload`/`ntwEncodeContent`/`ntwDefaultMinChars`/`ntwIsValidPublishTopic`）；`ubrn build web` + `wasm-bindgen` 生成 TS 绑定 + wasm 包；前端新增自包含 `wasm.js`（JS 降级实现内联 + `ensureWasm()` 命中 wasm 否则走内部 JS），`mqtt.js`/`SendPanel.svelte` 改走它，`normalizeAndCategorize`（utils.js）async 化并经 wasm.js 归一；CI 用独立 rust job 生成 wasm 绑定。

**Tech Stack:** Rust（`notice-protocol` + `ntp-ffi-protocol` v0.0.5 + `uniffi` 0.31）、`ubrn`（`uniffi-bindgen-react-native` 0.31.0-3 + `@ubjs/core`）、`wasm-bindgen` 0.2.118、Svelte/Vite（`server/web`）。

**Spec:** `docs/superpowers/specs/2026-09-03-notice-web-wasm.md`。**PoC 已验证**（spec §7/§9）：free-fn 导出 `ntw*`(camelCase/Ntw 前缀/字段 camelCase/`extra` 为 Map/`timestampMs` 为 bigint)、`v0.0.5` wasm32+`ffi_uniffi` 编译、直接 ubrn+wasm-bindgen 产物需 `?url` 且浏览器跑通。

## Global Constraints

- `ntp-ffi-protocol` 钉 `ssh://git@ksogitlab.kso.net/inner-source/individual/ntp-ffi.git` `tag = "v0.0.5"`（与 core 一致）；`uniffi = "=0.31.0"`；`wasm-bindgen = "=0.2.118"`（经 `Cargo.patch.toml`）。
- `notice-web` **protocol-only**：依赖 `notice-protocol` + `ntp-ffi-protocol`(ffi_uniffi) + `uniffi`(optional)，**不依赖 `notice-mqtt`**；`crate-type = ["cdylib","staticlib","rlib"]`；`[features] ffi_uniffi = ["ntp-ffi-protocol/ffi_uniffi","dep:uniffi"]`。
- 导出面仅协议；`#[final_export]` 参数一律 `String`（`&str` 不被宏接受）；无 `Result`/`NoticeError`；FFI prefix `Ntw`。
- 前端 `timestampMs` 为 `bigint` 须 `Number()`；`extra` 为 `Map` 读取须 `Object.fromEntries`；TS 字段 camelCase（`contentEncoding`/`timestampMs`）。
- `normalizeAndCategorize` async（经 wasm.js 归一）；**所有调用点须 `await`/`Promise.all`**（`mqtt.js:49`、`Topbar.svelte:50`、`AuthenticatedLayout.svelte:48/:100`）。
- wasm 未就绪时降级 wasm.js 内的 JS 实现；`mqtt.js` 负责 MQTT 传输，**不迁移为 wasm**。
- `package.json` **无 `typecheck` script**；`build` 保持 `vite build`，生成 wasm 为独立脚本/CI job。
- 提交信息使用简体中文。

## 文件结构

```
core/notice-web/Cargo.toml            # 新建(protocol-only uniffi/ntp-ffi crate)
core/notice-web/src/lib.rs            # 新建:#[final_export] 协议面(prefix Ntw;单测内联,无集成测试目录)
core/Cargo.toml                       # 修改:members 增 "notice-web"
core/Cargo.lock                       # 修改:cargo 重解析
server/web/Cargo.patch.toml           # 新建:钉 wasm-bindgen =0.2.118 + [profile.release] opt-level=s
server/web/ubrn.config.yaml           # 新建:ubrn build web 配置
server/web/scripts/gen-wasm.sh        # 新建:ubrn + cargo build wasm + wasm-bindgen + ?url 转换
server/web/package.json               # 修改:deps+@ubjs/core;devDeps+uniffi-bindgen-react-native;scripts+generate:wasm/build:wasm
server/web/.gitignore                 # 修改:忽略 generated/ 与 wasm-target
server/web/src/lib/wasm.js            # 新建:自包含 wasm 封装(内联 JS 降级 + ensureWasm + 三函数)
server/web/src/lib/utils.js           # 修改:三函数迁出(删);normalizeAndCategorize async 化(import wasm.js);保留 topicForPublish 等
server/web/src/lib/mqtt.js            # 修改:解码/归一走 wasm.js;topicForPublish/normalizeAndCategorize 保留 utils.js;await 化
server/web/src/components/layout/Topbar.svelte          # 修改:normalizeAndCategorize 调用 await/Promise.all
server/web/src/components/layout/AuthenticatedLayout.svelte  # 修改:同左(2 处)
server/web/src/components/send/SendPanel.svelte  # 修改:发送压缩走 wasm.js(wasm 就绪直采 contentEncoding)
server/web/src/lib/utils.test.ts      # 修改:金样本迁移(三函数迁 wasm.js;normalizeAndCategorize async;id/timestamp/阈值)
.gitlab-ci.yml                        # 修改:rust-kernel 增 notice-web;独立 rust job 生成 wasm;web-build 依赖它
```

---

### Task 1: `core/notice-web` crate（协议导出面）

**Files:**
- Create: `core/notice-web/Cargo.toml`
- Create: `core/notice-web/src/lib.rs`
- Modify: `core/Cargo.toml:3`（members 增 `"notice-web"`）
- Test: 单测内联于 `lib.rs`（无独立集成测试目录）

**Interfaces:**
- Consumes: `notice_protocol::model::{parse_payload,encode_content}`、`notice_protocol::DEFAULT_GZIP_MIN_CHARS`、`notice_protocol::is_valid_publish_topic`。
- Produces: `notice-web` crate 导出 `ntwDecodePayload(raw: String)->NoticeMessageWasm`、`ntwEncodeContent(content: String, min_chars: u32)->EncodeResult`、`ntwDefaultMinChars()->u32`、`ntwIsValidPublishTopic(t: String)->bool`;类型 `NoticeMessageWasm`/`EncodeResult`。

- [ ] **Step 1: 使 wasm32 编译失败(先有门禁)**

Run: `cd core && cargo build -p notice-web --features ffi_uniffi --target wasm32-unknown-unknown`
Expected: `error: package \`notice-web\` not found in workspace ...`

- [ ] **Step 2: 建 `core/notice-web/Cargo.toml`**

```toml
[package]
name = "notice-web"
version = "0.1.0"
edition = "2021"
license = "MIT"
publish = false
description = "Web/WASM 协议导出面(protocol-only,uniffi/ntp-ffi;不含 MQTT)"

[lib]
crate-type = ["cdylib", "staticlib", "rlib"]

[features]
default = []
ffi_uniffi = ["ntp-ffi-protocol/ffi_uniffi", "dep:uniffi"]

[dependencies]
notice-protocol = { path = "../notice-protocol" }
ntp-ffi-protocol = { workspace = true }
serde_json = { workspace = true }
uniffi = { workspace = true, optional = true }
```
> 注:core 无 `[workspace.package]`/`[workspace.lints]`,故一律字面量 + 无 `[lints] workspace = true`(与 notice-ffi 同构)。

- [ ] **Step 3: 建 `core/notice-web/src/lib.rs`**

```rust
//! Web/WASM 协议导出面:把 notice-protocol 的编解码/归一化暴露给 JS(经 uniffi/ntp-ffi)。
//! protocol-only:不依赖 notice-mqtt(其 rumqttc/tokio/mio 无法编译到浏览器 wasm)。
//! PoC 已验证(v0.0.5,free-fn #[final_export],TS 导出为 Ntw 前缀 + camelCase)。

use std::collections::HashMap;

use ntp_ffi_protocol::{ffi_setup, final_export};
use notice_protocol::model::{encode_content as proto_encode, parse_payload as proto_parse};
use notice_protocol::DEFAULT_GZIP_MIN_CHARS;

ffi_setup!(prefix = "Ntw", extern_types {});

/// 消息(FFI DTO;extra 用 HashMap<String,String>,转换规则与 notice-ffi dto.rs 一致)。
#[final_export]
#[derive(Clone)]
pub struct NoticeMessageWasm {
    pub title: String,
    pub content: String,
    pub content_encoding: Option<String>,
    pub extra: HashMap<String, String>,
    pub timestamp_ms: i64,
    pub client: Option<String>,
    pub id: Option<String>,
}

/// 发送压缩结果。
#[final_export]
#[derive(Clone)]
pub struct EncodeResult {
    pub content: String,
    pub content_encoding: Option<String>,
}

/// 解析 JSON payload → gzip 解码 → 嵌套展开 → 归一化消息。内核 parse_payload 永不失败,故不返回 Result。
#[final_export]
pub fn decode_payload(raw: String) -> NoticeMessageWasm {
    let m = proto_parse(raw.as_bytes());
    let extra = m.extra.map(|v| match v {
        serde_json::Value::Object(o) => o.into_iter()
            .map(|(k, v)| (k, v.to_string().trim_matches('"').to_string()))
            .collect::<HashMap<_, _>>(),
        serde_json::Value::String(s) => HashMap::from([("value".into(), s)]),
        other => HashMap::from([("value".into(), other.to_string())]),
    }).unwrap_or_default();
    NoticeMessageWasm {
        title: m.title, content: m.content, content_encoding: m.content_encoding,
        extra, timestamp_ms: m.timestamp.0, client: m.client, id: m.id,
    }
}

/// 发送压缩:按内核阈值语义(gzip+base64)。
#[final_export]
pub fn encode_content(content: String, min_chars: u32) -> EncodeResult {
    let (c, enc) = proto_encode(content, min_chars as usize);
    EncodeResult { content: c, content_encoding: enc }
}

#[final_export]
pub fn default_min_chars() -> u32 { DEFAULT_GZIP_MIN_CHARS as u32 }

#[final_export]
pub fn is_valid_publish_topic(t: String) -> bool { notice_protocol::is_valid_publish_topic(&t) }

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn roundtrip_encode_decode() {
        let long = "通知内容 ".repeat(80);
        let enc = encode_content(long.clone(), 256);
        assert_eq!(enc.content_encoding.as_deref(), Some("gzip+base64"));
        let dec = decode_payload(format!(r#"{{"title":"t","content":{},"content_encoding":"gzip+base64","timestamp":1700000000000,"client":"web","id":1}}"#,
            serde_json::to_string(&enc.content).unwrap()));
        assert_eq!(dec.content, long);
        assert_eq!(dec.timestamp_ms, 1700000000000);
        assert_eq!(dec.id.as_deref(), Some("1"));
    }

    #[test]
    fn nested_unfold() {
        let nested = decode_payload(r#"{"title":"外层","content":"{\"title\":\"内层\",\"content\":\"深层\"}"}"#.into());
        assert_eq!(nested.title, "内层");
        assert_eq!(nested.content, "深层");
    }
}
```
> 注:单测在 `#[cfg(test)] mod tests` 内,不建 `tests/` 目录(避免空目录)。

- [ ] **Step 4: 加入 core workspace + 解析**

Modify `core/Cargo.toml`: `members = ["notice-protocol", "notice-mqtt", "notice-ffi", "notice-web"]`。

Run: `cd core && cargo generate-lockfile`
Expected: 解析成功;`Cargo.lock` 增 `notice-web`。

- [ ] **Step 5: 验证 native + wasm32(含无 feature 冒烟,防 derive 缺失)**

Run:
```bash
cd core && cargo build -p notice-web --features ffi_uniffi   # 无 feature 冒烟:确认 #[final_export] DTO 仅需 Clone,无需其它
cd core && cargo test -p notice-web --features ffi_uniffi --locked
cd core && cargo build -p notice-web --features ffi_uniffi --target wasm32-unknown-unknown
```
Expected: 均通过/`Finished`;若 uniffi 宏对 struct 有额外 derive 要求,按报错补(如 `Debug`)。

- [ ] **Step 6: 回归 workspace**

Run: `cd core && cargo test --workspace` | Expected: 全过;`notice-web` 单测含入;broker 依赖测试自动 SKIP。

- [ ] **Step 7: 提交**

```bash
git add core/notice-web core/Cargo.toml core/Cargo.lock
git commit -m "feat(core): notice-web 协议导出面——wasm32 可编的 ntp-ffi/uniffi 协议层(prefix Ntw)"
```

---

### Task 2: `server/web` ubrn 构建链 + 生成 wasm 绑定

**Files:**
- Create: `server/web/Cargo.patch.toml`
- Create: `server/web/ubrn.config.yaml`
- Create: `server/web/scripts/gen-wasm.sh`
- Modify: `server/web/package.json`
- Modify: `server/web/.gitignore`
- Test: 生成产物 `server/web/generated/index.web.ts` + `generated/ts/wasm-bindgen/*`

**Interfaces:**
- Consumes: Task 1 的 `notice-web` crate。
- Produces: `server/web/generated/index.web.ts`(`uniffiInitAsync` + `ntw*` 函数 + 命名空间默认导出),`generated/ts/wasm-bindgen/{index.js,index_bg.wasm}`。

- [ ] **Step 1: 建 `server/web/Cargo.patch.toml`**

```toml
[dependencies]
# Must match the locally invoked wasm-bindgen CLI's unstable schema version.
wasm-bindgen = "=0.2.118"

[profile.release]
opt-level = "s"
```

- [ ] **Step 2: 建 `server/web/ubrn.config.yaml`**

```yaml
rust:
  directory: ../..
  manifestPath: core/notice-web/Cargo.toml
web:
  manifestPath: generated/wasm/Cargo.toml
  manifestPatchFile: Cargo.patch.toml
  wasmCrateName: notice-web-wasm
  features: [ffi_uniffi]
  workspace: false
  target: web
  tsBindings: generated/ts
  entrypoint: generated/index.web.ts
```

- [ ] **Step 3: 建 `server/web/scripts/gen-wasm.sh`(chmod +x)**

```bash
#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
node_modules/.bin/ubrn build web --and-generate --no-wasm-pack
CARGO_TARGET_DIR="$PWD/generated/wasm-target" \
  cargo build --manifest-path generated/wasm/Cargo.toml --release --target wasm32-unknown-unknown
WASM="$PWD/generated/wasm-target/wasm32-unknown-unknown/release/notice_web_wasm.wasm"
[ -f "$WASM" ] || { echo "missing $WASM"; exit 1; }
wasm-bindgen --target web --omit-default-module-path --out-name index \
  --out-dir generated/ts/wasm-bindgen "$WASM"
sed -i "s|index_bg.wasm'|index_bg.wasm?url'|g" generated/index.web.ts
echo "gen-wasm done"
```

- [ ] **Step 4: 依赖与脚本**

Modify `server/web/package.json`:
- `dependencies` 增 `"@ubjs/core": "0.31.0-3"`。
- `devDependencies` 增 `"uniffi-bindgen-react-native": "0.31.0-3"`。
- `scripts` 增 `"generate:wasm": "bash scripts/gen-wasm.sh"` 与 `"build:wasm": "npm run generate:wasm && npm run build"`；**`build` 保持 `vite build`**（不引 typecheck——package.json 无此 script）。

Run: `cd server/web && npm install`(更新 lock)。
Expected: `@ubjs/core`/`uniffi-bindgen-react-native` 安装;`node_modules/.bin/ubrn` 存在;`package-lock.json` 更新;`build:wasm` 为本地一次性入口。

- [ ] **Step 5: `.gitignore` 忽略生成产物 + 开发前置说明**

Modify `server/web/.gitignore`: 追加
```
generated/
```
说明:wasm 绑定为构建产物不入库;本地 `npm run dev`/`npm run build` 前须先 `npm run generate:wasm`(否则 wasm.js 顶层静态 import 解析失败)。

- [ ] **Step 6: 生成绑定并验证**

Run: `cd server/web && npm run generate:wasm`
Expected: `generated/index.web.ts` 存在(含 `ntw*` 具名导出、`uniffiInitAsync`、默认导出命名空间);`generated/ts/wasm-bindgen/{index.js,index_bg.wasm}` 存在;`generated/index.web.ts` 中 wasm import 已带 `?url`。

- [ ] **Step 7: 提交**

```bash
git add server/web/Cargo.patch.toml server/web/ubrn.config.yaml server/web/scripts/gen-wasm.sh
git add server/web/package.json server/web/package-lock.json server/web/.gitignore
git commit -m "chore(web): ubrn 生成 notice-web wasm 绑定(含 ?url 资产处理)"
```

---

### Task 3: 前端接入（自包含 wasm.js + 三处调用点 + async 化 + 测试迁移）

**Files:**
- Create: `server/web/src/lib/wasm.js`
- Modify: `server/web/src/lib/utils.js`
- Modify: `server/web/src/lib/mqtt.js`
- Modify: `server/web/src/components/layout/Topbar.svelte`
- Modify: `server/web/src/components/layout/AuthenticatedLayout.svelte`
- Modify: `server/web/src/components/send/SendPanel.svelte`
- Modify: `server/web/src/lib/utils.test.ts`
- Test: `server/web` vitest/playwright

**Interfaces:**
- Consumes: Task 2 的 `generated/index.web`(`uniffiInitAsync`,`ntwDecodePayload`,`ntwEncodeContent`,`ntwDefaultMinChars`)。
- Produces: `wasm.js` 导出 `ensureWasm`,`normalizeMessagePayload(msg)`,`decodeNoticeMqttPayloadIfEncoded(msg)`,`gzipBase64Encode(plain)`。

- [ ] **Step 1: 建自包含 `server/web/src/lib/wasm.js`（JS 降级内联,不再 import utils.js,避免循环依赖）**

```js
// M4:协议层经 wasm(notice-protocol);wasm 未就绪时降级用本文件的 JS 实现。
// 自包含:不 import utils.js,避免 utils.js↔wasm.js 循环依赖。
import { uniffiInitAsync, ntwDecodePayload, ntwEncodeContent, ntwDefaultMinChars } from '../../generated/index.web'

const NOTICE_CONTENT_ENCODING_GZIP_B64 = 'gzip+base64'

let wasmReady = false
let initFailed = false
let initPromise = null

export async function ensureWasm() {
  if (wasmReady) return true
  if (initFailed) return false
  if (!initPromise) {
    initPromise = (async () => {
      try { await uniffiInitAsync(); wasmReady = true }
      catch (e) { console.warn('[wasm] init failed, fallback to JS:', e); initFailed = true }
    })()
  }
  await initPromise
  return wasmReady
}

// —— JS 降级实现(与 utils.js 原实现一致)——
async function jsDecode(msg) {
  if (!msg || msg.content_encoding !== NOTICE_CONTENT_ENCODING_GZIP_B64 || msg.content == null) return msg
  if (typeof DecompressionStream === 'undefined') return msg
  try {
    const b64 = String(msg.content); const binStr = atob(b64)
    const bytes = new Uint8Array(binStr.length); for (let i = 0; i < binStr.length; i++) bytes[i] = binStr.charCodeAt(i)
    const ds = new DecompressionStream('gzip'); const buf = await new Response(new Blob([bytes]).stream().pipeThrough(ds)).arrayBuffer()
    const out = { ...msg }; delete out.content_encoding; out.content = new TextDecoder('utf-8').decode(buf); return out
  } catch { return msg }
}
function jsNormalize(msg) {
  let c = msg.content
  if (c && typeof c === 'object' && (c.title !== undefined || c.content !== undefined)) {
    const out = { title: c.title, content: c.content, client: c.client, timestamp: c.timestamp }
    if (msg.topic) out.topic = msg.topic
    if (msg.id != null && msg.id !== '') out.id = msg.id
    return out
  }
  const raw = (c != null) ? String(c).trim().replace(/^\uFEFF/, '') : ''
  if (raw.length < 10) return msg
  const start = raw.indexOf('{'); if (start === -1) return msg
  const end = raw.lastIndexOf('}'); if (end <= start) return msg
  const substr = raw.slice(start, end + 1)
  if (!substr.includes('"content"') && !substr.includes('"title"')) return msg
  try { const parsed = JSON.parse(substr)
    if (parsed && (parsed.title !== undefined || parsed.content !== undefined)) {
      if (msg.topic) parsed.topic = msg.topic
      if (msg.id != null && msg.id !== '') parsed.id = msg.id
      return parsed }
  } catch {}
  return msg
}
async function jsEncode(plain) {
  if (typeof CompressionStream === 'undefined') return null
  try {
    const utf8 = new TextEncoder().encode(plain)
    const buf = await new Response(new Blob([utf8]).stream().pipeThrough(new CompressionStream('gzip'))).arrayBuffer()
    const bytes = new Uint8Array(buf); let bin = ''
    for (let i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i])
    return btoa(bin)
  } catch { return null }
}

// 收包归一:wasm 就绪用 ntwDecodePayload(含解码+嵌套展开)+字段回填,否则 JS。
export async function normalizeMessagePayload(msg) {
  if (await ensureWasm()) {
    const norm = ntwDecodePayload(JSON.stringify(msg))
    return {
      title: norm.title, content: norm.content, contentEncoding: norm.contentEncoding,
      extra: Object.fromEntries((norm.extra || new Map())),
      timestamp: Number(norm.timestampMs), client: norm.client,
      id: msg.id ?? norm.id, topic: msg.topic,
    }
  }
  return jsNormalize(msg)
}
// 解压:wasm 就绪时 decode_payload 已含解码,此处原样返回交由 normalize;否则 JS。
export async function decodeNoticeMqttPayloadIfEncoded(msg) {
  if (await ensureWasm()) return msg
  return jsDecode(msg)
}
// 发送压缩:wasm 就绪用 ntwEncodeContent(内核 256 标量/字节判据),否则 JS。
export async function gzipBase64Encode(plain) {
  if (await ensureWasm()) {
    const enc = ntwEncodeContent(plain, ntwDefaultMinChars())
    return enc.contentEncoding ? enc.content : null
  }
  return jsEncode(plain)
}
```
> 注:`id: msg.id ?? norm.id`(外层 id 透传——wasm 把数字 id 字符串化,故用外层优先);`gzipBase64Encode` 语义与 JS 版有差(wasm 按内核判据,可能返回 null),调用方据此处理(见 Step 4)。

- [ ] **Step 2: `mqtt.js` 改动(最小 diff)**

Modify `server/web/src/lib/mqtt.js`:
- 第 4 行 import 改为:从 `./wasm.js` 取 `normalizeMessagePayload`、`decodeNoticeMqttPayloadIfEncoded`;从 `./utils.js` 取 `topicForPublish`、`normalizeAndCategorize`。
```js
import { normalizeMessagePayload, decodeNoticeMqttPayloadIfEncoded } from './wasm.js'
import { topicForPublish, normalizeAndCategorize } from './utils.js'
```
- 第 46-47 行改为 `await`(消息处理器已是 async):
```js
msg = await decodeNoticeMqttPayloadIfEncoded(msg)      // wasm 时原样返回
msg = await normalizeMessagePayload(msg)               // wasm/JS 归一
```
- 第 49 行 `const newMsg = normalizeAndCategorize({...})` 改为 `const newMsg = await normalizeAndCategorize({...})`(async 化)。
- 保留 `__auth_check__` 守卫与 `topicForPublish`/`normalizeAndCategorize` 调用(不再重复声明 `normTopic`)。

- [ ] **Step 3: `utils.js` 异步化 `normalizeAndCategorize` + 三函数迁出**

Modify `server/web/src/lib/utils.js`:
- 删除 `decodeNoticeMqttPayloadIfEncoded`/`gzipBase64Encode`/`normalizeMessagePayload`(已迁 wasm.js)。
- 顶部 `import { normalizeMessagePayload } from './wasm.js'`。
- `normalizeAndCategorize` 改 async:`export async function normalizeAndCategorize(msg)` 且内部 `const normalized = await normalizeMessagePayload({ ... })`;用 `{ ...normalized, id: msg.id, unread: ..., cat: ... }`(**`id: msg.id` 放 spread 之后**,保证外层 id(数字)透传)。
- `topicForPublish`/`isAudioUrl`/`renderMarkdown`/`formatTime`/`escapeHtml` 保留。

- [ ] **Step 4: `SendPanel.svelte` 发送压缩走 wasm.js**

Modify `server/web/src/components/send/SendPanel.svelte`:
- 第 4 行 `import { gzipBase64Encode } from '../../lib/utils.js'` 改为 `from '../../lib/wasm.js'`。
- 组包改为「wasm 就绪直采内核判据,否则保留原逻辑」:
```js
import { gzipBase64Encode, ensureWasm } from '../../lib/wasm.js'
...
if (await ensureWasm()) {
  const enc = await gzipBase64Encode(body.content)   // 内核判据;null 表示不压缩
  if (enc) { body.content = enc; body.content_encoding = 'gzip+base64' }
} else if (body.content.length >= 255) {             // JS 降级:保留原 >=255 / 编码后长度
  const encoded = await gzipBase64Encode(body.content)
  if (encoded && encoded.length < body.content.length) {
    body.content = encoded; body.content_encoding = 'gzip+base64'
  }
}
```
> 注:wasm 就绪时**不再做 UTF-16 长度二次判断**(避免否决内核字节判据——CJK 多字节场景)。

- [ ] **Step 5: async 化调用点(Topbar/AuthenticatedLayout)**

Modify:
- `server/web/src/components/layout/Topbar.svelte:50` 的 `.map(m => normalizeAndCategorize({...}))` 改为 `await Promise.all(list.map(async m => await normalizeAndCategorize({...})))`(并确认包裹函数为 async)。
- `server/web/src/components/layout/AuthenticatedLayout.svelte:48` 与 `:100` 的 `normalizeAndCategorize({...})` 改为 `await normalizeAndCategorize({...})`(确认所在函数为 async;若在 `.map` 内,同 Topbar 用 Promise.all)。
- 若历史/刷新路径的 `msg` 需先归一(nested-unfold),在调用 `normalizeAndCategorize` 前 `msg = await normalizeMessagePayload(msg)`(自 wasm.js)。

- [ ] **Step 6: 迁移 `utils.test.ts`(金样本按内核语义重定)**

Modify `server/web/src/lib/utils.test.ts`:
- 三函数测试改从 `./wasm.js` 导入;`vi.mock('../generated/index.web')` mock `uniffiInitAsync`/`ntw*`。
- **两态**覆盖:①mock `uniffiInitAsync` 拒绝 → `ensureWasm()=false` → 走 JS 降级路径(保留 `toBe(msg)` 语义);②mock 成功 → 走 wasm 路径(断言 `contentEncoding`/`timestampMs`→number)。
- `normalizeAndCategorize` 的 8 处同步断言(utils.test.ts:144-183)改 `await normalizeAndCategorize(...)`。
- **id 断言**:`normalizeAndCategorize({id:42, content:{...}}) .id` 期望 `42`(外层透传,number);wasm 路径 `normalizeMessagePayload({id:42,...}).id` 期望 `42`(因 `msg.id ?? norm.id` 优先外层)。
- **timestamp**:wasm 路径 `timestamp` 为 `Number(norm.timestampMs)`(number,ms),非 bigint。
- **阈值**:长内容(>256 标量)经 wasm → 压缩;CJK 多字节的压缩决策以 `notice-web` 单测为准。

- [ ] **Step 7: 验证前端**

Run:
```bash
cd server/web && npm run generate:wasm && npm run build      # 先生成绑定再构建(或 npm run build:wasm)
cd server/web && npm test                                    # vitest
```
Expected: `dist/` 含 wasm 资产;`npm test` 全绿;`wasmReady=false` 降级路径 UI 不破。

- [ ] **Step 8: 提交**

```bash
git add server/web/src/lib/wasm.js server/web/src/lib/utils.js server/web/src/lib/mqtt.js
git add server/web/src/lib/utils.test.ts server/web/src/components/send/SendPanel.svelte
git add server/web/src/components/layout/Topbar.svelte server/web/src/components/layout/AuthenticatedLayout.svelte
git commit -m "feat(web): 协议层接入 wasm——mqtt.js 走 ntw* 解码/归一,JS 内联降级,async 化调用点"
```

---

### Task 4: `.gitlab-ci.yml`（rust-kernel 增 notice-web + 独立 rust 生成 job + web-build 依赖）

**Files:**
- Modify: `.gitlab-ci.yml`

**Interfaces:**
- Consumes: Task 1 `notice-web`(wasm32 可编)、Task 3 `server/web`。
- Produces: CI `rust-kernel` 覆盖 `notice-web`;独立 `web-wasm-gen` job 产出 `server/web/generated`;`web-build`(node) 依赖其产物。

- [ ] **Step 1: rust-kernel 增 notice-web 门禁**

Modify `.gitlab-ci.yml` `rust-kernel` job:`script` 增
```bash
cargo build -p notice-web --features ffi_uniffi --target wasm32-unknown-unknown
cargo test -p notice-web --features ffi_uniffi --locked
```
> runner 需对 ntp-ffi 仓库(`ssh://git@ksogitlab.kso.net/inner-source/individual/ntp-ffi.git`)有 SSH 读权限(照现有头注释)。

- [ ] **Step 2: 独立 `web-wasm-gen` job + web-build 改依赖**

Modify `.gitlab-ci.yml`:新增(建议 rust 镜像)生成 job,并让 `web-build`(node 镜像)`dependencies: [web-wasm-gen]`:
```yaml
web-wasm-gen:
  stage: build
  image: rust:1.98            # 或预装 rust+wasm-bindgen 的镜像
  script:
    - rustup target add wasm32-unknown-unknown
    - cargo install wasm-bindgen-cli --version 0.2.118 --locked || true   # 或镜像预装
    - cd server/web && npm ci && npm run generate:wasm
  artifacts:
    paths: [server/web/generated]

web-build:
  stage: build
  image: node:24
  dependencies: [web-wasm-gen]
  script:
    - cd server/web && npm run build        # 不含 generate:wasm(依赖 web-wasm-gen 的 generated/)
  artifacts:
    paths: [server/web/dist]
```
> 说明:`build` 不内嵌 generate:wasm(避免 node:24 无 rust);生成由独立 rust job 完成。runner 对 ntp-ffi git 的 SSH 权限、rust:1.98 镜像可用性须在 CI 实测确认。

- [ ] **Step 3: 验证一致 / 提交**

Run: `git diff .gitlab-ci.yml` 复核(不破坏 `rust-kernel`/`server-go`)。
```bash
git add .gitlab-ci.yml
git commit -m "ci(web): 独立 rust job 生成 wasm 绑定;rust-kernel 增 notice-web 门禁"
```

---

## Self-Review

**1. Spec 覆盖**:§2 K2-K8 → T1/T2/T3;§4 导出面 → T1;§5 前端 → T3(含 async 调用点 Topbar/AuthLayout);§6 构建链 → T2(+CI T4);§7 测试 → T1/T3;§8 风险(PoC 已验证)→ Global Constraints;§9 剩余(金样本/断言迁移)→ T3 Step 6。

**2. Placeholder scan**:无 TBD/TODO;主要代码/配置/命令给出。CI 镜像可用性与 runner SSH 权限为显式「须在 CI 实测」项(非占位符)。

**3. Type 一致性**:
- Rust→TS 名:`decode_payload`→`ntwDecodePayload`,`encode_content`→`ntwEncodeContent`,`default_min_chars`→`ntwDefaultMinChars`(PoC 验证)。
- DTO 字段 TS camelCase(`contentEncoding`/`timestampMs`),wasm.js 转换正确(`Number(norm.timestampMs)`、`Object.fromEntries(norm.extra)`、`enc.contentEncoding`)。
- 三函数签名与 utils.js 原签名一致;`normalizeAndCategorize` 改 async——**4 处调用点**(mqtt.js:49、Topbar:50、AuthLayout:48/:100)均在 Task 3 Step 2/5 覆盖并 `await`/`Promise.all`;`id: msg.id` 置于 spread 后保证外层透传。
- wasm.js 自包含(内联 JS 降级),不再 import utils.js,消除循环依赖;utils.js → wasm.js 单向。

**已知待确认(非阻塞)**:CI rust:1.98 镜像可用性与 runner 对 ntp-ffi git 的 SSH 权限(CI 实测);uniffi `#[final_export]` struct 的确切 derive 要求(Step 5 冒烟,失败按报错补)。

## Execution Handoff

计划已保存至 `docs/superpowers/plans/2026-09-03-notice-web-wasm.md`。确认后二选一执行:

1. **Subagent-Driven(推荐)** —— 每任务一个 fresh subagent,任务间两段审查,快速迭代。
2. **Inline Execution** —— 本会话内按 checkpoints 批量执行。

(当前为待审状态:**未执行任何代码改动**;M4 spec 与本计划均为新增文档,未提交。)
