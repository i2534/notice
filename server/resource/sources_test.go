package resource

import (
	"bytes"
	"context"
	"testing"
	"time"

	"github.com/dgraph-io/badger/v4"
)

func TestRefStatsCountsRefsAndUnreferenced(t *testing.T) {
	ix := newTestIndex(t)
	now := time.Now()
	for _, id := range []string{testID, testID2} {
		if err := ix.Upsert(sampleMeta(id, now), 100, true, 0, 0, "tok8xxxx"); err != nil {
			t.Fatal(err)
		}
	}
	refs, unreferenced, err := ix.RefStats()
	if err != nil {
		t.Fatal(err)
	}
	if refs != 0 || unreferenced != 2 {
		t.Fatalf("初始 refs=%d unreferenced=%d, want 0/2", refs, unreferenced)
	}
	if err := ix.BindRef("tok8xxxx", 1, testID); err != nil {
		t.Fatal(err)
	}
	refs, unreferenced, err = ix.RefStats()
	if err != nil {
		t.Fatal(err)
	}
	if refs != 1 || unreferenced != 1 {
		t.Fatalf("登记后 refs=%d unreferenced=%d, want 1/1", refs, unreferenced)
	}
}

func TestDedupHitCounterIncrements(t *testing.T) {
	s := NewMemStore()
	ctx := context.Background()
	before := DedupHits()
	if _, _, _, _, err := s.Put(ctx, bytes.NewReader([]byte("dup-payload-x"))); err != nil {
		t.Fatal(err)
	}
	if _, _, _, dedup, err := s.Put(ctx, bytes.NewReader([]byte("dup-payload-x"))); err != nil || !dedup {
		t.Fatalf("第二次上传应 dedup: dedup=%v err=%v", dedup, err)
	}
	if got := DedupHits() - before; got != 1 {
		t.Fatalf("DedupHits 增量 = %d, want 1", got)
	}
}

func TestQuotaExceededCounterIncrements(t *testing.T) {
	ix := newTestIndex(t)
	now := time.Now()
	before := QuotaExceeded()
	if err := ix.Upsert(sampleMeta(testID, now), 100, true, 50, 0, "t"); err == nil {
		t.Fatal("超配额应返回错误")
	}
	if got := QuotaExceeded() - before; got != 1 {
		t.Fatalf("QuotaExceeded 增量 = %d, want 1", got)
	}
}

func TestMissingBlobCounterIncrements(t *testing.T) {
	before := ReconcileMissing()
	CountMissingBlob()
	if got := ReconcileMissing() - before; got != 1 {
		t.Fatalf("ReconcileMissing 增量 = %d, want 1", got)
	}
}

func TestLifecycleRecordsScanSecondsAndDrift(t *testing.T) {
	lc, ix := newTestLifecycle(t, NewMemStore())
	ctx := context.Background()
	now := time.Now()
	putResource(t, lc, ix, []byte("drift-payload"), now.Add(time.Hour).Unix())
	// 制造计数漂移:把 stat:bytes 清零,RunOnce 的 RecomputeStats 会算出非零 drift
	if err := ix.DB().Update(func(txn *badger.Txn) error {
		return txn.Set(statBytesKey, make([]byte, 8))
	}); err != nil {
		t.Fatal(err)
	}
	if err := lc.RunOnce(ctx); err != nil {
		t.Fatal(err)
	}
	if lc.LastScanSeconds() <= 0 {
		t.Fatalf("LastScanSeconds = %v, want > 0", lc.LastScanSeconds())
	}
	if lc.LastDriftBytes() <= 0 {
		t.Fatalf("LastDriftBytes = %v, want > 0", lc.LastDriftBytes())
	}
}

func TestLifecycleRecordsOrphanCandidates(t *testing.T) {
	lc, ix := newTestLifecycle(t, NewMemStore())
	lc.orphanGrace = time.Nanosecond
	ctx := context.Background()
	now := time.Now()
	// 100 个已索引资源,使孤儿占比 1/101 低于守卫阈值
	for i := 0; i < 100; i++ {
		id, _, size, _, err := lc.st.Put(ctx, bytes.NewReader([]byte{byte(i), byte(i >> 8)}))
		if err != nil {
			t.Fatal(err)
		}
		if err := ix.Upsert(Meta{ID: id, Size: size, CreatedAt: now.Unix(), GCDeadline: now.Add(time.Hour).Unix()}, size, true, 0, 0, "t"); err != nil {
			t.Fatal(err)
		}
	}
	if _, _, _, _, err := lc.st.Put(ctx, bytes.NewReader([]byte("orphan-solo"))); err != nil {
		t.Fatal(err)
	}
	if _, err := lc.ReconcileBlobs(ctx); err != nil {
		t.Fatal(err)
	}
	if got := lc.LastOrphanCandidates(); got != 1 {
		t.Fatalf("LastOrphanCandidates = %v, want 1", got)
	}
}

func TestSnapshotProducesAllCounts(t *testing.T) {
	ix := newTestIndex(t)
	now := time.Now()
	for _, id := range []string{testID, testID2} {
		if err := ix.Upsert(sampleMeta(id, now), 100, true, 0, 0, "tok8xxxx"); err != nil {
			t.Fatal(err)
		}
	}
	if err := ix.BindRef("tok8xxxx", 1, testID); err != nil {
		t.Fatal(err)
	}
	s, err := ix.Snapshot()
	if err != nil {
		t.Fatal(err)
	}
	if s.Count != 2 || s.Bytes != 200 || s.Refs != 1 || s.Unreferenced != 1 {
		t.Fatalf("snapshot = %+v, want count=2 bytes=200 refs=1 unreferenced=1", s)
	}
	if s.RefFailures != int64(RefFailures()) {
		t.Fatalf("RefFailures = %d, want %d", s.RefFailures, RefFailures())
	}
	// RefStats 必须与 Snapshot 同源(委托)
	refs, unref, err := ix.RefStats()
	if err != nil {
		t.Fatal(err)
	}
	if refs != s.Refs || unref != s.Unreferenced {
		t.Fatalf("RefStats = %d/%d, want %d/%d", refs, unref, s.Refs, s.Unreferenced)
	}
}

func TestSnapshotCacheServesOneScanPerTTLWindow(t *testing.T) {
	ix := newTestIndex(t)
	if err := ix.Upsert(sampleMeta(testID, time.Now()), 7, true, 0, 0, "t"); err != nil {
		t.Fatal(err)
	}
	c := NewSnapshotCache(ix, 5*time.Second)
	frozen := time.Now()
	c.now = func() time.Time { return frozen }

	for i := 0; i < 5; i++ {
		if got := c.Get(); got.Count != 1 || got.Bytes != 7 {
			t.Fatalf("第 %d 次取快照 = %+v", i, got)
		}
	}
	if got := c.Reads(); got != 1 {
		t.Fatalf("同一 TTL 窗口内 5 次取快照应只触发 1 次底层扫描, got %d", got)
	}

	// 窗口外再取一次 → 第二次扫描
	c.now = func() time.Time { return frozen.Add(6 * time.Second) }
	_ = c.Get()
	if got := c.Reads(); got != 2 {
		t.Fatalf("TTL 过期后应重新扫描, got %d", got)
	}
}

func TestSnapshotCacheNilIndexReturnsZero(t *testing.T) {
	c := NewSnapshotCache(nil, time.Second)
	if got := c.Get(); got != (Snapshot{}) {
		t.Fatalf("nil index 应返回零值, got %+v", got)
	}
	if c.Reads() != 0 {
		t.Fatalf("nil index 不应触发扫描, got %d", c.Reads())
	}
}
