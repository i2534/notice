# notice-server /messages 查询增强(S9)实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 为 `GET /messages` 增加只读过滤(`topic`/`topic_prefix`/`since`/`until`),定义扫描上限下的分页语义,暴露归档边界 `archived_upto`,并修正既有游标分页每页漏 1 条的问题。

**Architecture:** 过滤与分页逻辑集中在 `store` 的新 `ListFiltered`;参数解析/校验放在新的 `handlers/messages_query.go`(纯函数,便于单测);既有 `List(beforeID, pageSize)` 退化为 `ListFiltered` 的包装,行为向后兼容。

**Tech Stack:** Go 1.25、Badger v4、标准库 `net/url`/`time`/`strings`。

**Spec:** `docs/superpowers/specs/2026-09-13-server-hardening-design.md`(第 2 版;覆盖其 §6 WS-D 的 S9)

## Global Constraints

- 约束 C5 纯加法:响应结构**只新增** `archived_upto`;不删除/重命名既有字段。
- 时间基准 = `store.Message.Timestamp`(**服务端入库时间**),不是报文里的客户端 timestamp。
- 时间参数仅接受 **RFC3339(必须带时区)** 或 **10 位 unix 秒**;拒绝毫秒(13 位)与歧义串(如 `20260913`);`since > until` 返回 400;区间为闭区间 `[since, until]`。
- `topic` 与 `topic_prefix` 同时给出返回 400;`topic`/`topic_prefix` **只做长度 + 控制字符校验**,**不得**复用会拒绝 `$` 前缀的 `ValidateTopic`。
- 扫描上限默认 `page_size × 10`;**命中上限时允许返回少于 `page_size` 条**,并保证 `next_id`/`has_more` 能让客户端继续翻页而不漏数据。
- **分页语义(本计划定死,修正既有 off-by-one)**:`before_id` 为**排除式**(返回 `id < before_id`);`next_id` = **最后一个返回项的 id**;`has_more=false` 时 `next_id` 省略。客户端只需原样回传 `next_id`,故无需任何客户端改动。
- 测试命令一律在 `server/` 下执行;Commit 信息使用简体中文。
- **前置依赖**:本计划必须在 **P2(存储)** 完成后执行——`ListFiltered` 读取 P2 提供的 `TokenStore.archivedUpto`/`ArchivedUpto()`;P2 Task 6 已修正 `before_id`,本计划将其整合进 `ListFiltered`。

---

## 文件结构

| 文件 | 职责 | 动作 |
|---|---|---|
| `server/store/store.go` | `ListFilter`、`ListFiltered`、`List` 包装、`CursorResult.ArchivedUpto` | 修改 |
| `server/store/archive_test.go` | 归档/计数相关测试 | 修改(Plan 2 创建) |
| `server/store/store_list_test.go` | 过滤/上限/游标测试 | 新增 |
| `server/handlers/messages_query.go` | 查询参数解析与校验(纯函数) | 新增 |
| `server/handlers/messages_query_test.go` | 解析与 400 分支测试 | 新增 |
| `server/handlers/api.go` | `MessagesHandler` 接入新参数与 `archived_upto` | 修改 |

---

### Task 1: store 侧过滤与分页语义

**Files:**
- Modify: `server/store/store.go`
- Modify: `server/store/archive.go`(更新 `archivedUpto`)
- Test: `server/store/store_list_test.go`

**Interfaces:**
- Consumes: `TokenStore.makeKey`、`Message`。
- Produces:
  - `store.ListFilter{BeforeID uint64; PageSize int; Topic, TopicPrefix string; Since, Until *time.Time; MaxScan int}`
  - `(*TokenStore).ListFiltered(f ListFilter) (*CursorResult, error)`
  - `(*Manager).ListFiltered(token string, f ListFilter) (*CursorResult, error)`
  - `CursorResult.ArchivedUpto uint64`(`json:"archived_upto,omitempty"`)
  - `(*TokenStore).ArchivedUpto() uint64`

- [ ] **Step 1: 写失败测试**

新建 `server/store/store_list_test.go`:

