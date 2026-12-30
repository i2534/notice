package store

import (
	"compress/gzip"
	"encoding/binary"
	"encoding/json"
	"errors"
	"io/fs"
	"os"
	"path/filepath"
	"sync"
	"testing"
	"time"

	"github.com/dgraph-io/badger/v4"

	"notice-server/badgeropts"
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

func TestWriteArchiveFileRejectsExistingFinal(t *testing.T) {
	dir := t.TempDir()
	name := archiveFileName(time.Unix(0, 0), 1, 2, "abcd1234", 1)
	if err := writeArchiveFile(dir, name, []Message{{ID: 1, Topic: "notice", Content: "first"}}); err != nil {
		t.Fatal(err)
	}

	// 同名最终文件已存在:必须拒绝覆盖(Link 返回 EEXIST),而不是静默 Rename 覆盖。
	err := writeArchiveFile(dir, name, []Message{{ID: 2, Topic: "notice", Content: "second"}})
	if err == nil {
		t.Fatal("同名最终文件已存在,第二次写入应失败")
	}
	if !errors.Is(err, fs.ErrExist) {
		t.Fatalf("错误应满足 fs.ErrExist, 实得 %v", err)
	}

	// final 必须仍是第一次的消息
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
	var got []Message
	for dec.More() {
		var m Message
		if err := dec.Decode(&m); err != nil {
			t.Fatal(err)
		}
		got = append(got, m)
	}
	if len(got) != 1 || got[0].ID != 1 || got[0].Content != "first" {
		t.Fatalf("最终文件应保留第一次写入, 实得 %+v", got)
	}

	tmps, _ := filepath.Glob(filepath.Join(dir, "*.tmp"))
	if len(tmps) != 0 {
		t.Fatalf("残留 .tmp: %v", tmps)
	}
}

// TestArchiveBatchMovesOldestAndUpdatesCount 直调 archiveBatch(不依赖 Task 5 的 worker):
// 最旧 2 条必须落盘为归档文件,并从库中删除,count 同步下降。
func TestArchiveBatchMovesOldestAndUpdatesCount(t *testing.T) {
	dir := t.TempDir()
	ts, err := newTokenStoreWithArchive(dir, "tok", badgeropts.Params{}, ArchiveConfig{Enabled: true, MaxPerToken: 100, BatchSize: 100})
	if err != nil {
		t.Fatal(err)
	}
	defer ts.Close()

	var saved []uint64
	for i := 0; i < 5; i++ {
		m, err := ts.Save("notice", "t", "c", nil, "")
		if err != nil {
			t.Fatal(err)
		}
		saved = append(saved, m.ID)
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
	if got := ts.ArchivedUpto(); got != saved[1] {
		t.Fatalf("archivedUpto = %d, want %d(该批最大 id)", got, saved[1])
	}
	// 归档文件应真的包含最旧的两条(而不仅是"生成了文件")。
	f, err := os.Open(files[0])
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
	var ids []uint64
	for dec.More() {
		var m Message
		if err := dec.Decode(&m); err != nil {
			t.Fatal(err)
		}
		ids = append(ids, m.ID)
	}
	if len(ids) != 2 || ids[0] != saved[0] || ids[1] != saved[1] {
		t.Fatalf("归档文件应含最旧两条 %v, got %v", saved[:2], ids)
	}

	// C4 回归保护:删除与 meta:count / meta:archived_upto 必须已随同一 txn 持久化到库里。
	metaCount, metaUpto, err := readArchiveMeta(ts)
	if err != nil {
		t.Fatal(err)
	}
	if metaUpto != saved[1] {
		t.Fatalf("meta:archived_upto = %d, want %d(该批最大 id)", metaUpto, saved[1])
	}
	if metaCount == 0 || metaCount > 5 {
		t.Fatalf("meta:count = %d 不在 (0, 归档前 5] 内", metaCount)
	}
	if got := uint64(ts.Count()); got < metaCount {
		t.Fatalf("内存 count %d 不应小于保守快照 meta:count %d", got, metaCount)
	}
}

// readArchiveMeta 直接读库取 meta:count 与 meta:archived_upto(不经过内存字段)。
func readArchiveMeta(ts *TokenStore) (count, upto uint64, err error) {
	err = ts.db.View(func(txn *badger.Txn) error {
		item, err := txn.Get([]byte("meta:count"))
		if err != nil {
			return err
		}
		if err := item.Value(func(v []byte) error {
			count = binary.BigEndian.Uint64(v)
			return nil
		}); err != nil {
			return err
		}
		item, err = txn.Get([]byte("meta:archived_upto"))
		if err != nil {
			return err
		}
		return item.Value(func(v []byte) error {
			upto = binary.BigEndian.Uint64(v)
			return nil
		})
	})
	return count, upto, err
}

// TestArchiveOnceArchivesUntilUnderLimit 校验单飞循环:条数必须降到 MaxPerToken 以内。
func TestArchiveOnceArchivesUntilUnderLimit(t *testing.T) {
	dir := t.TempDir()
	ts, err := newTokenStoreWithArchive(dir, "tok", badgeropts.Params{}, ArchiveConfig{Enabled: true, MaxPerToken: 3, BatchSize: 2})
	if err != nil {
		t.Fatal(err)
	}
	defer ts.Close()

	// 直调 archiveOnce 的用例先停掉后台 worker,避免二者抢 archiving CAS 导致非确定结果。
	stopArchiveWorker(ts)

	for i := 0; i < 7; i++ {
		if _, err := ts.Save("notice", "t", "c", nil, ""); err != nil {
			t.Fatal(err)
		}
	}
	if err := ts.archiveOnce(); err != nil {
		t.Fatal(err)
	}
	if got := ts.Count(); got != 3 {
		t.Fatalf("archiveOnce 后 count = %d, want 3", got)
	}
	if got := ts.ArchiveFailures(); got != 0 {
		t.Fatalf("成功路径不应计失败, got %d", got)
	}
	files, _ := filepath.Glob(filepath.Join(dir, "archive", "*.jsonl.gz"))
	if len(files) != 2 {
		t.Fatalf("7 条按每批 2 条归档到 3 条,应生成 2 个文件, got %d", len(files))
	}
}

// TestArchiveBatchKeepsMessagesWhenArchiveWriteFails 约束 C4:归档落盘失败时必须保留消息、不删除。
func TestArchiveBatchKeepsMessagesWhenArchiveWriteFails(t *testing.T) {
	dir := t.TempDir()
	// 用普通文件占住 archive 路径,使归档写入必然失败。
	if err := os.WriteFile(filepath.Join(dir, "archive"), []byte("block"), 0o644); err != nil {
		t.Fatal(err)
	}
	ts, err := newTokenStoreWithArchive(dir, "tok", badgeropts.Params{}, ArchiveConfig{Enabled: true, MaxPerToken: 100, BatchSize: 100})
	if err != nil {
		t.Fatal(err)
	}
	defer ts.Close()

	for i := 0; i < 5; i++ {
		if _, err := ts.Save("notice", "t", "c", nil, ""); err != nil {
			t.Fatal(err)
		}
	}
	if err := ts.archiveBatch(2); err == nil {
		t.Fatal("归档落盘失败时应返回错误")
	}
	if got := ts.Count(); got != 5 {
		t.Fatalf("失败后 count = %d, want 5(不得丢消息)", got)
	}
	res, err := ts.List(0, 10)
	if err != nil {
		t.Fatal(err)
	}
	if len(res.Messages) != 5 {
		t.Fatalf("失败后消息应保留 5 条, got %d", len(res.Messages))
	}
	if got := ts.ArchivedUpto(); got != 0 {
		t.Fatalf("失败后 archivedUpto 应为 0, got %d", got)
	}
}

// TestArchiveOnceCountsFailure 失败计数只在 archiveOnce 累加一次,消息保留。
func TestArchiveOnceCountsFailure(t *testing.T) {
	dir := t.TempDir()
	if err := os.WriteFile(filepath.Join(dir, "archive"), []byte("block"), 0o644); err != nil {
		t.Fatal(err)
	}
	ts, err := newTokenStoreWithArchive(dir, "tok", badgeropts.Params{}, ArchiveConfig{Enabled: true, MaxPerToken: 3, BatchSize: 2})
	if err != nil {
		t.Fatal(err)
	}
	defer ts.Close()

	// 直调 archiveOnce 的用例先停掉后台 worker,避免二者抢 archiving CAS 导致非确定结果。
	stopArchiveWorker(ts)

	for i := 0; i < 5; i++ {
		if _, err := ts.Save("notice", "t", "c", nil, ""); err != nil {
			t.Fatal(err)
		}
	}
	if err := ts.archiveOnce(); err == nil {
		t.Fatal("归档失败时 archiveOnce 应返回错误")
	}
	if got := ts.ArchiveFailures(); got != 1 {
		t.Fatalf("失败计数 = %d, want 1", got)
	}
	if got := ts.Count(); got != 5 {
		t.Fatalf("失败后 count = %d, want 5", got)
	}
}

// TestArchiveBatchCountNotLostUnderConcurrentSave 针对"读-改-写丢失更新"回归:
// 删除事务提交期间并发 Save 的 ts.count++ 不得被覆盖。断言结束后内存 count 必须等于库中实际条数。
func TestArchiveBatchCountNotLostUnderConcurrentSave(t *testing.T) {
	dir := t.TempDir()
	ts, err := newTokenStoreWithArchive(dir, "tok", badgeropts.Params{}, ArchiveConfig{Enabled: true, MaxPerToken: 1 << 20, BatchSize: 1})
	if err != nil {
		t.Fatal(err)
	}
	defer ts.Close()

	const saves = 120
	done := make(chan struct{})
	var wg sync.WaitGroup

	wg.Add(1)
	go func() {
		defer wg.Done()
		defer close(done)
		for i := 0; i < saves; i++ {
			if _, err := ts.Save("notice", "t", "c", nil, ""); err != nil {
				t.Errorf("Save: %v", err)
				return
			}
		}
	}()

	wg.Add(1)
	go func() {
		defer wg.Done()
		for {
			select {
			case <-done:
				return
			default:
				if err := ts.archiveBatch(1); err != nil {
					t.Errorf("archiveBatch: %v", err)
					return
				}
			}
		}
	}()

	wg.Wait()

	actual := int(ts.countMessages())
	if got := ts.Count(); got != actual {
		t.Fatalf("并发 Save 期间 count 丢失: 内存 count = %d, 库中实际 = %d", got, actual)
	}
}

// stopArchiveWorker 停掉后台归档 worker 并等它退出,供直调 archiveOnce 的确定性用例使用。
func stopArchiveWorker(ts *TokenStore) {
	ts.cancel()
	ts.wg.Wait()
}

// TestArchiveMovesOldestToFile 走真实 worker 路径:轮询等待 count 收敛到上限,
// 不直调 archiveOnce,避免与 worker 抢 CAS。断言生成归档文件且 archived_upto 前移。
func TestArchiveMovesOldestToFile(t *testing.T) {
	dir := t.TempDir()
	ts, err := newTokenStoreWithArchive(dir, "tok", badgeropts.Params{}, ArchiveConfig{Enabled: true, MaxPerToken: 5, BatchSize: 2})
	if err != nil {
		t.Fatal(err)
	}
	defer ts.Close()

	for i := 0; i < 8; i++ {
		if _, err := ts.Save("notice", "t", "c", nil, ""); err != nil {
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

// TestArchiveFailureKeepsMessages 走真实 worker 路径:用同名文件占住 archive 目录制造写入失败,
// 轮询等待失败计数出现,并断言消息未被删除(约束 C4)。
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
		if _, err := ts.Save("notice", "t", "c", nil, ""); err != nil {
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

// TestArchiveOnceNoProgressGuardDoesNotSpin 覆盖 no-progress 守卫:
// 人为制造 count 远大于库中实际条数(库中 0 条)的退化状态,archiveBatch 无可删条目,
// archiveOnce 必须退出而非空批自旋。
func TestArchiveOnceNoProgressGuardDoesNotSpin(t *testing.T) {
	dir := t.TempDir()
	ts, err := newTokenStoreWithArchive(dir, "tok", badgeropts.Params{}, ArchiveConfig{Enabled: true, MaxPerToken: 5, BatchSize: 1})
	if err != nil {
		t.Fatal(err)
	}
	defer ts.Close()
	stopArchiveWorker(ts)

	ts.mu.Lock()
	ts.count = 10 // 退化:内存 count 10,库中实际 0 条
	ts.mu.Unlock()

	done := make(chan error, 1)
	go func() { done <- ts.archiveOnce() }()
	select {
	case err := <-done:
		if err != nil {
			t.Fatalf("无可删条目时应安静退出, got %v", err)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("archiveOnce 空批自旋未退出")
	}
}
