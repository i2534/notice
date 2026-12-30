# notice-server 资源统一出入口与存储治理设计(R1–R9)

- 日期:2026-09-16
- 状态:待评审(**第 2 版:已吸收两轮独立评审 A/B 的全部 Critical 与 Important**)
- 关联:`server/README.md`、`docs/superpowers/specs/2026-09-13-server-hardening-design.md`(S4/S5 的后续)、`docs/superpowers/specs/2026-09-01-notice-ntp-ffi-internal-design.md`(第 66 行)
- 代码基线:`master @ 9ab085c`

## 1. 背景

`server/` 现在有**两套几乎平行的资源管线**:图片(`handlers/image.go`,401 行)与多媒体(`handlers/media.go`,346 行),各自实现随机文件名、HMAC 签名 URL、过期校验、扩展名白名单、大小限制、mtime 清理循环、独立配置段与独立目录。资源以裸文件形式堆在两个目录里,与消息历史(Badger per-token 库 + `store/archive.go` 归档)**完全脱钩**:服务端只在 content 里塞了一段签名 URL,并不知道谁引用了哪份资源。

| 编号 | 问题 | 证据 |
|---|---|---|
| R1 | 资源管线双份实现,重复度高、新增类型困难 | `handlers/image.go`、`handlers/media.go` 逐段对应 |
| R2 | 存储无界:无总量/单 token 配额,无去重 | 两处 `RunXxxCleanup` 只按 mtime 删;且 `config.yaml:181,210` 的 `url_expiry_seconds=604800` 与 `config.go:208,217` 的 `86400` 不一致 |
| R3 | 资源与消息生命周期脱钩 | content 内嵌 URL,服务端不登记引用;`store/archive.go` 删消息不影响资源 |
| R4 | 清理口径粗:mtime 一刀切,不看是否仍被引用 | `image.go:336,375`、`media.go:281,320` |
| R5 | 存储后端不可替换 | `image.go:324`(`os.Create`)、`image.go:196`/`media.go:163`(`http.ServeFile`),无抽象层 |
| R6 | 签名密钥由 AUTH_TOKEN 派生 | `image.go:89-91`(key 派生)、`image.go:142,202`、`media.go:74-76,109` → **轮换 token 会让所有未过期 URL 立即失效** |
| R7 | 两套签名 URL 参数形状 | `image.go:121`、`media.go:90` 均为 `?n=&e=&s=` 但路径不同 |
| R8 | 归档自洽性无定义 | 归档永久保留 + 资源会被回收 ⇒ 归档里的 URL 可能失效;现状无定论 |
| R9 | 前端音频识别依赖"路径末尾扩展名" | `server/web/src/lib/utils.js:30` 正则以 `$` 锚定 |

## 2. 目标与非目标

### 目标

1. **统一出入口**:单一上传、单一读取端点,删除两套重复管线;
2. **资源生命周期**:内容寻址去重、消息引用登记、租约/宽限期驱动的回收;
3. **占用有界**:全局与单 token 配额,水位可观测(指标,不只是日志);
4. **后端可替换**:定义明确的 `Store` 接口契约(方法集/错误语义/ReadSeeker 边界),本期只实现本地磁盘,并以"替换为内存后端后同一组单测通过"验收;
5. **签名密钥可独立轮换**,不再与 AUTH_TOKEN 强耦合;
6. **历史消息的资源 URL 保持可用**(读出口重签,见 §9.7)。

### 非目标(明确排除)

- 多租户 / 多 token(单 `AUTH_TOKEN` 现状不变);
- 对象存储(OBS/S3)适配实现与冷热分层;
- 归档包内嵌资源(`archive_bundle`);
- 客户端换签接口 `POST /api/res/<id>/sign`;
- 运维清单端点 `GET /api/res`;
- `deadline:<day>:<id>` 二级时间索引;
- 旧资源目录(`images/`、`media/`)的迁移工具;
- **MQTT 报文格式与 `core/` 协议的任何改动**。

## 3. 已验证的关键事实(设计前提)

1. **渲染路径发不了认证头**:`MessageDetail.svelte:47` 用 `{@html renderMarkdown(msg.content)}`,图片/音频落成 `<img>`/`<audio>`;`README.md:366` 明示"无需在请求头带 Token"。这是签名 URL 存在的根因。
2. **前端音频识别靠三件事**:路径含 `/api/media`、**路径末尾**扩展名(正则 `$` 锚定)、query `n=` 带音频扩展名(`utils.js:29,30,35-39`)。
3. **事实单租户**:所有端点比对同一个 `cfg.Auth.Token`(`api.go:43,108`),而消息库按 `tokenHash` 分层(`store.go:66-69`)。
4. **Badger 实例数**:per-token 消息库**每个 token 一个**(`store.go:108`),MQTT 持久化一个(`broker.go:158`,由 mochi `storage/badger` hook 持有)。**单 token 部署下共 2 个**,每多一个 token 再 +1。共用 `badgeropts.Params`(默认 12/24/2,clamp 4–128 / 8–512 / 2–8;`badgeropts.go:12-17,37-46`)。
5. **Badger v4 允许并发读写事务**:`DB.Update` 不持有全局写锁(`txn.go:813-825`),提交期检查读键是否被改,冲突返回 `ErrConflict`("Transaction Conflict. Please retry",`errors.go:41-43`)且**不会自动重试**。⇒ 事务内 `Get→改→Set` 是原子的,但**必须处理 `ErrConflict` 重试**;否则会出现静默丢失更新。
6. **两张登记表必须同步**:`audit/http.go:13-20,67-73` 的 `httpEventByRoute` 决定审计事件;`observability/http.go:63-69` 取 `r.Pattern` 作 metrics 路由标签,未匹配归 `other`。
7. **指标注册一次性**:`SetArchiveSources` 用 `MustRegister`,重复注册 panic(`metrics.go:98-110`);`main.go:116-117` 仅一处调用;命名前缀 `notice_`。
8. **归档范式已落地**:`store/archive.go:25-116,148-160` 已有 tmp + fsync + Link + 父目录 fsync、范围查重、`atomic.Bool` 单飞、单 worker、`Close` 内 `wg.Wait()`。
9. **归档批自带 content**:`archive.go:175-208` 先把整批 `Message`(含 `Content`)读进 `batch` 并落盘,之后才在同一 txn 删除。
10. **env 覆盖走反射 tag**:支持 string/int/uint/bool/float 与 **`[]string`**(逗号分隔、`TrimSpace`、丢弃空项;`config.go:344-356`),**仅 map 无分支**;解析失败只 `fmt.Printf` 警告后忽略(`config.go:305-308`),不致命。
11. **签署链条单一**:`broker.go:593`(裸 payload)与 `:601`(结构化消息)是仅有的两个 `Save` 分支,webhook 经 `webhook.go:243` 的 `broker.Publish` 汇聚于此;两处用同一个 `h.token`。
12. **影响面有限**:前端上传只有 `lib/api.js:101` 一处;CLI 只用 `/webhook`(`client/cli/src/send.rs:52`);Android 媒体上传未实现(入口隐藏)。

## 4. 设计约束

- **C1 硬切一次到位**:不保留旧端点别名、不做旧数据迁移、不读旧目录;上线步骤见 §12.1(前端产物经 `//go:embed web/dist/*` 绑进二进制,必须与 server 同批发布)。
- **C2 不降级安全**:白名单是唯一入口;`Content-Type` 只信索引;签名强度与现状一致(key 16B / MAC 16B);补 `nosniff`。**唯一豁免**为 §6.5 的 `Cache-Control: public`(共享缓存放宽),该取舍已由用户决议并接受。
- **C3 数据不丢**:blob 落盘且父目录 fsync 成功后才写索引;索引写失败只会留下孤儿 blob。对账的删除动作必须有守卫(§8.5),不允许"缺失即全删"。
- **C4 失效方向安全**:任何失败都倾向"保留资源"而非删除。**无引用资源的兜底租约不得短于签名访问窗口**(启动时强制校验,§9.3),因此"引用登记失败"的最坏后果只是资源多留一整个窗口,而不是 URL 承诺期内裂图。
- **C5 风格一致**:JSON 信封、`/api/` 前缀、项目既有 URL 与端点方言、审计与指标两张登记表同步。
- **C6 可观测**:配额水位是**指标**而非只有日志;引用边数、无引用资源数、GC/对账耗时都有指标;三库内存预算进启动日志。
- **C7 复用既有范式**:原子写、单飞 worker、context 收敛照搬 `store/archive.go`;**判定与变更放进同一事务**这一条同样照搬。

