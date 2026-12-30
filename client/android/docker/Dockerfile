# notice-android-rust-builder — 为 Rust 内核接入 Android 的构建镜像。
# 基于开源版 notice-android-builder(Android SDK + java17)扩展:
#   - NDK(aws-lc-sys/ring 交叉编译 + cargo-ndk 需要)
#   - Rust(与 core 一致 1.98.0) + aarch64-linux-android target
#   - cargo-ndk
#   - 交叉编译 TLS 栈(aws-lc-sys 的 bindgen)所需: cmake / ninja / libclang / clang / build-essential
# 用法: docker run --rm -v <repo>:/src -v $HOME/.ssh:/root/.ssh ... notice-android-rust-builder:<tag> bash /src/client/android/docker/build-apk.sh

FROM notice-android-builder:latest

# --- Android NDK(27.1.12297006 = AGP 8.7.x 默认) ---
ENV ANDROID_NDK_HOME=/opt/android-sdk/ndk/27.1.12297006
RUN yes | /opt/android-sdk/cmdline-tools/latest/bin/sdkmanager "ndk;27.1.12297006" >/dev/null 2>&1 \
    && ls "$ANDROID_NDK_HOME" >/dev/null

# --- 交叉编译工具链(aws-lc-sys bindgen 需要 host libclang/clang/cmake/ninja) ---
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        build-essential cmake ninja-build \
        libclang-dev clang pkg-config \
        perl git curl ca-certificates \
    && rm -rf /var/lib/apt/lists/*

# --- Rust 1.98.0 + Android target + cargo-ndk ---
# rustup/toolchain 走 rsproxy.cn 镜像(static.rust-lang.org 在容器内 SSL 不稳定,失败过)。
ENV RUSTUP_DIST_SERVER=https://rsproxy.cn
ENV RUSTUP_UPDATE_ROOT=https://rsproxy.cn/rustup
RUN curl --proto '=https' --tlsv1.2 -sSf https://sh.rustup.rs | sh -s -- -y --default-toolchain 1.98.0 \
    && . $HOME/.cargo/env \
    && rustup target add aarch64-linux-android \
    && mkdir -p $HOME/.cargo \
    && printf '%s\n' \
        '[source.crates-io]' 'replace-with = "rsproxy-sparse"' \
        '[source.rsproxy]' 'registry = "https://rsproxy.cn/crates.io-index"' \
        '[source.rsproxy-sparse]' 'registry = "sparse+https://rsproxy.cn/index/"' \
        '[registries.rsproxy]' 'index = "https://rsproxy.cn/crates.io-index"' \
        '[net]' 'git-fetch-with-cli = true' \
        > $HOME/.cargo/config.toml \
    && cargo install cargo-ndk

# cargo-ndk 在 PATH(安装到 ~/.cargo/bin,rustup 已加)
ENV PATH="/root/.cargo/bin:$PATH"
