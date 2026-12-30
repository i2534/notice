package resource

import (
	"bytes"
	"context"
	"errors"
	"io"
	"os"
	"path/filepath"
	"sync"
	"testing"
	"time"
)

// testStoreContract 对任意后端跑同一组契约:本地实现与内存实现都必须通过。
func testStoreContract(t *testing.T, s Store) {
	t.Helper()
	ctx := context.Background()
	payload := []byte("hello resource")

	id, sha, size, dedup, err := s.Put(ctx, bytes.NewReader(payload))
	if err != nil {
		t.Fatal(err)
	}
	if len(id) != 22 {
		t.Fatalf("id 长度 = %d, want 22", len(id))
	}
	if size != int64(len(payload)) || dedup {
		t.Fatalf("size=%d dedup=%v", size, dedup)
	}
	if len(sha) != 64 {
		t.Fatalf("完整摘要长度 = %d, want 64", len(sha))
	}

	// 同内容再传一次:命中 dedup
	id2, _, _, dedup2, err := s.Put(ctx, bytes.NewReader(payload))
	if err != nil {
		t.Fatal(err)
	}
	if id2 != id || !dedup2 {
		t.Fatalf("二次上传应 dedup: id=%q dedup=%v", id2, dedup2)
	}

	// Open 必须是可 Seek 的
	rc, info, err := s.Open(ctx, id)
	if err != nil {
		t.Fatal(err)
	}
	if info.Size != int64(len(payload)) || info.ModTime.IsZero() {
		t.Fatalf("BlobInfo = %+v", info)
	}
	if _, err := rc.Seek(6, io.SeekStart); err != nil {
		t.Fatalf("Seek 失败: %v", err)
	}
	rest, err := io.ReadAll(rc)
	if err != nil {
		t.Fatal(err)
	}
	if string(rest) != "resource" {
		t.Fatalf("Seek 后读到 %q", rest)
	}
	_ = rc.Close()

	// List 能枚举到
	listed := 0
	if err := s.List(ctx, func(got string, n int64, _ time.Time) error {
		if got == id {
			listed++
		}
		return nil
	}); err != nil {
		t.Fatal(err)
	}
	if listed != 1 {
		t.Fatalf("List 应枚举到该 blob, got %d", listed)
	}

	// Delete 幂等,删后 Open 返回 ErrBlobNotFound
	if err := s.Delete(ctx, id); err != nil {
		t.Fatal(err)
	}
	if err := s.Delete(ctx, id); err != nil {
		t.Fatalf("重复删除应为 nil: %v", err)
	}
	if _, _, err := s.Open(ctx, id); !errors.Is(err, ErrBlobNotFound) {
		t.Fatalf("Open 删除后错误 = %v, want ErrBlobNotFound", err)
	}
}

func TestLocalStoreContract(t *testing.T) {
	testStoreContract(t, NewLocalStore(t.TempDir()))
}

func TestMemStoreContract(t *testing.T) {
	testStoreContract(t, NewMemStore())
}

