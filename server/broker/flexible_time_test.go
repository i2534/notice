package broker

import (
	"encoding/json"
	"strings"
	"testing"
	"time"
)

// TestMessageTimestamp_millisInt Rust 内核 notice-protocol 发布毫秒整数 timestamp：
// json.Unmarshal 必须成功（否则 OnPublish 会落入"非 JSON"分支把载荷原文存为 content），
// 且 Content 为明文而非载荷原文。
func TestMessageTimestamp_millisInt(t *testing.T) {
	payload := []byte(`{"title":"t","content":"c","timestamp":1788868617810}`)
	var msg Message
	if err := json.Unmarshal(payload, &msg); err != nil {
		t.Fatalf("millis int timestamp should unmarshal, got err: %v", err)
	}
	if msg.Title != "t" {
		t.Errorf("title = %q, want %q", msg.Title, "t")
	}
	if msg.Content != "c" {
		t.Errorf("content = %q, want %q（修复前会落入非 JSON 分支，content 为载荷原文）", msg.Content, "c")
	}
	if got := msg.Timestamp.Time().UnixMilli(); got != 1788868617810 {
		t.Errorf("UnixMilli = %d, want 1788868617810", got)
	}
}

// TestMessageTimestamp_rfc3339String webhook/既有客户端发布 RFC3339 字符串也需兼容。
func TestMessageTimestamp_rfc3339String(t *testing.T) {
	payload := []byte(`{"title":"t","content":"c","timestamp":"2023-11-14T22:13:20Z"}`)
	var msg Message
	if err := json.Unmarshal(payload, &msg); err != nil {
		t.Fatalf("rfc3339 string should unmarshal, got err: %v", err)
	}
	if got := msg.Timestamp.Time().UnixMilli(); got != 1700000000000 {
		t.Errorf("UnixMilli = %d, want 1700000000000", got)
	}
	if msg.Content != "c" {
		t.Errorf("content = %q, want %q", msg.Content, "c")
	}
}

// TestMessageTimestamp_rfc3339NanoString 带小数秒的 RFC3339Nano 也需兼容。
func TestMessageTimestamp_rfc3339NanoString(t *testing.T) {
	payload := []byte(`{"timestamp":"2023-11-14T22:13:20.123456789Z"}`)
	var msg Message
	if err := json.Unmarshal(payload, &msg); err != nil {
		t.Fatalf("rfc3339nano string should unmarshal, got err: %v", err)
	}
	if got := msg.Timestamp.Time().UnixMilli(); got != 1700000000123 {
		t.Errorf("UnixMilli = %d, want 1700000000123", got)
	}
}

// TestMessageTimestamp_null null → 零值。
func TestMessageTimestamp_null(t *testing.T) {
	var msg Message
	if err := json.Unmarshal([]byte(`{"timestamp":null}`), &msg); err != nil {
		t.Fatalf("null should unmarshal, got err: %v", err)
	}
	if !msg.Timestamp.Time().IsZero() {
		t.Errorf("Timestamp = %v, want zero value", msg.Timestamp.Time())
	}
}

// TestMessageTimestamp_invalid 失效格式必须返回 error（避免静默吞掉错误时间）。
func TestMessageTimestamp_invalid(t *testing.T) {
	cases := []string{
		`{"timestamp":"not-a-time"}`, // 非法字符串
		`{"timestamp":true}`,         // 布尔
		`{"timestamp":1.5}`,          // 浮点（非毫秒整数）
		`{"timestamp":{}}`,           // 对象
		`{"timestamp":[]}`,           // 数组
	}
	for _, c := range cases {
		var msg Message
		if err := json.Unmarshal([]byte(c), &msg); err == nil {
			t.Errorf("payload %s should fail, got nil err", c)
		}
	}
}

// TestMessageTimestamp_marshalCompat Marshal 必须输出与 time.Time 完全一致的
// RFC3339(Nano) 字符串（broker.Publish 注入 id 前 json.Marshal(msg) 依赖此格式，
// Android /messages 解析 parseRfc3339ToMillis 也依赖字符串格式）。
func TestMessageTimestamp_marshalCompat(t *testing.T) {
	tm := time.Date(2023, 11, 14, 22, 13, 20, 0, time.UTC)
	msg := Message{Title: "t", Content: "c", Timestamp: NewFlexibleTime(tm)}
	got, err := json.Marshal(msg)
	if err != nil {
		t.Fatalf("marshal: %v", err)
	}
	want := `"2023-11-14T22:13:20Z"`
	if !strings.Contains(string(got), `"timestamp":`+want) {
		t.Errorf("marshal output %s should contain timestamp %s", got, want)
	}

	// FlexibleTime.MarshalJSON 与 time.Time.MarshalJSON 字节完全一致
	ftB, err := json.Marshal(NewFlexibleTime(tm))
	if err != nil {
		t.Fatalf("marshal flexible time: %v", err)
	}
	ttB, err := json.Marshal(tm)
	if err != nil {
		t.Fatalf("marshal time.Time: %v", err)
	}
	if string(ftB) != string(ttB) {
		t.Errorf("FlexibleTime marshal %s differs from time.Time marshal %s", ftB, ttB)
	}
}

// TestMessageTimestamp_roundtrip 毫秒整数输入 → Marshal 输出 RFC3339 → 再 Unmarshal，
// 毫秒精度应保持不变（webhook 侧 time.Now() 构造后的完整往返）。
func TestMessageTimestamp_roundtrip(t *testing.T) {
	tm := time.Now().Truncate(time.Millisecond)
	in := Message{Title: "t", Content: "c", Timestamp: NewFlexibleTime(tm)}
	data, err := json.Marshal(in)
	if err != nil {
		t.Fatalf("marshal: %v", err)
	}
	var out Message
	if err := json.Unmarshal(data, &out); err != nil {
		t.Fatalf("unmarshal: %v", err)
	}
	if got := out.Timestamp.Time().UnixMilli(); got != tm.UnixMilli() {
		t.Errorf("roundtrip UnixMilli = %d, want %d", got, tm.UnixMilli())
	}
	if out.Content != "c" {
		t.Errorf("roundtrip content = %q, want %q", out.Content, "c")
	}
}
