package audit

import (
	"bytes"
	"log/slog"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestCredentialRefIsStableAndNotPlaintext(t *testing.T) {
	l := New([]byte("pepper-1"), func(Event) {})
	a := l.CredentialRef("super-secret")
	b := l.CredentialRef("super-secret")
	if a != b {
		t.Fatalf("同一 token 摘要应稳定: %q vs %q", a, b)
	}
	if strings.Contains(a, "super-secret") || a == "super-secret" {
		t.Fatal("摘要不得包含明文 token")
	}
	if len(a) != 16 {
		t.Fatalf("摘要长度 = %d, want 16", len(a))
	}
	other := New([]byte("pepper-2"), func(Event) {}).CredentialRef("super-secret")
	if other == a {
		t.Fatal("不同 pepper 应得到不同摘要")
	}
}

func TestEmptyTokenGivesEmptyRef(t *testing.T) {
	l := New([]byte("p"), func(Event) {})
	if got := l.CredentialRef(""); got != "" {
		t.Fatalf("空 token 应返回空摘要, got %q", got)
	}
}

func TestEmptyPepperGivesEmptyRef(t *testing.T) {
	for _, pepper := range [][]byte{nil, {}} {
		l := New(pepper, func(Event) {})
		if got := l.CredentialRef("anything"); got != "" {
			t.Fatalf("空 pepper 应一律返回空摘要, pepper=%v got %q", pepper, got)
		}
	}
}

func TestLoadOrCreatePepperCreatesWith0600(t *testing.T) {
	// 子目录不存在,顺便覆盖 MkdirAll 分支。
	path := filepath.Join(t.TempDir(), "nested", "audit.pepper")
	first, err := LoadOrCreatePepper(path)
	if err != nil {
		t.Fatal(err)
	}
	if len(first) != 32 {
		t.Fatalf("pepper 长度 = %d, want 32", len(first))
	}
	info, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	if info.Mode().Perm() != 0o600 {
		t.Fatalf("pepper 权限 = %v, want 0600", info.Mode().Perm())
	}
	second, err := LoadOrCreatePepper(path)
	if err != nil {
		t.Fatal(err)
	}
	if string(first) != string(second) {
		t.Fatal("重复加载应复用同一 pepper")
	}
}

func TestLoadOrCreatePepperTightensExistingPermissions(t *testing.T) {
	path := filepath.Join(t.TempDir(), "audit.pepper")
	original := []byte(strings.Repeat("p", 32))
	if err := os.WriteFile(path, original, 0o644); err != nil {
		t.Fatal(err)
	}
	got, err := LoadOrCreatePepper(path)
	if err != nil {
		t.Fatal(err)
	}
	if string(got) != string(original) {
		t.Fatal("长度正确的既有 pepper 应被复用")
	}
	info, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	if info.Mode().Perm() != 0o600 {
		t.Fatalf("既有 pepper 权限应收紧为 0600, got %v", info.Mode().Perm())
	}
}

func TestLoadOrCreatePepperRejectsWrongLengthWithoutOverwrite(t *testing.T) {
	for _, tc := range []struct {
		name    string
		content string
	}{
		{"过短", "short-pepper"},
		{"过长", strings.Repeat("a", 33)},
		{"空文件", ""},
	} {
		t.Run(tc.name, func(t *testing.T) {
			path := filepath.Join(t.TempDir(), "audit.pepper")
			if err := os.WriteFile(path, []byte(tc.content), 0o600); err != nil {
				t.Fatal(err)
			}
			got, err := LoadOrCreatePepper(path)
			if err == nil {
				t.Fatalf("长度异常应 fail-fast 返回错误, got pepper=%x", got)
			}
			after, readErr := os.ReadFile(path)
			if readErr != nil {
				t.Fatal(readErr)
			}
			if string(after) != tc.content {
				t.Fatalf("拒绝覆盖:文件内容被改写为 %q", after)
			}
		})
	}
}

func TestLogFillsTimestampAndEmits(t *testing.T) {
	var got []Event
	l := New([]byte("p"), func(ev Event) { got = append(got, ev) })
	l.Log(Event{Event: "auth_failure", Channel: "http"})
	if len(got) != 1 || got[0].Event != "auth_failure" {
		t.Fatalf("emit = %+v", got)
	}
	if got[0].TS.IsZero() {
		t.Fatal("应自动填充 TS")
	}
}

func TestDefaultEmitWritesSanitizedFields(t *testing.T) {
	var buf bytes.Buffer
	prev := slog.Default()
	// 不启用 AddSource:输出的 PC 字段可能引用 audit_test,但不影响断言。
	slog.SetDefault(slog.New(slog.NewTextHandler(&buf, nil)))
	defer slog.SetDefault(prev)

	ts := time.Date(2026, 9, 13, 10, 0, 0, 0, time.UTC)
	DefaultEmit(Event{
		Event:         "auth_failure",
		TS:            ts,
		IP:            "10.0.0.1",
		Channel:       "http",
		Method:        "POST",
		Path:          "/api/v1/notice",
		Status:        "401",
		Client:        "client-1",
		CredentialRef: "abcdef0123456789",
	})

	out := buf.String()
	if !strings.Contains(out, "audit event=auth_failure") {
		t.Fatalf("DefaultEmit 应写入 audit 事件: %s", out)
	}
	for _, want := range []string{
		"event=auth_failure",
		"ip=10.0.0.1",
		"channel=http",
		"method=POST",
		"path=/api/v1/notice",
		"status=401",
		"client=client-1",
		"credential_ref=abcdef0123456789",
		"ts=" + ts.Format(time.RFC3339Nano),
	} {
		if !strings.Contains(out, want) {
			t.Fatalf("DefaultEmit 输出缺少 %q: %s", want, out)
		}
	}
}
