package store

import (
	"context"
	"crypto/sha256"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"errors"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/dgraph-io/badger/v4"

	"notice-server/badgeropts"
)

const (
	// storeDirName 存储目录名
	storeDirName = "store"
)

// ErrTokenCollision token 碰撞错误
var ErrTokenCollision = errors.New("token 碰撞：该存储目录已被其他 token 占用")

// ArchiveConfig 消息历史归档配置。
type ArchiveConfig struct {
	Enabled     bool
	MaxPerToken uint64
	BatchSize   int // <=0 时使用默认 1000
	// OnArchive 在"归档文件已落盘、消息尚未删除"时调用。
	// 返回错误时归档作废:消息保留,下一轮重放。
	OnArchive func(token string, msgs []Message) error
}

const defaultArchiveBatchSize = 1000

// Message 存储的消息结构
type Message struct {
	ID        uint64    `json:"id"`
	Topic     string    `json:"topic"`
	Title     string    `json:"title"`
	Content   string    `json:"content"`
	Extra     any       `json:"extra,omitempty"`
	Client    string    `json:"client,omitempty"` // 发送端标识:web / android / cli / crons…;老记录无此字段
	Timestamp time.Time `json:"timestamp"`
}

// CursorResult 游标分页结果
type CursorResult struct {
	Messages []Message `json:"messages"`
	Total    int       `json:"total"`
	PageSize int       `json:"page_size"`
	HasMore  bool      `json:"has_more"`
	NextID   uint64    `json:"next_id,omitempty"`
	// ArchivedUpto 该 token 已归档的最大消息 id(未归档为 0),来自 TokenStore.archivedUpto。
	ArchivedUpto uint64 `json:"archived_upto,omitempty"`
}

// tokenHash 计算 token 的 hash（32 字符，用作文件夹名）
// 使用 128 位 hash，碰撞概率极低（需要约 2^64 个 token 才有 50% 碰撞概率）
func tokenHash(token string) string {
	h := sha256.Sum256([]byte(token))
	return hex.EncodeToString(h[:16]) // 16 字节 = 128 位 = 32 字符
}

// tokenPath 生成分层的存储路径
// 使用 hash 的前 2 字符作为第一层目录，避免单个目录下文件过多
// 例如: hash="a1b2c3..." -> "a1/a1b2c3..."
func tokenPath(basePath, hash string) string {
	if len(hash) < 2 {
		return filepath.Join(basePath, hash)
	}
	return filepath.Join(basePath, hash[:2], hash)
}

// ============== TokenStore: 单个 token 的存储 ==============

// TokenStore 单个 token 的消息存储
type TokenStore struct {
	db      *badger.DB
	seq     *badger.Sequence
	token   string // 存储原始 token，用于验证
	path    string // 该 token 的存储根目录（归档文件放在其 archive/ 子目录）
	archive ArchiveConfig
	count   uint64
	mu      sync.RWMutex

	// 归档 worker 的生命周期与协调字段(见 archiveWorker 与 Close)。
	archiving    atomic.Bool
	gcRunning    atomic.Bool // 防止并发触发 RunValueLogGC（badger 同时只允许一个 GC）
	failures     atomic.Uint64
	archivedUpto atomic.Uint64
	archived     atomic.Uint64 // 累计归档条数,只增(与 archivedUpto 语义不同)
	trigger      chan struct{}
	ctx          context.Context
	cancel       context.CancelFunc
	wg           sync.WaitGroup
}

// newTokenStore 创建单个 token 的存储（归档关闭，保留既有签名）。
func newTokenStore(path string, token string, bp badgeropts.Params) (*TokenStore, error) {
	return newTokenStoreWithArchive(path, token, bp, ArchiveConfig{})
}

