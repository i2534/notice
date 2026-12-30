import { describe, it, expect, vi, beforeEach } from 'vitest'
import { get } from 'svelte/store'

// Mock localStorage before importing store
const localStorageMock = {
  getItem: vi.fn(),
  setItem: vi.fn(),
  removeItem: vi.fn(),
  clear: vi.fn(),
}
Object.defineProperty(globalThis, 'localStorage', { value: localStorageMock })

import { dedupByContent, saveMessages, loadCachedMessages, mergeMessages } from './store.js'

describe('store', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    localStorageMock.getItem.mockReturnValue(null)
  })

  describe('dedupByContent (sameMessage 口径)', () => {
    it('同服务端 id(数字 1 与字符串 "1")判同一条,不同服务端 id 即使同文同刻也不误并', () => {
      const now = new Date()
      const list = [
        { id: 1, title: 'A', content: '内容', timestamp: now.toISOString() },
        { id: '1', title: 'A', content: '内容', timestamp: now.toISOString() }, // 同一条(实时份字符串 id)
        { id: 2, title: 'A', content: '内容', timestamp: now.toISOString() }, // 不同 id:另一条
        { id: 3, title: 'B', content: '不同', timestamp: now.toISOString() },
      ]
      const result = dedupByContent(list)
      expect(result).toHaveLength(3)
      expect(result.map(r => r.id)).toEqual([1, 2, 3])
    })

    it('非权威 id:指纹一致且在 5s 窗内判同一条,超窗保留', () => {
      const t0 = '2026-09-22T14:50:17.578Z'
      const list = [
        { id: 'uuid-1', topic: 'notice', title: 'A', content: '内容', timestamp: t0 },
        { id: 'uuid-2', topic: 'notice', title: 'A', content: '内容', timestamp: new Date(new Date(t0).getTime() + 1000).toISOString() },
        { id: 'uuid-3', topic: 'notice', title: 'A', content: '内容', timestamp: new Date(new Date(t0).getTime() + 60000).toISOString() },
      ]
      expect(dedupByContent(list).map(r => r.id)).toEqual(['uuid-1', 'uuid-3'])
    })

    it('非法/空 timestamp 不抛 RangeError,指纹一致时保守去重', () => {
      const list = [
        { id: 'uuid-1', topic: 'notice', title: 'A', content: '内容', timestamp: 'not-a-date' },
        { id: 'uuid-2', topic: 'notice', title: 'A', content: '内容', timestamp: '' },
        { id: 'uuid-3', topic: 'notice', title: 'A', content: '内容', timestamp: undefined },
      ]
      expect(() => dedupByContent(list)).not.toThrow()
      expect(dedupByContent(list)).toHaveLength(1)
    })
  })

  describe('saveMessages', () => {
    it('saves deduplicated messages to localStorage', () => {
      const list = [
        { id: 1, title: 'A', content: '内容', timestamp: new Date().toISOString() },
        { id: '1', title: 'A', content: '内容', timestamp: new Date().toISOString() }, // 同服务端 id: dup
        { id: 2, title: 'A', content: '内容', timestamp: new Date().toISOString() }, // 不同 id:保留
      ]
      saveMessages(list)
      expect(localStorageMock.setItem).toHaveBeenCalled()
      const saved = JSON.parse(localStorageMock.setItem.mock.calls[0][1])
      expect(saved).toHaveLength(2)
      expect(saved.map(m => m.id)).toEqual([1, 2])
    })

    it('limits to maxMessages,保留头部最新(最新在前),淘汰尾部最旧', () => {
      const many = Array.from({ length: 250 }, (_, i) => ({
        id: i,
        title: `T${i}`,
        content: `C${i}`,
        timestamp: new Date().toISOString(),
      }))
      saveMessages(many)
      const saved = JSON.parse(localStorageMock.setItem.mock.calls[0][1])
      expect(saved).toHaveLength(200)
      expect(saved[0].id).toBe(0)
      expect(saved[199].id).toBe(199)
      expect(saved.some(m => m.id === 249)).toBe(false)
    })
  })

  describe('loadCachedMessages', () => {
    it('returns empty array for null', () => {
      localStorageMock.getItem.mockReturnValue(null)
      const result = loadCachedMessages()
      expect(result).toEqual([])
    })

    it('parses and deduplicates stored messages (sameMessage:同服务端 id 去重,不同 id 保留)', () => {
      const now = new Date().toISOString()
      const stored = [
        { id: 1, title: 'A', content: '内容', timestamp: now },
        { id: '1', title: 'A', content: '内容', timestamp: now }, // dup
        { id: 2, title: 'A', content: '内容', timestamp: now }, // 不同 id:保留
        { id: 3, title: 'B', content: '其他', timestamp: now },
      ]
      localStorageMock.getItem.mockReturnValue(JSON.stringify(stored))
      const result = loadCachedMessages()
      expect(result).toHaveLength(3)
      expect(result.map(m => m.id)).toEqual([1, 2, 3])
    })

    it('非法/空 timestamp 的缓存不抛 RangeError', () => {
      const stored = [
        { id: 'uuid-1', topic: 'notice', title: 'A', content: '内容', timestamp: 'not-a-date' },
        { id: 'uuid-2', topic: 'notice', title: 'A', content: '内容', timestamp: '' },
      ]
      localStorageMock.getItem.mockReturnValue(JSON.stringify(stored))
      expect(() => loadCachedMessages()).not.toThrow()
      expect(loadCachedMessages()).toHaveLength(1)
    })

    it('handles corrupted data', () => {
      localStorageMock.getItem.mockReturnValue('not json')
      const result = loadCachedMessages()
      expect(result).toEqual([])
    })

    it('handles non-array data', () => {
      localStorageMock.getItem.mockReturnValue('{"not": "array"}')
      const result = loadCachedMessages()
    expect(result).toEqual([])
  })
})

