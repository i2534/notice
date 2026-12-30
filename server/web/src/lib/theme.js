/**
 * 主题切换纯 CSS 化:颜色变量只在 src/app.css 的
 * `:root`(浅色默认)与 `:root[data-theme="dark"]`(深色)中定义,
 * 本模块只切换 data-theme 属性,不再往 documentElement.style 写 inline 变量
 * (旧实现浅→深切换时只写部分变量,深色表只有 11 个变量,浅色表独有的
 * accent/danger 等会残留浅色值)。
 * 用户选择经 settings store 持久化到 localStorage(见 store.js 的 settings 订阅)。
 * 清理旧 inline 变量时只摘除主题变量,不动 viewport.js 写入的 --app-height。
 */
const THEME_VARS = [
  '--bg-deep', '--bg-primary', '--bg-surface', '--bg-secondary', '--bg-elevated',
  '--bg-card', '--bg-soft', '--bg-hover', '--border', '--border-light',
  '--accent', '--accent-hover', '--accent-secondary', '--accent-glow',
  '--accent-alpha-8', '--accent-alpha-15', '--text-primary', '--text-secondary',
  '--text-hint', '--text-on-accent', '--text-on-accent-light',
  '--success', '--warning', '--danger', '--danger-dim', '--info',
]

/** @param {'dark' | 'light'} theme */
export function applyTheme(theme) {
  const root = document.documentElement
  for (const key of THEME_VARS) root.style.removeProperty(key)
  root.dataset.theme = theme === 'dark' ? 'dark' : 'light'
}