// newTokenStoreWithArchive 创建单个 token 的存储，并带上归档配置。
func newTokenStoreWithArchive(path string, token string, bp badgeropts.Params, ac ArchiveConfig) (*TokenStore, error) {
	opts := badgeropts.Options(path, bp)

	db, err := badger.Open(opts)
	if err != nil {
		return nil, err
	}

	// 验证或设置 token
	var storedToken string
	err = db.View(func(txn *badger.Txn) error {
		item, err := txn.Get([]byte("meta:token"))
		if err != nil {
			return err
		}
		return item.Value(func(val []byte) error {
			storedToken = string(val)
			return nil
		})
	})

	if err == badger.ErrKeyNotFound {
		// 首次创建，保存 token
		err = db.Update(func(txn *badger.Txn) error {
			return txn.Set([]byte("meta:token"), []byte(token))
		})
		if err != nil {
			db.Close()
			return nil, err
		}
	} else if err != nil {
		db.Close()
		return nil, err
	} else if storedToken != token {
		// token 不匹配，发生碰撞
		db.Close()
		return nil, ErrTokenCollision
	}

	seq, err := db.GetSequence([]byte("seq:msg"), 100)
	if err != nil {
		db.Close()
		return nil, err
	}

	ts := &TokenStore{
		db:      db,
		seq:     seq,
		token:   token,
		path:    path,
		archive: ac,
	}
	if ts.archive.BatchSize <= 0 {
		ts.archive.BatchSize = defaultArchiveBatchSize
	}

	// 先接好 worker 的生命周期与唤醒通道,再校正计数,最后做一次启动检查:
	// 启动即超限(例如上限被调小)时立刻收敛。
	ts.ctx, ts.cancel = context.WithCancel(context.Background())
	ts.trigger = make(chan struct{}, 1)
	if ts.archive.Enabled && ts.archive.MaxPerToken > 0 {
		ts.wg.Add(1)
		go ts.archiveWorker()
	}
	ts.loadCount()
	ts.maybeArchive()

	return ts, nil
}

// loadCount 始终以实际条数校正 meta:count（容忍历史遗留的不一致）。
func (ts *TokenStore) loadCount() {
	actual := ts.countMessages()
	ts.mu.Lock()
	ts.count = actual
	ts.mu.Unlock()
	ts.saveCount()

	// 恢复归档边界：崩溃/重启后 archived_upto 不能归零
	_ = ts.db.View(func(txn *badger.Txn) error {
		item, err := txn.Get([]byte("meta:archived_upto"))
		if err != nil {
			return nil
		}
		return item.Value(func(val []byte) error {
			if len(val) == 8 {
				ts.archivedUpto.Store(binary.BigEndian.Uint64(val))
			}
			return nil
		})
	})
}

func (ts *TokenStore) countMessages() uint64 {
	var count uint64
	ts.db.View(func(txn *badger.Txn) error {
		opts := badger.DefaultIteratorOptions
		opts.PrefetchValues = false
		it := txn.NewIterator(opts)
		defer it.Close()

		prefix := []byte("msg:")
		for it.Seek(prefix); it.ValidForPrefix(prefix); it.Next() {
			count++
		}
		return nil
	})
	return count
}

func (ts *TokenStore) saveCount() {
	ts.mu.RLock()
	count := ts.count
	ts.mu.RUnlock()

	buf := make([]byte, 8)
	binary.BigEndian.PutUint64(buf, count)
	_ = ts.db.Update(func(txn *badger.Txn) error {
		return txn.Set([]byte("meta:count"), buf)
	})
}

func (ts *TokenStore) makeKey(id uint64) []byte {
	key := make([]byte, 12)
	copy(key, "msg:")
	binary.BigEndian.PutUint64(key[4:], id)
	return key
}

