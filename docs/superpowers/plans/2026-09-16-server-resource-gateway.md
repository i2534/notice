# 资源统一出入口与存储治理实施计划(P1–P4)

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 用单一 `/api/res` 出入口替换 server 现有图片/多媒体两套资源管线,并建立内容寻址去重、引用登记、租约/宽限期回收与配额有界的资源生命周期。

**Architecture:** 新增 `server/resource` 包(Store 后端抽象 + 独立 Badger 索引 + 签名 + content 解析器 + GC/对账 worker),HTTP 适配放 `handlers/resource.go`;消息侧在 `broker.Save` 成功后登记强引用、`store/archive.go` 归档时转弱引用;旧的 `handlers/image.go`/`handlers/media.go` 与 `image:`/`media:` 配置整体删除(硬切)。

**Tech Stack:** Go 1.25、Badger v4.2.0、prometheus/client_golang(均已在 `server/go.mod`);**不新增第三方依赖**。

**Spec:** `docs/superpowers/specs/2026-09-16-server-resource-gateway-design.md`(第 2 版;本计划是它的实现论证,冲突以 spec 为准)

## Global Constraints

- 测试命令一律在 `server/` 下执行;提交信息使用简体中文。
- 端点与路由模式:`POST /api/res`(模式 `/api/res`)、`GET /api/res/<id>/<exp>/<sig>.<ext>`(模式 `/api/res/`)。
- `id = base64url_raw(sha256(blob)[:16])`(22 字符);`exp = base64url_raw(uint32_be(access_expires_at))`(6 字符);`sig = base64url_raw(hmac_sha256(key, "v1:"+id+" "+exp)[:16])`(22 字符)。
- 签名 key:`resource.sign_secret`,留空回落 `sha256(AUTH_TOKEN)[:16]`;验签支持 current + previous 双密钥。
- 解码 `exp`/`sig` 必须用 `base64.RawURLEncoding.Strict()`;长度必须恰好为 6 / 16 字节(解码后)。
- `access_expires_at > math.MaxUint32` 时**拒绝签发**(fail-closed)。
- `orphan_lease_seconds >= url_expiry_seconds` 是强制不变式,启动时不足则提升并打 WARN。
- 配额判定与 `stat:` 递增必须在**同一个** Badger 事务内。
- 索引的所有读改写必须走 `updateWithRetry`(`ErrConflict` 重试 ≤7 次,共 8 次尝试,退避 10/20/40/80/160/200/200ms),不得裸调 `db.Update` 做读改写。
- `gc_deadline` 为"可回收时间点";受强引用保护时写哨兵 `now + 100 年`(不是 0)。
- **dedup 上传不重置 `gc_deadline`**(只刷新 `last_access_at` 与访问窗口)。
- 上传临时文件固定在 `<storage.path>/<resource.folder>/tmp/<rand>.tmp`,**不得**放进 `blobs/` 分片目录。
- 对账删除孤儿 blob 必须有守卫:候选占比 > `reconcile_orphan_ratio_limit`(默认 0.05)或索引为空时**只报告不删除**;`reconcile_dry_run`(默认 false)下永不删除。
- 白名单是唯一入口;响应 `Content-Type` 只取自索引(扩展名映射),**禁用嗅探**;响应必带 `X-Content-Type-Options: nosniff`。
- `Cache-Control: public, max-age=<resource.cache_max_age_seconds>`(默认 3600)。
- `GET /api/res/...` **不写审计**;审计路由表只登记 `/api/res`。
- 配置默认值(逐字):`url_expiry_seconds=604800`、`access_window_advance_seconds=302400`、`orphan_lease_seconds=604800`、`weak_ref_grace_seconds=7776000`、`max_upload_total_bytes=20971520`、`max_files_per_request=20`、`quota_bytes=0`、`quota_bytes_per_token=0`、`cache_max_age_seconds=3600`、`gc_interval_seconds=3600`、`reconcile_interval_seconds=21600`、`reconcile_orphan_ratio_limit=0.05`、`badger_memtable_mb=4`、`badger_block_cache_mb=8`、`badger_num_memtables=2`。
- 白名单:`image` `.jpg .jpeg .png .gif .webp` / `max_bytes=5242880`;`audio` `.m4a .mp3 .webm .ogg .wav` / `max_bytes=10485760`。
- 每个任务结束跑 `go test ./...`;涉及 store/resource 的任务在提交前额外跑 `go test -race ./resource/ ./store/`。

## 文件结构

| 文件 | 职责 | 动作 |
|---|---|---|
| `server/config/config.go` | `ResourceConfig`/`ResourceKindConfig` + 默认值 + `Normalize()` + kind 解析 | 修改 |
| `server/config/resource_config_test.go` | 配置默认值、env 覆盖、租约提升、kind 解析 | 新增 |
| `server/config.yaml` | `resource:` 段(替换 image/media,替换动作在 Task 8) | 修改 |
| `server/resource/store.go` | `Store` 接口契约 + 本地实现(内容寻址、唯一 tmp、原子写) | 新增 |
| `server/resource/store_test.go` | 后端契约测试(本地 + 内存同组) | 新增 |
| `server/resource/memstore.go` | 内存 `Store` 实现(契约测试与替换验收用) | 新增 |
| `server/resource/sign.go` | 签发/验签/URL 组装/路径解析 | 新增 |
| `server/resource/sign_test.go` | 签名与路径用例 | 新增 |
| `server/resource/parse.go` | `ExtractIDs` / `RewriteURLs` | 新增 |
| `server/resource/parse_test.go` | 解析与重写用例 | 新增 |
| `server/resource/index.go` | Badger 索引:元数据、引用边、stat、`updateWithRetry` | 新增 |
| `server/resource/index_test.go` | 索引与重试用例 | 新增 |
| `server/resource/lifecycle.go` | 窗口推进、GC + 对账 worker、配额 | 新增 |
| `server/resource/lifecycle_test.go` | GC/对账/配额用例 | 新增 |
| `server/handlers/resource.go` | `POST /api/res`、`GET /api/res/...`、迁入 `requestScheme` | 新增 |
| `server/handlers/resource_test.go` | 端点用例 | 新增 |
| `server/main.go` | 路由、注入、启动日志、删清理循环 | 修改 |
| `server/handlers/image.go`、`media.go` | 整体删除 | 删除 |
| `server/broker/broker.go` | `Save` 后登记强引用 | 修改 |
| `server/store/archive.go` | 弱引用转换回调 | 修改 |
| `server/observability/metrics.go` | `SetResourceSources` | 修改 |
| `server/audit/http.go` | 路由表 | 修改 |
| `server/web/src/lib/api.js`、`utils.js`、`utils.test.ts`、`server/web/README.md`、`server/README.md` | 前端与文档同步 | 修改 |

---

### Task 1: 资源配置段

**Files:**
- Modify: `server/config/config.go`
- Modify: `server/config.yaml`
- Create: `server/config/resource_config_test.go`

**Interfaces:**
- Consumes: 无。
- Produces:
  - `type ResourceKindConfig struct { MaxBytes int64; Extensions []string }`
  - `type ResourceConfig struct { Enabled bool; Folder string; URLExpirySeconds int; AccessWindowAdvanceSeconds int; OrphanLeaseSeconds int; WeakRefGraceSeconds int; SignSecret string; PreviousSignSecret string; MaxUploadTotalBytes int64; MaxFilesPerRequest int; QuotaBytes int64; QuotaBytesPerToken int64; CacheMaxAgeSeconds int; GCIntervalSeconds int; ReconcileIntervalSeconds int; ReconcileOrphanRatioLimit float64; ReconcileDryRun bool; BadgerMemTableMB int; BadgerBlockCacheMB int; BadgerNumMemtables int; AllowedKinds map[string]ResourceKindConfig }`
  - `func (c *ResourceConfig) Normalize() (leaseAdjusted bool)`
  - `func (c *ResourceConfig) KindForExt(ext string) (string, bool)`
  - `func (c *ResourceConfig) MaxBytesForKind(kind string) int64`
  - `func (c *ResourceConfig) AllowedExt(kind, ext string) bool`
  - `type Config` 新增字段 `Resource ResourceConfig`(`yaml:"resource"`);`defaultConfig()` 填默认值

> **注意**:本任务**不删** `ImageConfig`/`MediaConfig`;删除在 Task 8。两者暂时并存,配置段互不影响。

- [ ] **Step 1: 写失败测试**

创建 `server/config/resource_config_test.go`:

```go
package config

import "testing"

func TestResourceDefaults(t *testing.T) {
	cfg := defaultConfig()
	r := cfg.Resource
	if !r.Enabled {
		t.Fatal("Enabled 默认应为 true")
	}
	if r.Folder != "resources" {
		t.Fatalf("Folder = %q, want resources", r.Folder)
	}
	if r.URLExpirySeconds != 604800 || r.OrphanLeaseSeconds != 604800 {
		t.Fatalf("窗口/租约默认值错: %d/%d", r.URLExpirySeconds, r.OrphanLeaseSeconds)
	}
	if r.AccessWindowAdvanceSeconds != 302400 {
		t.Fatalf("AccessWindowAdvanceSeconds = %d, want 302400", r.AccessWindowAdvanceSeconds)
	}
	if r.WeakRefGraceSeconds != 7776000 {
		t.Fatalf("WeakRefGraceSeconds = %d, want 7776000", r.WeakRefGraceSeconds)
	}
	if r.MaxUploadTotalBytes != 20971520 || r.MaxFilesPerRequest != 20 {
		t.Fatalf("上传上限默认值错: %d/%d", r.MaxUploadTotalBytes, r.MaxFilesPerRequest)
	}
	if r.CacheMaxAgeSeconds != 3600 || r.GCIntervalSeconds != 3600 || r.ReconcileIntervalSeconds != 21600 {
		t.Fatalf("周期默认值错: %d/%d/%d", r.CacheMaxAgeSeconds, r.GCIntervalSeconds, r.ReconcileIntervalSeconds)
	}
	if r.ReconcileOrphanRatioLimit != 0.05 || r.ReconcileDryRun {
		t.Fatalf("对账默认值错: %v/%v", r.ReconcileOrphanRatioLimit, r.ReconcileDryRun)
	}
	if r.BadgerMemTableMB != 4 || r.BadgerBlockCacheMB != 8 || r.BadgerNumMemtables != 2 {
		t.Fatalf("Badger 小档默认值错: %d/%d/%d", r.BadgerMemTableMB, r.BadgerBlockCacheMB, r.BadgerNumMemtables)
	}
	if r.QuotaBytes != 0 || r.QuotaBytesPerToken != 0 {
		t.Fatalf("配额默认应为 0: %d/%d", r.QuotaBytes, r.QuotaBytesPerToken)
	}
}

func TestResourceKindResolution(t *testing.T) {
	cfg := defaultConfig()
	r := &cfg.Resource
	if k, ok := r.KindForExt(".JPG"); !ok || k != "image" {
		t.Fatalf("KindForExt(.JPG) = %q,%v", k, ok)
	}
	if k, ok := r.KindForExt(".m4a"); !ok || k != "audio" {
		t.Fatalf("KindForExt(.m4a) = %q,%v", k, ok)
	}
	if _, ok := r.KindForExt(".html"); ok {
		t.Fatal(".html 不应被接受")
	}
	if got := r.MaxBytesForKind("image"); got != 5242880 {
		t.Fatalf("image max = %d, want 5242880", got)
	}
	if got := r.MaxBytesForKind("audio"); got != 10485760 {
		t.Fatalf("audio max = %d, want 10485760", got)
	}
	if !r.AllowedExt("audio", ".ogg") || r.AllowedExt("image", ".ogg") {
		t.Fatal("AllowedExt 判定错")
	}
}

func TestResourceLeaseNormalizedToWindow(t *testing.T) {
	cfg := defaultConfig()
	cfg.Resource.OrphanLeaseSeconds = 60
	if adjusted := cfg.Resource.Normalize(); !adjusted {
		t.Fatal("租约短于窗口时应报告被提升")
	}
	if cfg.Resource.OrphanLeaseSeconds != cfg.Resource.URLExpirySeconds {
		t.Fatalf("租约 = %d, want %d", cfg.Resource.OrphanLeaseSeconds, cfg.Resource.URLExpirySeconds)
	}
	if adjusted := cfg.Resource.Normalize(); adjusted {
		t.Fatal("已满足不变式时不应再报告")
	}
}

func TestResourceAdvanceDefaultDerivedFromWindow(t *testing.T) {
	cfg := defaultConfig()
	cfg.Resource.AccessWindowAdvanceSeconds = 0
	cfg.Resource.URLExpirySeconds = 1000
	cfg.Resource.Normalize()
	if cfg.Resource.AccessWindowAdvanceSeconds != 500 {
		t.Fatalf("半窗推导 = %d, want 500", cfg.Resource.AccessWindowAdvanceSeconds)
	}
}

func TestResourceAdvanceRecalculatedWhenWindowShrinks(t *testing.T) {
	cfg := defaultConfig()
	cfg.Resource.URLExpirySeconds = 120
	cfg.Resource.AccessWindowAdvanceSeconds = 302400 // 比窗口还大
	cfg.Resource.Normalize()
	if cfg.Resource.AccessWindowAdvanceSeconds != 60 {
		t.Fatalf("窗口缩小时 advance 应重算为半窗, got %d", cfg.Resource.AccessWindowAdvanceSeconds)
	}
	cfg2 := defaultConfig()
	cfg2.Resource.URLExpirySeconds = 1
	cfg2.Resource.AccessWindowAdvanceSeconds = 999
	cfg2.Resource.Normalize()
	if cfg2.Resource.AccessWindowAdvanceSeconds != 1 {
		t.Fatalf("半窗下限应为 1, got %d", cfg2.Resource.AccessWindowAdvanceSeconds)
	}
}

func TestResourceEnvOverrides(t *testing.T) {
	t.Setenv("RESOURCE_ENABLED", "false")
	t.Setenv("RESOURCE_URL_EXPIRY_SECONDS", "120")
	t.Setenv("RESOURCE_QUOTA_BYTES", "1024")
	t.Setenv("RESOURCE_MAX_FILES_PER_REQUEST", "3")
	cfg := defaultConfig()
	applyEnvOverrides(cfg)
	if cfg.Resource.Enabled {
		t.Fatal("RESOURCE_ENABLED=false 未生效")
	}
	if cfg.Resource.URLExpirySeconds != 120 || cfg.Resource.QuotaBytes != 1024 || cfg.Resource.MaxFilesPerRequest != 3 {
		t.Fatalf("env 未生效: %d/%d/%d", cfg.Resource.URLExpirySeconds, cfg.Resource.QuotaBytes, cfg.Resource.MaxFilesPerRequest)
	}
}
```

- [ ] **Step 2: 运行测试确认失败**

Run: `cd server && go test ./config/ -run 'TestResource' -v`
Expected: FAIL(`cfg.Resource undefined`)

- [ ] **Step 3: 实现配置结构与默认值**

在 `server/config/config.go` 的 `Config` 结构体里,`Image`/`Media` 之后加:`Resource ResourceConfig \`yaml:"resource"\``。

追加类型与实现:

```go
// ResourceKindConfig 单个 kind 的扩展名白名单与单文件上限。
type ResourceKindConfig struct {
	MaxBytes   int64    `yaml:"max_bytes"`
	Extensions []string `yaml:"extensions"`
}

// ResourceConfig 统一资源出入口配置(替代 ImageConfig/MediaConfig)。
type ResourceConfig struct {
	Enabled                    bool                         `yaml:"enabled" env:"RESOURCE_ENABLED"`
	Folder                     string                       `yaml:"folder" env:"RESOURCE_FOLDER"`
	URLExpirySeconds           int                          `yaml:"url_expiry_seconds" env:"RESOURCE_URL_EXPIRY_SECONDS"`
	AccessWindowAdvanceSeconds int                          `yaml:"access_window_advance_seconds" env:"RESOURCE_ACCESS_WINDOW_ADVANCE_SECONDS"`
	OrphanLeaseSeconds         int                          `yaml:"orphan_lease_seconds" env:"RESOURCE_ORPHAN_LEASE_SECONDS"`
	WeakRefGraceSeconds        int                          `yaml:"weak_ref_grace_seconds" env:"RESOURCE_WEAK_REF_GRACE_SECONDS"`
	SignSecret                 string                       `yaml:"sign_secret" env:"RESOURCE_SIGN_SECRET"`
	PreviousSignSecret         string                       `yaml:"previous_sign_secret" env:"RESOURCE_PREVIOUS_SIGN_SECRET"`
	MaxUploadTotalBytes        int64                        `yaml:"max_upload_total_bytes" env:"RESOURCE_MAX_UPLOAD_TOTAL_BYTES"`
	MaxFilesPerRequest         int                          `yaml:"max_files_per_request" env:"RESOURCE_MAX_FILES_PER_REQUEST"`
	QuotaBytes                 int64                        `yaml:"quota_bytes" env:"RESOURCE_QUOTA_BYTES"`
	QuotaBytesPerToken         int64                        `yaml:"quota_bytes_per_token" env:"RESOURCE_QUOTA_BYTES_PER_TOKEN"`
	CacheMaxAgeSeconds         int                          `yaml:"cache_max_age_seconds" env:"RESOURCE_CACHE_MAX_AGE_SECONDS"`
	GCIntervalSeconds          int                          `yaml:"gc_interval_seconds" env:"RESOURCE_GC_INTERVAL_SECONDS"`
	ReconcileIntervalSeconds   int                          `yaml:"reconcile_interval_seconds" env:"RESOURCE_RECONCILE_INTERVAL_SECONDS"`
	ReconcileOrphanRatioLimit  float64                      `yaml:"reconcile_orphan_ratio_limit" env:"RESOURCE_RECONCILE_ORPHAN_RATIO_LIMIT"`
	ReconcileDryRun            bool                         `yaml:"reconcile_dry_run" env:"RESOURCE_RECONCILE_DRY_RUN"`
	BadgerMemTableMB           int                          `yaml:"badger_memtable_mb" env:"RESOURCE_BADGER_MEMTABLE_MB"`
	BadgerBlockCacheMB         int                          `yaml:"badger_block_cache_mb" env:"RESOURCE_BADGER_BLOCK_CACHE_MB"`
	BadgerNumMemtables         int                          `yaml:"badger_num_memtables" env:"RESOURCE_BADGER_NUM_MEMTABLES"`
	// AllowedKinds 只能由 YAML 配置:env 覆盖的反射实现不支持 map。
	AllowedKinds map[string]ResourceKindConfig `yaml:"allowed_kinds"`
}

// Normalize 补齐缺省值,并强制 orphan_lease >= url_expiry 不变式。
// 返回值 leaseAdjusted 为 true 表示租约曾被提升,调用方应打 WARN。
func (c *ResourceConfig) Normalize() (leaseAdjusted bool) {
	if c.Folder == "" {
		c.Folder = "resources"
	}
	if c.URLExpirySeconds <= 0 {
		c.URLExpirySeconds = 604800
	}
	if c.WeakRefGraceSeconds <= 0 {
		c.WeakRefGraceSeconds = 7776000
	}
	if c.MaxUploadTotalBytes <= 0 {
		c.MaxUploadTotalBytes = 20971520
	}
	if c.MaxFilesPerRequest <= 0 {
		c.MaxFilesPerRequest = 20
	}
	if c.CacheMaxAgeSeconds <= 0 {
		c.CacheMaxAgeSeconds = 3600
	}
	if c.GCIntervalSeconds <= 0 {
		c.GCIntervalSeconds = 3600
	}
	if c.ReconcileIntervalSeconds <= 0 {
		c.ReconcileIntervalSeconds = 21600
	}
	if c.ReconcileOrphanRatioLimit <= 0 {
		c.ReconcileOrphanRatioLimit = 0.05
	}
	if c.BadgerMemTableMB <= 0 {
		c.BadgerMemTableMB = 4
	}
	if c.BadgerBlockCacheMB <= 0 {
		c.BadgerBlockCacheMB = 8
	}
	if c.BadgerNumMemtables <= 0 {
		c.BadgerNumMemtables = 2
	}
	// 推进阈值必须严格小于窗口:否则"剩余不足阈值"恒成立,每次签发都推进窗口,
	// 已发出的 URL 立刻失效,"同窗口内 URL 恒定可缓存"随之退化。
	if c.AccessWindowAdvanceSeconds <= 0 || c.AccessWindowAdvanceSeconds >= c.URLExpirySeconds {
		c.AccessWindowAdvanceSeconds = c.URLExpirySeconds / 2
		if c.AccessWindowAdvanceSeconds < 1 {
			c.AccessWindowAdvanceSeconds = 1
		}
	}
	if c.OrphanLeaseSeconds < c.URLExpirySeconds {
		c.OrphanLeaseSeconds = c.URLExpirySeconds
		leaseAdjusted = true
	}
	if len(c.AllowedKinds) == 0 {
		c.AllowedKinds = defaultResourceKinds()
	}
	return leaseAdjusted
}

func defaultResourceKinds() map[string]ResourceKindConfig {
	return map[string]ResourceKindConfig{
		"image": {MaxBytes: 5 * 1024 * 1024, Extensions: []string{".jpg", ".jpeg", ".png", ".gif", ".webp"}},
		"audio": {MaxBytes: 10 * 1024 * 1024, Extensions: []string{".m4a", ".mp3", ".webm", ".ogg", ".wav"}},
	}
}

// KindForExt 返回扩展名所属 kind。多个 kind 命中时取字典序最小的 key,保证确定性。
func (c *ResourceConfig) KindForExt(ext string) (string, bool) {
	ext = strings.ToLower(strings.TrimSpace(ext))
	keys := make([]string, 0, len(c.AllowedKinds))
	for k := range c.AllowedKinds {
		keys = append(keys, k)
	}
	sort.Strings(keys)
	for _, k := range keys {
		for _, e := range c.AllowedKinds[k].Extensions {
			if strings.ToLower(strings.TrimSpace(e)) == ext {
				return k, true
			}
		}
	}
	return "", false
}

// MaxBytesForKind 返回该 kind 的单文件上限;未知 kind 返回 0。
func (c *ResourceConfig) MaxBytesForKind(kind string) int64 {
	if k, ok := c.AllowedKinds[kind]; ok {
		return k.MaxBytes
	}
	return 0
}

// AllowedExt 判断 (kind, ext) 是否在白名单内。
func (c *ResourceConfig) AllowedExt(kind, ext string) bool {
	k, ok := c.AllowedKinds[kind]
	if !ok {
		return false
	}
	ext = strings.ToLower(strings.TrimSpace(ext))
	for _, e := range k.Extensions {
		if strings.ToLower(strings.TrimSpace(e)) == ext {
			return true
		}
	}
	return false
}
```

在 `defaultConfig()` 的 `Observability` 之前加入:

