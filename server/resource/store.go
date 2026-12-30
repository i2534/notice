// Package resource 实现统一资源出入口:内容寻址的 blob 存储、独立 Badger 索引、
// 签名 URL、消息引用登记与租约/宽限期驱动的回收。
package resource

import (
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"io"
	"os"
	"path/filepath"
	"time"
)

// BlobInfo 描述一个已存 blob 的元信息。
type BlobInfo struct {
	Size    int64
	ModTime time.Time
}

// ErrBlobNotFound 表示 blob 不存在。
var ErrBlobNotFound = errors.New("资源不存在")

// ReadSeekCloser 是 http.ServeContent 需要的读取器形态。
type ReadSeekCloser interface {
	io.ReadSeeker
	io.Closer
}

// Store 是资源二进制后端。本地实现与内存实现必须通过同一组契约测试。
type Store interface {
	// Put 从 r 流式写入:内部边写临时文件边算 sha256,返回内容寻址 id、完整摘要(64 位小写 hex)与字节数。
	// 目标 id 已存在时不重写,返回 dedup=true。失败不得留下半成品。
	Put(ctx context.Context, r io.Reader) (id string, sha256hex string, size int64, dedup bool, err error)
	// Open 返回可 Seek 的读取器与元信息。
	Open(ctx context.Context, id string) (rc ReadSeekCloser, info BlobInfo, err error)
	// Delete 删除 blob;不存在返回 nil。
	Delete(ctx context.Context, id string) error
	// List 枚举全部 blob。
	List(ctx context.Context, fn func(id string, size int64, modTime time.Time) error) error
}

// ContentID 返回内容寻址 id:base64url_raw(sha256(blob)[:16]),22 字符。
func ContentID(sum [32]byte) string {
	return base64.RawURLEncoding.EncodeToString(sum[:16])
}

// ContentSHA256 返回完整摘要的小写 hex(64 字符)。
func ContentSHA256(sum [32]byte) string { return hex.EncodeToString(sum[:]) }

// LocalStore 是基于文件系统的 Store 实现。
type LocalStore struct {
	root string // <resources>,blobs/ 与 tmp/ 由它派生
}

// NewLocalStore 创建本地后端。
func NewLocalStore(root string) *LocalStore { return &LocalStore{root: root} }

func (s *LocalStore) blobsDir() string { return filepath.Join(s.root, "blobs") }
func (s *LocalStore) tmpDir() string   { return filepath.Join(s.root, "tmp") }

// blobPath 只由 id 派生路径,不接受任何外部路径。
func (s *LocalStore) blobPath(id string) string {
	return filepath.Join(s.blobsDir(), id[:2], id)
}

// Put 实现 Store。
func (s *LocalStore) Put(ctx context.Context, r io.Reader) (string, string, int64, bool, error) {
	if err := os.MkdirAll(s.tmpDir(), 0o755); err != nil {
		return "", "", 0, false, err
	}
	tmp, err := os.CreateTemp(s.tmpDir(), "put-*.tmp")
	if err != nil {
		return "", "", 0, false, err
	}
	tmpName := tmp.Name()
	cleanup := func() { _ = tmp.Close(); _ = os.Remove(tmpName) }

	h := sha256.New()
	n, err := io.Copy(io.MultiWriter(tmp, h), r)
	if err != nil {
		cleanup()
		return "", "", 0, false, err
	}
	if err := tmp.Sync(); err != nil {
		cleanup()
		return "", "", 0, false, err
	}
	if err := tmp.Close(); err != nil {
		_ = os.Remove(tmpName)
		return "", "", 0, false, err
	}
	if err := ctx.Err(); err != nil {
		_ = os.Remove(tmpName)
		return "", "", 0, false, err
	}

	var sum [32]byte
	copy(sum[:], h.Sum(nil))
	id, sha := ContentID(sum), ContentSHA256(sum)
	dst := s.blobPath(id)
	if err := os.MkdirAll(filepath.Dir(dst), 0o755); err != nil {
		_ = os.Remove(tmpName)
		return "", "", 0, false, err
	}
	if _, err := os.Stat(dst); err == nil {
		_ = os.Remove(tmpName)
		dedupHits.Add(1)
		return id, sha, n, true, nil
	}
	if err := os.Chmod(tmpName, 0o644); err != nil {
		_ = os.Remove(tmpName)
		return "", "", 0, false, err
	}
	// 先 Stat 再 Rename 存在 TOCTOU：两个同内容上传都可能看到 dst 不存在，
	// 后写者会覆盖先写者并回报 dedup=false，配额回滚时就会误删仍在使用的 blob。
	// 改用 Link：目标已存在时返回 EEXIST，天然把并发写收敛为唯一赢家。
	if err := os.Link(tmpName, dst); err == nil {
		if err := os.Remove(tmpName); err != nil {
			return "", "", 0, false, err
		}
		if err := syncDir(filepath.Dir(dst)); err != nil {
			return "", "", 0, false, err
		}
		return id, sha, n, false, nil
	} else if os.IsExist(err) {
		_ = os.Remove(tmpName)
		dedupHits.Add(1)
		return id, sha, n, true, nil
	}
	// 文件系统不支持硬链接时回落到 Rename（同目录原子替换，失败清理临时文件）。
	if err := os.Rename(tmpName, dst); err != nil {
		_ = os.Remove(tmpName)
		return "", "", 0, false, err
	}
	if err := syncDir(filepath.Dir(dst)); err != nil {
		return "", "", 0, false, err
	}
	return id, sha, n, false, nil
}

