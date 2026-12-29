// Package config loads and validates QUAY_* environment variables per binary role.
package config

import (
	"errors"
	"fmt"
	"net/netip"
	"net/url"
	"os"
	"strconv"
	"strings"
)

// Common holds configuration shared across all roles that connect to PostgreSQL.
type Common struct {
	DatabaseURL string
	Sentry      Sentry
}

// Sentry says where the server's own processes report errors (QUAY_SENTRY_DSN);
// empty reports nowhere.
type Sentry struct {
	DSN         string
	Environment string
}

// ClientSentry are the Sentry projects the apps that sign in here report to. The
// apps are public and work with any server, so they ask it (GET /v1/client-config)
// instead of having a project built in. A DSN is not a secret.
type ClientSentry struct {
	AndroidDSN string
	MacosDSN   string
	WebDSN     string
	TizenDSN   string
	// TizenNoReplays has the Samsung TV app send no session replays, but all
	// else (QUAY_SENTRY_TIZEN_NO_REPLAYS).
	TizenNoReplays bool
	// Usage has the apps report what profiles watch, search for and use, too
	// (QUAY_SENTRY_USAGE). Off unless the operator asks for it.
	Usage bool
}

// Server holds configuration for the `quay server` HTTP role.
type Server struct {
	Common
	ListenAddr       string
	PublicURL        string
	OIDCIssuer       string
	OIDCClientID     string
	OIDCClientSecret string
	OIDCRole         string
	S3Endpoint       string
	S3Bucket         string
	S3AccessKey      string
	S3SecretKey      string
	StorageLimit     int64
	FragmentScratch  string
	StreamKey        string
	JWTKey           string
	SyncEndpoint     string
	TMDBToken        string
	// TVDBKey is the API key for TheTVDB, which fills the gaps in TMDB's episode
	// lists; empty leaves them.
	TVDBKey string
	Drive   Drive
	// WebDir holds the browser app build served at the site root; empty or missing serves none.
	WebDir string
	// TrustedProxies are the reverse proxies whose X-Forwarded-For header names the client (QUAY_TRUSTED_PROXIES:
	// comma-separated addresses or CIDRs, such as the nodes a host-network ingress runs on). None by default: the
	// connection's peer is the client, and nobody can claim another address.
	TrustedProxies []netip.Prefix
	ClientSentry   ClientSentry
	// SkipDBKey is the API key skips are contributed to SkipDB with; empty
	// leaves contributing off.
	SkipDBKey string
}

func parseTrustedProxies(value string) ([]netip.Prefix, error) {
	var prefixes []netip.Prefix
	for _, item := range strings.Split(value, ",") {
		item = strings.TrimSpace(item)
		if item == "" {
			continue
		}
		if prefix, err := netip.ParsePrefix(item); err == nil {
			prefixes = append(prefixes, prefix.Masked())
			continue
		}
		addr, err := netip.ParseAddr(item)
		if err != nil {
			return nil, fmt.Errorf("QUAY_TRUSTED_PROXIES: %q is not an address or CIDR", item)
		}
		prefixes = append(prefixes, netip.PrefixFrom(addr, addr.BitLen()))
	}
	return prefixes, nil
}

// Drive is the Google Drive folder that archives packaged videos. All fields
// are set or none is.
type Drive struct {
	ClientID     string
	ClientSecret string
	RefreshToken string
	FolderID     string
}

// Enabled reports whether packages are archived to Google Drive.
func (d Drive) Enabled() bool { return d.FolderID != "" }

func loadDrive(lookup LookupFunc) (Drive, error) {
	d := Drive{
		ClientID:     getString(lookup, "QUAY_DRIVE_CLIENT_ID", ""),
		ClientSecret: getString(lookup, "QUAY_DRIVE_CLIENT_SECRET", ""),
		RefreshToken: getString(lookup, "QUAY_DRIVE_REFRESH_TOKEN", ""),
		FolderID:     getString(lookup, "QUAY_DRIVE_FOLDER_ID", ""),
	}
	set := 0
	for _, value := range []string{d.ClientID, d.ClientSecret, d.RefreshToken, d.FolderID} {
		if value != "" {
			set++
		}
	}
	if set != 0 && set != 4 {
		return Drive{}, errors.New("QUAY_DRIVE_CLIENT_ID, QUAY_DRIVE_CLIENT_SECRET, QUAY_DRIVE_REFRESH_TOKEN and QUAY_DRIVE_FOLDER_ID must be set together")
	}
	return d, nil
}

