package broker

import (
	"crypto/subtle"
	"encoding/json"
	"fmt"
	"math"
	"net"
	"path/filepath"
	"strings"
	"time"

	badgerdb "github.com/dgraph-io/badger/v4"
	mqtt "github.com/mochi-mqtt/server/v2"
	"github.com/mochi-mqtt/server/v2/hooks/storage/badger"
	"github.com/mochi-mqtt/server/v2/listeners"
	"github.com/mochi-mqtt/server/v2/packets"

	"notice-server/audit"
	"notice-server/badgeropts"
	"notice-server/logger"
	"notice-server/ratelimit"
	"notice-server/store"
)

const (
	// mqttStorageDir MQTT 持久化存储子目录
	mqttStorageDir = "mqtt"
)

// Message 推送消息结构
type Message struct {
	ID              uint64       `json:"id,omitempty"` // 服务端消息库 id（由 MessageStoreHook 在分发前注入）
	Title           string       `json:"title"`
	Content         string       `json:"content"`
	ContentEncoding string       `json:"content_encoding,omitempty"` // 如 gzip+base64，见 DecodeMessageContent
	Extra           any          `json:"extra,omitempty"`
	Timestamp       FlexibleTime `json:"timestamp"`
	Client          string       `json:"client,omitempty"` // 发送端标识：web / android / cli / webhook
}

// FlexibleTime 与 time.Time 兼容的 JSON 时间类型，同时接受 Rust 内核
// notice-protocol（core/notice-protocol/src/model.rs）发布的毫秒整数 timestamp：
//   - null            → time.Time{}（零值）
//   - 数字            → 毫秒整数，time.UnixMilli(ms)
//   - RFC3339(Nano) 字符串 → 与 time.Time 默认 JSON 行为一致
//
// MarshalJSON 输出与 time.Time 完全一致的 RFC3339(Nano) 字符串，保证实时载荷、
// webhook 发送与既有客户端（如 Android parseRfc3339ToMillis）兼容。
type FlexibleTime time.Time

// Time 返回底层 time.Time。
func (f FlexibleTime) Time() time.Time { return time.Time(f) }

// NewFlexibleTime 由 time.Time 构造 FlexibleTime。
func NewFlexibleTime(t time.Time) FlexibleTime { return FlexibleTime(t) }

// UnmarshalJSON 接受 null / 毫秒整数 / RFC3339(RFC3339Nano) 字符串。
func (f *FlexibleTime) UnmarshalJSON(data []byte) error {
	s := strings.TrimSpace(string(data))
	if s == "null" {
		*f = FlexibleTime(time.Time{})
		return nil
	}
	if len(s) > 0 && s[0] == '"' {
		// RFC3339 / RFC3339Nano 字符串（与 time.Time.UnmarshalJSON 相同）
		var t time.Time
		if err := json.Unmarshal(data, &t); err != nil {
			return fmt.Errorf("timestamp 字符串解析失败: %w", err)
		}
		*f = FlexibleTime(t)
		return nil
	}
	// 数字：毫秒整数（Rust 内核 serialize 格式）
	var ms int64
	if err := json.Unmarshal(data, &ms); err != nil {
		return fmt.Errorf("timestamp 需为毫秒整数: %w", err)
	}
	*f = FlexibleTime(time.UnixMilli(ms))
	return nil
}

// MarshalJSON 输出 RFC3339(Nano) 字符串，与 time.Time 默认 JSON 输出完全一致。
func (f FlexibleTime) MarshalJSON() ([]byte, error) {
	return time.Time(f).MarshalJSON()
}

