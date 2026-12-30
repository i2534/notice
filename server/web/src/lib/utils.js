import { marked } from 'marked'
import DOMPurify from 'dompurify'
import { normalizeMessagePayload } from './wasm.js'

/** 订阅主题转可发布主题：notice/# -> notice */
/** @param {string} topic */
export function topicForPublish(topic) {
  topic = topic.trim()
  let i = topic.indexOf('#')
  if (i >= 0) topic = topic.substring(0, i).trim().replace(/\/+$/, '') || 'notice'
  if (topic.indexOf('+') >= 0) {
    topic = topic.split('/').map(p => p === '+' ? 'reply' : p).join('/')
  }
  return topic
}

/** @param {unknown} text */
export function escapeHtml(text) {
  const div = document.createElement('div')
  div.textContent = text
  return div.innerHTML
}

/** 判断 URL 是否为可内联播放的音频 */
export function isAudioUrl(url) {
  if (!url || typeof url !== 'string') return false
  const decoded = url.replace(/&amp;/gi, '&')
  const pathPart = decoded.split('#')[0].split('?')[0]
  // 统一资源契约把扩展名放在路径最后(/api/res/<id>/<exp>/<sig>.<ext>),按末尾扩展名判定即可。
  // 旧端点(/api/media 前缀、?n=<文件名>)已随硬切删除,不再需要对应规则。
  return /\.(mp3|ogg|wav|m4a|aac|opus|webm)$/i.test(pathPart)
}

/** @param {unknown} text */
function escapeAttr(text) {
  return String(text)
    .replace(/&/g, '&amp;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
}

marked.use({
  renderer: {
    link({ href }) {
      if (isAudioUrl(href)) {
        return `<audio controls preload="metadata" src="${escapeAttr(href)}"></audio>`
      }
      return false
    }
  }
})

// 外链安全:DOMPurify 清洗后为 http(s):// 与协议相对 // 外链强制加
// target="_blank" + rel="noopener noreferrer",防止点击链接跳离 SPA 断开 MQTT。
// hook 注册一次(模块在测试中以不同 query 重载时重复调用也无害:仅设置同一组属性)。
let externalLinkHookRegistered = false
function registerExternalLinkHook() {
  if (externalLinkHookRegistered || typeof DOMPurify?.addHook !== 'function') return
  externalLinkHookRegistered = true
  DOMPurify.addHook('afterSanitizeAttributes', (node) => {
    if (node.tagName !== 'A') return
    const href = (node.getAttribute('href') || '').trim()
    if (/^(https?:)?\/\//i.test(href)) {
      node.setAttribute('target', '_blank')
      node.setAttribute('rel', 'noopener noreferrer')
    }
  })
}

/** Markdown 渲染 + XSS 过滤 */
export function renderMarkdown(text) {
  if (text == null || text === '') return ''
  try {
    registerExternalLinkHook()
    // 压缩多余空行，避免 marked 产出一串空 <p>
    const cleaned = String(text).replace(/\r\n/g, '\n').replace(/\n{3,}/g, '\n\n')
    const raw = marked.parse(cleaned, { gfm: true, breaks: true })
    const html = typeof raw === 'string' ? raw : ''
    return DOMPurify.sanitize(html, {
      ALLOWED_TAGS: ['p','br','strong','em','s','code','pre','ul','ol','li','a','img','audio','blockquote','h1','h2','h3','hr','table','thead','tbody','tr','th','td'],
      ALLOWED_ATTR: ['href','title','src','alt','controls','preload','target','rel'],
    })
  } catch {
    return escapeHtml(text)
  }
}

/**
 * 统一的消息规范化 + 分类入口
 * 所有消息路径（MQTT 实时 / API 历史 / 手动刷新）都通过此函数
 */
export async function normalizeAndCategorize(msg) {
  const normalized = await normalizeMessagePayload({
    id: msg.id,
    topic: msg.topic || 'notice',
    title: msg.title || '通知',
    content: msg.content || '',
    timestamp: msg.timestamp || new Date().toISOString(),
    client: msg.client || '',
    extra: msg.extra,
  })
  // extra 透传:wasm 归一已回填 normalized.extra;JS 降级在 content 为对象时
  // 会丢弃 extra,此处回落到入参 msg.extra(非对象一律按空对象处理)
  const extra = normalized && typeof normalized.extra === 'object' && normalized.extra !== null && !Array.isArray(normalized.extra)
    ? normalized.extra
    : (msg.extra && typeof msg.extra === 'object' && !Array.isArray(msg.extra) ? msg.extra : {})
  return {
    ...normalized,
    extra,
    id: msg.id,
    unread: msg.unread ?? true,
    cat: (normalized.topic || '').includes('alert') ? 'alert'
       : (normalized.topic || '').includes('voice') ? 'voice'
       : 'system',
  }
}

/** 格式化时间 */
export function formatTime(isoString) {
  if (!isoString) return ''
  const d = new Date(isoString)
  if (isNaN(d.getTime())) return ''
  const now = new Date()
  const sameDay = d.toDateString() === now.toDateString()
  return sameDay
    ? d.toLocaleTimeString('zh-CN', { hour: '2-digit', minute: '2-digit', second: '2-digit', hour12: false })
    : d.toLocaleString('zh-CN', { month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', hour12: false })
}
