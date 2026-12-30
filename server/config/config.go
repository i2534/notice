package config

import (
	"crypto/rand"
	"encoding/hex"
	"fmt"
	"os"
	"reflect"
	"sort"
	"strconv"
	"strings"
	"time"

	"gopkg.in/yaml.v3"
)

// Config 应用配置
type Config struct {
	HTTP      HTTPConfig      `yaml:"http"`
	MQTT      MQTTConfig      `yaml:"mqtt"`
	Auth      AuthConfig      `yaml:"auth"`
	RateLimit RateLimitConfig `yaml:"rate_limit"`
	Log       LogConfig       `yaml:"log"`
	Storage   StorageConfig   `yaml:"storage"`
	Message   MessageConfig   `yaml:"message"`
	Resource  ResourceConfig  `yaml:"resource"`

	Observability ObservabilityConfig `yaml:"observability"`
}

// ObservabilityConfig 可观测性配置
type ObservabilityConfig struct {
	MetricsEnabled      bool `yaml:"metrics_enabled" env:"OBSERVABILITY_METRICS_ENABLED"`
	MetricsRequireToken bool `yaml:"metrics_require_token" env:"OBSERVABILITY_METRICS_REQUIRE_TOKEN"`
}

// ResourceKindConfig 单个 kind 的扩展名白名单与单文件上限。
type ResourceKindConfig struct {
	MaxBytes   int64    `yaml:"max_bytes"`
	Extensions []string `yaml:"extensions"`
}

// ResourceConfig 统一资源出入口配置(替代 ImageConfig/MediaConfig)。
type ResourceConfig struct {
	Enabled                    bool    `yaml:"enabled" env:"RESOURCE_ENABLED"`
	Folder                     string  `yaml:"folder" env:"RESOURCE_FOLDER"`
	URLExpirySeconds           int     `yaml:"url_expiry_seconds" env:"RESOURCE_URL_EXPIRY_SECONDS"`
	AccessWindowAdvanceSeconds int     `yaml:"access_window_advance_seconds" env:"RESOURCE_ACCESS_WINDOW_ADVANCE_SECONDS"`
	OrphanLeaseSeconds         int     `yaml:"orphan_lease_seconds" env:"RESOURCE_ORPHAN_LEASE_SECONDS"`
	WeakRefGraceSeconds        int     `yaml:"weak_ref_grace_seconds" env:"RESOURCE_WEAK_REF_GRACE_SECONDS"`
	SignSecret                 string  `yaml:"sign_secret" env:"RESOURCE_SIGN_SECRET"`
	PreviousSignSecret         string  `yaml:"previous_sign_secret" env:"RESOURCE_PREVIOUS_SIGN_SECRET"`
	MaxUploadTotalBytes        int64   `yaml:"max_upload_total_bytes" env:"RESOURCE_MAX_UPLOAD_TOTAL_BYTES"`
	MaxFilesPerRequest         int     `yaml:"max_files_per_request" env:"RESOURCE_MAX_FILES_PER_REQUEST"`
	QuotaBytes                 int64   `yaml:"quota_bytes" env:"RESOURCE_QUOTA_BYTES"`
	QuotaBytesPerToken         int64   `yaml:"quota_bytes_per_token" env:"RESOURCE_QUOTA_BYTES_PER_TOKEN"`
	CacheMaxAgeSeconds         int     `yaml:"cache_max_age_seconds" env:"RESOURCE_CACHE_MAX_AGE_SECONDS"`
	GCIntervalSeconds          int     `yaml:"gc_interval_seconds" env:"RESOURCE_GC_INTERVAL_SECONDS"`
	ReconcileIntervalSeconds   int     `yaml:"reconcile_interval_seconds" env:"RESOURCE_RECONCILE_INTERVAL_SECONDS"`
	ReconcileOrphanRatioLimit  float64 `yaml:"reconcile_orphan_ratio_limit" env:"RESOURCE_RECONCILE_ORPHAN_RATIO_LIMIT"`
	ReconcileDryRun            bool    `yaml:"reconcile_dry_run" env:"RESOURCE_RECONCILE_DRY_RUN"`
	BadgerMemTableMB           int     `yaml:"badger_memtable_mb" env:"RESOURCE_BADGER_MEMTABLE_MB"`
	BadgerBlockCacheMB         int     `yaml:"badger_block_cache_mb" env:"RESOURCE_BADGER_BLOCK_CACHE_MB"`
	BadgerNumMemtables         int     `yaml:"badger_num_memtables" env:"RESOURCE_BADGER_NUM_MEMTABLES"`
	// AllowedKinds 只能由 YAML 配置:env 覆盖的反射实现不支持 map。
	AllowedKinds map[string]ResourceKindConfig `yaml:"allowed_kinds"`
}

