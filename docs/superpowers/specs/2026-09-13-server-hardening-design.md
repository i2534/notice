# notice-server 安全与治理加固设计(S1–S9)

- 日期:2026-09-13
- 状态:待评审(第 2 版:已吸收两轮独立评审意见,尚未实现)
- 关联:`client/AGENTS.md`、`server/README.md`、`core/README.md`
- 代码基线:`master @ 64aad3f`

## 1. 背景

对 `server/`(Go,内嵌 mochi-mqtt broker)只读审计后发现的问题(证据均已核对源码):

| 编号 | 问题 | 证据 |
|---|---|---|
| S1 | **MQTT 授权形同虚设**:`AuthHook.OnACLCheck` 恒返回 true,认证后客户端可**订阅**任意主题、可**发布**任意非 `$SYS` 主题(`$SYS` 前缀发布已被 mochi 的 `IsValidFilter` 先行拒绝) | `broker.go:417-420`、mochi `server.go:1258`(订阅)/`server.go:859`(发布) |
| S2 | **限流可被伪造 XFF 绕过**:无条件采信 `X-Forwarded-For` 首个值 | `ratelimit.go:210-234` |
| S3 | 凭证限流阈值与部署配置冲突:代码默认 0(关),而仓库 `config.yaml` 显式 0;全局限流在 `config.yaml` 中已开启(60/min) | `config.go:138-145`、`config.yaml:51,64,72` |
| S4 | `?token=` 可用且经日志/Referer 泄露;**签名 URL 的 HMAC 密钥就是 token 本身** | `api.go:88-100`、`api.go:151-153`、`image.go:142,202`、`media.go:109,169` |
| S5 | 消息历史只增不减,无保留策略 | `store/store.go` |
| S6 | CI 仅 `go test`,缺 vet/race/staticcheck/镜像构建门禁 | `.gitlab-ci.yml` |
| S7 | 无 `/metrics` | `main.go:114-122`(路由注册处) |
| S8 | 无审计日志 | 全仓库无 audit |
| S9 | `/messages` 无时间/topic 过滤,客户端补洞需自算 24h | `api.go:35-85`、`client/AGENTS.md` §11 |

## 2. 目标与非目标

### 目标

1. 在不打断现网客户端的前提下提升认证/授权/限流安全性(S1–S4);
2. 为消息历史建立生命周期:超量压缩归档(S5);
3. 补齐交付门禁与可观测性(S6–S8);
4. 改善客户端增量拉取体验(S9)。

### 非目标(明确排除)

- 多租户/多 token(S10)、内置 TLS 监听(S11)、跨语言契约 fixtures(S12)、集群/MQTT 桥接;
- **不修改 MQTT 报文格式**、**不要求任何客户端改动**、**不替换 broker 实现**;
- 不改变 `GET /api/image`、`GET /api/media`(纯签名访问)的既有行为。(**该条已被 `2026-09-16-server-resource-gateway-design.md` 取代:两个端点连同 `POST /api/upload`、`POST /api/media/upload` 一并按硬切移除,统一为 `POST /api/res` 与 `GET /api/res/<id>/<exp>/<sig>.<ext>`**)

## 3. 已验证的关键事实(设计前提)

1. **`Hooks.OnACLCheck` 为或语义**(mochi `hooks.go:672-682`):任一 hook 返回 true 即放行;**零个 provider 时返回 false**。
2. **ACL 有三个调用点**:发布(`server.go:867`,write=true)、退订(`server.go:1030`,write=false)、**投递期读检查**(`server.go:1258`/`server.go:1030` 区间的 `publishToClient`,write=false)。第三点意味着**持久会话恢复时订阅不再复查 ACL,而每投递一条都会读检查**。
3. **inline client 绕过 ACL**:`server.go:867` 为 `if !cl.Net.Inline && ...`;webhook 经 `b.server.Publish` 走 inline client。
4. **`$SYS` 发布已被前置拒绝**:`server.go:859` 对非 inline 客户端执行 `IsValidFilter(topic,true)`,`$SYS` 前缀(大小写不敏感,`topics.go:712-716`)直接失败;故 `deny $SYS` **主要约束订阅/投递读路径**。
5. **LWT 是 ACL 的真实旁路**:`sendLWT` 直接构造 PUBLISH 并 `publishToSubscribers`,**不经 `processPublish`、不调用 `OnACLCheck`**;CONNECT 阶段也不校验 WillTopic;`OnWill` 返回值只能改写、不能否决。
6. **`OnConnectAuthenticate` 同为或语义**(`hooks.go:655-666`):认证 hook 也应保持"唯一 provider"不变式。
7. **探活依赖 `$notice/ping`**:内核 `probe_alive()` 向该主题发 QoS1(`client/AGENTS.md` §5),且该发布**会经过 `OnPublish`**(mochi `server.go:913`)。
8. **env 覆盖支持标量与切片,仅 map 无分支**:`setFieldValue`(见 `server/config/config.go`)覆盖 string/int/uint/bool/float 与 `[]string`(逗号分隔、`TrimSpace`、丢弃空项);**map 没有分支**,解析失败只 `fmt.Printf` 警告后忽略。因此 `resource.allowed_kinds` 这类映射结构只能由 YAML 配置。(**原文"不支持切片"的表述有误,按 `2026-09-16-server-resource-gateway-design.md` §3.10 修正**)
9. **`GetClientIP` 现有链路**:XFF 首值 → `X-Real-IP` → `RemoteAddr`(`ratelimit.go:210-234`)。
10. **凭证限流的 key 取 username,username 空则取 password**(`broker.go:376-381`);三种认证方式之三是"username 常量 + password=token"。
11. **logger 为全局单例**(`logger.go:30-33`),`rotatingFileWriter` 未导出;`main.go:104` 在未设 `AUTH_TOKEN` 时**明文打印自动生成的 token**。

