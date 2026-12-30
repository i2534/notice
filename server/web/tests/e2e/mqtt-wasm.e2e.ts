import { test, expect, type Page } from '@playwright/test'
import { closeNav, openSettings } from './helpers'

// ── M4-4:浏览器 E2E——真连 broker,验证 wasm MQTT 在真实浏览器中工作 ──
// 前置:broker 需已在 server/ 目录运行(go run .,TCP:9091 / WS:9092,token notice123)。
// 前端 dev server 由 playwright.config.ts 的 webServer 自动拉起,无需手动起。
//
// 覆盖:
//  1) wasm 主路径:真连 broker 收发回环 + 无降级 warn + 无 closure panic(核心断言);
//  2) 断连→重连:退避窗口内 Cmd 打断 sleep_ms(select 丢弃)→ 不出现「closure invoked after
//     being dropped」(M4-1 修复验证),wasm 路径全程保持,恢复 broker 后仍可收发;
//  3) JS 降级路径:阻断 mqtt-wasm 产物加载强制 init 失败 → 后端探针 = js,仍可正常收发;
//  4) keepalive/sweep 对真实 broker:空闲超过 keep_alive(30s,超过 mochi 1.5×≈45s 判超阈值)
//     后连接仍保持 Connected 且功能可用。
//
// 未验证(如实记录,见报告):https 页 wss 端到端(本地无 https 环境,仅代码层核实
// connect_ws 按 window.location.protocol 切换 ws/wss);session_present(Web UI 未暴露
// session_resumed,WasmMqttClient.session_resumed() 未接入前端)。

const BROKER_OK = 'ws://localhost:9092'
// 死地址:本地几乎不可能有进程监听端口 1 → 连接被立即拒绝,wasm 进入自动重连退避
const BROKER_DEAD = 'ws://127.0.0.1:1'

// 纯字母数字独特标记(避免 markdown 吞掉下划线);每次运行随机后缀,避免依赖上一次残留
const MARKER = 'MQTTWASME2E' + Date.now().toString(36).toUpperCase() + Math.random().toString(36).slice(2, 6).toUpperCase()

// 纯 JS 降级 warn(任一出现即证明未走 wasm 路径)
const JS_FALLBACK_WARNS = [
  '[mqtt-wasm] init failed, fallback to JS mqtt',
  '[mqtt] brokerUrl 需为 ws:// 或 wss://',
  '[mqtt] brokerUrl 解析失败',
]
const WASM_CONNECT_FAIL_WARN = '[mqtt] wasm connect 失败'
const CLOSURE_PANIC = 'closure invoked after being dropped'

interface ConsoleSink {
  texts: string[]
  closurePanics: string[]
  jsFallbackWarns: string[]
}

/** 收集页面 console(全部级别)与 pageerror;closure panic 可能以任一路径冒出。 */
function watchConsole(page: Page): ConsoleSink {
  const sink: ConsoleSink = { texts: [], closurePanics: [], jsFallbackWarns: [] }
  const record = (t: string) => {
    sink.texts.push(t)
    if (t.includes(CLOSURE_PANIC)) sink.closurePanics.push(t)
    if (JS_FALLBACK_WARNS.some(w => t.includes(w))) sink.jsFallbackWarns.push(t)
  }
  page.on('console', msg => record(msg.text()))
  page.on('pageerror', e => record(String(e)))
  return sink
}

async function backendProbe(page: Page): Promise<string | null> {
  return page.evaluate(() => (window as any).__noticeMqttBackend ?? null)
}

/** 打开登录页(只加载,不提交)。拆出来是为了让用例能在"页面加载完"与"提交登录"之间插入拦截。 */
async function openLogin(page: Page) {
  await page.goto('/')
  await expect(page.locator('input[type="password"]')).toBeVisible()
}

/** 提交登录:token 验证 → 消息页 → 已连接(真连 broker)。 */
async function submitLogin(page: Page) {
  await page.fill('input[type="password"]', 'notice123')
  await page.click('button:has-text("验证并进入")')
  await expect(page.locator('.page-title').first()).toContainText('消息', { timeout: 20000 })
  await expect(page.locator('text=已连接')).toBeVisible({ timeout: 20000 })
}

