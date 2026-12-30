package resource

import (
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"time"

	"github.com/dgraph-io/badger/v4"

	"notice-server/badgeropts"
)

var (
	// ErrResourceNotFound 索引里没有该资源。
	ErrResourceNotFound = errors.New("资源索引中不存在")
	// ErrQuotaExceeded 配额不足。
	ErrQuotaExceeded = errors.New("资源配额已满")
)

// protectedYears 是"受强引用保护"哨兵的时间跨度。
const protectedYears = 100

// retryBackoff 是 ErrConflict 的重试退避(共 len+1 次尝试)。
//
// 同一份内容被 N 个客户端并发上传时,N 个事务会争抢同一批键(res:<id>、stat:bytes、
// stat:count、stat:tok),每轮只有一个能提交;尝试次数太少会让其余请求直接失败 500。
var retryBackoff = []time.Duration{
	10 * time.Millisecond, 20 * time.Millisecond, 40 * time.Millisecond, 80 * time.Millisecond,
	160 * time.Millisecond, 200 * time.Millisecond, 200 * time.Millisecond,
}

// Meta 是资源元数据。
type Meta struct {
	ID     string `json:"id"`
	SHA256 string `json:"sha256"`
	Size   int64  `json:"size"`
	MIME   string `json:"mime"`
	Ext    string `json:"ext"`
	Kind   string `json:"kind"`
	// OwnerTok8 是该资源计入 stat:tok:<tok8>:bytes 的桶;回收时按它递减,否则 per-token 配额只增不减。
	OwnerTok8       string `json:"owner_tok8"`
	CreatedAt       int64  `json:"created_at"`
	LastAccessAt    int64  `json:"last_access_at"`
	AccessExpiresAt int64  `json:"access_expires_at"`
	GCDeadline      int64  `json:"gc_deadline"`
}

// ProtectedDeadline 返回受强引用保护的哨兵期限。
func ProtectedDeadline(now time.Time) int64 {
	return now.AddDate(protectedYears, 0, 0).Unix()
}

// Index 是独立的 Badger 索引。
type Index struct {
	db *badger.DB
}

// resourceValueThreshold 是索引库的 ValueThreshold。
//
// 索引里的值都是 ~250B 的 JSON;而 badgeropts 的小内存档(memtable 4MB)会把
// MaxBatchSize 压到约 0.6MB,低于 Badger 默认 ValueThreshold(1MB),导致
// badger.Open 直接报 "Valuethreshold greater than max batch size"。显式调小
// 阈值既满足该不变式,也让小值内联(读放大更小)。
const resourceValueThreshold = 64 << 10

// OpenIndex 打开索引库。
func OpenIndex(dir string, bp badgeropts.Params) (*Index, error) {
	opts := badgeropts.Options(dir, bp).WithValueThreshold(resourceValueThreshold)
	db, err := badger.Open(opts)
	if err != nil {
		return nil, err
	}
	return &Index{db: db}, nil
}

// Close 关闭索引库。
func (ix *Index) Close() error {
	if ix == nil || ix.db == nil {
		return nil
	}
	return ix.db.Close()
}

// DB 暴露底层句柄,仅供同包测试构造漂移场景。
func (ix *Index) DB() *badger.DB { return ix.db }

// updateWithRetry 是索引唯一的写入口:ErrConflict 退避重试。
func (ix *Index) updateWithRetry(fn func(txn *badger.Txn) error) error {
	var err error
	for attempt := 0; attempt <= len(retryBackoff); attempt++ {
		if attempt > 0 {
			time.Sleep(retryBackoff[attempt-1])
		}
		err = ix.db.Update(fn)
		if err == nil {
			return nil
		}
		if !errors.Is(err, badger.ErrConflict) {
			return err
		}
	}
	return err
}

func resKey(id string) []byte { return []byte("res:" + id) }

func refKey(id, tok8 string, msgID uint64) []byte {
	return []byte(fmt.Sprintf("ref:%s:%s:%d", id, tok8, msgID))
}

