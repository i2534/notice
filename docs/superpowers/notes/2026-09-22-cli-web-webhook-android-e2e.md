# CLI / Web / Webhook / Android 真机端到端测试(公网 https://9e6.myds.me:7777)

> 时间:2026-09-22 22:47–22:53 · 目标:用**当前 HTTPS 公网部署**对四个消费面做真机验证 · 结论:**四端核心链路全通**,发现 3 个缺陷/缺口

## 0. 被测环境

| 项 | 值 |
|---|---|
| 部署地址 | `https://9e6.myds.me:7777`(Web + HTTP API + WSS 同一端口) |
| 部署版本 | `/status` → `{"status":"ok","clients":3,"version":"78b276e"}`;**线上前端 bundle = `index-CD72MEs0.js`** |
| 说明 | 本地已推送的新镜像 `ghcr.io/i2534/simple-notice:4c8ea5b`/`:latest`(含 Web F1+F2) **尚未在部署机重启生效** → 本次 Web 面测的是旧前端 |
| 真机 | Android `9YE0218516009203`;配置 `wss://9e6.myds.me:7777` + `https://9e6.myds.me:7777` + `notice/#` + 单列表 |
| token | `HelloNotice` |

## 1. Webhook(服务端 HTTP)

| 用例 | 命令要点 | 结果 |
|---|---|---|
| 正向发送 | `POST /webhook` + `Authorization: Bearer HelloNotice` | **200** `{"success":true,"message":"消息推送成功","clients":3}` |
| 无 token | 同上去掉 Authorization | **401** |
| 错 token | `Bearer wrong-token` | **401** |
| 持久化 | `GET /messages?page_size=5` | **200**,结构 `{"data":{"messages":[{id,topic,title,content,timestamp}...]}}`;本次打标消息 id=6/8/11/12 均可查回 |
| 在线客户端 | `GET /api/clients` | 3 个:`web--146145325-…`、`web--180515534-…`、`notice-mqtt-17657-…`(Android,与 logcat PID 一致) |
| 资源上传 | `POST /api/res`(multipart) | **200**,返回 `{"resources":[{id,url,size,mime,kind,dedup,expires_at}]}`(签名 URL) |
| 指标 | `GET /metrics` | `notice_clients_connected 3`;`notice_http_requests_total{method="GET",route="/api/res/",status="200"}` 随浏览器打开图片详情 **2 → 3** |

## 2. CLI(`client/cli`)

```bash
cargo build --release   # ✓ 16.5s
# send(HTTPS webhook)
notice-cli send --server https://9e6.myds.me:7777 --token HelloNotice \
  --title "CLI-1790088433" --content "CLI 真机测试:通过 https webhook 发送" --client cli-test
→ {"success":true,"message":"消息推送成功","clients":3}   (exit 0)
# /messages 里 id=6 即该条(topic=notice,timestamp 14:47:13Z)✓
```

- **实时可见性**:页面开着时用 CLI 再发一条 → Web 列表 **607ms** 内出现该标题 ✓
- **`listen` 无法连公网部署(缺口)**:`--broker` 只接受 `host:port`(`src/args.rs:21-23`),订阅侧 `subscribe.rs:85-97` 走默认 TCP 传输;公网 **9091/9092 均不可达**(只有 7777 的 WSS)。
  为证明 listen 本身可用,本地起新镜像(`-p 19090:9090 -p 19091:9091`)做回环:
```
notice-cli listen --broker 127.0.0.1:19091 --token cli-test-token --topic 'notice/#' &
notice-cli send --server http://127.0.0.1:19090 --token cli-test-token --title CLI-LOCAL-…
# listen 输出:
INFO notice_cli::subscribe: 连接状态: 已连接
INFO notice_cli::subscribe: 已连接并订阅: notice/#
[notice] title= CLI-LOCAL-1790088716482 client=cli-local content= CLI listen 回环测试   ✓
```

## 3. Web(Chrome 真机)