```go
package store

import (
	"testing"
	"time"

	"notice-server/badgeropts"
)

func seedMessages(t *testing.T, ts *TokenStore, n int, topic string) {
	t.Helper()
	for i := 0; i < n; i++ {
		if _, err := ts.Save(topic, "t", "c", nil); err != nil {
			t.Fatal(err)
		}
	}
}

func TestListFilteredByTopic(t *testing.T) {
	ts, err := newTokenStore(t.TempDir(), "tok", badgeropts.Params{})
	if err != nil {
		t.Fatal(err)
	}
	defer ts.Close()

	seedMessages(t, ts, 3, "notice/a")
	seedMessages(t, ts, 2, "notice/b")

	res, err := ts.ListFiltered(ListFilter{PageSize: 10, Topic: "notice/a"})
	if err != nil {
		t.Fatal(err)
	}
	if len(res.Messages) != 3 {
		t.Fatalf("topic 精确过滤应得 3 条,实得 %d", len(res.Messages))
	}
	res, err = ts.ListFiltered(ListFilter{PageSize: 10, TopicPrefix: "notice/"})
	if err != nil {
		t.Fatal(err)
	}
	if len(res.Messages) != 5 {
		t.Fatalf("前缀过滤应得 5 条,实得 %d", len(res.Messages))
	}
}

func TestListFilteredCursorHasNoSkip(t *testing.T) {
	ts, err := newTokenStore(t.TempDir(), "tok", badgeropts.Params{})
	if err != nil {
		t.Fatal(err)
	}
	defer ts.Close()
	ids := map[uint64]bool{}
	for i := 0; i < 25; i++ {
		msg, err := ts.Save("notice", "t", "c", nil)
		if err != nil {
			t.Fatal(err)
		}
		ids[msg.ID] = true
	}

	seen := map[uint64]bool{}
	cursor := uint64(0)
	for page := 0; page < 10; page++ {
		res, err := ts.ListFiltered(ListFilter{BeforeID: cursor, PageSize: 10, MaxScan: -1})
		if err != nil {
			t.Fatal(err)
		}
		for _, m := range res.Messages {
			if seen[m.ID] {
				t.Fatalf("重复返回消息 id=%d", m.ID)
			}
			seen[m.ID] = true
		}
		if !res.HasMore {
			break
		}
		cursor = res.NextID
		if cursor == 0 {
			t.Fatal("has_more=true 但 next_id 为 0")
		}
	}
	if len(seen) != len(ids) {
		t.Fatalf("翻页应见全部 %d 条,实得 %d", len(ids), len(seen))
	}
}

func TestListFilteredScanCapReturnsPartialPage(t *testing.T) {
	ts, err := newTokenStore(t.TempDir(), "tok", badgeropts.Params{})
	if err != nil {
		t.Fatal(err)
	}
	defer ts.Close()

	seedMessages(t, ts, 30, "noise")
	seedMessages(t, ts, 2, "notice/hit")

	// 上限 5 次扫描、每页 10 条:命中数必然不足一页,但必须可续翻
	res, err := ts.ListFiltered(ListFilter{PageSize: 10, Topic: "notice/hit", MaxScan: 5})
	if err != nil {
		t.Fatal(err)
	}
	if len(res.Messages) > 2 {
		t.Fatalf("命中数不可能超过 2,实得 %d", len(res.Messages))
	}
	if !res.HasMore {
		t.Fatal("扫描上限命中时应 has_more=true")
	}
	if res.NextID == 0 {
		t.Fatal("扫描上限命中时应给出 next_id 以便续翻")
	}
}

func TestListFilteredTimeRangeUsesStoredTimestamp(t *testing.T) {
	ts, err := newTokenStore(t.TempDir(), "tok", badgeropts.Params{})
	if err != nil {
		t.Fatal(err)
	}
	defer ts.Close()
	seedMessages(t, ts, 3, "notice")

	future := time.Now().Add(time.Hour)
	res, err := ts.ListFiltered(ListFilter{PageSize: 10, Since: &future})
	if err != nil {
		t.Fatal(err)
	}
	if len(res.Messages) != 0 {
		t.Fatalf("未来起点应过滤掉全部,实得 %d", len(res.Messages))
	}
	past := time.Now().Add(-time.Hour)
	res, err = ts.ListFiltered(ListFilter{PageSize: 10, Since: &past})
	if err != nil {
		t.Fatal(err)
	}
	if len(res.Messages) != 3 {
		t.Fatalf("过去起点应保留全部,实得 %d", len(res.Messages))
	}
}
```

