package resource

import (
	"path"
	"regexp"
	"strings"
)

// resURLRe 匹配本服务资源 URL:可选 scheme+host,后接 /api/res/<id>/<exp>/<sig>.<ext>。
var resURLRe = regexp.MustCompile(`(?i)(https?://[^\s"'<>)\]]*)?(/api/res/([A-Za-z0-9_-]{22})/([A-Za-z0-9_-]{6})/([A-Za-z0-9_-]{22})\.[A-Za-z0-9]{1,5})`)

// ExtractIDs 返回 content 中出现的全部资源 id(去重,保持出现顺序)。
func ExtractIDs(content string) []string {
	ms := resURLRe.FindAllStringSubmatch(content, -1)
	if len(ms) == 0 {
		return nil
	}
	seen := make(map[string]struct{}, len(ms))
	out := make([]string, 0, len(ms))
	for _, m := range ms {
		id := m[3]
		if _, ok := seen[id]; ok {
			continue
		}
		seen[id] = struct{}{}
		out = append(out, id)
	}
	return out
}

// RewriteURLs 对 content 中每个资源 URL 调用 fn(id, ext);fn 返回 ok=false 时原样保留。
func RewriteURLs(content string, fn func(id, ext string) (string, bool)) string {
	locs := resURLRe.FindAllStringSubmatchIndex(content, -1)
	if len(locs) == 0 {
		return content
	}
	var b strings.Builder
	b.Grow(len(content))
	last := 0
	for _, loc := range locs {
		id := content[loc[6]:loc[7]]
		ext := path.Ext(content[loc[4]:loc[5]])
		repl, ok := fn(id, ext)
		if !ok || repl == "" {
			continue
		}
		b.WriteString(content[last:loc[0]])
		b.WriteString(repl)
		last = loc[1]
	}
	b.WriteString(content[last:])
	return b.String()
}
