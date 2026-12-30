package resource

import (
	"bytes"
	"encoding/base64"
	"errors"
	"strings"
	"testing"
	"time"
)

func mustSigner(t *testing.T) *Signer {
	t.Helper()
	return NewSigner("", "", "notice123")
}

func TestSignRoundTrip(t *testing.T) {
	s := mustSigner(t)
	exp := time.Unix(1760000000, 0)
	id := "9kQm2XvT4pR7sLbN3wYd6A"
	expSeg, sig, err := s.SignSegments(id, exp)
	if err != nil {
		t.Fatal(err)
	}
	if len(expSeg) != 6 || len(sig) != 22 {
		t.Fatalf("段长度错: %d/%d", len(expSeg), len(sig))
	}
	if !s.Verify(id, expSeg, sig, time.Unix(1759999999, 0)) {
		t.Fatal("应验签通过")
	}
	if s.Verify("9kQm2XvT4pR7sLbN3wYd6B", expSeg, sig, time.Unix(1759999999, 0)) {
		t.Fatal("篡改 id 不应通过")
	}
	if s.Verify(id, expSeg, sig, time.Unix(1760000001, 0)) {
		t.Fatal("过期不应通过")
	}
}

func TestSignUsesPreviousSecret(t *testing.T) {
	old := NewSigner("oldsecret", "", "notice123")
	exp := time.Unix(1760000000, 0)
	expSeg, sig, err := old.SignSegments("9kQm2XvT4pR7sLbN3wYd6A", exp)
	if err != nil {
		t.Fatal(err)
	}
	rotated := NewSigner("newsecret", "oldsecret", "notice123")
	if !rotated.Verify("9kQm2XvT4pR7sLbN3wYd6A", expSeg, sig, time.Unix(1759999999, 0)) {
		t.Fatal("previous 密钥应仍可验签")
	}
}

func TestSignRejectsOverflowExpiry(t *testing.T) {
	s := mustSigner(t)
	tooFar := time.Unix(int64(1)<<33, 0) // > math.MaxUint32
	if _, _, err := s.SignSegments("9kQm2XvT4pR7sLbN3wYd6A", tooFar); err == nil {
		t.Fatal("超出 uint32 的过期时间应拒签")
	}
}

func TestVerifyRejectsNonCanonicalSigSpelling(t *testing.T) {
	s := mustSigner(t)
	exp := time.Unix(1760000000, 0)
	id := "9kQm2XvT4pR7sLbN3wYd6A"
	expSeg, sig, err := s.SignSegments(id, exp)
	if err != nil {
		t.Fatal(err)
	}
	const alpha = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
	last := sig[len(sig)-1]
	i := strings.IndexByte(alpha, last)
	if i < 0 {
		t.Fatal("sig 末位不在 base64url 字母表内")
	}
	// 16 字节 = 21*6 + 2:末位字符只有高 2 bit 是数据位,低 4 bit 是填充。
	// 保序变体(低 4 bit 改成 0001)在宽松解码下还原**同一** 16 字节,只有 Strict 能拒。
	alt := alpha[(i&0x30)|0x01]
	if alt == last {
		t.Fatal("需要构造一个不同的字母表字符")
	}
	nonCanonical := sig[:len(sig)-1] + string(alt)

	canonicalRaw, err1 := base64.RawURLEncoding.DecodeString(sig)
	looseRaw, err2 := base64.RawURLEncoding.DecodeString(nonCanonical)
	if err1 != nil || err2 != nil || !bytes.Equal(canonicalRaw, looseRaw) {
		t.Fatalf("前提不成立:宽松解码应还原同一字节 (err1=%v err2=%v)", err1, err2)
	}
	if _, err := base64.RawURLEncoding.Strict().DecodeString(nonCanonical); err == nil {
		t.Fatal("Strict 解码必须拒绝非规范拼写")
	}
	if s.Verify(id, expSeg, nonCanonical, time.Unix(1759999999, 0)) {
		t.Fatal("非规范拼写不应验签通过")
	}
}

