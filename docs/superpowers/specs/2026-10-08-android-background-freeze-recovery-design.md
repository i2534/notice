# Android 后台冻结与消息补收 — 设计(HyperOS 3 实测驱动) — inner-source

- 日期:2026-10-08
- 状态:**设计已定稿**(2026-10-08 经两阶段审核 + §8 的 D1–D7 逐条裁定),实施计划已另立 `docs/superpowers/plans/2026-10-08-android-background-freeze-recovery.md`;**尚未改动任何代码**。D5(执行/评审流程)归后续流程。
- 关联:
  - 宿主层护栏 `client/AGENTS.md` §11(2026-09-27 R12「后台保活修复」条目、2026-09-30「判重时间窗 + 会话列表名称序」条目)
  - bug 记录 `docs/superpowers/notes/2026-09-30-android-dedup-identical-content-bug.md`(本次 quark 丢消息 = 该 bug 在未修复版本上的再现)
  - 外部判据 `~/workspace/scripts/crons/README.md:322`(「Android 客户端按 `topic|content` 指纹去重且无时间窗 → 正文逐字节相同的重复消息被静默丢弃」)
  - 内核约定 `core/README.md`、`core/notice-mqtt/src/backend/rustmqtt.rs`
- 证据来源:**2026-10-08 单日真机实测**,设备 Redmi K90(`2510DRK44C`,Android 16/API 36,HyperOS **OS3.0.307.0.WPKCNXM**,`ro.mi.os.version.name=OS3.0`,serial `413f8462`)。
- 决策方式:问题与方向由用户 2026-10-08 会话提出;§8 的 D1–D7 **待用户逐条裁定**。
- 修订:**2026-10-08 经两阶段审核** —— 作者自查 12 处 + 两份独立评审(设计 22 条 / 证据 19 条,均不带本轮对话背景),发现全部回改或部分采纳并说明;逐条台账见 **§9**。

## 0. 摘要

用户报障两件事:**① 「app 后台被杀死重启」;② 「无法及时接收消息」**。真机取证结论:

1. **app 没有被杀死**。`com.notice.android` 进程 pid 12386 自 2026-09-30 07:39 连续存活 **8 天 2 小时 42 分**;`dumpsys activity exitinfo` 本包 0 条;app 自身环形日志里 `[SVC] onCreate` 共 15 次**全部 ≤ 09-30 07:40:12**,`[SVC] onDestroy` **0 次**。用户看到的「被杀死」= **被 MIUI 私有冻结器 greezer 整体冻结**(进程还在,但拿不到 CPU)。
2. **「收不到消息」有两个互相独立的机制**,且都已在设备上复现:
   - **机制 A(丢失,可永久丢失)**:K90 上安装的是 **2026-09-27 构建的修复前版本**,判重 = `topic|content` 指纹、**无时间窗**。`notice/quark` 的「连续签到 N 天」7 天回绕 ⇒ 10-07 的正文与 09-30 逐字节相同、10-08 的与 10-01 相同 ⇒ 被静默判重丢弃;**补洞路径用同一判重且「整页全已存在即 stop」⇒ 永远补不回**。
   - **机制 B(不及时)**:冻结期间 **闹钟 / 心跳 / 网络 / 广播全部不执行**(实测三个窗口:**101.7 分钟 / 8 分 16 秒 / 10 分 32 秒**,窗口内 app 日志均 **0 行**;101.7 分钟窗口取自 app 持久环形日志,另两个取自 logcat;`cgroup.freeze=1`);解冻只有四种触发 —— `screen on` / `Activity Start` / `Activity Resume` / `Activity Front`,**没有 alarm / job / 网络**。
3. **免冻不可控、不可复现**:同机同 app 同一天内,上午反复被冻,重启(`12:34`)之后**约 26 分钟**(12:43:13 前台 → 13:09:08 触发)、多次熄屏、最近使用窗口也过期,**一次都没冻**。唯一可观测的**相关**变量是 MIUI 自己的待机桶(上午 `10` → 重启后 `5`;**同向相关,非因果 —— 重启本身即是混杂变量**),而 app 侧试过的所有手段(`省电策略=无限制`、deviceidle 白名单、前台 `remoteMessaging` 服务、`perf_proc_protect_list`)**全部无效**。

4. **可承诺的口径(本设计的改善上限)**:最终送达率 ≈ **100%**(条件:服务端有留存 **且** 缺口在 **D6 裁定后的水位线窗口内** —— 往回补到接上本地最新一条为止,上限 **20 页 / 7 天**);**端到端延迟 = 用户多久碰一次手机** —— 今天实测的冻结窗口为 **10 分 32 秒 ~ 23 小时**(101.7 分钟 / 8 分 16 秒 / 10 分 32 秒 / 1399 分钟…);**不承诺**熄屏期间的实时性,不承诺重启后自动恢复(§3.8)。机制 A 消失后的残余边界见 §8 D6/D7。

因此本设计**不做「免冻」承诺**,只做三件可控的事:
**G1 解冻即收敛**(一有机会拿到 CPU 就强制重连 + 强制补洞)、**G2 补洞正确性可测化**(把今天这种静默丢失变成单测能抓住的 RED)、**G3 可验证引导**(把「为什么收不到」变成用户与日志都能自证的信息,并如实标注本机实测结论)。

## 1. 范围与非目标

**范围**(仅 Android 客户端 `client/android`):
1. **G1** 新增「进程挂起检测」与「解冻即强制收敛」接线(重连 + 补洞),并补打点 `[SUSPEND]/[THAW]/[RECOVER]`;
2. **G2** 给历史补洞引入可注入的取页接缝 + 回归用例(含「隔周期同文」用例);
3. **G3** 设置页:后台状态展示、系统白名单自检、引导文案按本机实测改写、MIUI 自启页直连跳转。

**非目标**:
- **不做免冻**:不写「已解决后台被杀」的承诺;不采用音频焦点/常驻静音播放/MediaSession 欺骗等手段(社区有 HyperOS 3 实测案例,但属欺骗系统 + 耗电,用户 2026-10-08 未选)。
- **不改内核** `core/`:`rustmqtt.rs:221` 已有 `CONNECT_TIMEOUT = 10s`、失败转 `Reconnecting{attempt}`(:608-619),「卡在 CONNECTING」已被证伪为**进程被冻结**,不是缺超时(见附录 B-1)。
- **不改服务端 / broker**:不依赖 mochi 的离线重投;一律以 `/messages` 补洞为准。
- **不做 AOSP 侧对抗**:本机 `cached_apps_freezer=disabled`(AOSP 冻结器根本没开),冻结来自 `greezer`/`memfreeze` 私有服务 ⇒ 任何 AOSP 层豁免(`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`、FGS、standby 桶)在原理上不适用。
- 不改**既有** `docs/superpowers/**` 文档(本 spec 自身除外);不改 `client/android/e2e/**` 现有断言(如需扩用例另立)。

## 2. 症状与用户报告(逐字)

| # | 用户原话/裁定 | 本设计的对应 |
|---|---|---|
| S1 | 「我连上了K90真机, 你看看app发生了什么」 | §3 全部实测 |
| S2 | 「不是查这个, 是 查app后台被杀死重启和无法及时接受消息」 | §3.2/§3.3/§3.5、§4 根因模型 |
| S3 | 「2.3.4 先查原因和讨论, 然后出spec」 | 本文 = 原因 + 讨论;计划待审核后另立 |
| S4 | 「要不先去查查在HyperOS上真正的解决方案?」 | §3.6 免冻尝试矩阵 + §7 风险 |
| S5 | 「1. 一直都是无限制」 | §3.6 第 1 行:实测仍被冻 ⇒ 无效 |
| S6 | 「先重启A/B/A」 | §3.7 重启后行为(基线不可复现)+ 附录 B |

## 3. 实测证据(2026-10-08,K90/HyperOS 3;均可复核,命令见附录 A)

### 3.1 设备与构建指纹

| 项 | 值 | 判据 |
|---|---|---|
| 设备 | Redmi K90 `2510DRK44C`,Android 16 / API 36,HyperOS `OS3.0.307.0.WPKCNXM` | `getprop ro.product.model` / `ro.build.version.sdk` / `ro.build.version.incremental` |
| 包 | `com.notice.android` **1.1.2 / versionCode 5**,`lastUpdateTime=2026-09-27 15:26:50` | `dumpsys package` |
| 设备侧 APK | `sha256 c801b7c8cf78681d62a75826849f14038afaf64c8a956c3b33134faba7e9e43d` | `pm path` + `pull` + `sha256sum` |
| 本地 release APK | `sha256 6560500054d932420e3d2415c1271aa5e266458bbb5d7e7b92952c63fe4c55ce` | `sha256sum client/android/app/build/outputs/apk/release/app-release.apk` |
| dex 指纹 | `ABS(timestamp` / `nearestByFingerprint` / `isSameMessage`:**设备包 0 处,本地包 1 处** | `unzip classes.dex` + `grep -ac` |
| 界面佐证 | 会话列表仍是**时间倒序**(15 分钟前 → 45 分钟前 → … → 10-06 08:11 → 09-27 17:56,省略中间项) | 截图 + uiautomator dump |
| 同机另装 | `com.github.i2534.notice`(上游包,uid 10435,自带 `MqttService`)—— **本 spec 与本次排查均不涉及**;仅在 alarm/wakeup 归属上需与本包区分(§3.3) | `pm list packages` |

⇒ **K90 跑的是修复前的包**;2026-09-30 的「判重时间窗 + 会话列表名称序」不在设备上。

### 3.2 冻结机制(厂商私有层)