describe('mergeMessages', () => {
  it('merges by id, existing wins on conflict', () => {
    const existing = [{ id: 1, title: 'old', timestamp: '2024-01-01T00:00:00Z' }]
    const incoming = [{ id: 1, title: 'new', timestamp: '2024-01-01T00:00:00Z' }, { id: 2, title: 'B', timestamp: '2024-01-02T00:00:00Z' }]
    const result = mergeMessages(existing, incoming)
    expect(result).toHaveLength(2)
    expect(result.find(m => m.id === 1)!.title).toBe('old')
  })

  it('sorts by timestamp descending', () => {
    const existing = [{ id: 1, title: 'A', timestamp: '2024-01-01T00:00:00Z' }]
    const incoming = [{ id: 2, title: 'B', timestamp: '2024-06-15T00:00:00Z' }]
    const result = mergeMessages(existing, incoming)
    expect(result[0].id).toBe(2)
    expect(result[1].id).toBe(1)
  })

  it('handles empty arrays', () => {
    expect(mergeMessages([], [])).toEqual([])
    expect(mergeMessages([{ id: 1, content: 'A', timestamp: '2024-01-01T00:00:00Z' }], [])).toHaveLength(1)
    expect(mergeMessages([], [{ id: 1, content: 'A', timestamp: '2024-01-01T00:00:00Z' }])).toHaveLength(1)
  })

  it('真回归:实时份先到(id 为字符串 "15")、历史份后到(id 为数字 15)→ 仍只有一条', () => {
    const T = '2026-09-22T14:50:17.578Z'
    const live = [{ id: '15', topic: 'notice', title: 'T', content: 'C', timestamp: T, client: 'cli', unread: true }]
    const hist = [{ id: 15, topic: 'notice', title: 'T', content: 'C', timestamp: T, unread: false }]
    const out = mergeMessages(live, hist)
    expect(out).toHaveLength(1)          // ← 修前为 2(Web 重复的根因)
    expect(out[0].client).toBe('cli')    // 本地字段不被历史份清掉
    expect(out[0].unread).toBe(true)     // 未读态同样不被 false 覆盖
  })

  it('无服务端 id 的实时份(UUID)先到、历史份(数字 id)后到 → 仍只有一条', () => {
    const T = '2026-09-22T14:50:17.578Z'
    const live = [{ id: 'f47ac10b-58cc-4372-a567-0e02b2c3d479', topic: 'notice', title: 'T', content: 'C', timestamp: T }]
    const hist = [{ id: 15, topic: 'notice', title: 'T', content: 'C', timestamp: T }]
    expect(mergeMessages(live, hist)).toHaveLength(1)
  })

  it('两侧都是服务端 id 且不同(15 vs 16)的同文消息不误并', () => {
    const T = '2026-09-22T14:50:17.578Z'
    const a = [{ id: '15', topic: 'notice', title: 'T', content: 'C', timestamp: T }]
    const b = [{ id: 16, topic: 'notice', title: 'T', content: 'C', timestamp: T }]
    expect(mergeMessages(a, b)).toHaveLength(2)
  })

  it('关键字段未变化时保留原对象引用(30s 轮询不打断阅读/选字/音频)', () => {
    const T = '2026-09-22T14:50:17.578Z'
    const existingMsg = { id: 15, topic: 'notice', title: 'T', content: 'C', timestamp: T, client: 'cli', unread: true }
    const incoming = [{ ...existingMsg }]
    const out = mergeMessages([existingMsg], incoming)
    expect(out).toHaveLength(1)
    expect(out[0]).toBe(existingMsg)
  })

  it('关键字段变化时生成新对象,且 existing 字段优先(client/unread 不被覆盖)', () => {
    const T = '2026-09-22T14:50:17.578Z'
    const existingMsg = { id: 15, topic: 'notice', title: 'T', content: 'C', timestamp: T, client: 'cli', unread: true }
    // 同 id 且同指纹(topic|content)仍判同一条(指纹不含 title),但 title 属关键字段变化 → 生成新对象
    const out = mergeMessages([existingMsg], [{ ...existingMsg, title: '新标题' }])
    expect(out[0]).not.toBe(existingMsg)
    expect(out[0].title).toBe('T') // existing 优先
    expect(out[0].content).toBe('C')
    expect(out[0].client).toBe('cli')
    expect(out[0].unread).toBe(true)
  })

  // 跨端统一契约(对齐 Android D1):同数字 id 但内容不同(broker 重置撞号)不再判同一条,
  // 新消息必须保留,不能被旧条目合并覆盖。
  it('同数字 id 但内容不同(broker 重置撞号)→ 两条都保留,不误并', () => {
    const T = '2026-09-22T14:50:17.578Z'
    const existingMsg = { id: 15, topic: 'notice', title: 'T', content: '旧内容', timestamp: T, client: 'cli', unread: true }
    const out = mergeMessages([existingMsg], [{ ...existingMsg, content: '新内容' }])
    expect(out).toHaveLength(2)
    expect(out.map(m => m.content).sort()).toEqual(['新内容', '旧内容'])
  })

  it('仅 unread 变化时生成新对象(标已读路径)', () => {
    const T = '2026-09-22T14:50:17.578Z'
    const existingMsg = { id: 15, topic: 'notice', title: 'T', content: 'C', timestamp: T, client: 'cli', unread: true }
    const out = mergeMessages([existingMsg], [{ ...existingMsg, unread: false }])
    expect(out[0]).not.toBe(existingMsg)
    expect(out[0].unread).toBe(true) // existing 优先
  })
})
})