// Normalize 补齐缺省值,并强制 orphan_lease >= url_expiry 不变式。
// 返回值 leaseAdjusted 为 true 表示租约曾被提升,调用方应打 WARN。
func (c *ResourceConfig) Normalize() (leaseAdjusted bool) {
	if c.Folder == "" {
		c.Folder = "resources"
	}
	if c.URLExpirySeconds <= 0 {
		c.URLExpirySeconds = 604800
	}
	if c.WeakRefGraceSeconds <= 0 {
		c.WeakRefGraceSeconds = 7776000
	}
	if c.MaxUploadTotalBytes <= 0 {
		c.MaxUploadTotalBytes = 20971520
	}
	if c.MaxFilesPerRequest <= 0 {
		c.MaxFilesPerRequest = 20
	}
	if c.CacheMaxAgeSeconds <= 0 {
		c.CacheMaxAgeSeconds = 3600
	}
	if c.GCIntervalSeconds <= 0 {
		c.GCIntervalSeconds = 3600
	}
	if c.ReconcileIntervalSeconds <= 0 {
		c.ReconcileIntervalSeconds = 21600
	}
	if c.ReconcileOrphanRatioLimit <= 0 {
		c.ReconcileOrphanRatioLimit = 0.05
	}
	if c.BadgerMemTableMB <= 0 {
		c.BadgerMemTableMB = 4
	}
	if c.BadgerBlockCacheMB <= 0 {
		c.BadgerBlockCacheMB = 8
	}
	if c.BadgerNumMemtables <= 0 {
		c.BadgerNumMemtables = 2
	}
	// 推进阈值必须严格小于窗口:否则"剩余不足阈值"恒成立,每次签发都推进窗口,
	// 已发出的 URL 立刻失效,"同窗口内 URL 恒定可缓存"随之退化。
	// 下限 1 保证 url_expiry_seconds<=1 时不会推导出 0(0 会被再次视作未配置)。
	if c.AccessWindowAdvanceSeconds <= 0 || c.AccessWindowAdvanceSeconds >= c.URLExpirySeconds {
		c.AccessWindowAdvanceSeconds = c.URLExpirySeconds / 2
		if c.AccessWindowAdvanceSeconds < 1 {
			c.AccessWindowAdvanceSeconds = 1
		}
	}
	if c.OrphanLeaseSeconds < c.URLExpirySeconds {
		c.OrphanLeaseSeconds = c.URLExpirySeconds
		leaseAdjusted = true
	}
	if len(c.AllowedKinds) == 0 {
		c.AllowedKinds = defaultResourceKinds()
	}
	return leaseAdjusted
}

func defaultResourceKinds() map[string]ResourceKindConfig {
	return map[string]ResourceKindConfig{
		"image": {MaxBytes: 5 * 1024 * 1024, Extensions: []string{".jpg", ".jpeg", ".png", ".gif", ".webp"}},
		"audio": {MaxBytes: 10 * 1024 * 1024, Extensions: []string{".m4a", ".mp3", ".webm", ".ogg", ".wav"}},
	}
}