func weakKey(id, tok8 string, msgID uint64) []byte {
	return []byte(fmt.Sprintf("weak:%s:%s:%d", id, tok8, msgID))
}

func refPrefix(id string) []byte { return []byte("ref:" + id + ":") }

var (
	statBytesKey = []byte("stat:bytes")
	statCountKey = []byte("stat:count")
)

func statTokKey(tok8 string) []byte { return []byte("stat:tok:" + tok8 + ":bytes") }

func readUint64(txn *badger.Txn, key []byte) (uint64, error) {
	item, err := txn.Get(key)
	if errors.Is(err, badger.ErrKeyNotFound) {
		return 0, nil
	}
	if err != nil {
		return 0, err
	}
	var out uint64
	err = item.Value(func(v []byte) error {
		if len(v) != 8 {
			return errors.New("计数键值长度不是 8")
		}
		out = binary.BigEndian.Uint64(v)
		return nil
	})
	return out, err
}

func addUint64(txn *badger.Txn, key []byte, delta int64) error {
	cur, err := readUint64(txn, key)
	if err != nil {
		return err
	}
	next := int64(cur) + delta
	if next < 0 {
		next = 0
	}
	var buf [8]byte
	binary.BigEndian.PutUint64(buf[:], uint64(next))
	return txn.Set(key, buf[:])
}

func readMeta(txn *badger.Txn, id string) (Meta, error) {
	var m Meta
	item, err := txn.Get(resKey(id))
	if errors.Is(err, badger.ErrKeyNotFound) {
		return Meta{}, ErrResourceNotFound
	}
	if err != nil {
		return Meta{}, err
	}
	err = item.Value(func(v []byte) error { return json.Unmarshal(v, &m) })
	return m, err
}

func writeMeta(txn *badger.Txn, m Meta) error {
	buf, err := json.Marshal(m)
	if err != nil {
		return err
	}
	return txn.Set(resKey(m.ID), buf)
}

// Upsert 写入元数据,并在同一事务内做配额判定与计数。
//
// deltaBytes 为本次实际占用增量(dedup 命中传 0);quotaTotal/quotaToken 为 0 表示不限。
// isNew 仅作调用方提示,不再作为计数依据:并发同内容上传会双双传入 true,
// 只有事务内 readMeta 复核"此前确实不存在"才能保证 stat:count 不重复累加。
func (ix *Index) Upsert(m Meta, deltaBytes int64, isNew bool, quotaTotal, quotaToken int64, tok8 string) error {
	_ = isNew
	return ix.updateWithRetry(func(txn *badger.Txn) error {
		prev, err := readMeta(txn, m.ID)
		existed := err == nil
		if err != nil && !errors.Is(err, ErrResourceNotFound) {
			return err
		}
		if existed {
			// 已存在:保留原归属;原归属为空时补记本次 token,回收时才能减回去。
			// 已存在的资源一律按 delta 0 处理(内容寻址,尺寸不会变),避免重复计数。
			if m.OwnerTok8 == "" {
				m.OwnerTok8 = prev.OwnerTok8
			}
			if m.OwnerTok8 == "" {
				m.OwnerTok8 = tok8
			}
			deltaBytes = 0
		} else if m.OwnerTok8 == "" {
			m.OwnerTok8 = tok8
		}

		if quotaTotal > 0 {
			cur, err := readUint64(txn, statBytesKey)
			if err != nil {
				return err
			}
			if int64(cur)+deltaBytes > quotaTotal {
				quotaExceeded.Add(1)
				return ErrQuotaExceeded
			}
		}
		if quotaToken > 0 && m.OwnerTok8 != "" {
			cur, err := readUint64(txn, statTokKey(m.OwnerTok8))
			if err != nil {
				return err
			}
			if int64(cur)+deltaBytes > quotaToken {
				quotaExceeded.Add(1)
				return ErrQuotaExceeded
			}
		}
		if err := writeMeta(txn, m); err != nil {
			return err
		}
		if deltaBytes != 0 {
			if err := addUint64(txn, statBytesKey, deltaBytes); err != nil {
				return err
			}
			if m.OwnerTok8 != "" {
				if err := addUint64(txn, statTokKey(m.OwnerTok8), deltaBytes); err != nil {
					return err
				}
			}
		}
		if !existed {
			return addUint64(txn, statCountKey, 1)
		}
		return nil
	})
}