## 4. 设计约束

- **C1 随迁友好**:逻辑落在新增文件;现有文件只做极小接入(§5.2)。
- **C2 默认保守**:改变现网行为的项默认关闭或仅观察(S1 观察、S2 开关默认关、S4 `allow_query_token` 默认 true);S3 凭证限流默认开启;**归档默认开启(唯一默认可感知行为变更)**。
- **C3 可回退**:每项均可由配置单独关闭,无需回滚代码。
- **C4 数据不丢**:归档**成功落盘且落盘目录已 fsync** 后才删除原消息;失败则保留并告警。
- **C5 纯加法契约**:`/messages` 现有参数语义不变,仅做加法。
- **C6 不做 fail-closed 改造**:不得引入"忘了注册 hook 就全员拒连"的不变式;授权决策保留在现有唯一 provider(`AuthHook`)内,只是把实现委托到新增匹配器。
- **C7 观测优先**:可拦截项先观察(日志+指标),以实测数据收敛策略,再谈强制。

## 5. 架构与改动落点

### 5.1 新增文件(逻辑主体)

| 文件 | 覆盖 |
|---|---|
| `server/audit/audit.go` | 审计事件记录(**独立包**,供 broker 与 handlers 共同依赖,避免循环依赖) |
| `server/broker/acl.go` | 主题匹配器(纯逻辑,无副作用) |
| `server/broker/metrics_hook.go` | MQTT 侧计数(在线/发布/认证失败/限流拒绝) |
| `server/observability/metrics.go` | 指标注册 + `/metrics` handler(registry 由外部注入) |
| `server/httpx/middleware.go` | 真实 IP 注入、429→`Retry-After`、请求计数/耗时 |
| `server/ratelimit/realip.go` | 真实 IP 解析(受信代理) |
| `server/store/archive.go` | 条数上限 + gzip/JSONL 归档 + 生命周期 |
| `server/handlers/messages_query.go` | `topic`/`topic_prefix`/`since`/`until` 解析与过滤谓词 |

### 5.2 现有文件接入点

| 文件 | 改动 |
|---|---|
| `main.go` | **显式** `mw(http.DefaultServeMux)` 作为 `ListenAndServe` 的 handler;注册 `/metrics`;初始化 audit/metrics |
| `config/config.go` | 新增配置字段与默认值;`setFieldValue` 增加 `reflect.Slice`(逗号分隔、trim、丢空) |
| `server/config.yaml` | 同步 S3 默认(`credential_max_failures: 0 → 20`) |
| `config/config.go` 注释 + `server/README.md` 环境变量表 | 同步 S3 默认值说明 |
| `handlers/api.go` | `ExtractToken` 读取 request context 里的 `allow_query_token` 开关(**签名不变**,`ValidateToken` 内部调用它、自动继承);`MessagesHandler` 接入新查询参数 |
| `broker/broker.go` | `AuthHook.OnACLCheck` 方法体改为委托 `broker/acl.go` 匹配器;注册 metrics hook;认证失败/限流计数 |
| `broker/broker.go` `Publish` | 服务端自身发布(webhook)也过一遍发布允许集(C6 相关) |
| `store/store.go` | `Save` 后触发归档;`List` 修正 `before_id` 越界;`Manager.List` 签名扩展;`NewManager/newTokenStore` 接收 archive 配置 |
| `ratelimit/ratelimit.go` | `GetClientIP` 优先读 context;新增 `RetryAfterSeconds`;凭证 key 优先 password |
| (既有测试无需改动) | 因 `ExtractToken/ValidateToken` 签名不变,三个既有测试文件**不需同步**;开关只用 context 承载并新增用例 |

## 6. Workstream 详细设计

### WS-A 安全加固(S1–S4)

#### S1 MQTT ACL(观察模式)

