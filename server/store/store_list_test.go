package store

import (
	"testing"
	"time"

	"notice-server/badgeropts"
)

// seedMessages 连续保存 n 条同 topic 消息。
func seedMessages(t *testing.T, ts *TokenStore, n int, topic string) {
	t.Helper()
	for i := 0; i < n; i++ {
		if _, err := ts.Save(topic, "t", "c", nil, ""); err != nil {
			t.Fatal(err)
		}
	}
}

// newListStore 创建测试用 TokenStore(归档关闭)。
func newListStore(t *testing.T) *TokenStore {
	t.Helper()
	ts, err := newTokenStore(t.TempDir(), "tok", badgeropts.Params{})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { ts.Close() })
	return ts
}

func TestListFilteredByTopic(t *testing.T) {
	ts := newListStore(t)

	seedMessages(t, ts, 3, "notice/a")
	seedMessages(t, ts, 2, "notice/b")

	res, err := ts.ListFiltered(ListFilter{PageSize: 10, Topic: "notice/a"})
	if err != nil {
		t.Fatal(err)
	}
	if len(res.Messages) != 3 {
		t.Fatalf("topic 精确过滤应得 3 条,实得 %d", len(res.Messages))
	}
	for _, m := range res.Messages {
		if m.Topic != "notice/a" {
			t.Fatalf("topic 精确过滤混入 %q", m.Topic)
		}
	}

	res, err = ts.ListFiltered(ListFilter{PageSize: 10, TopicPrefix: "notice/"})
	if err != nil {
		t.Fatal(err)
	}
	if len(res.Messages) != 5 {
		t.Fatalf("前缀过滤应得 5 条,实得 %d", len(res.Messages))
	}
	for _, m := range res.Messages {
		if len(m.Topic) < len("notice/") || m.Topic[:len("notice/")] != "notice/" {
			t.Fatalf("前缀过滤混入 %q", m.Topic)
		}
	}
}

// TestListFilteredCursorHasNoSkip 21 条消息 page_size=10:恰好 10/10/1,
// 用循环翻完并断言每条只出现一次(含 id=0 的消息)。
func TestListFilteredCursorHasNoSkip(t *testing.T) {
	ts := newListStore(t)

	const total = 21
	var firstID, minID uint64
	ids := map[uint64]bool{}
	for i := 0; i < total; i++ {
		msg, err := ts.Save("notice", "t", "c", nil, "")
		if err != nil {
			t.Fatal(err)
		}
		if i == 0 {
			firstID = msg.ID
		}
		if i == 0 || msg.ID < minID {
			minID = msg.ID
		}
		ids[msg.ID] = true
	}
	if firstID != 0 {
		t.Fatalf("badger 序列首条应为 id=0(本测试依赖该边界),实得 %d", firstID)
	}

	seen := map[uint64]bool{}
	cursor := uint64(0)
	pages := 0
	for page := 0; page < 10; page++ {
		res, err := ts.ListFiltered(ListFilter{BeforeID: cursor, PageSize: 10, MaxScan: -1})
		if err != nil {
			t.Fatal(err)
		}
		pages++
		for _, m := range res.Messages {
			if seen[m.ID] {
				t.Fatalf("重复返回消息 id=%d", m.ID)
			}
			seen[m.ID] = true
		}
		if !res.HasMore {
			break
		}
		cursor = res.NextID
		if cursor == 0 {
			t.Fatal("has_more=true 但 next_id 为 0")
		}
	}
	if pages != 3 {
		t.Fatalf("21 条 / 每页 10 条应翻 3 页,实得 %d", pages)
	}
	if len(seen) != len(ids) {
		t.Fatalf("翻页应见全部 %d 条,实得 %d", len(ids), len(seen))
	}
	if !seen[minID] {
		t.Fatalf("最小 id=%d 的消息未被返回(游标漏 1 条)", minID)
	}
	if !seen[0] {
		t.Fatalf("id=0 的消息未被返回")
	}
}

// TestListFilteredExactlyFullPageHasNoMore 恰好整页且无更多匹配时应 has_more=false,
// 与既有 List 语义保持一致("是否真的还有下一条匹配项")。
func TestListFilteredExactlyFullPageHasNoMore(t *testing.T) {
	ts := newListStore(t)

	seedMessages(t, ts, 10, "notice/hit")
	seedMessages(t, ts, 5, "noise")

	res, err := ts.ListFiltered(ListFilter{PageSize: 10, Topic: "notice/hit", MaxScan: -1})
	if err != nil {
		t.Fatal(err)
	}
	if len(res.Messages) != 10 {
		t.Fatalf("应返回 10 条,实得 %d", len(res.Messages))
	}
	if res.HasMore {
		t.Fatal("恰好整页且无更多匹配时 has_more 应为 false")
	}
}

