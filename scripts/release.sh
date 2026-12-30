#!/usr/bin/env bash
# scripts/release.sh — Notice 一键发布(本机自建产物)
#
# 用法:
#   scripts/release.sh --version v1.0.0                    # dry-run:只构建到 dist/v1.0.0/,不推送
#   scripts/release.sh --version v1.0.0 --only server,cli  # 只出部分产物
#   scripts/release.sh --version v1.0.0 --push             # 构建 + 推 GHCR 镜像(+ 可选 GitLab Release)
#   scripts/release.sh --version v1.0.1 --no-upx           # 关闭 server 二进制的 UPX 压缩(默认开启)
#
# 产物(dist/<ver>/,文件名 <ver> 会原样进 release 资产名):
#   notice-server-<ver>-<goos>-<goarch>[.exe]   linux/darwin × amd64/arm64、windows-amd64
#   notice-cli-<ver>-<os>-<arch>[.exe]          linux-amd64(本机) / linux-arm64(cross-rs 容器) / windows-amd64(LLVM-mingw)
#   notice-android-<ver>.apk                    arm64-v8a,已签名(复用 client/android/build-all.sh)
#   SHA256SUMS
# 发布目标:
#   镜像 → ghcr.io/i2534/notice:<ver> 与 :latest(复用 server/scripts/release-image.sh)
#   文件 → 默认产物在 dist/<ver>/,可配合 GitHub Release 上传;若需推送到自建 GitLab,请通过 GITLAB_* 环境变量指定
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
IMAGE="${IMAGE:-ghcr.io/i2534/notice}"
CROSS_PREFIX="${CROSS_PREFIX:-ghcr.io/cross-rs}"
ANDROID_BUILDER_IMAGE="${ANDROID_BUILDER_IMAGE:-notice-android-rust-builder:latest}"
# windows CLI:宿主 mingw-w64 7.3 缺 GetHostNameW 且无 libgcc,必须用 LLVM-mingw + gnullvm target
LLVM_MINGW_TAG="${LLVM_MINGW_TAG:-20260922}"
LLVM_MINGW_ASSET="${LLVM_MINGW_ASSET:-llvm-mingw-${LLVM_MINGW_TAG}-msvcrt-ubuntu-22.04-x86_64.tar.xz}"

VERSION=""
ONLY="server,cli,apk,image"
PUSH=0
PUBLISH_ONLY=0
# ── 可选 GitLab 发布目标(仅在配置了 GITLAB_HOST 与 GITLAB_PROJECT_ID 时启用)──
GITLAB_HOST="${GITLAB_HOST:-}"
GITLAB_PROJECT_ID="${GITLAB_PROJECT_ID:-}"
GITLAB_PROJECT_PATH="${GITLAB_PROJECT_PATH:-}"
GITLAB_PACKAGE="${GITLAB_PACKAGE:-notice}"
GITLAB_RELEASE_REF="${GITLAB_RELEASE_REF:-master}"
GITLAB_TOKEN_FILE="${GITLAB_TOKEN_FILE:-}"
ALLOW_DIRTY=0
# ── B 方案体积优化:server 二进制默认过 UPX(实测 linux-amd64 16.1MB → 4.65MB)────────
# 平台白名单见 upx_server_binary():darwin 不压(UPX 4.2.4 不支持 Mach-O;且 darwin-arm64 的 ad-hoc 签名会被破坏)。
UPX_ENABLE="${UPX_ENABLE:-1}"

say()  { printf '\n==> %s\n' "$*"; }
warn() { printf '!! %s\n' "$*" >&2; }
die()  { printf 'ERROR: %s\n' "$*" >&2; exit 1; }
have() { command -v "$1" >/dev/null 2>&1; }

usage() { sed -n '2,20p' "$0"; }

while [ $# -gt 0 ]; do
  case "$1" in
    --version|-v) VERSION="${2:?--version 需要参数}"; shift ;;
    --only)       ONLY="${2:?--only 需要参数}"; shift ;;
    --push)       PUSH=1 ;;
    --publish-only) PUBLISH_ONLY=1 ;;
    --ref)        GITLAB_RELEASE_REF="${2:?--ref 需要参数}"; shift ;;
    --allow-dirty) ALLOW_DIRTY=1 ;;
    --no-upx)     UPX_ENABLE=0 ;;
    -h|--help)    usage; exit 0 ;;
    *) die "未知参数: $1(用 --help 查看用法)" ;;
  esac
  shift