// KindForExt 返回扩展名所属 kind。多个 kind 命中时取字典序最小的 key,保证确定性。
func (c *ResourceConfig) KindForExt(ext string) (string, bool) {
	ext = strings.ToLower(strings.TrimSpace(ext))
	keys := make([]string, 0, len(c.AllowedKinds))
	for k := range c.AllowedKinds {
		keys = append(keys, k)
	}
	sort.Strings(keys)
	for _, k := range keys {
		for _, e := range c.AllowedKinds[k].Extensions {
			if strings.ToLower(strings.TrimSpace(e)) == ext {
				return k, true
			}
		}
	}
	return "", false
}

// MaxBytesForKind 返回该 kind 的单文件上限;未知 kind 返回 0。
func (c *ResourceConfig) MaxBytesForKind(kind string) int64 {
	if k, ok := c.AllowedKinds[kind]; ok {
		return k.MaxBytes
	}
	return 0
}

// AllowedExt 判断 (kind, ext) 是否在白名单内。
func (c *ResourceConfig) AllowedExt(kind, ext string) bool {
	k, ok := c.AllowedKinds[kind]
	if !ok {
		return false
	}
	ext = strings.ToLower(strings.TrimSpace(ext))
	for _, e := range k.Extensions {
		if strings.ToLower(strings.TrimSpace(e)) == ext {
			return true
		}
	}
	return false
}

// MessageConfig 消息配置
type MessageConfig struct {
	MaxTitleLength   int `yaml:"max_title_length" env:"MESSAGE_MAX_TITLE_LENGTH"`     // 标题最大长度
	MaxContentLength int `yaml:"max_content_length" env:"MESSAGE_MAX_CONTENT_LENGTH"` // 内容最大长度
}

// StorageConfig 持久化存储配置
type StorageConfig struct {
	Enabled bool   `yaml:"enabled" env:"STORAGE_ENABLED"` // 是否启用持久化
	Path    string `yaml:"path" env:"STORAGE_PATH"`       // 数据存储路径

	// Badger 内存参数（消息历史与 MQTT 共用同一套构造逻辑）。0 表示使用内置低内存默认值（适合 ~2GB RAM VPS）。
	BadgerMemTableMB   int `yaml:"badger_memtable_mb" env:"STORAGE_BADGER_MEMTABLE_MB"`       // 单表 MemTable 上限（MB）
	BadgerBlockCacheMB int `yaml:"badger_block_cache_mb" env:"STORAGE_BADGER_BLOCK_CACHE_MB"` // 块缓存上限（MB）
	BadgerNumMemtables int `yaml:"badger_num_memtables" env:"STORAGE_BADGER_NUM_MEMTABLES"`   // 内存表个数（建议 2–3）

	// MessageMaxPerToken 单 token 消息历史上限;超过后最旧消息转入归档。0 表示不限制。
	MessageMaxPerToken uint64 `yaml:"message_max_per_token" env:"STORAGE_MESSAGE_MAX_PER_TOKEN"`
	// ArchiveEnabled 是否启用超限归档。
	ArchiveEnabled bool `yaml:"archive_enabled" env:"STORAGE_ARCHIVE_ENABLED"`
}

// HTTPConfig HTTP 服务配置
type HTTPConfig struct {
	Port                 string `yaml:"port" env:"HTTP_PORT"`
	MaxRequestBodyBytes  int    `yaml:"max_request_body_bytes" env:"HTTP_MAX_REQUEST_BODY_BYTES"` // 请求体最大字节数，0 表示默认 512KB
}

// MQTTConfig MQTT Broker 配置
type MQTTConfig struct {
	TCPPort       string    `yaml:"tcp_port" env:"MQTT_TCP_PORT"`
	WSPort        string    `yaml:"ws_port" env:"MQTT_WS_PORT"`
	Topic         string    `yaml:"topic" env:"MQTT_TOPIC"`
	SessionExpiry uint32    `yaml:"session_expiry" env:"MQTT_SESSION_EXPIRY"`
	MessageExpiry uint32    `yaml:"message_expiry" env:"MQTT_MESSAGE_EXPIRY"`
	ACL           ACLConfig `yaml:"acl"`
}

