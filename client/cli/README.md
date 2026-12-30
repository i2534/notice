# notice-cli

Notice 消息推送 CLI:`send`(webhook 发送)/ `listen`(MQTT 订阅)。协议与内核(core/)一致。

## 构建

`make build`(或 `cd client/cli && cargo build --release`;先 `cd server && go run .` 起本地服务,默认监听 9090 webhook / 9091 MQTT)。

## 获取二进制(发布产物)

GitHub Releases 提供三平台预编译产物：
https://github.com/i2534/notice/releases

| 文件名 | 平台 |
|---|---|
| `notice-cli-<版本>-linux-amd64` | Linux x86_64 |
| `notice-cli-<版本>-linux-arm64` | Linux arm64 |
| `notice-cli-<版本>-windows-amd64.exe` | Windows x86_64 |

Windows 产物用 LLVM-mingw 交叉编译,**静态链接 libunwind**(`scripts/win-linker-wrapper.sh`),是可直接双击/单文件运行的 exe ——不需要额外的 `libunwind.dll`。若你拿到的是旧版本(≤ v1.0.0)的 Windows exe,启动报 `0xC0000135` 即为该缺陷,请用 v1.0.1+。

暂时**没有 macOS 产物**(本机无 Apple SDK / osxcross)。`--version` 显示发布版本号(由 `build.rs` 从 `NOTICE_CLI_VERSION` 注入，未注入时回落 Cargo 包版本)。

## 快捷启动

- Linux/macOS:`client/cli/scripts/start.sh`(默认本机 broker + 监听 `notice/#`;可用 `BROKER`/`TOKEN`/`TOPIC` 环境变量覆盖)
- Windows:`client\cli\scripts\start.bat`
- 或 `make run`(`BROKER`/`TOKEN` 变量可覆盖;需先 `make build`)

## 子命令

完整参数见 `notice-cli --help`;接入示例:

- 发送:`notice-cli send --token=$AUTH_TOKEN --content="hello"`
- 订阅:`notice-cli listen --token=$AUTH_TOKEN`

### send(webhook 发送,一次性)

| 参数 | 必填 | 默认 | 说明 |
| --- | --- | --- | --- |
| `--server` | 否 | `http://localhost:9090` | Notice server 根地址(webhook = `{server}/webhook`) |
| `--token` | 是 | — | 认证 token |
| `--content` | 是 | — | 消息内容 |
| `--title` | 否 | `` | 消息标题 |
| `--client` | 否 | `cli` | 发送端标识 |
| `--topic` | 否 | — | 发布目标主题(服务端转发;规则见 send 校验) |
| `--compress-min-runes` | 否 | 内核默认 | 压缩阈值(runes);0 = 从不压缩(CLI 旁路) |

### listen(MQTT 订阅,常驻)

| 参数 | 必填 | 默认 | 说明 |
| --- | --- | --- | --- |
| `--broker` | 否 | `127.0.0.1:9091` | MQTT broker 地址:`host:port` 或 `tcp\|mqtt\|tls\|mqtts\|ws\|wss://host[:port]`(省略端口按 scheme 惯例;不支持 IPv6 字面量) |
| `--topic` | 否 | `notice/#` | 订阅主题过滤器 |
| `--token` | 否 | — | 认证 token(内核 username=token) |
| `--client-id` | 否 | `cli` | 客户端 ID:缺省固定 `cli`(持久会话离线恢复有效);`--client-id=` 空串 = 自动生成(pid-nanos,仅多实例/测试场景);非空 = 自定(多实例同 broker 须显式区分,否则 id 冲突互踢) |
| `--client-id-prefix` | 否 | `notice-mqtt` | 自动生成客户端 ID 的前缀 |
| `--exec` | 否 | — | 收到消息时执行的命令(拆词执行,不经 shell) |
| `--json` | 否 | 关 | 消息以 JSON 行输出(默认人类可读文本) |

> **客户端 ID 说明**:缺省固定为 `cli`——持久会话按 client-id 保留离线消息,缺省自动 id(pid-nanos)随进程重启变化会导致离线恢复失效;`--client-id=`(空串)显式切换回自动生成(仅多实例/测试场景);同 broker 上启动多个实例时必须传不同的非空 `--client-id`,否则客户端 ID 冲突互踢。

订阅公网部署(只暴露 WSS 时):

    notice-cli listen --broker wss://<部署域名>:<端口> --token "$TOKEN" --topic 'notice/#'

信任根说明:内核**只内置 Mozilla 根证书(webpki-roots)**,不读操作系统信任库。
本地自签世界线(core/notice-mqtt/tests/tls_worldline.sh,8883/Caddy 8443)需要内核 `test-tls-root` 特性 +
`NOTICE_TEST_TLS_ROOT_PEM`;client/cli 默认未启用该特性,故用 CLI 连自签世界线会校验失败(本期不支持)。

## --exec

`--exec` 时子进程环境变量:`NOTICE_TOPIC`/`NOTICE_TITLE`/`NOTICE_CONTENT`/`NOTICE_TIMESTAMP`(RFC3339)/`NOTICE_EXTRA`(JSON,可选)/`NOTICE_RAW`/`NOTICE_CLIENT`(可选);stdin 与 `NOTICE_RAW` 为 MQTT 原始 payload(UTF-8 文本,可能为压缩态),`NOTICE_CONTENT` 等为解码归一化后的值;命令不经 shell(引号解析)。

## 开发

- 测试:`make test`(单元 + 全部集成,含离线恢复端到端;需本地 server/broker 在 9090/9091 运行)
- 端到端专项:`make test-e2e`(离线恢复 `e2e_offline` + 联合流程 `cli_flow` + webhook `send_integration`)
- 静态检查:`make clippy`(`cargo clippy --all-targets -- -D warnings`,零警告门禁)
- 清理:`make clean`

## 许可证

本仓库统一 MIT(见根 `LICENSE`);`client/` 各端与项目许可一致。
