package main

import (
	"context"
	"crypto/rand"
	"embed"
	"fmt"
	"io/fs"
	"net/http"

	// _ "net/http/pprof" // 注册 /debug/pprof/（DefaultServeMux）

	"os"
	"os/signal"
	"path/filepath"
	"strings"
	"syscall"
	"time"

	"notice-server/audit"
	"notice-server/badgeropts"
	"notice-server/broker"
	"notice-server/config"
	"notice-server/handlers"
	"notice-server/httpx"
	"notice-server/logger"
	"notice-server/observability"
	"notice-server/ratelimit"
	"notice-server/resource"
	"notice-server/store"
)

// 版本信息（通过 -ldflags 注入）
var (
	Version    = "dev"
	BuildTime  = "unknown"
	ProjectURL = "https://github.com/i2534/notice"
)

// resourceStatsTTL 是资源指标快照的缓存窗口:/metrics 的多个 GaugeFunc 共用同一份快照,
// 避免一次抓取放大成多次全键空间扫描。
const resourceStatsTTL = 5 * time.Second

//go:embed web/dist/*
var webFS embed.FS

func main() {
	// 处理 --version 参数
	if len(os.Args) > 1 && (os.Args[1] == "--version" || os.Args[1] == "-v") {
		fmt.Printf("notice-server %s\nBuild Time: %s\nProject: %s\n", Version, BuildTime, ProjectURL)
		os.Exit(0)
	}

	// 加载配置
	cfg := config.Load()

	// 初始化日志
	logCfg := logger.Config{
		ConsoleLevel: cfg.Log.ConsoleLevel,
		FileLevel:    cfg.Log.FileLevel,
		FilePath:     cfg.Log.FilePath,
		Pretty:       cfg.Log.Pretty,
		RotateDays:   cfg.Log.RotateDays,
		MaxFiles:     cfg.Log.MaxFiles,
	}
	if _, err := logger.Init(logCfg); err != nil {
		fmt.Printf("日志初始化失败: %v\n", err)
		os.Exit(1)
	}

	logger.Info("启动 Notice Server...", "version", Version, "build", BuildTime)
	logger.Info("项目地址", "url", ProjectURL)

	badgerParams := badgeropts.Params{
		MemTableMB:   cfg.Storage.BadgerMemTableMB,
		BlockCacheMB: cfg.Storage.BadgerBlockCacheMB,
		NumMemtables: cfg.Storage.BadgerNumMemtables,
	}
	bp := badgerParams.Normalized()

	// 创建消息存储管理器
	storeManager := store.NewManagerWithArchive(cfg.Storage.Path, cfg.Storage.Enabled, badgerParams, store.ArchiveConfig{
		Enabled:     cfg.Storage.ArchiveEnabled,
		MaxPerToken: cfg.Storage.MessageMaxPerToken,
	})
	if storeManager.IsEnabled() {
		logger.Info("消息存储已启用", "path", cfg.Storage.Path,
			"badger_memtable_mb", bp.MemTableMB,
			"badger_block_cache_mb", bp.BlockCacheMB,
			"badger_num_memtables", bp.NumMemtables,
		)
	}

	// 审计 pepper:优先持久化(凭证摘要跨重启可关联);失败或不启用存储时退化为内存随机 pepper。
	// 注意:内存 pepper 每次重启都会变化,credential_ref 口径随之改变,仅记 Warn 不致命。
	var pepper []byte
	if cfg.Storage.Enabled {
		pepperPath := filepath.Join(cfg.Storage.Path, "audit.pepper")
		if p, err := audit.LoadOrCreatePepper(pepperPath); err != nil {
			logger.Warn("审计 pepper 加载失败,退化为内存 pepper(重启后口径变化)", "error", err)
		} else {
			pepper = p
		}
	} else {
		logger.Warn("存储未启用,审计 pepper 仅驻内存(重启后口径变化)")
	}
	if pepper == nil {
		pepper = make([]byte, 32)
		_, _ = rand.Read(pepper)
	}
	auditor := audit.New(pepper, nil)

	// 可观测性:独立 registry + 指标来源。
	// broker 此时尚未创建,客户端数用闭包延迟求值,避免依赖顺序。
	var mqttBroker *broker.Broker
	metrics := observability.New(func() float64 {
		if mqttBroker == nil {
			return 0
		}
		return float64(mqttBroker.ClientCount())
	})
	// SetArchiveSources 只能调用一次(重复注册会 panic)
	metrics.SetArchiveSources(
		func() float64 { return float64(storeManager.ArchivedTotal()) },
		func() float64 { return float64(storeManager.ArchiveFailuresTotal()) },
	)

	// 认证限流（Webhook 与 MQTT 共用，防暴力尝试）
	authLimiter := ratelimit.New(ratelimit.Config{
		MaxFailures:           cfg.RateLimit.MaxFailures,
		BlockTime:             time.Duration(cfg.RateLimit.BlockTime) * time.Second,
		WindowTime:            time.Duration(cfg.RateLimit.WindowTime) * time.Second,
		GlobalMaxPerMinute:    cfg.RateLimit.GlobalMaxPerMinute,
		GlobalBlockTime:       time.Duration(cfg.RateLimit.GlobalBlockTime) * time.Second,
		CredentialMaxFailures: cfg.RateLimit.CredentialMaxFailures,
	})

	// 受信代理真实 IP 解析(P1/S2)
	resolver, badCIDRs := ratelimit.NewRealIPResolver(cfg.RateLimit.TrustProxy.Enabled, cfg.RateLimit.TrustProxy.CIDRs)
	for _, bad := range badCIDRs {
		logger.Warn("忽略非法的受信代理 CIDR", "cidr", bad)
	}
	if cfg.RateLimit.TrustProxy.Enabled && len(cfg.RateLimit.TrustProxy.CIDRs) == 0 {
		logger.Warn("已启用受信代理判定但未配置 CIDR:所有客户端将共用同一限流桶")
	}

	// 统一资源出入口:构造必须在 broker.New 之前(后续 RefBinder 需要它)。
	// 即使 enabled=false 也要 Normalize 一次,才能拿到合法默认值。
	if adjusted := cfg.Resource.Normalize(); adjusted {
		logger.Warn("resource.orphan_lease_seconds 短于 resource.url_expiry_seconds,已提升",
			"orphan_lease_seconds", cfg.Resource.OrphanLeaseSeconds)
	}
	resourceRoot := filepath.Join(cfg.Storage.Path, cfg.Resource.Folder)
	resourceBadgerParams := badgeropts.Params{
		MemTableMB:   cfg.Resource.BadgerMemTableMB,
		BlockCacheMB: cfg.Resource.BadgerBlockCacheMB,
		NumMemtables: cfg.Resource.BadgerNumMemtables,
	}.Normalized()
	resSigner := resource.NewSigner(cfg.Resource.SignSecret, cfg.Resource.PreviousSignSecret, cfg.Auth.Token)
	var (
		resStore     resource.Store
		resIndex     *resource.Index
		resLifecycle *resource.Lifecycle
		resHandlers  *handlers.ResourceHandlers
		resRewriter  *resource.Rewriter
	)
	if cfg.Resource.Enabled {
		resStore = resource.NewLocalStore(resourceRoot)
		ix, err := resource.OpenIndex(filepath.Join(resourceRoot, "index"), resourceBadgerParams)
		if err != nil {
			logger.Error("资源索引打开失败", "error", err)
			os.Exit(1)
		}
		resIndex = ix
		resLifecycle = resource.NewLifecycle(resIndex, resStore, resource.LifecycleConfig{
			GCInterval:        time.Duration(cfg.Resource.GCIntervalSeconds) * time.Second,
			ReconcileInterval: time.Duration(cfg.Resource.ReconcileIntervalSeconds) * time.Second,
			OrphanRatioLimit:  cfg.Resource.ReconcileOrphanRatioLimit,
			DryRun:            cfg.Resource.ReconcileDryRun,
		})
		resLifecycle.Start()
		resHandlers = handlers.NewResourceHandlers(cfg, resStore, resIndex, resSigner, resLifecycle, authLimiter)
		resRewriter = resource.NewRewriter(resIndex, resSigner,
			time.Duration(cfg.Resource.AccessWindowAdvanceSeconds)*time.Second,
			time.Duration(cfg.Resource.URLExpirySeconds)*time.Second)
		logger.Info("资源存储已启用",
			"path", resourceRoot,
			"url_expiry_seconds", cfg.Resource.URLExpirySeconds,
			"orphan_lease_seconds", cfg.Resource.OrphanLeaseSeconds,
			"resource_badger_memtable_mb", resourceBadgerParams.MemTableMB,
			"resource_badger_block_cache_mb", resourceBadgerParams.BlockCacheMB,
			"resource_badger_num_memtables", resourceBadgerParams.NumMemtables,
		)
		if cfg.Resource.PreviousSignSecret != "" {
			logger.Warn("资源签名处于轮换期:请在保留时长超过 url_expiry_seconds 后清空 previous_sign_secret")
		}
	} else {
		logger.Warn("资源出入口未启用(resource.enabled=false),/api/res 将返回 404")
	}
	if cfg.Resource.Enabled {
		// SetResourceSources 同样只能注册一次;enabled=false 时不注册任何资源指标,避免 nil 解引用。
		// 五个 GaugeFunc 共用同一份 TTL 快照:一次 /metrics 抓取只触发一次底层扫描。
		statsCache := resource.NewSnapshotCache(resIndex, resourceStatsTTL)
		metrics.SetResourceSources(observability.ResourceSourceSet{
			Stats: func() (int64, int64, int64, int64, int64) {
				s := statsCache.Get()
				return s.Count, s.Bytes, s.Refs, s.RefFailures, s.Unreferenced
			},
			QuotaUsedRatio: func() float64 {
				if cfg.Resource.QuotaBytes <= 0 {
					return 0
				}
				return float64(statsCache.Get().Bytes) / float64(cfg.Resource.QuotaBytes)
			},
			DedupHits:        func() float64 { return float64(resource.DedupHits()) },
			QuotaExceeded:    func() float64 { return float64(resource.QuotaExceeded()) },
			GCDeleted:        func() float64 { d, _, _, _ := resLifecycle.Counters(); return float64(d) },
			GCReclaimed:      func() float64 { _, r, _, _ := resLifecycle.Counters(); return float64(r) },
			GCFailures:       func() float64 { _, _, f, _ := resLifecycle.Counters(); return float64(f) },
			ScanSeconds:      resLifecycle.LastScanSeconds,
			ReconcileMissing: func() float64 { return float64(resource.ReconcileMissing()) },
			ReconcileDrift:   resLifecycle.LastDriftBytes,
			OrphanTotals:     resLifecycle.LastOrphanCandidates,
		})
	}
	// 旧资源目录只提示,不读、不删、不迁移
	for _, legacy := range []string{"images", "media"} {
		legacyPath := filepath.Join(cfg.Storage.Path, legacy)
		if fi, statErr := os.Stat(legacyPath); statErr == nil && fi.IsDir() {
			logger.Warn("检测到旧资源目录,已不再使用,可人工清理", "path", legacyPath)
		}
	}

	// 资源引用登记与归档弱引用转换必须先于 broker.New 接线:
	// store.Manager.GetStore 只在"首次创建 token 存储"时读取 archive hook。
	resManager := resource.NewManager(resIndex, resSigner, resStore, resLifecycle,
		time.Duration(cfg.Resource.WeakRefGraceSeconds)*time.Second,
		resource.TokenHash8)
	storeManager.SetArchiveHook(func(token string, msgs []store.Message) error {
		out := make([]resource.ArchivedMessage, 0, len(msgs))
		for _, m := range msgs {
			out = append(out, resource.ArchivedMessage{ID: m.ID, Content: m.Content})
		}
		return resManager.PromoteArchivedRefs(token, out)
	})

	// 创建并启动 MQTT Broker
	brokerCfg := broker.Config{
		SessionExpiry:  cfg.MQTT.SessionExpiry,
		MessageExpiry:  cfg.MQTT.MessageExpiry,
		AuthToken:      cfg.Auth.Token,
		StorageEnabled: cfg.Storage.Enabled,
		StoragePath:    cfg.Storage.Path,
		Badger:         badgerParams,
		AuthLimiter:    authLimiter,
		Metrics:        metrics,
		Auditor:        auditor,

		ACLPublishAllow:   cfg.MQTT.ACL.PublishAllow,
		ACLSubscribeAllow: cfg.MQTT.ACL.SubscribeAllow,
		ACLDeny:           cfg.MQTT.ACL.Deny,
		ACLEnforce:        cfg.MQTT.ACL.Enforce,

		RefBinder: resManager,
	}
	mqttBroker = broker.New(cfg.MQTT.Topic, brokerCfg, storeManager)

	// 日志输出认证状态
	if cfg.Auth.Generated {
		logger.Warn("未设置 AUTH_TOKEN，已自动生成", "token", cfg.Auth.Token)
	} else {
		logger.Info("认证已启用", "token_length", len(cfg.Auth.Token))
	}
	if err := mqttBroker.Start(":"+cfg.MQTT.TCPPort, ":"+cfg.MQTT.WSPort); err != nil {
		logger.Error("MQTT Broker 启动失败", "error", err)
		os.Exit(1)
	}

	// 注册 API 路由（Webhook 与 MQTT 共用同一限流器）
	// 使用独立 mux 而非全局 http.DefaultServeMux，避免与 pprof 等全局注册互相污染。
	mux := http.NewServeMux()
	mux.Handle("/webhook", handlers.NewWebhookHandler(mqttBroker, cfg, authLimiter))
	mux.HandleFunc("/health", handlers.HealthHandler)
	mux.HandleFunc("/status", handlers.StatusHandler(mqttBroker, storeManager, Version, BuildTime))
	mux.HandleFunc("/messages", handlers.MessagesHandler(storeManager, cfg, func(content, base string) string {
		// 资源未启用时 resRewriter 为 nil:原样返回,行为与现状一致
		if resRewriter == nil {
			return content
		}
		return resRewriter.Rewrite(content, base)
	}, authLimiter))
	mux.HandleFunc("/api/clients", handlers.ClientsHandler(mqttBroker, cfg, authLimiter))
	// 统一资源出入口:两个 ServeMux 模式必须独立注册(审计与 metrics 靠 r.Pattern 区分)
	if cfg.Resource.Enabled {
		mux.HandleFunc("/api/res", resHandlers.Upload)
		mux.HandleFunc("/api/res/", resHandlers.Read)
	} else {
		notFound := func(w http.ResponseWriter, r *http.Request) { http.NotFound(w, r) }
		mux.HandleFunc("/api/res", notFound)
		mux.HandleFunc("/api/res/", notFound)
	}

	// 指标端点:默认需 Bearer Token;validate 必须非 nil,否则 MetricsHandler 会 fail-open。
	if cfg.Observability.MetricsEnabled {
		mux.Handle("/metrics", observability.MetricsHandler(
			metrics.Registry(),
			cfg.Observability.MetricsRequireToken,
			func(r *http.Request) bool { return handlers.ValidateToken(r, cfg.Auth.Token) },
			authLimiter,
		))
		logger.Info("指标端点已启用", "path", "/metrics", "require_token", cfg.Observability.MetricsRequireToken)
	} else {
		// 显式注册 404,避免落到 SPA 兜底 "/" 而返回 index.html 200
		mux.HandleFunc("/metrics", func(w http.ResponseWriter, r *http.Request) { http.NotFound(w, r) })
	}

	// 资源清理不再按 mtime 定时删目录:改由 resource.Lifecycle 依据引用/租约/宽限期回收。

	// 注册 SPA 静态文件服务（构建产物在 web/dist/）
	webContent, _ := fs.Sub(webFS, "web/dist")
	mux.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) {
		if strings.Contains(r.URL.Path, "..") || strings.Contains(r.URL.Path, "\\") {
			http.Error(w, "Bad Request", http.StatusBadRequest)
			return
		}
		// API 路径穿透，让后续注册的 handler 处理
		if strings.HasPrefix(r.URL.Path, "/api/") ||
			strings.HasPrefix(r.URL.Path, "/webhook") ||
			strings.HasPrefix(r.URL.Path, "/messages") ||
			strings.HasPrefix(r.URL.Path, "/status") ||
			strings.HasPrefix(r.URL.Path, "/health") {
			http.NotFound(w, r)
			return
		}
		// SPA: 所有路径都尝试返回 index.html（让前端处理路由），除非文件存在
		f, err := webContent.Open(strings.TrimPrefix(r.URL.Path, "/"))
		if err == nil {
			f.Close()
			http.FileServerFS(webContent).ServeHTTP(w, r)
			return
		}
		http.ServeFileFS(w, r, webContent, "index.html")
	})

	// authPolicy 注入 ?token= 开关与"每请求一次告警"的上下文。
	// 放在 WithRetryAfter 外层：429 分支读取凭证时开关上下文已就绪，与 handler 的鉴权口径一致。
	authPolicy := func(next http.Handler) http.Handler {
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			ctx := handlers.WithQueryTokenWarnOnce(r.Context())
			ctx = handlers.WithAllowQueryToken(ctx, cfg.Auth.AllowQueryToken)
			next.ServeHTTP(w, r.WithContext(ctx))
		})
	}
	// 顺序:WithRealIP(真实 IP context)→ authPolicy(开关 context)→ WithHTTPMetrics → audit
	// → WithRetryAfter → mux。
	// 要点:
	// 1) 审计在 WithRealIP 之内,才能拿到真实 IP;
	// 2) 审计在 authPolicy 之内,凭证口径(含 ?token= 开关)与 handler 一致;
	// 3) 指标/审计直接包住 mux,中间不得再有 r.WithContext,否则下游读不到 r.Pattern,
	//    路由维度(metrics 标签、audit 事件名)会退化;
	// 4) 审计不得替换 request,401 也要能被记录。
	handler := httpx.WithRealIP(resolver,
		authPolicy(
			observability.WithHTTPMetrics(metrics,
				audit.WithHTTP(auditor, handlers.ExtractToken,
					httpx.WithRetryAfter(authLimiter, handlers.ExtractToken, mux)))))

	// 显式构造 *http.Server 并配置超时，避免慢速/挂起连接耗尽资源。
	addr := ":" + cfg.HTTP.Port
	srv := &http.Server{
		Addr:              addr,
		Handler:           handler,
		ReadHeaderTimeout: 10 * time.Second,
		ReadTimeout:       30 * time.Second,
		WriteTimeout:      60 * time.Second,
		IdleTimeout:       120 * time.Second,
	}
	logger.Info("HTTP 服务器启动", "addr", addr)
	logger.Info("Web 控制台", "url", fmt.Sprintf("http://localhost%s/", addr))
	logger.Info("Webhook 端点", "url", fmt.Sprintf("POST http://localhost%s/webhook", addr))
	logger.Info("消息历史", "url", fmt.Sprintf("GET http://localhost%s/messages", addr))

	// 优雅停机：收到 SIGINT/SIGTERM 后先 Shutdown 等待在途 HTTP 请求完成，
	// 再依次关闭 broker / 资源生命周期 / 索引 / 存储 / 日志。
	// ListenAndServe 因 Shutdown 返回 http.ErrServerClosed 属于正常退出，不当异常处理。
	sigChan := make(chan os.Signal, 1)
	signal.Notify(sigChan, syscall.SIGINT, syscall.SIGTERM)
	defer signal.Stop(sigChan)

	srvErr := make(chan error, 1)
	go func() {
		if err := srv.ListenAndServe(); err != nil && err != http.ErrServerClosed {
			srvErr <- err
		}
	}()

	select {
	case err := <-srvErr:
		logger.Error("HTTP 服务器启动失败", "error", err)
		os.Exit(1)
	case <-sigChan:
		logger.Info("正在关闭服务...")
		shutdownCtx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		if err := srv.Shutdown(shutdownCtx); err != nil {
			logger.Error("HTTP 服务器优雅停机超时/失败，继续关闭下游组件", "error", err)
		}
		cancel()
		mqttBroker.Close()
		if resLifecycle != nil {
			resLifecycle.Close()
		}
		if resIndex != nil {
			_ = resIndex.Close()
		}
		storeManager.Close()
		logger.Close() // 刷新并关闭日志文件
	}
}
