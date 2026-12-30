#!/usr/bin/env bash
# 从 Material Symbols(Outlined) 生成 Android VectorDrawable(U6)。
# 用法: bash client/android/tools/gen-material-icons.sh
#
# 上游 SVG 的 viewBox 是 "0 -960 960 960"(y 全为负),故用 <group android:translateY="960">
# 平移到 VectorDrawable 的正坐标系;填充色固定为不透明黑,真实颜色由调用方 tint 决定
# —— 这也是必须用单色矢量的原因(emoji 无法 tint、且字形随 ROM 变)。
set -euo pipefail

OUT="$(cd "$(dirname "$0")/.." && pwd)/app/src/main/res/drawable"
ICONS=(settings dns public key podcasts view_list palette bolt battery_full delete description
       notifications rocket_launch calendar_month content_copy share chat_bubble expand_more)

# 固定到具体 commit,避免 master 漂移(上游改结构时静默产出错图标)。
# 解析命令(注意:裸的 `git ls-remote ... master` 会同时命中 refs/for/master 与
# refs/heads/master 两条,必须显式取 refs/heads/master,否则可能拿到 refs/for/ 的 sha):
#   git ls-remote https://github.com/google/material-design-icons refs/heads/master | cut -f1
MDI_SHA="27e9ef1dbeedc13d682fece4a58e1eda4cb0961a"   # 解析于 2026-09-24
BASE="https://raw.githubusercontent.com/google/material-design-icons/$MDI_SHA/symbols/web"
for name in "${ICONS[@]}"; do
  url="$BASE/$name/materialsymbolsoutlined/${name}_24px.svg"
  svg="$(curl -fsSL "$url")" || { echo "下载失败: $url" >&2; exit 1; }
  # 断言恰好 1 个 <path>:多 path 时 greedy sed 会静默只取最后一个
  cnt="$(printf '%s' "$svg" | grep -o '<path' | wc -l | tr -d ' ')"
  [ "$cnt" = "1" ] || { echo "$name 的 <path> 数量为 $cnt,非 1 ⇒ 脚本需适配" >&2; exit 1; }
  d="$(printf '%s' "$svg" | grep -o 'd="[^"]*"' | head -1 | sed 's/^d="//; s/"$//')"
  [ -n "$d" ] || { echo "pathData 解析失败: $name" >&2; exit 1; }
  cat > "$OUT/ic_ms_$name.xml" <<EOF
<?xml version="1.0" encoding="utf-8"?>
<!-- Material Symbols Outlined: $name (Apache-2.0, 署名见「关于」页)。由 tools/gen-material-icons.sh 生成, 勿手改。 -->
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="24dp"
    android:height="24dp"
    android:viewportWidth="960"
    android:viewportHeight="960">
  <group android:translateY="960">
    <path android:fillColor="#FF000000" android:pathData="$d"/>
  </group>
</vector>
EOF
  echo "生成 ic_ms_$name.xml"
done