## 5. 架构与改动落点

### 5.1 新增

| 文件 | 职责 |
|---|---|
| `server/resource/store.go` | `Store` 接口契约(§5.1.1)+ 本地实现 |
| `server/resource/index.go` | Badger 索引:元数据、引用边、stat 计数、`updateWithRetry` |
| `server/resource/sign.go` | 签发/验签、URL 组装与解析(含 `.<ext>` 尾缀) |
| `server/resource/parse.go` | `ExtractIDs` / `RewriteURLs`(共用解析器) |
| `server/resource/lifecycle.go` | 访问窗口、租约、GC + 对账(同一 worker)、配额判定 |
| `server/handlers/resource.go` | `POST /api/res` 与 `GET /api/res/...` 的 HTTP 适配;迁入 `requestScheme` |
| `server/resource/*_test.go`、`server/handlers/resource_test.go`、`server/config/resource_config_test.go` | 单测与集成测试 |

#### 5.1.1 `Store` 接口契约

```go
// Store 是资源二进制后端。本地实现与内存实现必须通过同一组单测。
type Store interface {
    // Put 从 r 流式写入:内部边写临时文件边算 sha256,返回内容寻址 id 与字节数。
    // 目标 id 已存在时不重写、返回 dedup=true。失败不得留下半成品(临时文件由实现自行清理)。
    Put(ctx context.Context, r io.Reader) (id string, size int64, dedup bool, err error)
    // Open 返回可 Seek 的读取器与元信息;http.ServeContent 需要 io.ReadSeeker 与 ModTime。
    // 远端后端(如将来的 OBS)必须自行提供可 Seek 视图(本地缓存或临时文件),否则不满足本接口。
    Open(ctx context.Context, id string) (rc io.ReadSeekCloser, info BlobInfo, err error)
    // Delete 删除 blob;不存在返回 nil。
    Delete(ctx context.Context, id string) error
    // List 枚举全部 blob,供对账使用。
    List(ctx context.Context, fn func(id string, size int64, modTime time.Time) error) error
}

type BlobInfo struct {
    Size    int64
    ModTime time.Time
}
```

错误约定:不存在 → 哨兵 `ErrBlobNotFound`;其余错误包装后返回。**路径由 id 派生**(`blobs/<id[:2]>/<id>`),接口不接受任何外部路径参数。

### 5.2 修改

| 文件 | 改动 |
|---|---|
| `server/main.go` | 注册两个新路由;移除两个 cleanup goroutine 与 stop channel;注入资源索引/GC 生命周期与 `SetResourceSources`;启动日志打三库内存预算与租约校验结果 |
| `server/config/config.go` | 删 `ImageConfig`/`MediaConfig`,新增 `ResourceConfig` 与默认值 |
| `server/config.yaml` | 删 `image:`/`media:`,新增 `resource:` |
| `server/broker/broker.go` | `Save` 成功后登记强引用(两条分支共用一处),含重试与失败计数 |
| `server/store/archive.go` | 注入弱引用转换回调,顺序钉在删消息之前 |
| `server/audit/http.go` | 路由表删两条 upload、新增 `/api/res`(**不加 `/api/res/`**) |
| `server/observability/metrics.go` | 新增 `SetResourceSources(...)` 与资源指标(与 `SetArchiveSources` 同模式) |
| `server/web/src/lib/api.js` | 上传改打 `/api/res` |
| `server/web/src/lib/utils.js` | `isAudioUrl` 保留"路径末尾扩展名"规则(新 URL 的扩展名在最后,正则 `$` 锚定已能命中);**不加 `/api/res` 前缀规则**,否则图片资源会被判成音频 |
| `server/web/src/lib/utils.test.ts` | 更新写死 `/api/media` 的 4 条断言(:297-310);**漏改会让 CI 的 web-test 红** |
| `server/web/README.md` | 端点与配置链路说明 |
| `server/README.md` | 功能特性、目录树、环境变量表、API 端点章节(290 起,四个端点小节在 339/364/368/374,至 438) |
| `server/handlers/resource.go` | 迁入 `requestScheme`(`image.go:95` 定义、`media.go:269` 使用),两个旧文件删除后仍被资源读取需要 |
| `docs/superpowers/specs/2026-09-01-notice-ntp-ffi-internal-design.md` | 第 66 行(位于 §4.1 notice-protocol)的旧端点点名更新 |
| `docs/superpowers/specs/2026-09-13-server-hardening-design.md` | §2 非目标与 §6.4 影响面加一条指向本设计的注记;§3 第 8 条 env 事实错误一并修正(§3.10) |

### 5.3 删除

`server/handlers/image.go`、`server/handlers/media.go`、`server/handlers/image_test.go`(用例**迁移**,不丢覆盖)、`ImageConfig`/`MediaConfig` 与 **11 个**环境变量(`IMAGE_*` 6 个 + `MEDIA_*` 5 个)、两个 mtime 清理循环。

## 6. 对外契约

### 6.1 URL 形状与路由模式

```
POST /api/res                                   # 上传(ServeMux 模式 "/api/res")
GET  /api/res/<id>/<exp>/<sig>.<ext>            # 读取(ServeMux 模式 "/api/res/")
     └ 22 ┘  └ 6 ┘ └ 22 ┘ └ 扩展名必须在最后
总长 65 字符(以 4 字符扩展名为例;.jpeg 这类 5 字符扩展名为 66)
```

| 段 | 编码 | 长度 |
|---|---|---|
| `id` | `base64url_raw(sha256(blob)[0:16])` | 22 |
| `exp` | `base64url_raw(uint32_be(access_expires_at))` | 6 |
| `sig` | `base64url_raw(hmac_sha256(key, payload)[0:16])` | 22 |
| `ext` | 白名单扩展名(含点),**必须在路径最后** | 2–5 |

- **两个 ServeMux 模式必须分开注册**(上传 `/api/res`、读取 `/api/res/`)。这既是路由正确性要求,也是 §6.6"读取不写审计"的实现前提:`r.Pattern` 是审计与 metrics 标签的来源,若两者共用 `/api/res`,GET 会一并被审计。
- `exp` 取 4 字节 `uint32`;**签发时若 `access_expires_at > math.MaxUint32` 直接拒绝签发并打 ERROR**(fail-closed),不做静默回绕。
- 扩展名放最后是硬要求:`utils.js:30` 的正则锚定 `$`。`base64url` 字母表不含 `.`,故按最后一个 `.` 切分无歧义。
- `<ext>` **不参与签名**,仅作客户端提示;服务端以索引里的 `ext`/`mime` 为准,不一致即 404。

### 6.2 上传

```
POST /api/res
Authorization: Bearer <token>        # 或 X-Auth-Token / ?token=(受 auth.allow_query_token 控制)
Content-Type: multipart/form-data
  file=<二进制>                       # 可重复;单文件也走同一形状;文件数 ≤ resource.max_files_per_request
可选:?kind=image|audio                # 仅用于 .webm / .ogg 这类容器的归属消歧
```

流程(**两阶段:先全量校验,再落盘**):