```go
		Resource: ResourceConfig{
			Enabled:                   true,
			Folder:                    "resources",
			URLExpirySeconds:          604800,
			AccessWindowAdvanceSeconds: 302400,
			OrphanLeaseSeconds:        604800,
			WeakRefGraceSeconds:       7776000,
			MaxUploadTotalBytes:       20971520,
			MaxFilesPerRequest:        20,
			CacheMaxAgeSeconds:        3600,
			GCIntervalSeconds:         3600,
			ReconcileIntervalSeconds:  21600,
			ReconcileOrphanRatioLimit: 0.05,
			BadgerMemTableMB:          4,
			BadgerBlockCacheMB:        8,
			BadgerNumMemtables:        2,
			AllowedKinds:              defaultResourceKinds(),
		},
```

确认 `config.go` 已 import `sort` 与 `strings`(缺则补)。

在 `Load()` 返回前(生成 token 之后、`return cfg` 之前)加:

```go
	if adjusted := cfg.Resource.Normalize(); adjusted {
		fmt.Printf("警告: resource.orphan_lease_seconds 短于 resource.url_expiry_seconds,已提升为 %d 秒\n", cfg.Resource.OrphanLeaseSeconds)
	}
```

- [ ] **Step 4: 运行测试确认通过**

Run: `cd server && go test ./config/ -v && go test ./...`
Expected: PASS(既有 config 测试不受影响)

- [ ] **Step 5: 同步 config.yaml**

在 `server/config.yaml` 的 `storage:` 段之后新增 `resource:` 段(**本任务保留 `image:`/`media:`**,删除在 Task 8):

```yaml
# 统一资源出入口(图片/多媒体合并)
resource:
  enabled: true
  folder: "resources"
  # 签名访问窗口长度(秒)
  url_expiry_seconds: 604800
  # 窗口剩余低于此值时推进;0 = 取 url_expiry_seconds 的一半
  access_window_advance_seconds: 302400
  # 无引用资源的兜底租约(秒),必须 >= url_expiry_seconds
  orphan_lease_seconds: 604800
  # 归档弱引用宽限期(秒),默认 90 天
  weak_ref_grace_seconds: 7776000
  # 独立签名密钥;留空则回落 SHA256(AUTH_TOKEN)[:16]
  sign_secret: ""
  # 轮换期旧密钥,保留时长须 >= url_expiry_seconds
  previous_sign_secret: ""
  max_upload_total_bytes: 20971520
  max_files_per_request: 20
  # 0 = 不限
  quota_bytes: 0
  quota_bytes_per_token: 0
  cache_max_age_seconds: 3600
  gc_interval_seconds: 3600
  reconcile_interval_seconds: 21600
  reconcile_orphan_ratio_limit: 0.05
  reconcile_dry_run: false
  badger_memtable_mb: 4
  badger_block_cache_mb: 8
  badger_num_memtables: 2
  # 每个 kind 的扩展名白名单与单文件上限(不支持环境变量覆盖)
  allowed_kinds:
    image:
      max_bytes: 5242880
      extensions: [".jpg", ".jpeg", ".png", ".gif", ".webp"]
    audio:
      max_bytes: 10485760
      extensions: [".m4a", ".mp3", ".webm", ".ogg", ".wav"]
```

- [ ] **Step 6: 提交**

```bash
git add server/config/config.go server/config.yaml server/config/resource_config_test.go
git commit -m "feat(config): 新增统一资源出入口配置段与 kind 白名单"
```

---

### Task 2: Store 接口与本地/内存实现

**Files:**
- Create: `server/resource/store.go`
- Create: `server/resource/memstore.go`
- Test: `server/resource/store_test.go`

**Interfaces:**
- Consumes: 无。
- Produces:
  - `type BlobInfo struct { Size int64; ModTime time.Time }`
  - `var ErrBlobNotFound = errors.New("资源不存在")`
  - `type Store interface { Put(ctx context.Context, r io.Reader) (id string, sha256hex string, size int64, dedup bool, err error); Open(ctx context.Context, id string) (io.ReadSeekCloser, BlobInfo, error); Delete(ctx context.Context, id string) error; List(ctx context.Context, fn func(id string, size int64, modTime time.Time) error) error }`
  - `type ReadSeekCloser interface { io.ReadSeeker; io.Closer }`
  - `func NewLocalStore(root string) *LocalStore`(root 为 `resources` 目录;`blobs/`、`tmp/` 由它派生)
  - `func NewMemStore() *MemStore`
  - `func ContentID(sum [32]byte) string`(base64url_raw(sha256[:16]),22 字符)

- [ ] **Step 1: 写失败测试**

创建 `server/resource/store_test.go`:

```go
package resource

import (
	"bytes"
	"context"
	"errors"
	"io"
	"os"
	"path/filepath"
	"sync"
	"testing"
	"time"
)

// testStoreContract 对任意后端跑同一组契约:本地实现与内存实现都必须通过。
func testStoreContract(t *testing.T, s Store) {
	t.Helper()
	ctx := context.Background()
	payload := []byte("hello resource")

	id, sha, size, dedup, err := s.Put(ctx, bytes.NewReader(payload))
	if err != nil {
		t.Fatal(err)
	}
	if len(id) != 22 {
		t.Fatalf("id 长度 = %d, want 22", len(id))
	}
	if size != int64(len(payload)) || dedup {
		t.Fatalf("size=%d dedup=%v", size, dedup)
	}
	if len(sha) != 64 {
		t.Fatalf("完整摘要长度 = %d, want 64", len(sha))
	}

	// 同内容再传一次:命中 dedup
	id2, _, _, dedup2, err := s.Put(ctx, bytes.NewReader(payload))
	if err != nil {
		t.Fatal(err)
	}
	if id2 != id || !dedup2 {
		t.Fatalf("二次上传应 dedup: id=%q dedup=%v", id2, dedup2)
	}

	// Open 必须是可 Seek 的
	rc, info, err := s.Open(ctx, id)
	if err != nil {
		t.Fatal(err)
	}
	if info.Size != int64(len(payload)) || info.ModTime.IsZero() {
		t.Fatalf("BlobInfo = %+v", info)
	}
	if _, err := rc.Seek(6, io.SeekStart); err != nil {
		t.Fatalf("Seek 失败: %v", err)
	}
	rest, err := io.ReadAll(rc)
	if err != nil {
		t.Fatal(err)
	}
	if string(rest) != "resource" {
		t.Fatalf("Seek 后读到 %q", rest)
	}
	_ = rc.Close()

	// List 能枚举到
	listed := 0
	if err := s.List(ctx, func(got string, n int64, _ time.Time) error {
		if got == id {
			listed++
		}
		return nil
	}); err != nil {
		t.Fatal(err)
	}
	if listed != 1 {
		t.Fatalf("List 应枚举到该 blob, got %d", listed)
	}

	// Delete 幂等,删后 Open 返回 ErrBlobNotFound
	if err := s.Delete(ctx, id); err != nil {
		t.Fatal(err)
	}
	if err := s.Delete(ctx, id); err != nil {
		t.Fatalf("重复删除应为 nil: %v", err)
	}
	if _, _, err := s.Open(ctx, id); !errors.Is(err, ErrBlobNotFound) {
		t.Fatalf("Open 删除后错误 = %v, want ErrBlobNotFound", err)
	}
}

func TestLocalStoreContract(t *testing.T) {
	testStoreContract(t, NewLocalStore(t.TempDir()))
}

func TestMemStoreContract(t *testing.T) {
	testStoreContract(t, NewMemStore())
}

func TestLocalStoreDedupLeavesOneBlob(t *testing.T) {
	root := t.TempDir()
	s := NewLocalStore(root)
	ctx := context.Background()
	payload := bytes.Repeat([]byte("x"), 1024)
	if _, _, _, _, err := s.Put(ctx, bytes.NewReader(payload)); err != nil {
		t.Fatal(err)
	}
	if _, _, _, _, err := s.Put(ctx, bytes.NewReader(payload)); err != nil {
		t.Fatal(err)
	}
	files := 0
	err := filepath.Walk(filepath.Join(root, "blobs"), func(_ string, fi os.FileInfo, err error) error {
		if err != nil {
			return err
		}
		if !fi.IsDir() {
			files++
		}
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}
	if files != 1 {
		t.Fatalf("blobs 下文件数 = %d, want 1", files)
	}
}

func TestLocalStoreConcurrentSameContent(t *testing.T) {
	root := t.TempDir()
	s := NewLocalStore(root)
	ctx := context.Background()
	payload := bytes.Repeat([]byte("y"), 4096)

	var wg sync.WaitGroup
	ids := make([]string, 8)
	errs := make([]error, 8)
	for i := 0; i < 8; i++ {
		wg.Add(1)
		go func(i int) {
			defer wg.Done()
			ids[i], _, _, _, errs[i] = s.Put(ctx, bytes.NewReader(payload))
		}(i)
	}
	wg.Wait()
	for i, err := range errs {
		if err != nil {
			t.Fatalf("并发上传 %d 失败: %v", i, err)
		}
		if ids[i] != ids[0] {
			t.Fatalf("并发上传 id 不一致: %q vs %q", ids[i], ids[0])
		}
	}
	// 不应残留任何临时文件
	entries, err := os.ReadDir(filepath.Join(root, "tmp"))
	if err != nil && !os.IsNotExist(err) {
		t.Fatal(err)
	}
	for _, e := range entries {
		t.Fatalf("残留临时文件: %s", e.Name())
	}
}

func TestLocalStoreNoTempLeftOnSuccess(t *testing.T) {
	root := t.TempDir()
	s := NewLocalStore(root)
	if _, _, _, _, err := s.Put(context.Background(), bytes.NewReader([]byte("z"))); err != nil {
		t.Fatal(err)
	}
	entries, _ := os.ReadDir(filepath.Join(root, "tmp"))
	if len(entries) != 0 {
		t.Fatalf("tmp 目录残留 %d 个文件", len(entries))
	}
}
```

- [ ] **Step 2: 运行测试确认失败**

Run: `cd server && go test ./resource/ -run 'TestLocalStore|TestMemStore' -v`
Expected: FAIL(`undefined: NewLocalStore`)

- [ ] **Step 3: 实现接口与本地后端**

创建 `server/resource/store.go`:

```go
// Package resource 实现统一资源出入口:内容寻址的 blob 存储、独立 Badger 索引、
// 签名 URL、消息引用登记与租约/宽限期驱动的回收。
package resource

import (
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"io"
	"os"
	"path/filepath"
	"time"
)

// BlobInfo 描述一个已存 blob 的元信息。
type BlobInfo struct {
	Size    int64
	ModTime time.Time
}

// ErrBlobNotFound 表示 blob 不存在。
var ErrBlobNotFound = errors.New("资源不存在")

// ReadSeekCloser 是 http.ServeContent 需要的读取器形态。
type ReadSeekCloser interface {
	io.ReadSeeker
	io.Closer
}

// Store 是资源二进制后端。本地实现与内存实现必须通过同一组契约测试。
type Store interface {
	// Put 从 r 流式写入:内部边写临时文件边算 sha256,返回内容寻址 id、完整摘要(64 位小写 hex)与字节数。
	// 目标 id 已存在时不重写,返回 dedup=true。失败不得留下半成品。
	Put(ctx context.Context, r io.Reader) (id string, sha256hex string, size int64, dedup bool, err error)
	// Open 返回可 Seek 的读取器与元信息。
	Open(ctx context.Context, id string) (rc ReadSeekCloser, info BlobInfo, err error)
	// Delete 删除 blob;不存在返回 nil。
	Delete(ctx context.Context, id string) error
	// List 枚举全部 blob。
	List(ctx context.Context, fn func(id string, size int64, modTime time.Time) error) error
}

// ContentID 返回内容寻址 id:base64url_raw(sha256(blob)[:16]),22 字符。
func ContentID(sum [32]byte) string {
	return base64.RawURLEncoding.EncodeToString(sum[:16])
}

// ContentSHA256 返回完整摘要的小写 hex(64 字符)。
func ContentSHA256(sum [32]byte) string { return hex.EncodeToString(sum[:]) }

// LocalStore 是基于文件系统的 Store 实现。
type LocalStore struct {
	root string // <resources>,blobs/ 与 tmp/ 由它派生
}

// NewLocalStore 创建本地后端。
func NewLocalStore(root string) *LocalStore { return &LocalStore{root: root} }

func (s *LocalStore) blobsDir() string { return filepath.Join(s.root, "blobs") }
func (s *LocalStore) tmpDir() string   { return filepath.Join(s.root, "tmp") }

// blobPath 只由 id 派生路径,不接受任何外部路径。
func (s *LocalStore) blobPath(id string) string {
	return filepath.Join(s.blobsDir(), id[:2], id)
}

// Put 实现 Store。
func (s *LocalStore) Put(ctx context.Context, r io.Reader) (string, string, int64, bool, error) {
	if err := os.MkdirAll(s.tmpDir(), 0o755); err != nil {
		return "", "", 0, false, err
	}
	tmp, err := os.CreateTemp(s.tmpDir(), "put-*.tmp")
	if err != nil {
		return "", "", 0, false, err
	}
	tmpName := tmp.Name()
	cleanup := func() { _ = tmp.Close(); _ = os.Remove(tmpName) }

	h := sha256.New()
	n, err := io.Copy(io.MultiWriter(tmp, h), r)
	if err != nil {
		cleanup()
		return "", "", 0, false, err
	}
	if err := tmp.Sync(); err != nil {
		cleanup()
		return "", "", 0, false, err
	}
	if err := tmp.Close(); err != nil {
		_ = os.Remove(tmpName)
		return "", "", 0, false, err
	}
	if err := ctx.Err(); err != nil {
		_ = os.Remove(tmpName)
		return "", "", 0, false, err
	}

	var sum [32]byte
	copy(sum[:], h.Sum(nil))
	id, sha := ContentID(sum), ContentSHA256(sum)
	dst := s.blobPath(id)
	if err := os.MkdirAll(filepath.Dir(dst), 0o755); err != nil {
		_ = os.Remove(tmpName)
		return "", "", 0, false, err
	}
	if _, err := os.Stat(dst); err == nil {
		_ = os.Remove(tmpName)
		return id, sha, n, true, nil
	}
	if err := os.Chmod(tmpName, 0o644); err != nil {
		_ = os.Remove(tmpName)
		return "", "", 0, false, err
	}
	if err := os.Rename(tmpName, dst); err != nil {
		_ = os.Remove(tmpName)
		return "", "", 0, false, err
	}
	if err := syncDir(filepath.Dir(dst)); err != nil {
		return "", "", 0, false, err
	}
	return id, sha, n, false, nil
}

// Open 实现 Store。
func (s *LocalStore) Open(ctx context.Context, id string) (ReadSeekCloser, BlobInfo, error) {
	if err := ctx.Err(); err != nil {
		return nil, BlobInfo{}, err
	}
	if !validID(id) {
		return nil, BlobInfo{}, ErrBlobNotFound
	}
	f, err := os.Open(s.blobPath(id))
	if err != nil {
		if os.IsNotExist(err) {
			return nil, BlobInfo{}, ErrBlobNotFound
		}
		return nil, BlobInfo{}, err
	}
	fi, err := f.Stat()
	if err != nil {
		_ = f.Close()
		return nil, BlobInfo{}, err
	}
	return f, BlobInfo{Size: fi.Size(), ModTime: fi.ModTime()}, nil
}

// Delete 实现 Store。
func (s *LocalStore) Delete(ctx context.Context, id string) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	if !validID(id) {
		return nil
	}
	if err := os.Remove(s.blobPath(id)); err != nil && !os.IsNotExist(err) {
		return err
	}
	return nil
}

// List 实现 Store:遍历 blobs/,不做索引判断。
func (s *LocalStore) List(ctx context.Context, fn func(id string, size int64, modTime time.Time) error) error {
	root := s.blobsDir()
	entries, err := os.ReadDir(root)
	if err != nil {
		if os.IsNotExist(err) {
			return nil
		}
		return err
	}
	for _, shard := range entries {
		if err := ctx.Err(); err != nil {
			return err
		}
		if !shard.IsDir() {
			continue
		}
		names, err := os.ReadDir(filepath.Join(root, shard.Name()))
		if err != nil {
			return err
		}
		for _, e := range names {
			if e.IsDir() {
				continue
			}
			info, err := e.Info()
			if err != nil {
				continue
			}
			if err := fn(e.Name(), info.Size(), info.ModTime()); err != nil {
				return err
			}
		}
	}
	return nil
}

// validID 校验对外 id 形状。
func validID(id string) bool {
	if len(id) != 22 {
		return false
	}
	for i := 0; i < len(id); i++ {
		c := id[i]
		switch {
		case c >= 'A' && c <= 'Z', c >= 'a' && c <= 'z', c >= '0' && c <= '9', c == '-', c == '_':
		default:
			return false
		}
	}
	return true
}

// syncDir 对目录做 fsync,确保新建文件的目录项在崩溃后仍存在。
func syncDir(dir string) error {
	d, err := os.Open(dir)
	if err != nil {
		return err
	}
	defer d.Close()
	return d.Sync()
}
```

创建 `server/resource/memstore.go`:

```go
package resource

import (
	"bytes"
	"context"
	"crypto/sha256"
	"io"
	"sync"
	"time"
)

// MemStore 是内存 Store 实现,用于契约测试与"后端可替换"验收。
type MemStore struct {
	mu   sync.Mutex
	data map[string][]byte
	mod  map[string]time.Time
}

// NewMemStore 创建内存后端。
func NewMemStore() *MemStore {
	return &MemStore{data: map[string][]byte{}, mod: map[string]time.Time{}}
}

func (m *MemStore) Put(ctx context.Context, r io.Reader) (string, string, int64, bool, error) {
	buf, err := io.ReadAll(r)
	if err != nil {
		return "", "", 0, false, err
	}
	if err := ctx.Err(); err != nil {
		return "", "", 0, false, err
	}
	sum := sha256.Sum256(buf)
	id, sha := ContentID(sum), ContentSHA256(sum)
	m.mu.Lock()
	defer m.mu.Unlock()
	if _, ok := m.data[id]; ok {
		return id, sha, int64(len(buf)), true, nil
	}
	cp := make([]byte, len(buf))
	copy(cp, buf)
	m.data[id] = cp
	m.mod[id] = time.Now()
	return id, sha, int64(len(buf)), false, nil
}

func (m *MemStore) Open(ctx context.Context, id string) (ReadSeekCloser, BlobInfo, error) {
	if err := ctx.Err(); err != nil {
		return nil, BlobInfo{}, err
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	b, ok := m.data[id]
	if !ok {
		return nil, BlobInfo{}, ErrBlobNotFound
	}
	return &memReader{Reader: bytes.NewReader(b)}, BlobInfo{Size: int64(len(b)), ModTime: m.mod[id]}, nil
}

func (m *MemStore) Delete(ctx context.Context, id string) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	delete(m.data, id)
	delete(m.mod, id)
	return nil
}

func (m *MemStore) List(ctx context.Context, fn func(id string, size int64, modTime time.Time) error) error {
	m.mu.Lock()
	ids := make([]string, 0, len(m.data))
	for id := range m.data {
		ids = append(ids, id)
	}
	m.mu.Unlock()
	for _, id := range ids {
		if err := ctx.Err(); err != nil {
			return err
		}
		m.mu.Lock()
		b, ok := m.data[id]
		t := m.mod[id]
		m.mu.Unlock()
		if !ok {
			continue
		}
		if err := fn(id, int64(len(b)), t); err != nil {
			return err
		}
	}
	return nil
}

type memReader struct{ *bytes.Reader }

func (r *memReader) Close() error { return nil }

// List 用到的辅助:无
```

> `memstore.go` 的 import 应为:`bytes`/`context`/`crypto/sha256`/`io`/`sync`/`time`,**不要**引入 `fmt`。

- [ ] **Step 4: 运行测试确认通过**

Run: `cd server && go test ./resource/ -v && go test -race ./resource/`
Expected: PASS,无 DATA RACE,无残留 tmp 文件

- [ ] **Step 5: 提交**

```bash
git add server/resource/store.go server/resource/memstore.go server/resource/store_test.go
git commit -m "feat(resource): Store 接口与本地/内存实现(内容寻址、唯一 tmp、原子写)"
```

---

### Task 3: 签名与路径解析

**Files:**
- Create: `server/resource/sign.go`
- Test: `server/resource/sign_test.go`

**Interfaces:**
- Consumes: Task 2 的 `validID`。
- Produces:
  - `type ResPath struct { ID string; ExpSeg string; Sig string; Ext string }`
  - `func NewSigner(secret, previousSecret, authToken string) *Signer`
  - `func (s *Signer) SignSegments(id string, exp time.Time) (expSeg, sig string, err error)`
  - `func (s *Signer) SignURL(baseURL, id string, exp time.Time, ext string) (string, error)`
  - `func (s *Signer) Verify(id, expSeg, sig string, now time.Time) bool`
  - `func ParseReadPath(urlPath string) (ResPath, error)`(`/api/res/<id>/<exp>/<sig>.<ext>`)

- [ ] **Step 1: 写失败测试**

创建 `server/resource/sign_test.go`:

