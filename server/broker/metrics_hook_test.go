package broker

import (
	"testing"
	"time"

	mqtt "github.com/mochi-mqtt/server/v2"
	"github.com/mochi-mqtt/server/v2/packets"

	"notice-server/badgeropts"
	"notice-server/ratelimit"
	"notice-server/store"
)

type fakeSink struct {
	published     int
	stored        int
	authFailures  int
	rateLimitHits int
	aclDirections []string
}

func (f *fakeSink) AuthFailure(string)    { f.authFailures++ }
func (f *fakeSink) RateLimitBlock(string) { f.rateLimitHits++ }
func (f *fakeSink) ACLViolation(direction string) {
	f.aclDirections = append(f.aclDirections, direction)
}
func (f *fakeSink) MessagePublished() { f.published++ }
func (f *fakeSink) MessageStored()    { f.stored++ }

func TestMetricsHookSkipsDollarTopics(t *testing.T) {
	sink := &fakeSink{}
	h := &MetricsHook{sink: sink}
	if _, err := h.OnPublish(nil, packets.Packet{TopicName: "$notice/ping"}); err != nil {
		t.Fatal(err)
	}
	if sink.published != 0 {
		t.Fatalf("$ 主题不应计入 published = %d", sink.published)
	}
	if _, err := h.OnPublish(nil, packets.Packet{TopicName: "notice/a"}); err != nil {
		t.Fatal(err)
	}
	if sink.published != 1 {
		t.Fatalf("published = %d, want 1", sink.published)
	}
}

// TestMetricsHookSkipsRetransmit 重传包(DUP=1)不计入 published,非重传对照计 1。
func TestMetricsHookSkipsRetransmit(t *testing.T) {
	sink := &fakeSink{}
	h := &MetricsHook{sink: sink}

	retransmit := packets.Packet{TopicName: "notice/a"}
	retransmit.FixedHeader.Dup = true
	if _, err := h.OnPublish(nil, retransmit); err != nil {
		t.Fatal(err)
	}
	if sink.published != 0 {
		t.Fatalf("重传(DUP=1)不应计入 published = %d", sink.published)
	}

	first := packets.Packet{TopicName: "notice/a"}
	first.FixedHeader.Dup = false
	if _, err := h.OnPublish(nil, first); err != nil {
		t.Fatal(err)
	}
	if sink.published != 1 {
		t.Fatalf("非重传 published = %d, want 1", sink.published)
	}
}

// TestMetricsHookNilSink 未注入 sink 时不应 panic。
func TestMetricsHookNilSink(t *testing.T) {
	h := &MetricsHook{}
	if _, err := h.OnPublish(nil, packets.Packet{TopicName: "notice/a"}); err != nil {
		t.Fatal(err)
	}
}

// TestAuthHookRecordsAuthFailure 认证失败计一次 auth_failures。
func TestAuthHookRecordsAuthFailure(t *testing.T) {
	sink := &fakeSink{}
	h := &AuthHook{token: "good", metrics: sink}
	cl := &mqtt.Client{ID: "c1"}
	cl.Net.Remote = "10.0.0.1:1234"

	ok := h.OnConnectAuthenticate(cl, packets.Packet{Connect: packets.ConnectParams{Username: []byte("bad")}})
	if ok {
		t.Fatal("错误 token 应认证失败")
	}
	if sink.authFailures != 1 {
		t.Fatalf("auth_failures = %d, want 1", sink.authFailures)
	}
}

// TestAuthHookRecordsRateLimitBlock 命中限流拒绝时计一次 rate_limit_blocks,
// 且不再计入 auth_failures(与 HTTP 侧 401/429 互斥口径一致)。
func TestAuthHookRecordsRateLimitBlock(t *testing.T) {
	limiter := ratelimit.New(ratelimit.Config{MaxFailures: 1, BlockTime: time.Minute, WindowTime: time.Minute})
	// recordFailureLocked 首次失败只建记录,第二次才置 blockedAt(MaxFailures=1)
	limiter.RecordFailure("10.0.0.2", "bad")
	limiter.RecordFailure("10.0.0.2", "bad")

	sink := &fakeSink{}
	h := &AuthHook{token: "good", limiter: limiter, metrics: sink}
	cl := &mqtt.Client{ID: "c2"}
	cl.Net.Remote = "10.0.0.2:1234"

	ok := h.OnConnectAuthenticate(cl, packets.Packet{Connect: packets.ConnectParams{Username: []byte("good")}})
	if ok {
		t.Fatal("限流期内正确 token 也应被拒")
	}
	if sink.rateLimitHits != 1 {
		t.Fatalf("rate_limit_blocks = %d, want 1", sink.rateLimitHits)
	}
	if sink.authFailures != 0 {
		t.Fatalf("限流拦截不应同时计入 auth_failures = %d", sink.authFailures)
	}
}