1. `authLimiter.IsBlocked(ip, attemptedToken)` → **429**;
2. 认证失败 → **401** + `RecordFailure`;成功 → `RecordSuccess`;
3. 方法非 POST → **405**;缺 `file` 字段 → **400**;文件数 > `max_files_per_request` → **400**;
4. `http.MaxBytesReader(w, r.Body, resource.max_upload_total_bytes)` → `ParseMultipartForm`;超限 **413**,格式错 **400**;
5. **阶段一(全部只读)**:逐个文件取扩展名 → `allowed_kinds` 表定 `kind`;任一扩展名不在白名单 → **400**,该请求**不落任何盘**;
6. **阶段二(逐个落盘)**:`Store.Put`(内部算 sha256,命中既有 id 则 `dedup=true` 不重写)→ 索引事务(`res:` + `stat:` 递增,**配额判定在同一事务内**,见 §9.6);
7. 签发 URL 并按 §6.2 响应。

**部分失败语义**:阶段一不会写盘。阶段二第 k 个文件失败 → **500**,响应不返回任何 URL;已落盘的前 k-1 个 blob 成为无引用资源,由 §9.3 的兜底租约 + GC 回收(它们不计入任何消息引用),**不提供"部分成功"响应**。

响应(**200**,保持 `{"success":…}` 信封):

```json
{"success":true,"resources":[
  {"id":"9kQm2XvT4pR7sLbN3wYd6A",
   "url":"https://host/api/res/9kQm2XvT4pR7sLbN3wYd6A/Bq8fR2w/5tYh8KpQ2mZx4VnB7cLd9F.m4a",
   "size":12345,"mime":"audio/mp4","kind":"audio",
   "dedup":true,"expires_at":1760000000}
]}
```

- **统一为数组**,不再有 `image_urls` / `media_url` 两种形状;
- `expires_at` 用**十进制**单列(exp 在 URL 里是 base64,客户端不该被迫解码);**它只承诺 URL 有效期,不承诺资源存活**(§9.3);
- `dedup:true` 表示命中已有 blob;
- URL 的 host 由 `requestScheme(r) + r.Host` 推导(`X-Forwarded-Proto`,现状口径不变)。

### 6.3 读取

校验顺序(先做无 IO 的便宜活,再落库):

0. `resource.enabled=false` → **404**;非 GET/HEAD → **405**;
1. 切分三段与扩展名:`id` 必须匹配 `^[A-Za-z0-9_-]{22}$`,`exp` 必须是 6 字符合法 base64url 且**严格解码**,`sig` 必须严格解码为 16 字节;否则 **400**;
2. `exp < now` → **403**;
3. HMAC 比对(current 或 previous 密钥),`hmac.Equal` → 否则 **403**;
4. 查索引:无此 id → **404**;扩展名与索引 `ext` 不一致 → **404**;
5. **blob 路径一律由 `id` 派生(`blobs/<id[:2]>/<id>`),绝不取索引或请求里的路径值**;
6. 索引有而 blob 缺失 → **404** + 对账告警指标;
7. `http.ServeContent` 输出(用 `Store.Open` 返回的 `ReadSeekCloser` + `BlobInfo.ModTime`,Range/304 由它处理)。

### 6.4 错误码

| 状态 | 场景 |
|---|---|
| 400 | 路径段语法非法、multipart 格式错、缺 `file`、文件数超限、扩展名不在白名单 |
| 401 | 上传认证失败 |
| 403 | 签名不匹配或访问窗口已过 |
| 404 | 索引无此资源;扩展名不符;索引有而 blob 缺 |
| 405 | 上传非 POST / 读取非 GET·HEAD |
| 413 | 单文件超 kind 上限,或单请求合计超限 |
| 429 | `authLimiter` 拦截 |
| 500 | 落盘或索引写失败 |
| 507 | 配额超限(`{"success":false,"message":"资源配额已满","used":N,"quota":M}`) |

不引入 415(媒体类型不合法统一 400)。上传失败带 JSON 信封;**读取失败保持空 body + 纯状态码**(与现状 `/api/image` 一致)。

### 6.5 缓存与安全头

| 头 | 值 |
|---|---|
| `Content-Type` | 索引里的 mime(**来源写死**:扩展名 → 白名单映射表,禁止嗅探,禁止采信客户端 `Content-Type`) |
| `ETag` | `"<id>"` |
| `Last-Modified` | 索引 `created_at` |
| `Accept-Ranges` | `bytes` |
| `Cache-Control` | `public, max-age=<resource.cache_max_age_seconds>`(默认 3600) |
| `X-Content-Type-Options` | `nosniff`(**现状缺失,本设计补**) |

**这是 C2 的唯一豁免**(§4):`public` + 不按访问窗口裁剪 max-age 意味着**共享缓存可在 URL 过期后继续命中**,签名限时只在源站生效。用户已决议接受(优先级:防止服务资源被滥用 > 缓存语义纯度)。

`HEAD` 允许(由 `ServeContent` 免费支持)。

### 6.6 明确不做(端点层面)

- 无 `DELETE /api/res/<id>`:会绕过引用计数;运维应急路径见 §12.2;
- 无 `GET /api/res` 清单端点:盘点与水位由 `/metrics` 承担;
- 无"Bearer 直读"旁路;
- **读取不写审计**:依赖 §6.1 的两个独立 ServeMux 模式(审计表只登记 `/api/res`),否则每次取图都会写一条审计;
- **读取不加服务层限速**:滥用面已由"限时 + 白名单"压住;可见性由 `notice_http_requests_total{route="/api/res/",status=~"403|404"}` 兜住。

## 7. 签名算法

**签发**

```go
key  := signSecret                                  // resource.sign_secret,留空则 sha256(authToken)[:16]
sum  := sha256.Sum256(blob)
id   := base64RawURL(sum[:16])                      // 22 字符(先落变量,不可对返回值切片)
var expBuf [4]byte
binary.BigEndian.PutUint32(expBuf[:], uint32(accessExpiresAt))   // 越界已在签发前拒绝
exp  := base64RawURL(expBuf[:])                     // 6 字符
payload := "v1:" + id + " " + exp                   // 签线上字符串本身,不做二次编码
sig  := base64RawURL(hmacSHA256(key, payload)[:16]) // 22 字符
```

要点:

- **payload 用线上那两个字符串**:杜绝同一逻辑值出现多种拼写;
- **`v1:` 前缀**留给以后换算法/换密钥,零 URL 成本;
- **`exp` 必须进 payload**,否则改大 `exp` 就等于永久有效;
- 解 `exp`/`sig` 必须用 `base64.RawURLEncoding.Strict()`,否则尾部冗余 bit 会让同一时间戳出现两种合法 URL,破坏"URL 稳定可缓存";
- 签名**不绑定** IP / UA / Method / Host:绑了就没法共享缓存、没法在浏览器里直接 `<img>`;
- `access_expires_at > math.MaxUint32` → 拒绝签发(fail-closed)。

**轮换**:`sign_secret` 与 `previous_sign_secret` 双密钥验证。不引入自动过期时钟;**由运维保证 previous 的保留时长 ≥ `resource.url_expiry_seconds`** 再清空,启动时若 previous 非空则打一条 WARN 提示该窗口。未配置 `sign_secret` 时回落 `SHA256(AUTH_TOKEN)[:16]`(与现状同源,此时轮换 AUTH_TOKEN 仍会让未过期 URL 失效——这是配置选择,不是设计缺陷)。

## 8. 存储与索引

### 8.1 目录布局

```
<storage.path>/<resource.folder>/            # folder 默认 "resources"
  ├── blobs/<id 前 2 位>/<id>                # 内容寻址,不带扩展名
  ├── tmp/<rand>.tmp                         # 上传暂存(唯一名,同一文件系统,rename 原子)
  └── index/                                 # 独立 Badger 库
```

