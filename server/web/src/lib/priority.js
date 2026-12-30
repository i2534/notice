// 消息优先级展示判定 —— 与 Android `data/Priority.kt` 的别名口径 100% 对齐:
//   归一 = `trim().lowercase()`;important/重要/high → important;
//   urgent/紧急/加急 → urgent(Android ALIASES 用「加急」,任务口径用「紧急」,两者都认)。
// Web 只展示重要/紧急:parsePriority 仅对这两档返回主值,
// normal/常规、缺键/空值、契约外值一律返回 null(对齐 Android `priorityOf`
// 对 Known 之外的 Absent/Unknown 都返回 null 的展示语义)。
export function parsePriority(extra) {
  if (!extra || typeof extra !== 'object' || Array.isArray(extra)) return null
  const raw = extra.priority
  if (typeof raw !== 'string') return null
  const normalized = raw.trim().toLowerCase()
  if (!normalized) return null
  if (normalized === 'important' || normalized === '重要' || normalized === 'high') return 'important'
  if (normalized === 'urgent' || normalized === '紧急' || normalized === '加急') return 'urgent'
  return null
}