- **决策(修订)**:保持 `AuthHook` 为 `OnACLCheck` 的**唯一 provider**;其方法体改为调用 `broker/acl.go` 的纯匹配器。观察模式下恒返回 true,仅日志+计数;`enforce=true` 时返回匹配结果。这样既不引入 fail-closed 不变式(C6),也让未来强制真正生效。
- **已实现**:启动断言 + 单测 —— 任一时刻 `OnACLCheck`/`OnConnectAuthenticate` 的 provider 数恰为 1(纯函数 `countProviders` + `Start` 对本次实际 AddHook 的 hook 列表断言)。
- 允许集语义(精确写死,避免歧义):
  - 条目是**字面命名空间前缀**,不是 MQTT filter;加载时只规范化尾部 `/`;含 `#`/`+` 的条目**告警并整条剔除**(不做 `/#` 归一化)。
  - 匹配:`topic == ns` 或 `topic 以 ns + "/" 开头`;比较前先剥离共享订阅前缀 `$share/<group>/`。
  - `deny` 优先,大小写不敏感(与 mochi `EqualFold` 对齐);默认 `$SYS`。
  - 默认允许集**由 `cfg.MQTT.Topic` 派生**并附加 `$notice`(避免 `MQTT_TOPIC=alerts` 时误伤);启动时若 `cfg.MQTT.Topic` 不在允许集内则告警(NIT)。
- 三向语义:`write=true` 为发布;`write=false` 覆盖"订阅/退订"与"**投递期读检查**"两类,指标标签用 `direction="write|read"`;observe 模式下 read 违规降级为 Debug 或采样(否则每条消息×每个订阅者都会刷日志)。
- 服务端自身发布(webhook):inline 客户端绕过 ACL,故在 `Broker.Publish` 内对 webhook 主题做同样匹配(observe 记日志,enforce 拒绝)。
- **残余风险(LWT)**:`enforce=true` 前必须补 `OnWill` 处理或 CONNECT 期 WillTopic 校验,否则 Will 可向任意主题(含 `$SYS`、可 retain)投递;本期登记为风险 R5,不实现。
- 错误处理:匹配器在启动时构造为不可变结构,运行期只读;空/非法条目构造期剔除并告警。

#### S2 真实 IP(受信代理)

- `ratelimit/realip.go`:`RealIPResolver.Resolve(r)`
  - `enabled=false`:**直接委托现有 `GetClientIP`**(含 `X-Real-IP` 回退),保证与现状零差异;**其安全含义:默认配置下 XFF 仍被无条件采信,限流可被伪造 XFF 绕过、审计 ip 可伪造(见 §11 R9;实现后 e2e 实测确认)**;
  - `enabled=true`:`RemoteAddr` 命中 CIDR 时,按 XFF(右→左跳过受信代理)取第一个非受信 IP;若 XFF 不可用则回退 `X-Real-IP`;全部受信取最左;`RemoteAddr` 未命中 CIDR → 用 `RemoteAddr`。
  - 所有候选值 `TrimSpace` + `net.ParseIP` 校验,非法即回退 `RemoteAddr`。
- 接线:middleware 解析后写入 request context,`GetClientIP` 优先读 context。
- 配置:`rate_limit.trust_proxy.enabled`(默认 false)、`cidrs`(默认空)。**`enabled=true` 且 `cidrs` 为空**时启动告警(否则全员共用一个限流桶)。
- MQTT 侧(含 WS 经反代)仍用 `cl.Net.Remote`,不受本项影响;该既有聚合问题在 §11 登记。

#### S3 限流默认值 + `Retry-After`

- 默认值:`credential_max_failures` `0 → 20`,并**同步修改 `server/config.yaml` 与文档**(否则配置文件覆盖默认值,S3 不生效);全局保持 `config.yaml` 现值(60/min,已开启)。
- 凭证 key 由"username 优先"改为**password 优先**(password 非空取 password,否则取 username),避免"username 常量 + password=token"模式下把合法客户端一起封禁。
- `Retry-After`:middleware 用**包装 ResponseWriter 在 `WriteHeader(429)` 拦截点写头**(不能等 handler 返回);取值 = 三个维度剩余封禁时间的**最大值**,向上取整、下限 1s、上限 `block_time`;`Limiter` 增 `RetryAfterSeconds(ip, credential)`(现有 `blockedAt`/`global.blockedUntil` 足够算出)。
- 中间件取得 `attemptedCredential` 的方式:由 `main.go` **注入提取函数**(避免 `httpx→handlers` 反向依赖),签名写入 §5.2。
- 包装器需透传 `io.ReaderFrom`/`http.Flusher`,避免静态文件性能退化。

#### S4 `?token=` 可配置

