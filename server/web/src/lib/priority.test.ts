import { describe, it, expect } from 'vitest'
import { parsePriority } from './priority.js'

describe('parsePriority（对齐 Android Priority.kt 别名口径）', () => {
  it('主值 important / urgent → 对应主值', () => {
    expect(parsePriority({ priority: 'important' })).toBe('important')
    expect(parsePriority({ priority: 'urgent' })).toBe('urgent')
  })

  it('中文别名 重要 → important，紧急/加急 → urgent', () => {
    expect(parsePriority({ priority: '重要' })).toBe('important')
    expect(parsePriority({ priority: '紧急' })).toBe('urgent')
    // Android ALIASES 的 urgent 中文别名是「加急」
    expect(parsePriority({ priority: '加急' })).toBe('urgent')
  })

  it('英文别名 high → important', () => {
    expect(parsePriority({ priority: 'high' })).toBe('important')
  })

  it('大小写不敏感', () => {
    expect(parsePriority({ priority: 'IMPORTANT' })).toBe('important')
    expect(parsePriority({ priority: 'UrGeNt' })).toBe('urgent')
    expect(parsePriority({ priority: 'HIGH' })).toBe('important')
  })

  it('首尾空白不敏感', () => {
    expect(parsePriority({ priority: '  important  ' })).toBe('important')
    expect(parsePriority({ priority: '\t紧急\n' })).toBe('urgent')
  })

  it('normal / 常规 / 缺省 → null（不展示徽标）', () => {
    expect(parsePriority({ priority: 'normal' })).toBeNull()
    expect(parsePriority({ priority: 'NORMAL' })).toBeNull()
    expect(parsePriority({ priority: '常规' })).toBeNull()
    expect(parsePriority({})).toBeNull()
    expect(parsePriority({ priority: undefined })).toBeNull()
  })

  it('空值与全空白 → null', () => {
    expect(parsePriority({ priority: '' })).toBeNull()
    expect(parsePriority({ priority: '   ' })).toBeNull()
  })

  it('未知值 → null（不升格 info/warn/error 等）', () => {
    expect(parsePriority({ priority: 'info' })).toBeNull()
    expect(parsePriority({ priority: 'warn' })).toBeNull()
    expect(parsePriority({ priority: 'error' })).toBeNull()
    expect(parsePriority({ priority: 'high2' })).toBeNull()
    expect(parsePriority({ priority: 'urgent!' })).toBeNull()
    expect(parsePriority({ priority: '重要性' })).toBeNull()
  })

  it('非字符串 priority → null', () => {
    expect(parsePriority({ priority: 1 })).toBeNull()
    expect(parsePriority({ priority: true })).toBeNull()
    expect(parsePriority({ priority: null })).toBeNull()
    expect(parsePriority({ priority: { value: 'urgent' } })).toBeNull()
  })

  it('空/非对象 extra → null', () => {
    expect(parsePriority(null)).toBeNull()
    expect(parsePriority(undefined)).toBeNull()
    expect(parsePriority('urgent')).toBeNull()
    expect(parsePriority(1)).toBeNull()
    expect(parsePriority(true)).toBeNull()
    expect(parsePriority(['urgent'])).toBeNull()
  })
})
