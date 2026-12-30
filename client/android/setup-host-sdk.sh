#!/usr/bin/env bash
# setup-host-sdk.sh — 为"宿主直跑 Gradle"的快路径做一次性环境准备(幂等, **无需联网**)。
#
# 背景:
#   \`rebuild-ui.sh\` 的加速依赖两样机器本地状态(都不入库):
#     1. 宿主有一个 Gradle 能用的 Android SDK(需 platforms/<api> + build-tools + licenses);
#     2. \`client/android/local.properties\`(gitignored)指向该 SDK。
#   容器镜像 \`notice-android-rust-builder\` 的 \`/opt/android-sdk\` 里已有现成的 SDK 与 licenses,
#   直接 \`docker run ... tar | tar\` 拷到宿主即可 —— 免去 sdkmanager 联网下载与逐条接受许可。
#
# 用法:
#   bash client/android/setup-host-sdk.sh                    # 默认装到 $HOME/Android/Sdk
#   ANDROID_SDK_DIR=/opt/android-sdk bash client/android/setup-host-sdk.sh
#   BUILDER_IMAGE=xxx:latest ANDROID_PLATFORM=android-35 ...
#
# 幂等: 目标目录已存在所需组件时跳过拷贝, 只重写 local.properties。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
IMAGE="${BUILDER_IMAGE:-notice-android-rust-builder:latest}"
SDK_DIR="${ANDROID_SDK_DIR:-$HOME/Android/Sdk}"
PLATFORM="${ANDROID_PLATFORM:-android-35}"
BUILD_TOOLS="${ANDROID_BUILD_TOOLS:-35.0.0}"

NEED=("platforms/$PLATFORM" "build-tools/$BUILD_TOOLS" "licenses" "platform-tools")

if ! command -v docker >/dev/null 2>&1; then
  echo "ERROR: 未找到 docker —— 本脚本需要从构建镜像里取 SDK。" >&2
  echo "       若你已有本地 SDK, 可跳过本脚本, 直接手写 client/android/local.properties。" >&2
  exit 1
fi
if ! docker image inspect "$IMAGE" >/dev/null 2>&1; then
  echo "ERROR: 镜像 $IMAGE 不存在。先按 client/android/docker/Dockerfile 构建该镜像。" >&2
  exit 1
fi

MISSING=()
for d in "${NEED[@]}"; do
  [[ -e "$SDK_DIR/$d" ]] || MISSING+=("$d")
done

if [[ ${#MISSING[@]} -eq 0 ]]; then
  echo "== SDK 已就绪, 跳过拷贝: $SDK_DIR =="
else
  echo "== 从 $IMAGE:/opt/android-sdk 拷贝: ${MISSING[*]} =="
  mkdir -p "$SDK_DIR"
  docker run --rm "$IMAGE" tar -c -C /opt/android-sdk "${MISSING[@]}" | tar -x -C "$SDK_DIR"
fi

echo "== 写 client/android/local.properties =="
printf 'sdk.dir=%s\n' "$SDK_DIR" > "$ROOT/client/android/local.properties"
cat "$ROOT/client/android/local.properties"

cat <<EOF

完成。验证快路径:
  bash client/android/rebuild-ui.sh                 # 期望增量 ~1-3s
  bash client/android/rebuild-ui.sh :app:testDebugUnitTest

说明:
- 宿主还需 JDK 17; 首次运行会启动常驻 Gradle daemon(冷启 ~1m22s, 之后增量很快)。
- app/src/main/jniLibs/arm64-v8a/*.so 不在库里 —— 由完整链路 \`build-all.sh\` 产出;
  纯 UI 改动无需重编 FFI, 但仓库若从未跑过完整构建, 需先 \`bash client/android/build-all.sh\` 一次。
- 改动 core/(Rust FFI) 时必须回退 \`build-all.sh\`, 不能用快路径。
EOF