- 配置 `auth.allow_query_token` 默认 `true`。
- 开关经 **request context** 承载(`WithAllowQueryToken`/`AllowQueryTokenFromContext`,缺省 `true`);`ExtractToken` 读取它,**`ValidateToken` 无需改动**(内部调 `ExtractToken`,自动继承)。每请求只告警一次。
- 每请求**只告警一次**(`ExtractToken` 单请求会被调用 2–3 次)。
- 影响面(写清):受影响的是 `/webhook`、`/messages`、`/api/clients`、`POST /api/upload`、`POST /api/media/upload`、`/metrics`;`GET /api/image`、`GET /api/media` 走 HMAC 签名,**不受影响**。(**上述四个旧资源端点已在 `2026-09-16-server-resource-gateway-design.md` 中硬切移除,资源读写统一为 `POST /api/res` 与 `GET /api/res/<id>/<exp>/<sig>.<ext>`;本节的 `/webhook`、`/messages`、`/api/clients`、`/metrics` 结论不变**)
- 残余风险:关闭 `?token=` **不能**缓解"token 泄露 = 签名密钥泄露";要缓解需独立签名密钥,不在本期,登记为 R6。

### WS-B 存储生命周期(S5)

- 配置:`storage.message_max_per_token`(默认 10000,0=不限)、`storage.archive_enabled`(默认 true);批大小与扫描倍数本期**硬编码**(批 1000),在 §7 注明不可配。
- **路径布局(写死)**:每个 token 的归档目录为 `<tokenStoreDir>/archive/`,即 `<storage.path>/store/<hash前2位>/<hash>/archive/`——**per-token 隔离**,不共享。
- 文件命名:`archive-<YYYYMMDDTHHMMSSZ>-<fromID>-<toID>-<tokenHash8>-<unixnano>.jsonl.gz`;
  - 先以 `O_CREATE|O_EXCL` 创建 `.tmp`,写完后用 **`os.Link(tmp, final)`**(目标已存在则返回 EEXIST)拒绝重名 —— 不可用 `os.Rename`,它会静默覆盖同名最终文件;成功后再删除 tmp 并对父目录 fsync;
  - 先写 `.tmp`,`f.Sync()` → `os.Rename` → **对父目录 `Open+Sync`**;
  - 上述全部成功后才在 badger txn 中删除该批,并**把 `meta:count` 写入同一 txn**。
- 崩溃幂等:归档前按 `(fromID,toID)` 在 token 归档目录内查重,已存在则跳过归档直接进入删除阶段(消除"写成功未删即崩溃→重复归档")。
- 并发与生命周期:每 `TokenStore` 单飞(`atomic.CompareAndSwap` 覆盖"检查-写-删"全程);归档由**单 worker goroutine + context** 执行;`Manager.Close` 先 cancel、再 join(避免 use-after-close);`Save` 只做非阻塞投递,不阻塞发布路径。
- count 一致性:`loadCount` 改为**始终重算并校正** `meta:count`;`saveCount` 持锁取快照(消除与归档并发减计数的 DATA RACE);启动超限触发一次归档。
- 失败语义:任何一步失败 → 保留消息、 `logger.Error` + `notice_archive_failures_total` 自增;允许暂时超限,不重试循环(下次 Save 自然再试)。
- 磁盘风险:归档永久保留且无 API,与 MQTT 持久化共用同一卷,写满会连带 broker 失败 → 文档写明运维清理方式与容量告警建议(R7)。

### WS-C 可观测性与审计(S6–S8)

#### S6 CI 加固

- `server-go` job:`go vet ./...`、`go test -race ./...`;`staticcheck`(固定 **Go module tag**;`staticcheck -version` 打印的 `2025.1` 不能用作 `@` 后缀)与 `GOPROXY` 变量写入 `.gitlab-ci.yml`。**实测钉 `v0.7.0`**:其 `go.mod` 声明 `go 1.25.0`,与 job 镜像 `golang:1.25` 匹配;`v0.8.1` 声明 `go 1.26.0`,而该镜像默认 `GOTOOLCHAIN=local`,`不会`自动切换工具链 → 在 CI 会直接失败。
- 新增 Docker **构建校验** job:**必须依赖 `web-build`**(`main.go:33` 的 `//go:embed web/dist/*` 缺产物会编译失败)、context=`server/`、runner 需 docker 能力(写明前置)。不推送镜像。
- 门禁节奏:`go vet` 提前到 P1(零风险),其余随阶段增量引入。

#### S7 `/metrics`(prometheus/client_golang)

