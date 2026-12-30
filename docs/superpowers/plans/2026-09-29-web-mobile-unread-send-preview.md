# Web 移动端未读标记 / 发送入口 / 列表换行 实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.
>
> 修订历史:v1 初稿(2026-09-29)→ **v2 两阶段评审后修订**(独立评审给出 4 Critical + 6 Important + 7 Minor,逐条核对属实后落地)。v2 的实质变化:① 未读边界从"客户端墙钟游标"改成**纯服务端时间戳边界**,并去掉 pagehide / visibilitychange 接线(一并解掉评审 C3 的换服串味、I2 的升级首开、以及两端时钟不一致的风险);② 补上仓库全局 localStorage 是**无状态替身**这个坑(评审 C1);③ E2E 拆出登录/重开并加落盘等待(评审 I1);④ RED 顺序理顺,用例先于接线(评审 I3);⑤ 软键盘兜底从死代码改成真接线(评审 C4);⑥ 新增 Task 8 收口文档计数与线上部署(评审 I6)。

**Goal:** ① 让"页面不在时到达的服务端消息"在再次打开 Web UI 时显示未读,并且点开后保持已读;② 让移动端底部发送入口(FAB)与发送面板的「发送消息」在任何手机浏览器底栏 / 系统手势条 / 软键盘下都可见可点;③ 让消息列表卡片保留内容换行(详情弹窗的 Markdown 换行已实测正确,补守卫防回归);④ 顺手修掉构建产物里的媒体查询范围语法断点;⑤ 收口文档数字与线上部署。

**Architecture / 根因(2026-09-29 实测,命令与原始输出见下面「取证 E1–E4」段):**

| 报障 | 复现结论 | 根因 | 归属 |
|---|---|---|---|
| 移动端没有未读标记 | **已端到端复现** | 只有实时 MQTT 收包写 unread:true;三条服务端来源路径(首屏历史 / 30s 轮询 / 手动刷新)全部硬编码 unread:false | Task 1–3 |
| 移动端没有发送按钮 | **模拟环境未复现**(FAB 可见可点);真机取证待做 | 发送入口只有贴底 44px FAB;`#app` 与 `.app-layout` 用 100vh + html/body overflow:hidden,全项目无 dvh / safe-area / visualViewport;发送面板"发送消息"按钮同样贴底 | Task 5–6 |
| md 渲染没有换行 | 详情弹窗**已正确**(单换行 → `<br>`);列表卡片预览被压成一行 | `renderPreview()` 用 `\s+` 折叠空白;`.msg-content-preview` 未设 white-space | Task 4 |

**修复策略:**

- **未读 = "比已读边界更新的服务端消息"**。边界(per broker+token,localStorage)用**服务端时间戳**表示,只在"加载/刷新落地"时推进;两条来源都成立:
  - 无边界但本地有消息缓存(老用户升级) → 用**缓存里最新一条的时间戳**建边界 → 升级后第一次打开时,"上次看到之后到达的离线消息"仍判未读;
  - 完全没有缓存(全新浏览器) → 首屏 history 落地时用 history 里最新一条建边界(history 一律已读,避免刚登录满屏红点);history 为空则边界落 `0`,之后任何消息都算未读。
  全程不与客户端墙钟比较,两端时钟不一致也不会判反。**不新增任何 pagehide / visibilitychange 接线**,每次消费都按当前 `settings` 解析边界(换服务器 / 换 token 立刻跟随)。
- **移动端可达性**:`100dvh`(保留 vh 兜底)+ `var(--app-height, 100dvh)`(visualViewport 驱动,覆盖 iOS 软键盘)+ 底部元素 `env(safe-area-inset-bottom)` + viewport meta 补 `viewport-fit=cover` / `interactive-widget=resizes-content`。**先真机取证(Task 5)确认遮挡来源,再落地(Task 6)**;Task 6 的四件套无条件全落(三类都是已知移动端通病且互不冲突)。
- **列表预览**:把 `renderPreview` 抽到 `src/lib/preview.js`(组件测试被 vitest 排除,抽出来才能单测),保留换行、只折叠行内空白与连续空行;卡片 CSS 加 `white-space: pre-line`。
- **构建兼容**:`build.cssTarget` 钉 `chrome87/safari14/firefox78/edge88`,阻止 lightningcss 把 `max-width:640px` 压成范围语法 `width<=640px`(已实测复现与修复),并加产物守卫脚本。

**关键决策点(需你确认;未回复则按此默认执行):**

1. **未读边界的三种首开语义**(见上):老用户升级用缓存最新一条;全新浏览器首屏历史一律已读、以首屏最新一条建边界;首屏为空则边界落 0(之后到达的都算未读)。若你要"全新浏览器也把历史全标未读",把 `resolveReadCursor` 的 `return null` 分支改成 `return 0` 即可(单点 + 一条单测)。
2. **不加"全部已读"按钮**:已读态由"点开该条"写进消息缓存(`MessageList.svelte:26` 既有行为,必须保留);边界只在加载/刷新落地时推进,不在用户操作时推进。
3. **不启用组件测试**:`vitest.config.ts:11` 的 exclude 维持现状,所以 Task 3 / Task 6 的组件改动只有 E2E + 真机证据,没有单测。

**Tech Stack:** Svelte 5 + Vite 8(rolldown + lightningcss)+ vitest 4(browser 模式 / chromium,`cd server/web && npm test`)+ Playwright(E2E,含 `e2e:mobile-chrome` 项目)+ Go notice-server(mochi-mqtt broker)作为 E2E 后端。

**File Structure(改动锁定):**

| 文件 | 责任 | 归属 |
|---|---|---|
| `server/web/src/lib/unread.js`(新) | 已读边界:key 推导 / 读写 / `resolveReadCursor` / `commitReadCursor` / `isUnreadSince` | Task 1 |
| `server/web/src/lib/unread.test.ts`(新) | 上者单测(自装有状态 localStorage 替身;隔离、升级首开、空 history、max 不回退) | Task 1 |
| `server/web/src/lib/store.js` | 抽出并导出 `connectionFingerprint(s)`(`cacheKeyFor` 复用它;保留原 F1 注释) | Task 1 |
| `server/web/tests/e2e/unread.e2e.ts`(新) | 端到端:在线收到=未读 / 离开期间到达=未读 / 点开后保持已读 | Task 2 |
| `server/web/src/components/layout/AuthenticatedLayout.svelte` | 首屏历史 + 轮询改用边界(`:107` / `:55`);**不新增生命周期监听** | Task 3 |
| `server/web/src/components/layout/Topbar.svelte` | 手动刷新改用边界(`:51`) | Task 3 |
| `server/web/src/lib/preview.js`(新) | `renderPreview(text, maxChars)`:抹标记、保留换行 | Task 4 |
| `server/web/src/lib/preview.test.ts`(新) | 上者单测 + CRLF / 连续空行 / 超长截断 | Task 4 |
| `server/web/src/components/messages/MessageCard.svelte` | 删内联 preview、改 import(`:10-14`);`.msg-content-preview` 加 `white-space: pre-line`(`:72`) | Task 4 |
| `server/web/src/lib/utils.test.ts` | 补守卫:`renderMarkdown` 单换行含 `<br>`、空行分段 | Task 4 |
| `docs/superpowers/notes/2026-09-29-web-mobile-evidence.md`(新) | 真机取证记录(数值 + 截图路径 + Ruling) | Task 5 |
| `server/web/index.html` | viewport meta:`viewport-fit=cover` + `interactive-widget=resizes-content` | Task 6 |
| `server/web/src/app.css` | `html,body` / `#app` 改 dvh;`:root` 加 `--safe-bottom` | Task 6 |
| `server/web/src/lib/viewport.js`(新) | `bindViewportHeight(win, root)`:visualViewport → `--app-height`(纯函数可测) | Task 6 |
| `server/web/src/lib/viewport.test.ts`(新) | 上者单测(初始写入 / resize 更新 / 取消订阅 / 无 visualViewport 时 noop) | Task 6 |
| `server/web/src/components/layout/AuthenticatedLayout.svelte` | `.app-layout` 用 `var(--app-height, 100dvh)`(`:164-169`);`onMount` 调 `bindViewportHeight`、`onDestroy` 取消 | Task 6 |
| `server/web/src/components/send/SendFab.svelte` | `.fab` 的 `bottom` 叠加 `--safe-bottom`(`:10`) | Task 6 |
| `server/web/src/components/send/SendPanel.svelte` | `.send-panel` 的 `padding-bottom` 叠加 `--safe-bottom`(`:107`) | Task 6 |
| `server/web/src/components/layout/Sidebar.svelte` | `.footer` 的 `padding-bottom` 叠加 `--safe-bottom`(`:79`) | Task 6 |
| `server/web/vite.config.js` | `build.cssTarget`(`:6-9`) | Task 7 |
| `server/web/scripts/check-css-compat.mjs`(新) | 断言 dist CSS 无媒体查询范围语法 | Task 7 |
| `server/web/package.json` | 加 `check:css` 脚本 | Task 7 |
| `server/web/README.md` | 测试计数(`:61` 的 62、`:93` 的 91)与新增守卫脚本说明 | Task 8 |
| 发布链路(重建 dist / server 二进制、替换线上、线上 hash 复核) | 需用户明确授权 | Task 8 |