done

[ -n "$VERSION" ] || die "--version 必填,例如: scripts/release.sh --version v1.0.5"

selected() { case ",$ONLY," in *",$1,"*) return 0 ;; *) return 1 ;; esac; }

OUT="$ROOT/dist/$VERSION"
CACHE="$ROOT/dist/.cache"

preflight() {
  say "前置检查 (version=$VERSION, only=$ONLY, push=$PUSH)"
  case "$VERSION" in v*) : ;; *) warn "版本号不以 v 开头: $VERSION(上游 tag 约定是 v*)" ;; esac
  if [ "$ALLOW_DIRTY" = 0 ] && [ -n "$(git -C "$ROOT" status --porcelain --untracked-files=no)" ]; then
    die "工作区有未提交的已跟踪改动;提交后重试,或加 --allow-dirty"
  fi
  have docker || die "缺少 docker"
  docker info >/dev/null 2>&1 || die "docker 守护进程不可用"
  if selected server; then have go || die "缺少 go(server 二进制)"; fi
  if selected cli; then
    have cargo || die "缺少 cargo(cli 二进制)"
    have rustup || die "缺少 rustup(cli 交叉编译需要给宿主装 target)"
  fi
  if selected apk; then
    [ -f "$ROOT/client/android/release.keystore" ] || die "缺少 client/android/release.keystore"
    [ -f "$ROOT/client/android/key" ] || die "缺少 client/android/key(store 口令)"
    docker image inspect "$ANDROID_BUILDER_IMAGE" >/dev/null 2>&1 || die "缺少 Android 构建镜像 $ANDROID_BUILDER_IMAGE(见 client/android/docker)"
  fi
  if [ "$PUSH" = 1 ] && [ -n "$GITLAB_HOST" ]; then
    [ -n "$GITLAB_PROJECT_ID" ] || die "已设置 GITLAB_HOST,但缺少 GITLAB_PROJECT_ID"
    find_gitlab_token_file >/dev/null || die "找不到 GitLab token 文件(默认找 ~/.config/notice/gitlab-token;可用 GITLAB_TOKEN_FILE 指定)"
    local code; code="$(gitlab_curl GET "" -o /dev/null -w '%{http_code}')"
    [ "$code" = 200 ] || die "GitLab API 不可达或 token 无效($GITLAB_HOST 项目 $GITLAB_PROJECT_ID,HTTP $code)"
  fi
  mkdir -p "$OUT"
  printf '   输出目录: %s\n' "$OUT"
}

# ── UPX(B 方案体积优化)────────────────────────────────────────────────
# 实测 linux-amd64:16.08MB → 4.65MB(-71%),与 xz 后体积相当,但产物仍是可直接执行的二进制。
# 平台白名单策略:只压"本机能验证运行"的平台。
#   linux-amd64 / linux-arm64 / windows-amd64 → 压
#   darwin-amd64 / darwin-arm64               → 不压,实测原因:
#     UPX 4.2.4 直接拒绝 Mach-O(CantPackException: macOS is currently not supported);
#     且 darwin-arm64 带 Go 写入的 ad-hoc 代码签名(LC_CODE_SIGNATURE,119954 字节),
#     即便 --force-macos 也会破坏签名 → Apple Silicon 上无法启动。
# 关闭方式:--no-upx 或 UPX_ENABLE=0。
upx_platform_ok() {
  case "$1" in
    *-darwin-*) return 1 ;;
    *) return 0 ;;
  esac
}

upx_server_binary() {
  local f="$1" before after
  [ "$UPX_ENABLE" = 1 ] || return 0
  if ! upx_platform_ok "$(basename "$f")"; then
    printf '      跳过 UPX(darwin 代码签名): %s\n' "$(basename "$f")"
    return 0
  fi
  have upx || die "缺少 upx(server 体积优化需要);可用 --no-upx / UPX_ENABLE=0 关闭"
  before="$(stat -c%s "$f")"
  upx --best --lzma -q "$f" >/dev/null 2>&1 || { warn "upx 压缩失败,保留原二进制: $(basename "$f")"; return 0; }
  upx -t "$f" >/dev/null 2>&1 || die "upx -t 完整性校验失败: $f"
  after="$(stat -c%s "$f")"
  printf '       UPX %s: %s → %s (-%d%%)\n' "$(basename "$f")" "$before" "$after" "$(( (before-after)*100/before ))"
}

