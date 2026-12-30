#!/usr/bin/env bash
# scripts/win-linker-wrapper.sh — windows CLI 的链接器包装(消除对 libunwind.dll 的依赖)
#
# 问题(2026-09-23 实测):rustc 给 x86_64-pc-windows-gnullvm 的晚链接参数里带 -lunwind,
#   而 LLVM-mingw 的 x86_64-w64-mingw32/lib 下同时有 libunwind.dll.a(导入库)与 libunwind.a(真静态库),
#   ld 优先命中 .dll.a → 产物在干净的 Windows 上因找不到 libunwind.dll 直接 0xC0000135(STATUS_DLL_NOT_FOUND)。
#   (v1.0.0/v1.0.1 的 notice-cli-*-windows-amd64.exe 都中招;server 是纯 Go,不受影响。)
#
# 做法:把参数里每个 -lunwind 换成 libunwind.a 的绝对路径,其余参数原样透传。
#
# 挂载方式(见 scripts/release.sh 的 build_cli_windows):
#   cargo --config 'target.x86_64-pc-windows-gnullvm.linker="<repo>/scripts/win-linker-wrapper.sh"' build …
#   注意:CARGO_TARGET_X86_64_PC_WINDOWS_GNNULLVM_LINKER 这个环境变量实测【不生效】
#   (cargo build -v 的 rustc 命令行里没有 -C linker=),必须用 --config。
#
# 环境变量:WIN_LLVM_MINGW_DIR — LLVM-mingw 根目录(需含 x86_64-w64-mingw32/{bin,lib})
set -euo pipefail

LLVM_DIR="${WIN_LLVM_MINGW_DIR:?win-linker-wrapper: 未设置 WIN_LLVM_MINGW_DIR}"
CLANG="$LLVM_DIR/bin/x86_64-w64-mingw32-clang"
LIBUNWIND_A="$LLVM_DIR/x86_64-w64-mingw32/lib/libunwind.a"

[ -x "$CLANG" ] || { echo "win-linker-wrapper: 找不到 clang: $CLANG" >&2; exit 1; }
[ -f "$LIBUNWIND_A" ] || { echo "win-linker-wrapper: 缺少静态库 $LIBUNWIND_A(LLVM-mingw 布局变化?)" >&2; exit 1; }

args=()
for a in "$@"; do
  if [ "$a" = "-lunwind" ]; then args+=("$LIBUNWIND_A"); else args+=("$a"); fi
done
exec "$CLANG" "${args[@]}"
