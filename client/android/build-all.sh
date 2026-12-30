#!/usr/bin/env bash
# build-all.sh — Android 本地一键构建链(主机内置 uniffi-bindgen 生成 bindings → 容器交叉编译 .so + gradle 打包)
#
# 用法:
#   bash client/android/build-all.sh                      # debug(默认)
#   BUILD_TYPE=release bash client/android/build-all.sh   # signed release(需 client/android/release.keystore + key)
#   NOTICE_TEST_TLS_ROOT=1 bash client/android/build-all.sh  # Task 16:离线 E2E(信任自签 CA)专用,禁止发布
#
# 流程(3 步):
#   ① 主机 cargo build: 构建 host cdylib(core/target/release/libnotice_ffi.so, 含 UniFFI 元数据)
#   ② 主机 uniffi-bindgen: 用 notice-ffi 内置的 uniffi-bindgen 读该 .so
#                        重新生成 Kotlin bindings 到 app/src/main/java/com/notice/android/ffi/notice_ffi.kt
#   ③ 容器 run-build.sh: docker 内 cargo-ndk 交叉编译 arm64-v8a .so → jniLibs,
#                        gradle assembleDebug/assembleRelease → APK(release 另做 apksigner 指纹校验)
#
# 产物:
#   client/android/app/build/outputs/apk/debug/app-debug.apk          (BUILD_TYPE=debug)
#   client/android/app/build/outputs/apk/release/app-release.apk      (BUILD_TYPE=release,已签名)
#
# 前置:
#   - 容器镜像 notice-android-rust-builder:latest 已构建(见 client/android/docker/Dockerfile)
#   - 主机能编译 core/notice-ffi(bindgen 二进制随 notice-ffi crate 提供,无私有外部依赖)
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"   # notice 仓库根
export BUILD_TYPE="${BUILD_TYPE:-debug}"                       # Task 4:debug(默认)/release
export NOTICE_TEST_TLS_ROOT="${NOTICE_TEST_TLS_ROOT:-}"       # Task 16:透传给 run-build.sh → 容器 build-apk.sh
# Task 16 硬门禁:release 禁止 test-tls-root(信任注入仅本地/E2E)。必须在任何构建动作之前拒绝,
# 否则可产出带信任注入路径的签名 release 产物。
if [ "${NOTICE_TEST_TLS_ROOT:-}" = "1" ] && [ "${BUILD_TYPE:-debug}" = "release" ]; then
  echo "ERROR: release 构建禁止 NOTICE_TEST_TLS_ROOT(test-tls-root 仅本地/E2E)" >&2
  exit 1
fi
# Task 16:NOTICE_TEST_TLS_ROOT=1 时追加 test-tls-root(信任注入的离线 CA,仅本地/E2E)。
# ⚠️ 展开必须写作 "${FEATURE_ARGS[@]}":空数组 = 0 个参数;
#    写成 "${FEATURE_ARGS[@]:-}" 时空数组会展开成 1 个空串参数,cargo 报 unexpected argument。
FEATURE_ARGS=()
if [ "$NOTICE_TEST_TLS_ROOT" = "1" ]; then
  FEATURE_ARGS=(--features "notice-mqtt/test-tls-root")
  echo "WARN: 以 test-tls-root 构建(仅本地/E2E,禁止发布)" >&2
fi
FFI_SO="$ROOT/core/target/release/libnotice_ffi.so"

echo "==== 1/3 主机: cargo build -p notice-ffi --features ffi_uniffi --release ===="
(cd "$ROOT/core" && cargo build -p notice-ffi --features ffi_uniffi "${FEATURE_ARGS[@]}" --release)
test -f "$FFI_SO" || { echo "ERROR: $FFI_SO 未生成" >&2; exit 1; }

echo "==== 2/3 主机: 内置 uniffi-bindgen 重新生成 Kotlin bindings ===="
# 须在 core/ 下运行:uniffi-bindgen 内部以当前目录执行 cargo metadata,仓库根无 Cargo.toml。
(cd "$ROOT/core" && cargo run -p notice-ffi --features "ffi_uniffi,bindgen" --bin uniffi-bindgen -- \
  generate --library target/release/libnotice_ffi.so --language kotlin \
  --out-dir ../client/android/app/src/main/java --config ../client/android/uniffi.toml)

echo "==== 3/3 容器: run-build.sh(交叉编译 .so + gradle assemble, BUILD_TYPE=$BUILD_TYPE) ===="
bash "$ROOT/client/android/docker/run-build.sh"

echo "==== 完成 ===="
if [[ "$BUILD_TYPE" == "release" ]]; then
  OUT_DIR="$ROOT/client/android/app/build/outputs/apk/release"
else
  OUT_DIR="$ROOT/client/android/app/build/outputs/apk/debug"
fi
APK=$(ls -1 "$OUT_DIR"/*.apk 2>/dev/null | head -1 || true)
if [[ -z "$APK" ]]; then
  echo "ERROR: 未产出 APK($OUT_DIR)" >&2
  exit 1
fi
ls -la "$APK"
