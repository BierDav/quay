package config_test

import (
	"net/netip"
	"strings"
	"testing"

	"github.com/BierDav/quay/server/internal/config"
)

func envMap(m map[string]string) config.LookupFunc {
	return func(key string) (string, bool) {
		v, ok := m[key]
		return v, ok
	}
}

func TestLoadServerDefaults(t *testing.T) {
	t.Parallel()

	cfg, err := config.LoadServer(envMap(map[string]string{
		"QUAY_DATABASE_URL": "postgres://localhost/quay",
		"QUAY_PUBLIC_URL":   "https://quay.example.test",
	}))
	if err != nil {
		t.Fatalf("LoadServer failed: %v", err)
	}
	if cfg.ListenAddr != ":8080" {
		t.Errorf("ListenAddr = %q, want :8080", cfg.ListenAddr)
	}
	if cfg.OIDCRole != "media" {
		t.Errorf("OIDCRole = %q, want media", cfg.OIDCRole)
	}
	if cfg.PublicURL != "https://quay.example.test" {
		t.Errorf("PublicURL = %q, want https://quay.example.test", cfg.PublicURL)
	}
}

func TestLoadServerRequiresDatabaseURL(t *testing.T) {
	t.Parallel()

	if _, err := config.LoadServer(envMap(map[string]string{})); err == nil {
		t.Fatal("expected error when QUAY_DATABASE_URL is missing")
	}
}

func TestLoadServerRejectsInvalidURLAndNegativeLimit(t *testing.T) {
	t.Parallel()

	_, err := config.LoadServer(envMap(map[string]string{
		"QUAY_DATABASE_URL":  "postgres://localhost/quay",
		"QUAY_PUBLIC_URL":    "not-a-url",
		"QUAY_STORAGE_LIMIT": "-10",
	}))
	if err == nil {
		t.Fatal("expected validation error for invalid URL and negative limit")
	}
}

func TestLoadWorker(t *testing.T) {
	t.Parallel()

	cfg, err := config.LoadWorker(envMap(map[string]string{
		"QUAY_DATABASE_URL":  "postgres://localhost/quay",
		"QUAY_SCRATCH_DIR":   "/var/tmp/quay",
		"QUAY_STORAGE_LIMIT": "1073741824",
		"QUAY_CACHE_LIMIT":   "536870912",
	}))
	if err != nil {
		t.Fatalf("LoadWorker failed: %v", err)
	}
	if cfg.ScratchDir != "/var/tmp/quay" {
		t.Errorf("ScratchDir = %q, want /var/tmp/quay", cfg.ScratchDir)
	}
	if cfg.StorageLimit != 1073741824 {
		t.Errorf("StorageLimit = %d, want 1073741824", cfg.StorageLimit)
	}
	if cfg.CacheLimit != 536870912 {
		t.Errorf("CacheLimit = %d, want 536870912", cfg.CacheLimit)
	}
	if cfg.Role != config.WorkerRoleAll {
		t.Errorf("Role = %q, want %q", cfg.Role, config.WorkerRoleAll)
	}
}

func TestWorkerRole(t *testing.T) {
	t.Parallel()

	cfg, err := config.LoadWorker(envMap(map[string]string{
		"QUAY_DATABASE_URL": "postgres://localhost/quay",
		"QUAY_WORKER_ROLE":  " package ",
	}))
	if err != nil || cfg.Role != config.WorkerRolePackage {
		t.Fatalf("LoadWorker with role package = %q, %v", cfg.Role, err)
	}
	_, err = config.LoadWorker(envMap(map[string]string{
		"QUAY_DATABASE_URL": "postgres://localhost/quay",
		"QUAY_WORKER_ROLE":  "leader",
	}))
	if err == nil || !strings.Contains(err.Error(), "QUAY_WORKER_ROLE") {
		t.Fatalf("LoadWorker with an unknown role: err = %v, want one naming QUAY_WORKER_ROLE", err)
	}
	_, err = config.LoadWorker(envMap(map[string]string{
		"QUAY_DATABASE_URL": "postgres://localhost/quay",
		"QUAY_WORKER_ROLE":  " ",
	}))
	if err == nil || !strings.Contains(err.Error(), "QUAY_WORKER_ROLE") {
		t.Fatalf("LoadWorker with a blank role: err = %v, want one naming QUAY_WORKER_ROLE", err)
	}
	cfg, err = config.LoadWorker(envMap(map[string]string{"QUAY_DATABASE_URL": "postgres://localhost/quay"}))
	if err != nil || cfg.Role != config.WorkerRoleAll {
		t.Fatalf("LoadWorker without a role = %q, %v, want all", cfg.Role, err)
	}
}

