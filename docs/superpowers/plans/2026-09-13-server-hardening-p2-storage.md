# notice-server 消息历史归档(S5)实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 为每个 token 的消息历史加条数上限,超限时把最旧消息**先落盘为 gzip+JSONL 归档再删除**,保证崩溃/失败不丢数据,并修正归档删除后 `before_id` 分页漏项。

**Architecture:** 归档逻辑集中在新文件 `server/store/archive.go`;`TokenStore` 增加 per-token 归档目录、单飞标志、单 worker goroutine 与 context 生命周期;删除与 `meta:count` 落在同一个 Badger txn;构造签名用新增的 `*WithArchive` 变体保持既有调用点零改动。

**Tech Stack:** Go 1.25、Badger v4、标准库 `compress/gzip`/`encoding/json`/`os`;不新增第三方依赖。

**Spec:** `docs/superpowers/specs/2026-09-13-server-hardening-design.md`(第 2 版;本计划覆盖其 §6 WS-B 的 S5,并包含 S9 所依赖的 `before_id` 修正)

## Global Constraints

- 约束 C1 随迁友好:逻辑落在 `server/store/archive.go`;现有文件只做极小接入。
- 约束 C3 可回退:`storage.archive_enabled=false` 或 `storage.message_max_per_token=0` 即完全关闭归档。
- 约束 C4 数据不丢:**先写 `.tmp` → `Sync` → `Rename` → 父目录 `Sync` 全部成功,才在 badger txn 中删除**;任何失败都保留原消息。
- 归档**仅落盘、永久保留、不提供 API**;per-token 目录隔离,不共享。
- 配置名与默认值(原样照抄):`storage.message_max_per_token`(默认 `10000`,`0`=不限)、`storage.archive_enabled`(默认 `true`);批大小 `1000` 本期**硬编码不可配**。
- 归档文件名:`archive-<YYYYMMDDTHHMMSSZ>-<fromID>-<toID>-<tokenHash8>-<unixnano>.jsonl.gz`。
- 测试命令一律在 `server/` 下执行;每个任务结束跑 `go test ./...`,提交前额外跑 `go test -race ./store/`。
- Commit 信息使用简体中文。
- **前置依赖**:本计划必须在 **P1** 完成后执行(P1 已把 `server/config.yaml` 的 `credential_max_failures` 改为 20);**P3 与 P5 依赖本计划**的 `ArchiveConfig`/`NewManagerWithArchive`/`archiveBatch`/`archivedUpto`。

---

## 文件结构

| 文件 | 职责 | 动作 |
|---|---|---|
| `server/config/config.go` | `StorageConfig` 增加归档两字段与默认值 | 修改 |
| `server/config.yaml` | 同步归档配置项 | 修改 |
| `server/config/archive_config_test.go` | 归档配置默认值/env 覆盖测试 | 新增 |
| `server/store/archive.go` | 文件名、原子写入、幂等查重、单飞编排、worker | 新增 |
| `server/store/archive_test.go` | 文件写入与编排测试 | 新增 |
| `server/store/store.go` | 计数校正、持锁 saveCount、path 字段、构造签名、List 修正 | 修改 |
| `server/store/store_archive_test.go` | 计数/分页/接线测试 | 新增 |
| `server/main.go` | 传入 `ArchiveConfig` | 修改 |

---

### Task 1: 归档配置字段

**Files:**
- Modify: `server/config/config.go`
- Modify: `server/config.yaml`
- Test: `server/config/archive_config_test.go`(新增)

**Interfaces:**
- Consumes: 无。
- Produces:
  - `config.StorageConfig.MessageMaxPerToken uint64`(默认 `10000`)
  - `config.StorageConfig.ArchiveEnabled bool`(默认 `true`)

- [ ] **Step 1: 写失败测试**

新建 `server/config/archive_config_test.go`:

```go
package config

import "testing"

func TestStorageArchiveDefaults(t *testing.T) {
	cfg := defaultConfig()
	if cfg.Storage.MessageMaxPerToken != 10000 {
		t.Fatalf("MessageMaxPerToken = %d, want 10000", cfg.Storage.MessageMaxPerToken)
	}
	if !cfg.Storage.ArchiveEnabled {
		t.Fatal("ArchiveEnabled 默认应为 true")
	}
}

func TestEnvOverridesArchive(t *testing.T) {
	t.Setenv("STORAGE_MESSAGE_MAX_PER_TOKEN", "500")
	t.Setenv("STORAGE_ARCHIVE_ENABLED", "false")
	cfg := defaultConfig()
	applyEnvOverrides(cfg)
	if cfg.Storage.MessageMaxPerToken != 500 {
		t.Fatalf("MessageMaxPerToken = %d, want 500", cfg.Storage.MessageMaxPerToken)
	}
	if cfg.Storage.ArchiveEnabled {
		t.Fatal("ArchiveEnabled 应被 env 覆盖为 false")
	}
}
```

- [ ] **Step 2: 运行测试确认失败**

Run: `cd server && go test ./config/ -run 'TestStorageArchiveDefaults|TestEnvOverridesArchive' -v`
Expected: FAIL(`cfg.Storage.MessageMaxPerToken undefined`)

- [ ] **Step 3: 加字段与默认值**