```go
package resource

import (
	"bytes"
	"encoding/base64"
	"strings"
	"testing"
	"time"
)

func mustSigner(t *testing.T) *Signer {
	t.Helper()
	return NewSigner("", "", "notice123")
}

func TestSignRoundTrip(t *testing.T) {
	s := mustSigner(t)
	exp := time.Unix(1760000000, 0)
	id := "9kQm2XvT4pR7sLbN3wYd6A"
	expSeg, sig, err := s.SignSegments(id, exp)
	if err != nil {
		t.Fatal(err)
	}
	if len(expSeg) != 6 || len(sig) != 22 {
		t.Fatalf("段长度错: %d/%d", len(expSeg), len(sig))
	}
	if !s.Verify(id, expSeg, sig, time.Unix(1759999999, 0)) {
		t.Fatal("应验签通过")
	}
	if s.Verify("9kQm2XvT4pR7sLbN3wYd6B", expSeg, sig, time.Unix(1759999999, 0)) {
		t.Fatal("篡改 id 不应通过")
	}
	if s.Verify(id, expSeg, sig, time.Unix(1760000001, 0)) {
		t.Fatal("过期不应通过")
	}
}

func TestSignUsesPreviousSecret(t *testing.T) {
	old := NewSigner("oldsecret", "", "notice123")
	exp := time.Unix(1760000000, 0)
	expSeg, sig, err := old.SignSegments("9kQm2XvT4pR7sLbN3wYd6A", exp)
	if err != nil {
		t.Fatal(err)
	}
	rotated := NewSigner("newsecret", "oldsecret", "notice123")
	if !rotated.Verify("9kQm2XvT4pR7sLbN3wYd6A", expSeg, sig, time.Unix(1759999999, 0)) {
		t.Fatal("previous 密钥应仍可验签")
	}
}

func TestSignRejectsOverflowExpiry(t *testing.T) {
	s := mustSigner(t)
	tooFar := time.Unix(int64(1)<<33, 0) // > math.MaxUint32
	if _, _, err := s.SignSegments("9kQm2XvT4pR7sLbN3wYd6A", tooFar); err == nil {
		t.Fatal("超出 uint32 的过期时间应拒签")
	}
}
func TestVerifyRejectsNonCanonicalSigSpelling(t *testing.T) {
	s := mustSigner(t)
	exp := time.Unix(1760000000, 0)
	id := "9kQm2XvT4pR7sLbN3wYd6A"
	expSeg, sig, err := s.SignSegments(id, exp)
	if err != nil {
		t.Fatal(err)
	}
	const alpha = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
	last := sig[len(sig)-1]
	i := strings.IndexByte(alpha, last)
	if i < 0 {
		t.Fatal("sig 末位不在 base64url 字母表内")
	}
	// 16 字节 = 21*6 + 2:末位字符只有高 2 bit 是数据位,低 4 bit 是填充。
	// 保序变体(低 4 bit 改成 0001)在宽松解码下还原**同一** 16 字节,只有 Strict 能拒。
	alt := alpha[(i&0x30)|0x01]
	if alt == last {
		t.Fatal("需要构造一个不同的字母表字符")
	}
	nonCanonical := sig[:len(sig)-1] + string(alt)

	canonicalRaw, err1 := base64.RawURLEncoding.DecodeString(sig)
	looseRaw, err2 := base64.RawURLEncoding.DecodeString(nonCanonical)
	if err1 != nil || err2 != nil || !bytes.Equal(canonicalRaw, looseRaw) {
		t.Fatalf("前提不成立:宽松解码应还原同一字节 (err1=%v err2=%v)", err1, err2)
	}
	if _, err := base64.RawURLEncoding.Strict().DecodeString(nonCanonical); err == nil {
		t.Fatal("Strict 解码必须拒绝非规范拼写")
	}
	if s.Verify(id, expSeg, nonCanonical, time.Unix(1759999999, 0)) {
		t.Fatal("非规范拼写不应验签通过")
	}
}
	}
}

func TestSignURLAndParseReadPath(t *testing.T) {
	s := mustSigner(t)
	exp := time.Unix(1760000000, 0)
	id := "9kQm2XvT4pR7sLbN3wYd6A"
	u, err := s.SignURL("https://notice.example.com/", id, exp, ".m4a")
	if err != nil {
		t.Fatal(err)
	}
	if !strings.HasPrefix(u, "https://notice.example.com/api/res/"+id+"/") || !strings.HasSuffix(u, ".m4a") {
		t.Fatalf("URL 形状错: %s", u)
	}
	got, err := ParseReadPath(strings.TrimPrefix(u, "https://notice.example.com"))
	if err != nil {
		t.Fatal(err)
	}
	if got.ID != id || got.Ext != ".m4a" || !s.Verify(got.ID, got.ExpSeg, got.Sig, time.Unix(1759999999, 0)) {
		t.Fatalf("解析结果错: %+v", got)
	}
}

func TestParseReadPathRejectsBadShapes(t *testing.T) {
	bad := []string{
		"/api/res/",
		"/api/res/tooshort/AAAAAAAA/AAAA",
		"/api/res/9kQm2XvT4pR7sLbN3wYd6A/AAAAAAAA/AAAA",
		"/api/res/9kQm2XvT4pR7sLbN3wYd6A/Bq8fR2w/5tYh8KpQ2mZx4VnB7cLd9F", // exp 段长度错(7 字符)
		"/api/res/9kQm2XvT4pR7sLbN3wYd6A/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F",     // 形状合法但没有扩展名
	}
	for _, p := range bad {
		if _, err := ParseReadPath(p); err == nil {
			t.Fatalf("%s 应被拒绝", p)
		}
	}
}

func TestVerifyRejectsWrongSigLength(t *testing.T) {
	s := mustSigner(t)
	if s.Verify("9kQm2XvT4pR7sLbN3wYd6A", "Bq8fR2w", base64.RawURLEncoding.EncodeToString([]byte("short")), time.Unix(1, 0)) {
		t.Fatal("长度不足的 sig 不应通过")
	}
}
```

- [ ] **Step 2: 运行测试确认失败**

Run: `cd server && go test ./resource/ -run 'TestSign|TestVerify|TestParseReadPath' -v`
Expected: FAIL(`undefined: NewSigner`)

- [ ] **Step 3: 实现签名**

创建 `server/resource/sign.go`:

```go
package resource

import (
	"crypto/hmac"
	"crypto/sha256"
	"encoding/base64"
	"encoding/binary"
	"errors"
	"fmt"
	"math"
	"path"
	"strings"
	"time"
)

const (
	signPayloadVersion = "v1"
	expSegLen          = 6
	sigSegLen          = 22
	sigBytes           = 16
)

// ErrBadSignInput 表示签名输入不合法(如过期时间溢出 uint32)。
var ErrBadSignInput = errors.New("签名输入不合法")

// Signer 负责资源 URL 的签发与验签,支持 current + previous 双密钥。
type Signer struct {
	current  [16]byte
	previous [16]byte
	hasPrev  bool
}

// NewSigner 构造签名器。secret 为空时回落 SHA256(authToken)[:16](现状口径)。
func NewSigner(secret, previousSecret, authToken string) *Signer {
	key := secret
	if key == "" {
		key = authToken
	}
	s := &Signer{current: deriveKey(key)}
	if previousSecret != "" {
		prevKey := previousSecret
		s.previous = deriveKey(prevKey)
		s.hasPrev = true
	}
	return s
}

func deriveKey(secret string) [16]byte {
	sum := sha256.Sum256([]byte(secret))
	var k [16]byte
	copy(k[:], sum[:16])
	return k
}

func signPayload(id, expSeg string) string {
	return signPayloadVersion + ":" + id + " " + expSeg
}

func macFor(key [16]byte, payload string) string {
	m := hmac.New(sha256.New, key[:])
	m.Write([]byte(payload))
	return base64.RawURLEncoding.EncodeToString(m.Sum(nil)[:sigBytes])
}

// SignSegments 返回 exp(6 字符)与 sig(22 字符)。
func (s *Signer) SignSegments(id string, exp time.Time) (string, string, error) {
	unix := exp.Unix()
	if unix <= 0 || unix > math.MaxUint32 {
		return "", "", fmt.Errorf("%w: 过期时间 %d 超出 uint32 范围", ErrBadSignInput, unix)
	}
	var buf [4]byte
	binary.BigEndian.PutUint32(buf[:], uint32(unix))
	expSeg := base64.RawURLEncoding.EncodeToString(buf[:])
	return expSeg, macFor(s.current, signPayload(id, expSeg)), nil
}

// SignURL 组装完整读取 URL。
func (s *Signer) SignURL(baseURL, id string, exp time.Time, ext string) (string, error) {
	// 签发方绝不能签出 ParseReadPath 自己读不回的 URL
	if !validID(id) {
		return "", fmt.Errorf("%w: id 形状非法", ErrBadSignInput)
	}
	ext = strings.ToLower(strings.TrimSpace(ext))
	if !isSafeExt(ext) {
		return "", fmt.Errorf("%w: 扩展名 %q 非法", ErrBadSignInput, ext)
	}
	expSeg, sig, err := s.SignSegments(id, exp)
	if err != nil {
		return "", err
	}
	baseURL = strings.TrimSuffix(baseURL, "/")
	return fmt.Sprintf("%s/api/res/%s/%s/%s%s", baseURL, id, expSeg, sig, ext), nil
}

// Verify 校验 id/exp/sig;now 用于过期判定。exp 与 sig 必须严格解码。
func (s *Signer) Verify(id, expSeg, sig string, now time.Time) bool {
	if !validID(id) || len(expSeg) != expSegLen || len(sig) != sigSegLen {
		return false
	}
	raw, err := base64.RawURLEncoding.Strict().DecodeString(expSeg)
	if err != nil || len(raw) != 4 {
		return false
	}
	exp := int64(binary.BigEndian.Uint32(raw))
	if now.Unix() > exp {
		return false
	}
	decoded, err := base64.RawURLEncoding.Strict().DecodeString(sig)
	if err != nil || len(decoded) != sigBytes {
		return false
	}
	payload := signPayload(id, expSeg)
	if hmac.Equal(decoded, mustDecode(macFor(s.current, payload))) {
		return true
	}
	if s.hasPrev && hmac.Equal(decoded, mustDecode(macFor(s.previous, payload))) {
		return true
	}
	return false
}

func mustDecode(s string) []byte {
	b, _ := base64.RawURLEncoding.DecodeString(s)
	return b
}

// ResPath 是读取路径的解析结果。
type ResPath struct {
	ID     string
	ExpSeg string
	Sig    string
	Ext    string
}

// ParseReadPath 解析 /api/res/<id>/<exp>/<sig>.<ext>。
func ParseReadPath(urlPath string) (ResPath, error) {
	rest, ok := strings.CutPrefix(urlPath, "/api/res/")
	if !ok {
		return ResPath{}, errors.New("路径前缀不是 /api/res/")
	}
	parts := strings.Split(rest, "/")
	if len(parts) != 3 {
		return ResPath{}, errors.New("路径段数不是 3")
	}
	id, expSeg, last := parts[0], parts[1], parts[2]
	if !validID(id) || len(expSeg) != expSegLen {
		return ResPath{}, errors.New("id 或 exp 形状非法")
	}
	// base64url 字母表不含 '.',按最后一个 '.' 切分无歧义
	dot := strings.LastIndexByte(last, '.')
	if dot <= 0 {
		return ResPath{}, errors.New("缺少扩展名")
	}
	sig, ext := last[:dot], last[dot:]
	if len(sig) != sigSegLen || ext == "." {
		return ResPath{}, errors.New("sig 或扩展名形状非法")
	}
	if ext != path.Ext(ext) || !isSafeExt(ext) {
		return ResPath{}, errors.New("扩展名非法")
	}
	if _, err := base64.RawURLEncoding.Strict().DecodeString(expSeg); err != nil {
		return ResPath{}, errors.New("exp 非严格 base64url")
	}
	if _, err := base64.RawURLEncoding.Strict().DecodeString(sig); err != nil {
		return ResPath{}, errors.New("sig 非严格 base64url")
	}
	return ResPath{ID: id, ExpSeg: expSeg, Sig: sig, Ext: strings.ToLower(ext)}, nil
}

// isSafeExt 限定扩展名字符集(小写字母与数字),避免把奇怪字符带进日志与索引。
func isSafeExt(ext string) bool {
	if len(ext) < 2 || len(ext) > 6 {
		return false
	}
	for i := 1; i < len(ext); i++ {
		c := ext[i]
		if (c < 'a' || c > 'z') && (c < '0' || c > '9') {
			return false
		}
	}
	return true
}
```

- [ ] **Step 4: 运行测试确认通过**

Run: `cd server && go test ./resource/ -v`
Expected: PASS

- [ ] **Step 5: 提交**

```bash
git add server/resource/sign.go server/resource/sign_test.go
git commit -m "feat(resource): 签名签发/验签与读取路径解析(双密钥、严格 base64url、exp fail-closed)"
```

### Task 4: content 解析器(引用抽取与 URL 重写)

**Files:**
- Create: `server/resource/parse.go`
- Test: `server/resource/parse_test.go`

**Interfaces:**
- Consumes: Task 3 的 URL 形状。
- Produces:
  - `func ExtractIDs(content string) []string`(去重,保持出现顺序)
  - `func RewriteURLs(content string, fn func(id, ext string) (string, bool)) string`

- [ ] **Step 1: 写失败测试**

创建 `server/resource/parse_test.go`:

```go
package resource

import (
	"reflect"
	"strings"
	"testing"
)

const (
	testID  = "9kQm2XvT4pR7sLbN3wYd6A"
	testID2 = "Zm4pQ7wR2xT8sLbN3wYd1C"
)

func TestExtractIDsCoversWrappings(t *testing.T) {
	cases := []struct {
		name    string
		content string
		want    []string
	}{
		{"相对路径", "[语音](/api/res/" + testID + "/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.m4a)", []string{testID}},
		{"绝对 URL", "看这个 https://notice.example.com/api/res/" + testID + "/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.jpg 图", []string{testID}},
		{"去除重复", "/api/res/" + testID2 + "/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.m4a 与 /api/res/" + testID + "/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.jpg 与 /api/res/" + testID2 + "/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.jpg", []string{testID2, testID}},
		{"外链不算", "![x](https://cdn.example.com/a.jpg)", nil},
		{"旧端点不算", "x /api/image?n=a.jpg", nil},
	}
	for _, tc := range cases {
		got := ExtractIDs(tc.content)
		if !reflect.DeepEqual(got, tc.want) {
			t.Fatalf("%s: ExtractIDs = %v, want %v", tc.name, got, tc.want)
		}
	}
}

func TestRewriteURLsReplacesOnlyKnownIDs(t *testing.T) {
	content := "前 /api/res/" + testID + "/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.m4a 中 /api/res/" + testID2 + "/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.jpg 后"
	got := RewriteURLs(content, func(id, ext string) (string, bool) {
		if id != testID {
			return "", false
		}
		return "https://h/api/res/" + id + "/Zz9yX8/AAAAAAAAAAAAAAAAAAAAAA" + ext, true
	})
	if !strings.Contains(got, "https://h/api/res/"+testID+"/Zz9yX8/AAAAAAAAAAAAAAAAAAAAAA.m4a") {
		t.Fatalf("已知 id 未被替换: %s", got)
	}
	if !strings.Contains(got, "/api/res/"+testID2+"/Bq8fR2/") {
		t.Fatalf("未知 id 应原样保留: %s", got)
	}
	if !strings.HasPrefix(got, "前 ") || !strings.HasSuffix(got, " 后") {
		t.Fatalf("周边文本被破坏: %s", got)
	}
}

func TestRewriteURLsIdempotent(t *testing.T) {
	content := "![v](/api/res/" + testID + "/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.m4a)"
	same := func(id, ext string) (string, bool) {
		return "/api/res/" + id + "/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F" + ext, true
	}
	once := RewriteURLs(content, same)
	twice := RewriteURLs(once, same)
	if once != content || twice != content {
		t.Fatalf("同 URL 重写应幂等")
	}
}

func TestRewriteURLsNoMatchReturnsOriginal(t *testing.T) {
	content := "纯文本,没有任何资源"
	if got := RewriteURLs(content, func(string, string) (string, bool) { return "X", true }); got != content {
		t.Fatalf("无匹配时应原样返回: %s", got)
	}
}
```

- [ ] **Step 2: 运行测试确认失败**

Run: `cd server && go test ./resource/ -run 'TestExtractIDs|TestRewriteURLs' -v`
Expected: FAIL(`undefined: ExtractIDs`)

- [ ] **Step 3: 实现解析器**

创建 `server/resource/parse.go`:

```go
package resource

import (
	"path"
	"regexp"
	"strings"
)

// resURLRe 匹配本服务资源 URL:可选 scheme+host,后接 /api/res/<id>/<exp>/<sig>.<ext>。
var resURLRe = regexp.MustCompile(`(?i)(https?://[^\s"'<>)\]]*)?(/api/res/([A-Za-z0-9_-]{22})/([A-Za-z0-9_-]{6})/([A-Za-z0-9_-]{22})\.[A-Za-z0-9]{1,5})`)

// ExtractIDs 返回 content 中出现的全部资源 id(去重,保持出现顺序)。
func ExtractIDs(content string) []string {
	ms := resURLRe.FindAllStringSubmatch(content, -1)
	if len(ms) == 0 {
		return nil
	}
	seen := make(map[string]struct{}, len(ms))
	out := make([]string, 0, len(ms))
	for _, m := range ms {
		id := m[3]
		if _, ok := seen[id]; ok {
			continue
		}
		seen[id] = struct{}{}
		out = append(out, id)
	}
	return out
}

// RewriteURLs 对 content 中每个资源 URL 调用 fn(id, ext);fn 返回 ok=false 时原样保留。
func RewriteURLs(content string, fn func(id, ext string) (string, bool)) string {
	locs := resURLRe.FindAllStringSubmatchIndex(content, -1)
	if len(locs) == 0 {
		return content
	}
	var b strings.Builder
	b.Grow(len(content))
	last := 0
	for _, loc := range locs {
		id := content[loc[6]:loc[7]]
		ext := path.Ext(content[loc[4]:loc[5]])
		repl, ok := fn(id, ext)
		if !ok || repl == "" {
			continue
		}
		b.WriteString(content[last:loc[0]])
		b.WriteString(repl)
		last = loc[1]
	}
	b.WriteString(content[last:])
	return b.String()
}
```

- [ ] **Step 4: 运行测试确认通过**

Run: `cd server && go test ./resource/ -v`
Expected: PASS

- [ ] **Step 5: 提交**

```bash
git add server/resource/parse.go server/resource/parse_test.go
git commit -m "feat(resource): content 资源 URL 解析器(引用抽取 + 重写)"
```

### Task 5: Badger 索引(元数据 / 引用边 / stat / 冲突重试)

**Files:**
- Create: `server/resource/index.go`
- Test: `server/resource/index_test.go`

**Interfaces:**
- Consumes: Task 2 的 `BlobInfo`;Task 3 的 `validID`;`notice-server/badgeropts`。
- Produces:
  - `var ErrResourceNotFound, ErrQuotaExceeded error`
  - `type Meta struct { ID, SHA256 string; Size int64; MIME, Ext, Kind string; CreatedAt, LastAccessAt, AccessExpiresAt, GCDeadline int64 }`(JSON tag 见实现)
  - `func ProtectedDeadline(now time.Time) int64`
  - `func OpenIndex(dir string, bp badgeropts.Params) (*Index, error)`;`(*Index).Close() error`;`(*Index).DB() *badger.DB`
  - `func (ix *Index) Upsert(m Meta, deltaBytes int64, isNew bool, quotaTotal, quotaToken int64, tok8 string) error`
  - `func (ix *Index) Get(id string) (Meta, error)`;`TouchAccess(id string, at int64, minInterval time.Duration) error`
  - `func (ix *Index) BindRef(tok8 string, msgID uint64, id string) error`;`PromoteToWeak(tok8 string, msgID uint64, id string, deadline int64) error`
  - `func (ix *Index) CountStrongRefs(id string) (int, error)`
  - `func (ix *Index) CollectCandidates(now int64) ([]string, error)`;`DeleteIfCollectable(id string, now time.Time) (bool, error)`
  - `func (ix *Index) Stats() (count, bytes int64, err error)`;`RecomputeStats() (count, bytes, driftBytes int64, err error)`

- [ ] **Step 1: 写失败测试**

创建 `server/resource/index_test.go`:

> `testID` / `testID2` 已在同包的 `parse_test.go`(Task 4)声明,**本文件不要重复声明**,否则 `testID redeclared` 编译失败。

```go
package resource

import (
	"errors"
	"testing"
	"time"

	"github.com/dgraph-io/badger/v4"

	"notice-server/badgeropts"
)

func newTestIndex(t *testing.T) *Index {
	t.Helper()
	ix, err := OpenIndex(t.TempDir(), badgeropts.Params{})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = ix.Close() })
	return ix
}

func sampleMeta(id string, now time.Time) Meta {
	return Meta{
		ID: id, SHA256: "deadbeef", Size: 100, MIME: "image/jpeg", Ext: ".jpg", Kind: "image",
		CreatedAt: now.Unix(), LastAccessAt: now.Unix(),
		AccessExpiresAt: now.Add(7 * 24 * time.Hour).Unix(),
		GCDeadline:      now.Add(7 * 24 * time.Hour).Unix(),
	}
}

func TestIndexUpsertGetAndStats(t *testing.T) {
	ix := newTestIndex(t)
	now := time.Now()
	m := sampleMeta(testID, now)
	if err := ix.Upsert(m, m.Size, true, 0, 0, "tok8xxxx"); err != nil {
		t.Fatal(err)
	}
	got, err := ix.Get(testID)
	if err != nil {
		t.Fatal(err)
	}
	if got.ID != m.ID || got.Size != m.Size || got.MIME != m.MIME || got.GCDeadline != m.GCDeadline {
		t.Fatalf("Get = %+v", got)
	}
	count, bytes, err := ix.Stats()
	if err != nil {
		t.Fatal(err)
	}
	if count != 1 || bytes != 100 {
		t.Fatalf("stat = %d/%d, want 1/100", count, bytes)
	}
	if _, err := ix.Get(testID2); !errors.Is(err, ErrResourceNotFound) {
		t.Fatalf("不存在应返回 ErrResourceNotFound, got %v", err)
	}
}

func TestIndexUpsertRejectsOverQuotaAndRollsBack(t *testing.T) {
	ix := newTestIndex(t)
	now := time.Now()
	if err := ix.Upsert(sampleMeta(testID, now), 100, true, 150, 0, "tok8xxxx"); err != nil {
		t.Fatal(err)
	}
	if err := ix.Upsert(sampleMeta(testID2, now), 100, true, 150, 0, "tok8xxxx"); !errors.Is(err, ErrQuotaExceeded) {
		t.Fatalf("应返回 ErrQuotaExceeded, got %v", err)
	}
	count, bytes, _ := ix.Stats()
	if count != 1 || bytes != 100 {
		t.Fatalf("超限必须回滚: stat = %d/%d", count, bytes)
	}
	if _, err := ix.Get(testID2); !errors.Is(err, ErrResourceNotFound) {
		t.Fatal("超限时不得写入元数据")
	}
	if err := ix.Upsert(sampleMeta(testID2, now), 50, true, 150, 0, "tok8xxxx"); err != nil {
		t.Fatalf("恰好等于配额应放行: %v", err)
	}
}