// Config Broker 配置
type Config struct {
	SessionExpiry  uint32             // 会话过期时间（秒）
	MessageExpiry  uint32             // 消息过期时间（秒）
	AuthToken      string             // 认证 Token，为空则不校验
	StorageEnabled bool               // 是否启用持久化存储
	StoragePath    string             // 持久化存储路径
	Badger         badgeropts.Params  // Badger 内存参数（与消息库共用 badgeropts.Options）
	AuthLimiter    *ratelimit.Limiter // 认证失败限流（与 Webhook 共用时可防暴力尝试），nil 则不限流

	ACLPublishAllow   []string // 允许发布的命名空间前缀
	ACLSubscribeAllow []string // 允许订阅/读取的命名空间前缀
	ACLDeny           []string // 显式拒绝
	ACLEnforce        bool     // true=拦截;false=仅观察

	Metrics MetricsSink // 指标接收器，nil 则不计数

	Auditor *audit.Logger // 审计写入器，nil 则不写审计

	// RefBinder 由 resource 层实现:登记消息内容里的资源强引用,nil 则跳过。
	RefBinder RefBinder
}

// RefBinder 登记一条消息内容里引用的资源(强引用边)。
type RefBinder interface {
	BindContentRefs(token string, msgID uint64, content string)
}

// Broker MQTT Broker 服务
type Broker struct {
	server       *mqtt.Server
	topic        string
	config       Config
	storeManager *store.Manager
	acl          *ACL
}

// New 创建新的 Broker
func New(topic string, cfg Config, m *store.Manager) *Broker {
	return &Broker{
		topic:        topic,
		config:       cfg,
		storeManager: m,
	}
}