- 新增依赖 `github.com/prometheus/client_golang`;registry 由外部注入(便于单测隔离,避免全局注册 panic);默认注册 Go/process 收集器,使用 **`prometheus/collectors` 包**(`collectors.NewGoCollector()`/`NewProcessCollector`);不用已废弃的 `prometheus.NewGoCollector` 等,否则 staticcheck SA1019 会让门禁必红。
- 指标(口径写死):
  - `notice_clients_connected`(gauge;broker 在线客户端)
  - `notice_messages_stored_total`(counter;MessageStoreHook 入库成功数)
  - `notice_messages_published_total`(counter;**排除 `$` 前缀主题**与 **DUP 重传包**,在 `OnPublish` ingress 计一次;**包含 webhook 经 `Broker.Publish` 的服务端发布**)。已实现:`MetricsHook.OnPublish` 条件为 `len(topic)>0 && topic[0] != 36 && !pk.FixedHeader.Dup`(36 即 ASCII 的美元符)
  - `notice_auth_failures_total{channel="http|mqtt"}`(counter)。**互斥口径**:HTTP 侧按终止状态码 401 XOR 429;MQTT 侧凭据失败与「限流拒绝」互斥(被限流的那次连接未做凭据校验,只计 `rate_limit_blocks`)
  - `notice_rate_limit_blocks_total{channel="http|mqtt"}`(counter;HTTP 429 与 MQTT 限流拒绝)
  - `notice_acl_violations_total{direction="write|read"}`(counter)
  - `notice_http_requests_total{method,route,status}`(counter;`route` 取 `r.Pattern` 并**剥离方法前缀**(`Request.Pattern` 形如 `GET /messages`);空串或根路径(SPA 兜底)归并为 `other`)。**读 `r.Pattern` 的中间件必须直接包住 `DefaultServeMux`**,否则上游 `r.WithContext` 换过 request 会让它恒为空
  - `notice_http_request_duration_seconds`(histogram)
  - `notice_archived_messages_total` / `notice_archive_failures_total`(counter)
- **不使用 token 等高基数标签**。
- `observability.metrics_enabled=false` 语义:**不注册 `/metrics` 路由**(访问 404)。
- `/metrics` 默认需 token(复用 `ValidateToken`),由 `observability.metrics_require_token` 放开。
- MQTT 认证失败/限流计数放 `AuthHook` 内;并声明"认证 hook 唯一 provider"约束(与 C6 一致)。

#### S8 审计日志

- **落点改为独立包 `server/audit`**(broker 与 handlers 共同依赖,避免 `broker→handlers` 循环依赖)。
- 落点为**审计中间件**(HTTP,按归一化 route + 状态码)+ **`AuthHook`**(MQTT)。事件枚举:`auth_failure`(HTTP 401 与 MQTT)、`auth_success`(**仅 MQTT**)、`webhook_publish`、`messages_query`、`client_list`、`upload`、`metrics_access`;**HTTP 侧不产生 `auth_success`**。认证失败只记一次;业务事件仅 **2xx** 计入(不含 301 等重定向)。
- 字段:`event/ts/ip/channel/method/path/topic/status/client/credential_ref`。
  - `credential_ref` = **HMAC-SHA256(token, 本地 pepper)** 截断;pepper 首次运行随机生成并落盘于 data 目录(避免低熵 token 被离线枚举反查)。**fail-fast 语义**:仅当文件不存在(`fs.ErrNotExist`)才 `MkdirAll(dir,0700)` + 生成 32B 并以 `0600` 写入;读到但长度非 32 或其它读错误一律返回错误、绝不覆盖;读成功且长度 32 时顺带 `Chmod 0600`;空 pepper 时 `CredentialRef` 返回空串。存储未启用或加载失败时由调用方回退内存 pepper 并告警。
  - **绝不记录明文 token 与消息正文**。
- 落地方式:MVP **写入现有主日志**(logger 单例,不新增文件);§7 **不提供** `log.audit_file`(与 logger 单例/未导出 writer 的事实一致)。
- 验收 #8 的范围限定为"**审计事件字段**不含明文 token";`main.go:104` 启动横幅打印自动生成 token 属必要运维输出,明确排除在断言之外。

### WS-D API 增强(S9)

- `/messages` 新增只读参数:`topic`(精确)、`topic_prefix`(前缀)、`since`/`until`。
- 参数语义(写死):
  - 时间基准 = `store.Message.Timestamp`,即**服务端入库时间**(报文里的客户端 timestamp 不入库);
  - 仅接受 **RFC3339(必须带时区,且不接受小数秒)** 或 **恰好 10 位的 unix 秒**;拒绝毫秒、小数秒与歧义串(如 `20260913`);`since > until` 返回 400;
  - 闭区间 `[since, until]`;`topic` 与 `topic_prefix` 同时给出返回 400;`topic`/`topic_prefix` 仅做长度(上限 **256**,与 MQTT 主题上限 50 不同源)+ 控制字符校验(**不**复用会拒 `$` 前缀的 `ValidateTopic`)。
  - 响应 `data.total` 为 **token 消息总数**(store 既有口径),不是过滤后的命中数;`data.archived_upto` 为已归档最大 id(随删除同 txn 持久化 `meta:archived_upto`,重启不归零)。
  - `page_size` 缺省与非法值的收敛(缺省 → 1)**沿用既有行为**,本设计不改动(C5 纯加法)。