- 二级分片取 id 前 2 字符(base64url → 64 桶),避免单目录堆到几十万文件;
- **临时名必须唯一且必须在 `tmp/`**(`<rand>.tmp`):流式读到末尾才知道 id,不可能预先放进分片目录;固定名会让"同内容并发上传"或"崩溃残留"变成持续 500。`tmp/` 与 `blobs/` 同属一个文件系统,rename 原子;
- blob 名不带扩展名(内容寻址、不可变);目录 0755;**文件权限显式 0644**(现状 `os.Create` 是 0666 & umask);
- `resource.folder` 只接受相对子目录名,启动时校验(拒绝绝对路径与 `..`);
- **与 `storage.enabled` 解耦**(现状 image/media 落盘同样不看该开关),但该组合的后果见 §9.3。

### 8.2 索引库与内存预算

独立一个 Badger 实例:不能复用 per-token 消息库(资源全局),也不能复用 MQTT 库(broker 私有)。

现状单 token 部署下已有 2 个实例,共用 `badgeropts.Params`(12/24/2 是**上限口径**,不是常驻测量值)。第三个实例给**独立小档** 4/8/2(约上限 16MB),由 `resource.badger_*` 配置;启动日志把三库预算一起打出来。上线前需在目标机型实测常驻(§16 R4)。

量级:每条约 200–300B,10 万资源 ≈ 25MB 索引。

`resource.enabled=false` 时**不打开** Badger、端点 404、GC/对账不启动、`/messages` 重签跳过(§9.7)。

### 8.3 索引键设计与写入纪律

```
res:<id>                     → JSON 元数据
ref:<id>:<tok8>:<msgid>      → 空值(强引用边)
weak:<id>:<tok8>:<msgid>     → 空值(弱引用边)
stat:bytes                   → uint64 资源总占用
stat:count                   → uint64 资源数
stat:tok:<tok8>:bytes        → uint64 单 token 占用
```

元数据值(JSON):

```json
{"id":"9kQm…","sha256":"<64hex>","size":12345,"mime":"image/jpeg","ext":".jpg",
 "kind":"image","created_at":1760000000,"last_access_at":1760000000,
 "access_expires_at":1760000000,"gc_deadline":1760000000}
```

三个刻意取舍:

1. **值用 JSON**:单条 250B、可读、加字段零成本;
2. **不放 `refcount`/`weakcount` 字段**:引用强度由 `ref:`/`weak:` 边本身表达,需要时按前缀扫。这消灭"计数器与边不一致"整类 bug。
3. **`stat:` 计数器必须存在且必须会对账**:配额要在上传前判断;计数器会漂,由 §8.5 拉回真相。

**写入纪律(按 §3.5 的事实)**:

- 所有索引写入统一走 `updateWithRetry(ctx, fn)`,最多 7 次重试(共 8 次尝试),退避序列 10/20/40/80/160/200/200ms;`ErrConflict` 时重试,耗尽后返回错误并计数。**不得裸调 `db.Update` 做读改写**(3 次重试在 `-race` 下 8 并发同内容 Upsert 时实测会耗尽);
- 读改写(刷新 `last_access_at`、推进 `access_expires_at`、配额判定)一律在**同一个事务内**完成;
- **`gc_deadline` 语义**:值为"可回收时间点";受强引用保护时写入`now + 100 年`级别的哨兵值(而不是 0),避免"0 被误解析成'从未设置'";
- **dedup 上传不重置 `gc_deadline`**(只刷新 `last_access_at` + 推进访问窗口),否则反复重传就能给资源无限续命;
- **id 冲突**:命中同 id 但 `size`/`sha256` 不同是索引被污染的强信号,记指标并返回 500,不静默覆盖。

### 8.4 写入顺序与崩溃窗口

```
1. 写 tmp/<rand>.tmp(唯一名;边写边算 sha256)→ fsync → close
2. 以算出的 id 定名:目标已存在则删临时文件并返回 dedup;
   否则 rename 到 blobs/<id[:2]>/<id>(同一文件系统,原子)
3. 父目录 fsync
4. 索引单事务:res:<id> + stat:bytes/count/tok 递增 + 配额判定(§9.6)
   （dedup 命中则跳过 1–3,事务内仅刷新 last_access_at / 推进访问窗口）
```

| 崩在哪 | 磁盘状态 | 收敛 |
|---|---|---|
| tmp 写完前 | 残留 `tmp/<rand>.tmp` | 对账删除(mtime > 1h) |
| rename 后、索引前 | blob 在、`res:` 不在 | 对账按"未索引 blob"处理(**带 §8.5 守卫**) |
| 索引写完后 | 一致 | — |

**删除(GC)顺序**:在同一事务内**复核**三条回收条件后再删 `res:` + 所有边 + 修正 `stat:`(§9.4);随后删 blob;blob 删失败不影响正确性,交给对账。

### 8.5 对账

**与 GC 合并为同一个 worker 的同一轮扫描**(先 GC 判定,再用同一遍枚举做计数校正),间隔 `resource.gc_interval_seconds`(默认 1h);`blobs/` 目录的枚举(较贵)每 `resource.reconcile_interval_seconds`(默认 6h)做一次。若上一轮发生错误或漂移超阈值,下一轮自动退避到 24h 并打指标。

- 清理 `tmp/` 中 mtime > 1h 的残留(与 blobs 无关,先做,代价极低);
- 扫 `blobs/`:**未索引且 mtime > 1h** 的 blob 进入删除候选;
  - **删除守卫(必须实现)**:候选数与字节数占比超过 `resource.reconcile_orphan_ratio_limit`(默认 5%)、或索引里 `res:` 条目为 0,则**只报告不删除**并打 ERROR 指标;支持 `resource.reconcile_dry_run`(默认 false)只报告;
- 扫 `res:` 反向核对 blob 是否存在(`Index.PruneMissingBlobs`):blob 缺失 → 在同一事务内删 `res:` + 所有边 + 修正 `stat:`(含 per-token)+ `notice_resource_reconcile_missing_total`。**必须有与孤儿删除同款的守卫**:缺失数占比 > `reconcile_orphan_ratio_limit` 或索引为空时**只报告不删除**(防"blobs 目录未挂载/指错根"导致全量删索引),`DryRun` 下永不删。**缺失判定口径(必须)**:只有 `ErrBlobNotFound` 才算"缺失";其它读取错误(EACCES/EIO/ENOTDIR/EMFILE 等)一律**视为存在**(宁可留下),否则一次局部 I/O 抖动就会剪掉合法条目,并让 blob 变成"未索引孤儿"在后续轮次被真的删除。

**已知语义副作用(2026-09-16 裁决接受)**:小库(条目数 ≤20)只要有一条缺失,占比即 >5%,反向对账会一直只报告不修 —— 这是保守取向的必然结果;运维路径是先看 `notice_resource_reconcile_missing_total` 与 WARN 日志,确认不是挂载问题后手工处理(或临时调高 `reconcile_orphan_ratio_limit`);
- **计数校正**:用同一遍 `res:` 枚举求数量/总字节/分 token 字节,与 `stat:` 比对,不一致以真相为准回写 + `notice_resource_reconcile_drift_bytes`(定义为**本次校正的绝对差值**,非累计);
- 单轮耗时记入 `notice_resource_lifecycle_scan_duration_seconds`。

对账全程只读+修正(除守卫通过的孤儿删除),不阻塞上传。

### 8.6 ID 形状

**全局内容寻址**(sha256 前 128bit)。已比较并否决:**按 token 命名空间寻址**(当前单租户下白白少一层去重,将来合并要改 URL 形状)、**随机 ID + 内部 hash 索引**(不暴露指纹的内网收益有限,却换来双索引与更多一致性面)。完整 sha256(64hex)只存在索引里供对账,对外只露 22 字符前缀。

## 9. 生命周期

### 9.1 强引用登记

**位置**:`broker.go:593` 与 `:601` 两条 `Save` 分支(webhook 经 `webhook.go:243` 汇聚于此)。

**时机**:`Save` 成功、拿到 `msg.ID` 之后。

**动作**:`resource.ExtractIDs(content)` 抽出所有 `/api/res/<22>` → `updateWithRetry` 单事务写 `ref:<id>:<tok8>:<msgid>`。

五条口径:

1. **失败要重试、要计数**:登记内部重试 3 次(含 `ErrConflict`);仍失败则记 `notice_resource_ref_failures_total` 与 WARN,**不挡消息发布**;
2. **安全论证已换(§C-2)**:兜底租约 ≥ 访问窗口(§9.3),因此登记失败的最坏后果是"资源按 7 天租约自然回收",而**不是** URL 承诺期内裂图;
3. **只认 `/api/res/` 前缀**,content 里的外链一律不登记;
4. **区分"不存在"与"读失败"**:`ErrNotFound` → debug 后忽略(伪造 URL、已 GC 资源);其他错误 → WARN + 计数 + 重试,绝不静默吞;
5. **不建反向索引** `msg → ids`:归档解引用时重启解析器即可(batch 自带 content)。

解析器 `ExtractIDs` 与 §9.7 的 `RewriteURLs` **共用同一实现**,容忍相对/绝对 URL、`&amp;` 转义、Markdown/HTML 各种包裹方式。

**不做 message↔ref 自愈对账**(YAGNI):§9.3 已把"登记失败"的后果压到无害(资源多留一个窗口),为它引入跨 token 消息库全扫不划算。此项记入 §17 后续演进。

### 9.2 弱引用转换

跨两个库,无法单事务,顺序必须钉死:

```
① 归档文件原子落盘(gzip+JSONL,已有实现)
② 资源库事务:删 ref:<id>:<tok8>:<msgid>,写 weak:<id>:<tok8>:<msgid>
③ 消息库事务:删消息 + meta:count + meta:archived_upto(已有实现)
```

- **② 必须在 ③ 之前**;
- **② 失败 ⇒ 立即返回错误、绝不进入 ③**(消息保留);归档文件已原子落盘,下一轮重放幂等。若 ② 失败仍做 ③,消息被删而引用既无强也无弱,资源会被 GC 误删(C4 违例)。

`store` 包不反向依赖 `resource` 包:转换动作由 `main.go` 以**回调注入**(与 `broker.Config.AuthLimiter` 同风格),`archiveBatch` 在步骤 ② 调用。

弱引用到期时间不存边里:`res:<id>.gc_deadline` 在转换时**无条件覆盖**为 `归档时刻 + 宽限期`(不取 max)。**不能取 max**:受强引用保护时 `gc_deadline` 是 now+100 年哨兵,取 max 会让资源永久不可回收。同一资源被多条消息引用时,每条消息归档都会重写该值,取"最后一次归档 + 宽限期",语义更保守也更有界。

### 9.3 两个时钟(含 C-2 修复)

| 字段 | 含义 | 推进/设置时机 |
|---|---|---|
| `access_expires_at` | **签名窗口**,只管 URL 能不能用 | 上传签发、§9.7 重签时,剩余 < `access_window_advance_seconds`(默认 = `url_expiry_seconds`/2)才推进到 `now + url_expiry` |
| `gc_deadline` | **可回收时间点** | 见下 |

`gc_deadline` 三种取值:

- **无引用**(刚上传还没发消息):`created_at + orphan_lease_seconds`;
- **有强引用**:受保护哨兵(远期,不参与回收);
- **只有弱引用**:`归档时刻 + weak_ref_grace_seconds`(默认 90 天)。

**C-2 修复(强制不变式)**:

- 默认值 **`orphan_lease_seconds = url_expiry_seconds = 604800`**;
- **启动时校验 `orphan_lease_seconds >= url_expiry_seconds`**:不满足则**提升到 url_expiry 并打 WARN**。理由:客户端手里的 URL 与 `expires_at` 承诺的是签名窗口;"无引用资源的存活期短于该窗口"会让登记失败/被跳过(包括 `storage.enabled=false` 时不注册存储钩子、`broker.go` 跳过 `$` 主题、`Save` 失败)直接表现为 URL 未到期就 404;
- `expires_at` 的语义在 §6.2 与文档中写明:**它只承诺 URL 有效,不承诺资源存活**;资源可能因引用消失而被回收(但不会早于该窗口)。

**明确口径:成功 GET 不推进 `gc_deadline`**(成功 GET 只在窗口剩余不足时推进 `access_expires_at`),否则泄露的 URL 被反复刷就等于无限续命。访问只节流刷新 `last_access_at`(每资源每小时最多一次)。

**自然闭环**:消息超 10k 条触发归档 → 强引用转弱引用 → 90 天宽限 → 到点释放 → GC 回收。

### 9.4 GC(判定与删除同事务)

**触发**:周期 `gc_interval_seconds`(默认 1h);启动后立刻跑一轮;配额超限时同步触发一次(最多等 3s)。

**回收条件**(三条全满足):`ref:<id>:*` 前缀为空、`gc_deadline` 不是保护哨兵、`now > gc_deadline`。

**算法(按 C-1 修正)**:

1. 全扫 `res:` 与 `ref:` 枚举出候选 id(便宜的第一遍,可粗筛);
2. 对每个候选,**在 `updateWithRetry` 的事务内**用 `txn.NewIterator` 复核三条条件;**只有复核通过才在同一事务内**删 `res:` + 所有 `ref:`/`weak:` 边 + 修正 `stat:`;
3. 复核失败(期间新增了引用、或 `gc_deadline` 被推后)则**跳过**,下一轮再来;
4. 事务提交成功后再删 blob;blob 删失败不影响正确性,交给对账。

**worker 形态照搬 `store/archive.go`**:单 goroutine + `atomic.Bool` 单飞 + `context` 收敛 + `Close` join。失败只计数,不做风暴重试。

**扫描成本**:不做二级时间索引;资源数超过 50 万时按 §17 引入 `deadline:` 索引。若单轮耗时超过 `gc_interval`,下一轮自动退避(§8.5)。

### 9.5 归档打包:本期不做

只做宽限期,不在归档 gz 里内嵌资源二进制。理由:宽限期已解决"配额被永久归档拖住";打包会把原本只写文本的原子归档流程的失败面放大;归档永久保留,打包等于把资源永久化换个地方存。

**后果写死**:宽限期过后,归档里的资源 URL 是死链——归档只保证**文本自洽**,不保证附件可达。

### 9.6 配额(事务内判定)

**两级**:`resource.quota_bytes`(全局)、`resource.quota_bytes_per_token`,均 `0` = 不限。

**判定与写入必须在同一事务内**(按 I-4 修正):在 §8.4 第 4 步的索引事务里先 `Get stat:bytes`(与 `stat:tok:<tok8>:bytes`),按本次 **dedup 后新增字节数**判定,超限则回滚事务并返回 `ErrQuotaExceeded` → **507** + 信封

```json
{"success":false,"message":"资源配额已满","used":123456,"quota":104857600}
```

- 边界口径:`newTotal > quota` 时拒绝(等于配额允许通过);
- 超限前先触发一次 GC 并最多等 3s,再重试一次判定;
- 打 `notice_resource_quota_exceeded_total`;**水位是指标**:`notice_resource_quota_used_ratio`(0–1,gauge),占用 ≥95% 时另外打 WARN(每天一次)。

### 9.7 访问窗口推进与 `/messages` 出口重签(目标 6)

**背景**:资源按引用存活(可能数月),而内容里那段 URL 的窗口只有 7 天。若不处理,历史消息必然裂图。

**设计**:

- `GET /messages` 在序列化响应前,对每条消息的 `content` 调 `resource.RewriteURLs(content, sign)`;
- 重签规则:命中 `/api/res/<id>/<exp>/<sig>.<ext>` 的片段 → 用该资源**索引里的** `access_expires_at` 重新签发;**不可解析的片段、未知 id、非本服务 URL 一律原样返回**,不报错、不删除;
- **窗口推进**:同一请求内收集所有被引用资源,对"剩余 < `access_window_advance_seconds`"的资源**聚合成一个 `updateWithRetry` 事务**批量推进到 `now + url_expiry`,再签发(避免每资源一次写);
- **推进会让已发出的旧 URL 立即失效**——这是刻意的:窗口是资源级状态,不推进会让 URL 永不续期,推进则代价是"正在加载旧 URL 的客户端可能拿到一次 403,下次拉取即恢复";
- `resource.enabled=false`、`storage.enabled=false`(无消息)时整段跳过,行为与现状一致;
- **纯读语义**:`/messages` 的响应结构、分页参数、`archived_upto` 全部不变;变的只是 content 里的 URL 文本(需在文档写明)。

