# Notice CLI(client/cli)设计 — 内源重新实现

- 日期:2026-09-03
- 状态:设计定稿(经三轮分段评审确认)
- 关联文档:`docs/superpowers/specs/2026-09-01-notice-ntp-ffi-internal-design.md`(总体设计,§5 CLI 接入)
- 参考实现:开源 `i2534/notice` v1.0.4 `client/cli/`(仅作功能参照,`不兼容其命令行格式`)
- 内核现状:`core/notice-protocol`(模型/编解码/topic)、`core/notice-mqtt`(MqttClient/MqttConfig/状态机)、`core/notice-ffi`(本 spec 不使用)

## 1. 背景与目标

在内源仓库新增 `client/cli/` Rust 客户端:
- **目标**:基于内核复用,提供两个能力——① `send`:HTTP webhook 发送消息(脚本化);② `listen`:MQTT 订阅接收(常驻,日志/JSON/外部命令)
- **合理优先**:命令行设计以"清晰、少魔法"为准,不刻意兼容开源 CLI 的参数形式;**协议与内核一致**(组包/压缩/常量/topic 校验/会话语义全部来自内核,不自造第二套)
- **非目标(明确不做)**:TLS/WSS transport(内核 Plan 2)、桌面系统通知(归 GUI)、daemon 化与 systemd 单元、配置文件(纯 CLI 参数)、轮询/多 broker 故障转移、Windows/macOS 特有打包、**GitLab CI 端构建 job**(当前 CI check 阶段仅内核+server,端构建接入时机另行定)

## 2. 关键决策(已确认)

| # | 决策 | 结论 |
|---|---|---|
| 1 | 工程形态 | `client/cli/` **独立 crate**,不入 core workspace;`path` 依赖 `../../core/notice-protocol`、`../../core/notice-mqtt` |
| 2 | 命令解析 | **clap 4(derive)** 显式子命令(`listen`/`send`),不做"无子命令=订阅"隐式行为;总体 spec §5 已同步为"命令行重构"(不保证开源 CLI 参数兼容) |
| 3 | 协议统一 | 组包/压缩判据/常量/topic 校验/keep-alive/clean_session 均用内核:send 压缩默认 = 内核 `DEFAULT_GZIP_MIN_CHARS`(256);`--compress-min-runes 0` = 从不压缩(CLI 旁路,不走 `encode_content`——内核 min_chars=0 语义为"总是尝试",非"从不") |
| 4 | 通知 | 不做系统通知;收到消息输出到 **stdout**(默认文本 / `--json` 机器可读),日志走 **stderr**(tracing) |
| 5 | 客户端 ID | 内核 `MqttConfig` 扩展:`client_id: Option<String>`(None=自动)+ `client_id_prefix: String`(默认 "notice-mqtt",**允许自定义前缀**);CLI: **`--client-id` 缺省 = 固定默认 "cli"**(默认走固定 id,持久会话离线恢复有效——pid 自动 id 会随重启变化而失效);`--client-id=`(空串)= 自动(pid-nanos,仅多实例/测试场景,文档注明);非空 = 用户自定 |
| 6 | 回调纪律 | `--exec` 在 CLI runtime `spawn`,不阻塞内核事件循环(spec §4.3) |
| 7 | 许可证 | CLI crate `license = "Apache-2.0"`(与 core 一致);根 `LICENSE`(MIT)属开源 server,README 注明并存 |

## 3. 工程形态

- 位置:`client/cli/`;二进制名 `notice-cli`;edition 2021;publish = false
- 依赖:`notice-protocol`/`notice-mqtt`(path)、`clap 4`(derive)、`tokio 1`(rt-multi-thread/macros/signal)、`reqwest 0.12`(default-features=false,features=[rustls-tls,json])、`tracing`+`tracing-subscriber`(env-filter,**writer 配置为 stderr**,默认写 stdout 需显式覆盖)、`serde`/`serde_json`
- 公共文件:`Makefile`(build/run/交叉编译)、`scripts/start.sh|.bat`、`README.md`(参数表/示例);根 `.gitignore` 补 `client/cli/target/`(根现无通用 target 规则)

