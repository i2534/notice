# Web 消息去重 + CLI WSS 订阅 实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.
>
> 修订历史:v1 初稿 → v2 自审(修正根因) → **v3 两阶段评审后修订**(纳入 6 条 Important:去重语义收紧为"仅服务端数字 id 权威"、补 Topbar 第三套去重、补接线单测、修正证书与 IPv6 表述、裸 host 不再放宽)。

**Goal:** ① 修掉 Web 端「每条消息重复两行」(MQTT 实时份与 HTTP 历史份未去重);② 让 `notice-cli listen` 支持 `wss://`(顺带 ws/tls),可订阅公网部署。

**Architecture / 根因(原始载荷抓包 + 源码 + 真机实测三重确证):**

1. 服务端对**JSON 载荷**注入消息库 id:`server/broker/broker.go:31-39` 的 `Message.ID uint64 json:"id,omitempty"`,
   `server/broker/payload.go:45-58` 的 `InjectStoreIDIntoPayload`(**非 JSON 载荷原样返回、无 id**,ok=false)。
   JSON 载荷实测(直连 wss 抓包,2026-09-22):
   `{"client":"raw-probe2","content":"…","id":15,"timestamp":"2026-09-22T15:04:03.113993154Z","title":"…"}`
2. 内核协议把该**数字 id 归一成字符串**:`core/notice-protocol/src/model.rs:76-84`
   (`pub id: Option<String>` + `deserialize_id`;单测 :212-218 断言 `id:42` → `Some("42")`)。
   Web 的 wasm 门面把模型再序列化回 JSON(`core/notice-mqtt/src/wasm.rs:44-46`)→ **实时份 id 是字符串**。
3. 历史接口来自 `server/store/store.go:42-49` 的 `Message.ID uint64 json:"id"` → **历史份 id 是数字**,且**无 client**。
4. `mergeMessages`(`server/web/src/lib/store.js:62-73`,定义在 :65)**按原始 `m.id` 建 Map** → `"15"` ≠ `15` → 永不去重。
   而实时路径自己去重用的是 `String(m.id)`(`server/web/src/lib/mqtt.js:187`,内联段 :185-194)→ 只有「实时先到、历史后到」这一向漏网
   (实测:唯一标题 T+1.2s = 1 行,T+45s = 2 行;重复的两行一行带 client、一行不带,与"实时载荷有 client、历史份无 client"吻合)。
5. **另有两处同源风险**(本版新增):
   - 实时载荷**没有 id** 时,`mqtt.js:176` 会补 `crypto.randomUUID()`(非 JSON 载荷即此类);
   - `Topbar.svelte:41-65` 的「刷新」自带第三套去重(`seen` 按原始 id + `contentSeen` 按 `title|content|分钟`),
     当两侧 timestamp 缺失(Go 零值 `0001-01-01…`)或相差 >1 分钟时仍会追加重复。
6. 本仓既有护栏:`client/AGENTS.md:108`「须按「`id` **或** `topic|content` 指纹」去重/时间窗抑制」。

**修复策略(去重判定的唯一权威 = `sameMessage`):**
- **仅"服务端形态的 id"权威**:服务端 id 是 `uint64`,归一后必为十进制数字串(`/^\d+$/`)。
  两侧都是这种 id 时:**相等即同一条,不等即不同条**(修掉类型不一致导致的漏去重,且不会把两条同文消息误并)。
- **其余情况**(任一侧 id 缺失、或为客户端自造 id 如 UUID、或非数字串):退回 `topic|title|content` 指纹 + 5s 时间窗。
  → 既覆盖「非 JSON 载荷无 id」这种真实形态,也保留既有实时链的兜底行为(避免 v2 引入的漏并回归)。
- 三条写入/合并路径(实时 `mqtt.js`、历史轮询/首屏 `AuthenticatedLayout.svelte`、手动刷新 `Topbar.svelte`)统一走该判定。
  `store.js` 的 `dedupByContent`(分钟粒度)是**缓存层**的既有第二套口径,本计划不动它,但不再宣称"唯一"。

**Tech Stack:** Svelte 5 + vitest(**browser 模式 / chromium**,`cd server/web && npm test`);Rust CLI(clap derive)+ 内核 `notice-mqtt`。

**File Structure(改动锁定):**

