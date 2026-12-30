package resource

import (
	"errors"
	"sync"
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
		t.Fatalf("尝试次数 = %d, want %d", attempts, want)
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

// tokenBytes 读取某 token 的字节桶(测试辅助)。
func tokenBytes(t *testing.T, ix *Index, tok8 string) int64 {
	t.Helper()
	var out uint64
	if err := ix.DB().View(func(txn *badger.Txn) error {
		v, err := readUint64(txn, statTokKey(tok8))
		out = v
		return err
	}); err != nil {
		t.Fatal(err)
	}
	return int64(out)
}

func TestDeleteCollectableDecrementsTokenBucket(t *testing.T) {
	ix := newTestIndex(t)
	now := time.Now()
	m := sampleMeta(testID, now)
	m.GCDeadline = now.Add(-time.Minute).Unix()
	if err := ix.Upsert(m, m.Size, true, 0, 0, "tokAAAAA"); err != nil {
		t.Fatal(err)
	}
	got, err := ix.Get(testID)
	if err != nil {
		t.Fatal(err)
	}
	if got.OwnerTok8 != "tokAAAAA" {
		t.Fatalf("OwnerTok8 = %q, want tokAAAAA", got.OwnerTok8)
	}
	if tb := tokenBytes(t, ix, "tokAAAAA"); tb != m.Size {
		t.Fatalf("token 桶 = %d, want %d", tb, m.Size)
	}
	ok, err := ix.DeleteIfCollectable(testID, now)
	if err != nil || !ok {
		t.Fatalf("应可回收: ok=%v err=%v", ok, err)
	}
	if tb := tokenBytes(t, ix, "tokAAAAA"); tb != 0 {
		t.Fatalf("回收后 token 桶应归零, got %d", tb)
	}
	if count, bytes, _ := ix.Stats(); count != 0 || bytes != 0 {
		t.Fatalf("回收后全局计数应归零: %d/%d", count, bytes)
	}
}

func TestConcurrentUpsertSameContentCountsOnce(t *testing.T) {
	ix := newTestIndex(t)
	now := time.Now()
	m := sampleMeta(testID, now)
	const n = 8
	var wg sync.WaitGroup
	errs := make([]error, n)
	for i := 0; i < n; i++ {
		wg.Add(1)
		go func(i int) {
			defer wg.Done()
			errs[i] = ix.Upsert(m, m.Size, true, 0, 0, "tokAAAAA")
		}(i)
	}
	wg.Wait()
	for i, err := range errs {
		if err != nil {
			t.Fatalf("并发 Upsert %d 失败: %v", i, err)
		}
	}
	count, bytes, err := ix.Stats()
	if err != nil {
		t.Fatal(err)
	}
	if count != 1 {
		t.Fatalf("同内容并发 Upsert 后 count = %d, want 1", count)
	}
	if bytes != m.Size {
		t.Fatalf("bytes = %d, want %d", bytes, m.Size)
	}
	if tb := tokenBytes(t, ix, "tokAAAAA"); tb != m.Size {
		t.Fatalf("token 桶 = %d, want %d", tb, m.Size)
	}
}

func TestRecomputeStatsRebuildsTokenBuckets(t *testing.T) {
	ix := newTestIndex(t)
	now := time.Now()
	if err := ix.Upsert(sampleMeta(testID, now), 100, true, 0, 0, "tokAAAAA"); err != nil {
		t.Fatal(err)
	}
	if err := ix.Upsert(sampleMeta(testID2, now), 100, true, 0, 0, "tokBBBBB"); err != nil {
		t.Fatal(err)
	}
	// 写坏:tokAAAAA 虚高,并留一个不存在的 tokCCCCC 桶
	if err := ix.DB().Update(func(txn *badger.Txn) error {
		if err := addUint64(txn, statTokKey("tokAAAAA"), 9999); err != nil {
			return err
		}
		return addUint64(txn, statTokKey("tokCCCCC"), 777)
	}); err != nil {
		t.Fatal(err)
	}
	if _, _, _, err := ix.RecomputeStats(); err != nil {
		t.Fatal(err)
	}
	if tb := tokenBytes(t, ix, "tokAAAAA"); tb != 100 {
		t.Fatalf("tokAAAAA 桶 = %d, want 100", tb)
	}
	if tb := tokenBytes(t, ix, "tokBBBBB"); tb != 100 {
		t.Fatalf("tokBBBBB 桶 = %d, want 100", tb)
	}
	if tb := tokenBytes(t, ix, "tokCCCCC"); tb != 0 {
		t.Fatalf("不存在的 token 桶应被清掉, got %d", tb)
	}
}
