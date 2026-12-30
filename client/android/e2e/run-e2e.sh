#!/usr/bin/env bash
# 真机端到端冒烟:本机 broker + adb reverse + debug APK + 前台 UI/后台通知/token 密文断言。
#
# 前置:1 台已连接真机(adb devices 可见)、go 可用、容器镜像 notice-android-rust-builder:latest 就绪、
#       宿主 9090/9091/9092 未被占用(TLS_WORLDLINE=1 另需 8443 空闲)。
# 用法:SERIAL=xxx SKIP_BUILD=1 bash client/android/e2e/run-e2e.sh
#      TLS_WORLDLINE=1 bash client/android/e2e/run-e2e.sh   # Task 16:test-tls-root .so + 世界线 CA,走 wss://localhost:8443
#
# 与实施计划原稿的差异(控制器裁定,详见 task-5-report.md §4):
#   - 不含 pm clear(用户真机数据不可逆):改用 am force-stop 保证 MainActivity.onCreate 重跑并重新注入配置;
#   - 每轮 uiautomator dump 先做阳性对照(必须含 package="com.notice.android"),否则该轮作废,
#     避免"dump 到桌面窗口 → 断言假通过";
#   - 通知断言按 NotificationRecord 块校验(标题必须落在 pkg=com.notice.android 的记录里);
#   - server/web/dist 缺失时生成占位页(go:embed 需要;该目录已 gitignore),保证脚本在干净 worktree 可跑;
#   - 第 4 步的配置注入会把真机 notice_cfg.xml 的 token 换成测试 token $TOKEN,脚本**没有**任何还原逻辑:
#     跑完 E2E 后须在 App 设置页把 token 改回真实值(第 9 步会再次走这条路),这是既知副作用。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
ADB="${ADB:-adb}"
PKG=com.notice.android
TOKEN=notice123
SERIAL="${SERIAL:-$("$ADB" devices | awk 'NR>1 && $2=="device"{print $1; exit}')}"
# ---- Task 16:离线 WSS 世界线模式 ----
# TLS_WORLDLINE=1:用 NOTICE_TEST_TLS_ROOT=1 构建(test-tls-root 让内核信任注入的 CA),
# 起 core/notice-mqtt/tests/tls_worldline.sh(wss:8443 + mqtts:8883),把世界线 CA 以单行 base64 注入,
# broker/http 都指向 localhost:8443(经 adb reverse)。
TLS_WORLDLINE="${TLS_WORLDLINE:-0}"
WORLDLINE_SCRIPT="$ROOT/core/notice-mqtt/tests/tls_worldline.sh"
WORLDLINE_UP=0
if [[ "$TLS_WORLDLINE" == "1" ]]; then
  BROKER_URL='wss://localhost:8443'
  HTTP_URL='https://localhost:8443'
  echo "TLS_WORLDLINE=1: broker=$BROKER_URL http=$HTTP_URL"
else
  BROKER_URL='tcp://127.0.0.1:9091'
  HTTP_URL='http://127.0.0.1:9090'
fi
ART="$ROOT/client/android/e2e/artifacts"
mkdir -p "$ART"
[[ -n "$SERIAL" ]] || { echo "FAIL: 未发现已连接设备"; exit 1; }

STAMP="$(date +%Y%m%d-%H%M%S)"     # 本轮运行标识:broker 日志/截图/留证文件名都带它,避免跨轮覆盖
TITLE="E2E-$RANDOM"
BODY="e2e-body-$TITLE"
TITLE2="$TITLE-bg"
BROKER_PID=""
# Task 16:世界线随脚本退出必停(成功/失败/中断都走 EXIT trap),不留 notice-worldline-* 容器占着 8443。
cleanup() {
  [[ -n "$BROKER_PID" ]] && kill "$BROKER_PID" 2>/dev/null || true
  if [[ "$WORLDLINE_UP" == "1" ]]; then
    bash "$WORLDLINE_SCRIPT" down || echo "WARN: 世界线 down 失败(见上方输出)" >&2
  fi
}
trap cleanup EXIT