在 `StorageConfig` 末尾增加:

```go
	// MessageMaxPerToken 单 token 消息历史上限;超过后最旧消息转入归档。0 表示不限制。
	MessageMaxPerToken uint64 `yaml:"message_max_per_token" env:"STORAGE_MESSAGE_MAX_PER_TOKEN"`
	// ArchiveEnabled 是否启用超限归档。
	ArchiveEnabled bool `yaml:"archive_enabled" env:"STORAGE_ARCHIVE_ENABLED"`
```

在 `defaultConfig()` 的 `Storage` 初始化中增加 `MessageMaxPerToken: 10000, ArchiveEnabled: true`。

- [ ] **Step 4: 同步 config.yaml**

在 `server/config.yaml` 的 `storage:` 段末尾增加(并保留既有注释风格):

```yaml
  # 单 token 消息历史上限;超过后最旧消息压缩归档到 <path>/store/<x>/<hash>/archive/。0=不限制
  message_max_per_token: 10000
  # 是否启用超限归档(false 则历史无上限增长)
  archive_enabled: true
```

同时把两个新环境变量加入 `server/README.md` 的环境变量表(与现有 `STORAGE_*` 并列):`STORAGE_MESSAGE_MAX_PER_TOKEN` 默认 `10000`、`STORAGE_ARCHIVE_ENABLED` 默认 `true`。

- [ ] **Step 5: 运行测试确认通过**

Run: `cd server && go test ./config/ -v && go test ./...`
Expected: PASS

- [ ] **Step 6: 提交**

```bash
git add server/config/config.go server/config.yaml server/config/archive_config_test.go
git commit -m "feat(config): 新增消息历史上限与归档开关配置"
```

---

### Task 2: 归档文件原子写入(纯 IO)

**Files:**
- Create: `server/store/archive.go`
- Test: `server/store/archive_test.go`

**Interfaces:**
- Consumes: `store.Message`。
- Produces:
  - `archiveFileName(at time.Time, from, to uint64, tokenHash string, uniq int64) string`
  - `writeArchiveFile(dir, name string, msgs []Message) error`
  - `archiveExists(dir string, from, to uint64) (bool, error)`
  - `syncDir(dir string) error`

- [ ] **Step 1: 写失败测试**

新建 `server/store/archive_test.go`:

```go
package store

import (
	"compress/gzip"
	"encoding/json"
	"os"
	"path/filepath"
	"testing"
	"time"
)

func TestArchiveFileNameDeterministicRange(t *testing.T) {
	got := archiveFileName(time.Unix(0, 0), 5, 7, "abcd1234", 1)
	want := "archive-19700101T000000Z-5-7-abcd1234-1.jsonl.gz"
	if got != want {
		t.Fatalf("name = %q, want %q", got, want)
	}
}

func TestWriteArchiveFileAtomicAndReadable(t *testing.T) {
	dir := t.TempDir()
	msgs := []Message{{ID: 1, Topic: "notice", Content: "a"}, {ID: 2, Topic: "notice", Content: "b"}}
	name := archiveFileName(time.Unix(0, 0), 1, 2, "abcd1234", 1)
	if err := writeArchiveFile(dir, name, msgs); err != nil {
		t.Fatal(err)
	}
	tmps, _ := filepath.Glob(filepath.Join(dir, "*.tmp"))
	if len(tmps) != 0 {
		t.Fatalf("残留 .tmp: %v", tmps)
	}
	f, err := os.Open(filepath.Join(dir, name))
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	gz, err := gzip.NewReader(f)
	if err != nil {
		t.Fatal(err)
	}
	defer gz.Close()
	dec := json.NewDecoder(gz)
	count := 0
	for dec.More() {
		var m Message
		if err := dec.Decode(&m); err != nil {
			t.Fatal(err)
		}
		count++
	}
	if count != 2 {
		t.Fatalf("归档行数 = %d, want 2", count)
	}
}

func TestArchiveExistsByIdRange(t *testing.T) {
	dir := t.TempDir()
	if ok, err := archiveExists(dir, 5, 7); err != nil || ok {
		t.Fatalf("空目录应不存在: ok=%v err=%v", ok, err)
	}
	name := archiveFileName(time.Unix(0, 0), 5, 7, "h", 1)
	if err := writeArchiveFile(dir, name, []Message{{ID: 5}}); err != nil {
		t.Fatal(err)
	}
	if ok, err := archiveExists(dir, 5, 7); err != nil || !ok {
		t.Fatalf("应命中同范围: ok=%v err=%v", ok, err)
	}
	if ok, _ := archiveExists(dir, 8, 9); ok {
		t.Fatal("不同范围不应命中")
	}
}
```

- [ ] **Step 2: 运行测试确认失败**

Run: `cd server && go test ./store/ -run 'TestArchive' -v`
Expected: FAIL(`undefined: archiveFileName`)

- [ ] **Step 3: 实现原子写入**

新建 `server/store/archive.go`:

```go
package store

import (
	"compress/gzip"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"time"
)

// archiveFileName 生成归档文件名。from/to 决定确定性范围,便于崩溃后按范围查重。
func archiveFileName(at time.Time, from, to uint64, tokenHash string, uniq int64) string {
	return fmt.Sprintf("archive-%s-%d-%d-%s-%d.jsonl.gz",
		at.UTC().Format("20060102T150405Z"), from, to, tokenHash, uniq)
}

// writeArchiveFile 把 msgs 以 gzip+JSONL 原子写入 dir。
// 顺序:创建 .tmp(O_EXCL)→ 写 gzip → Sync → Link(tmp→final,目标已存在则失败)→ 删除 tmp → 父目录 Sync;任一步失败都返回错误且不删除原消息。
func writeArchiveFile(dir, name string, msgs []Message) error {
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return err
	}
	tmp := filepath.Join(dir, name+".tmp")
	final := filepath.Join(dir, name)

	f, err := os.OpenFile(tmp, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0o644)
	if err != nil {
		return err
	}
	gz := gzip.NewWriter(f)
	enc := json.NewEncoder(gz)
	for i := range msgs {
		if err := enc.Encode(&msgs[i]); err != nil {
			_ = gz.Close()
			_ = f.Close()
			_ = os.Remove(tmp)
			return err
		}
	}
	if err := gz.Close(); err != nil {
		_ = f.Close()
		_ = os.Remove(tmp)
		return err
	}
	if err := f.Sync(); err != nil {
		_ = f.Close()
		_ = os.Remove(tmp)
		return err
	}
	if err := f.Close(); err != nil {
		_ = os.Remove(tmp)
		return err
	}
	// 用 Link 而非 Rename:Rename 会静默覆盖同名最终文件,Link 在目标已存在时返回 EEXIST,
	// 满足 spec「O_EXCL 拒绝重名」的语义。
	if err := os.Link(tmp, final); err != nil {
		_ = os.Remove(tmp)
		return err
	}
	if err := os.Remove(tmp); err != nil {
		return err
	}
	return syncDir(dir)
}

// syncDir 对目录做 fsync,确保新建文件的目录项在崩溃后仍然存在。
func syncDir(dir string) error {
	d, err := os.Open(dir)
	if err != nil {
		return err
	}
	defer d.Close()
	return d.Sync()
}

// archiveExists 判断 (from,to) 这批是否已归档(崩溃幂等)。
func archiveExists(dir string, from, to uint64) (bool, error) {
	pattern := filepath.Join(dir, fmt.Sprintf("archive-*-%d-%d-*.jsonl.gz", from, to))
	matches, err := filepath.Glob(pattern)
	if err != nil {
		return false, err
	}
	return len(matches) > 0, nil
}
```

- [ ] **Step 4: 运行测试确认通过**

Run: `cd server && go test ./store/ -run 'TestArchive|TestWriteArchive' -v`
Expected: PASS

- [ ] **Step 5: 提交**

```bash
git add server/store/archive.go server/store/archive_test.go
git commit -m "feat(store): 归档文件原子写入(tmp+fsync+rename+目录 fsync)与范围查重"
```

---

### Task 3: 计数校正与构造签名(保持既有调用点不变)

**Files:**
- Modify: `server/store/store.go`
- Test: `server/store/store_archive_test.go`(新增)

**Interfaces:**
- Consumes: `badgeropts.Params`。
- Produces:
  - `type ArchiveConfig struct { Enabled bool; MaxPerToken uint64; BatchSize int }`
  - `NewManagerWithArchive(path string, enabled bool, bp badgeropts.Params, ac ArchiveConfig) *Manager`(既有 `NewManager` 保留并委托,传零值 `ArchiveConfig{}`)
  - `newTokenStoreWithArchive(path, token string, bp badgeropts.Params, ac ArchiveConfig) (*TokenStore, error)`(既有 `newTokenStore` 保留并委托)
  - `(*TokenStore).loadCount()` 改为**始终**按实际条数校正 `meta:count`
  - `(*TokenStore).saveCount()` 改为持锁取快照

- [ ] **Step 1: 写失败测试**

新建 `server/store/store_archive_test.go`:

```go
package store

import (
	"encoding/binary"
	"sync"
	"testing"

	"github.com/dgraph-io/badger/v4"

	"notice-server/badgeropts"
)

func TestLoadCountRecomputesStaleCount(t *testing.T) {
	dir := t.TempDir()
	ts, err := newTokenStoreWithArchive(dir, "tok", badgeropts.Params{}, ArchiveConfig{})
	if err != nil {
		t.Fatal(err)
	}
	for i := 0; i < 3; i++ {
		if _, err := ts.Save("notice", "t", "c", nil); err != nil {
			t.Fatal(err)
		}
	}
	if err := ts.Close(); err != nil {
		t.Fatal(err)
	}
	// Close 会把正确 count 写回;必须**在关闭之后**直接改库制造陈旧值,
	// 否则旧实现(只读 meta:count)也会通过,测试不具区分度。
	stale, err := badger.Open(badgeropts.Options(dir, badgeropts.Params{}))
	if err != nil {
		t.Fatal(err)
	}
	if err := stale.Update(func(txn *badger.Txn) error {
		buf := make([]byte, 8)
		binary.BigEndian.PutUint64(buf, 99)
		return txn.Set([]byte("meta:count"), buf)
	}); err != nil {
		_ = stale.Close()
		t.Fatal(err)
	}
	if err := stale.Close(); err != nil {
		t.Fatal(err)
	}

	reopened, err := newTokenStoreWithArchive(dir, "tok", badgeropts.Params{}, ArchiveConfig{})
	if err != nil {
		t.Fatal(err)
	}
	defer reopened.Close()
	if got := reopened.Count(); got != 3 {
		t.Fatalf("重新打开后 count = %d, want 3", got)
	}
}

func TestSaveCountConcurrentWithSave(t *testing.T) {
	dir := t.TempDir()
	ts, err := newTokenStoreWithArchive(dir, "tok", badgeropts.Params{}, ArchiveConfig{})
	if err != nil {
		t.Fatal(err)
	}
	defer ts.Close()

	var wg sync.WaitGroup
	for i := 0; i < 10; i++ {
		wg.Add(2)
		go func() { defer wg.Done(); _, _ = ts.Save("notice", "t", "c", nil) }()
		go func() { defer wg.Done(); ts.saveCount() }()
	}
	wg.Wait()
	if got := ts.Count(); got != 10 {
		t.Fatalf("count = %d, want 10", got)
	}
}
```

