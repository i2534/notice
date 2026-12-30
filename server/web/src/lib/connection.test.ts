import { describe, it, expect } from 'vitest'
import { connectionBannerText, mergeConnectionSettings, OFFLINE_BANNER_TEXT } from './connection.js'

describe('F2 未连接提示(数据来源标注)', () => {
  it('未连接/连接中/出错都给出"历史/缓存,非实时"提示', () => {
    for (const s of ['disconnected', 'connecting', 'error']) {
      expect(connectionBannerText(s)).toBe(OFFLINE_BANNER_TEXT)
    }
    expect(OFFLINE_BANNER_TEXT).toContain('历史/缓存')
    expect(OFFLINE_BANNER_TEXT).toContain('非实时')
  })

  it('已连接时不提示', () => {
    expect(connectionBannerText('connected')).toBeNull()
  })
})

describe('mergeConnectionSettings(保存时只提交连接字段)', () => {
  it('不回滚面板打开之后改过的 theme/maxMessages', () => {
    // 面板打开时的草稿快照
    const draft = { broker: 'wss://b.example:7777/', topic: 'notice/#', token: 't2', theme: 'dark', maxMessages: 200 }
    // 打开面板后用户把主题改成 light、缓存上限改成 500(即时生效 → 已写进全局 settings)
    const current = { broker: 'wss://a.example:7777/', topic: 'notice/#', token: 't1', theme: 'light', maxMessages: 500 }
    const merged = mergeConnectionSettings(current, draft)
    expect(merged.theme).toBe('light')        // 关键:不得被 draft 的旧值回滚
    expect(merged.maxMessages).toBe(500)
    expect(merged.broker).toBe('wss://b.example:7777/')   // 连接三字段取自草稿
    expect(merged.topic).toBe('notice/#')
    expect(merged.token).toBe('t2')
  })

  it('保留 settings 里其它未涉及的键', () => {
    const merged = mergeConnectionSettings({ broker: 'a', topic: 't', token: 'k', theme: 'dark', maxMessages: 200, extra: 1 }, { broker: 'b', topic: 't2', token: 'k2' })
    expect(merged.extra).toBe(1)
    expect(merged.maxMessages).toBe(200)
  })
})