| 用例 | 证据 |
|---|---|
| 加载 | `https://9e6.myds.me:7777/` → bundle `index-CD72MEs0.js`(旧版) |
| 连接状态 | 左下角徽标 **已连接**;Console 无 `[mqtt]` 报错(仅 2 条无关 DOM 提示) |
| 实时接收 | webhook 消息 **607ms–1.2s** 内进入列表(截图中 `WEB-LIVE-1790088478026`) |
| 历史 | 首屏 `GET /messages?page_size=1` + 周期轮询 |
| 图片 | **详情页**渲染 markdown 图片:`imgTags=1`,src=`https://9e6.myds.me:7777/api/res/luJdNIw8-…/arvQTQ/…png`,服务端 200 计数 **2 → 3** ✓(列表只显示 2 行纯文本预览,设计如此) |
| 客户端页 | `/api/clients` 可见 2 个 web + 1 个 android |

**缺陷(用户可见)**:列表里**每条消息重复两行**。受控实验(唯一标题 `DUP-`):

| 时刻 | 该标题出现次数 |
|---|---|
| 发送前 | 0 |
| T+1.2s | **1**(实时 via MQTT) |
| T+3s | 1 |
| T+45s | **2**(30s 历史轮询又插入一份) |

重复的两行特征:实时那份带 client 徽标(如 `cli-test`),历史那份不带 → 两条链(id 匹配)未去重。
对照:Android 列表**无**重复(按 `id` 或 `topic|content` 指纹去重)。

## 4. Android(真机 9YE0218516009203)

| 用例 | 证据 |
|---|---|
| 配置/连接 | shared_prefs:`brokerUrl=wss://9e6.myds.me:7777`、`httpUrl=https://…`、`organize=flat`;界面右上 **已连接** |
| 实时接收 | `adb logcat`:`[MSG] recv topic=notice id=9`(title `AND-LIVE-1790088563651`)✓ |
| 图片渲染 | 截图可见 `IMG-1790082362` 卡片带图 ✓ |
| 发送 | 界面输入 `AND-SEND-1790088586246` → 点发送 → `[MSG] sent topic=notice` + 回环 `[MSG] recv id=10`;服务端 `/messages` id=10 = 该条 ✓ |
| 无重复 | 列表每标题仅一行 ✓(与 Web 对照) |

发送坐标(供复用):输入框 `(60,1994)-(804,2060)`、发送按钮 `(828,1994)-(1044,2060)`;先点按钮中心 `(936,2027)` 之前我点 y=2093 落在按钮下方导致"发了但没发出去"。

## 5. 缺陷与缺口(按优先级)

1. **[Web/高] 每条消息重复两行**:实时(MQTT)份与历史(HTTP)份未去重;受控实验 1→2(T+45s)。影响所有 Web 用户。
2. **[部署/中] 线上仍是旧镜像**:`/status version=78b276e`、前端 `index-CD72MEs0.js`;本地已推送的 `:latest`(含 Web F1+F2)需部署机 `docker pull` + 重启。
3. **[CLI/中] CLI 无法连公网 WSS 部署**:`listen` 只支持 `host:port`+默认 TCP;内核与 FFI 已支持 wss,CLI 未接线。
4. **[外观/低] Web 对空标题消息显示为「通知」**,列表预览截断 2 行(设计)。
5. **[既有/低] Android 列表不自动滚到最新**(2026-09-22 spec §9.4 已记录,根因未定)。

## 6. 本次未覆盖 / 未验证

- 未测 Android 端**历史补洞**的日志行(`[SYNC] history sync done`)——因 `adb logcat -c` 后未触发重连;其余证据(收包/发送/图片)均实测。
- 未测多设备并发、离线重连、长稳(>数小时)与弱网。
- 新镜像里的 **F1+F2 行为**未能在公网验证(部署未重启);其实现与回归测试在本地 `npm test`(74 passed)+ 构建中已验证。
