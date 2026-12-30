// M4-3:MQTT 连接层经 wasm(WasmMqttClient,notice-mqtt wasm 薄门面);wasm 未就绪时降级用 mqtt.js 的 JS 实现。
// 单一 WASM 产物:本模块与 wasm.js 共享同一份 generated/mqtt-wasm/index.js,
// 且 init 唯一归本模块的 ensureMqttWasm 惰性单例负责(不在模块顶层 await init,
// 避免拖慢首屏;也让降级判定(ensureMqttWasm 返回 false)简单可控)。
// wasm.js 不再自行 init,仅通过 ensureMqttWasm 复用同一份初始化,避免同一 .wasm 被 init() 两次。
import init, { WasmMqttClient } from '../../generated/mqtt-wasm/index.js'
import wasmUrl from '../../generated/mqtt-wasm/index_bg.wasm?url'

let wasmReady = false
let initFailed = false
let initPromise = null

/**
 * 确保 mqtt wasm 已初始化(惰性、幂等、失败即闩锁)。
 * @returns {Promise<boolean>} true → wasm 可用;false → 加载/init 失败,调用方应走 JS 降级
 */
export async function ensureMqttWasm() {
  if (wasmReady) return true
  if (initFailed) return false
  if (!initPromise) {
    initPromise = (async () => {
      try {
        // gen-wasm.sh 用 --omit-default-module-path,必须显式传 wasm URL,否则会尝试按默认路径 fetch
        await init({ module_or_path: wasmUrl })
        wasmReady = true
      } catch (e) {
        console.warn('[mqtt-wasm] init failed, fallback to JS mqtt:', e)
        initFailed = true
      }
    })()
  }
  await initPromise
  return wasmReady
}

export { WasmMqttClient }