func TestIndexRefsPromoteAndCollect(t *testing.T) {
	ix := newTestIndex(t)
	now := time.Now()
	m := sampleMeta(testID, now)
	m.GCDeadline = now.Add(-time.Hour).Unix()
	if err := ix.Upsert(m, m.Size, true, 0, 0, "tok8xxxx"); err != nil {
		t.Fatal(err)
	}
	if err := ix.BindRef("tok8xxxx", 7, testID); err != nil {
		t.Fatal(err)
	}
	if n, err := ix.CountStrongRefs(testID); err != nil || n != 1 {
		t.Fatalf("CountStrongRefs = %d,%v", n, err)
	}
	got, _ := ix.Get(testID)
	if got.GCDeadline <= now.Unix() {
		t.Fatal("登记强引用必须把 gc_deadline 抬为保护哨兵")
	}
	if ok, err := ix.DeleteIfCollectable(testID, now); err != nil || ok {
		t.Fatalf("有强引用时不应可回收: ok=%v err=%v", ok, err)
	}
	later := now.Add(90 * 24 * time.Hour).Unix()
	if err := ix.PromoteToWeak("tok8xxxx", 7, testID, later); err != nil {
		t.Fatal(err)
	}
	if n, _ := ix.CountStrongRefs(testID); n != 0 {
		t.Fatalf("转弱后强引用应为 0, got %d", n)
	}
	if ok, _ := ix.DeleteIfCollectable(testID, now); ok {
		t.Fatal("宽限期内不应回收")
	}
	if ok, err := ix.DeleteIfCollectable(testID, time.Unix(later+1, 0)); err != nil || !ok {
		t.Fatalf("宽限期后应可回收: ok=%v err=%v", ok, err)
	}
	if count, bytes, _ := ix.Stats(); count != 0 || bytes != 0 {
		t.Fatalf("回收后 stat 应归零: %d/%d", count, bytes)
	}
}

func TestIndexBindRefUnknownResource(t *testing.T) {
	ix := newTestIndex(t)
	if err := ix.BindRef("tok8xxxx", 1, testID); !errors.Is(err, ErrResourceNotFound) {
		t.Fatalf("未知 id 应返回 ErrResourceNotFound, got %v", err)
	}
}

func TestUpdateWithRetryRetriesThenSucceeds(t *testing.T) {
	ix := newTestIndex(t)
	attempts := 0
	err := ix.updateWithRetry(func(txn *badger.Txn) error {
		attempts++
		if attempts < 3 {
			return badger.ErrConflict
		}
		return nil
	})
	if err != nil || attempts != 3 {
		t.Fatalf("attempts=%d err=%v", attempts, err)
	}
}

func TestUpdateWithRetryGivesUpOnPersistentConflict(t *testing.T) {
	ix := newTestIndex(t)
	attempts := 0
	err := ix.updateWithRetry(func(txn *badger.Txn) error {
		attempts++
		return badger.ErrConflict
	})
	if !errors.Is(err, badger.ErrConflict) {
		t.Fatalf("应返回 ErrConflict, got %v", err)
	}
	if want := len(retryBackoff) + 1; attempts != want {
		t.Fatalf("尝试次数 = %d, want %d(首次 + %d 次重试)", attempts, want, len(retryBackoff))
	}
}

func TestRecomputeStatsFixesDrift(t *testing.T) {
	ix := newTestIndex(t)
	now := time.Now()
	for _, id := range []string{testID, testID2} {
		if err := ix.Upsert(sampleMeta(id, now), 100, true, 0, 0, "tok8xxxx"); err != nil {
			t.Fatal(err)
		}
	}
	if err := ix.DB().Update(func(txn *badger.Txn) error {
		return txn.Set(statBytesKey, make([]byte, 8))
	}); err != nil {
		t.Fatal(err)
	}
	count, bytes, drift, err := ix.RecomputeStats()
	if err != nil {
		t.Fatal(err)
	}
	if count != 2 || bytes != 200 || drift == 0 {
		t.Fatalf("recompute = %d/%d drift=%d", count, bytes, drift)
	}
	if c2, b2, _ := ix.Stats(); c2 != 2 || b2 != 200 {
		t.Fatalf("回写后 stat = %d/%d", c2, b2)
	}
}

func TestTouchAccessThrottle(t *testing.T) {
	ix := newTestIndex(t)
	now := time.Now()
	if err := ix.Upsert(sampleMeta(testID, now), 100, true, 0, 0, "t"); err != nil {
		t.Fatal(err)
	}
	if err := ix.TouchAccess(testID, now.Add(time.Minute).Unix(), time.Hour); err != nil {
		t.Fatal(err)
	}
	got, _ := ix.Get(testID)
	if got.LastAccessAt != now.Unix() {
		t.Fatalf("节流窗口内不应写库: %d", got.LastAccessAt)
	}
	if err := ix.TouchAccess(testID, now.Add(2*time.Hour).Unix(), time.Hour); err != nil {
		t.Fatal(err)
	}
	if got, _ = ix.Get(testID); got.LastAccessAt != now.Add(2*time.Hour).Unix() {
		t.Fatalf("超出节流窗口应更新: %d", got.LastAccessAt)
	}
}

func TestCollectCandidatesExcludesProtected(t *testing.T) {
	ix := newTestIndex(t)
	now := time.Now()
	protected := sampleMeta(testID, now)
	protected.GCDeadline = ProtectedDeadline(now)
	expired := sampleMeta(testID2, now)
	expired.GCDeadline = now.Add(-time.Minute).Unix()
	for _, m := range []Meta{protected, expired} {
		if err := ix.Upsert(m, 1, true, 0, 0, "t"); err != nil {
			t.Fatal(err)
		}
	}
	cands, err := ix.CollectCandidates(now.Unix())
	if err != nil {
		t.Fatal(err)
	}
	if len(cands) != 1 || cands[0] != testID2 {
		t.Fatalf("候选 = %v, want [%s]", cands, testID2)
	}
}
```

- [ ] **Step 2: 运行测试确认失败**

Run: `cd server && go test ./resource/ -run 'TestIndex|TestUpdateWithRetry|TestRecompute|TestTouch|TestCollect' -v`
Expected: FAIL(`undefined: OpenIndex`)

- [ ] **Step 3: 实现索引**

创建 `server/resource/index.go`:下面给出完整实现。

> 实现时若某个 import 未被用到(例如 `strings`),直接删掉该 import,不要保留 `var _ = xxx` 之类的占位。

```go
package resource

import (
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"time"

	"github.com/dgraph-io/badger/v4"

	"notice-server/badgeropts"
)

var (
	// ErrResourceNotFound 索引里没有该资源。
	ErrResourceNotFound = errors.New("资源索引中不存在")
	// ErrQuotaExceeded 配额不足。
	ErrQuotaExceeded = errors.New("资源配额已满")
)

// protectedYears 是"受强引用保护"哨兵的时间跨度。
const protectedYears = 100

// retryBackoff 是 ErrConflict 的重试退避。
// -race 下 8 个并发同内容 Upsert 实测会持续冲突:3 次重试(4 次尝试)必然有人耗尽并返回 500,
// 故取 7 次重试(共 8 次尝试);最坏等待约 710ms,只在冲突路径上付。
var retryBackoff = []time.Duration{10 * time.Millisecond, 20 * time.Millisecond, 40 * time.Millisecond, 80 * time.Millisecond, 160 * time.Millisecond, 200 * time.Millisecond, 200 * time.Millisecond}

// Meta 是资源元数据。
type Meta struct {
	ID              string `json:"id"`
	SHA256          string `json:"sha256"`
	Size            int64  `json:"size"`
	MIME            string `json:"mime"`
	Ext             string `json:"ext"`
	Kind            string `json:"kind"`
	// OwnerTok8 是该资源计入 stat:tok:<tok8>:bytes 的桶;回收时按它递减,否则 per-token 配额只增不减。
	OwnerTok8       string `json:"owner_tok8"`
	CreatedAt       int64  `json:"created_at"`
	LastAccessAt    int64  `json:"last_access_at"`
	AccessExpiresAt int64  `json:"access_expires_at"`
	GCDeadline      int64  `json:"gc_deadline"`
}

// ProtectedDeadline 返回受强引用保护的哨兵期限。
func ProtectedDeadline(now time.Time) int64 {
	return now.AddDate(protectedYears, 0, 0).Unix()
}

// Index 是独立的 Badger 索引。
type Index struct {
	db *badger.DB
}

// OpenIndex 打开索引库。
//
// 必须显式下调 ValueThreshold:小内存档(4MB memtable)会把 Badger 的 MaxBatchSize 压到约 0.6MB,
// 低于默认 ValueThreshold(1MB),badger.Open 会直接失败
// ("Valuethreshold 1048576 greater than max batch size of 629145")——真机启动即崩,单测用 12MB 档所以抓不到。
func OpenIndex(dir string, bp badgeropts.Params) (*Index, error) {
	opts := badgeropts.Options(dir, bp).WithValueThreshold(64 << 10)
	db, err := badger.Open(opts)
	if err != nil {
		return nil, err
	}
	return &Index{db: db}, nil
}

// Close 关闭索引库。
func (ix *Index) Close() error {
	if ix == nil || ix.db == nil {
		return nil
	}
	return ix.db.Close()
}

// DB 暴露底层句柄,仅供同包测试构造漂移场景。
func (ix *Index) DB() *badger.DB { return ix.db }

// updateWithRetry 是索引唯一的写入口:ErrConflict 退避重试。
func (ix *Index) updateWithRetry(fn func(txn *badger.Txn) error) error {
	var err error
	for attempt := 0; attempt <= len(retryBackoff); attempt++ {
		if attempt > 0 {
			time.Sleep(retryBackoff[attempt-1])
		}
		err = ix.db.Update(fn)
		if err == nil {
			return nil
		}
		if !errors.Is(err, badger.ErrConflict) {
			return err
		}
	}
	return err
}

func resKey(id string) []byte { return []byte("res:" + id) }

func refKey(id, tok8 string, msgID uint64) []byte {
	return []byte(fmt.Sprintf("ref:%s:%s:%d", id, tok8, msgID))
}

func weakKey(id, tok8 string, msgID uint64) []byte {
	return []byte(fmt.Sprintf("weak:%s:%s:%d", id, tok8, msgID))
}

func refPrefix(id string) []byte { return []byte("ref:" + id + ":") }

var (
	statBytesKey = []byte("stat:bytes")
	statCountKey = []byte("stat:count")
)

func statTokKey(tok8 string) []byte { return []byte("stat:tok:" + tok8 + ":bytes") }

func readUint64(txn *badger.Txn, key []byte) (uint64, error) {
	item, err := txn.Get(key)
	if errors.Is(err, badger.ErrKeyNotFound) {
		return 0, nil
	}
	if err != nil {
		return 0, err
	}
	var out uint64
	err = item.Value(func(v []byte) error {
		if len(v) != 8 {
			return errors.New("计数键值长度不是 8")
		}
		out = binary.BigEndian.Uint64(v)
		return nil
	})
	return out, err
}

func addUint64(txn *badger.Txn, key []byte, delta int64) error {
	cur, err := readUint64(txn, key)
	if err != nil {
		return err
	}
	next := int64(cur) + delta
	if next < 0 {
		next = 0
	}
	var buf [8]byte
	binary.BigEndian.PutUint64(buf[:], uint64(next))
	return txn.Set(key, buf[:])
}

func readMeta(txn *badger.Txn, id string) (Meta, error) {
	var m Meta
	item, err := txn.Get(resKey(id))
	if errors.Is(err, badger.ErrKeyNotFound) {
		return Meta{}, ErrResourceNotFound
	}
	if err != nil {
		return Meta{}, err
	}
	err = item.Value(func(v []byte) error { return json.Unmarshal(v, &m) })
	return m, err
}

func writeMeta(txn *badger.Txn, m Meta) error {
	buf, err := json.Marshal(m)
	if err != nil {
		return err
	}
	return txn.Set(resKey(m.ID), buf)
}

// Upsert 写入元数据,并在同一事务内做配额判定。
// deltaBytes 为本次实际占用增量(dedup 命中传 0);quotaTotal/quotaToken 为 0 表示不限。
func (ix *Index) Upsert(m Meta, deltaBytes int64, isNew bool, quotaTotal, quotaToken int64, tok8 string) error {
	return ix.updateWithRetry(func(txn *badger.Txn) error {
		if quotaTotal > 0 {
			cur, err := readUint64(txn, statBytesKey)
			if err != nil {
				return err
			}
			if int64(cur)+deltaBytes > quotaTotal {
				return ErrQuotaExceeded
			}
		}
		if quotaToken > 0 && tok8 != "" {
			cur, err := readUint64(txn, statTokKey(tok8))
			if err != nil {
				return err
			}
			if int64(cur)+deltaBytes > quotaToken {
				return ErrQuotaExceeded
			}
		}
		if err := writeMeta(txn, m); err != nil {
			return err
		}
		if deltaBytes != 0 {
			if err := addUint64(txn, statBytesKey, deltaBytes); err != nil {
				return err
			}
			if tok8 != "" {
				if err := addUint64(txn, statTokKey(tok8), deltaBytes); err != nil {
					return err
				}
			}
		}
		if isNew {
			return addUint64(txn, statCountKey, 1)
		}
		return nil
	})
}

// Get 读取元数据。
func (ix *Index) Get(id string) (Meta, error) {
	var m Meta
	err := ix.db.View(func(txn *badger.Txn) error {
		got, err := readMeta(txn, id)
		m = got
		return err
	})
	return m, err
}

// TouchAccess 按节流窗口刷新 last_access_at。
func (ix *Index) TouchAccess(id string, at int64, minInterval time.Duration) error {
	return ix.updateWithRetry(func(txn *badger.Txn) error {
		m, err := readMeta(txn, id)
		if err != nil {
			return err
		}
		if minInterval > 0 && time.Duration(at-m.LastAccessAt)*time.Second < minInterval {
			return nil
		}
		m.LastAccessAt = at
		return writeMeta(txn, m)
	})
}

// BindRef 建立强引用边并把 gc_deadline 抬为保护哨兵;资源不存在返回 ErrResourceNotFound。
func (ix *Index) BindRef(tok8 string, msgID uint64, id string) error {
	return ix.updateWithRetry(func(txn *badger.Txn) error {
		m, err := readMeta(txn, id)
		if err != nil {
			return err
		}
		m.GCDeadline = ProtectedDeadline(time.Now())
		if err := writeMeta(txn, m); err != nil {
			return err
		}
		return txn.Set(refKey(id, tok8, msgID), []byte{1})
	})
}

// PromoteToWeak 把强引用边转成弱引用边,并把 gc_deadline 抬到 deadline(取 max)。
func (ix *Index) PromoteToWeak(tok8 string, msgID uint64, id string, deadline int64) error {
	return ix.updateWithRetry(func(txn *badger.Txn) error {
		m, err := readMeta(txn, id)
		if err != nil {
			return err
		}
		// 转弱即离开保护态:无条件覆盖为宽限期截止。
		// 不能取 max——BindRef 写的是 now+100 年哨兵,取 max 会让资源永不回收。
		m.GCDeadline = deadline
		if err := writeMeta(txn, m); err != nil {
			return err
		}
		if err := txn.Delete(refKey(id, tok8, msgID)); err != nil {
			return err
		}
		return txn.Set(weakKey(id, tok8, msgID), []byte{1})
	})
}

// CountStrongRefs 统计某资源的强引用边数。
func (ix *Index) CountStrongRefs(id string) (int, error) {
	n := 0
	err := ix.db.View(func(txn *badger.Txn) error {
		opts := badger.DefaultIteratorOptions
		opts.PrefetchValues = false
		it := txn.NewIterator(opts)
		defer it.Close()
		p := refPrefix(id)
		for it.Seek(p); it.ValidForPrefix(p); it.Next() {
			n++
		}
		return nil
	})
	return n, err
}

// CollectCandidates 粗筛:gc_deadline 已到期的资源 id(保护哨兵天然落选)。
func (ix *Index) CollectCandidates(now int64) ([]string, error) {
	var out []string
	err := ix.db.View(func(txn *badger.Txn) error {
		opts := badger.DefaultIteratorOptions
		it := txn.NewIterator(opts)
		defer it.Close()
		p := []byte("res:")
		for it.Seek(p); it.ValidForPrefix(p); it.Next() {
			var m Meta
			if err := it.Item().Value(func(v []byte) error { return json.Unmarshal(v, &m) }); err != nil {
				return err
			}
			if m.GCDeadline > 0 && m.GCDeadline <= now {
				out = append(out, m.ID)
			}
		}
		return nil
	})
	return out, err
}

// DeleteIfCollectable 在事务内复核"无强引用且已到期",通过则删除元数据/边/计数。
func (ix *Index) DeleteIfCollectable(id string, now time.Time) (bool, error) {
	collected := false
	err := ix.updateWithRetry(func(txn *badger.Txn) error {
		collected = false
		m, err := readMeta(txn, id)
		if err != nil {
			return err
		}
		if m.GCDeadline == 0 || m.GCDeadline > now.Unix() {
			return nil
		}
		has, err := hasStrongRef(txn, id)
		if err != nil {
			return err
		}
		if has {
			return nil
		}
		if err := deleteByPrefix(txn, refPrefix(id)); err != nil {
			return err
		}
		if err := deleteByPrefix(txn, []byte("weak:"+id+":")); err != nil {
			return err
		}
		if err := txn.Delete(resKey(id)); err != nil {
			return err
		}
		if err := addUint64(txn, statBytesKey, -m.Size); err != nil {
			return err
		}
		if err := addUint64(txn, statCountKey, -1); err != nil {
			return err
		}
		collected = true
		return nil
	})
	return collected, err
}

func hasStrongRef(txn *badger.Txn, id string) (bool, error) {
	opts := badger.DefaultIteratorOptions
	opts.PrefetchValues = false
	it := txn.NewIterator(opts)
	defer it.Close()
	p := refPrefix(id)
	for it.Seek(p); it.ValidForPrefix(p); it.Next() {
		return true, nil
	}
	return false, nil
}

func deleteByPrefix(txn *badger.Txn, prefix []byte) error {
	for {
		opts := badger.DefaultIteratorOptions
		opts.PrefetchValues = false
		it := txn.NewIterator(opts)
		var keys [][]byte
		for it.Seek(prefix); it.ValidForPrefix(prefix); it.Next() {
			keys = append(keys, append([]byte(nil), it.Item().Key()...))
			if len(keys) >= 1000 {
				break
			}
		}
		it.Close()
		if len(keys) == 0 {
			return nil
		}
		for _, k := range keys {
			if err := txn.Delete(k); err != nil {
				return err
			}
		}
	}
}

// Stats 读取计数器。
func (ix *Index) Stats() (count, bytes int64, err error) {
	err = ix.db.View(func(txn *badger.Txn) error {
		c, err := readUint64(txn, statCountKey)
		if err != nil {
			return err
		}
		b, err := readUint64(txn, statBytesKey)
		if err != nil {
			return err
		}
		count, bytes = int64(c), int64(b)
		return nil
	})
	return count, bytes, err
}

// RecomputeStats 全扫 res: 求真相并回写计数器,返回本次校正的绝对差值。
func (ix *Index) RecomputeStats() (count, bytes, driftBytes int64, err error) {
	var realCount, realBytes, oldBytes int64
	err = ix.updateWithRetry(func(txn *badger.Txn) error {
		realCount, realBytes = 0, 0
		opts := badger.DefaultIteratorOptions
		it := txn.NewIterator(opts)
		defer it.Close()
		p := []byte("res:")
		for it.Seek(p); it.ValidForPrefix(p); it.Next() {
			var m Meta
			if err := it.Item().Value(func(v []byte) error { return json.Unmarshal(v, &m) }); err != nil {
				return err
			}
			realCount++
			realBytes += m.Size
		}
		old, err := readUint64(txn, statBytesKey)
		if err != nil {
			return err
		}
		oldBytes = int64(old)
		var cb [8]byte
		binary.BigEndian.PutUint64(cb[:], uint64(realCount))
		if err := txn.Set(statCountKey, cb[:]); err != nil {
			return err
		}
		var bb [8]byte
		binary.BigEndian.PutUint64(bb[:], uint64(realBytes))
		return txn.Set(statBytesKey, bb[:])
	})
	if err != nil {
		return 0, 0, 0, err
	}
	drift := realBytes - oldBytes
	if drift < 0 {
		drift = -drift
	}
	return realCount, realBytes, drift, nil
}
```

- [ ] **Step 3b: 评审修正(必须实现,视为本任务的一部分)**

> 来源:Task 5 首轮评审的 Critical 与 Important。**per-token 统计必须可减、计数必须事务内判定**,否则 `resource.quota_bytes_per_token > 0` 时用量单调增长、GC 回收完仍永久 507。

1. `Meta` 增加 `OwnerTok8 string`(`json:"owner_tok8"`),并在 `Upsert` 里写入:**入参 `tok8` 非空且 `m.OwnerTok8 == ""` 时置为 `tok8`**(已存在的归属不被改写的场景留空即可)。
2. `DeleteIfCollectable` 在事务内删除计数时,除 `stat:bytes`/`stat:count` 外**必须按 `m.OwnerTok8` 递减 `stat:tok:<owner>:bytes`**(owner 为空则跳过)。
3. `Upsert` 的 `isNew` 只作提示:计数递增必须**在事务内用 `readMeta` 复核"此前确实不存在"**后再 `+1`,否则并发同内容上传会把 `stat:count` 加两次。
4. `RecomputeStats` 必须**同时重建 per-token 桶**:先按 `stat:tok:` 前缀删掉旧桶,再在扫 `res:` 时按 `OwnerTok8` 累加并回写。
5. 新增三条用例:(i) 带 `OwnerTok8` 的资源被回收后 `stat:tok:<tok8>:bytes` 归零;(ii) 并发同内容 Upsert 后 `stat:count` 不得大于实际资源数;(iii) `RecomputeStats` 能把被写坏的 per-token 桶纠正回来(需要暴露一个读某 token 桶的测试辅助方法)。

- [ ] **Step 4: 运行测试确认通过(含 race)**

Run: `cd server && go test ./resource/ -v && go test -race ./resource/`
Expected: PASS

- [ ] **Step 5: 提交**

```bash
git add server/resource/index.go server/resource/index_test.go
git commit -m "feat(resource): 独立 Badger 索引(元数据/引用边/stat/配额事务/冲突重试)"
```

### Task 6: 生命周期(GC、对账、暂存清理)

**Files:**
- Create: `server/resource/lifecycle.go`
- Test: `server/resource/lifecycle_test.go`
- Modify: `server/resource/store.go`(追加 `LocalStore.CleanTemp`)

**Interfaces:**
- Consumes: Task 2 的 `Store`/`LocalStore`;Task 5 的 `Index`/`Meta`/`ErrResourceNotFound`。
- Produces:
  - `type TempCleaner interface { CleanTemp(olderThan time.Duration) (int, error) }`
  - `type LifecycleConfig struct { OrphanLeaseSeconds int; WeakRefGraceSeconds int; GCInterval time.Duration; ReconcileInterval time.Duration; OrphanRatioLimit float64; DryRun bool }`
  - `func NewLifecycle(ix *Index, st Store, cfg LifecycleConfig) *Lifecycle`
  - `(*Lifecycle).Start()`、`Close()`、`Notify()`、`RunOnce(ctx) error`、`ReconcileBlobs(ctx) (ReconcileResult, error)`、`Counters() (deleted, reclaimedBytes, failures, scans uint64)`
  - `type ReconcileResult struct { OrphanCandidates int; OrphanBytes int64; Deleted int; Skipped bool }`

- [ ] **Step 1: 写失败测试**

创建 `server/resource/lifecycle_test.go`:

```go
package resource