// Start 启动 MQTT Broker
func (b *Broker) Start(tcpAddr, wsAddr string) error {
	// 使用我们的 logger
	mqttLogger := logger.Get()

	b.server = mqtt.New(&mqtt.Options{
		InlineClient: true,
		Logger:       mqttLogger,
		Capabilities: &mqtt.Capabilities{
			MaximumClients:               math.MaxInt64,                 // 最大客户端数（无限制）
			MaximumSessionExpiryInterval: b.config.SessionExpiry,        // 会话过期时间
			MaximumClientWritesPending:   1024,                          // 最大待写入消息数
			MaximumMessageExpiryInterval: int64(b.config.MessageExpiry), // 消息过期时间
			ReceiveMaximum:               1024,                          // 最大接收队列
			MaximumInflight:              8192,                          // 最大飞行中消息数
			MaximumQos:                   2,                             // 最大 QoS 级别（支持 QoS 0/1/2）
		},
		ClientNetWriteBufferSize: 4096, // 客户端写缓冲区
		ClientNetReadBufferSize:  4096, // 客户端读缓冲区
	})

	logger.Info("MQTT 配置加载",
		"session_expiry", b.config.SessionExpiry,
		"message_expiry", b.config.MessageExpiry,
	)

	// added 记录本次实际注册成功的 hook，用于启动时断言 provider 不变式。
	var added []mqtt.Hook

	// 添加持久化存储钩子（必须最先添加，以便加载已保存的会话和订阅）
	if b.config.StorageEnabled && b.config.StoragePath != "" {
		mqttPath := filepath.Join(b.config.StoragePath, mqttStorageDir)
		bp := b.config.Badger.Normalized()
		mqttBadgerOpts := badgeropts.Options(mqttPath, b.config.Badger).WithLoggingLevel(badgerdb.INFO)
		storageHook := new(badger.Hook)
		if err := b.server.AddHook(storageHook, &badger.Options{
			Path:    mqttPath,
			Options: &mqttBadgerOpts,
		}); err != nil {
			return err
		}
		added = append(added, storageHook)
		logger.Info("MQTT 持久化存储已启用", "path", mqttPath,
			"badger_memtable_mb", bp.MemTableMB,
			"badger_block_cache_mb", bp.BlockCacheMB,
			"badger_num_memtables", bp.NumMemtables,
		)
	}

	// 构造 ACL 匹配器：任一 allow 为空时默认派生「默认主题 + $notice」，deny 为空默认拒绝 $SYS。
	publishAllow := b.config.ACLPublishAllow
	subscribeAllow := b.config.ACLSubscribeAllow
	if len(publishAllow) == 0 {
		publishAllow = []string{b.topic, "$notice"}
	}
	if len(subscribeAllow) == 0 {
		subscribeAllow = []string{b.topic, "$notice"}
	}
	deny := b.config.ACLDeny
	if len(deny) == 0 {
		deny = []string{"$SYS"}
	}
	acl, dropped := NewACL(publishAllow, subscribeAllow, deny)
	for _, entry := range dropped {
		logger.Warn("ACL 条目含通配符,已忽略(条目应为字面命名空间前缀)", "entry", entry)
	}
	b.acl = acl
	if !acl.Allowed(b.topic, true) {
		logger.Warn("mqtt.topic 不在 ACL 发布允许集内", "topic", b.topic)
	}
	logger.Info("MQTT ACL 已加载",
		"enforce", b.config.ACLEnforce,
		"publish_allow", publishAllow,
		"subscribe_allow", subscribeAllow,
		"deny", deny,
	)

	// 启用 Token 认证（可选限流防暴力尝试）
	authHook := &AuthHook{
		token:   b.config.AuthToken,
		limiter: b.config.AuthLimiter,
		acl:     acl,
		enforce: b.config.ACLEnforce,
		metrics: b.config.Metrics,
		auditor: b.config.Auditor,
	}
	if err := b.server.AddHook(authHook, nil); err != nil {
		return err
	}
	added = append(added, authHook)
	logger.Info("MQTT Token 认证已启用")
	if b.config.AuthLimiter != nil {
		logger.Info("MQTT 认证限流已启用")
	}

	// 添加指标钩子（发布入口计数，仅在注入 MetricsSink 时启用）
	if b.config.Metrics != nil {
		metricsHook := &MetricsHook{sink: b.config.Metrics}
		if err := b.server.AddHook(metricsHook, nil); err != nil {
			return err
		}
		added = append(added, metricsHook)
	}

	// 添加日志钩子
	logHook := new(LogHook)
	if err := b.server.AddHook(logHook, nil); err != nil {
		return err
	}
	added = append(added, logHook)

	// 添加消息存储钩子（记录所有发布的消息）
	if b.storeManager != nil && b.storeManager.IsEnabled() {
		storeHook := &MessageStoreHook{
			manager: b.storeManager,
			token:   b.config.AuthToken,
			metrics: b.config.Metrics,
			binder:  b.config.RefBinder,
		}
		if err := b.server.AddHook(storeHook, nil); err != nil {
			return err
		}
		added = append(added, storeHook)
		logger.Info("消息历史记录已启用")
	}

	// provider 不变式:mochi 对 OnACLCheck/OnConnectAuthenticate 是「或」语义,
	// 零 provider 会全量拒绝,多于一个会被恒 true 的 provider 短路。
	if n := countProviders(added, mqtt.OnACLCheck); n != 1 {
		return fmt.Errorf("OnACLCheck provider 数应为 1,实为 %d", n)
	}
	if n := countProviders(added, mqtt.OnConnectAuthenticate); n != 1 {
		return fmt.Errorf("OnConnectAuthenticate provider 数应为 1,实为 %d", n)
	}

	// TCP 监听器
	tcp := listeners.NewTCP(listeners.Config{
		ID:      "tcp",
		Address: tcpAddr,
	})
	if err := b.server.AddListener(tcp); err != nil {
		return err
	}
	logger.Info("MQTT TCP 监听", "addr", tcpAddr)

	// WebSocket 监听器
	ws := listeners.NewWebsocket(listeners.Config{
		ID:      "ws",
		Address: wsAddr,
	})
	if err := b.server.AddListener(ws); err != nil {
		return err
	}
	logger.Info("MQTT WebSocket 监听", "addr", wsAddr)

	// 启动服务器
	go func() {
		if err := b.server.Serve(); err != nil {
			logger.Error("MQTT Broker 错误", "error", err)
		}
	}()

	logger.Info("MQTT Broker 已启动")
	return nil
}

// Publish 发布消息到指定主题
func (b *Broker) Publish(topic string, msg Message) error {
	if b.acl != nil && !b.acl.Allowed(topic, true) {
		if b.config.ACLEnforce {
			return fmt.Errorf("topic %q 不在发布允许集内", topic)
		}
		logger.Warn("服务端发布主题不在 ACL 允许集内(观察模式)", "topic", topic)
	}
	payload, err := json.Marshal(msg)
	if err != nil {
		return err
	}
	return b.server.Publish(topic, payload, false, 1)
}