// Save 保存消息
func (ts *TokenStore) Save(topic, title, content string, extra any, client string) (*Message, error) {
	id, err := ts.seq.Next()
	if err != nil {
		return nil, err
	}

	msg := &Message{
		ID:        id,
		Topic:     topic,
		Title:     title,
		Content:   content,
		Extra:     extra,
		Client:    client,
		Timestamp: time.Now(),
	}

	data, err := json.Marshal(msg)
	if err != nil {
		return nil, err
	}

	err = ts.db.Update(func(txn *badger.Txn) error {
		return txn.Set(ts.makeKey(id), data)
	})
	if err != nil {
		return nil, err
	}

	ts.mu.Lock()
	ts.count++
	count := ts.count
	ts.mu.Unlock()

	if count%100 == 0 {
		go ts.saveCount()
	}

	ts.maybeArchive()

	return msg, nil
}

// ListFilter /messages 查询条件;空字段表示不过滤。
type ListFilter struct {
	BeforeID    uint64     // 排除式游标:只返回 id 严格小于该值的消息
	PageSize    int        // 每页条数,<1 取 20,>100 取 100
	Topic       string     // topic 精确匹配
	TopicPrefix string     // topic 前缀匹配
	Since       *time.Time // 入库时间下界(闭区间)
	Until       *time.Time // 入库时间上界(闭区间)
	MaxScan     int        // 扫描上限:0=page_size*10;<0=不限制
}

// match 过滤条件:topic 精确、topic 前缀、以及入库时间闭区间。
// 时间基准是 Message.Timestamp(服务端入库时间),与报文里的客户端时间无关。
func (f ListFilter) match(m *Message) bool {
	if f.Topic != "" && m.Topic != f.Topic {
		return false
	}
	if f.TopicPrefix != "" && !strings.HasPrefix(m.Topic, f.TopicPrefix) {
		return false
	}
	if f.Since != nil && m.Timestamp.Before(*f.Since) {
		return false
	}
	if f.Until != nil && m.Timestamp.After(*f.Until) {
		return false
	}
	return true
}

// msgKeyID 从 "msg:"+8 字节大端 id 的 key 里取出 id;key 形态异常时返回 false。
func msgKeyID(key []byte) (uint64, bool) {
	if len(key) < 12 {
		return 0, false
	}
	return binary.BigEndian.Uint64(key[4:]), true
}

// ListFiltered 反向游标查询,支持 topic/时间过滤与扫描上限。
//
// 游标语义(与既有 List 完全一致):
//   - before_id 为排除式:只返回 id 严格小于它的消息;
//   - has_more 由"是否真的还有下一条匹配项"决定,绝不拿 id 数值当哨兵
//     (id 从 0 起,第 pageSize+1 项的 id 可能就是 0);
//   - 正常翻页时 next_id = 最后一个返回项的 id;
//   - 命中扫描上限时允许返回不足一页的部分页并置 has_more=true,并给出可续翻的
//     next_id:该页非空时取最后一个返回项(未扫描项的 id 必然小于已扫描边界,
//     不会因此被跳过),该页为空时只能取最后扫描到的 key(否则无法给出非 0 游标)。
func (ts *TokenStore) ListFiltered(f ListFilter) (*CursorResult, error) {
	pageSize := f.PageSize
	if pageSize < 1 {
		pageSize = 20
	}
	if pageSize > 100 {
		pageSize = 100
	}
	limit := f.MaxScan
	if limit == 0 {
		limit = pageSize * 10
	}

	ts.mu.RLock()
	total := int(ts.count)
	ts.mu.RUnlock()

	var messages []Message
	var nextID, lastScanned uint64
	scanned := 0
	hasMore := false

	err := ts.db.View(func(txn *badger.Txn) error {
		opts := badger.DefaultIteratorOptions
		opts.Reverse = true

		it := txn.NewIterator(opts)
		defer it.Close()

		prefix := []byte("msg:")

		if f.BeforeID > 0 {
			it.Seek(ts.makeKey(f.BeforeID))
			// 反向迭代 Seek 落在 <= before_id 的最大 key 上:
			// 仅当恰好命中游标本身时才需要跳过;游标已被归档删除时不能跳。
			if it.ValidForPrefix(prefix) {
				if id, ok := msgKeyID(it.Item().Key()); ok && id == f.BeforeID {
					it.Next()
				}
			}
		} else {
			it.Seek(append(prefix, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF))
		}

		for ; it.ValidForPrefix(prefix); it.Next() {
			if limit > 0 && scanned >= limit {
				// 扫描上限命中:还有没检查过的条目(否则迭代已自然结束)。
				// 返回部分页并置 has_more=true;未扫描项的 id 都小于已扫描边界
				// lastScanned,故用最后一个返回项作为游标也不会漏数据。
				hasMore = true
				if len(messages) > 0 {
					nextID = messages[len(messages)-1].ID
				} else {
					nextID = lastScanned
				}
				break
			}
			scanned++

			item := it.Item()
			if id, ok := msgKeyID(item.Key()); ok {
				lastScanned = id
			}
			var m Message
			if err := item.Value(func(v []byte) error { return json.Unmarshal(v, &m) }); err != nil {
				return err
			}
			if !f.match(&m) {
				continue
			}
			if len(messages) == pageSize {
				// 已满一页且又命中一条:证实还有下一条匹配项。
				hasMore = true
				nextID = messages[len(messages)-1].ID
				break
			}
			messages = append(messages, m)
		}

		return nil
	})
	if err != nil {
		return nil, err
	}

	archivedUpto := ts.archivedUpto.Load()

	return &CursorResult{
		Messages:     messages,
		Total:        total,
		PageSize:     pageSize,
		HasMore:      hasMore,
		NextID:       nextID,
		ArchivedUpto: archivedUpto,
	}, nil
}

