# Notice Server

集成 HTTP Webhook 和 MQTT Broker 的消息推送服务器。

## 架构

```
外部系统 --[Webhook POST]--> Notice Server --[MQTT]--> 客户端 App
                                  |
                            内置 MQTT Broker
                            (TCP + WebSocket)
                                  |
                       移动端/桌面端直接连接
```

## 功能特性

- 📥 HTTP Webhook 接收消息
- 📡 内置 MQTT Broker（TCP + WebSocket）
- 🔐 Token 认证（Webhook + MQTT + 资源上传/访问）
- 🛡️ 认证限流：按 IP、按错误凭证、全局限流（防单 IP 与换 IP 暴力破解）
- 🗂️ 统一资源出入口（POST /api/res 上传，GET /api/res/&lt;id&gt;/&lt;exp&gt;/&lt;sig&gt;.&lt;ext&gt; 签名访问），图片与语音共用，内容寻址去重 + 配额 + 引用回收，支持反向代理 HTTPS
- 🌐 内置 Web 管理界面（消息发送/接收、消息体 Markdown 渲染）
- 📝 日志轮转（按天分割、自动清理）
- 📦 YAML 配置文件支持
- 💾 离线消息支持（会话保持）
- 🧠 Badger 内存可调（消息历史与 MQTT 持久化共用参数，适合小内存 VPS）
- ⚡ 单一服务，无外部依赖

## 项目结构

```
server/
├── main.go              # 主程序入口
├── config.example.yaml  # 配置模板(脱敏,复制为 config.yaml 使用)
├── config.yaml          # 本地实际配置(含密钥,不随镜像分发)
├── config/
│   ├── config.go        # 配置管理（支持 YAML + 环境变量）
│   └── config_test.go   # 配置单元测试
├── broker/
│   ├── broker.go        # 内置 MQTT Broker
│   └── broker_test.go   # MQTT 认证限流等测试
├── handlers/
│   ├── webhook.go       # Webhook 接收（支持 body.topic 指定发布主题）
│   ├── api.go           # API 与消息历史
│   ├── resource.go      # 统一资源出入口（POST /api/res 上传、GET /api/res/<id>/<exp>/<sig>.<ext> 签名访问）
│   ├── security.go      # 请求体/参数安全（限长、topic 校验、防 XSS/路径穿越）
│   ├── webhook_test.go  # Webhook 与限流测试
│   ├── resource_test.go # 资源上传/签名访问测试
│   └── security_test.go # 安全校验单元测试
├── store/
│   ├── store.go         # 消息持久化存储
│   └── store_test.go    # 存储单元测试
├── badgeropts/
│   ├── badgeropts.go    # Badger 打开参数（消息库 + MQTT 共用）
│   └── badgeropts_test.go
├── ratelimit/
│   ├── ratelimit.go     # 认证限流（按 IP / 按凭证 / 全局）
│   └── ratelimit_test.go # 限流单元测试
├── logger/
│   └── logger.go        # 日志系统（轮转 + 过滤）
├── web/
│   └── index.html       # Web 管理界面（嵌入二进制）
├── scripts/
│   ├── start.sh         # Linux 启动脚本
│   ├── start.bat        # Windows 启动脚本
│   └── release-image.sh # 构建镜像 + 冒烟 + 可选推送
├── Dockerfile           # 镜像构建(多阶段 / 非 root / HEALTHCHECK)
├── docker-compose.yml   # 一键部署
├── .env.example         # compose 环境变量模板
├── Makefile
└── README.md
```

## 快速开始

### 1. 安装依赖

```bash
go mod tidy
```

### 2. 运行服务器

```bash
# 方式一：使用 Makefile
make run

# 方式二：使用启动脚本
./scripts/start.sh

# 方式三：直接运行
go run main.go
```

服务端口：
- HTTP Webhook + Web 界面: 9090
- MQTT TCP: 9091
- MQTT WebSocket: 9092

### 3. 测试