// PublishToDefault 发布消息到默认主题
func (b *Broker) PublishToDefault(msg Message) error {
	return b.Publish(b.topic, msg)
}

// Clients 获取所有已连接的客户端（排除内置客户端）
func (b *Broker) Clients() []*mqtt.Client {
	var result []*mqtt.Client
	for _, cl := range b.server.Clients.GetAll() {
		if cl.ID != "inline" && len(cl.ID) > 0 && cl.ID[0] != '$' {
			result = append(result, cl)
		}
	}
	return result
}

// ClientCount 获取当前连接的客户端数量（排除内置客户端）
func (b *Broker) ClientCount() int {
	count := 0
	for _, cl := range b.server.Clients.GetAll() {
		// 排除内置客户端（以 "inline" 开头）
		if cl.ID != "inline" && len(cl.ID) > 0 && cl.ID[0] != '$' {
			count++
		}
	}
	return count
}

// Close 关闭 Broker
func (b *Broker) Close() error {
	return b.server.Close()
}

// TCPAddr 返回 TCP 监听地址（如 "127.0.0.1:12345"），用于测试。未启动或无 TCP 监听时返回空字符串。
func (b *Broker) TCPAddr() string {
	if b.server == nil {
		return ""
	}
	l, ok := b.server.Listeners.Get("tcp")
	if !ok {
		return ""
	}
	return l.Address()
}

// LogHook 日志钩子
type LogHook struct {
	mqtt.HookBase
}

func (h *LogHook) ID() string {
	return "log-hook"
}

func (h *LogHook) Provides(b byte) bool {
	return b == mqtt.OnConnect ||
		b == mqtt.OnDisconnect ||
		b == mqtt.OnSubscribed ||
		b == mqtt.OnPublished ||
		b == mqtt.OnSessionEstablished ||
		b == mqtt.OnQosPublish ||
		b == mqtt.OnQosComplete ||
		b == mqtt.OnClientExpired
}

func (h *LogHook) OnConnect(cl *mqtt.Client, pk packets.Packet) error {
	logger.Info("MQTT 客户端连接", "client_id", cl.ID)
	return nil
}

func (h *LogHook) OnSessionEstablished(cl *mqtt.Client, pk packets.Packet) {
	// 只有当有待发送的离线消息时才记录
	if cl.State.Inflight.Len() > 0 {
		logger.Info("MQTT 会话恢复", "client_id", cl.ID, "pending_messages", cl.State.Inflight.Len())
	}
}

func (h *LogHook) OnQosPublish(cl *mqtt.Client, pk packets.Packet, sent int64, resends int) {
	// 只记录离线消息入队（客户端已断开时）
	if cl.Closed() {
		logger.Debug("离线消息入队", "client_id", cl.ID, "topic", pk.TopicName)
	}
}

func (h *LogHook) OnQosComplete(cl *mqtt.Client, pk packets.Packet) {
	logger.Debug("MQTT QoS 消息完成",
		"client_id", cl.ID,
		"packet_id", pk.PacketID,
	)
}

func (h *LogHook) OnDisconnect(cl *mqtt.Client, err error, expire bool) {
	if err != nil {
		// 客户端主动关闭（如刷新、关页）时常见 "use of closed network connection"，降为 Debug 减少噪音
		if strings.Contains(err.Error(), "closed network connection") {
			logger.Debug("MQTT 客户端断开", "client_id", cl.ID, "error", err)
			return
		}
		logger.Info("MQTT 客户端断开", "client_id", cl.ID, "error", err)
	} else {
		logger.Info("MQTT 客户端断开", "client_id", cl.ID)
	}
}

func (h *LogHook) OnClientExpired(cl *mqtt.Client) {
	logger.Info("MQTT 会话已过期并清除", "client_id", cl.ID)
}

func (h *LogHook) OnSubscribed(cl *mqtt.Client, pk packets.Packet, reasonCodes []byte) {
	for _, sub := range pk.Filters {
		logger.Debug("MQTT 客户端订阅", "client_id", cl.ID, "topic", sub.Filter)
	}
}

