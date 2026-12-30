# notice-server 安全加固(S1–S4)实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 在不打断现网客户端的前提下,为 notice-server 增加可观测的 MQTT ACL、受信代理真实 IP 解析、凭证限流默认值与 `Retry-After`、以及可配置的 `?token=` 鉴权。

**Architecture:** 授权决策保留在既有的唯一 provider(`AuthHook.OnACLCheck`),只把实现委托到新增的纯匹配器 `broker/acl.go`;横切关注点(真实 IP、`Retry-After`)放进新的 HTTP 中间件 `httpx`;所有新行为默认"观察/关闭",可由配置逐项回退。服务器自身发布(webhook)在 `Broker.Publish` 内单独校验。

**Tech Stack:** Go 1.25、mochi-mqtt v2.7.9、标准库 `net/http`/`testing`;不新增第三方依赖。

**Spec:** `docs/superpowers/specs/2026-09-13-server-hardening-design.md`(第 2 版;本计划覆盖其 §6 WS-A 的 S1–S4)

## Global Constraints

- 约束 C1 随迁友好:逻辑落在新增文件;现有文件只做极小接入。
- 约束 C2 默认保守:S1 只观察;S2 开关默认 `false`;S4 `allow_query_token` 默认 `true`;S3 凭证限流默认 `20`。
- 约束 C3 可回退:每项都能由配置单独关闭。
- 约束 C6 不做 fail-closed:`AuthHook` 保持为 `OnACLCheck`/`OnConnectAuthenticate` 的唯一 provider,**不得**移除它的 `OnACLCheck`。
- 约束 C7 观测优先:可拦截项先日志+计数,再谈强制。
- 配置名与默认值(原样照抄):`mqtt.acl.publish_allow`/`subscribe_allow`(默认由 `mqtt.topic` 派生 + `$notice`)、`mqtt.acl.deny`(默认 `["$SYS"]`)、`mqtt.acl.enforce`(默认 `false`)、`rate_limit.credential_max_failures`(默认 `20`)、`rate_limit.trust_proxy.enabled`(默认 `false`)、`rate_limit.trust_proxy.cidrs`(默认 `[]`)、`auth.allow_query_token`(默认 `true`)。
- 测试命令一律在 `server/` 下执行:`go test ./...`;本计划每个任务结束都要在该目录跑一遍。
- **对 spec §5.2/§12.1 的实现细化(重要)**:为避免改动 `webhook.go`/`image.go`/`media.go` 三个高频随迁文件,`allow_query_token` 开关经 **request context** 承载,`ExtractToken`/`ValidateToken` **保持签名不变**;因此 spec §12.1 中"三个测试文件需同步签名"的条目在本计划中变为:只需**新增**开关相关测试,无需改既有测试。
- Commit 信息使用简体中文。
- **前置依赖**:本计划是 P1(无前置),必须在 **P2/P3/P4/P5 之前**完成——后续计划依赖本计划的 `ratelimit.RealIPResolver`/`httpx.*`/`handlers.WithAllowQueryToken`/`broker.ACL`/`attemptedCredential`。

---

## 文件结构

| 文件 | 职责 | 动作 |
|---|---|---|
| `server/config/config.go` | 新增配置字段与默认值;env 切片解析 | 修改 |
| `server/config.yaml` | 同步 `credential_max_failures: 20` | 修改 |
| `server/README.md` | 同步 S3 默认值文档(env 表 + 配置示例) | 修改 |
| `server/config/config_slice_test.go` | 配置默认值与 env 切片测试 | 新增 |
| `server/ratelimit/realip.go` | 受信代理真实 IP 解析 + context 载体 | 新增 |
| `server/ratelimit/realip_test.go` | 解析边界测试 | 新增 |
| `server/ratelimit/ratelimit.go` | `RetryAfterSeconds`;context 优先的 `GetClientIP` | 修改 |
| `server/ratelimit/retryafter_test.go` | 剩余封禁时间测试 | 新增 |
| `server/broker/broker.go` | `AuthHook` 委托 ACL;凭证 key 改 password 优先;注册 ACL | 修改 |
| `server/broker/acl.go` | 不可变主题匹配器 | 新增 |
| `server/broker/acl_test.go` | 匹配器与 `AuthHook` 观察/强制行为测试 | 新增 |
| `server/httpx/middleware.go` | 真实 IP 注入 + 429 `Retry-After` | 新增 |
| `server/httpx/middleware_test.go` | 中间件测试 | 新增 |
| `server/handlers/policy.go` | `allow_query_token` 的 context 开关 + 每请求一次告警 | 新增 |
| `server/handlers/policy_test.go` | 开关测试 | 新增 |
| `server/handlers/api.go` | `ExtractToken` 读取 context 开关 | 修改 |
| `server/main.go` | 组装中间件、解析 CIDR、注入凭证提取函数 | 修改 |
| `.gitlab-ci.yml` | `server-go` 增加 `go vet` | 修改 |

---

### Task 1: 配置骨架(S3 默认值 + ACL/受信代理/查询参数字段 + env 切片)

**Files:**
- Modify: `server/config/config.go`
- Modify: `server/config.yaml:72`
- Modify: `server/README.md`(环境变量表 `RATE_LIMIT_CREDENTIAL_MAX_FAILURES` 默认值)
- Test: `server/config/config_slice_test.go`(新增)

**Interfaces:**
- Consumes: 无。
- Produces:
  - `config.ACLConfig{PublishAllow, SubscribeAllow, Deny []string; Enforce bool}`,挂在 `MQTTConfig.ACL`。
  - `config.TrustProxyConfig{Enabled bool; CIDRs []string}`,挂在 `RateLimitConfig.TrustProxy`。
  - `config.AuthConfig.AllowQueryToken bool`。
  - `defaultConfig().RateLimit.CredentialMaxFailures == 20`。
  - `setFieldValue` 支持 `[]string`(逗号分隔、TrimSpace、丢弃空项)。

- [ ] **Step 1: 写失败测试**

新建 `server/config/config_slice_test.go`:

```go
package config

import (
	"reflect"
	"testing"
)

func TestEnvOverridesStringSlice(t *testing.T) {
	t.Setenv("RATE_LIMIT_TRUST_PROXY_CIDRS", "10.0.0.0/8, 192.168.0.0/16 ,, 172.16.0.0/12")
	cfg := defaultConfig()
	applyEnvOverrides(cfg)
	want := []string{"10.0.0.0/8", "192.168.0.0/16", "172.16.0.0/12"}
	if !reflect.DeepEqual(cfg.RateLimit.TrustProxy.CIDRs, want) {
		t.Fatalf("CIDRs = %#v, want %#v", cfg.RateLimit.TrustProxy.CIDRs, want)
	}
}

func TestEnvOverridesACLAllowList(t *testing.T) {
	t.Setenv("MQTT_ACL_PUBLISH_ALLOW", "notice,$notice")
	cfg := defaultConfig()
	applyEnvOverrides(cfg)
	want := []string{"notice", "$notice"}
	if !reflect.DeepEqual(cfg.MQTT.ACL.PublishAllow, want) {
		t.Fatalf("PublishAllow = %#v, want %#v", cfg.MQTT.ACL.PublishAllow, want)
	}
}

func TestSecurityDefaults(t *testing.T) {
	cfg := defaultConfig()
	if cfg.RateLimit.CredentialMaxFailures != 20 {
		t.Fatalf("CredentialMaxFailures = %d, want 20", cfg.RateLimit.CredentialMaxFailures)
	}
	if !cfg.Auth.AllowQueryToken {
		t.Fatal("AllowQueryToken 默认应为 true")
	}
	if cfg.MQTT.ACL.Enforce {
		t.Fatal("ACL.Enforce 默认应为 false")
	}
	if !reflect.DeepEqual(cfg.MQTT.ACL.Deny, []string{"$SYS"}) {
		t.Fatalf("ACL.Deny = %#v, want [\"$SYS\"]", cfg.MQTT.ACL.Deny)
	}
	if cfg.RateLimit.TrustProxy.Enabled {
		t.Fatal("TrustProxy.Enabled 默认应为 false")
	}
}
```

- [ ] **Step 2: 运行测试确认失败**

Run: `cd server && go test ./config/ -run 'TestEnvOverridesStringSlice|TestEnvOverridesACLAllowList|TestSecurityDefaults' -v`
Expected: FAIL(编译错误:`cfg.RateLimit.TrustProxy`、`cfg.MQTT.ACL`、`cfg.Auth.AllowQueryToken` 未定义)

- [ ] **Step 3: 加配置字段**

在 `server/config/config.go` 中,`MQTTConfig` 增加字段并新增 `ACLConfig`:

```go
// MQTTConfig MQTT Broker 配置
type MQTTConfig struct {
	TCPPort       string    `yaml:"tcp_port" env:"MQTT_TCP_PORT"`
	WSPort        string    `yaml:"ws_port" env:"MQTT_WS_PORT"`
	Topic         string    `yaml:"topic" env:"MQTT_TOPIC"`
	SessionExpiry uint32    `yaml:"session_expiry" env:"MQTT_SESSION_EXPIRY"`
	MessageExpiry uint32    `yaml:"message_expiry" env:"MQTT_MESSAGE_EXPIRY"`
	ACL           ACLConfig `yaml:"acl"`
}

// ACLConfig MQTT 授权允许集。条目是「字面命名空间前缀」(如 notice、$notice),
// 不是 MQTT filter:支持 notice 与 notice/<x>,不支持 notice/# 或 notice/+。
type ACLConfig struct {
	PublishAllow   []string `yaml:"publish_allow" env:"MQTT_ACL_PUBLISH_ALLOW"`
	SubscribeAllow []string `yaml:"subscribe_allow" env:"MQTT_ACL_SUBSCRIBE_ALLOW"`
	Deny           []string `yaml:"deny" env:"MQTT_ACL_DENY"`
	Enforce        bool     `yaml:"enforce" env:"MQTT_ACL_ENFORCE"`
}
```

`RateLimitConfig` 增加字段并新增 `TrustProxyConfig`:

```go
// TrustProxyConfig 受信反向代理配置;仅当 enabled=true 且 RemoteAddr 命中 cidrs 时才采信 XFF。
type TrustProxyConfig struct {
	Enabled bool     `yaml:"enabled" env:"RATE_LIMIT_TRUST_PROXY_ENABLED"`
	CIDRs   []string `yaml:"cidrs" env:"RATE_LIMIT_TRUST_PROXY_CIDRS"`
}
```

并在 `RateLimitConfig` 末尾加:`TrustProxy TrustProxyConfig \`yaml:"trust_proxy"\``。

`AuthConfig` 增加:

```go
type AuthConfig struct {
	Token           string `yaml:"token" env:"AUTH_TOKEN"`
	AllowQueryToken bool   `yaml:"allow_query_token" env:"AUTH_ALLOW_QUERY_TOKEN"`
	Generated       bool   `yaml:"-"`
}
```

- [ ] **Step 4: 更新默认值**

`defaultConfig()` 中:`Auth` 增加 `AllowQueryToken: true`;`RateLimit.CredentialMaxFailures` 由 `0` 改为 `20`;`MQTT` 增加 `ACL: ACLConfig{Deny: []string{"$SYS"}}`;`RateLimit` 增加 `TrustProxy: TrustProxyConfig{}`。

- [ ] **Step 5: env 支持切片**

在 `server/config/config.go` 的 `setFieldValue` 的 `switch` 中,新增分支(并在 import 中加 `"strings"`):

```go
	case reflect.Slice:
		if field.Type().Elem().Kind() != reflect.String {
			return fmt.Errorf("不支持的切片元素类型: %s", field.Type().Elem().Kind())
		}
		parts := strings.Split(value, ",")
		out := make([]string, 0, len(parts))
		for _, p := range parts {
			if s := strings.TrimSpace(p); s != "" {
				out = append(out, s)
			}
		}
		field.Set(reflect.ValueOf(out))
```

- [ ] **Step 6: 同步部署配置与文档**

- `server/config.yaml`:`credential_max_failures: 0` 改为 `credential_max_failures: 20`,并更新行内注释为"默认开启(0 关闭)"。
- `server/README.md`:环境变量表 `RATE_LIMIT_CREDENTIAL_MAX_FAILURES` 默认值 `0 → 20`;并同步第 139 行注释与第 142 行配置示例 `credential_max_failures: 0 → 20`(否则与 config.yaml 自相矛盾)。
- `server/config/config.go` 中 `CredentialMaxFailures` 行内注释同步为"默认 20,0 表示关闭"。

- [ ] **Step 7: 运行测试确认通过**

Run: `cd server && go test ./config/ -v && go test ./...`
Expected: PASS(config 全绿,其它包不回归)

- [ ] **Step 8: 提交**

```bash
git add server/config/config.go server/config.yaml server/config/config_slice_test.go server/README.md
git commit -m "feat(config): 新增 ACL/受信代理/查询参数配置字段与默认值,env 支持字符串切片"
```

---

### Task 2: 受信代理真实 IP 解析(S2 纯逻辑)

**Files:**
- Create: `server/ratelimit/realip.go`
- Test: `server/ratelimit/realip_test.go`

**Interfaces:**
- Consumes: `ratelimit.GetClientIP(r)`(现状实现)。
- Produces:
  - `NewRealIPResolver(enabled bool, cidrs []string) (*RealIPResolver, []string)` — 第二个返回值是非法的 CIDR 条目。
  - `(*RealIPResolver).Resolve(r *http.Request) string`。
  - `WithClientIP(ctx context.Context, ip string) context.Context` 与 `ClientIPFromContext(ctx) string`。

- [ ] **Step 1: 写失败测试**

新建 `server/ratelimit/realip_test.go`:

```go
package ratelimit

import (
	"net/http/httptest"
	"testing"
)

func TestRealIPResolverDisabledMatchesExisting(t *testing.T) {
	r, _ := NewRealIPResolver(false, nil)
	req := httptest.NewRequest("GET", "/", nil)
	req.RemoteAddr = "203.0.113.9:5555"
	req.Header.Set("X-Forwarded-For", "198.51.100.7")
	if got, want := r.Resolve(req), GetClientIP(req); got != want {
		t.Fatalf("disabled Resolve=%q, GetClientIP=%q", got, want)
	}
}

func TestRealIPResolverReportsBadCIDRs(t *testing.T) {
	_, bad := NewRealIPResolver(true, []string{"10.0.0.0/8", "not-a-cidr"})
	if len(bad) != 1 || bad[0] != "not-a-cidr" {
		t.Fatalf("bad = %#v, want [not-a-cidr]", bad)
	}
}

func TestRealIPResolverEnabled(t *testing.T) {
	r, _ := NewRealIPResolver(true, []string{"10.0.0.0/8"})
	cases := []struct {
		name   string
		remote string
		xff    string
		xreal  string
		want   string
	}{
		{"受信代理取最右非受信", "10.0.0.1:1234", "203.0.113.5, 10.0.0.2", "", "203.0.113.5"},
		{"非受信来源忽略 XFF", "203.0.113.9:1234", "1.2.3.4", "", "203.0.113.9"},
		{"全受信取最左", "10.0.0.1:1234", "10.0.0.2, 10.0.0.3", "", "10.0.0.2"},
		{"非法段被跳过", "10.0.0.1:1234", "not-an-ip, 203.0.113.5", "", "203.0.113.5"},
		{"X-Real-IP 回退", "10.0.0.1:1234", "", "203.0.113.6", "203.0.113.6"},
		{"IPv6 方括号", "10.0.0.1:1234", "[2001:db8::1]", "", "2001:db8::1"},
		{"全部非法回退 RemoteAddr", "10.0.0.1:1234", "garbage", "", "10.0.0.1"},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			req := httptest.NewRequest("GET", "/", nil)
			req.RemoteAddr = c.remote
			if c.xff != "" {
				req.Header.Set("X-Forwarded-For", c.xff)
			}
			if c.xreal != "" {
				req.Header.Set("X-Real-IP", c.xreal)
			}
			if got := r.Resolve(req); got != c.want {
				t.Fatalf("Resolve = %q, want %q", got, c.want)
			}
		})
	}
}
```

- [ ] **Step 2: 运行测试确认失败**

Run: `cd server && go test ./ratelimit/ -run TestRealIPResolver -v`
Expected: FAIL(`undefined: NewRealIPResolver`)

- [ ] **Step 3: 实现解析器与 context 载体**

新建 `server/ratelimit/realip.go`:

```go
package ratelimit

import (
	"context"
	"net"
	"net/http"
	"strings"
)

type clientIPKey struct{}

// WithClientIP 把解析后的真实 IP 放入 request context。
func WithClientIP(ctx context.Context, ip string) context.Context {
	return context.WithValue(ctx, clientIPKey{}, ip)
}

// ClientIPFromContext 读取 WithClientIP 注入的 IP;无则返回空串。
func ClientIPFromContext(ctx context.Context) string {
	if v, ok := ctx.Value(clientIPKey{}).(string); ok {
		return v
	}
	return ""
}

// RealIPResolver 按受信代理配置解析客户端真实 IP。
type RealIPResolver struct {
	enabled bool
	cidrs   []*net.IPNet
}

// NewRealIPResolver 构造解析器;返回无法解析的 CIDR 条目(调用方应告警)。
func NewRealIPResolver(enabled bool, cidrs []string) (*RealIPResolver, []string) {
	var nets []*net.IPNet
	var bad []string
	for _, raw := range cidrs {
		c := strings.TrimSpace(raw)
		if c == "" {
			continue
		}
		if _, n, err := net.ParseCIDR(c); err == nil {
			nets = append(nets, n)
			continue
		}
		if ip := net.ParseIP(c); ip != nil {
			bits := 128
			if ip.To4() != nil {
				bits = 32
			}
			nets = append(nets, &net.IPNet{IP: ip, Mask: net.CIDRMask(bits, bits)})
			continue
		}
		bad = append(bad, c)
	}
	return &RealIPResolver{enabled: enabled, cidrs: nets}, bad
}

func (r *RealIPResolver) trust(ip net.IP) bool {
	for _, n := range r.cidrs {
		if n.Contains(ip) {
			return true
		}
	}
	return false
}

func hostOnly(remote string) string {
	if h, _, err := net.SplitHostPort(remote); err == nil {
		return h
	}
	return remote
}

func parseIPCandidate(s string) net.IP {
	s = strings.TrimSpace(s)
	if s == "" {
		return nil
	}
	s = strings.Trim(s, "[]")
	return net.ParseIP(s)
}

// Resolve 返回用于限流的客户端 IP。
func (r *RealIPResolver) Resolve(req *http.Request) string {
	if !r.enabled {
		return GetClientIP(req) // 与改造前逐例一致
	}
	remote := hostOnly(req.RemoteAddr)
	remoteIP := parseIPCandidate(remote)
	if remoteIP == nil || !r.trust(remoteIP) {
		if remoteIP != nil {
			return remoteIP.String()
		}
		return remote
	}
	if xff := req.Header.Get("X-Forwarded-For"); xff != "" {
		parts := strings.Split(xff, ",")
		for i := len(parts) - 1; i >= 0; i-- {
			if ip := parseIPCandidate(parts[i]); ip != nil && !r.trust(ip) {
				return ip.String()
			}
		}
		for _, p := range parts {
			if ip := parseIPCandidate(p); ip != nil {
				return ip.String()
			}
		}
	}
	if ip := parseIPCandidate(req.Header.Get("X-Real-IP")); ip != nil {
		return ip.String()
	}
	return remote
}
```

- [ ] **Step 4: 运行测试确认通过**

Run: `cd server && go test ./ratelimit/ -run TestRealIPResolver -v`
Expected: PASS

- [ ] **Step 5: 提交**

```bash
git add server/ratelimit/realip.go server/ratelimit/realip_test.go
git commit -m "feat(ratelimit): 受信代理真实 IP 解析器(enabled=false 时逐例等价原 GetClientIP)"
```

---

### Task 3: 限流剩余时间与凭证 key 修正(S3 逻辑)

**Files:**
- Modify: `server/ratelimit/ratelimit.go`
- Modify: `server/broker/broker.go`
- Test: `server/ratelimit/retryafter_test.go`(新增)
- Test: `server/broker/acl_test.go`(本任务只加凭证 key 用例,ACL 用例在 Task 6 补齐)

**Interfaces:**
- Consumes: `Limiter` 现有 `failures`/`global.blockedUntil`/`config.BlockTime`。
- Produces:
  - `(*Limiter).RetryAfterSeconds(ip, attemptedCredential string) int`(无封禁返回 0;否则向上取整、下限 1、上限 `BlockTime`)。
  - `broker.attemptedCredential(username, password string) string`(password 优先)。

