import { describe, it, expect, vi, beforeEach } from 'vitest'
import { get } from 'svelte/store'

// —— mqtt.js 两态(mqtt-wasm 就绪 / 降级 JS)集成用例:mock mqtt 库、store、wasm.js、mqtt-wasm.js ——
const {
  mqttConnectMock,
  ensureMqttWasmMock,
  WasmMqttClientMock,
  wasmConnectResult,
  decodeMock,
  normalizeMock,
  topicForPublishMock,
  normalizeAndCategorizeMock,
  setActiveCacheKeyMock,
} = vi.hoisted(() => {
  // 简易事件发射器,模拟 mqtt.js 库的 client
  class FakeMqttClient {
    constructor() {
      this.handlers = {}
      this.end = vi.fn()
      this.subscribe = vi.fn((_topic, cb) => cb && cb(null))
    }
    on(ev, cb) { (this.handlers[ev] ||= []).push(cb); return this }
    emit(ev, ...args) { (this.handlers[ev] || []).forEach(cb => cb(...args)) }
  }
  // WasmMqttClient mock:记录构造参数,set_listener 存下回调供用例驱动
  class FakeWasmClient {
    static instances = []
    constructor(...args) { this.args = args; this.onMessage = null; this.onState = null; FakeWasmClient.instances.push(this) }
    connect = vi.fn(() => Promise.resolve(wasmConnectResult.value))
    disconnect = vi.fn(() => Promise.resolve(true))
    set_listener = vi.fn((onMsg, onState) => { this.onMessage = onMsg; this.onState = onState })
    publish = vi.fn(() => Promise.resolve(true))
    state = vi.fn(() => 'connected')
    session_resumed = vi.fn(() => false)
  }
  const wasmConnectResult = { value: true }
  return {
    mqttConnectMock: vi.fn(() => new FakeMqttClient()),
    ensureMqttWasmMock: vi.fn(),
    WasmMqttClientMock: FakeWasmClient,
    wasmConnectResult,
    decodeMock: vi.fn(async m => m),
    normalizeMock: vi.fn(async m => m),
    topicForPublishMock: vi.fn(t => t),
    setActiveCacheKeyMock: vi.fn(),
    normalizeAndCategorizeMock: vi.fn(async m => ({ ...m, cat: 'system' })),
  }
})

vi.mock('mqtt', () => ({ default: { connect: mqttConnectMock } }))

// store 用真实 svelte writable(get/set/update 语义完整),避免 mock 缺 subscribe 回调导致 get() 异常
vi.mock('./store.js', async () => {
  const { writable } = await import('svelte/store')
  return {
    messages: writable([]),
    connectionStatus: writable('disconnected'),
    mqttClient: writable(null),
    setActiveCacheKey: setActiveCacheKeyMock,
    settings: writable({ broker: 'ws://localhost:9092', topic: 'notice/#', token: '', maxMessages: 200 }),
  }
})

vi.mock('./wasm.js', () => ({
  normalizeMessagePayload: normalizeMock,
  decodeNoticeMqttPayloadIfEncoded: decodeMock,
}))

vi.mock('./utils.js', () => ({
  topicForPublish: topicForPublishMock,
  normalizeAndCategorize: normalizeAndCategorizeMock,
}))

vi.mock('./mqtt-wasm.js', () => ({
  ensureMqttWasm: ensureMqttWasmMock,
  WasmMqttClient: WasmMqttClientMock,
}))

import { connect, disconnect } from './mqtt.js'
import { messages, connectionStatus, mqttClient } from './store.js'

beforeEach(() => {
  vi.clearAllMocks()
  WasmMqttClientMock.instances.length = 0
  wasmConnectResult.value = true
  ensureMqttWasmMock.mockReset()
  ensureMqttWasmMock.mockResolvedValue(true)
  messages.set([])
  connectionStatus.set('disconnected')
  mqttClient.set(null)
})