// TestListFilteredScanCapAllMatch 扫描上限小于页大小时返回部分页,但必须可续翻且不漏。
func TestListFilteredScanCapAllMatch(t *testing.T) {
	ts := newListStore(t)

	seedMessages(t, ts, 30, "notice/hit")

	var ids []uint64
	for _, m := range mustAll(t, ts, "notice/hit") {
		ids = append(ids, m.ID)
	}

	res, err := ts.ListFiltered(ListFilter{PageSize: 10, Topic: "notice/hit", MaxScan: 5})
	if err != nil {
		t.Fatal(err)
	}
	if len(res.Messages) != 5 {
		t.Fatalf("扫描上限 5 且全部命中应返回 5 条部分页,实得 %d", len(res.Messages))
	}
	if !res.HasMore {
		t.Fatal("扫描上限命中时应 has_more=true")
	}
	if res.NextID == 0 {
		t.Fatal("扫描上限命中时应给出非 0 next_id")
	}

	// 续翻:用 next_id 继续,不得漏掉任何一条。
	seen := map[uint64]bool{}
	for _, m := range res.Messages {
		seen[m.ID] = true
	}
	cursor := res.NextID
	for page := 0; page < 20; page++ {
		res, err = ts.ListFiltered(ListFilter{BeforeID: cursor, PageSize: 10, Topic: "notice/hit", MaxScan: 5})
		if err != nil {
			t.Fatal(err)
		}
		for _, m := range res.Messages {
			if seen[m.ID] {
				t.Fatalf("续翻重复返回 id=%d", m.ID)
			}
			seen[m.ID] = true
		}
		if !res.HasMore {
			break
		}
		cursor = res.NextID
	}
	if len(seen) != len(ids) {
		t.Fatalf("续翻应见全部 %d 条,实得 %d", len(ids), len(seen))
	}
}

// TestListFilteredScanCapReturnsPartialPage 扫描上限命中,且该页**非空**
// (命中项比 noise 更新,反向迭代先遇到命中):返回不足一页的部分页且可续翻。
// 空页回退分支见 TestListFilteredScanCapEmptyPageFallback。
func TestListFilteredScanCapReturnsPartialPage(t *testing.T) {
	ts := newListStore(t)

	seedMessages(t, ts, 30, "noise")
	seedMessages(t, ts, 2, "notice/hit")

	// 上限 5 次扫描、每页 10 条:命中数必然不足一页,但必须可续翻。
	res, err := ts.ListFiltered(ListFilter{PageSize: 10, Topic: "notice/hit", MaxScan: 5})
	if err != nil {
		t.Fatal(err)
	}
	if len(res.Messages) != 2 {
		t.Fatalf("命中项在反向迭代最前,该页应非空且有 2 条,实得 %d", len(res.Messages))
	}
	if !res.HasMore {
		t.Fatal("扫描上限命中时应 has_more=true")
	}
	if res.NextID == 0 {
		t.Fatal("扫描上限命中时应给出 next_id 以便续翻")
	}
}

// TestListFilteredScanCapEmptyPageFallback 扫描上限内一条命中都没遇到(命中项比
// noise 更旧)时返回空页:此时只能回退到 lastScanned 作为 next_id,否则客户端无法
// 从空页续翻,会漏掉扫描边界之下的全部命中项。
// 这正是 TestListFilteredScanCapReturnsPartialPage(页面非空)覆盖不到的分支。
func TestListFilteredScanCapEmptyPageFallback(t *testing.T) {
	ts := newListStore(t)

	// 先 seed 命中项(更旧,id 更小),再 seed 足够多 noise:
	// 反向迭代的前 MaxScan 条全是 noise,命中项都在扫描边界之下。
	const hitCount = 2
	hitIDs := map[uint64]bool{}
	for i := 0; i < hitCount; i++ {
		msg, err := ts.Save("notice/hit", "t", "c", nil, "")
		if err != nil {
			t.Fatal(err)
		}
		hitIDs[msg.ID] = true
	}
	seedMessages(t, ts, 12, "noise") // 12 > MaxScan=5,保证首屏被扫描上限截断

	res, err := ts.ListFiltered(ListFilter{PageSize: 10, Topic: "notice/hit", MaxScan: 5})
	if err != nil {
		t.Fatal(err)
	}
	if len(res.Messages) != 0 {
		t.Fatalf("扫描上限内只有 noise 时应返回空页,实得 %d 条", len(res.Messages))
	}
	if !res.HasMore {
		t.Fatal("空页且扫描上限命中时 has_more 应为 true")
	}
	if res.NextID == 0 {
		t.Fatal("空页回退必须给出非 0 next_id,否则客户端无法续翻")
	}

	// 从 next_id 继续翻页,最终必须取到全部命中项,且不重不漏。
	seen := map[uint64]bool{}
	cursor := res.NextID
	pages := 1
	for page := 0; page < 20; page++ {
		next, err := ts.ListFiltered(ListFilter{BeforeID: cursor, PageSize: 10, Topic: "notice/hit", MaxScan: 5})
		if err != nil {
			t.Fatal(err)
		}
		pages++
		for _, m := range next.Messages {
			if seen[m.ID] {
				t.Fatalf("续翻重复返回 id=%d", m.ID)
			}
			seen[m.ID] = true
		}
		if !next.HasMore {
			break
		}
		cursor = next.NextID
		if cursor == 0 {
			t.Fatal("has_more=true 但 next_id 为 0")
		}
	}
	if len(seen) != len(hitIDs) {
		t.Fatalf("续翻应取到全部 %d 条命中,实得 %d", len(hitIDs), len(seen))
	}
	for id := range hitIDs {
		if !seen[id] {
			t.Fatalf("续翻漏掉命中项 id=%d", id)
		}
	}
	if pages < 2 {
		t.Fatalf("空页回退后应至少再翻一页,实得 %d 页", pages)
	}
}

