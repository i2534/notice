import { describe, it, expect, vi } from 'vitest'

// —— mock generated/mqtt-wasm(单一 WASM 产物,协议函数亦在内):仅测 ensureMqttWasm 的惰性单例与降级闩锁,不加载真 wasm ——
// 注意:browser 模式下 vi.resetModules() 不重建模块实例,ensureMqttWasm 的模块级
// 闩锁(wasmReady/initFailed)会跨用例残留;故用固定字面量 query 强制两个独立实例:
// '?st=wasm'(就绪闩锁)与 '?st=fail'(降级闩锁),各自在文件内保持缓存一致。
const { initMock } = vi.hoisted(() => ({ initMock: vi.fn() }))

vi.mock('../../generated/mqtt-wasm/index.js', () => ({
  default: initMock,
  WasmMqttClient: class WasmMqttClientMock {},
  decodePayloadJson: vi.fn(),
  encodeContentJson: vi.fn(),
  defaultMinChars: vi.fn(() => 256),
  isValidPublishTopic: vi.fn(() => true),
}))

vi.mock('../../generated/mqtt-wasm/index_bg.wasm?url', () => ({
  default: 'mqtt-wasm-mock.wasm',
}))

describe('ensureMqttWasm（mqtt-wasm.js）', () => {
  it('init 成功:返回 true,显式传 wasm URL({ module_or_path }),幂等不重复 init', async () => {
    initMock.mockReset()
    initMock.mockResolvedValue(undefined)
    const m = await import('./mqtt-wasm.js?st=wasm')
    expect(await m.ensureMqttWasm()).toBe(true)
    expect(initMock).toHaveBeenCalledTimes(1)
    // gen-wasm.sh 用 --omit-default-module-path,必须显式传 wasm URL
    expect(initMock.mock.calls[0][0]).toEqual({ module_or_path: expect.any(String) })
    // 幂等:已就绪后不再 init
    expect(await m.ensureMqttWasm()).toBe(true)
    expect(initMock).toHaveBeenCalledTimes(1)
    expect(typeof m.WasmMqttClient).toBe('function')
  })

  it('init 失败:console.warn + 返回 false 且闩锁(不再重试 init)', async () => {
    initMock.mockReset()
    initMock.mockRejectedValue(new Error('wasm load failed'))
    const m = await import('./mqtt-wasm.js?st=fail')
    const warnSpy = vi.spyOn(console, 'warn').mockImplementation(() => {})
    try {
      expect(await m.ensureMqttWasm()).toBe(false)
      expect(warnSpy).toHaveBeenCalled()
      // 闩锁:initFailed 后第二次调用直接返回 false,不再尝试 init
      expect(await m.ensureMqttWasm()).toBe(false)
      expect(initMock).toHaveBeenCalledTimes(1)
    } finally {
      warnSpy.mockRestore()
    }
  })
})