## 4. 命令规格

```
notice-cli [--version|-v]
└── listen                         # 订阅(常驻)
    ├── --broker <host:port>           默认 127.0.0.1:9091(IPv4/域名;IPv6 字面量暂不支持,随 TLS 一并考虑)
    ├── --topic <filter>               默认 notice/#;用内核 is_valid_subscribe_filter 校验
    ├── --client-id <id>               默认 "cli"(固定,离线恢复有效);空串=自动(pid-nanos,多实例专用)
    ├── --client-id-prefix <prefix>    默认 notice-mqtt;仅自动模式生效;空串→回退默认
    ├── --token <token>                认证(内核 username=token)
    ├── --exec <command>               可选;收到消息执行(引号解析)
    └── --json                         消息以 JSON 行输出(默认人类可读文本)
└── send                             # webhook 发送(一次性)
    ├── --server <url>                 默认 http://localhost:9090
    ├── --token <token>                必填
    ├── --content <text>               必填
    ├── --title <text>                 默认空
    ├── --client <name>                默认 cli
    ├── --topic <name>                 可选;用内核 validate_publish_topic 先验
    └── --compress-min-runes <n>       默认 256(内核常量);0=从不压缩(CLI 旁路:不调用 encode_content,明文发送)
```

退出码:`0` 成功(含 listen 被 SIGINT/SIGTERM 优雅退出);`1` 业务校验/运行时错误(错误信息打 stderr);`2` clap 参数解析错误(缺必填/未知参数,clap 默认)。

## 5. 行为

### listen(订阅)

- 启动:校验 topic(非法即退出1)→ **`resolve_client_id`**(None→Some("cli"),空串→None(自动),非空原样)→ 组装 `MqttConfig{host,port,token,subscribe_topic,client_id,client_id_prefix,..Default}` → `MqttClient::new` + set_listener + connect
- 连接失败:打印原因(含认证提示)退出 1;连接中状态经 `on_connection_state` 打日志:`正在连接/已连接/重连(N)/已断开`
- 消息输出(stdout):
  - 默认一行文本:`[topic] title= … client= … content= …(截断 400 runes)`(字段无引号包裹,空值以空位展示)
  - `--json`:`{"topic":…,"title":…,"content":…,"content_encoding":…,"extra":…,"timestamp_ms":…,"client":…,"id":…}`(字段命名与 FFI DTO `NoticeMessage` 一致:`timestamp_ms`;topic 为行首主题字段;extra 为任意 JSON)
- `--exec`:消息到达时在 CLI runtime spawn 子进程;环境变量 `NOTICE_TOPIC/NOTICE_TITLE/NOTICE_CONTENT/NOTICE_TIMESTAMP(RFC3339)/NOTICE_EXTRA(JSON 字符串)/NOTICE_RAW/NOTICE_CLIENT` + stdin;**语义:NOTICE_RAW 与 stdin = MQTT 收到的原始 payload(UTF-8 lossy 文本,可能为压缩态);归一化后的消息内容经 NOTICE_CONTENT(=解码/展开后)等字段传递**;子进程 stdout/stderr 捕获后写入日志(不与消息 stdout 混流);退出码记日志;与 `--json` 可并存(exec 不改变 stdout 输出)
- 退出:信号后调用内核 disconnect,日志"已断开"

### send(webhook)

- 校验:token/content 必填(clap);`--topic` 时先校验——**以 server webhook 主题规则为准**([a-zA-Z0-9/_-]、禁 `$`、禁止路径穿越/控制字符、长度上限 50 字节,见 `server/handlers/security.go` ValidateTopic);内核 `validate_publish_topic` 仅作 MQTT 侧参考(其允许 `$`、65535 字节,与 server 不同,不得替代);CLI 复刻为纯函数并单测;校验失败退出 1
- 组包(遵循 server webhook 协议):`{title, content, client, content_encoding?, topic?}`;压缩 = 内核 `encode_content(content, n)`(n 默认 256,0=关闭);`Authorization: Bearer <token>`;POST `{server}/webhook`;**timestamp/extra 由 server 端注入与清洗,CLI 只传协议字段**(与总体 spec §6 数据流一致)
- 超时 10s(不暴露);非 200 → 打印响应体并以 1 退出;成功 → 打印 server 返回(如 clientCount)

