package resource

import (
	"math"
	"sync"
	"sync/atomic"
	"time"

	"github.com/dgraph-io/badger/v4"
)

// 资源侧计数:在事件真实发生处自增,供 /metrics 读取。
// 放在包里而不是"由调用方传闭包",是为了保证每个指标都有真实数据源、不出现恒为 0 的假监控。
var (
	dedupHits        atomic.Uint64
	quotaExceeded    atomic.Uint64
	reconcileMissing atomic.Uint64
)

// DedupHits 返回内容去重命中累计次数(每次 Put 命中既有 blob 记一次)。
func DedupHits() uint64 { return dedupHits.Load() }

// QuotaExceeded 返回配额拒绝累计次数。
func QuotaExceeded() uint64 { return quotaExceeded.Load() }

// ReconcileMissing 返回"索引里存在该资源但 blob 读不到"的累计次数。
func ReconcileMissing() uint64 { return reconcileMissing.Load() }

// CountMissingBlob 由读取路径在"索引命中但 blob 不存在"时调用。
func CountMissingBlob() { reconcileMissing.Add(1) }

// Snapshot 是一次资源侧只读快照。
type Snapshot struct {
	Count        int64
	Bytes        int64
	Refs         int64
	RefFailures  int64
	Unreferenced int64
}

// Snapshot 在一次事务里产出全部资源计数:先遍历 ref: 收集"被强引用"的 id 并计边数,
// 再遍历 res: 计条目数与"无强引用"资源数。
//
// 两个迭代器都只取 key(PrefetchValues=false),不拉取 value:Count/Unreferenced 由 key 得出,
// Bytes 取维护中的 stat:bytes 计数器(由 RecomputeStats 周期校正)。这样单次快照的成本
// 是"两遍 key 扫描 + 一次点读",而不是"两遍全键空间扫描 + 逐条读 value"。
func (ix *Index) Snapshot() (Snapshot, error) {
	var s Snapshot
	if ix == nil || ix.db == nil {
		return s, nil
	}
	err := ix.db.View(func(txn *badger.Txn) error {
		opts := badger.DefaultIteratorOptions
		opts.PrefetchValues = false

		withRef := make(map[string]struct{})
		it := txn.NewIterator(opts)
		p := []byte("ref:")
		for it.Seek(p); it.ValidForPrefix(p); it.Next() {
			k := string(it.Item().Key())
			// 键形如 ref:<id>:<tok8>:<msgid>,第 2 个冒号之前是 id
			if i := indexNth(k, ':', 2); i > len("ref:") {
				withRef[k[len("ref:"):i]] = struct{}{}
			}
			s.Refs++
		}
		it.Close()

		resIt := txn.NewIterator(opts)
		defer resIt.Close()
		rp := []byte("res:")
		for resIt.Seek(rp); resIt.ValidForPrefix(rp); resIt.Next() {
			id := string(resIt.Item().Key()[len("res:"):])
			s.Count++
			if _, ok := withRef[id]; !ok {
				s.Unreferenced++
			}
		}
		b, err := readUint64(txn, statBytesKey)
		if err != nil {
			return err
		}
		s.Bytes = int64(b)
		return nil
	})
	if err != nil {
		return Snapshot{}, err
	}
	s.RefFailures = int64(RefFailures())
	return s, nil
}

// RefStats 返回强引用边总数,以及"当前没有任何强引用"的资源数(委托 Snapshot,单一实现)。
func (ix *Index) RefStats() (refs, unreferenced int64, err error) {
	s, err := ix.Snapshot()
	return s.Refs, s.Unreferenced, err
}

// SnapshotCache 是 Snapshot 的 TTL 缓存:同一窗口内多次读取只触发一次底层扫描。
// /metrics 的多个 GaugeFunc 共用同一份缓存,避免一次抓取放大成多次全键空间扫描。
type SnapshotCache struct {
	ix  *Index
	ttl time.Duration
	// now 可注入,便于测试固定时钟。
	now func() time.Time

	mu    sync.Mutex
	at    time.Time
	snap  Snapshot
	valid bool

	reads atomic.Uint64
}

// NewSnapshotCache 构造缓存;ttl <= 0 时取 5s。
func NewSnapshotCache(ix *Index, ttl time.Duration) *SnapshotCache {
	if ttl <= 0 {
		ttl = 5 * time.Second
	}
	return &SnapshotCache{ix: ix, ttl: ttl, now: time.Now}
}

// Get 返回快照:窗口内命中缓存,窗口外重新扫描。
// 扫描失败时沿用上一份快照且不推进时间戳(下次请求会重试);没有历史快照则返回零值。
func (c *SnapshotCache) Get() Snapshot {
	if c == nil || c.ix == nil {
		return Snapshot{}
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	now := c.now()
	if c.valid && now.Sub(c.at) < c.ttl {
		return c.snap
	}
	c.reads.Add(1)
	snap, err := c.ix.Snapshot()
	if err != nil {
		if c.valid {
			return c.snap
		}
		return Snapshot{}
	}
	c.snap, c.at, c.valid = snap, now, true
	return c.snap
}

// Reads 返回底层 Snapshot 的调用次数(测试与诊断用)。
func (c *SnapshotCache) Reads() uint64 { return c.reads.Load() }

// AddMissingBlobs 在反向对账剪除 n 个"索引有而 blob 缺"的条目时累加,
// 与读取路径的 CountMissingBlob 共用同一计数器。
func AddMissingBlobs(n int) {
	if n > 0 {
		reconcileMissing.Add(uint64(n))
	}
}

// indexNth 返回字符串里第 n 个(1 起)分隔符的下标,找不到返回 -1。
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

// LastScanSeconds 返回最近一轮 RunOnce 的实测耗时(秒)。
func (l *Lifecycle) LastScanSeconds() float64 {
	if l == nil {
		return 0
	}
	return math.Float64frombits(l.lastScanSeconds.Load())
}

// LastDriftBytes 返回最近一轮计数校正的绝对漂移字节数。
func (l *Lifecycle) LastDriftBytes() float64 {
	if l == nil {
		return 0
	}
	return math.Float64frombits(l.lastDriftBytes.Load())
}

// LastOrphanCandidates 返回最近一轮对账发现的陈旧孤儿候选数。
func (l *Lifecycle) LastOrphanCandidates() float64 {
	if l == nil {
		return 0
	}
	return float64(l.lastOrphans.Load())
}