| 文件 | 责任 |
|---|---|
| `server/web/src/lib/dedupe.js`(新) | `sameMessage`:服务端数字 id 权威 + 其余走指纹/时间窗 |
| `server/web/src/lib/dedupe.test.ts`(新) | 上者单测(含 `"15"` vs `15` 真回归、UUID vs 数字、防误并、超窗、双时间非法) |
| `server/web/src/lib/store.js` | `mergeMessages` 改用 `sameMessage`(命中保留 existing,不丢 client/unread) |
| `server/web/src/lib/store.test.ts` | 补「实时(字符串 id)先到 + 历史(数字 id)后到 → 1 条」等 |
| `server/web/src/lib/mqtt.js` | 实时去重改调 `sameMessage`(口径统一) |
| `server/web/src/lib/mqtt.test.ts` | 补「历史先到 + 无服务端 id 的实时载荷后到 → 1 条」(v2 漏并回归的守卫) |
| `server/web/src/components/layout/Topbar.svelte` | 刷新路径改调 `mergeMessages`/`sameMessage`(第三套去重下线) |
| ~~`server/web/src/components/layout/Topbar.test.ts`(新)~~ | **已取消**:组件测试被 `vitest.config.ts` 的 exclude 排除,预检 Ruling 3 改为 grep+构建+真机点刷新验证 |
| `client/cli/src/broker.rs`(新) | `parse_broker` + `build_config`(可测的接线) |
| `client/cli/src/args.rs` | `--broker` 帮助文案(支持 scheme) |
| `client/cli/src/subscribe.rs` | `run()` 改调 `build_config`;删除 `split_host_port` |
| `client/cli/src/lib.rs` | `pub mod broker;` |
| `client/cli/README.md` | `--broker` 表格行 + 公网 wss 示例 + 信任根说明 |

**约定:** 中文 conventional commit;**不 push**(需用户明确授权);每任务先 RED 后 GREEN;每任务跑对应测试。
**执行环境:** 建议按 `using-git-worktrees` 在独立 worktree 执行。

---

## Part A — Web 消息去重(4 个任务)

### Task A1:`sameMessage`(唯一去重权威,TDD)

**Files:** Create `server/web/src/lib/dedupe.test.ts`, `server/web/src/lib/dedupe.js`

- [ ] **Step 1:写失败测试**

```ts
import { describe, it, expect } from 'vitest'
import { sameMessage, DEDUPE_WINDOW_MS } from './dedupe.js'

const T = '2026-09-22T14:50:17.578465453Z'
const base = { topic: 'notice', title: 'T', content: 'C', timestamp: T }

describe('sameMessage(去重判定的唯一权威)', () => {
  it('真回归:实时份 id 是字符串 "15"(内核归一),历史份是数字 15 → 同一条', () => {
    expect(sameMessage({ ...base, id: '15', client: 'cli' }, { ...base, id: 15 })).toBe(true)
  })

  it('两侧服务端 id 不同 → 不同条(即使同文同窗,绝不误并)', () => {
    expect(sameMessage({ ...base, id: '15' }, { ...base, id: 16 })).toBe(false)
  })

  it('客户端自造 id(UUID)与历史数字 id:内容指纹一致且在窗内 → 同一条(非 JSON 载荷场景)', () => {
    expect(sameMessage({ ...base, id: 'f47ac10b-58cc-4372-a567-0e02b2c3d479' }, { ...base, id: 15 })).toBe(true)
  })

  it('某一侧缺 id:指纹一致且在窗内 → 同一条', () => {
    expect(sameMessage({ ...base, id: undefined }, { ...base, id: 15 })).toBe(true)
    expect(sameMessage({ ...base, id: null }, { ...base })).toBe(true)
  })

  it('缺(非权威)id 时内容/主题不同 → 不同条;超窗 → 不同条', () => {
    expect(sameMessage({ ...base, id: undefined, content: 'X' }, { ...base, id: undefined, content: 'Y' })).toBe(false)
    expect(sameMessage({ ...base, id: undefined, topic: 'a' }, { ...base, id: undefined, topic: 'b' })).toBe(false)
    const later = new Date(new Date(T).getTime() + DEDUPE_WINDOW_MS + 1000).toISOString()
    expect(sameMessage({ ...base, id: undefined }, { ...base, id: undefined, timestamp: later })).toBe(false)
  })

  it('双方时间戳都无法解析时:指纹已一致 → 判同一条(无窗可比,取保守去重,避免重复)', () => {
    expect(sameMessage({ ...base, id: undefined, timestamp: 'not-a-date' }, { ...base, id: undefined, timestamp: '' })).toBe(true)
  })

  it('空值安全', () => {
    expect(sameMessage(null, { ...base })).toBe(false)
    expect(sameMessage({ ...base }, undefined)).toBe(false)
  })
})
```

- [ ] **Step 2:跑测试确认失败**