func (h *LogHook) OnPublished(cl *mqtt.Client, pk packets.Packet) {
	logger.Debug("MQTT 消息发布", "topic", pk.TopicName, "payload_size", len(pk.Payload))
}

// AuthHook Token 认证钩子
type AuthHook struct {
	mqtt.HookBase
	token   string
	limiter *ratelimit.Limiter
	acl     *ACL
	enforce bool
	metrics MetricsSink
	auditor *audit.Logger
}

func (h *AuthHook) ID() string {
	return "token-auth"
}

func (h *AuthHook) Provides(b byte) bool {
	return b == mqtt.OnConnectAuthenticate || b == mqtt.OnACLCheck
}

// mqttClientIP 从 MQTT 客户端连接取 IP（cl.Net.Remote 格式为 "host:port"）
func mqttClientIP(remote string) string {
	remote = strings.TrimSpace(remote)
	if remote == "" {
		return ""
	}
	host, _, err := net.SplitHostPort(remote)
	if err != nil {
		return remote
	}
	return host
}

// attemptedCredential 选择用于「按错误凭证」限流的 key:password 优先,为空则用 username。
// 原因:第三种认证方式(username 常量 + password=真实 token)下,以 username 为 key 会在
// 20 次失败后把使用同一常量 username 的合法客户端一起封禁。
func attemptedCredential(username, password string) string {
	if password != "" {
		return password
	}
	return username
}

// authContext 返回客户端 ID 与 IP,容错 nil 客户端。
func authContext(cl *mqtt.Client) (clientID, ip string) {
	if cl == nil {
		return "", ""
	}
	return cl.ID, mqttClientIP(cl.Net.Remote)
}

// OnConnectAuthenticate 连接认证
// MQTT 客户端通过 username 或 password 传入 token；限流支持按 IP、按错误凭证、全局
func (h *AuthHook) OnConnectAuthenticate(cl *mqtt.Client, pk packets.Packet) bool {
	clientID, ip := authContext(cl)
	return h.decideAuth(string(pk.Connect.Username), string(pk.Connect.Password), ip, clientID)
}

// decideAuth 纯认证判定:空 token 表示不校验;限流拒绝、凭证命中、失败三分支
// 分别上报指标(可选)与审计(可选)。审计只落 HMAC 摘要，绝不落明文 token。
func (h *AuthHook) decideAuth(username, password, ip, clientID string) bool {
	if h.token == "" {
		return true // 与既有语义一致:token 为空表示不校验
	}
	attempted := attemptedCredential(username, password)

	if h.limiter != nil && h.limiter.IsBlocked(ip, attempted) {
		if h.metrics != nil {
			h.metrics.RateLimitBlock("mqtt")
		}
		logger.Warn("MQTT 认证拒绝，已触发限流", "client_id", clientID, "ip", ip)
		return false
	}

	// 支持以下方式传入 token:
	// 1. username = token
	// 2. password = token
	// 3. username = "token", password = <actual_token>
	for _, candidate := range []string{username, password} {
		if candidate != "" && subtle.ConstantTimeCompare([]byte(candidate), []byte(h.token)) == 1 {
			if h.limiter != nil && ip != "" {
				h.limiter.RecordSuccess(ip)
			}
			if h.auditor != nil {
				h.auditor.Log(audit.Event{Event: "auth_success", Channel: "mqtt", Client: clientID, IP: ip, CredentialRef: h.auditor.CredentialRef(attempted)})
			}
			logger.Debug("MQTT 认证成功", "client_id", clientID, "ip", ip)
			return true
		}
	}

	if h.limiter != nil {
		h.limiter.RecordFailure(ip, attempted)
	}
	if h.metrics != nil {
		h.metrics.AuthFailure("mqtt")
	}
	if h.auditor != nil {
		h.auditor.Log(audit.Event{Event: "auth_failure", Channel: "mqtt", Client: clientID, IP: ip, CredentialRef: h.auditor.CredentialRef(attempted)})
	}
	// S8:绝不记录明文 token。认证模式 1(username=token)下 username 即尝试的凭证,
	// 故只记 HMAC 摘要(credential_ref);auditor 可能为 nil,此时省略该字段。
	fields := []any{"client_id", clientID, "ip", ip}
	if h.auditor != nil {
		fields = append(fields, "credential_ref", h.auditor.CredentialRef(attempted))
	}
	logger.Warn("MQTT 认证失败", fields...)
	return false
}