## 10. 影响面

| 受影响方 | 影响 | 处理 |
|---|---|---|
| `server/web` | `lib/api.js` 上传路径;`lib/utils.js` 的 `isAudioUrl`;`lib/utils.test.ts` 4 条断言 | 同步改;漏改 web 单测会让 CI `web-test` 红 |
| notice-cli | 只用 `/webhook` | **零影响** |
| Android | 媒体上传未实现(入口隐藏) | 只更新设计文档里的端点点名;后续实现直接按新契约 |
| 审计 | `httpEventByRoute` 两条 upload 失效 | 删两条、加 `/api/res`(**不加 `/api/res/`**) |
| 指标 | 路由标签无需改代码;但需新增 `SetResourceSources` | 改 `observability/metrics.go` 与 `main.go`(§13) |
| 文档 | README、web/README、ntp-ffi §4.1、hardening spec 注记 | 同步 |
| 存量数据 | `data/images/`、`data/media/` 与已发出的旧 URL | **不迁移、不读、不删**;启动 WARN 一次 |

## 11. 配置项汇总

| 配置(YAML) | 环境变量 | 默认 | 说明 |
|---|---|---|---|
| `resource.enabled` | `RESOURCE_ENABLED` | `true` | false = 端点 404、不打开索引库、GC/对账与重签跳过 |
| `resource.folder` | `RESOURCE_FOLDER` | `resources` | 相对 `storage.path`,只接受相对子目录名 |
| `resource.url_expiry_seconds` | `RESOURCE_URL_EXPIRY_SECONDS` | `604800` | 访问窗口长度 |
| `resource.access_window_advance_seconds` | `RESOURCE_ACCESS_WINDOW_ADVANCE_SECONDS` | `302400`(半窗) | 窗口剩余低于此值时推进;0 = 取半窗 |
| `resource.orphan_lease_seconds` | `RESOURCE_ORPHAN_LEASE_SECONDS` | `604800` | 无引用资源兜底租约;**启动校验 ≥ url_expiry,不足则提升 + WARN** |
| `resource.weak_ref_grace_seconds` | `RESOURCE_WEAK_REF_GRACE_SECONDS` | `7776000` | 归档弱引用宽限期(90 天) |
| `resource.sign_secret` | `RESOURCE_SIGN_SECRET` | `""` | 留空回落 `SHA256(AUTH_TOKEN)[:16]` |
| `resource.previous_sign_secret` | `RESOURCE_PREVIOUS_SIGN_SECRET` | `""` | 轮换期旧密钥;非空时启动 WARN 提示保留窗口 |
| `resource.max_upload_total_bytes` | `RESOURCE_MAX_UPLOAD_TOTAL_BYTES` | `20971520` | 单请求合计上限 |
| `resource.max_files_per_request` | `RESOURCE_MAX_FILES_PER_REQUEST` | `20` | 单请求文件数上限(超限 400) |
| `resource.quota_bytes` | `RESOURCE_QUOTA_BYTES` | `0` | 0 = 不限 |
| `resource.quota_bytes_per_token` | `RESOURCE_QUOTA_BYTES_PER_TOKEN` | `0` | 0 = 不限 |
| `resource.cache_max_age_seconds` | `RESOURCE_CACHE_MAX_AGE_SECONDS` | `3600` | `Cache-Control: max-age` |
| `resource.gc_interval_seconds` | `RESOURCE_GC_INTERVAL_SECONDS` | `3600` | GC + 计数校正周期 |
| `resource.reconcile_interval_seconds` | `RESOURCE_RECONCILE_INTERVAL_SECONDS` | `21600` | `blobs/` 枚举周期 |
| `resource.reconcile_orphan_ratio_limit` | `RESOURCE_RECONCILE_ORPHAN_RATIO_LIMIT` | `0.05` | 孤儿删除守卫比例(超过只报告) |
| `resource.reconcile_dry_run` | `RESOURCE_RECONCILE_DRY_RUN` | `false` | 只报告不删 |
| `resource.badger_memtable_mb` | `RESOURCE_BADGER_MEMTABLE_MB` | `4` | 资源索引独立小档(上限口径) |
| `resource.badger_block_cache_mb` | `RESOURCE_BADGER_BLOCK_CACHE_MB` | `8` | 同上 |
| `resource.badger_num_memtables` | `RESOURCE_BADGER_NUM_MEMTABLES` | `2` | 同上 |
| `resource.allowed_kinds.<kind>.max_bytes` | — | image `5242880` / audio `10485760` | 单文件上限 |
| `resource.allowed_kinds.image.extensions` | — | `.jpg .jpeg .png .gif .webp` | 图片白名单 |
| `resource.allowed_kinds.audio.extensions` | — | `.m4a .mp3 .webm .ogg .wav` | 音频白名单 |

**不给 `allowed_kinds` 提供 env 覆盖**:env 覆盖机制支持标量与 `[]string`,但**不支持 map**(§3.10),硬塞只会变成解析陷阱;列表型配置继续只走 YAML。

**顺手统一**:`config.yaml:181,210` 的 `url_expiry_seconds=604800` 与 `config.go:208,217` 的 `86400` 不一致,本设计取 `604800`(跟已部署行为走),这是一次有意的统一。

## 12. 迁移与兼容

- **API 兼容:不兼容,硬切**。`/api/upload`、`/api/image`、`/api/media/upload`、`/api/media` 全部消失;已发出的签名 URL 全部失效(签名口径也不同)。
- **配置兼容:不兼容**。`image:`/`media:` 段被删除;旧 `config.yaml` 残留这两段被 yaml.v3 忽略(不会启动失败),但只有 `resource:` 默认值生效。
- **数据兼容**:旧目录不读不删;资源索引是全新库,无迁移。
- **文档口径冲突(必须落笔)**:`2026-09-13-server-hardening-design.md` §2 非目标写着"不改变 `GET /api/image`、`GET /api/media` 的既有行为",§6.4 的影响面也基于旧端点。本设计**推翻该承诺**,需在该 spec 加一条指向本设计的注记(不改其已实现内容);同时修正其 §3 第 8 条的 env 事实错误(§3.10)。
- **回滚**:回滚到旧版代码后,旧端点恢复、旧目录仍在、旧 URL 仍可用;但 P2 之后上传的新资源对旧版本完全不可见,且旧版的 mtime 清理**不会**碰 `resources/`,新目录会静默累积——回滚时必须人工决定"删掉 `resources/`"还是"保留待恢复"。回滚应尽量在 P2 上线后、产生有效资源之前完成。

### 12.1 上线 runbook(硬切)

1. **预检**:清点仍调用四个旧端点的调用方(web 由本仓库同批更新;Android 媒体里程碑另行通知);确认 `AUTH_TOKEN` 已设为正式值。
2. **构建顺序**:前端产物经 `//go:embed web/dist/*`(`main.go:34-35`)绑进二进制,因此必须"先 `npm run build` 出 dist,再编译 server",二者同批发布;CI 中 `web-build` 是 `rust-kernel`/`build` 的上游。
3. **冻结窗口与公告**:公告"旧 `/api/image` 等端点下线、旧图片 URL 失效"。
4. **单实例验证清单**:§14 验收 #1–#5 全绿;再抽查一条历史消息的图片与语音在新链路上可加载。
5. **失败判定与回滚触发**:新端点 5xx 比例、403/404 比例异常,或出现资源被误删迹象即回滚。
6. **回滚动作**:按上文"回滚"一节处置 `resources/` 与 `resources/index/`。

