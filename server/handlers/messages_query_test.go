package handlers

import (
	"net/url"
	"testing"
	"time"
)

func TestParseMessagesQueryBasics(t *testing.T) {
	f, err := ParseMessagesQuery(url.Values{"page_size": {"50"}, "before_id": {"123"}})
	if err != nil {
		t.Fatal(err)
	}
	if f.PageSize != 50 || f.BeforeID != 123 {
		t.Fatalf("filter = %+v", f)
	}
}

func TestParseMessagesQueryTopicAndPrefixConflict(t *testing.T) {
	_, err := ParseMessagesQuery(url.Values{"topic": {"notice"}, "topic_prefix": {"notice/"}})
	if err == nil {
		t.Fatal("topic 与 topic_prefix 同时给出应报错")
	}
}

func TestParseMessagesQueryDollarTopicAllowed(t *testing.T) {
	f, err := ParseMessagesQuery(url.Values{"topic": {"$notice/ping"}})
	if err != nil {
		t.Fatalf("$ 前缀主题应被允许: %v", err)
	}
	if f.Topic != "$notice/ping" {
		t.Fatalf("Topic = %q", f.Topic)
	}
}

func TestParseMessagesQueryTimeFormats(t *testing.T) {
	if _, err := ParseMessagesQuery(url.Values{"since": {"1757000000"}}); err != nil {
		t.Fatalf("10 位 unix 秒应通过: %v", err)
	}
	if _, err := ParseMessagesQuery(url.Values{"since": {"2026-09-13T00:00:00+08:00"}}); err != nil {
		t.Fatalf("RFC3339 带时区应通过: %v", err)
	}
	if _, err := ParseMessagesQuery(url.Values{"since": {"1757000000000"}}); err == nil {
		t.Fatal("毫秒时间戳应被拒绝")
	}
	if _, err := ParseMessagesQuery(url.Values{"since": {"20260913"}}); err == nil {
		t.Fatal("歧义数字串应被拒绝")
	}
	if _, err := ParseMessagesQuery(url.Values{"since": {"2026-09-13T00:00:00"}}); err == nil {
		t.Fatal("不带时区的 RFC3339 应被拒绝")
	}
}

func TestParseMessagesQuerySinceAfterUntil(t *testing.T) {
	_, err := ParseMessagesQuery(url.Values{"since": {"1757000000"}, "until": {"1756000000"}})
	if err == nil {
		t.Fatal("since > until 应报错")
	}
}

func TestParseMessagesQueryIntervalIsInclusive(t *testing.T) {
	f, err := ParseMessagesQuery(url.Values{"since": {"1757000000"}})
	if err != nil {
		t.Fatal(err)
	}
	if f.Since == nil || !f.Since.Equal(time.Unix(1757000000, 0).UTC()) {
		t.Fatalf("Since = %v", f.Since)
	}
}

// --- 边界补充:数字位数消歧(9/10/11 位与毫秒) ---

func TestParseMessagesQueryUnixTimestampDigitBoundary(t *testing.T) {
	cases := []struct {
		name string
		in   string
		ok   bool
	}{
		{"9 位", "175700000", false},
		{"10 位", "1757000000", true},
		{"11 位", "17570000000", false},
		{"13 位毫秒", "1757000000000", false},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			_, err := ParseMessagesQuery(url.Values{"since": {tc.in}})
			if tc.ok && err != nil {
				t.Fatalf("%q 应通过,实得错误 %v", tc.in, err)
			}
			if !tc.ok && err == nil {
				t.Fatalf("%q 应被拒绝", tc.in)
			}
		})
	}
}

// --- 边界补充:小数秒一律拒绝(含 unix 秒小数点与 RFC3339 小数秒) ---

func TestParseMessagesQueryFractionalSecondsRejected(t *testing.T) {
	for _, in := range []string{
		"2026-09-13T00:00:00.123+08:00",
		"2026-09-13T00:00:00.123Z",
		"1757000000.5",
	} {
		if _, err := ParseMessagesQuery(url.Values{"since": {in}}); err == nil {
			t.Fatalf("小数秒 %q 应被拒绝", in)
		}
	}
}

