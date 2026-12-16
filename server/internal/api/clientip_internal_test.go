package api

import (
	"net/netip"
	"testing"
	"time"
)

func TestClientIPTrustsOnlyConfiguredProxies(t *testing.T) {
	ingress := []netip.Prefix{netip.MustParsePrefix("10.0.0.0/8")}
	for _, tc := range []struct {
		name, remote, forwarded string
		trusted                 []netip.Prefix
		want                    string
	}{
		{"direct", "203.0.113.7:5000", "", nil, "203.0.113.7"},
		{"untrusted peer's header is ignored", "203.0.113.7:5000", "198.51.100.1", ingress, "203.0.113.7"},
		{"through the ingress", "10.1.2.3:443", "198.51.100.1", ingress, "198.51.100.1"},
		{"a spoofed first hop is skipped", "10.1.2.3:443", "1.2.3.4, 198.51.100.1", ingress, "198.51.100.1"},
		{"chained trusted proxies", "10.1.2.3:443", "198.51.100.1, 10.9.9.9", ingress, "198.51.100.1"},
		{"no header from the ingress", "10.1.2.3:443", "", ingress, "10.1.2.3"},
		{"garbage header", "10.1.2.3:443", "not-an-ip", ingress, "10.1.2.3"},
		{"IPv4-mapped IPv6", "[::ffff:203.0.113.7]:5000", "", nil, "203.0.113.7"},
	} {
		got := clientIP(tc.remote, tc.forwarded, tc.trusted)
		if got.String() != tc.want {
			t.Errorf("%s: clientIP = %s, want %s", tc.name, got, tc.want)
		}
	}
}

func TestIPLimiterRefillsPerClient(t *testing.T) {
	now := time.Unix(1_000, 0)
	limiter := newIPLimiter(0.5, 3)
	limiter.now = func() time.Time { return now }
	tv := netip.MustParseAddr("198.51.100.1")
	other := netip.MustParseAddr("198.51.100.2")
	for i := range 3 {
		if !limiter.allow(tv) {
			t.Fatalf("request %d within the burst was refused", i+1)
		}
	}
	if limiter.allow(tv) {
		t.Fatal("request past the burst was allowed")
	}
	if !limiter.allow(other) {
		t.Fatal("another client shares the first one's bucket")
	}
	now = now.Add(2 * time.Second) // one token at 0.5 per second
	if !limiter.allow(tv) || limiter.allow(tv) {
		t.Fatal("bucket did not refill by exactly one token")
	}
	now = now.Add(time.Hour)
	limiter.allow(other) // sweeps buckets idle long enough to be full
	if _, kept := limiter.buckets[tv]; kept {
		t.Fatal("idle bucket was not swept")
	}
}