func TestDriveArchiveNeedsEverySetting(t *testing.T) {
	t.Parallel()

	drive := map[string]string{
		"QUAY_DATABASE_URL":        "postgres://localhost/quay",
		"QUAY_DRIVE_CLIENT_ID":     "client",
		"QUAY_DRIVE_CLIENT_SECRET": "secret",
		"QUAY_DRIVE_REFRESH_TOKEN": "refresh",
		"QUAY_DRIVE_FOLDER_ID":     "folder",
	}
	cfg, err := config.LoadWorker(envMap(drive))
	if err != nil || !cfg.Drive.Enabled() || cfg.Drive.FolderID != "folder" {
		t.Fatalf("LoadWorker with Drive = %+v, %v", cfg.Drive, err)
	}
	server, err := config.LoadServer(envMap(drive))
	if err != nil || !server.Drive.Enabled() {
		t.Fatalf("LoadServer with Drive = %+v, %v", server.Drive, err)
	}
	delete(drive, "QUAY_DRIVE_REFRESH_TOKEN")
	if _, err = config.LoadWorker(envMap(drive)); err == nil {
		t.Error("LoadWorker accepted Drive settings without a refresh token")
	}
	if _, err = config.LoadServer(envMap(drive)); err == nil {
		t.Error("LoadServer accepted Drive settings without a refresh token")
	}
	cfg, err = config.LoadWorker(envMap(map[string]string{"QUAY_DATABASE_URL": "postgres://localhost/quay"}))
	if err != nil || cfg.Drive.Enabled() {
		t.Fatalf("LoadWorker without Drive = %+v, %v", cfg.Drive, err)
	}
}

func TestTrustedProxies(t *testing.T) {
	t.Parallel()

	load := func(value string, set bool) ([]netip.Prefix, error) {
		env := map[string]string{"QUAY_DATABASE_URL": "postgres://localhost/quay"}
		if set {
			env["QUAY_TRUSTED_PROXIES"] = value
		}
		cfg, err := config.LoadServer(envMap(env))
		return cfg.TrustedProxies, err
	}
	defaults, err := load("", false)
	if err != nil || len(defaults) != 0 {
		t.Fatalf("trusted proxies by default = %v (%v), want none", defaults, err)
	}
	listed, err := load("10.240.0.0/16, 10.250.0.0/16, 192.0.2.5", true)
	if err != nil || len(listed) != 3 || !listed[0].Contains(netip.MustParseAddr("10.240.3.4")) ||
		listed[2] != netip.MustParsePrefix("192.0.2.5/32") {
		t.Fatalf("listed = %v (%v)", listed, err)
	}
	if _, err := load("ingress", true); err == nil {
		t.Fatal("a name was accepted as a proxy address")
	}
}

func TestLoadServerSentry(t *testing.T) {
	t.Parallel()

	load := func(key, value string) (config.Server, error) {
		return config.LoadServer(envMap(map[string]string{"QUAY_DATABASE_URL": "postgres://localhost/quay", key: value}))
	}
	cfg, err := load("QUAY_SENTRY_TIZEN_DSN", "https://key@sentry.example.test/7")
	if err != nil || cfg.ClientSentry != (config.ClientSentry{TizenDSN: "https://key@sentry.example.test/7"}) {
		t.Errorf("clients %+v (%v)", cfg.ClientSentry, err)
	}
	cfg, err = load("QUAY_SENTRY_TIZEN_NO_REPLAYS", "true")
	if err != nil || cfg.ClientSentry != (config.ClientSentry{TizenNoReplays: true}) {
		t.Errorf("clients %+v (%v), want no replays from TVs", cfg.ClientSentry, err)
	}
	if _, err = load("QUAY_SENTRY_TIZEN_NO_REPLAYS", "never"); err == nil || !strings.Contains(err.Error(), "QUAY_SENTRY_TIZEN_NO_REPLAYS") {
		t.Errorf("err = %v, want what is neither true nor false refused", err)
	}
	cfg, err = load("QUAY_SENTRY_USAGE", "true")
	if err != nil || cfg.ClientSentry != (config.ClientSentry{Usage: true}) {
		t.Errorf("clients %+v (%v), want usage data", cfg.ClientSentry, err)
	}
	if _, err = load("QUAY_SENTRY_USAGE", "some"); err == nil || !strings.Contains(err.Error(), "QUAY_SENTRY_USAGE") {
		t.Errorf("err = %v, want what is neither true nor false refused", err)
	}
	cfg, err = load("QUAY_SENTRY_WEB_DSN", "https://key@sentry.example.test/6")
	if err != nil {
		t.Fatal(err)
	}
	if cfg.ClientSentry.WebDSN != "https://key@sentry.example.test/6" || cfg.Sentry.DSN != "" || cfg.Sentry.Environment != "production" {
		t.Errorf("Sentry = %+v, clients %+v", cfg.Sentry, cfg.ClientSentry)
	}
	for _, key := range []string{"QUAY_SENTRY_DSN", "QUAY_SENTRY_ANDROID_DSN", "QUAY_SENTRY_MACOS_DSN", "QUAY_SENTRY_WEB_DSN", "QUAY_SENTRY_TIZEN_DSN"} {
		for _, bad := range []string{"sentry.example.test", "https://sentry.example.test/6", "https://key:secret@sentry.example.test/6"} {
			if _, err := load(key, bad); err == nil || !strings.Contains(err.Error(), key) {
				t.Errorf("%s=%s: err = %v, want it refused", key, bad, err)
			}
		}
	}
}