// Get 读取元数据。
func (ix *Index) Get(id string) (Meta, error) {
	var m Meta
	err := ix.db.View(func(txn *badger.Txn) error {
		got, err := readMeta(txn, id)
		m = got
		return err
	})
	return m, err
}

// TouchAccess 按节流窗口刷新 last_access_at。
func (ix *Index) TouchAccess(id string, at int64, minInterval time.Duration) error {
	return ix.updateWithRetry(func(txn *badger.Txn) error {
		m, err := readMeta(txn, id)
		if err != nil {
			return err
		}
		if minInterval > 0 && time.Duration(at-m.LastAccessAt)*time.Second < minInterval {
			return nil
		}
		m.LastAccessAt = at
		return writeMeta(txn, m)
	})
}

// BindRef 建立强引用边并把 gc_deadline 抬为保护哨兵;资源不存在返回 ErrResourceNotFound。
func (ix *Index) BindRef(tok8 string, msgID uint64, id string) error {
	return ix.updateWithRetry(func(txn *badger.Txn) error {
		m, err := readMeta(txn, id)
		if err != nil {
			return err
		}
		m.GCDeadline = ProtectedDeadline(time.Now())
		if err := writeMeta(txn, m); err != nil {
			return err
		}
		return txn.Set(refKey(id, tok8, msgID), []byte{1})
	})
}

// PromoteToWeak 把强引用边转成弱引用边,并把 gc_deadline **无条件覆盖**为 deadline。
//
// 不能对旧值取 max:BindRef 写入的是 now+100 年的保护哨兵,取 max 会让资源永不回收。
// 被强引用过的资源在归档后必须真正进入宽限期。
func (ix *Index) PromoteToWeak(tok8 string, msgID uint64, id string, deadline int64) error {
	return ix.updateWithRetry(func(txn *badger.Txn) error {
		m, err := readMeta(txn, id)
		if err != nil {
			return err
		}
		m.GCDeadline = deadline
		if err := writeMeta(txn, m); err != nil {
			return err
		}
		if err := txn.Delete(refKey(id, tok8, msgID)); err != nil {
			return err
		}
		return txn.Set(weakKey(id, tok8, msgID), []byte{1})
	})
}

// CountStrongRefs 统计某资源的强引用边数。
func (ix *Index) CountStrongRefs(id string) (int, error) {
	n := 0
	err := ix.db.View(func(txn *badger.Txn) error {
		opts := badger.DefaultIteratorOptions
		opts.PrefetchValues = false
		it := txn.NewIterator(opts)
		defer it.Close()
		p := refPrefix(id)
		for it.Seek(p); it.ValidForPrefix(p); it.Next() {
			n++
		}
		return nil
	})
	return n, err
}

// CollectCandidates 粗筛:gc_deadline 已到期的资源 id(保护哨兵天然落选)。
func (ix *Index) CollectCandidates(now int64) ([]string, error) {
	var out []string
	err := ix.db.View(func(txn *badger.Txn) error {
		opts := badger.DefaultIteratorOptions
		it := txn.NewIterator(opts)
		defer it.Close()
		p := []byte("res:")
		for it.Seek(p); it.ValidForPrefix(p); it.Next() {
			var m Meta
			if err := it.Item().Value(func(v []byte) error { return json.Unmarshal(v, &m) }); err != nil {
				return err
			}
			if m.GCDeadline > 0 && m.GCDeadline <= now {
				out = append(out, m.ID)
			}
		}
		return nil
	})
	return out, err
}

