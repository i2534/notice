package resource

import (
	"sync/atomic"
	"time"
)

// ArchivedMessage 是归档批里参与解引用的最小信息(避免 resource 包依赖 store 包)。
type ArchivedMessage struct {
	ID      uint64
	Content string
}

// Manager 把索引、签名、生命周期与消息侧的引用登记粘起来。
type Manager struct {
	Index        *Index
	Signer       *Signer
	Store        Store
	Lifecycle    *Lifecycle
	WeakRefGrace time.Duration
	tokHash      func(token string) string
}

// NewManager 构造。
func NewManager(ix *Index, sg *Signer, st Store, lc *Lifecycle, weakGrace time.Duration, tokHash func(string) string) *Manager {
	return &Manager{Index: ix, Signer: sg, Store: st, Lifecycle: lc, WeakRefGrace: weakGrace, tokHash: tokHash}
}

// refFailures 累计引用登记失败次数,供指标读取。
var refFailures atomic.Uint64

// RefFailures 返回引用登记失败累计值。
func RefFailures() uint64 { return refFailures.Load() }

func (m *Manager) hash(token string) string {
	if m.tokHash == nil {
		return TokenHash8(token)
	}
	return m.tokHash(token)
}

// BindContentRefs 登记一条消息内容里的全部资源强引用。
// 尽力而为:资源不存在(伪造 URL / 已回收)静默忽略,其它错误计数。
func (m *Manager) BindContentRefs(token string, msgID uint64, content string) {
	if m == nil || m.Index == nil || content == "" {
		return
	}
	tok8 := m.hash(token)
	for _, id := range ExtractIDs(content) {
		if err := m.Index.BindRef(tok8, msgID, id); err != nil {
			if err == ErrResourceNotFound {
				continue
			}
			refFailures.Add(1)
		}
	}
}

// PromoteArchivedRefs 把归档批里的引用从强引用转成弱引用。
// 返回错误时归档作废(消息保留),下一轮重放且幂等。
func (m *Manager) PromoteArchivedRefs(token string, msgs []ArchivedMessage) error {
	if m == nil || m.Index == nil {
		return nil
	}
	tok8 := m.hash(token)
	deadline := time.Now().Add(m.WeakRefGrace).Unix()
	for _, msg := range msgs {
		for _, id := range ExtractIDs(msg.Content) {
			if err := m.Index.PromoteToWeak(tok8, msg.ID, id, deadline); err != nil {
				if err == ErrResourceNotFound {
					continue
				}
				return err
			}
		}
	}
	return nil
}