// TestListFilteredDefaultScanCap page_size*10 默认扫描上限:结果正确且可续翻。
func TestListFilteredDefaultScanCap(t *testing.T) {
	ts := newListStore(t)

	for i := 0; i < 60; i++ {
		seedMessages(t, ts, 1, "noise")
		seedMessages(t, ts, 1, "notice/hit")
	}

	res, err := ts.ListFiltered(ListFilter{PageSize: 10, Topic: "notice/hit"})
	if err != nil {
		t.Fatal(err)
	}
	if len(res.Messages) != 10 {
		t.Fatalf("默认扫描上限下应返回整页 10 条,实得 %d", len(res.Messages))
	}
	if !res.HasMore {
		t.Fatal("还有 50 条命中,has_more 应为 true")
	}
	if res.NextID == 0 {
		t.Fatal("应给出非 0 next_id")
	}
}

func TestListFilteredTimeRangeUsesStoredTimestamp(t *testing.T) {
	ts := newListStore(t)

	seedMessages(t, ts, 3, "notice")

	// 收集入库时间(Message.Timestamp,服务端时间),用于构造精确边界。
	first, err := ts.ListFiltered(ListFilter{PageSize: 10})
	if err != nil {
		t.Fatal(err)
	}
	if len(first.Messages) != 3 {
		t.Fatalf("应有 3 条,实得 %d", len(first.Messages))
	}
	// 返回顺序为 id 倒序:Messages[0] 最新,Messages[2] 最旧。
	times := make([]time.Time, 3)
	for i, m := range first.Messages {
		times[i] = m.Timestamp
	}
	oldest, middle, newest := times[2], times[1], times[0]

	future := time.Now().Add(time.Hour)
	res, err := ts.ListFiltered(ListFilter{PageSize: 10, Since: &future})
	if err != nil {
		t.Fatal(err)
	}
	if len(res.Messages) != 0 {
		t.Fatalf("未来起点应过滤掉全部,实得 %d", len(res.Messages))
	}

	past := time.Now().Add(-time.Hour)
	res, err = ts.ListFiltered(ListFilter{PageSize: 10, Since: &past})
	if err != nil {
		t.Fatal(err)
	}
	if len(res.Messages) != 3 {
		t.Fatalf("过去起点应保留全部,实得 %d", len(res.Messages))
	}

	// 闭区间上界:messages 的 Timestamp 早于 until 时必然被包含。
	beforeAll := oldest.Add(-time.Second)
	res, err = ts.ListFiltered(ListFilter{PageSize: 10, Until: &beforeAll})
	if err != nil {
		t.Fatal(err)
	}
	if len(res.Messages) != 0 {
		t.Fatalf("until 早于全部入库时间应过滤掉全部,实得 %d", len(res.Messages))
	}

	atMiddle := middle
	res, err = ts.ListFiltered(ListFilter{PageSize: 10, Until: &atMiddle})
	if err != nil {
		t.Fatal(err)
	}
	if n := len(res.Messages); n < 2 || n > 3 {
		t.Fatalf("until=中间条入库时间应包含中间条(闭区间),实得 %d 条", n)
	}
	for _, m := range res.Messages {
		if m.Timestamp.After(atMiddle) {
			t.Fatalf("until 过滤返回了超界消息: %v > %v", m.Timestamp, atMiddle)
		}
	}

	// 与客户端报文 timestamp 无关:该字段不在 Message 上,过滤只读入库时间。
	// 组合上下界(闭区间)应包含中间一条。
	res, err = ts.ListFiltered(ListFilter{PageSize: 10, Since: &middle, Until: &newest})
	if err != nil {
		t.Fatal(err)
	}
	if len(res.Messages) < 1 {
		t.Fatalf("闭区间 [middle,newest] 至少应含 1 条,实得 %d", len(res.Messages))
	}
	for _, m := range res.Messages {
		if m.Timestamp.Before(middle) || m.Timestamp.After(newest) {
			t.Fatalf("闭区间过滤返回越界消息: %v", m.Timestamp)
		}
	}
}

