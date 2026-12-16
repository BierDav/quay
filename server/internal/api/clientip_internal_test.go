package api

import (
	"net/netip"
	"testing"
	"time"
)

func TestClientIPTrustsOnlyConfiguredProxies(t *testing.T) {
	traefik := []netip.Prefix{netip.MustParsePrefix("10.240.0.0/16"), netip.MustParsePrefix("10.250.0.0/16")}
	for _, tc := range []struct {
		name      string
		remote    string
		forwarded []string
		trusted   []netip.Prefix
		want      string
	}{
		{"direct", "203.0.113.7:5000", nil, nil, "203.0.113.7"},
		{"nothing trusted by default", "10.240.0.5:443", []string{"198.51.100.1"}, nil, "10.240.0.5"},
		{"untrusted pod's header is ignored", "10.42.3.4:5000", []string{"198.51.100.1"}, traefik, "10.42.3.4"},
		{"through the ingress", "10.240.0.5:443", []string{"198.51.100.1"}, traefik, "198.51.100.1"},
		{"a spoofed first hop is skipped", "10.240.0.5:443", []string{"1.2.3.4, 198.51.100.1"}, traefik, "198.51.100.1"},
		{"a field appended separately counts", "10.240.0.5:443", []string{"1.2.3.4", "198.51.100.1"}, traefik, "198.51.100.1"},
		{"chained trusted proxies", "10.240.0.5:443", []string{"198.51.100.1, 10.250.1.1"}, traefik, "198.51.100.1"},
		{"hops with ports", "10.240.0.5:443", []string{"198.51.100.1:51234"}, traefik, "198.51.100.1"},
		{"bracketed IPv6 with a port", "10.240.0.5:443", []string{"[2001:db8::7]:443"}, traefik, "2001:db8::7"},
		{"bracketed IPv6", "10.240.0.5:443", []string{"[2001:db8::7]"}, traefik, "2001:db8::7"},
		{"bare IPv6", "10.240.0.5:443", []string{"2001:db8::7"}, traefik, "2001:db8::7"},
		{"IPv4-mapped hop", "10.240.0.5:443", []string{"::ffff:198.51.100.1"}, traefik, "198.51.100.1"},
		{"IPv4-mapped peer", "[::ffff:10.240.0.5]:443", []string{"198.51.100.1"}, traefik, "198.51.100.1"},
		{"no header from the ingress", "10.240.0.5:443", nil, traefik, "10.240.0.5"},
		{"garbage stops at the last trusted hop", "10.240.0.5:443", []string{"198.51.100.1, not-an-ip"}, traefik, "10.240.0.5"},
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
	limiter.allow(netip.MustParseAddr("198.51.100.3")) // a new key sweeps buckets idle long enough to be full
	if _, kept := limiter.buckets[tv]; kept {
		t.Fatal("idle bucket was not swept")
	}
}

func TestIPLimiterAtCapacityStillServesKnownClients(t *testing.T) {
	now := time.Unix(1_000, 0)
	limiter := newIPLimiter(1, 5)
	limiter.now = func() time.Time { return now }
	limiter.maxClients = 2
	known := netip.MustParseAddr("198.51.100.1")
	if !limiter.allow(known) || !limiter.allow(netip.MustParseAddr("198.51.100.2")) {
		t.Fatal("first clients were refused")
	}
	stranger := netip.MustParseAddr("198.51.100.3")
	if limiter.allow(stranger) {
		t.Fatal("a new client got a bucket beyond capacity")
	}
	if !limiter.allow(known) {
		t.Fatal("a known client with tokens was refused at capacity")
	}
	now = now.Add(10 * time.Second) // within the sweep interval: no scan yet, still full
	if limiter.allow(stranger) {
		t.Fatal("capacity freed without a sweep")
	}
	now = now.Add(limiterSweepEvery) // both buckets are full again and get swept
	if !limiter.allow(stranger) {
		t.Fatal("a sweep did not make room")
	}
}