// OnACLCheck 授权检查。enforce=false 时只观察(记录后放行),保持现网行为不变。
func (h *AuthHook) OnACLCheck(cl *mqtt.Client, topic string, write bool) bool {
	allowed := h.acl.Allowed(topic, write)
	if !allowed {
		direction := "read"
		if write {
			direction = "write"
		}
		clientID, ip := "", ""
		if cl != nil {
			clientID = cl.ID
			ip = mqttClientIP(cl.Net.Remote)
		}
		if h.metrics != nil {
			h.metrics.ACLViolation(direction)
		}
		msg := "ACL 违规(观察模式,未拦截)"
		if h.enforce {
			msg = "ACL 违规(已拦截)"
		}
		if direction == "write" {
			logger.Warn(msg, "direction", direction, "client_id", clientID, "ip", ip, "topic", topic)
		} else {
			logger.Debug(msg, "direction", direction, "client_id", clientID, "ip", ip, "topic", topic)
		}
	}
	if !h.enforce {
		return true
	}
	return allowed
}

// MessageStoreHook 消息存储钩子
type MessageStoreHook struct {
	mqtt.HookBase
	manager *store.Manager
	token   string // 当前服务使用的 token
	metrics MetricsSink
	binder  RefBinder // 资源强引用登记器,nil 则跳过
}

func (h *MessageStoreHook) ID() string {
	return "message-store"
}

func (h *MessageStoreHook) Provides(b byte) bool {
	return b == mqtt.OnPublish
}

// OnPublish 在分发给订阅者之前入库，并把稳定的服务端 id 注入 JSON 载荷。
// 这样 MQTT 实时消息与 GET /messages 历史使用同一身份，客户端可按 id 去重。
func (h *MessageStoreHook) OnPublish(cl *mqtt.Client, pk packets.Packet) (packets.Packet, error) {
	// 重传包(DUP=1)跳过持久化,避免同一条消息在历史里重复入库。
	if pk.FixedHeader.Dup {
		return pk, nil
	}
	// 跳过系统消息（以 $ 开头的主题）
	if len(pk.TopicName) > 0 && pk.TopicName[0] == '$' {
		return pk, nil
	}
	if h.manager == nil || !h.manager.IsEnabled() {
		return pk, nil
	}

	var saved *store.Message
	var err error

	var msg Message
	if uerr := json.Unmarshal(pk.Payload, &msg); uerr != nil {
		// 非 JSON：仍入库，但无法在原载荷上注入 id
		// client 传 "" 是正确的:此路径没有解析出 msg,载荷里也就取不到发送端标识。
		saved, err = h.manager.Save(h.token, pk.TopicName, "", string(pk.Payload), nil, "")
	} else {
		// JSON：入库前解压已知编码，便于 HTTP 历史为明文；线上载荷尽量保留原字段仅加 id
		if msg.ContentEncoding != "" {
			if derr := DecodeMessageContent(&msg); derr != nil {
				logger.Warn("消息 content 解压失败，按原始字段入库", "error", derr)
			}
		}
		saved, err = h.manager.Save(h.token, pk.TopicName, msg.Title, msg.Content, msg.Extra, msg.Client)
	}
	if err != nil {
		logger.Warn("消息保存失败", "error", err)
		return pk, nil
	}
	if saved == nil {
		return pk, nil
	}
	if h.metrics != nil {
		h.metrics.MessageStored()
	}
	// 登记消息内容里的资源强引用:尽力而为,失败只计数,绝不挡消息发布。
	// 用 saved.Content(落库后的内容)而不是原始载荷,保证与历史查询同一口径。
	if h.binder != nil {
		h.binder.BindContentRefs(h.token, saved.ID, saved.Content)
	}
	if out, ok := InjectStoreIDIntoPayload(pk.Payload, saved.ID); ok {
		pk.Payload = out
	}
	return pk, nil
}
