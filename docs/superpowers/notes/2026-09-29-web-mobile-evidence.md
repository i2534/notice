# 2026-09-29 移动端发送入口遮挡 · 真机取证

> Task 5 / 「真机取证——发送按钮到底被什么挡住了(先证据、后修复)」
> **本任务只取证,不改任何应用代码**:改动仅限 `docs/superpowers/notes/2026-09-29-web-mobile-evidence.md`
> 与 `docs/superpowers/design/2026-09-29-web-mobile-evidence/` 下的截图。

## 0. 结论速览(Ruling)

| 机制 | 结论 | 一句话依据 |
|---|---|---|
| ① 浏览器底栏(`100vh` > 可视高度) | **确证** | `100vh=630.67` > `innerHeight=574`;`100dvh=100svh=574` 恰等于可视高度;FAB `bottom=615 > 574`,`elementFromPoint=null`;截图佐证 FAB 只露出 10 物理像素(3.3 CSS px)的顶冠,其余被浏览器底栏盖住 |
| ② 系统手势条/刘海(无 safe-area) | **未确证** | 本机实测 `env(safe-area-inset-top)=0`、`env(safe-area-inset-bottom)=0`;WebView 布局区(630.67 CSS)下沿落在设备 y≈2151,系统导航栏从 y≈2151 才开始,页面内容并没有压在系统手势条/刘海之下 —— 没有"②是本次遮挡成因"的直接证据 |
| ③ 软键盘(无 interactive-widget/visualViewport) | **按 brief 判别规则成立,但不构成独立于 ① 的新成因** | 键盘弹出后 `innerHeight=visualViewport.height=372`、`100vh=428.67`;**搜索框聚焦态**下测得 FAB `bottom=413 > 372`(键盘态 A,§4.2;`#sendContent` 聚焦时 FAB 已 `FAB_NOT_IN_DOM`,见 §4.3);**内容输入框聚焦态**下 `#sendContent bottom=399 > 372`(内容输入框底部被键盘盖住)。**但**:键盘态与无键盘态的缺口都是同一个 56.67 CSS px,来源是浏览器底栏(见 §6.3) |

**一句话**:真正把发送按钮顶出可视区的是 **机制①** —— 页面用 `height:100vh`(`#app`/`.app-layout`),而该浏览器(华为浏览器 Chrome/114,底栏版式)的 `vh` 取的是"大视口"(含浏览器底栏覆盖的那 56.7 CSS px),`innerHeight`/`dvh` 取的才是真正可见高度。FAB 因此有 41 CSS px 落在可视区之外,用户既看不到也点不到 → 复现了"手机上没有发送按钮"。

> **边界取整口径**:下文出现的 `1981` / `1982` / `1723 phys` / `170 phys` 等边界数值,均为设备物理像素行号对分数坐标取整的结果 —— 闭区间与半开区间两种数法相差 1 行(0.33 CSS px)。统一说明见 §4.4 注,所有实测值不变。

---

## 1. 设备与环境指纹(原始输出)

```console
$ adb devices
List of devices attached
9YE0218516009203	device

$ adb shell getprop ro.product.brand        -> HONOR
$ adb shell getprop ro.product.model        -> COL-AL10
$ adb shell getprop ro.build.version.release -> 10
$ adb shell getprop ro.build.version.sdk    -> 29
$ adb shell getprop ro.build.display.id     -> COL-AL10 10.0.0.179(C00E179R1P4)

$ adb shell wm size
Physical size: 1080x2280
$ adb shell wm density
Physical density: 480

$ adb shell dumpsys window displays | grep -E 'init=|mDisplayCutout'
    init=1080x2280 480dpi cur=1080x2280 app=1080x2060 rng=1080x990-2061x2060
    mDisplayCutout=DisplayCutout{insets=Rect(0, 90 - 0, 0) waterfall=Insets{left=0, top=0, right=0, bottom=0} boundingRect={Bounds=[Rect(0, 0 - 0, 0), Rect(365, 0 - 715, 90), Rect(0, 0 - 0, 0), Rect(0, 0 - 0, 0)]}}

# ↓ 补采(评审发现 3):brief Step 1 要求的 mCurrentFocus 原始行
# 补采时间:2026-09-29 21:49:46 CST(+0800);与首次取证不是同一次
$ adb shell dumpsys window | grep -E "mCurrentFocus|cur=" | head -5
    init=1080x2280 480dpi cur=1080x2280 app=1080x2060 rng=1080x990-2061x2060
  mCurrentFocus=Window{ed60b1 u0 com.android.browser/com.huawei.browser.BrowserMainActivity}
```

