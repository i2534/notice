/**
 * F2:未连接时的"数据来源"提示。
 *
 * 背景:消息列表由三条**互相独立**的链供数 —— ① localStorage 缓存 ② 服务端 HTTP 历史 ③ MQTT 实时。
 * 只要 token 有效,①② 就能显示消息,因此"能看到消息"并不代表已连接;必须在界面上显式标注,
 * 否则用户会把历史/缓存误读为实时。
 *
 * 纯函数(视图层只负责渲染),便于单测覆盖。
 */
export const OFFLINE_BANNER_TEXT = '未连接 MQTT · 当前列表为历史/缓存数据,非实时'

/**
 * @param {string} status store.connectionStatus 的值('connected' | 'connecting' | 'disconnected' | 'error' | ...)
 * @returns {string|null} 需要展示的提示文案;已连接返回 null(不渲染)
 */
export function connectionBannerText(status) {
  return status === 'connected' ? null : OFFLINE_BANNER_TEXT
}

/**
 * 把"设置面板草稿"里的**连接三字段**合并进当前设置。
 *
 * 不能写成 `settings.set({ ...draft })`:draft 是面板打开时的快照,里面还带着**旧的**
 * theme/maxMessages —— 用户在面板里改了主题(即时生效)之后点「保存并重连」,整份覆盖会把
 * 主题回滚成旧值,于是"界面是 light、持久化是 dark"。只提交连接字段即可避免。
 *
 * @param {object} current 当前全局 settings
 * @param {{broker?: string, topic?: string, token?: string}} draft 面板草稿
 */
export function mergeConnectionSettings(current, draft) {
  return { ...current, broker: draft.broker, topic: draft.topic, token: draft.token }
}
