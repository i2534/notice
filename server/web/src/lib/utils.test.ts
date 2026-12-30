import { describe, it, expect, vi } from 'vitest'
import {
  formatTime,
  topicForPublish,
  isAudioUrl,
  renderMarkdown,
} from './utils.js'
import { dedupByContent } from './store.js'

// —— mock generated/mqtt-wasm(单一 WASM 产物):本文件只测 JS 降级态 ——
// 注意:browser 模式下 vi.resetModules() 不会真正重建模块实例,ensureMqttWasm 的模块级
// 闩锁(initFailed/wasmReady)会跨用例残留,且 wasm.js 现静态复用 ensureMqttWasm,
// 因此 wasm 就绪态用例全部放在独立文件 utils-wasm.test.ts(全新 browser context,
// 首次 ensureMqttWasm 即走 wasm 分支);本文件的 wasm.js 实例统一闩锁为 initFailed。
const {
  wasmInitMock,
  decodePayloadJsonMock,
  encodeContentJsonMock,
  defaultMinCharsMock,
} = vi.hoisted(() => ({
  wasmInitMock: vi.fn(),
  decodePayloadJsonMock: vi.fn(),
  encodeContentJsonMock: vi.fn(),
  defaultMinCharsMock: vi.fn(),
}))

vi.mock('../../generated/mqtt-wasm/index.js', () => ({
  default: wasmInitMock,
  WasmMqttClient: class WasmMqttClientMock {},
  decodePayloadJson: decodePayloadJsonMock,
  encodeContentJson: encodeContentJsonMock,
  defaultMinChars: defaultMinCharsMock,
  isValidPublishTopic: vi.fn(() => true),
}))

vi.mock('../../generated/mqtt-wasm/index_bg.wasm?url', () => ({
  default: 'mqtt-wasm-mock.wasm',
}))

/** 加载 wasm.js 的 JS 降级态实例(init 拒绝,闩锁 initFailed) */
async function loadWasmState(wasmReady = false) {
  wasmInitMock.mockReset()
  decodePayloadJsonMock.mockReset()
  encodeContentJsonMock.mockReset()
  defaultMinCharsMock.mockReset()
  defaultMinCharsMock.mockReturnValue(256)
  wasmInitMock.mockRejectedValue(new Error('wasm unavailable'))
  return await import('./wasm.js?st=js')
}

/** 加载 utils.js(普通实例,统一 JS 降级态)用于 normalizeAndCategorize */
async function loadUtils() {
  wasmInitMock.mockReset()
  wasmInitMock.mockRejectedValue(new Error('wasm unavailable'))
  return await import('./utils.js')
}

describe('normalizeMessagePayload（wasm.js）', () => {
  it('JS 降级:解析嵌套 JSON 字符串(标题/内容/主题/id)', async () => {
    const wasm = await loadWasmState(false)
    const msg = {
      id: 42,
      content: '{"title":"中文标题","content":"中文内容\\u4e2d\\u6587"}',
      topic: 'notice/test',
    }
    const result = await wasm.normalizeMessagePayload(msg)
    expect(result.title).toBe('中文标题')
    expect(result.content).toBe('中文内容中文')
    expect(result.topic).toBe('notice/test')
    expect(result.id).toBe(42)
  })

  it('JS 降级:处理已解析对象', async () => {
    const wasm = await loadWasmState(false)
    const msg = {
      id: 7,
      content: { title: '标题', content: '内容', client: 'web' },
      topic: 'notice/alert',
    }
    const result = await wasm.normalizeMessagePayload(msg)
    expect(result.title).toBe('标题')
    expect(result.content).toBe('内容')
    expect(result.client).toBe('web')
    expect(result.topic).toBe('notice/alert')
    expect(result.id).toBe(7)
  })

  it('JS 降级:非 JSON 内容原样返回', async () => {
    const wasm = await loadWasmState(false)
    const msg = { content: 'plain text', topic: 'notice' }
    const result = await wasm.normalizeMessagePayload(msg)
    expect(result).toBe(msg)
  })

  it('JS 降级:非法 JSON 原样返回', async () => {
    const wasm = await loadWasmState(false)
    const msg = { content: '{not json}', topic: 'notice' }
    const result = await wasm.normalizeMessagePayload(msg)
    expect(result).toBe(msg)
  })

  it('JS 降级:已解码明文原样透传', async () => {
    const wasm = await loadWasmState(false)
    const msg = { content: 'already decoded', topic: 'notice' }
    const result = await wasm.normalizeMessagePayload(msg)
    expect(result.content).toBe('already decoded')
  })

})