echo "== 1/9 启动本机 broker(9090/9091) =="
# 先停旧进程(确定性措施:构建窗口内不跑上一次会话残留的 App,让每轮从干净进程开始)。
# 历史背景:这行最早是为规避 core 的 FFI 占位实例缺陷 —— connect() 失败时不替换 self.mqtt,残留
# 默认 127.0.0.1:9091/空 token 的占位实例,被保活 force_reconnect 驱动后无限重试 → 10 次认证失败
# 把 IP 127.0.0.1 打进 15min 限流(连带 webhook 被拒)。
# **该缺陷已在 core 修复**(未配置不拨号;connect 失败也保留带真实配置的实例,见 core-fix-report.md),
# 实测去掉本行后 E2E 仍 PASS 且 broker 侧 0 次认证失败;保留它只为运行确定性。
"$ADB" -s "$SERIAL" shell am force-stop "$PKG" || true
PORTS=(9090 9091 9092)                 # 端口前置检查:被占用就失败,别把别人的 broker 误认为本次就绪
[[ "$TLS_WORLDLINE" == "1" ]] && PORTS+=(8443)
for p in "${PORTS[@]}"; do
  if (exec 3<>"/dev/tcp/127.0.0.1/$p") 2>/dev/null; then
    echo "FAIL: 端口 $p 已被占用(先停掉已有 broker/世界线)"; exit 1
  fi
done
if [[ ! -f "$ROOT/server/web/dist/index.html" ]]; then
  echo "WARN: server/web/dist 缺失 → 生成占位页(仅保证 go:embed 可编译,E2E 不使用 Web UI)"
  mkdir -p "$ROOT/server/web/dist"
  printf '<!doctype html><meta charset="utf-8"><title>notice e2e placeholder</title>\n' > "$ROOT/server/web/dist/index.html"
fi
if [[ ! -x "$ROOT/server/notice-server" ]]; then
  (cd "$ROOT/server" && go build -o notice-server .)
fi
(cd "$ROOT/server" && exec ./notice-server >"$ART/broker-$STAMP.log" 2>&1) &
BROKER_PID=$!                     # exec 保证 $! 是 server 本体,cleanup 杀得干净
for _ in $(seq 1 30); do curl -sf http://127.0.0.1:9090/health >/dev/null && break; sleep 1; done
curl -sf http://127.0.0.1:9090/health >/dev/null || { echo "FAIL: broker 未就绪(见 artifacts/broker-$STAMP.log)"; exit 1; }
echo "PASS: broker 就绪(pid=$BROKER_PID)"

if [[ "$TLS_WORLDLINE" == "1" ]]; then
  echo "== 1b/9 启动 TLS 世界线(wss:8443 + mqtts:8883) =="
  # B1:先置位再 up。up 会先 docker run 两个容器、再做就绪自检后才退出;若自检失败脚本就在此行
  # 以非 0 退出,而标志若仍为 0,EXIT trap 不会 down ⇒ 容器泄漏并占着 8883/8443。
  # 先置位即保证第 48 行承诺的"成功/失败/中断都会停"对 up 中途失败同样成立。
  WORLDLINE_UP=1
  bash "$WORLDLINE_SCRIPT" up
fi

echo "== 2/9 设备反向端口映射 =="
"$ADB" -s "$SERIAL" reverse "tcp:9090" "tcp:9090"
"$ADB" -s "$SERIAL" reverse "tcp:9091" "tcp:9091"
if [[ "$TLS_WORLDLINE" == "1" ]]; then
  "$ADB" -s "$SERIAL" reverse "tcp:8443" "tcp:8443"   # wss/https 经世界线回本机 8443
fi

echo "== 3/9 构建 + 安装 debug APK =="
APK="$ROOT/client/android/app/build/outputs/apk/debug/app-debug.apk"
if [[ "${SKIP_BUILD:-0}" != "1" ]]; then
  if [[ "$TLS_WORLDLINE" == "1" ]]; then
    # 必须带 test-tls-root:否则注入的 CA 被内核忽略,wss 自签证书校验必然失败。
    NOTICE_TEST_TLS_ROOT=1 bash "$ROOT/client/android/build-all.sh"
  else
    bash "$ROOT/client/android/build-all.sh"
  fi