# UPX 后必须真跑一遍:压缩后不能"能解压但跑不起来"。
#   linux-amd64 本机直接执行 --version;
#   windows-amd64 尝试 wine(实测本机 wine 6.0.3 跑不了 Go 1.26 产物,失败时打印 VM 复验步骤);
#   linux-arm64 / darwin 本机无法执行(无 qemu,无 macOS)→ 仅 upx -t,标记为"未运行验证"。
verify_server_binaries() {
  [ "$UPX_ENABLE" = 1 ] || return 0
  say "验证 server 二进制(UPX 后)可运行"
  local linux="$OUT/notice-server-$VERSION-linux-amd64"
  local win="$OUT/notice-server-$VERSION-windows-amd64.exe"
  if [ -f "$linux" ]; then
    printf '    linux-amd64 : '; "$linux" --version
  fi
  if [ -f "$win" ]; then
    if have wine; then
      printf '    windows-amd64(wine %s): ' "$(wine --version 2>/dev/null | head -1)"
      if ! WINEDEBUG=-all wine "$win" --version 2>/dev/null; then
        # 2026-09-23 实测:本机 wine 6.0.3 连【未 UPX】的 Go 1.26 windows 产物也跑不起来
        # (fatal error: bcryptprimitives.dll not found)→ 是 wine 太旧,与 UPX 无关。
        warn "wine 跑不了现代 Go 产物(缺 bcryptprimitives.dll,未 UPX 的同版二进制同样失败)→ 非 UPX 问题"
        warn "  windows 产物请在 Windows 环境复验(release.sh 不自动做,避免依赖外部 VM 状态):"
        warn "  将 \"$win\" 拷贝到 Windows 目标机并执行 --version"
      fi
    else
      warn "无 wine,跳过 windows 产物运行验证(仅 upx -t)"
    fi
  fi
  warn "linux-arm64 / darwin 产物本机无法执行(无 qemu/无 macOS),只做了 upx -t 完整性校验 → 属未运行验证"
}

# ── 1) server:先构建前端(go:embed web/dist/*),再纯 Go 本机交叉编译(go.mod 无 cgo 依赖)
build_web_for_embed() {
  [ "${SKIP_WEB_BUILD:-0}" = 1 ] && { warn "SKIP_WEB_BUILD=1:跳过前端构建(复用已有 server/web/dist)"; return 0; }
  say "构建 Web 前端与单 WASM(供 server go:embed)"
  have npm || die "缺少 npm(构建 server/web 需要;或显式设 SKIP_WEB_BUILD=1 复用已有 dist)"
  have wasm-bindgen || die "缺少 wasm-bindgen(构建单 WASM 需要;或显式设 SKIP_WEB_BUILD=1)"
  ( cd "$ROOT/server/web" && npm run generate:wasm && npm run build )
}

build_server() {
  build_web_for_embed
  say "构建 server 二进制"
  local ts pair goos goarch suffix name
  ts="$(date -u '+%Y-%m-%d %H:%M:%S')"
  for pair in linux/amd64 linux/arm64 darwin/amd64 darwin/arm64 windows/amd64; do
    goos="${pair%/*}"; goarch="${pair#*/}"; suffix=""
    [ "$goos" = windows ] && suffix=".exe"
    name="notice-server-$VERSION-$goos-$goarch$suffix"
    printf '    → %s\n' "$name"
    ( cd "$ROOT/server" && CGO_ENABLED=0 GOOS="$goos" GOARCH="$goarch" GOFLAGS=-trimpath \
      go build -ldflags "-s -w -X 'main.Version=$VERSION' -X 'main.BuildTime=$ts'" -o "$OUT/$name" . )
    upx_server_binary "$OUT/$name"
  done
}

