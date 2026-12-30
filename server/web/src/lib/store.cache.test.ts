import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { get } from 'svelte/store'

// F1:缓存按 broker+token 隔离,且 key 跟随**活动连接**(setActiveCacheKey),不跟随设置面板里的编辑值。
// 用**有状态**的 localStorage 替身,才能验证"换服务器后读不到上一台的缓存"。
const backing = new Map()
const localStorageMock = {
  getItem: vi.fn((k) => (backing.has(k) ? backing.get(k) : null)),
  setItem: vi.fn((k, v) => { backing.set(k, v) }),
  removeItem: vi.fn((k) => { backing.delete(k) }),
  clear: vi.fn(() => backing.clear()),
}
Object.defineProperty(globalThis, 'localStorage', { value: localStorageMock })

import {
  cacheKeyFor, loadCachedMessages, messages, settings,
  setActiveCacheKey, selectedIds, detailMessageId,
} from './store.js'

const msg = (id, title) => ({ id, title, content: 'C' + id, timestamp: new Date().toISOString() })
const A = { broker: 'wss://a.example:7777/', token: 't1' }
const B = { broker: 'wss://b.example:7777/', token: 't2' }
const flush = () => vi.advanceTimersByTime(1200)   // messages 落盘防抖 1000ms

describe('F1 缓存按服务器(broker+token)隔离', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    backing.clear()
    // activeCacheKey/messages 是模块级状态,会跨用例保留 → 先切到一个空 key 重置
    setActiveCacheKey('wss://reset.invalid:1/', 'reset')
    vi.useFakeTimers()
  })
  afterEach(() => { vi.useRealTimers() })

  it('cacheKeyFor:同一配置稳定,不同 broker 或 token 得到不同 key,且不含 token 明文', () => {
    const a1 = cacheKeyFor(A)
    const a2 = cacheKeyFor(A)
    const b = cacheKeyFor(B)
    const c = cacheKeyFor({ broker: A.broker, token: 'other' })
    expect(a1).toBe(a2)
    expect(a1).not.toBe(b)
    expect(a1).not.toBe(c)
    expect(a1.startsWith('noticeMessages:')).toBe(true)
    expect(a1.includes('t1')).toBe(false)
  })

  it('setActiveCacheKey:切换服务器后不再看到上一台的缓存;切回时恢复', () => {
    setActiveCacheKey(A.broker, A.token)
    messages.set([msg(1, 'A 的消息')])
    flush()
    expect(loadCachedMessages(cacheKeyFor(A))).toHaveLength(1)

    setActiveCacheKey(B.broker, B.token)
    expect(get(messages)).toEqual([])                       // 关键:切到 B 后内存列表不含 A
    expect(loadCachedMessages(cacheKeyFor(B))).toEqual([])

    setActiveCacheKey(A.broker, A.token)
    expect(get(messages).map((m) => m.title)).toEqual(['A 的消息'])
  })

  it('仅 token 变化也切换到对应缓存(M4a)', () => {
    setActiveCacheKey(A.broker, 't1')
    messages.set([msg(1, 't1 的消息')])
    flush()
    setActiveCacheKey(A.broker, 't2')
    expect(get(messages)).toEqual([])
    expect(loadCachedMessages(cacheKeyFor({ broker: A.broker, token: 't1' }))).toHaveLength(1)
  })

  it('切换服务器时清空选择态与详情态(M2:否则批量删除会"报删了却没删")', () => {
    setActiveCacheKey(A.broker, A.token)
    selectedIds.set(new Set([1, 2]))
    detailMessageId.set(1)
    setActiveCacheKey(B.broker, B.token)
    expect(get(selectedIds).size).toBe(0)
    expect(get(detailMessageId)).toBeNull()
  })

  it('I2 回归:仅在设置面板编辑(未点保存/未连接)不得切换或清空消息列表', () => {
    setActiveCacheKey(A.broker, A.token)
    messages.set([msg(1, 'A 的消息')])
    flush()

    // 模拟"在设置面板里把 broker/token 改成 B"(旧实现此处会立刻 messages.set(B 的空缓存))
    settings.set({ ...A, ...B, topic: 'notice/#', theme: 'dark', maxMessages: 200 })

    expect(get(messages).map((m) => m.title)).toEqual(['A 的消息'])   // 列表没被清空
    expect(loadCachedMessages(cacheKeyFor(A))).toHaveLength(1)
  })

  it('I1 回归:编辑期间旧连接到达的消息只落进旧连接自己的 key,不污染新服务器', () => {
    setActiveCacheKey(A.broker, A.token)
    messages.set([msg(1, 'A1')])
    flush()

    settings.set({ ...A, ...B, topic: 'notice/#', theme: 'dark', maxMessages: 200 })  // 面板里改成 B(尚未连接)
    messages.update((list) => [...list, msg(2, 'A2-来自旧连接')])                        // 旧连接 A 又来一条
    flush()

    expect(loadCachedMessages(cacheKeyFor(A)).map((m) => m.title)).toEqual(['A1', 'A2-来自旧连接'])
    expect(loadCachedMessages(cacheKeyFor(B))).toEqual([])   // 关键:新服务器的 key 不得被污染
  })

  it('旧全局 key(noticeMessages)不再被读取', () => {
    backing.set('noticeMessages', JSON.stringify([msg(99, '旧全局缓存')]))
    setActiveCacheKey(A.broker, A.token)
    expect(loadCachedMessages()).toEqual([])
    expect(get(messages)).toEqual([])
  })
})