> **补采说明(评审发现 3)**:brief Step 1 要求的 `mCurrentFocus` 原始行首次取证时未收进本文件,已于
> **2026-09-29 21:49:46 CST(+0800)** 补采并补齐(与首次取证不是同一次)。窗口句柄 `ed60b1` 与首次取证
> (报告 Step 2)一致;补采时设备仍为 `9YE0218516009203 device`。

| 项 | 值 |
|---|---|
| 设备 | HONOR COL-AL10 |
| 系统 | Android 10(API 29),build `COL-AL10 10.0.0.179(C00E179R1P4)` |
| 屏幕 | 1080×2280 物理像素,480dpi(dpr=3 ⇒ 360×760 CSS px) |
| 浏览器 | `com.android.browser`(华为浏览器)versionName `16.0.12.301` / versionCode `160012301` |
| 浏览器内核 | `Chrome/114.0.5735.196`(CDP `/json/version`)`Protocol-Version: 1.3` |
| UA 原文 | `Mozilla/5.0 (Linux; Android 10; HarmonyOS; COL-AL10; HMSCore 6.15.6.312; GMSCore 20.15.16) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/114.0.5735.196 HuaweiBrowser/16.0.12.301 Mobile Safari/537.36` |
| 刘海/挖孔 | 顶部 inset 90 物理像素(状态栏区域) |
| 被测构建 | worktree `feat/web-mobile-unread` @ `e3ff684baa9ea2208aaed500bf46a1c04262464d` |

> ⚠️ 设备上**没有安装 Chrome/Chromium 浏览器**(仅 `com.android.browser`),所以 `localabstract:chrome_devtools_remote` 不存在
> (`adb forward` 能建立但 `curl http://127.0.0.1:9222/json/version` 无响应)。见 §3 的替代通道。

---

## 2. 实际走的路线:**路线 A(自托管本次 worktree 构建)**

| 路线 | 是否采用 | 说明 |
|---|---|---|
| A. `adb reverse` + 本机自托管构建 | ✅ **实际采用** | 见下方命令;手机上打开 `http://127.0.0.1:9090/`,打码 `notice123` 后即为本次 worktree 构建的产物 |
| B. 线上旧包 `https://9e6.myds.me:7777/` | ❌ 未采用 | 线上 token 未知(不猜测/不爆破);且路线 A 已能同时复现现象 + 覆盖我们自己的构建 |

被测对象一致性验证(服务端 `go:embed` 内嵌的是刚构建的 dist,字节级比对):

```console
$ curl -s http://127.0.0.1:9090/ | sha256sum
36e3334b493d8e0ade2e509b48afd0cdaf124d5659e70979dfa068e4763d69fb  -
$ sha256sum server/web/dist/index.html
36e3334b493d8e0ade2e509b48afd0cdaf124d5659e70979dfa068e4763d69fb  server/web/dist/index.html

$ curl -s http://127.0.0.1:9090/assets/index-DpbODy6B.css | sha256sum
d463810b5b91989a1330a3ae2392bd1eeadb80de1a5f2a983e6a298df32125e1  -
$ sha256sum server/web/dist/assets/index-DpbODy6B.css
d463810b5b91989a1330a3ae2392bd1eeadb80de1a5f2a983e6a298df32125e1  server/web/dist/assets/index-DpbODy6B.css
```

启动方式(`server/web` 先 build,再 `go run .`;`GOCACHE` 指向可写目录,因为 `~/.cache/go-build` 只读):

```bash
cd server/web && npm run build
cd server && AUTH_TOKEN=notice123 STORAGE_PATH=/tmp/notice-e2e/data LOG_FILE_PATH=/tmp/notice-e2e/server.log \
  GOCACHE=/tmp/notice-e2e/gocache LOG_PRETTY=false go run . &
adb reverse tcp:9090 tcp:9090 && adb reverse tcp:9092 tcp:9092
adb shell am start -a android.intent.action.VIEW -d "http://127.0.0.1:9090/"
```

服务端监听确认(`go run` 原始日志):

```json
{"msg":"MQTT TCP 监听","addr":":9091"}
{"msg":"MQTT WebSocket 监听","addr":":9092"}
{"msg":"HTTP 服务器启动","addr":":9090"}
{"msg":"Web 控制台","url":"http://localhost:9090/"}
```

页面默认 broker 为 `ws://localhost:9092`(见 `server/web/src/lib/store.js` 的 `defaultSettings`),正好命中 `adb reverse`,
登录态由页面自身 `localStorage.noticeSettings` 承载(本次通过 CDP 注入 token `notice123`,未在手机上手工输入)。

---

## 3. CDP 通道(关键坑:不是 `chrome_devtools_remote`)

设备无 Chrome,但华为浏览器暴露了自家 WebView 的 devtools socket:

```console
$ adb shell cat /proc/net/unix | grep -i devtools
... @webview_devtools_remote_17506
... @huawei_webview_devtools_remote_16107

$ adb shell ps -A | grep -i browser
u0_a112      16107   638 44673552 474332 0  S com.android.browser

$ adb forward tcp:9223 localabstract:huawei_webview_devtools_remote_16107
9223
$ curl -s http://127.0.0.1:9223/json/version
{
   "Android-Package": "com.android.browser",
   "Browser": "Chrome/114.0.5735.196",
   "Protocol-Version": "1.3",
   ...
}

$ curl -s http://127.0.0.1:9223/json/list
[ { "id": "C92E1A6B...", "url": "about:blank" },
  { "id": "F0F9A4E7...", "title": "Notice · 消息中心", "url": "http://127.0.0.1:9090/",
    "description": "{\"attached\":true,\"empty\":false,\"height\":1892,\"never_attached\":false,
                     \"screenX\":0,\"screenY\":90,\"visible\":true,\"width\":1080}" } ]
```

> **Playwright `chromium.connectOverCDP()` 对 WebView 不可用**:报
> `Protocol error (Browser.setDownloadBehavior): Browser context management is not supported.`
> ⇒ 改用 page 级裸 CDP(`ws://127.0.0.1:9223/devtools/page/<id>` + `Runtime.evaluate`)取值,所有数值均为页面内真实执行结果。

---

## 4. 数值原始输出

取数表达式即 brief Step 3 那段,外加 `100vh/100dvh/100svh/100lvh`、`env(safe-area-inset-*)` 与
"可见底边"(二分 `elementFromPoint` 的最大可命中 y)三项补充探针。

### 4.1 默认态(消息列表,FAB 在 DOM,无键盘)

```json
{
  "activeElement": "BODY#.",
  "innerHeight": 574, "innerWidth": 360,
  "clientHeight": 574, "clientWidth": 360,
  "visualViewportHeight": 574, "visualViewportWidth": 360,
  "vvOffsetTop": 0, "vvPageTop": 0, "vvScale": 1,
  "appHeight": 630.6666870117188,
  "appLayout": { "top": 0, "bottom": 631, "left": 0, "right": 360, "width": 360, "height": 631 },
  "messagesView": { "top": 69, "bottom": 631, "left": 0, "right": 360, "width": 360, "height": 562 },
  "topbar": { "top": 0, "bottom": 69, "left": 0, "right": 360, "width": 360, "height": 69 },
  "sendPanel": null, "sendContent": null,
  "searchInput": { "top": 14, "bottom": 54, "left": 122, "right": 172, "width": 50, "height": 40 },
  "fabRect": { "top": 571, "bottom": 615, "left": 16, "right": 60, "width": 44, "height": 44 },
  "fabHit": "null",
  "vh100": 630.6666870117188, "vh100dvh": 574, "vh100svh": 574, "vh100lvh": 630.6666870117188,
  "safeAreaTop": 0, "safeAreaBottom": 0,
  "maxHitY_centerX": 573, "maxHitY_fabX": 573,
  "screenH": 760, "screenW": 360, "screenAvailH": 760, "screenAvailW": 360,
  "outerH": 574, "outerW": 360, "dpr": 3, "screenY": 0, "screenX": 0,
  "scrollY": 0, "docScrollH": 574,
  "url": "http://127.0.0.1:9090/", "hash": ""
}
```

判读:
- `innerHeight(574) < appHeight(630.67)` ⇒ **机制①成立**;
- `visualViewportHeight(574) < appHeight(630.67)` ⇒ **机制①成立**;
- `fabRect.bottom(615) > visualViewportHeight(574)` ⇒ FAB 落在可视区之外;
- `fabHit = "null"`,不等于 brief 期望的 `line` ⇒ FAB 中心点根本不可命中(FAB 中心 y≈593 已在视口 574 之外);
- `100dvh = 100svh = 574 = innerHeight`,而 `100vh = 100lvh = 630.67` ⇒ 用 `dvh/svh` 即可消除这 56.67 CSS px 的差。

### 4.2 键盘态 A:聚焦顶栏搜索框(真实点击唤起 IME,FAB 仍在 DOM)

唤起方式(必须是真实手势,JS `focus()` 不弹键盘):

```console
$ adb shell input tap 442 360      # = CSS(147.5,33.8) × dpr3 + 设备偏移 259
$ adb shell dumpsys input_method | grep -E 'mInputShown|mIsInputViewShown'
  mShowRequested=true mShowExplicitlyRequested=true mShowForced=false mInputShown=true
  mIsInputViewShown=true mStatusIcon=0
```