fi
[[ -f "$APK" ]] || { echo "FAIL: 未找到 APK($APK)"; exit 1; }
"$ADB" -s "$SERIAL" install -r "$APK" >/dev/null

echo "== 4/9 停旧进程 + 授予通知权限 + 注入 E2E 配置启动 =="
# 不删除/不重置用户数据(禁止 pm clear):只 force-stop 保证 onCreate 重跑、配置重新注入。
"$ADB" -s "$SERIAL" shell am force-stop "$PKG"
# Android 13+ 需显式授予通知权限(API<33 自动具有);必须在 am start 之前授予,
# 否则首启的运行时权限对话框会盖住列表,导致后续 uiautomator dump 断言失败。
SDK="$("$ADB" -s "$SERIAL" shell getprop ro.build.version.sdk | tr -d '\r')"
if [[ "$SDK" -ge 33 ]]; then
  "$ADB" -s "$SERIAL" shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS
fi
# Task 16/B2:注入前清 logcat —— 第 9 步的 organize 前置断言要证明"本轮注入",而非上次运行残留。
# B2:清失败必须硬失败。旧写法 `|| true` 吞错:logcat 清不掉时,第 9 步 (b) 会被上一次运行残留的
# "config injected ... organize=flat" 命中而假 PASS。没有可信的"本轮起点"就直接 FAIL。
"$ADB" -s "$SERIAL" logcat -c || { echo "FAIL: logcat -c 失败,无法保证第 9 步断言只命中本轮注入(上次运行日志会污染判定)"; exit 1; }
START_EXTRAS=(--ez notice_e2e_enable true
  --es notice_e2e_broker "$BROKER_URL" --es notice_e2e_http "$HTTP_URL"
  --es notice_e2e_organize flat --es notice_e2e_token "$TOKEN" --es notice_e2e_topic 'notice/#')
if [[ "$TLS_WORLDLINE" == "1" ]]; then
  CA_PEM="$ROOT/core/notice-mqtt/tests/.worldline/ca.pem"
  [[ -f "$CA_PEM" ]] || { echo "FAIL: 世界线 CA 不存在($CA_PEM);世界线未就绪?"; exit 1; }
  # 多行 PEM 经 adb --es 会被截断,必须压成单行 base64;App 侧再 Base64.decode 回 PEM。
  CA_B64="$(base64 -w0 < "$CA_PEM")"
  START_EXTRAS+=(--es notice_e2e_ca_pem_b64 "$CA_B64")
  echo "  注入世界线 CA 单行 base64(${#CA_B64} 字符)"
fi
"$ADB" -s "$SERIAL" shell am start -n "$PKG/.MainActivity" "${START_EXTRAS[@]}" >/dev/null
sleep 3
# Task 16/B2:落盘本轮注入日志(第 9 步据此断言 organize=flat 来自本轮,而不是只信 prefs 残留)。
"$ADB" -s "$SERIAL" logcat -d -t 4000 > "$ART/logcat-inject-$STAMP.txt" 2>/dev/null || true

# uiautomator dump 阳性对照:确认 dump 属于本 App 窗口(否则可能是桌面/通知栏 → 断言无意义)。
# 注意:无论成败都先把 dump 内容打到 stdout —— 失败分支(return 2)下调用方仍能拿到内容落盘留证;
# 若只在成功分支输出,ui-control-*.xml 会是 0 字节(与 README/报告"留下失败 dump"的声明不符)。
dump_app_xml() {
  "$ADB" -s "$SERIAL" shell uiautomator dump /sdcard/e2e.xml >/dev/null 2>&1 || true
  local xml
  xml="$("$ADB" -s "$SERIAL" shell cat /sdcard/e2e.xml 2>/dev/null || true)"
  printf '%s' "$xml"
  echo "$xml" | grep -q 'package="com.notice.android"' || return 2
}

