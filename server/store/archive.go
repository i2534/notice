package store

import (
	"compress/gzip"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"time"

	"github.com/dgraph-io/badger/v4"

	"notice-server/logger"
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
		return fmt.Errorf("archive: link %s: %w", final, err)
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

// maybeArchive 非阻塞地请求一次归档检查(由 Save 调用);归档关闭或 worker 未就绪时直接返回。
// trigger 容量为 1,多次超限只保留一次待处理信号,不阻塞 Save。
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

// archiveOnce 单飞执行归档,循环直到条数降到上限以内。
// 失败时累加 failures 并返回错误;不删除任何消息(由 archiveBatch 保证)。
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

		// no-progress 守卫:archiveBatch 成功但内存 count 未下降,说明 count 与实际条数
		// 不一致(退化状态)或本轮无可删条目。继续循环只会空批自旋,直接退出等下一次触发。
		// 并发 Save 恰好抵消本轮减量时同样退出,但 Save 末尾的 maybeArchive 会重新唤醒。
		ts.mu.RLock()
		after := ts.count
		ts.mu.RUnlock()
		if after >= count {
			return nil
		}
	}
}

// archiveWorker 单 worker 串行处理归档请求;失败只记日志与计数,绝不删除消息。
// 失败计数由 archiveOnce 内部累加,这里不重复 Add。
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

// archiveBatch 取最旧的 n 条:先归档落盘(同 (from,to) 已存在则跳过,保证崩溃幂等),
// 再在同一个 badger txn 内删除这批 key 并写 meta:count / meta:archived_upto。
// 落盘失败时不进入删除 txn,消息完整保留(约束 C4)。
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

	// newCount 仅作为 meta:count 的保守快照落库(loadCount 启动时会以实际条数校正);
	// 内存计数在事务提交后按减量更新,见下方注释。
	ts.mu.RLock()
	current := ts.count
	ts.mu.RUnlock()
	removed := uint64(len(batch))
	newCount := uint64(0)
	if current >= removed {
		newCount = current - removed
	}

	// 归档回调(弱引用转换)必须在删除事务之前完成:失败即中止,消息保留,下一轮幂等重放。
	// 顺序保证:② 先于 ③,否则资源可能在该窗口内失去全部引用而被 GC 误删。
	if ts.archive.OnArchive != nil {
		msgs := make([]Message, len(batch))
		for i := range batch {
			msgs[i] = batch[i].msg
		}
		if err := ts.archive.OnArchive(ts.token, msgs); err != nil {
			return err
		}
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

	// 事务提交后按"减量"更新内存计数。不能盲写 newCount:删除事务提交期间并发 Save 的
	// ts.count++ 会被覆盖(读-改-写丢失更新),且丢失会累积(进程内不再同步,仅重启 loadCount 纠正)。
	// 注意不可跨 db.Update 持 ts.mu,否则与 Save(db.Update 后取 ts.mu)形成锁序反转。
	ts.mu.Lock()
	if ts.count >= removed {
		ts.count -= removed
	} else {
		ts.count = 0
	}
	ts.mu.Unlock()
	ts.archivedUpto.Store(to)
	ts.archived.Add(uint64(len(batch)))
	// 删除一批消息后尽力回收 value log 空间；无文件可重写属正常情况。
	ts.runValueLogGC()
	return nil
}

// runValueLogGC 尽力而为地回收消息库 value log 空间。
// ErrNoRewrite 表示当前没有值得重写的文件，属正常情况；并发/关闭导致的错误同样不视为归档失败。
func (ts *TokenStore) runValueLogGC() {
	if ts == nil || ts.db == nil {
		return
	}
	if !ts.gcRunning.CompareAndSwap(false, true) {
		return
	}
	defer ts.gcRunning.Store(false)
	if err := ts.db.RunValueLogGC(0.5); err != nil && !errors.Is(err, badger.ErrNoRewrite) {
		logger.Debug("归档后 value log GC 未回收空间", "error", err)
	}
}

// Archived 返回该 token 累计已归档的消息条数(供 P3 指标读取)。
func (ts *TokenStore) Archived() uint64 {
	return ts.archived.Load()
}

// ArchiveFailures 返回累计归档失败次数(供 P3 指标读取)。
func (ts *TokenStore) ArchiveFailures() uint64 {
	return ts.failures.Load()
}

// ArchivedUpto 返回该 token 已归档的最大消息 id(未归档过为 0);随删除同 txn 持久化。
func (ts *TokenStore) ArchivedUpto() uint64 { return ts.archivedUpto.Load() }
