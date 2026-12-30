import { get, writable, derived } from 'svelte/store'
import { sameMessage } from './dedupe.js'

const STORAGE_KEY_PREFIX = 'noticeMessages'
// 旧版全局 key 是 'noticeMessages'(不分服务器/账号)。F1 起 key 变为
// `${STORAGE_KEY_PREFIX}:<broker|token 指纹>`;旧 key 既不读也不覆盖 —— 遗留数据留在浏览器本地,
// **不做一次性迁移**(迁移会把"上一台服务器的缓存"灌进当前服务器,正好违背隔离目标)。

/** FNV-1a 32bit:把 broker|token 折成稳定短指纹,避免把 token 明文写进 key */
function fnv1a(str) {
  let h = 0x811c9dc5
  for (let i = 0; i < str.length; i++) {
    h ^= str.charCodeAt(i)
    h = Math.imul(h, 0x01000193)
  }
  return (h >>> 0).toString(16).padStart(8, '0')
}

/** 连接指纹:消息缓存与已读边界共用,保证两者按同一维度隔离 */
export function connectionFingerprint(s) {
  return fnv1a(((s && s.broker) || '') + '|' + ((s && s.token) || ''))
}

/**
 * F1:消息缓存按「broker + token」隔离 —— 换服务器/换账号之后不再看到对方的本地缓存;
 * 切回同一服务器时重新加载它自己的缓存(旧 key 保留,不删除)。
 * @param {{broker?: string, token?: string}} s
 */
export function cacheKeyFor(s) {
  return STORAGE_KEY_PREFIX + ':' + connectionFingerprint(s)
}

const defaultSettings = {
  broker: 'ws://localhost:9092',
  topic: 'notice/#',
  token: '',
  theme: 'light',
  maxMessages: 200,
}

function loadSettings() {
  try {
    const saved = localStorage.getItem('noticeSettings')
    return saved ? { ...defaultSettings, ...JSON.parse(saved) } : defaultSettings
  } catch { return defaultSettings }
}

// settings must be defined before saveMessages / messages (subscribe fires immediately)
export const settings = writable(loadSettings())

settings.subscribe(val => {
  try { localStorage.setItem('noticeSettings', JSON.stringify(val)) } catch (e) {
    console.warn('[store] Failed to save settings:', e)
  }
})

/**
 * 去重唯一权威:复用 dedupe.js 的 sameMessage(服务端 id 权威 / 指纹 + 5s 时间窗),
 * 不再按"1 分钟桶忽略 topic/id"判重(旧 dedupByContent 会误并不同 id / 不同 topic
 * 的消息,且对非法/空 timestamp 调用 toISOString() 会抛 RangeError)。
 * 保留首见顺序与首见条目;非法/空 timestamp 不抛错(sameMessage 对不可解析时间
 * 采取保守去重,见 dedupe.js)。
 * 注:dedupByContent 名称保留为兼容导出,实现已切换为 sameMessage 口径。
 */
export function dedupByContent(list) {
  if (!list || !list.length) return list || []
  const out = []
  for (const m of list) {
    if (!m || typeof m !== 'object') continue
    if (out.some((kept) => sameMessage(kept, m))) continue
    out.push(m)
  }
  return out
}

/**
 * 按"同一条消息"合并历史 + 实时(判定见 lib/dedupe.js)。
 * 命中时保留 existing(本地那份:带 client / 未读态),仅补 incoming 里新增的字段。
 * 关键字段(id/title/content/timestamp/topic/client/unread)未变化时保留原对象引用:
 * 30s 轮询拉到相同数据时,MessageDetail 的 {@html renderMarkdown} 与 MessageCard
 * 不会因引用变化而无意义重渲染(阅读/选字/音频播放不被打断)。
 */
export function mergeMessages(existing = [], incoming = []) {
  const out = [...existing]
  for (const m of incoming) {
    const i = out.findIndex((x) => sameMessage(x, m))
    if (i === -1) out.push(m)
    else if (!sameKeyFields(out[i], m)) out[i] = { ...m, ...out[i] }
    // else:关键字段未变,保留 out[i] 原引用
  }
  out.sort((a, b) => new Date(b.timestamp).getTime() - new Date(a.timestamp).getTime())
  return out
}

/** 关键字段是否一致:id 按 String 比较(服务端 id 数字/字符串形态等价,见 dedupe.js) */
function sameKeyFields(a, b) {
  return String(a?.id) === String(b?.id)
    && a?.title === b?.title
    && a?.content === b?.content
    && a?.timestamp === b?.timestamp
    && a?.topic === b?.topic
    && a?.client === b?.client
    && a?.unread === b?.unread
    && JSON.stringify(a?.extra ?? {}) === JSON.stringify(b?.extra ?? {})
}

export function loadCachedMessages(key = cacheKeyFor(get(settings))) {
  try {
    const raw = localStorage.getItem(key)
    if (!raw) return []
    const msgs = JSON.parse(raw)
    if (!Array.isArray(msgs)) return []
    return dedupByContent(msgs)
  } catch { return [] }
}

