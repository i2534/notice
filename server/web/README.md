# Notice Web UI

Vite + Svelte 5 SPA，嵌入 Notice Server Go 二进制中。

## 开发

```bash
npm install           # 安装依赖
npm run dev           # 启动开发服务器 :5173（API 代理到 :9090）
npm run build         # 生产构建到 dist/
```

## 构建产物

`npm run build` 输出到 `dist/`，Go 端通过 `//go:embed web/dist/*` 嵌入。
`generated/`（wasm 绑定产物）由 `npm run generate:wasm` 生成，不入库（.gitignore）。

## MQTT 连接：Rust wasm 承载 + JS 降级

> 各端 MQTT 库的**单一权威定义**见 `core/README.md` 的「客户端 MQTT 库统一约定」;本节只描述 Web 端的主路径/降级实现。

M4 起 MQTT 客户端在浏览器内由 Rust wasm 承载（`core/notice-mqtt` 的 `backend-rustmqtt`
编 wasm32 + wasm-bindgen 薄门面 `WasmMqttClient`，产物 `generated/mqtt-wasm/`），
不再依赖 mqtt.js 的 WebSocket 实现。连接层在 `src/lib/mqtt.js`：

- **优先 wasm**：`ensureMqttWasm()` 就绪且 brokerUrl 可解析为 ws/wss → `WasmMqttClient`；
- **JS 降级（保留，勿删）**：wasm init 失败（产物加载被拦等）、或 brokerUrl 非 ws/wss /
  host 为空 / 解析失败 → 回退本文件 JS 实现（mqtt.js 库），触发时 console.warn 提示。
  两路径共用 `handleIncomingMessage` 同一归一/去重/通知链路。

## 配置

前端配置来自 `src/lib/store.js` 的 `settings`（设置面板绑定 `settings.broker` /
`settings.topic` / `settings.token`），经 `connect(brokerUrl, topic, token)` 生效：

- **broker（ws/wss）**：wasm 路径用 `new URL` 解析出 host/port 传入 `WasmMqttClient`；
  连接 URL 的 scheme 由页面协议决定（http→ws、https→wss，见 rustmqtt.rs `connect_ws`）；
- **token**：wasm 路径仅作 username 传入（MQTT CONNECT 不设 password）；JS 路径
  username+password 同传；
- **topic**：wasm 路径 connect 时自动订阅（`subscribe_topic` 契约）；JS 路径 connect
  事件后手动 subscribe；
- **client_id**：wasm 路径 `web-` 前缀 + 随机数 + 毫秒时间（`make_client_id` wasm 分支）；
  JS 路径 `web-` + 随机十六进制。

## 已知行为差异（预期，非缺陷）

- 会话：JS 路径 `clean: true`（每次全新会话）；wasm 路径 `clean_session=false` +
  `session_expiry=60s`（持久会话，断线重连后 broker 保留订阅/未读消息）。
- 认证：JS 传 username+password；wasm 仅 username（mochi 拒绝空 password flag，故不设）。

## 未验证项（如实记录，M4 收尾时未覆盖）

1. **https 页 wss 端到端**：本地无 https 环境，仅代码层核实 `connect_ws` 按
   `location.protocol` 切换 ws/wss（rustmqtt.rs:1111-1121）；部署到 https 域名后需真机验证。
2. **会话恢复 session_present**：后端 `session_resumed()` API 已存在
   （`WasmMqttClient.session_resumed()`），但前端 UI 未暴露/未接入，无端到端验证。

## 测试

```bash
npm test            # vitest 单测（124 个，browser 模式跑在 chromium；无需 broker）
npm run check:css   # 断言产物无媒体查询范围语法（防移动端断点失效）
npm run test:e2e    # playwright E2E（chromium；需先起 broker，见下）
```

E2E（`tests/e2e/`）需真连 broker：playwright 只自动拉起前端 dev server（:5173），
broker 须另开终端手动起。**全新 checkout 首次跑 E2E 的前置步骤**（已生成/已装过可跳过）：

```bash
# 前置 1：生成 wasm 绑定产物 generated/（不入库，全新 checkout 必须有，dev/build 都依赖）
cd server/web && npm run generate:wasm
# 前置 2：构建前端到 dist/（server 的 go:embed web/dist/* 无产物会编译失败，
#         即先 npm run build 再 go run .；或 npm run build:wasm 一步完成 generate + build）
cd server/web && npm run build
# 前置 3：安装 chromium（vitest browser 模式与 playwright E2E 共用；首次/新环境）
cd server/web && npx playwright install chromium
```

然后按以下顺序起 broker、跑 E2E：

```bash
cd server && go run .    # TCP:9091 / WS:9092 / HTTP:9090，token notice123
# 另开终端：
cd server/web && npm run test:e2e
```

### E2E 未进 CI（M4-5 决策；平台 CI 现已整体停用）

> 2026-09-23 起内源 GitLab 的流水线**整体停用**（`.gitlab-ci.yml` → `workflow: rules: - when: never`，该实例无 Runner，见根目录 `RELEASE.md` §1）。
> 下面这段是当初"若进 CI"的取舍记录，**保留作存档**；现在所有门禁都在本机手动跑。

E2E 需 broker（`go run .` 每次重编译 Go 服务）+ chromium + dev server 三件套，且
`mqtt-wasm.e2e.ts` 的 keepalive 用例固定空闲 47s，在 CI 里是长尾且易受负载影响；
前端逻辑主链路已由 124 个 browser 模式单测覆盖。故当前 E2E 由本地手动跑。

**可执行接入配方**（M4-5 决策存档；待 runner 基建允许时采用——如提供 go+node+chromium
组合镜像或预编译的 notice-server 二进制）：

```yaml
# 新 job：e2e（与 web-test 同阶段并行）
e2e:
  stage: check                  # 或 build 后阶段
  image: golang:1.25            # + node/chromium（或直接使用组合镜像）
  dependencies: [web-build]     # 取 server/web/dist 供 go:embed（缺了 go run 编译失败）
  script:
    - cd server && (go run . &) # 后台起 broker（TCP:9091 / WS:9092 / HTTP:9090，token notice123）
    - for i in $(seq 1 60); do curl -sf http://localhost:9090 && break; sleep 1; done  # 就绪等待
    - cd server/web && npx playwright install chromium && npm run test:e2e
  after_script:
    - pkill -f "go run ." || true   # 清理 broker（trap/after_script 均可）
```

要点：broker 后台起 + curl 就绪等待，避免固定 sleep；keepalive 用例（固定空闲 47s）按下方
「keepalive 用例取舍」拆出慢套件或 CI 内跳过，勿缩短 idleMs。

### keepalive 用例取舍（`mqtt-wasm.e2e.ts:171-175`）

空闲 47s 是刻意的：mochi 判超线 = 1.5×keep_alive = 45s，空闲必须超过它才能区分
「keepalive 生效」与「broker 尚未判超」；判别余量仅 2s。本地稳定，但若将来 E2E 进 CI，
该用例在负载 runner 上易 flake——建议拆出慢套件或 CI 内跳过，**勿缩短空闲时间**
（缩短会失去判别力）。