- [ ] **Step 2: 运行测试确认失败**

Run: `cd server && go test ./store/ -run TestListFiltered -v`
Expected: FAIL(`undefined: ListFilter`)

- [ ] **Step 3: 实现 ListFilter 与 ListFiltered**

在 `server/store/store.go` 增加(import 增加 `"strings"`):

```go
// ListFilter /messages 查询条件;空字段表示不过滤。
type ListFilter struct {
	BeforeID    uint64
	PageSize    int
	Topic       string
	TopicPrefix string
	Since       *time.Time
	Until       *time.Time
	MaxScan     int // 0=默认 page_size*10;<0=不限制
}

func (f ListFilter) match(m *Message) bool {
	if f.Topic != "" && m.Topic != f.Topic {
		return false
	}
	if f.TopicPrefix != "" && !strings.HasPrefix(m.Topic, f.TopicPrefix) {
		return false
	}
	if f.Since != nil && m.Timestamp.Before(*f.Since) {
		return false
	}
	if f.Until != nil && m.Timestamp.After(*f.Until) {
		return false
	}
	return true
}

func msgKeyID(key []byte) (uint64, bool) {
	if len(key) < 12 {
		return 0, false
	}
	return binary.BigEndian.Uint64(key[4:]), true
}

// ListFiltered 反向游标查询。before_id 为排除式;next_id 为最后一个返回项的 id,
// 命中扫描上限时 next_id 为最后扫描到的 key(保证客户端可续翻且不漏数据)。
func (ts *TokenStore) ListFiltered(f ListFilter) (*CursorResult, error) {
	pageSize := f.PageSize
	if pageSize < 1 {
		pageSize = 20
	}
	if pageSize > 100 {
		pageSize = 100
	}
	limit := f.MaxScan
	if limit == 0 {
		limit = pageSize * 10
	}

	ts.mu.RLock()
	total := int(ts.count)
	ts.mu.RUnlock()

	var messages []Message
	var nextID, lastScanned uint64
	scanned := 0
	capHit := false

	err := ts.db.View(func(txn *badger.Txn) error {
		opts := badger.DefaultIteratorOptions
		opts.Reverse = true
		it := txn.NewIterator(opts)
		defer it.Close()

		prefix := []byte("msg:")
		if f.BeforeID > 0 {
			it.Seek(ts.makeKey(f.BeforeID))
			if it.ValidForPrefix(prefix) {
				if id, ok := msgKeyID(it.Item().Key()); ok && id == f.BeforeID {
					it.Next()
				}
			}
		} else {
			it.Seek(append(prefix, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF))
		}

		for ; it.ValidForPrefix(prefix); it.Next() {
			if limit > 0 && scanned >= limit {
				capHit = true
				break
			}
			scanned++
			item := it.Item()
			if id, ok := msgKeyID(item.Key()); ok {
				lastScanned = id
			}
			var m Message
			if err := item.Value(func(v []byte) error { return json.Unmarshal(v, &m) }); err != nil {
				return err
			}
			if !f.match(&m) {
				continue
			}
			if len(messages) == pageSize {
				// 已满一页且又命中一条:确认还有更多
				messages = messages[:pageSize]
				nextID = messages[len(messages)-1].ID
				return nil
			}
			messages = append(messages, m)
		}
		return nil
	})
	if err != nil {
		return nil, err
	}

	hasMore := false
	switch {
	case capHit:
		hasMore = true
		if len(messages) > 0 {
			nextID = messages[len(messages)-1].ID
		} else {
			nextID = lastScanned
		}
	case len(messages) == pageSize:
		hasMore = true
		nextID = messages[len(messages)-1].ID
	}

	ts.mu.RLock()
	archivedUpto := ts.archivedUpto.Load()
	ts.mu.RUnlock()

	return &CursorResult{
		Messages:     messages,
		Total:        total,
		PageSize:     pageSize,
		HasMore:      hasMore,
		NextID:       nextID,
		ArchivedUpto: archivedUpto,
	}, nil
}
```

