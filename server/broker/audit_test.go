package broker

import (
	"testing"

	"notice-server/audit"
)

func TestDecideAuthAudits(t *testing.T) {
	var events []audit.Event
	al := audit.New([]byte("pepper"), func(ev audit.Event) { events = append(events, ev) })
	h := &AuthHook{token: "good-token", auditor: al}

	if h.decideAuth("u", "bad-token", "1.2.3.4", "c1") {
		t.Fatal("错误 token 不应通过")
	}
	if len(events) != 1 || events[0].Event != "auth_failure" || events[0].Channel != "mqtt" {
		t.Fatalf("events = %+v", events)
	}
	if events[0].CredentialRef == "" || events[0].CredentialRef == "bad-token" {
		t.Fatalf("credential_ref 应为摘要, got %q", events[0].CredentialRef)
	}

	events = nil
	if !h.decideAuth("good-token", "", "1.2.3.4", "c1") {
		t.Fatal("正确 token 应通过")
	}
	if len(events) != 1 || events[0].Event != "auth_success" {
		t.Fatalf("events = %+v", events)
	}
}

func TestAuthContextNilSafe(t *testing.T) {
	if id, ip := authContext(nil); id != "" || ip != "" {
		t.Fatalf("nil 客户端应返回空: %q %q", id, ip)
	}
}
