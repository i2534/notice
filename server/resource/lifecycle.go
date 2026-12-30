package resource

import (
	"context"
	"errors"
	"math"
	"sync"
	"sync/atomic"
	"time"

	"github.com/dgraph-io/badger/v4"

	"notice-server/logger"
)

// TempCleaner 由需要清理暂存目录的后端实现(LocalStore)。
type TempCleaner interface {
	CleanTemp(olderThan time.Duration) (int, error)
}

// LifecycleConfig 是 GC 与对账参数。
//
// 这里**不**承载"无引用资源的兜底租约"与"归档弱引用宽限期":前者由写入时的
// Meta.GCDeadline 决定,后者由 Index.PromoteToWeak 决定,重复配置只会造成两个真相。
type LifecycleConfig struct {
	GCInterval        time.Duration
	ReconcileInterval time.Duration
	OrphanRatioLimit  float64
	DryRun            bool
}

// ReconcileResult 是对账结果。
type ReconcileResult struct {
	OrphanCandidates int
	OrphanBytes      int64
	// TempRemoved 是本次清掉的陈旧暂存文件数。
	TempRemoved int
	// Deleted / ReclaimedBytes 是本次真正回收成功的孤儿数量与字节数。
	Deleted        int
	ReclaimedBytes int64
	// Skipped 表示本轮没有执行删除:要么被比例守卫拦下,要么是 DryRun 预演。
	Skipped bool
	// DryRun 用来区分抑制原因:true = 预演抑制,false(skipped 时)= 守卫拒绝。
	DryRun bool

	// MissingCandidates / MissingPruned 是"索引有而 blob 缺"反向对账的候选数与已剪除数。
	// 反向对账在 RunOnce 的 GC 段之后执行,而 runRound 的顺序是 RunOnce → ReconcileBlobs,
	// 因此这里回填的就是同一轮的计数。
	MissingCandidates int
	MissingPruned     int
}

// Lifecycle 负责到期回收、对账与计数校正:单 worker、单飞、Close 可收敛。
type Lifecycle struct {
	ix  *Index
	st  Store
	cfg LifecycleConfig

	// orphanGrace 是判定"陈旧孤儿"与"可清理暂存"的年龄阈值,默认 1h,测试可改小。
	orphanGrace time.Duration

	trigger   chan struct{}
	stop      chan struct{}
	wg        sync.WaitGroup
	running   atomic.Bool
	startOnce sync.Once
	closeOnce sync.Once
	// startCount 仅供测试断言"重复 Start 不会起第二个 worker"。
	startCount atomic.Int32

	// onBeforeDelete 是测试注入点:模拟"扫描之后才出现的新强引用"。
	onBeforeDelete func(id string)

	deleted        atomic.Uint64
	reclaimedBytes atomic.Uint64
	failures       atomic.Uint64
	scans          atomic.Uint64

	// 以下三项是「最近一轮」的实测值(math.Float64bits 打包),供 /metrics 的 GaugeFunc 读取。
	lastScanSeconds atomic.Uint64
	lastDriftBytes  atomic.Uint64
	lastOrphans     atomic.Uint64

	// lastMissing* 是最近一轮反向对账(索引有而 blob 缺)的候选数与已剪除数。
	lastMissingCandidates atomic.Uint64
	lastMissingPruned     atomic.Uint64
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

// Start 启动单 worker;重复调用是幂等的,不会起第二个 worker。
func (l *Lifecycle) Start() {
	if l == nil {
		return
	}
	l.startOnce.Do(func() {
		l.startCount.Add(1)
		l.wg.Add(1)
		go l.loop()
	})
}

// Close 停止 worker 并等待退出;可重复调用,nil 安全。
func (l *Lifecycle) Close() {
	if l == nil {
		return
	}
	// sync.Once 保证并发/重复 Close 只关闭一次 stop，避免 close of closed channel panic。
	l.closeOnce.Do(func() {
		close(l.stop)
		l.wg.Wait()
	})
}

// Notify 非阻塞请求一轮扫描;nil 安全。
func (l *Lifecycle) Notify() {
	if l == nil {
		return
	}
	select {
	case l.trigger <- struct{}{}:
	default:
	}
}

// Counters 暴露给指标;nil 安全。
func (l *Lifecycle) Counters() (deleted, reclaimedBytes, failures, scans uint64) {
	if l == nil {
		return 0, 0, 0, 0
	}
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
	l.runValueLogGC()
}

// runValueLogGC 每轮 GC 结束后对索引库的 BadgerDB 尽力回收一次 value log 空间；
// ErrNoRewrite 属正常情况，不记为失败。
func (l *Lifecycle) runValueLogGC() {
	if l == nil || l.ix == nil || l.ix.DB() == nil {
		return
	}
	if err := l.ix.DB().RunValueLogGC(0.5); err != nil && !errors.Is(err, badger.ErrNoRewrite) {
		logger.Debug("资源索引 value log GC 未回收空间", "error", err)
	}
}

// RunOnce 执行一轮"到期回收 + 计数校正"。判定与删除在同一事务内复核。
func (l *Lifecycle) RunOnce(ctx context.Context) error {
	start := time.Now()
	defer func() {
		l.lastScanSeconds.Store(math.Float64bits(time.Since(start).Seconds()))
	}()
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
		// 这里多读一次元数据只为拿 Size 记账。若将来 DeleteIfCollectable 能
		// 回传被删条目的 size,可以省掉这次读;当前保持"先删后记账"的简单顺序。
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
			// 删除失败=资源仍在盘上,绝不能计入"已回收"
			l.failures.Add(1)
			continue
		}
		l.deleted.Add(1)
		if m.Size > 0 {
			l.reclaimedBytes.Add(uint64(m.Size))
		}
	}
	// 反向对账:索引有而 blob 缺 → 剪除条目并修正计数(守卫与孤儿删除同款)。
	l.pruneMissingBlobs(ctx, now)

	_, _, drift, err := l.ix.RecomputeStats()
	if err == nil {
		l.lastDriftBytes.Store(math.Float64bits(float64(drift)))
	}
	return err
}