func TestVerifyAcceptsExactlyAtExpiry(t *testing.T) {
	s := mustSigner(t)
	id := "9kQm2XvT4pR7sLbN3wYd6A"
	exp := time.Unix(1760000000, 0)
	expSeg, sig, err := s.SignSegments(id, exp)
	if err != nil {
		t.Fatal(err)
	}
	if !s.Verify(id, expSeg, sig, exp) {
		t.Fatal("now == exp 时必须验签通过(到点仍有效)")
	}
	if s.Verify(id, expSeg, sig, exp.Add(time.Second)) {
		t.Fatal("now > exp 必须拒绝")
	}
}

func TestVerifyRejectsOldSecretWhenNoPrevious(t *testing.T) {
	old := NewSigner("oldsecret", "", "notice123")
	exp := time.Unix(1760000000, 0)
	expSeg, sig, err := old.SignSegments("9kQm2XvT4pR7sLbN3wYd6A", exp)
	if err != nil {
		t.Fatal(err)
	}
	fresh := NewSigner("newsecret", "", "notice123")
	if fresh.Verify("9kQm2XvT4pR7sLbN3wYd6A", expSeg, sig, time.Unix(1759999999, 0)) {
		t.Fatal("未配置 previous 时,旧密钥签名必须被拒")
	}
}

func TestSignURLRejectsBadInput(t *testing.T) {
	s := mustSigner(t)
	exp := time.Unix(1760000000, 0)
	id := "9kQm2XvT4pR7sLbN3wYd6A"
	if _, err := s.SignURL("https://h", "tooshort", exp, ".jpg"); !errors.Is(err, ErrBadSignInput) {
		t.Fatalf("非法 id 应返回 ErrBadSignInput, got %v", err)
	}
	if _, err := s.SignURL("https://h", id, exp, "../etc"); !errors.Is(err, ErrBadSignInput) {
		t.Fatalf("非法扩展名应返回 ErrBadSignInput, got %v", err)
	}
	u, err := s.SignURL("https://h", id, exp, ".JPG")
	if err != nil {
		t.Fatalf("大写扩展名应被规范化而不是拒绝: %v", err)
	}
	if !strings.HasSuffix(u, ".jpg") {
		t.Fatalf("扩展名应规范化为小写: %s", u)
	}
}

func TestSignURLAndParseReadPath(t *testing.T) {
	s := mustSigner(t)
	exp := time.Unix(1760000000, 0)
	id := "9kQm2XvT4pR7sLbN3wYd6A"
	u, err := s.SignURL("https://notice.example.com/", id, exp, ".m4a")
	if err != nil {
		t.Fatal(err)
	}
	if !strings.HasPrefix(u, "https://notice.example.com/api/res/"+id+"/") || !strings.HasSuffix(u, ".m4a") {
		t.Fatalf("URL 形状错: %s", u)
	}
	got, err := ParseReadPath(strings.TrimPrefix(u, "https://notice.example.com"))
	if err != nil {
		t.Fatal(err)
	}
	if got.ID != id || got.Ext != ".m4a" || !s.Verify(got.ID, got.ExpSeg, got.Sig, time.Unix(1759999999, 0)) {
		t.Fatalf("解析结果错: %+v", got)
	}
}

func TestParseReadPathRejectsBadShapes(t *testing.T) {
	bad := []string{
		"/api/res/",
		"/api/res/tooshort/AAAAAAAA/AAAA",
		// exp 段 7 字符(比规定多 1 位):应在长度检查上被拒
		"/api/res/9kQm2XvT4pR7sLbN3wYd6A/Bq8fR2w/5tYh8KpQ2mZx4VnB7cLd9F.jpg",
		// 形状合法但没有扩展名
		"/api/res/9kQm2XvT4pR7sLbN3wYd6A/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F",
	}
	for _, p := range bad {
		if _, err := ParseReadPath(p); err == nil {
			t.Fatalf("%s 应被拒绝", p)
		}
	}
}

func TestVerifyRejectsWrongSigLength(t *testing.T) {
	s := mustSigner(t)
	if s.Verify("9kQm2XvT4pR7sLbN3wYd6A", "Bq8fR2", base64.RawURLEncoding.EncodeToString([]byte("short")), time.Unix(1, 0)) {
		t.Fatal("长度不足的 sig 不应通过")
	}
}