### 12.2 误传资源的运维路径(无 DELETE 的补偿)

停机后人工执行:① 取 `res:<id>` 元数据;② 删 `blobs/<id[:2]>/<id>`;③ 在一个事务里删 `res:<id>`、全部 `ref:`/`weak:` 边并修正 `stat:`(即 GC 的单条版本)。**不要**只删 blob 了事——会留下"索引有而 blob 缺"的 404。

## 13. 可观测性

新增 `SetResourceSources(...)`(与 `SetArchiveSources` 同模式,`MustRegister` 只能注册一次,在 `main.go` 调用),全部用 `CounterFunc`/`GaugeFunc` 挂在资源侧原子计数上:

| 指标 | 类型 | 语义 |
|---|---|---|
| `notice_resource_blobs_total` | GaugeFunc | 资源数 |
| `notice_resource_bytes` | GaugeFunc | 总占用字节 |
| `notice_resource_refs_total` | GaugeFunc | 强引用边总数 |
| `notice_resource_ref_failures_total` | CounterFunc | 引用登记失败累计 |
| `notice_resource_unreferenced_total` | GaugeFunc | 当前无强引用的资源数 |
| `notice_resource_quota_used_ratio` | GaugeFunc | 全局配额占用比(0–1;quota=0 时为 0) |
| `notice_resource_dedup_hits_total` | CounterFunc | 去重命中累计 |
| `notice_resource_quota_exceeded_total` | CounterFunc | 配额拒绝累计 |
| `notice_resource_gc_deleted_total` | CounterFunc | GC 删除资源累计 |
| `notice_resource_gc_reclaimed_bytes_total` | CounterFunc | GC 回收字节累计 |
| `notice_resource_gc_failures_total` | CounterFunc | GC 失败累计 |
| `notice_resource_lifecycle_scan_duration_seconds` | GaugeFunc | 上一轮 GC+对账耗时 |
| `notice_resource_reconcile_missing_total` | CounterFunc | 反向对账删除的"索引有而 blob 缺"条目数(另含读取路径命中 `ErrBlobNotFound` 的事件计数) |
| `notice_resource_reconcile_drift_bytes` | GaugeFunc | **本次校正的绝对差值**(非累计) |
| `notice_resource_reconcile_orphan_totals` | GaugeFunc | 上一轮孤儿候选数/字节(用于守卫观测) |

**指标读取必须是"每次抓取一次快照"**:一次 `/metrics` 抓取会求值全部 GaugeFunc,若每个都自己全扫索引,单次抓取就是 N 次全键空间扫描(实测 5 次)。要求:`Index.Snapshot()` 在一次遍历内产出全部计数(第一个迭代器 `PrefetchValues=false`),`main.go` 用一个 TTL(默认 5s)缓存包住它,多个 GaugeFunc 共用同一份快照。

上传/读取的 QPS、时延、状态码维度不重复造:`observability.WithHTTPMetrics` 已按 `r.Pattern` 覆盖(`/api/res` 与 `/api/res/`)。

**启动日志**:三库(消息 / MQTT / 资源索引)的 memtable、block cache、memtable 个数一次性打印;并打印租约校验结果(是否被提升)与 previous 密钥保留提示。

## 14. 测试策略与验收标准

### 单测(`resource` 包)

- **内容寻址**:同内容两次 Put → 一份 blob 且 `dedup=true`;**并发同内容 Put(两个 goroutine)都成功且只留一份**(覆盖唯一 tmp 名);
- **原子写**:tmp 阶段 / rename 后各自崩溃后的对账收敛;残留 `tmp/<rand>.tmp` 被清理;
- **`updateWithRetry`**:用可注入的冲突(两个事务改同一 `res:` 键)验证重试成功、不丢更新;
- **签名**:往返;篡改 id / exp;过期;previous 密钥签发可验;非法 base64;尾部非零 bit 被 `Strict()` 拒;`access_expires_at > MaxUint32` 拒签;
- **URL**:带 `.<ext>` 往返;扩展名与索引不符 404;缺扩展名 400;
- **白名单**:各 kind 允许/拒绝;`?kind=` 只能消歧不能放宽;
- **上传**:文件数超限 400;阶段一失败不落任何盘;阶段二中途失败返回 500 且不返回 URL;
- **配额**:全局/单 token 超限 507;concurrent 两个上传在同一事务判定下不会双双通过;dedup 不计增量;GC 后重试成功;
- **解析器**:`ExtractIDs` 覆盖相对/绝对/`&amp;`/Markdown 包裹/大小写;`RewriteURLs` 幂等、不动外链、未知 id 原样返回;
- **GC**:强引用保护;宽限期未到不删;到点删干净(含边与 stat);**事务内复核**:在"扫描后、删除前"注入一条 `ref:` 边,断言资源不被删;
- **对账**:未索引 blob、缺 blob、计数漂移三类修正;**孤儿守卫**:候选占比超阈值时只报告不删;dry-run 模式不删;
- **`Store` 契约**:本地实现与**内存实现**跑同一组用例(验收目标 4);
- **`Close` 收敛** worker。

**必跑 `-race`**,重点:并发上传同内容、GC 与上传/发布并发、窗口推进与读取并发。

### 集成

- 上传 → webhook 发含该 URL 的消息 → `ref:` 边存在;
- **P4 重签**:构造一条 content 里 URL 的 `exp` 已过期的消息 → `GET /messages` 返回的新 URL 立即可用(200),且不可解析片段原样保留;
- 把 `storage.message_max_per_token` 调到极小触发归档 → 强引用转弱引用;
- `weak_ref_grace_seconds=1` → GC 后资源消失、归档里那段 URL 变死链(**显式断言**);
- **审计断言**:`GET /api/res/<…>` **不产生审计事件**;`POST /api/res` 产生 `upload` 事件;
- `orphan_lease < url_expiry` 的配置被启动校验提升并打 WARN。

### 覆盖迁移

`handlers/image_test.go`(417 行,含签名与白名单用例)**不直接删**:用例迁到 `resource` 包;`server/web/src/lib/utils.test.ts` 的 4 条 `/api/media` 断言同步更新。不得因删文件掉覆盖。

### 验收标准(可执行、可判定)

1. 四个旧端点分别返回 404/405(按方法断言),新的 `POST /api/res` + `GET /api/res/...` 全链路可用;
2. 同内容两次上传后 `blobs/` 下的文件数不变(按目录枚举计数断言);
3. **被引用资源在后续 N 轮(N≥3)GC 后仍存在**,且 `notice_resource_gc_deleted_total` 未增长;并发用例(GC 与新 `ref:` 写入)下断言资源存活;
4. 归档后资源在宽限期内可访问;把宽限期设为 1s 后,下一轮 GC 删除它,归档里那段 URL 返回 404/403;
5. 配额超限返回 507,且 `blobs/` 文件数不变、`stat:bytes` 未增长;
6. **`orphan_lease` 校验**:配置 `orphan_lease < url_expiry` 时启动日志出现 WARN 且实际生效值被提升到 `url_expiry`;
7. **替换后端**:`Store` 的内存实现通过同一组单测(证明目标 4 不是名义覆盖);
8. **重签**:历史消息(URL 已过期)经 `GET /messages` 后其 URL 可访问;
9. **轮换**:previous 密钥签发的 URL 在 current 生效后仍可访问;清空 previous 后同一 URL 立即 403;
10. `go test -race ./...` 干净(与 CI 一致);启动日志可见三库内存预算(仅断言存在该行,不断言具体数值)。

## 15. 分期与依赖

| 期 | 内容 | 依赖 |
|---|---|---|
| **P1** | 资源内核:`Store` 接口(本地 + 内存实现)、索引与 `updateWithRetry`、签名、解析器 + 单测 | 无(纯新增包,零行为变化) |
| **P2** | 统一端点 `POST/GET /api/res`、删旧端点与两个 handler、删旧配置段与清理循环、前端/审计/指标/文档同步 | P1;**必须与 P1 同批上线**(硬切不能有中间态) |
| **P3** | 引用登记 hook、归档弱引用转换、租约与访问窗口、GC + 对账 worker、配额、指标 | P2 |
| **P4** | §9.7 `/messages` 出口重签 | P3 |

