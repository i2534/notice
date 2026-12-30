# notice-server 审计日志与 CI 加固(S8 + S6)实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 为 notice-server 增加结构化审计日志(认证成功/失败与关键业务操作),并给 CI 补上 `-race`、`staticcheck` 与 Docker 构建校验门禁。

**Architecture:** 新增独立包 `server/audit`(只依赖 `logger` 与 `ratelimit`),`broker` 与 HTTP 审计中间件共同依赖它;HTTP 侧由一个中间件按 `r.Pattern` + 状态码统一产生事件(不改 `webhook.go`/`image.go`/`media.go`);凭证只落 HMAC 摘要。

**Tech Stack:** Go 1.25、标准库 `crypto/hmac`/`crypto/sha256`/`crypto/rand`;staticcheck(固定版本,由本地实测确定);GitLab CI + Docker。

**Spec:** `docs/superpowers/specs/2026-09-13-server-hardening-design.md`(第 2 版;覆盖其 §6 WS-C 的 S8 与 S6)

## Global Constraints

- 约束 C1 随迁友好:HTTP 审计用中间件,不改 `webhook.go`/`image.go`/`media.go`。
- 约束 C3 可回退:审计不可用时不得影响主流程(失败只告警)。
- **绝不记录明文 token 与消息正文**;凭证只落 `credential_ref` = HMAC-SHA256(token, 本地 pepper) 的前 16 个十六进制字符。
- pepper 首次运行随机生成并落盘 `<storage.path>/audit.pepper`(0600);存储禁用时退化为内存 pepper 并告警。
- MVP **写入现有主日志**(logger 单例),**不新增独立审计文件**;不实现 `log.audit_file`。
- 事件枚举(原样照抄):`auth_success`、`auth_failure`、`webhook_publish`、`messages_query`、`client_list`、`upload`、`metrics_access`;字段:`event/ts/ip/channel/method/path/topic/status/client/credential_ref`。
- 认证失败**只在一个层记录一次**:HTTP 由审计中间件(401),MQTT 由 `AuthHook`。
- CI:`server-go` 增加 `go vet`(Plan 1 已加)之后追加 `-race` 与 `staticcheck`(固定版本);新增 Docker 构建校验 job,**必须依赖 `web-build`**、context=`server/`。
- 测试命令一律在 `server/` 下执行;Commit 信息使用简体中文。
- **前置依赖**:本计划必须在 **P1(安全)**、**P2(存储)**、**P3(可观测性)** 完成后执行——P4 的 `decideAuth` 依赖 P1 的 `attemptedCredential`/`httpx` 布局,P4 的指标计数依赖 P3 的 `observability.Metrics`,pepper 路径依赖 P2 的 storage 配置。

---

## 文件结构

| 文件 | 职责 | 动作 |
|---|---|---|
| `server/audit/audit.go` | `Event`、`Logger`、pepper 加载/生成、`CredentialRef`、默认 emit | 新增 |
| `server/audit/audit_test.go` | 脱敏与 pepper 复用测试 | 新增 |
| `server/audit/http.go` | HTTP 审计中间件(按路由+状态映射事件) | 新增 |
| `server/audit/http_test.go` | 事件映射测试 | 新增 |
| `server/broker/broker.go` | `Config.Auditor`;MQTT 认证成功/失败写入审计 | 修改 |
| `server/broker/audit_test.go` | MQTT 审计测试(fake emit) | 新增 |
| `server/main.go` | 构造审计 logger、注入 broker 与中间件 | 修改 |
| `.gitlab-ci.yml` | `-race` + `staticcheck` + Docker 构建 job | 修改 |

---

### Task 1: 审计包核心

**Files:**
- Create: `server/audit/audit.go`
- Test: `server/audit/audit_test.go`

**Interfaces:**
- Consumes: `notice-server/logger`。
- Produces:
  - `audit.Event{Event, IP, Channel, Method, Path, Topic, Status, Client, CredentialRef string; TS time.Time}`
  - `audit.New(pepper []byte, emit func(Event)) *Logger`
  - `(*Logger).CredentialRef(token string) string`
  - `(*Logger).Log(ev Event)`
  - `audit.LoadOrCreatePepper(path string) ([]byte, error)`
  - `audit.DefaultEmit(ev Event)`

