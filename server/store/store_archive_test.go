package store

import (
	"encoding/binary"
	"errors"
	"sync"
	"testing"
	"time"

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
		if _, err := ts.Save("notice", "t", "c", nil, ""); err != nil {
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
		go func() { defer wg.Done(); _, _ = ts.Save("notice", "t", "c", nil, "") }()
		go func() { defer wg.Done(); ts.saveCount() }()
	}
	wg.Wait()
	if got := ts.Count(); got != 10 {
		t.Fatalf("count = %d, want 10", got)
	}
}

func TestListBeforeIDAfterCursorDeleted(t *testing.T) {
	dir := t.TempDir()
	ts, err := newTokenStoreWithArchive(dir, "tok", badgeropts.Params{}, ArchiveConfig{})
	if err != nil {
		t.Fatal(err)
	}
	defer ts.Close()

	for i := 0; i < 3; i++ {
		if _, err := ts.Save("notice", "t", "c", nil, ""); err != nil {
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
	// badger v4 的 Sequence 从 0 起,三条消息 id 为 0、1、2;删掉游标 id=2 后,
	// 排除式 before_id=2 应返回 [1 0]。旧实现会多跳一条只返回 [0](漏掉 1)。
	if len(res.Messages) != 2 || res.Messages[0].ID != 1 || res.Messages[1].ID != 0 {
		t.Fatalf("应返回 [1 0],实得 %+v", res.Messages)
	}
}

func TestListCursorDoesNotSkipMessages(t *testing.T) {
	dir := t.TempDir()
	ts, err := newTokenStoreWithArchive(dir, "tok", badgeropts.Params{}, ArchiveConfig{})
	if err != nil {
		t.Fatal(err)
	}
	defer ts.Close()

	// 21 ≡ 1 (mod 10):第 3 页只剩 id=0 一条,恰好覆盖"第 pageSize+1 项 id==0"
	// 被误判为没有更多(id 从 0 起)的边界。
	ids := map[uint64]bool{}
	for i := 0; i < 21; i++ {
		msg, err := ts.Save("notice", "t", "c", nil, "")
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
	if !seen[0] {
		t.Fatal("id=0 从未被返回:最后一页被 has_more=false 截断")
	}
}

func TestManagerArchiveTotals(t *testing.T) {
	dir := t.TempDir()
	m := NewManagerWithArchive(dir, true, badgeropts.Params{}, ArchiveConfig{Enabled: true, MaxPerToken: 2, BatchSize: 1})
	defer m.Close()

	for i := 0; i < 4; i++ {
		if _, err := m.Save("tok", "notice", "t", "c", nil, ""); err != nil {
			t.Fatal(err)
		}
	}
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) && m.ArchivedTotal() == 0 {
		time.Sleep(20 * time.Millisecond)
	}
	if m.ArchivedTotal() == 0 {
		t.Fatal("ArchivedTotal 应大于 0")
	}
	if m.ArchiveFailuresTotal() != 0 {
		t.Fatalf("ArchiveFailuresTotal = %d, want 0", m.ArchiveFailuresTotal())
	}
}

func TestArchiveHookRunsBeforeMessagesDeleted(t *testing.T) {
	dir := t.TempDir()
	seen := map[uint64]bool{}
	var mu sync.Mutex // 归档 worker 与直接调用可能并发进入回调
	hookCalls := 0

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
		if _, err := ts.Save("notice", "t", "c", nil, ""); err != nil {
			t.Fatal(err)
		}
	}
	// 自己驱动一轮,避免依赖 worker 时序
	if err := ts.archiveOnce(); err != nil {
		t.Fatal(err)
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
	mu.Lock()
	defer mu.Unlock()
	if hookCalls == 0 || len(seen) == 0 {
		t.Fatal("归档必须调用 OnArchive 回调并带上整批消息")
	}
}

func TestArchiveHookErrorKeepsMessages(t *testing.T) {
	dir := t.TempDir()
	boom := errors.New("hook boom")
	// Enabled=false:不启动归档 worker,本用例自己驱动 archiveOnce,保证确定性。
	ac := ArchiveConfig{Enabled: false, MaxPerToken: 1, BatchSize: 1,
		OnArchive: func(string, []Message) error { return boom }}
	ts, err := newTokenStoreWithArchive(dir, "tok", badgeropts.Params{}, ac)
	if err != nil {
		t.Fatal(err)
	}
	defer ts.Close()

	for i := 0; i < 3; i++ {
		if _, err := ts.Save("notice", "t", "c", nil, ""); err != nil {
			t.Fatal(err)
		}
	}
	if err := ts.archiveOnce(); !errors.Is(err, boom) {
		t.Fatalf("回调错误必须冒泡, got %v", err)
	}
	if got := ts.Count(); got != 3 {
		t.Fatalf("回调失败时消息必须保留, count = %d", got)
	}
}