// TestAuthHookRecordsACLViolation 观察模式下 !allowed 仍按 direction 计数(read/write)。
func TestAuthHookRecordsACLViolation(t *testing.T) {
	acl, dropped := NewACL([]string{"notice"}, []string{"notice"}, []string{"$SYS"})
	if len(dropped) != 0 {
		t.Fatalf("unexpected dropped: %v", dropped)
	}
	sink := &fakeSink{}
	h := &AuthHook{acl: acl, enforce: false, metrics: sink}

	if !h.OnACLCheck(nil, "$SYS/broker", true) {
		t.Fatal("观察模式应放行写违规")
	}
	if !h.OnACLCheck(nil, "$SYS/broker", false) {
		t.Fatal("观察模式应放行读违规")
	}
	if !h.OnACLCheck(nil, "notice/a", true) {
		t.Fatal("允许的主题不应被拦")
	}
	if len(sink.aclDirections) != 2 || sink.aclDirections[0] != "write" || sink.aclDirections[1] != "read" {
		t.Fatalf("acl directions = %v, want [write read]", sink.aclDirections)
	}
}

// TestMessageStoreHookRecordsStored 入库成功计一次 stored,$ 主题与失败不计。
func TestMessageStoreHookRecordsStored(t *testing.T) {
	manager := store.NewManager(t.TempDir(), true, badgeropts.Params{})
	defer manager.Close()

	sink := &fakeSink{}
	h := &MessageStoreHook{manager: manager, token: "tok", metrics: sink}

	pk := packets.Packet{TopicName: "notice/a", Payload: []byte(`{"title":"t","content":"c"}`)}
	if _, err := h.OnPublish(nil, pk); err != nil {
		t.Fatal(err)
	}
	if sink.stored != 1 {
		t.Fatalf("stored = %d, want 1", sink.stored)
	}

	if _, err := h.OnPublish(nil, packets.Packet{TopicName: "$SYS/broker", Payload: []byte("x")}); err != nil {
		t.Fatal(err)
	}
	if sink.stored != 1 {
		t.Fatalf("$ 主题不应计入 stored = %d", sink.stored)
	}
}

// TestMessageStoreHookSkipsDuplicatePublish 重传包(DUP=1)不得重复入库，也不注入新的服务端 id。
func TestMessageStoreHookSkipsDuplicatePublish(t *testing.T) {
	manager := store.NewManager(t.TempDir(), true, badgeropts.Params{})
	defer manager.Close()

	sink := &fakeSink{}
	h := &MessageStoreHook{manager: manager, token: "tok", metrics: sink}
	payload := []byte(`{"title":"t","content":"c"}`)

	first := packets.Packet{TopicName: "notice/a", Payload: append([]byte(nil), payload...)}
	out, err := h.OnPublish(nil, first)
	if err != nil {
		t.Fatal(err)
	}
	if sink.stored != 1 {
		t.Fatalf("首次发布应入库: stored = %d", sink.stored)
	}
	if string(out.Payload) == string(payload) {
		t.Fatal("首次发布应把服务端 id 注入载荷")
	}
	if got := manager.Count("tok"); got != 1 {
		t.Fatalf("首次发布后消息数 = %d, want 1", got)
	}

	dup := packets.Packet{TopicName: "notice/a", Payload: append([]byte(nil), payload...)}
	dup.FixedHeader.Dup = true
	outDup, err := h.OnPublish(nil, dup)
	if err != nil {
		t.Fatal(err)
	}
	if sink.stored != 1 {
		t.Fatalf("DUP=1 重传不应再次入库: stored = %d", sink.stored)
	}
	if got := manager.Count("tok"); got != 1 {
		t.Fatalf("DUP=1 重传后消息数 = %d, want 1", got)
	}
	if string(outDup.Payload) != string(payload) {
		t.Fatalf("DUP=1 应原样返回载荷（不注入 id）: %s", outDup.Payload)
	}
}

var _ mqtt.Hook = (*MetricsHook)(nil)
