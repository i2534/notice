import { describe, it, expect } from 'vitest'
import { MAX_TITLE_CHARS, charCount, titleTooLong } from './limits.js'

describe('limits：与服务端 webhook 的长度口径对齐', () => {
  it('常量等于服务端默认 max_title_length', () => {
    expect(MAX_TITLE_CHARS).toBe(50)
  })

  it('按 Unicode 码点计数（与 Go rune 同口径），不是 UTF-16 码元数', () => {
    expect(charCount('标'.repeat(50))).toBe(50)
    // 这条说明为什么不能用 str.length：同一个 emoji 在 UTF-16 下是 2
    expect('😀'.length).toBe(2)
    expect(charCount('😀')).toBe(1)
  })

  it('恰好 50 字符不算超限，51 字符算超限（与服务端 > 比较一致）', () => {
    expect(titleTooLong('标'.repeat(50))).toBe(false)
    expect(titleTooLong('标'.repeat(51))).toBe(true)
    expect(titleTooLong('')).toBe(false)
    expect(titleTooLong(undefined)).toBe(false)
  })

  it('自定义上限生效', () => {
    expect(titleTooLong('abc', 2)).toBe(true)
    expect(titleTooLong('abc', 3)).toBe(false)
  })
})
