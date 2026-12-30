import { describe, it, expect } from 'vitest'
import { bindViewportHeight } from './viewport.js'

function fakeWin(height, innerHeight) {
  const listeners = { resize: [], scroll: [] }
  return {
    innerHeight,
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
  it('双指缩小时 vv.height 大于窗口,clamp 到 innerHeight', () => {
    const root = fakeRoot()
    bindViewportHeight(fakeWin(900, 600), root)
    expect(root.props['--app-height']).toBe('600px')
  })
  it('scroll 触发时也重新写入高度', () => {
    const win = fakeWin(700, 700)
    const root = fakeRoot()
    bindViewportHeight(win, root)
    win.visualViewport.height = 620
    win.listeners.scroll.forEach((fn) => fn())
    expect(root.props['--app-height']).toBe('620px')
  })
  it('没有 visualViewport 时返回 noop,不抛错', () => {
    const root = fakeRoot()
    const dispose = bindViewportHeight({}, root)
    expect(typeof dispose).toBe('function')
    expect(root.props['--app-height']).toBeUndefined()
  })
})