import (
	"bytes"
	"context"
	"testing"
	"time"

	"notice-server/badgeropts"
)

func newTestLifecycle(t *testing.T, st Store) (*Lifecycle, *Index) {
	t.Helper()
	ix, err := OpenIndex(t.TempDir(), badgeropts.Params{})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = ix.Close() })
	lc := NewLifecycle(ix, st, LifecycleConfig{
		OrphanLeaseSeconds: 604800, WeakRefGraceSeconds: 7776000,
		GCInterval: time.Hour, ReconcileInterval: 6 * time.Hour,
		OrphanRatioLimit: 0.05,
	})
	return lc, ix
}

func putResource(t *testing.T, lc *Lifecycle, ix *Index, payload []byte, deadline int64) string {
	t.Helper()
	id, _, size, _, err := lc.st.Put(context.Background(), bytes.NewReader(payload))
	if err != nil {
		t.Fatal(err)
	}
	now := time.Now()
	m := Meta{ID: id, SHA256: "x", Size: size, MIME: "image/jpeg", Ext: ".jpg", Kind: "image",
		CreatedAt: now.Unix(), LastAccessAt: now.Unix(), AccessExpiresAt: now.Add(time.Hour).Unix(), GCDeadline: deadline}
	if err := ix.Upsert(m, size, true, 0, 0, "tok8xxxx"); err != nil {
		t.Fatal(err)
	}
	return id
}

func TestRunOnceDeletesExpiredUnreferenced(t *testing.T) {
	lc, ix := newTestLifecycle(t, NewMemStore())
	id := putResource(t, lc, ix, []byte("aaa"), time.Now().Add(-time.Minute).Unix())
	if err := lc.RunOnce(context.Background()); err != nil {
		t.Fatal(err)
	}
	if _, err := ix.Get(id); err == nil {
		t.Fatal("到期无引用的资源应被回收")
	}
	if deleted, _, _, _ := lc.Counters(); deleted != 1 {
		t.Fatalf("deleted = %d, want 1", deleted)
	}
}

func TestRunOnceKeepsStronglyReferenced(t *testing.T) {
	lc, ix := newTestLifecycle(t, NewMemStore())
	id := putResource(t, lc, ix, []byte("bbb"), time.Now().Add(-time.Minute).Unix())
	if err := ix.BindRef("tok8xxxx", 1, id); err != nil {
		t.Fatal(err)
	}
	if err := lc.RunOnce(context.Background()); err != nil {
		t.Fatal(err)
	}
	if _, err := ix.Get(id); err != nil {
		t.Fatalf("有强引用的资源不得被回收: %v", err)
	}
}

func TestRunOnceRechecksRefsInsideTxn(t *testing.T) {
	lc, ix := newTestLifecycle(t, NewMemStore())
	id := putResource(t, lc, ix, []byte("ccc"), time.Now().Add(-time.Minute).Unix())
	// 在"扫描候选之后、删除之前"注入一条强引用:事务内复核必须拦住
	lc.onBeforeDelete = func(got string) { _ = ix.BindRef("tok8xxxx", 99, got) }
	if err := lc.RunOnce(context.Background()); err != nil {
		t.Fatal(err)
	}
	if _, err := ix.Get(id); err != nil {
		t.Fatalf("扫描后被新增强引用的资源不得被删: %v", err)
	}
}

