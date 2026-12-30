package config

import (
	"reflect"
	"testing"
)

func TestEnvOverridesStringSlice(t *testing.T) {
	t.Setenv("RATE_LIMIT_TRUST_PROXY_CIDRS", "10.0.0.0/8, 192.168.0.0/16 ,, 172.16.0.0/12")
	cfg := defaultConfig()
	applyEnvOverrides(cfg)
	want := []string{"10.0.0.0/8", "192.168.0.0/16", "172.16.0.0/12"}
	if !reflect.DeepEqual(cfg.RateLimit.TrustProxy.CIDRs, want) {
		t.Fatalf("CIDRs = %#v, want %#v", cfg.RateLimit.TrustProxy.CIDRs, want)
	}
}

func TestEnvOverridesACLAllowList(t *testing.T) {
	t.Setenv("MQTT_ACL_PUBLISH_ALLOW", "notice,$notice")
	cfg := defaultConfig()
	applyEnvOverrides(cfg)
	want := []string{"notice", "$notice"}
	if !reflect.DeepEqual(cfg.MQTT.ACL.PublishAllow, want) {
		t.Fatalf("PublishAllow = %#v, want %#v", cfg.MQTT.ACL.PublishAllow, want)
	}
}

func TestSecurityDefaults(t *testing.T) {
	cfg := defaultConfig()
	if cfg.RateLimit.CredentialMaxFailures != 20 {
		t.Fatalf("CredentialMaxFailures = %d, want 20", cfg.RateLimit.CredentialMaxFailures)
	}
	if !cfg.Auth.AllowQueryToken {
		t.Fatal("AllowQueryToken 默认应为 true")
	}
	if cfg.MQTT.ACL.Enforce {
		t.Fatal("ACL.Enforce 默认应为 false")
	}
	if !reflect.DeepEqual(cfg.MQTT.ACL.Deny, []string{"$SYS"}) {
		t.Fatalf("ACL.Deny = %#v, want [\"$SYS\"]", cfg.MQTT.ACL.Deny)
	}
	if cfg.RateLimit.TrustProxy.Enabled {
		t.Fatal("TrustProxy.Enabled 默认应为 false")
	}
}
