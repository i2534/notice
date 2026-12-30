package resource

import (
	"crypto/hmac"
	"crypto/sha256"
	"encoding/base64"
	"encoding/binary"
	"errors"
	"fmt"
	"math"
	"path"
	"strings"
	"time"
)

const (
	signPayloadVersion = "v1"
	expSegLen          = 6
	sigSegLen          = 22
	sigBytes           = 16
)

// ErrBadSignInput 表示签名输入不合法(如过期时间溢出 uint32)。
var ErrBadSignInput = errors.New("签名输入不合法")

// Signer 负责资源 URL 的签发与验签,支持 current + previous 双密钥。
type Signer struct {
	current  [16]byte
	previous [16]byte
	hasPrev  bool
}

// NewSigner 构造签名器。secret 为空时回落 SHA256(authToken)[:16](现状口径)。
func NewSigner(secret, previousSecret, authToken string) *Signer {
	key := secret
	if key == "" {
		key = authToken
	}
	s := &Signer{current: deriveKey(key)}
	if previousSecret != "" {
		prevKey := previousSecret
		s.previous = deriveKey(prevKey)
		s.hasPrev = true
	}
	return s
}

func deriveKey(secret string) [16]byte {
	sum := sha256.Sum256([]byte(secret))
	var k [16]byte
	copy(k[:], sum[:16])
	return k
}

func signPayload(id, expSeg string) string {
	return signPayloadVersion + ":" + id + " " + expSeg
}

func macFor(key [16]byte, payload string) string {
	m := hmac.New(sha256.New, key[:])
	m.Write([]byte(payload))
	return base64.RawURLEncoding.EncodeToString(m.Sum(nil)[:sigBytes])
}

// SignSegments 返回 exp(6 字符)与 sig(22 字符)。
func (s *Signer) SignSegments(id string, exp time.Time) (string, string, error) {
	unix := exp.Unix()
	if unix <= 0 || unix > math.MaxUint32 {
		return "", "", fmt.Errorf("%w: 过期时间 %d 超出 uint32 范围", ErrBadSignInput, unix)
	}
	var buf [4]byte
	binary.BigEndian.PutUint32(buf[:], uint32(unix))
	expSeg := base64.RawURLEncoding.EncodeToString(buf[:])
	return expSeg, macFor(s.current, signPayload(id, expSeg)), nil
}

// SignURL 组装完整读取 URL。
func (s *Signer) SignURL(baseURL, id string, exp time.Time, ext string) (string, error) {
	// 签发方绝不能签出 ParseReadPath 自己读不回的 URL
	if !validID(id) {
		return "", fmt.Errorf("%w: id 形状非法", ErrBadSignInput)
	}
	ext = strings.ToLower(strings.TrimSpace(ext))
	if !isSafeExt(ext) {
		return "", fmt.Errorf("%w: 扩展名 %q 非法", ErrBadSignInput, ext)
	}
	expSeg, sig, err := s.SignSegments(id, exp)
	if err != nil {
		return "", err
	}
	baseURL = strings.TrimSuffix(baseURL, "/")
	return fmt.Sprintf("%s/api/res/%s/%s/%s%s", baseURL, id, expSeg, sig, ext), nil
}

// Verify 校验 id/exp/sig;now 用于过期判定。exp 与 sig 必须严格解码。
func (s *Signer) Verify(id, expSeg, sig string, now time.Time) bool {
	if !validID(id) || len(expSeg) != expSegLen || len(sig) != sigSegLen {
		return false
	}
	raw, err := base64.RawURLEncoding.Strict().DecodeString(expSeg)
	if err != nil || len(raw) != 4 {
		return false
	}
	exp := int64(binary.BigEndian.Uint32(raw))
	if now.Unix() > exp {
		return false
	}
	decoded, err := base64.RawURLEncoding.Strict().DecodeString(sig)
	if err != nil || len(decoded) != sigBytes {
		return false
	}
	payload := signPayload(id, expSeg)
	if hmac.Equal(decoded, mustDecode(macFor(s.current, payload))) {
		return true
	}
	if s.hasPrev && hmac.Equal(decoded, mustDecode(macFor(s.previous, payload))) {
		return true
	}
	return false
}

func mustDecode(s string) []byte {
	b, _ := base64.RawURLEncoding.DecodeString(s)
	return b
}

// ResPath 是读取路径的解析结果。
type ResPath struct {
	ID     string
	ExpSeg string
	Sig    string
	Ext    string
}

// ParseReadPath 解析 /api/res/<id>/<exp>/<sig>.<ext>。
func ParseReadPath(urlPath string) (ResPath, error) {
	rest, ok := strings.CutPrefix(urlPath, "/api/res/")
	if !ok {
		return ResPath{}, errors.New("路径前缀不是 /api/res/")
	}
	parts := strings.Split(rest, "/")
	if len(parts) != 3 {
		return ResPath{}, errors.New("路径段数不是 3")
	}
	id, expSeg, last := parts[0], parts[1], parts[2]
	if !validID(id) || len(expSeg) != expSegLen {
		return ResPath{}, errors.New("id 或 exp 形状非法")
	}
	// base64url 字母表不含 '.',按最后一个 '.' 切分无歧义
	dot := strings.LastIndexByte(last, '.')
	if dot <= 0 {
		return ResPath{}, errors.New("缺少扩展名")
	}
	sig, ext := last[:dot], last[dot:]
	if len(sig) != sigSegLen || ext == "." {
		return ResPath{}, errors.New("sig 或扩展名形状非法")
	}
	if ext != path.Ext(ext) || !isSafeExt(ext) {
		return ResPath{}, errors.New("扩展名非法")
	}
	expRaw, err := base64.RawURLEncoding.Strict().DecodeString(expSeg)
	if err != nil {
		return ResPath{}, errors.New("exp 非严格 base64url")
	}
	if len(expRaw) != 4 {
		return ResPath{}, errors.New("exp 解码后长度不是 4 字节")
	}
	if _, err := base64.RawURLEncoding.Strict().DecodeString(sig); err != nil {
		return ResPath{}, errors.New("sig 非严格 base64url")
	}
	return ResPath{ID: id, ExpSeg: expSeg, Sig: sig, Ext: strings.ToLower(ext)}, nil
}

// isSafeExt 限定扩展名字符集(小写字母与数字),避免把奇怪字符带进日志与索引。
func isSafeExt(ext string) bool {
	if len(ext) < 2 || len(ext) > 6 {
		return false
	}
	for i := 1; i < len(ext); i++ {
		c := ext[i]
		if (c < 'a' || c > 'z') && (c < '0' || c > '9') {
			return false
		}
	}
	return true
}