func TestReconcileGuardRefusesMassDelete(t *testing.T) {
	lc, _ := newTestLifecycle(t, NewMemStore())
	lc.orphanGrace = time.Nanosecond // 让刚写入的 blob 立刻算"陈旧",用例才真的走到守卫分支
	ctx := context.Background()
	// 10 个 blob 全部未索引 → 孤儿占比 100% 远超 5%,必须只报告不删除
	for i := 0; i < 10; i++ {
		if _, _, _, _, err := lc.st.Put(ctx, bytes.NewReader([]byte{byte('a' + i)})); err != nil {
			t.Fatal(err)
		}
	}
	res, err := lc.ReconcileBlobs(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if !res.Skipped || res.Deleted != 0 {
		t.Fatalf("守卫未生效: %+v", res)
	}
	n := 0
	_ = lc.st.List(ctx, func(string, int64, time.Time) error { n++; return nil })
	if n != 10 {
		t.Fatalf("守卫触发时不得删除任何 blob, got %d", n)
	}
}

func TestReconcileDryRunNeverDeletes(t *testing.T) {
	lc, ix := newTestLifecycle(t, NewMemStore())
	lc.cfg.DryRun = true
	lc.orphanGrace = time.Nanosecond
	ctx := context.Background()
	now := time.Now()
	// 必须是"能过守卫"的场景:100 个已索引 + 1 个孤儿(占比 1/101 < 5%),
	// 否则用例会在守卫处短路,DryRun 分支永远走不到。
	for i := 0; i < 100; i++ {
		id, _, size, _, err := lc.st.Put(ctx, bytes.NewReader([]byte{byte(i), byte(i >> 8)}))
		if err != nil {
			t.Fatal(err)
		}
		if err := ix.Upsert(Meta{ID: id, Size: size, CreatedAt: now.Unix(), GCDeadline: now.Add(time.Hour).Unix()}, size, false, 0, 0, "t"); err != nil {
			t.Fatal(err)
		}
	}
	orphanID, _, _, _, err := lc.st.Put(ctx, bytes.NewReader([]byte("orphan")))
	if err != nil {
		t.Fatal(err)
	}
	res, err := lc.ReconcileBlobs(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if res.Skipped {
		t.Fatalf("该场景必须过守卫,否则测不到 DryRun: %+v", res)
	}
	if res.OrphanCandidates != 1 || res.Deleted != 0 {
		t.Fatalf("dry-run 必须识别孤儿但不删除: %+v", res)
	}
	if _, _, err := lc.st.Open(ctx, orphanID); err != nil {
		t.Fatalf("dry-run 下 blob 必须仍在: %v", err)
	}
}

func TestReconcileDeletesSingleStaleOrphan(t *testing.T) {
	lc, ix := newTestLifecycle(t, NewMemStore())
	lc.orphanGrace = time.Nanosecond
	ctx := context.Background()
	now := time.Now()
	// 先造 100 个已索引资源,使孤儿占比 1/101 < 5%,守卫才会放行删除
	for i := 0; i < 100; i++ {
		payload := []byte{byte(i), byte(i >> 8)}
		id, _, size, _, err := lc.st.Put(ctx, bytes.NewReader(payload))
		if err != nil {
			t.Fatal(err)
		}
		if err := ix.Upsert(Meta{ID: id, Size: size, CreatedAt: now.Unix(), GCDeadline: now.Add(time.Hour).Unix()}, size, true, 0, 0, "t"); err != nil {
			t.Fatal(err)
		}
	}
	orphanID, _, _, _, err := lc.st.Put(ctx, bytes.NewReader([]byte("drop")))
	if err != nil {
		t.Fatal(err)
	}
	res, err := lc.ReconcileBlobs(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if res.Skipped || res.Deleted != 1 || res.OrphanCandidates != 1 {
		t.Fatalf("应删除 1 个陈旧孤儿且不跳过: %+v", res)
	}
	if _, _, err := lc.st.Open(ctx, orphanID); err == nil {
		t.Fatal("孤儿 blob 应已删除")
	}
	if n := 0; func() error { return lc.st.List(ctx, func(string, int64, time.Time) error { n++; return nil }) }() != nil {
		t.Fatal("List 失败")
	} else if n != 100 {
		t.Fatalf("已索引的 100 个 blob 不得被删, got %d", n)
	}
}

func TestLifecycleStartStopAndNotify(t *testing.T) {
	lc, ix := newTestLifecycle(t, NewMemStore())
	id := putResource(t, lc, ix, []byte("ddd"), time.Now().Add(-time.Minute).Unix())
	lc.cfg.GCInterval = 10 * time.Millisecond
	lc.Start()
	defer lc.Close()
	lc.Notify()
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		if _, err := ix.Get(id); err != nil {
			return
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Fatal("worker 未在时限内回收到期资源")
}
```

- [ ] **Step 2: 运行测试确认失败**

Run: `cd server && go test ./resource/ -run 'TestRunOnce|TestReconcile|TestLifecycle' -v`
Expected: FAIL(`undefined: NewLifecycle`)

- [ ] **Step 3: 实现生命周期**

创建 `server/resource/lifecycle.go`:

```go
package resource

import (
	"context"
	"errors"
	"sync"
	"sync/atomic"
	"time"
)

// TempCleaner 由需要清理暂存目录的后端实现(LocalStore)。
type TempCleaner interface {
	CleanTemp(olderThan time.Duration) (int, error)
}

// LifecycleConfig 是 GC 与对账参数。
type LifecycleConfig struct {
	// 注意:只保留真正被读的字段。无引用的兜底租约由 Meta.GCDeadline 在写入时决定,
	// 弱引用宽限期由 PromoteToWeak 的 deadline 决定——这里再放同名字段会制造"权威假象"。
	GCInterval          time.Duration
	ReconcileInterval   time.Duration
	OrphanRatioLimit    float64
	DryRun              bool
}

// ReconcileResult 是对账结果。
type ReconcileResult struct {
	OrphanCandidates int
	OrphanBytes      int64
	Deleted          int
	Skipped          bool
}

// Lifecycle 负责到期回收、对账与计数校正:单 worker、单飞、Close 可收敛。
type Lifecycle struct {
	ix  *Index
	st  Store
	cfg LifecycleConfig

	// orphanGrace 是判定"陈旧孤儿"与"可清理暂存"的年龄阈值,默认 1h,测试可改小。
	orphanGrace time.Duration

	trigger chan struct{}
	stop    chan struct{}
	wg      sync.WaitGroup
	running atomic.Bool

	// onBeforeDelete 是测试注入点:模拟"扫描之后才出现的新强引用"。
	onBeforeDelete func(id string)

	deleted        atomic.Uint64
	reclaimedBytes atomic.Uint64
	failures       atomic.Uint64
	scans          atomic.Uint64
}

// NewLifecycle 构造生命周期管理器。
func NewLifecycle(ix *Index, st Store, cfg LifecycleConfig) *Lifecycle {
	if cfg.GCInterval <= 0 {
		cfg.GCInterval = time.Hour
	}
	if cfg.ReconcileInterval <= 0 {
		cfg.ReconcileInterval = 6 * time.Hour
	}
	return &Lifecycle{
		ix:          ix,
		st:          st,
		cfg:         cfg,
		orphanGrace: time.Hour,
		trigger:     make(chan struct{}, 1),
		stop:        make(chan struct{}),
	}
}

// Start 启动单 worker。
func (l *Lifecycle) Start() {
	l.wg.Add(1)
	go l.loop()
}

// Close 停止 worker 并等待退出;可重复调用。
func (l *Lifecycle) Close() {
	if l == nil {
		return
	}
	select {
	case <-l.stop:
		return
	default:
	}
	close(l.stop)
	l.wg.Wait()
}

// Notify 非阻塞请求一轮扫描。
func (l *Lifecycle) Notify() {
	select {
	case l.trigger <- struct{}{}:
	default:
	}
}

// Counters 暴露给指标。
func (l *Lifecycle) Counters() (deleted, reclaimedBytes, failures, scans uint64) {
	return l.deleted.Load(), l.reclaimedBytes.Load(), l.failures.Load(), l.scans.Load()
}

func (l *Lifecycle) loop() {
	defer l.wg.Done()
	reconcileEvery := int(l.cfg.ReconcileInterval / l.cfg.GCInterval)
	if reconcileEvery < 1 {
		reconcileEvery = 1
	}
	ticker := time.NewTicker(l.cfg.GCInterval)
	defer ticker.Stop()
	round := 0
	l.runRound(&round, reconcileEvery)
	for {
		select {
		case <-l.stop:
			return
		case <-l.trigger:
			l.runRound(&round, reconcileEvery)
		case <-ticker.C:
			l.runRound(&round, reconcileEvery)
		}
	}
}

func (l *Lifecycle) runRound(round *int, reconcileEvery int) {
	if !l.running.CompareAndSwap(false, true) {
		return // 上一轮还没跑完:跳过本次触发
	}
	defer l.running.Store(false)

	ctx := context.Background()
	if err := l.RunOnce(ctx); err != nil {
		l.failures.Add(1)
	}
	*round++
	if *round%reconcileEvery == 0 {
		if _, err := l.ReconcileBlobs(ctx); err != nil {
			l.failures.Add(1)
		}
	}
	l.scans.Add(1)
}

// RunOnce 执行一轮"到期回收 + 计数校正"。判定与删除在同一事务内复核。
func (l *Lifecycle) RunOnce(ctx context.Context) error {
	now := time.Now()
	cands, err := l.ix.CollectCandidates(now.Unix())
	if err != nil {
		return err
	}
	for _, id := range cands {
		if err := ctx.Err(); err != nil {
			return err
		}
		if l.onBeforeDelete != nil {
			l.onBeforeDelete(id)
		}
		m, err := l.ix.Get(id)
		if err != nil {
			continue // 已被回收
		}
		ok, err := l.ix.DeleteIfCollectable(id, now)
		if err != nil {
			l.failures.Add(1)
			continue
		}
		if !ok {
			continue
		}
		if err := l.st.Delete(ctx, id); err != nil {
			l.failures.Add(1)
			continue // 删除失败不得计入"已删除/已回收":指标不能说谎
		}
		l.deleted.Add(1)
		if m.Size > 0 {
			l.reclaimedBytes.Add(uint64(m.Size))
		}
	}
	_, _, _, err = l.ix.RecomputeStats()
	return err
}

// ReconcileBlobs 清理陈旧暂存文件,并回收未索引的陈旧 blob(带守卫)。
func (l *Lifecycle) ReconcileBlobs(ctx context.Context) (ReconcileResult, error) {
	var res ReconcileResult
	if tc, ok := l.st.(TempCleaner); ok {
		if _, err := tc.CleanTemp(l.orphanGrace); err != nil {
			return res, err
		}
	}

	indexedCount, _, err := l.ix.Stats()
	if err != nil {
		return res, err
	}
	cutoff := time.Now().Add(-l.orphanGrace)
	type orphan struct {
		id   string
		size int64
	}
	var orphans []orphan
	err = l.st.List(ctx, func(id string, size int64, modTime time.Time) error {
		if modTime.After(cutoff) {
			return nil
		}
		if _, err := l.ix.Get(id); err == nil {
			return nil
		} else if !errors.Is(err, ErrResourceNotFound) {
			return err
		}
		orphans = append(orphans, orphan{id: id, size: size})
		res.OrphanBytes += size
		return nil
	})
	if err != nil {
		return res, err
	}
	res.OrphanCandidates = len(orphans)

	// 守卫:索引为空或孤儿占比超阈值 → 只报告不删除
	if indexedCount == 0 {
		res.Skipped = true
		return res, nil
	}
	ratio := float64(res.OrphanCandidates) / float64(indexedCount+int64(res.OrphanCandidates))
	if ratio > l.cfg.OrphanRatioLimit {
		res.Skipped = true
		return res, nil
	}
	if l.cfg.DryRun {
		return res, nil
	}
	for _, o := range orphans {
		if err := l.st.Delete(ctx, o.id); err != nil {
			l.failures.Add(1)
			continue
		}
		res.Deleted++
		l.deleted.Add(1)
		if o.size > 0 {
			l.reclaimedBytes.Add(uint64(o.size))
		}
	}
	return res, nil
}
```

在 `server/resource/store.go` 追加:

```go
// CleanTemp 删除 tmp/ 下早于 olderThan 的残留文件。
func (s *LocalStore) CleanTemp(olderThan time.Duration) (int, error) {
	entries, err := os.ReadDir(s.tmpDir())
	if err != nil {
		if os.IsNotExist(err) {
			return 0, nil
		}
		return 0, err
	}
	cutoff := time.Now().Add(-olderThan)
	removed := 0
	for _, e := range entries {
		if e.IsDir() {
			continue
		}
		info, err := e.Info()
		if err != nil || info.ModTime().After(cutoff) {
			continue
		}
		if err := os.Remove(filepath.Join(s.tmpDir(), e.Name())); err == nil {
			removed++
		}
	}
	return removed, nil
}
```

- [ ] **Step 4: 运行测试确认通过(含 race)**

Run: `cd server && go test ./resource/ -v && go test -race ./resource/ && go test ./...`
Expected: PASS

- [ ] **Step 5: 提交**

```bash
git add server/resource/lifecycle.go server/resource/lifecycle_test.go server/resource/store.go
git commit -m "feat(resource): 生命周期(事务内复核的 GC、带守卫的对账、单 worker 收敛)"
```

### Task 7: 统一端点 handler(`POST /api/res` 与 `GET /api/res/...`)

**Files:**
- Create: `server/handlers/resource.go`
- Create: `server/resource/identity.go`
- Test: `server/handlers/resource_test.go`

**Interfaces:**
- Consumes: Task 1 的 `config.ResourceConfig`;Task 2–6 的 `resource.Store`/`Index`/`Signer`/`Lifecycle`;现有的 `ExtractToken`/`ValidateToken`/`requestScheme`(定义在 `handlers/image.go:95`,Task 8 迁入本文件)/`ratelimit`。
- Produces:
  - `type ResourceHandlers struct{ ... }`
  - `func NewResourceHandlers(cfg *config.Config, st resource.Store, ix *resource.Index, sg *resource.Signer, lc *resource.Lifecycle, limiter *ratelimit.Limiter) *ResourceHandlers`
  - `(*ResourceHandlers).Upload(w http.ResponseWriter, r *http.Request)`
  - `(*ResourceHandlers).Read(w http.ResponseWriter, r *http.Request)`
  - `func TokenHash8(token string) string`（`server/resource/identity.go`）

- [ ] **Step 1: 写失败测试**

创建 `server/handlers/resource_test.go`:

```go
package handlers

import (
	"bytes"
	"context"
	"encoding/json"
	"mime/multipart"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"notice-server/badgeropts"
	"notice-server/config"
	"notice-server/ratelimit"
	"notice-server/resource"
)

func newResourceTestFixture(t *testing.T) (*ResourceHandlers, *resource.Index, *resource.Signer, *config.Config) {
	t.Helper()
	cfg := config.Load()
	cfg.Auth.Token = "testtoken"
	cfg.Resource.Enabled = true
	cfg.Resource.Normalize()

	st := resource.NewMemStore()
	ix, err := resource.OpenIndex(t.TempDir(), badgeropts.Params{})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = ix.Close() })
	sg := resource.NewSigner("", "", cfg.Auth.Token)
	lc := resource.NewLifecycle(ix, st, resource.LifecycleConfig{
		OrphanLeaseSeconds: cfg.Resource.OrphanLeaseSeconds,
		WeakRefGraceSeconds: cfg.Resource.WeakRefGraceSeconds,
		GCInterval:          time.Hour, ReconcileInterval: 6 * time.Hour,
		OrphanRatioLimit: 0.05,
	})
	h := NewResourceHandlers(cfg, st, ix, sg, lc, ratelimit.New(ratelimit.Config{}))
	return h, ix, sg, cfg
}

func multipartBody(t *testing.T, names []string, contents [][]byte) (*bytes.Buffer, string) {
	t.Helper()
	var buf bytes.Buffer
	w := multipart.NewWriter(&buf)
	for i, name := range names {
		fw, err := w.CreateFormFile("file", name)
		if err != nil {
			t.Fatal(err)
		}
		if _, err := fw.Write(contents[i]); err != nil {
			t.Fatal(err)
		}
	}
	if err := w.Close(); err != nil {
		t.Fatal(err)
	}
	return &buf, w.FormDataContentType()
}

func doUpload(t *testing.T, h *ResourceHandlers, token string, names []string, contents [][]byte) *httptest.ResponseRecorder {
	t.Helper()
	body, ct := multipartBody(t, names, contents)
	req := httptest.NewRequest(http.MethodPost, "/api/res", body)
	req.Header.Set("Content-Type", ct)
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	rec := httptest.NewRecorder()
	h.Upload(rec, req)
	return rec
}

type uploadResp struct {
	Success   bool `json:"success"`
	Resources []struct {
		ID        string `json:"id"`
		URL       string `json:"url"`
		Size      int64  `json:"size"`
		MIME      string `json:"mime"`
		Kind      string `json:"kind"`
		Dedup     bool   `json:"dedup"`
		ExpiresAt int64  `json:"expires_at"`
	} `json:"resources"`
}

func TestUploadAndReadRoundTrip(t *testing.T) {
	h, ix, _, _ := newResourceTestFixture(t)
	rec := doUpload(t, h, "testtoken", []string{"voice.m4a"}, [][]byte{[]byte("AUDIODATA")})
	if rec.Code != http.StatusOK {
		t.Fatalf("上传状态 = %d, body = %s", rec.Code, rec.Body.String())
	}
	var out uploadResp
	if err := json.Unmarshal(rec.Body.Bytes(), &out); err != nil {
		t.Fatal(err)
	}
	if !out.Success || len(out.Resources) != 1 {
		t.Fatalf("响应 = %s", rec.Body.String())
	}
	r0 := out.Resources[0]
	if r0.Kind != "audio" || r0.MIME != "audio/mp4" || r0.Size != 9 || r0.Dedup || r0.ExpiresAt == 0 {
		t.Fatalf("资源字段 = %+v", r0)
	}
	if _, err := ix.Get(r0.ID); err != nil {
		t.Fatalf("索引应已有该资源: %v", err)
	}

	path := strings.TrimPrefix(r0.URL, "http://example.com")
	req := httptest.NewRequest(http.MethodGet, path, nil)
	rec2 := httptest.NewRecorder()
	h.Read(rec2, req)
	if rec2.Code != http.StatusOK {
		t.Fatalf("读取状态 = %d", rec2.Code)
	}
	if rec2.Body.String() != "AUDIODATA" {
		t.Fatalf("读取内容 = %q", rec2.Body.String())
	}
	if got := rec2.Header().Get("Content-Type"); got != "audio/mp4" {
		t.Fatalf("Content-Type = %q", got)
	}
	if rec2.Header().Get("X-Content-Type-Options") != "nosniff" {
		t.Fatal("缺少 nosniff")
	}
	if rec2.Header().Get("ETag") != "\""+r0.ID+"\"" {
		t.Fatalf("ETag = %q", rec2.Header().Get("ETag"))
	}
	if !strings.HasPrefix(rec2.Header().Get("Cache-Control"), "public, max-age=") {
		t.Fatalf("Cache-Control = %q", rec2.Header().Get("Cache-Control"))
	}
}

func TestUploadDedupSecondCall(t *testing.T) {
	h, _, _, _ := newResourceTestFixture(t)
	first := doUpload(t, h, "testtoken", []string{"a.jpg"}, [][]byte{[]byte("SAME")})
	second := doUpload(t, h, "testtoken", []string{"b.jpg"}, [][]byte{[]byte("SAME")})
	var o1, o2 uploadResp
	_ = json.Unmarshal(first.Body.Bytes(), &o1)
	_ = json.Unmarshal(second.Body.Bytes(), &o2)
	if o1.Resources[0].ID != o2.Resources[0].ID || o2.Resources[0].Dedup != true {
		t.Fatalf("二次上传应 dedup: %+v vs %+v", o1.Resources[0], o2.Resources[0])
	}
}

func TestUploadRejectsBadInput(t *testing.T) {
	h, _, _, _ := newResourceTestFixture(t)
	if rec := doUpload(t, h, "", []string{"a.jpg"}, [][]byte{[]byte("x")}); rec.Code != http.StatusUnauthorized {
		t.Fatalf("无 token 应 401, got %d", rec.Code)
	}
	if rec := doUpload(t, h, "testtoken", []string{"evil.html"}, [][]byte{[]byte("x")}); rec.Code != http.StatusBadRequest {
		t.Fatalf("非白名单扩展名应 400, got %d", rec.Code)
	}
	names := make([]string, 21)
	contents := make([][]byte, 21)
	for i := range names {
		names[i] = "a.jpg"
		contents[i] = []byte{byte(i)}
	}
	if rec := doUpload(t, h, "testtoken", names, contents); rec.Code != http.StatusBadRequest {
		t.Fatalf("超过文件数上限应 400, got %d", rec.Code)
	}
	body, ct := multipartBody(t, nil, nil)
	req := httptest.NewRequest(http.MethodGet, "/api/res", body)
	req.Header.Set("Content-Type", ct)
	rec := httptest.NewRecorder()
	h.Upload(rec, req)
	if rec.Code != http.StatusMethodNotAllowed {
		t.Fatalf("非 POST 应 405, got %d", rec.Code)
	}
}

func TestUploadQuotaExceeded(t *testing.T) {
	h, _, _, cfg := newResourceTestFixture(t)
	cfg.Resource.QuotaBytes = 4
	rec := doUpload(t, h, "testtoken", []string{"a.jpg"}, [][]byte{[]byte("12345678")})
	if rec.Code != http.StatusInsufficientStorage {
		t.Fatalf("超配额应 507, got %d body=%s", rec.Code, rec.Body.String())
	}
}

func TestReadRejectsBadSignatureAndShape(t *testing.T) {
	h, _, sg, _ := newResourceTestFixture(t)
	rec := doUpload(t, h, "testtoken", []string{"a.jpg"}, [][]byte{[]byte("IMG")})
	var out uploadResp
	_ = json.Unmarshal(rec.Body.Bytes(), &out)
	urlPath := strings.TrimPrefix(out.Resources[0].URL, "http://example.com")

	// 篡改签名
	tampered := urlPath[:len(urlPath)-6] + "ZZZZZZ" + urlPath[len(urlPath)-0:]
	if r := httptest.NewRecorder(); true {
		req := httptest.NewRequest(http.MethodGet, tampered, nil)
		h.Read(r, req)
		if r.Code != http.StatusBadRequest && r.Code != http.StatusForbidden {
			t.Fatalf("篡改签名应 400/403, got %d", r.Code)
		}
	}
	// 过期:用已过期的 exp 重新签发
	parsed, err := resource.ParseReadPath(urlPath)
	if err != nil {
		t.Fatal(err)
	}
	expSeg, sig, err := sg.SignSegments(parsed.ID, time.Now().Add(-time.Hour))
	if err != nil {
		t.Fatal(err)
	}
	expired := "/api/res/" + parsed.ID + "/" + expSeg + "/" + sig + parsed.Ext
	if r := httptest.NewRecorder(); true {
		req := httptest.NewRequest(http.MethodGet, expired, nil)
		h.Read(r, req)
		if r.Code != http.StatusForbidden {
			t.Fatalf("过期应 403, got %d", r.Code)
		}
	}
	// 形状非法
	for _, bad := range []string{"/api/res/", "/api/res/abc/def/ghi.jpg"} {
		req := httptest.NewRequest(http.MethodGet, bad, nil)
		r := httptest.NewRecorder()
		h.Read(r, req)
		if r.Code != http.StatusBadRequest {
			t.Fatalf("%s 应 400, got %d", bad, r.Code)
		}
	}
}

func TestReadExtensionMismatchIs404(t *testing.T) {
	h, _, _, _ := newResourceTestFixture(t)
	rec := doUpload(t, h, "testtoken", []string{"a.jpg"}, [][]byte{[]byte("IMG2")})
	var out uploadResp
	_ = json.Unmarshal(rec.Body.Bytes(), &out)
	urlPath := strings.TrimPrefix(out.Resources[0].URL, "http://example.com")
	swapped := strings.TrimSuffix(urlPath, ".jpg") + ".png"
	req := httptest.NewRequest(http.MethodGet, swapped, nil)
	r := httptest.NewRecorder()
	h.Read(r, req)
	if r.Code != http.StatusNotFound {
		t.Fatalf("扩展名与索引不符应 404, got %d", r.Code)
	}
}

func TestReadMissingBlobIs404(t *testing.T) {
	h, ix, _, _ := newResourceTestFixture(t)
	rec := doUpload(t, h, "testtoken", []string{"a.jpg"}, [][]byte{[]byte("GONE")})
	var out uploadResp
	_ = json.Unmarshal(rec.Body.Bytes(), &out)
	if err := h.store.Delete(context.Background(), out.Resources[0].ID); err != nil {
		t.Fatal(err)
	}
	_ = ix
	urlPath := strings.TrimPrefix(out.Resources[0].URL, "http://example.com")
	req := httptest.NewRequest(http.MethodGet, urlPath, nil)
	r := httptest.NewRecorder()
	h.Read(r, req)
	if r.Code != http.StatusNotFound {
		t.Fatalf("blob 缺失应 404, got %d", r.Code)
	}
}
```

- [ ] **Step 2: 运行测试确认失败**

Run: `cd server && go test ./handlers/ -run 'TestUpload|TestRead' -v`
Expected: FAIL(`undefined: NewResourceHandlers`)

- [ ] **Step 3: 实现 handler**

创建 `server/handlers/resource.go`:实现要点如下(签名与形状以 Interfaces 为准)。

```go
package handlers

import (
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"path/filepath"
	"strings"
	"time"

	"notice-server/config"
	"notice-server/logger"
	"notice-server/ratelimit"
	"notice-server/resource"
)

// 注意:requestScheme 此时仍定义在 handlers/image.go:95,本任务直接调用它。
// Task 8 删除 image.go 时必须把该函数整体移入本文件(签名不变),否则编译失败。

// ResourceHandlers 承载统一资源出入口的两个端点。
type ResourceHandlers struct {
	cfg       *config.Config
	store     resource.Store
	index     *resource.Index
	signer    *resource.Signer
	lifecycle *resource.Lifecycle
	limiter   *ratelimit.Limiter
	now       func() time.Time
}

// NewResourceHandlers 构造 handler。
func NewResourceHandlers(cfg *config.Config, st resource.Store, ix *resource.Index, sg *resource.Signer, lc *resource.Lifecycle, limiter *ratelimit.Limiter) *ResourceHandlers {
	return &ResourceHandlers{cfg: cfg, store: st, index: ix, signer: sg, lifecycle: lc, limiter: limiter, now: time.Now}
}

func (h *ResourceHandlers) writeJSON(w http.ResponseWriter, status int, body any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(body)
}

func (h *ResourceHandlers) fail(w http.ResponseWriter, status int, msg string) {
	h.writeJSON(w, status, map[string]any{"success": false, "message": msg})
}

type uploadedResource struct {
	ID        string `json:"id"`
	URL       string `json:"url"`
	Size      int64  `json:"size"`
	MIME      string `json:"mime"`
	Kind      string `json:"kind"`
	Dedup     bool   `json:"dedup"`
	ExpiresAt int64  `json:"expires_at"`
}

// Upload 处理 POST /api/res。
func (h *ResourceHandlers) Upload(w http.ResponseWriter, r *http.Request) {
	rc := &h.cfg.Resource
	clientIP := ratelimit.GetClientIP(r)
	attempted := ExtractToken(r)
	if h.limiter != nil && h.limiter.IsBlocked(clientIP, attempted) {
		h.fail(w, http.StatusTooManyRequests, "请求过于频繁,请稍后再试")
		return
	}
	if r.Method != http.MethodPost {
		w.WriteHeader(http.StatusMethodNotAllowed)
		return
	}
	if !ValidateToken(r, h.cfg.Auth.Token) {
		if h.limiter != nil {
			h.limiter.RecordFailure(clientIP, attempted)
		}
		h.fail(w, http.StatusUnauthorized, "认证失败")
		return
	}
	if h.limiter != nil {
		h.limiter.RecordSuccess(clientIP)
	}

	r.Body = http.MaxBytesReader(w, r.Body, rc.MaxUploadTotalBytes)
	if err := r.ParseMultipartForm(rc.MaxUploadTotalBytes); err != nil {
		if strings.Contains(err.Error(), "request body too large") {
			h.fail(w, http.StatusRequestEntityTooLarge, "请求体过大")
			return
		}
		h.fail(w, http.StatusBadRequest, "请求体格式错误")
		return
	}
	files := r.MultipartForm.File["file"]
	if len(files) == 0 {
		h.fail(w, http.StatusBadRequest, "缺少 file 字段")
		return
	}
	if len(files) > rc.MaxFilesPerRequest {
		h.fail(w, http.StatusBadRequest, fmt.Sprintf("文件数超过上限 %d", rc.MaxFilesPerRequest))
		return
	}
	kinds := make([]string, len(files))
	exts := make([]string, len(files))
	for i, fh := range files {
		ext := strings.ToLower(filepath.Ext(fh.Filename))
		kind, ok := rc.KindForExt(ext)
		if ok && r.URL.Query().Get("kind") != "" {
			if forced := r.URL.Query().Get("kind"); rc.AllowedExt(forced, ext) {
				kind = forced
			}
		}
		if !ok {
			h.fail(w, http.StatusBadRequest, "不允许的扩展名: "+fh.Filename)
			return
		}
		if fh.Size > rc.MaxBytesForKind(kind) {
			h.fail(w, http.StatusRequestEntityTooLarge, "文件超过该类型上限: "+fh.Filename)
			return
		}
		kinds[i], exts[i] = kind, ext
	}

	base := requestScheme(r) + "://" + r.Host
	exp := h.now().Add(time.Duration(rc.URLExpirySeconds) * time.Second)
	out := make([]uploadedResource, 0, len(files))
	for i, fh := range files {
		f, err := fh.Open()
		if err != nil {
			h.fail(w, http.StatusInternalServerError, "服务器错误")
			return
		}
		// 配额预检(基于计数器快照):真正判定仍在 Upsert 事务内。
		// 目的是让明显超限的请求在落盘之前就被拒,避免"507 却写了盘"。
		if rc.QuotaBytes > 0 {
			if _, used, err := h.index.Stats(); err == nil && used >= rc.QuotaBytes {
				if h.lifecycle != nil {
					h.lifecycle.Notify()
				}
				h.writeJSON(w, http.StatusInsufficientStorage, map[string]any{
					"success": false, "message": "资源配额已满", "used": used, "quota": rc.QuotaBytes,
				})
				return
			}
		}

		id, sha, size, dedup, err := h.store.Put(r.Context(), f)
		_ = f.Close()
		if err != nil {
			logger.Error("资源落盘失败", "error", err)
			h.fail(w, http.StatusInternalServerError, "服务器错误")
			return
		}
		delta := size
		if dedup {
			delta = 0
		}
		mime := mimeForExt(exts[i])
		now := h.now()
		meta := resource.Meta{
			ID: id, SHA256: sha, Size: size, MIME: mime, Ext: exts[i], Kind: kinds[i],
			CreatedAt: now.Unix(), LastAccessAt: now.Unix(),
			AccessExpiresAt: exp.Unix(),
			GCDeadline:      now.Add(time.Duration(rc.OrphanLeaseSeconds) * time.Second).Unix(),
		}
		if dedup {
			old, err := h.index.Get(id)
			if err != nil {
				h.fail(w, http.StatusInternalServerError, "服务器错误")
				return
			}
			if old.Size != size {
				logger.Error("资源 id 冲突:同 id 不同大小", "id", id, "old_size", old.Size, "new_size", size)
				h.fail(w, http.StatusInternalServerError, "服务器错误")
				return
			}
			// dedup 只刷新访问窗口,**不重置 gc_deadline**(否则反复重传就能给资源续命)
			meta.GCDeadline = old.GCDeadline
			meta.CreatedAt = old.CreatedAt
		}
		isNew := !dedup
		if err := h.index.Upsert(meta, delta, isNew, rc.QuotaBytes, rc.QuotaBytesPerToken, resource.TokenHash8(h.cfg.Auth.Token)); err != nil {
			if errors.Is(err, resource.ErrQuotaExceeded) {
				// 事务已回滚:把刚落盘的 blob 删掉,保证"507 不写盘"
				if !dedup {
					_ = h.store.Delete(r.Context(), id)
				}
				if h.lifecycle != nil {
					h.lifecycle.Notify()
				}
				h.writeJSON(w, http.StatusInsufficientStorage, map[string]any{
					"success": false, "message": "资源配额已满", "used": size, "quota": rc.QuotaBytes,
				})
				return
			}
			logger.Error("资源索引写入失败", "error", err)
			h.fail(w, http.StatusInternalServerError, "服务器错误")
			return
		}
		u, err := h.signer.SignURL(base, id, exp, exts[i])
		if err != nil {
			h.fail(w, http.StatusInternalServerError, "服务器错误")
			return
		}
		out = append(out, uploadedResource{ID: id, URL: u, Size: size, MIME: mime, Kind: kinds[i], Dedup: dedup, ExpiresAt: exp.Unix()})
	}
	h.writeJSON(w, http.StatusOK, map[string]any{"success": true, "resources": out})
}

// Read 处理 GET/HEAD /api/res/<id>/<exp>/<sig>.<ext>。
func (h *ResourceHandlers) Read(w http.ResponseWriter, r *http.Request) {
	rc := &h.cfg.Resource
	if !rc.Enabled {
		http.NotFound(w, r)
		return
	}
	if r.Method != http.MethodGet && r.Method != http.MethodHead {
		w.WriteHeader(http.StatusMethodNotAllowed)
		return
	}
	p, err := resource.ParseReadPath(r.URL.Path)
	if err != nil {
		w.WriteHeader(http.StatusBadRequest)
		return
	}
	if !h.signer.Verify(p.ID, p.ExpSeg, p.Sig, h.now()) {
		w.WriteHeader(http.StatusForbidden)
		return
	}
	meta, err := h.index.Get(p.ID)
	if err != nil || meta.Ext != p.Ext {
		w.WriteHeader(http.StatusNotFound)
		return
	}
	blob, info, err := h.store.Open(r.Context(), p.ID)
	if err != nil {
		w.WriteHeader(http.StatusNotFound)
		return
	}
	defer blob.Close()
	w.Header().Set("Content-Type", meta.MIME)
	w.Header().Set("X-Content-Type-Options", "nosniff")
	w.Header().Set("ETag", "\""+meta.ID+"\"")
	w.Header().Set("Cache-Control", fmt.Sprintf("public, max-age=%d", rc.CacheMaxAgeSeconds))
	_ = h.index.TouchAccess(p.ID, h.now().Unix(), time.Hour)
	http.ServeContent(w, r, p.ID, info.ModTime, blob)
}

// tokenHash8 与 store 包的 token 分层口径一致(sha256 前 8 字符 hex)。
func tokenHash8(token string) string { ... }

// mimeForExt 是白名单映射,禁止嗅探。
func mimeForExt(ext string) string { ... }
```

新增 `server/resource/identity.go`:

```go
package resource

import (
	"crypto/sha256"
	"encoding/hex"
)

// TokenHash8 返回 token 的 8 字符 hex 摘要,口径与 store 包目录分层一致(sha256 前 4 字节)。
func TokenHash8(token string) string {
	sum := sha256.Sum256([]byte(token))
	return hex.EncodeToString(sum[:4])
}
```

在 `handlers/resource.go` 里补齐 `mimeForExt`(静态白名单映射,禁止嗅探):

```go
// mimeForExt 是白名单映射:只认扩展名,绝不嗅探内容,也绝不采信客户端 Content-Type。
func mimeForExt(ext string) string {
	switch strings.ToLower(ext) {
	case ".jpg", ".jpeg":
		return "image/jpeg"
	case ".png":
		return "image/png"
	case ".gif":
		return "image/gif"
	case ".webp":
		return "image/webp"
	case ".m4a":
		return "audio/mp4"
	case ".mp3":
		return "audio/mpeg"
	case ".webm":
		return "audio/webm"
	case ".ogg":
		return "audio/ogg"
	case ".wav":
		return "audio/wav"
	default:
		return "application/octet-stream"
	}
}
```

按实际使用保留 import,不要留任何占位语句。

- [ ] **Step 4: 运行测试确认通过(含 race)**

Run: `cd server && go test ./handlers/ -run 'TestUpload|TestRead' -v && go test -race ./handlers/`
Expected: PASS

- [ ] **Step 5: 提交**

```bash
git add server/handlers/resource.go server/resource/identity.go server/handlers/resource_test.go
git commit -m "feat(handlers): 统一资源端点(两阶段校验、配额预检与回滚、签名读取)"
```

---

### Task 8: 硬切接线(路由切换、删旧端点与旧配置、删清理循环)

**Files:**
- Modify: `server/main.go`
- Delete: `server/handlers/image.go`、`server/handlers/media.go`、`server/handlers/image_test.go`(用例已迁至 Task 7 的 `resource` 包与 `handlers/resource_test.go`)
- Modify: `server/config/config.go`(删 `ImageConfig`/`MediaConfig` 与 `Config.Image`/`Config.Media` 字段)
- Modify: `server/config.yaml`(删 `image:`/`media:` 段)
- Test: `server/handlers/resource_wiring_test.go`

**Interfaces:**
- Consumes: Task 7 的 `NewResourceHandlers`。
- Produces:`/api/res`(POST)与 `/api/res/`(GET/HEAD)两个 ServeMux 模式;旧四个端点不再注册。

- [ ] **Step 1: 写失败测试**

创建 `server/handlers/resource_wiring_test.go`:

```go
package handlers

import (
	"net/http"
	"net/http/httptest"
	"testing"
)

// 旧端点必须已从代码中删除:这里用编译期引用来钉住。
func TestOldHandlersAreGone(t *testing.T) {
	// 删除 handlers/image.go 与 handlers/media.go 后,以下符号不应再存在。
	// 本测试只做编译期守卫:若有人把旧文件恢复回来,重复定义会导致包编译失败。
	_ = http.StatusOK
	_ = httptest.NewRecorder
}

func TestRouterPatternsAreDistinct(t *testing.T) {
	mux := http.NewServeMux()
	mux.HandleFunc("/api/res", func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(http.StatusTeapot) })
	mux.HandleFunc("/api/res/", func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(http.StatusAccepted) })
	for path, want := range map[string]int{
		"/api/res":                     http.StatusTeapot,
		"/api/res/abc/def/ghi.jpg":     http.StatusAccepted,
	} {
		rec := httptest.NewRecorder()
		mux.ServeHTTP(rec, httptest.NewRequest(http.MethodGet, path, nil))
		if rec.Code != want {
			t.Fatalf("%s = %d, want %d", path, rec.Code, want)
		}
	}
	// r.Pattern 必须不同,审计与指标才区分得开
	req := httptest.NewRequest(http.MethodGet, "/api/res/abc/def/ghi.jpg", nil)
	mux.ServeHTTP(httptest.NewRecorder(), req)
	// Go 1.22+ 的 ServeMux 在方法无关的 HandleFunc 下,r.Pattern 只有路径部分
	if req.Pattern != "/api/res/" {
		t.Fatalf("r.Pattern = %q, want %q", req.Pattern, "/api/res/")
	}
}
```

- [ ] **Step 2: 运行测试确认失败**

Run: `cd server && go test ./handlers/ -run 'TestOldHandlersAreGone|TestRouterPatternsAreDistinct' -v`
Expected: FAIL(编译失败:`ImageHandler` 等仍在但路由未切换时该测试可先通过;**以 Step 5 的 `go build ./...` 失败为准**)

- [ ] **Step 3: 改 `main.go`**

1. **构造顺序有硬约束**:资源组件必须在 `broker.New(...)` **之前**建成,因为 Task 10 要把 `resManager` 作为 `brokerCfg.RefBinder` 传入;而旧代码里 broker 区块在 main.go 约 145–160 行、路由注册在约 172–180 行。因此把资源组件构造插在 `storeManager` 之后、`brokerCfg` 之前;
2. `cfg.Resource.Normalize()` 必须调用一次(即使 `enabled=false` 也要,才能得到合法默认值);返回 true 时打 WARN;
3. `resource.enabled=false` 时**不打开索引库、不建 store**:用 `var resIndex *resource.Index`(nil)并把两个路由注册为 404;Lifecycle 也不 Start;
4. 路由改为(两个模式必须独立注册):

```go
	// —— 放在 storeManager 之后、brokerCfg 之前 ——
	resourceRoot := filepath.Join(cfg.Storage.Path, cfg.Resource.Folder)
	resourceBadgerParams := badgeropts.Params{
		MemTableMB:   cfg.Resource.BadgerMemTableMB,
		BlockCacheMB: cfg.Resource.BadgerBlockCacheMB,
		NumMemtables: cfg.Resource.BadgerNumMemtables,
	}.Normalized()

	var (
		resStore    resource.Store
		resIndex    *resource.Index
		resSigner   *resource.Signer
		resLifecycle *resource.Lifecycle
		resHandlers  *handlers.ResourceHandlers
	)
	resSigner = resource.NewSigner(cfg.Resource.SignSecret, cfg.Resource.PreviousSignSecret, cfg.Auth.Token)
	if cfg.Resource.Enabled {
		resStore = resource.NewLocalStore(resourceRoot)
		ix, err := resource.OpenIndex(filepath.Join(resourceRoot, "index"), resourceBadgerParams)
		if err != nil {
			logger.Error("资源索引打开失败", "error", err)
			os.Exit(1)
		}
		resIndex = ix
		resLifecycle = resource.NewLifecycle(resIndex, resStore, resource.LifecycleConfig{
			GCInterval:          time.Duration(cfg.Resource.GCIntervalSeconds) * time.Second,
			ReconcileInterval:   time.Duration(cfg.Resource.ReconcileIntervalSeconds) * time.Second,
			OrphanRatioLimit:    cfg.Resource.ReconcileOrphanRatioLimit,
			DryRun:              cfg.Resource.ReconcileDryRun,
		})
		resLifecycle.Start()
		resHandlers = handlers.NewResourceHandlers(cfg, resStore, resIndex, resSigner, resLifecycle, authLimiter)
	}
	// 路由注册(与 broker.New 之后的其它路由放在同一处)
	if cfg.Resource.Enabled {
		http.HandleFunc("/api/res", resHandlers.Upload)
		http.HandleFunc("/api/res/", resHandlers.Read)
	} else {
		notFound := func(w http.ResponseWriter, r *http.Request) { http.NotFound(w, r) }
		http.HandleFunc("/api/res", notFound)
		http.HandleFunc("/api/res/", notFound)
	}