- [ ] **Step 2: 运行测试确认失败**

Run: `cd server && go test ./store/ -run 'TestLoadCountRecomputes|TestSaveCountConcurrent' -v`
Expected: FAIL(`undefined: newTokenStoreWithArchive`)

- [ ] **Step 3: 增加 ArchiveConfig 与构造变体**

在 `server/store/store.go` 增加:

```go
// ArchiveConfig 消息历史归档配置。
type ArchiveConfig struct {
	Enabled     bool
	MaxPerToken uint64
	BatchSize   int // <=0 时使用默认 1000
}

const defaultArchiveBatchSize = 1000
```

`TokenStore` 增加字段:

```go
	path    string
	archive ArchiveConfig
```

把 `newTokenStore` 改为薄包装 + 新实现:

```go
func newTokenStore(path string, token string, bp badgeropts.Params) (*TokenStore, error) {
	return newTokenStoreWithArchive(path, token, bp, ArchiveConfig{})
}

func newTokenStoreWithArchive(path string, token string, bp badgeropts.Params, ac ArchiveConfig) (*TokenStore, error) {
	// ...以下为既有 newTokenStore 原主体,仅两处改动...
	// ① 构造 ts 时补上 path 与 archive:
	ts := &TokenStore{
		db:      db,
		seq:     seq,
		token:   token,
		path:    path,
		archive: ac,
	}
	// ② loadCount 之后补齐默认批大小:
	if ts.archive.BatchSize <= 0 {
		ts.archive.BatchSize = defaultArchiveBatchSize
	}
	ts.loadCount()
	return ts, nil
}
```

`Manager` 增加 `archive ArchiveConfig` 字段,`GetStore` 内改为调用 `newTokenStoreWithArchive(path, token, m.badgerParams, m.archive)`;并新增:

```go
// NewManager 保持既有签名(归档关闭),既有调用点零改动。
func NewManager(path string, enabled bool, badgerParams badgeropts.Params) *Manager {
	return NewManagerWithArchive(path, enabled, badgerParams, ArchiveConfig{})
}

// NewManagerWithArchive 带归档配置构造。
func NewManagerWithArchive(path string, enabled bool, badgerParams badgeropts.Params, archive ArchiveConfig) *Manager {
	return &Manager{
		basePath:     filepath.Join(path, storeDirName),
		enabled:      enabled,
		badgerParams: badgerParams,
		archive:      archive,
		stores:       make(map[string]*TokenStore),
	}
}
```

- [ ] **Step 4: 计数校正与持锁快照**

把 `loadCount` 替换为:

```go
// loadCount 始终以实际条数校正 meta:count(容忍历史遗留的不一致)。
func (ts *TokenStore) loadCount() {
	actual := ts.countMessages()
	ts.mu.Lock()
	ts.count = actual
	ts.mu.Unlock()
	ts.saveCount()

	// 恢复归档边界:崩溃/重启后 archived_upto 不能归零
	_ = ts.db.View(func(txn *badger.Txn) error {
		item, err := txn.Get([]byte("meta:archived_upto"))
		if err != nil {
			return nil
		}
		return item.Value(func(val []byte) error {
			if len(val) == 8 {
				ts.archivedUpto.Store(binary.BigEndian.Uint64(val))
			}
			return nil
		})
	})
}
```

把 `saveCount` 替换为:

```go
func (ts *TokenStore) saveCount() {
	ts.mu.RLock()
	count := ts.count
	ts.mu.RUnlock()

	buf := make([]byte, 8)
	binary.BigEndian.PutUint64(buf, count)
	_ = ts.db.Update(func(txn *badger.Txn) error {
		return txn.Set([]byte("meta:count"), buf)
	})
}
```

- [ ] **Step 5: 运行测试确认通过(含 race)**

Run: `cd server && go test ./store/ -v && go test -race ./store/ && go test ./...`
Expected: PASS(`-race` 无 DATA RACE 报告),既有 **9 处** `NewManager` 调用点(store_test 6 + api_test 2 + main 1)不需要修改

- [ ] **Step 6: 提交**

