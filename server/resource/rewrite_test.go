package resource

import (
	"strings"
	"testing"
	"time"

	"notice-server/badgeropts"
)

func TestRewriteReplacesExpiringURL(t *testing.T) {
	ix, err := OpenIndex(t.TempDir(), badgeropts.Params{})
	if err != nil {
		t.Fatal(err)
	}
	defer ix.Close()
	sg := NewSigner("", "", "tok")
	now := time.Now()

	id := "9kQm2XvT4pR7sLbN3wYd6A"
	exp := now.Add(-time.Hour) // 已经过期
	expSeg, sig, err := sg.SignSegments(id, exp)
	if err != nil {
		t.Fatal(err)
	}
	content := "语音 ![v](/api/res/" + id + "/" + expSeg + "/" + sig + ".m4a) 完"
	if err := ix.Upsert(Meta{ID: id, Size: 1, MIME: "audio/mp4", Ext: ".m4a", Kind: "audio",
		CreatedAt: now.Unix(), AccessExpiresAt: exp.Unix(), GCDeadline: ProtectedDeadline(now)}, 1, true, 0, 0, "t"); err != nil {
		t.Fatal(err)
	}

	rw := NewRewriter(ix, sg, 30*24*time.Hour, 7*24*time.Hour)
	// baseURL 传空串,重写结果是相对路径,便于直接喂给 ParseReadPath
	out := rw.Rewrite(content, "")
	if out == content {
		t.Fatal("过期 URL 应被重签")
	}
	const prefix, suffix = "语音 ![", ") 完"
	if !strings.HasPrefix(out, prefix) || !strings.HasSuffix(out, suffix) {
		t.Fatalf("周边文本被破坏: %s", out)
	}
	// 用本包的 URL 正则取出重写后的那一段(它落在 Markdown 包裹里,不能直接整段喂给 ParseReadPath)
	url := resURLRe.FindString(out)
	if url == "" {
		t.Fatalf("重写后应能在文本里找到资源 URL: %s", out)
	}
	p, err := ParseReadPath(url)
	if err != nil {
		t.Fatalf("重写后的路径不可解析: %v (%s)", err, url)
	}
	if !sg.Verify(p.ID, p.ExpSeg, p.Sig, now) {
		t.Fatal("重写后的 URL 必须立即可用")
	}
	meta, err := ix.Get(id)
	if err != nil {
		t.Fatal(err)
	}
	if meta.AccessExpiresAt <= now.Unix() {
		t.Fatal("窗口应被推进")
	}
}

func TestRewriteLeavesUnknownIDUntouched(t *testing.T) {
	ix, err := OpenIndex(t.TempDir(), badgeropts.Params{})
	if err != nil {
		t.Fatal(err)
	}
	defer ix.Close()
	rw := NewRewriter(ix, NewSigner("", "", "tok"), 30*24*time.Hour, 7*24*time.Hour)
	content := "![v](/api/res/9kQm2XvT4pR7sLbN3wYd6A/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.m4a)"
	if got := rw.Rewrite(content, "https://h"); got != content {
		t.Fatalf("未知 id 必须原样返回: %s", got)
	}
}

func TestRewriteStableWithinWindow(t *testing.T) {
	ix, err := OpenIndex(t.TempDir(), badgeropts.Params{})
	if err != nil {
		t.Fatal(err)
	}
	defer ix.Close()
	sg := NewSigner("", "", "tok")
	now := time.Now()
	id := "9kQm2XvT4pR7sLbN3wYd6A"
	// 剩余窗口(60 天)远大于 advance(30 天):不应推进,URL 应保持稳定
	exp := now.Add(60 * 24 * time.Hour)
	if err := ix.Upsert(Meta{ID: id, Size: 1, Ext: ".m4a", MIME: "audio/mp4",
		AccessExpiresAt: exp.Unix(), GCDeadline: ProtectedDeadline(now)}, 1, true, 0, 0, "t"); err != nil {
		t.Fatal(err)
	}
	rw := NewRewriter(ix, sg, 30*24*time.Hour, 7*24*time.Hour)
	in := "![v](/api/res/" + id + "/AAAAAA/BBBBBBBBBBBBBBBBBBBBBB.m4a)"
	// baseURL 传空串,重写结果是相对路径;再从 Markdown 包裹里取出那一段交 ParseReadPath
	out := rw.Rewrite(in, "")
	url := resURLRe.FindString(out)
	if url == "" {
		t.Fatalf("重写后应能找到资源 URL: %s", out)
	}
	p, err := ParseReadPath(url)
	if err != nil {
		t.Fatal(err)
	}
	if !sg.Verify(p.ID, p.ExpSeg, p.Sig, now) {
		t.Fatal("重写结果应可验证")
	}
	got, _ := ix.Get(id)
	if got.AccessExpiresAt != exp.Unix() {
		t.Fatalf("窗口未到阈值时不应推进: %d", got.AccessExpiresAt)
	}
}
