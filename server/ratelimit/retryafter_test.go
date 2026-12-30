package ratelimit

import (
	"testing"
	"time"
)

func TestRetryAfterSeconds(t *testing.T) {
	lim := New(Config{
		MaxFailures:           1,
		BlockTime:             30 * time.Second,
		WindowTime:            time.Minute,
		CredentialMaxFailures: 1,
	})
	if got := lim.RetryAfterSeconds("1.2.3.4", "bad"); got != 0 {
		t.Fatalf("未封禁应为 0, got %d", got)
	}
	// 首次失败只记录计数,第 2 次(达到阈值)才进入封禁
	lim.RecordFailure("1.2.3.4", "bad")
	lim.RecordFailure("1.2.3.4", "bad")
	got := lim.RetryAfterSeconds("1.2.3.4", "bad")
	if got < 1 || got > 30 {
		t.Fatalf("剩余秒数应在 [1,30], got %d", got)
	}
}

func TestRetryAfterSecondsGlobal(t *testing.T) {
	lim := New(Config{
		MaxFailures:        100,
		BlockTime:          30 * time.Second,
		WindowTime:         time.Minute,
		GlobalMaxPerMinute: 1,
		GlobalBlockTime:    20 * time.Second,
	})
	lim.RecordFailure("1.2.3.4", "")
	if got := lim.RetryAfterSeconds("1.2.3.4", ""); got < 1 || got > 20 {
		t.Fatalf("全局剩余秒数应在 [1,20], got %d", got)
	}
}
