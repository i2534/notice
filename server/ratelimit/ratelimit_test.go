package ratelimit

import (
	"fmt"
	"strings"
	"testing"
	"time"

	"notice-server/logger"
)

func init() {
	if logger.Get() == nil {
		_, _ = logger.Init(logger.Config{ConsoleLevel: "off", FileLevel: "off"})
	}
}

// TestGlobalRateLimitTrigger 全局限流：多 IP 累计失败达到上限后，任意 IP 均被拒绝
func TestGlobalRateLimitTrigger(t *testing.T) {
	blockTime := 200 * time.Millisecond
	limiter := New(Config{
		MaxFailures:           10, // 单 IP 放宽，避免先触发 IP 封禁
		BlockTime:             time.Minute,
		WindowTime:            time.Minute,
		GlobalMaxPerMinute:    3,
		GlobalBlockTime:       blockTime,
		CredentialMaxFailures: 0,
	})

	// 3 个不同 IP 各失败 1 次，累计 3 次触发全局
	for i := 0; i < 3; i++ {
		ip := fmt.Sprintf("192.168.1.%d:0", i+1)
		limiter.RecordFailure(ip, "wrong-token")
	}

	// 任意 IP、任意凭证（含正确 token）都应被拒
	if !limiter.IsBlocked("192.168.1.100", "") {
		t.Error("expected blocked by global limit (any IP)")
	}
	if !limiter.IsBlocked("10.0.0.1", "correct-token") {
		t.Error("expected blocked by global limit (correct token)")
	}
}

// TestGlobalRateLimitUnblockAfterBlockTime 全局限流：冷却时间过后恢复
func TestGlobalRateLimitUnblockAfterBlockTime(t *testing.T) {
	blockTime := 100 * time.Millisecond
	limiter := New(Config{
		MaxFailures:           10,
		BlockTime:             time.Minute,
		WindowTime:            time.Minute,
		GlobalMaxPerMinute:    2,
		GlobalBlockTime:       blockTime,
		CredentialMaxFailures: 0,
	})

	limiter.RecordFailure("1.2.3.4:0", "a")
	limiter.RecordFailure("5.6.7.8:0", "b")

	if !limiter.IsBlocked("9.9.9.9", "") {
		t.Fatal("expected blocked immediately after global trigger")
	}

	time.Sleep(blockTime + 50*time.Millisecond)

	if limiter.IsBlocked("9.9.9.9", "") {
		t.Error("expected unblocked after global block time")
	}
}

// TestGlobalRateLimitDisabled 未配置全局限流时不影响原有按 IP 逻辑
func TestGlobalRateLimitDisabled(t *testing.T) {
	limiter := New(Config{
		MaxFailures:           2,
		BlockTime:             time.Minute,
		WindowTime:            time.Minute,
		GlobalMaxPerMinute:    0, // 关闭
		GlobalBlockTime:       0,
		CredentialMaxFailures: 0,
	})

	limiter.RecordFailure("1.1.1.1", "wrong")
	limiter.RecordFailure("1.1.1.1", "wrong")

	if !limiter.IsBlocked("1.1.1.1", "") {
		t.Error("expected IP blocked")
	}
	// 其他 IP 不受影响
	if limiter.IsBlocked("2.2.2.2", "") {
		t.Error("other IP should not be blocked when global is off")
	}
}

// TestGetBlockedIPsShortIPKeyNoPanic 回归：key 为 "::1"（长度 < 5）时旧实现
// key[:5] 会切片越界 panic。现用 strings.HasPrefix 判定 cred: 前缀。
// 同时验证 cred: key 不出现在结果中、未封禁 IP 也不出现。
func TestGetBlockedIPsShortIPKeyNoPanic(t *testing.T) {
	limiter := New(Config{
		MaxFailures:           1,
		BlockTime:             time.Minute,
		WindowTime:            time.Minute,
		CredentialMaxFailures: 1,
	})
	// MaxFailures=1 时第二次失败才封禁
	limiter.RecordFailure("::1", "wrong-cred")
	limiter.RecordFailure("::1", "wrong-cred")
	limiter.RecordFailure("203.0.113.9", "wrong-cred")
	limiter.RecordFailure("203.0.113.9", "wrong-cred")

	var blocked []string
	// 不 panic 即为核心断言
	func() {
		defer func() {
			if r := recover(); r != nil {
				t.Fatalf("GetBlockedIPs panicked: %v", r)
			}
		}()
		blocked = limiter.GetBlockedIPs()
	}()

	seen := map[string]bool{}
	for _, ip := range blocked {
		seen[ip] = true
		if strings.HasPrefix(ip, "cred:") {
			t.Fatalf("GetBlockedIPs 不应包含凭证 key: %q", ip)
		}
	}
	if !seen["::1"] {
		t.Fatalf("expected ::1 in blocked IPs, got %v", blocked)
	}
	if !seen["203.0.113.9"] {
		t.Fatalf("expected 203.0.113.9 in blocked IPs, got %v", blocked)
	}
}