// WorkerRole selects what a `quay worker` runs (QUAY_WORKER_ROLE).
type WorkerRole string

const (
	// WorkerRoleAll packages videos and runs the archive tiers and the SkipDB
	// sync. Exactly one worker may run with it.
	WorkerRoleAll WorkerRole = "all"
	// WorkerRolePackage only packages videos and cleans up S3 objects, which
	// any number of workers can do side by side.
	WorkerRolePackage WorkerRole = "package"
	// WorkerRoleConvert only stores finished uploads as HEVC, on the machine
	// with a graphics chip for it.
	WorkerRoleConvert WorkerRole = "convert"
)

// Worker holds configuration for the `quay worker` packaging role.
type Worker struct {
	Common
	Role         WorkerRole
	S3Endpoint   string
	S3Bucket     string
	S3AccessKey  string
	S3SecretKey  string
	ScratchDir   string
	StorageLimit int64
	CacheLimit   int64
	Drive        Drive
	// VAAPIDevice is the graphics chip the convert role encodes on; without
	// one it encodes on the processor.
	VAAPIDevice string
}

// LookupFunc resolves an environment variable by key (default os.LookupEnv).
type LookupFunc func(key string) (string, bool)

// LoadMigrate loads configuration for the `quay migrate` role.
func LoadMigrate(lookup LookupFunc) (Common, error) {
	if lookup == nil {
		lookup = os.LookupEnv
	}
	dbURL := getString(lookup, "QUAY_DATABASE_URL", "")
	if dbURL == "" {
		return Common{}, errors.New("QUAY_DATABASE_URL is required")
	}
	sentry := Sentry{
		DSN:         getString(lookup, "QUAY_SENTRY_DSN", ""),
		Environment: getString(lookup, "QUAY_SENTRY_ENVIRONMENT", "production"),
	}
	if err := checkDSN("QUAY_SENTRY_DSN", sentry.DSN); err != nil {
		return Common{}, err
	}
	return Common{DatabaseURL: dbURL, Sentry: sentry}, nil
}

func loadClientSentry(lookup LookupFunc) (ClientSentry, error) {
	c := ClientSentry{
		AndroidDSN: getString(lookup, "QUAY_SENTRY_ANDROID_DSN", ""),
		MacosDSN:   getString(lookup, "QUAY_SENTRY_MACOS_DSN", ""),
		WebDSN:     getString(lookup, "QUAY_SENTRY_WEB_DSN", ""),
		TizenDSN:   getString(lookup, "QUAY_SENTRY_TIZEN_DSN", ""),
	}
	noReplays, err := strconv.ParseBool(getString(lookup, "QUAY_SENTRY_TIZEN_NO_REPLAYS", "false"))
	if err != nil {
		return ClientSentry{}, errors.New("QUAY_SENTRY_TIZEN_NO_REPLAYS must be true or false")
	}
	c.TizenNoReplays = noReplays
	if c.Usage, err = strconv.ParseBool(getString(lookup, "QUAY_SENTRY_USAGE", "false")); err != nil {
		return ClientSentry{}, errors.New("QUAY_SENTRY_USAGE must be true or false")
	}
	return c, errors.Join(
		checkDSN("QUAY_SENTRY_ANDROID_DSN", c.AndroidDSN),
		checkDSN("QUAY_SENTRY_MACOS_DSN", c.MacosDSN),
		checkDSN("QUAY_SENTRY_WEB_DSN", c.WebDSN),
		checkDSN("QUAY_SENTRY_TIZEN_DSN", c.TizenDSN),
	)
}