**非目标(明确不改,已实测确认或另案):**
1. **详情弹窗的 Markdown 渲染**:实测 `<p>第一行<br>第二行</p>` + 段间距 9.1px,**已经正确**,只补守卫用例(Task 4 Step 6)。
2. **组件测试启用**:`vitest.config.ts:11` 的 `exclude: ['src/components/**/*.test.ts']` 让 `MessageCard.test.ts` / `FilterBar.test.ts`(合计 13 例)从不执行;本计划所有可测逻辑一律下沉 `src/lib/`,组件改动靠 E2E / 构建 / 真机验收。
3. 不改 `server/`(Go)与 `core/`(Rust):未读是纯前端语义,服务端不提供已读接口。
4. 不做 PWA / Service Worker / 推送。

**Global Constraints:**
- 只改 `server/web/` 与 `docs/`;不动 `core/`、`server/*.go`、`client/`。
- **仓库级坑(评审 C1 实测)**:`vitest.setup.ts:4-11` 用 `vi.fn()` 给所有测试装了**无状态** localStorage(`getItem` 恒 undefined、`setItem` no-op)。任何碰 localStorage 的新测试**必须自装有状态替身**(照抄 `src/lib/store.cache.test.ts:5-13` 的 backing Map 写法),否则读回断言必挂。
- 中文 conventional commit;每任务先 RED 后 GREEN;**不 push、不 publish、不动线上**,除非用户单独授权(Task 8 的部署步骤一律先问)。
- 单测门禁:`cd server/web && npm test` 基线 = **8 文件 / 91 例全绿**(2026-09-29 实测,评审复核一致)。预期演进:Task 1 后 107、Task 4 后 117、Task 6 后 121;任何任务不得让总数减少或出现 failed。
- `server/web/dist/` 是 gitignore:`npm run build` 不会弄脏工作区,但 **E2E 前必须先 build**(`go:embed web/dist/*` 缺产物编译失败);起 broker 一律用 `STORAGE_PATH` / `LOG_FILE_PATH` 指向 `/tmp`,不写仓库。
- 真机相关结论必须附 `adb` 命令与截图路径;拿不到设备就在记录里写 **未验证**,禁止用"应该/大概"收口。

**Review Focus(最可能被漏掉、但用户会立刻撞上的 5 类输入/条件,每条都已挂到具体 Step 的测试上):**
1. **升级首开(有消息缓存、无边界)**:必须把"上次看到之后到达的离线消息"判未读 —— 这是报障那批(Task 1 Step 2「有缓存无边界」用例 + Task 2 的 E2E)。
2. **全新浏览器首开(无缓存)**:不允许满屏未读点(Task 1 Step 2「无缓存无边界 → null」用例)。
3. **点开过的消息**:轮询 / 手动刷新 / 重开页面后必须仍是已读,不能被历史份覆盖回去(Task 2 的 E2E + Task 3 的落盘等待)。
4. **换 broker / 换 token**:旧连接的边界不得作用于新连接(Task 1 Step 2 的隔离用例 + Task 3 Step 4 的「组件里不得缓存 readCursor」守卫)。
5. **内容含 CRLF、连续空行、超长单行**:列表预览不得退化成一行或撑破卡片(Task 4 Step 1)。

**验收矩阵:**

| 验收项 | 判据 | 证据形式 |
|---|---|---|
| 移动端未读(离线补洞) | `e2e:mobile-chrome` 下"离开期间到达的消息"再打开时为 unread,点开后保持已读 | `tests/e2e/unread.e2e.ts` 通过(先 RED 后 GREEN) |
| 移动端未读(实时) | 在线收到仍为 unread(不回归) | 同上 |
| 升级首开 | 有缓存无边界 → 以缓存最新一条为边界,更新的判未读 | `unread.test.ts` |
| 首次使用无满屏红点 | 无缓存无边界 → 返回 null,历史一律已读;空 history → 边界落 0 | `unread.test.ts` |
| 未读隔离 | 换 token 后边界互不影响;组件里不缓存边界 | `unread.test.ts` + Task 3 Step 4 grep |
| 列表换行 | 两行内容在卡片里保留换行(CSS clamp 仍为 2 行) | `preview.test.ts` + 真机截图 |
| 详情换行不回归 | `renderMarkdown` 单换行产 `<br>` | `utils.test.ts` |
| 发送入口可达 | 真机(或 320/360/390/412 模拟)FAB 与「发送消息」在可视区内且 `elementFromPoint` 命中 | Task 5 截图 + Task 6 几何断言 |
| 断点兼容 | 产物 CSS 不含 `width<=` 形式媒体查询 | `npm run check:css` |
| 全量单测 | `npm test` ≥ 107 passed / 0 failed(收口时 121) | 终端输出 |
| 线上生效 | 线上 `assets/index-*.js` 的 sha256 与本地 dist 一致且为新 hash | Task 8(需授权) |

---

## 取证 E1–E4(2026-09-29 实测)

**E1 复现基准(线上 = 仓库 dist = release 内嵌):**

    # 仓库 dist
    sha256sum server/web/dist/assets/index-Db_bO1dj.js
      6e9edc47fe212d068e042541a815524523c40bb440f47d451eecfa2083fd736b
    sha256sum server/web/dist/assets/index-BkTWfK6B.css
      7a85dbcb9e36f615aa2ac9ad28bf7dc49bb88e229d040c3914c7c58615e57084
    # 线上 https://9e6.myds.me:7777/assets/... 同 hash(独立评审亦复核一致)
    # v1.1.1 release 内嵌同一份:upx -d dist/v1.1.1/notice-server-v1.1.1-linux-amd64 后
    # strings 可见 web/dist/assets/index-Db_bO1dj.js 与 index-BkTWfK6B.css

**E2 未读 A/B(真 broker + 线上 v1.1.1 二进制 + iPhone 12 模拟):**

    AUTH_TOKEN=notice123 HTTP_PORT=19190 MQTT_TCP_PORT=19191 MQTT_WS_PORT=19192 \
      STORAGE_PATH=/tmp/notice-e2e/data LOG_FILE_PATH=/tmp/notice-e2e/server.log \
      ./dist/v1.1.1/notice-server-v1.1.1-linux-amd64

    A(页面开着时 POST /webhook → 实时 wasm 链路):
      A_conn="已连接", A_wasmLoaded=["index_bg-C_UYA6cc.wasm","index_bg-DcbqP1bb.wasm"], A_warn=[]
      A_after={ cards:1, dots:1, unreadCards:1 }
    B(页面不在时 POST /webhook,之后才打开页面):
      B_after={ cards:2, dots:0, unreadCards:0, titles:["离线消息B","实时消息A"] }

    另一组(无缓存 + broker 不可达 = 纯历史兜底):
      A_history_only={ msgCards:3, unreadDots:0, unreadCardClass:0 }

**E3 布局与视口:**

    390x844 : fab 16..60 y784..828 hit=line | topbarActions 256..370 | 宽度断点命中=true
    320x568 : fab 16..60 y508..552 hit=line | topbarActions 186..300
    740x360 : fab 236..280 y300..344 hit=line(侧栏常驻,断点不命中)
    打开面板后:发送消息 rect y613..646, inViewport=true
    几何前提:C_geometry={ vh:664, appHeight:664, appBottomGap:0, fabBottomGap:16,
                          bodyOverflow:"hidden", htmlOverflow:"hidden" }
    断点失效复刻(把桌面规则注回 390px 手机):topbarActions right=482 > 390(被挤出屏幕),
      metaText x=524(屏外);FAB 仍在屏内。
    源码:`dvh|safe-area|visualViewport|interactive-widget|viewport-fit` 在 src 与 index.html **0 命中**;
      `100vh` 命中 `app.css:67` 与 `AuthenticatedLayout.svelte:167`;`index.html:5` viewport 无 `viewport-fit`。

