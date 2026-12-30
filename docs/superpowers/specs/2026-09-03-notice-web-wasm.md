# Notice Web 接入 WASM（M4）设计 — 内源（路线 A：ntp-ffi/uniffi + ubrn）

- 日期:2026-09-03（最近更新:2026-09-03，两阶段审核修复）
- 状态:设计待审查
- 关联文档:
  - `docs/superpowers/specs/2026-09-01-notice-ntp-ffi-internal-design.md`(总体设计 §4.3 导出面按目标裁剪、§5 各端接入 Web、§6 数据流、§11 WASM 工具链风险)
  - M4 可行性验证(P0·已完成 2026-09-03):①路线 B(纯 wasm-bindgen)端到端全过;②路线 A(`ubrn` 管线)端到端全过(在 ntp-ffi `mini-demo-web` 上),且 `ntp-ffi-protocol` 可编译到 `wasm32-unknown-unknown`。本 spec 采纳**路线 A**。
- 目标改动范围:`server/web/`(前端接入 + 构建链)、新增 `core/notice-web/`(协议导出 crate)、`core/Cargo.toml`(workspace 成员)、`.gitlab-ci.yml`(web 构建阶段)。

## 1. 背景与目标

`server/web/` 是随迁的 Svelte 管理界面,其协议层(JSON 编解码/gzip+base64/嵌套展开)目前由 `src/lib/utils.js` 用浏览器原生 `DecompressionStream`/`CompressionStream` 实现,与内核 `notice-protocol` 存在第二套实现(设计文档 §4.4 所述重复实现之一)。

本里程碑把 Web 的协议层迁到**内核的唯一实现**:

- **目标**:Web 的编解码/归一化/嵌套展开改用内核 `notice-protocol`(经 wasm),消除 `server/web/src/lib/utils.js` 中 `decodeNoticeMqttPayloadIfEncoded`/`gzipBase64Encode`/`normalizeMessagePayload` 三套重复逻辑;MQTT 连接仍用 `mqtt.js`(WSS);Svelte UI 不动。
- **非目标**:不改 `topicForPublish`(主题转换保留宿主层);不改 server(`server/` 不动);不做系统通知/UI 改动;不迁移其它端。

## 2. 关键决策(已确认)

| # | 决策 | 结论 |
|---|---|---|
| K1 | Web/WASM 技术路线 | **路线 A：ntp-ffi/uniffi + `ubrn`**。经 `#[final_export]` 声明协议面,`ubrn build web` 生成 TS 绑定 + wasm 包(与 Android/GUI 共享同一 uniffi 导出面)。已端到端验证可行。 |
| K2 | wasm 导出 crate | **新增 `core/notice-web/`**(core workspace 成员)。**protocol-only**(依赖 `notice-protocol` + `ntp-ffi-protocol`(ffi_uniffi)+ `uniffi`),**不依赖 `notice-mqtt`**(无法编译 wasm)。`crate-type = ["cdylib","staticlib","rlib"]`(与 notice-ffi 同构)。**必须定义** `[features] ffi_uniffi = ["ntp-ffi-protocol/ffi_uniffi","dep:uniffi"]` 且 `uniffi = { workspace=true, optional=true }`(ubrn `features:[ffi_uniffi]` 会为源 crate 开启该 feature,缺失则构建失败)。 |
| K3 | 导出面(协议面) | 仅协议:`NoticeMessageWasm`(FFI DTO)、`decode_payload`(解析+gzip+嵌套展开,返回 DTO)、`encode_content`(压缩,返回 `EncodeResult`)、`default_min_chars`、`is_valid_publish_topic`。**不导出** `NoticeClient`/回调/连接状态；**不用 `Result`/`NoticeError` 错误枚举**(见 §4 I1:内核 `parse_payload` 永不失败,JS 语义是「失败原样返回」)。 |
| K4 | 构建链 | `server/web/` 增加 wasm 生成 step:`ubrn build web --and-generate --no-wasm-pack` 只生成 wasm 清单/TS, **必须再 `cargo build --manifest-path generated/wasm/Cargo.toml --release --target wasm32-unknown-unknown`**,再 `wasm-bindgen --target web --omit-default-module-path --out-name index`。`npm run build` 前先生成。 |
| K5 | i64/bigint & id | wasm 侧仅 `timestamp_ms:i64` 在 JS 为 `bigint`,前端显式 `Number()`;`id` 为 `Option<String>`,但**前端应保留外层原始 `id` 透传**(不经 wasm,见 I8),wasm 的 string id 仅作 fallback。 |
| K6 | MQTT | 接收仍用 `mqtt.js`(WSS),仅把**编解码/归一化**交给 wasm;`topicForPublish`/主题转换保留 JS。 |
| K7 | 语义(非「完全等价」) | ①`decode_payload` 合并「解码+归一」;**topic 不是 wire 字段,由 JS 壳回填**(见 C2);②`encode_content` 与现 `gzipBase64Encode` 阈值/判据不同(255 UTF-16/编码后长度 → 256 Unicode 标量/字节数),**行为变更**,需重定金样本;③`unfold_nested` 是白名单提取,与 JS「透传整个信封」语义不同(见 I11)。 |
| K8 | 初始化与降级 | 调用 wasm 前必须 `await uniffiInitAsync()`(幂等);**保留 JS 三函数作为降级实现**,用 `wasmReady` 标志切换——wasm 加载失败则走 JS,UI 不因缺 wasm 挂掉。 |

