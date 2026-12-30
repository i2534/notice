/**
 * 用 visualViewport 的实际高度驱动 --app-height,兜住 iOS 软键盘/动态工具栏
 * 造成的"布局视口大于可视视口"(Android 侧另有 interactive-widget=resizes-content)。
 * @param {Window} win @param {HTMLElement} root
 * @returns {() => void} 取消订阅
 */
export function bindViewportHeight(win, root) {
  const vv = win && win.visualViewport
  if (!vv || !root || !root.style) return () => {}
  // clamp:双指缩小(scale<1)时视觉视口可能大于窗口,直接用会把 #app 撑出窗口、重新引入溢出
  const apply = () => {
    const h = win && win.innerHeight ? Math.min(vv.height, win.innerHeight) : vv.height
    root.style.setProperty('--app-height', Math.round(h) + 'px')
  }
  apply()
  vv.addEventListener('resize', apply)
  vv.addEventListener('scroll', apply)
  return () => {
    vv.removeEventListener('resize', apply)
    vv.removeEventListener('scroll', apply)
  }
}