```bash
git add server/store/store.go server/store/store_archive_test.go
git commit -m "fix(store): count 启动重算与持锁快照;新增 ArchiveConfig 与兼容构造签名"
```

---

### Task 4: 归档编排(单飞 / 幂等 / 同 txn 删除)

**Files:**
- Modify: `server/store/archive.go`
- Modify: `server/store/store.go`(`Save` 末尾接入 `maybeArchive`)
- Test: `server/store/archive_test.go`(追加)

**Interfaces:**
- Consumes: Task 2 的 `archiveFileName`/`writeArchiveFile`/`archiveExists`;Task 3 的 `ArchiveConfig`/`path`。
- Produces:
  - `(*TokenStore).maybeArchive()`(非阻塞投递)
  - `(*TokenStore).archiveOnce() error`(单飞,循环直到低于上限)
  - `(*TokenStore).archiveBatch(n int) error`
  - `(*TokenStore).ArchiveFailures() uint64`(供 P3 指标读取)

- [ ] **Step 1: 写失败测试**

在 `server/store/archive_test.go` 追加(该文件需补 import `notice-server/badgeropts`):

```go
func TestArchiveBatchMovesOldestAndUpdatesCount(t *testing.T) {
	dir := t.TempDir()
	ts, err := newTokenStoreWithArchive(dir, "tok", badgeropts.Params{}, ArchiveConfig{Enabled: true, MaxPerToken: 100, BatchSize: 100})
	if err != nil {
		t.Fatal(err)
	}
	defer ts.Close()

	for i := 0; i < 5; i++ {
		if _, err := ts.Save("notice", "t", "c", nil); err != nil {
			t.Fatal(err)
		}
	}
	// 直接调用 archiveBatch(不依赖 worker):取最旧 2 条归档
	if err := ts.archiveBatch(2); err != nil {
		t.Fatal(err)
	}
	if got := ts.Count(); got != 3 {
		t.Fatalf("归档后 count = %d, want 3", got)
	}
	files, _ := filepath.Glob(filepath.Join(dir, "archive", "*.jsonl.gz"))
	if len(files) != 1 {
		t.Fatalf("应生成 1 个归档文件, got %d", len(files))
	}
	res, err := ts.List(0, 10)
	if err != nil {
		t.Fatal(err)
	}
	if len(res.Messages) != 3 {
		t.Fatalf("剩余消息应为 3 条, got %d", len(res.Messages))
	}
}
```

- [ ] **Step 2: 运行测试确认失败**

Run: `cd server && go test ./store/ -run TestArchiveBatch -v`
Expected: FAIL(`ts.archiveBatch undefined`)

- [ ] **Step 3: 实现编排**

在 `server/store/archive.go` 追加(import 增加 `"encoding/binary"`、`"github.com/dgraph-io/badger/v4"`、`"notice-server/logger"`)。

> **注意**:`context`、`sync`、`sync/atomic` 是 **`store.go`** 需要的(见下方字段与 import 说明),不要在 `archive.go` 里引入,否则 unused import 编译失败。

```go
// maybeArchive 非阻塞地请求一次归档检查(由 Save 调用)。
func (ts *TokenStore) maybeArchive() {
	if ts == nil || !ts.archive.Enabled || ts.archive.MaxPerToken == 0 || ts.trigger == nil {
		return
	}
	ts.mu.RLock()
	over := ts.count > ts.archive.MaxPerToken
	ts.mu.RUnlock()
	if !over {
		return
	}
	select {
	case ts.trigger <- struct{}{}:
	default:
	}
}

// archiveOnce 单飞执行归档,直到条数降到上限以内。
func (ts *TokenStore) archiveOnce() error {
	if !ts.archiving.CompareAndSwap(false, true) {
		return nil
	}
	defer ts.archiving.Store(false)

	for {
		ts.mu.RLock()
		count := ts.count
		ts.mu.RUnlock()
		if count <= ts.archive.MaxPerToken {
			return nil
		}
		batch := int(count - ts.archive.MaxPerToken)
		if batch > ts.archive.BatchSize {
			batch = ts.archive.BatchSize
		}
		if err := ts.archiveBatch(batch); err != nil {
			ts.failures.Add(1)
			return err
		}
	}
}

// archiveBatch 取最旧的 n 条:先落盘(幂等跳过),再与 meta:count 在同一 txn 内删除。
func (ts *TokenStore) archiveBatch(n int) error {
	type entry struct {
		key []byte
		msg Message
	}
	var batch []entry
	err := ts.db.View(func(txn *badger.Txn) error {
		opts := badger.DefaultIteratorOptions
		it := txn.NewIterator(opts)
		defer it.Close()
		prefix := []byte("msg:")
		for it.Seek(prefix); it.ValidForPrefix(prefix) && len(batch) < n; it.Next() {
			item := it.Item()
			key := append([]byte(nil), item.Key()...)
			var m Message
			if err := item.Value(func(v []byte) error { return json.Unmarshal(v, &m) }); err != nil {
				return err
			}
			batch = append(batch, entry{key: key, msg: m})
		}
		return nil
	})
	if err != nil || len(batch) == 0 {
		return err
	}

	from, to := batch[0].msg.ID, batch[len(batch)-1].msg.ID
	dir := filepath.Join(ts.path, "archive")
	exists, err := archiveExists(dir, from, to)
	if err != nil {
		return err
	}
	if !exists {
		msgs := make([]Message, len(batch))
		for i := range batch {
			msgs[i] = batch[i].msg
		}
		name := archiveFileName(time.Now(), from, to, tokenHash(ts.token)[:8], time.Now().UnixNano())
		if err := writeArchiveFile(dir, name, msgs); err != nil {
			return err
		}
	}

	ts.mu.RLock()
	current := ts.count
	ts.mu.RUnlock()
	removed := uint64(len(batch))
	newCount := uint64(0)
	if current >= removed {
		newCount = current - removed
	}

	if err := ts.db.Update(func(txn *badger.Txn) error {
		for _, e := range batch {
			if err := txn.Delete(e.key); err != nil {
				return err
			}
		}
		buf := make([]byte, 8)
		binary.BigEndian.PutUint64(buf, newCount)
		if err := txn.Set([]byte("meta:count"), buf); err != nil {
			return err
		}
		abuf := make([]byte, 8)
		binary.BigEndian.PutUint64(abuf, to)
		return txn.Set([]byte("meta:archived_upto"), abuf)
	}); err != nil {
		return err
	}

	ts.mu.Lock()
	ts.count = newCount
	ts.mu.Unlock()
	ts.archivedUpto.Store(to)
	return nil
}

// ArchiveFailures 返回累计归档失败次数(供指标读取)。
func (ts *TokenStore) ArchiveFailures() uint64 {
	return ts.failures.Load()
}

// ArchivedUpto 返回该 token 已归档的最大消息 id(未归档过为 0);随删除同 txn 持久化。
func (ts *TokenStore) ArchivedUpto() uint64 { return ts.archivedUpto.Load() }
```