> 注意:`capHit` 分支里若一页已满同时又到上限,`messages` 已包含 pageSize 条,取末尾 id 即可;`len(messages) == pageSize` 分支处理"恰好整页且迭代自然结束"的情况——此时是否真有余量不确定,按"有待确认"置 `has_more=true` 是安全的(下一次查询会返回空并置 false)。

- [ ] **Step 4: 让旧 List 委托,补充字段与计数**

1) `CursorResult` 增加字段:

```go
	ArchivedUpto uint64 `json:"archived_upto,omitempty"`
```

2) 把旧 `List` 替换为包装(`MaxScan: -1` 保持"不限制扫描"):

```go
func (ts *TokenStore) List(beforeID uint64, pageSize int) (*CursorResult, error) {
	return ts.ListFiltered(ListFilter{BeforeID: beforeID, PageSize: pageSize, MaxScan: -1})
}
```

3) `Manager` 增加:

```go
// ListFiltered 查询 token 的消息(带过滤)。
func (m *Manager) ListFiltered(token string, f ListFilter) (*CursorResult, error) {
	if !m.enabled {
		return &CursorResult{Messages: []Message{}, PageSize: f.PageSize}, nil
	}
	ts, err := m.GetStore(token)
	if err != nil {
		return nil, err
	}
	if ts == nil {
		return &CursorResult{Messages: []Message{}, PageSize: f.PageSize}, nil
	}
	return ts.ListFiltered(f)
}
```

4) `archivedUpto` 字段、`ArchivedUpto()` 访问器以及「删除同 txn 写 `meta:archived_upto`」均由 **P2 Task 3/4** 提供,**本计划不重复定义**;`ListFiltered` 只需读取 `ts.archivedUpto.Load()`(见步骤 3 的返回构造)。

- [ ] **Step 5: 运行测试确认通过(含既有分页测试)**

Run: `cd server && go test ./store/ -v && go test -race ./store/`
Expected: PASS;`TestTokenStoreList` 仍绿(其断言只涉及条数与 has_more,新语义下页大小仍为 10/10/5)

- [ ] **Step 6: 提交**

```bash
git add server/store/store.go server/store/archive.go server/store/store_list_test.go
git commit -m "feat(store): ListFiltered 支持 topic/时间过滤与扫描上限,修正游标漏 1 条并暴露 archived_upto"
```

---

### Task 2: 查询参数解析与校验

**Files:**
- Create: `server/handlers/messages_query.go`
- Test: `server/handlers/messages_query_test.go`

**Interfaces:**
- Consumes: `store.ListFilter`(Task 1)、`ValidatePageSize`、`ParseUintParam`、`ContainsControlOrNull`。
- Produces: `handlers.ParseMessagesQuery(q url.Values) (store.ListFilter, error)`

- [ ] **Step 1: 写失败测试**

新建 `server/handlers/messages_query_test.go`:

```go
package handlers

import (
	"net/url"
	"testing"
	"time"
)

func TestParseMessagesQueryBasics(t *testing.T) {
	f, err := ParseMessagesQuery(url.Values{"page_size": {"50"}, "before_id": {"123"}})
	if err != nil {
		t.Fatal(err)
	}
	if f.PageSize != 50 || f.BeforeID != 123 {
		t.Fatalf("filter = %+v", f)
	}
}

func TestParseMessagesQueryTopicAndPrefixConflict(t *testing.T) {
	_, err := ParseMessagesQuery(url.Values{"topic": {"notice"}, "topic_prefix": {"notice/"}})
	if err == nil {
		t.Fatal("topic 与 topic_prefix 同时给出应报错")
	}
}

func TestParseMessagesQueryDollarTopicAllowed(t *testing.T) {
	f, err := ParseMessagesQuery(url.Values{"topic": {"$notice/ping"}})
	if err != nil {
		t.Fatalf("$ 前缀主题应被允许: %v", err)
	}
	if f.Topic != "$notice/ping" {
		t.Fatalf("Topic = %q", f.Topic)
	}
}

func TestParseMessagesQueryTimeFormats(t *testing.T) {
	if _, err := ParseMessagesQuery(url.Values{"since": {"1757000000"}}); err != nil {
		t.Fatalf("10 位 unix 秒应通过: %v", err)
	}
	if _, err := ParseMessagesQuery(url.Values{"since": {"2026-09-13T00:00:00+08:00"}}); err != nil {
		t.Fatalf("RFC3339 带时区应通过: %v", err)
	}
	if _, err := ParseMessagesQuery(url.Values{"since": {"1757000000000"}}); err == nil {
		t.Fatal("毫秒时间戳应被拒绝")
	}
	if _, err := ParseMessagesQuery(url.Values{"since": {"20260913"}}); err == nil {
		t.Fatal("歧义数字串应被拒绝")
	}
	if _, err := ParseMessagesQuery(url.Values{"since": {"2026-09-13T00:00:00"}}); err == nil {
		t.Fatal("不带时区的 RFC3339 应被拒绝")
	}
}

func TestParseMessagesQuerySinceAfterUntil(t *testing.T) {
	_, err := ParseMessagesQuery(url.Values{"since": {"1757000000"}, "until": {"1756000000"}})
	if err == nil {
		t.Fatal("since > until 应报错")
	}
}

func TestParseMessagesQueryIntervalIsInclusive(t *testing.T) {
	f, err := ParseMessagesQuery(url.Values{"since": {"1757000000"}})
	if err != nil {
		t.Fatal(err)
	}
	if f.Since == nil || !f.Since.Equal(time.Unix(1757000000, 0).UTC()) {
		t.Fatalf("Since = %v", f.Since)
	}
}
```

- [ ] **Step 2: 运行测试确认失败**

Run: `cd server && go test ./handlers/ -run TestParseMessagesQuery -v`
Expected: FAIL(`undefined: ParseMessagesQuery`)

- [ ] **Step 3: 实现解析**

新建 `server/handlers/messages_query.go`:

```go
package handlers

import (
	"fmt"
	"net/url"
	"strconv"
	"strings"
	"time"

	"notice-server/store"
)

// MaxQueryTopicLength 查询过滤用 topic 的长度上限(只做长度与控制字符校验,不禁 $ 前缀)。
// MaxQueryTopicLength 查询过滤用 topic 的长度上限。
// 与 MQTT 发布主题的 MaxTopicLength(50)不同源:查询过滤是只读检索,放宽到 256。
const MaxQueryTopicLength = 256

// ParseMessagesQuery 解析 /messages 查询参数;非法输入返回错误(调用方转 400)。
func ParseMessagesQuery(q url.Values) (store.ListFilter, error) {
	var f store.ListFilter

	if s := q.Get("page_size"); s != "" {
		n, _ := strconv.Atoi(s)
		f.PageSize = ValidatePageSize(n)
	} else {
		f.PageSize = ValidatePageSize(0)
	}

	if s := q.Get("before_id"); s != "" {
		v, ok := ParseUintParam(s)
		if !ok {
			return f, fmt.Errorf("参数 before_id 不合法")
		}
		f.BeforeID = v
	}

	topic := q.Get("topic")
	prefix := q.Get("topic_prefix")
	if topic != "" && prefix != "" {
		return f, fmt.Errorf("topic 与 topic_prefix 不能同时使用")
	}
	if topic != "" {
		if err := validateQueryTopic(topic); err != nil {
			return f, err
		}
		f.Topic = topic
	}
	if prefix != "" {
		if err := validateQueryTopic(prefix); err != nil {
			return f, err
		}
		f.TopicPrefix = prefix
	}

	since, err := parseTimeParam(q.Get("since"))
	if err != nil {
		return f, err
	}
	until, err := parseTimeParam(q.Get("until"))
	if err != nil {
		return f, err
	}
	if since != nil && until != nil && since.After(*until) {
		return f, fmt.Errorf("since 不能晚于 until")
	}
	f.Since, f.Until = since, until
	return f, nil
}

func validateQueryTopic(s string) error {
	if len(s) > MaxQueryTopicLength {
		return fmt.Errorf("topic 长度不能超过 %d", MaxQueryTopicLength)
	}
	if ContainsControlOrNull(s) {
		return fmt.Errorf("topic 含非法控制字符")
	}
	return nil
}

func parseTimeParam(raw string) (*time.Time, error) {
	s := strings.TrimSpace(raw)
	if s == "" {
		return nil, nil
	}
	if isAllDigits(s) {
		if len(s) != 10 {
			return nil, fmt.Errorf("时间参数需为 10 位 unix 秒(秒,非毫秒)")
		}
		sec, err := strconv.ParseInt(s, 10, 64)
		if err != nil {
			return nil, fmt.Errorf("时间参数不合法")
		}
		t := time.Unix(sec, 0).UTC()
		return &t, nil
	}
	if strings.Contains(s, ".") {
		return nil, fmt.Errorf("时间参数不接受小数秒(毫秒),请用整秒")
	}
	t, err := time.Parse(time.RFC3339, s)
	if err != nil {
		return nil, fmt.Errorf("时间参数需为 RFC3339(带时区)或 10 位 unix 秒")
	}
	return &t, nil
}

func isAllDigits(s string) bool {
	for _, r := range s {
		if r < '0' || r > '9' {
			return false
		}
	}
	return len(s) > 0
}
```

- [ ] **Step 4: 运行测试确认通过**

Run: `cd server && go test ./handlers/ -run TestParseMessagesQuery -v`
Expected: PASS

- [ ] **Step 5: 提交**

```bash
git add server/handlers/messages_query.go server/handlers/messages_query_test.go
git commit -m "feat(handlers): /messages 查询参数解析(时间格式消歧、topic/前缀互斥、闭区间)"
```

---

### Task 3: 接入 MessagesHandler

**Files:**
- Modify: `server/handlers/api.go`(`MessagesHandler`)
- Test: `server/handlers/messages_query_handler_test.go`

**Interfaces:**
- Consumes: Task 1 `Manager.ListFiltered`、Task 2 `ParseMessagesQuery`。
- Produces: `GET /messages` 支持新参数并在响应 `data` 中带 `archived_upto`。

- [ ] **Step 1: 写失败测试**

新建 `server/handlers/messages_query_handler_test.go`:

```go
package handlers

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"

	"notice-server/badgeropts"
	"notice-server/config"
	"notice-server/store"
)

func newTestManager(t *testing.T) *store.Manager {
	t.Helper()
	m := store.NewManager(t.TempDir(), true, badgeropts.Params{})
	t.Cleanup(func() { _ = m.Close() })
	return m
}

func TestMessagesHandlerRejectsBadTime(t *testing.T) {
	m := newTestManager(t)
	cfg := testServerConfig()

	req := httptest.NewRequest("GET", "/messages?since=not-a-time", nil)
	req.Header.Set("Authorization", "Bearer "+cfg.Auth.Token)
	rec := httptest.NewRecorder()
	MessagesHandler(m, cfg).ServeHTTP(rec, req)
	if rec.Code != http.StatusBadRequest {
		t.Fatalf("code = %d, want 400", rec.Code)
	}
}

// testServerConfig 构造最小配置(避免与其它测试文件里的 helper 重名)。
func testServerConfig() *config.Config {
	return &config.Config{Auth: config.AuthConfig{Token: "test-token"}}
}

func TestMessagesHandlerReturnsArchivedUptoField(t *testing.T) {
	m := newTestManager(t)
	cfg := testServerConfig()
	if _, err := m.Save("test-token", "notice", "t", "c", nil); err != nil {
		t.Fatal(err)
	}

	req := httptest.NewRequest("GET", "/messages", nil)
	req.Header.Set("Authorization", "Bearer test-token")
	rec := httptest.NewRecorder()
	MessagesHandler(m, cfg).ServeHTTP(rec, req)

	var body map[string]any
	if err := json.Unmarshal(rec.Body.Bytes(), &body); err != nil {
		t.Fatal(err)
	}
	data, ok := body["data"].(map[string]any)
	if !ok {
		t.Fatalf("响应缺少 data: %s", rec.Body.String())
	}
	if _, ok := data["archived_upto"]; ok {
		t.Fatal("未归档时不应出现 archived_upto(omitempty 应省略)")
	}
}

func TestMessagesHandlerArchivedUptoAfterArchive(t *testing.T) {
	dir := t.TempDir()
	m := store.NewManagerWithArchive(dir, true, badgeropts.Params{}, store.ArchiveConfig{Enabled: true, MaxPerToken: 2, BatchSize: 1})
	t.Cleanup(func() { _ = m.Close() })

	for i := 0; i < 4; i++ {
		if _, err := m.Save("test-token", "notice", "t", "c", nil); err != nil {
			t.Fatal(err)
		}
	}
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) && m.ArchivedTotal() == 0 {
		time.Sleep(20 * time.Millisecond)
	}

	cfg := testServerConfig()
	req := httptest.NewRequest("GET", "/messages", nil)
	req.Header.Set("Authorization", "Bearer test-token")
	rec := httptest.NewRecorder()
	MessagesHandler(m, cfg).ServeHTTP(rec, req)

	var body map[string]any
	if err := json.Unmarshal(rec.Body.Bytes(), &body); err != nil {
		t.Fatal(err)
	}
	data, _ := body["data"].(map[string]any)
	if data == nil {
		t.Fatalf("响应缺少 data: %s", rec.Body.String())
	}
	v, ok := data["archived_upto"]
	if !ok {
		t.Fatalf("归档后应返回 archived_upto: %s", rec.Body.String())
	}
	if n, _ := v.(float64); n <= 0 {
		t.Fatalf("archived_upto 应 > 0, got %v", v)
	}
}

func TestMessagesHandlerRejectsTopicAndPrefix(t *testing.T) {
	m := newTestManager(t)
	cfg := testServerConfig()
	req := httptest.NewRequest("GET", "/messages?topic=a&topic_prefix=b", nil)
	req.Header.Set("Authorization", "Bearer test-token")
	rec := httptest.NewRecorder()
	MessagesHandler(m, cfg).ServeHTTP(rec, req)
	if rec.Code != http.StatusBadRequest {
		t.Fatalf("code = %d, want 400", rec.Code)
	}
}
```

- [ ] **Step 2: 运行测试确认失败**

Run: `cd server && go test ./handlers/ -run TestMessagesHandler -v`
Expected: FAIL(`since=not-a-time` 仍返回 200;或测试辅助函数冲突)

- [ ] **Step 3: 改造 MessagesHandler**

> **注意**:重写后 `server/handlers/api.go` 不再使用 `strconv`,**必须删除该文件的 `"strconv"` import**,否则编译失败。

把 `server/handlers/api.go` 的 `MessagesHandler` 改为:

```go
func MessagesHandler(m *store.Manager, cfg *config.Config) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")

		token := ExtractToken(r)
		if token == "" || token != cfg.Auth.Token {
			w.WriteHeader(http.StatusUnauthorized)
			json.NewEncoder(w).Encode(map[string]any{"success": false, "message": "认证失败"})
			return
		}

		filter, err := ParseMessagesQuery(r.URL.Query())
		if err != nil {
			w.WriteHeader(http.StatusBadRequest)
			json.NewEncoder(w).Encode(map[string]any{"success": false, "message": err.Error()})
			return
		}

		result, err := m.ListFiltered(token, filter)
		if err != nil {
			w.WriteHeader(http.StatusInternalServerError)
			json.NewEncoder(w).Encode(map[string]any{"success": false, "message": "查询失败: " + err.Error()})
			return
		}

		w.WriteHeader(http.StatusOK)
		json.NewEncoder(w).Encode(map[string]any{"success": true, "data": result})
	}
}
```