```bash
cd server/web && npx vitest run src/lib/dedupe.test.ts    # 期望:失败(无法解析 ./dedupe.js)
```

- [ ] **Step 3:实现** `server/web/src/lib/dedupe.js`

```js
/**
 * 消息去重判定的唯一权威(实时链 / 历史轮询 / 手动刷新共用)。
 *
 * 为什么需要:内核协议把服务端注入的**数字** id 归一成**字符串**
 * (core/notice-protocol/src/model.rs 的 `pub id: Option<String>` + deserialize_id),
 * 而 /messages 历史份的 id 是**数字**(server/store/store.go 的 Message.ID uint64)。
 * 只按原始 id 比就永不相等 → 同一条消息出现两行(实测 T+45s 由轮询插入第二份)。
 *
 * 但 id 并非总是权威:非 JSON 载荷不会被注入 id(server/broker/payload.go 的
 * InjectStoreIDIntoPayload 原样返回),此时实时份只能自造 id(mqtt.js 用 crypto.randomUUID())。
 * 因此:**只有服务端形态的 id(十进制数字串)才权威**;其余一律退回
 * 「topic|title|content 指纹 + 时间窗」——与 client/AGENTS.md §11 的护栏一致。
 */
export const DEDUPE_WINDOW_MS = 5000

const norm = (s) => (s == null ? '' : String(s).trim())
/** 服务端 id 由 uint64 序列化而来,归一后必为十进制数字串;UUID/空串都不是 */
const isServerId = (v) => v != null && /^\d+$/.test(String(v))
const hasId = (m) => m != null && m.id != null && m.id !== ''

export function sameMessage(a, b, windowMs = DEDUPE_WINDOW_MS) {
  if (a == null || b == null) return false

  // 1) 两侧都是服务端 id:id 权威(相等即同一条,不等即不同条)
  if (hasId(a) && hasId(b) && isServerId(a.id) && isServerId(b.id)) {
    return String(a.id) === String(b.id)
  }

  // 2) 其余情况:内容指纹 + 时间窗
  if (norm(a.topic) !== norm(b.topic)) return false
  if (norm(a.title) !== norm(b.title)) return false
  if (norm(a.content) !== norm(b.content)) return false
  const ta = new Date(a.timestamp).getTime()
  const tb = new Date(b.timestamp).getTime()
  // 双方时间都无法解析:无窗可比,指纹已一致 → 判同一条(保守去重,宁可少一行也不重复)
  if (!Number.isFinite(ta) || !Number.isFinite(tb)) return true
  return Math.abs(ta - tb) <= windowMs
}
```

- [ ] **Step 4:跑测试确认通过**(`npx vitest run src/lib/dedupe.test.ts` → 7 条全绿)

- [ ] **Step 5:提交**

```bash
git add server/web/src/lib/dedupe.js server/web/src/lib/dedupe.test.ts
git commit -m "feat(web): 抽出 sameMessage 去重判定(仅服务端数字 id 权威,其余走指纹时间窗)"
```

---

### Task A2:`mergeMessages` 改用同一口径(决定性修复)

**Files:** Modify `server/web/src/lib/store.js`(`mergeMessages` 在 `:62-73`), `server/web/src/lib/store.test.ts`

- [ ] **Step 1:写失败测试** —— 追加到 `store.test.ts` 的 `describe('mergeMessages')`(现有用例在 :92-99,必须继续通过)

```ts
it('真回归:实时份先到(id 为字符串 "15")、历史份后到(id 为数字 15)→ 仍只有一条', () => {
  const T = '2026-09-22T14:50:17.578Z'
  const live = [{ id: '15', topic: 'notice', title: 'T', content: 'C', timestamp: T, client: 'cli', unread: true }]
  const hist = [{ id: 15, topic: 'notice', title: 'T', content: 'C', timestamp: T, unread: false }]
  const out = mergeMessages(live, hist)
  expect(out).toHaveLength(1)          // ← 修前为 2(Web 重复的根因)
  expect(out[0].client).toBe('cli')    // 本地字段不被历史份清掉
  expect(out[0].unread).toBe(true)     // 未读态同样不被 false 覆盖
})

it('无服务端 id 的实时份(UUID)先到、历史份(数字 id)后到 → 仍只有一条', () => {
  const T = '2026-09-22T14:50:17.578Z'
  const live = [{ id: 'f47ac10b-58cc-4372-a567-0e02b2c3d479', topic: 'notice', title: 'T', content: 'C', timestamp: T }]
  const hist = [{ id: 15, topic: 'notice', title: 'T', content: 'C', timestamp: T }]
  expect(mergeMessages(live, hist)).toHaveLength(1)
})

it('两侧都是服务端 id 且不同(15 vs 16)的同文消息不误并', () => {
  const T = '2026-09-22T14:50:17.578Z'
  const a = [{ id: '15', topic: 'notice', title: 'T', content: 'C', timestamp: T }]
  const b = [{ id: 16, topic: 'notice', title: 'T', content: 'C', timestamp: T }]
  expect(mergeMessages(a, b)).toHaveLength(2)
})
```