```bash
# 单元测试（限流、安全校验、Webhook、Broker、Store 等）
go test ./...

# 终端1：订阅消息（需要 mosquitto-clients）
make test-sub

# 终端2：发送测试消息
make test-push
```

## 配置

支持三种配置方式，优先级：**环境变量 > 配置文件 > 默认值**

### 配置文件

编辑 `config.yaml`：

```yaml
http:
  port: "9090"
  max_request_body_bytes: 0   # 请求体最大字节数，0=默认 512KB，防 DoS

mqtt:
  tcp_port: "9091"
  ws_port: "9092"
  topic: "notice"
  session_expiry: 86400  # 会话过期时间（秒）；断联超过此时长的客户端会话会被自动清除
  message_expiry: 86400  # 消息过期时间（秒）

auth:
  token: ""              # 留空则自动生成

rate_limit:
  max_failures: 5
  block_time: 900
  window_time: 300
  # 防换 IP 暴力破解（0=关闭）：global_max_per_minute / global_block_time；credential_max_failures 默认 20
  global_max_per_minute: 0
  global_block_time: 60
  credential_max_failures: 20

log:
  console_level: "info"
  file_level: "debug"
  file_path: ""          # 留空则不写入文件
  pretty: true
  rotate_days: 1
  max_files: 7

# 持久化：消息历史 + MQTT 会话/订阅/离线消息（image/media 目录也在此 path 下）
storage:
  enabled: true
  path: "data"
  # 以下为 Badger 内存参数（两库共用）；0 表示使用代码内低内存默认（约 12/24/2，适合 ~2GB RAM VPS）
  badger_memtable_mb: 12
  badger_block_cache_mb: 24
  badger_num_memtables: 2

message:
  max_title_length: 50    # 标题最大长度，0 表示不限制
  # 内容最大长度（rune），0 表示不限制。仅作用于经 Webhook 入口写入的正文（SanitizeContent 截断）；客户端经 MQTT 直发并由 Broker 入库时不受此项截断。
  max_content_length: 1024 # 使用 OpenClaw Notice 插件时，插件的 maxContentLength 应 ≤ 此值（若走 Webhook）

# 图片上传与访问（可选）
image:
  folder: "images"           # 存储子目录（相对 storage.path）
  url_expiry_seconds: 86400  # 签名 URL 有效期（秒）
  cleanup_enabled: true     # 是否自动清理过期图片
  cleanup_interval_seconds: 3600
  max_upload_bytes: 5242880       # 单张最大 5MB
  max_upload_total_bytes: 20971520 # 单次请求总最大 20MB
  allowed_extensions: [".jpg", ".jpeg", ".png", ".gif", ".webp"]

# 多媒体上传与访问（语音等，可选）
media:
  folder: "media"              # 存储子目录（相对 storage.path）
  url_expiry_seconds: 86400   # 签名 URL 有效期（秒）
  cleanup_enabled: true
  cleanup_interval_seconds: 3600
  max_upload_bytes: 10485760  # 单文件最大 10MB
  allowed_extensions: [".m4a", ".mp3", ".webm", ".ogg", ".wav"]
```

更完整的字段与注释以仓库内 `config.yaml` 为准。

指定配置文件：

```bash
./notice-server -c /path/to/config.yaml
# 或
CONFIG_PATH=/path/to/config.yaml ./notice-server
```

#### 防「换 IP」暴力破解

在仅按 IP 限流时，攻击者可通过代理/VPN 不断换 IP 尝试。可选启用：

- **全局限流** `global_max_per_minute`：每分钟全站认证失败总次数上限，超过则短时拒绝所有认证（任一 IP 均 429/连接拒）。例如 200–500，可显著降低分布式暴力尝试速率。
- **按错误凭证限流** `credential_max_failures`：同一错误 token（如 `password123`）被多 IP 尝试超过 N 次后，临时封禁该凭证，再试即拒。换 IP 无法绕过。

两者可同时开启，与按 IP 限流一起生效。

#### 限流取到的客户端 IP（部署必读）

