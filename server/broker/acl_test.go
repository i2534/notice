package broker

import (
	"os"
	"path/filepath"
	"strings"
	"testing"

	mqtt "github.com/mochi-mqtt/server/v2"

	"notice-server/logger"
)

func TestAttemptedCredentialPrefersPassword(t *testing.T) {
	if got := attemptedCredential("token", "real-token"); got != "real-token" {
		t.Fatalf("password 優先, got %q", got)
	}
	if got := attemptedCredential("only-user", ""); got != "only-user" {
		t.Fatalf("password 为空时用 username, got %q", got)
	}
	if got := attemptedCredential("", ""); got != "" {
		t.Fatalf("都为空应为空, got %q", got)
	}
}

func TestACLAllowed(t *testing.T) {
	acl, warn := NewACL([]string{"notice", "$notice"}, []string{"notice", "$notice"}, []string{"$SYS"})
	if len(warn) != 0 {
		t.Fatalf("不应有告警: %v", warn)
	}
	cases := []struct {
		name  string
		topic string
		write bool
		want  bool
	}{
		{"默认主题发布", "notice", true, true},
		{"子主题发布", "notice/alert", true, true},
		{"探活主题发布", "$notice/ping", true, true},
		{"命名空间外拒绝", "other", true, false},
		{"前缀相似但不匹配", "noticex", true, false},
		{"deny 优先", "$SYS/broker", true, false},
		{"deny 大小写不敏感", "$sys/broker", true, false},
		{"共享订阅剥离前缀", "$share/g/notice/#", false, true},
		{"通配根不允许", "#", false, false},
		{"订阅通知主题", "notice/#", false, true},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			if got := acl.Allowed(c.topic, c.write); got != c.want {
				t.Fatalf("Allowed(%q, write=%v) = %v, want %v", c.topic, c.write, got, c.want)
			}
		})
	}
}

func TestNewACLRejectsWildcardEntries(t *testing.T) {
	_, warn := NewACL([]string{"notice/#", "notice"}, nil, nil)
	if len(warn) != 1 || warn[0] != "notice/#" {
		t.Fatalf("warn = %#v, want [notice/#]", warn)
	}
}

func TestACLNormalizesTrailingSlash(t *testing.T) {
	acl, _ := NewACL([]string{"notice/"}, nil, nil)
	if !acl.Allowed("notice/a", true) {
		t.Fatal("应规范化尾部斜杠")
	}
}

func TestAuthHookObserveAlwaysAllows(t *testing.T) {
	acl, _ := NewACL([]string{"notice"}, []string{"notice"}, []string{"$SYS"})
	h := &AuthHook{acl: acl, enforce: false}
	if !h.OnACLCheck(nil, "forbidden/topic", true) {
		t.Fatal("观察模式必须放行")
	}
}

func TestAuthHookEnforceAppliesACL(t *testing.T) {
	acl, _ := NewACL([]string{"notice"}, []string{"notice"}, []string{"$SYS"})
	h := &AuthHook{acl: acl, enforce: true}
	if h.OnACLCheck(nil, "forbidden", true) {
		t.Fatal("强制模式应拒绝越权主题")
	}
	if !h.OnACLCheck(nil, "notice/a", true) {
		t.Fatal("强制模式应放行允许集内主题")
	}
}

// TestAuthHookACLViolationLogDistinguishesEnforce 验证强制/观察模式的违规日志文案可区分。
func TestAuthHookACLViolationLogDistinguishesEnforce(t *testing.T) {
	dir := t.TempDir()
	if _, err := logger.Init(logger.Config{
		ConsoleLevel: "off",
		FileLevel:    "debug",
		FilePath:     filepath.Join(dir, "broker.log"),
	}); err != nil {
		t.Fatalf("logger.Init: %v", err)
	}
	t.Cleanup(func() {
		_ = logger.Flush()
		_ = logger.Close()
		_, _ = logger.Init(logger.Config{ConsoleLevel: "off", FileLevel: "off"})
	})

	acl, _ := NewACL([]string{"notice"}, []string{"notice"}, []string{"$SYS"})
	observe := &AuthHook{acl: acl, enforce: false}
	if !observe.OnACLCheck(nil, "forbidden/topic", true) {
		t.Fatal("观察模式必须放行")
	}
	enforce := &AuthHook{acl: acl, enforce: true}
	if enforce.OnACLCheck(nil, "forbidden/topic", true) {
		t.Fatal("强制模式必须拦截")
	}

	if err := logger.Flush(); err != nil {
		t.Fatalf("logger.Flush: %v", err)
	}
	files, err := filepath.Glob(filepath.Join(dir, "broker-*.log"))
	if err != nil || len(files) != 1 {
		t.Fatalf("日志文件匹配失败: files=%v err=%v", files, err)
	}
	data, err := os.ReadFile(files[0])
	if err != nil {
		t.Fatalf("读取日志失败: %v", err)
	}
	logs := string(data)
	if !strings.Contains(logs, "ACL 违规(观察模式,未拦截)") {
		t.Fatalf("缺少观察模式日志: %s", logs)
	}
	if !strings.Contains(logs, "ACL 违规(已拦截)") {
		t.Fatalf("缺少强制模式日志: %s", logs)
	}
}

// provider 不变式:mochi 的 OnACLCheck/OnConnectAuthenticate 为「或」语义,
// 零 provider 会全量拒绝,多于一个会被恒 true 的 provider 短路。
func TestCountProviders(t *testing.T) {
	hooks := []mqtt.Hook{&AuthHook{}, new(LogHook)}
	if got := countProviders(hooks, mqtt.OnACLCheck); got != 1 {
		t.Fatalf("OnACLCheck provider 数 = %d, want 1", got)
	}
	if got := countProviders(hooks, mqtt.OnConnectAuthenticate); got != 1 {
		t.Fatalf("OnConnectAuthenticate provider 数 = %d, want 1", got)
	}
}