- [ ] **Step 2:跑测试确认失败**(`npx vitest run src/lib/store.test.ts` → 前两条红,现状长度 2)

- [ ] **Step 3:实现** —— `store.js` 顶部 import 增加 `import { sameMessage } from './dedupe.js'`,并把 `mergeMessages` 整体替换为:

```js
/**
 * 按"同一条消息"合并历史 + 实时(判定见 lib/dedupe.js)。
 * 命中时保留 existing(本地那份:带 client / 未读态),仅补 incoming 里新增的字段。
 */
export function mergeMessages(existing = [], incoming = []) {
  const out = [...existing]
  for (const m of incoming) {
    const i = out.findIndex((x) => sameMessage(x, m))
    if (i === -1) out.push(m)
    else out[i] = { ...m, ...out[i] }
  }
  out.sort((a, b) => new Date(b.timestamp).getTime() - new Date(a.timestamp).getTime())
  return out
}
```

- [ ] **Step 4:`cd server/web && npm test` → 全绿(含既有 :92-99 用例)

- [ ] **Step 5:提交**

```bash
git add server/web/src/lib/store.js server/web/src/lib/store.test.ts
git commit -m "fix(web): 历史合并改用同一去重口径,消除实时/历史重复消息"
```

---

### Task A3:实时链复用同一口径 + 无 id 载荷回归守卫

**Files:** Modify `server/web/src/lib/mqtt.js`, `server/web/src/lib/mqtt.test.ts`

- [ ] **Step 1:写回归测试**(驱动手法同 `mqtt.test.ts:126-135`)

```ts
it('历史份(数字 id)已在列表、随后到达的无服务端 id 实时份(UUID)不得再入一条', async () => {
  const ts = new Date().toISOString()
  messages.set([{ id: 15, topic: 'notice', title: 'T', content: 'C', timestamp: ts, unread: false }])
  connect('ws://h:9092', 'notice/#', 'tok')
  await vi.waitFor(() => expect(WasmMqttClientMock.instances.length).toBe(1))
  const { onMessage } = WasmMqttClientMock.instances[0]
  // 非 JSON 载荷不会被服务端注入 id → wasm 门面回传的 JSON 无 id → mqtt.js 自造 UUID
  onMessage('notice', JSON.stringify({ title: 'T', content: 'C', timestamp: ts, client: 'plain' }))
  await new Promise((r) => setTimeout(r, 50))
  expect(get(messages)).toHaveLength(1)
})

it('列表里已有服务端数字 id 的同一条(实时份字符串 id)→ 也不得再入一条', async () => {
  const ts = new Date().toISOString()
  messages.set([{ id: 15, topic: 'notice', title: 'T', content: 'C', timestamp: ts, unread: false }])
  connect('ws://h:9092', 'notice/#', 'tok')
  await vi.waitFor(() => expect(WasmMqttClientMock.instances.length).toBe(1))
  const { onMessage } = WasmMqttClientMock.instances[0]
  onMessage('notice', JSON.stringify({ id: '15', title: 'T', content: 'C', timestamp: ts, client: 'cli' }))
  await new Promise((r) => setTimeout(r, 50))
  expect(get(messages)).toHaveLength(1)
})
```

- [ ] **Step 2:跑测试**(`npx vitest run src/lib/mqtt.test.ts`;第一条在修前应已绿——它是**防止 v2 式漏并回归**的守卫,第二条锁定 id 归一)

- [ ] **Step 3:实现** —— `mqtt.js` 顶部加 `import { sameMessage } from './dedupe.js'`,把 `handleIncomingMessage` 里 `:185-194` 的两段内联去重替换为:

```js
  messages.update(list => {
    // 与历史链同一口径(见 lib/dedupe.js)
    if (list.some((m) => sameMessage(m, newMsg))) return list
```
(其后保留原有的 Desktop notification 与 `[...list, newMsg].slice(-max)` 逻辑)

- [ ] **Step 4:`cd server/web && npm test && npm run build` → 全绿 + exit 0

- [ ] **Step 5:提交**