- [ ] **Step 1: 写失败测试**

新建 `server/audit/audit_test.go`:

```go
package audit

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestCredentialRefIsStableAndNotPlaintext(t *testing.T) {
	l := New([]byte("pepper-1"), func(Event) {})
	a := l.CredentialRef("super-secret")
	b := l.CredentialRef("super-secret")
	if a != b {
		t.Fatalf("同一 token 摘要应稳定: %q vs %q", a, b)
	}
	if strings.Contains(a, "super-secret") || a == "super-secret" {
		t.Fatal("摘要不得包含明文 token")
	}
	if len(a) != 16 {
		t.Fatalf("摘要长度 = %d, want 16", len(a))
	}
	other := New([]byte("pepper-2"), func(Event) {}).CredentialRef("super-secret")
	if other == a {
		t.Fatal("不同 pepper 应得到不同摘要")
	}
}

func TestEmptyTokenGivesEmptyRef(t *testing.T) {
	l := New([]byte("p"), func(Event) {})
	if got := l.CredentialRef(""); got != "" {
		t.Fatalf("空 token 应返回空摘要, got %q", got)
	}
}

func TestLoadOrCreatePepperPersists(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "audit.pepper")
	first, err := LoadOrCreatePepper(path)
	if err != nil {
		t.Fatal(err)
	}
	if len(first) != 32 {
		t.Fatalf("pepper 长度 = %d, want 32", len(first))
	}
	info, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	if info.Mode().Perm() != 0o600 {
		t.Fatalf("pepper 权限 = %v, want 0600", info.Mode().Perm())
	}
	second, err := LoadOrCreatePepper(path)
	if err != nil {
		t.Fatal(err)
	}
	if string(first) != string(second) {
		t.Fatal("重复加载应复用同一 pepper")
	}
}

func TestLogFillsTimestampAndEmits(t *testing.T) {
	var got []Event
	l := New([]byte("p"), func(ev Event) { got = append(got, ev) })
	l.Log(Event{Event: "auth_failure", Channel: "http"})
	if len(got) != 1 || got[0].Event != "auth_failure" {
		t.Fatalf("emit = %+v", got)
	}
	if got[0].TS.IsZero() {
		t.Fatal("应自动填充 TS")
	}
}
```

- [ ] **Step 2: 运行测试确认失败**

Run: `cd server && go test ./audit/ -v`
Expected: FAIL(`undefined: New`)

- [ ] **Step 3: 实现审计核心**

新建 `server/audit/audit.go`:

```go
package audit

import (
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"os"
	"time"

	"notice-server/logger"
)

// Event 一条审计事件。绝不放明文 token 与消息正文。
type Event struct {
	Event         string
	TS            time.Time
	IP            string
	Channel       string // http | mqtt
	Method        string
	Path          string
	Topic         string
	Status        string
	Client        string
	CredentialRef string
}

// Logger 负责脱敏与事件落地。
type Logger struct {
	pepper []byte
	emit   func(Event)
}

// New 构造审计 logger;emit 为 nil 时使用 DefaultEmit。
func New(pepper []byte, emit func(Event)) *Logger {
	if emit == nil {
		emit = DefaultEmit
	}
	return &Logger{pepper: pepper, emit: emit}
}

// CredentialRef 返回 token 的 HMAC 摘要(前 16 个十六进制字符);空 token 返回空串。
func (l *Logger) CredentialRef(token string) string {
	if l == nil || token == "" {
		return ""
	}
	mac := hmac.New(sha256.New, l.pepper)
	mac.Write([]byte(token))
	return hex.EncodeToString(mac.Sum(nil))[:16]
}

// Log 补齐时间戳后落地。
func (l *Logger) Log(ev Event) {
	if l == nil || l.emit == nil {
		return
	}
	if ev.TS.IsZero() {
		ev.TS = time.Now()
	}
	l.emit(ev)
}

// DefaultEmit 把事件写入现有主日志。
func DefaultEmit(ev Event) {
	logger.Info("audit",
		"event", ev.Event,
		"ts", ev.TS.Format(time.RFC3339Nano),
		"ip", ev.IP,
		"channel", ev.Channel,
		"method", ev.Method,
		"path", ev.Path,
		"topic", ev.Topic,
		"status", ev.Status,
		"client", ev.Client,
		"credential_ref", ev.CredentialRef,
	)
}

// LoadOrCreatePepper 读取或生成 32 字节 pepper;自动创建父目录,文件权限固定 0600。
func LoadOrCreatePepper(path string) ([]byte, error) {
	if data, err := os.ReadFile(path); err == nil {
		if len(data) == 32 {
			return data, nil
		}
		logger.Warn("审计 pepper 长度异常,将重新生成", "path", path, "len", len(data))
	}
	if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
		return nil, err
	}
	buf := make([]byte, 32)
	if _, err := rand.Read(buf); err != nil {
		return nil, err
	}
	if err := os.WriteFile(path, buf, 0o600); err != nil {
		return nil, err
	}
	return buf, nil
}
```

