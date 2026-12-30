package config

import "testing"

func TestResourceDefaults(t *testing.T) {
	cfg := defaultConfig()
	r := cfg.Resource
	if !r.Enabled {
		t.Fatal("Enabled 默认应为 true")
	}
	if r.Folder != "resources" {
		t.Fatalf("Folder = %q, want resources", r.Folder)
	}
	if r.URLExpirySeconds != 604800 || r.OrphanLeaseSeconds != 604800 {
		t.Fatalf("窗口/租约默认值错: %d/%d", r.URLExpirySeconds, r.OrphanLeaseSeconds)
	}
	if r.AccessWindowAdvanceSeconds != 302400 {
		t.Fatalf("AccessWindowAdvanceSeconds = %d, want 302400", r.AccessWindowAdvanceSeconds)
	}
	if r.WeakRefGraceSeconds != 7776000 {
		t.Fatalf("WeakRefGraceSeconds = %d, want 7776000", r.WeakRefGraceSeconds)
	}
	if r.MaxUploadTotalBytes != 20971520 || r.MaxFilesPerRequest != 20 {
		t.Fatalf("上传上限默认值错: %d/%d", r.MaxUploadTotalBytes, r.MaxFilesPerRequest)
	}
	if r.CacheMaxAgeSeconds != 3600 || r.GCIntervalSeconds != 3600 || r.ReconcileIntervalSeconds != 21600 {
		t.Fatalf("周期默认值错: %d/%d/%d", r.CacheMaxAgeSeconds, r.GCIntervalSeconds, r.ReconcileIntervalSeconds)
	}
	if r.ReconcileOrphanRatioLimit != 0.05 || r.ReconcileDryRun {
		t.Fatalf("对账默认值错: %v/%v", r.ReconcileOrphanRatioLimit, r.ReconcileDryRun)
	}
	if r.BadgerMemTableMB != 4 || r.BadgerBlockCacheMB != 8 || r.BadgerNumMemtables != 2 {
		t.Fatalf("Badger 小档默认值错: %d/%d/%d", r.BadgerMemTableMB, r.BadgerBlockCacheMB, r.BadgerNumMemtables)
	}
	if r.QuotaBytes != 0 || r.QuotaBytesPerToken != 0 {
		t.Fatalf("配额默认应为 0: %d/%d", r.QuotaBytes, r.QuotaBytesPerToken)
	}
}

func TestResourceKindResolution(t *testing.T) {
	cfg := defaultConfig()
	r := &cfg.Resource
	if k, ok := r.KindForExt(".JPG"); !ok || k != "image" {
		t.Fatalf("KindForExt(.JPG) = %q,%v", k, ok)
	}
	if k, ok := r.KindForExt(".m4a"); !ok || k != "audio" {
		t.Fatalf("KindForExt(.m4a) = %q,%v", k, ok)
	}
	if _, ok := r.KindForExt(".html"); ok {
		t.Fatal(".html 不应被接受")
	}
	if got := r.MaxBytesForKind("image"); got != 5242880 {
		t.Fatalf("image max = %d, want 5242880", got)
	}
	if got := r.MaxBytesForKind("audio"); got != 10485760 {
		t.Fatalf("audio max = %d, want 10485760", got)
	}
	if !r.AllowedExt("audio", ".ogg") || r.AllowedExt("image", ".ogg") {
		t.Fatal("AllowedExt 判定错")
	}
}

func TestResourceLeaseNormalizedToWindow(t *testing.T) {
	cfg := defaultConfig()
	cfg.Resource.OrphanLeaseSeconds = 60
	if adjusted := cfg.Resource.Normalize(); !adjusted {
		t.Fatal("租约短于窗口时应报告被提升")
	}
	if cfg.Resource.OrphanLeaseSeconds != cfg.Resource.URLExpirySeconds {
		t.Fatalf("租约 = %d, want %d", cfg.Resource.OrphanLeaseSeconds, cfg.Resource.URLExpirySeconds)
	}
	if adjusted := cfg.Resource.Normalize(); adjusted {
		t.Fatal("已满足不变式时不应再报告")
	}
}

func TestResourceAdvanceDefaultDerivedFromWindow(t *testing.T) {
	cfg := defaultConfig()
	cfg.Resource.AccessWindowAdvanceSeconds = 0
	cfg.Resource.URLExpirySeconds = 1000
	cfg.Resource.Normalize()
	if cfg.Resource.AccessWindowAdvanceSeconds != 500 {
		t.Fatalf("半窗推导 = %d, want 500", cfg.Resource.AccessWindowAdvanceSeconds)
	}
}

func TestResourceAdvanceRecalculatedWhenWindowShrinks(t *testing.T) {
	cfg := defaultConfig()
	cfg.Resource.URLExpirySeconds = 120
	cfg.Resource.AccessWindowAdvanceSeconds = 302400 // 比窗口还大
	cfg.Resource.Normalize()
	if cfg.Resource.AccessWindowAdvanceSeconds != 60 {
		t.Fatalf("窗口缩小时 advance 应重算为半窗, got %d", cfg.Resource.AccessWindowAdvanceSeconds)
	}
	cfg2 := defaultConfig()
	cfg2.Resource.URLExpirySeconds = 1
	cfg2.Resource.AccessWindowAdvanceSeconds = 999
	cfg2.Resource.Normalize()
	if cfg2.Resource.AccessWindowAdvanceSeconds != 1 {
		t.Fatalf("半窗下限应为 1, got %d", cfg2.Resource.AccessWindowAdvanceSeconds)
	}
}

func TestResourceEnvOverrides(t *testing.T) {
	t.Setenv("RESOURCE_ENABLED", "false")
	t.Setenv("RESOURCE_URL_EXPIRY_SECONDS", "120")
	t.Setenv("RESOURCE_QUOTA_BYTES", "1024")
	t.Setenv("RESOURCE_MAX_FILES_PER_REQUEST", "3")
	cfg := defaultConfig()
	applyEnvOverrides(cfg)
	if cfg.Resource.Enabled {
		t.Fatal("RESOURCE_ENABLED=false 未生效")
	}
	if cfg.Resource.URLExpirySeconds != 120 || cfg.Resource.QuotaBytes != 1024 || cfg.Resource.MaxFilesPerRequest != 3 {
		t.Fatalf("env 未生效: %d/%d/%d", cfg.Resource.URLExpirySeconds, cfg.Resource.QuotaBytes, cfg.Resource.MaxFilesPerRequest)
	}
}