/** 登录(照抄 wasm.e2e.ts):token 验证 → 消息页 → 已连接(真连 broker)。 */
async function login(page: Page) {
  await openLogin(page)
  await submitLogin(page)
}

/** 经 Web UI 发送一条含 MARKER 的消息,并断言 MQTT 回环后消息卡预览以明文显示。 */
async function sendAndExpectRoundtrip(page: Page, title: string) {
  // 移动端:此前经抽屉打开的设置面板已关闭,但抽屉本身仍展开,其 .sidebar-overlay 是
  // inset:0 遮罩会盖住 Topbar → 先收起抽屉再点"打开发送面板"。桌面视口下为 no-op。
  await closeNav(page)
  await page.getByRole('button', { name: '打开发送面板' }).click()
  await expect(page.locator('#sendContent')).toBeVisible()
  await page.fill('#sendTitle', title)
  await page.fill('#sendContent', `${MARKER} 这是 M4-4 浏览器 E2E 回环消息`)
  await page.click('button:has-text("发送消息")')
  // 发送完成(HTTP webhook 已发出,按钮恢复)
  await expect(page.locator('button:has-text("发送消息")')).toBeVisible({ timeout: 10000 })
  // 关键断言:回环消息(经 wasm/JS MQTT 订阅回调)以明文显示,证明真实收发链路可用
  await expect(page.locator('.msg-content-preview', { hasText: MARKER }).first()).toBeVisible({ timeout: 20000 })
}