默认 `rate_limit.trust_proxy.enabled=false` **不等于**「不采信 `X-Forwarded-For`」，而是沿用改造前的旧逻辑：无条件取 XFF 首个值作为客户端 IP。因此默认配置下：

- 任意客户端只要自带 `X-Forwarded-For` 头，就能切换限流桶 → **按 IP 限流可被绕过**；
- 同一伪造值会写入审计日志的 `ip` 字段 → **审计 IP 可被伪造**。

（e2e 实测：关闭开关时，把 XFF 从 `203.0.113.9` 换成 `198.51.100.7` 即得到全新限流桶，真实对端的封禁完全不生效，审计记录的也是伪造值。）

生产部署必须二选一：

1. 置 `rate_limit.trust_proxy.enabled=true` 并在 `cidrs` 中列出代理地址（如 `["127.0.0.1/32", "10.0.0.0/8"]`）。此时仅当 socket 对端命中 CIDR 才采信 XFF，并按「右→左跳过受信代理」取第一个非受信 IP；
2. 或在入口网关/负载均衡上**剥离客户端传入的** `X-Forwarded-For`，由代理自行设置。

MQTT 侧（含 WebSocket 经反代）的认证限流仍按 `cl.Net.Remote` 聚合，不受本项影响（见 spec §11 R8）。

#### 请求与参数安全

- **请求体大小**：`http.max_request_body_bytes`（0 表示默认 512KB），超限返回 413。
- **Topic**：仅允许字母、数字、`/`、`-`、`_`，禁止 `..`、`\`、控制字符，长度 ≤ 256；非法返回 400。
- **标题/内容/client**：去除 NUL 及危险控制字符；正文（content）保留 `\n` `\t` `\r`，支持 Markdown。
- **静态路由**：请求路径含 `..` 或 `\` 时返回 400，防路径穿越。
- **API 查询参数**：`page_size` 限制 1～100，`before_id` 仅接受纯数字；token 长度截断以防滥用。

#### 反向代理与图片 URL（HTTPS）

服务放在 Nginx、Caddy 等反向代理后且对外使用 HTTPS 时，上传接口返回的图片地址会按「请求协议」生成。若代理未把原始协议传给后端，服务器会误用 `http://`。请务必在代理中设置：

- **X-Forwarded-Proto**：`https` 或 `http`（如 Nginx：`proxy_set_header X-Forwarded-Proto $scheme;`）

这样 `POST /api/res` 返回的 URL 才会是 `https://...`，客户端和浏览器才能正常加载。

### 环境变量

所有配置项都可通过环境变量覆盖，详见 `config.yaml` 中的注释。

