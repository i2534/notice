package broker

import (
	"bytes"
	"compress/gzip"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"strings"
)

// ContentEncodingGzipBase64 MQTT JSON 载荷中 content 为 gzip(UTF-8) 再 standard base64 时的 content_encoding 取值。
const ContentEncodingGzipBase64 = "gzip+base64"

// DefaultMaxDecodedBytes 是 DecodeMessageContent 解压后明文的最大字节数（默认 2MiB）。
// 防止 gzip bomb：攻击者用极小的压缩载荷解压出数 GB 数据耗尽内存。
const DefaultMaxDecodedBytes = 2 << 20

// DecodeMessageContent 若 msg 带已知 content_encoding，将 content 解为明文 UTF-8 并清空编码字段；无编码则不变。
// 使用包级默认上限 DefaultMaxDecodedBytes 限制解压后大小，超过上限返回 error。
func DecodeMessageContent(msg *Message) error {
	return DecodeMessageContentWithLimit(msg, DefaultMaxDecodedBytes)
}

// DecodeMessageContentWithLimit 同 DecodeMessageContent，但使用调用方显式给定的解压后上限。
// maxBytes <= 0 时退回 DefaultMaxDecodedBytes。超过上限立即返回 error，不把超限数据读入内存。
func DecodeMessageContentWithLimit(msg *Message, maxBytes int64) error {
	if msg == nil {
		return nil
	}
	if maxBytes <= 0 {
		maxBytes = DefaultMaxDecodedBytes
	}
	enc := strings.TrimSpace(msg.ContentEncoding)
	if enc == "" {
		return nil
	}
	if enc != ContentEncodingGzipBase64 {
		return fmt.Errorf("unknown content_encoding: %q", enc)
	}
	raw, err := base64.StdEncoding.DecodeString(msg.Content)
	if err != nil {
		return fmt.Errorf("base64 decode: %w", err)
	}
	r, err := gzip.NewReader(bytes.NewReader(raw))
	if err != nil {
		return fmt.Errorf("gzip reader: %w", err)
	}
	defer r.Close()
	// 多读 1 字节用于判定是否超限：读到的长度 > maxBytes 即拒绝，
	// 内存占用始终被 maxBytes+1 约束，不会因 gzip bomb 无界膨胀。
	decoded, err := io.ReadAll(io.LimitReader(r, maxBytes+1))
	if err != nil {
		return fmt.Errorf("gzip read: %w", err)
	}
	if int64(len(decoded)) > maxBytes {
		return fmt.Errorf("gzip decoded content exceeds limit: decoded size exceeds %d bytes", maxBytes)
	}
	msg.Content = string(decoded)
	msg.ContentEncoding = ""
	return nil
}

// InjectStoreIDIntoPayload 在 JSON 载荷中写入服务端消息 id（覆盖客户端自带的 id）。
// 非 JSON 载荷原样返回，ok=false。尽量保留原字段（含 content_encoding），仅增补 id。
func InjectStoreIDIntoPayload(payload []byte, id uint64) (out []byte, ok bool) {
	var obj map[string]any
	if err := json.Unmarshal(payload, &obj); err != nil {
		return payload, false
	}
	// JSON 字面量 "null" 反序列化成功且 obj == nil，直接写键会 panic。
	if obj == nil {
		return payload, false
	}
	obj["id"] = id
	b, err := json.Marshal(obj)
	if err != nil {
		return payload, false
	}
	return b, true
}

// GzipBase64Encode 将 UTF-8 明文 gzip 压缩后做 standard base64（与 DecodeMessageContent 对偶）。
func GzipBase64Encode(plain string) (string, error) {
	if plain == "" {
		return "", fmt.Errorf("empty plain text")
	}
	var buf bytes.Buffer
	w := gzip.NewWriter(&buf)
	if _, err := w.Write([]byte(plain)); err != nil {
		_ = w.Close()
		return "", err
	}
	if err := w.Close(); err != nil {
		return "", err
	}
	return base64.StdEncoding.EncodeToString(buf.Bytes()), nil
}
