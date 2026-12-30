import { describe, it, expect } from 'vitest'
import { sameMessage, DEDUPE_WINDOW_MS } from './dedupe.js'

const T = '2026-09-22T14:50:17.578465453Z'
const base = { topic: 'notice', title: 'T', content: 'C', timestamp: T }

describe('sameMessage(去重判定的唯一权威)', () => {
  it('真回归:实时份 id 是字符串 "15"(内核归一),历史份是数字 15 → 同一条', () => {
    expect(sameMessage({ ...base, id: '15', client: 'cli' }, { ...base, id: 15 })).toBe(true)
  })

  it('两侧服务端 id 不同 → 不同条(即使同文同窗,绝不误并)', () => {
    expect(sameMessage({ ...base, id: '15' }, { ...base, id: 16 })).toBe(false)
  })

  // 跨端统一契约(对齐 Android NoticeRepository.kt D1):服务端 id 相等不再无条件判重,
  // 必须同 id 且同内容指纹。broker 重建/清库后 id 回退撞号时,内容不同的新消息
  // 不得被静默丢弃。
  it('同数字服务端 id 但内容不同(broker 重置撞号)→ 不同条(不误并、不丢新消息)', () => {
    expect(sameMessage({ ...base, id: '15' }, { ...base, id: 15, content: '新内容' })).toBe(false)
    expect(sameMessage({ ...base, id: 15, content: '旧内容' }, { ...base, id: '15', content: '新内容' })).toBe(false)
    expect(sameMessage({ ...base, id: 15 }, { ...base, id: '15', topic: 'other' })).toBe(false)
  })

  it('同数字服务端 id 且同指纹 → 同一条(不看时间窗,id 权威)', () => {
    const far = new Date(new Date(T).getTime() + 60 * 60 * 1000).toISOString()
    expect(sameMessage({ ...base, id: '15' }, { ...base, id: 15, timestamp: far })).toBe(true)
    // 指纹口径与 Android 一致:仅 topic|content,不含 title/timestamp
    expect(sameMessage({ ...base, id: '15', title: '旧标题' }, { ...base, id: 15, title: '新标题' })).toBe(true)
  })

  it('客户端自造 id(UUID)与历史数字 id:内容指纹一致且在窗内 → 同一条(非 JSON 载荷场景)', () => {
    expect(sameMessage({ ...base, id: 'f47ac10b-58cc-4372-a567-0e02b2c3d479' }, { ...base, id: 15 })).toBe(true)
  })

  it('某一侧缺 id:指纹一致且在窗内 → 同一条', () => {
    expect(sameMessage({ ...base, id: undefined }, { ...base, id: 15 })).toBe(true)
    expect(sameMessage({ ...base, id: null }, { ...base })).toBe(true)
  })

  it('缺(非权威)id 时内容/主题不同 → 不同条;超窗 → 不同条', () => {
    expect(sameMessage({ ...base, id: undefined, content: 'X' }, { ...base, id: undefined, content: 'Y' })).toBe(false)
    expect(sameMessage({ ...base, id: undefined, topic: 'a' }, { ...base, id: undefined, topic: 'b' })).toBe(false)
    const later = new Date(new Date(T).getTime() + DEDUPE_WINDOW_MS + 1000).toISOString()
    expect(sameMessage({ ...base, id: undefined }, { ...base, id: undefined, timestamp: later })).toBe(false)
  })

  it('时间窗端点:非权威 id 且恰差 5000ms → 判同一条(<= 含端点);差 5001ms → 不同条', () => {
    const at = (ms) => new Date(new Date(T).getTime() + ms).toISOString()
    expect(sameMessage({ ...base, id: undefined }, { ...base, id: undefined, timestamp: at(DEDUPE_WINDOW_MS) })).toBe(true)
    expect(sameMessage({ ...base, id: undefined }, { ...base, id: undefined, timestamp: at(DEDUPE_WINDOW_MS + 1) })).toBe(false)
  })

  it('双方时间戳都无法解析时:指纹已一致 → 判同一条(无窗可比,取保守去重,避免重复)', () => {
    expect(sameMessage({ ...base, id: undefined, timestamp: 'not-a-date' }, { ...base, id: undefined, timestamp: '' })).toBe(true)
  })

  it('单侧时间戳无法解析 + 指纹一致 → 判同一条(无窗可比,朝去重方向收敛)', () => {
    expect(sameMessage({ ...base, id: undefined, timestamp: 'not-a-date' }, { ...base, id: undefined })).toBe(true)
    expect(sameMessage({ ...base, id: undefined }, { ...base, id: undefined, timestamp: '' })).toBe(true)
  })

  it('单侧时间戳无法解析但 content 指纹不同 → 不同条(先比指纹,不受时间戳影响)', () => {
    expect(sameMessage({ ...base, id: undefined, timestamp: 'not-a-date' }, { ...base, id: undefined, content: 'X' })).toBe(false)
  })

  it('空值安全', () => {
    expect(sameMessage(null, { ...base })).toBe(false)
    expect(sameMessage({ ...base }, undefined)).toBe(false)
  })

  it('空对象边界:双方皆无字段 → 指纹全空且时间均不可解析 → 判同一条', () => {
    expect(sameMessage({}, {})).toBe(true)
  })
})