- 分页语义(修正,避免与归档叠加出错):
  - `before_id` 修正:`Seek` 后判断命中的 key 是否等于目标,不等则从该 key 继续(不再无条件 `Next()`),消除"游标处消息被归档即漏 1 条";
  - **扫描上限**命中时(默认 `page_size × 10` 个 key 内命中不足一页):返回已命中项并置 `has_more=true`,**允许返回少于 `page_size` 条**;客户端凭 `next_id` 继续翻页,直到 `has_more=false`。`next_id` 的精确语义(与 P5 实现一致):
    - **非空页**:`next_id` = 本页**最后一个返回项**的 id(扫描上限截断时,未扫描的 key 其 id 都小于该边界,故不会漏数据);
    - **空页**(扫描窗内的 key 全部被过滤掉):回退 `next_id` = 本次**最后扫描到的 key**(`lastScanned`),使客户端能跳过整段无命中区继续翻页;
    - 另外,**满页且再命中一条**时同样置 `has_more=true` 且 `next_id` = 本页最后一个返回项的 id。
- 归档边界暴露:响应新增 `archived_upto`(该 token 已归档的最大 id,纯加法),使客户端可感知"历史短于 24h 的空洞",避免静默漏数据;该值**随删除同 txn 持久化到 `meta:archived_upto`**,并在 `loadCount` 恢复(否则重启后归零)。

## 7. 配置项汇总

| 配置(YAML) | 环境变量 | 默认 | 说明 |
|---|---|---|---|
| `mqtt.acl.publish_allow` | `MQTT_ACL_PUBLISH_ALLOW` | 由 `mqtt.topic` 派生 + `$notice` | 允许发布命名空间(字面前缀) |
| `mqtt.acl.subscribe_allow` | `MQTT_ACL_SUBSCRIBE_ALLOW` | 同上 | 允许订阅/读命名空间 |
| `mqtt.acl.deny` | `MQTT_ACL_DENY` | `["$SYS"]` | 显式拒绝(大小写不敏感) |
| `mqtt.acl.enforce` | `MQTT_ACL_ENFORCE` | `false` | true=拦截 |
| `rate_limit.credential_max_failures` | `RATE_LIMIT_CREDENTIAL_MAX_FAILURES` | `20`(原 0) | **需同步 config.yaml** |
| `rate_limit.trust_proxy.enabled` | `RATE_LIMIT_TRUST_PROXY_ENABLED` | `false` | 受信代理判定 |
| `rate_limit.trust_proxy.cidrs` | `RATE_LIMIT_TRUST_PROXY_CIDRS` | `[]` | 受信代理 CIDR |
| `auth.allow_query_token` | `AUTH_ALLOW_QUERY_TOKEN` | `true` | 是否允许 `?token=` |
| `storage.message_max_per_token` | `STORAGE_MESSAGE_MAX_PER_TOKEN` | `10000` | 0=不限 |
| `storage.archive_enabled` | `STORAGE_ARCHIVE_ENABLED` | `true` | 超限归档开关 |
| `observability.metrics_enabled` | `OBSERVABILITY_METRICS_ENABLED` | `true` | false=不注册路由(404) |
| `observability.metrics_require_token` | `OBSERVABILITY_METRICS_REQUIRE_TOKEN` | `true` | `/metrics` 鉴权 |

- **不提供** `log.audit_file`(见 S8)。
- 硬编码不可配:归档批大小 1000、`/messages` 扫描倍数 ×10(如需可后续开放)。
- 列表型 env:逗号分隔,`TrimSpace` 并丢弃空项;仅带 `env` tag 的新字段生效(现有 `image/media.allowed_extensions` 无 tag,不受影响);因 `applyEnvToStruct` 跳过空值,**无法用 env 把列表置空**;条目内含逗号无法表达。

## 8. 迁移与兼容

- **向后兼容**:新项均有默认值,旧 `config.yaml` 可启动;但 **S3 默认变更需同步修改 `server/config.yaml`**,否则被配置文件覆盖。
- **默认行为变更(完整清单)**:
  - ⚠️ 归档默认开启——每 token 超 `10000` 条后最旧消息转归档、不再出现在 `/messages`(响应中 `archived_upto` 可感知边界);关闭方式 `0` 或 `archive_enabled:false`;
  - 凭证限流阈值 20(需 `config.yaml` 同步;可设 0 关闭);
  - **全局限流在仓库 `config.yaml` 下本就开启(60/min)**,本设计不改该值;
  - ACL 仅观察、XFF 开关默认关、`?token=` 仍允许 → 无行为变更。
- **数据兼容**:归档不改 `id`/`seq`;回滚旧版可运行,但旧版 `loadCount` 无重算逻辑,若 count 未落盘会 Total 虚高 → **回滚前建议先触发一次 count 落盘**(归档删除与 `meta:count` 同 txn 已缓解)。
- **客户端兼容**:零改动;探活 `$notice/ping` 在允许集内;`enforce=true` 时用户自定义订阅主题(CLI `--topic`、Android/Web 设置)需纳入允许集,故 enforce 前应以 observe 指标收敛白名单。
- **残余风险(本期不修)**:LWT 绕过(R5)、`?token=` 关闭不缓解签名密钥泄露(R6)、归档占满共享卷(R7)、webhook 主题在 inline 绕过下的授权语义(见 S1,已改为在 `Broker.Publish` 校验)。