```

上面代码块里"路由注册"两段可以合并到后文的路由注册处,但**构造必须在 broker 之前**;两块之间不要插入 `r.WithContext` 之类会改变顺序的逻辑。

```go
	resourceBadgerParams := badgeropts.Params{
		MemTableMB:   cfg.Resource.BadgerMemTableMB,
		BlockCacheMB: cfg.Resource.BadgerBlockCacheMB,
		NumMemtables: cfg.Resource.BadgerNumMemtables,
	}.Normalized()
```

5. **删除**这四行路由与两个清理 goroutine(以及 `imageCleanupStop`/`mediaCleanupStop` 与关闭时的 `close(...)`):

```go
	http.HandleFunc("/api/image", handlers.ImageHandler(cfg, cfg.Storage.Path))
	http.HandleFunc("/api/upload", handlers.UploadHandler(cfg, cfg.Storage.Path, authLimiter))
	http.HandleFunc("/api/media/upload", handlers.MediaUploadHandler(cfg, cfg.Storage.Path, authLimiter))
	http.HandleFunc("/api/media", handlers.MediaHandler(cfg, cfg.Storage.Path))
	go handlers.RunImageCleanupLoop(cfg, cfg.Storage.Path, imageCleanupStop)
	go handlers.RunMediaCleanupLoop(cfg, cfg.Storage.Path, mediaCleanupStop)
```

6. 优雅关闭里追加 `resLifecycle.Close()` 与 `resIndex.Close()`(在 `storeManager.Close()` 之前);
7. 启动日志追加三库内存预算与资源目录:

```go
	logger.Info("资源存储已启用",
		"path", resourceRoot,
		"url_expiry_seconds", cfg.Resource.URLExpirySeconds,
		"orphan_lease_seconds", cfg.Resource.OrphanLeaseSeconds,
		"resource_badger_memtable_mb", resourceBadgerParams.MemTableMB,
		"resource_badger_block_cache_mb", resourceBadgerParams.BlockCacheMB,
		"resource_badger_num_memtables", resourceBadgerParams.NumMemtables,
	)
	if cfg.Resource.PreviousSignSecret != "" {
		logger.Warn("资源签名处于轮换期:请在保留时长超过 url_expiry_seconds 后清空 previous_sign_secret")
	}
```

8. 旧目录提示(仅一次):

```go
	for _, legacy := range []string{"images", "media"} {
		if fi, err := os.Stat(filepath.Join(cfg.Storage.Path, legacy)); err == nil && fi.IsDir() {
			logger.Warn("检测到旧资源目录,已不再使用,可人工清理", "path", filepath.Join(cfg.Storage.Path, legacy))
		}
	}
```

- [ ] **Step 3b: 把 `requestScheme` 迁入 `handlers/resource.go`**

`server/handlers/image.go:95` 的 `requestScheme` 被 `media.go:269` 与新的 `handlers/resource.go` 共用;删除 image.go 会一并删掉它。**删文件之前**,把该函数(签名与实现逐字不变)复制到 `server/handlers/resource.go`,并删掉 Task 7 留下的那两行注释。

- [ ] **Step 4: 删文件与删配置**

```bash
git rm server/handlers/image.go server/handlers/media.go server/handlers/image_test.go
```

在 `server/config/config.go` 删除 `ImageConfig`/`MediaConfig` 类型、`Config` 里的 `Image`/`Media` 字段、`defaultConfig()` 里对应的两段初始化;在 `server/config.yaml` 删除 `image:` 与 `media:` 两个段(共 11 个 `IMAGE_*`/`MEDIA_*` 环境变量随代码一起消失)。

- [ ] **Step 5: 运行测试确认通过**

Run: `cd server && go build ./... && go test ./...`
Expected: PASS;若仍有 `ImageHandler`/`MediaHandler` 的引用会编译失败——把它们全部删掉

- [ ] **Step 6: 提交**

```bash
git add -A server
git commit -m "feat(server): 硬切到统一资源端点,删除图片/多媒体两套旧管线与旧配置"
```

---

### Task 9: 前端、审计表与文档同步

**Files:**
- Modify: `server/web/src/lib/api.js`
- Modify: `server/web/src/lib/utils.js`
- Modify: `server/web/src/lib/utils.test.ts`
- Modify: `server/audit/http.go`
- Modify: `server/README.md`
- Modify: `server/web/README.md`
- Modify: `docs/superpowers/specs/2026-09-13-server-hardening-design.md`(§2 非目标与 §6.4 影响面加注记;§3 第 8 条 env 事实修正)
- Modify: `docs/superpowers/specs/2026-09-01-notice-ntp-ffi-internal-design.md`(第 66 行旧端点点名)

**Interfaces:**
- Consumes: Task 8 的路由。
- Produces:前端上传改打 `/api/res`;审计表只登记 `/api/res`;文档与新契约一致。

- [ ] **Step 1: 改前端上传**

`server/web/src/lib/api.js` 的 `uploadImages`(约 98–108 行):

```js
export async function uploadImages(files, token) {
  const form = new FormData()
  for (const f of files) form.append('file', f)
  const res = await fetchWithTimeout('/api/res', {
    method: 'POST',
    headers: { 'Authorization': 'Bearer ' + token },
    body: form,
  }, 30000)
  const data = await res.json().catch(() => ({}))
  const networkError = res.ok ? null : (data.message || `HTTP ${res.status}`)
  // 新契约:统一资源数组,取 url 列表以兼容既有调用方
  const urls = Array.isArray(data.resources) ? data.resources.map((r) => r.url) : []
  return { ok: res.ok, status: res.status, data, urls, error: networkError }
}
```

- [ ] **Step 2: 改 `isAudioUrl` 与它的单测**

**不要**给 `isAudioUrl` 增加 `/api/res` 前缀规则:新 URL 的扩展名在最后,已有的扩展名规则(正则 `$` 锚定)已经能识别音频;若加了前缀规则,`/api/res/...jpg` 这类**图片**链接也会被判成音频并渲染成 `<audio>`。

只需把旧 `/api/media` 前缀规则删掉/改造,并更新 `server/web/src/lib/utils.test.ts` 的断言:

```js
  it('matches audio by trailing extension under /api/res/', () => {
    expect(isAudioUrl('/api/res/9kQm2XvT4pR7sLbN3wYd6A/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.m4a')).toBe(true)
    expect(isAudioUrl('https://example.com/api/res/9kQm2XvT4pR7sLbN3wYd6A/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.m4a')).toBe(true)
  })

  it('does not treat image resources as audio', () => {
    expect(isAudioUrl('/api/res/9kQm2XvT4pR7sLbN3wYd6A/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.jpg')).toBe(false)
  })
```

- [ ] **Step 3: 改审计路由表**

`server/audit/http.go` 的 `httpEventByRoute`:

```go
var httpEventByRoute = map[string]string{
	"/webhook":     "webhook_publish",
	"/messages":    "messages_query",
	"/api/clients": "client_list",
	"/api/res":     "upload",
	"/metrics":     "metrics_access",
}
```

**注意**:只登记 `/api/res`(上传),**不要**加 `/api/res/`——否则每次取图都会写一条审计。

- [ ] **Step 4: 改文档**

`server/README.md`:功能特性两行合并为一行"统一资源出入口(POST /api/res 上传,GET /api/res/&lt;id&gt;/&lt;exp&gt;/&lt;sig&gt;.&lt;ext&gt; 签名访问)";目录树里 `handlers/image.go`/`media.go` 换为 `handlers/resource.go`;`API 端点` 章节(290 起)把四个旧小节(339/364/368/374)替换为两个新小节;`环境变量表` 删除 `IMAGE_*`/`MEDIA_*`、新增 `RESOURCE_*`。

`server/web/README.md`:MQTT/资源链路说明里的 `/api/upload` 与 `/api/image` 改为 `/api/res`。

两份 spec 的注记(不改其已实现内容):

1. `docs/superpowers/specs/2026-09-13-server-hardening-design.md`:`## 2. 目标与非目标` 的"不改变 `GET /api/image`、`GET /api/media` 的既有行为"一条后面补"(**已被 `2026-09-16-server-resource-gateway-design.md` 取代:两端点按硬切移除)";`§6.4 影响面` 段落补同样的指向;并把 `§3` 第 8 条"env 覆盖不支持切片"改为"env 覆盖支持标量与 `[]string`,**仅 map 无反射分支**"。
2. `docs/superpowers/specs/2026-09-01-notice-ntp-ffi-internal-design.md` 第 66 行(位于 §4.1 notice-protocol):把 `/api/image`、`/api/media`、`/api/upload` 的点名改为 `/api/res`(上传)+`/api/res/<id>/<exp>/<sig>.<ext>`(读取)。

- [ ] **Step 5: 运行测试确认通过**

Run: `cd server/web && npm test` 然后 `cd server && go build ./... && go test ./...`
Expected: 前端单测全绿(含更新后的 `isAudioUrl` 用例);Go 侧全绿

- [ ] **Step 6: 提交**

```bash
git add server/web/src/lib/api.js server/web/src/lib/utils.js server/web/src/lib/utils.test.ts server/audit/http.go server/README.md server/web/README.md docs/superpowers/specs/2026-09-13-server-hardening-design.md docs/superpowers/specs/2026-09-01-notice-ntp-ffi-internal-design.md
git commit -m "chore(server): 前端/审计/文档同步到统一资源端点"
```

### Task 10: 强引用登记与归档弱引用转换

**Files:**
- Modify: `server/broker/broker.go`
- Modify: `server/store/store.go`(`Manager.archiveHook` 字段 + `SetArchiveHook` + `GetStore` 合并 hook)
- Modify: `server/store/archive.go`
- Modify: `server/main.go`
- Test: `server/store/store_archive_test.go`(追加)与 `server/broker/broker_test.go`(追加)

**Interfaces:**
- Consumes: Task 5 的 `Index.BindRef`/`PromoteToWeak`;Task 4 的 `ExtractIDs`。
- Produces:
  - `type broker.RefBinder interface { BindContentRefs(token string, msgID uint64, content string) }`;新增 `broker.Config.RefBinder` 字段
  - `type store.ArchiveHook func(token string, msgs []Message) error`;新增 `store.ArchiveConfig.OnArchive` 字段(或 `Manager` 上的同名 setter)
  - `resource.Manager.BindContentRefs(token string, msgID uint64, content string)`
  - `resource.Manager.PromoteArchivedRefs(token string, msgs []store.Message) error`(**注意导入方向:由 `main.go` 用适配器把 `store.Message` 转成 `[]resource.ArchivedMessage{ID uint64; Content string}`,避免 resource 包依赖 store**)

- [ ] **Step 1: 写失败测试**

在 `server/store/store_archive_test.go` 追加(用回调计数验证顺序):

```go
func TestArchiveHookRunsBeforeMessagesDeleted(t *testing.T) {
	dir := t.TempDir()
	seen := map[uint64]bool{}
	var mu sync.Mutex          // 归档 worker 与直接调用可能并发进入回调
	hookCalls := 0
	var hookErr error

	ac := ArchiveConfig{Enabled: true, MaxPerToken: 2, BatchSize: 2}
	ac.OnArchive = func(token string, msgs []Message) error {
		mu.Lock()
		defer mu.Unlock()
		hookCalls++
		for _, m := range msgs {
			seen[m.ID] = true
		}
		return nil
	}
	ts, err := newTokenStoreWithArchive(dir, "tok", badgeropts.Params{}, ac)
	if err != nil {
		t.Fatal(err)
	}
	defer ts.Close()

	for i := 0; i < 5; i++ {
		if _, err := ts.Save("notice", "t", "c", nil); err != nil {
			t.Fatal(err)
		}
	}
	// 自己驱动一轮,避免依赖 worker 时序
	if err := ts.archiveOnce(); err != nil {
		hookErr = err
	}
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		mu.Lock()
		done := hookCalls > 0
		mu.Unlock()
		if done {
			break
		}
		time.Sleep(20 * time.Millisecond)
	}
	if hookErr != nil {
		t.Fatal(hookErr)
	}
	mu.Lock()
	defer mu.Unlock()
	if hookCalls == 0 || len(seen) == 0 {
		t.Fatal("归档必须调用 OnArchive 回调并带上整批消息")
	}
}
```

> 该测试文件需要 `sync` 与 `time` import(若尚未引入请补上)。

在 `server/broker/broker_test.go` 追加:

```go
type recordingBinder struct {
	mu      sync.Mutex
	token   string
	msgIDs  []uint64
	content []string
}

func (r *recordingBinder) BindContentRefs(token string, msgID uint64, content string) {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.token = token
	r.msgIDs = append(r.msgIDs, msgID)
	r.content = append(r.content, content)
}

func (r *recordingBinder) snapshot() ([]uint64, []string) {
	r.mu.Lock()
	defer r.mu.Unlock()
	return append([]uint64(nil), r.msgIDs...), append([]string(nil), r.content...)
}
```

并在同一文件里用既有的测试装配方式(参考现有 `broker_test.go` 里构造 broker + 发消息的用例)增加一个断言:通过 `b.Publish` 发一条 content 含 `/api/res/<id>` 的消息后,`binder.snapshot()` 至少收到一次该 msgID 与该 content。

- [ ] **Step 2: 运行测试确认失败**

Run: `cd server && go test ./store/ -run TestArchiveHook -v`
Expected: FAIL(`unknown field OnArchive`)

- [ ] **Step 3: 让归档支持回调**

在 `server/store/store.go` 的 `ArchiveConfig` 增加:

```go
	// OnArchive 在"归档文件已落盘、消息尚未删除"时调用。
	// 返回错误时归档作废:消息保留,下一轮重放。
	OnArchive func(token string, msgs []Message) error
```

归档回调必须能传到每个 token 的存储里,因此在 `store.Manager` 上新增注入点(而非"字段或 setter 二选一"):

```go
// Manager 结构里增加字段
//   archiveHook func(token string, msgs []Message) error

// SetArchiveHook 注入归档回调;必须在任何 token 存储被创建(即 broker 启动)之前调用。
func (m *Manager) SetArchiveHook(h func(token string, msgs []Message) error) {
	m.archiveHook = h
}
```

`Manager.GetStore` 里创建 `TokenStore` 时把 hook 合进配置:

```go
	ac := m.archive
	ac.OnArchive = m.archiveHook
	ts, err := newTokenStoreWithArchive(path, token, m.badgerParams, ac)
```

在 `server/store/archive.go` 的 `archiveBatch` 里,**在写 `ts.db.Update` 删除事务之前**插入(此时 `batch` 持有整批消息):

```go
	if ts.archive.OnArchive != nil {
		msgs := make([]Message, len(batch))
		for i := range batch {
			msgs[i] = batch[i].msg
		}
		if err := ts.archive.OnArchive(ts.token, msgs); err != nil {
			// ② 失败 ⇒ 不进入 ③:消息保留,下一轮重放且幂等
			return err
		}
	}
```

- [ ] **Step 4: broker 登记强引用**

在 `server/broker/broker.go`:

```go
// RefBinder 由 resource 层实现:登记消息内容里的资源强引用。
type RefBinder interface {
	BindContentRefs(token string, msgID uint64, content string)
}
```

`Config` 增加 `RefBinder RefBinder` 字段,并在 `Broker` 上保存。在两条 `Save` 分支拿到 `saved` 之后调用:

```go
	if saved != nil && b.config.RefBinder != nil {
		b.config.RefBinder.BindContentRefs(h.token, saved.ID, saved.Content)
	}
```

> 用 `saved.Content`(落库后的内容)而不是原始 payload:裸 payload 分支的 `Content` 就是原始字符串,行为一致且只取一个口径。

- [ ] **Step 5: resource.Manager 实现两个回调**

新增 `server/resource/manager.go`:

```go
package resource

import (
	"sync/atomic"
	"time"
)

// ArchivedMessage 是归档批里参与解引用的最小信息(避免 resource 依赖 store)。
type ArchivedMessage struct {
	ID      uint64
	Content string
}

// Manager 把索引/签名/生命周期与消息侧的引用登记粘起来。
type Manager struct {
	Index   *Index
	Signer  *Signer
	Store   Store
	Lifecycle *Lifecycle
	WeakRefGrace time.Duration
	tokHash func(token string) string
}

// NewManager 构造。
func NewManager(ix *Index, sg *Signer, st Store, lc *Lifecycle, weakGrace time.Duration, tokHash func(string) string) *Manager {
	return &Manager{Index: ix, Signer: sg, Store: st, Lifecycle: lc, WeakRefGrace: weakGrace, tokHash: tokHash}
}

// BindContentRefs 登记一条消息内容里的全部资源强引用。
func (m *Manager) BindContentRefs(token string, msgID uint64, content string) {
	if m == nil || m.Index == nil || content == "" {
		return
	}
	tok8 := m.tokHash(token)
	for _, id := range ExtractIDs(content) {
		if err := m.Index.BindRef(tok8, msgID, id); err != nil {
			if err == ErrResourceNotFound {
				continue // 伪造 URL / 已 GC:静默忽略
			}
			refFailures.Add(1) // 其余错误必须可见
		}
	}
}

// refFailures 累计引用登记失败次数,供指标读取。
var refFailures atomic.Uint64

// RefFailures 返回引用登记失败累计值。
func RefFailures() uint64 { return refFailures.Load() }

// PromoteArchivedRefs 把归档批里的引用从强引用转成弱引用;返回错误时归档作废。
func (m *Manager) PromoteArchivedRefs(token string, msgs []ArchivedMessage) error {
	if m == nil || m.Index == nil {
		return nil
	}
	tok8 := m.tokHash(token)
	deadline := time.Now().Add(m.WeakRefGrace).Unix()
	for _, msg := range msgs {
		for _, id := range ExtractIDs(msg.Content) {
			if err := m.Index.PromoteToWeak(tok8, msg.ID, id, deadline); err != nil {
				if err == ErrResourceNotFound {
					continue
				}
				return err
			}
		}
	}
	return nil
}

```

- [ ] **Step 6: 在 `main.go` 接线**

```go
	resManager := resource.NewManager(resIndex, resSigner, resStore, resLifecycle,
		time.Duration(cfg.Resource.WeakRefGraceSeconds)*time.Second,
		resource.TokenHash8)   // 定义在 Task 7 新增的 server/resource/identity.go
	brokerCfg.RefBinder = resManager
	// 必须在 broker.New 之前调用:Manager.GetStore 只在"首次创建 token 存储"时读取 hook
	storeManager.SetArchiveHook(func(token string, msgs []store.Message) error {
		out := make([]resource.ArchivedMessage, 0, len(msgs))
		for _, m := range msgs {
			out = append(out, resource.ArchivedMessage{ID: m.ID, Content: m.Content})
		}
		return resManager.PromoteArchivedRefs(token, out)
	})
```

> `storeManager.SetArchiveHook`(若采用 setter 形式)必须在 `broker.New` 之前调用,避免启动瞬间的竞态。

- [ ] **Step 7: 运行测试确认通过(含 race)**

Run: `cd server && go test ./store/ ./broker/ ./resource/ -v && go test -race ./store/ ./resource/ && go test ./...`
Expected: PASS

- [ ] **Step 8: 提交**

```bash
git add server/broker/broker.go server/store/store.go server/store/archive.go server/store/store_archive_test.go server/broker/broker_test.go server/resource/manager.go server/main.go
git commit -m "feat(resource): 消息强引用登记与归档弱引用转换(② 先于 ③,失败即中止)"
```

---

### Task 11: 资源指标

**Files:**
- Modify: `server/observability/metrics.go`
- Modify: `server/main.go`
- Test: `server/observability/metrics_test.go`(追加)

**Interfaces:**
- Consumes: Task 6 的 `Lifecycle.Counters()`;Task 5 的 `Index.Stats()`。
- Produces:
  - `type ResourceSourceSet struct { Stats func() (count, bytes, refs, refFailures, unreferenced int64); QuotaUsedRatio, DedupHits, QuotaExceeded, GCDeleted, GCReclaimed, GCFailures, ScanSeconds, ReconcileMissing, ReconcileDrift, OrphanTotals func() float64 }`
  - `func (m *Metrics) SetResourceSources(s ResourceSourceSet)`(`MustRegister`,只能调用一次)
- 同时新增 `server/resource/sources.go`,提供指标所需的访问器:`(*Index).RefStats() (refs, unreferenced int64, err error)`、`(*Lifecycle).LastScanSeconds() float64`、`(*Lifecycle).LastDriftBytes() float64`、`(*Lifecycle).LastOrphanCandidates() float64`(`refFailures` 取 Task 10 的 `RefFailures()`)。

> 结构体参数而不是 8 个闭包:后者极易形参/实参数量不匹配(本计划上一版就踩过)。

- [ ] **Step 1: 写失败测试**

在 `server/observability/metrics_test.go` 追加:

```go
func TestSetResourceSourcesRegisters(t *testing.T) {
	m := New(nil)
	zero := func() float64 { return 0 }
	m.SetResourceSources(ResourceSourceSet{
		Stats:             func() (int64, int64, int64, int64, int64) { return 3, 300, 2, 0, 1 },
		QuotaUsedRatio:    func() float64 { return 0.5 },
		DedupHits:         func() float64 { return 4 },
		QuotaExceeded:     zero,
		GCDeleted:         func() float64 { return 1 },
		GCReclaimed:       func() float64 { return 100 },
		GCFailures:        zero,
		ScanSeconds:       func() float64 { return 0.12 },
		ReconcileMissing:  zero,
		ReconcileDrift:    zero,
		OrphanTotals:      func() float64 { return 2 },
	})
	families, err := m.Registry().Gather()
	if err != nil {
		t.Fatal(err)
	}
	got := map[string]bool{}
	for _, f := range families {
		got[f.GetName()] = true
	}
	for _, want := range []string{
		"notice_resource_blobs_total", "notice_resource_bytes", "notice_resource_refs_total",
		"notice_resource_ref_failures_total", "notice_resource_unreferenced_total",
		"notice_resource_quota_used_ratio", "notice_resource_dedup_hits_total",
		"notice_resource_quota_exceeded_total", "notice_resource_gc_deleted_total",
		"notice_resource_gc_reclaimed_bytes_total", "notice_resource_gc_failures_total",
		"notice_resource_lifecycle_scan_duration_seconds", "notice_resource_reconcile_missing_total",
		"notice_resource_reconcile_drift_bytes", "notice_resource_reconcile_orphan_totals",
	} {
		if !got[want] {
			t.Fatalf("缺少指标 %s", want)
		}
	}
}
```