- [ ] **Step 4: 运行测试确认通过**

Run: `cd server && go test ./audit/ -v`
Expected: PASS

- [ ] **Step 5: 提交**

```bash
git add server/audit/audit.go server/audit/audit_test.go
git commit -m "feat(audit): 审计事件模型、HMAC 凭证摘要与 pepper 落盘"
```

---

### Task 2: MQTT 侧审计接入

**Files:**
- Modify: `server/broker/broker.go`
- Test: `server/broker/audit_test.go`

**Interfaces:**
- Consumes: `audit.Logger`。
- Produces: `broker.Config.Auditor *audit.Logger`;`AuthHook` 在认证成功/失败各写一条。

- [ ] **Step 1: 写失败测试**

新建 `server/broker/audit_test.go`:

```go
package broker

import (
	"testing"

	"notice-server/audit"
)

func TestDecideAuthAudits(t *testing.T) {
	var events []audit.Event
	al := audit.New([]byte("pepper"), func(ev audit.Event) { events = append(events, ev) })
	h := &AuthHook{token: "good-token", auditor: al}

	if h.decideAuth("u", "bad-token", "1.2.3.4", "c1") {
		t.Fatal("错误 token 不应通过")
	}
	if len(events) != 1 || events[0].Event != "auth_failure" || events[0].Channel != "mqtt" {
		t.Fatalf("events = %+v", events)
	}
	if events[0].CredentialRef == "" || events[0].CredentialRef == "bad-token" {
		t.Fatalf("credential_ref 应为摘要, got %q", events[0].CredentialRef)
	}

	events = nil
	if !h.decideAuth("good-token", "", "1.2.3.4", "c1") {
		t.Fatal("正确 token 应通过")
	}
	if len(events) != 1 || events[0].Event != "auth_success" {
		t.Fatalf("events = %+v", events)
	}
}

func TestAuthContextNilSafe(t *testing.T) {
	if id, ip := authContext(nil); id != "" || ip != "" {
		t.Fatalf("nil 客户端应返回空: %q %q", id, ip)
	}
}
```

测试只驱动纯函数 `decideAuth`/`authContext`,不构造 mochi 的 `*mqtt.Client`。

- [ ] **Step 2: 运行测试确认失败**

Run: `cd server && go test ./broker/ -run 'TestDecideAuthAudits|TestAuthContextNilSafe' -v`
Expected: FAIL(`h.decideAuth undefined` / `unknown field 'auditor'`)

- [ ] **Step 3: 实现审计写入**

`server/broker/broker.go`:

1) `Config` 增加 `Auditor *audit.Logger`(import `"notice-server/audit"`);`AuthHook` 增加 `auditor *audit.Logger`。

2) 抽出纯函数便于测试:

```go
// authContext 返回客户端 ID 与 IP,容错 nil 客户端。
func authContext(cl *mqtt.Client) (clientID, ip string) {
	if cl == nil {
		return "", ""
	}
	return cl.ID, mqttClientIP(cl.Net.Remote)
}
```

3) 把 `OnConnectAuthenticate` 拆成"取上下文 + 纯判定",判定内同时写审计与指标:

```go
func (h *AuthHook) OnConnectAuthenticate(cl *mqtt.Client, pk packets.Packet) bool {
	clientID, ip := authContext(cl)
	return h.decideAuth(string(pk.Connect.Username), string(pk.Connect.Password), ip, clientID)
}

func (h *AuthHook) decideAuth(username, password, ip, clientID string) bool {
	if h.token == "" {
		return true // 与既有语义一致:token 为空表示不校验
	}
	attempted := attemptedCredential(username, password)
	if h.limiter != nil && h.limiter.IsBlocked(ip, attempted) {
		if h.metrics != nil {
			h.metrics.RateLimitBlock("mqtt")
		}
		logger.Warn("MQTT 认证拒绝,已触发限流", "client_id", clientID, "ip", ip)
		return false
	}
	for _, candidate := range []string{username, password} {
		if candidate != "" && candidate == h.token {
			if h.limiter != nil && ip != "" {
				h.limiter.RecordSuccess(ip)
			}
			if h.auditor != nil {
				h.auditor.Log(audit.Event{Event: "auth_success", Channel: "mqtt", Client: clientID, IP: ip, CredentialRef: h.auditor.CredentialRef(attempted)})
			}
			return true
		}
	}
	if h.limiter != nil {
		h.limiter.RecordFailure(ip, attempted)
	}
	if h.metrics != nil {
		h.metrics.AuthFailure("mqtt")
	}
	if h.auditor != nil {
		h.auditor.Log(audit.Event{Event: "auth_failure", Channel: "mqtt", Client: clientID, IP: ip, CredentialRef: h.auditor.CredentialRef(attempted)})
	}
	logger.Warn("MQTT 认证失败", "client_id", clientID, "ip", ip, "username", username)
	return false
}
```

> `h.metrics` 由 Plan 3 引入;若 Plan 3 尚未实施,删除 `if h.metrics != nil { ... }` 两处即可。

4) `Start` 中 `AddHook(&AuthHook{...})` 补上 `auditor: b.config.Auditor`。

- [ ] **Step 4: 确认无重复定义**

测试已在 Step 1 定型、实现在 Step 3 给出,**不需要二次改写**;只需确认 `server/broker/audit_test.go` 中不含 `fakeClient`/`connectPacket` 之类的临时替身。

- [ ] **Step 5: 运行测试确认通过**

Run: `cd server && go test ./broker/ -v && go build ./... && go test ./...`
Expected: PASS

- [ ] **Step 6: 提交**

```bash
git add server/broker/broker.go server/broker/audit_test.go
git commit -m "feat(broker): MQTT 认证成功/失败写入审计(凭证仅落 HMAC 摘要)"
```

---

### Task 3: HTTP 审计中间件

**Files:**
- Create: `server/audit/http.go`
- Test: `server/audit/http_test.go`

**Interfaces:**
- Consumes: `audit.Logger`(Task 1)、`ratelimit.GetClientIP`。
- Produces: `audit.WithHTTP(l *Logger, cred func(*http.Request) string, next http.Handler) http.Handler`

- [ ] **Step 1: 写失败测试**

新建 `server/audit/http_test.go`:

```go
package audit

import (
	"net/http"
	"net/http/httptest"
	"testing"
)

func TestWithHTTPMapsRoutes(t *testing.T) {
	var events []Event
	l := New([]byte("p"), func(ev Event) { events = append(events, ev) })
	cred := func(*http.Request) string { return "token-x" }

	mux := http.NewServeMux()
	mux.HandleFunc("POST /webhook", func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(http.StatusOK) })
	mux.HandleFunc("GET /messages", func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(http.StatusUnauthorized) })

	h := WithHTTP(l, cred, mux)

	req := httptest.NewRequest("POST", "/webhook", nil)
	h.ServeHTTP(httptest.NewRecorder(), req)
	if len(events) != 1 || events[0].Event != "webhook_publish" || events[0].Channel != "http" {
		t.Fatalf("events = %+v", events)
	}
	if events[0].CredentialRef == "" || events[0].CredentialRef == "token-x" {
		t.Fatalf("credential_ref 应为摘要, got %q", events[0].CredentialRef)
	}

	events = nil
	req = httptest.NewRequest("GET", "/messages", nil)
	h.ServeHTTP(httptest.NewRecorder(), req)
	if len(events) != 1 || events[0].Event != "auth_failure" || events[0].Status != "401" {
		t.Fatalf("events = %+v", events)
	}
}

func TestWithHTTPSkipsUnrelatedRoutes(t *testing.T) {
	var events []Event
	l := New([]byte("p"), func(ev Event) { events = append(events, ev) })
	mux := http.NewServeMux()
	mux.HandleFunc("GET /health", func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(http.StatusOK) })
	h := WithHTTP(l, func(*http.Request) string { return "" }, mux)
	h.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest("GET", "/health", nil))
	if len(events) != 0 {
		t.Fatalf("/health 不应产生审计事件: %+v", events)
	}
}
```