- [ ] **Step 1: 写失败测试**

新建 `server/ratelimit/retryafter_test.go`:

```go
package ratelimit

import (
	"testing"
	"time"
)

func TestRetryAfterSeconds(t *testing.T) {
	lim := New(Config{
		MaxFailures:           1,
		BlockTime:             30 * time.Second,
		WindowTime:            time.Minute,
		CredentialMaxFailures: 1,
	})
	if got := lim.RetryAfterSeconds("1.2.3.4", "bad"); got != 0 {
		t.Fatalf("未封禁应为 0, got %d", got)
	}
	// 首次失败只记录计数,第 2 次(达到阈值)才进入封禁
	lim.RecordFailure("1.2.3.4", "bad")
	lim.RecordFailure("1.2.3.4", "bad")
	got := lim.RetryAfterSeconds("1.2.3.4", "bad")
	if got < 1 || got > 30 {
		t.Fatalf("剩余秒数应在 [1,30], got %d", got)
	}
}

func TestRetryAfterSecondsGlobal(t *testing.T) {
	lim := New(Config{
		MaxFailures:        100,
		BlockTime:          30 * time.Second,
		WindowTime:         time.Minute,
		GlobalMaxPerMinute: 1,
		GlobalBlockTime:    20 * time.Second,
	})
	lim.RecordFailure("1.2.3.4", "")
	if got := lim.RetryAfterSeconds("1.2.3.4", ""); got < 1 || got > 20 {
		t.Fatalf("全局剩余秒数应在 [1,20], got %d", got)
	}
}
```

在 `server/broker/acl_test.go` 中新增:

```go
package broker

import "testing"

func TestAttemptedCredentialPrefersPassword(t *testing.T) {
	if got := attemptedCredential("token", "real-token"); got != "real-token" {
		t.Fatalf("password 優先, got %q", got)
	}
	if got := attemptedCredential("only-user", ""); got != "only-user" {
		t.Fatalf("password 为空时用 username, got %q", got)
	}
	if got := attemptedCredential("", ""); got != "" {
		t.Fatalf("都为空应为空, got %q", got)
	}
}
```

- [ ] **Step 2: 运行测试确认失败**

Run: `cd server && go test ./ratelimit/ -run TestRetryAfterSeconds -v; go test ./broker/ -run TestAttemptedCredential -v`
Expected: FAIL(`lim.RetryAfterSeconds undefined`、`attemptedCredential undefined`)

- [ ] **Step 3: 实现 RetryAfterSeconds**

在 `server/ratelimit/ratelimit.go` 增加(import 加 `"math"`):

```go
// RetryAfterSeconds 返回三个维度剩余封禁时间的最大值(秒,向上取整,下限 1,上限 BlockTime)。
// 当前无任何封禁时返回 0。
func (l *Limiter) RetryAfterSeconds(ip, attemptedCredential string) int {
	l.mu.RLock()
	defer l.mu.RUnlock()

	now := time.Now()
	var max time.Duration
	consider := func(rec *failureRecord) {
		if rec == nil || rec.blockedAt.IsZero() {
			return
		}
		if d := l.config.BlockTime - now.Sub(rec.blockedAt); d > max {
			max = d
		}
	}
	if ip != "" {
		consider(l.failures[ip])
	}
	if key := credentialKey(attemptedCredential); key != "" {
		consider(l.failures[key])
	}
	if l.config.GlobalMaxPerMinute > 0 && now.Before(l.global.blockedUntil) {
		if d := l.global.blockedUntil.Sub(now); d > max {
			max = d
		}
	}
	if max <= 0 {
		return 0
	}
	secs := int(math.Ceil(max.Seconds()))
	if secs < 1 {
		secs = 1
	}
	if limit := int(l.config.BlockTime.Seconds()); limit > 0 && secs > limit {
		secs = limit
	}
	return secs
}
```

- [ ] **Step 4: 实现凭证 key 修正**

在 `server/broker/broker.go` 增加纯函数,并把 `AuthHook.OnConnectAuthenticate` 中的取值改为调用它:

```go
// attemptedCredential 选择用于「按错误凭证」限流的 key:password 优先,为空则用 username。
// 原因:第三种认证方式(username 常量 + password=真实 token)下,以 username 为 key 会在
// 20 次失败后把使用同一常量 username 的合法客户端一起封禁。
func attemptedCredential(username, password string) string {
	if password != "" {
		return password
	}
	return username
}
```

把 `OnConnectAuthenticate` 中原来的:

```go
	attemptedCredential := username
	if attemptedCredential == "" {
		attemptedCredential = password
	}
```

替换为:

```go
	attempted := attemptedCredential(username, password)
```

并把该函数后续对 `attemptedCredential` 变量的引用(`IsBlocked`/`RecordFailure`)改用 `attempted`。

- [ ] **Step 5: 运行测试确认通过**

Run: `cd server && go test ./ratelimit/ ./broker/ -v && go test ./...`
Expected: PASS

- [ ] **Step 6: 提交**

```bash
git add server/ratelimit/ratelimit.go server/ratelimit/retryafter_test.go server/broker/broker.go server/broker/acl_test.go
git commit -m "feat(ratelimit): 新增剩余封禁时间查询;限流凭证 key 改为 password 优先"
```

---

### Task 4: HTTP 中间件与接线(S2 接线 + S3 响应头)

**Files:**
- Create: `server/httpx/middleware.go`
- Modify: `server/ratelimit/ratelimit.go`(`GetClientIP` 优先读 context)
- Modify: `server/main.go`
- Test: `server/httpx/middleware_test.go`

**Interfaces:**
- Consumes: `ratelimit.RealIPResolver`、`ratelimit.WithClientIP`、`ratelimit.ClientIPFromContext`、`(*Limiter).RetryAfterSeconds`、`ratelimit.GetClientIP`。
- Produces:
  - `httpx.CredentialFunc func(*http.Request) string`
  - `httpx.WithRealIP(resolver *ratelimit.RealIPResolver, next http.Handler) http.Handler`
  - `httpx.WithRetryAfter(limiter *ratelimit.Limiter, cred CredentialFunc, next http.Handler) http.Handler`

- [ ] **Step 1: 写失败测试**

新建 `server/httpx/middleware_test.go`:

```go
package httpx

import (
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"notice-server/ratelimit"
)

func newLimiter() *ratelimit.Limiter {
	return ratelimit.New(ratelimit.Config{
		MaxFailures:           1,
		BlockTime:             60 * time.Second,
		WindowTime:            time.Minute,
		CredentialMaxFailures: 1,
	})
}

func TestRealIPInjectedIntoContext(t *testing.T) {
	resolver, _ := ratelimit.NewRealIPResolver(false, nil)
	var seen string
	h := WithRealIP(resolver, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		seen = ratelimit.GetClientIP(r)
	}))
	req := httptest.NewRequest("GET", "/x", nil)
	req.RemoteAddr = "203.0.113.9:1234"
	h.ServeHTTP(httptest.NewRecorder(), req)
	if seen != "203.0.113.9" {
		t.Fatalf("GetClientIP = %q, want 203.0.113.9", seen)
	}
}

func TestRetryAfterOn429(t *testing.T) {
	lim := newLimiter()
	// MaxFailures=1 时限流器在第 2 次失败才封禁
	lim.RecordFailure("1.2.3.4", "tok")
	lim.RecordFailure("1.2.3.4", "tok")

	mux := http.NewServeMux()
	mux.HandleFunc("/x", func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusTooManyRequests)
	})
	resolver, _ := ratelimit.NewRealIPResolver(false, nil)
	h := WithRealIP(resolver, WithRetryAfter(lim, func(*http.Request) string { return "tok" }, mux))

	req := httptest.NewRequest("GET", "/x", nil)
	req.RemoteAddr = "1.2.3.4:1234"
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, req)

	if rec.Code != http.StatusTooManyRequests {
		t.Fatalf("code = %d", rec.Code)
	}
	if rec.Header().Get("Retry-After") == "" {
		t.Fatal("429 响应缺少 Retry-After")
	}
}

func TestNoRetryAfterOn200(t *testing.T) {
	lim := newLimiter()
	mux := http.NewServeMux()
	mux.HandleFunc("/ok", func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(http.StatusOK) })
	resolver, _ := ratelimit.NewRealIPResolver(false, nil)
	h := WithRealIP(resolver, WithRetryAfter(lim, func(*http.Request) string { return "tok" }, mux))

	req := httptest.NewRequest("GET", "/ok", nil)
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	if rec.Header().Get("Retry-After") != "" {
		t.Fatal("200 响应不应带 Retry-After")
	}
}
```

- [ ] **Step 2: 运行测试确认失败**

Run: `cd server && go test ./httpx/ -v`
Expected: FAIL(`undefined: WithRealIP`)

- [ ] **Step 3: 让 GetClientIP 优先读 context**

在 `server/ratelimit/ratelimit.go` 的 `GetClientIP` 开头插入:

```go
	if ip := ClientIPFromContext(r.Context()); ip != "" {
		return ip
	}
```

- [ ] **Step 4: 实现中间件**

新建 `server/httpx/middleware.go`:

```go
package httpx

import (
	"io"
	"net/http"
	"strconv"

	"notice-server/ratelimit"
)

// CredentialFunc 从请求中提取本次尝试的凭证(供按凭证限流与 Retry-After 使用)。
type CredentialFunc func(*http.Request) string

// WithRealIP 解析真实 IP 并注入 request context;GetClientIP 会优先读取它。
func WithRealIP(resolver *ratelimit.RealIPResolver, next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		ip := resolver.Resolve(r)
		next.ServeHTTP(w, r.WithContext(ratelimit.WithClientIP(r.Context(), ip)))
	})
}

// WithRetryAfter 在 429 响应的 WriteHeader 拦截点写入 Retry-After。
func WithRetryAfter(limiter *ratelimit.Limiter, cred CredentialFunc, next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		next.ServeHTTP(&retryAfterWriter{ResponseWriter: w, limiter: limiter, cred: cred, req: r}, r)
	})
}

type retryAfterWriter struct {
	http.ResponseWriter
	limiter *ratelimit.Limiter
	cred    CredentialFunc
	req     *http.Request
}

func (w *retryAfterWriter) WriteHeader(status int) {
	if status == http.StatusTooManyRequests {
		credential := ""
		if w.cred != nil {
			credential = w.cred(w.req)
		}
		if secs := w.limiter.RetryAfterSeconds(ratelimit.GetClientIP(w.req), credential); secs > 0 {
			w.Header().Set("Retry-After", strconv.Itoa(secs))
		}
	}
	w.ResponseWriter.WriteHeader(status)
}

// ReadFrom 透传,避免静态文件失去 sendfile/ReaderFrom 优化。
func (w *retryAfterWriter) ReadFrom(src io.Reader) (int64, error) {
	if rf, ok := w.ResponseWriter.(io.ReaderFrom); ok {
		return rf.ReadFrom(src)
	}
	return io.Copy(w.ResponseWriter, src)
}

// Flush 透传 http.Flusher。
func (w *retryAfterWriter) Flush() {
	if f, ok := w.ResponseWriter.(http.Flusher); ok {
		f.Flush()
	}
}
```

- [ ] **Step 5: 在 main.go 接线**

在 `server/main.go` 的 `authLimiter` 创建之后加入:

```go
	// 受信代理真实 IP 解析(P1/S2)
	resolver, badCIDRs := ratelimit.NewRealIPResolver(cfg.RateLimit.TrustProxy.Enabled, cfg.RateLimit.TrustProxy.CIDRs)
	for _, bad := range badCIDRs {
		logger.Warn("忽略非法的受信代理 CIDR", "cidr", bad)
	}
	if cfg.RateLimit.TrustProxy.Enabled && len(cfg.RateLimit.TrustProxy.CIDRs) == 0 {
		logger.Warn("已启用受信代理判定但未配置 CIDR:所有客户端将共用同一限流桶")
	}
```

把文件末尾的:

```go
	if err := http.ListenAndServe(addr, nil); err != nil {
```

改为:

```go
	handler := httpx.WithRealIP(resolver, httpx.WithRetryAfter(authLimiter, handlers.ExtractToken, http.DefaultServeMux))
	if err := http.ListenAndServe(addr, handler); err != nil {
```

并在 import 中加入 `"notice-server/httpx"`。

- [ ] **Step 6: 运行测试确认通过**

Run: `cd server && go test ./httpx/ ./ratelimit/ -v && go build ./... && go test ./...`
Expected: PASS,且 `go build ./...` 成功

- [ ] **Step 7: 提交**

```bash
git add server/httpx/middleware.go server/httpx/middleware_test.go server/ratelimit/ratelimit.go server/main.go
git commit -m "feat(httpx): 真实 IP 注入与 429 Retry-After 中间件并接入 main"
```

---

### Task 5: 可配置的 `?token=`(S4)

**Files:**
- Create: `server/handlers/policy.go`
- Modify: `server/handlers/api.go`
- Test: `server/handlers/policy_test.go`

**Interfaces:**
- Consumes: `config.AuthConfig.AllowQueryToken`(Task 1)。
- Produces:
  - `handlers.WithAllowQueryToken(ctx context.Context, allow bool) context.Context`
  - `handlers.AllowQueryTokenFromContext(ctx) bool`(缺省 `true`)
  - `ExtractToken` / `ValidateToken` **签名保持不变**。

- [ ] **Step 1: 写失败测试**

新建 `server/handlers/policy_test.go`:

```go
package handlers

import (
	"net/http/httptest"
	"testing"
)

func TestQueryTokenAllowedByDefault(t *testing.T) {
	req := httptest.NewRequest("GET", "/messages?token=abc", nil)
	if got := ExtractToken(req); got != "abc" {
		t.Fatalf("ExtractToken = %q, want abc", got)
	}
}

func TestQueryTokenDisabledByContext(t *testing.T) {
	req := httptest.NewRequest("GET", "/messages?token=abc", nil)
	req = req.WithContext(WithAllowQueryToken(req.Context(), false))
	if got := ExtractToken(req); got != "" {
		t.Fatalf("开关关闭时应忽略查询参数, got %q", got)
	}
}

func TestBearerUnaffectedByDisabledQueryToken(t *testing.T) {
	req := httptest.NewRequest("GET", "/messages", nil)
	req.Header.Set("Authorization", "Bearer xyz")
	req = req.WithContext(WithAllowQueryToken(req.Context(), false))
	if got := ExtractToken(req); got != "xyz" {
		t.Fatalf("Bearer 不应受影响, got %q", got)
	}
}

func TestValidateTokenHonorsSwitch(t *testing.T) {
	req := httptest.NewRequest("GET", "/messages?token=abc", nil)
	req = req.WithContext(WithAllowQueryToken(req.Context(), false))
	if ValidateToken(req, "abc") {
		t.Fatal("开关关闭时 ValidateToken 不应通过查询参数")
	}
}
```

- [ ] **Step 2: 运行测试确认失败**

Run: `cd server && go test ./handlers/ -run 'TestQueryToken|TestBearerUnaffected|TestValidateTokenHonors' -v`
Expected: FAIL(`undefined: WithAllowQueryToken`)

- [ ] **Step 3: 实现 context 开关**

新建 `server/handlers/policy.go`:

```go
package handlers

import (
	"context"
	"net/http"
	"sync"

	"notice-server/logger"
)

type allowQueryTokenKey struct{}
type queryTokenWarnKey struct{}

// WithAllowQueryToken 在 request context 中设置是否允许 ?token= 鉴权(缺省允许)。
func WithAllowQueryToken(ctx context.Context, allow bool) context.Context {
	return context.WithValue(ctx, allowQueryTokenKey{}, allow)
}

// AllowQueryTokenFromContext 读取开关;未设置时缺省 true(向后兼容)。
func AllowQueryTokenFromContext(ctx context.Context) bool {
	if v, ok := ctx.Value(allowQueryTokenKey{}).(bool); ok {
		return v
	}
	return true
}

// warnQueryTokenOnce 每个请求最多告警一次(ExtractToken 单请求会被调用多次)。
func warnQueryTokenOnce(r *http.Request) {
	once, _ := r.Context().Value(queryTokenWarnKey{}).(*sync.Once)
	if once == nil {
		return
	}
	once.Do(func() {
		if AllowQueryTokenFromContext(r.Context()) {
			logger.Warn("检测到以 ?token= 查询参数鉴权,建议改用 Authorization: Bearer", "path", r.URL.Path)
		} else {
			logger.Warn("已禁用 ?token= 查询参数鉴权,该请求被忽略", "path", r.URL.Path)
		}
	})
}

// WithQueryTokenWarnOnce 为每个请求预置一次性告警器;应在中间件里调用。
func WithQueryTokenWarnOnce(ctx context.Context) context.Context {
	return context.WithValue(ctx, queryTokenWarnKey{}, &sync.Once{})
}
```

- [ ] **Step 4: 改 ExtractToken**

把 `server/handlers/api.go` 的 `ExtractToken` 改为:

```go
func ExtractToken(r *http.Request) string {
	var token string
	if auth := r.Header.Get("Authorization"); auth != "" {
		if len(auth) > 7 && auth[:7] == "Bearer " {
			token = auth[7:]
		} else {
			token = auth
		}
	} else if token = r.Header.Get("X-Auth-Token"); token == "" {
		if q := r.URL.Query().Get("token"); q != "" {
			warnQueryTokenOnce(r)
			if AllowQueryTokenFromContext(r.Context()) {
				token = q
			}
		}
	}
	return TruncateToken(token, MaxTokenLength)
}
```

`ValidateToken` 无需改动(它内部调用 `ExtractToken`,自动继承开关)。

- [ ] **Step 5: 在 main.go 注入开关与一次性告警**

在 `server/main.go` 组装 handler 处,把 Task 4 的:

```go
	handler := httpx.WithRealIP(resolver, httpx.WithRetryAfter(authLimiter, handlers.ExtractToken, http.DefaultServeMux))
```

改为:

```go
	authPolicy := func(next http.Handler) http.Handler {
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			ctx := handlers.WithQueryTokenWarnOnce(r.Context())
			ctx = handlers.WithAllowQueryToken(ctx, cfg.Auth.AllowQueryToken)
			next.ServeHTTP(w, r.WithContext(ctx))
		})
	}
	// authPolicy 在 WithRetryAfter 外层:429 分支读取凭证时开关上下文已就绪,
	// 与 handler 的鉴权口径一致。
	handler := httpx.WithRealIP(resolver,
		authPolicy(
			httpx.WithRetryAfter(authLimiter, handlers.ExtractToken, http.DefaultServeMux)))
```

- [ ] **Step 6: 运行测试确认通过**

Run: `cd server && go test ./handlers/ -v && go test ./...`
Expected: PASS(含既有 `api_test.go`/`webhook_test.go`/`image_test.go`,因签名未变无需修改)

- [ ] **Step 7: 提交**

```bash
git add server/handlers/policy.go server/handlers/policy_test.go server/handlers/api.go server/main.go
git commit -m "feat(auth): ?token= 查询参数鉴权可配置关闭,默认允许并每请求告警一次"
```

---

### Task 6: MQTT ACL 观察模式(S1)

**Files:**
- Create: `server/broker/acl.go`
- Modify: `server/broker/broker.go`(`Config`、`Broker`、`Start`、`Publish`、`AuthHook`)
- Modify: `server/main.go`(把新配置传入 `broker.Config`)
- Test: `server/broker/acl_test.go`(补齐 ACL 用例)

**Interfaces:**
- Consumes: `config.ACLConfig`(Task 1)。
- Produces:
  - `broker.NewACL(publishAllow, subscribeAllow, deny []string) (*ACL, []string)`
  - `(*ACL).Allowed(topic string, write bool) bool`
  - `broker.Config` 新增 `ACLPublishAllow, ACLSubscribeAllow, ACLDeny []string; ACLEnforce bool`。

- [ ] **Step 1: 写失败测试**

在 `server/broker/acl_test.go` 追加:

```go
func TestACLAllowed(t *testing.T) {
	acl, warn := NewACL([]string{"notice", "$notice"}, []string{"notice", "$notice"}, []string{"$SYS"})
	if len(warn) != 0 {
		t.Fatalf("不应有告警: %v", warn)
	}
	cases := []struct {
		name  string
		topic string
		write bool
		want  bool
	}{
		{"默认主题发布", "notice", true, true},
		{"子主题发布", "notice/alert", true, true},
		{"探活主题发布", "$notice/ping", true, true},
		{"命名空间外拒绝", "other", true, false},
		{"前缀相似但不匹配", "noticex", true, false},
		{"deny 优先", "$SYS/broker", true, false},
		{"deny 大小写不敏感", "$sys/broker", true, false},
		{"共享订阅剥离前缀", "$share/g/notice/#", false, true},
		{"通配根不允许", "#", false, false},
		{"订阅通知主题", "notice/#", false, true},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			if got := acl.Allowed(c.topic, c.write); got != c.want {
				t.Fatalf("Allowed(%q, write=%v) = %v, want %v", c.topic, c.write, got, c.want)
			}
		})
	}
}

func TestNewACLRejectsWildcardEntries(t *testing.T) {
	_, warn := NewACL([]string{"notice/#", "notice"}, nil, nil)
	if len(warn) != 1 || warn[0] != "notice/#" {
		t.Fatalf("warn = %#v, want [notice/#]", warn)
	}
}

func TestACLNormalizesTrailingSlash(t *testing.T) {
	acl, _ := NewACL([]string{"notice/"}, nil, nil)
	if !acl.Allowed("notice/a", true) {
		t.Fatal("应规范化尾部斜杠")
	}
}

func TestAuthHookObserveAlwaysAllows(t *testing.T) {
	acl, _ := NewACL([]string{"notice"}, []string{"notice"}, []string{"$SYS"})
	h := &AuthHook{acl: acl, enforce: false}
	if !h.OnACLCheck(nil, "forbidden/topic", true) {
		t.Fatal("观察模式必须放行")
	}
}

func TestAuthHookEnforceAppliesACL(t *testing.T) {
	acl, _ := NewACL([]string{"notice"}, []string{"notice"}, []string{"$SYS"})
	h := &AuthHook{acl: acl, enforce: true}
	if h.OnACLCheck(nil, "forbidden", true) {
		t.Fatal("强制模式应拒绝越权主题")
	}
	if !h.OnACLCheck(nil, "notice/a", true) {
		t.Fatal("强制模式应放行允许集内主题")
	}
}

// provider 不变式:mochi 的 OnACLCheck/OnConnectAuthenticate 为「或」语义,
// 零 provider 会全量拒绝,多于一个会被恒 true 的 provider 短路。
func TestCountProviders(t *testing.T) {
	hooks := []mqtt.Hook{&AuthHook{}, new(LogHook)}
	if got := countProviders(hooks, mqtt.OnACLCheck); got != 1 {
		t.Fatalf("OnACLCheck provider 数 = %d, want 1", got)
	}
	if got := countProviders(hooks, mqtt.OnConnectAuthenticate); got != 1 {
		t.Fatalf("OnConnectAuthenticate provider 数 = %d, want 1", got)
	}
}
```

- [ ] **Step 2: 运行测试确认失败**

Run: `cd server && go test ./broker/ -run 'TestACL|TestNewACL|TestAuthHook' -v`
Expected: FAIL(`undefined: NewACL`)

- [ ] **Step 3: 实现匹配器**

新建 `server/broker/acl.go`:

```go
package broker

import "strings"

// ACL 不可变主题匹配器。条目是「字面命名空间前缀」,不是 MQTT filter。
type ACL struct {
	publishAllow   []string
	subscribeAllow []string
	deny           []string
}

// NewACL 构造匹配器;含通配符(#/+)、空白的条目被剔除,返回被剔除的条目供告警。
func NewACL(publishAllow, subscribeAllow, deny []string) (*ACL, []string) {
	var dropped []string
	normalize := func(in []string) []string {
		out := make([]string, 0, len(in))
		for _, raw := range in {
			s := strings.TrimSpace(raw)
			if s == "" {
				continue
			}
			if strings.ContainsAny(s, "#+") {
				dropped = append(dropped, raw)
				continue
			}
			// 含 # / + 的条目已在上方被剔除,这里只去尾斜杠
			s = strings.TrimSuffix(s, "/")
			if s != "" {
				out = append(out, s)
			}
		}
		return out
	}
	return &ACL{
		publishAllow:   normalize(publishAllow),
		subscribeAllow: normalize(subscribeAllow),
		deny:           normalize(deny),
	}, dropped
}

// stripSharePrefix 去掉共享订阅前缀 $share/<group>/。
func stripSharePrefix(topic string) string {
	const prefix = "$share/"
	if !strings.HasPrefix(topic, prefix) {
		return topic
	}
	rest := topic[len(prefix):]
	if i := strings.IndexByte(rest, '/'); i >= 0 {
		return rest[i+1:]
	}
	return rest
}

func prefixMatch(topic, ns string) bool {
	return topic == ns || strings.HasPrefix(topic, ns+"/")
}

// Allowed 判定主题是否在允许集内:deny 优先,大小写不敏感。
func (a *ACL) Allowed(topic string, write bool) bool {
	if a == nil {
		return true
	}
	t := strings.ToLower(stripSharePrefix(strings.TrimSpace(topic)))
	for _, d := range a.deny {
		if prefixMatch(t, strings.ToLower(d)) {
			return false
		}
	}
	allow := a.subscribeAllow
	if write {
		allow = a.publishAllow
	}
	for _, ns := range allow {
		if prefixMatch(t, strings.ToLower(ns)) {
			return true
		}
	}
	return false
}
```

- [ ] **Step 4: 让 AuthHook 委托匹配器**

在 `server/broker/broker.go`:

1) `Config` 增加字段:

```go
	ACLPublishAllow   []string // 允许发布的命名空间前缀
	ACLSubscribeAllow []string // 允许订阅/读取的命名空间前缀
	ACLDeny           []string // 显式拒绝
	ACLEnforce        bool     // true=拦截;false=仅观察
```

2) `Broker` 结构增加 `acl *ACL`。

3) `AuthHook` 结构增加:

```go
	acl     *ACL
	enforce bool
```

4) `AuthHook.OnACLCheck` 改为:

```go
// OnACLCheck 授权检查。enforce=false 时只观察(记录后放行),保持现网行为不变。
func (h *AuthHook) OnACLCheck(cl *mqtt.Client, topic string, write bool) bool {
	allowed := h.acl.Allowed(topic, write)
	if !allowed {
		direction := "read"
		if write {
			direction = "write"
		}
		clientID, ip := "", ""
		if cl != nil {
			clientID = cl.ID
			ip = mqttClientIP(cl.Net.Remote)
		}
		if direction == "write" {
			logger.Warn("ACL 违规(观察模式,未拦截)", "direction", direction, "client_id", clientID, "ip", ip, "topic", topic)
		} else {
			logger.Debug("ACL 读违规(观察模式,未拦截)", "direction", direction, "client_id", clientID, "topic", topic)
		}
	}
	if !h.enforce {
		return true
	}
	return allowed
}
```

5) `Start` 中在 `AddHook(&AuthHook{...})` 之前构造 ACL:

```go
	publishAllow := b.config.ACLPublishAllow
	subscribeAllow := b.config.ACLSubscribeAllow
	if len(publishAllow) == 0 {
		publishAllow = []string{b.topic, "$notice"}
	}
	if len(subscribeAllow) == 0 {
		subscribeAllow = []string{b.topic, "$notice"}
	}
	deny := b.config.ACLDeny
	if len(deny) == 0 {
		deny = []string{"$SYS"}
	}
	acl, dropped := NewACL(publishAllow, subscribeAllow, deny)
	for _, entry := range dropped {
		logger.Warn("ACL 条目含通配符,已忽略(条目应为字面命名空间前缀)", "entry", entry)
	}
	b.acl = acl
	if !acl.Allowed(b.topic, true) {
		logger.Warn("mqtt.topic 不在 ACL 发布允许集内", "topic", b.topic)
	}
```

并把 `AddHook(&AuthHook{...})` 改为:

```go
	if err := b.server.AddHook(&AuthHook{
		token:   b.config.AuthToken,
		limiter: b.config.AuthLimiter,
		acl:     acl,
		enforce: b.config.ACLEnforce,
	}, nil); err != nil {
		return err
	}
```

6) `Broker.Publish` 增加服务端发布校验:

```go
func (b *Broker) Publish(topic string, msg Message) error {
	if b.acl != nil && !b.acl.Allowed(topic, true) {
		if b.config.ACLEnforce {
			return fmt.Errorf("topic %q 不在发布允许集内", topic)
		}
		logger.Warn("服务端发布主题不在 ACL 允许集内(观察模式)", "topic", topic)
	}
	payload, err := json.Marshal(msg)
	if err != nil {
		return err
	}
	return b.server.Publish(topic, payload, false, 1)
}
```

(import 增加 `"fmt"`,若尚未引入。)

7) `server/main.go` 的 `brokerCfg` 增加:

```go
		ACLPublishAllow:   cfg.MQTT.ACL.PublishAllow,
		ACLSubscribeAllow: cfg.MQTT.ACL.SubscribeAllow,
		ACLDeny:           cfg.MQTT.ACL.Deny,
		ACLEnforce:        cfg.MQTT.ACL.Enforce,
```

8) **provider 不变式(启动断言)**:在 `broker/acl.go` 增加纯函数,并在 `Start` 里用「本次实际 AddHook 的 hook 列表」断言:

```go
// countProviders 统计提供指定事件的 hook 数(纯函数,便于单测)。
func countProviders(hooks []mqtt.Hook, event byte) int {
	n := 0
	for _, h := range hooks {
		if h.Provides(event) {
			n++
		}
	}
	return n
}
```

`Start` 中每 `AddHook` 成功后把该 hook 追加进局部变量 `added []mqtt.Hook`,在所有 AddHook 之后断言:

```go
	if n := countProviders(added, mqtt.OnACLCheck); n != 1 {
		return fmt.Errorf("OnACLCheck provider 数应为 1,实为 %d", n)
	}
	if n := countProviders(added, mqtt.OnConnectAuthenticate); n != 1 {
		return fmt.Errorf("OnConnectAuthenticate provider 数应为 1,实为 %d", n)
	}
```

- [ ] **Step 5: 运行测试确认通过**

Run: `cd server && go test ./broker/ -v && go build ./... && go test ./...`
Expected: PASS,且 `go build ./...` 成功

- [ ] **Step 6: 真连冒烟(可选但推荐)**

```bash
cd server && go run . &          # 起 broker(TCP 9091 / WS 9092)
cd server/web && node -e "const m=require('mqtt');const c=m.connect('mqtt://127.0.0.1:9091',{username:'notice123'});c.on('connect',()=>{c.publish('forbidden/x','hi',()=>{c.end();process.exit(0)})})"
```
Expected: broker 日志出现 `ACL 违规(观察模式,未拦截)` 且客户端仍**成功发布**(观察模式不拦截);Ctrl-C 停掉 broker。

- [ ] **Step 7: 提交**

```bash
git add server/broker/acl.go server/broker/broker.go server/broker/acl_test.go server/main.go
git commit -m "feat(broker): MQTT ACL 观察模式(匹配器+AuthHook 委托+服务端发布校验)"
```

---

### Task 7: CI 增加 `go vet`

**Files:**
- Modify: `.gitlab-ci.yml`(`server-go` job)

**Interfaces:**
- Consumes: 无。
- Produces: CI 在 `server-go` 阶段执行 `go vet ./...`。

- [ ] **Step 1: 本地确认 vet 通过**

Run: `cd server && go vet ./...`
Expected: 无输出(exit 0)

- [ ] **Step 2: 在 CI 中加入**

把 `.gitlab-ci.yml` 的 `server-go` job 的 `script`:

```yaml
  script:
    - cd server
    - go test ./...
```

改为:

```yaml
  script:
    - cd server
    - go vet ./...
    - go test ./...
```

- [ ] **Step 3: 提交**

```bash
git add .gitlab-ci.yml
git commit -m "ci(server): server-go 增加 go vet 门禁"
```

---

## 自审记录

**1. Spec 覆盖(P1 = S1–S4)**

| spec 要求 | 落点 |
|---|---|
| S1 ACL 观察、唯一 provider 委托、`$share` 剥离、大小写、deny 优先、条目规范化、默认由 `mqtt.topic` 派生、服务端发布校验、read 方向降 Debug | Task 6 |
| S2 受信代理解析、disabled 委托原 `GetClientIP`、X-Real-IP 回退、取值校验、空 CIDR 告警、context 接线 | Task 2 + Task 4 |
| S3 默认 20 + config.yaml/README/注释同步、`RetryAfterSeconds`(多维取最大/取整/上下限)、`Retry-After` 在 `WriteHeader(429)` 拦截点、凭证 key password 优先 | Task 1 + Task 3 + Task 4 |
| S4 开关默认 true、每请求一次告警、`ValidateToken` 继承、Bearer 不受影响 | Task 5 |
| spec §10 的 P1 依赖(`go vet` 进 CI) | Task 7 |
| spec 未在 P1 覆盖的项 | S5/S6(其余)/S7/S8/S9 属 Plan 2–4 |

**2. 占位符扫描**:无未完成占位;所有代码步骤均给出可编译实现与测试。

**3. 类型一致性**:`WithClientIP/ClientIPFromContext`(Task 2 定义 → Task 4 使用)、`RetryAfterSeconds`(Task 3 定义 → Task 4 使用)、`NewACL/ACL.Allowed`(Task 6)、`WithAllowQueryToken/WithQueryTokenWarnOnce`(Task 5)命名前后一致;`GetClientIP` 签名未变(仅内部增加 context 优先)。

**4. 与 spec 的差异(需回写 spec)**:Task 5 用 request context 承载 `allow_query_token`,因此 spec §5.2 的"`ExtractToken`/`ValidateToken` 加分支"与 §12.1 的"三个测试文件需同步"不再适用。建议在 spec 中标注该细化。
