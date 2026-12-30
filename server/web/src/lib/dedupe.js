/**
 * 消息去重判定的唯一权威(实时链 / 历史轮询 / 手动刷新共用)。
 *
 * 为什么需要:内核协议把服务端注入的**数字** id 归一成**字符串**
 * (core/notice-protocol/src/model.rs 的 `pub id: Option<String>` + deserialize_id),
 * 而 /messages 历史份的 id 是**数字**(server/store/store.go 的 Message.ID uint64)。
 * 只按原始 id 比就永不相等 → 同一条消息出现两行(实测 T+45s 由轮询插入第二份)。
 *
 * 但 id 并非总是权威:非 JSON 载荷不会被注入 id(server/broker/payload.go 的
 * InjectStoreIDIntoPayload 原样返回),此时实时份只能自造 id(mqtt.js 用 crypto.randomUUID())。
 * 因此:**只有服务端形态的 id(十进制数字串)才权威**;其余一律退回
 * 「topic|title|content 指纹 + 时间窗」——与 client/AGENTS.md §11 的护栏一致。
 *
 * ⚠ 即便两侧都是服务端 id,相等也不足以判同一条:broker 重建/清库后服务端 id
 * 会从头编号,新消息可能撞上旧消息的 id。此时必须再比内容指纹——**同 id 且
 * 同指纹**才判同一条(对齐 Android `NoticeRepository.kt` 的 D1 口径:
 * `fingerprint(topic, content)`,不含 title);同 id 不同指纹一律视为不同条,
 * 避免静默丢弃 broker 重置后的新消息。
 */
export const DEDUPE_WINDOW_MS = 5000

const norm = (s) => (s == null ? '' : String(s).trim())
/** 服务端 id 由 uint64 序列化而来,归一后必为十进制数字串;UUID/空串都不是 */
const isServerId = (v) => v != null && /^\d+$/.test(String(v))

/**
 * 内容指纹:与 Android `NoticeRepository.fingerprint(topic, content)` 同口径
 * (`"$topic|$content"`,归一化后拼接;刻意不含 title/timestamp)。
 */
export function fingerprint(m) {
  return `${norm(m?.topic)}|${norm(m?.content)}`
}

export function sameMessage(a, b, windowMs = DEDUPE_WINDOW_MS) {
  if (a == null || b == null) return false

  // 1) 两侧都是服务端 id:同 id 且同内容指纹才是同一条(不看时间窗);
  //    同 id 不同指纹(broker 清库后 id 回退撞号)是不同条,绝不误并
  if (isServerId(a.id) && isServerId(b.id)) {
    return String(a.id) === String(b.id) && fingerprint(a) === fingerprint(b)
  }

  // 2) 其余情况:内容指纹 + 时间窗
  if (norm(a.topic) !== norm(b.topic)) return false
  if (norm(a.title) !== norm(b.title)) return false
  if (norm(a.content) !== norm(b.content)) return false
  const ta = new Date(a.timestamp).getTime()
  const tb = new Date(b.timestamp).getTime()
  // 任一侧时间戳无法解析:无窗可比,指纹已一致 → 保守判同一条(朝去重方向收敛)
  if (!Number.isFinite(ta) || !Number.isFinite(tb)) return true
  return Math.abs(ta - tb) <= windowMs
}