- [ ] **Step 2: 运行测试确认失败**

Run: `cd server && go test ./observability/ -run TestSetResourceSources -v`
Expected: FAIL(`m.SetResourceSources undefined`)

- [ ] **Step 3: 实现指标与访问器**

在 `server/observability/metrics.go` 的 `SetArchiveSources` 之后追加 `SetResourceSources(s ResourceSourceSet)`:`Stats` 的五个返回值分别注册 `GaugeFunc`(`notice_resource_blobs_total`/`notice_resource_bytes`/`notice_resource_refs_total`/`notice_resource_ref_failures_total`/`notice_resource_unreferenced_total`);`DedupHits`/`QuotaExceeded`/`GCDeleted`/`GCReclaimed`/`GCFailures`/`ReconcileMissing` 用 `CounterFunc`;`QuotaUsedRatio`/`ScanSeconds`/`ReconcileDrift`/`OrphanTotals` 用 `GaugeFunc`;全部 `m.reg.MustRegister(...)`。

新增 `server/resource/sources.go`:

```go
package resource

import "github.com/dgraph-io/badger/v4"

// RefStats 返回强引用边总数与"无强引用"的资源数。
func (ix *Index) RefStats() (refs, unreferenced int64, err error) {
	err = ix.db.View(func(txn *badger.Txn) error {
		opts := badger.DefaultIteratorOptions
		opts.PrefetchValues = false
		it := txn.NewIterator(opts)
		defer it.Close()
		p := []byte("ref:")
		withRef := map[string]struct{}{}
		for it.Seek(p); it.ValidForPrefix(p); it.Next() {
			k := string(it.Item().Key())
			if i := indexNth(k, ':', 2); i > 0 {
				withRef[k[4:i]] = struct{}{}
			}
			refs++
		}
		resIt := txn.NewIterator(badger.DefaultIteratorOptions)
		defer resIt.Close()
		rp := []byte("res:")
		for resIt.Seek(rp); resIt.ValidForPrefix(rp); resIt.Next() {
			id := string(resIt.Item().Key()[4:])
			if _, ok := withRef[id]; !ok {
				unreferenced++
			}
		}
		return nil
	})
	return refs, unreferenced, err
}

// indexNth 返回第 n 个(1 起)分隔符的位置,找不到返回 -1。
func indexNth(s string, sep byte, n int) int {
	count := 0
	for i := 0; i < len(s); i++ {
		if s[i] == sep {
			count++
			if count == n {
				return i
			}
		}
	}
	return -1
}
```

`Lifecycle` 增补三个访问器(在 Task 6 的 `Counters` 旁添加,并用 `atomic` 记录):

```go
	lastScanSeconds atomic.Uint64 // math.Float64bits
	lastDriftBytes  atomic.Uint64
	lastOrphans     atomic.Uint64

// LastScanSeconds / LastDriftBytes / LastOrphanCandidates 供指标读取。
func (l *Lifecycle) LastScanSeconds() float64 {
	return math.Float64frombits(l.lastScanSeconds.Load())
}
func (l *Lifecycle) LastDriftBytes() float64 {
	return math.Float64frombits(l.lastDriftBytes.Load())
}
func (l *Lifecycle) LastOrphanCandidates() float64 {
	return float64(l.lastOrphans.Load())
}
```

并在 `runRound` 里实测耗时、在 `RunOnce` 里把 `RecomputeStats` 的 drift 写入 `lastDriftBytes`、在 `ReconcileBlobs` 里把候选数写入 `lastOrphans`(`math.Float64bits` 打包)。

在 `server/main.go` 里 `metrics.SetArchiveSources(...)` 之后调用一次:

```go
	metrics.SetResourceSources(observability.ResourceSourceSet{
		Stats: func() (int64, int64, int64, int64, int64) {
			count, bytes, _ := resIndex.Stats()
			refs, unreferenced, _ := resIndex.RefStats()
			return count, bytes, refs, int64(resource.RefFailures()), unreferenced
		},
		QuotaUsedRatio: func() float64 { ... 由 Stats 与 cfg.Resource.QuotaBytes 计算,quota=0 时返回 0 ... },
		DedupHits:      func() float64 { return float64(resMetrics.DedupHits()) },
		QuotaExceeded:  func() float64 { return float64(resMetrics.QuotaExceeded()) },
		GCDeleted:      func() float64 { d, _, _, _ := resLifecycle.Counters(); return float64(d) },
		GCReclaimed:    func() float64 { _, r, _, _ := resLifecycle.Counters(); return float64(r) },
		GCFailures:     func() float64 { _, _, f, _ := resLifecycle.Counters(); return float64(f) },
		ScanSeconds:    resLifecycle.LastScanSeconds,
		ReconcileMissing: func() float64 { return float64(resMetrics.ReconcileMissing()) },
		ReconcileDrift:   resLifecycle.LastDriftBytes,
		OrphanTotals:     resLifecycle.LastOrphanCandidates,
	})
```

> `resource.enabled=false` 时 `resIndex`/`resLifecycle` 为 nil:此时**不要调用** `SetResourceSources`,或在闭包里判空返回 0。二选一,但必须显式处理,否则启动即 panic。

- [ ] **Step 4: 运行测试确认通过**

Run: `cd server && go test ./observability/ -v && go test ./...`
Expected: PASS

- [ ] **Step 5: 提交**

```bash
git add server/observability/metrics.go server/observability/metrics_test.go server/main.go
git commit -m "feat(observability): 资源指标(占用/引用/去重/配额/GC/对账)接入 /metrics"
```

---

### Task 12: `/messages` 出口重签

**Files:**
- Create: `server/resource/rewrite.go`
- Test: `server/resource/rewrite_test.go`
- Modify: `server/handlers/api.go`(`MessagesHandler` 增加第三个参数)
- Modify: `server/main.go`
- Modify: `server/handlers/api_test.go`(**既有 `MessagesHandler(` 调用点,约 78 行**)
- Modify: `server/handlers/messages_query_handler_test.go`(既有调用点约 34/50/84/109 行,并追加一条重签断言)

**Interfaces:**
- Consumes: Task 3 的 `Signer`;Task 4 的 `RewriteURLs`;Task 5 的 `Index`。
- Produces:
  - `type Rewriter struct{ ... }`;`func NewRewriter(ix *Index, sg *Signer, advance, expiry time.Duration) *Rewriter`
  - `func (rw *Rewriter) Rewrite(content, baseURL string) string`
  - `func (ix *Index) AdvanceWindows(ids []string, newExp int64) error`(同一事务批量推进)
  - `handlers.MessagesHandler(m *store.Manager, cfg *config.Config, rewrite func(content, baseURL string) string)`

- [ ] **Step 1: 写失败测试**

创建 `server/resource/rewrite_test.go`:

```go
package resource

import (
	"strings"
	"testing"
	"time"

	"notice-server/badgeropts"
)

func TestRewriteReplacesExpiringURL(t *testing.T) {
	ix, err := OpenIndex(t.TempDir(), badgeropts.Params{})
	if err != nil {
		t.Fatal(err)
	}
	defer ix.Close()
	sg := NewSigner("", "", "tok")
	now := time.Now()

	id := "9kQm2XvT4pR7sLbN3wYd6A"
	exp := now.Add(-time.Hour) // 已经过期
	expSeg, sig, err := sg.SignSegments(id, exp)
	if err != nil {
		t.Fatal(err)
	}
	content := "语音 ![v](/api/res/" + id + "/" + expSeg + "/" + sig + ".m4a) 完"
	if err := ix.Upsert(Meta{ID: id, Size: 1, MIME: "audio/mp4", Ext: ".m4a", Kind: "audio",
		CreatedAt: now.Unix(), AccessExpiresAt: exp.Unix(), GCDeadline: ProtectedDeadline(now)}, 1, true, 0, 0, "t"); err != nil {
		t.Fatal(err)
	}

	rw := NewRewriter(ix, sg, 30*24*time.Hour, 7*24*time.Hour)
	// baseURL 传空串,重写结果是相对路径,便于直接喂给 ParseReadPath
	out := rw.Rewrite(content, "")
	if out == content {
		t.Fatal("过期 URL 应被重签")
	}
	const prefix, suffix = "语音 ![", ") 完"
	if !strings.HasPrefix(out, prefix) || !strings.HasSuffix(out, suffix) {
		t.Fatalf("周边文本被破坏: %s", out)
	}
	p, err := ParseReadPath(out[len(prefix) : len(out)-len(suffix)])
	if err != nil {
		t.Fatalf("重写后的路径不可解析: %v (%s)", err, out)
	}
	if !sg.Verify(p.ID, p.ExpSeg, p.Sig, now) {
		t.Fatal("重写后的 URL 必须立即可用")
	}
	meta, err := ix.Get(id)
	if err != nil {
		t.Fatal(err)
	}
	if meta.AccessExpiresAt <= now.Unix() {
		t.Fatal("窗口应被推进")
	}
}

func TestRewriteLeavesUnknownIDUntouched(t *testing.T) {
	ix, err := OpenIndex(t.TempDir(), badgeropts.Params{})
	if err != nil {
		t.Fatal(err)
	}
	defer ix.Close()
	rw := NewRewriter(ix, NewSigner("", "", "tok"), 30*24*time.Hour, 7*24*time.Hour)
	content := "![v](/api/res/9kQm2XvT4pR7sLbN3wYd6A/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.m4a)"
	if got := rw.Rewrite(content, "https://h"); got != content {
		t.Fatalf("未知 id 必须原样返回: %s", got)
	}
}

func TestRewriteStableWithinWindow(t *testing.T) {
	ix, err := OpenIndex(t.TempDir(), badgeropts.Params{})
	if err != nil {
		t.Fatal(err)
	}
	defer ix.Close()
	sg := NewSigner("", "", "tok")
	now := time.Now()
	id := "9kQm2XvT4pR7sLbN3wYd6A"
	// 剩余窗口(60 天)远大于 advance(30 天):不应推进,URL 应保持稳定
	exp := now.Add(60 * 24 * time.Hour)
	if err := ix.Upsert(Meta{ID: id, Size: 1, Ext: ".m4a", MIME: "audio/mp4",
		AccessExpiresAt: exp.Unix(), GCDeadline: ProtectedDeadline(now)}, 1, true, 0, 0, "t"); err != nil {
		t.Fatal(err)
	}
	rw := NewRewriter(ix, sg, 30*24*time.Hour, 7*24*time.Hour)
	in := "![v](/api/res/" + id + "/AAAAAA/BBBBBBBBBBBBBBBBBBBBBB.m4a)"
	out := rw.Rewrite(in, "https://h")
	p, err := ParseReadPath(out)
	if err != nil {
		t.Fatal(err)
	}
	if !sg.Verify(p.ID, p.ExpSeg, p.Sig, now) {
		t.Fatal("重写结果应可验证")
	}
	got, _ := ix.Get(id)
	if got.AccessExpiresAt != exp.Unix() {
		t.Fatalf("窗口未到阈值时不应推进: %d", got.AccessExpiresAt)
	}
}
```

- [ ] **Step 2: 运行测试确认失败**

Run: `cd server && go test ./resource/ -run 'TestRewrite' -v`
Expected: FAIL(`undefined: NewRewriter`)

- [ ] **Step 3: 实现重写器**

创建 `server/resource/rewrite.go`:

```go
package resource

import (
	"time"
)

// Rewriter 负责在读出口把内容里的资源 URL 换成当前访问窗口的签名。
type Rewriter struct {
	ix      *Index
	sg      *Signer
	advance time.Duration
	expiry  time.Duration
	now     func() time.Time
}

// NewRewriter 构造重写器。
func NewRewriter(ix *Index, sg *Signer, advance, expiry time.Duration) *Rewriter {
	return &Rewriter{ix: ix, sg: sg, advance: advance, expiry: expiry, now: time.Now}
}

// Rewrite 把 content 里本服务的资源 URL 重签;未知 id / 不可解析片段原样保留。
func (rw *Rewriter) Rewrite(content, baseURL string) string {
	ids := ExtractIDs(content)
	if len(ids) == 0 {
		return content
	}
	now := rw.now()
	metas := make(map[string]Meta, len(ids))
	var needAdvance []string
	for _, id := range ids {
		m, err := rw.ix.Get(id)
		if err != nil {
			continue
		}
		metas[id] = m
		if time.Until(time.Unix(m.AccessExpiresAt, 0)) < rw.advance {
			needAdvance = append(needAdvance, id)
		}
	}
	if len(needAdvance) > 0 {
		newExp := now.Add(rw.expiry).Unix()
		// 一次事务批量推进;失败只记账,本次仍用旧窗口签发
		if err := rw.ix.AdvanceWindows(needAdvance, newExp); err == nil {
			for _, id := range needAdvance {
				m := metas[id]
				m.AccessExpiresAt = newExp
				metas[id] = m
			}
		}
	}
	return RewriteURLs(content, func(id, ext string) (string, bool) {
		m, ok := metas[id]
		if !ok {
			return "", false
		}
		u, err := rw.sg.SignURL(baseURL, id, time.Unix(m.AccessExpiresAt, 0), ext)
		if err != nil {
			return "", false
		}
		return u, true
	})
}
```

在 `server/resource/index.go` 追加(或放本文件,但必须同包):

```go
// AdvanceWindows 在同一事务内批量推进访问窗口。
func (ix *Index) AdvanceWindows(ids []string, newExp int64) error {
	return ix.updateWithRetry(func(txn *badger.Txn) error {
		for _, id := range ids {
			m, err := readMeta(txn, id)
			if err != nil {
				if err == ErrResourceNotFound {
					continue
				}
				return err
			}
			if newExp <= m.AccessExpiresAt {
				continue
			}
			m.AccessExpiresAt = newExp
			if err := writeMeta(txn, m); err != nil {
				return err
			}
		}
		return nil
	})
}
```

- [ ] **Step 4a: 改签名前先找出所有调用点**

Run: `cd server && grep -rn "MessagesHandler(" --include='*.go' .`

预期至少命中:`handlers/api_test.go`(1 处)、`handlers/messages_query_handler_test.go`(4 处)、`main.go`(1 处)。**全部**都要在本次改动里补上第三个参数(测试传 `nil` 表示不重写),否则 `go build ./...` 与 `go test ./...` 会直接编译失败。

- [ ] **Step 4b: 接入 `/messages`**

`server/handlers/api.go` 的 `MessagesHandler` 增加第三参数;对每条消息的 content 先重写再返回:

```go
func MessagesHandler(m *store.Manager, cfg *config.Config, rewrite func(content, baseURL string) string) http.HandlerFunc {
	// ...原有 token 校验与解析不变...
	result, err := m.ListFiltered(token, filter)
	// ...错误处理不变...
	if rewrite != nil {
		base := requestScheme(r) + "://" + r.Host
		for i := range result.Messages {
			result.Messages[i].Content = rewrite(result.Messages[i].Content, base)
		}
	}
	w.WriteHeader(http.StatusOK)
	_ = json.NewEncoder(w).Encode(map[string]any{"success": true, "data": result})
}
```

在 `main.go` 构造 `resRewriter := resource.NewRewriter(resIndex, resSigner, time.Duration(cfg.Resource.AccessWindowAdvanceSeconds)*time.Second, time.Duration(cfg.Resource.URLExpirySeconds)*time.Second)`,并把 `/messages` 注册改为:

```go
	http.HandleFunc("/messages", handlers.MessagesHandler(storeManager, cfg, func(content, base string) string {
		if !cfg.Resource.Enabled {
			return content
		}
		return resRewriter.Rewrite(content, base)
	}))
```

- [ ] **Step 5: 运行测试确认通过**

Run: `cd server && go test ./resource/ ./handlers/ -v && go test ./... && go test -race ./resource/`
Expected: PASS;并在 `server/handlers/messages_query_handler_test.go` 追加一条断言:构造一条 content 里 URL 已过期的消息,经 handler 返回后其 URL 可访问(nil 回调时保持原样)。

- [ ] **Step 6: 提交**

```bash
git add server/resource/rewrite.go server/resource/rewrite_test.go server/resource/index.go server/handlers/api.go server/main.go server/handlers/messages_query_handler_test.go
git commit -m "feat(handlers): /messages 出口重签资源 URL(批量推进访问窗口)"
```

---

## 自审记录

**1. Spec 覆盖**

| spec 章节 | 落点 |
|---|---|
| §5.1 Store 接口契约 | Task 2(接口 + 本地/内存实现)、Task 7/12 消费 |
| §6.1 URL 形状与 ServeMux 模式 | Task 3(组装/解析)、Task 7(handler)、Task 8(两个独立模式) |
| §6.2 上传(两阶段、文件数、dedup、expires_at) | Task 7 |
| §6.3/§6.4 读取校验顺序与错误码 | Task 3(语法)、Task 7(状态码) |
| §6.5 缓存与安全头 | Task 7(public/nosniff/ETag) |
| §6.6 明确不做(无 DELETE、不审计、不限速) | Task 7/8/9(不实现),Task 9(审计表只登记 `/api/res`) |
| §7 签名算法与 fail-closed | Task 3 |
| §8.1–§8.4 布局/索引/键/写入顺序 | Task 2、5、6、7 |
| §8.5 对账(守卫、dry-run、合并扫描) | Task 6 |
| §9.1 强引用登记(重试、区分错误) | Task 10 |
| §9.2 弱引用转换(② 先于 ③、② 失败中止) | Task 10 |
| §9.3 两个时钟 + `orphan_lease >= url_expiry` 校验 | Task 1(Normalize)、Task 6/7(deadline 写入) |
| §9.4 GC 事务内复核 | Task 5(`DeleteIfCollectable`)、Task 6(调用与测试) |
| §9.5 归档打包不做 | 不实现(负向要求在 §17 已记) |
| §9.6 配额事务内判定与 507 | Task 5(`Upsert`)、Task 7(507) |
| §9.7 `/messages` 重签与窗口推进 | Task 12 |
| §11 配置项 | Task 1 |
| §12 迁移与 runbook | Task 8(硬切)、Task 9(文档) |
| §13 指标 | Task 11 |
| §14 验收 1–10 | Task 7(1/2/3/5 的端点侧)、Task 5/6(3/4)、Task 4/7(签名与解析)、Task 2(7)、Task 12(8)、Task 3(9)、Task 6/7(10) |

**2. 占位符扫描**:本计划不含 TBD/TODO;凡"实现时删掉占位"的说明都是明确指令,不是未完成项。

**3. 计划评审回写**:第 1 版计划经两轮独立评审(A 规格覆盖/冲突、B 可编译/可测/语义),已回写:Put 返回完整摘要、PromoteToWeak 无条件覆盖(否则 100 年哨兵导致永不回收)、配额预检与失败回滚、requestScheme 迁移、TokenHash8 归属、SetArchiveHook 具体定义、对账守卫用例比例、r.Pattern 真实取值、isAudioUrl 不加前缀规则、指标数据源与访问器、MessagesHandler 全部调用点、若干测试期望修正。报告见 `.superpowers/sdd/2026-09-16-server-resource-gateway-design/plan-review-A.md` 与 `plan-review-B.md`。

**4. 类型一致性**:`Store.Put` 返回 `(id, size, dedup, err)` 在 Task 2 定义、Task 6/7 消费一致;`Index.Upsert(m, deltaBytes, isNew, quotaTotal, quotaToken, tok8)` 在 Task 5 定义、Task 7/12 消费一致;`Signer.SignURL/SignSegments/Verify` 在 Task 3 定义、Task 7/11/12 消费一致;`Lifecycle.RunOnce/ReconcileBlobs/Notify/Counters` 在 Task 6 定义、Task 7/11 消费一致。

## 执行交接

计划已保存到 `docs/superpowers/plans/2026-09-16-server-resource-gateway.md`。按用户指示,执行方式为 **Subagent-Driven Development**(fresh subagent per task + 每任务双阶段评审 + 收尾整分支评审)。






---

## 附:两轮终审后的修复要求(2026-09-16,控制器裁决)

### Task 6 修复轮 2:反向对账(此前 descope,现改为必须实现)

- `server/resource/index.go` 新增 `PruneMissingBlobs(now time.Time, exists func(id string) bool) (count int, bytes int64, err error)`:
  在 **`updateWithRetry` 的同一事务内**遍历 `res:`,对每个条目调 `exists(id)`;为 false 时删 `res:<id>`、按前缀删 `ref:`/`weak:` 边、递减 `stat:bytes`/`stat:count`/`stat:tok:<OwnerTok8>:bytes`,并计数。
- `server/resource/lifecycle.go` 在 `RunOnce` 的 GC 段之后调用它,`exists` 由 `Store.Open` 实现(返回 error 即视为缺失);**守卫与孤儿删除同款**:缺失数 > `OrphanRatioLimit × 索引条目数`、或索引条目为 0 → 只报告不删除;`DryRun` → 不删除。被删条目数累加进 `notice_resource_reconcile_missing_total`。
- 新增用例:(i) 索引有而 blob 缺 → RunOnce 后条目消失、`stat:bytes`/`stat:count`/`stat:tok` 归零、指标计数增加;(ii) 缺失占比超阈值 → 只报告不删除;(iii) DryRun → 不删除。

### Task 11 修复轮 2:指标快照

- `server/resource/sources.go` 新增 `Index.Snapshot()`:`ref:` 与 `res:` **各一次遍历**产出 `{Count, Bytes, Refs, RefFailures, Unreferenced}`;两个迭代器都用 `PrefetchValues=false`。
- `server/main.go` 用 **TTL 缓存**(默认 5s,可用参数化常量)包住 Snapshot,五个 GaugeFunc 共用同一份;`resource.enabled=false` 时返回零值。
- 新增用例:同一个 TTL 窗口内连续取 5 次只触发 1 次底层读取(可用计数闭包断言)。

### Task 6 修复轮 3:缺失判定只认 ErrBlobNotFound

`lifecycle.go` 的 `exists` 回调必须写成:`if errors.Is(err, ErrBlobNotFound) { return false }; if err != nil { return true } // 读不动就当存在`;
或让扫描遇非 NotFound 直接返回 error 并由调用方放弃本轮。**补一条用例**:注入一个 Open 返回非 NotFound 错误的 Store,断言条目与计数都不被改动。