# 通知断言阳性对照:标题必须落在 pkg=com.notice.android 的 NotificationRecord 块内。
notif_dump_has_title() {   # $1=dumpsys 文件 $2=标题
  awk -v t="$2" '
    /NotificationRecord\(/ { inapp = ($0 ~ /pkg=com\.notice\.android/) }
    inapp && index($0, t) { found = 1 }
    END { exit(found ? 0 : 1) }
  ' "$1"
}

# 发布 + 轮询断言:启动瞬间 MQTT 可能尚未订阅完(消息非 retain,发早了会丢),
# 故最多 6 轮 × 5s;每轮用**唯一** body —— 仓储按 topic|content 指纹 + **5s 时间窗**(2026-09-30 起)去重,
# **窗口内**重复同一条会被 SKIP;**窗外**重复会被当新消息(所以脚本仍每轮发唯一正文,避免撞窗口内判重)。
push_and_wait() {   # $1=title $2=body $3=ui|notification $4=步骤前缀(留证文件名用,避免 $i 跨步骤覆盖)
  local title="$1" body="$2" channel="$3" step="$4"
  local i body_i xml rc
  for i in $(seq 1 6); do
    body_i="$body-$i"
    curl -sf -X POST http://127.0.0.1:9090/webhook \
      -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
      -d "{\"title\":\"$title\",\"content\":\"$body_i\"}" >/dev/null
    sleep 5
    if [[ "$channel" == "ui" ]]; then
      if xml="$(dump_app_xml)"; then
        echo "$xml" | grep -q -- "$body_i" && return 0
        echo "  第 $i 轮:dump 是本 App 窗口但未见 $body_i,继续重试"
      else
        rc=$?
        echo "  第 $i 轮:阳性对照失败(rc=$rc;dump 不含 package=com.notice.android),本轮作废"
        printf '%s' "$xml" > "$ART/ui-control-$step-$i.xml" 2>/dev/null || true
      fi
    else
      "$ADB" -s "$SERIAL" shell dumpsys notification --noredact > "$ART/notif-last-$step.txt" 2>/dev/null || true
      if notif_dump_has_title "$ART/notif-last-$step.txt" "$title"; then return 0; fi
      echo "  第 $i 轮:通知里未见标题 $title,继续重试"
    fi
  done
  # 失败留证:通知全量 + 最近日志,便于定位(前台/后台判定、权限、连接状态)
  "$ADB" -s "$SERIAL" shell dumpsys notification --noredact > "$ART/notif-fail-$step-$i.txt" 2>/dev/null || true
  "$ADB" -s "$SERIAL" logcat -d -t 500 > "$ART/logcat-fail-$step-$i.txt" 2>/dev/null || true
  return 1
}

echo "== 5/9 前台收消息(UI 断言;阳性对照 package=com.notice.android) =="
push_and_wait "$TITLE" "$BODY" ui step5 || { echo "FAIL: 前台未收到消息($BODY)"; exit 1; }
echo "PASS: 前台收到消息"

echo "== 6/9 后台收消息(通知断言) =="
"$ADB" -s "$SERIAL" shell input keyevent 3   # HOME
sleep 3
push_and_wait "$TITLE2" "$BODY-bg" notification step6 || { echo "FAIL: 后台未弹通知($TITLE2)"; exit 1; }
echo "PASS: 后台弹出通知"

echo "== 7/9 token 密文落盘(先正后负) =="
"$ADB" -s "$SERIAL" shell run-as "$PKG" cat "shared_prefs/notice_cfg.xml" | grep -q "token_enc" \
  || { echo "FAIL: token_enc 未落盘(加密链路未跑通)"; exit 1; }
if "$ADB" -s "$SERIAL" shell run-as "$PKG" cat "shared_prefs/notice_cfg.xml" | grep -q "$TOKEN"; then
  echo "FAIL: token 明文落盘"; exit 1
fi
echo "PASS: token 已密文落盘且无明文"

echo "== 8/9 截图存档 =="
"$ADB" -s "$SERIAL" exec-out screencap -p > "$ART/e2e-$STAMP.png"

# 第 9 步前置可判定断言(两重):本步靠 webhook 发图 + 前台渲染;若 organize 仍是会话列表(conv),
# 正文不会渲染成块级 ImageView、/api/res 成功读不增长 → 假失败。
# (a) 落盘值确为 flat;(b) **本轮** logcat 出现 "config injected ... organize=flat"。
# 为何选 (b) 而不是"注入前清键":prefs 清键需要删整份 shared_prefs/notice_cfg.xml(会连带清掉用户
# token/主题),破坏性高于本断言所需,也违背脚本"不 pm clear"的既定约束;而 logcat 断言直接绑定本轮
# 注入动作 —— extras 不完整时注入整块跳过(E2eLaunchConfig 打 WARN),上次残留的 flat 会骗过 (a)。
"$ADB" -s "$SERIAL" shell run-as "$PKG" cat shared_prefs/notice_cfg.xml | grep -q 'name="organize">flat<' \
  || { echo "FAIL: organize 未注入为 flat(第 9 步会走会话列表模式假失败)"; exit 1; }
grep -q 'config injected.*organize=flat' "$ART/logcat-inject-$STAMP.txt" \
  || { echo "FAIL: 本轮 logcat 无 config injected ... organize=flat(注入可能被跳过;见 $ART/logcat-inject-$STAMP.txt)"; exit 1; }

echo "== 9/9 资源真加载 + 停机后无新增成功读(服务端成功读计数) =="
# 口径:不断言像素,只断言服务端 /api/res/ 的**成功读请求计数**(notice_http_requests_total)。
# 为什么可用:app 在 A2 下把正文里的资源图片渲染成块级 ImageView,取图仍走 Coil + 资源 id 缓存键;
# 因此"图片是否真的被取"在服务端留下痕迹,不需要引入任何图像工具(像素判定见 spec §10.3/§15.6 的 Task 10)。
#
# 本步能证明 / 不能证明什么(与 spec §11 未验证项一致):
#   能:第 (3) 段证明"收到含资源 URL 的消息后确有一次**新的成功服务端读**";
#   不能:第 (4) 段只证明"停机后没有新的成功服务端读",**不能**证明"Coil 磁盘缓存命中 = 免网络"
#        —— 缓存命中与"请求根本发不出去"在服务端表现相同,也区分不了内存缓存与磁盘缓存。
#
# ⚠️ 本步会再次走第 4 步的注入路径:把真机 token 换成测试 token $TOKEN(脚本无还原逻辑),
#    跑完 E2E 需在 App 设置页把 token 改回真实值。
#
# 前置断言:resource.enabled 默认 true,/api/res 与 /metrics 都要求 Bearer Token(实测 401/200),
# 故下面所有 curl 都带 $TOKEN。metrics 标签实测为 route="/api/res/"(不是 /api/res/xxx)。
md_res_reads() {   # 服务端已成功处理的资源读请求数(200);取的是**计数器数值**,不是匹配行数
  # 失败(curl 连不上 / 非 200)时先向 stderr 打一行原因,再按 0 返回 —— 避免旧版把 401/停机一并
  # 压成 0,失败现场只剩 before=0 after=0,分不清是 token 失效、端点写错还是 broker 根本不在。
  local resp code errf n
  errf="${TMPDIR:-/tmp}/notice-e2e-metrics-$$.err"
  if ! resp="$(curl -sS -H "Authorization: Bearer $TOKEN" -w '\n__HTTP__%{http_code}' \
        http://127.0.0.1:9090/metrics 2>"$errf")"; then
    echo "WARN: /metrics 请求失败(broker 未运行或端点不可达),按 0 计;curl 报错:" >&2
    [[ -s "$errf" ]] && sed 's/^/  /' "$errf" >&2
    rm -f "$errf"
    echo 0
    return 0
  fi
  rm -f "$errf"
  code="${resp##*__HTTP__}"
  if [[ "$code" != "200" ]]; then
    echo "WARN: /metrics 返回 HTTP $code(预期 200;token 失效或端点异常),按 0 计" >&2
    echo 0
    return 0
  fi
  # Prometheus 文本格式里,每个标签组合占**一行**:`<metric>{<labels>} <value>`。
  # 必须取 `}` 之后的**数值**;旧写法 `grep -c '<整行前缀>'` 数的是**匹配行数**,恒为 0/1,
  # 永远拿不到 `...} 7` 里的 7 —— 后果是第 (3) 段的 `after > before` 退化成
  # 「这一行 before 时不存在、after 时存在」,只要该 broker 进程内此前发生过任何 /api/res 200
  # 就会**假 FAIL**(明明取图成功)。sed 的 BRE 里 `/` 需转义;无匹配时输出空 ⇒ 回落 0。
  n="$(printf '%s\n' "${resp%__HTTP__*}" \
    | sed -n 's/^notice_http_requests_total{method="GET",route="\/api\/res\/",status="200"} //p' \
    | sed -n '1p')"
  echo "${n:-0}"
}

# (1) 造一张**合法可解码**的 1x1 PNG(275 字节,调色板单色 #CFE0F5),再在 IEND 之后追加 16 字节随机数据。
#     该字面量经 ImageMagick / Java ImageIO / Go image/png 三个解码器验证可解码;
#     旧字面量(70 字节)的 IDAT CRC 与 zlib Adler-32 均不符、四类解码器全拒(仅 image/identify
#     读头部时会误报通过),已替换 —— 否则真机 Coil 会 GET 成功但解码失败、脚本仍 PASS 而图不渲染。
#     为什么要每次唯一:资源 id 是**内容寻址**的(sha256 前 16 字节),固定内容的 70 字节 PNG 每次都
#     得到同一个 id、同一个 Coil diskCacheKey;而 `install -r` 保留 app 数据与 Coil 磁盘缓存,
#     README 又把 SKIP_BUILD=1 重跑列为支持用法 ⇒ 重跑会命中磁盘缓存、第 (3) 段「必须产生一次新的
#     成功读」不成立 ⇒ 假 FAIL。追加的字节落在 IEND 之后,解码器读到 IEND 即停,不破坏 PNG 结构,
#     只改变内容哈希(这正是本步要的资源 id 变化)。
#     上传后从 JSON 信封里取 url 字段。**不用 python3**:grep -o + sed。
PNG_PATH="${TMPDIR:-/tmp}/notice-e2e-${STAMP}.png"
printf '%s' \
  'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABAQMAAAAl21bKAAAABGdBTUEAALGPC/xhBQAAACBjSFJNAAB6JgAAgIQAAPoAAACA6AAAdTAAAOpgAAA6mAAAF3CculE8AAAABlBMVEXP4PX////cCxL2AAAAAWJLR0QB/wIt3gAAAAd0SU1FB+oJEwgyM2gEbJsAAAAKSURBVAjXY2AAAAACAAHiIbwzAAAAJXRFWHRkYXRlOmNyZWF0ZQAyMDI2LTA5LTE5VDA4OjUwOjUxKzAwOjAwPzAezQAAACV0RVh0ZGF0ZTptb2RpZnkAMjAyNi0wOS0xOVQwODo1MDo1MSswMDowME5tpnEAAAAASUVORK5CYII=' \
  | base64 -d > "$PNG_PATH"
head -c 16 /dev/urandom >> "$PNG_PATH"
[ -s "$PNG_PATH" ] || { echo "FAIL: 未能生成测试 PNG($PNG_PATH)"; exit 1; }
# set -euo pipefail 下,grep 无命中 / head 触发 SIGPIPE 会让命令替换直接失败并静默 exit 1,
# 使下面那句 FAIL 成为死代码(用户只看到无消息的非 0 退出)。故:响应先落变量,两端都显式判失败
# 并打印响应;取第一行改用 sed -n '1p'(读完全量输入,不像 head 那样提前关管道惹 SIGPIPE)。
if ! UPLOAD_RESP="$(curl -sS -H "Authorization: Bearer $TOKEN" -F "file=@$PNG_PATH;type=image/png" \
      http://127.0.0.1:9090/api/res 2>&1)"; then
  echo "FAIL: 资源上传请求失败(curl 非 0 退出);响应/错误: $UPLOAD_RESP"; exit 1
fi
RES_URL="$(printf '%s' "$UPLOAD_RESP" \
  | grep -o '"url":"[^"]*"' | sed -n '1p' | sed 's/^"url":"//; s/"$//')" || \
  { echo "FAIL: 上传未返回资源 url(响应无 url 字段或上传被拒);响应: $UPLOAD_RESP"; exit 1; }
[[ "$RES_URL" == *"/api/res/"* ]] || { echo "FAIL: 上传未返回资源 url(响应无 url 字段或上传被拒);响应: $UPLOAD_RESP"; exit 1; }
echo "  资源 url: $RES_URL"

# (2) 发一条**唯一**正文(带随机标记,避开仓储 topic|content 指纹去重),正文含 ![alt](资源 url)
IMG_MSG="E2E-IMG-$RANDOM"
curl -sf -X POST http://127.0.0.1:9090/webhook \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d "{\"title\":\"$IMG_MSG\",\"content\":\"$IMG_MSG ![]($RES_URL)\"}" >/dev/null
sleep 6
before="$(md_res_reads)"
# (3) 把 App 拉回前台并重进主界面,让它解绑/重绑正文 => 真取图,计数应当增加
"$ADB" -s "$SERIAL" shell am start -n "$PKG/.MainActivity" >/dev/null
sleep 6
after="$(md_res_reads)"
[ "$after" -gt "$before" ] || { echo "FAIL: /api/res 成功读计数未增加(before=$before after=$after)"; exit 1; }
echo "PASS: 图片真加载(服务端成功读计数 $before -> $after)"

# (4) 停机后重进页面,成功读计数不应再增加 —— 只能证明"停机后没有新的成功服务端读"。
#     停机后 /metrics 本身已不可达,mid 与 after_stop 都会按 0 计(md_res_reads 会往 stderr 打原因),
#     因此在有无磁盘缓存两种情况下本段都会通过:它**不能**证明"Coil 磁盘缓存命中 = 免网络"
#     (缓存命中与"请求根本发不出去"在服务端表现相同),也区分不了内存缓存与磁盘缓存。
#     该条已列入 spec §11 未验证项;判定方式按计划/spec §10.3 保持,不在本期加强。
kill "$BROKER_PID" 2>/dev/null || true
BROKER_PID=""   # 关键:清空 PID,否则 trap cleanup EXIT 会对已死 pid 再 kill 一次(有 set -e 时这一步会中断脚本)
sleep 2
mid="$(md_res_reads)"
"$ADB" -s "$SERIAL" shell am start -n "$PKG/.MainActivity" >/dev/null
sleep 6
after_stop="$(md_res_reads)"
echo "== 9/9 资源:成功读计数 $before -> $after,停机后 $mid -> $after_stop =="
# 注意:本步只能证明"停机后没有新的**成功**服务端读"(缓存命中或请求根本发不出去都会如此),
# 不能证明缓存命中**免网络**(见 §11 未验证项),故只断言 while-down 不增长。
[ "$after_stop" -eq "$mid" ] || {
  echo "FAIL: broker 停机后成功读计数仍在增加(mid=$mid after_stop=$after_stop)"; exit 1; }
echo "PASS: 停机后无新增成功资源读(mid=$mid after_stop=$after_stop)"
# 证据图:第 9 步结束时的页面状态(第 8 步的截图在前,这里补一张带资源渲染的)
"$ADB" -s "$SERIAL" exec-out screencap -p > "$ART/e2e-$STAMP-res.png"
echo "E2E PASS  (artifacts: $ART)"
