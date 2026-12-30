import { test, expect } from '@playwright/test'

const TOKEN = 'notice123'
const uid = () => Date.now().toString(36) + Math.random().toString(16).slice(2, 6)

// 首次进入:AuthView 表单登录
async function login(page) {
  await page.goto('/')
  await page.fill('input[type="password"]', TOKEN)
  await page.click('button:has-text("验证并进入")')
  // 等 handleAuth 异步写 token(settings.update → localStorage)完成、AuthenticatedLayout 渲染,
  // 否则紧接着 openApp 的 goto('/') 可能在新 token 落盘前重载 → 命中登录页(约 1/3 概率)。
  await expect(page.locator('.page-title').first()).toContainText('消息', { timeout: 20000 })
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
