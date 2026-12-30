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