// ACLConfig MQTT 授权允许集。条目是「字面命名空间前缀」(如 notice、$notice),
// 不是 MQTT filter:支持 notice 与 notice/<x>,不支持 notice/# 或 notice/+。
type ACLConfig struct {
	PublishAllow   []string `yaml:"publish_allow" env:"MQTT_ACL_PUBLISH_ALLOW"`
	SubscribeAllow []string `yaml:"subscribe_allow" env:"MQTT_ACL_SUBSCRIBE_ALLOW"`
	Deny           []string `yaml:"deny" env:"MQTT_ACL_DENY"`
	Enforce        bool     `yaml:"enforce" env:"MQTT_ACL_ENFORCE"`
}

// AuthConfig 认证配置
type AuthConfig struct {
	Token           string `yaml:"token" env:"AUTH_TOKEN"`
	AllowQueryToken bool   `yaml:"allow_query_token" env:"AUTH_ALLOW_QUERY_TOKEN"`
	Generated       bool   `yaml:"-"` // Token 是否自动生成（内部字段）
}

// RateLimitConfig 限流配置
type RateLimitConfig struct {
	MaxFailures int `yaml:"max_failures" env:"RATE_LIMIT_MAX_FAILURES"`
	BlockTime   int `yaml:"block_time" env:"RATE_LIMIT_BLOCK_TIME"`
	WindowTime  int `yaml:"window_time" env:"RATE_LIMIT_WINDOW_TIME"`

	// 防「换 IP 暴力破解」：全局与按错误凭证限流（0 表示关闭）
	GlobalMaxPerMinute    int `yaml:"global_max_per_minute" env:"RATE_LIMIT_GLOBAL_MAX_PER_MINUTE"`     // 每分钟全局限流失败次数，超过则短时拒绝所有认证
	GlobalBlockTime       int `yaml:"global_block_time" env:"RATE_LIMIT_GLOBAL_BLOCK_TIME"`             // 全局触发封禁后的冷却时间（秒）
	CredentialMaxFailures int `yaml:"credential_max_failures" env:"RATE_LIMIT_CREDENTIAL_MAX_FAILURES"` // 同一错误凭证（如错误 token）被尝试的最大次数，超过则临时封禁该凭证；默认 20，0 表示关闭

	TrustProxy TrustProxyConfig `yaml:"trust_proxy"`
}

// TrustProxyConfig 受信反向代理配置;仅当 enabled=true 且 RemoteAddr 命中 cidrs 时才采信 XFF。
type TrustProxyConfig struct {
	Enabled bool     `yaml:"enabled" env:"RATE_LIMIT_TRUST_PROXY_ENABLED"`
	CIDRs   []string `yaml:"cidrs" env:"RATE_LIMIT_TRUST_PROXY_CIDRS"`
}

// LogConfig 日志配置
type LogConfig struct {
	ConsoleLevel string `yaml:"console_level" env:"LOG_CONSOLE_LEVEL"`
	FileLevel    string `yaml:"file_level" env:"LOG_FILE_LEVEL"`
	FilePath     string `yaml:"file_path" env:"LOG_FILE_PATH"`
	Pretty       bool   `yaml:"pretty" env:"LOG_PRETTY"`
	RotateDays   int    `yaml:"rotate_days" env:"LOG_ROTATE_DAYS"`
	MaxFiles     int    `yaml:"max_files" env:"LOG_MAX_FILES"`
}

// HasAuth 是否启用认证
func (c *Config) HasAuth() bool {
	return c.Auth.Token != ""
}