## 3. 架构与仓库布局

```
core/notice-web/                     # 新增(协议导出 crate,uniffi/ntp-ffi)
├── Cargo.toml        # crate-type cdylib+staticlib+rlib;dep notice-protocol + ntp-ffi-protocol(ffi_uniffi)+ uniffi(optional)
│                     #   [features] ffi_uniffi = ["ntp-ffi-protocol/ffi_uniffi","dep:uniffi"]
└── src/lib.rs        # #[final_export] 协议面(见 §4)
server/web/
├── ubrn.config.yaml  # 新增(完整字段见 §6)
├── Cargo.patch.toml  # 新增:wasm-bindgen="=0.2.118" + [profile.release] opt-level="s"
├── scripts/gen-wasm.sh  # 新增(含 wasm cargo build + wasm-bindgen,见 §6)
├── package.json      # 增 deps:@ubjs/core;devDeps:uniffi-bindgen-react-native(0.31.0-3);scripts 增 generate:wasm/prebuild
├── src/lib/utils.js  # 三函数改为「wasmReady?wasm:JS」双实现(降级,见 §5.4)+ 新增初始化封装
├── src/lib/mqtt.js   # 接收改调 wasm decode_payload + topic 回填 + uniffiInitAsync
├── src/components/send/SendPanel.svelte  # 发送改调 wasm encode_content(阈值/判据对齐内核,见 §5.2)
└── src/lib/utils.test.ts  # 用例改为对 wasm 封装的等价断言(金样本对齐内核)
core/Cargo.toml       # 增 notice-web 为 workspace 成员
```

## 4. `core/notice-web` 协议导出面设计

用 `ntp-ffi-protocol` 的 `ffi_setup!`/`#[final_export]`,prefix 用**独立前缀 `Ntw`**(避免与 notice-ffi 的 `Nt` 冲突)。

**DTO `NoticeMessageWasm`**(FFI 面约束,`extra` 用 `HashMap<String,String>` 承载):
```rust
#[derive(Clone)] #[final_export] pub struct NoticeMessageWasm {
    pub title: String,
    pub content: String,
    pub content_encoding: Option<String>,
    pub extra: HashMap<String, String>,   // 转换规则复用 notice-ffi dto.rs(见 §4 注)
    pub timestamp_ms: i64,
    pub client: Option<String>,
    pub id: Option<String>,
}
```
- `extra` 转换与 `notice-ffi/src/dto.rs` 的 `from_internal` 一致:`Object`→逐键 `(k, v.to_string().trim_matches('\"'))`,`String`/其他→`{"value": s}`。**复用/复制同一逻辑**,避免两处 FFI DTO 语义漂移。
- `id` 兼容数字/字符串(内核 `decode_id`→`Option<String>`),JS 侧字符串化。