| 分类 | 环境变量 | 默认值 | 说明 |
|------|---------|--------|------|
| HTTP | HTTP_PORT | 9090 | HTTP 服务端口 |
| HTTP | HTTP_MAX_REQUEST_BODY_BYTES | 0 | 请求体最大字节数（0=512KB） |
| MQTT | MQTT_TCP_PORT | 9091 | MQTT TCP 端口 |
| MQTT | MQTT_WS_PORT | 9092 | MQTT WebSocket 端口 |
| MQTT | MQTT_TOPIC | notice | 默认推送主题 |
| MQTT | MQTT_SESSION_EXPIRY | 86400 | 会话过期时间（秒） |
| MQTT | MQTT_MESSAGE_EXPIRY | 86400 | 消息过期时间（秒） |
| MQTT | MQTT_ACL_PUBLISH_ALLOW | (空) | 允许发布的命名空间前缀（逗号分隔，**非** MQTT filter，不支持 `#`/`+`）；空则默认 `<mqtt.topic>` 与 `$notice` |
| MQTT | MQTT_ACL_SUBSCRIBE_ALLOW | (空) | 允许订阅的命名空间前缀（逗号分隔）；空则默认 `<mqtt.topic>` 与 `$notice` |
| MQTT | MQTT_ACL_DENY | (空) | 拒绝的命名空间前缀（逗号分隔，优先级高于 allow）；空则默认 `$SYS` |
| MQTT | MQTT_ACL_ENFORCE | false | 是否真正拦截 ACL 违规；false=只记录告警并放行（观察模式，保持现网行为） |
| 认证 | AUTH_TOKEN | (自动生成) | 访问令牌 |
| 认证 | AUTH_ALLOW_QUERY_TOKEN | true | 是否允许 `?token=<token>` 查询参数认证（false 则仅接受 Header） |
| 限流 | RATE_LIMIT_MAX_FAILURES | 5 | 每 IP 最大失败次数 |
| 限流 | RATE_LIMIT_BLOCK_TIME | 900 | 封禁时间（秒） |
| 限流 | RATE_LIMIT_WINDOW_TIME | 300 | 统计窗口（秒） |
| 限流 | RATE_LIMIT_GLOBAL_MAX_PER_MINUTE | 0 | 每分钟全局限流失败次数（防换 IP，0=关） |
| 限流 | RATE_LIMIT_GLOBAL_BLOCK_TIME | 60 | 全局触发后冷却时间（秒） |
| 限流 | RATE_LIMIT_CREDENTIAL_MAX_FAILURES | 20 | 同一错误 token 被尝试次数上限（默认 20，0=关） |
| 限流 | RATE_LIMIT_TRUST_PROXY_ENABLED | false | 受信代理判定开关。true=仅当 `RemoteAddr` 命中 cidrs 时才按 XFF 解析真实 IP；**false=沿用旧行为，仍无条件采信 `X-Forwarded-For` 首个值**，伪造 XFF 即可绕过按 IP 限流并伪造审计 ip。生产环境务必置 true 并配置 cidrs |
| 限流 | RATE_LIMIT_TRUST_PROXY_CIDRS | (空) | 受信代理 CIDR 列表（逗号分隔）；**仅在 enabled=true 时生效**，此时且 `RemoteAddr` 命中才采信 XFF |
| 日志 | LOG_CONSOLE_LEVEL | info | 控制台日志级别 |
| 日志 | LOG_FILE_LEVEL | debug | 文件日志级别 |
| 日志 | LOG_FILE_PATH | (空) | 日志文件路径 |
| 日志 | LOG_PRETTY | true | 控制台美化输出 |
| 日志 | LOG_ROTATE_DAYS | 1 | 日志轮转天数 |
| 日志 | LOG_MAX_FILES | 7 | 保留日志文件数 |
| 存储 | STORAGE_ENABLED | true | 是否启用持久化存储 |
| 存储 | STORAGE_PATH | data | 数据存储路径 |
| 存储 | STORAGE_BADGER_MEMTABLE_MB | 12 | Badger MemTable 上限（MB），0=内置默认 |
| 存储 | STORAGE_BADGER_BLOCK_CACHE_MB | 24 | Badger 块缓存上限（MB），0=内置默认 |
| 存储 | STORAGE_BADGER_NUM_MEMTABLES | 2 | Badger 内存表个数（建议 2–3），0=内置默认 |
| 存储 | STORAGE_MESSAGE_MAX_PER_TOKEN | 10000 | 单 token 消息历史上限，超过后最旧消息压缩归档，**0=不限制** |
| 存储 | STORAGE_ARCHIVE_ENABLED | true | 是否启用超限归档（false 则历史无上限增长） |
| 消息 | MESSAGE_MAX_TITLE_LENGTH | 50 | 标题最大长度（字符），**0=不限制** |
| 消息 | MESSAGE_MAX_CONTENT_LENGTH | 1024 | 内容最大长度（字符），**0=不限制** |
| 资源 | RESOURCE_ENABLED | true | 是否启用统一资源出入口（false 则相关端点 404） |
| 资源 | RESOURCE_FOLDER | resources | 资源存储子目录名（相对 storage.path） |
| 资源 | RESOURCE_URL_EXPIRY_SECONDS | 604800 | 签名访问窗口长度（秒） |
| 资源 | RESOURCE_ACCESS_WINDOW_ADVANCE_SECONDS | 302400 | 窗口剩余低于此值时推进；0 = 取窗口一半；必须严格小于窗口 |
| 资源 | RESOURCE_ORPHAN_LEASE_SECONDS | 604800 | 无引用资源的兜底租约（秒），必须 ≥ 窗口 |
| 资源 | RESOURCE_WEAK_REF_GRACE_SECONDS | 7776000 | 归档弱引用宽限期（秒，默认 90 天） |
| 资源 | RESOURCE_SIGN_SECRET | （空） | 独立签名密钥；留空回落 SHA256(AUTH_TOKEN)[:16] |
| 资源 | RESOURCE_PREVIOUS_SIGN_SECRET | （空） | 轮换期旧密钥，保留时长须 ≥ 窗口 |
| 资源 | RESOURCE_MAX_UPLOAD_TOTAL_BYTES | 20971520 | 单请求（多文件）合计上限 |
| 资源 | RESOURCE_MAX_FILES_PER_REQUEST | 20 | 单请求最多文件数 |
| 资源 | RESOURCE_QUOTA_BYTES | 0 | 资源总占用配额（字节），**0=不限** |
| 资源 | RESOURCE_QUOTA_BYTES_PER_TOKEN | 0 | 单 token 资源配额（字节），**0=不限** |
| 资源 | RESOURCE_CACHE_MAX_AGE_SECONDS | 3600 | 资源响应 Cache-Control: max-age（秒） |
| 资源 | RESOURCE_GC_INTERVAL_SECONDS | 3600 | 到期回收任务间隔（秒） |
| 资源 | RESOURCE_RECONCILE_INTERVAL_SECONDS | 21600 | 对账任务间隔（秒） |
| 资源 | RESOURCE_RECONCILE_ORPHAN_RATIO_LIMIT | 0.05 | 孤儿删除守卫比例（超过只报告） |
| 资源 | RESOURCE_RECONCILE_DRY_RUN | false | 对账仅报告、不删除 |
| 资源 | RESOURCE_BADGER_MEMTABLE_MB | 4 | 资源索引 Badger 独立小档 |
| 资源 | RESOURCE_BADGER_BLOCK_CACHE_MB | 8 | 同上 |
| 资源 | RESOURCE_BADGER_NUM_MEMTABLES | 2 | 同上 |
| 资源 | —— | —— | allowed_kinds（扩展名白名单与单文件上限）**只能由 YAML 配置**，不支持环境变量 |
| 可观测性 | OBSERVABILITY_METRICS_ENABLED | true | 是否启用 Prometheus `/metrics` 端点 |
| 可观测性 | OBSERVABILITY_METRICS_REQUIRE_TOKEN | true | `/metrics` 是否要求 Bearer Token（复用 `auth.token`） |