export function saveMessages(list) {
  try {
    const max = get(settings).maxMessages || 200
    const deduped = dedupByContent(list)
    // messages 规范顺序为最新在前(index 0):保留头部最新 max 条,截断尾部最旧
    localStorage.setItem(activeCacheKey, JSON.stringify(deduped.slice(0, max)))
  } catch (e) {
    console.warn('[store] Failed to persist messages:', e)
  }
}

export const messages = writable(loadCachedMessages())


let saveTimer = null
messages.subscribe(val => {
  clearTimeout(saveTimer)
  saveTimer = setTimeout(() => saveMessages(val), 1000)
})

// F1:缓存 key 跟随**活动连接**,而不是"设置面板里正在编辑的值"。
// 初始用已保存的设置(刷新后先显示该服务器自己的缓存);之后每次 connect() 由 mqtt.js
// 调用 setActiveCacheKey(broker, token) 切换,从而:
//   · 在设置面板逐字符编辑不会切 key(不会清空列表);
//   · 旧连接仍存活时到达的消息只写进旧连接的 key(不会污染新服务器)。
let activeCacheKey = cacheKeyFor(get(settings))

/**
 * 把缓存切到"当前活动连接"对应的服务器(旧 key 保留,切回该服务器时自动恢复)。
 * 由 mqtt.js 的 connect() 在 teardown 之后调用。
 * @param {string} broker
 * @param {string} token
 */
export function setActiveCacheKey(broker, token) {
  const nextKey = cacheKeyFor({ broker, token })
  if (nextKey === activeCacheKey) return
  activeCacheKey = nextKey
  messages.set(loadCachedMessages(nextKey))
  // 选择态/详情态属于上一台服务器的消息,必须一起清掉,否则批量删除会"报删了却没删"
  selectedIds.set(new Set())
  detailMessageId.set(null)
}

function getRouteFromHash() {
  if (typeof window === 'undefined') return '/messages'

  const hash = window.location.hash || '#/messages'
  const path = hash.startsWith('#') ? hash.slice(1) : hash
  return path === '/topics' || path === '/clients' || path === '/messages' ? path : '/messages'
}

export const selectedIds = writable(new Set())
export const currentView = writable('messages')
export const currentRoute = writable(getRouteFromHash())

if (typeof window !== 'undefined') {
  window.addEventListener('hashchange', () => currentRoute.set(getRouteFromHash()))
}

function createDebouncedWritable(initial = '', delay = 200) {
  const store = writable(initial)
  let timer = null
  return {
    subscribe: store.subscribe,
    set(val) {
      clearTimeout(timer)
      timer = setTimeout(() => store.set(val), delay)
    },
    update(fn) {
      clearTimeout(timer)
      timer = setTimeout(() => store.update(fn), delay)
    },
    flush(val) { clearTimeout(timer); store.set(val) },
  }
}
export const searchQuery = createDebouncedWritable('', 200)
export const currentFilter = writable('all')
export const connectionStatus = writable('disconnected')
export const authenticated = writable(false)
export const mqttClient = writable(null)
export const detailMessageId = writable(null)
export const sendPanelOpen = writable(false)
export const settingsPanelOpen = writable(false)

/** 发消息草稿:SendPanel 折叠/切路由时保留未发送内容(组件本地状态销毁时由它兜底) */
export const sendDraft = writable({ title: '', content: '', topic: '', priority: 'normal' })

/** 未读总数(角标用) */
export const unreadCount = derived(messages, (list) => list.filter((m) => m.unread).length)

/** 全部标为已读:已读条目保留原引用,避免无意义重渲染 */
export function markAllRead() {
  messages.update((list) => {
    if (!list.some((m) => m.unread)) return list
    return list.map((m) => (m.unread ? { ...m, unread: false } : m))
  })
}

export const filteredMessages = derived(
  [messages, searchQuery, currentFilter],
  ([$messages, $searchQuery, $currentFilter]) => {
    let result = $messages
    if ($searchQuery.trim()) {
      const q = $searchQuery.trim().toLowerCase()
      result = result.filter(m =>
        m.title?.toLowerCase().includes(q) ||
        m.content?.toLowerCase().includes(q) ||
        m.topic?.toLowerCase().includes(q) ||
        m.client?.toLowerCase().includes(q)
      )
    }
    if ($currentFilter === 'unread') result = result.filter(m => m.unread)
    else if ($currentFilter === 'today') result = result.filter(m => m.timestamp && new Date(m.timestamp).toDateString() === new Date().toDateString())
    else if ($currentFilter !== 'all') result = result.filter(m => m.cat === $currentFilter)
    // 按时间降序排列（最新在前）
    result = [...result].sort((a, b) => new Date(b.timestamp) - new Date(a.timestamp))
    return result
  }
)