describe('connect（wasm 优先）', () => {
  it('wasm 就绪:brokerUrl→host/port 构造 WasmMqttClient,set_listener 双回调必传,connect 契约成功后 status=connected', async () => {
    connect('ws://localhost:9092/', 'notice/#', 'tok')
    await vi.waitFor(() => expect(WasmMqttClientMock.instances.length).toBe(1))
    const w = WasmMqttClientMock.instances[0]
    expect(w.args).toEqual(['localhost', 9092, 'tok', 'notice/#', 'web-'])
    expect(w.set_listener).toHaveBeenCalledTimes(1)
    // 契约钉死:两个回调均必传(不能是 null/undefined)
    const [onMsg, onState] = w.set_listener.mock.calls[0]
    expect(typeof onMsg).toBe('function')
    expect(typeof onState).toBe('function')
    await vi.waitFor(() => expect(w.connect).toHaveBeenCalled())
    await vi.waitFor(() => expect(get(connectionStatus)).toBe('connected'))
    expect(get(mqttClient)).toBe(w)
  })

  it('wasm 就绪但端口缺省:按 scheme 补默认端口(ws→80, wss→443)', async () => {
    connect('wss://broker.example/', 'notice/#', 'tok')
    await vi.waitFor(() => expect(WasmMqttClientMock.instances.length).toBe(1))
    expect(WasmMqttClientMock.instances[0].args[1]).toBe(443)
  })

  it('on_state 显式映射:connected→connected, connecting/reconnecting:*→connecting, disconnected→disconnected', async () => {
    connect('ws://h:9092', 'notice/#', 'tok')
    await vi.waitFor(() => expect(WasmMqttClientMock.instances.length).toBe(1))
    const { onState } = WasmMqttClientMock.instances[0]
    onState('connected'); expect(get(connectionStatus)).toBe('connected')
    onState('connecting'); expect(get(connectionStatus)).toBe('connecting')
    onState('reconnecting:3'); expect(get(connectionStatus)).toBe('connecting')
    onState('disconnected'); expect(get(connectionStatus)).toBe('disconnected')
  })

  it('on_message(messageJson 字符串)走同一归一链路进 messages store', async () => {
    connect('ws://h:9092', 'notice/#', 'tok')
    await vi.waitFor(() => expect(WasmMqttClientMock.instances.length).toBe(1))
    const { onMessage } = WasmMqttClientMock.instances[0]
    const ts = new Date().toISOString()
    onMessage('notice/a', JSON.stringify({ id: 7, title: 'T', content: 'C', timestamp: ts, client: 'web' }))
    await vi.waitFor(() => expect(get(messages).length).toBe(1))
    expect(get(messages)[0]).toMatchObject({ id: 7, title: 'T', content: 'C', timestamp: ts, client: 'web', topic: 'notice/a', cat: 'system' })
    expect(topicForPublishMock).toHaveBeenCalledWith('notice/a')
  })

  it('wasm connect 契约失败(返回 false):status=error', async () => {
    wasmConnectResult.value = false
    connect('ws://h:9092', 'notice/#', 'tok')
    await vi.waitFor(() => expect(get(connectionStatus)).toBe('error'))
  })
})

describe('实时链去重（复用 dedupe.sameMessage）', () => {
  it('历史份(数字 id)已在列表、随后到达的无服务端 id 实时份(UUID)不得再入一条', async () => {
    const ts = new Date().toISOString()
    messages.set([{ id: 15, topic: 'notice', title: 'T', content: 'C', timestamp: ts, unread: false }])
    connect('ws://h:9092', 'notice/#', 'tok')
    await vi.waitFor(() => expect(WasmMqttClientMock.instances.length).toBe(1))
    const { onMessage } = WasmMqttClientMock.instances[0]
    // 非 JSON 载荷不会被服务端注入 id → wasm 门面回传的 JSON 无 id → mqtt.js 自造 UUID
    onMessage('notice', JSON.stringify({ title: 'T', content: 'C', timestamp: ts, client: 'plain' }))
    await new Promise((r) => setTimeout(r, 50))
    expect(get(messages)).toHaveLength(1)
  })

  it('列表里已有服务端数字 id 的同一条(实时份字符串 id) → 也不得再入一条', async () => {
    const ts = new Date().toISOString()
    messages.set([{ id: 15, topic: 'notice', title: 'T', content: 'C', timestamp: ts, unread: false }])
    connect('ws://h:9092', 'notice/#', 'tok')
    await vi.waitFor(() => expect(WasmMqttClientMock.instances.length).toBe(1))
    const { onMessage } = WasmMqttClientMock.instances[0]
    onMessage('notice', JSON.stringify({ id: '15', title: 'T', content: 'C', timestamp: ts, client: 'cli' }))
    await new Promise((r) => setTimeout(r, 50))
    expect(get(messages)).toHaveLength(1)
  })

  it('时间窗端点(实时链走 sameMessage):列表已有非权威 id 消息,实时份时间戳恰差 5000ms → 仍只 1 条', async () => {
    const t0 = new Date('2026-09-22T14:50:17.578Z').getTime()
    messages.set([{ id: 'uuid-seed', topic: 'notice', title: 'T', content: 'C', timestamp: new Date(t0).toISOString() }])
    connect('ws://h:9092', 'notice/#', 'tok')
    await vi.waitFor(() => expect(WasmMqttClientMock.instances.length).toBe(1))
    const { onMessage } = WasmMqttClientMock.instances[0]
    // 实时载荷无服务端 id → mqtt.js 自造 UUID;两侧都非权威 id → 走指纹 + 时间窗(<= 含端点)
    onMessage('notice', JSON.stringify({ title: 'T', content: 'C', timestamp: new Date(t0 + 5000).toISOString() }))
    await vi.waitFor(() => expect(get(messages)).toHaveLength(1))
  })
})