# ── 2) cli:linux-amd64 本机;linux-arm64 / windows-amd64 走 cross-rs 容器(宿主无需 sudo 装 mingw)
build_cli_native() {
  say "构建 cli 二进制 linux-amd64(本机)"
  ( cd "$ROOT/client/cli" && NOTICE_CLI_VERSION="$VERSION" cargo build --release --locked )
  install -m 0755 "$ROOT/client/cli/target/release/notice-cli" "$OUT/notice-cli-$VERSION-linux-amd64"
  printf '    → %s\n' "notice-cli-$VERSION-linux-amd64"
}

# 容器内 static.crates.io 不通,给容器准备 rsproxy 镜像配置;
# 本机 docker 是 rootless(容器 root = 宿主 lan),故容器内以 root 运行才能写宿主目录(不要加 --user)。
prepare_cross_cache() {
  mkdir -p "$CACHE/cargo" "$CACHE/target"
  cat > "$CACHE/cargo/config.toml" <<'EOF'
[source.crates-io]
replace-with = 'rsproxy-sparse'

[source.rsproxy-sparse]
registry = "sparse+https://rsproxy.cn/index/"
EOF
}

build_cli_cross() {
  local plat="$1" target ext image
  case "$plat" in
    linux-arm64) target="aarch64-unknown-linux-gnu" ;;
    *) die "未知 cli 交叉平台: $plat(容器路径只支持 linux-arm64;windows 走 build_cli_windows)" ;;
  esac
  ext=""
  image="$CROSS_PREFIX/$target:latest"
  say "构建 cli 二进制 $plat(工具链容器 $image)"
  have rustup || die "缺少 rustup(需要给宿主 RUSTUP_HOME 装 $target)"
  rustup target add "$target" >/dev/null 2>&1 || die "rustup target add $target 失败"
  prepare_cross_cache
  docker run --rm \
    -v "$ROOT":/repo -w /repo/client/cli \
    -v "$CACHE/cargo":/cache/cargo \
    -v "$CACHE/target":/cache/target \
    -v "$HOME/.cargo/bin":/cargo-bin:ro \
    -v "$HOME/.rustup":/usr/local/rustup:ro \
    -e CARGO_HOME=/cache/cargo -e RUSTUP_HOME=/usr/local/rustup \
    -e CARGO_TARGET_DIR=/cache/target \
    -e PATH=/cargo-bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
    -e HOME=/tmp \
    -e NOTICE_CLI_VERSION="$VERSION" \
    "$image" \
    cargo build --release --locked --target "$target"
  install -m 0755 "$CACHE/target/$target/release/notice-cli$ext" "$OUT/notice-cli-$VERSION-$plat$ext"
  printf '    → %s\n' "notice-cli-$VERSION-$plat$ext"
}

# windows CLI:宿主直接编译(LLVM-mingw 提供 clang/sysroot/dlltool;gnullvm target 用 compiler-rt,不依赖 libgcc)。
# 首次会下载 LLVM-mingw 到 dist/.cache/toolchain/(约 80MB xz)。
ensure_llvm_mingw() {
  local dir="$CACHE/toolchain/${LLVM_MINGW_ASSET%.tar.xz}"
  if [ -x "$dir/bin/x86_64-w64-mingw32-clang" ]; then printf '%s\n' "$dir"; return 0; fi
  warn "下载 LLVM-mingw $LLVM_MINGW_TAG(宿主 mingw-w64 7.3 的 libws2_32.a 缺 GetHostNameW)"
  mkdir -p "$CACHE/toolchain"
  curl -fL --retry 3 --connect-timeout 20 -o "$CACHE/toolchain/$LLVM_MINGW_ASSET" \
    "https://github.com/mstorsjo/llvm-mingw/releases/download/$LLVM_MINGW_TAG/$LLVM_MINGW_ASSET" \
    || die "LLVM-mingw 下载失败"
  tar -xf "$CACHE/toolchain/$LLVM_MINGW_ASSET" -C "$CACHE/toolchain" || die "LLVM-mingw 解压失败"
  [ -x "$dir/bin/x86_64-w64-mingw32-clang" ] || die "LLVM-mingw 解压后缺 bin/x86_64-w64-mingw32-clang"
  printf '%s\n' "$dir"
}