## 9. 测试策略与验收标准

### 测试

- **单元**:ACL 匹配(发布/订阅/读 × 字面前缀 × `$share` × 大小写混合 `$SYS/$SHARE` × 非法条目);provider 数不变式;`RealIPResolver`(XFF 含端口/IPv6 方括号/空段/非 IP 段/多级全受信/`RemoteAddr` 无端口/仅 `X-Real-IP`);`RetryAfterSeconds`(多维取最大、取整、上下限);凭证 key password 优先;归档原子性与幂等(写成功才删、`.tmp` 清理、重复批跳过);`before_id` 越界与"分页间隙归档";`since/until/topic` 边界与 400 分支;审计脱敏与事件唯一记录;env 切片解析(空串/多余逗号/非法项)。
- **集成**:真连 broker 验证 ACL 观察日志、探活 `$notice/ping` 不受影响、投递期 read 违规不刷屏;归档后分页正确。
- **回归**:`go test ./...`、`go test -race ./...`、`go vet`、`staticcheck`、Docker 构建(依赖 `web-build`);web 单测 62(注:`.gitlab-ci.yml` 注释仍写 61,需同步)+ 浏览器 E2E(现状**不进 CI**,本地手动跑)。

### 验收标准

1. 默认配置(含仓库 `config.yaml`)下,除归档外现网行为零变化(ACL 只告警、**XFF 仍按旧行为采信(见 §11 R9)**、query token 可用;全局限流保持 `config.yaml` 既有值)。
2. 超限生成 `.jsonl.gz` 归档且 `/messages` 不再返回该批;归档失败/崩溃重启时消息不丢且不重复归档。
3. 凭证限流可验证:将 `max_failures` 配为 >20 后,同一错误凭证连错 20 次,第 21 次返回 429 且带 `Retry-After`(秒,取多维剩余最大值)。
4. `trust_proxy.enabled=true` + 有效 CIDR 后,伪造 XFF 不再改变限流主体;关闭开关后与改造前 `GetClientIP` 行为逐例一致(注:「逐例一致」同时意味着默认 `false` 下 XFF 仍可被伪造,见 §11 R9)。
5. `/metrics` 需 token;指标集合(含 `archive_failures`)与 runtime/process 指标齐全;`metrics_enabled=false` 时 404。
6. `/messages?since&until&topic` 子集正确、与 `before_id` 正确组合、扫描上限触发时 `has_more/next_id` 可续翻;响应含 `archived_upto`。
7. CI 门禁(vet/-race/staticcheck/docker build)全部通过(docker job 依赖 `web-build`)。
8. **审计事件字段**不含明文 token 与消息正文(不含 `main.go` 启动横幅的自动生成 token)。

## 10. 分期与依赖

| 阶段 | 内容 | 依赖 |
|---|---|---|
| P1 安全 | S2 → S3 → S4 → S1(观察) + `go vet` 进 CI | config 字段 + middleware + audit 包骨架 |
| P2 存储 | S5 归档 | `store.Save` 接入 + count/单飞/生命周期 + archive 配置传递 |
| P3 可观测/审计/CI | S7 → S8 → S6 | middleware + AuthHook 计数点 + `web-build` 产物 |
| P4 API | S9 | store 查询层 + `before_id` 修正 |

## 11. 风险登记

| 编号 | 风险 | 应对 |
|---|---|---|
| R1 | ACL 或语义导致强制失效 | 已解决:决策保留在 `AuthHook` 唯一 provider,委托匹配器 |
| R2 | CI 拉取 staticcheck 模块受限 | 固定版本 + `GOPROXY` 变量 |
| R3 | 归档瞬时内存 | 按批流式 gzip |
| R4 | `/messages` 扫描上限语义 | 已定义:允许部分页 + `next_id` 续翻 |
| R5 | **LWT 绕过 ACL**(Will 可投任意主题/retain) | `enforce=true` 前必须补 `OnWill` 或 CONNECT 期 WillTopic 校验 |
| R6 | 关闭 `?token=` 不缓解签名密钥=token 的泄露 | 需独立签名密钥(另立项) |
| R7 | 归档占满与 MQTT 持久化共享的卷 | `archive_failures_total` + 容量告警 + 运维清理文档 |
| R8 | MQTT(含 WS 反代)限流按 `cl.Net.Remote` 聚合 | 文档说明;需要时另立项 |
| R9 | **默认 `trust_proxy.enabled=false` 下 `X-Forwarded-For` 仍被无条件采信**(伪造 XFF 可绕过按 IP 限流、可伪造审计 ip) | 已确认:代码与验收 4「逐例一致」相符,但验收 1 原「XFF 未启用」表述不成立。**本期只修文档、不改代码**(保留 C1 随迁友好);生产部署必须 `enabled=true` + 有效 `cidrs`,或由入口剥离 XFF |