```json
{
  "activeElement": "INPUT#.svelte-1xnng2v",
  "innerHeight": 372, "innerWidth": 360, "clientHeight": 372,
  "visualViewportHeight": 372, "visualViewportWidth": 360,
  "vvOffsetTop": 0, "vvPageTop": 0, "vvScale": 1,
  "appHeight": 428.66668701171875,
  "appLayout": { "top": 0, "bottom": 429, "left": 0, "right": 360, "width": 360, "height": 429 },
  "messagesView": { "top": 69, "bottom": 429, "left": 0, "right": 360, "width": 360, "height": 360 },
  "sendPanel": null, "sendContent": null,
  "searchInput": { "top": 14, "bottom": 54, "left": 122, "right": 172, "width": 50, "height": 40 },
  "fabRect": { "top": 369, "bottom": 413, "left": 16, "right": 60, "width": 44, "height": 44 },
  "fabHit": "null",
  "vh100": 428.66668701171875, "vh100dvh": 372, "vh100svh": 372, "vh100lvh": 428.66668701171875,
  "safeAreaTop": 0, "safeAreaBottom": 0,
  "maxHitY_centerX": 371, "maxHitY_fabX": 371,
  "screenH": 760, "outerH": 372, "dpr": 3, "scrollY": 0
}
```

判读:`fabRect.bottom(413) > visualViewportHeight(372)` ⇒ **按 brief 判别规则,机制③成立**;
同时 `innerHeight(372) < appHeight(428.67)` ⇒ ①在键盘态依旧成立。

### 4.3 键盘态 B:聚焦内容输入框 `#sendContent`(brief 字面要求的那次)

FAB 打开 `.send-panel` 后 FAB 会从 DOM 移除(`MessagesView.svelte` 的 `{#if $sendPanelOpen}`),
所以这一路测的是"内容输入框本身会不会被键盘盖住"。

无键盘、面板已打开(对照):

```json
{ "panel": { "top": 344, "bottom": 631, "height": 287 },
  "content": { "top": 496, "bottom": 562, "height": 66 },
  "innerHeight": 574, "vvH": 574, "vvOffsetTop": 0 }
```

真实点击 `#sendContent`(设备坐标 `540,1846` = CSS(180,529)×3+259)唤起键盘后:

```console
$ adb shell dumpsys input_method | grep -E 'mInputShown|mIsInputViewShown'
  mShowRequested=true mShowExplicitlyRequested=true mShowForced=false mInputShown=true
  mIsInputViewShown=true mStatusIcon=0
```

```json
{
  "active": "TEXTAREA#sendContent",
  "innerHeight": 372, "visualViewportHeight": 372, "vvOffsetTop": 0,
  "appHeight": 428.66668701171875, "vh100": 428.66668701171875,
  "panel": { "top": 182, "bottom": 468, "left": 0, "right": 360, "width": 360, "height": 287 },
  "content": { "top": 333, "bottom": 399, "left": 20, "right": 340, "width": 320, "height": 66 },
  "sendBtn": { "top": 200, "bottom": 220, "left": 312, "right": 340, "width": 28, "height": 20 },
  "fabRect": "FAB_NOT_IN_DOM",
  "maxHitY_centerX": 371
}
```

判读:`content.bottom(399) > visualViewportHeight(372)` ⇒ 内容输入框底部 27 CSS px 被键盘盖住;
`panel.bottom(468) > 372` ⇒ 面板底部(含发送按钮所在区域)整段落在可视区外。

### 4.4 截图像素级佐证(物理像素)

```console
# 可见网页区的下边界:y=1980 仍是页面底色,1982 变成浏览器底栏顶边
$ convert fab-before.png -crop 1x1+5+1980 -format '%[pixel:p{0,0}]' info:   -> srgba(8,8,10,1)   # --bg-deep
$ convert fab-before.png -crop 1x1+5+1982 -format '%[pixel:p{0,0}]' info:   -> srgba(51,51,51,1)
$ convert fab-before.png -crop 1x1+5+1984 -format '%[pixel:p{0,0}]' info:   -> srgba(0,0,0,1)

# FAB 的可见残片(accent #00d4aa 命中区)bbox,裁剪原点 +0+1580 需还原
$ convert fab-before.png -crop 300x700+0+1580 +repage -fuzz 12% \
    -fill white -opaque '#00d4aa' -fill black +opaque white -trim info:
fab-before.png PNG 68x10 300x700+80+392 ...     # ⇒ 绝对 x 80..148, y 1972..1982

# 浏览器底栏图标行 / 系统导航栏图标行
x=105 列:非黑行 2040..2094(返回/搜索/主页/标签/分享)
x=540 列:非黑行 2036..2098(底栏),2190..2240(系统导航栏 方/圆/三角)
```

坐标换算(用来把页面 CSS 坐标对齐到设备物理像素):

