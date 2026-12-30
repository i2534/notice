package resource

import (
	"time"

	"github.com/dgraph-io/badger/v4"
)

// Rewriter 负责在读出口把内容里的资源 URL 换成当前访问窗口的签名。
//
// 语义(spec §9.7):
//   - 只重签本服务的 /api/res/... 片段,未知 id 与不可解析片段原样保留;
//   - 剩余窗口不足 advance 时才推进,推进是"资源级状态",一次事务批量完成;
//   - 推进会让已发出的旧 URL 失效——这是刻意的,客户端下次拉取即恢复;
//   - 库里的 content 不被修改,替换只发生在响应里。
type Rewriter struct {
	ix      *Index
	sg      *Signer
	advance time.Duration
	expiry  time.Duration
	now     func() time.Time
}

// NewRewriter 构造重写器。advance 为触发推进的剩余窗口阈值,expiry 为推进后的窗口长度。
func NewRewriter(ix *Index, sg *Signer, advance, expiry time.Duration) *Rewriter {
	return &Rewriter{ix: ix, sg: sg, advance: advance, expiry: expiry, now: time.Now}
}

// Rewrite 把 content 里本服务的资源 URL 重签;未知 id / 不可解析片段原样保留。
func (rw *Rewriter) Rewrite(content, baseURL string) string {
	if rw == nil || rw.ix == nil || rw.sg == nil || content == "" {
		return content
	}
	ids := ExtractIDs(content)
	if len(ids) == 0 {
		return content
	}
	now := rw.now()
	metas := make(map[string]Meta, len(ids))
	var needAdvance []string
	for _, id := range ids {
		m, err := rw.ix.Get(id)
		if err != nil {
			continue // 未知 id(伪造 / 已回收):原样保留
		}
		metas[id] = m
		if time.Unix(m.AccessExpiresAt, 0).Sub(now) < rw.advance {
			needAdvance = append(needAdvance, id)
		}
	}
	if len(needAdvance) > 0 {
		newExp := now.Add(rw.expiry).Unix()
		// 一次事务批量推进;失败时本次仍用旧窗口签发(下次拉取会再试)
		if err := rw.ix.AdvanceWindows(needAdvance, newExp); err == nil {
			for _, id := range needAdvance {
				m := metas[id]
				m.AccessExpiresAt = newExp
				metas[id] = m
			}
		}
	}
	return RewriteURLs(content, func(id, ext string) (string, bool) {
		m, ok := metas[id]
		if !ok {
			return "", false
		}
		u, err := rw.sg.SignURL(baseURL, id, time.Unix(m.AccessExpiresAt, 0), ext)
		if err != nil {
			return "", false
		}
		return u, true
	})
}

// AdvanceWindows 在同一事务内批量推进访问窗口(慢于 newExp 的才写,幂等)。
// 放在本文件而非 index.go:同包,且与重写语义同源,便于一起阅读。
func (ix *Index) AdvanceWindows(ids []string, newExp int64) error {
	if ix == nil || len(ids) == 0 {
		return nil
	}
	return ix.updateWithRetry(func(txn *badger.Txn) error {
		for _, id := range ids {
			m, err := readMeta(txn, id)
			if err != nil {
				if err == ErrResourceNotFound {
					continue // 期间被回收:跳过,不影响其它 id
				}
				return err
			}
			if newExp <= m.AccessExpiresAt {
				continue
			}
			m.AccessExpiresAt = newExp
			if err := writeMeta(txn, m); err != nil {
				return err
			}
		}
		return nil
	})
}