build_cli_windows() {
  say "构建 cli 二进制 windows-amd64(宿主 + LLVM-mingw / gnullvm + 静态 libunwind)"
  have rustup || die "缺少 rustup"
  rustup target add x86_64-pc-windows-gnullvm >/dev/null 2>&1 || die "rustup target add x86_64-pc-windows-gnullvm 失败"
  local llvm; llvm="$(ensure_llvm_mingw)"
  local wrapper="$ROOT/scripts/win-linker-wrapper.sh"
  [ -x "$wrapper" ] || die "缺少链接器包装脚本: $wrapper"
  # 2026-09-23:必须用 --config 指定 linker。实测 CARGO_TARGET_X86_64_PC_WINDOWS_GNNULLVM_LINKER
  # 【不生效】(cargo build -v 的 rustc 命令行里没有 -C linker=,包装脚本不会被调用),
  # 之前能构建成功只是因为 PATH 里也有 clang 兜底。
  # 包装脚本把 rustc 的 -lunwind 换成静态 libunwind.a → 产物不再依赖 libunwind.dll
  # (否则干净 Windows 上 0xC0000135;v1.0.0/v1.0.1 的 windows CLI 就是这样坏的)。
  # PATH 仍须含 LLVM-mingw/bin:rustc 会调 x86_64-w64-mingw32-dlltool 生成 import lib。
  ( cd "$ROOT/client/cli" && \
    PATH="$llvm/bin:$PATH" \
    WIN_LLVM_MINGW_DIR="$llvm" \
    CC_x86_64_pc_windows_gnullvm="$llvm/bin/x86_64-w64-mingw32-clang" \
    AR_x86_64_pc_windows_gnullvm="$llvm/bin/llvm-ar" \
    RANLIB_x86_64_pc_windows_gnullvm="$llvm/bin/llvm-ranlib" \
    NOTICE_CLI_VERSION="$VERSION" \
    cargo --config "target.x86_64-pc-windows-gnullvm.linker=\"$wrapper\"" \
      build --release --locked --target x86_64-pc-windows-gnullvm )
  install -m 0755 "$ROOT/client/cli/target/x86_64-pc-windows-gnullvm/release/notice-cli.exe" \
    "$OUT/notice-cli-$VERSION-windows-amd64.exe"
  printf '    → %s\n' "notice-cli-$VERSION-windows-amd64.exe"
}

# ── 3) apk:复用 client/android/build-all.sh(release 签名 + apksigner 指纹校验)
build_apk() {
  say "构建 Android release APK(arm64-v8a)"
  ( cd "$ROOT/client/android" && BUILD_TYPE=release bash build-all.sh )
  local apk="$ROOT/client/android/app/build/outputs/apk/release/app-release.apk"
  [ -f "$apk" ] || die "未找到 APK 产物: $apk"
  install -m 0644 "$apk" "$OUT/notice-android-$VERSION.apk"
  printf '    → %s\n' "notice-android-$VERSION.apk"
}

# ── 4) image:复用 server/scripts/release-image.sh(构建 + 容器冒烟;推送需 --push)
build_image() {
  local extra=""
  [ "$PUSH" = 1 ] && extra="--push"
  say "构建服务端镜像 $IMAGE:$VERSION(${extra:-不推送})"
  ( cd "$ROOT/server" && IMAGE="$IMAGE" bash scripts/release-image.sh --tag "$VERSION" $extra )
}

checksums() {
  say "生成 SHA256SUMS"
  rm -f "$OUT/SHA256SUMS"
  ( cd "$OUT" && sha256sum -- * > SHA256SUMS )
  cat "$OUT/SHA256SUMS"
}

# ── 可选 GitLab 发布(token 只从文件读,不打印)────────────────────────
find_gitlab_token_file() {
  local c
  for c in "$GITLAB_TOKEN_FILE" "$HOME/.config/notice/gitlab-token"; do
    if [ -n "$c" ] && [ -f "$c" ]; then printf '%s\n' "$c"; return 0; fi
  done
  return 1
}

gitlab_token() {
  local tf tok
  tf="$(find_gitlab_token_file)" || die "找不到 GitLab token 文件"
  # 支持"注释行 + token 行"的写法:取最后一个非注释、非空行
  # 兼容"注释行 + token 行":剥掉行内注释与首尾空白,取最后一个非空行
  tok="$(sed -e 's/[[:space:]]*#.*$//' -e 's/^[[:space:]]*//' -e 's/[[:space:]]*$//' "$tf" | grep -v '^$' | tail -1)"
  [ -n "$tok" ] || die "token 文件里没有可用 token 行: $tf"
  printf '%s' "$tok"
}