## API 端点

### POST /webhook

接收消息并推送到所有已连接的客户端。

**请求头（认证，推荐）：**

```
Authorization: Bearer <token>
# 或
X-Auth-Token: <token>
```

也可使用查询参数 `?token=<token>`（不推荐生产环境，易出现在日志/Referer 中）。

**请求体：** 最大长度由 `http.max_request_body_bytes` 控制（默认 512KB），超限返回 413。

| 字段 | 必填 | 说明 |
|------|------|------|
| content | ✅ | 通知内容；可与 `content_encoding` 配合为 gzip 压缩后再 standard base64 的字符串（与 MQTT / OpenClaw 约定一致） |
| title | | 标题，默认空 |
| topic | | 指定发布到的 MQTT 主题（仅允许字母数字、`/`、`-`、`_`，禁止 `..` 等）；不传则使用服务端默认主题 |
| extra | | 额外数据（对象） |
| client | | 发送端标识（如 web / android / cli），长度与内容受安全校验限制 |
| content_encoding | | 可选，仅支持 `gzip+base64`。服务端会解码、按明文做清洗与 `max_content_length` 校验（按解压后的 rune 数），再重新编码后发布到 MQTT |

Web 控制台在正文 Unicode 标量值数量 ≥ **255** 且 gzip+base64 比 UTF-8 字节更短时，会自动附带 `content_encoding`（需浏览器支持 `CompressionStream`）。