// TestFailuresMapBounded 验证大量不同 IP/凭证不会让 failures 无限增长。
func TestFailuresMapBounded(t *testing.T) {
	limiter := New(Config{
		MaxFailures:           5,
		BlockTime:             time.Minute,
		WindowTime:            time.Minute,
		CredentialMaxFailures: 5,
	})
	// 每次失败同时写入 IP key 与 cred: key，各 1 条；填满后再多写 20 组。
	total := maxFailureEntries/2 + 20
	lastIP, lastCred := "", ""
	for i := 0; i < total; i++ {
		lastIP = fmt.Sprintf("10.%d.%d.%d", i/65536, (i/256)%256, i%256)
		lastCred = fmt.Sprintf("bad-%d", i)
		limiter.RecordFailure(lastIP, lastCred)
	}

	limiter.mu.RLock()
	size := len(limiter.failures)
	_, hasLastIP := limiter.failures[lastIP]
	_, hasLastCred := limiter.failures[credentialKey(lastCred)]
	limiter.mu.RUnlock()

	if size > maxFailureEntries {
		t.Fatalf("failures 条目数 = %d, 超过上限 %d", size, maxFailureEntries)
	}
	if size != maxFailureEntries {
		t.Fatalf("持续写入后 failures 应稳定在上限 %d, 实得 %d", maxFailureEntries, size)
	}
	if !hasLastIP || !hasLastCred {
		t.Fatalf("最新写入的 key 应保留: hasLastIP=%v hasLastCred=%v", hasLastIP, hasLastCred)
	}
}

// TestFailuresEvictsExpiredBeforeOldest 验证超限时先淘汰已过期条目，未过期条目不受影响。
func TestFailuresEvictsExpiredBeforeOldest(t *testing.T) {
	limiter := New(Config{
		MaxFailures: 10,
		BlockTime:   time.Minute,
		WindowTime:  time.Minute,
	})
	now := time.Now()
	limiter.mu.Lock()
	limiter.failures["expired"] = &failureRecord{count: 1, firstFail: now.Add(-3 * time.Minute)}
	for i := 0; i < maxFailureEntries-1; i++ {
		limiter.failures[fmt.Sprintf("fresh-%05d", i)] = &failureRecord{
			count:     1,
			firstFail: now.Add(-time.Duration(i) * time.Millisecond),
		}
	}
	limiter.recordFailureLocked(now, "new-key", limiter.config.MaxFailures, "new-key")
	limiter.mu.Unlock()

	limiter.mu.RLock()
	defer limiter.mu.RUnlock()
	if _, ok := limiter.failures["expired"]; ok {
		t.Fatal("存在过期条目时应优先淘汰过期条目")
	}
	if _, ok := limiter.failures["new-key"]; !ok {
		t.Fatal("新 key 应写入")
	}
	for _, key := range []string{"fresh-00000", "fresh-09998"} {
		if _, ok := limiter.failures[key]; !ok {
			t.Fatalf("有过期条目可淘汰时不应删未过期条目 %q", key)
		}
	}
}

// TestFailuresEvictsOldestWhenFull 验证没有过期条目时按 firstFail 淘汰最旧条目。
func TestFailuresEvictsOldestWhenFull(t *testing.T) {
	limiter := New(Config{
		MaxFailures: 10,
		BlockTime:   time.Minute,
		WindowTime:  time.Minute,
	})
	now := time.Now()
	limiter.mu.Lock()
	for i := 0; i < maxFailureEntries; i++ {
		limiter.failures[fmt.Sprintf("k-%05d", i)] = &failureRecord{
			count:     1,
			firstFail: now.Add(time.Duration(i) * time.Millisecond),
		}
	}
	limiter.recordFailureLocked(now, "newest-key", limiter.config.MaxFailures, "newest-key")
	limiter.mu.Unlock()

	limiter.mu.RLock()
	defer limiter.mu.RUnlock()
	if len(limiter.failures) != maxFailureEntries {
		t.Fatalf("淘汰后条目数 = %d, want %d", len(limiter.failures), maxFailureEntries)
	}
	if _, ok := limiter.failures["k-00000"]; ok {
		t.Fatal("最旧条目 k-00000 应被淘汰")
	}
	if _, ok := limiter.failures["k-00001"]; !ok {
		t.Fatal("次旧条目 k-00001 不应被淘汰")
	}
	if _, ok := limiter.failures["newest-key"]; !ok {
		t.Fatal("新 key 应写入")
	}
}
