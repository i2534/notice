#!/usr/bin/env bash
# 编排:在 notice-android-rust-builder 容器里执行 build-apk.sh。
# 挂载:
#   <repo>:/src                 — 仓库(rw, build/app/build 产物落该处)
# 命名卷:
#   notice-android-cargo:/build/cargo  — 隔离 cargo 缓存
#   notice-android-gradle:/root/.gradle — gradle 缓存
set -euo pipefail

REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"   # notice 仓库根
IMAGE="notice-android-rust-builder:latest"

echo "repo=$REPO"

# Task 4:透传 BUILD_TYPE(默认 debug)。口令**不**经 -e 传入:
# -e KEYSTORE_PASSWORD=... 会出现在宿主 ps / docker inspect 里;
# 容器已挂载整个仓库,gradle 直接读 /src/client/android/key(600、.gitignore 排除)。
# 仅 KEY_ALIAS(非敏感,默认 notice)透传。
docker run --rm \
  -e BUILD_TYPE="${BUILD_TYPE:-debug}" \
  -e KEY_ALIAS="${KEY_ALIAS:-notice}" \
  -e NOTICE_TEST_TLS_ROOT \
  -v "$REPO:/src" \
  -e CARGO_HOME=/build/cargo \
  -e CARGO_TARGET_DIR=/build/cargo-target \
  -v notice-android-cargo:/build/cargo \
  -v notice-android-cargo-target:/build/cargo-target \
  -v notice-android-gradle:/root/.gradle \
  -w /src \
  "$IMAGE" \
  bash /src/client/android/docker/build-apk.sh