```json
{
  "title": "通知标题",
  "content": "通知内容（必填）",
  "topic": "notice/alert",
  "client": "web",
  "extra": {"key": "value"}
}
```

**响应：**

```json
{
  "success": true,
  "message": "消息推送成功",
  "clients": 3
}
```

### POST /api/res

上传资源（图片/语音等），需 Bearer Token。请求体：`multipart/form-data`，字段名 `file`（可多个；单请求文件数上限见 `resource.max_files_per_request`）。允许扩展名与单文件上限由 `resource.allowed_kinds` 控制（默认 image：`.jpg/.jpeg/.png/.gif/.webp` 5MB；audio：`.m4a/.mp3/.webm/.ogg/.wav` 10MB），单请求合计上限见 `resource.max_upload_total_bytes`。可用 `?kind=image|audio` 在 `.webm` 这类容器格式上消歧，但**不能**借此放宽白名单。

**请求头：** `Authorization: Bearer <token>`（或 `X-Auth-Token`）

**响应：**

```json
{
  "success": true,
  "resources": [
    {
      "id": "9kQm2XvT4pR7sLbN3wYd6A",
      "url": "https://your-server/api/res/9kQm2XvT4pR7sLbN3wYd6A/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.m4a",
      "size": 12345,
      "mime": "audio/mp4",
      "kind": "audio",
      "dedup": true,
      "expires_at": 1760000000
    }
  ]
}
```

- `dedup: true` 表示同样内容此前已上传（内容寻址去重，本次未重复占盘）；
- `expires_at` 为签名 URL 的有效期（十进制 Unix 秒）。它**只承诺 URL 有效期，不承诺资源存活**——无人引用的资源会在兜底租约到期后被回收；
- 配额超限返回 **507**；超过单文件/单请求上限返回 **413**。

返回的 URL 为带签名的访问地址，有效期由 `resource.url_expiry_seconds` 控制。**若服务部署在反向代理（Nginx/Caddy）后且对外为 HTTPS**，代理需设置 `X-Forwarded-Proto: https`，否则返回的 URL 会错误地使用 `http://`，客户端可能无法加载。例如 Nginx：

```nginx
proxy_set_header X-Forwarded-Proto $scheme;
```

### GET /api/res/&lt;id&gt;/&lt;exp&gt;/&lt;sig&gt;.&lt;ext&gt;

通过签名 URL 访问资源，**无需请求头 Token**。签名错误或访问窗口已过返回 403；扩展名与索引不一致、资源不存在返回 404；每一次取图**不写审计**。同一访问窗口内同一资源的 URL 恒定，可被缓存；扩展名只是客户端提示，响应 `Content-Type` 一律以索引为准。

### GET /status

无需认证，返回当前连接数。`{"status":"ok","clients":3}`

### GET /health

无需认证。`{"status":"ok"}`

### GET /debug/pprof/（可选，默认关闭）

**默认发行版未启用**：`main.go` 中 `_ "net/http/pprof"` 为注释状态，不注册该路由。

需要本地/内网排查性能时，取消注释上述导入并重新编译，即可在同一 HTTP 端口使用标准库 `net/http/pprof`。**切勿对公网暴露**（堆采样可能含敏感字符串），建议 SSH 隧道或仅 `127.0.0.1` 访问。

启用后常用命令（端口以配置为准，示例 `9090`）：

```bash
open http://127.0.0.1:9090/debug/pprof/
go tool pprof http://127.0.0.1:9090/debug/pprof/profile?seconds=30
go tool pprof http://127.0.0.1:9090/debug/pprof/heap
```

### GET /messages

消息历史（需认证，认证方式同 Webhook）。

**查询参数：**