```
service list:            199  greezer: [miui.greeze.IGreezeManager]
                         246  memfreeze: []
getprop:                 persist.sys.powmillet.enable = true
dumpsys greezer(Settings): enable=true  fz_timeout=5000 (persist.sys.gz.fztimeout)  monkey=false
cgroup:                  /sys/fs/cgroup/apps/uid_10320/pid_12386/cgroup.freeze = 1
dumpsys greezer:         Frozen processes:[..., 12386, ...]
settings global:         cached_apps_freezer = disabled     ← AOSP 冻结器未启用
dumpsys activity settings: freezer_cutoff_adj=900           ← AOSP 口径:仅 adj≥900 才冻;我们有 FGS(adj 50/200)
```

> 摘录省略了原文的线程号与 `R(become invisible)` / `R(become background)` 后缀。

复现(退后台 + 熄屏,手机充电中 ⇒ 排除 Doze):
```
10:45:30.305 I/SmartPower: com.notice.android/10320(12386): visible->invisible(611104ms) adj=50.
10:45:30.305 I/SmartPower: com.notice.android/10320(12386): invisible->background adj=50.
10:45:33.307 I/SmartPower: com.notice.android/10320(12386): background->idle(3001ms)
10:45:33.854 D/ActionExecute: frozen uid = 10320 reason=tobg
10:45:35.932 D/ActionExecute: delayFreeze true reason= screen off uid=10320
```
**注意**:系统在同期一边反复打印 `PolicyMaker: HasForegroundService pkgName=com.notice.android`,一边照冻 —— **前台服务不豁免**。

### 3.3 冻结期间的行为(闹钟/心跳/网络/广播全停)

三个冻结窗口(起止均出自 Greezer 的 `FZ uid`/`THAW uid` 记录):

| 窗口 | 时长 | app 自身日志 | 同窗口旁证 |
|---|---|---|---|
| `08:03:24 FZ`(批量冻结行 `LM FZ [10332] uid=[… 10320 …]`) → `09:45:03.354 THAW(Activity Start)` | **101.7 分钟** | **0 行** —— 该区间在 **app 自带持久环形日志**(16 天 / 1370 条)里**完全空缺** | 5 分钟保活闹钟本该到期约 **20 次**,一次都没打出 |
| `10:45:33.852 FZ(tobg)` → `10:53:49.805 THAW(screen on)` | **8 分 16 秒** | 0 行(logcat) | 同窗口(10:45:33–10:53:49)设备日志 **74900 行** ⇒ 设备活着、CPU 在跑,只有我们没被调度 |
| `11:08:53.485 FZ(screen off)` → `11:19:25.733 THAW(Activity Resume)` | **10 分 32 秒** | 0 行(logcat;11:15:50 那次读出时 `cgroup.freeze=1`、Greezer 最后一条仍是 `11:08:53 FZ`) | 进程在 `Frozen processes` 列表 |

> 附:另有 `08:00:06.965 FZ(screen off)` → `08:03:21.778 THAW(screen on)` 的 **3 分 16 秒**小窗口,与 101.7 分钟窗口相邻(同样 0 行 app 日志);这对时间戳**取自会话中的 `dumpsys greezer` 输出、未落盘 ⇒ 无法复核**(当时抓取的 `k90-freeze-watch.log` 在 08:00–08:03 段只有 `am_cpu` 行)。

> ⚠️ **证据强度(v3 修订)**:第 1 行的「0 行」取自 **app 自己的持久环形日志**(区间空缺即「确实没执行」),**是本节结论的唯一硬证据**;第 2/3 行取自 logcat(默认缓冲可能轮转,**单独不作数**),仅作同向旁证 —— 且第 2 行的「74900 行」来自本次会话的临时抓取文件(`/tmp/k90-freeze-watch.log`,65MB,覆盖到 `10-08 10:54:10`),**未入库**,因此同样只作旁证。

Doze 广播同样被扣:
`BroadcastQueue: Greezer Denial: sending Intent { act=android.os.action.DEVICE_IDLE_MODE_CHANGED flg=0x50000010 xflg=0x4 }, action: … from android (uid=1000) due to receiver ProcessRecord{c9668e9 12386:com.notice.android/u0a320} (uid 10320) need cached broadcast`

**对照(保活链路本身是健康的)**:`dumpsys alarm` 里本机**两个 notice 包的 tag 各自独立、不混淆** —— 我们的 `tag=*walarm*:com.notice.android.action.KEEP_ALIVE`(重启前读数 `u0a320:com.notice.android … **85 wakeups**`;重启后计数重置,2026-10-08 12:4x 复核为 `+554ms running, 37 wakeups`);同机另装的上游包 `com.github.i2534.notice`(uid 10435)是 `*walarm*:com.github.i2534.notice.KEEP_ALIVE`。logcat 另有 `SmartPower: com.notice.android idle->background **R(alarm start)**` ⇒ 闹钟能把它从 idle 拉出来,**问题只在「冻结时什么都执行不到」**。

### 3.4 解冻触发源(统计原文)

```
(读数时刻 2026-10-08 11:22;同组数字在 11:54:42 复核一致,重启前)
pkg: com.notice.android  uid: 10320  frozenTime: ... count: 8
thawReason: {Activity Start/2, Activity Resume/1, Activity Front/1, screen on/4}
```
解冻触发源**没有一类是 alarm / job / network** —— 与 §3.3「冻结期间闹钟不执行」互为正反面。

与 app 日志的毫秒级对齐(两个独立来源互相印证):
```
08:00:06.965 Greezer   FZ   uid=10320 reason: screen off   ← 这对时间戳未落盘,无法复核(见 §3.3 附)
08:03:21.778 Greezer   THAW uid=10320 reason: screen on      ↔ app 08:03:21.779 [MQTT] state=RECONNECTING
（08:03:24 → 09:45:03 之间无任何 THAW:冻结 101.7 分钟）        ↔ app 08:03:24.112 [MQTT] state=CONNECTING → 静默
09:45:03.354 Greezer   THAW uid=10320 reason: Activity Start  ↔ app 09:45:03.366 [KEEPALIVE] tick state=RECONNECTING
```

### 3.5 消息丢失:quark「隔周期同文」被旧版指纹判重吃掉(机制 A)

- 服务端 `/messages` **有**这两条(notify 审计同时显示 `HTTP 200 clients:2`):
  - `id 61  topic=notice/quark  content='✅ 签到成功！连续签到 3 天  '  timestamp=2026-10-07T00:11:00Z`
  - `id 76  topic=notice/quark  content='✅ 签到成功！连续签到 4 天  '  timestamp=2026-10-08T00:11:01Z`
- 设备侧打开 `notice/quark` 会话,**实际只有 7 条**:`09-30 23:12 → 10-01/02/03/04/05/06 08:11`;**10-07、10-08 缺席**。
- **逐字节同文**(指纹 `topic|content` 相同):
  - `id 24(09-30T15:12:08)` 与 `id 61(10-07T00:11:00)` 都是 `'✅ 签到成功！连续签到 3 天  '`
  - `id 26(10-01T00:11:00)` 与 `id 76(10-08T00:11:01)` 都是 `'✅ 签到成功！连续签到 4 天  '`
- 旧版(设备上那版)判重 = `existsByFingerprint(fp)` → **逐条静默 SKIP**:仅这一条**已足以**让 id 61/76 永久丢失(设备包 dex 可证:有 `existsByFingerprint`、无 `nearestByFingerprint`/`isSameMessage`/`DEDUPE_WINDOW_MS`)。
- 同一判重还有**第二处后果**:补洞「某页全已存在即 break」⇒ 提前停止、**永不补回**。这一条是修复版注释记录的**开发者解释**(「否则整页会被判成『全已存在』提前 break,补洞永远补不回」),**本次未在设备上单独测量**是 skip 还是 break 先起决定作用(两者导向同一结果:连「晚」都不会发生)。
- 机制与 `crons/README.md:322` 的历史记录一致(09-27~09-30 quark 连丢 4 天)。

### 3.6 免冻尝试矩阵(用户授权后在真机上逐一执行)

| # | 干预 | 结果 | 证据 |
|---|---|---|---|
| 1 | `省电策略 → 无限制` | ❌ **无效** | 用户确认「一直都是无限制」;11:08:53 仍 `FZ reason: screen off` |
| 2 | deviceidle 白名单 `user,com.notice.android,10320` | ❌ 无效(且**早已在内**) | `dumpsys deviceidle whitelist` |
| 3 | 待机桶 | ❌ 上午 `10` 时仍被冻;`SCHEDULE_EXACT_ALARM/POST_NOTIFICATION/RUN_ANY_IN_BACKGROUND` 全 allow | `am get-standby-bucket`、`cmd appops get` |
| 4 | 前台服务 `remoteMessaging` + 常驻通知 | ❌ 无效 | 见 §3.2(系统一边识别到 FGS 一边冻) |
| 5 | `settings put system perf_proc_protect_list` 追加本包(免杀名单) | ❌ **无效** | 写入回读一致后 11:08:53 仍被冻;整个冻结窗口 **0 行日志** |
| 6 | `power_proc_white_list` + `power_alarm_white_list` + `cloud_memory_freeze_whitelist` 追加本包 | ⏳ **不可判** | 两次 A/B 都落在「最近前台过」窗口内(两臂皆不冻);重启后基线也不复现(§3.7) |
| 7 | 重启后再测基线 | ❌ 基线不复现 | 见 §3.7 |
| 8 | `perf_proc_protect_list` 是否「需重启才重读」 | ⏳ 未排除 | 未擅自重启用户手机;重启后测的是第 6 项 |

**回滚**:第 5/6 项写入前均先备份原值,现**全部核验为原值**(附录 A 命令);`power_alarm_white_list` 中途因 `adb shell` 二次分词被截断过一次,已恢复为逐字原值 `com.android.providers.calendar, myapplication`。

### 3.7 重启 A/B/A 的结果:基线不可复现(**这本身是结论**)