- [ ] **Step 4: 修正测试辅助命名冲突**

测试文件使用 `testServerConfig`(已核对:与 handlers 现有 `testImageConfig`/`newTestManager` 及 `api_test.go` 均不冲突)。另外,本任务新增的归档测试用到 `time`,**需给该测试文件补 import `"time"`**。

- [ ] **Step 5: 运行测试确认通过**

Run: `cd server && go test ./handlers/ -v && go test ./... && go build ./...`
Expected: PASS(既有 `api_test.go` 的 `/messages` 用例仍绿)

- [ ] **Step 6: 手工验证**

```bash
cd server && go run . &
curl -s -H 'Authorization: Bearer notice123' 'http://127.0.0.1:9090/messages?page_size=5&topic=notice' | head -c 400; echo
curl -s -o /dev/null -w '%{http_code}\n' -H 'Authorization: Bearer notice123' 'http://127.0.0.1:9090/messages?since=20260913'   # 期望 400
curl -s -o /dev/null -w '%{http_code}\n' -H 'Authorization: Bearer notice123' 'http://127.0.0.1:9090/messages?topic=a&topic_prefix=b'  # 期望 400
```
Expected: 第一条返回 JSON(含 `has_more`/`next_id`);后两条 400。验证后用 `kill %1`(或 `pkill -f 'go run .'`)停掉 broker。

- [ ] **Step 7: 提交**

```bash
git add server/handlers/api.go server/handlers/messages_query_handler_test.go
git commit -m "feat(handlers): /messages 接入 topic/时间过滤与 archived_upto"
```

---

## 自审记录

**1. Spec 覆盖(S9)**

| spec 要求 | 落点 |
|---|---|
| `topic`/`topic_prefix` 过滤 | Task 1 `ListFilter.match` + Task 3 |
| `since`/`until` 闭区间、基准=入库时间 | Task 1(`Message.Timestamp`)+ Task 2 |
| 仅 RFC3339(带时区)/unix 秒,拒毫秒与歧义串 | Task 2 `parseTimeParam` |
| `since > until` → 400 | Task 2 |
| `topic` 与 `topic_prefix` 同给 → 400 | Task 2 |
| topic 仅长度+控制字符校验(允许 `$`) | Task 2 `validateQueryTopic` |
| 扫描上限 `page_size × 10`、允许部分页 | Task 1 `MaxScan` 默认 + `capHit` |
| `next_id`/`has_more` 可续翻不漏数据 | Task 1(含 off-by-one 修正) |
| `archived_upto` 纯加法 | Task 1 `CursorResult` + `archivedUpto` |
| `before_id` 越界修正 | Plan 2 Task 6(本计划沿用并整合进 `ListFiltered`) |

**2. 占位符扫描**:无未完成占位;所有代码步骤均为可编译实现与测试。

**3. 类型一致性**:`ListFilter`/`ListFiltered`(Task 1)→ `ParseMessagesQuery`(Task 2)→ `MessagesHandler`(Task 3)一致;`List` 退化为包装;既有 5 处 `List` 调用点(`store_test.go`)签名不变,`api.go` 的那一处改为 `ListFiltered`。

**4. `has_more`/`next_id` 在扫描上限下的语义偏离(需回写 spec)**:实现取 `next_id = 最后一个返回项的 id`(而非 spec 文本的「最后扫描到的 key」),配合排除式 `before_id` 同样不漏数据且语义更干净:不会把未返回的消息 id 当游标。

**5. 发现并修正的既有缺陷(需回写 spec)**:原 `List` 把 `next_id` 设为"第 page_size+1 条的 id",而客户端原样回传为 `before_id`(排除式)→ **每页丢 1 条**。本计划将 `next_id` 定义为**最后一个返回项的 id**,语义对客户端不透明,故**无需改动 web/Android 任何客户端**;spec §6 WS-D 应补上这条语义定义。