func TestLocalStoreDedupLeavesOneBlob(t *testing.T) {
	root := t.TempDir()
	s := NewLocalStore(root)
	ctx := context.Background()
	payload := bytes.Repeat([]byte("x"), 1024)
	if _, _, _, _, err := s.Put(ctx, bytes.NewReader(payload)); err != nil {
		t.Fatal(err)
	}
	if _, _, _, _, err := s.Put(ctx, bytes.NewReader(payload)); err != nil {
		t.Fatal(err)
	}
	files := 0
	err := filepath.Walk(filepath.Join(root, "blobs"), func(_ string, fi os.FileInfo, err error) error {
		if err != nil {
			return err
		}
		if !fi.IsDir() {
			files++
		}
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}
	if files != 1 {
		t.Fatalf("blobs 下文件数 = %d, want 1", files)
	}
}

func TestLocalStoreConcurrentSameContent(t *testing.T) {
	root := t.TempDir()
	s := NewLocalStore(root)
	ctx := context.Background()
	payload := bytes.Repeat([]byte("y"), 4096)

	var wg sync.WaitGroup
	ids := make([]string, 8)
	errs := make([]error, 8)
	for i := 0; i < 8; i++ {
		wg.Add(1)
		go func(i int) {
			defer wg.Done()
			ids[i], _, _, _, errs[i] = s.Put(ctx, bytes.NewReader(payload))
		}(i)
	}
	wg.Wait()
	for i, err := range errs {
		if err != nil {
			t.Fatalf("并发上传 %d 失败: %v", i, err)
		}
		if ids[i] != ids[0] {
			t.Fatalf("并发上传 id 不一致: %q vs %q", ids[i], ids[0])
		}
	}
	// 不应残留任何临时文件
	entries, err := os.ReadDir(filepath.Join(root, "tmp"))
	if err != nil && !os.IsNotExist(err) {
		t.Fatal(err)
	}
	for _, e := range entries {
		t.Fatalf("残留临时文件: %s", e.Name())
	}
}

// TestLocalStoreConcurrentSameContentExactlyOneWinner 回归 TOCTOU 竞态：
// 并发同内容上传中必须恰有一个非 dedup 赢家，其余都走 dedup（否则配额回滚会误删活 blob）。
func TestLocalStoreConcurrentSameContentExactlyOneWinner(t *testing.T) {
	root := t.TempDir()
	s := NewLocalStore(root)
	ctx := context.Background()
	payload := bytes.Repeat([]byte("w"), 256*1024)

	const n = 16
	start := make(chan struct{})
	var wg sync.WaitGroup
	ids := make([]string, n)
	dedups := make([]bool, n)
	errs := make([]error, n)
	for i := 0; i < n; i++ {
		wg.Add(1)
		go func(i int) {
			defer wg.Done()
			<-start
			ids[i], _, _, dedups[i], errs[i] = s.Put(ctx, bytes.NewReader(payload))
		}(i)
	}
	close(start)
	wg.Wait()

	winners := 0
	for i := 0; i < n; i++ {
		if errs[i] != nil {
			t.Fatalf("并发上传 %d 失败: %v", i, errs[i])
		}
		if ids[i] != ids[0] {
			t.Fatalf("并发上传 id 不一致: %q vs %q", ids[i], ids[0])
		}
		if !dedups[i] {
			winners++
		}
	}
	if winners != 1 {
		t.Fatalf("并发同内容上传应恰有 1 个非 dedup 赢家, 实得 %d (dedups=%v)", winners, dedups)
	}
	// 内容必须完整可读
	rc, info, err := s.Open(ctx, ids[0])
	if err != nil {
		t.Fatalf("blob 应存在: %v", err)
	}
	defer rc.Close()
	if info.Size != int64(len(payload)) {
		t.Fatalf("blob 大小 = %d, want %d", info.Size, len(payload))
	}
	got, err := io.ReadAll(rc)
	if err != nil {
		t.Fatal(err)
	}
	if !bytes.Equal(got, payload) {
		t.Fatal("blob 内容被并发上传破坏")
	}
	entries, err := os.ReadDir(filepath.Join(root, "tmp"))
	if err != nil && !os.IsNotExist(err) {
		t.Fatal(err)
	}
	for _, e := range entries {
		t.Fatalf("残留临时文件: %s", e.Name())
	}
}

func TestLocalStoreNoTempLeftOnSuccess(t *testing.T) {
	root := t.TempDir()
	s := NewLocalStore(root)
	if _, _, _, _, err := s.Put(context.Background(), bytes.NewReader([]byte("z"))); err != nil {
		t.Fatal(err)
	}
	entries, _ := os.ReadDir(filepath.Join(root, "tmp"))
	if len(entries) != 0 {
		t.Fatalf("tmp 目录残留 %d 个文件", len(entries))
	}
}
