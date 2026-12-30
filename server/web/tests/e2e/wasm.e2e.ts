import { test, expect } from '@playwright/test'

// 纯明文独特标记——只会在「wasm 解码后的明文」中出现;若解码失败(content 为 gzip+base64 乱码)则不会出现。
// 注意: 用纯字母数字,避免 markdown 把 `_` 当斜体标记吞掉(下划线会在渲染时被移除)。
const MARKER = 'WASME2EDECODEOK2026'

test.describe('Web WASM 编解码回环(e2e)', () => {
  test.beforeEach(async ({ page }) => {
    await page.goto('/')
    await page.fill('input[type="password"]', 'notice123')
    await page.click('button:has-text("验证并进入")')
    await expect(page.locator('.page-title').first()).toContainText('消息', { timeout: 20000 })
    await expect(page.locator('text=已连接')).toBeVisible({ timeout: 20000 })
  })

  test('发送长文本经 wasm 压缩→broker 回环→wasm 解码后以明文显示', async ({ page }) => {
    // 打开发送面板(FAB 的 accessible name 来自 aria-label,无可见文本)
    await page.getByRole('button', { name: '打开发送面板' }).click()
    await expect(page.locator('#sendContent')).toBeVisible()

    // 长内容(>256 标量)触发 wasm ntwEncodeContent → gzip+base64
    const long = `${MARKER} 这是用于验证 wasm gzip 解码的明文内容。`.repeat(20)
    await page.fill('#sendTitle', 'e2e-wasm')
    await page.fill('#sendContent', long)
    await page.click('button:has-text("发送消息")')

    // 发送完成(按钮恢复为"发送消息")
    await expect(page.locator('button:has-text("发送消息")')).toBeVisible({ timeout: 10000 })

    // 关键断言:消息卡预览显示【明文 MARKER】(而非 gzip+base64 乱码)
    // 若 wasm 解码失败,content 为 base64 垃圾,MARKER 不会出现在任何可见文本
    await expect(
      page.locator('.msg-content-preview', { hasText: MARKER }).first(),
    ).toBeVisible({ timeout: 20000 })
  })
})
