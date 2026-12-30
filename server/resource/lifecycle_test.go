package resource

import (
	"bytes"
	"context"
	"errors"
	"os"
	"path/filepath"
	"sync"
	"testing"
	"time"

	"github.com/dgraph-io/badger/v4"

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
	// 守卫要判的是"陈旧孤儿"的占比,所以必须把 grace 调到极小,
	// 否则刚写入的 blob 不算陈旧、候选数为 0,守卫根本不会被触发。
	lc.orphanGrace = time.Nanosecond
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
	id, _, size, _, err := lc.st.Put(ctx, bytes.NewReader([]byte("only")))
	if err != nil {
		t.Fatal(err)
	}
	now := time.Now()
	if err := ix.Upsert(Meta{ID: id, Size: size, CreatedAt: now.Unix(), GCDeadline: now.Add(time.Hour).Unix()}, size, true, 0, 0, "t"); err != nil {
		t.Fatal(err)
	}
	if _, _, _, _, err := lc.st.Put(ctx, bytes.NewReader([]byte("orphan"))); err != nil {
		t.Fatal(err)
	}
	res, err := lc.ReconcileBlobs(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if res.Deleted != 0 {
		t.Fatalf("dry-run 不得删除: %+v", res)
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

func TestReconcileCleansStaleTempFiles(t *testing.T) {
	root := t.TempDir()
	st := NewLocalStore(root)
	ix, err := OpenIndex(t.TempDir(), badgeropts.Params{})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = ix.Close() })
	lc := NewLifecycle(ix, st, LifecycleConfig{
		GCInterval: time.Hour, ReconcileInterval: 6 * time.Hour, OrphanRatioLimit: 0.05,
	})
	lc.orphanGrace = time.Hour

	tmpDir := filepath.Join(root, "tmp")
	if err := os.MkdirAll(tmpDir, 0o755); err != nil {
		t.Fatal(err)
	}
	stale := filepath.Join(tmpDir, "stale.tmp")
	fresh := filepath.Join(tmpDir, "fresh.tmp")
	for _, p := range []string{stale, fresh} {
		if err := os.WriteFile(p, []byte("x"), 0o644); err != nil {
			t.Fatal(err)
		}
	}
	old := time.Now().Add(-2 * time.Hour)
	if err := os.Chtimes(stale, old, old); err != nil {
		t.Fatal(err)
	}

	res, err := lc.ReconcileBlobs(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	if res.TempRemoved != 1 {
		t.Fatalf("应有 1 个陈旧暂存文件被清理并计入结果: %+v", res)
	}
	if _, err := os.Stat(stale); !os.IsNotExist(err) {
		t.Fatalf("陈旧 tmp 应被清理: stat err = %v", err)
	}
	if _, err := os.Stat(fresh); err != nil {
		t.Fatalf("新鲜 tmp 不得被清理: %v", err)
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

// failingDeleteStore 让 Delete 恒定失败,用于验证"删除失败不得计入回收成功"。
type failingDeleteStore struct {
	Store
	err error
}

func (s failingDeleteStore) Delete(ctx context.Context, id string) error { return s.err }

// failingTempStore 让 CleanTemp 恒定失败,用于验证"暂存清理失败不中止整轮对账"。
type failingTempStore struct {
	*LocalStore
}

func (s failingTempStore) CleanTemp(time.Duration) (int, error) {
	return 0, errors.New("clean temp failed")
}

func TestRunOnceDeleteFailureIsNotCountedAsReclaimed(t *testing.T) {
	ix, err := OpenIndex(t.TempDir(), badgeropts.Params{})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = ix.Close() })
	st := failingDeleteStore{Store: NewMemStore(), err: errors.New("delete failed")}
	lc := NewLifecycle(ix, st, LifecycleConfig{
		GCInterval: time.Hour, ReconcileInterval: 6 * time.Hour, OrphanRatioLimit: 0.05,
	})
	putResource(t, lc, ix, []byte("eee"), time.Now().Add(-time.Minute).Unix())

	if err := lc.RunOnce(context.Background()); err != nil {
		t.Fatal(err)
	}
	deleted, reclaimed, failures, _ := lc.Counters()
	if deleted != 0 || reclaimed != 0 {
		t.Fatalf("删除失败不得计入回收成功: deleted=%d reclaimedBytes=%d", deleted, reclaimed)
	}
	if failures == 0 {
		t.Fatal("删除失败必须计入 failures")
	}
}

func TestReconcileDeletionCountsIntoReclaimedCounters(t *testing.T) {
	lc, ix := newTestLifecycle(t, NewMemStore())
	lc.orphanGrace = time.Nanosecond
	ctx := context.Background()
	now := time.Now()
	for i := 0; i < 100; i++ {
		payload := []byte{byte(i), byte(i >> 8), 0xAB}
		id, _, size, _, err := lc.st.Put(ctx, bytes.NewReader(payload))
		if err != nil {
			t.Fatal(err)
		}
		if err := ix.Upsert(Meta{ID: id, Size: size, CreatedAt: now.Unix(), GCDeadline: now.Add(time.Hour).Unix()}, size, true, 0, 0, "t"); err != nil {
			t.Fatal(err)
		}
	}
	orphanPayload := []byte("orphan-bytes")
	orphanID, _, orphanSize, _, err := lc.st.Put(ctx, bytes.NewReader(orphanPayload))
	if err != nil {
		t.Fatal(err)
	}
	res, err := lc.ReconcileBlobs(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if res.Deleted != 1 {
		t.Fatalf("应删除 1 个孤儿: %+v", res)
	}
	if res.ReclaimedBytes != orphanSize {
		t.Fatalf("ReconcileResult.ReclaimedBytes = %d, want %d", res.ReclaimedBytes, orphanSize)
	}
	deleted, reclaimed, _, _ := lc.Counters()
	if deleted != 1 || reclaimed != uint64(orphanSize) {
		t.Fatalf("对账删除必须计入回收指标: deleted=%d reclaimed=%d want %d", deleted, reclaimed, orphanSize)
	}
	if _, _, err := lc.st.Open(ctx, orphanID); err == nil {
		t.Fatal("孤儿应已删除")
	}
}

func TestReconcileGateUsesRealCountNotStaleStat(t *testing.T) {
	lc, ix := newTestLifecycle(t, NewMemStore())
	lc.orphanGrace = time.Nanosecond
	ctx := context.Background()
	now := time.Now()
	for i := 0; i < 100; i++ {
		payload := []byte{0xF0, byte(i)}
		id, _, size, _, err := lc.st.Put(ctx, bytes.NewReader(payload))
		if err != nil {
			t.Fatal(err)
		}
		if err := ix.Upsert(Meta{ID: id, Size: size, CreatedAt: now.Unix(), GCDeadline: now.Add(time.Hour).Unix()}, size, true, 0, 0, "t"); err != nil {
			t.Fatal(err)
		}
	}
	if _, _, _, _, err := lc.st.Put(ctx, bytes.NewReader([]byte("stale-stat-orphan"))); err != nil {
		t.Fatal(err)
	}
	// 把会漂移的 stat:count 抹成 0:只看计数器的实现会误判"索引为空"从而整轮跳过
	if err := ix.DB().Update(func(txn *badger.Txn) error { return txn.Set(statCountKey, make([]byte, 8)) }); err != nil {
		t.Fatal(err)
	}
	res, err := lc.ReconcileBlobs(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if res.Skipped {
		t.Fatalf("守卫必须看真实条目数,而不是漂移的 stat:count: %+v", res)
	}
	if res.Deleted != 1 {
		t.Fatalf("应删除那 1 个孤儿: %+v", res)
	}
}

func TestReconcileTempCleanFailureDoesNotAbort(t *testing.T) {
	root := t.TempDir()
	st := failingTempStore{LocalStore: NewLocalStore(root)}
	ix, err := OpenIndex(t.TempDir(), badgeropts.Params{})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = ix.Close() })
	lc := NewLifecycle(ix, st, LifecycleConfig{
		GCInterval: time.Hour, ReconcileInterval: 6 * time.Hour, OrphanRatioLimit: 0.05,
	})
	lc.orphanGrace = time.Nanosecond
	ctx := context.Background()
	now := time.Now()
	for i := 0; i < 100; i++ {
		payload := []byte{0x0F, byte(i)}
		id, _, size, _, err := lc.st.Put(ctx, bytes.NewReader(payload))
		if err != nil {
			t.Fatal(err)
		}
		if err := ix.Upsert(Meta{ID: id, Size: size, CreatedAt: now.Unix(), GCDeadline: now.Add(time.Hour).Unix()}, size, true, 0, 0, "t"); err != nil {
			t.Fatal(err)
		}
	}
	if _, _, _, _, err := lc.st.Put(ctx, bytes.NewReader([]byte("temp-fail-orphan"))); err != nil {
		t.Fatal(err)
	}
	res, err := lc.ReconcileBlobs(ctx)
	if err != nil {
		t.Fatalf("暂存清理失败不应让整轮对账报错: %v", err)
	}
	if res.Deleted != 1 {
		t.Fatalf("暂存清理失败后仍应继续 blobs 对账: %+v", res)
	}
	if _, _, failures, _ := lc.Counters(); failures == 0 {
		t.Fatal("暂存清理失败必须计入 failures")
	}
}

func TestReconcileDryRunReachesBranch(t *testing.T) {
	lc, ix := newTestLifecycle(t, NewMemStore())
	lc.cfg.DryRun = true
	lc.orphanGrace = time.Nanosecond
	ctx := context.Background()
	now := time.Now()
	for i := 0; i < 100; i++ {
		payload := []byte{0x11, byte(i)}
		id, _, size, _, err := lc.st.Put(ctx, bytes.NewReader(payload))
		if err != nil {
			t.Fatal(err)
		}
		if err := ix.Upsert(Meta{ID: id, Size: size, CreatedAt: now.Unix(), GCDeadline: now.Add(time.Hour).Unix()}, size, true, 0, 0, "t"); err != nil {
			t.Fatal(err)
		}
	}
	orphanID, _, _, _, err := lc.st.Put(ctx, bytes.NewReader([]byte("dry-run-orphan")))
	if err != nil {
		t.Fatal(err)
	}
	res, err := lc.ReconcileBlobs(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if res.OrphanCandidates != 1 {
		t.Fatalf("必须真的走到孤儿扫描阶段(而不是被守卫短路): %+v", res)
	}
	if res.Deleted != 0 {
		t.Fatalf("dry-run 不得删除: %+v", res)
	}
	if !res.Skipped || !res.DryRun {
		t.Fatalf("dry-run 抑制删除必须置 Skipped+DryRun: %+v", res)
	}
	if _, _, err := lc.st.Open(ctx, orphanID); err != nil {
		t.Fatalf("dry-run 下孤儿 blob 必须仍在: %v", err)
	}
}

func TestLifecycleStartIsIdempotent(t *testing.T) {
	lc, _ := newTestLifecycle(t, NewMemStore())
	lc.Start()
	lc.Start()
	if n := lc.startCount.Load(); n != 1 {
		t.Fatalf("重复 Start 不得起第二个 worker, startCount = %d", n)
	}
	lc.Close()
	if n := lc.startCount.Load(); n != 1 {
		t.Fatalf("Close 后 startCount = %d", n)
	}
}

// TestLifecycleConcurrentCloseNoPanic 并发重复 Close 不得因重复 close(stop) panic。
func TestLifecycleConcurrentCloseNoPanic(t *testing.T) {
	lc, _ := newTestLifecycle(t, NewMemStore())
	lc.Start()

	const n = 32
	start := make(chan struct{})
	var wg sync.WaitGroup
	for i := 0; i < n; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			defer func() {
				if r := recover(); r != nil {
					t.Errorf("并发 Close panic: %v", r)
				}
			}()
			<-start
			lc.Close()
		}()
	}
	close(start)
	wg.Wait()
	// 结束后再调用一次仍应幂等安全
	lc.Close()
}

// TestRunRoundRunsValueLogGCBestEffort 每轮 GC 结束后触发 index ValueLog GC；
// ErrNoRewrite 属正常情况，不得计入 failures。
func TestRunRoundRunsValueLogGCBestEffort(t *testing.T) {
	lc, _ := newTestLifecycle(t, NewMemStore())
	round := 0
	lc.runRound(&round, 1)
	if _, _, failures, scans := lc.Counters(); failures != 0 || scans != 1 {
		t.Fatalf("本轮计数异常: failures=%d scans=%d (want 0/1)", failures, scans)
	}
}

func TestLifecycleNilSafety(t *testing.T) {
	var nilLC *Lifecycle
	nilLC.Notify()
	if d, r, f, s := nilLC.Counters(); d|r|f|s != 0 {
		t.Fatal("nil Counters 应返回全零")
	}
	nilLC.Close()
}

// --- 反向对账:索引有而 blob 缺(spec §8.5) ---

func TestRunOncePrunesIndexEntriesWithoutBlob(t *testing.T) {
	lc, ix := newTestLifecycle(t, NewMemStore())
	ctx := context.Background()
	// 先造 100 个健康资源:缺失占比必须低于守卫阈值(1/101 < 5%),否则守卫只报告不删
	for i := 0; i < 100; i++ {
		putResource(t, lc, ix, []byte{byte(i), byte(i >> 8), 11}, ProtectedDeadline(time.Now()))
	}
	ghost := putResource(t, lc, ix, []byte("ghost-payload"), ProtectedDeadline(time.Now()))
	ghostMeta, err := ix.Get(ghost)
	if err != nil {
		t.Fatal(err)
	}
	// 受保护条目(GC 不会碰它),但 blob 已从盘上消失 → 只有反向对账能收敛
	if err := lc.st.Delete(ctx, ghost); err != nil {
		t.Fatal(err)
	}
	_, bytesBefore, _ := ix.Stats()
	beforeMissing := ReconcileMissing()

	if err := lc.RunOnce(ctx); err != nil {
		t.Fatal(err)
	}

	if _, err := ix.Get(ghost); !errors.Is(err, ErrResourceNotFound) {
		t.Fatalf("索引有而 blob 缺的条目应被剪除, got %v", err)
	}
	wantBytes := bytesBefore - ghostMeta.Size
	if c, b, _ := ix.Stats(); c != 100 || b != wantBytes {
		t.Fatalf("剪除后 stat = %d/%d, want 100/%d", c, b, wantBytes)
	}
	var tokBucket uint64
	if err := ix.DB().View(func(txn *badger.Txn) error {
		v, err := readUint64(txn, statTokKey("tok8xxxx"))
		tokBucket = v
		return err
	}); err != nil {
		t.Fatal(err)
	}
	if tokBucket != uint64(wantBytes) {
		t.Fatalf("per-token 桶 = %d, want %d", tokBucket, wantBytes)
	}
	if got := ReconcileMissing() - beforeMissing; got != 1 {
		t.Fatalf("ReconcileMissing 增量 = %d, want 1", got)
	}
	// ReconcileResult 必须回填同一轮的反向对账计数
	res, err := lc.ReconcileBlobs(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if res.MissingCandidates != 1 || res.MissingPruned != 1 {
		t.Fatalf("ReconcileResult 反向对账计数 = %+v", res)
	}
}

func TestPruneMissingBlobsDecrementsCounters(t *testing.T) {
	ix := newTestIndex(t)
	now := time.Now()
	m := sampleMeta(testID, now)
	if err := ix.Upsert(m, m.Size, true, 0, 0, "tokAAAAA"); err != nil {
		t.Fatal(err)
	}
	// 直接调底层:证明删除路径自身递减了全局/per-token 计数(不经 RecomputeStats 兜底)
	n, bytes, err := ix.PruneMissingBlobs(now, func(string) bool { return false })
	if err != nil {
		t.Fatal(err)
	}
	if n != 1 || bytes != m.Size {
		t.Fatalf("prune = %d/%d, want 1/%d", n, bytes, m.Size)
	}
	if _, err := ix.Get(testID); !errors.Is(err, ErrResourceNotFound) {
		t.Fatalf("条目应被删除, got %v", err)
	}
	if c, b, _ := ix.Stats(); c != 0 || b != 0 {
		t.Fatalf("stat 应归零: %d/%d", c, b)
	}
	var tok uint64
	if err := ix.DB().View(func(txn *badger.Txn) error {
		v, err := readUint64(txn, statTokKey("tokAAAAA"))
		tok = v
		return err
	}); err != nil {
		t.Fatal(err)
	}
	if tok != 0 {
		t.Fatalf("per-token 桶 = %d, want 0", tok)
	}
	// 只读统计不删除
	if err := ix.Upsert(sampleMeta(testID2, now), 100, true, 0, 0, "tokAAAAA"); err != nil {
		t.Fatal(err)
	}
	cand, cbytes, err := ix.CountMissingBlobs(now, func(string) bool { return false })
	if err != nil {
		t.Fatal(err)
	}
	if cand != 1 || cbytes != 100 {
		t.Fatalf("CountMissingBlobs = %d/%d, want 1/100", cand, cbytes)
	}
	if _, err := ix.Get(testID2); err != nil {
		t.Fatalf("只读统计不得删除条目: %v", err)
	}
}

func TestRunOnceMissingGuardRefusesMassPrune(t *testing.T) {
	lc, ix := newTestLifecycle(t, NewMemStore())
	ctx := context.Background()
	// 10 个条目、缺 2 个:2 > 0.05*10 → 守卫只报告不删除
	var ghosts []string
	for i := 0; i < 10; i++ {
		id := putResource(t, lc, ix, []byte{byte(i), byte(i >> 8), 7}, ProtectedDeadline(time.Now()))
		if i < 2 {
			ghosts = append(ghosts, id)
		}
	}
	for _, id := range ghosts {
		if err := lc.st.Delete(ctx, id); err != nil {
			t.Fatal(err)
		}
	}
	if err := lc.RunOnce(ctx); err != nil {
		t.Fatal(err)
	}
	for _, id := range ghosts {
		if _, err := ix.Get(id); err != nil {
			t.Fatalf("守卫触发时条目不得被删(%s): %v", id, err)
		}
	}
	if c, _, _ := ix.Stats(); c != 10 {
		t.Fatalf("守卫触发时 stat:count 应保持 10, got %d", c)
	}
}

func TestRunOnceMissingDryRunKeepsEntries(t *testing.T) {
	lc, ix := newTestLifecycle(t, NewMemStore())
	lc.cfg.DryRun = true
	ctx := context.Background()
	id := putResource(t, lc, ix, []byte("dry-run-ghost"), ProtectedDeadline(time.Now()))
	if err := lc.st.Delete(ctx, id); err != nil {
		t.Fatal(err)
	}
	if err := lc.RunOnce(ctx); err != nil {
		t.Fatal(err)
	}
	if _, err := ix.Get(id); err != nil {
		t.Fatalf("DryRun 下条目应保留: %v", err)
	}
}

func TestRunOnceMissingNoopWhenBlobPresent(t *testing.T) {
	lc, ix := newTestLifecycle(t, NewMemStore())
	ctx := context.Background()
	id := putResource(t, lc, ix, []byte("healthy-resource"), ProtectedDeadline(time.Now()))
	before := ReconcileMissing()
	if err := lc.RunOnce(ctx); err != nil {
		t.Fatal(err)
	}
	if _, err := ix.Get(id); err != nil {
		t.Fatalf("正常资源不得被误伤: %v", err)
	}
	if got := ReconcileMissing() - before; got != 0 {
		t.Fatalf("无缺失时计数器不应增加, got %d", got)
	}
}

// flakyOpenStore 让指定 id 的 Open 返回**非** ErrBlobNotFound 的普通错误,
// 用于模拟 EIO/EACCES/EMFILE 这类局部 I/O 抖动。
type flakyOpenStore struct {
	Store
	failID string
	err    error
}

func (s flakyOpenStore) Open(ctx context.Context, id string) (ReadSeekCloser, BlobInfo, error) {
	if id == s.failID {
		return nil, BlobInfo{}, s.err
	}
	return s.Store.Open(ctx, id)
}

func readTokenBucket(t *testing.T, ix *Index, tok8 string) uint64 {
	t.Helper()
	var v uint64
	if err := ix.DB().View(func(txn *badger.Txn) error {
		got, err := readUint64(txn, statTokKey(tok8))
		v = got
		return err
	}); err != nil {
		t.Fatal(err)
	}
	return v
}

// TestRunOnceMissingTreatsReadErrorAsPresent 钉住口径:只有 ErrBlobNotFound 才算"缺失",
// 其它读取错误一律视为"存在"。否则一次局部 I/O 抖动就会剪掉合法条目 ——
// 该资源的签名 URL 立刻 404、引用边被删,blob 还会变成未索引孤儿被后续轮次真删。
//
// 场景特意做成 100 个健康资源 + 1 个"读不动"的资源,让缺失占比(1/101)低于守卫阈值,
// 这样用例真的会走到剪除分支:若把口径写成"任何错误都算缺失",本条即失败。
func TestRunOnceMissingTreatsReadErrorAsPresent(t *testing.T) {
	inner := NewMemStore()
	lc, ix := newTestLifecycle(t, inner)
	future := time.Now().Add(time.Hour).Unix()
	for i := 0; i < 100; i++ {
		putResource(t, lc, ix, []byte{byte(i), byte(i >> 8)}, future)
	}
	flakyID := putResource(t, lc, ix, []byte("io-flake"), future)
	lc.st = flakyOpenStore{Store: inner, failID: flakyID, err: errors.New("input/output error")}

	beforeCount, beforeBytes, err := ix.Stats()
	if err != nil {
		t.Fatal(err)
	}
	beforeTok := readTokenBucket(t, ix, "tok8xxxx")
	beforeMissing := ReconcileMissing()

	if err := lc.RunOnce(context.Background()); err != nil {
		t.Fatal(err)
	}

	if _, err := ix.Get(flakyID); err != nil {
		t.Fatalf("Open 返回非 ErrBlobNotFound 时必须保留条目, got %v", err)
	}
	count, bytes, _ := ix.Stats()
	if count != beforeCount || bytes != beforeBytes {
		t.Fatalf("stat 不得改动: got %d/%d, want %d/%d", count, bytes, beforeCount, beforeBytes)
	}
	if afterTok := readTokenBucket(t, ix, "tok8xxxx"); afterTok != beforeTok {
		t.Fatalf("per-token 桶不得改动: got %d, want %d", afterTok, beforeTok)
	}
	if got := ReconcileMissing() - beforeMissing; got != 0 {
		t.Fatalf("不得计入缺失剪除计数, got %d", got)
	}
}
