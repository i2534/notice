# Android 真机端到端冒烟(notice E2E smoke)

一条可重复执行的真机冒烟链路:

```
本机 broker(notice-server, 9090/9091) ──adb reverse──▶ 设备 127.0.0.1
      ▲                                                        │
      └── curl POST /webhook(发消息)                 debug APK(MQTT 订阅 notice/#)
                                                               │
                                              前台:uiautomator dump 查正文
                                              后台:dumpsys notification 查标题
                                              token:shared_prefs 必须只有密文
```

## 前置

- 1 台已连接真机:`adb devices` 可见且状态为 `device`(脚本默认取第一台,可用 `SERIAL=` 指定);
- 宿主有 `go`(首次运行会 `go build` 出 `server/notice-server`,该文件已 gitignore);
- Docker 镜像 `notice-android-rust-builder:latest` 就绪(非 `SKIP_BUILD=1` 时要构建 APK);
- 宿主 `9090`/`9091`/`9092` 未被占用(脚本会前置检查并直接报错退出);`TLS_WORLDLINE=1` 时**另需 `8443` 空闲**(世界线 wss/https 端口);
- **不要**在跑 E2E 期间手动操作设备(会干扰前台/后台判定与 uiautomator dump)。

## 用法

```bash
# 默认:构建(uniffi-bindgen + cargo-ndk + gradle)+ 安装 + 全链路断言
bash client/android/e2e/run-e2e.sh

# 复用已有 APK(验证可重复执行,不重新构建)
SKIP_BUILD=1 bash client/android/e2e/run-e2e.sh

# 指定设备
SERIAL=9YE0218516009203 bash client/android/e2e/run-e2e.sh

# Task 16:离线 WSS 世界线(test-tls-root debug .so + 世界线自签 CA,broker/http 都走 wss://localhost:8443)
TLS_WORLDLINE=1 bash client/android/e2e/run-e2e.sh
```

成功时最后一行打印 `E2E PASS  (artifacts: ...)` 且退出码为 0;任一断言失败则非 0 退出并留下证据(见下)。

`TLS_WORLDLINE=1` 会用 `NOTICE_TEST_TLS_ROOT=1` 构建带信任注入的 debug .so,并起
`core/notice-mqtt/tests/tls_worldline.sh`(wss:8443 + mqtts:8883);世界线 CA 以**单行 base64** 注入
(`notice_e2e_ca_pem_b64`,多行 PEM 经 adb 会被截断),broker/http 都指向 `localhost:8443`(经 `adb reverse tcp:8443`);
脚本退出(成功/失败/中断)时都会自动 `down` 停掉世界线,不留容器占着 8443。

## 断言口径(9 步)

| 步骤 | 断言 | 阳性对照 |
|---|---|---|
| 1 | broker `GET /health` 200 | 端口 9090/9091/9092 前置检查(占用即 FAIL) |
| 2 | `adb reverse tcp:9090/9091` | — |
| 3 | `install -r` 成功 | **只覆盖安装,不卸载/不清数据** |
| 4 | 配置注入(`am force-stop` + 带 `notice_e2e_*` extras 启动) | 注入失败会在 `logcat` 留 `E2E` 行 |
| 5 | 前台:dump 内含本轮唯一正文 | dump 必须含 `package="com.notice.android"`,否则本轮作废 |
| 6 | 后台:`dumpsys notification` 含本轮唯一标题 | 标题必须落在 `pkg=com.notice.android` 的 `NotificationRecord` 块内 |
| 7 | `shared_prefs/notice_cfg.xml` 含 `token_enc`(**先正**),且不含明文 token(**后负**) | 先正后负:文件不存在时负断言会空转通过 |
| 8 | 截图存档 | — |
| 9 | 含资源 URL 的消息被 App 取图 ⇒ 服务端 `/api/res/` 的**成功** GET 计数增长;broker 停机后重进页面计数不再增长 | 只覆盖「服务端成功读」口径:停机后不增长**不能**证明 Coil 磁盘缓存命中免网络(见 notes 未验证项),也区分不了内存/磁盘缓存 |

**为什么每轮要发唯一内容**:仓储按 `topic|content` 指纹 + **5s 时间窗**(2026-09-30 起)去重,
**窗口内**重复同一条会被 SKIP;**窗外**重复会被当新消息(所以脚本仍每轮发唯一正文,避免落在窗口内被 SKIP);
而后台通知只在"非前台收到**新**消息"时发射。最多 6 轮 × 5s,正文形如 `<body>-<轮次>`。

**为什么第 9 步每次上传的图片也唯一**:资源 id 是**内容寻址**的,内容固定的 PNG 每次都得到同一个
id / Coil `diskCacheKey`;而 `install -r` 保留 app 数据与 Coil 磁盘缓存、`SKIP_BUILD=1` 又是支持的
重跑方式 ⇒ 重跑会命中缓存、不产生新的服务端成功读,第 (3) 段将**假 FAIL**。故脚本在 PNG 的 IEND
之后追加 16 字节随机数据(解码器读到 IEND 即停,不破坏 PNG 结构)。

### 第 9 步前置断言:organize=flat(必须来自本轮注入)

第 9 步只覆盖「服务端成功读」。若设备仍处于**会话列表**(organize=conv)模式,列表项走 `PlainSummary`
(`![](url)` 被换成文字「图片」、不创建 `MessageBodyView`)⇒ 正文里的资源图根本不会被取,计数不增长而**假 FAIL**。
故第 9 步前有两重前置断言:

1. 落盘值确为 flat:`shared_prefs/notice_cfg.xml` 含 `name="organize">flat<`;
2. **本轮** logcat 出现 `config injected ... organize=flat`(取自注入后落盘的 `logcat-inject-<stamp>.txt`)。