**函数**(均无 `NoticeClient`、无 `Result`):
```rust
// 解析 JSON payload → gzip 解码 → 嵌套展开 → 归一化消息(等价 decodeNoticeMqttPayloadIfEncoded+normalizeMessagePayload)
// 内核 parse_payload 永不失败(失败兜底为原文+当前时间),故不返回 Result,也不导出 NoticeError
#[final_export] pub fn decode_payload(raw: String) -> NoticeMessageWasm;
// 发送压缩:按内核阈值语义(gzip+base64),返回 {content, content_encoding}
#[final_export] pub fn encode_content(content: String, min_chars: u32) -> EncodeResult;
#[final_export] pub fn default_min_chars() -> u32;   // =DEFAULT_GZIP_MIN_CHARS(256)
#[final_export] pub fn is_valid_publish_topic(t: String) -> bool;
#[final_export] pub struct EncodeResult { pub content: String, pub content_encoding: Option<String> }
```
- **参数一律 `String`**(已验证:`&str` 不被 `#[final_export]` 宏接受,须 `String`)。
- **free-function 导出形状(已 PoC 验证)**:自由函数 `#[final_export]` 被 v0.0.5 宏接受,TS 导出为 **`Ntw` 前缀 + camelCase 自由函数**(`ntwDecodePayload`/`ntwEncodeContent`/`ntwDefaultMinChars`/`ntwIsValidPublishTopic`);DTO 为 `NtwNoticeMessageWasm`/`NtwEncodeResult`,TS 字段 **camelCase**(`contentEncoding`/`timestampMs`/`extra: Map<string,string>`),`timestampMs` 为 **bigint**。前端调用形状见 §5。
- `min_chars`/`default_min_chars` 用 `u32`(uniffi 安全整数类型,mini-demo 已用 `u32`);内部 `as usize` 传给 `notice_protocol::model::encode_content`。
- 内部用 `notice_protocol::{model::{parse_payload,encode_content,decode_content}}`;`parse_payload` 已是「JSON 兜底+gzip 解码+嵌套展开」的归一化入口。**不直接用 `ProtocolError`**(无 Result 路径)。

## 5. 前端接入

### 5.0 初始化(新增,必须先于任何 wasm 调用)
从 `generated/index.web` **具名导入** `uniffiInitAsync`(内部 `initAsync({module_or_path})` + 各命名空间 `default.initialize()` 做版本校验与 vtable 注册);该模块还**具名导出** `ntw*` 自由函数,并**默认导出**命名空间对象(`{notice_web, ntp_ffi_core}`)。`app` 启动/首次进入时 `await uniffiInitAsync()`;封装为幂等 `ensureWasm()`;初始化失败则 `wasmReady=false` 走 JS 降级(§5.4)。

### 5.1 接收(`mqtt.js`)
现 `decodeNoticeMqttPayloadIfEncoded` + `normalizeMessagePayload` 顺序调用(46-47 行)改为:
```js
await ensureWasm()
const norm = ntwDecodePayload(JSON.stringify(msg))             // TS 字段 camelCase;extra 为 Map;timestampMs 为 bigint
const merged = { ...norm, topic: normTopic, id: serverId ?? norm.id,
                 timestamp: Number(norm.timestampMs), extra: Object.fromEntries(norm.extra) }
// merged 再交给 normalizeAndCategorize
```
- wasm `decode_payload` 已处理「未压缩原样返回」「嵌套展开」「JSON 兜底」。`msg.content === '__auth_check__'` 等业务守卫仍留 JS。
- **topic 由 JS 从 MQTT 原始主题回填**(normTopic);**id 优先透传原始 serverId**(避免 wasm 字符串化 id 与现有测试冲突);`timestampMs`(bigint)显式 `Number()`;`extra`(Map)如前端按对象读取须 `Object.fromEntries`。

### 5.2 发送(`SendPanel.svelte`)
现 `if (body.content.length >= 255) { gzipBase64Encode(...) && encoded.length < content.length }` 改为 wasm `encode_content`:
```js
const enc = ntwEncodeContent(body.content, 256)           // 内核语义:256 标量 + 字节数比较;TS 字段 camelCase
if (enc.contentEncoding) { body.content = enc.content; body.content_encoding = enc.contentEncoding }
```
- **注意**:阈值/判据从「255 UTF-16 + 编码后长度」变为「256 Unicode 标量 + 字节数」(对齐内核/CLI);`SendPanel` 的 `>=255` 前置判断保留与否按内核语义调整。这是**行为变更**,金样本重定。