describe('decodeNoticeMqttPayloadIfEncoded（wasm.js）', () => {
  it('JS 降级:未编码原样返回', async () => {
    const wasm = await loadWasmState(false)
    const msg = { content: 'plain', content_encoding: undefined }
    const result = await wasm.decodeNoticeMqttPayloadIfEncoded(msg)
    expect(result).toBe(msg)
  })

  it('JS 降级:非 gzip+base64 编码原样返回', async () => {
    const wasm = await loadWasmState(false)
    const msg = { content: 'plain', content_encoding: 'identity' }
    const result = await wasm.decodeNoticeMqttPayloadIfEncoded(msg)
    expect(result).toBe(msg)
  })

})

describe('gzipBase64Encode（wasm.js）', () => {
  it('JS 降级:返回 gzip+base64 字符串', async () => {
    const wasm = await loadWasmState(false)
    const result = await wasm.gzipBase64Encode('hello world hello world hello world')
    expect(typeof result).toBe('string')
    expect(result.length).toBeGreaterThan(0)
  })
})

describe('formatTime', () => {
  it('formats today as HH:MM:SS', () => {
    const today = new Date().toISOString()
    const result = formatTime(today)
    expect(result).toMatch(/^\d{2}:\d{2}:\d{2}$/)
  })

  it('formats other days as MM/DD HH:MM', () => {
    const yesterday = new Date(Date.now() - 86400000).toISOString()
    const result = formatTime(yesterday)
    expect(result).toMatch(/^\d{2}\/\d{2} \d{2}:\d{2}$/)
  })

  it('returns empty for invalid input', () => {
    expect(formatTime('')).toBe('')
    expect(formatTime('invalid')).toBe('')
    expect(formatTime(null as any)).toBe('')
  })
})

describe('dedupByContent (sameMessage 口径)', () => {
  it('同服务端 id(数字/字符串)判同一条,不同服务端 id 即使同文同刻不误并', () => {
    const now = new Date()
    const list = [
      { id: 1, title: 'A', content: '内容', timestamp: now.toISOString() },
      { id: '1', title: 'A', content: '内容', timestamp: now.toISOString() }, // 同一条
      { id: 2, title: 'A', content: '内容', timestamp: now.toISOString() }, // 不同 id:保留
      { id: 3, title: 'B', content: '不同', timestamp: now.toISOString() },
    ]
    const result = dedupByContent(list)
    expect(result).toHaveLength(3)
    expect(result.map(r => r.id)).toEqual([1, 2, 3])
  })

  it('非权威 id:指纹一致且在 5s 窗内去重,超窗(1 分钟后)保留', () => {
    const base = new Date('2024-01-01T10:00:00Z')
    const list = [
      { id: 'uuid-1', topic: 'notice', title: 'A', content: '内容', timestamp: new Date(base.getTime()).toISOString() },
      { id: 'uuid-2', topic: 'notice', title: 'A', content: '内容', timestamp: new Date(base.getTime() + 1000).toISOString() },
      { id: 'uuid-3', topic: 'notice', title: 'A', content: '内容', timestamp: new Date(base.getTime() + 60000).toISOString() },
    ]
    const result = dedupByContent(list)
    expect(result).toHaveLength(2)
    expect(result.map(r => r.id)).toEqual(['uuid-1', 'uuid-3'])
  })

  it('非法/空 timestamp 不抛 RangeError', () => {
    expect(() => dedupByContent([
      { id: 'uuid-1', topic: 'notice', title: 'A', content: '内容', timestamp: 'invalid' },
      { id: 'uuid-2', topic: 'notice', title: 'A', content: '内容', timestamp: '' },
    ])).not.toThrow()
  })

  it('handles empty and null input', () => {
    expect(dedupByContent([])).toEqual([])
    expect(dedupByContent(null as any)).toEqual([])
  })
})

describe('topicForPublish', () => {
  it('strips # and trailing slashes after #', () => {
    expect(topicForPublish('notice/#')).toBe('notice')
    expect(topicForPublish('notice/test/#')).toBe('notice/test')
    expect(topicForPublish('notice/test/#')).toBe('notice/test') // trailing slash after # stripped
  })

  it('does not strip trailing slashes without #', () => {
    expect(topicForPublish('notice///')).toBe('notice///')
    expect(topicForPublish('notice/test///')).toBe('notice/test///')
  })

  it('replaces + with reply', () => {
    expect(topicForPublish('notice/+')).toBe('notice/reply')
    expect(topicForPublish('a/+/b')).toBe('a/reply/b')
  })
})