// checkDSN refuses what no Sentry SDK could use, and a DSN with a secret key,
// which must not reach the apps.
func checkDSN(name, dsn string) error {
	if dsn == "" {
		return nil
	}
	u, err := url.Parse(dsn)
	if err != nil || (u.Scheme != "http" && u.Scheme != "https") || u.Host == "" || u.User.Username() == "" || strings.Trim(u.Path, "/") == "" {
		return fmt.Errorf("%s must be a Sentry DSN (https://<key>@<host>/<project>)", name)
	}
	if _, secret := u.User.Password(); secret {
		return fmt.Errorf("%s must be the public DSN, without a secret key", name)
	}
	return nil
}

// LoadServer loads and validates configuration for `quay server`.
func LoadServer(lookup LookupFunc) (Server, error) {
	if lookup == nil {
		lookup = os.LookupEnv
	}
	common, err := LoadMigrate(lookup)
	if err != nil {
		return Server{}, err
	}

	limit, err := getInt64(lookup, "QUAY_STORAGE_LIMIT", 0)
	if err != nil {
		return Server{}, err
	}
	drive, err := loadDrive(lookup)
	if err != nil {
		return Server{}, err
	}
	proxies, err := parseTrustedProxies(getString(lookup, "QUAY_TRUSTED_PROXIES", ""))
	if err != nil {
		return Server{}, err
	}
	clientSentry, err := loadClientSentry(lookup)
	if err != nil {
		return Server{}, err
	}

	cfg := Server{
		Common:           common,
		ListenAddr:       getString(lookup, "QUAY_LISTEN_ADDR", ":8080"),
		PublicURL:        getString(lookup, "QUAY_PUBLIC_URL", ""),
		OIDCIssuer:       getString(lookup, "QUAY_OIDC_ISSUER", ""),
		OIDCClientID:     getString(lookup, "QUAY_OIDC_CLIENT_ID", ""),
		OIDCClientSecret: getString(lookup, "QUAY_OIDC_CLIENT_SECRET", ""),
		OIDCRole:         getString(lookup, "QUAY_OIDC_ROLE", "media"),
		S3Endpoint:       getString(lookup, "QUAY_S3_ENDPOINT", ""),
		S3Bucket:         getString(lookup, "QUAY_S3_BUCKET", ""),
		S3AccessKey:      getString(lookup, "QUAY_S3_ACCESS_KEY", ""),
		S3SecretKey:      getString(lookup, "QUAY_S3_SECRET_KEY", ""),
		StorageLimit:     limit,
		FragmentScratch:  getString(lookup, "QUAY_FRAGMENT_SCRATCH_DIR", os.TempDir()),
		StreamKey:        getString(lookup, "QUAY_STREAM_KEY", ""),
		JWTKey:           getString(lookup, "QUAY_JWT_KEY", ""),
		SyncEndpoint:     getString(lookup, "QUAY_SYNC_ENDPOINT", ""),
		TMDBToken:        getString(lookup, "QUAY_TMDB_TOKEN", ""),
		TVDBKey:          getString(lookup, "QUAY_TVDB_KEY", ""),
		Drive:            drive,
		WebDir:           getString(lookup, "QUAY_WEB_DIR", ""),
		TrustedProxies:   proxies,
		ClientSentry:     clientSentry,
		SkipDBKey:        getString(lookup, "QUAY_SKIPDB_KEY", ""),
	}

	if err := cfg.Validate(); err != nil {
		return Server{}, err
	}
	return cfg, nil
}

