// 协议层经单一 WASM 产物(notice-mqtt,已合并原 notice-web 协议面);
// wasm 未就绪时降级用本文件的 JS 实现。
// 自包含:不 import utils.js,避免 utils.js↔wasm.js 循环依赖。
// init 唯一归 mqtt-wasm.js 的 ensureMqttWasm 负责(同一份 generated/mqtt-wasm/index.js),
// 本模块不再自行 init,避免同一 .wasm 被 init() 两次。
import { decodePayloadJson, encodeContentJson, defaultMinChars } from '../../generated/mqtt-wasm/index.js'
import { ensureMqttWasm } from './mqtt-wasm.js'

const NOTICE_CONTENT_ENCODING_GZIP_B64 = 'gzip+base64'

/** 复用 mqtt-wasm.js 的单一初始化单例(同一份 .wasm 只 init 一次)。 */
export async function ensureWasm() {
  return ensureMqttWasm()
}

// —— JS 降级实现(与 utils.js 原实现一致)——
async function jsDecode(msg) {
  if (!msg || msg.content_encoding !== NOTICE_CONTENT_ENCODING_GZIP_B64 || msg.content == null) return msg
  if (typeof DecompressionStream === 'undefined') return msg
  try {
    const b64 = String(msg.content); const binStr = atob(b64)
    const bytes = new Uint8Array(binStr.length); for (let i = 0; i < binStr.length; i++) bytes[i] = binStr.charCodeAt(i)
    const ds = new DecompressionStream('gzip'); const buf = await new Response(new Blob([bytes]).stream().pipeThrough(ds)).arrayBuffer()
    const out = { ...msg }; delete out.content_encoding; out.content = new TextDecoder('utf-8').decode(buf); return out
  } catch { return msg }
}
function jsNormalize(msg) {
  let c = msg.content
  if (c && typeof c === 'object' && (c.title !== undefined || c.content !== undefined)) {
    const out = { title: c.title, content: c.content, client: c.client, timestamp: c.timestamp }
    if (msg.topic) out.topic = msg.topic
    if (msg.id != null && msg.id !== '') out.id = msg.id
    return out
  }
  const raw = (c != null) ? String(c).trim().replace(/^\uFEFF/, '') : ''
  if (raw.length < 10) return msg
  const start = raw.indexOf('{'); if (start === -1) return msg
  const end = raw.lastIndexOf('}'); if (end <= start) return msg
  const substr = raw.slice(start, end + 1)
  if (!substr.includes('"content"') && !substr.includes('"title"')) return msg
  try { const parsed = JSON.parse(substr)
    if (parsed && (parsed.title !== undefined || parsed.content !== undefined)) {
      if (msg.topic) parsed.topic = msg.topic
      if (msg.id != null && msg.id !== '') parsed.id = msg.id
      return parsed }
  } catch {}
  return msg
}
async function jsEncode(plain) {
  if (typeof CompressionStream === 'undefined') return null
  try {
    const utf8 = new TextEncoder().encode(plain)
    const buf = await new Response(new Blob([utf8]).stream().pipeThrough(new CompressionStream('gzip'))).arrayBuffer()
    const bytes = new Uint8Array(buf); let bin = ''
    for (let i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i])
    return btoa(bin)
  } catch { return null }
}

// 收包归一:wasm 就绪用 decodePayloadJson(含解码+嵌套展开)+字段回填,否则 JS。
// P0:wasm 调用 / JSON.parse 抛错时只降级单条到 JS,绝不让畸形消息拖垮整批 Promise.all。
export async function normalizeMessagePayload(msg) {
  if (await ensureWasm()) {
    try {
      const norm = JSON.parse(decodePayloadJson(JSON.stringify(msg)))
      return {
        title: norm.title, content: norm.content, contentEncoding: norm.contentEncoding,
        extra: norm.extra || {},
        timestamp: Number(norm.timestampMs), client: norm.client,
        id: msg.id ?? norm.id, topic: msg.topic,
      }
    } catch (e) {
      console.warn('[wasm] decodePayloadJson failed, fallback to JS for this message:', e)
      return jsNormalize(msg)
    }
  }
  return jsNormalize(msg)
}
// 解压:wasm 就绪时 decode_payload 已含解码,此处原样返回交由 normalize;否则 JS。
export async function decodeNoticeMqttPayloadIfEncoded(msg) {
  if (await ensureWasm()) return msg
  return jsDecode(msg)
}
// 发送压缩:wasm 就绪用 encodeContentJson(内核 256 标量/字节判据),否则 JS。
// P0:wasm 调用 / JSON.parse 抛错时降级 JS 编码,不抛错。
export async function gzipBase64Encode(plain) {
  if (await ensureWasm()) {
    try {
      const enc = JSON.parse(encodeContentJson(plain, defaultMinChars()))
      return enc.contentEncoding ? enc.content : null
    } catch (e) {
      console.warn('[wasm] encodeContentJson failed, fallback to JS:', e)
      return jsEncode(plain)
    }
  }
  return jsEncode(plain)
}