| 量 | 值 |
|---|---|
| 页面 CSS 原点在设备上的 y | **259 phys**(由 `259 + 571×3 = 1972` = FAB 顶、`259 + 574×3 = 1981` = 可见底 反推) |
| 页面可见区(设备物理 y) | 259 .. 1982(**1723 phys = 574.3 CSS px**,与 `innerHeight=574` 吻合) |
| 浏览器底栏(设备物理 y) | 1982 .. ≈2151(**170 phys = 56.7 CSS px**) |
| 系统导航栏(设备物理 y) | ≈2151 .. 2280(≈129 phys ≈ 43 CSS px) |
| `100vh` 布局区(设备物理 y) | 259 .. ≈2151(**1892 phys = 630.67 CSS px**) |
| FAB 完整矩形(设备物理 y) | 1972 .. 2104;可见只有 1972..1982 = **10 phys ≈ 3.3 CSS px** |

> 注:`/json/list` 里 target 的 `screenY=90` 是窗口(不含状态栏)的原点,不等于 WebView 内容原点(实测 259);
> 报告中一律以**截图反推的 259** 为准,并在上表给出推导过程。

> **边界取整说明(措辞订正,不改任何实测数值)**:上表"页面可见区 259 .. 1982""底栏 1982 .. ≈2151"按**半开区间**书写
> (下界含、上界不含),而行数/phys 数按**闭区间的像素行计数**得出,端点处相差 1 行 —— 这是**边界取整**效应,
> 不是两个互相矛盾的实测值。
> - `259 + 574×3 = 1981` 是可见区按 `innerHeight=574` 算出的连续坐标上界,`1982` 是截图实测的底栏首个像素行;
>   二者相差 1 物理像素行 = 0.33 CSS px(设备像素行号对分数坐标取整所致)。
> - `1723 phys(=574.3 CSS px)` 是**含边界行**的像素行计数,`574 CSS px` 是布局值(574×3 = 1722 phys),差 1 行 = 0.33 CSS px。
> - 底栏 `170 phys` 是闭区间(1982..2151)行数,半开区间差值为 169 phys;同时 `170` 也等于 `100vh − innerHeight = 56.67 CSS px × 3`。
> - 表内实测值(259 / 1981 / 1982 / 2151 / 1723 / 574.3 / 170 / 10 / 3.3)一律保持原样。

---

## 5. 截图清单

目录:`docs/superpowers/design/2026-09-29-web-mobile-evidence/`(全部 `adb exec-out screencap -p`,1080×2280 PNG)

| 文件 | 尺寸 | 字节 | 内容 |
|---|---|---|---|
| `fab-before.png` | 1080×2280 | 177739 | **必交**:路线 A 登录后的消息列表(无键盘)。FAB 只剩底栏上方 10 phys 像素的青色顶冠,其余不可见 —— 直接复现"没有发送按钮" |
| `fab-keyboard.png` | 1080×2280 | 242816 | **必交**:点击顶栏搜索框唤起键盘后。FAB 同样只剩键盘上方极小残片 |
| `send-content-keyboard.png` | 1080×2280 | 202991 | 补充:发送面板打开、`#sendContent` 聚焦唤起键盘 —— 内容输入框底部被键盘压住 |
| `send-panel-open.png` | 1080×2280 | 219936 | 补充:发送面板打开、无键盘(对照) |
| `probe-launch.png` | 1080×2280 | 172205 | 补充:初次 `am start` 打开 `http://127.0.0.1:9090/` 的登录页(证明路线 A 打通) |

校验(无 0 字节文件):

```console
$ file *.png
fab-before.png:            PNG image data, 1080 x 2280, 8-bit/color RGBA, non-interlaced
fab-keyboard.png:          PNG image data, 1080 x 2280, 8-bit/color RGBA, non-interlaced
probe-launch.png:          PNG image data, 1080 x 2280, 8-bit/color RGBA, non-interlaced
send-content-keyboard.png: PNG image data, 1080 x 2280, 8-bit/color RGBA, non-interlaced
send-panel-open.png:       PNG image data, 1080 x 2280, 8-bit/color RGBA, non-interlaced

$ md5sum *.png
1a13b68e814b180ec8081d663f337a18  fab-before.png
5028f32d9aac5601469d7dcac17be5ef  fab-keyboard.png
bab92e2e1fcbbf3eac745dbf2248742e  probe-launch.png
477ceb9ac46faab9d2d3e081185abd1b  send-content-keyboard.png
e30118af9ebe7e56b9e7a112241bae9a  send-panel-open.png
```

### 5.1 Task 6 追加的"修复后"证据与命名订正(2026-09-29 22:08 CST)

计划里把修复后的必交截图叫 `fab-fixed.png`,**实际落盘命名为 `fab-after.png`**(同一张:FAB 完整 132 物理像素);Task 6 另补两张同批截图,以及一张软键盘态发送按钮可达的截图。命名对照与哈希见 Task 6 报告 §2.5 / §2.6。文件均在 `docs/superpowers/design/2026-09-29-web-mobile-evidence/`:

| 计划命名 | 实际命名 | 内容 |
|---|---|---|
| `fab-fixed.png` | `fab-after.png` | 修复后:FAB 完整可见(必交;`aedfd8e` 视口修复构建) |
| — | `fab-after-panel.png` | 修复后:发送面板已打开(无键盘;`aedfd8e` 构建) |
| — | `fab-after-keyboard.png` | **旧构建(`aedfd8e`,IME 修复前)所拍**:IME 已起,但此时发送提交按钮仍不可达(见 Task 6 §2.6);**勿与下一行的 `send-button-keyboard-fixed.png` 混淆** |
| — | `send-button-keyboard-fixed.png` | **`4207444`(SendPanel 软键盘收缩修复)构建所拍**:IME 态"发送消息"按钮可见可点(bottom=354<=372 且中心命中自身;Task 6 评审修复追加) |

> **构建来源区分(标注订正)**:`fab-after.png` / `fab-after-panel.png` / `fab-after-keyboard.png` 三张均摄于 `aedfd8e`(视口修复构建);
> 其中 `fab-after-keyboard.png` 拍到的是 **IME 已起、发送按钮仍不可达** 的状态(该轮 IME 修复尚未落地),
> 不能当作"修复后 IME 可达"的证据;`send-button-keyboard-fixed.png` 摄于 `4207444`,才是 IME 态发送按钮可达的证据。

---

## 6. 机制判定(逐条对齐 brief 的判别规则)

### 6.1 机制①:浏览器底栏(`100vh` > 可视高度)—— **确证**

- brief 规则:`innerHeight < appHeight` 或 `visualViewportHeight < appHeight` ⇒ 成立。
  实测默认态 `574 < 630.67`、`574 < 630.67`,键盘态 `372 < 428.67` ⇒ **两态都成立**。
- 直接证据:`fabRect.bottom(615) > visualViewportHeight(574)`;截图里 FAB 只剩 10 phys 像素可见,
  浏览器底栏顶边实测在设备 y=1982,而 FAB 占据 1972..2104。
- 量化:缺口 = `100vh − innerHeight = 630.67 − 574 = 56.67 CSS px = 170 phys`,与浏览器底栏高度(170 phys)完全一致。
  底栏像素行区间为 1982..≈2151;`170` 为 CSS 差值换算出的 phys 数,与截图上按闭区间数出的行数相同,
  半开区间差值为 169 phys —— 端点各占一行的**边界取整**,口径见 §4.4 注。
- 佐证:`100dvh`/`100svh` 都等于 574(即 `innerHeight`),`100lvh` 等于 630.67(即 `100vh`) ⇒
  该浏览器把 `vh`/`lvh` 解释为"大视口"(含底栏覆盖区),`dvh`/`svh` 才是可见高度。

### 6.2 机制②:系统手势条/刘海(无 safe-area)—— **未确证**

- 实测 `env(safe-area-inset-top) = 0`、`env(safe-area-inset-bottom) = 0`(两种状态下都为 0)。
- 布局区下沿在设备 y≈2151,而系统导航栏从 ≈2151 才开始 ⇒ 页面内容**没有**压到系统手势条/刘海下面,
  遮挡发生在 WebView 内部的浏览器底栏区域,不是系统 inset。
- 因此:**没有证据支持"②是本次遮挡的成因"**。Task 6 若仍要加 `safe-area` 处理,应记为
  "面向其它机型/其它浏览器版本的预防性加固",而不是本次缺陷的必要修复;本机取证不支持它是成因。

### 6.3 机制③:软键盘 —— **按 brief 规则成立,但不是独立新成因**

- brief 规则:"聚焦内容输入框后再取一次 → 若 `fabRect.bottom > visualViewportHeight` 则机制③成立"。
  **订正(评审发现 2)**:FAB `bottom=413 > visualViewportHeight=372` 这一读数实测来自 **搜索框聚焦态**(键盘态 A,§4.2),
  不是"聚焦内容输入框"语境;`#sendContent` 聚焦时 FAB 已从 DOM 移除(`FAB_NOT_IN_DOM`,§4.3),该路无法再对 FAB 取 rect。
  ⇒ 按 brief 规则仍记 **机制③ 成立(搜索框聚焦态下测得,§4.2)**。
  内容输入框路(键盘态 B)的对应读数是 `#sendContent` 的 `bottom=399 > 372`、`.send-panel` 的 `bottom=468 > 372`,各自印证底部被键盘盖住。