| 参数 | 说明 |
|------|------|
| `page_size` | 单页条数，取值为 1～100；**缺省或非法值收敛为 1**（既有行为）。扫描上限为 `page_size × 10` 个 key，命中不足时可返回少于 `page_size` 条（部分页） |
| `before_id` | 上一页最后一条 ID，纯数字；越界时按 `Seek` 命中的位置继续，避免归档造成的游标处漏 1 条 |
| `topic` | 精确匹配消息主题（长度 ≤ 256，允许 `$` 前缀）；与 `topic_prefix` 互斥，同时给出返回 400 |
| `topic_prefix` | 主题前缀匹配（长度 ≤ 256，允许 `$` 前缀）；与 `topic` 互斥 |
| `since` / `until` | 闭区间 `[since, until]`，基准为**服务端入库时间**。仅接受 RFC3339（必须带时区、不接受小数秒）或**恰好 10 位** unix 秒；拒绝毫秒、小数秒与歧义数字串；`since > until` 返回 400 |

**响应：** `data` 为游标分页结果，含 `messages`、`has_more`、`next_id`、`archived_upto`。

- `total` 为**该 token 的消息总数**（store 既有口径），不是本次过滤的命中数；
- `next_id`：非空页取本页最后一个返回项的 id；空页（扫描窗内 key 全被过滤）回退为本次最后扫描到的 key，便于继续翻页；
- `archived_upto`：该 token 已归档的最大消息 id，使客户端可感知「历史短于窗口」的空洞；未归档时因 `omitempty` 省略。

```json
{
  "success": true,
  "data": {
    "messages": [],
    "total": 42,
    "page_size": 1,
    "has_more": true,
    "next_id": 123,
    "archived_upto": 100
  }
}
```

### GET /

Web 管理界面。路径不允许包含 `..` 或 `\`。

## 客户端连接

### 连接地址

| 协议 | 地址 |
|-----|------|
| TCP | tcp://your-server:9091 |
| WebSocket | ws://your-server:9092 |
| WebSocket + TLS | wss://your-server (需代理) |

### 认证方式

MQTT 客户端通过 `username` 传递 Token：

```bash
# mosquitto_sub 示例
mosquitto_sub -h localhost -p 9091 -t notice/# -u "<token>"
```

### 离线消息

客户端使用固定 Client ID + CleanSession=false 可接收离线消息：

- 会话保持时间：默认 1 天（MQTT_SESSION_EXPIRY）
- 消息保留时间：默认 1 天（MQTT_MESSAGE_EXPIRY）

启用持久化存储后（默认启用），服务器重启不会丢失离线消息。

### MQTT 消息 JSON 与 content_encoding

推送载荷为 JSON（`title`、`content`、`timestamp`、`client` 等）。可选 **`content_encoding`**：值为 **`gzip+base64`** 时，`content` 为正文 UTF-8 字节经 **gzip** 再 **standard base64**；未设置则 `content` 为明文。Broker **原样转发**字节流；**消息历史**入库时若识别该编码会解压为明文，便于 `GET /messages`。是否压缩仅由**发布端**决定，服务端无压缩配置项。

### 示例代码


**JavaScript (WebSocket)**

```javascript
const client = mqtt.connect('ws://your-server:9092', {
  username: 'your-token',
  clientId: 'my-client-id',
  clean: false  // 启用持久会话
});
client.subscribe('notice/#', { qos: 1 });
client.on('message', (topic, message) => {
  console.log(JSON.parse(message.toString()));
});
```

**Android (Kotlin)**

```kotlin
val options = MqttConnectOptions().apply {
    userName = "your-token"
    isCleanSession = false  // 启用持久会话
}
val client = MqttAsyncClient("tcp://your-server:9091", clientId)
client.connect(options)
client.subscribe("notice/#", 1)
```

## 消息格式

推送到客户端的消息：

```json
{
  "title": "通知标题",
  "content": "通知内容",
  "extra": {},
  "timestamp": "2026-01-08T12:00:00Z"
}
```

## 使用示例

```bash
# 发送简单通知（带认证）
curl -X POST http://localhost:9090/webhook \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer <your-token>" \
  -d '{"title":"新消息","content":"你有一条新消息"}'