// List 游标分页查询(保留既有签名,委托 ListFiltered;MaxScan<0 表示不限制扫描,
// 与改造前逐条扫描到 pageSize+1 的行为一致)。
func (ts *TokenStore) List(beforeID uint64, pageSize int) (*CursorResult, error) {
	return ts.ListFiltered(ListFilter{BeforeID: beforeID, PageSize: pageSize, MaxScan: -1})
}

// Count 获取消息总数
func (ts *TokenStore) Count() int {
	ts.mu.RLock()
	defer ts.mu.RUnlock()
	return int(ts.count)
}

// Close 关闭存储。必须先 cancel 归档 worker 并等它退出,再释放 seq/写 meta/关库,
// 否则 worker 可能在 db.Close 之后继续访问,造成 use-after-close。
func (ts *TokenStore) Close() error {
	if ts.cancel != nil {
		ts.cancel()
	}
	ts.wg.Wait()
	if ts.seq != nil {
		ts.seq.Release()
	}
	ts.saveCount()
	if ts.db != nil {
		return ts.db.Close()
	}
	return nil
}

// ============== Manager: 管理所有 token 的存储 ==============

// Manager 管理多个 token 的存储
type Manager struct {
	basePath     string
	enabled      bool
	badgerParams badgeropts.Params
	archive      ArchiveConfig
	// archiveHook 由 SetArchiveHook 注入,在 token 存储首次创建时合入 ArchiveConfig。
	archiveHook func(token string, msgs []Message) error
	stores      map[string]*TokenStore // hash -> store
	mu          sync.RWMutex
}

// SetArchiveHook 注入归档回调;必须在任何 token 存储被创建(即 broker 启动)之前调用。
func (m *Manager) SetArchiveHook(h func(token string, msgs []Message) error) {
	m.archiveHook = h
}

// NewManager 创建存储管理器；badgerParams 为零值时使用 badgeropts 内置低内存默认。
// 归档关闭，保留既有签名，既有调用点零改动。
func NewManager(path string, enabled bool, badgerParams badgeropts.Params) *Manager {
	return NewManagerWithArchive(path, enabled, badgerParams, ArchiveConfig{})
}

