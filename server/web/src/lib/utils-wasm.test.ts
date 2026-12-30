import { describe, it, expect, vi, beforeAll, beforeEach } from 'vitest'

// —— normalizeAndCategorize wasm 就绪态整链路用例（独立文件,独立 browser context）——
// 背景:utils.test.ts 中普通 wasm.js 实例被降级态用例闩锁(initFailed),且 browser 模式下
// vi.resetModules() 不重建模块实例,无法在同文件内同时覆盖两态;本文件只测 wasm 就绪态,
// 让 utils.js 依赖的 wasm.js 实例在全新 context 中首次 ensureWasm(经 mqtt-wasm.js
// 的 ensureMqttWasm)即走 wasm 分支。单一 WASM 产物:mock generated/mqtt-wasm。
const {
  wasmInitMock,
  decodePayloadJsonMock,
  encodeContentJsonMock,
  defaultMinCharsMock,
} = vi.hoisted(() => ({
  wasmInitMock: vi.fn(),
  decodePayloadJsonMock: vi.fn(),
  encodeContentJsonMock: vi.fn(),
  defaultMinCharsMock: vi.fn(() => 256),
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

import { normalizeAndCategorize } from './utils.js'
import { normalizeMessagePayload, decodeNoticeMqttPayloadIfEncoded, gzipBase64Encode } from './wasm.js'

beforeAll(() => {
  wasmInitMock.mockReset()
  wasmInitMock.mockResolvedValue(undefined) // wasm 就绪
})

beforeEach(() => {
  // 只重置协议函数 mock,不动 init 闩锁(已就绪,ensureMqttWasm 幂等返回 true)
  decodePayloadJsonMock.mockReset()
  encodeContentJsonMock.mockReset()
  defaultMinCharsMock.mockReset()
  defaultMinCharsMock.mockReturnValue(256)
})

describe('normalizeAndCategorize（wasm 就绪态整链路）', () => {
  it('构造对象 → decodePayloadJson(JSON.stringify) → 字段回填 → { ...normalized, id: msg.id } spread', async () => {
    decodePayloadJsonMock.mockReturnValue(JSON.stringify({
      title: 'T',
      content: 'C',
      contentEncoding: 'gzip+base64',
      extra: { a: '1' },
      timestampMs: 1700000000000,
      client: 'web',
      id: '42',
    }))
    const r = await normalizeAndCategorize({ id: 42, content: 'x', topic: 'notice/x' })
    // contentEncoding 按 mock 透传(camelCase)
    expect(r.contentEncoding).toBe('gzip+base64')
    // timestamp 为 number(ms)
    expect(r.timestamp).toBe(1700000000000)
    expect(typeof r.timestamp).toBe('number')
    // id 外层数字透传(优先于 wasm 字符串化 id '42')
    expect(r.id).toBe(42)
    // extra 普通对象
    expect(r.extra).toEqual({ a: '1' })
    // 字段回填来自 wasm 归一结果
    expect(r.title).toBe('T')
    expect(r.content).toBe('C')
    // 分类/未读默认仍生效
    expect(r.cat).toBe('system')
    expect(r.unread).toBe(true)
  })

  it('P0 降级:wasm 就绪但 decodePayloadJson 抛错 → normalizeAndCategorize 不抛错,回落 JS 归一', async () => {
    decodePayloadJsonMock.mockImplementation(() => { throw new Error('wasm boom') })
    const warnSpy = vi.spyOn(console, 'warn').mockImplementation(() => {})
    try {
      const r = await normalizeAndCategorize({ id: 42, content: '{"title":"inner","content":"nested"}', topic: 'notice/x' })
      expect(warnSpy).toHaveBeenCalled()
      expect(r.id).toBe(42)
      expect(r.title).toBe('inner')
      expect(r.content).toBe('nested')
      expect(r.cat).toBe('system')
    } finally { warnSpy.mockRestore() }
  })
})

describe('normalizeMessagePayload（wasm 就绪态）', () => {
  it('字段回填(camelCase contentEncoding / extra 普通对象 / timestampMs 转 number / 外层 id 透传)', async () => {
    decodePayloadJsonMock.mockReturnValue(JSON.stringify({
      title: 'T',
      content: 'C',
      contentEncoding: 'gzip+base64',
      extra: { a: '1' },
      timestampMs: 1700000000000,
      client: 'web',
      id: '42',
    }))
    const result = await normalizeMessagePayload({ id: 42, content: 'x', topic: 'notice/x' })
    expect(result.title).toBe('T')
    expect(result.content).toBe('C')
    expect(result.contentEncoding).toBe('gzip+base64')
    expect(result.extra).toEqual({ a: '1' })
    expect(result.timestamp).toBe(1700000000000)
    expect(typeof result.timestamp).toBe('number')
    expect(result.id).toBe(42)
    expect(result.topic).toBe('notice/x')
  })

  it('P0 降级:wasm 就绪但 decodePayloadJson 抛错 → warn 并安全降级 JS,不抛错', async () => {
    decodePayloadJsonMock.mockImplementation(() => { throw new Error('wasm boom') })
    const warnSpy = vi.spyOn(console, 'warn').mockImplementation(() => {})
    try {
      const msg = { id: 42, content: '{"title":"中文标题","content":"中文内容"}', topic: 'notice/test' }
      const result = await normalizeMessagePayload(msg)
      expect(warnSpy).toHaveBeenCalled()
      expect(result.title).toBe('中文标题')
      expect(result.content).toBe('中文内容')
      expect(result.id).toBe(42)
      expect(result.topic).toBe('notice/test')
    } finally { warnSpy.mockRestore() }
  })

  it('P0 降级:wasm 就绪但 decodePayloadJson 返回非法 JSON → warn 并降级 JS 原样返回', async () => {
    decodePayloadJsonMock.mockReturnValue('not-json{')
    const warnSpy = vi.spyOn(console, 'warn').mockImplementation(() => {})
    try {
      const msg = { content: 'plain text', topic: 'notice' }
      await expect(normalizeMessagePayload(msg)).resolves.toBe(msg)
      expect(warnSpy).toHaveBeenCalled()
    } finally { warnSpy.mockRestore() }
  })
})

describe('decodeNoticeMqttPayloadIfEncoded（wasm 就绪态）', () => {
  it('原样返回(解码交由 decodePayloadJson)', async () => {
    const msg = { content: 'gz-b64', content_encoding: 'gzip+base64' }
    await expect(decodeNoticeMqttPayloadIfEncoded(msg)).resolves.toBe(msg)
  })
})

describe('gzipBase64Encode（wasm 就绪态）', () => {
  it('内核判据命中返回压缩内容', async () => {
    encodeContentJsonMock.mockReturnValue(JSON.stringify({ content: 'b64-gz', contentEncoding: 'gzip+base64' }))
    await expect(gzipBase64Encode('long content to compress')).resolves.toBe('b64-gz')
  })

  it('内核判据不压缩时返回 null', async () => {
    encodeContentJsonMock.mockReturnValue(JSON.stringify({ content: 'plain', contentEncoding: null }))
    await expect(gzipBase64Encode('short')).resolves.toBe(null)
  })

  it('P0 降级:wasm 就绪但 encodeContentJson 抛错 → warn 并降级 JS 编码,不抛错', async () => {
    encodeContentJsonMock.mockImplementation(() => { throw new Error('wasm boom') })
    const warnSpy = vi.spyOn(console, 'warn').mockImplementation(() => {})
    try {
      const result = await gzipBase64Encode('hello world hello world hello world')
      expect(warnSpy).toHaveBeenCalled()
      expect(typeof result).toBe('string')
      expect(result.length).toBeGreaterThan(0)
    } finally { warnSpy.mockRestore() }
  })

  it('P0 降级:wasm 就绪但 encodeContentJson 返回非法 JSON → warn 并降级 JS 编码', async () => {
    encodeContentJsonMock.mockReturnValue('not-json{')
    const warnSpy = vi.spyOn(console, 'warn').mockImplementation(() => {})
    try {
      const result = await gzipBase64Encode('hello world hello world hello world')
      expect(warnSpy).toHaveBeenCalled()
      expect(typeof result).toBe('string')
      expect(result.length).toBeGreaterThan(0)
    } finally { warnSpy.mockRestore() }
  })
})