在 `store.go` 的 `TokenStore` 结构增加以下字段(同时给 `store.go` 补 import `"context"`、`"sync/atomic"`):

```go
	archiving    atomic.Bool
	failures     atomic.Uint64
	archivedUpto atomic.Uint64
	trigger   chan struct{}
	ctx       context.Context
	cancel    context.CancelFunc
	wg        sync.WaitGroup
```

并在 `Save` 的 `return msg, nil` 之前插入 `ts.maybeArchive()`(`Save` 尾部因此变为:`if count%100 == 0 { go ts.saveCount() }; ts.maybeArchive(); return msg, nil`)。

- [ ] **Step 4: 运行测试确认通过(worker 在 Task 5 才启动,本任务先跑直接调用路径)**

Run: `cd server && go test ./store/ -run 'TestArchive' -v`
Expected: PASS(`TestArchiveBatchMovesOldestAndUpdatesCount` 直接从零起步、不依赖 worker);**本任务结束时 `go test ./store/...` 必须全绿**(不提交红灯)。

- [ ] **Step 5: 提交**

```bash
git add server/store/archive.go server/store/store.go server/store/archive_test.go
git commit -m "feat(store): 归档编排(单飞/范围幂等/删除与 meta:count 同 txn/失败计数)"
```

---

### Task 5: 归档 worker 生命周期与接线

**Files:**
- Modify: `server/store/store.go`(worker、Close)
- Modify: `server/main.go`
- Test: `server/store/archive_test.go`(Task 4 的 `TestArchiveMovesOldestToFile` 转绿)

**Interfaces:**
- Consumes: Task 4 的 `maybeArchive/archiveOnce`。
- Produces: `(*TokenStore).archiveWorker()`;`Close` 先 `cancel` 再 `wg.Wait`。

- [ ] **Step 1: 启动 worker**

在 `newTokenStoreWithArchive` 中,于 `ts.loadCount()` **之前**启动 worker,并在 `ts.loadCount()` **之后**追加一次启动检查(最终顺序:构造 ts → 启动 worker → `loadCount()` → `maybeArchive()`):

```go
	ts.ctx, ts.cancel = context.WithCancel(context.Background())
	ts.trigger = make(chan struct{}, 1)
	if ts.archive.Enabled && ts.archive.MaxPerToken > 0 {
		ts.wg.Add(1)
		go ts.archiveWorker()
	}
	ts.loadCount()
	ts.maybeArchive() // 启动即超限(例如上限被调小)时立刻收敛
```

同时把两个**依赖 worker** 的用例追加到 `server/store/archive_test.go`(轮询等待,不直接调 `archiveOnce`,避免与 worker 抢 CAS):