### 5.3 归一化入口(`normalizeAndCategorize`)
`cat` 依赖 `normalized.topic`,而 wasm `ntwDecodePayload` 无 topic。故 JS 壳在 wasm 结果上**回填 topic**(或保留原对象透传 topic),`cat` 读取回填后的 topic。**`normalizeAndCategorize` 改为 async**(经 wasm.js 归一);调用点须 `await`/`Promise.all`,包括 `mqtt.js:49`、`Topbar.svelte:50`、`AuthenticatedLayout.svelte:48/:100`。示例:
```js
export async function normalizeAndCategorize(msg) {
  const normalized = await normalizeMessagePayload({ id: msg.id, topic: msg.topic || 'notice',
    title: msg.title || '通知', content: msg.content || '', timestamp: msg.timestamp || new Date().toISOString(), client: msg.client || '' })
  return { ...normalized, id: msg.id, unread: msg.unread ?? true,
    cat: (normalized.topic||'').includes('alert') ? 'alert' : (normalized.topic||'').includes('voice') ? 'voice' : 'system' }
}
```
(注:`id: msg.id` 置于 `...normalized` 之后,保证外层原始 id(数字)透传;`normalized.id` 为 wasm 字符串化 id,被覆盖。)

### 5.4 兼容性/降级
- wasm 单线程(`wasm-unstable-single-threaded`),解码重活勿阻 UI 线程(MQTT 路径已 async)。
- `timestamp_ms` 为 bigint → 统一 `Number()`/转 ISO;`normalizeAndCategorize` 输入/输出 timestamp 类型契约为 number(ms)。
- **JS 三函数保留为降级实现**:`wasmReady` 标志切换;wasm 加载失败/初始化失败 → 走 JS,不弹错不破坏 UI(解决「删函数与保兜底」矛盾)。

## 6. 构建链

- `server/web/Cargo.patch.toml`:
```toml
[dependencies]
wasm-bindgen = "=0.2.118"   # Must match the locally invoked wasm-bindgen CLI
[profile.release]
opt-level = "s"
```
- `server/web/ubrn.config.yaml`(完整字段,参照 ntp-ffi mini-demo-web):
```yaml
rust:
  directory: ../..          # 仓库根(含 core/notice-web)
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
- `server/web/scripts/gen-wasm.sh`(完整,含 wasm cargo build + 版本校验):
```bash
#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
# ubrn:仅生成 wasm 清单 + TS 绑定(--no-wasm-pack 跳过构建)
node_modules/.bin/ubrn build web --and-generate --no-wasm-pack
# 显式构建 wasm(--no-wasm-pack 不构建,必须补上)
CARGO_TARGET_DIR="$PWD/generated/wasm-target" \
  cargo build --manifest-path generated/wasm/Cargo.toml --release --target wasm32-unknown-unknown
# wasm-bindgen 产出 web 绑定
WASM="$PWD/generated/wasm-target/wasm32-unknown-unknown/release/notice_web_wasm.wasm"
[ -f "$WASM" ] || { echo "missing $WASM"; exit 1; }
wasm-bindgen --target web --omit-default-module-path --out-name index \
  --out-dir generated/ts/wasm-bindgen "$WASM"
# 关键:为 wasm import 加 ?url,使其被 vite 当资产 URL 打包(等价 ntp-ffi-web-bridge 的
# patch_web_wasm_asset_import);缺它 vite 构建报 "ESM integration proposal for Wasm is not supported"
sed -i "s|index_bg.wasm'|index_bg.wasm?url'|" generated/index.web.ts
echo "gen-wasm done"
```
- `package.json`:deps 增 `@ubjs/core`(生成绑定运行时 import);devDeps 增 `uniffi-bindgen-react-native@0.31.0-3`;scripts 增 `"generate:wasm": "bash scripts/gen-wasm.sh"`,`build` 前 `npm run generate:wasm`。
- **ntp-ffi-web-bridge TS 补丁(已 PoC 确认必需,且仅需其核心一步)**:mini-demo 管线生成后会做 `patch_ts_bindings_dir`/`patch_web_wasm_asset_import`。**PoC 实测**:直接 ubrn+wasm-bindgen 产物在 vite 构建报 `"ESM integration proposal for Wasm" is not supported`;加 `?url`(即 `patch_web_wasm_asset_import`)后 vite 构建 + 浏览器运行**通过**。故 gen-wasm.sh 用上面的 `sed` 等价处理即可(gen-wasm.sh 已含)。
- CI(`.gitlab-ci.yml`):`web-build` 需 rust 工具链 + wasm32 target + wasm-bindgen 0.2.118 + ubrn npm deps。建议:job 分两步或统一镜像装 rust——`generate:wasm`(rust 镜像,`rustup target add wasm32-unknown-unknown` + 装 wasm-bindgen CLI + 跑 gen-wasm.sh)→ `npm run build`(node 镜像,依赖上游 artifacts)。或将生成产物作为 job artifact。

## 7. 测试

- **内核契约**:`core/notice-web` 以 notice-protocol 契约测试为准(round-trip 编解码、timestamp 三态、id 双形态、嵌套展开、压缩阈值、topic 校验、JSON 兜底)。
- **wasm 冒烟**:`gen-wasm.sh` 后加载生成绑定,断言与现有 `utils.test.ts` 等价——**金样本重定**(因 §5.2 阈值/判据与 §4 unfold 语义变化);`id` 断言按「外层 id 透传」口径迁移;`timestamp_ms` bigint→Number 断言。
- **前端回归**:现有 vitest/playwright 保留;协议用例迁移/对齐;`npm run build` 通过;`wasmReady=false` 降级路径不破坏 UI;wasm 初始化失败走 JS。
- **PoC 验证结果(2026-09-03 已在 /tmp 验证)**:①free-fn `#[final_export]` + TS 调用形状 `ntwDecodePayload(...)`(camelCase、Ntw 前缀、字段 camelCase、extra 为 Map、timestampMs 为 bigint)✓;②`v0.0.5` tag 下 wasm32+ffi_uniffi 编译 ✓;③直接 ubrn+wasm-bindgen 产物在浏览器跑通(需 `?url`)✓。剩余④(金样本/断言迁移)归实现时。

