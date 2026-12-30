package resource

import (
	"reflect"
	"strings"
	"testing"
)

const (
	testID  = "9kQm2XvT4pR7sLbN3wYd6A"
	testID2 = "Zm4pQ7wR2xT8sLbN3wYd1C"
)

func TestExtractIDsCoversWrappings(t *testing.T) {
	cases := []struct {
		name    string
		content string
		want    []string
	}{
		{"相对路径", "[语音](/api/res/" + testID + "/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.m4a)", []string{testID}},
		{"绝对 URL", "看这个 https://notice.example.com/api/res/" + testID + "/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.jpg 图", []string{testID}},
		{"去除重复", "/api/res/" + testID2 + "/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.m4a 与 /api/res/" + testID + "/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.jpg 与 /api/res/" + testID2 + "/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.jpg", []string{testID2, testID}},
		{"外链不算", "![x](https://cdn.example.com/a.jpg)", nil},
		{"旧端点不算", "x /api/image?n=a.jpg", nil},
	}
	for _, tc := range cases {
		got := ExtractIDs(tc.content)
		if !reflect.DeepEqual(got, tc.want) {
			t.Fatalf("%s: ExtractIDs = %v, want %v", tc.name, got, tc.want)
		}
	}
}

func TestRewriteURLsReplacesOnlyKnownIDs(t *testing.T) {
	content := "前 /api/res/" + testID + "/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.m4a 中 /api/res/" + testID2 + "/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.jpg 后"
	got := RewriteURLs(content, func(id, ext string) (string, bool) {
		if id != testID {
			return "", false
		}
		return "https://h/api/res/" + id + "/Zz9yX8/AAAAAAAAAAAAAAAAAAAAAA" + ext, true
	})
	if !strings.Contains(got, "https://h/api/res/"+testID+"/Zz9yX8/AAAAAAAAAAAAAAAAAAAAAA.m4a") {
		t.Fatalf("已知 id 未被替换: %s", got)
	}
	if !strings.Contains(got, "/api/res/"+testID2+"/Bq8fR2/") {
		t.Fatalf("未知 id 应原样保留: %s", got)
	}
	if !strings.HasPrefix(got, "前 ") || !strings.HasSuffix(got, " 后") {
		t.Fatalf("周边文本被破坏: %s", got)
	}
}

func TestRewriteURLsIdempotent(t *testing.T) {
	content := "![v](/api/res/" + testID + "/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.m4a)"
	same := func(id, ext string) (string, bool) {
		return "/api/res/" + id + "/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F" + ext, true
	}
	once := RewriteURLs(content, same)
	twice := RewriteURLs(once, same)
	if once != content || twice != content {
		t.Fatalf("同 URL 重写应幂等")
	}
}

func TestRewriteURLsNoMatchReturnsOriginal(t *testing.T) {
	content := "纯文本,没有任何资源"
	if got := RewriteURLs(content, func(string, string) (string, bool) { return "X", true }); got != content {
		t.Fatalf("无匹配时应原样返回: %s", got)
	}
}

func TestRewriteURLsAbsoluteHostContainingS(t *testing.T) {
	content := "见 https://s3.example.com/api/res/" + testID + "/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.jpg 图"
	got := RewriteURLs(content, func(id, ext string) (string, bool) {
		return "/api/res/" + id + "/Zz9yX8/AAAAAAAAAAAAAAAAAAAAAA" + ext, true
	})
	if strings.Contains(got, "s3.example.com") {
		t.Fatalf("host 前缀未被吃掉,残留 s3.example.com: %s", got)
	}
	if strings.Contains(got, "https://") {
		t.Fatalf("重写后不应残留任何绝对 URL 前缀: %s", got)
	}
	if got != "见 /api/res/"+testID+"/Zz9yX8/AAAAAAAAAAAAAAAAAAAAAA.jpg 图" {
		t.Fatalf("重写结果不符: %s", got)
	}
}

func TestExtractIDsRejectsWrongExtensionSeparator(t *testing.T) {
	pseudo := "/api/res/" + testID + "/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9FXjpg"
	if got := ExtractIDs(pseudo); len(got) != 0 {
		t.Fatalf("扩展名分隔符不是 '.' 时不应命中, got %v", got)
	}
	if got := RewriteURLs(pseudo, func(string, string) (string, bool) { return "REPLACED", true }); got != pseudo {
		t.Fatalf("伪命中应原样返回: %s", got)
	}
}