describe('满容量淘汰最旧（messages 最新在前）', () => {
  it('已有 max(200) 条降序消息时收到新消息:新消息保留在 index 0,淘汰最旧而非最新', async () => {
    const seed = Array.from({ length: 200 }, (_, i) => {
      const id = 200 - i // 200,199,...,1:最新在前
      return { id, topic: 'notice', title: 'T' + id, content: 'C' + id, timestamp: new Date(Date.now() - i * 1000).toISOString(), unread: false }
    })
    messages.set(seed)
    connect('ws://h:9092', 'notice/#', 'tok')
    await vi.waitFor(() => expect(WasmMqttClientMock.instances.length).toBe(1))
    const { onMessage } = WasmMqttClientMock.instances[0]
    onMessage('notice', JSON.stringify({ id: 999, title: 'NEW', content: 'newest', timestamp: new Date().toISOString(), client: 'web' }))
    await vi.waitFor(() => expect(get(messages)[0]?.id).toBe(999))
    const list = get(messages)
    expect(list).toHaveLength(200)
    expect(list[0].id).toBe(999)
    expect(list[1].id).toBe(200) // 原最新仍在其次
    expect(list[list.length - 1].id).toBe(2) // 最旧 id=1 被淘汰,次旧 id=2 保留
    expect(list.some(m => m.id === 1)).toBe(false)
  })
})