# 发送到自定义主题
curl -X POST http://localhost:9090/webhook \
  -H "Authorization: Bearer <your-token>" \
  -d '{"content":"订单已发货","topic":"notice/order"}'
```

## 构建

```bash
make build
./notice-server --version
```

## Docker

预构建镜像发布在 GHCR：[`ghcr.io/i2534/notice`](https://github.com/i2534/notice/pkgs/container/notice)
（公共镜像，无需登录即可拉取；标签为**版本号**，如 `v1.0.0`，同时维护 `:latest`；平台 `linux/amd64`）。
发布由仓库根的 `scripts/release.sh` 统一驱动，见根目录 `RELEASE.md`。

### 部署(compose,推荐)

```bash
cd server
cp .env.example .env           # 填 AUTH_TOKEN(建议 openssl rand -hex 24)
docker compose up -d
curl -s localhost:9090/health  # {"status":"ok"}
```

### 部署(docker run)

```bash
docker run -d --name notice-server \
  -p 9090:9090 -p 9091:9091 -p 9092:9092 \
  -e AUTH_TOKEN=$(openssl rand -hex 24) \
  -v notice-data:/app/data -v notice-logs:/app/logs \
  ghcr.io/i2534/notice:latest
```

### 镜像行为(与裸机部署的差异)

- 镜像**不内置**含密钥的 `config.yaml`,只带脱敏模板 `config.example.yaml`(容器内 `/app/config.example.yaml`)。
- 配置优先级不变:`-c/--config` > `CONFIG_PATH` > 工作目录 `./config.yaml`(挂载即生效) > 代码内置默认值。
  需要完整配置时挂载:`-v $(pwd)/config.yaml:/app/config.yaml:ro`(模板见 `config.example.yaml`)。
- 常用环境变量:`AUTH_TOKEN`、`HTTP_PORT`、`MQTT_TCP_PORT`、`MQTT_WS_PORT`、`RESOURCE_SIGN_SECRET`、`LOG_FILE_LEVEL`。
- 未设 `AUTH_TOKEN` 且无配置文件时,每次启动随机生成 token(见容器日志),不适合生产。
- 日志默认**只输出到容器 stdout**(`docker compose logs -f` 看);镜像不含 `config.yaml`、代码默认 `log.file_path` 为空,
  所以 `./logs` 下不会有文件。要落盘需显式设 `LOG_FILE_PATH=logs/server.log`,文件名带日期:`logs/server-YYYY-MM-DD.log`。
- 容器以 **uid/gid 1000(notice)** 运行;bind mount 宿主目录时需保证目录属主为 1000。
- 自带 `HEALTHCHECK`(轮询 `/health`),`docker ps` 可见 `healthy`。

### 本地构建镜像

```bash
# 一条命令:构建 + 冒烟(加 --push 则推送到 ghcr.io/i2534/notice 的 :<tag> 与 :latest)
./scripts/release-image.sh --tag dev
./scripts/release-image.sh --tag v1.0.1 --push

# 完整发布(镜像 + 二进制 + APK):在仓库根执行
# ../scripts/release.sh --version v1.0.1 --push

# 手工等价流程(注意 web/dist 是 go:embed 的输入,必须先构建前端)
cd web && npm ci && npm run build && cd ..
docker build -t notice-server:dev .
```

`make docker-build` / `make docker-run` / `make docker-stop` 仍然可用(本地镜像名 `notice-server`)。

## 启动脚本

```bash
# Linux
./scripts/start.sh           # 前台运行
./scripts/start.sh -d        # 后台运行
./scripts/start.sh stop      # 停止
./scripts/start.sh restart   # 重启
./scripts/start.sh status    # 查看状态
./scripts/start.sh -c config.yaml -d  # 指定配置后台运行

# Windows
scripts\start.bat
```

## License

MIT