## 8. 风险与对策

| 风险 | 对策 |
|---|---|
| `ubrn`/ntp-ffi 版本匹配(uniffi 0.31 ↔ ubrn 0.31.0-3 ↔ wasm-bindgen 0.2.118 ↔ ntp-ffi-protocol **v0.0.5**) | 按 ntp-ffi mini-demo-web 跑通组合钉版本;`Cargo.patch.toml` 钉 wasm-bindgen;**ntp-ffi-protocol 钉 v0.0.5(与 core workspace 一致)**——PoC 先验证 v0.0.5 下 wasm32+ffi_uniffi 可编译(见 §9) |
| free-fn / `&str` 宏支持 | **已 PoC 验证**:自由函数 `#[final_export]` 可导出(TS 为 `Ntw`+camelCase);`&str` 不被接受,参数一律 `String` |
| CI 构建面变大(需 rust + wasm-bindgen + ubrn npm + wasm32 target) | `web-build` 分步/统一镜像装 rust;明确前置;必要时项目专用 job |
| `notice-web` 加入 core workspace 后 `cargo test --workspace` 改动 | protocol-only,不拉 mqtt;单测轻;与 `notice-ffi` 同用 v0.0.5 git 源、同开 `ffi_uniffi`,feature unification 无冲突(两 crate 各生成独立 prefix 导出面 Ntw/Nt;wasm 构建图 `workspace:false` 独立于 core workspace) |
| `decode_payload` 合并语义 + unfold 白名单差异 | 以 notice-protocol 契约为准;topic 由 JS 回填;金样本对齐;保留 JS 兜底 |
| i64/bigint & `extra` HashMap 形态 | 前端显式 `Number()`/字符串化;`extra` 复用 dto.rs 规则 |
| wasm 单线程、重活勿阻塞 UI | MQTT 路径已 async;避免渲染循环同步大解码;必要时 Web Worker(后续) |

## 9. 遗留与后续

- **PoC 验证结果(2026-09-03,已在 /tmp 全部验证,详见 §7)**:①free-fn 导出 + TS 形状 `ntw*`(camelCase/Ntw 前缀/字段 camelCase/extra Map/timestampMs bigint)✓;②`v0.0.5` wasm32+ffi_uniffi 编译 ✓;③直接 ubrn+wasm-bindgen 产物经 `?url` 在浏览器跑通 ✓。**剩余**:④金样本/`id`/`timestamp` 断言迁移(实现时写测试)。
- wasm 绑定(generated/ 目录)是否 `gitignore`/随 CI 生成,待定(建议 gitignore + CI 生成,避免产物入库)。
- `topicForPublish`/`isAudioUrl` 等媒体识别/渲染逻辑是否入 wasm(当前保留 JS,归后续)。
- 发送路径 `api.js` 的 HTTP webhook 组包是否统一经 wasm(当前维持现状;若统一压缩判据再评估)。