**一条重要性质**:P2 单独存在(P3 未上)时**没有 GC**——资源只会多占盘,不会丢。失效方向安全,不会出现"端点切了但资源被误删"。

## 16. 风险登记

| 编号 | 风险 | 处置 |
|---|---|---|
| R1 | 硬切后本地长期缓存的旧消息(Android Room)里的 URL 会裂图 | §9.7 只覆盖服务端拉取;本地缓存需要后续实现 `POST /api/res/<id>/sign`(§17) |
| R2 | `Cache-Control: public` 且不按窗口裁剪 ⇒ 共享缓存可在 URL 过期后继续命中 | 已由用户决议接受的显式豁免(§4 C2 / §6.5) |
| R3 | `stat:` 计数器漂移 | 每轮扫描用同一遍枚举校正 + `notice_resource_reconcile_drift_bytes` |
| R4 | 第三个 Badger 实例的内存开销(12/24/2 是上限口径) | 独立小档 4/8/2 + 启动日志;上线前在目标机型实测常驻 |
| R5 | content 解析脆弱 | 解析为主 + 租约兜底;**租约 ≥ URL 窗口**(§9.3),最坏是多留一个窗口 |
| R6 | 归档弱引用跨两库非原子 | 顺序保证(② 先于 ③ 且 ② 失败即中止)+ 幂等重放 |
| R7 | 冷启动对账全扫在大盘上耗时 | 启动后异步、不阻塞;间隔可配;孤儿删除有守卫与 dry-run |
| R8 | 与 hardening spec 的"不改变 GET /api/image 行为"承诺冲突 | 本设计显式推翻,需在那份 spec 加注记(§12) |
| R9 | previous 密钥保留时长靠运维 | 启动 WARN + 轮换演练进验收 #9 |
| R10 | 资源数增长到百万级时 GC 全扫变慢 | 超 50 万引入 `deadline:<day>:<id>` 索引(§17);单轮耗时进指标,超间隔自动退避 |

## 17. 明确不做 / 后续演进

- 归档包内嵌资源(`archive_bundle`);
- `POST /api/res/<id>/sign` 客户端换签(解决本地缓存旧消息);
- `GET /api/res` 运维清单与占用查询;
- 对象存储(OBS/S3)`Store` 实现与冷热分层;
- **message↔ref 自愈对账**(§9.1 已用"租约 ≥ 窗口"消除其必要性);
- `deadline:<day>:<id>` 二级时间索引(资源数 > 50 万时再引入);
- `DELETE /api/res/<id>` 与任何绕过引用计数的删除口子;
- 旧目录迁移器;
- 服务层读取限速。

## 18. 决议记录

### 第 1 版(逐项确认)

| 议题 | 决议 |
|---|---|
| 对外契约边界 | **重定义统一资源 API,旧端点废弃**(客户端同步改造) |
| 存储目标 | 配额 + 内容去重 + 引用回收 + 后端可替换 + 清理不再 mtime 一刀切 |
| 引用口径 | **解析 content 为主 + 租约兜底** |
| 配额 vs 归档 | 弱引用 + 宽限期(不做归档打包) |
| 存量数据 | **硬切**,旧 URL/旧文件不再可访问 |
| 落地形态 | 文件系统存 blob + Badger 存元数据与引用 |
| ID 形状 | 全局内容寻址(否决 token 命名空间、随机 ID) |
| 端点集合 | `POST /api/res` + `GET /api/res/<id>/<exp>/<sig>.<ext>`;无 DELETE |
| exp | 4 字节 `uint32` 大端 → base64url 6 字符 |
| 签名 | HMAC-SHA256,key 16B / MAC 16B,`payload = "v1:" + id + " " + exp`,Strict 解码;独立 `sign_secret` + previous |
| 上传 | multipart 多文件统一返回数组;附加十进制 `expires_at`;`?kind=` 只能消歧 |
| 缓存 | `public, max-age=3600`;补 `nosniff`;允许 HEAD |
| 安全 | 白名单唯一入口;读取不写审计、不加限速 |
| 扩展名位置 | **必须在路径最后** |
| 历史消息 URL | 方案 i:`/messages` 出口重签 |
| 索引库 | 独立 Badger + 独立小内存档 + 周期对账 |
| 归档引用 | 强引用 → 弱引用(② 先于 ③),宽限期 90 天 |
| 访问与生存 | 访问不续命;两个时钟分离 |

### 第 2 版(吸收评审 A/B)

| 评审发现 | 决议 |
|---|---|
| A-Important-1:Badger v4 并发写事务 + `ErrConflict` | §3.5 改为事实,§8.3 引入 `updateWithRetry`(重试上限由 3 调为 7,见 Task 5 修复轮实测),并进单测 |
| A-Important-2:env 支持 `[]string`,仅 map 不支持 | §3.10 改正;`allowed_kinds` 不可 env 的理由改为"map 无分支";hardening spec §3 第 8 条一并修正 |
| A-Important-3 / B-I-8:窗口推进阈值未定义 | 新增 `resource.access_window_advance_seconds`(默认半窗),补 §9.7 设计节与验收 #8 |
| A-Important-4:审计依赖 ServeMux 模式 | §6.1 钉死 `/api/res` 与 `/api/res/`;§14 加"GET 不产生审计"断言 |
| **B-C-1:GC 判定与删除不同事务,可误删在用资源** | §9.4 改为"事务内复核后再删",并加并发测试用例与验收 #3 的可判定改写 |
| **B-C-2:`orphan_lease`(24h) < URL 窗口(7d)** | §9.3 强制 `orphan_lease ≥ url_expiry`(默认提升为 604800)+ 启动校验;§9.1 的安全论证改由该不变式承担;加验收 #6 |
| B-I-1:固定 `<id>.tmp` 名 | §8.1/§8.4 改为唯一临时名 `<id>.<rand>.tmp` + 并发测试 |
| B-I-2:孤儿删除无守卫 | §8.5 加比例守卫(默认 5%)、索引为空不删、`reconcile_dry_run` |
| B-I-3:多文件部分成功语义 | §6.2 改为"阶段一全量校验、阶段二落盘",失败不返回 URL |
| B-I-4:配额非事务 | §9.6 改为索引事务内判定,超限回滚 |
| B-I-5:§9.2 ② 失败行为 | 显式写"② 失败 ⇒ 不进入 ③" |
| B-I-6:无文件数上限 | 新增 `resource.max_files_per_request`(默认 20) |
| B-I-7:`Store` 接口未定义 | 新增 §5.1.1 接口契约 + 内存后端同组单测验收 #7 |
| B-I-9:清单漏 metrics.go 与 web 单测 | §5.2 补齐,§14 覆盖迁移扩展 |
| B-I-10:硬切缺 runbook | 新增 §12.1 上线 runbook |
| B-I-11:"查不到"与"读失败"混同 | §9.1 区分 `ErrNotFound` 与读错误 + 失败指标 |
| B-I-12:GC 与对账各自全扫 | §8.5 合并为同一 worker 的一轮扫描 + 退避 + 耗时指标 |
| B-Minor(1,2,3,4,5,6,7,8,9,10,11) | 逐条吸收:exp 越界 fail-closed、路径由 id 派生、mime 来源写死、`gc_deadline` 哨兵语义、dedup 不续命、`last_access_at` 节流、实例数口径、`requestScheme` 迁移、回滚处置、运维路径、验收可判定化 |
| A-Minor(行号/计数/交叉引用/缺指标) | 逐条吸收:R6 行号、ntp-ffi §4.1、11 个环境变量、README 行号、§5.2 交叉引用、`notice_resource_ref_failures_total`、§10 指标行、§5.2 文档清单、0644 措辞、伪代码可编译 |
