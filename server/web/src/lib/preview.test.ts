import { describe, it, expect } from 'vitest'
import { renderPreview } from './preview.js'

describe('renderPreview', () => {
  it('保留换行', () => {
    expect(renderPreview('第一行\n第二行')).toBe('第一行\n第二行')
  })
  it('CRLF 归一成 LF', () => {
    expect(renderPreview('a\r\nb')).toBe('a\nb')
  })
  it('折叠连续空行但保留一个段落间隔', () => {
    expect(renderPreview('a\n\n\n\nb')).toBe('a\n\nb')
  })
  it('行内多余空白折叠、行首尾去空白', () => {
    expect(renderPreview('  a   b  \n   c ')).toBe('a b\nc')
  })
  it('抹掉 Markdown 标记(与旧行为一致)', () => {
    expect(renderPreview('# 标题\n**粗体**')).toBe('标题\n粗体')
  })
  it('空值返回空串', () => {
    expect(renderPreview('')).toBe('')
    expect(renderPreview(null)).toBe('')
    expect(renderPreview(undefined)).toBe('')
  })
  it('超长截断', () => {
    expect(renderPreview('x'.repeat(300))).toBe('x'.repeat(180) + '...')
  })
  it('多行超长时按总长截断', () => {
    const out = renderPreview('1'.repeat(150) + '\n' + '2'.repeat(150))
    expect(out.length).toBe(183)
    expect(out.endsWith('...')).toBe(true)
  })
})
