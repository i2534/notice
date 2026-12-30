#!/usr/bin/env bash
# 在 notice-android-rust-builder 容器内执行:交叉编译 notice-ffi → .so, 再 gradle 打包 APK。
# 预设环境(由 run-build.sh 的 docker run 提供):
#   /src                        — 仓库挂载(notice 仓库根)
#   CARGO_HOME=/build/cargo     — 隔离的 cargo 缓存(命名卷)
set -euo pipefail

ROOT=/src
export ANDROID_HOME=/opt/android-sdk
export ANDROID_NDK_HOME=/opt/android-sdk/ndk/27.1.12297006
export CARGO_HOME=/build/cargo
export CARGO_TARGET_DIR=/build/cargo-target
PATH="/root/.cargo/bin:$PATH"

# Task 4:BUILD_TYPE=release 时走 assembleRelease + apksigner 指纹校验;默认 debug,保持原行为。
# 口令来源:容器内 gradle 直接读已挂载的 /src/client/android/key(600,.gitignore 排除)——
# 不经 docker run -e 传明文口令,避免出现在宿主 ps / docker inspect 里。
BUILD_TYPE="${BUILD_TYPE:-debug}"
if [ "$BUILD_TYPE" = "release" ] && [ -z "${KEYSTORE_PASSWORD:-}" ] && [ ! -f "$ROOT/client/android/key" ]; then
  echo "ERROR: release 构建需要 KEYSTORE_PASSWORD(或 client/android/key)" >&2
  exit 1
fi

# Task 16 硬门禁:release 禁止 test-tls-root(信任注入仅本地/E2E)。必须在交叉编译之前拒绝,
# 否则可产出带信任注入路径的签名 release 产物(仅 WARN 不够)。
if [ "${NOTICE_TEST_TLS_ROOT:-}" = "1" ] && [ "${BUILD_TYPE:-debug}" = "release" ]; then
  echo "ERROR: release 构建禁止 NOTICE_TEST_TLS_ROOT(test-tls-root 仅本地/E2E)" >&2
  exit 1
fi
# Task 16:NOTICE_TEST_TLS_ROOT=1 时追加 test-tls-root(信任注入的离线 CA,仅本地/E2E;由 run-build.sh 透传)。
# ⚠️ 展开必须写作 "${FEATURE_ARGS[@]}":空数组 = 0 个参数;
#    写成 "${FEATURE_ARGS[@]:-}" 时空数组会展开成 1 个空串参数,cargo 报 unexpected argument。
FEATURE_ARGS=()
if [ "${NOTICE_TEST_TLS_ROOT:-}" = "1" ]; then
  FEATURE_ARGS=(--features "notice-mqtt/test-tls-root")
  echo "WARN: 以 test-tls-root 构建 .so(仅本地/E2E,禁止发布)" >&2
fi

# 配置 cargo 使用内网 rsproxy 镜像(与主机一致),避免直连 crates.io。
mkdir -p "$CARGO_HOME"
cat > "$CARGO_HOME/config.toml" <<'EOF'
[source.crates-io]
replace-with = 'rsproxy-sparse'
[source.rsproxy]
registry = "https://rsproxy.cn/crates.io-index"
[source.rsproxy-sparse]
registry = "sparse+https://rsproxy.cn/index/"
[registries.rsproxy]
index = "https://rsproxy.cn/crates.io-index"
[net]
git-fetch-with-cli = true
EOF

echo "==== 1/2 cross-compile notice-ffi -> jniLibs (arm64-v8a) ===="
# -o 指向 jniLibs 根: cargo-ndk 会自动追加 <abi>/ 子目录(jniLibs/arm64-v8a/libnotice_ffi.so)。
JNI_ROOT="$ROOT/client/android/app/src/main/jniLibs"
rm -rf "$JNI_ROOT"
mkdir -p "$JNI_ROOT"
cd "$ROOT/core"
cargo ndk -t arm64-v8a -o "$JNI_ROOT" \
  build --release -p notice-ffi --features ffi_uniffi "${FEATURE_ARGS[@]}"
ls -la "$JNI_ROOT/arm64-v8a"

if [ "$BUILD_TYPE" = "release" ]; then
  OUT_DIR="$ROOT/client/android/app/build/outputs/apk/release"
else
  OUT_DIR="$ROOT/client/android/app/build/outputs/apk/debug"
fi

echo "==== 2/2 gradle assemble($BUILD_TYPE) ===="
cd "$ROOT/client/android"
# 先清旧产物:否则下面的 apksigner 指纹校验可能命中上一轮的旧包,校验形同虚设。
rm -rf "$OUT_DIR"
if [ "$BUILD_TYPE" = "release" ]; then
  ./gradlew --no-daemon :app:assembleRelease
else
  ./gradlew --no-daemon :app:assembleDebug
fi

echo "==== APK ===="
APK=$(ls -1 "$OUT_DIR"/*.apk 2>/dev/null | head -1 || true)
if [[ -z "$APK" ]]; then
  echo "ERROR: no APK produced in $OUT_DIR" >&2
  exit 1
fi
echo "APK: $APK"
ls -la "$APK"

if [ "$BUILD_TYPE" = "release" ]; then
  # 动态解析 apksigner:build-tools 版本随镜像变化,硬编码 35.0.0 换镜像后会直接失败。
  APKSIGNER="$(ls -1 "$ANDROID_HOME"/build-tools/*/apksigner 2>/dev/null | sort -V | tail -1 || true)"
  if [ -z "$APKSIGNER" ] || [ ! -x "$APKSIGNER" ]; then
    echo "ERROR: 未找到 apksigner(期望 $ANDROID_HOME/build-tools/*/apksigner)" >&2
    exit 1
  fi
  echo "apksigner: $APKSIGNER"
  # 只认 `Signer #1 certificate SHA-256 digest` 这一行;对整份输出 grep 指纹时,任意位置
  # (如别的 signer / 注释文本)出现同串都会误判为通过。
  CERT_LINE="$("$APKSIGNER" verify --print-certs "$APK" | grep -i "^Signer #1 certificate SHA-256 digest:" || true)"
  if [ -z "$CERT_LINE" ]; then
    echo "ERROR: 未能从 apksigner 输出解析出 Signer #1 SHA-256 指纹" >&2
    exit 1
  fi
  echo "$CERT_LINE"
  # 期望指纹:默认正式签名证书;
  # 换证书时改这里,或用 NOTICE_APK_CERT_SHA256 覆盖(需经 docker run -e 透传)。
  EXPECT_CERT_SHA256="${NOTICE_APK_CERT_SHA256:-4386ad2867d5f0c8a562d8ee857a0db8ffbeb4fa371c67e066d88c17b4d44389}"
  echo "$CERT_LINE" | grep -qi "$EXPECT_CERT_SHA256" \
    || { echo "ERROR: 签名指纹与期望证书不一致(期望 $EXPECT_CERT_SHA256)" >&2; exit 1; }
fi