# gitlab_curl <METHOD> <路径(可空)> [curl 额外参数...]
gitlab_curl() {
  local method="$1" path="$2"; shift 2
  curl -sS --max-time 600 -X "$method" -H "PRIVATE-TOKEN: $(gitlab_token)" "$@" \
    "https://$GITLAB_HOST/api/v4/projects/$GITLAB_PROJECT_ID$path"
}

# 同 gitlab_curl,但 HTTP >= 400 直接失败(防止"静默 401 被当成成功")
gitlab_curl_fail() {
  local method="$1" path="$2" code resp; shift 2
  resp="$(mktemp)"
  code="$(curl -sS --max-time 600 -X "$method" -H "PRIVATE-TOKEN: $(gitlab_token)" -o "$resp" -w '%{http_code}' "$@" \
    "https://$GITLAB_HOST/api/v4/projects/$GITLAB_PROJECT_ID$path")" || { rm -f "$resp"; die "请求失败: $method $path"; }
  if [ "$code" -ge 400 ] 2>/dev/null; then
    printf 'GitLab 返回 %s:' "$code" >&2; head -c 300 "$resp" >&2; echo >&2
    rm -f "$resp"; die "$method $path 失败(HTTP $code)"
  fi
  cat "$resp"; rm -f "$resp"
}

# 需要区分 HTTP 码的调用点用这个:失败【不退出】(由调用方决定兜底)。
# 背景:gitlab_curl_fail 遇到 HTTP>=400 是 die(exit 1) → 放在 `if ! ...; then` 里当兜底条件时,
# 控制流根本回不来(2026-09-23 实测:Release 已存在时 `POST /releases` 返回 409 直接终止脚本,
# 「已存在就改走 PUT 更新」的分支成了死代码 → Release 描述/资产链接无法刷新)。
# 用法:gitlab_curl_code <METHOD> <path> <响应体输出文件> [curl 额外参数...]
#   返回 0 = 2xx;非 0 = 其它/网络失败(HTTP 码一律记在全局 GITLAB_LAST_CODE)。
#   ⚠ 响应体写文件而不是走 stdout:函数若被 $(...) 调用,函数内的变量赋值落在子 shell 里,
#     父 shell 拿不到 GITLAB_LAST_CODE(第一版就踩了这个坑)。
GITLAB_LAST_CODE=""
gitlab_curl_code() {
  local method="$1" path="$2" out="$3"; shift 3
  local code
  code="$(curl -sS --max-time 600 -X "$method" -H "PRIVATE-TOKEN: $(gitlab_token)" \
    -o "$out" -w '%{http_code}' "$@" \
    "https://$GITLAB_HOST/api/v4/projects/$GITLAB_PROJECT_ID$path")" || code=000
  GITLAB_LAST_CODE="$code"
  case "$code" in 2*) return 0 ;; *) return 1 ;; esac
}