为什么用 (2) 证明「本轮」而非清键:清 prefs 键需删除整份 `notice_cfg.xml`(会连带清掉用户 token/主题),
破坏性高于断言所需,也违背脚本「不 `pm clear`」的既定约束;而 logcat 断言直接绑定本轮注入动作 ——
注入 extras 不完整时整块被跳过(`E2eLaunchConfig` 只打 WARN),上次运行残留的 flat 会骗过 (1)。

**注入前 `logcat -c` 必须成功**:上面 (2) 只认「本轮注入」。若 `logcat -c` 失败而被吞错(旧写法 `|| true`),
上一次运行残留的 `config injected ... organize=flat` 会命中 ⇒ 第 9 步假 PASS。因此清 logcat 失败时脚本
**硬失败**(没有可信的「本轮起点」就直接 FAIL,而不是继续跑)。

## 产物

`client/android/e2e/artifacts/`(**已 gitignore**)：

每次运行用同一个时间戳 `<stamp>`(`date +%Y%m%d-%H%M%S`)命名,重复运行不会互相覆盖:

- `broker-<stamp>.log` — 本机 broker 输出;
- `e2e-<stamp>.png` — 第 8 步的设备截图;
- `e2e-<stamp>-res.png` — 第 9 步结束时的设备截图(脚本不做像素判定,该截图**不带**资源渲染断言);
- 失败时额外留证(文件名带**步骤前缀**,避免第 5/6 步的轮次号 `$i` 互相覆盖):
  - `ui-control-step5-<轮次>.xml` — 第 5 步阳性对照失败的 dump;
  - `notif-fail-step6-<轮次>.txt` — 第 6 步通知全量;
  - `logcat-fail-step6-<轮次>.txt` — 第 6 步最近 500 行日志;
  - `notif-last-step6.txt` — 第 6 步最近一次通知快照。

## 断言原理

- **UI 断言**依赖 uiautomator 读 `TextView.getText()`(**完整文本**,不受 `maxLines=1 ellipsize=end` 影响);
  单列表显示正文、会话列表的摘要行同样渲染正文,两种组织方式都能命中。
- **通知断言**依赖 `dumpsys notification --noredact` 中的 `android.title`;厂商 ROM 输出形态可能不同,
  失败时看 `artifacts/notif-fail-step6-*.txt`。本机(HUAWEI COL-AL10, EMUI/API29)实测形态为
  `android.title=String (E2E-xxxxx-bg)`。
- **链路依据**:webhook 不传 topic 时回落到 broker 默认 topic `notice`(`server/config.yaml` 的 `mqtt.topic`、
  `server/handlers/webhook.go` 的 `topicForPublish`),客户端订阅 `notice/#`;MQTT 规范 4.7.1.2 允许
  `a/#` 命中 `a`,故端到端可达。

## 与计划原稿的差异(裁定要求)

- **不含 `pm clear`**:那是用户真机,清数据不可逆。改为 `am force-stop` 保证 `MainActivity.onCreate`
  重跑以重新注入配置;旧消息残留不影响断言(断言用每轮唯一字符串)。
- **每次 dump 带阳性对照**:先确认 dump 属于 `com.notice.android`,再做正文断言,避免"dump 到桌面假通过"。
- **只允许 `install -r`**:若报签名冲突请直接停止并报告,不要卸载/清数据。
- **`server/web/dist` 占位兜底**:`main.go` 用 `//go:embed web/dist/*`,`dist` 是 gitignore 的前端产物;
  干净 worktree 里不存在会导致 `go build` 失败。脚本检测到缺失会写一个占位 `index.html`(只保证可编译,
  E2E 不使用 Web UI)并打印 WARN。

## 设备假设

- 脚本按 `ro.build.version.sdk >= 33` 决定是否 `pm grant android.permission.POST_NOTIFICATIONS`;
  本次验证设备为 **API 29**(该分支未实测,API 33+ 需另跑)。
- 设备需支持 `adb reverse`(API>=21)。

## 故障排查

| 现象 | 处理 |
|---|---|
| `adb reverse` 失效 / 设备掉线 | 重插 USB;必要时 `adb kill-server && adb devices`;确认 `adb reverse --list` |
| `uiautomator dump` 阳性对照失败(rc=2) | App 不在前台(被通知栏/权限框/桌面盖住);看 `artifacts/ui-control-step5-*.xml`;确认没有手动操作设备 |
| 前台一直未见正文 | 看 `artifacts/logcat-fail-step6-*.txt` 里的 `I Notice : [MQTT] connect` 与 `[MSG] recv`;确认 broker 正常、`adb reverse` 在 |
| 后台未弹通知 | 先确认通知总开关与 `pm grant`;看 `artifacts/notif-fail-step6-*.txt`;确认 App 真的退到后台(HOME) |
| broker 起不来 | 看最近一次 `artifacts/broker-<stamp>.log`;确认 9090/9091/9092 空闲 |
| `go build` 报 `pattern web/dist/*: no matching files` | 手工 `npm --prefix server/web run build`,或让脚本自动写占位页 |
| 期望端口被占用 | 先停掉本机已有 broker(脚本不会替你杀别人的进程) |

## 已知限制

- 附件入口仍隐藏;资源图**加载**由第 9 步覆盖(仅覆盖「服务端成功读」口径;**不**证明 Coil 缓存命中免网络,也不区分内存/磁盘缓存;语音/其它 kind 仍不覆盖);
- 不校验未读计数、历史补洞、12h 风控;
- 不覆盖 release 变体(仅 debug APK + `BuildConfig.DEBUG` 注入入口);
- CI 无设备,脚本仅本地跑(不进 `.gitlab-ci.yml`)。