// DeleteIfCollectable 在事务内复核"无强引用且已到期",通过则删除元数据/边/计数。
func (ix *Index) DeleteIfCollectable(id string, now time.Time) (bool, error) {
	collected := false
	err := ix.updateWithRetry(func(txn *badger.Txn) error {
		collected = false
		m, err := readMeta(txn, id)
		if err != nil {
			return err
		}
		if m.GCDeadline == 0 || m.GCDeadline > now.Unix() {
			return nil
		}
		has, err := hasStrongRef(txn, id)
		if err != nil {
			return err
		}
		if has {
			return nil
		}
		if err := deleteByPrefix(txn, refPrefix(id)); err != nil {
			return err
		}
		if err := deleteByPrefix(txn, []byte("weak:"+id+":")); err != nil {
			return err
		}
		if err := txn.Delete(resKey(id)); err != nil {
			return err
		}
		if err := addUint64(txn, statBytesKey, -m.Size); err != nil {
			return err
		}
		if err := addUint64(txn, statCountKey, -1); err != nil {
			return err
		}
		// per-token 桶必须一并递减,否则配了 quota_bytes_per_token 后用量单调增长
		if m.OwnerTok8 != "" {
			if err := addUint64(txn, statTokKey(m.OwnerTok8), -m.Size); err != nil {
				return err
			}
		}
		collected = true
		return nil
	})
	return collected, err
}

func hasStrongRef(txn *badger.Txn, id string) (bool, error) {
	opts := badger.DefaultIteratorOptions
	opts.PrefetchValues = false
	it := txn.NewIterator(opts)
	defer it.Close()
	p := refPrefix(id)
	for it.Seek(p); it.ValidForPrefix(p); it.Next() {
		return true, nil
	}
	return false, nil
}

func deleteByPrefix(txn *badger.Txn, prefix []byte) error {
	for {
		opts := badger.DefaultIteratorOptions
		opts.PrefetchValues = false
		it := txn.NewIterator(opts)
		var keys [][]byte
		for it.Seek(prefix); it.ValidForPrefix(prefix); it.Next() {
			keys = append(keys, append([]byte(nil), it.Item().Key()...))
			if len(keys) >= 1000 {
				break
			}
		}
		it.Close()
		if len(keys) == 0 {
			return nil
		}
		for _, k := range keys {
			if err := txn.Delete(k); err != nil {
				return err
			}
		}
	}
}

// Stats 读取计数器。
func (ix *Index) Stats() (count, bytes int64, err error) {
	err = ix.db.View(func(txn *badger.Txn) error {
		c, err := readUint64(txn, statCountKey)
		if err != nil {
			return err
		}
		b, err := readUint64(txn, statBytesKey)
		if err != nil {
			return err
		}
		count, bytes = int64(c), int64(b)
		return nil
	})
	return count, bytes, err
}

// RecomputeStats 全扫 res: 求真相并回写计数器,返回本次校正的绝对差值。
func (ix *Index) RecomputeStats() (count, bytes, driftBytes int64, err error) {
	var realCount, realBytes, oldBytes int64
	err = ix.updateWithRetry(func(txn *badger.Txn) error {
		realCount, realBytes = 0, 0
		perTok := map[string]int64{}
		opts := badger.DefaultIteratorOptions
		it := txn.NewIterator(opts)
		defer it.Close()
		p := []byte("res:")
		for it.Seek(p); it.ValidForPrefix(p); it.Next() {
			var m Meta
			if err := it.Item().Value(func(v []byte) error { return json.Unmarshal(v, &m) }); err != nil {
				return err
			}
			realCount++
			realBytes += m.Size
			if m.OwnerTok8 != "" {
				perTok[m.OwnerTok8] += m.Size
			}
		}
		old, err := readUint64(txn, statBytesKey)
		if err != nil {
			return err
		}
		oldBytes = int64(old)

		// per-token 桶整体重建:先按前缀删掉旧桶(含已无归属的残留桶),再按 OwnerTok8 回写
		if err := deleteByPrefix(txn, []byte("stat:tok:")); err != nil {
			return err
		}
		for tok, size := range perTok {
			var tb [8]byte
			binary.BigEndian.PutUint64(tb[:], uint64(size))
			if err := txn.Set(statTokKey(tok), tb[:]); err != nil {
				return err
			}
		}

		var cb [8]byte
		binary.BigEndian.PutUint64(cb[:], uint64(realCount))
		if err := txn.Set(statCountKey, cb[:]); err != nil {
			return err
		}
		var bb [8]byte
		binary.BigEndian.PutUint64(bb[:], uint64(realBytes))
		return txn.Set(statBytesKey, bb[:])
	})
	if err != nil {
		return 0, 0, 0, err
	}
	drift := realBytes - oldBytes
	if drift < 0 {
		drift = -drift
	}
	return realCount, realBytes, drift, nil
}