publish_gitlab() {
  say "GitLab 发布:host=$GITLAB_HOST 项目=$GITLAB_PROJECT_ID tag=$VERSION"
  local f name url links="" sep=""
  for f in "$OUT"/*; do
    name="$(basename "$f")"
    printf '    ↑ 包 %s\n' "$name"
    gitlab_curl_fail PUT "/packages/generic/$GITLAB_PACKAGE/$VERSION/$name" --upload-file "$f" >/dev/null \
      || die "上传失败: $name(检查 token 的 api scope 与包注册表开关)"
  done

  local code
  code="$(gitlab_curl GET "/repository/tags/$VERSION" -o /dev/null -w '%{http_code}')"
  if [ "$code" = 200 ]; then
    printf '    tag %s 已存在\n' "$VERSION"
  else
    printf '    创建 tag %s → %s\n' "$VERSION" "$GITLAB_RELEASE_REF"
    gitlab_curl_fail POST "/repository/tags?tag_name=$VERSION&ref=$GITLAB_RELEASE_REF" >/dev/null \
      || die "创建 tag 失败"
  fi

  local commit; commit="$(git -C "$ROOT" rev-parse --short HEAD 2>/dev/null || echo unknown)"
  local desc="Notice $VERSION - commit $commit"
  local cbody ubody
  cbody="$(mktemp)"; ubody="$(mktemp)"
  python3 - "$VERSION" "$desc" "$GITLAB_HOST" "$GITLAB_PROJECT_ID" "$GITLAB_PACKAGE" "$OUT" "$cbody" "$ubody" <<'PY'
import json, os, sys
ver, desc, host, pid, pkg, out_dir, cbody, ubody = sys.argv[1:]
links = []
for name in sorted(os.listdir(out_dir)):
    full = os.path.join(out_dir, name)
    if os.path.isfile(full):
        links.append({
            "name": name,
            "url": f"https://{host}/api/v4/projects/{pid}/packages/generic/{pkg}/{ver}/{name}",
            "link_type": "package",
        })
with open(cbody, "w", encoding="utf-8") as f:
    json.dump({"name": ver, "tag_name": ver, "description": desc, "assets": {"links": links}}, f, ensure_ascii=False)
with open(ubody, "w", encoding="utf-8") as f:
    json.dump({"name": ver, "description": desc}, f, ensure_ascii=False)
PY

  say "创建/更新 Release"
  # 非致命发一次 POST:2xx = 新建成功;其余(常见 409 = 同名 Release 已存在)→ 改走 PUT 更新描述。
  local respfile
  respfile="$(mktemp)"
  if gitlab_curl_code POST "/releases" "$respfile" -H 'Content-Type: application/json' --data @"$cbody"; then
    printf '    Release 已创建(HTTP %s)\n' "$GITLAB_LAST_CODE"
  else
    printf '    Release 新建返回 HTTP %s → 改走 PUT 更新描述(已上传包链接如需刷新请手动核对)\n' "$GITLAB_LAST_CODE"
    printf '      POST 响应: %s\n' "$(head -c 200 "$respfile")"
    gitlab_curl_fail PUT "/releases/$VERSION" -H 'Content-Type: application/json' --data @"$ubody" >/dev/null \
      || die "更新 Release 失败(POST 返回 HTTP $GITLAB_LAST_CODE;见上方响应)"
    printf '    Release 已更新(HTTP 200)\n'
  fi
  rm -f "$respfile"
  rm -f "$cbody" "$ubody"
  printf '    Release 页面: https://%s/%s/-/releases/%s\n' "$GITLAB_HOST" "$GITLAB_PROJECT_PATH" "$VERSION"
  printf '    下载:浏览器登录后直接点;命令行需 PRIVATE-TOKEN 头\n'
}

preflight

if [ "$PUBLISH_ONLY" = 1 ]; then
  [ -d "$OUT" ] && [ -n "$(ls -A "$OUT" 2>/dev/null)" ] || die "--publish-only 需要已存在的产物目录: $OUT"
  say "跳过构建(--publish-only),复用 $OUT"
  # 2026-09-24 实测坑:--publish-only 跳过 build_image() ⇒ GHCR 镜像不会推送(且不报错)。
  # 只推镜像:--only image --push(注意其 --push 会连同 publish_gitlab 重传全部文件),或直接跑 server/scripts/release-image.sh --tag <ver> --push。
  [ "$PUSH" = 1 ] && warn "--publish-only 不会推送镜像(GHCR);如需补推镜像见本行上方注释"
fi
[ "$PUBLISH_ONLY" = 1 ] || {
selected server && build_server
selected server && verify_server_binaries
if selected cli; then
  build_cli_native
  build_cli_cross linux-arm64
  build_cli_windows
fi
selected apk   && build_apk
selected image && build_image
checksums
}

if [ "$PUSH" = 1 ]; then
  if [ -n "$GITLAB_HOST" ]; then
    publish_gitlab
  else
    say "发布完成(已推送镜像;未配置 GITLAB_HOST,跳过 GitLab 包上传,产物位于 $OUT)"
  fi
else
  say "dry-run 完成(未推送)"
  printf '   产物: %s\n' "$OUT"
  printf '   发布(推镜像): scripts/release.sh --version %s --push\n' "$VERSION"
fi