// NewManagerWithArchive 带归档配置创建存储管理器。
func NewManagerWithArchive(path string, enabled bool, badgerParams badgeropts.Params, archive ArchiveConfig) *Manager {
	return &Manager{
		basePath:     filepath.Join(path, storeDirName),
		enabled:      enabled,
		badgerParams: badgerParams,
		archive:      archive,
		stores:       make(map[string]*TokenStore),
	}
}

// GetStore 获取或创建 token 的存储
func (m *Manager) GetStore(token string) (*TokenStore, error) {
	if !m.enabled {
		return nil, nil
	}

	hash := tokenHash(token)

	m.mu.RLock()
	ts, ok := m.stores[hash]
	m.mu.RUnlock()

	if ok {
		return ts, nil
	}

	m.mu.Lock()
	defer m.mu.Unlock()

	// 双重检查
	if ts, ok = m.stores[hash]; ok {
		return ts, nil
	}

	// 创建新的存储（分层路径）
	path := tokenPath(m.basePath, hash)
	ac := m.archive
	ac.OnArchive = m.archiveHook
	ts, err := newTokenStoreWithArchive(path, token, m.badgerParams, ac)
	if err != nil {
		return nil, err
	}

	m.stores[hash] = ts
	return ts, nil
}

// Save 保存消息（便捷方法）
func (m *Manager) Save(token, topic, title, content string, extra any, client string) (*Message, error) {
	if !m.enabled {
		return nil, nil
	}

	ts, err := m.GetStore(token)
	if err != nil {
		return nil, err
	}
	if ts == nil {
		return nil, nil
	}

	return ts.Save(topic, title, content, extra, client)
}

// List 查询消息（便捷方法）
func (m *Manager) List(token string, beforeID uint64, pageSize int) (*CursorResult, error) {
	if !m.enabled {
		return &CursorResult{
			Messages: []Message{},
			PageSize: pageSize,
		}, nil
	}

	ts, err := m.GetStore(token)
	if err != nil {
		return nil, err
	}
	if ts == nil {
		return &CursorResult{
			Messages: []Message{},
			PageSize: pageSize,
		}, nil
	}

	return ts.List(beforeID, pageSize)
}

// ListFiltered 查询 token 的消息(带过滤);禁用或 token 不存在时返回空页。
func (m *Manager) ListFiltered(token string, f ListFilter) (*CursorResult, error) {
	if !m.enabled {
		return &CursorResult{Messages: []Message{}, PageSize: f.PageSize}, nil
	}

	ts, err := m.GetStore(token)
	if err != nil {
		return nil, err
	}
	if ts == nil {
		return &CursorResult{Messages: []Message{}, PageSize: f.PageSize}, nil
	}

	return ts.ListFiltered(f)
}

// Count 获取消息总数（便捷方法）
func (m *Manager) Count(token string) int {
	if !m.enabled {
		return 0
	}

	m.mu.RLock()
	hash := tokenHash(token)
	ts, ok := m.stores[hash]
	m.mu.RUnlock()

	if !ok {
		return 0
	}
	return ts.Count()
}

// ArchivedTotal 汇总所有 token 的累计已归档条数；stores 为空时返回 0。
func (m *Manager) ArchivedTotal() uint64 {
	m.mu.RLock()
	defer m.mu.RUnlock()
	var total uint64
	for _, ts := range m.stores {
		total += ts.Archived()
	}
	return total
}

// ArchiveFailuresTotal 汇总所有 token 的累计归档失败次数；stores 为空时返回 0。
func (m *Manager) ArchiveFailuresTotal() uint64 {
	m.mu.RLock()
	defer m.mu.RUnlock()
	var total uint64
	for _, ts := range m.stores {
		total += ts.ArchiveFailures()
	}
	return total
}

// Close 关闭所有存储
func (m *Manager) Close() error {
	m.mu.Lock()
	defer m.mu.Unlock()

	for _, ts := range m.stores {
		ts.Close()
	}
	m.stores = make(map[string]*TokenStore)
	return nil
}

// IsEnabled 是否启用
func (m *Manager) IsEnabled() bool {
	return m.enabled
}