```bash
git add server/web/src/lib/mqtt.js server/web/src/lib/mqtt.test.ts
git commit -m "refactor(web): 实时去重复用 sameMessage,并补无 id 载荷的回归守卫"
```

---

### Task A4:Topbar 手动刷新路径统一(第三套去重下线)

**Files:** Modify `server/web/src/components/layout/Topbar.svelte`(预检 Ruling 3:不新建组件测试文件)

> 注意:`vitest.config.ts` 的 `exclude` 含 `src/components/**/*.test.ts` → 组件测试**不会**被 `npm test` 收集。
> 因此本任务的验收以「**把判定逻辑放在 lib 层并被单测覆盖**」为准(见 Step 3),组件测试文件仅作补充(需在后续单独放开 exclude 才会跑)。

- [ ] **Step 1:无需新增单测(预检 Ruling 3)** —— A4 复用 A2 的 `mergeMessages`:刷新形状的用例与 A2 第一条同源,不新增覆盖,故不重复添加;组件测试又被 `vitest.config.ts` 的 `exclude` 排除。
  本任务的验证 = **调用点统一(grep)+ `npm test`/`npm run build` + 真机点击刷新**(见 Step 6)。

- [ ] **Step 3:实现** —— 把 `Topbar.svelte` 的 `handleRefresh`(`:41-65`)里自带的 `seen`/`contentSeen` 两套判定整体替换为:

```js
        messages.update((list) => {
          const max = $settings.maxMessages || 200
          return mergeMessages(list, incoming).slice(0, max)
        })
```
并在 `Topbar.svelte` 顶部 import 增加 `mergeMessages`(来自 `../../lib/store.js`),删除不再使用的 `seen`/`contentSeen` 代码。

- [ ] **Step 4:自证** —— `cd server/web && npm test && npm run build` 全绿;并 grep 确认 `Topbar.svelte` 内不再出现 `contentSeen`。

- [ ] **Step 5:提交**

```bash
git add server/web/src/components/layout/Topbar.svelte
git commit -m "fix(web): 手动刷新改用 mergeMessages,去掉第三套去重口径"
```

- [ ] **Step 6:端到端真机验收(必须;单测不足以证明)**

控制器 2026-09-22 实测基线(**修前**):唯一标题 T+1.2s = 1 行,**T+45s = 2 行**。
三段都要验:① 等 30s 轮询;② 点「刷新」按钮;③ 首屏加载。

```bash
# 1) 载入新前端(本地: cd server/web && npm run build;公网: 需部署机更新镜像)
# 2) 浏览器打开页面,确认左下角「已连接」
# 3) 发一条唯一标题
cd client/cli && ./target/release/notice-cli send --server "$SERVER" --token "$TOKEN" \
  --title "DEDUPE-$(date +%s)" --content '去重验收' --client dedupe-e2e
# 4) 用 CDP(evaluate)统计该标题出现次数: T+1s 应为 1;T+45s 仍应为 1;点刷新后仍为 1
```

---

## Part B — CLI 支持 `wss://`(2 个任务)

### Task B1:`parse_broker` + `build_config`(TDD)

**Files:** Create `client/cli/src/broker.rs`;Modify `client/cli/src/lib.rs`

- [ ] **Step 1:写失败测试 + 空实现** —— 新建 `client/cli/src/broker.rs`

```rust
//! `--broker` 解析与订阅配置组装(可单测,不依赖网络)。

use notice_mqtt::{MqttConfig, MqttTransport};

use crate::args::ListenArgs;

#[derive(Debug, PartialEq, Eq)]
pub struct BrokerAddr {
    pub transport: MqttTransport,
    pub host: String,
    pub port: u16,
}

/// 支持:
/// - 无 scheme:`host:port`(**端口必填**,与历史行为一致;仅 tcp),且 host 不得含 `:@/[]`;
/// - 带 scheme:`tcp|mqtt://`、`tls|mqtts://`、`ws://`、`wss://host[:port]`,
///   省略端口按 scheme 惯例(tcp 1883 / tls 8883 / ws 80 / wss 443),允许结尾一个 `/`。
/// 路径、userinfo、IPv6 字面量、端口 0 一律报错。
pub fn parse_broker(s: &str) -> Result<BrokerAddr, String> {
    todo!("按测试实现")
}