**E4 构建与测试基线:**

    # 默认构建产物(= 线上)→ 范围语法断点 5 处
    grep -o "@media[^{]*{" server/web/dist/assets/index-BkTWfK6B.css | sort | uniq -c
          5 @media (width<=640px){
    # 给 cssTarget 钉旧基线后重建(独立评审用 lightningcss 直接复现,结论一致)
    build.cssTarget = ['chrome87','safari14','firefox78','edge88']
          5 @media (max-width:640px){
    vite --version → vite/8.0.16 linux-x64 node-v24.13.0

    cd server/web && npm test → Test Files 8 passed (8) / Tests 91 passed (91)
    # 8 个文件:utils 36 / mqtt 17 / store 13 / dedupe 11 / store.cache 7 / connection 4 /
    #            mqtt-wasm 2 / utils-wasm 1 = 91
    # 组件测试被 vitest.config.ts:11 排除;强行纳入的复现方式:
    #   写一份临时 vitest 配置(root 指向 server/web,include 只放 src/components/**/*.test.ts),
    #   实测 Test Files 2 failed (2) / Tests 8 failed | 5 passed (13)

---

### Task 1: 已读边界内核(`src/lib/unread.js`)

**Files:**
- Create: `server/web/src/lib/unread.js`
- Create: `server/web/src/lib/unread.test.ts`
- Modify: `server/web/src/lib/store.js:9-26`(抽出并导出 `connectionFingerprint`,保留 19–23 行原 F1 注释)

**Interfaces:**
- Consumes: `settings` / `cacheKeyFor` / `loadCachedMessages`(`src/lib/store.js`)
- Produces:
  - `connectionFingerprint(s: {broker?: string, token?: string}): string`
  - `readCursorKey(s?): string`
  - `loadReadCursor(s?): number | null`
  - `saveReadCursor(ms: number, s?): void`
  - `isUnreadSince(timestamp: unknown, cursorMs: number | null): boolean`
  - `resolveReadCursor(s?): number | null`
  - `commitReadCursor(timestamps: unknown[], s?): number`

- [ ] **Step 1: 改 `store.js` 导出指纹(纯加法,`cacheKeyFor` 结果逐字节不变)**

`server/web/src/lib/store.js:9-26` 现状:

    /** FNV-1a 32bit:把 broker|token 折成稳定短指纹,避免把 token 明文写进 key */
    function fnv1a(str) {
      let h = 0x811c9dc5
      for (let i = 0; i < str.length; i++) {
        h ^= str.charCodeAt(i)
        h = Math.imul(h, 0x01000193)
      }
      return (h >>> 0).toString(16).padStart(8, '0')
    }

    /**
     * F1:消息缓存按「broker + token」隔离 —— 换服务器/换账号之后不再看到对方的本地缓存;
     * 切回同一服务器时重新加载它自己的缓存(旧 key 保留,不删除)。
     * @param {{broker?: string, token?: string}} s
     */
    export function cacheKeyFor(s) {
      return `${STORAGE_KEY_PREFIX}:${fnv1a(`${(s && s.broker) || ''}|${(s && s.token) || ''}`)}`
    }

在 `fnv1a` 之后新增一个导出、并让 `cacheKeyFor` 复用它(19–23 行的 F1 注释**原样保留**):

    /** 连接指纹:消息缓存与已读边界共用,保证两者按同一维度隔离 */
    export function connectionFingerprint(s) {
      return fnv1a(((s && s.broker) || '') + '|' + ((s && s.token) || ''))
    }

    /**
     * F1:消息缓存按「broker + token」隔离 —— 换服务器/换账号之后不再看到对方的本地缓存;
     * 切回同一服务器时重新加载它自己的缓存(旧 key 保留,不删除)。
     * @param {{broker?: string, token?: string}} s
     */
    export function cacheKeyFor(s) {
      return STORAGE_KEY_PREFIX + ':' + connectionFingerprint(s)
    }

- [ ] **Step 2: 先写失败用例 `src/lib/unread.test.ts`**

> ⚠ 必须**自装有状态 localStorage 替身**(仓库全局替身无状态,见 Global Constraints):照抄 `store.cache.test.ts:5-13` 的 backing Map 写法,并放在 `import ... from './unread.js'` **之前**。

    import { describe, it, expect, beforeEach } from 'vitest'

    // 仓库全局 setupFiles(vitest.setup.ts:4-11)装的是**无状态** localStorage 替身
    // (getItem 恒 undefined / setItem no-op),所以这里自装一份有状态的
    // (与 store.cache.test.ts:5-13 同款),否则读回断言必然为 null。
    const backing = new Map()
    Object.defineProperty(globalThis, 'localStorage', {
      value: {
        getItem: (k) => (backing.has(k) ? backing.get(k) : null),
        setItem: (k, v) => { backing.set(k, v) },
        removeItem: (k) => { backing.delete(k) },
        clear: () => backing.clear(),
      },
    })

    import {
      readCursorKey, loadReadCursor, saveReadCursor, isUnreadSince,
      resolveReadCursor, commitReadCursor,
    } from './unread.js'
    import { cacheKeyFor } from './store.js'

    const A = { broker: 'ws://a:1', token: 't1' }
    const B = { broker: 'ws://a:1', token: 't2' }
    const iso = (ms) => new Date(ms).toISOString()
    const seedCache = (s, msgs) => backing.set(cacheKeyFor(s), JSON.stringify(msgs))
    const cachedMsg = (id, ts) => ({ id, title: 'T' + id, content: 'C' + id, timestamp: iso(ts) })

    beforeEach(() => { backing.clear() })

    describe('readCursorKey', () => {
      it('按 broker+token 隔离', () => {
        expect(readCursorKey(A)).not.toBe(readCursorKey(B))
        expect(readCursorKey(A)).toBe(readCursorKey({ broker: 'ws://a:1', token: 't1' }))
      })
      it('前缀与消息缓存区分', () => {
        expect(readCursorKey(A).startsWith('noticeReadCursor:')).toBe(true)
      })
    })

    describe('load/save', () => {
      it('无边界返回 null', () => { expect(loadReadCursor(A)).toBeNull() })
      it('写入后可读回', () => { saveReadCursor(1000, A); expect(loadReadCursor(A)).toBe(1000) })
      it('坏值当无边界', () => { backing.set(readCursorKey(A), 'abc'); expect(loadReadCursor(A)).toBeNull() })
      it('互不串味', () => { saveReadCursor(1000, A); expect(loadReadCursor(B)).toBeNull() })
    })

    describe('isUnreadSince', () => {
      it('更新才是未读,严格大于', () => {
        expect(isUnreadSince(iso(2000), 1000)).toBe(true)
        expect(isUnreadSince(iso(1000), 1000)).toBe(false)
        expect(isUnreadSince(iso(500), 1000)).toBe(false)
      })
      it('边界未建立(null)时一律已读', () => {
        expect(isUnreadSince(iso(2000), null)).toBe(false)
      })
      it('非法时间戳按已读', () => {
        expect(isUnreadSince('not-a-date', 1000)).toBe(false)
        expect(isUnreadSince(undefined, 1000)).toBe(false)
      })
    })

    describe('resolveReadCursor', () => {
      it('无缓存且无边界 → null,且不落盘(交给首屏 history 建边界)', () => {
        expect(resolveReadCursor(A)).toBeNull()
        expect(loadReadCursor(A)).toBeNull()
      })
      it('有缓存无边界(升级首开)→ 边界 = 缓存里最新一条的 ts', () => {
        seedCache(A, [cachedMsg(1, 1000), cachedMsg(2, 3000), cachedMsg(3, 2000)])
        expect(resolveReadCursor(A)).toBe(3000)
        expect(loadReadCursor(A)).toBe(3000)
      })
      it('已有边界不被缓存最新值顶掉', () => {
        seedCache(A, [cachedMsg(1, 5000)])
        saveReadCursor(1000, A)
        expect(resolveReadCursor(A)).toBe(1000)
      })
      it('缓存在别的连接上,不影响本连接', () => {
        seedCache(B, [cachedMsg(1, 9000)])
        expect(resolveReadCursor(A)).toBeNull()
      })
    })

    describe('commitReadCursor', () => {
      it('首次落地:边界 = history 里最新一条', () => {
        expect(commitReadCursor([iso(1000), iso(4000), iso(2000)], A)).toBe(4000)
        expect(loadReadCursor(A)).toBe(4000)
      })
      it('history 为空且无边界 → 落 0(之后到达的都算未读)', () => {
        expect(commitReadCursor([], A)).toBe(0)
        expect(loadReadCursor(A)).toBe(0)
      })
      it('已有边界不回退(max 语义)', () => {
        saveReadCursor(5000, A)
        expect(commitReadCursor([iso(1000), iso(2000)], A)).toBe(5000)
      })
      it('忽略非法时间戳', () => {
        expect(commitReadCursor([undefined, 'bad', iso(7000)], A)).toBe(7000)
      })
    })

- [ ] **Step 3: 跑用例确认失败**

Run: `cd server/web && npx vitest run src/lib/unread.test.ts`
Expected: FAIL —— `Failed to resolve import "./unread.js"`

- [ ] **Step 4: 写 `src/lib/unread.js`**

    // 已读边界:把"服务端来源的消息算不算未读"从硬编码 unread:false 改成
    // "比已读边界更新的算未读"。边界按 broker+token 隔离(与消息缓存同一指纹)。
    //
    // 边界用**服务端时间戳**表示,不与客户端墙钟比较(两端时钟不一致也不会判反):
    //   · 升级首开(有缓存无边界) → 用缓存里最新一条的 ts 建边界,
    //     这样"上次看到之后到达的离线消息"仍判未读;
    //   · 全新浏览器(无缓存) → 返回 null,首屏 history 一律已读,
    //     再由 commitReadCursor() 用 history 里最新一条建边界;
    //   · 首屏 history 为空 → commit 落 0,之后任何消息都算未读;
    //   · 实时 MQTT 收包恒未读(见 lib/mqtt.js handleIncomingMessage),不受边界影响;
    //   · 每次消费都按当前 settings 解析边界 → 换服务器/换 token 立刻跟随,不留旧值。
    import { get } from 'svelte/store'
import { settings, connectionFingerprint, cacheKeyFor, loadCachedMessages } from './store.js'

    const READ_CURSOR_PREFIX = 'noticeReadCursor'

    function storage() {
      return typeof localStorage === 'undefined' ? null : localStorage
    }

    /** 取一批时间戳里最大的毫秒值;全非法/为空时返回 null */
    function maxTimestamp(timestamps) {
      let max = null
      for (const ts of timestamps || []) {
        const t = new Date(ts).getTime()
        if (Number.isFinite(t) && (max == null || t > max)) max = t
      }
      return max
    }

    /** @param {{broker?: string, token?: string}} [s] */
    export function readCursorKey(s = get(settings)) {
      return READ_CURSOR_PREFIX + ':' + connectionFingerprint(s)
    }

    /** @param {{broker?: string, token?: string}} [s] @returns {number | null} */
    export function loadReadCursor(s = get(settings)) {
      const ls = storage()
      if (!ls) return null
      try {
        const raw = ls.getItem(readCursorKey(s))
        if (raw == null || raw === '') return null
        const n = Number(raw)
        return Number.isFinite(n) ? n : null
      } catch { return null }
    }

    /** @param {number} ms @param {{broker?: string, token?: string}} [s] */
    export function saveReadCursor(ms, s = get(settings)) {
      const ls = storage()
      if (!ls) return
      try { ls.setItem(readCursorKey(s), String(ms)) } catch { /* 配额/隐私模式:忽略,退化为无边界 */ }
    }

    /**
     * 服务端来源消息的未读判定。边界为 null(尚未建立)表示首次运行 → 一律已读。
     * @param {unknown} timestamp @param {number | null} cursorMs
     */
    export function isUnreadSince(timestamp, cursorMs) {
      if (cursorMs == null) return false
      const t = new Date(/** @type {string} */ (timestamp)).getTime()
      return Number.isFinite(t) && t > cursorMs
    }

    /**
     * 取当前连接的已读边界。无边界但本地有消息缓存时,用缓存里最新一条的 ts 建边界
     * (老用户升级的首开场景);完全没有缓存时返回 null,由首屏 history 落地时 commit。
     * @param {{broker?: string, token?: string}} [s]
     */
    export function resolveReadCursor(s = get(settings)) {
      const stored = loadReadCursor(s)
      if (stored != null) return stored
      const newest = maxTimestamp(loadCachedMessages(cacheKeyFor(s)).map((m) => m.timestamp))
      if (newest == null) return null
      saveReadCursor(newest, s)
      return newest
    }

    /**
     * 首屏/手动刷新落地后推进边界:取"已经见过的最大服务端时间戳"。
     * history 为空时落 0(而不是 now):之后到达的任何消息都算未读。
     * @param {unknown[]} timestamps @param {{broker?: string, token?: string}} [s]
     */
    export function commitReadCursor(timestamps, s = get(settings)) {
      const stored = loadReadCursor(s)
      const next = Math.max(stored ?? 0, maxTimestamp(timestamps) ?? 0)
      saveReadCursor(next, s)
      return next
    }



- [ ] **Step 5: 跑用例确认通过**

Run: `cd server/web && npx vitest run src/lib/unread.test.ts`
Expected: PASS(16 例)

- [ ] **Step 6: 跑全量单测,确认没碰坏既有 91 例**

Run: `cd server/web && npm test`
Expected: `Test Files 9 passed (9)` / `Tests 107 passed (107)`(91 + 新增 16)

- [ ] **Step 7: Commit**

    git add server/web/src/lib/unread.js server/web/src/lib/unread.test.ts server/web/src/lib/store.js
    git commit -m "feat(web): 新增已读边界内核,服务端来源消息可按服务端时间戳判未读"

---

### Task 2: E2E 用例(先写,确认 RED)

**Files:**
- Create: `server/web/tests/e2e/unread.e2e.ts`

**Interfaces:**
- Consumes: 无(只依赖运行中的应用行为与 broker 的 `/webhook` / `/messages`)
- Produces: 可重复执行的移动端未读验收用例(`e2e:mobile-chrome` 与 `e2e:chromium` 两个 project 都跑)

> 本任务按 TDD 排在接线(Task 3)**之前**:Step 3 必须真的红,Task 3 才有 GREEN 可言。

- [ ] **Step 1: 起 broker(临时存储,别写仓库)**

终端 A:

    mkdir -p /tmp/notice-e2e/data
    cd server
    AUTH_TOKEN=notice123 STORAGE_PATH=/tmp/notice-e2e/data \
      LOG_FILE_PATH=/tmp/notice-e2e/server.log LOG_PRETTY=false \
      go run .          # HTTP:9090 / MQTT TCP:9091 / MQTT WS:9092

就绪判据:`curl -sf http://127.0.0.1:9090/health` 返回 `{"status":"ok"}`

- [ ] **Step 2: 写用例**

    import { test, expect } from '@playwright/test'

    const TOKEN = 'notice123'
    const uid = () => Date.now().toString(36) + Math.random().toString(16).slice(2, 6)

    // 首次进入:AuthView 表单登录
    async function login(page) {
      await page.goto('/')
      await page.fill('input[type="password"]', TOKEN)
      await page.click('button:has-text("验证并进入")')
    }

    // 已登录后再打开:token 已在 localStorage,App.svelte 自动鉴权,不会再出现密码框
    async function openApp(page) {
      await page.goto('/')
      await expect(page.locator('.page-title').first()).toContainText('消息', { timeout: 20000 })
      await expect(page.locator('.conn-label')).toContainText('已连接', { timeout: 20000 })
    }

    async function postMessage(page, title) {
      const res = await page.request.post('/webhook', {
        headers: { 'Content-Type': 'application/json', Authorization: 'Bearer ' + TOKEN },
        data: { title, content: '第一行\n第二行', client: 'e2e' },
      })
      expect(res.status()).toBe(200)
    }

    // 等 saveMessages 的 1s 防抖把 unread 落盘:否则 reload 后缓存里的旧 unread:true
    // 会在 mergeMessages(store.js:72 的 { ...m, ...out[i] })里赢过历史份,断言假失败。
    async function waitPersisted(page, title, unread) {
      await expect.poll(async () => page.evaluate(([t, u]) => {
        for (const k of Object.keys(localStorage)) {
          if (!k.startsWith('noticeMessages:')) continue
          const list = JSON.parse(localStorage.getItem(k) || '[]')
          const hit = list.find((m) => m.title === t)
          if (hit) return hit.unread === u
        }
        return false
      }, [title, unread]), { timeout: 5000 }).toBe(true)
    }

    const card = (page, title) => page.locator('.msg-card', { hasText: title }).first()

    test('实时收到的消息标记未读(不回归)', async ({ page }) => {
      await login(page)
      await openApp(page)
      const title = 'E2E 实时未读 ' + uid()
      await postMessage(page, title)
      await expect(card(page, title)).toBeVisible({ timeout: 20000 })
      await expect(card(page, title)).toHaveClass(/unread/, { timeout: 5000 })
    })

    test('离开期间到达的消息,再次打开时是未读;点开后保持已读', async ({ page }) => {
      await login(page)
      await openApp(page)
      const title = 'E2E 离线补洞 ' + uid()

      // 真实离开:导航走会断掉 MQTT(等价手机切后台/关页面),期间到达的消息只能靠 /messages 兜底
      await page.goto('about:blank')
      await postMessage(page, title)
      await openApp(page)

      await expect(card(page, title)).toBeVisible({ timeout: 20000 })
      await expect(card(page, title)).toHaveClass(/unread/, { timeout: 5000 })

      // 点开 → 已读(MessageList.svelte:26 的既有行为,必须保留)
      await card(page, title).click()
      await expect(page.locator('.modal')).toBeVisible({ timeout: 5000 })
      await page.keyboard.press('Escape')
      await expect(card(page, title)).not.toHaveClass(/unread/, { timeout: 5000 })

      // 等"已读"落盘后再 reload(见 waitPersisted 注释),然后验证已读不被历史份覆盖回去
      await waitPersisted(page, title, false)
      await page.reload()
      await expect(card(page, title)).toBeVisible({ timeout: 20000 })
      await expect(card(page, title)).not.toHaveClass(/unread/, { timeout: 5000 })
    })

- [ ] **Step 3: 跑移动端 project,确认 RED(此时 Task 3 尚未接线)**

Run: `cd server/web && npx playwright test tests/e2e/unread.e2e.ts --project=e2e:mobile-chrome`
Expected: 第 1 条(实时)**PASS**;第 2 条 **FAIL**,失败点是 `toHaveClass(/unread/)` —— 离开期间到达的消息从 `/messages` 历史回来时是 `unread: false`(这正是本次报障点)。把这条 RED 原始输出贴进任务记录。

> RED 成立的前提已核实:wasm MQTT 客户端每次 connect 都用**新的随机 client_id**(`core/notice-mqtt/src/lib.rs:138-151` 的 `make_client_id` 在 wasm 分支产出 `{prefix}-{9位随机}-{毫秒}`),broker 不会把上一会话的离线队列补给新会话,所以"离开期间到达的消息"只能从 `/messages` 历史兜底回来 —— 这条路径在接线前就是 `unread: false`。

- [ ] **Step 4: Commit(故意先落一条红用例,由 Task 3 转绿)**

    git add server/web/tests/e2e/unread.e2e.ts
    git commit -m "test(web): 端到端守住离线补洞未读与点开即读(先红)"

---

### Task 3: 接线——三条服务端来源路径改用已读边界

**Files:**
- Modify: `server/web/src/components/layout/AuthenticatedLayout.svelte:55`(轮询)与 `:97-114`(首屏历史)
- Modify: `server/web/src/components/layout/Topbar.svelte:41-62`(手动刷新)

**Interfaces:**
- Consumes: Task 1 的 `resolveReadCursor` / `commitReadCursor` / `isUnreadSince`
- Produces: 无导出物;行为由 Task 2 的 E2E 覆盖

> ⚠ 组件测试被 `vitest.config.ts:11` 排除,本任务**不用单测**;验收 = grep 守卫 + 构建 + Task 2 的 E2E 转绿。
> ⚠ **不得**在组件里缓存边界(那是评审 C3 的换服串味根因):消费点每次调 `resolveReadCursor()`,它按当前 `settings` 解析。

- [ ] **Step 1: `AuthenticatedLayout.svelte` 首屏历史改用边界**

顶部 import 追加:

    import { resolveReadCursor, commitReadCursor, isUnreadSince } from '../../lib/unread.js'

`onMount` 里 `fetchMessages` 之后、构造 `history` 之前取边界;把 `AuthenticatedLayout.svelte:97-114` 改成:

    const res = await fetchMessages(s.token, 50)
    if (res.ok && Array.isArray(res.data?.data?.messages)) {
      const apiMessages = res.data.data.messages
      // 边界按当前 settings 解析(无边界但本地有缓存 → 用缓存最新一条;都没有 → null = 首屏一律已读)
      const readCursor = resolveReadCursor()
      const history = await Promise.all(apiMessages.map(async m =>
        await normalizeAndCategorize({
          id: m.id,
          topic: m.topic,
          title: m.title,
          content: m.content,
          timestamp: m.timestamp,
          client: m.client,
          unread: isUnreadSince(m.timestamp, readCursor),
        })
      ))
      messages.update(list => {
        const max = $settings.maxMessages || 200
        return mergeMessages(list, history).slice(0, max)
      })
      // 落地后推进边界:下次打开时"比这次见过的更新的"才算未读
      commitReadCursor(apiMessages.map(m => m.timestamp))
    }

- [ ] **Step 2: `pollMessages()` 同样改用边界**

在 `pollMessages()` 里 `if (res.ok && Array.isArray(...))` 之后、`Promise.all` 之前加一行(局部变量,不进组件级):

    const readCursor = resolveReadCursor()

把 `AuthenticatedLayout.svelte:55` 的 `unread: false,` 改成:

    unread: isUnreadSince(m.timestamp, readCursor),

> 轮询**不** commit:轮询消息若已在缓存里,`mergeMessages` 会保留它的未读态;若不在缓存里,它比边界新 → 判未读,语义正确。

- [ ] **Step 3: `Topbar.svelte` 的刷新路径改用边界**

import 追加:

    import { resolveReadCursor, commitReadCursor, isUnreadSince } from '../../lib/unread.js'

`handleRefresh` 里 `const s = $settings` 之后加:

    const readCursor = resolveReadCursor()

把 `Topbar.svelte:51` 的 `unread: false,` 改成:

    unread: isUnreadSince(m.timestamp, readCursor),

并在 `messages.update(...)` 之后(刷新也是"整表落地")加:

    commitReadCursor(res.data.data.messages.map(m => m.timestamp))

- [ ] **Step 4: grep 守卫:三条服务端来源不再硬编码已读,且组件里不缓存边界**

Run: `grep -rn "unread: false," server/web/src --include='*.svelte' --include='*.js'`
Expected: 无输出。

> 必须带**尾逗号**:`MessageList.svelte:26` 的 `{ ...m, unread: false }`(无逗号)是"点开即读",必须保留;三条服务端来源是带尾逗号的 `unread: false,`(`AuthenticatedLayout:55` / `:107`、`Topbar:51`)。`--include='*.js'` 本来就不匹配 `*.ts`,测试夹具不会被卷进来。

Run: `grep -rn "let readCursor" server/web/src`
Expected: 无输出(评审 C3 的回归守卫:边界不得缓存在组件里)。

- [ ] **Step 5: 构建 + 全量单测**

Run: `cd server/web && npm run build && npm test`
Expected: 构建成功;`Tests 107 passed (107)`(Task 1 之后的总数)

- [ ] **Step 6: 跑 E2E,确认 Task 2 的两条用例转绿**

Run: `cd server/web && npx playwright test tests/e2e/unread.e2e.ts --project=e2e:mobile-chrome --project=e2e:chromium`
Expected: 2 个 project × 2 用例全 PASS(把 GREEN 原始输出贴进任务记录)

- [ ] **Step 7: Commit**

    git add server/web/src/components/layout/AuthenticatedLayout.svelte server/web/src/components/layout/Topbar.svelte
    git commit -m "feat(web): 历史/轮询/刷新三路改用已读边界(服务端时间戳语义)"

---

### Task 4: 列表卡片保留换行(`src/lib/preview.js`)+ 详情换行守卫

**Files:**
- Create: `server/web/src/lib/preview.js`
- Create: `server/web/src/lib/preview.test.ts`
- Modify: `server/web/src/components/messages/MessageCard.svelte:10-14、:72`
- Modify: `server/web/src/lib/utils.test.ts`(补守卫用例)

**Interfaces:**
- Produces: `renderPreview(text: unknown, maxChars?: number): string`(text 为 null/空 → `''`;保留 `\n`,折叠行内空白与连续空行,超长截断加 `...`)

- [ ] **Step 1: 先写失败用例 `src/lib/preview.test.ts`**

    import { describe, it, expect } from 'vitest'
    import { renderPreview } from './preview.js'

    describe('renderPreview', () => {
      it('保留换行', () => {
        expect(renderPreview('第一行\n第二行')).toBe('第一行\n第二行')
      })
      it('CRLF 归一成 LF', () => {
        expect(renderPreview('a\r\nb')).toBe('a\nb')
      })
      it('折叠连续空行但保留一个段落间隔', () => {
        expect(renderPreview('a\n\n\n\nb')).toBe('a\n\nb')
      })
      it('行内多余空白折叠、行首尾去空白', () => {
        expect(renderPreview('  a   b  \n   c ')).toBe('a b\nc')
      })
      it('抹掉 Markdown 标记(与旧行为一致)', () => {
        expect(renderPreview('# 标题\n**粗体**')).toBe('标题\n粗体')
      })
      it('空值返回空串', () => {
        expect(renderPreview('')).toBe('')
        expect(renderPreview(null)).toBe('')
        expect(renderPreview(undefined)).toBe('')
      })
      it('超长截断', () => {
        expect(renderPreview('x'.repeat(300))).toBe('x'.repeat(180) + '...')
      })
      it('多行超长时按总长截断', () => {
        const out = renderPreview('1'.repeat(150) + '\n' + '2'.repeat(150))
        expect(out.length).toBe(183)
        expect(out.endsWith('...')).toBe(true)
      })
    })

- [ ] **Step 2: 跑用例确认失败**

Run: `cd server/web && npx vitest run src/lib/preview.test.ts`
Expected: FAIL —— `Failed to resolve import "./preview.js"`

- [ ] **Step 3: 写 `src/lib/preview.js`**

    /**
     * 列表卡片的内容预览:抹掉 Markdown 标记,但**保留原始换行**(最多 maxChars 字符)。
     * 旧实现在 MessageCard.svelte 内联,用 \s+ 把换行也折叠成空格 → 多行内容永远显示成一行。
     * 视觉行数仍由 CSS 的 -webkit-line-clamp:2 负责。
     * @param {unknown} text @param {number} [maxChars]
     */
    export function renderPreview(text, maxChars = 180) {
      if (text == null || text === '') return ''
      const normalized = String(text)
        .replace(/\r\n?/g, '\n')
        .replace(/[#*`\[\]()>|_-]/g, ' ')
      const lines = normalized.split('\n').map((line) => line.replace(/[ \t]+/g, ' ').trim())
      const collapsed = []
      for (const line of lines) {
        if (line === '' && collapsed[collapsed.length - 1] === '') continue
        collapsed.push(line)
      }
      let out = collapsed.join('\n').replace(/^\n+/, '')
      if (out.length > maxChars) out = out.slice(0, maxChars) + '...'
      return out
    }

- [ ] **Step 4: 跑用例确认通过**

Run: `cd server/web && npx vitest run src/lib/preview.test.ts`
Expected: PASS(8 例)

- [ ] **Step 5: `MessageCard.svelte` 改用它 + CSS 保留换行**

删掉组件内联的 `renderPreview`(`MessageCard.svelte:10-14`),import 追加:

    import { renderPreview } from '../../lib/preview.js'

模板 `:49` 的 `{renderPreview(msg.content)}` 不变。样式 `.msg-content-preview`(`:72`)追加一个属性:

    .msg-content-preview { font-size:13px; color:var(--text-secondary); line-height:1.45; display:-webkit-box; -webkit-line-clamp:2; -webkit-box-orient:vertical; overflow:hidden; word-break:break-word; white-space:pre-line; }

(已实测:`white-space:pre-line` + `-webkit-line-clamp:2` 在 chromium 下高度 38px = 两行,不冲突。)

- [ ] **Step 6: 补详情换行守卫(防止有人把 `breaks:true` 关掉)**

`server/web/src/lib/utils.test.ts` 的 `describe('renderMarkdown')` 里加:

    it('单个换行渲染为 <br>(详情弹窗换行依赖 breaks:true)', () => {
      expect(renderMarkdown('第一行\n第二行')).toContain('<br>')
    })

    it('空行分段渲染为两个 <p>', () => {
      expect(renderMarkdown('a\n\nb').match(/<p>/g)?.length).toBe(2)
    })

- [ ] **Step 7: 构建 + 全量单测**

Run: `cd server/web && npm run build && npm test`
Expected: `Tests 117 passed`(107 + 8 + 2)、0 failed

- [ ] **Step 8: Commit**

    git add server/web/src/lib/preview.js server/web/src/lib/preview.test.ts \
      server/web/src/components/messages/MessageCard.svelte server/web/src/lib/utils.test.ts
    git commit -m "fix(web): 列表预览保留换行,并给详情 Markdown 换行补守卫"

---

### Task 5: 真机取证——发送按钮到底被什么挡住了(先证据、后修复)

**Files:**
- Create: `docs/superpowers/notes/2026-09-29-web-mobile-evidence.md`(数值 + 截图路径 + Ruling)
- Create: `docs/superpowers/design/2026-09-29-web-mobile-evidence/`(截图目录)

**Interfaces:**
- Produces: 一页取证记录,含三条候选机制的判别结论:①浏览器底栏(100vh > 可视高度)②系统手势条/刘海(无 safe-area)③软键盘(无 interactive-widget/visualViewport)

- [ ] **Step 1: 连设备并确认可调试**

    adb devices
    adb shell wm size          # 屏幕分辨率(先取稳定量;dumpsys 字段名随 Android 版本变)
    adb shell wm density
    adb shell dumpsys window | grep -E "mCurrentFocus|cur=" | head -5   # 只看焦点窗口,够判定当前是不是浏览器

若 `adb devices` 为空 → 记录"**未验证**",本任务只产出 Playwright 模拟侧数据;Task 6 照常落地(四件套都是已知移动端通病且互不冲突),但证据文件与最终报告都要标注"该条无真机证据"。

- [ ] **Step 2: 在真机 Chrome 打开 Web UI 并打开 CDP 通道**

    adb shell am start -a android.intent.action.VIEW -d "https://9e6.myds.me:7777/"
    adb forward tcp:9222 localabstract:chrome_devtools_remote

人工在手机上输入 token 进入消息页(想验证修复后的版本,见 Task 6 Step 6 的自托管做法)。

- [ ] **Step 3: 取数值(遮挡判别的关键量)**

用 Playwright `chromium.connectOverCDP('http://127.0.0.1:9222')` 连真机页,执行:

    ({
      innerHeight: window.innerHeight,
      clientHeight: document.documentElement.clientHeight,
      visualViewportHeight: window.visualViewport && window.visualViewport.height,
      appHeight: document.querySelector('#app').getBoundingClientRect().height,
      fabRect: (function(){var b=document.querySelector('button[aria-label="打开发送面板"]').getBoundingClientRect();return { top:Math.round(b.top), bottom:Math.round(b.bottom) }})(),
      fabHit: (function(){var el=document.querySelector('button[aria-label="打开发送面板"]');var b=el.getBoundingClientRect();var t=document.elementFromPoint(Math.round(b.x+b.width/2),Math.round(b.y+b.height/2));return t?t.tagName+'.'+t.className:'null'})(),
      vvOffsetTop: window.visualViewport && window.visualViewport.offsetTop,
    })

判别规则(写进证据文件):
- `innerHeight < appHeight` 或 `visualViewportHeight < appHeight` → **机制①成立**(底栏/可视区小于 100vh 布局区)。
- `fabRect.bottom > visualViewportHeight` → FAB 落在可视区之外(被底栏覆盖的直接证据)。
- `fabHit !== 'line'`(命中的不是 FAB 里的 SVG)→ FAB 被别的东西盖住,记录 `fabHit` 的真实值。
- 聚焦内容输入框后再取一次 → 若 `fabRect.bottom > visualViewportHeight` 则**机制③成立**(键盘遮挡)。

- [ ] **Step 4: 截图取证**

    mkdir -p docs/superpowers/design/2026-09-29-web-mobile-evidence
    adb exec-out screencap -p > docs/superpowers/design/2026-09-29-web-mobile-evidence/fab-before.png

再补一张聚焦键盘态 `fab-keyboard.png`、一张修复后 `fab-fixed.png`(修复后那张在 Task 6 收尾时补)。

- [ ] **Step 5: 写 Ruling 并 Commit**

在 `docs/superpowers/notes/2026-09-29-web-mobile-evidence.md` 里记录:设备型号/系统/浏览器版本、上面每个数值的原始输出、截图相对路径、三条机制的判定结果。若三条都不成立 → **停下回报**,不按猜测改 CSS。

    git add docs/superpowers/notes/2026-09-29-web-mobile-evidence.md docs/superpowers/design/2026-09-29-web-mobile-evidence/
    git commit -m "docs(web): 真机取证移动端发送入口遮挡来源"

---

### Task 6: 移动端视口与安全区(发送入口可达)

**Files:**
- Modify: `server/web/index.html:5`
- Modify: `server/web/src/app.css:1-67`
- Create: `server/web/src/lib/viewport.js`
- Create: `server/web/src/lib/viewport.test.ts`
- Modify: `server/web/src/components/layout/AuthenticatedLayout.svelte:92-128、:164-169`
- Modify: `server/web/src/components/send/SendFab.svelte:10`
- Modify: `server/web/src/components/send/SendPanel.svelte:107`
- Modify: `server/web/src/components/layout/Sidebar.svelte:79`

**Interfaces:**
- Produces: `bindViewportHeight(win: Window, root: HTMLElement): () => void`;CSS 变量 `--safe-bottom = env(safe-area-inset-bottom, 0px)`、`--app-height`(visualViewport 驱动,未绑定时回退 `100dvh`)

> 四件套(dvh / safe-area / viewport meta / visualViewport)**无条件全落**:即使 Task 5 拿不到真机(机制③无法确认),这几类也都是已知的移动端通病,且互不冲突;若 Task 5 的 Ruling 指向别的机制,额外再加对应修法。

- [ ] **Step 1: viewport meta 补两个开关**

`server/web/index.html:5`:

    <meta name="viewport" content="width=device-width, initial-scale=1.0, viewport-fit=cover, interactive-widget=resizes-content" />

- [ ] **Step 2: 安全区变量 + html/body/#app 用 dvh**

`server/web/src/app.css` 的 `:root` 末尾加:

    --safe-bottom: env(safe-area-inset-bottom, 0px);

`app.css:62` 的 `html,body { height:100%; overflow:hidden; }` 改成:

    html,body { height:100%; height:100dvh; overflow:hidden; }

`app.css:67` 改成三行(能力降级式回退,不用 @supports):

    #app { height:100vh; height:100dvh; height:var(--app-height, 100dvh); display:flex; }

- [ ] **Step 3: 底部元素叠加安全区**

    /* SendFab.svelte(`:10`) */
    .fab { position:absolute; bottom:calc(16px + var(--safe-bottom)); left:16px; z-index:var(--z-fab); width:44px; height:44px; border-radius:50%; border:none; background:var(--accent); color:var(--bg-deep); cursor:pointer; display:flex; align-items:center; justify-content:center; box-shadow:0 4px 16px var(--accent-glow); transition:all .2s; }

    /* SendPanel.svelte(`:107`) */
    .send-panel { flex-shrink:0; border-top:1px solid var(--border); background:var(--bg-elevated); padding:16px 20px calc(18px + var(--safe-bottom)); }

    /* Sidebar.svelte(`:79`) */
    .footer { padding:12px 16px calc(12px + var(--safe-bottom)); border-top:1px solid var(--border); display:flex; align-items:center; }

- [ ] **Step 4: 软键盘兜底 —— 新模块 + 真接线(缺接线就是死代码)**

`server/web/src/lib/viewport.test.ts`:

    import { describe, it, expect } from 'vitest'
    import { bindViewportHeight } from './viewport.js'

    function fakeWin(height) {
      const listeners = { resize: [], scroll: [] }
      return {
        visualViewport: {
          height,
          offsetTop: 0,
          addEventListener: (t, fn) => listeners[t].push(fn),
          removeEventListener: (t, fn) => { listeners[t] = listeners[t].filter((f) => f !== fn) },
        },
        listeners,
      }
    }
    function fakeRoot() {
      const props = {}
      return { style: { setProperty: (k, v) => { props[k] = v } }, props }
    }

    describe('bindViewportHeight', () => {
      it('绑定时立即写入 visualViewport 高度', () => {
        const root = fakeRoot()
        bindViewportHeight(fakeWin(700), root)
        expect(root.props['--app-height']).toBe('700px')
      })
      it('resize 后写入新高度', () => {
        const win = fakeWin(700)
        const root = fakeRoot()
        bindViewportHeight(win, root)
        win.visualViewport.height = 500
        win.listeners.resize.forEach((fn) => fn())
        expect(root.props['--app-height']).toBe('500px')
      })
      it('取消订阅后监听被摘掉', () => {
        const win = fakeWin(700)
        const dispose = bindViewportHeight(win, fakeRoot())
        dispose()
        expect(win.listeners.resize.length).toBe(0)
        expect(win.listeners.scroll.length).toBe(0)
      })
      it('没有 visualViewport 时返回 noop,不抛错', () => {
        const root = fakeRoot()
        const dispose = bindViewportHeight({}, root)
        expect(typeof dispose).toBe('function')
        expect(root.props['--app-height']).toBeUndefined()
      })
    })

`server/web/src/lib/viewport.js`:

    /**
     * 用 visualViewport 的实际高度驱动 --app-height,兜住 iOS 软键盘/动态工具栏
     * 造成的"布局视口大于可视视口"(Android 侧另有 interactive-widget=resizes-content)。
     * @param {Window} win @param {HTMLElement} root
     * @returns {() => void} 取消订阅
     */
    export function bindViewportHeight(win, root) {
      const vv = win && win.visualViewport
      if (!vv || !root || !root.style) return () => {}
      const apply = () => { root.style.setProperty('--app-height', Math.round(vv.height) + 'px') }
      apply()
      vv.addEventListener('resize', apply)
      vv.addEventListener('scroll', apply)
      return () => {
        vv.removeEventListener('resize', apply)
        vv.removeEventListener('scroll', apply)
      }
    }

接线(`AuthenticatedLayout.svelte`):

    import { bindViewportHeight } from '../../lib/viewport.js'

    // onMount 开头
    const disposeViewport = bindViewportHeight(window, document.documentElement)

    // onDestroy 里
    disposeViewport()

同时把 `.app-layout`(`:164-169`)改成三行高度,否则 `#app` 被压矮而它仍 100dvh,内容照样溢出被裁:

    .app-layout { flex:1; display:flex; height:100vh; height:100dvh; height:var(--app-height, 100dvh); overflow:hidden; }

- [ ] **Step 5: 几何断言(模拟侧回归)**

复用本次取证的 Playwright 脚本,在 320x568 / 360x640 / 390x844 / 412x915 下断言:

    fabBottomGap = innerHeight - fab.getBoundingClientRect().bottom  // >= 16
    sendBtn.inViewport === true(打开面板后)
    elementFromPoint(fab 中心).tagName === 'line'

- [ ] **Step 6: 真机 A/B 截图 + 全量单测**

真机要看的是**新构建**:线上 9e6.myds.me:7777 仍是旧包,所以本步先自托管 ——

    cd server/web && npm run build        # 新 dist
    cd server && AUTH_TOKEN=notice123 STORAGE_PATH=/tmp/notice-e2e/data \
      LOG_FILE_PATH=/tmp/notice-e2e/server.log go run .   # go:embed 会把新 dist 打进去

手机浏览器访问 `http://<本机局域网IP>:9090`,再用 Task 5 步骤 3 的度量脚本复测,并把 `fab-fixed.png` 补进证据目录。

Run: `cd server/web && npm test && npm run build`
Expected: `Tests 121 passed`(117 + viewport 4)、构建成功;真机 `fabRect.bottom <= visualViewportHeight` 且 `fabHit === 'line'`。

- [ ] **Step 7: Commit**

    git add server/web/index.html server/web/src/app.css \
      server/web/src/lib/viewport.js server/web/src/lib/viewport.test.ts \
      server/web/src/components/layout/AuthenticatedLayout.svelte \
      server/web/src/components/send/SendFab.svelte \
      server/web/src/components/send/SendPanel.svelte \
      server/web/src/components/layout/Sidebar.svelte
    git commit -m "fix(web): 移动端视口改 dvh/visualViewport 并补安全区,底部发送入口不再被系统栏遮挡"

---

### Task 7: 构建兼容——CSS target 防媒体查询范围语法

**Files:**
- Modify: `server/web/vite.config.js:6-9`
- Create: `server/web/scripts/check-css-compat.mjs`
- Modify: `server/web/package.json`(加脚本)

**Interfaces:**
- Produces: `npm run check:css` —— 退出码 0 = 产物无范围语法断点;非 0 = 击穿移动端断点

- [ ] **Step 1: 先写守卫脚本(此时对它跑现状产物应当是 RED)**

`server/web/scripts/check-css-compat.mjs`:

    // 断言构建产物不依赖媒体查询"范围语法"(如 @media (width<=640px))。
    // 原因:Safari<16.4 / Chrome<104 / 部分国产内置浏览器不支持该语法,
    // 会把整块移动端样式丢掉(实测:侧栏常驻 220px、顶栏按钮被挤出屏幕)。
    // 边界:只查 @media(不含 @supports/@container 的范围语法,当前项目没用到)。
    import { readdirSync, readFileSync } from 'node:fs'

    const dir = new URL('../dist/assets/', import.meta.url)
    let files
    try {
      files = readdirSync(dir).filter((f) => f.endsWith('.css'))
    } catch {
      console.error('找不到 dist/assets/*.css —— 先跑 npm run build')
      process.exit(1)
    }
    if (files.length === 0) {
      console.error('dist/assets 下没有 CSS —— 先跑 npm run build')
      process.exit(1)
    }

    const offenses = []
    for (const f of files) {
      const css = readFileSync(new URL(f, dir), 'utf8')
      const hits = css.match(/@media[^{]*[<>]=?[^{]*\{/g) || []
      if (hits.length > 0) offenses.push(f + ': ' + hits.join(' '))
    }
    if (offenses.length > 0) {
      console.error('媒体查询范围语法会击穿移动端断点:\n' + offenses.join('\n'))
      process.exit(1)
    }
    console.log('ok: ' + files.length + ' 个 CSS,无媒体查询范围语法')

`server/web/package.json` 的 `scripts` 加:

    "check:css": "node scripts/check-css-compat.mjs",

- [ ] **Step 2: 跑守卫,确认现状 RED**

Run: `cd server/web && npm run build && npm run check:css`
Expected: FAIL,真实输出形如

    媒体查询范围语法会击穿移动端断点:
    index-BkTWfK6B.css: @media (width<=640px){ @media (width<=640px){ ...

- [ ] **Step 3: 钉 cssTarget**

`server/web/vite.config.js:6-9`:

    build: {
      outDir: 'dist',
      emptyOutDir: true,
      // 默认 cssTarget 跟随现代基线,压缩时会把 (max-width:640px) 压成范围语法 (width<=640px),
      // 而 Safari<16.4 / Chrome<104 / 部分内置浏览器不支持 → 整块移动端样式失效(实测 5 处断点)。
      cssTarget: ['chrome87', 'safari14', 'firefox78', 'edge88'],
    },

- [ ] **Step 4: 跑守卫,确认 GREEN**

Run: `cd server/web && npm run build && npm run check:css`
Expected: `ok: 1 个 CSS,无媒体查询范围语法`;并手工确认 `grep -o "@media[^{]*{" dist/assets/*.css | sort | uniq -c` 输出 `5 @media (max-width:640px){`

- [ ] **Step 5: 全量单测 + E2E 冒烟(确认 cssTarget 没影响功能)**

Run: `cd server/web && npm test`,再跑 `npx playwright test tests/e2e/unread.e2e.ts --project=e2e:mobile-chrome`
Expected: 全绿

- [ ] **Step 6: Commit**

    git add server/web/vite.config.js server/web/scripts/check-css-compat.mjs server/web/package.json
    git commit -m "build(web): cssTarget 钉旧基线并加产物守卫,避免范围语法断点"

---

### Task 8: 文档计数收口 + 发布/部署(部署步骤需用户明确授权)

**Files:**
- Modify: `server/web/README.md:61`(「62 个」)、`:93`(「91 个」)
- 部署动作:重建产物并替换线上(**必须先获得用户授权**;本计划不 push / 不 publish / 不打 tag)

**Interfaces:**
- Produces: 线上 `https://9e6.myds.me:7777` 跑的是含本次修复的新产物,且有 hash 证据

- [ ] **Step 1: 同步 README 的测试计数与新增守卫脚本**

- `server/web/README.md:61` 的 `npm test # vitest 单测(62 个…)` 改成落地后的真实数字(**执行到 Task 6 时为 121**;若 Task 6 未做则填当时实测数);
- `server/web/README.md:93` 的 `91 个 browser 模式单测覆盖` 同步成同一个数;
- 在「测试」小节补一行 `npm run check:css   # 断言产物无媒体查询范围语法(防移动端断点失效)`。

- [ ] **Step 2: 本地三件套门禁(贴原始输出)**

Run: `cd server/web && npm test && npm run check:css`,再跑 `npx playwright test tests/e2e/unread.e2e.ts --project=e2e:mobile-chrome --project=e2e:chromium`
Expected: 单测 121 passed / 0 failed;`ok: 1 个 CSS,无媒体查询范围语法`;E2E 4 例全绿。

- [ ] **Step 3: 重建服务端二进制(把新 dist 经 go:embed 打进去)**

    cd server/web && npm run build
    cd server && go build -o /tmp/notice-server-new .

Expected: 编译成功;`/tmp/notice-server-new --version` 可执行输出。

- [ ] **Step 4: 【需用户授权】替换线上部署并核对 hash**

线上是旧包(实测 `index-Db_bO1dj.js` / `index-BkTWfK6B.css` 与仓库 dist 同 hash),**不部署则用户手机上看不到任何修复**。部署方式由用户确认(容器镜像 tag / 直接替换二进制 / 其他),本计划只给核对方法:

    # 本地新产物 hash
    sha256sum server/web/dist/assets/index-*.js server/web/dist/assets/index-*.css
    # 线上引用与内容 hash(部署后必须与本地一致,且不再是 6e9edc47… / 7a85dbcb…)
    curl -sS https://9e6.myds.me:7777/ | grep -o 'assets/index-[A-Za-z0-9_-]*\.\(js\|css\)'
    curl -sS https://9e6.myds.me:7777/assets/<新文件名> | sha256sum

Expected: 线上引用新文件名,且两个 hash 与本地一致。

- [ ] **Step 5: 部署后真机复验(复用 Task 5 的度量脚本)**

在手机上打开线上地址,确认:① 离开期间到达的消息有未读点;② FAB 可见可点(`fabHit === 'line'`);③ 列表两行内容保留换行。把截图补进 `docs/superpowers/design/2026-09-29-web-mobile-evidence/`。

- [ ] **Step 6: Commit(仅文档;部署动作本身不产生提交)**

    git add server/web/README.md
    git commit -m "docs(web): 同步单测计数与新增的产物兼容守卫"

---

## 执行顺序与依赖

1. **Task 1**(边界内核) → **Task 2**(先写 E2E,确认 RED) → **Task 3**(接线,确认 GREEN):未读链路必须按此序
2. **Task 4**(列表换行,独立)与 **Task 7**(CSS target,独立)可与上面并行
3. **Task 5**(真机取证) → **Task 6**(视口/安全区 + 键盘兜底)
4. **Task 8**(文档收口 + 发布)最后;**Step 4 的部署必须先拿到用户授权**
5. **文件级互斥**:Task 3 与 Task 6 都改 `server/web/src/components/layout/AuthenticatedLayout.svelte`(不同区块),两者**不得并行**;按 1→2→3→5→6 串行该文件。真正可并行的只有 Task 4 与 Task 7。
6. 全部完成后:`npm test` + `npm run check:css` + `npx playwright test tests/e2e/unread.e2e.ts --project=e2e:mobile-chrome --project=e2e:chromium` 一起跑,原始输出贴进最终报告。

## 风险与回退

| 风险 | 缓解 |
|---|---|
| 边界只在"加载/刷新落地"推进 → 可见期间挂机很久时,轮询补到的消息都算未读(与实时消息一致,符合预期) | 若验收认为噪音过大,退路是在 `pollMessages()` 里也 commit(单点改动) |
| 已读态存在消息缓存里:某条未读消息被 `maxMessages` 裁掉后重新从历史拉回,会以已读态回来 | 已知取舍;要更严需改成"逐条已读集合",成本显著上升,不在本次范围 |
| `100dvh` / `visualViewport` 在极老浏览器不存在 | 保留 `height:100vh` 前置声明与 `var(--app-height, 100dvh)` 的 fallback,行为退回现状,不回归 |
| `viewport-fit=cover` 让刘海区内容顶到屏幕边 | 只对**底部**叠加 `--safe-bottom`;顶部不加,避免顶栏被状态栏压住(现状即如此) |
| `cssTarget` 钉旧基线会让新语法(如 `:has()`、嵌套)被降级/报错 | 已实测该项目 CSS 用旧 targets 变换 0 warning / 0 error;Step 5 再用构建 + 全量单测 + E2E 冒烟三重确认。若报错则收敛为 `['chrome104','safari16']` 并重新审视范围语法是否必须修 |
| 真机不可得 | Task 5 记录"未验证";Task 6 四件套照落(互不冲突);最终报告如实标注哪一项无真机证据 |
| 未部署 = 用户看不到修复 | Task 8 Step 4 明确列出部署与 hash 核对,并把"部署"标为需授权动作 |

## 自审记录

**v1 自审(作者自查)已修:** readCursor 作用域(声明在 onMount 回调内 → 组件级)、grep 守卫误伤测试夹具、E2E 二次进入复用密码框、pagehide 前提未自检、单测期望数自相矛盾、Task 6 条件步与 Commit 不一致、真机看不到新构建、dumpsys 字段不稳定。

**v2 独立评审(新上下文 subagent,4 Critical + 6 Important + 7 Minor)逐条落地:**

- **C1(必须)**:`vitest.setup.ts:4-11` 的全局 localStorage 是**无状态**替身,原 `unread.test.ts` 会有 4 例必挂、Step 5 判据失真 → 已改为自装有状态替身(照抄 `store.cache.test.ts:5-13`),并写进 Global Constraints。
- **C2(必须)**:grep 守卫会把必留的"点开即读"(`MessageList.svelte:26` 的 `unread: false }`)**误判为漏接线** → pattern 改为带尾逗号的 `"unread: false,"`,并写清二者区别。
- **C3(必须)**:换 broker/token 后组件级 `readCursor` 不重算 → 旧边界作用于新服务器(切服后满屏红点 / 旧时间写进新 key) → 改为**不缓存**,消费点每次 `resolveReadCursor()`(按当前 settings),并加 `grep -rn "let readCursor"` 守卫。
- **C4(必须)**:`bindViewportHeight` 是死代码,且 `--app-height` 没作用到承载 FAB 的 `.app-layout` → 补真接线(`onMount`/`onDestroy`)+ `.app-layout` 用 `var(--app-height, 100dvh)`,并把软键盘兜底改成无条件落地。
- **I1**:E2E"点开后保持已读"与 `saveMessages` 的 1s 防抖有竞态(旧的 unread:true 会赢过历史份) → 加 `waitPersisted()` 轮询落盘后再 reload。
- **I2**:升级首开(有缓存无边界)上一版会把离线消息判已读 → `resolveReadCursor` 改为"有缓存就用缓存最新一条建边界",并补对应用例。
- **I3**:RED 顺序矛盾 → Task 2(E2E)排到 Task 3(接线)之前,RED 期望改为"卡片在但无 unread 类"。
- **I4**:`html,body` 的 `height:100%` 未动,可能仍裁底 → 一并加 `height:100dvh`;`.app-layout` 改用 `var(--app-height, 100dvh)`(显式高度不再压过 `#app`)。
- **I5**:截图目录不存在 → 补 `mkdir -p`。
- **I6**:缺发布/重建步骤与 README 计数同步 → 新增 Task 8(含 `62/91 → 121` 与线上 hash 核对、部署需授权)。
- **Minor 全部采纳**:Task 7 期望输出改为脚本真实输出、守卫脚本加 `@supports/@container` 边界说明、`viewport.js/viewport.test.ts` 进 Task 6 Files、保留 `store.js` 原 F1 注释、关键决策点 2 的措辞与实现对齐(点开写缓存 / 边界只在落地时推进)、E2E 仍未进 CI(与 README 的既有决策一致)。
- **v2 自审补记**:把"客户端墙钟游标"整段换成服务端时间戳边界后,`pagehide` / `visibilitychange` 两个监听器、`markReadCursorNow` 与 `ensureReadCursor` 全部不再需要,Task 3 由 7 步缩到 6 步以内,换服串味(同一根因)也一并消失。

**四条自审清单:**

- 规格覆盖:四个报障/发现 → Task 2+3(未读)/ Task 5+6(发送入口)/ Task 4(换行)/ Task 7(范围语法);收口 → Task 8。
- 占位符扫描:无 TBD / "适当处理";每个代码步骤都给出可直接粘贴的代码与命令;唯一的条件分支(Task 5 无真机时的降级)写明了两种走法与记录要求。
- 类型一致性:`connectionFingerprint` 只在 `store.js` 定义、被 `cacheKeyFor` 与 `unread.js` 消费;`resolveReadCursor(s?)` / `commitReadCursor(timestamps, s?)` / `isUnreadSince(ts, cursor)` 在 Task 1 定义、Task 3 三处调用实参一致;`renderPreview(text, maxChars)` 在 Task 4 全篇一致;`bindViewportHeight(win, root)` 在 Task 6 定义并接线。
- Review Focus:5 条各自挂到 Step(升级首开 → Task 1 Step 2 用例 + Task 2;全新首开 → Task 1 Step 2;点开保持已读 → Task 2 + `waitPersisted`;换服隔离 → Task 1 Step 2 + Task 3 Step 4;CRLF/空行/超长 → Task 4 Step 1)。

## 执行期偏差与裁决(2026-09-29)

整支最终评审判 "With fixes",本波(唯一一次 fix 波)落地以下偏差与裁决,逐条记录:

1. **服务端来源守卫放宽**:`AuthenticatedLayout.svelte` 与 `Topbar.svelte` 两处把 `res.ok && Array.isArray(res.data?.data?.messages)` 改为 `res.ok && res.data?.data` + 非数组归一 `[]`。原因:空库时服务端序列化 `messages: null`(nil slice),原守卫会让边界永不落地、首个离线消息误判未读。
2. **本分支未部署**:只做本地构建与验证,线上仍是旧包;部署需用户授权(步骤见 `docs/superpowers/notes/2026-09-29-web-mobile-deploy.md`)。
3. **`check:css` 已接进 `build`**:`server/web/package.json` 的 `build` 改为 `vite build && node scripts/check-css-compat.mjs`,让产物守卫随构建自动运行(仓库 CI 已停用)。
4. **`viewport-fit=cover` 已移除**:机制②(safe-area)真机实测为 0、未确证,cover 会让刘海屏顶部/左右内容压到传感器区;真正修机制①的是 dvh / `--app-height`。`--safe-bottom` 及其三个消费点保留(无 cover 时解析为 0,无害)。
5. **单测计数实际为 124**:计划 Task 8 写的 121 是笔误,实际为 `11 files / 124 tests passing`(基线 122 → 124,见 Task 6 报告)。
6. **Task 6 fix 轮把 `SendPanel` 改为可收缩 + 内部滚动**:以解决 IME 弹起遮挡发送按钮的问题。