## 6. 内核扩展(core/notice-mqtt)

- `MqttConfig` 新增:
  - `client_id: Option<String>`(默认 None;生成 client ID 时优先使用)
  - `client_id_prefix: String`(默认 "notice-mqtt";自动 id = `{prefix}-{pid}-{nanos}`;前缀为空串时回退默认)
- 仅 `connect()` 的 client-id 构造逻辑变更;其余 API/语义不变;新增单测(固定 id/自定义前缀/空前缀回退)
- `MqttConfig` 新增字段为内源内部 crate 变更(无外部兼容包袱);`..Default::default()` 调用方不受影响

## 7. 与内核一致性清单

| 关注点 | 内核来源 | CLI 使用 |
|---|---|---|
| 消息模型/序列化 | `notice_protocol::model::NoticeMessage` | send 组包(协议字段)、listen 输出 |
| 压缩 | `model::encode_content` + `CONTENT_ENCODING_GZIP_B64` + `DEFAULT_GZIP_MIN_CHARS` | 唯一实现,CLI 不复制 255/256 两套 |
| 收包归一 | `model::parse_payload`(解码+嵌套展开) | listen 直接消费归一结果 |
| topic 校验 | `topic::is_valid_subscribe_filter` / `validate_publish_topic` | listen filter、send topic 先验 |
| 连接/会话 | `notice_mqtt::MqttClient`(keep-alive 30 / clean_session=false / 退避重连) | CLI 不重复配置 |

## 8. 测试

- **单测**:args(clap)解析与必填校验;`exec` 命令引号解析;send 组包与压缩判据(默认 256 / 0=从不 / 长文本压缩更短);client-id 生成(固定/自定义前缀/空前缀回退,内核侧)
- **集成**(本地 server:9090 + broker:9091):
  1. send 长文本(>256 runes)→ 订阅回读,解码后一致
  2. send 显式阈值(如 --compress-min-runes 10)与从不压缩(0)两场景 → 订阅回读,**解码后内容一致**(压缩开关本身由单测判定——webhook→MQTT 链路无法从最终 content 区分压缩态)
  3. listen 文本模式 / `--json` 模式
  4. `--exec` 临时脚本校验环境变量与 stdin
  5. 非法 topic / 缺 token → 退出 1
  6. 断线重连状态流转(手工窗口观察,不做半自动测试)
- **验收标准**:上述全部通过;cargo clippy -D warnings 零警告(**本地门禁**——CI check 阶段当前不含端构建,见 §1 非目标);server 侧 /messages 可见发送记录
- **集成测试前置**:server 与 broker 以仓库内 `config.yaml` 启动(webhook 端口 9090、broker 9091);认证 token 取自 server `AUTH_TOKEN`(config.yaml 默认 notice123);长文本选材 ≤1024 runes 且基于 `max_content_length: 0`(不限制)现状;不对 server 特殊行为(如 `__auth_check__` 静默不推送)做适配

## 9. 交付物

- `client/cli/`(Cargo.toml + src/{main,args,send,subscribe,exec}.rs + tests/(集成) + Makefile + scripts/ + README.md)
- `core/notice-mqtt/src/lib.rs`(MqttConfig 扩展 + 单测)
- 根 `.gitignore` 补 `client/cli/target/`

## 10. 遗留与后续

- 系统通知:CLI 留"通知点"未来可插(当前仅 stdout/日志);GUI 承担桌面通知
- TLS/WSS:随内核 Plan 2 补(CLI `--broker` 届时扩展 scheme 支持)
- exec 安全:**裁定:通过拆词解析直接执行,不经 shell**;如需管道/重定向由用户自行包装(原始命令字符串仍可用于日志展示)
