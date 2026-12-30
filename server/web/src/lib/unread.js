// 已读边界:把"服务端来源的消息算不算未读"从硬编码 unread:false 改成
// "比已读边界更新的算未读"。边界按 broker+token 隔离(与消息缓存同一指纹)。
//
// 边界用**服务端时间戳**表示,不与客户端墙钟比较(两端时钟不一致也不会判反):
//   · 升级首开(有缓存无边界) → 用缓存里最新一条的 ts 建边界,
//     这样"上次看到之后到达的离线消息"仍判未读;
//   · 全新浏览器(无缓存) → 返回 null,首屏 history 一律已读,
//     再由 commitReadCursor() 用 history 里最新一条建边界;
//   · 首屏 history 为空 → commit 落 0,之后任何消息都算未读;
//   · 实时 MQTT 收包恒未读(见 lib/mqtt.js handleIncomingMessage),不受边界影响;
//   · 每次消费都按当前 settings 解析边界 → 换服务器/换 token 立刻跟随,不留旧值。
import { get } from 'svelte/store'
import { settings, connectionFingerprint, cacheKeyFor, loadCachedMessages } from './store.js'

const READ_CURSOR_PREFIX = 'noticeReadCursor'

function storage() {
  return typeof localStorage === 'undefined' ? null : localStorage
}

/** 取一批时间戳里最大的毫秒值;全非法/为空时返回 null */
function maxTimestamp(timestamps) {
  let max = null
  for (const ts of timestamps || []) {
    const t = new Date(ts).getTime()
    if (Number.isFinite(t) && (max == null || t > max)) max = t
  }
  return max
}

/** @param {{broker?: string, token?: string}} [s] */
export function readCursorKey(s = get(settings)) {
  return READ_CURSOR_PREFIX + ':' + connectionFingerprint(s)
}

/** @param {{broker?: string, token?: string}} [s] @returns {number | null} */
export function loadReadCursor(s = get(settings)) {
  const ls = storage()
  if (!ls) return null
  try {
    const raw = ls.getItem(readCursorKey(s))
    if (raw == null || raw === '') return null
    const n = Number(raw)
    return Number.isFinite(n) ? n : null
  } catch { return null }
}

/** @param {number} ms @param {{broker?: string, token?: string}} [s] */
export function saveReadCursor(ms, s = get(settings)) {
  const ls = storage()
  if (!ls) return
  try { ls.setItem(readCursorKey(s), String(ms)) } catch { /* 配额/隐私模式:忽略,退化为无边界 */ }
}

/**
 * 服务端来源消息的未读判定。边界为 null(尚未建立)表示首次运行 → 一律已读。
 * @param {unknown} timestamp @param {number | null} cursorMs
 */
export function isUnreadSince(timestamp, cursorMs) {
  if (cursorMs == null) return false
  const t = new Date(/** @type {string} */ (timestamp)).getTime()
  return Number.isFinite(t) && t > cursorMs
}

/**
 * 取当前连接的已读边界。无边界但本地有消息缓存时,用缓存里最新一条的 ts 建边界
 * (老用户升级的首开场景);完全没有缓存时返回 null,由首屏 history 落地时 commit。
 * @param {{broker?: string, token?: string}} [s]
 */
export function resolveReadCursor(s = get(settings)) {
  const stored = loadReadCursor(s)
  if (stored != null) return stored
  const newest = maxTimestamp(loadCachedMessages(cacheKeyFor(s)).map((m) => m.timestamp))
  if (newest == null) return null
  saveReadCursor(newest, s)
  return newest
}

/**
 * 首屏/手动刷新落地后推进边界:取"已经见过的最大服务端时间戳"。
 * history 为空时落 0(而不是 now):之后到达的任何消息都算未读。
 * @param {unknown[]} timestamps @param {{broker?: string, token?: string}} [s]
 */
export function commitReadCursor(timestamps, s = get(settings)) {
  const stored = loadReadCursor(s)
  const next = Math.max(stored ?? 0, maxTimestamp(timestamps) ?? 0)
  saveReadCursor(next, s)
  return next
}
