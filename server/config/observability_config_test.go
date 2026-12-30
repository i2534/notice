package config

import "testing"

func TestObservabilityDefaults(t *testing.T) {
	cfg := defaultConfig()
	if !cfg.Observability.MetricsEnabled {
		t.Fatal("MetricsEnabled 默认应为 true")
	}
	if !cfg.Observability.MetricsRequireToken {
		t.Fatal("MetricsRequireToken 默认应为 true")
	}
}

func TestEnvOverridesObservability(t *testing.T) {
	t.Setenv("OBSERVABILITY_METRICS_ENABLED", "false")
	t.Setenv("OBSERVABILITY_METRICS_REQUIRE_TOKEN", "false")

	cfg := defaultConfig()
	applyEnvOverrides(cfg)

	if cfg.Observability.MetricsEnabled {
		t.Fatal("MetricsEnabled 应被 env 覆盖为 false")
	}
	if cfg.Observability.MetricsRequireToken {
		t.Fatal("MetricsRequireToken 应被 env 覆盖为 false")
	}
}
