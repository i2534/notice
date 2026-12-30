package resource

import (
	"bytes"
	"context"
	"crypto/sha256"
	"io"
	"sync"
	"time"
)

// MemStore 是内存 Store 实现,用于契约测试与"后端可替换"验收。
type MemStore struct {
	mu   sync.Mutex
	data map[string][]byte
	mod  map[string]time.Time
}

// NewMemStore 创建内存后端。
func NewMemStore() *MemStore {
	return &MemStore{data: map[string][]byte{}, mod: map[string]time.Time{}}
}

// Put 实现 Store。
func (m *MemStore) Put(ctx context.Context, r io.Reader) (string, string, int64, bool, error) {
	buf, err := io.ReadAll(r)
	if err != nil {
		return "", "", 0, false, err
	}
	if err := ctx.Err(); err != nil {
		return "", "", 0, false, err
	}
	sum := sha256.Sum256(buf)
	id, sha := ContentID(sum), ContentSHA256(sum)
	m.mu.Lock()
	defer m.mu.Unlock()
	if _, ok := m.data[id]; ok {
		dedupHits.Add(1)
		return id, sha, int64(len(buf)), true, nil
	}
	cp := make([]byte, len(buf))
	copy(cp, buf)
	m.data[id] = cp
	m.mod[id] = time.Now()
	return id, sha, int64(len(buf)), false, nil
}

// Open 实现 Store。
func (m *MemStore) Open(ctx context.Context, id string) (ReadSeekCloser, BlobInfo, error) {
	if err := ctx.Err(); err != nil {
		return nil, BlobInfo{}, err
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	b, ok := m.data[id]
	if !ok {
		return nil, BlobInfo{}, ErrBlobNotFound
	}
	return &memReader{Reader: bytes.NewReader(b)}, BlobInfo{Size: int64(len(b)), ModTime: m.mod[id]}, nil
}

// Delete 实现 Store。
func (m *MemStore) Delete(ctx context.Context, id string) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	delete(m.data, id)
	delete(m.mod, id)
	return nil
}

// List 实现 Store。
func (m *MemStore) List(ctx context.Context, fn func(id string, size int64, modTime time.Time) error) error {
	m.mu.Lock()
	ids := make([]string, 0, len(m.data))
	for id := range m.data {
		ids = append(ids, id)
	}
	m.mu.Unlock()
	for _, id := range ids {
		if err := ctx.Err(); err != nil {
			return err
		}
		m.mu.Lock()
		b, ok := m.data[id]
		t := m.mod[id]
		m.mu.Unlock()
		if !ok {
			continue
		}
		if err := fn(id, int64(len(b)), t); err != nil {
			return err
		}
	}
	return nil
}

// memReader 把 bytes.Reader 包成 ReadSeekCloser。
type memReader struct{ *bytes.Reader }

func (r *memReader) Close() error { return nil }