```go
func TestArchiveMovesOldestToFile(t *testing.T) {
	dir := t.TempDir()
	ts, err := newTokenStoreWithArchive(dir, "tok", badgeropts.Params{}, ArchiveConfig{Enabled: true, MaxPerToken: 5, BatchSize: 2})
	if err != nil {
		t.Fatal(err)
	}
	defer ts.Close()

	for i := 0; i < 8; i++ {
		if _, err := ts.Save("notice", "t", "c", nil); err != nil {
			t.Fatal(err)
		}
	}
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) && ts.Count() > 5 {
		time.Sleep(20 * time.Millisecond)
	}
	if got := ts.Count(); got != 5 {
		t.Fatalf("归档后 count = %d, want 5", got)
	}
	files, _ := filepath.Glob(filepath.Join(dir, "archive", "*.jsonl.gz"))
	if len(files) == 0 {
		t.Fatal("未生成归档文件")
	}
	if ts.ArchivedUpto() == 0 {
		t.Fatal("归档后 archived_upto 应大于 0")
	}
}

func TestArchiveFailureKeepsMessages(t *testing.T) {
	dir := t.TempDir()
	ts, err := newTokenStoreWithArchive(dir, "tok", badgeropts.Params{}, ArchiveConfig{Enabled: true, MaxPerToken: 1, BatchSize: 1})
	if err != nil {
		t.Fatal(err)
	}
	defer ts.Close()

	// 用同名文件占住 archive 目录,制造写入失败
	if err := os.WriteFile(filepath.Join(dir, "archive"), []byte("x"), 0o644); err != nil {
		t.Fatal(err)
	}
	for i := 0; i < 2; i++ {
		if _, err := ts.Save("notice", "t", "c", nil); err != nil {
			t.Fatal(err)
		}
	}
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) && ts.ArchiveFailures() == 0 {
		time.Sleep(20 * time.Millisecond)
	}
	if ts.ArchiveFailures() == 0 {
		t.Fatal("应记录归档失败计数")
	}
	if got := ts.Count(); got < 2 {
		t.Fatalf("归档失败后消息不应被删除, count = %d", got)
	}
}
```

并在 `archive.go` 增加:

```go
// archiveWorker 单 worker 串行处理归档请求;失败只计数与告警,绝不删除消息。
func (ts *TokenStore) archiveWorker() {
	defer ts.wg.Done()
	for {
		select {
		case <-ts.ctx.Done():
			return
		case <-ts.trigger:
			if err := ts.archiveOnce(); err != nil {
				logger.Error("消息归档失败,已保留原消息", "error", err)
			}
		}
	}
}
```

- [ ] **Step 2: Close 先收敛 worker**

把 `TokenStore.Close` 改为:

```go
func (ts *TokenStore) Close() error {
	if ts.cancel != nil {
		ts.cancel()
	}
	ts.wg.Wait()
	if ts.seq != nil {
		ts.seq.Release()
	}
	ts.saveCount()
	if ts.db != nil {
		return ts.db.Close()
	}
	return nil
}
```

- [ ] **Step 3: main.go 传入归档配置**

把 `server/main.go` 的:

```go
	storeManager := store.NewManager(cfg.Storage.Path, cfg.Storage.Enabled, badgerParams)
```

改为:

```go
	storeManager := store.NewManagerWithArchive(cfg.Storage.Path, cfg.Storage.Enabled, badgerParams, store.ArchiveConfig{
		Enabled:     cfg.Storage.ArchiveEnabled,
		MaxPerToken: cfg.Storage.MessageMaxPerToken,
	})
```

- [ ] **Step 4: 运行测试确认通过**

Run: `cd server && go test ./store/ -v && go test -race ./store/ && go build ./... && go test ./...`
Expected: PASS(含 `TestArchiveMovesOldestToFile` 与 `TestArchiveFailureKeepsMessages`),`-race` 干净

- [ ] **Step 5: 手工验证归档产物(可选但推荐)**

```bash
# 用极小上限跑一次,检查归档文件可解压
cd server && STORAGE_MESSAGE_MAX_PER_TOKEN=0 go run . &   # 先确认服务可启动,随后 Ctrl-C
ls data/store/*/*/archive/ 2>/dev/null || echo "上限未触发,属正常"
```
Expected: 服务正常启动;不因归档配置报错。

- [ ] **Step 6: 提交**

```bash
git add server/store/store.go server/store/archive.go server/main.go
git commit -m "feat(store): 归档单 worker 生命周期(context 收敛+Close join)并接入 main"
```

---

### Task 6: 修正 `before_id` 越界漏项(归档删除后可达)

**Files:**
- Modify: `server/store/store.go`(`List`)
- Test: `server/store/store_archive_test.go`(追加)

**Interfaces:**
- Consumes: `(*TokenStore).makeKey`。
- Produces: `List` 在游标消息被删除后不再多跳一条。

- [ ] **Step 1: 写失败测试**

在 `server/store/store_archive_test.go` 追加:

```go
func TestListBeforeIDAfterCursorDeleted(t *testing.T) {
	dir := t.TempDir()
	ts, err := newTokenStoreWithArchive(dir, "tok", badgeropts.Params{}, ArchiveConfig{})
	if err != nil {
		t.Fatal(err)
	}
	defer ts.Close()

	for i := 0; i < 3; i++ {
		if _, err := ts.Save("notice", "t", "c", nil); err != nil {
			t.Fatal(err)
		}
	}
	// 模拟游标处消息已被归档删除(id=2)
	if err := ts.db.Update(func(txn *badger.Txn) error {
		return txn.Delete(ts.makeKey(2))
	}); err != nil {
		t.Fatal(err)
	}

	res, err := ts.List(2, 10)
	if err != nil {
		t.Fatal(err)
	}
	if len(res.Messages) != 1 || res.Messages[0].ID != 1 {
		t.Fatalf("应返回 [1],实得 %+v", res.Messages)
	}
}

func TestListCursorDoesNotSkipMessages(t *testing.T) {
	dir := t.TempDir()
	ts, err := newTokenStoreWithArchive(dir, "tok", badgeropts.Params{}, ArchiveConfig{})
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
		res, err := ts.List(cursor, 10)
		if err != nil {
			t.Fatal(err)
		}
		for _, m := range res.Messages {
			if seen[m.ID] {
				t.Fatalf("重复返回 id=%d", m.ID)
			}
			seen[m.ID] = true
		}
		if !res.HasMore {
			break
		}
		cursor = res.NextID
	}
	if len(seen) != len(ids) {
		t.Fatalf("翻页应见全部 %d 条,实得 %d(每页漏 1 条即为 bug)", len(ids), len(seen))
	}
}
```