describe('connect（JS 降级）', () => {
  it('wasm 未就绪:回退原 mqtt.js 实现(connect 选项/事件链路与原来一致)', async () => {
    ensureMqttWasmMock.mockResolvedValue(false)
    connect('ws://localhost:9092', 'notice/#', 'tok')
    await vi.waitFor(() => expect(mqttConnectMock).toHaveBeenCalledTimes(1))
    expect(WasmMqttClientMock.instances.length).toBe(0)
    const [url, opts] = mqttConnectMock.mock.calls[0]
    expect(url).toBe('ws://localhost:9092')
    expect(opts).toMatchObject({ username: 'tok', password: 'tok', reconnectPeriod: 3000, clean: true })
    expect(opts.clientId).toMatch(/^web-/)
    const c = mqttConnectMock.mock.results[0].value
    c.emit('connect')
    expect(get(connectionStatus)).toBe('connected')
    expect(c.subscribe).toHaveBeenCalledWith('notice/#', expect.any(Function))
    // message 事件仍走 handleIncomingMessage 归一链路
    c.emit('message', 'notice/b', JSON.stringify({ id: 2, title: 'B', content: 'hi' }))
    await vi.waitFor(() => expect(get(messages).length).toBe(1))
    expect(get(messages)[0].id).toBe(2)
  })

  it('wasm 就绪但 brokerUrl 解析失败:视为 wasm 不可用,回退 JS mqtt', async () => {
    connect('not-a-valid-url', 'notice/#', 'tok')
    await vi.waitFor(() => expect(mqttConnectMock).toHaveBeenCalledTimes(1))
    expect(WasmMqttClientMock.instances.length).toBe(0)
  })

  it('wasm 就绪但 brokerUrl 为非 ws/wss 协议(mqtt://host:1883):语义校验不过,回退 JS mqtt', async () => {
    connect('mqtt://host:1883', 'notice/#', 'tok')
    await vi.waitFor(() => expect(mqttConnectMock).toHaveBeenCalledTimes(1))
    expect(WasmMqttClientMock.instances.length).toBe(0)
    expect(mqttConnectMock.mock.calls[0][0]).toBe('mqtt://host:1883')
  })

  it('wasm 就绪但 brokerUrl 无 scheme(localhost:9092):new URL 不抛错但 host 为空,回退 JS mqtt', async () => {
    connect('localhost:9092', 'notice/#', 'tok')
    await vi.waitFor(() => expect(mqttConnectMock).toHaveBeenCalledTimes(1))
    expect(WasmMqttClientMock.instances.length).toBe(0)
    expect(mqttConnectMock.mock.calls[0][0]).toBe('localhost:9092')
  })

  it('wasm 就绪但 brokerUrl host 为空(ws://):语义校验不过,回退 JS mqtt', async () => {
    connect('ws://', 'notice/#', 'tok')
    await vi.waitFor(() => expect(mqttConnectMock).toHaveBeenCalledTimes(1))
    expect(WasmMqttClientMock.instances.length).toBe(0)
  })

  it('wasm 就绪但 brokerUrl 带路径(wss://host:9092/mqtt):wasm 硬编码根路径 /,语义校验不过,回退 JS mqtt', async () => {
    connect('wss://host:9092/mqtt', 'notice/#', 'tok')
    await vi.waitFor(() => expect(mqttConnectMock).toHaveBeenCalledTimes(1))
    expect(WasmMqttClientMock.instances.length).toBe(0)
    expect(mqttConnectMock.mock.calls[0][0]).toBe('wss://host:9092/mqtt')
  })

  it('JS 降级:旧代际客户端的迟到 error/subscribe-error/message 回调不写状态', async () => {
    ensureMqttWasmMock.mockResolvedValue(false)
    connect('ws://a:9092', 'notice/#', 'tok')
    await vi.waitFor(() => expect(mqttConnectMock).toHaveBeenCalledTimes(1))
    const oldC = mqttConnectMock.mock.results[0].value
    // 捕获订阅回调,模拟其在 connect 事件之后才迟到触发
    let lateSubCb = null
    oldC.subscribe.mockImplementation((_t, cb) => { lateSubCb = cb })
    oldC.emit('connect')
    expect(get(connectionStatus)).toBe('connected')

    // 断开并重新连接(新代际),新客户端进入 connected
    disconnect()
    connect('ws://b:9093', 'notice/#', 'tok')
    await vi.waitFor(() => expect(mqttConnectMock).toHaveBeenCalledTimes(2))
    mqttConnectMock.mock.results[1].value.emit('connect')
    expect(get(connectionStatus)).toBe('connected')

    // 旧代际迟到的 error(含 auth 语义与普通错误):不得覆盖新连接状态
    oldC.emit('error', new Error('not authorized'))
    expect(get(connectionStatus)).toBe('connected')
    oldC.emit('error', new Error('connection refused'))
    expect(get(connectionStatus)).toBe('connected')
    // 旧代际迟到的订阅失败:不得写 error
    lateSubCb(new Error('subscribe denied'))
    expect(get(connectionStatus)).toBe('connected')
    // 旧代际迟到的 message:不得进 messages store(留出异步窗口再断言)
    oldC.emit('message', 'notice/stale', JSON.stringify({ id: 999, title: 'X', content: 'stale' }))
    await new Promise(r => setTimeout(r, 100))
    expect(get(messages).length).toBe(0)
  })
})

describe('disconnect', () => {
  it('断开 wasm 客户端并作废进行中连接(迟到的 on_state 不再覆盖状态)', async () => {
    connect('ws://h:9092', 'notice/#', 'tok')
    await vi.waitFor(() => expect(WasmMqttClientMock.instances.length).toBe(1))
    const w = WasmMqttClientMock.instances[0]
    disconnect()
    expect(w.disconnect).toHaveBeenCalled()
    expect(get(connectionStatus)).toBe('disconnected')
    expect(get(mqttClient)).toBe(null)
    // 迟到的状态回调:代际已过期,不得覆盖
    w.onState('connected')
    expect(get(connectionStatus)).toBe('disconnected')
  })
})

describe('connect 切换缓存归属(F1 回归)', () => {
  beforeEach(() => { vi.clearAllMocks() })

  it('connect() 用本次连接的 broker/token 切换缓存(缓存跟随活动连接,而非设置面板草稿)', () => {
    connect('wss://b.example:7777/', 'notice/#', 'tokB')
    expect(setActiveCacheKeyMock).toHaveBeenCalledWith('wss://b.example:7777/', 'tokB')
  })
})