// defaultConfig 返回默认配置
func defaultConfig() *Config {
	return &Config{
		HTTP: HTTPConfig{
			Port:                "9090",
			MaxRequestBodyBytes: 512 * 1024, // 512KB
		},
		MQTT: MQTTConfig{
			TCPPort:       "9091",
			WSPort:        "9092",
			Topic:         "notice",
			SessionExpiry: 86400,
			MessageExpiry: 86400,
			ACL: ACLConfig{
				Deny: []string{"$SYS"},
			},
		},
		Auth: AuthConfig{
			Token:           "",
			AllowQueryToken: true,
		},
		RateLimit: RateLimitConfig{
			MaxFailures:           5,
			BlockTime:             900,
			WindowTime:            300,
			GlobalMaxPerMinute:    0,  // 0 关闭；建议 200–500 防分布式暴力破解
			GlobalBlockTime:       60, // 全局封禁冷却秒数
			CredentialMaxFailures: 20, // 默认 20；同一错误 token 被多 IP 试多次则封禁该凭证，0 表示关闭
			TrustProxy:            TrustProxyConfig{},
		},
		Log: LogConfig{
			ConsoleLevel: "info",
			FileLevel:    "debug",
			FilePath:     "",
			Pretty:       true,
			RotateDays:   1,
			MaxFiles:     7,
		},
		Storage: StorageConfig{
			Enabled:            true,
			Path:               "data",
			BadgerMemTableMB:   12,
			BadgerBlockCacheMB: 24,
			BadgerNumMemtables: 2,

			MessageMaxPerToken: 10000, // 默认单 token 历史 10000 条，0 表示不限制
			ArchiveEnabled:     true,  // 默认启用超限归档
		},
		Message: MessageConfig{
			MaxTitleLength:   50,  // 标题最大 50 字符
			MaxContentLength: 1024, // 内容最大 1024 字符
		},
		Resource: ResourceConfig{
			Enabled:                    true,
			Folder:                     "resources",
			URLExpirySeconds:           604800,
			AccessWindowAdvanceSeconds: 302400,
			OrphanLeaseSeconds:         604800,
			WeakRefGraceSeconds:        7776000,
			MaxUploadTotalBytes:        20971520,
			MaxFilesPerRequest:         20,
			CacheMaxAgeSeconds:         3600,
			GCIntervalSeconds:          3600,
			ReconcileIntervalSeconds:   21600,
			ReconcileOrphanRatioLimit:  0.05,
			BadgerMemTableMB:           4,
			BadgerBlockCacheMB:         8,
			BadgerNumMemtables:         2,
			AllowedKinds:               defaultResourceKinds(),
		},
		Observability: ObservabilityConfig{
			MetricsEnabled:      true,
			MetricsRequireToken: true,
		},
	}
}

// Load 加载配置
// 优先级: 环境变量 > 配置文件 > 默认值
func Load() *Config {
	cfg := defaultConfig()

	// 获取配置文件路径
	configPath := getConfigPath()

	if configPath != "" {
		fmt.Println("加载配置文件:", configPath)
		if err := loadFromFile(configPath, cfg); err != nil {
			fmt.Println("警告: 配置文件加载失败:", err.Error())
		}
	}

	// 环境变量覆盖（最高优先级）
	applyEnvOverrides(cfg)

	// 处理 Token
	if cfg.Auth.Token == "" {
		cfg.Auth.Token = generateToken()
		cfg.Auth.Generated = true
	}

	if adjusted := cfg.Resource.Normalize(); adjusted {
		fmt.Fprintf(os.Stderr, "警告: resource.orphan_lease_seconds 短于 resource.url_expiry_seconds,已提升为 %d 秒\n", cfg.Resource.OrphanLeaseSeconds)
	}

	return cfg
}

// loadFromFile 从 YAML 文件加载配置
func loadFromFile(path string, cfg *Config) error {
	data, err := os.ReadFile(path)
	if err != nil {
		return err
	}
	return yaml.Unmarshal(data, cfg)
}

// applyEnvOverrides 通过反射自动应用环境变量覆盖
// 读取结构体字段的 env 标签，从环境变量获取值并设置
func applyEnvOverrides(cfg *Config) {
	applyEnvToStruct(reflect.ValueOf(cfg).Elem())
}