/// 由 `ListenArgs` 组装 `MqttConfig`(把「接线」也变成可单测的纯逻辑)。
pub fn build_config(args: &ListenArgs) -> Result<MqttConfig, String> {
    let b = parse_broker(&args.broker)?;
    Ok(MqttConfig {
        host: b.host,
        port: b.port,
        transport: b.transport,
        token: args.token.clone().unwrap_or_default(),
        subscribe_topic: args.topic.clone(),
        client_id: crate::args::resolve_client_id(args.client_id.clone()),
        client_id_prefix: args.client_id_prefix.clone(),
        ..Default::default()
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use clap::Parser;

    fn a(t: MqttTransport, h: &str, p: u16) -> BrokerAddr {
        BrokerAddr { transport: t, host: h.to_string(), port: p }
    }

    #[test]
    fn bare_host_port_is_tcp() {
        assert_eq!(parse_broker("127.0.0.1:9091").unwrap(), a(MqttTransport::Tcp, "127.0.0.1", 9091));
        assert_eq!(parse_broker("broker.example:1900").unwrap(), a(MqttTransport::Tcp, "broker.example", 1900));
    }

    #[test]
    fn schemes_and_cli_aliases() {
        assert_eq!(parse_broker("tcp://h:1900").unwrap(), a(MqttTransport::Tcp, "h", 1900));
        assert_eq!(parse_broker("mqtt://h:1900").unwrap(), a(MqttTransport::Tcp, "h", 1900));
        assert_eq!(parse_broker("tls://h:8883").unwrap(), a(MqttTransport::Tls, "h", 8883));
        assert_eq!(parse_broker("mqtts://h:8883").unwrap(), a(MqttTransport::Tls, "h", 8883));
        assert_eq!(parse_broker("ws://h:9092").unwrap(), a(MqttTransport::Ws, "h", 9092));
        assert_eq!(parse_broker("wss://h:7777").unwrap(), a(MqttTransport::Wss, "h", 7777));
    }

    #[test]
    fn omitted_port_uses_scheme_default() {
        assert_eq!(parse_broker("tcp://h").unwrap(), a(MqttTransport::Tcp, "h", 1883));
        assert_eq!(parse_broker("tls://h").unwrap(), a(MqttTransport::Tls, "h", 8883));
        assert_eq!(parse_broker("ws://h").unwrap(), a(MqttTransport::Ws, "h", 80));
        assert_eq!(parse_broker("wss://h").unwrap(), a(MqttTransport::Wss, "h", 443));
    }

    #[test]
    fn trailing_slash_ok_real_path_rejected() {
        assert_eq!(parse_broker("wss://h:7777/").unwrap(), a(MqttTransport::Wss, "h", 7777));
        assert!(parse_broker("wss://h:7777/mqtt").is_err());
        assert!(parse_broker("host/foo:9091").is_err());
    }

    #[test]
    fn ipv6_userinfo_port0_rejected() {
        assert!(parse_broker("wss://[::1]:7777").is_err());
        assert!(parse_broker("[::1]:9091").is_err());
        assert!(parse_broker("::1").is_err());
        assert!(parse_broker("wss://user@h:7777").is_err());
        assert!(parse_broker("h:0").is_err());
    }

    #[test]
    fn invalid_inputs_error() {
        assert!(parse_broker("").is_err());
        assert!(parse_broker("foo://h").is_err());
        assert!(parse_broker("wss://").is_err());
        assert!(parse_broker("wss://h:not-a-port").is_err());
        assert!(parse_broker("h").is_err());          // 无 scheme 必须带端口(保持历史严格性)
    }

    #[test]
    fn build_config_wires_transport() {
        // 接线回归:仅靠 parse_broker 的单测抓不到「subscribe.rs 忘了传 transport」
        use clap::Parser;
        let cli = crate::args::Cli::parse_from([
            "notice-cli", "listen", "--broker", "wss://h:7777", "--token", "tok", "--topic", "notice/#",
        ]);
        let args = match cli.command {
            crate::args::Command::Listen(a) => a,
            _ => unreachable!("仅测试 listen"),
        };
        let cfg = build_config(&args).unwrap();
        assert_eq!(cfg.transport, MqttTransport::Wss);
        assert_eq!(cfg.host, "h");
        assert_eq!(cfg.port, 7777);
        assert_eq!(cfg.token, "tok");
    }
}
```

> 说明:`Cli::parse_from(...).listen_args()` 为示意 —— 若 `Command` 无此访问器,直接在测试里构造 `ListenArgs { broker: "wss://h:7777".into(), topic: "notice/#".into(), token: Some("tok".into()), ..Default::default() }`(需为 `ListenArgs` 派生 `Default`;或写明各字段默认值)。**执行者请按 `args.rs` 实际形状择一,保持测试可编译。**

- [ ] **Step 2:接线模块并跑测试确认失败**

```bash
cd client/cli
# src/lib.rs 追加:  pub mod broker;
cargo test --lib broker        # 期望:todo! panic → 失败
```

- [ ] **Step 3:实现**(完整代码)

```rust
pub fn parse_broker(s: &str) -> Result<BrokerAddr, String> {
    let raw = s.trim();
    if raw.is_empty() {
        return Err("broker 不能为空".to_string());
    }

    if let Some((scheme, rest)) = raw.split_once("://") {
        let transport = match scheme.to_ascii_lowercase().as_str() {
            "tcp" | "mqtt" => MqttTransport::Tcp,   // mqtt/mqtts 为 CLI 专属别名(内核只认 tcp/tls/ws/wss)
            "tls" | "mqtts" => MqttTransport::Tls,
            "ws" => MqttTransport::Ws,
            "wss" => MqttTransport::Wss,
            other => {
                return Err(format!(
                    "不支持的 broker scheme: {other}(支持 tcp/mqtt/tls/mqtts/ws/wss)"
                ))
            }
        };
        let rest = rest.strip_suffix('/').unwrap_or(rest);
        let (host, port) = split_host_opt_port(rest)?;
        let port = port.unwrap_or(match transport {
            MqttTransport::Tcp => 1883,
            MqttTransport::Tls => 8883,
            MqttTransport::Ws => 80,
            MqttTransport::Wss => 443,
        });
        return Ok(BrokerAddr { transport, host, port });
    }

    // 无 scheme:保持历史严格性 —— 必须是 host:port,且只走 tcp
    let (host, port) = split_host_opt_port(raw)?;
    let port = port.ok_or_else(|| format!("broker 缺少端口(应为 host:port): {raw}"))?;
    Ok(BrokerAddr { transport: MqttTransport::Tcp, host, port })
}

/// `host[:port]` → `(host, Option<port>)`;两分支共用,显式拒绝 IPv6/路径/userinfo/端口 0。
fn split_host_opt_port(s: &str) -> Result<(String, Option<u16>), String> {
    if s.contains('/') {
        return Err(format!("broker 不支持路径: {s}"));
    }
    if s.contains('@') {
        return Err(format!("broker 不支持 userinfo: {s}"));
    }
    let (host, port) = match s.rsplit_once(':') {
        Some((h, p)) => (h, Some(p)),
        None => (s, None),
    };
    let host = host.trim();
    if host.is_empty() {
        return Err(format!("broker 缺少 host: {s}"));
    }
    if host.contains(':') || host.contains('[') || host.contains(']') {
        return Err(format!("broker 不支持 IPv6 字面量: {s}"));
    }
    let port = match port {
        None => None,
        Some(p) => {
            let n = p
                .trim()
                .parse::<u16>()
                .map_err(|_| format!("broker 端口非法: {p}"))?;
            if n == 0 {
                return Err("broker 端口不能为 0".to_string());
            }
            Some(n)
        }
    };
    Ok((host.to_string(), port))
}
```

- [ ] **Step 4:跑测试 + clippy**

```bash
cd client/cli && cargo test --lib broker && cargo clippy --all-targets -- -D warnings
```

- [ ] **Step 5:提交**

```bash
git add client/cli/src/broker.rs client/cli/src/lib.rs
git commit -m "feat(cli): broker 解析 + 订阅配置组装(支持 wss/tls/ws,接线可单测)"
```

---

### Task B2:接线 `run()` + 文档 + 公网真机验收

**Files:** Modify `client/cli/src/subscribe.rs`, `client/cli/src/args.rs`, `client/cli/README.md`

- [ ] **Step 1:改 `subscribe.rs`**

把 `:85-94` 的 `split_host_port` + `MqttConfig { … }` 一段替换为:

```rust
    let cfg = crate::broker::build_config(&args)?;
```
并删除 `split_host_port` 及其单测(`:7/154-157`,全仓仅此处使用);连接失败提示补一句
"若连公网部署,请用 `--broker wss://<host>:<port>`"。

- [ ] **Step 2:改 `args.rs` 帮助文案**

```rust
    /// MQTT broker 地址:host:port(= tcp,端口必填)
    /// 或 tcp|mqtt|tls|mqtts|ws|wss://host[:port](省略端口按 scheme 惯例 1883/8883/80/443)
    #[arg(long, default_value = "127.0.0.1:9091")]
    pub broker: String,
```

- [ ] **Step 3:同步 `client/cli/README.md`**

(a) 更新既有 `--broker` 表格行(现 `README.md:38` 仍写 "host:port;…暂不支持 IPv6")为:
    `host:port 或 tcp|mqtt|tls|mqtts|ws|wss://host[:port](省略端口按 scheme 惯例;不支持 IPv6 字面量)`
(b) 追加一段:

```markdown
订阅公网部署(只暴露 WSS 时):

    notice-cli listen --broker wss://<部署域名>:<端口> --token "$TOKEN" --topic 'notice/#'

信任根说明:内核**只内置 Mozilla 根证书(webpki-roots)**,不读操作系统信任库。
本地自签世界线(core/notice-mqtt/tests/tls_worldline.sh,8883/Caddy 8443)需要内核 `test-tls-root` 特性 +
`NOTICE_TEST_TLS_ROOT_PEM`;client/cli 默认未启用该特性,故用 CLI 连自签世界线会校验失败(本期不支持)。
```

- [ ] **Step 4:自证**

```bash
cd client/cli && cargo test && cargo clippy --all-targets -- -D warnings
```

- [ ] **Step 5:公网真机验收(必须)**

``````````bash
cd client/cli
cargo build --release
./target/release/notice-cli listen --broker "$BROKER" --token "$TOKEN" --topic 'notice/#' > /tmp/cli-wss.log 2>&1 &
LPID=$!
sleep 4
./target/release/notice-cli send --server "$SERVER" --token "$TOKEN" \
  --title "CLI-WSS-$(date +%s)" --content 'cli wss 订阅验收' --client cli-wss
sleep 4
grep -E "已连接并订阅|CLI-WSS-" /tmp/cli-wss.log     # 期望:两行都在
kill $LPID
`````````

其中 `BROKER=wss://<部署域名>:<端口>`、`SERVER=https://<部署域名>:<端口>`(2026-09-22 实测评测环境的实测值;
仓内无该地址,属**控制器外部实测记录**)。**修前基线(控制器实测):** 公网 9091/9092 均不可达,CLI 只支持 `host:port`+TCP → 该订阅必然失败。

- [ ] **Step 6:提交**

```bash
git add client/cli/src/subscribe.rs client/cli/src/args.rs client/cli/README.md
git commit -m "feat(cli): listen 支持 wss 等 scheme,可订阅公网部署"
```

---

## 验收标准(整体)

1. `cd server/web && npm test` 全绿(实际 8 文件 / 91 用例)。新增用例:**dedupe 11 条**(A1)+ **mergeMessages 3 条**(A2)+ **mqtt 3 条**(A3)= **17 条**(其中 2 条为时间窗端点用例,守住 `<`→`<=` 的变更);
2. 端到端(Web):唯一标题在 **T+1s、T+45s(轮询后)、点「刷新」后**都只有 1 行(修前 T+45s 变 2);
3. `cd client/cli && cargo test && cargo clippy --all-targets -- -D warnings` 全绿,其中 **`build_config` 接线单测**必须存在并断言 `transport == Wss`;
4. 端到端(CLI):`notice-cli listen --broker wss://<部署域名>:<端口>` 能连上并收到另一条 send 的消息;
5. 不回归:裸 `--broker host:port`(tcp,端口必填)行为不变;`h` 无端口仍报错;Web 既有 `mergeMessages` 用例(:92-99)继续通过。

## 风险与对策

| 风险 | 对策 |
|---|---|
| 把两条同文消息误并 | 仅当**两侧都是服务端数字 id** 时按 id 判(不同即不同);其余走指纹+5s 窗,并有「15 vs 16」护栏用例 |
| 非 JSON 载荷无 id 时漏并 | 非权威 id(缺失/UUID)一律走指纹;A3 两条用例双向锁定 |
| 刷新按钮仍产生重复 | A4 把 Topbar 的第三套去重也切到「BT»mergeMessages` |
| 组件测试不进 `npm test` | 判定逻辑下沉到 `lib/dedupe.js`/`mergeMessages` 并被单测覆盖;组件测试文件仅补充(放开 exclude 前不跑) |
| 公网验收时部署仍是旧前端 | 先核对页面 bundle hash 与 `/status` 的 version;必要时本地起服务验收 |
| CLI 接线被静默改坏 | `build_config` 纯函数 + 单测断言 `transport` |
| 自签证书世界线连不上 | README 明确"仅内置 Mozilla 根、本期不支持自签",避免误导 |

## 不在本计划范围

- Android 端同类去重(实测**无重复**);
- Web F1/F2 的部署更新;
- `store.js` 缓存层 `dedupByContent`(分钟粒度)口径迁移(既有行为,另议);
- Web 列表空标题显示「通知」、列表不自动滚到最新等既有项;
- 自定义 CA 参数(自签世界线用 CLI 订阅)。