// Open 实现 Store。
func (s *LocalStore) Open(ctx context.Context, id string) (ReadSeekCloser, BlobInfo, error) {
	if err := ctx.Err(); err != nil {
		return nil, BlobInfo{}, err
	}
	if !validID(id) {
		return nil, BlobInfo{}, ErrBlobNotFound
	}
	f, err := os.Open(s.blobPath(id))
	if err != nil {
		if os.IsNotExist(err) {
			return nil, BlobInfo{}, ErrBlobNotFound
		}
		return nil, BlobInfo{}, err
	}
	fi, err := f.Stat()
	if err != nil {
		_ = f.Close()
		return nil, BlobInfo{}, err
	}
	return f, BlobInfo{Size: fi.Size(), ModTime: fi.ModTime()}, nil
}

// Delete 实现 Store。
func (s *LocalStore) Delete(ctx context.Context, id string) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	if !validID(id) {
		return nil
	}
	if err := os.Remove(s.blobPath(id)); err != nil && !os.IsNotExist(err) {
		return err
	}
	return nil
}

// List 实现 Store:遍历 blobs/,不做索引判断。
func (s *LocalStore) List(ctx context.Context, fn func(id string, size int64, modTime time.Time) error) error {
	root := s.blobsDir()
	entries, err := os.ReadDir(root)
	if err != nil {
		if os.IsNotExist(err) {
			return nil
		}
		return err
	}
	for _, shard := range entries {
		if err := ctx.Err(); err != nil {
			return err
		}
		if !shard.IsDir() {
			continue
		}
		names, err := os.ReadDir(filepath.Join(root, shard.Name()))
		if err != nil {
			return err
		}
		for _, e := range names {
			if e.IsDir() {
				continue
			}
			info, err := e.Info()
			if err != nil {
				continue
			}
			if err := fn(e.Name(), info.Size(), info.ModTime()); err != nil {
				return err
			}
		}
	}
	return nil
}

// validID 校验对外 id 形状。
func validID(id string) bool {
	if len(id) != 22 {
		return false
	}
	for i := 0; i < len(id); i++ {
		c := id[i]
		switch {
		case c >= 'A' && c <= 'Z', c >= 'a' && c <= 'z', c >= '0' && c <= '9', c == '-', c == '_':
		default:
			return false
		}
	}
	return true
}

// syncDir 对目录做 fsync,确保新建文件的目录项在崩溃后仍存在。
func syncDir(dir string) error {
	d, err := os.Open(dir)
	if err != nil {
		return err
	}
	defer d.Close()
	return d.Sync()
}

// CleanTemp 删除 tmp/ 下早于 olderThan 的残留文件。
func (s *LocalStore) CleanTemp(olderThan time.Duration) (int, error) {
	entries, err := os.ReadDir(s.tmpDir())
	if err != nil {
		if os.IsNotExist(err) {
			return 0, nil
		}
		return 0, err
	}
	cutoff := time.Now().Add(-olderThan)
	removed := 0
	for _, e := range entries {
		if e.IsDir() {
			continue
		}
		info, err := e.Info()
		if err != nil || info.ModTime().After(cutoff) {
			continue
		}
		if err := os.Remove(filepath.Join(s.tmpDir(), e.Name())); err == nil {
			removed++
		}
	}
	return removed, nil
}