// applyEnvToStruct 递归处理结构体字段
func applyEnvToStruct(v reflect.Value) {
	t := v.Type()

	for i := 0; i < v.NumField(); i++ {
		field := v.Field(i)
		fieldType := t.Field(i)

		// 跳过不可设置的字段
		if !field.CanSet() {
			continue
		}

		// 如果是嵌套结构体，递归处理
		if field.Kind() == reflect.Struct {
			applyEnvToStruct(field)
			continue
		}

		// 获取 env 标签
		envKey := fieldType.Tag.Get("env")
		if envKey == "" {
			continue
		}

		// 获取环境变量值
		envValue := os.Getenv(envKey)
		if envValue == "" {
			continue
		}

		// 根据字段类型设置值
		if err := setFieldValue(field, envValue); err != nil {
			fmt.Printf("警告: 环境变量 %s 解析失败: %v\n", envKey, err)
		}
	}
}

// setFieldValue 根据字段类型设置值
func setFieldValue(field reflect.Value, value string) error {
	switch field.Kind() {
	case reflect.String:
		field.SetString(value)

	case reflect.Int, reflect.Int8, reflect.Int16, reflect.Int32, reflect.Int64:
		v, err := strconv.ParseInt(value, 10, 64)
		if err != nil {
			return err
		}
		field.SetInt(v)

	case reflect.Uint, reflect.Uint8, reflect.Uint16, reflect.Uint32, reflect.Uint64:
		v, err := strconv.ParseUint(value, 10, 64)
		if err != nil {
			return err
		}
		field.SetUint(v)

	case reflect.Bool:
		v, err := strconv.ParseBool(value)
		if err != nil {
			return err
		}
		field.SetBool(v)

	case reflect.Float32, reflect.Float64:
		v, err := strconv.ParseFloat(value, 64)
		if err != nil {
			return err
		}
		field.SetFloat(v)

	case reflect.Slice:
		if field.Type().Elem().Kind() != reflect.String {
			return fmt.Errorf("不支持的切片元素类型: %s", field.Type().Elem().Kind())
		}
		parts := strings.Split(value, ",")
		out := make([]string, 0, len(parts))
		for _, p := range parts {
			if s := strings.TrimSpace(p); s != "" {
				out = append(out, s)
			}
		}
		field.Set(reflect.ValueOf(out))

	default:
		return fmt.Errorf("不支持的类型: %s", field.Kind())
	}

	return nil
}

// getConfigPath 获取配置文件路径
// 优先级: 命令行参数 (-c, --config) > 环境变量 (CONFIG_PATH) > 默认路径
func getConfigPath() string {
	// 1. 从命令行参数获取
	args := os.Args[1:]
	for i := range args {
		arg := args[i]
		// -c config.yaml 或 --config config.yaml
		if arg == "-c" || arg == "--config" {
			if i+1 < len(args) {
				return args[i+1]
			}
		}
		// -c=config.yaml 或 --config=config.yaml
		if len(arg) > 3 && arg[:3] == "-c=" {
			return arg[3:]
		}
		if len(arg) > 9 && arg[:9] == "--config=" {
			return arg[9:]
		}
	}

	// 2. 从环境变量获取
	if path := os.Getenv("CONFIG_PATH"); path != "" {
		return path
	}

	// 3. 尝试默认路径
	defaultPaths := []string{"config.yaml", "config.yml", "config/config.yaml", "config/config.yml"}
	for _, path := range defaultPaths {
		if _, err := os.Stat(path); err == nil {
			return path
		}
	}

	return ""
}

// generateToken 生成随机 Token (32 字符)
func generateToken() string {
	bytes := make([]byte, 16)
	if _, err := rand.Read(bytes); err != nil {
		// 降级使用时间戳
		return "auto-" + strconv.FormatInt(time.Now().UnixNano(), 36)
	}
	return hex.EncodeToString(bytes)
}