describe('normalizeAndCategorize（async,JS 降级态）', () => {
  it('preserves id from original msg', async () => {
    const { normalizeAndCategorize } = await loadUtils()
    const r = await normalizeAndCategorize({ id: 'abc-123', content: 'hello' })
    expect(r.id).toBe('abc-123')
  })

  it('preserves numeric id even when normalized content drops it (nested object)', async () => {
    const { normalizeAndCategorize } = await loadUtils()
    const r = await normalizeAndCategorize({ id: 42, content: { title: 'inner', content: 'nested' } })
    expect(r.id).toBe(42)
    expect(r.title).toBe('inner')
    expect(r.content).toBe('nested')
  })

  it('categorizes as alert when topic contains alert', async () => {
    const { normalizeAndCategorize } = await loadUtils()
    expect((await normalizeAndCategorize({ id: 1, content: 'x', topic: 'alert' })).cat).toBe('alert')
  })

  it('categorizes as voice when topic contains voice', async () => {
    const { normalizeAndCategorize } = await loadUtils()
    expect((await normalizeAndCategorize({ id: 1, content: 'x', topic: 'notice/voice' })).cat).toBe('voice')
  })

  it('categorizes as system for other topics', async () => {
    const { normalizeAndCategorize } = await loadUtils()
    expect((await normalizeAndCategorize({ id: 1, content: 'x', topic: 'notice/info' })).cat).toBe('system')
  })

  it('defaults unread to true', async () => {
    const { normalizeAndCategorize } = await loadUtils()
    expect((await normalizeAndCategorize({ id: 1, content: 'x' })).unread).toBe(true)
  })

  it('respects unread=false', async () => {
    const { normalizeAndCategorize } = await loadUtils()
    expect((await normalizeAndCategorize({ id: 1, content: 'x', unread: false })).unread).toBe(false)
  })

  it('applies defaults for missing fields', async () => {
    const { normalizeAndCategorize } = await loadUtils()
    const r = await normalizeAndCategorize({ id: 1 })
    expect(r.title).toBe('通知')
    expect(r.topic).toBe('notice')
    expect(r.client).toBe('')
  })
})

describe('isAudioUrl', () => {
  it('matches audio by trailing extension under /api/res/', () => {
    expect(isAudioUrl('/api/res/9kQm2XvT4pR7sLbN3wYd6A/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.m4a')).toBe(true)
    expect(isAudioUrl('https://example.com/api/res/9kQm2XvT4pR7sLbN3wYd6A/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.m4a')).toBe(true)
  })

  it('does not treat image resources as audio', () => {
    expect(isAudioUrl('/api/res/9kQm2XvT4pR7sLbN3wYd6A/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.jpg')).toBe(false)
  })

  it('matches audio file extensions', () => {
    expect(isAudioUrl('file.mp3')).toBe(true)
    expect(isAudioUrl('file.ogg')).toBe(true)
    expect(isAudioUrl('file.wav')).toBe(true)
    expect(isAudioUrl('file.m4a')).toBe(true)
  })

  it('rejects non-audio URLs', () => {
    expect(isAudioUrl('/image.png')).toBe(false)
    expect(isAudioUrl('')).toBe(false)
  })

  it('rejects null/undefined/number', () => {
    expect(isAudioUrl(null)).toBe(false)
    expect(isAudioUrl(undefined)).toBe(false)
    expect(isAudioUrl(123)).toBe(false)
  })
})
describe('renderMarkdown', () => {
  it('collapses excessive blank lines before parse', () => {
    const html = renderMarkdown('a\n\n\n\n\nb')
    expect(html.match(/<p>/g)?.length ?? 0).toBeLessThanOrEqual(2)
    expect(html).toContain('a')
    expect(html).toContain('b')
  })

  it('renders simple markdown', () => {
    const html = renderMarkdown('**bold**')
    expect(html).toContain('<strong>bold</strong>')
  })

  it('单个换行渲染为 <br>(详情弹窗换行依赖 breaks:true)', () => {
    expect(renderMarkdown('第一行\n第二行')).toContain('<br>')
  })

  it('空行分段渲染为两个 <p>', () => {
    expect(renderMarkdown('a\n\nb').match(/<p>/g)?.length).toBe(2)
  })

  it('外链强制 target=_blank 与 rel=noopener noreferrer(不跳离 SPA 断开 MQTT)', () => {
    const html = renderMarkdown('[文档](https://example.com/docs)')
    expect(html).toContain('href="https://example.com/docs"')
    expect(html).toContain('target="_blank"')
    expect(html).toContain('rel="noopener noreferrer"')
    expect(renderMarkdown('[x](http://example.com)')).toContain('target="_blank"')
    expect(renderMarkdown('[x](//example.com)')).toContain('rel="noopener noreferrer"')
  })

  it('相对链接不加 target=_blank', () => {
    expect(renderMarkdown('[本地](/messages)')).not.toContain('target="_blank"')
  })
})
