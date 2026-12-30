# Notice（知了）

轻量级消息推送系统——单一服务端集成 HTTP Webhook、内置 MQTT Broker（TCP + WebSocket）与 Web 控制台，配合统一 Rust 内核驱动的多端客户端（Web / Android / CLI）。

仓库地址：[https://github.com/i2534/notice](https://github.com/i2534/notice)

## 仓库结构

| 目录 | 说明 |
|---|---|
| `core/` | Rust 内核 workspace：`notice-protocol`（纯协议）/ `notice-mqtt`（MQTT 客户端，支持原生与 wasm32）/ `notice-ffi`（UniFFI 导出面，内置 `uniffi-bindgen` 生成 Kotlin bindings） |
| `server/` | Go 服务（内置 MQTT Broker + Webhook + 资源服务 + `web/` Svelte 管理界面） |
| `client/cli/` | `notice-cli`：`send`（Webhook 发送）/ `listen`（MQTT 订阅、`--exec`、`--json`） |
| `client/android/` | Android 客户端（知了）：Kotlin + Room + `libnotice_ffi.so` |
| `docs/` | 架构设计与实测文档 |

> 各端使用的 MQTT 库以 `core/README.md` 的「客户端 MQTT 库统一约定」为**单一权威定义**：统一 `core/notice-mqtt`，底层默认 `rust-mqtt 0.5.1`。

## 构建与测试

前提：Go ≥ 1.25、Rust ≥ 1.89、Node ≥ 20（`server/web` 构建用）。

```bash
# 启动本地 broker（另开终端）
cd server && go run .

# 内核测试（core；依赖 broker 的集成测试自动探测）
cd core && cargo test --workspace

# server 测试（注意：go:embed 需要先构建 web 前端）
cd server/web && npm ci && npm run build
cd server && go test ./...
```

> 前端 MQTT 已由 Rust wasm 承载（`core/notice-mqtt` `backend-rustmqtt` 编 wasm32，浏览器内运行），JS 降级保留；配置链路与说明见 `server/web/README.md`。
> web 单测（`cd server/web && npm test`）可在本地运行；浏览器 E2E 需本地起 broker 手动跑。

## 发布与下载

- **服务端二进制 / CLI 二进制 / Android APK**：GitHub Releases
  → https://github.com/i2534/notice/releases
- **服务端镜像**：`ghcr.io/i2534/notice:<版本>` 与 `:latest`
- **本地构建脚本**：`scripts/release.sh --version v1.x.x`（产物输出到 `dist/<版本>/`，含 `SHA256SUMS`）

## 许可

MIT（见 [LICENSE](LICENSE)），Copyright (c) 2026 i2534。`server/config.yaml` 中默认 token `notice123` 仅为示例值，部署时请使用环境变量 `AUTH_TOKEN` 覆盖。