```
12:33:52  重启前:uptime 8 天,pkg 统计 count=8,frozenTime=37705
12:34:20  重启(Greezer 历史被清空 ⇒ 之后任何记录都可归因于新事件)
12:40:53  开机 6 分钟:pidof 为空、无 app 日志、Greezer 无本 uid 记录   ← 见 §3.8
12:43:00  am start 起进程(pid 12084),12:43:1x 回桌面
13:09:08  触发(亮屏 5s → SLEEP);距最后一次前台(12:43:13)已 26 分钟
13:11:17  判定:cgroup.freeze=0、FZ/THAW 历史为空、count=0、thawReason={}
          —— 同一时刻别的 app 正常被冻(Frozen 列表 10 个 pid)
```
**待机桶对照**(唯一与「冻/不冻」同向变化的可观测量):

| 对象 | 待机桶 | 是否被冻 |
|---|---|---|
| `com.notice.android`(上午 10:15) | `10` | 反复被冻 |
| `com.notice.android`(重启后 13:12) | `5` | 从未被冻 |
| `com.tencent.mm` / `com.android.mms` | `5` / `5` | 不在冻结列表 |
| `com.taobao.idlefish` / `com.qidian.QDReader` | `40` / `40` | 在冻结列表 |

⇒ **假设(非结论)**:冻结与否可能与 **MIUI 自己的排行桶(+云控)** 相关;app 与用户可见设置都无法影响它(第 1/5/6 项已试)。⚠️ **这只是同向相关,不是因果**:两个时点之间还发生了「重启」(清空 Greezer 历史与全部基线)与「最近前台过」等混杂变量,n=1×2 **不足以把「不冻」归因给桶值** —— 本节 A/B/A 之所以做不成基线,正是这个混杂。附录 B 列了今天被逐一否证的四个假设。

### 3.8 重启后自启:开机 6 分钟内无进程(兜底路径未验证)

| 时刻 | 事实 |
|---|---|
| 12:40:53(开机 **6 分钟**) | `pidof com.notice.android` **空**;logcat tag `Notice` **无任何日志**;Greezer 无本 uid 记录 |
| 对照 COL-AL10(EMUI,API 29) | 08:00 定时开机 → 10:24(2.4 小时后)**仍无进程** |
| 对照 09-30 | 开机(`/proc/uptime` 反推 07:24)→ **07:40:12** 出现 `[SVC] onCreate`(开机 **+16 分钟**) |

**实测**:开机 **6 分钟**内未观察到本 app 的进程/日志(K90);开机 **2.4 小时**内未观察到(COL-AL10)。**与「`AndroidManifest.xml:67-73` 的 `BootReceiver`(`exported=true`,`BOOT_COMPLETED`)未被投递」一致,但不能据此断定**:`BootReceiver.kt:24` 在 `autoConnect=false` 时**直接 return 且不打日志**;广播本身可延迟;manifest receiver 拉起进程后进程也可能被回收;FGS 被拒同样无日志。「6 分钟无进程」只等于「该时刻没有进程」。

**未证实(不得写成结论)**:R12 增补的 **`setPersisted(true)` 15 分钟 JobScheduler**(`KeepAliveJobService`)在重启后由系统重新登记的**兜底自启是否成功** —— 09-30 那次「开机 +16 分钟」的时间差与它吻合,但本轮我 12:43 用 `am start` 抢在它之前,**该路径本机未取到证据**;已在 §7 登记,可另起一轮「重启后不碰手机、盯 0–20 分钟」验证。

> ⚠️ 本文早期版本曾写「重启后**完全没有**自启」—— 该表述**超出证据**,现按上面两层收紧:6 分钟内无进程 = 实测;15 分钟兜底 = 未验证。

## 4. 根因模型

```
MIUI greezer(私有, fz_timeout=5000, 由待机桶/云控决定候选)
   │  散屏/退后台后把整个 uid 冻结(cgroup.freeze=1)
   ▼
进程存活但拿不到 CPU
   ├─ AlarmManager 的 KEEP_ALIVE 不投递 → 保活链断
   ├─ 10s/5min 心跳与探活不执行 → 僵尸/卡 CONNECTING 无法自愈
   ├─ 网络回调与 Doze 广播被扣(Greezer Denial) → 收不到消息
   └─ 唯一解冻源:亮屏 / 用户打开 app(Activity Start/Resume/Front)
          │
          ▼
      解冻后:app 重新连接 + 触发一次补洞
          ├─ 若补洞判重正确(修复版) → 消息补齐(只是「晚」)
          └─ 若判重有缺陷(本机装的旧版) → 永久丢失(§3.5 机制 A)
```

**为什么现有手段无效**:AOSP 的 `cached_apps_freezer=disabled`(且 `freezer_cutoff_adj=900` 轮不到带 FGS 的我们)⇒ 冻结完全在 `greezer` 层,凡走 AOSP 语义的手段(FGS、`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`、`setAppStandbyBucket`、Doze 白名单)都打不到它;而 `greezer` 的候选由 MIUI 待机桶/云控决定(§3.7;**此为假设,未能与「重启」等混杂变量分离**)。

## 5. 设计

### 5.1 G1 解冻即收敛(核心)

**问题**:今天证明「进入 CONNECTED 才补洞」这条依赖不可靠 —— 现在只有连接状态**变为** `Connected` 才触发补洞(`NoticeRepository.kt:320-323`);`handleKeepAlive` 路径的 `forceReconnect` 只在 `shouldForce` 为真时调用,而 `shouldForce` 对 `CONNECTING` 落到 **`else -> false`**(`KeepAliveScheduler.kt:111-116`,该分支在 **:115**;`:113` 是 `DISCONNECTED`);**唯一绕过 `shouldForce` 的直接调用是 12h 风控**(`:314-324`,调用点 `:322`)。补洞另有 **60s 节流**(`NoticeRepository.kt:548`)可能把恢复当下那一次挡掉。今天实测冻结期间连接停在 `CONNECTING` **101.7 分钟**,而内核 10s 超时(`rustmqtt.rs:221`)也要等进程拿到 CPU 才会到期。

**检测:进程挂起判定(纯函数 + 两个时钟)**

```kotlin
// KeepAliveScheduler.kt 同级
// 只做**粗标**:两钟同步推进只能证明「设备没睡」,不能证明「进程被冻」(被限额/调度饿死同样成立);
// 且冻结与深睡**可同时发生** ⇒ kind 仅作提示,日志必须同时写两个原始数字。
enum class SuspendKind { NONE, FREEZE_HINT, SLEEP_HINT, MIXED }

fun suspendKind(gapElapsedMs: Long, gapUptimeMs: Long?, thresholdMs: Long): SuspendKind {
    if (gapElapsedMs < thresholdMs) return SuspendKind.NONE
    if (gapUptimeMs == null) return SuspendKind.FREEZE_HINT   // 无联立证据(进程重建/重启):不按 0 判成 SLEEP
    val sleepMs = gapElapsedMs - gapUptimeMs      // uptimeMillis 不含深睡 ⇒ 差值≈深睡时长
    return when {
        sleepMs <= FREEZE_SLACK_MS -> SuspendKind.FREEZE_HINT   // 设备没睡(可能进程被冻/被饿死)
        sleepMs >= gapElapsedMs / 2 -> SuspendKind.SLEEP_HINT   // 深睡占主导
        else -> SuspendKind.MIXED
    }
}

/** 距上次「我们真的跑到代码」超过阈值 ⇒ 需要一次强制收敛(跨进程/重启也能用,故用墙钟)。 */
/** 同进程:用单调时钟(免疫 NTP/用户改时间)。 */
fun shouldRecoverInProcess(lastSeenElapsedMs: Long, nowElapsedMs: Long, thresholdMs: Long): Boolean =
    lastSeenElapsedMs > 0 && nowElapsedMs - lastSeenElapsedMs >= thresholdMs

/** 跨进程/重启:只能用墙钟(前跳按「多补一次」容忍)。 */
fun shouldRecoverAcrossRestart(lastSeenAtMs: Long, nowMs: Long, thresholdMs: Long): Boolean =
    lastSeenAtMs > 0 && nowMs - lastSeenAtMs >= thresholdMs
```

- `FREEZE_SLACK_MS = 5_000L`(两钟差 ≤5s 视为「设备没睡」)。
- 阈值 `SUSPEND_THRESHOLD_MS = 2 * ALARM_INTERVAL_MS`(2×5min = 10 分钟)**是刻意的取舍**:R12 实测 Doze 下 alarm 单次可推迟 **+240s**,阈值过低会把正常推迟误判为挂起(→ 多余补洞)。代价是 **<10 分钟的冻结不产生 `[SUSPEND]`** —— 这类短冻结仍由既有路径恢复(下一个 alarm tick 读到 `state != CONNECTED` 或探活失败 → `forceReconnect`),**只是不带挂起标签**;验收口径必须与此一致(见 §6)。
- **同进程**优先用**单调时钟** `elapsedRealtime`(完全免疫 NTP/用户改时间):`nowElapsed - lastSeenElapsed ≥ threshold` ⇒ 触发。
  - ⚠️ **不要用 `gapUptime ≥ threshold` 当判据**:设备深睡时 `uptimeMillis` **不推进** ⇒ 整夜深睡(同样是要补的场景)会被漏判;`gapUptime` 只用来把 `kind` 粗标成 SLEEP/FREEZE。
- **跨进程/重启**只能走墙钟(`lastSeenAtMs`):墙钟被**前跳**时按「多一次补洞」容忍(受 D2 限流约束),并列入 §6 边界用例。
- 状态持久化:`lastSeenAtMs`(SharedPreferences 墙钟,跨进程/重启有效)+`lastSeenElapsed`/`lastSeenUptime`(进程内,用于两钟联立)。**写入时机:先写 `lastSeenAt` 再执行动作** —— 保证 thaw 后 alarm/job/NetworkCallback/ON_START 并发到达时**只有第一个命中**。
- 打点(走既有 `NoticeLog` → logcat + 设置页「运行日志」):`[SUSPEND] kind=FREEZE_HINT gapElapsedMs=6102345 gapUptimeMs=6099876`、`[RESUME] …`、`[RECOVER] forceReconnect=true inserted=2`。
  - **`kind=NONE` 不每 tick 打**:只在「状态变化」或「整点后首次」打,且**绝不接 10s 心跳**(否则 1.5MB 环形日志 ≈26k 行的保留期会从 16+ 天掉到 ~3 天,而 §3.3 的取证正依赖它可回看;§6 有保留期验收)。
  - `[THAW]` 改叫 `[RESUME]`:解冻源无法在进程内确证,不写成结论。

