#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

# ── 单一 WASM 产物：notice-mqtt（Batch 2 已将协议函数合并进本 crate，
#    decodePayloadJson / encodeContentJson / defaultMinChars /
#    isValidPublishTopic 与 WasmMqttClient 同在 core/notice-mqtt/src/wasm.rs）──
# 不设置 CARGO_TARGET_DIR：使用 workspace 默认 target 目录 ../../core/target，
# 避免在 generated/ 内囤积数百 MB 的中间产物；同时清理历史遗留的双产物缓存目录。
rm -rf generated/protocol-wasm generated/protocol-wasm-target generated/mqtt-wasm-target generated/mqtt-wasm

cargo build --manifest-path ../../core/notice-mqtt/Cargo.toml --release \
  --target wasm32-unknown-unknown --no-default-features --features backend-rustmqtt
WASM_MQTT="$PWD/../../core/target/wasm32-unknown-unknown/release/notice_mqtt.wasm"
[ -f "$WASM_MQTT" ] || { echo "missing $WASM_MQTT"; exit 1; }
wasm-bindgen --target web --omit-default-module-path --out-name index \
  --out-dir generated/mqtt-wasm "$WASM_MQTT"
echo "gen-wasm done"