// --- 边界补充:topic_prefix 单独可用且不因 $ 前缀被拒 ---

func TestParseMessagesQueryTopicPrefixOnly(t *testing.T) {
	f, err := ParseMessagesQuery(url.Values{"topic_prefix": {"$notice/"}})
	if err != nil {
		t.Fatalf("$ 前缀 topic_prefix 应被允许: %v", err)
	}
	if f.TopicPrefix != "$notice/" || f.Topic != "" {
		t.Fatalf("filter = %+v", f)
	}
}

// --- 边界补充:topic 长度上限(256/257)与控制字符 ---

func TestParseMessagesQueryTopicLengthAndControlChars(t *testing.T) {
	ok := make([]byte, MaxQueryTopicLength)
	for i := range ok {
		ok[i] = 'a'
	}
	if _, err := ParseMessagesQuery(url.Values{"topic": {string(ok)}}); err != nil {
		t.Fatalf("恰好 %d 长度应通过: %v", MaxQueryTopicLength, err)
	}

	tooLong := append(ok, 'a')
	if _, err := ParseMessagesQuery(url.Values{"topic": {string(tooLong)}}); err == nil {
		t.Fatal("超过长度上限应报错")
	}

	for _, bad := range []string{"notice\x00ping", "notice\nping", "notice\tping"} {
		if _, err := ParseMessagesQuery(url.Values{"topic": {bad}}); err == nil {
			t.Fatalf("含控制字符的 topic %q 应报错", bad)
		}
	}
	if _, err := ParseMessagesQuery(url.Values{"topic_prefix": {string(tooLong)}}); err == nil {
		t.Fatal("topic_prefix 超过长度上限应报错")
	}
}

// --- 边界补充:闭区间基准 since == until 合法,且 until 被正确解析 ---

func TestParseMessagesQuerySinceEqualsUntilAllowed(t *testing.T) {
	f, err := ParseMessagesQuery(url.Values{"since": {"1757000000"}, "until": {"1757000000"}})
	if err != nil {
		t.Fatalf("since == until 应合法: %v", err)
	}
	if f.Since == nil || f.Until == nil || !f.Since.Equal(*f.Until) {
		t.Fatalf("filter = %+v", f)
	}
}

func TestParseMessagesQueryUntilAndRFC3339Instant(t *testing.T) {
	f, err := ParseMessagesQuery(url.Values{"until": {"2026-09-13T00:00:00+08:00"}})
	if err != nil {
		t.Fatal(err)
	}
	want := time.Date(2026, 9, 13, 0, 0, 0, 0, time.FixedZone("", 8*3600))
	if f.Until == nil || !f.Until.Equal(want) {
		t.Fatalf("Until = %v, want %v", f.Until, want)
	}
}

// --- 边界补充:缺省值与非法 before_id ---

func TestParseMessagesQueryDefaults(t *testing.T) {
	f, err := ParseMessagesQuery(url.Values{})
	if err != nil {
		t.Fatal(err)
	}
	if f.PageSize != ValidatePageSize(0) {
		t.Fatalf("缺省 PageSize = %d, want %d", f.PageSize, ValidatePageSize(0))
	}
	if f.BeforeID != 0 || f.Topic != "" || f.TopicPrefix != "" || f.Since != nil || f.Until != nil {
		t.Fatalf("缺省 filter = %+v", f)
	}
	if f.MaxScan != 0 {
		t.Fatalf("MaxScan 应留 0 由 store 兜底,实得 %d", f.MaxScan)
	}
}

func TestParseMessagesQueryBeforeIDInvalid(t *testing.T) {
	for _, bad := range []string{"abc", "-1", "12x", "1 2"} {
		if _, err := ParseMessagesQuery(url.Values{"before_id": {bad}}); err == nil {
			t.Fatalf("非法 before_id %q 应报错", bad)
		}
	}
}
