package handlers

import (
	"fmt"
	"net/url"
	"strconv"
	"strings"
	"time"

	"notice-server/store"
)

// MaxQueryTopicLength 查询过滤用 topic / topic_prefix 的长度上限。
// 只做长度与控制字符校验,不做字符集白名单,因此 "$" 前缀主题(如 "$notice/ping")必须放行。
// 与 MQTT 发布主题的 MaxTopicLength(50)不同源:查询过滤是只读检索,放宽到 256。
const MaxQueryTopicLength = 256

// ParseMessagesQuery 解析 /messages 查询参数并产出 store.ListFilter。
// 任一非法输入返回可读 error(调用方转 400 响应);不设置 MaxScan,交由 store 兜底默认。
func ParseMessagesQuery(q url.Values) (store.ListFilter, error) {
	var f store.ListFilter

	// page_size:缺省或非法一律收敛到 ValidatePageSize 的合法区间。
	if s := q.Get("page_size"); s != "" {
		n, _ := strconv.Atoi(s)
		f.PageSize = ValidatePageSize(n)
	} else {
		f.PageSize = ValidatePageSize(0)
	}

	// before_id:排除式游标,必须是纯数字无符号整数。
	if s := q.Get("before_id"); s != "" {
		v, ok := ParseUintParam(s)
		if !ok {
			return f, fmt.Errorf("参数 before_id 不合法")
		}
		f.BeforeID = v
	}

	// topic 与 topic_prefix 互斥;各自仅做长度 + 控制字符校验(允许 "$" 前缀)。
	topic := q.Get("topic")
	prefix := q.Get("topic_prefix")
	if topic != "" && prefix != "" {
		return f, fmt.Errorf("topic 与 topic_prefix 不能同时使用")
	}
	if topic != "" {
		if err := validateQueryTopic("topic", topic); err != nil {
			return f, err
		}
		f.Topic = topic
	}
	if prefix != "" {
		if err := validateQueryTopic("topic_prefix", prefix); err != nil {
			return f, err
		}
		f.TopicPrefix = prefix
	}

	// since / until:闭区间时间范围。
	since, err := parseTimeParam(q.Get("since"))
	if err != nil {
		return f, err
	}
	until, err := parseTimeParam(q.Get("until"))
	if err != nil {
		return f, err
	}
	if since != nil && until != nil && since.After(*until) {
		return f, fmt.Errorf("since 不能晚于 until")
	}
	f.Since, f.Until = since, until
	return f, nil
}

// validateQueryTopic 查询 topic 的最小校验:长度上限 + 控制字符/NUL。
// 有意不复用 ValidateTopic:后者会拒绝 "$" 前缀,而 MQTT 系统主题(如 "$notice/ping")
// 是合法的查询目标。
func validateQueryTopic(name, s string) error {
	if len(s) > MaxQueryTopicLength {
		return fmt.Errorf("%s 长度不能超过 %d", name, MaxQueryTopicLength)
	}
	if ContainsControlOrNull(s) {
		return fmt.Errorf("%s 含非法控制字符", name)
	}
	return nil
}

// parseTimeParam 解析时间参数,消歧 unix 秒与 RFC3339:
//   - 空串 → nil(不设边界);
//   - 全数字 → 必须恰好 10 位(unix 秒),否则报错(拒绝毫秒/歧义数字串);
//   - 含小数点 → 报错(拒绝小数秒/毫秒);
//   - 其余 → time.Parse(time.RFC3339)(强制带时区)。
func parseTimeParam(raw string) (*time.Time, error) {
	s := strings.TrimSpace(raw)
	if s == "" {
		return nil, nil
	}
	if isAllDigits(s) {
		if len(s) != 10 {
			return nil, fmt.Errorf("时间参数需为 10 位 unix 秒(秒,非毫秒)")
		}
		sec, err := strconv.ParseInt(s, 10, 64)
		if err != nil {
			return nil, fmt.Errorf("时间参数不合法")
		}
		t := time.Unix(sec, 0).UTC()
		return &t, nil
	}
	if strings.Contains(s, ".") {
		return nil, fmt.Errorf("时间参数不接受小数秒(毫秒),请用整秒")
	}
	t, err := time.Parse(time.RFC3339, s)
	if err != nil {
		return nil, fmt.Errorf("时间参数需为 RFC3339(带时区)或 10 位 unix 秒")
	}
	return &t, nil
}

// isAllDigits 报告 s 是否非空且全部为 ASCII 数字。
func isAllDigits(s string) bool {
	if s == "" {
		return false
	}
	for _, r := range s {
		if r < '0' || r > '9' {
			return false
		}
	}
	return true
}