**两分量(裁定 D1 = C)**:判定只负责"**触发**",不负责"正确性"——正确性由兜底保证:

| 分量 | 条件 | 动作 |
|---|---|---|
| **A 触发** | `gapElapsed ≥ SUSPEND_THRESHOLD_MS`(10 分钟) | **立即** `recover()`(不等兜底周期) |
| **B 兜底** | 任一入口被调用,且**距上次补洞尝试 ≥ `BACKFILL_FALLBACK_MS`(= 5 分钟)**(即 `lastHistorySyncAt`,在补洞**发起时**刷新、失败也刷新 —— 节流要的正是「别刷请求」) | `historySync(force = true)` |

⇒ 即使判定逻辑完全失效(或短冻结被漏判),最坏也只晚 **T = 5 分钟**补上;**正确性不再依赖判定**。代价:最坏 **288 次/天**请求(正常 1 页),故页数另设**令牌桶上限 ≤20 页/小时**(与 §7 自洽)。

**接线点:收敛成单一入口 `suspendWatchdog(repo, scope)`**(内部 CAS + 「同一分钟最多一次」限流 + 先写 `lastSeen` 再动作)。**每个入口各自判定会绕过 `handleKeepAlive` 已有的 `probing` CAS(`:243`),并发时连发 `forceReconnect`**;下表逐个列出(含此前漏掉的入口):

| 入口(现状代码) | 现状 | 改动 |
|---|---|---|
| `handleKeepAlive`(`KeepAliveScheduler.kt:242-266`) | `probing` CAS + `shouldForce` → 条件 `forceReconnect` | 内嵌调用 watchdog |
| **10s 心跳 `heartbeatJob`(`:212-226`)** | 只读 `state` + 12h 风控 + 通知刷新,**完全不碰判定** | 心跳里也调 watchdog(thaw 后**最先可能跑到的协程**) |
| alarm `onAlarm`(`:274-283`)/ job `KeepAliveJobService` 两分支(`:29-42`,**含 `BACKFILL_ONLY` `:32-41` 直连 `historySync`**,现无判定、无打点) | 重排 alarm / 拉起 FGS / 仅补洞 | 经 watchdog(或复用同一 `recover()`) |
| `NetworkCallback`(`:175-178`)/ Doze receiver(`:189-195`) | `handleKeepAlive` | 不变(经统一入口) |
| `NoticeService.onCreate`/`onStartCommand`(`NoticeService.kt:69-110`,冷启动/进程重建) | connect + 挂保活 | 冷启动也过一次 watchdog(否则首个 tick 要等 5 分钟) |
| `BootReceiver`(`receiver/BootReceiver.kt:21-26`) | 起 FGS | 同上(经 Service) |
| **FGS 降级路径** | `NoticeService.onCreate` 被拒时**根本不注册** ProcessLifecycle 观察者(`NoticeService.kt:82-94`)⇒ 原设计倚重的「`ON_START` 钩子」在这条路径上**不存在** | 需在 `NoticeApp.appScope` 或 `MainActivity` 侧补一个进程级 `ON_START` 入口 |
| FGS `onTimeout`(`NoticeService.kt:119-123`) | `stopForeground` + `stopSelf` | 退出前不补洞(下次启动会走 watchdog) |

> 明确**不**接的入口:`onMessage`(`NoticeRepository.kt:311`)、`sendReplyTo`(`:401`)—— 它们不改变连接/挂起状态;`recover()` 可复用,但不在这两处触发。

**恢复动作 `recover()`:可重入但**非**幂等**,建议放仓库层(如 `NoticeRepository.recoverAfterSuspend()`):

1. **先补洞** `historySync(force = true)` —— 走 HTTP,不依赖 MQTT 状态;绕过节流(内部用注入的 fetcher,见 5.2),并把 `inserted.size` 带出用于打点;
2. **再条件性自愈连接**:仅当 `state() != CONNECTED || !probeAlive()` 时 `forceReconnect()` —— 与既有 `shouldForce` 语义一致,避免无谓拆建。

注意事项(均来自内核源码):
- **不是幂等**:`Cmd::ForceReconnect` 每次都 `force_close` + `fail_all_contracts()` + `attempt=0` + 重连(`rustmqtt.rs:684-695`);契约作废会让**在途发送**拿到 `Err(Publish)`(界面显示「发送失败」)⇒ 必须限流(同一挂起只允许一次,见上)。
- **它不能抢占卡住的 connect**:actor 单线程,`connect_phase_a` 未返回前不处理下一条 Cmd(`:700-720`),该命令只能排队(最多等到 10s `CONNECT_TIMEOUT` / 解冻后 timer 到期)。⇒ **修正价值主张**:G1 的核心价值是**解冻即触发一次确定的补洞**、并把断档变成可见;连接恢复本身仍主要依赖内核超时 + 自动重连。
- **调度器**:`recover()` 必须是 `suspend` 且内部 `withContext(Dispatchers.IO)`(`forceReconnect` 是 uniffi 阻塞调用,`historySync` 最多 5 页 × 10s HTTP);观察者/回调只 `scope.launch { recover() }`,**禁止快调**(否则主线程 ANR)。

**三层节流(裁定 D2 = B)**:

| 层 | 节流 | 说明 |
|---|---|---|
| 常规(进入 `CONNECTED`) | 保持 **60s**(`:548`) | 正常重连的防抖 |
| **A 分量**(挂起恢复) | **绕过节流**,但**全局「同一分钟最多一次」** | 保证「亮屏 ≤3 秒 `[RECOVER]`」的验收成立;每分钟硬上限同时挡住 thaw 瞬间多入口并发。⚠️ **该上限在 watchdog 层判定并打点**(`[RECOVER] throttled=true`),**不得**放进 `historySync` 静默 `return` —— 否则「30 秒前刚常规补洞、随后被冻 40 分钟」这一路径会把解冻时的即时补洞吞掉 |
| **B 分量**(兜底) | 距上次**成功**补洞 ≥ 5 分钟 | 天然限流 |