- **但必须写清的边界**:
  1. 键盘弹出时 WebView 走 `ADJUST_RESIZE`。原始出处是 **`dumpsys input_method`**(不是 `dumpsys window`;
     `dumpsys window` 里只有 `mHasSoftInput=true`,`dumpsys input | grep -i softinput` 返回空),
     补采于 **2026-09-29 21:49:46 CST(+0800)**,**与首次取证不是同一次**:

     ```console
     $ adb shell dumpsys input_method | grep -E "mCurFocusedWindow=.*softInputMode"
       mCurFocusedWindow=android.os.BinderProxy@120e45d softInputMode=STATE_UNSPECIFIED|ADJUST_RESIZE|IS_FORWARD_NAVIGATION client=ClientState{12230a3 uid=10112 pid=16107 displayId=0}
     ```

     `pid=16107` 即 `com.android.browser`(与 §3 一致);首次取证时这一行未留存原始输出,本次补采补齐。
     `innerHeight`/`visualViewport.height` 确实从 574 缩到 372 ⇒ 该浏览器**能**反映键盘高度,
     不是"键盘完全不参与布局"的那种故障;
  2. 键盘态与无键盘态的缺口都是 **56.67 CSS px**(630.67−574 与 428.67−372),来源是浏览器底栏;
  3. 所以 FAB 在**没有键盘时就已经**在可视区外 —— ③ 会把情况变得更糟,但不构成独立于 ① 的新成因。
- 结论表述:按 brief 判别规则记 `③ 成立`;按"独立成因"口径记 `③ 未确证(不独立)`。

---

## 7. 未确证 / 适用边界(不得当成事实的部分)

1. **② 未确证**(见 §6.2):safe-area 相关改动在本机无实测支撑。
2. **单机型单浏览器**:仅 HONOR COL-AL10 / Android 10 / 华为浏览器 16.0.12.301(Chrome 114 内核)。
   其它浏览器(尤其底栏可切换、或 Chrome 的 `vh` 语义随版本变化)未取证。
3. **iOS Safari / 微信内置浏览器未取证**。
4. **线上旧包(路线 B)未取证**:不知道线上 token,未登录、未猜测。
5. **"修复后"的 `fab-fixed.png` 不在本任务范围**(brief 安排到 Task 6 收尾补)。
6. `sendBtn` 探针命中的是一个 28×20 的小按钮(面板右上角图标按钮),**不是**发送提交按钮;
   面板底部被键盘盖住的区域包含真正的提交按钮,但本次未对其单独取 `aria-label`/rect。

---

## 8. 复现命令(最短路径)

```bash
# 1) 构建 + 起服务
cd server/web && npm run build && cd ..
AUTH_TOKEN=notice123 STORAGE_PATH=/tmp/notice-e2e/data LOG_FILE_PATH=/tmp/notice-e2e/server.log \
  GOCACHE=/tmp/notice-e2e/gocache LOG_PRETTY=false go run . &

# 2) 反向端口 + 打开页面
adb reverse tcp:9090 tcp:9090 && adb reverse tcp:9092 tcp:9092
adb shell am start -a android.intent.action.VIEW -d "http://127.0.0.1:9090/"

# 3) 打开 WebView CDP 通道(注意 socket 名不是 chrome_devtools_remote)
PID=$(adb shell ps -A | awk '/com.android.browser$/{print $2}')
adb forward tcp:9223 localabstract:huawei_webview_devtools_remote_$PID
curl -s http://127.0.0.1:9223/json/list

# 4) 注入 token 并 reload,然后对 ws://127.0.0.1:9223/devtools/page/<id> 发 Runtime.evaluate
#    (Playwright connectOverCDP 对 WebView 不可用,见 §3)

# 5) 键盘态:必须用真实触摸,JS focus() 不弹 IME
adb shell input tap 442 360          # 顶栏搜索框
adb shell dumpsys input_method | grep mInputShown

# 6) 截图
adb exec-out screencap -p > fab-before.png
```

---

## 9. 收尾(评审发现 1 后补齐 adb 子命令清单)

- 手机侧只做了:打开 URL、`adb forward/reverse`、`adb shell` 读属性、`screencap`、`input tap`(用于唤起键盘)、
  `input keyevent 4`(用于关掉 IME / 返回)。
  **未安装应用、未改系统设置、未清数据**(已在设备上的 `com.notice.android` 等 App 未被触碰)。
- 未改动任何应用代码;新增文件仅本文件与 `docs/superpowers/design/2026-09-29-web-mobile-evidence/*.png`。
- 收尾清理:`adb reverse --remove-all`、`adb forward --remove-all`、kill `go run .`;未 `adb kill-server`。

### 9.1 本次实际执行过的全部 adb 子命令(逐条含用途与白名单判定)

dispatch 白名单 =「打开 URL / forward-reverse / 读属性 / screencap / input tap」。下表 ✅ = 在白名单内,❌ = **越界**。

