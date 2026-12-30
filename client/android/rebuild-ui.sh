#!/usr/bin/env bash
# rebuild-ui.sh — 纯 UI(Kotlin/资源)改动的**快速**构建路径:宿主直跑 Gradle,不经容器。
#
# 为什么快:
#   - 跳过 docker run + 容器内 apt-get update/install(联网)
#   - 跳过 rm -rf jniLibs + cargo-ndk 交叉编译(纯 UI 改动完全用不到)
#   - 复用宿主常驻 Gradle daemon + 增量编译
#   实测:增量 ~1.4s(无改动 0.98s / 改 1 个 Kotlin+1 个资源 ~3s);冷 daemon 首次 ~1m22s。
#   对比完整链路 run-build.sh:~3m10s。
#
# 何时**必须**回退到完整链路:
#   改动涉及 core/(Rust FFI/protocol/mqtt)时,jniLibs/arm64-v8a/*.so 需重新交叉编译
#   -> 用 bash client/android/build-all.sh(含 cargo + uniffi-bindgen + gradle)。
#   本脚本会在 core/ 有比 .so 更新的 *.rs 时给出 WARN。
#
# 前置(缺失时本脚本会给出修复命令):
#   - 宿主 JDK 17;
#   - client/android/local.properties + 其指向的 SDK(含 platforms/<api>、build-tools/<ver>、licenses)
#     一键准备: bash client/android/setup-host-sdk.sh (从构建镜像拷贝, 无需联网);
#   - app/src/main/jniLibs/arm64-v8a/libnotice_ffi.so(由 build-all.sh 产出)。
#
# 用法:
#   bash client/android/rebuild-ui.sh                 # 默认 :app:assembleDebug
#   bash client/android/rebuild-ui.sh :app:testDebugUnitTest
#   bash client/android/rebuild-ui.sh clean :app:assembleDebug
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT/client/android"

SO="app/src/main/jniLibs/arm64-v8a/libnotice_ffi.so"
if [[ ! -f "$SO" ]]; then
  echo "ERROR: $SO 不存在。" >&2
  echo "       先跑一次完整链路生成 jniLibs: bash client/android/build-all.sh" >&2
  exit 1
fi

if [[ ! -f local.properties ]]; then
  echo "ERROR: 缺 client/android/local.properties(SDK 路径)。" >&2
  echo "       一键准备: bash client/android/setup-host-sdk.sh" >&2
  exit 1
fi

SDK_DIR="$(sed -n 's/^sdk\.dir=//p' local.properties | tr -d '\r' | head -1)"
if [[ -z "$SDK_DIR" ]]; then
  echo "ERROR: local.properties 里没有 sdk.dir。重新准备: bash client/android/setup-host-sdk.sh" >&2
  exit 1
fi
if [[ ! -d "$SDK_DIR/platforms" || ! -d "$SDK_DIR/build-tools" ]]; then
  echo "ERROR: $SDK_DIR 下缺 platforms/ 或 build-tools/。" >&2
  echo "       重新准备: bash client/android/setup-host-sdk.sh" >&2
  exit 1
fi

if [[ -n "$(find "$ROOT/core" -name '*.rs' -newer "$SO" 2>/dev/null | head -1)" ]]; then
  echo "WARN: core/ 存在比 jniLibs 更新的 Rust 源码;FFI 改动必须改用 bash client/android/build-all.sh" >&2
fi

if [[ $# -eq 0 ]]; then
  set -- :app:assembleDebug
fi
exec ./gradlew "$@"