- [ ] **Step 2: 运行测试确认失败**

Run: `cd server && go test ./audit/ -run TestWithHTTP -v`
Expected: FAIL(`undefined: WithHTTP`)

- [ ] **Step 3: 实现中间件**

新建 `server/audit/http.go`:

```go
package audit

import (
	"io"
	"net/http"
	"strconv"
	"strings"

	"notice-server/ratelimit"
)

// 需要审计的路由模式 → 事件名。未列出的路径不产生事件。
var httpEventByRoute = map[string]string{
	"/webhook":          "webhook_publish",
	"/messages":         "messages_query",
	"/api/clients":      "client_list",
	"/api/upload":       "upload",
	"/api/media/upload": "upload",
	"/metrics":          "metrics_access",
}

type auditStatusWriter struct {
	http.ResponseWriter
	status int
}

func (w *auditStatusWriter) WriteHeader(code int) {
	if w.status == 0 {
		w.status = code
	}
	w.ResponseWriter.WriteHeader(code)
}

func (w *auditStatusWriter) Write(b []byte) (int, error) {
	if w.status == 0 {
		w.status = http.StatusOK
	}
	return w.ResponseWriter.Write(b)
}

func (w *auditStatusWriter) ReadFrom(src io.Reader) (int64, error) {
	if rf, ok := w.ResponseWriter.(io.ReaderFrom); ok {
		return rf.ReadFrom(src)
	}
	return io.Copy(w.ResponseWriter, src)
}

func (w *auditStatusWriter) Flush() {
	if f, ok := w.ResponseWriter.(http.Flusher); ok {
		f.Flush()
	}
}

func (w *auditStatusWriter) Unwrap() http.ResponseWriter { return w.ResponseWriter }

// WithHTTP 在请求结束后按路由与状态码产生一条审计事件。
// 认证失败(401)统一在此记录一次;成功则记录对应的业务事件。
func WithHTTP(l *Logger, cred func(*http.Request) string, next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		sw := &auditStatusWriter{ResponseWriter: w}
		next.ServeHTTP(sw, r)

		status := sw.status
		if status == 0 {
			status = http.StatusOK
		}
		route := r.Pattern
		if i := strings.IndexByte(route, ' '); i >= 0 {
			route = route[i+1:] // Request.Pattern 形如 "POST /webhook",去掉方法前缀
		}
		if route == "" {
			route = r.URL.Path
		}

		name, audited := httpEventByRoute[route]
		switch {
		case status == http.StatusUnauthorized && audited:
			name = "auth_failure"
		case audited && status >= 200 && status < 300:
			// name 已在 map 中
		default:
			return
		}

		token := ""
		if cred != nil {
			token = cred(r)
		}
		l.Log(Event{
			Event:         name,
			IP:            ratelimit.GetClientIP(r),
			Channel:       "http",
			Method:        r.Method,
			Path:          route,
			Status:        strconv.Itoa(status),
			CredentialRef: l.CredentialRef(token),
		})
	})
}
```

- [ ] **Step 4: 运行测试确认通过**

Run: `cd server && go test ./audit/ -v`
Expected: PASS

- [ ] **Step 5: 提交**

```bash
git add server/audit/http.go server/audit/http_test.go
git commit -m "feat(audit): HTTP 审计中间件(路由+状态映射,401 记认证失败)"
```

---

### Task 4: main 接线

**Files:**
- Modify: `server/main.go`

**Interfaces:**
- Consumes: Task 1–3 产物。
- Produces: 审计 logger 注入 broker 与 HTTP 中间件。

- [ ] **Step 1: 构造审计 logger**

在 `server/main.go` 的 `storeManager` 创建之后加入:

```go
	var pepper []byte
	if cfg.Storage.Enabled {
		pepperPath := filepath.Join(cfg.Storage.Path, "audit.pepper")
		if p, err := audit.LoadOrCreatePepper(pepperPath); err != nil {
			logger.Warn("审计 pepper 加载失败,退化为内存 pepper(重启后口径变化)", "error", err)
		} else {
			pepper = p
		}
	} else {
		logger.Warn("存储未启用,审计 pepper 仅驻内存(重启后口径变化)")
	}
	if pepper == nil {
		pepper = make([]byte, 32)
		_, _ = rand.Read(pepper)
	}
	auditor := audit.New(pepper, nil)
```

(import 增加 `"crypto/rand"`、`"path/filepath"`、`"notice-server/audit"`。)

- [ ] **Step 2: 注入 broker**

在 `brokerCfg` 增加 `Auditor: auditor,`。

- [ ] **Step 3: 包住 HTTP 的审计中间件**

把 Plan 1/3 组装的 `handler` 改为(审计在最外层,确保 401 也能被记录):

```go
	// 顺序要点:
	// 1) WithRealIP 最外层,后续所有层(含审计)才能拿到真实 IP context;
	// 2) authPolicy 在其内,Retry-After 与 handler 的凭证口径一致;
	// 3) 指标/审计必须**直接包住 mux**(中间不得再有 r.WithContext),否则读不到 r.Pattern。
	handler := httpx.WithRealIP(resolver,
		authPolicy(
			observability.WithHTTPMetrics(metrics,
				audit.WithHTTP(auditor, handlers.ExtractToken,
					httpx.WithRetryAfter(authLimiter, handlers.ExtractToken, http.DefaultServeMux)))))
```

> 若 Plan 3 尚未实施,去掉 `observability.WithHTTPMetrics(...)` 这一层即可,其余不变。

- [ ] **Step 4: 编译与手工验证**

Run:
```bash
cd server && go build ./... && go test ./...
```

手工验证:
```bash
cd server && go run . &
curl -s -o /dev/null -w '%{http_code}\n' -X POST http://127.0.0.1:9090/webhook -d '{"content":"x"}'   # 401
curl -s -o /dev/null -w '%{http_code}\n' -X POST http://127.0.0.1:9090/webhook -H 'Authorization: Bearer notice123' -d '{"content":"x"}'  # 200
tail -5 logs/server-*.log   # 期望看到 event=auth_failure 与 event=webhook_publish,且无明文 token
```
Expected: 两条 `audit` 日志;`credential_ref` 为 16 位十六进制;**无明文 token**。验证后用 `kill %1`(或 `pkill -f 'go run .'`)停掉 broker,避免残留端口占用。

- [ ] **Step 5: 提交**

```bash
git add server/main.go
git commit -m "feat(server): 接入审计 logger(pepper 落盘、broker 与 HTTP 中间件)"
```

---

### Task 5: CI 加固(-race / staticcheck / Docker 构建)

**Files:**
- Modify: `.gitlab-ci.yml`

**Interfaces:**
- Consumes: `web-build` job 的 `server/web/dist` 产物。
- Produces: `server-go` 增加 `-race` 与 `staticcheck`;新增 `docker-build` job。

- [ ] **Step 1: 本地确定 staticcheck 版本**

Run:
```bash
cd server && go run honnef.co/go/tools/cmd/staticcheck@latest ./... ; go install honnef.co/go/tools/cmd/staticcheck@latest ; staticcheck -version
```
把 `staticcheck -version` 输出的版本号(**Go module tag** 形式,形如 `v0.6.1`;`staticcheck -version` 打印的人类版本如 `2025.1` **不能**直接用于 `@` 后缀)记下,下一步用该版本替换 `<STATICCHECK_VERSION>`。同时确认 `staticcheck ./...` 无告警;若有告警,在该任务内先修复或加最小 `//lint:ignore` 并说明原因。

- [ ] **Step 2: 本地确认 -race 通过**

Run: `cd server && go test -race ./...`
Expected: PASS(无 DATA RACE)

- [ ] **Step 3: 更新 server-go job**

把 `.gitlab-ci.yml` 的 `server-go` 的 `script` 改为:

```yaml
  script:
    - cd server
    - go vet ./...
    - go test -race ./...
    - go run honnef.co/go/tools/cmd/staticcheck@<STATICCHECK_VERSION> ./...
```