- [ ] **Step 2: 运行测试确认失败**

Run: `cd server && go test ./store/ -run TestListBeforeIDAfterCursorDeleted -v`
Expected: FAIL(应返回 [1],实得空列表 —— 游标被删后无条件 `Next()` 多跳一条)

- [ ] **Step 3: 修正 Seek 逻辑**

把 `List` 中的:

```go
		if beforeID > 0 {
			it.Seek(ts.makeKey(beforeID))
			if it.ValidForPrefix(prefix) {
				it.Next()
			}
		} else {
```

改为:

```go
		if beforeID > 0 {
			it.Seek(ts.makeKey(beforeID))
			// 反向迭代 Seek 落在 <= beforeID 的最大 key 上:
			// 仅当恰好命中游标本身时才需要跳过;游标已被归档删除时不能跳。
			if it.ValidForPrefix(prefix) {
				key := it.Item().Key()
				if len(key) >= 12 && binary.BigEndian.Uint64(key[4:]) == beforeID {
					it.Next()
				}
			}
		} else {
```

- [ ] **Step 3b: 修正 \`next_id\` 语义(消除每页漏 1 条)**

\`before_id\` 保持排除式,把 \`next_id\` 从"第 page_size+1 条的 id"改为**最后一个返回项的 id**:

\`\`\`go
	hasMore := nextID > 0
	if hasMore && len(messages) > 0 {
		nextID = messages[len(messages)-1].ID
	}

	return &CursorResult{
		Messages: messages,
		Total:    total,
		PageSize: pageSize,
		HasMore:  hasMore,
		NextID:   nextID,
	}, nil
\`\`\`

即:用变量 \`hasMore\` 承载原 \`nextID > 0\` 的判断,并在有更多时把 \`nextID\` 改写为最后一条返回项的 id。客户端仍原样回传 \`next_id\` 作为 \`before_id\`,**无需任何客户端改动**。

> **注**:P5 会用 `ListFiltered` 重写 `List`,本处改动将被其吸收;两者必须保持同一语义(`before_id` 排除式、`next_id`=最后返回项 id)。

- [ ] **Step 4: 运行测试确认通过**

Run: \`cd server && go test ./store/ -v && go test ./...\`
Expected: PASS(含既有分页测试与 \`TestListCursorDoesNotSkipMessages\`)

- [ ] **Step 5: 提交**

```bash
git add server/store/store.go server/store/store_archive_test.go
git commit -m "fix(store): before_id 游标被归档删除后不再多跳一条"
```

---

## 自审记录

**1. Spec 覆盖(P2 = S5)**

| spec 要求 | 落点 |
|---|---|
| per-token 归档目录 `<tokenStoreDir>/archive/` | Task 2 + Task 4(`filepath.Join(ts.path, "archive")`,`ts.path` 即 tokenPath) |
| `O_EXCL` 拒绝重名、`.tmp`→`Sync`→`Rename`→**父目录 fsync** | Task 2 |
| 删除与 `meta:count` 同一 txn | Task 4 |
| 崩溃幂等:`(fromID,toID)` 查重跳过 | Task 2(`archiveExists`)+ Task 4 |
| 单飞 + 单 worker + context + `Close` join,不阻塞 `Save` | Task 4(`atomic.Bool`)+ Task 5 |
| `loadCount` 始终重算、`saveCount` 持锁(消除 DATA RACE) | Task 3 |
| 启动超限触发一次 | Task 3(`loadCount` 后由 `maybeArchive`)?**见下方缺口** |
| 失败保留消息 + `notice_archive_failures_total` | Task 4(`ArchiveFailures`)+ P3 接指标 |
| 批大小 1000 硬编码 | Task 3(`defaultArchiveBatchSize`) |
| `before_id` 越界修正 | Task 6 |

**2. 占位符扫描**:无未完成占位;所有代码步骤均为可编译实现与测试。

**3. 类型一致性**:`ArchiveConfig`(Task 3)→ `newTokenStoreWithArchive`(Task 3)→ `archiveBatch`(Task 4)→ `NewManagerWithArchive`(Task 5)命名一致;`NewManager`/`newTokenStore` 旧签名保留,既有 **9 处** `NewManager` 调用点零改动。

**4. 发现的缺口(需修正 spec 或本计划)**:
- **启动即超限的首次归档**:已并入 Task 5 Step 1(worker 启动 → `loadCount()` → `ts.maybeArchive()`),避免"调小上限后要等下一次 Save 才收敛"。
- **归档上限与 24h 补洞的空洞暴露**(`archived_upto`)属 S9,安排在 Plan 4。
