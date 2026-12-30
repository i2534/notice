package audit

import (
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
	"time"

	"notice-server/logger"
)

// Event 一条审计事件。绝不放明文 token 与消息正文。
type Event struct {
	Event         string
	TS            time.Time
	IP            string
	Channel       string // http | mqtt
	Method        string
	Path          string
	Topic         string
	Status        string
	Client        string
	CredentialRef string
}

// Logger 负责脱敏与事件落地。
type Logger struct {
	pepper []byte
	emit   func(Event)
}

// New 构造审计 logger;emit 为 nil 时使用 DefaultEmit。
func New(pepper []byte, emit func(Event)) *Logger {
	if emit == nil {
		emit = DefaultEmit
	}
	return &Logger{pepper: pepper, emit: emit}
}

// CredentialRef 返回 token 的 HMAC 摘要(前 16 个十六进制字符);空 token 或空 pepper 返回空串。
func (l *Logger) CredentialRef(token string) string {
	if l == nil || token == "" || len(l.pepper) == 0 {
		return ""
	}
	mac := hmac.New(sha256.New, l.pepper)
	mac.Write([]byte(token))
	return hex.EncodeToString(mac.Sum(nil))[:16]
}

// Log 补齐时间戳后落地。
func (l *Logger) Log(ev Event) {
	if l == nil || l.emit == nil {
		return
	}
	if ev.TS.IsZero() {
		ev.TS = time.Now()
	}
	l.emit(ev)
}

// DefaultEmit 把事件写入现有主日志。
func DefaultEmit(ev Event) {
	logger.Info("audit",
		"event", ev.Event,
		"ts", ev.TS.Format(time.RFC3339Nano),
		"ip", ev.IP,
		"channel", ev.Channel,
		"method", ev.Method,
		"path", ev.Path,
		"topic", ev.Topic,
		"status", ev.Status,
		"client", ev.Client,
		"credential_ref", ev.CredentialRef,
	)
}

// LoadOrCreatePepper 读取或生成 32 字节 pepper;自动创建父目录,文件权限固定 0600。
// 既有 pepper 长度异常时 fail-fast 返回错误,绝不覆盖,避免破坏凭证摘要的可关联性。
func LoadOrCreatePepper(path string) ([]byte, error) {
	data, err := os.ReadFile(path)
	switch {
	case err == nil:
		if len(data) != 32 {
			return nil, fmt.Errorf("audit: pepper 文件长度异常(%d != 32),拒绝覆盖: %s", len(data), path)
		}
		// 既有文件也尽量收紧到 0600;chmod 失败不致命(chmod 不适用于所有平台)。
		_ = os.Chmod(path, 0o600)
		return data, nil
	case errors.Is(err, fs.ErrNotExist):
		if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
			return nil, err
		}
		buf := make([]byte, 32)
		if _, err := rand.Read(buf); err != nil {
			return nil, err
		}
		if err := os.WriteFile(path, buf, 0o600); err != nil {
			return nil, err
		}
		return buf, nil
	default:
		return nil, err
	}
}