test.describe('MQTT Web WASM 浏览器 E2E(真连 broker)', () => {
  test('wasm 主路径:真连 broker 收发回环,无降级 warn、无 closure panic', async ({ page }) => {
    const sink = watchConsole(page)
    await login(page)
    // 强断言:走的是 wasm 而非 JS 降级
    await expect.poll(() => backendProbe(page), { timeout: 20000 }).toBe('wasm')

    await sendAndExpectRoundtrip(page, 'e2e-wasm-main')

    // 无降级噪音:四条降级 warn(含 wasm connect 失败)均不得出现
    expect(sink.jsFallbackWarns).toEqual([])
    expect(sink.texts.filter(t => t.includes(WASM_CONNECT_FAIL_WARN))).toEqual([])
    // M4-1 修复验证:无 closure panic
    expect(sink.closurePanics).toEqual([])
    expect(await backendProbe(page)).toBe('wasm')
  })

  test('断连→重连:退避窗口内 Cmd 打断 sleep_ms,无 closure panic;恢复 broker 后 wasm 仍可收发', async ({ page }) => {
    test.setTimeout(120000)
    const sink = watchConsole(page)
    await login(page)
    await expect.poll(() => backendProbe(page), { timeout: 20000 }).toBe('wasm')

    // 1) 切到死地址 broker → 连接失败,wasm 进入自动重连退避(sleep_ms 挂起)
    await openSettings(page)
    await expect(page.locator('h3').filter({ hasText: '设置' })).toBeVisible()
    await page.fill('#sBroker', BROKER_DEAD)
    await page.click('button:has-text("保存并重连")')
    await expect(page.locator('text=已连接')).not.toBeVisible({ timeout: 15000 })
    // 等 2s:此时必处于某个退避 sleep 窗口内(退避 1s→2s→4s…,连接拒绝 ~几十 ms 即失败)
    await page.waitForTimeout(2000)

    // 2) 退避期间发 Disconnect(Cmd)打断 sleep_ms → select 丢弃 sleep future,
    //    TimerGuard 取消 setTimeout 并释放闭包 —— 不得出现 closure panic
    await openSettings(page)
    await expect(page.locator('h3').filter({ hasText: '设置' })).toBeVisible()
    await page.click('button:has-text("保存并重连")')
    await page.waitForTimeout(2000)
    // 再来一发,覆盖多个退避窗口
    await openSettings(page)
    await expect(page.locator('h3').filter({ hasText: '设置' })).toBeVisible()
    await page.click('button:has-text("保存并重连")')
    await page.waitForTimeout(1000)

    // 3) 断言:全程 wasm 路径、无 closure panic、无 JS 降级 warn
    expect(sink.closurePanics).toEqual([])
    expect(sink.jsFallbackWarns).toEqual([])
    expect(await backendProbe(page)).toBe('wasm')
    // 正信号:wasm connect 失败 warn 至少出现一次(证明 wasm 路径真实尝试过连接,而非静默降级)
    expect(sink.texts.filter(t => t.includes(WASM_CONNECT_FAIL_WARN))).not.toHaveLength(0)

    // 4) 恢复真实 broker → 重连成功 → wasm 仍可正常收发
    await openSettings(page)
    await expect(page.locator('h3').filter({ hasText: '设置' })).toBeVisible()
    await page.fill('#sBroker', BROKER_OK)
    await page.click('button:has-text("保存并重连")')
    await expect(page.locator('text=已连接')).toBeVisible({ timeout: 20000 })
    await sendAndExpectRoundtrip(page, 'e2e-wasm-reconnect')
    expect(sink.closurePanics).toEqual([])
    expect(sink.jsFallbackWarns).toEqual([])
    expect(await backendProbe(page)).toBe('wasm')
  })

  test('JS 降级路径:阻断 mqtt-wasm 加载 → init 失败强制降级,仍可正常收发', async ({ page }) => {
    const sink = watchConsole(page)
    // 阻断 wasm 产物加载 → ensureMqttWasm 失败 → 前端降级 JS mqtt(不改代码)。
    //
    // 时机:先加载登录页、再装路由。wasm init 由登录后的 connect() 触发,此时拦截已足够;
    // 而页面加载期 Vite 会请求模块图里的 index_bg.wasm?import&url,在 Playwright Firefox 下
    // 对该请求 continue() 会让页面 load 事件永不触发(goto 超时,chromium 无此问题)——
    // 挪到加载之后即可完全避开该请求,无需再区分 ?import。
    await openLogin(page)
    await page.route('**/generated/mqtt-wasm/index_bg.wasm*', route => route.abort())
    await submitLogin(page)
    // 强断言:后端探针 = js(走了 JS 降级)
    await expect.poll(() => backendProbe(page), { timeout: 20000 }).toBe('js')
    // 正信号:init 失败降级 warn 出现(证明降级路径确实被触发)
    expect(sink.jsFallbackWarns.filter(t => t.includes('[mqtt-wasm] init failed'))).not.toHaveLength(0)

    await sendAndExpectRoundtrip(page, 'e2e-js-fallback')
    expect(sink.closurePanics).toEqual([])
    expect(await backendProbe(page)).toBe('js')
  })

  test('keepalive/sweep 对真实 broker:空闲超过 keep_alive(30s) 后连接仍保持 Connected 且可用', async ({ page }) => {
    test.setTimeout(150000)
    const sink = watchConsole(page)
    await login(page)
    await expect.poll(() => backendProbe(page), { timeout: 20000 }).toBe('wasm')

    // 空闲等待 > keep_alive(30s);wasm 客户端应在 ~30s 发 PINGREQ。
    // 若 keepalive 失效,mochi broker 会在 1.5×30s=45s 判超时断连 → 状态闪断/回环失败,
    // 因此窗口拉到 47s,持续断言「已连接」从未消失。
    // M4-5 取舍:47s 的判别余量仅 2s(>45s 判超线),本地稳定;若将来 E2E 进 CI,
    // 该用例在负载 runner 上易 flake——建议拆出慢套件或 CI 内跳过,勿缩短 idleMs
    // (缩短会失去「keepalive 生效 vs broker 尚未判超」的判别力)。详见 server/web/README.md。
    const idleMs = 47000
    const t0 = Date.now()
    while (Date.now() - t0 < idleMs) {
      await expect(page.locator('text=已连接')).toBeVisible({ timeout: 5000 })
      await page.waitForTimeout(1000)
    }

    // 功能活性:空闲超期后仍能经 wasm 订阅回调收包(连接未被 broker 静默丢弃)
    await sendAndExpectRoundtrip(page, 'e2e-wasm-keepalive')
    expect(sink.closurePanics).toEqual([])
    expect(sink.jsFallbackWarns).toEqual([])
    expect(sink.texts.filter(t => t.includes(WASM_CONNECT_FAIL_WARN))).toEqual([])
    expect(await backendProbe(page)).toBe('wasm')
  })
})
