// M4-3:MQTT 连接优先走 wasm(WasmMqttClient);wasm 未就绪/init 失败/brokerUrl 解析失败时
// 回退本文件的 JS 实现(原 mqtt.js 逻辑保留,仅抽成 connectViaJs)。协议解码沿用
// wasm.js 的 decodeNoticeMqttPayloadIfEncoded / normalizeMessagePayload,不重复实现。
import { get } from 'svelte/store'
import { messages, connectionStatus, mqttClient, settings, setActiveCacheKey } from './store.js'
import { normalizeMessagePayload, decodeNoticeMqttPayloadIfEncoded } from './wasm.js'
import { topicForPublish, normalizeAndCategorize } from './utils.js'
import { sameMessage } from './dedupe.js'
import { ensureMqttWasm, WasmMqttClient } from './mqtt-wasm.js'

/** @type {import('mqtt').MqttClient | null} JS 降级客户端 */
let client = null
/** @type {import('../../generated/mqtt-wasm/index.js').WasmMqttClient | null} wasm 客户端 */
let wasmClient = null
// 连接代际:每次 connect/disconnect 递增;异步路径(wasm init/connect、JS 事件)据此
// 判定连接已过期,避免旧连接的迟到回调覆盖新连接的状态/消息。
let connectSeq = 0

/**
 * 对外签名不变:connect(brokerUrl, topic, token)。
 * 优先 wasm:init 就绪且 brokerUrl 可解析 → WasmMqttClient;否则 console.warn + 回退 JS。
 */
export function connect(brokerUrl, topic, token) {
  const seq = ++connectSeq
  teardown()
  // F1:缓存跟随本次**活动连接**(而非设置面板里正在编辑的值)—— 换服务器即刻切到该服务器自己的缓存
  setActiveCacheKey(brokerUrl, token)
  connectionStatus.set('connecting')

  ensureMqttWasm().then(ready => {
    if (seq !== connectSeq) return
    if (ready) connectViaWasm(seq, brokerUrl, topic, token)
    else connectViaJs(seq, brokerUrl, topic, token)
  })
}

/**
 * wasm 路径:brokerUrl → host/port(用 new URL 解析;解析失败视为 wasm 不可用,回退 JS)。
 * set_listener 两个回调均必传(契约钉死);on_state 按 mapWasmState 显式映射进 store。
 */
function connectViaWasm(seq, brokerUrl, topic, token) {
  if (seq !== connectSeq) return
  let host
  let port
  try {
    const url = new URL(brokerUrl)
    // 语义校验:wasm 只按页面协议走 ws/wss,且 host 必须非空;new URL 对无 scheme 的
    // 'localhost:9092'(解析成 scheme=localhost:,hostname 空)与 'mqtt://host:1883' 都不抛错,
    // 直接透传会静默连错地址 → 不满足条件视为 wasm 不可用,回退 JS(由 mqtt 库自行解析)。
    if ((url.protocol !== 'ws:' && url.protocol !== 'wss:') || !url.hostname) {
      console.warn('[mqtt] brokerUrl 需为 ws:// 或 wss:// 且 host 非空,回退 JS mqtt:', brokerUrl)
      connectViaJs(seq, brokerUrl, topic, token)
      return
    }
    // 语义校验(续):wasm 侧 connect_ws 硬编码连接根路径 '/',带路径的 brokerUrl
    // (如 wss://host/mqtt)会静默连错端点 → 不满足条件视为 wasm 不可用,回退 JS。
    if (url.pathname && url.pathname !== '/') {
      console.warn('[mqtt] brokerUrl 带路径(wasm 仅支持根路径 /),回退 JS mqtt:', brokerUrl)
      connectViaJs(seq, brokerUrl, topic, token)
      return
    }
    host = url.hostname
    port = url.port ? Number(url.port) : (url.protocol === 'wss:' ? 443 : 80)
  } catch (e) {
    console.warn('[mqtt] brokerUrl 解析失败,回退 JS mqtt:', e)
    connectViaJs(seq, brokerUrl, topic, token)
    return
  }
  if (seq !== connectSeq) return

  wasmClient = new WasmMqttClient(host, port, token, topic, 'web-')
  mqttClient.set(wasmClient)
  // M4-5:M4-4 E2E 探针仅限 dev 模式暴露(playwright 跑 npm run dev 需要);
  // 生产构建经 import.meta.env.DEV 剔除,避免全局探针污染线上页面。
  if (import.meta.env.DEV) window.__noticeMqttBackend = 'wasm'
  // 回调需轻量(仅投递/入队,不得阻塞);消息走 handleIncomingMessage 同一归一链路
  wasmClient.set_listener(
    (rawTopic, messageJson) => { if (seq === connectSeq) handleIncomingMessage(rawTopic, messageJson) },
    (state) => { if (seq === connectSeq) connectionStatus.set(mapWasmState(state)) },
  )
  // connect() 契约:ConnAck + SubAck 均确认后 resolve true;false = 失败/超时
  wasmClient.connect().then(ok => {
    if (seq !== connectSeq) return
    if (ok) connectionStatus.set('connected')
    else {
      console.warn('[mqtt] wasm connect 失败(连接或订阅契约未确认),等待自动重连')
      connectionStatus.set('error')
    }
  })
}