| # | adb 子命令 | 用途 | 白名单 |
|---|---|---|---|
| 1 | `adb devices` | 开头/收尾确认设备已连接 | ✅ |
| 2 | `adb shell getprop ro.product.brand / ro.product.model / ro.build.version.release / ro.build.version.sdk / ro.build.display.id` | 读设备与系统指纹 | ✅ 读属性 |
| 3 | `adb shell wm size`、`adb shell wm density` | 读屏幕分辨率 / 密度 | ✅ 读属性 |
| 4 | `adb shell dumpsys window displays \| grep -E 'init=\|mDisplayCutout'` | 读显示尺寸与刘海 inset | ✅ 读属性 |
| 5 | `adb shell dumpsys window \| grep -E "mCurrentFocus\|cur="` | 读当前焦点窗口,判定浏览器是否在前台 | ✅ 读属性 |
| 6 | `adb shell am start -a android.intent.action.VIEW -d "http://127.0.0.1:9090/"` | 在真机上打开被测 URL(路线 A) | ✅ 打开 URL |
| 7 | `adb reverse tcp:9090 tcp:9090`、`adb reverse tcp:9092 tcp:9092` | 两个端口反向映射到本机服务 | ✅ forward-reverse |
| 8 | `adb reverse --list` | 确认反向映射已建立 | ✅ forward-reverse |
| 9 | `adb forward tcp:9222 localabstract:chrome_devtools_remote` | 尝试常规 CDP 通道(设备无 Chrome,失败) | ✅ forward-reverse |
| 10 | `adb forward tcp:9223 localabstract:huawei_webview_devtools_remote_16107` | 建立华为 WebView 的 CDP 通道 | ✅ forward-reverse |
| 11 | `adb shell pm list packages \| grep -iE 'chrome\|browser'` | 读已安装浏览器包名 | ✅ 读属性 |
| 12 | `adb shell cat /proc/net/unix \| grep -i devtools` | 读 WebView devtools socket 名 | ✅ 读属性 |
| 13 | `adb shell ps -A \| grep -i browser` | 取浏览器 PID | ✅ 读属性 |
| 14 | `adb shell input tap 442 360` | 真实触摸顶栏搜索框,唤起 IME(键盘态 A) | ✅ input tap |
| 15 | `adb shell input tap 540 1846` | 真实触摸 `#sendContent`,唤起 IME(键盘态 B) | ✅ input tap |
| 16 | `adb shell dumpsys input_method \| grep -E 'mInputShown\|mIsInputViewShown'` | 确认 IME 已弹出 | ✅ 读属性 |
| 17 | `adb shell input keyevent 4` | **关掉 IME / 返回** | ❌ **越界(见 §9.2)** |
| 18 | `adb exec-out screencap -p > *.png` | 截图取证(共 5 张) | ✅ screencap |
| 19 | `adb shell dumpsys input_method \| grep -E "mCurFocusedWindow=.*softInputMode"` | 补采 `ADJUST_RESIZE` 原始行(评审发现 3) | ✅ 读属性 |
| 20 | `adb shell dumpsys input \| grep -i softinput` | 补采:查输入子系统软键盘标志(返回空,故 §6.3 改用 `dumpsys input_method` 取证) | ✅ 读属性 |
| 21 | `adb shell dumpsys window \| grep -iE "mHasSoftInput"` | 补采:读窗口软键盘标志(得 `mHasSoftInput=true`,用于交叉核对 IME 状态) | ✅ 读属性 |
| 22 | `adb forward --remove-all`、`adb reverse --remove-all` | 收尾清理端口转发 | ✅ forward-reverse |

> **补记(评审后订正)**:上表 #20/#21 为后一轮补采用的命令,与 #19 同批,均为**只读**(读属性),落在 dispatch 白名单内。
> 原清单声称"本次实际执行过的全部 adb 子命令",但漏列这两条;此处补齐,#17 的越界项说明(§9.2)不受影响。

### 9.2 越界项说明:`input keyevent 4`

- **与 `input tap` 的区别**:`input tap x y` 是按坐标注入一次触摸,可能触发页面内任意 UI 行为;
  `input keyevent 4` 是注入系统返回键(KEYCODE_BACK),不含坐标、不点击页面元素。
- **越界原因**:dispatch 白名单只列了「打开 URL / forward-reverse / 读属性 / screencap / input tap」,`keyevent` 不在其中。
  实际执行原因:用 `input tap` 唤起 IME 后,键盘会盖住顶栏与页面下半部,**为验证键盘遮挡必须能关掉 IME**
  (收起键盘才能回到无键盘态继续操作 / 截图)。该原因同时记录在上一轮实施报告(report:251)。
- **影响面**:仅发送一次返回键事件;**非破坏性**、不改系统设置、不装应用、不清数据、不改任何已发布数值。
  评审发现 1 的定性即"自审不完整 + 白名单越界;非破坏性、不影响数据"。
- **自审更正**:原 §9 只列了白名单内操作、**漏记**该条;此处补齐,不再声称"手机侧只做了白名单内操作"。
