import { type Page } from '@playwright/test'

/**
 * 确保侧栏可点:移动端视口(<640px,如 Pixel 5 / iPhone 12 项目)下侧栏是 off-canvas 抽屉——
 * Sidebar.svelte 的 `@media (max-width: 640px)` 把 .sidebar 定到 left:-260px,导航项虽已渲染
 * 但位于视口外,直接点击会失败并报 "element is outside of the viewport"。
 * 桌面视口下 .hamburger 是 display:none,此处 isVisible() 为 false 自动跳过,
 * 因此桌面与移动端可以共用同一份测试写法。
 */
export async function openNav(page: Page) {
  const hamburger = page.locator('button.hamburger')
  if (!(await hamburger.isVisible())) return // 桌面视口:侧栏常驻,无需展开
  // 抽屉已展开时不能再点汉堡——展开的抽屉会盖住汉堡按钮,点击会被判定为
  // "subtree intercepts pointer events" 直到超时。侧栏的"设置"按钮未调用 onClose,
  // 所以同一用例内第二次 openSettings 一定会走到这里。
  if ((await page.locator('aside.sidebar.mobile-open').count()) > 0) return
  await hamburger.click()
}

/**
 * 收起移动端抽屉(桌面视口无操作)。
 * 判定必须用 .mobile-open 类,不能用按钮自身的可见性:抽屉收起时只是被移到 left:-260px,
 * .mobile-close 仍算"可见"(有包围盒),直接点它会卡在"滚入视口"上直到超时。
 * 另外设置面板在移动端是全宽、会盖住抽屉,故本函数只应在面板关闭后调用。
 */
export async function closeNav(page: Page) {
  if ((await page.locator('aside.sidebar.mobile-open').count()) === 0) return
  await page.locator('button.mobile-close').click()
}

/**
 * 展开侧栏(必要时)+ 打开设置面板。
 * 这里不收起抽屉:设置面板移动端全宽会盖住抽屉的关闭按钮,收尾应交给后续需要点击页面
 * 其它区域的步骤(见 closeNav 的调用点)。
 */
export async function openSettings(page: Page) {
  await openNav(page)
  await page.click('button:has-text("设置")')
}