- `force = true` 的补洞**也刷新 `lastHistorySyncAt`** ⇒ 紧跟其后的常规触发被抑制(避免同一请求 1 秒内跑两次,也避免"同一分钟一次"的计时口径分裂)。
- **前提**:先把现状 `@Volatile` + check-then-set 的节流改成**原子**(同一临界区完成「读-判-写」)并复用同一把锁/单飞(§5.2 用例 #10)。

**`wasAway` 的第三个来源(裁定 D4 = B，并入 A9)**:`outOfForegroundRecovery()` 现在是「`awaySinceLastConsume` ∧ 回前台 ≤120s」;**新增一条 OR 分支**「持久化的 `lastSeenAtMs` 显示距上次存活 ≥ 阈值」⇒ 冷启动/进程重建后的补回**也计数、也提示**。**`countsAsOfflineBacklog` 的 4 参接口不变**(只改内部取值来源)。⚠️ 实现顺序:冷启动时**先读旧 `lastSeenAtMs` 判定、再写新值**(写早了就把证据覆盖掉)。

**为什么不是「每次 tick 都补洞」**:保持 60s 节流对常规重连的防抖价值;挂起恢复是「明确知道断档」的唯一场景,只对这一条路径放行(见 §8 D1/D2)。

### 5.2 G2 补洞正确性可测化

**问题**:今天 quark 丢消息是**接线缺陷**(判重 + 整页停止),而现有测试只覆盖 `parseHistoryPage`/`toEntity` 等纯函数,`historySync` 的接线**没有接缝 ⇒ 无守卫**(client/AGENTS.md §11 已登记为已知覆盖缺口)。

**方案**(沿用本仓库既有窄注入先例 `publisher`/`validator`,见 `NoticeRepository` 构造器)。**构造点共 10 处**(7 个 JVM 单测:`NoticeRepositoryIncomingTest:45`/`BacklogTest:39`/`ConnectTest:51`/`SendTest:57`/`MessageDetailSourceTest:54`/`MainActivityBackNavigationGuardTest:63`/`MainActivityExactAlarmGuideTest:54`;2 个 androidTest:`InjectedResourceUiTest:66`/`InjectedMessageUiTest:54`;+ `NoticeApp:34`),全部用命名参数(仅 `SendTest` 用 4 个位置参数),新参**置尾并带默认值** ⇒ **无需改动任何调用点**。

⚠️ **可见性:开工第一步必须先验证**:`HistoryPage` 现为 `internal data class`(`NoticeRepository.kt:158`),而 `NoticeRepository` 与构造器是 public ⇒ 该注入参数可能命中 Kotlin `EXPOSED_PARAMETER_TYPE`。若编译报错,把 `HistoryPage` 提升为 public(或抽出 public 的取页接口类型)即可 —— **不影响测试**(同模块测试能见 internal,既有 `injectIncomingForTest` 就是 internal 被测试直接调用)。

```kotlin
class NoticeRepository(
    /* … */,
    private val historyFetcher: (baseUrl: String, token: String, cursor: String?) -> HistoryPage? =
        ::fetchHistoryPageHttp,   // 现有 private fun fetchPage(:606-625)是**阻塞**函数(调用方在 IO 上)
)                                 // 原样上提为顶层 internal,注入点保留阻塞签名 ⇒ 实现零改动
```

**必须新增的用例**(Robolectric + 内存 Room,注入 fake fetcher 返回构造好的页):

| # | 用例 | 期望 |
|---|---|---|
| 1 | **隔周期同文**(同 topic、同正文、相差 1 天、不同 id) | **必须入库**(今天的 RED 用例) |
| 2 | 页内全部已存在 | `break`;fetcher 只被调用 1 次 |
| 3 | 页内出现早于 24h 的消息 | 停止翻页 |
| 4 | 超过 `MAX_PAGES` | 最多 5 页 |
| 5 | 距上次补洞 <60s | 被节流;`force = true` 时绕过 |
| 6 | 后台/前台入库后的通知与未读(裁定 D7 后改写) | 后台:N 条 ⇒ **徽标 +N** + **一条**汇总通知(N=1 为单条消息通知)+ 发事件;前台:入库即未读(**也计入徽标**)、不弹通知 |
| 7 | 已存行是**本机发出**(`isOutgoing`) | 判为同一条(接线守护 `client/AGENTS.md` §11 记的「`existingIsOutgoing` 短路(2026-10-01 终审修复波)」) |
| 8 | fetcher 返回 `null`(网络失败) | 不抛、静默停止、不影响后续调度 |
| 9a | 挂起恢复后的离线积压计数 | **可做**:`recover()` 带出 `inserted.size` 计入 |
| 9b | 冷启动/进程重建后的补回计数(裁定 D4=B,**已解锁**) | 冷启动 + 持久化 gap ≥ 阈值 ⇒ 计数与提示**都生效**;接口签名不变 |
| 10 | **并发 `historySync`**(force 与常规路径、或两个入口同时) | **只生效一次**:同一页不双跑、不产生双 `NOTIFY`/双未读/双 backlog |
| 11 | **`trimToSize` × 补洞** | 补回的旧消息不会「刚入库即被删」却仍计数/仍发通知;**补回 300 条后仍在库、且通知指向的行可打开**(批次豁免一轮 trim) |
| 12 | `force = true` 与 60s 节流的状态交互 | `force` 是否写 `lastHistorySyncAt`、与常规路径并发时的行为被明确断言 |
| 13 | `nextId` 缺失 / 重复 / 页内乱序 | 不死循环、不重复入库、不因乱序提前 `break@pageLoop` |
| 14 | 注入 fetcher **抛异常**(不只是返回 `null`) | 异常被吞、不污染节流、不影响后续调度 |
| 15 | 补洞路径的 **id 撞号派生主键**(`storageId`) | 不覆盖既有行、不静默漏消息 |
| 17 | **双来源同一条**(live 载荷入库 + `/messages` 补回) | 只入库一次、只弹一次、未读只 +1(有 id 时靠 `sameIdRow`,无 id 时靠 5s 窗) |
| 18 | **分批补洞的续传**(D6) | 命中上限/限流而中断后,下次从**断点往更旧**继续;**旧缺口不被跳过** |
| 19 | **徽标 = 行级未读计数**(D7①) | 徽标 / 列表未读点 / 未读筛选三处同值;`markAllRead` 与补洞插入的竞态消失 |
| 20 | **汇总通知**(D7②) | N>1 ⇒ 一条汇总;N=1 ⇒ 单条消息通知;live 与补回同批**只发一条** |
| 21 | **按会话置读**(D7③) | 打开某会话只置读该会话;回前台**不再**全量置读 |

> 编号说明:**#16 / #18 属 D6(已裁定 B)的用例,在范围内**;表中 #9a/#9b 是从原 #9 拆出的两条。
> ⚠️ 用例 #10 的前提是**先把节流改成原子**:现状 `lastHistorySyncAt` 是 `@Volatile` + check-then-set(`NoticeRepository.kt:267`/`:548-549`),**无互斥**;本设计要求在同一临界区(CAS/`Mutex`)内完成「读-判-写」,否则并发校验过不了。

**两项已裁定的设计要求(§8 D6/D7,2026-10-08 用户拍板)**

**D6 = B(补洞窗口改为"往回补到接上为止")**:

- 现状硬边界:早于 `now - HISTORY_WINDOW_MS`(**24h**;`:41`)即 `break@pageLoop`(`:560`)⇒ **停机 >24h 的前段消息永久丢失**(今天实测 23.3 小时静默,只差 42 分钟踩线)。
- 改为:以**服务端 id 水位线**(本地最新的、**带数值 id** 的消息)为界,经 `before_id` **往回翻到接上为止**;上限 **20 页(=1000 条)且 7 天,先到者为准**。
- **⚠️ 续传(必须做,否则埋雷)**:水位线必须记录**补洞开始时**的位置并持久化;若命中上限/被限流而未补完,落一个**未补完标记**,下次**从断点继续往更旧翻**。若拿"当前本地最新"当界且分批补,**旧缺口会被永久跳过**。
- **trim 口径(裁定:补回批次豁免一轮)**:`trimToSize`(:668 `MESSAGES_LIMIT=500`)按 timestamp 删最旧,会把**刚补回的旧消息**立刻删掉,而通知指向的行可能已不存在 ⇒ 本批 `upsert` 后**不 trim**,由下一次常规 trim 收敛。
- 用例:`#3` 改为「遇水位线即停」;新增 `#16`(跨 >24h 空档仍补齐)与 `#18`(**分两批补洞,第二批把更旧的那半补齐**);`#11` 扩为「补回 300 条后仍在库、且通知可打开」。

**D7 = C(未读与通知:行级为唯一事实来源 + 汇总通知 + 按会话置读)**:

- **① 角标改为行级未读计数**:徽标取值从 prefs 单计数器 `unread` 改为 `COUNT(isRead = false AND isOutgoing = false)`(Room Flow,新增 DAO 查询)⇒ 徽标 / 列表未读点(`NoticeViewModel.kt:40`)/ 未读筛选(`:48`)**三处永远一致**,且 `markAllRead` 与补洞插入的**时序竞态消失**。**行为变化**:前台补回的消息**也**计入徽标(现状恒 0)。
- **② 后台补回的通知**:N > 1 时发**一条汇总通知**(如「3 个会话收到 8 条消息」,点开进列表),`NotificationHelper` 新增汇总 builder;N = 1 **保持现有单条消息通知**;同一批里 live 与补回**同时命中时只发一条**(去重)。
- **③ 回前台置读改为按会话**:取消 `setForeground(true)` 里的 `markAllRead()`(`:380` 全量置读),改为用户打开某会话时 **`markTopicRead`**(`MessageDao.kt:71`,KDoc 在 `:70`)—— 方法名是 `markTopicRead`(不是 `markReadByTopic`),且该 UI 接线**已存在**(`MainActivity.kt:190 → :666 → NoticeViewModel.kt:94`),无需新写。
- 用例:`#6` 期望改写(后台:N 条 ⇒ 徽标 +N、汇总一条;前台:入库即未读但不弹);新增「徽标 = 行级未读计数」「汇总通知 N>1 / N=1」「按会话置读」三条断言。

### 5.3 G3 可验证引导(不做免冻承诺)

设置页现状:`ui/SettingsRows.kt:38-39` 有「自启 / 后台运行引导」「忽略电池优化」两条;精确闹钟一次性引导在 `MainActivity.kt:1334`。改动:

1. **「后台运行状态」行**(新):显示近期打点结果,如
   `后台冻结:近 24h 12 次 · 上次挂起 96 分钟(10-08 08:03) · 上次补回 2 条`
   ⚠️ **这三个数字目前没有数据来源,必须一并定义持久化模型**:新增一组独立 prefs(`suspendCount`/`lastGapMs`/`lastResumeAt`/`lastInserted`,含 24h 窗口清理);并让 `historySync` 把 `inserted.size` **带出**(现返回 `Unit`、只打 `SYNC done`,`NoticeRepository.kt:546`/`:602`)—— 否则这一行实现不出来。
2. **「系统白名单」自检**(新):读 `Settings.System.getString(cr, "perf_proc_protect_list")` 等**可读**键(读不需权限 —— 已核对 manifest 无 `WRITE_SETTINGS`),只展示三件事:**是否读到 / 原值 / 该项的实测状态**(`perf_proc_protect_list` = 实测**无效**;`power_*` 三键 = **不可判**;其余 = 未测)。**禁止**任何「已加入 ⇒ 不会冻结」的推断措辞。
3. **文案修订**:把「忽略电池优化」副标题(现为「厂商省电策略可能杀死后台服务」)改为实测口径;补「省电策略 → 无限制」与「最近任务加锁」两条,并各带**实测/未实测**标注:
   - `省电策略 → 无限制`:实测**未阻止**冻结(HyperOS 3);
   - `最近任务加锁`:未实测(§7 待验证);
   - `自启动`:未授权时实测**开机 6 分钟无进程**(兜底 job 是否兜底未验证,§3.8)。
4. **跳转**:自启引导优先用 MIUI 直连组件(本机已确认存在)`com.miui.securitycenter/com.miui.permcenter.autostart.AutoStartManagementActivity`,失败回落 `APPLICATION_DETAILS_SETTINGS`;本机另有一个**可解析的省电页组件** `com.miui.securitycenter/com.miui.powercenter.PowerMainActivity`(`cmd package resolve-activity` 复核可解析)—— 注意 `com.miui.powercenter` **不是一个已安装的包**,该 Activity 属于 `com.miui.securitycenter`。
5. **回前台提示(裁定 D3 = B + C2 + C3)**:复用**既有**通道 —— `repository.backlog` → `MainActivity.kt:274-277` 的 Toast → `backlogText(n)`(`BacklogSummary.kt:19`),只做三件强化:
   - **文案分流(C2)**:检测到挂起 ⇒ 「后台挂起期间收到 N 条消息」;重启/进程被杀等离线 ⇒ 保持「离线期间收到 N 条消息」;
   - **频率上限(C3)**:同日最多提示一次(持久化「今日已提示」);
   - **覆盖冷启动(D4)**:靠 `wasAway` 的第三来源(§5.1)生效 —— 否则最严重场景永不提示。
   - **D(汇总通知)不做**:后台补回已有消息通知,再加一条会抢同一渠道。

### 5.4 可观测性(为下一次「收不到」自证)

新增 `[SUSPEND]/[RESUME]/[RECOVER]` 三行(走既有 `NoticeLog` → logcat + `filesDir/logs` 环形 512KB×3;`LogParser` 对 tag 无白名单,无需改解析器),并进入设置页「运行日志」。今天整场排查是**手工导出 1370 行日志**才看清的;这三行让同一结论在设备上直接可读。

**打点预算(硬约束)**:`[SUSPEND]`/`[RECOVER]` 只在命中时打(低频);`kind=NONE` 只在状态变化或整点后首次打、**不接 10s 心跳** ⇒ **环形日志保留期不得低于现状**(§6 有验收项)。

## 6. 验收

**JVM(必须全绿;实施前基线 403 例 / 59 suite / 0 失败)**

**实施后实测(2026-10-08,分支 `feat/android-background-freeze-recovery`)**:全量 **508 例 / 66 suite / 0 失败 / 0 错误 / 0 跳过**
(`bash client/android/rebuild-ui.sh :app:testDebugUnitTest --rerun`,由 `app/build/test-results/testDebugUnitTest/*.xml` 聚合;66 个 XML 同一批)。
净增 **105 例 / 7 个新 suite**:Task1 21(`SuspendWatchdogTest`)+ Task2 16(`FreezeStatsTest`)+ Task3 13(`NoticeRepositoryHistorySyncTest`)+ Task4/5 12 + Task6 12(`SuspendWatchdogDispatchTest`)+ Task7 12(`SuspendWatchdogWiringTest`)+ Task8 2 + Task9 2(`NoticeRepositoryUnreadBadgeTest`)+ Task12 9 + Task10 6(`NoticeBackfillNotifyTest`)—— 同时改动了若干既有用例(Task9 改 2 条、Task12 改 2 条、Task4/5 与 Task8/9 的 Flow/口径同步)。

**已留档的 mutation 证据(每条都是「实现正确 ⇒ 移除该防护后守卫变红」,原始输出见各 Task 报告)**:
- 用例 #1(补洞跨天同文必须入库):判重回退为 `existsByFingerprint` ⇒ `crossCycleIdenticalContentIsBackfilled FAILED expected:<2> but was:<1>`;
- 用例 #10(补洞原子化):`syncMutex.withLock` 换成 `run` ⇒ `concurrentCallsAreSerializedAndFetcherRunsOnce` + `concurrentForcedCallsDoNotDoubleCountBacklog` 两条同时 FAILED;
- 风暴用例(Task 6):去掉「同一分钟一次」限流 ⇒ `fourConcurrentEntriesProduceExactlyOneRecover FAILED expected:<1> but was:<4>`;
- 批次 trim 豁免(Task 5):补回 `trimToSize` ⇒ `FAILED 批次豁免一轮 trim => 600 条都还在 expected:<600> but was:<500>`;
- 同日 Toast 门控(Task 12):`alreadyShownToday` 分支的 consume `true→false` ⇒ 2 条 FAILED(证明「抑制提示但仍消费」被守卫);
- D7② 汇总通知(Task 10):去掉「抑制该批单条」⇒ `expected:<1> but was:<2>`;让 N==1 也走汇总 ⇒ `expected:<1> but was:<0>`。
- 5.2 的用例(`#9a`/`#9b`/`#10`–`#15`/`#17` 必做;`#16` 视 D6);
- **用例 #1 在当前 master 上是 GREEN,不是 RED**:判重时间窗修复 `932d252` 已 merge,`isSameMessage` + 5s 窗已在 `NoticeRepository.kt:43-82`/`:567-571` ⇒ 它的定位是**回归守卫**。要证明这条守卫**真的守着**,验收必须包含一次 **mutation**:把 `historySync` 的判重回退为 `existsByFingerprint`(即设备上那版的行为)⇒ **#1 必须变红**;
- 5.1 的纯函数边界:`suspendKind`(四态 + 阈值边界 + 两钟差 0/5s/一半)、`shouldRecoverInProcess`(阈值边界;**深睡场景** —— `gapUptime` 很小但 `gapElapsed ≥ 阈值` —— **必须触发**)、`shouldRecoverAcrossRestart`(首次运行 `lastSeenAtMs=0` 不触发;墙钟**回拨**不触发;墙钟**前跳**按「多一次补洞」容忍)。

**构建产物(release,2026-10-08 实测)**：`client/android/app/build/outputs/apk/release/app-release.apk`
- 大小 **4,110,667 bytes**;sha256 **`a92f8f028ed1fc368f135e5969cf48a6e085bd903e8cccb534a9adc535c8cdb9`**
- `apksigner` 证书 SHA-256 **`4386ad2867d5f0c8a562d8ee857a0db8ffbeb4fa371c67e066d88c17b4d44389`**(= 正式 release 证书)⇒ `adb install -r` 可覆盖安装、数据保留;`versionName 1.1.2` / `versionCode 5`
- 构建:`BUILD_TYPE=release bash client/android/build-all.sh` → `BUILD SUCCESSFUL in 4m 29s`
- ⚠️ 真机验收时**必须**与设备侧 `pm path` 拉回的 `base.apk` sha256 **逐字节比对**,防止装错包

**真机验收实录(2026-10-09,K90 / HyperOS 3 / Android 16;新包 sha256 `a92f8f028ed1fc368f135e5969cf48a6e085bd903e8cccb534a9adc535c8cdb9`)**

✅ **已实测通过**
1. **安装与指纹**:`adb install -r` 成功;设备侧 `pm path` 拉回的 `base.apk` sha256 与本地**逐字节一致**;`apksigner` 证书 = 正式 release 证书 ⇒ 数据保留。
2. **挂起判定与两分量打点(实测行频)**:`[SUSPEND] kind=NONE gapElapsedMs=10003 gapUptimeMs=10003`(10s 心跳;`kind=NONE` 仅在状态变化/整点后首次打 ⇒ **1 行/小时**);`[RECOVER] force=true inserted=0 reconnected=false` ⇒ **5 分钟一次(12 行/小时)**;并发入口命中限流时 `[RECOVER] throttled=true` 实测出现。
3. **进程死亡 12 分钟 → 冷启动跨进程判定**:`[SUSPEND] kind=FREEZE_HINT gapElapsedMs=720107 gapUptimeMs=null` + `[RESUME] kind=FREEZE_HINT gapElapsedMs=720107` + `[RECOVER] throttled=true` + `W [RECOVER] watchdog 入口异常: NotConnected`(被捕获,未崩溃)。`gapElapsedMs` 与死亡窗口一致;`gapUptimeMs=null` **未被当成深睡** ✓。
4. **断连 → 重连**(`svc wifi/data disable` 6 分 40 秒):断网瞬间 `[MQTT] state=RECONNECTING` + `[KEEPALIVE] … force=true`;重试间隔 2/5/8/16s 后稳定 30s(**无风暴**);5 分钟 alarm 入口照常触发;B 兜底 `[RECOVER] watchdog 入口异常: ConnectFailed`(确实尝试了 `forceReconnect`);恢复网络后 **7 秒内** `[MQTT] state=CONNECTED` + `[SYNC] history sync done`;窗口内 `[RECOVER]` 恰好每 5 分钟一次;**全程无 ANR**。
5. **设备状态还原核对**:`wifi_on=1 / mobile_data=0`(原值)、待机桶 `5`(原值)、`persist.sys.powmillet.enable=true`、`cached_apps_freezer=disabled`、其余 `settings` 均为原值;无残留采集进程。

❌ **未通过 / 未验证(本轮如实记录)**
6. **真实 MIUI 冻结(`greezer` cgroup 冻结)无法复现**:自 2026-10-08 12:34 重启(`ro.boot.bootreason=reboot,shell`,即当天「重启 A/B/A」实验)后 `dumpsys greezer` 对本包恒为 `frozenTime=0 / count=0`,静置期间一次未冻。**四条制造路径全部失败并留证**:自然发生(未出现)/ `am freeze <pid>`(AOSP `CachedAppOptimizer.freezeAppAsyncInternalLSP` 抛 NPE,根因 `cached_apps_freezer=disabled`,开启需重启而**重启未授权**)/ `kill -STOP`(`Operation not permitted`)/ `am set-standby-bucket`(`set 45` 被 ROM 忽略、`set 5` 报 `Cannot set the standby bucket to 5`)。⇒ **「被真实冻结后能否及时唤醒并补收」仍是未验证**,只有 JVM 用例覆盖 `kind=FREEZE_HINT` 与深睡场景。
7. **验收项 7 的打点预算按字面未通过(实测数据)**:`[SUSPEND]` 1 行/小时 + `[RECOVER]` 12 行/小时 ≈ **13 行/小时**,而该项写「≤5 行/小时」—— 与 D1 的 T=5 分钟自相矛盾。实测值已记录,**口径裁定待用户**(改口径 / T 调 15 分钟 / B 分量仅在有补回时打点);**环形日志 16 天保留期需按 13 行/小时重估**。
8. **超出本轮范围**:用户 2026-10-09 明确把本轮收窄为「唤醒/重连」⇒ 消息重复与补洞正确性(D6 隔周期同文、>24h 空档、断点续传 20 页/7 天)、可见性(D7 角标/汇总通知/按会话置读、D4 回前台提示)**本轮未做设备侧验收**。

**真机(K90,HyperOS 3;COL-AL10 可选对照)**
1. **端到端补收(长冻结路径)**:熄屏前用 `cronctl notify --topic notice/task` 打一条;**保持熄屏 ≥12 分钟**(必须 > `SUSPEND_THRESHOLD_MS`=10 分钟,否则判 `NONE` 不会 recover —— 此处即本文档 v2 的**阈值/验收对齐**修正);亮屏后**分两段**断言:
   - **≤3 秒**:出现 `[RESUME]` + `[RECOVER]`(只验「判定与入口在跑」);
   - **≤30 秒**:该消息**出现在会话列表里**(上限推导:`forceReconnect` ≤10s + Suback 5s;`historySync` 每页 10s × ≤5 页);
   - **不接受**「看起来正常」:必须有日志原文 **+** 会话里的那一条。
2. **短冻结(6–7 分钟)只验结果**:同样熄屏 ~7 分钟(低于阈值),断言**消息最终补回**(走既有 alarm/probe 路径),**不要求** `[SUSPEND]` —— 这是有意的取舍,防止把 Doze 正常推迟(+240s)误判为挂起。
3. **隔周期同文(本地同构,当天可执行)**:用本地 `notice-server` + `adb reverse tcp:7777`(与 R10b 同法)造 **同 topic、同 content、时间戳相差 1 天**的两条,走 `/messages` 补洞,断言**两条都入库**;真机 `notice/quark` 连续两天只作**长期观察**(依赖外部 cron,当天不可复现、不能拒)。
4. **冻结发生在 `CONNECTED` 状态下**:连接正常但进程被冻(或直接注入「距上次存活 40 分钟」),断言解冻后**仍补回** —— G1 的主要新能力,专治僵尸连接。
5. **不产生重连风暴**:同一挂起窗口内连续多入口(ON_START + alarm + job + 心跳)触发 ⇒ 断言**恰好一行 `[RECOVER]`**、且无第二次 `forceReconnect`。
6. **不阻塞主线程 / 无 ANR**:`recover()` 全程在 IO;用 strict-mode 或「发送一条消息的同时触发 recover」断言界面不卡、发送不打挂(若被 `fail_all_contracts()` 打挂,须把该语义写进文案)。
7. **日志保留期不下降**:打点接入后,环形日志仍覆盖 ≥16 天(现状 09-23 → 10-08 / 1370 行)。
8. **不可复现时的退路**(今天 13:12 起 `bucket=5`):用 `input keyevent 223` 熄屏;若未命中挂起,只要求出现一次**低频** `[SUSPEND] kind=NONE`(状态变化或整点后首次)。
9. **回滚确认**:所有 `settings put system` 实验项恢复原值(命令见附录 A)。
10. **D6(已裁定)**:单测 `#16`(跨 >24h 空档仍补齐)、`#18`(分两批补洞,第二批把更旧的那半补齐)、`#11` 扩展(补回 300 条后仍在库、通知可打开);真机用「`/messages?before_id` 直接构造翻页」断言(避免真停机 24 小时)—— 判据同上:**消息必须真的出现在会话里**。
11. **D7(已裁定)**:长冻结(≥6 分钟、≥5 条)复验 —— 徽标 = 行级未读计数、汇总通知(N>1 一条 / N=1 单条)、按会话置读;并确认「前台补回也计入徽标」「回前台不再全量置读」这两处**行为变化**符合裁决。
12. **冷启动路径(D4)**:杀进程/重启 → 打一条消息 → 打开 app ⇒ 断言出现**提示**且计数生效(`#9b`)。

**拒绝的验收方式**:「单测过 / 构建过」不等于修好 —— 今天的缺陷正是单测全绿而真机静默丢消息。

## 7. 风险与未验证项

| 项 | 说明 |
|---|---|
| **免冻不可控** | 同机同 app 同一天内 bucket `10`→`5`、行为从「反复被冻」反转为「**约 26 分钟一次不冻**」(12:43:13 前台 → 13:09:08 触发;§3.7)。**任何「免冻」表述都是承诺不能兑现的东西** |
| 挂起阈值与网络预算 | 10 分钟由 5 分钟闹钟推出(R12 实测 Doze 单次可推迟 +240s,故不下调);深睡下 Doze 维护窗口可达小时级 ⇒ 会反复触发补洞。**必须设上界**:≤1 次/分钟且 ≤20 页/小时;`historySync` 走 `HttpURLConnection`、**不判断 metered**,记为已知限制(§8 D1/D2) |
| **双来源竞态被放大** | `recover()` 让「live 载荷入库」与「`/messages` 补回」几乎必然同时发生:有数值 id 的靠 `sameIdRow`(D1)短路,残余风险在**非 JSON / 无 id 载荷**(只能靠 5s 窗)。client/AGENTS §11 已登记「双来源时间戳可能差 >5s ⇒ 重复 NOTIFY」,本设计把它从偶发变成每次挂起必走 ⇒ 必须有用例 #17 |
| `power_*` 三键 | **不可判**(A/B 拿不到基线);若日后 bucket 衰减回可冻状态,可补做(附录 A 给了命令) |
| 「最近任务加锁」 | **未实测**;社区称有效,但在本机未验证 ⇒ 文案不得写成结论 |
| 音频焦点手段 | 社区 HyperOS 3 实测案例存在(Termux 场景),本设计**列为非目标**(欺骗系统 + 耗电),用户 2026-10-08 未选 |
| broker 离线重投 | mochi 侧行为未验证;本设计不依赖(一律走 `/messages` 补洞) |
| A9 冷启动不计数(**已裁定修**) | client/AGENTS.md §11 登记的已知限制(`awaySinceLastConsume` 初值 false)。**D4 已裁定并入**:`outOfForegroundRecovery()` 增「持久化 gap ≥ 阈值」来源 ⇒ `countsAsOfflineBacklog` 的 4 参接口**不变**(原「需动 4 参接口」的判断在有了持久化 `lastSeenAtMs` 后不再成立);收口时须订正 AGENTS 该条目 |
| **持久化 job 兜底自启** | **未验证**(§3.8):R12 的 15 分钟 `setPersisted` job 能否在重启后把服务拉起,本机未取到证据(被 `am start` 抢跑);可另起一轮「重启后不碰手机、盯 0–20 分钟」验证 |
| **补洞 24h 硬边界** | `HISTORY_WINDOW_MS=24h`:停机 >24h 的前段消息**永久丢失**(今天已实测 23.3 小时静默);是否放宽见 §8 D6 |
| **D7 的两处行为变化(用户可见)** | ① 徽标改**行级来源** ⇒ 前台补回的消息**也**计入徽标(现状恒 0);② 回前台**不再全量置读**(改为按会话)⇒ 未读点会保留到用户真正打开该会话。两者已由 §8 D7 裁定,实施时须在 `client/AGENTS.md` §11 记明(仓库无 client changelog,不另设) |
| **trim 豁免与 `MESSAGES_LIMIT`** | 补回批次豁免一轮 trim ⇒ 库可能**暂时超过 500 条**,由下一次常规 trim 收敛(§5.2 D6);须有用例守住"补回的行不会被立刻删" |
| **续传状态是新持久化面** | D6 的断点/未补完标记 + D1 的 `lastSeenAtMs` + D3 的「今日已提示」+ §5.3 的统计计数 —— 都落在一组 prefs 上,**损坏/丢失必须降级为"多补一次"而不是"不补"** |
| 其它机型/版本 | 只实测 K90(HyperOS 3);COL-AL10 仅测「重启后 2.4 小时无进程」一条。EMUI/ColorOS 等未验证 |
| 写坏系统键的教训 | `power_alarm_white_list` 因 `adb shell` 二次分词被截断一次(已恢复)。**含空格的 settings 值必须把整条远端命令单引号包起来** |

## 8. 决策裁定(2026-10-08 用户逐条拍板)

逐条讨论过程与备选方案见 **§9.5**;下表是**最终裁定**,实施时不得再改口径。

| # | 事项 | 裁定 | 关键参数 / 落地要求 |
|---|---|---|---|
| D1 | 挂起检测机制 | **C:两者结合** | A 分量=判定命中即**立即**触发;B 分量=距上次**补洞尝试** ≥ **5 分钟**兜底(`lastHistorySyncAt`,失败也刷新);页数**令牌桶 ≤20 页/小时** |
| D2 | 强制补洞节流 | **B:挂起恢复绕过节流** | 全局「**同一分钟最多一次**」+ 复用同一把锁(顺带修 check-then-set 无互斥);`force=true` **也刷新** `lastHistorySyncAt` |
| D3 | 告知用户 | **B + C2 + C3** | 设置页状态行 + 白名单自检;回前台提示**复用既有 backlog Toast 通道**,文案区分「挂起恢复」/「离线」,**同日最多一次**;**D(汇总通知)不做** |
| D4 | 是否并入 A9 | **B:并入** | `outOfForegroundRecovery()` 增第三来源「持久化 gap ≥ 阈值」;**4 参接口不动**;`client/AGENTS.md` §11 的 A9 条目随实施收口订正 |
| D5 | 验收/评审流程 | **不在本 spec 裁定** | 用户 2026-10-08 划归**后续流程**;plan 里留一行待定 |
| D6 | 补洞窗口 | **B:往回补到接上为止** | 服务端 **id 水位线**;上限 **20 页(=1000 条)& 7 天**,先到者为准;**补回批次豁免一轮 trim**;必须做**续传/断点**(水位线记补洞起点 + 未补完标记,下次从断点往更旧翻) |
| D7 | 长冻结后的未读/通知 | **C + 三子项全采纳** | ① 徽标改为**行级未读计数**(唯一事实来源);② 后台补回 N>1 发**一条汇总通知**、N=1 保持单条、与 live **去重**;③ 回前台改**按会话置读**(取消 `markAllRead()` 全量置读) |

## 9. 审核台账(两阶段,2026-10-08)

本文经**两阶段审核**;所有发现均已回改(唯一例外是 §9.3 标注的「部分采纳」)。台账如下,便于对照两份评审。

### 9.1 第一阶段:作者自查(12 处)

窗口↔数字错配(§3.3);logcat 证据强度未标注;代码坐标缺失(`:320-323`/`:548`/`shouldForce`);注入签名与 master 不符(阻塞 vs `suspend`);D6 缺行号与页数常量;打点误写「通知中心」;alarm/job 接线行含糊;thawReason 缺读数时刻;§1 非目标与本文自身位置矛盾;§6 缺时间上界;bucket 时刻写错;插入重复句。

### 9.2 第二阶段评审 B:设计与可执行性(22 条,**全部采纳**)

| 级别 | 条数 | 代表结论 |
|---|---|---|
| P0 | 2 | ① 10 分钟阈值与 §6「熄屏 ≥6 分钟」**自相矛盾**(6<10 ⇒ 判 NONE)⇒ 阈值/验收对齐:验收改 **≥12 分钟**,并写明「短冻结只验结果、不带挂起标签」;② 用例 #1 在当前 master 上是 **GREEN 而非 RED**(判重修复 `932d252` 已 merge)⇒ 改为**回归守卫 + mutation 验收** |
| P1 | 13 | `kind` 只能算粗标(两钟同步 ≠ 被冻,且冻结与深睡可同时发生);墙钟前跳会误判;未定义 `lastSeen` 写入时机 ⇒ 会连发 `forceReconnect`;漏掉 **10s 心跳 / FGS 降级路径 / `BACKFILL_ONLY` / 冷启动** 等入口 ⇒ 收敛为单一 `suspendWatchdog()`;`ForceReconnect` **非幂等**(`fail_all_contracts()` 会打挂在途发送)且**不能抢占**卡住的 connect;未指定调度器(主线程 ANR 风险);构造点实为 **10 处**;`HistoryPage` 可见性;缺 6 条用例(并发/trim/游标/fetcher 抛异常)且节流需原子化;D6 与 `MESSAGES_LIMIT=500` 冲突;D7 缺行级 `isRead`;状态行无数据来源;`kind=NONE` 会吃掉日志保留期;≤10 秒余量不足 ⇒ 拆 **≤3s / ≤30s** |
| P2 | 7 | 行号 `:113`→`:111-116`(CONNECTING 在 `:115`);白名单展示口径;quark 验收当天不可执行 ⇒ 改**本地同构**;验收补 (a)(b)(c);双来源竞态;网络预算上界 |

### 9.3 第二阶段评审 A:证据与事实(19 条,**采纳 18 + 部分采纳 1**)

| 级别 | 条数 | 代表结论 |
|---|---|---|
| P0 | 2 | ① §3.3 窗口**起点与时长配对错**(原写 `08:00:06 → 09:45:03` 跨了一次 THAW)⇒ 改为 `08:03:24 → 09:45:03.354` = **101.7 分钟**,另列 3 分 16 秒小窗口;② **不存在 `11:15:50` 的 THAW** —— 那是**取证时刻**(当时仍冻结)⇒ 窗口改为 `11:08:53.485 → 11:19:25.733`(**Activity Resume**)= **10 分 32 秒** |
| P1 | 8 | 窗口 2 时长 7 分 16 秒 → **8 分 16 秒**;`com.miui.powercenter` **不是已安装的包**(该 Activity 属 `com.miui.securitycenter`);`:113` 坐标;§3.8「`BOOT_COMPLETED` 未被投递」**超出证据** ⇒ 降级为「与之一致,但不能据此断定」;**待机桶归因是假设**(重启是混杂变量)⇒ 全篇标注为「同向相关,非因果」;9272 行不可复算 ⇒ 改用可复算口径(74 900 行)且只作旁证;§0 把三个窗口的数字揉成一句 ⇒ 按窗口分列;alarm 计数需与同机上游包区分 |
| P2 | 6 | 重复句;27 → 26 分钟;摘录省略线程号/后缀;F1 编号对齐 AGENTS §11;全库 79 → **80 条**(id 0–79);UI 引用加省略号 |

**唯一「部分采纳」**:A 建议把「某页全已存在即 `break`」降级为纯开发者解释。我方**采纳降级**(改为「未在设备上单独测量是 skip 还是 break 先起作用」),但**不接受其理由** —— A 的论据是「其他 topic 也有新消息 ⇒ 该页不可能全已存在」,而「有新消息」≠「本地未存在」:那些消息多数是 live 已收到的,因此**整页仍可能被判成全已存在**。

### 9.4 无法长期复核的断言(已在正文就地标注)

下列数字取自 2026-10-08 会话输出、**未入库**(临时文件随后被清理/已不完整),正文均按「旁证 / 不可复核」标注,**不单独作为结论依据**:`dumpsys greezer` 的 `08:00:06`/`08:03:21` 记录;`dumpsys alarm` 的 85 wakeups(重启前读数,重启后同 tag 计数重置);进程存活「8 天 2 小时 42 分」;`dumpsys activity exitinfo` 的 0 条(**A 已用只读 adb 复核为真**);§3.6 第 5/6 项的写入/回读输出;§3.8 的 COL-AL10 与 09-30 两条;§3.5 的 `HTTP 200 clients:2`。

> 后续若要做**可长期复核**的证据链,应把关键 `dumpsys` 原文随文档一并归档(本轮未做:用户当时只授权落盘本 spec 一个文件)。

### 9.5 决策裁定过程(2026-10-08,逐条讨论)

用户要求"逐一讨论裁定",故 D1–D7 逐条过:每条给出机制、代价与**数字**(实测窗口 / HTTP 频次 / 与 §7 预算的耦合),由用户逐条拍板;唯一未在本轮裁定的是 **D5(验收/评审流程)**,用户明确划归后续流程。裁定结果见 **§8**。

讨论中被互相牵出、因而一并定的耦合项:

1. **D1 的 T 与 §7 的页数预算冲突**:T=5 分钟 + 每次 ≤5 页 ⇒ 最坏 60 页/小时 > 原先写的 20 ⇒ 因此引入**令牌桶**(探测频繁、重活限流)。
2. **D1 的 `kind` 只能算粗标**:两钟同步推进 ≠ 进程被冻,且冻结与深睡可同时发生 ⇒ kind 降级为提示、日志必写两个原始数字。
3. **D6 的水位线 + 分批补洞 ⇒ 续传**:若以"当前本地最新"为界且分批补,旧缺口会被永久跳过 ⇒ 必须持久化断点。
4. **D6 的 trim 与 `MESSAGES_LIMIT`**:补几百条会被 `trimToSize` 立刻删掉 ⇒ 批次豁免一轮。
5. **D7 与既有 A9/backlog 通道**:回前台提示不必新建,复用现成 Toast;但冷启动覆盖依赖 D4。
6. **D7① 顺带消掉一个竞态**:球标改行级来源后,`markAllRead`(全量置读)与补洞插入的时序竞争自动消失。

## 附录 A. 关键复核命令(本次全部可用)

```bash
S=413f8462
# 版本与构建指纹
adb -s $S shell getprop ro.product.model; adb -s $S shell getprop ro.build.version.sdk
adb -s $S shell dumpsys package com.notice.android | grep -E 'versionName|versionCode|lastUpdateTime'
adb -s $S shell pm path com.notice.android
# 冻结证据
adb -s $S shell dumpsys greezer | grep -a '10320'
adb -s $S shell dumpsys greezer | grep -a 'pkg: com.notice.android'
adb -s $S shell "cat /sys/fs/cgroup/apps/uid_10320/pid_$(adb -s $S shell pidof com.notice.android | tr -d '\r')/cgroup.freeze"
adb -s $S shell dumpsys activity processes | grep -B2 -A6 'com.notice.android' | grep -E 'isFrozen|isFreezeExempt'
adb -s $S shell settings get global cached_apps_freezer
# 免冻实验项(写入前先备份;值含空格必须把整条远端命令单引号包起来)
adb -s $S shell settings get system perf_proc_protect_list
adb -s $S shell "settings put system power_alarm_white_list 'com.android.providers.calendar, myapplication,com.notice.android'"
adb -s $S shell am get-standby-bucket com.notice.android
# 保活与日志
adb -s $S shell dumpsys alarm | grep -A3 'com.notice.android'
adb -s $S logcat -d -s Notice:* | tail -40
# 熄屏(注意:26 有时不生效,223=KEYCODE_SLEEP 更可靠;dumpsys power 本 ROM 无 mScreenOn,用 deviceidle)
adb -s $S shell dumpsys deviceidle | grep mScreenOn
adb -s $S shell input keyevent 223
```

## 附录 B. 本次被否证的假设(避免后人重复投入)

| # | 假设 | 否证证据 |
|---|---|---|
| B-1 | 「卡在 CONNECTING 101 分钟 = 内核缺连接超时」 | `rustmqtt.rs:221` 有 `CONNECT_TIMEOUT=10s`,失败转 `Reconnecting{attempt}`(:608-619);且 Greezer `08:03:21 THAW(screen on)` / `09:45:03 THAW(Activity Start)` 与 app 日志毫秒对齐 ⇒ 是**进程被冻**,超时等解冻才到期 |
| B-2 | 「FGS / 电池优化白名单 / Doze 白名单能免冻」 | `cached_apps_freezer=disabled`(AOSP 冻结器未开)+`freezer_cutoff_adj=900`;白名单与 FGS 早已具备,11:08:53 仍被冻 |
| B-3 | 「三个 `power_*` key 生效后被缓存,故还原设置仍不冻」 | 重启清空缓存后 `count=0`、历史为空、仍不冻(§3.7) |
| B-4 | 「最近前台过 → 10–23 分钟内不冻;窗口过期即恢复冻结」 | 距最后前台 26 分钟后触发,仍不冻且 `count=0`(§3.7) |
| B-5 | 「app 被系统杀死导致收不到」 | 进程连续存活 8 天 2 小时;`onCreate` 全在 09-30 之前;`onDestroy` 0 次;`exitinfo` 0 条 |
