package config

import "testing"

func TestStorageArchiveDefaults(t *testing.T) {
	cfg := defaultConfig()
	if cfg.Storage.MessageMaxPerToken != 10000 {
		t.Fatalf("MessageMaxPerToken = %d, want 10000", cfg.Storage.MessageMaxPerToken)
	}
	if !cfg.Storage.ArchiveEnabled {
		t.Fatal("ArchiveEnabled 默认应为 true")
	}
}

func TestEnvOverridesArchive(t *testing.T) {
	t.Setenv("STORAGE_MESSAGE_MAX_PER_TOKEN", "500")
	t.Setenv("STORAGE_ARCHIVE_ENABLED", "false")
	cfg := defaultConfig()
	applyEnvOverrides(cfg)
	if cfg.Storage.MessageMaxPerToken != 500 {
		t.Fatalf("MessageMaxPerToken = %d, want 500", cfg.Storage.MessageMaxPerToken)
	}
	if cfg.Storage.ArchiveEnabled {
		t.Fatal("ArchiveEnabled 应被 env 覆盖为 false")
	}
}