/**
 * JS 降级:原 mqtt.js 实现(保留,勿删)。
 * mqtt 降级库只在真正走 JS 路径时按需动态加载:让 Rollup/Vite 将其拆为独立 async
 * chunk,WASM 路径首屏不下载 mqtt。
 */
async function connectViaJs(seq, brokerUrl, topic, token) {
  if (seq !== connectSeq) return
  let mqtt
  try {
    ({ default: mqtt } = await import('mqtt'))
  } catch (e) {
    if (seq !== connectSeq) return
    console.warn('[mqtt] mqtt 降级库加载失败:', e)
    connectionStatus.set('error')
    return
  }
  if (seq !== connectSeq) return
  const clientId = 'web-' + Math.random().toString(16).slice(2, 10)
  const c = mqtt.connect(brokerUrl, {
    clientId,
    username: token,
    password: token,
    reconnectPeriod: 3000,
    clean: true,
  })
  client = c
  mqttClient.set(c)
  // M4-5:M4-4 E2E 探针仅限 dev 模式暴露(与 wasm 路径一致);生产构建剔除
  if (import.meta.env.DEV) window.__noticeMqttBackend = 'js'

  c.on('connect', () => {
    if (seq !== connectSeq) return
    connectionStatus.set('connected')
    c.subscribe(topic, (err) => {
      if (seq !== connectSeq) return  // 订阅回调可能迟到,旧代际不得写状态
      if (err) {
        console.error('[mqtt] 订阅失败，请检查主题配置:', err.message)
        connectionStatus.set('error')
      }
    })
  })

  c.on('message', (rawTopic, payload) => { if (seq === connectSeq) handleIncomingMessage(rawTopic, payload) })

  c.on('reconnect', () => { if (seq === connectSeq) connectionStatus.set('connecting') })

  c.on('error', (err) => {
    if (seq !== connectSeq) return  // 旧代际 teardown(end(true)) 的迟到 error 不得覆盖新连接状态
    const m = (err.message || '').toLowerCase()
    if (m.includes('not authorized') || m.includes('bad user') || m.includes('auth')) {
      connectionStatus.set('disconnected')
    } else {
      console.warn('[mqtt] error:', err.message)
    }
  })

  c.on('close', () => { if (seq === connectSeq) connectionStatus.set('disconnected') })
}

/**
 * wasm on_state → store connectionStatus 显式映射(勿把 wasm 字符串直灌 store)。
 *   'connected'        → 'connected'     已连接
 *   'connecting'       → 'connecting'    连接中
 *   'reconnecting:<n>' → 'connecting'    重连中(UI 无重连态,归并到连接中)
 *   'disconnected'     → 'disconnected'  离线(复用现有断连语义,Sidebar 显示"离线")
 *   (其他未知值)        → 'disconnected'  保守处理 + console.warn
 * @param {string} state
 * @returns {'connected'|'connecting'|'disconnected'}
 */
function mapWasmState(state) {
  if (state === 'connected') return 'connected'
  if (state === 'connecting' || state.startsWith('reconnecting:')) return 'connecting'
  if (state === 'disconnected') return 'disconnected'
  console.warn('[mqtt] 未知 wasm 状态,按离线处理:', state)
  return 'disconnected'
}

/**
 * 收包统一处理:JS 事件('message')与 wasm 回调(on_message)共用同一归一/去重/通知链路。
 * payload 可为 Buffer(mqtt.js)或 JSON 字符串(wasm on_message 的 messageJson)。
 * @param {string} rawTopic
 * @param {Buffer | string} payload
 */
async function handleIncomingMessage(rawTopic, payload) {
  const normTopic = topicForPublish(rawTopic)
  const text = typeof payload === 'string' ? payload : payload.toString()
  let msg
  try { msg = JSON.parse(text) }
  catch { msg = { content: text } }

  if (msg.content === '__auth_check__') return
  const serverId = msg.id
  msg = await decodeNoticeMqttPayloadIfEncoded(msg)      // wasm 时原样返回
  msg = await normalizeMessagePayload(msg)               // wasm/JS 归一

  const newMsg = await normalizeAndCategorize({
    id: serverId != null && serverId !== '' ? serverId : (msg.id != null && msg.id !== '' ? msg.id : crypto.randomUUID()),
    topic: normTopic,
    title: msg.title,
    content: (msg.content ?? '').toString().trim(),
    timestamp: msg.timestamp,
    client: msg.client,
    extra: msg.extra,
    unread: true,
  })

  messages.update(list => {
    // 与历史链同一口径(见 lib/dedupe.js)
    if (list.some((m) => sameMessage(m, newMsg))) return list
    // Desktop notification
    if ('Notification' in window && Notification.permission === 'granted') {
      try { new Notification(newMsg.title, { body: newMsg.content }) } catch (e) { /* ignore */ }
    }
    const max = get(settings).maxMessages || 200
    // messages 规范顺序为最新在前(index 0):新消息前插,截断尾部最旧消息
    return [newMsg, ...list].slice(0, max)
  })
}

/** 断开当前连接(JS 或 wasm);幂等。 */
function teardown() {
  if (client) { client.end(true); client = null }
  if (wasmClient) { void wasmClient.disconnect(); wasmClient = null }
}

export function disconnect() {
  connectSeq++
  teardown()
  connectionStatus.set('disconnected')
  mqttClient.set(null)
}

// Request notification permission on load
if ('Notification' in window && Notification.permission === 'default') {
  Notification.requestPermission()
}