## 12. 结论性核实(原"未决"项)

1. `allow_query_token` 以 request context 实现,**`ExtractToken`/`ValidateToken` 签名不变**,既有三个测试文件无需同步(原第 2 版表述作废);仓库测试中**无** `AuthHook.OnACLCheck` 断言。
2. **已核实**各端默认主题:内核订阅 `notice/#`、发布 `notice`/`notice/<x>`/`notice/reply`/`$notice/ping`;Web 默认 `notice/#`、发布 `notice`;CLI/Android 订阅主题用户可配。默认允许集覆盖内置用法;用户自定义主题需在 `enforce=true` 前用 observe 指标收敛。
3. `Retry-After` 已定死:单位秒,取 IP/凭证/全局三维剩余封禁时间最大值,向上取整,下限 1s,上限 `block_time`。

## 13. 修订记录(第 2 版)

针对两轮独立评审(评审员 A:S1–S4 与关键事实;评审员 B:S5–S9 与横向一致性)的修订:

- **ACL 设计改为 C6**:保留 `AuthHook` 唯一 provider 并委托匹配器,消除 fail-closed 风险;补 provider 数不变式、`$share`、条目规范化、大小写、read/write 方向、默认允许集由 `mqtt.topic` 派生、webhook 主题在 `Broker.Publish` 校验。
- **修正事实错误**:§1 S1 `$SYS` 发布已被 mochi 前置拒绝;§3 补 LWT 旁路、三个 ACL 调用点、`OnConnectAuthenticate` 或语义、`setFieldValue` 行号(266-304)。
- **S3 与 config.yaml 对齐**:纳入 `server/config.yaml`/README/注释同步;凭证 key 改 password 优先;验收 3 改为可执行形式。
- **Retry-After 落地方式修正**:包装 ResponseWriter 在 `WriteHeader(429)` 拦截点写头,注入 credential 提取函数,多维取最大。
- **S2 补边界**:禁用时委托现有 `GetClientIP`、`X-Real-IP` 处理、取值校验、空 CIDR 告警。
- **S4 补影响面**:同时改 `ValidateToken`、每请求告警一次、签名密钥残余风险 R6。
- **S5 重大加固**:per-token 归档目录、`O_EXCL`、tmp+rename+目录 fsync、删除与 `meta:count` 同 txn、崩溃幂等查重、单 worker+context+join、count 重算与持锁、失败计数、磁盘风险 R7。
- **S9 语义写死**:入库时间为基准、时间格式与歧义拒绝、`before_id` 越界修正、扫描上限与 `has_more` 规则、`archived_upto` 边界暴露。
- **S7/S8**:指标口径与命名修正(`channel`/`direction`/`route`=`r.Pattern`/`other`)、registry 注入、`metrics_enabled=false` 语义;审计下沉独立包、事件枚举、HMAC+pepper、移除 `log.audit_file`、限定验收 #8 范围。
- **S6**:Docker job 依赖 `web-build`/context/runner 前置;staticcheck 固定版本与 `GOPROXY`;`go vet` 提前到 P1。
- **§5.2 补齐接入点**;修正 S7 证据行号、CI 注释 61/62 不一致、批次/扫描倍数硬编码说明。

### 修订记录(第 3 版:实现完成后的 e2e 实测)

- **新增 R9**:实现完成后,以真实二进制 + 真实监听端口 + 真实 badger + 真实 MQTT 客户端(python paho),按 4 相位开关交叉跑了 220 条 e2e 断言(未使用 `httptest` 桩),确认 `trust_proxy.enabled=false` 时 `X-Forwarded-For` 仍被无条件采信:伪造 XFF 即切换限流桶、真实对端封禁不生效、审计 `ip` 写入伪造值。
- **代码与验收 4 一致**:`enabled=false` 委托旧 `GetClientIP` 正是验收 4 要求的「逐例一致」;但验收 1 原写「XFF 未启用」不成立,已改为「仍按旧行为采信(见 R9)」。
- **文档口径修正**:`server/config.yaml` 与 `server/README.md` 原注释称「否则一律按 socket 对端 IP 限流」,与实测不符;已改为明示默认不安全,并要求生产显式开启 `trust_proxy` 或由入口剥离 XFF。
- **本期不改代码**:保留 C1(随迁友好)语义,仅修文档;是否把「禁用时也不采信 XFF」作为行为变更,留待独立决策。
- **e2e 顺带关闭的疑点**:指标 `route` 标签确实取自 `r.Pattern` 且已填充(如 `route="/messages"`);`audit.pepper` 32 字节 / `0600` / 跨重启稳定;ACL 观察模式的读违规计数含「投递期读检查」,同一越权订阅可能计 2 次。
- **e2e 发现的操作性提示**:文件日志为 `bufio` 缓冲 + 5s 定时刷盘,日志采集 / `tail -f` 存在秒级滞后,断言需等待刷盘。
