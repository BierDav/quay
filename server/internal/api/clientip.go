package api

import (
	"context"
	"net"
	"net/netip"
	"strings"
	"sync"
	"time"

	"github.com/danielgtaylor/huma/v2"
)

type clientIPKey struct{}

// ClientIPFromContext returns the address of the client that made the request, as clientIPMiddleware found it.
func ClientIPFromContext(ctx context.Context) netip.Addr {
	addr, _ := ctx.Value(clientIPKey{}).(netip.Addr)
	return addr
}

// clientIP is the request's client: the connection's peer, or, when that peer is a trusted proxy, the address
// X-Forwarded-For names before the trusted proxies, read from the right so a client can't spoof it by sending its
// own header.
func clientIP(remoteAddr, forwardedFor string, trusted []netip.Prefix) netip.Addr {
	host, _, err := net.SplitHostPort(remoteAddr)
	if err != nil {
		host = remoteAddr
	}
	peer, err := netip.ParseAddr(host)
	if err != nil {
		return netip.Addr{}
	}
	peer = peer.Unmap()
	if !isTrusted(peer, trusted) {
		return peer
	}
	hops := strings.Split(forwardedFor, ",")
	for i := len(hops) - 1; i >= 0; i-- {
		hop, err := netip.ParseAddr(strings.TrimSpace(hops[i]))
		if err != nil {
			return peer
		}
		hop = hop.Unmap()
		if !isTrusted(hop, trusted) {
			return hop
		}
		peer = hop
	}
	return peer
}

func isTrusted(addr netip.Addr, trusted []netip.Prefix) bool {
	for _, prefix := range trusted {
		if prefix.Contains(addr) {
			return true
		}
	}
	return false
}

func clientIPMiddleware(trusted []netip.Prefix) func(ctx huma.Context, next func(huma.Context)) {
	return func(ctx huma.Context, next func(huma.Context)) {
		ip := clientIP(ctx.RemoteAddr(), ctx.Header("X-Forwarded-For"), trusted)
		next(huma.WithValue(ctx, clientIPKey{}, ip))
	}
}

// ipLimiter is a token bucket per client address, refilled at rate per second up to burst. It runs in front of the
// database on each replica, so its limits are per replica; what must hold across replicas is enforced in
// PostgreSQL.
type ipLimiter struct {
	rate, burst float64
	now         func() time.Time

	mu        sync.Mutex
	buckets   map[netip.Addr]*tokenBucket
	lastSweep time.Time
}

type tokenBucket struct {
	tokens float64
	seen   time.Time
}

// maxLimiterClients bounds the buckets a flood of addresses can create between sweeps.
const maxLimiterClients = 100_000

func newIPLimiter(rate, burst float64) *ipLimiter {
	return &ipLimiter{rate: rate, burst: burst, now: time.Now, buckets: map[netip.Addr]*tokenBucket{}}
}

// allow takes a token for addr, reporting false when its bucket is empty.
func (l *ipLimiter) allow(addr netip.Addr) bool {
	l.mu.Lock()
	defer l.mu.Unlock()
	now := l.now()
	full := time.Duration(l.burst / l.rate * float64(time.Second))
	if now.Sub(l.lastSweep) > full || len(l.buckets) >= maxLimiterClients {
		// A bucket idle long enough to refill completely is the same as no bucket.
		for key, b := range l.buckets {
			if now.Sub(b.seen) >= full {
				delete(l.buckets, key)
			}
		}
		l.lastSweep = now
		if len(l.buckets) >= maxLimiterClients {
			return false
		}
	}
	b, ok := l.buckets[addr]
	if !ok {
		b = &tokenBucket{tokens: l.burst, seen: now}
		l.buckets[addr] = b
	}
	b.tokens = min(l.burst, b.tokens+now.Sub(b.seen).Seconds()*l.rate)
	b.seen = now
	if b.tokens < 1 {
		return false
	}
	b.tokens--
	return true
}
