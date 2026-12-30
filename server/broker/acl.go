package broker

import (
	"strings"

	mqtt "github.com/mochi-mqtt/server/v2"
)

// ACL 不可变主题匹配器。条目是「字面命名空间前缀」,不是 MQTT filter。
type ACL struct {
	publishAllow   []string
	subscribeAllow []string
	deny           []string
}

// NewACL 构造匹配器;含通配符(#/+)、空白的条目被剔除,返回被剔除的条目供告警。
func NewACL(publishAllow, subscribeAllow, deny []string) (*ACL, []string) {
	var dropped []string
	normalize := func(in []string) []string {
		out := make([]string, 0, len(in))
		for _, raw := range in {
			s := strings.TrimSpace(raw)
			if s == "" {
				continue
			}
			if strings.ContainsAny(s, "#+") {
				dropped = append(dropped, raw)
				continue
			}
			// 含 # / + 的条目已在上方被剔除,这里只去尾斜杠
			s = strings.TrimSuffix(s, "/")
			if s != "" {
				out = append(out, s)
			}
		}
		return out
	}
	return &ACL{
		publishAllow:   normalize(publishAllow),
		subscribeAllow: normalize(subscribeAllow),
		deny:           normalize(deny),
	}, dropped
}

// stripSharePrefix 去掉共享订阅前缀 $share/<group>/。
func stripSharePrefix(topic string) string {
	const prefix = "$share/"
	if !strings.HasPrefix(topic, prefix) {
		return topic
	}
	rest := topic[len(prefix):]
	if i := strings.IndexByte(rest, '/'); i >= 0 {
		return rest[i+1:]
	}
	return rest
}

func prefixMatch(topic, ns string) bool {
	return topic == ns || strings.HasPrefix(topic, ns+"/")
}

// Allowed 判定主题是否在允许集内:deny 优先,大小写不敏感。
func (a *ACL) Allowed(topic string, write bool) bool {
	if a == nil {
		return true
	}
	t := strings.ToLower(stripSharePrefix(strings.TrimSpace(topic)))
	for _, d := range a.deny {
		if prefixMatch(t, strings.ToLower(d)) {
			return false
		}
	}
	allow := a.subscribeAllow
	if write {
		allow = a.publishAllow
	}
	for _, ns := range allow {
		if prefixMatch(t, strings.ToLower(ns)) {
			return true
		}
	}
	return false
}

// countProviders 统计提供指定事件的 hook 数(纯函数,便于单测)。
func countProviders(hooks []mqtt.Hook, event byte) int {
	n := 0
	for _, h := range hooks {
		if h.Provides(event) {
			n++
		}
	}
	return n
}