// Validate checks server configuration invariants.
func (c Server) Validate() error {
	var errs []error
	if c.PublicURL != "" {
		u, err := url.Parse(c.PublicURL)
		if err != nil || (u.Scheme != "http" && u.Scheme != "https") || u.Host == "" {
			errs = append(errs, fmt.Errorf("QUAY_PUBLIC_URL must be a valid http(s) URL, got %q", c.PublicURL))
		}
	}
	if c.OIDCIssuer != "" {
		if c.OIDCClientID == "" || c.OIDCClientSecret == "" || c.JWTKey == "" {
			errs = append(errs, errors.New("OIDC requires QUAY_OIDC_CLIENT_ID, QUAY_OIDC_CLIENT_SECRET and QUAY_JWT_KEY"))
		}
		for name, value := range map[string]string{
			"QUAY_PUBLIC_URL": c.PublicURL, "QUAY_SYNC_ENDPOINT": c.SyncEndpoint, "QUAY_OIDC_ISSUER": c.OIDCIssuer,
		} {
			u, err := url.Parse(value)
			if err != nil || u.Scheme != "https" || u.Host == "" || u.User != nil || u.RawQuery != "" || u.Fragment != "" {
				errs = append(errs, fmt.Errorf("%s must be an HTTPS URL", name))
			}
		}
	}
	if c.StorageLimit < 0 {
		errs = append(errs, fmt.Errorf("QUAY_STORAGE_LIMIT must be non-negative, got %d", c.StorageLimit))
	}
	return errors.Join(errs...)
}

// LoadWorker loads and validates configuration for `quay worker`.
func LoadWorker(lookup LookupFunc) (Worker, error) {
	if lookup == nil {
		lookup = os.LookupEnv
	}
	common, err := LoadMigrate(lookup)
	if err != nil {
		return Worker{}, err
	}
	limit, err := getInt64(lookup, "QUAY_STORAGE_LIMIT", 0)
	if err != nil {
		return Worker{}, err
	}
	cacheLimit, err := getInt64(lookup, "QUAY_CACHE_LIMIT", 0)
	if err != nil {
		return Worker{}, err
	}
	drive, err := loadDrive(lookup)
	if err != nil {
		return Worker{}, err
	}
	// Only an unset role means all: a blank one in a packaging Deployment
	// must not start a second archiver.
	role := WorkerRoleAll
	if v, ok := lookup("QUAY_WORKER_ROLE"); ok {
		role = WorkerRole(strings.TrimSpace(v))
	}
	if role != WorkerRoleAll && role != WorkerRolePackage && role != WorkerRoleConvert {
		return Worker{}, fmt.Errorf("QUAY_WORKER_ROLE must be %q, %q or %q, got %q", WorkerRoleAll, WorkerRolePackage, WorkerRoleConvert, role)
	}
	cfg := Worker{
		Common:       common,
		Role:         role,
		S3Endpoint:   getString(lookup, "QUAY_S3_ENDPOINT", ""),
		S3Bucket:     getString(lookup, "QUAY_S3_BUCKET", ""),
		S3AccessKey:  getString(lookup, "QUAY_S3_ACCESS_KEY", ""),
		S3SecretKey:  getString(lookup, "QUAY_S3_SECRET_KEY", ""),
		ScratchDir:   getString(lookup, "QUAY_SCRATCH_DIR", os.TempDir()),
		StorageLimit: limit,
		CacheLimit:   cacheLimit,
		Drive:        drive,
		VAAPIDevice:  getString(lookup, "QUAY_VAAPI_DEVICE", ""),
	}
	if cfg.StorageLimit < 0 {
		return Worker{}, fmt.Errorf("QUAY_STORAGE_LIMIT must be non-negative, got %d", cfg.StorageLimit)
	}
	if cfg.CacheLimit < 0 {
		return Worker{}, fmt.Errorf("QUAY_CACHE_LIMIT must be non-negative, got %d", cfg.CacheLimit)
	}
	return cfg, nil
}

func getString(lookup LookupFunc, key, fallback string) string {
	if v, ok := lookup(key); ok {
		if trimmed := strings.TrimSpace(v); trimmed != "" {
			return trimmed
		}
	}
	return fallback
}

func getInt64(lookup LookupFunc, key string, fallback int64) (int64, error) {
	v, ok := lookup(key)
	if !ok || strings.TrimSpace(v) == "" {
		return fallback, nil
	}
	n, err := strconv.ParseInt(strings.TrimSpace(v), 10, 64)
	if err != nil {
		return 0, fmt.Errorf("%s must be an integer: %w", key, err)
	}
	return n, nil
}