// missingScan 在一遍 res: 遍历里找出"索引有而 blob 缺"的条目。
// 不处理 CreatedAt 晚于 now 的条目(时钟回拨防御)。del=false 只统计;
// del=true 在同一事务内删条目、前缀边并修正全局与 per-token 计数。
//
// exists 由调用方注入(通常是 Store.Open 是否成功),因此带 I/O;调用方(Lifecycle)
// 会先用只读的 CountMissingBlobs 做守卫,只有真的存在缺失才进入删除路径。
func (ix *Index) missingScan(txn *badger.Txn, now time.Time, exists func(id string) bool, del bool) (count int, bytes int64, err error) {
	opts := badger.DefaultIteratorOptions
	it := txn.NewIterator(opts)
	defer it.Close()

	var hits []Meta
	p := []byte("res:")
	for it.Seek(p); it.ValidForPrefix(p); it.Next() {
		var m Meta
		if err := it.Item().Value(func(v []byte) error { return json.Unmarshal(v, &m) }); err != nil {
			return 0, 0, err
		}
		if m.CreatedAt > now.Unix() {
			continue
		}
		if exists(m.ID) {
			continue
		}
		hits = append(hits, m)
		count++
		bytes += m.Size
	}
	if !del {
		return count, bytes, nil
	}
	for _, m := range hits {
		if err := deleteByPrefix(txn, refPrefix(m.ID)); err != nil {
			return 0, 0, err
		}
		if err := deleteByPrefix(txn, []byte("weak:"+m.ID+":")); err != nil {
			return 0, 0, err
		}
		if err := txn.Delete(resKey(m.ID)); err != nil {
			return 0, 0, err
		}
		if err := addUint64(txn, statBytesKey, -m.Size); err != nil {
			return 0, 0, err
		}
		if err := addUint64(txn, statCountKey, -1); err != nil {
			return 0, 0, err
		}
		if m.OwnerTok8 != "" {
			if err := addUint64(txn, statTokKey(m.OwnerTok8), -m.Size); err != nil {
				return 0, 0, err
			}
		}
	}
	return count, bytes, nil
}

// CountMissingBlobs 只读统计"索引有而 blob 缺"的条目数与字节数(供守卫决策)。
func (ix *Index) CountMissingBlobs(now time.Time, exists func(id string) bool) (count int, bytes int64, err error) {
	if ix == nil || ix.db == nil {
		return 0, 0, nil
	}
	viewErr := ix.db.View(func(txn *badger.Txn) error {
		var e error
		count, bytes, e = ix.missingScan(txn, now, exists, false)
		return e
	})
	if viewErr != nil {
		return 0, 0, viewErr
	}
	return count, bytes, nil
}

// PruneMissingBlobs 在同一事务内剪除"索引有而 blob 缺"的条目:删 res: 条目、ref:/weak: 边,
// 并递减 stat:bytes / stat:count / stat:tok:<OwnerTok8>:bytes。返回被剪除的条目数与字节数。
func (ix *Index) PruneMissingBlobs(now time.Time, exists func(id string) bool) (count int, bytes int64, err error) {
	if ix == nil || ix.db == nil {
		return 0, 0, nil
	}
	updErr := ix.updateWithRetry(func(txn *badger.Txn) error {
		var e error
		count, bytes, e = ix.missingScan(txn, now, exists, true)
		return e
	})
	if updErr != nil {
		return 0, 0, updErr
	}
	return count, bytes, nil
}