// TestListFilteredBeforeIDExclusive before_id 为排除式。
func TestListFilteredBeforeIDExclusive(t *testing.T) {
	ts := newListStore(t)

	seedMessages(t, ts, 3, "notice")
	all, err := ts.ListFiltered(ListFilter{PageSize: 10})
	if err != nil {
		t.Fatal(err)
	}
	cursorID := all.Messages[0].ID

	res, err := ts.ListFiltered(ListFilter{BeforeID: cursorID, PageSize: 10})
	if err != nil {
		t.Fatal(err)
	}
	for _, m := range res.Messages {
		if m.ID >= cursorID {
			t.Fatalf("before_id 应排除自身及更新消息,却返回 id=%d (cursor=%d)", m.ID, cursorID)
		}
	}
	if len(res.Messages) != 2 {
		t.Fatalf("排除最新一条后应剩 2 条,实得 %d", len(res.Messages))
	}
}

// TestManagerListFiltered Manager 委托与禁用状态。
func TestManagerListFiltered(t *testing.T) {
	dir := t.TempDir()

	m := NewManager(dir, true, badgeropts.Params{})
	ts, err := m.GetStore("tok")
	if err != nil {
		t.Fatal(err)
	}
	defer m.Close()

	seedMessages(t, ts, 4, "notice/a")
	seedMessages(t, ts, 1, "notice/b")

	res, err := m.ListFiltered("tok", ListFilter{PageSize: 10, Topic: "notice/a"})
	if err != nil {
		t.Fatal(err)
	}
	if len(res.Messages) != 4 {
		t.Fatalf("Manager.ListFiltered 应得 4 条,实得 %d", len(res.Messages))
	}

	off := NewManager(t.TempDir(), false, badgeropts.Params{})
	defer off.Close()
	res, err = off.ListFiltered("tok", ListFilter{PageSize: 7, Topic: "notice/a"})
	if err != nil {
		t.Fatal(err)
	}
	if len(res.Messages) != 0 {
		t.Fatalf("禁用状态应返回空,实得 %d", len(res.Messages))
	}
	if res.PageSize != 7 {
		t.Fatalf("禁用状态应回显 page_size=7,实得 %d", res.PageSize)
	}
}

// TestListFilteredArchivedUpto 断言 CursorResult.ArchivedUpto 来自 P2 的
// TokenStore.archivedUpto(归档删除后应有值,未归档为 0)。
func TestListFilteredArchivedUpto(t *testing.T) {
	ts, err := newTokenStoreWithArchive(t.TempDir(), "tok", badgeropts.Params{}, ArchiveConfig{
		Enabled:     true,
		MaxPerToken: 2,
		BatchSize:   2,
	})
	if err != nil {
		t.Fatal(err)
	}
	defer ts.Close()

	seedMessages(t, ts, 6, "notice")

	deadline := time.Now().Add(5 * time.Second)
	for ts.Count() > 2 || ts.ArchivedUpto() == 0 {
		if time.Now().After(deadline) {
			t.Fatalf("等待归档超时: count=%d archivedUpto=%d", ts.Count(), ts.ArchivedUpto())
		}
		time.Sleep(10 * time.Millisecond)
	}
	want := ts.ArchivedUpto()

	res, err := ts.ListFiltered(ListFilter{PageSize: 10, MaxScan: -1})
	if err != nil {
		t.Fatal(err)
	}
	if res.ArchivedUpto != want {
		t.Fatalf("ArchivedUpto 应来自 TokenStore.archivedUpto: 期望 %d,实得 %d", want, res.ArchivedUpto)
	}
	if res.ArchivedUpto == 0 {
		t.Fatal("归档后 ArchivedUpto 不应为 0")
	}

	// 委托路径(旧 List)同样应带上 ArchivedUpto。
	legacy, err := ts.List(0, 10)
	if err != nil {
		t.Fatal(err)
	}
	if legacy.ArchivedUpto != want {
		t.Fatalf("List 委托后也应带 ArchivedUpto: 期望 %d,实得 %d", want, legacy.ArchivedUpto)
	}
}

// mustAll 用不受扫描上限影响的查询取出某 topic 的全部消息。
func mustAll(t *testing.T, ts *TokenStore, topic string) []Message {
	t.Helper()
	res, err := ts.ListFiltered(ListFilter{PageSize: 100, Topic: topic, MaxScan: -1})
	if err != nil {
		t.Fatal(err)
	}
	return res.Messages
}
