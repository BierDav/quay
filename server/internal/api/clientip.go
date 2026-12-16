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

// parseHop reads one address as proxies write it: bare, with a port, or bracketed IPv6 with or without one. An
// IPv4-mapped IPv6 address is its IPv4 address.
func parseHop(value string) (netip.Addr, bool) {
	value = strings.TrimSpace(value)
	if host, _, err := net.SplitHostPort(value); err == nil {
		value = host
	} else if strings.HasPrefix(value, "[") && strings.HasSuffix(value, "]") {
		value = value[1 : len(value)-1]
	}
	addr, err := netip.ParseAddr(value)
	if err != nil {
		return netip.Addr{}, false
	}
	return addr.WithZone("").Unmap(), true
}

// clientIP is the request's client: the connection's peer, unless that peer is a trusted proxy. Then it is the
// nearest address in X-Forwarded-For (all of its fields, in order) that is not a trusted proxy, read from the right,
// since only the hops our own proxies appended can be believed; a value that can't be read stops the walk at the
// last trusted hop. With no trusted proxies the peer is always the client.
func clientIP(remoteAddr string, forwardedFor []string, trusted []netip.Prefix) netip.Addr {
	peer, ok := parseHop(remoteAddr)
	if !ok {
		return netip.Addr{}
	}
	if !isTrusted(peer, trusted) {
		return peer
	}
	hops := strings.Split(strings.Join(forwardedFor, ","), ",")
	for i := len(hops) - 1; i >= 0; i-- {
		if strings.TrimSpace(hops[i]) == "" {
			continue
		}
		hop, ok := parseHop(hops[i])
		if !ok {
			return peer
		}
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
		var forwarded []string
		if len(trusted) > 0 {
			ctx.EachHeader(func(name, value string) {
				if strings.EqualFold(name, "X-Forwarded-For") {
					forwarded = append(forwarded, value)
				}
			})
		}
		next(huma.WithValue(ctx, clientIPKey{}, clientIP(ctx.RemoteAddr(), forwarded, trusted)))
	}
}

// ipLimiter is a token bucket per client address, refilled at rate per second up to burst. It runs in front of the
// database on each replica, so its limits are per replica; what must hold across replicas is enforced in
// PostgreSQL.
type ipLimiter struct {
	rate, burst float64
	now         func() time.Time
	// maxClients bounds the buckets a flood of addresses can create; once full, only addresses that already have
	// a bucket are served until a sweep frees room.
	maxClients int

	mu        sync.Mutex
	buckets   map[netip.Addr]*tokenBucket
	lastSweep time.Time
}

type tokenBucket struct {
	tokens float64
	seen   time.Time
}

const (
	defaultLimiterClients = 100_000
	// limiterSweepEvery is how often, at most, the buckets are scanned for ones that have refilled.
	limiterSweepEvery = 30 * time.Second
)

func newIPLimiter(rate, burst float64) *ipLimiter {
	return &ipLimiter{
		rate: rate, burst: burst, now: time.Now, maxClients: defaultLimiterClients,
		buckets: map[netip.Addr]*tokenBucket{},
	}
}

// allow takes a token for addr, reporting false when its bucket is empty or there is no room for a new one.
func (l *ipLimiter) allow(addr netip.Addr) bool {
	l.mu.Lock()
	defer l.mu.Unlock()
	now := l.now()
	b, ok := l.buckets[addr]
	if !ok {
		if now.Sub(l.lastSweep) >= limiterSweepEvery {
			l.sweep(now)
		}
		if len(l.buckets) >= l.maxClients {
			return false
		}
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

// sweep drops buckets idle long enough to have refilled, which are the same as no bucket.
func (l *ipLimiter) sweep(now time.Time) {
	full := time.Duration(l.burst / l.rate * float64(time.Second))
	for key, b := range l.buckets {
		if now.Sub(b.seen) >= full {
			delete(l.buckets, key)
		}
	}
	l.lastSweep = now
}