// pruneMissingBlobs 反向对账:索引有而 blob 缺的条目会被剪除,避免配额被幽灵条目永久占用。
// 守卫与孤儿删除一致:索引条目为 0 或缺失占比超阈值 → 只报告不删除;DryRun → 不删除。
func (l *Lifecycle) pruneMissingBlobs(ctx context.Context, now time.Time) (candidates, pruned int) {
	if l == nil || l.ix == nil || l.st == nil {
		return 0, 0
	}
	exists := func(id string) bool {
		rc, _, err := l.st.Open(ctx, id)
		if err != nil {
			// 只有"确实不存在"才算缺失(ErrBlobNotFound)。EACCES/EIO/ENOTDIR/EMFILE
			// 这类局部读取错误一律视为**存在**:
			// 把"读不动"当缺失会剪掉合法条目 —— 该资源的签名 URL 立刻 404、引用边被删,
			// 而条目消失后 blob 又变成"未索引孤儿",后续轮次还可能被真删。
			// 守卫只在"大面积失败"时兜底,1~5% 的局部抖动会静默通过,所以这里必须偏保守。
			return !errors.Is(err, ErrBlobNotFound)
		}
		_ = rc.Close()
		return true
	}
	total, err := l.countResources()
	if err != nil {
		l.failures.Add(1)
		return 0, 0
	}
	if total == 0 {
		l.lastMissingCandidates.Store(0)
		l.lastMissingPruned.Store(0)
		return 0, 0
	}
	cand, _, err := l.ix.CountMissingBlobs(now, exists)
	if err != nil {
		l.failures.Add(1)
		return 0, 0
	}
	l.lastMissingCandidates.Store(uint64(cand))
	if cand == 0 {
		l.lastMissingPruned.Store(0)
		return 0, 0
	}
	// 守卫:缺失占比超阈值 → 只报告不删除(索引/目录指错时不能全量删)
	if float64(cand) > l.cfg.OrphanRatioLimit*float64(total) {
		l.lastMissingPruned.Store(0)
		return cand, 0
	}
	if l.cfg.DryRun {
		l.lastMissingPruned.Store(0)
		return cand, 0
	}
	n, _, err := l.ix.PruneMissingBlobs(now, exists)
	if err != nil {
		l.failures.Add(1)
		return cand, 0
	}
	l.lastMissingPruned.Store(uint64(n))
	AddMissingBlobs(n)
	return cand, n
}

// ReconcileBlobs 清理陈旧暂存文件,并回收未索引的陈旧 blob(带守卫)。
func (l *Lifecycle) ReconcileBlobs(ctx context.Context) (ReconcileResult, error) {
	var res ReconcileResult
	// 反向对账(索引有而 blob 缺)在 RunOnce 中执行,这里是同一轮的计数回填。
	res.MissingCandidates = int(l.lastMissingCandidates.Load())
	res.MissingPruned = int(l.lastMissingPruned.Load())

	// 暂存清理失败不中止整轮:只记账,继续 blobs 对账。
	if tc, ok := l.st.(TempCleaner); ok {
		removed, err := tc.CleanTemp(l.orphanGrace)
		if err != nil {
			l.failures.Add(1)
		} else {
			res.TempRemoved = removed
		}
	}

	// 守卫要的是"索引里真实有多少条":stat:count 会漂移,不能拿它当真相。
	indexedCount, err := l.countResources()
	if err != nil {
		return res, err
	}

	type orphan struct {
		id   string
		size int64
	}
	cutoff := time.Now().Add(-l.orphanGrace)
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
	l.lastOrphans.Store(uint64(res.OrphanCandidates))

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
		// 预演抑制:同样置 Skipped,再用 DryRun 与"守卫拒绝"区分开
		res.Skipped = true
		res.DryRun = true
		return res, nil
	}
	for _, o := range orphans {
		if err := l.st.Delete(ctx, o.id); err != nil {
			l.failures.Add(1)
			continue
		}
		res.Deleted++
		res.ReclaimedBytes += o.size
		l.deleted.Add(1)
		if o.size > 0 {
			l.reclaimedBytes.Add(uint64(o.size))
		}
	}
	return res, nil
}

// countResources 用只读前缀扫描取真实条目数,不信任会漂移的 stat:count。
func (l *Lifecycle) countResources() (int64, error) {
	if l == nil || l.ix == nil {
		return 0, nil
	}
	var n int64
	err := l.ix.DB().View(func(txn *badger.Txn) error {
		opts := badger.DefaultIteratorOptions
		opts.PrefetchValues = false
		it := txn.NewIterator(opts)
		defer it.Close()
		p := []byte("res:")
		for it.Seek(p); it.ValidForPrefix(p); it.Next() {
			n++
		}
		return nil
	})
	return n, err
}