> **注意**:只替换 `script`/`variables`,**必须保留** `stage`/`image`/`dependencies: [web-build]`——丢失 `web-build` 产物会让 `main.go` 的 `//go:embed web/dist/*` 编译失败。同时把 `.gitlab-ci.yml` 中注释的 `vitest 61 个` 同步为 `62 个`。

并在该 job 增加环境变量(与 Dockerfile 中的镜像一致):

```yaml
  variables:
    GOPROXY: https://goproxy.cn,direct
```

- [ ] **Step 4: 新增 Docker 构建校验 job**

在 `.gitlab-ci.yml` 的 `check` 阶段末尾追加:

```yaml
# Docker 构建校验:只验证 Dockerfile 可构建,不推送镜像。
# 前置:runner 需支持 docker(executor= docker 或提供 dind);依赖 web-build 提供 server/web/dist
# (main.go 的 //go:embed web/dist/* 缺产物会编译失败)。
docker-build:
  stage: check
  image: docker:27
  services:
    - docker:27-dind
  variables:
    DOCKER_TLS_CERTDIR: ""
  dependencies:
    - web-build
  script:
    - docker build -t notice-server:ci ./server
```

- [ ] **Step 5: 本地验证 Dockerfile 可构建(可选,需本机 docker)**

Run:
```bash
cd server/web && npm run build && cd ../.. && docker build -t notice-server:local ./server
```
Expected: 构建成功。

- [ ] **Step 6: 提交**

```bash
git add .gitlab-ci.yml
git commit -m "ci(server): 增加 -race、staticcheck 与 Docker 构建校验门禁"
```

---

## 自审记录

**1. Spec 覆盖(S8 + S6)**

| spec 要求 | 落点 |
|---|---|
| 独立 `server/audit` 包(避免循环依赖) | Task 1 |
| 事件枚举 7 种 | Task 1(模型)+ Task 2(auth_*)+ Task 3(webhook_publish/messages_query/client_list/upload/metrics_access) |
| 字段与 `credential_ref` = HMAC+pepper | Task 1 |
| 绝不记录明文 token/正文 | Task 1 `CredentialRef` + Task 3 不含内容字段 |
| 认证失败只记录一次 | HTTP:Task 3(401);MQTT:Task 2(`AuthHook`) |
| MVP 写主日志、不新增 `log.audit_file` | Task 1 `DefaultEmit` |
| `metrics_enabled=false` 不注册路由 | Plan 3(本计划不改) |
| CI `-race` / `staticcheck`(固定版本) | Task 5 Step 1–3 |
| CI Docker 构建校验(依赖 `web-build`、context=`server/`) | Task 5 Step 4 |
| 验收 #8:审计字段不含明文 token(启动横幅除外) | Task 4 Step 4 手工核对 |

**2. 占位符扫描**:除 `<STATICCHECK_VERSION>` 外无未完成占位;该占位由 Task 5 Step 1 要求用本地实测的 **module tag** 替换(版本号不能凭空写)。

**3. 类型一致性**:`audit.Event`/`Logger`/`CredentialRef`(Task 1)→ `broker.Config.Auditor`(Task 2)→ `audit.WithHTTP`(Task 3)→ `main` 接线(Task 4)命名一致;`AuthHook.decideAuth` 为 Task 2 新增签名,与 `OnConnectAuthenticate` 的调用一致。

**4. 与 spec 的差异(需回写 spec)**:
- HTTP 侧**不产生 `auth_success` 事件**(只有 401 记为 `auth_failure`);业务成功事件(webhook_publish 等)隐含认证成功,故未单独记录。spec 的 `auth_success` 仅由 MQTT 侧产生,需回写明确。
- HTTP 认证失败由**审计中间件**按 401 记录,而非 spec 原文的「handler 层」;这属于为满足 C1(不改高频文件)的偏离,需回写。
- `status` 计入条件为 **2xx**(不含 3xx 重定向),避免把 cleanPath 的 301 记为业务事件。spec §6 S8 把 HTTP 审计放在 `handlers/audit.go`;本计划改为**独立 `audit` 包 + 中间件**,既避免 `handlers→broker→audit` 与 `audit→handlers` 的循环风险,也不改 `webhook.go` 等高频文件。
