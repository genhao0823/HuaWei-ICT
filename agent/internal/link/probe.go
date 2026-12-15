// Package link dials a listen address that the control plane froze from a
// node-written instance manifest. Hostnames are resolved on the node and every
// resolved address must be loopback or private; application login is not
// attempted.
package link

import (
	"context"
	"net"
	"strconv"
	"strings"
	"time"
)

// lookupIP is replaced in tests to keep hostname resolution deterministic.
var lookupIP = func(ctx context.Context, host string) ([]net.IPAddr, error) {
	return net.DefaultResolver.LookupIPAddr(ctx, host)
}

// Allowed reports whether host is an IPv4 loopback/RFC1918 address or a DNS
// hostname, and port is a TCP port. A hostname is only syntax-checked here; its
// resolved addresses are checked before any dial. Public addresses and literal
// IPv6 are rejected.
func Allowed(host string, port int) bool {
	if port < 1 || port > 65535 || len(host) == 0 || len(host) > 253 || strings.Contains(host, ":") {
		return false
	}
	if ip := net.ParseIP(host); ip != nil {
		return ip.To4() != nil && allowedIP(ip)
	}
	if allNumericAndDots(host) {
		return false
	}
	hasLetter := false
	for _, label := range strings.Split(host, ".") {
		if len(label) == 0 || len(label) > 63 {
			return false
		}
		for i := 0; i < len(label); i++ {
			c := label[i]
			if c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' {
				hasLetter = true
				continue
			}
			if c >= '0' && c <= '9' {
				continue
			}
			if c == '-' && i > 0 && i < len(label)-1 {
				continue
			}
			return false
		}
	}
	return hasLetter
}

func allNumericAndDots(host string) bool {
	for i := 0; i < len(host); i++ {
		c := host[i]
		if c != '.' && (c < '0' || c > '9') {
			return false
		}
	}
	return true
}

func allowedIP(ip net.IP) bool {
	if ip == nil || ip.IsUnspecified() || ip.IsMulticast() || ip.IsLinkLocalUnicast() || ip.IsLinkLocalMulticast() {
		return false
	}
	return ip.IsLoopback() || ip.IsPrivate()
}

// Probe resolves a hostname once, rejects the whole target if any resolved
// address is outside loopback/private, then dials the resolved addresses
// directly so a second DNS answer cannot change the destination. A rejected
// address does not leave the process. The boolean is the dial outcome; the
// string is empty when the port accepted it.
func Probe(ctx context.Context, host string, port int) (bool, string) {
	if !Allowed(host, port) {
		return false, "address rejected"
	}
	ctx, cancel := context.WithTimeout(ctx, 3*time.Second)
	defer cancel()
	targets, detail := resolve(ctx, host)
	if detail != "" {
		return false, detail
	}
	dialer := net.Dialer{Timeout: 3 * time.Second}
	var lastErr error
	for _, ip := range targets {
		conn, err := dialer.DialContext(ctx, "tcp", net.JoinHostPort(ip.String(), strconv.Itoa(port)))
		if err == nil {
			_ = conn.Close()
			return true, ""
		}
		lastErr = err
		if ctx.Err() != nil {
			break
		}
	}
	if lastErr == nil {
		return false, "address rejected"
	}
	return false, clip(lastErr.Error())
}

func resolve(ctx context.Context, host string) ([]net.IP, string) {
	if ip := net.ParseIP(host); ip != nil {
		if !allowedIP(ip) {
			return nil, "address rejected"
		}
		return []net.IP{ip}, ""
	}
	addrs, err := lookupIP(ctx, host)
	if err != nil {
		return nil, clip("resolve failed: " + err.Error())
	}
	if len(addrs) == 0 {
		return nil, "address rejected"
	}
	targets := make([]net.IP, 0, len(addrs))
	for _, addr := range addrs {
		if !allowedIP(addr.IP) {
			return nil, "address rejected"
		}
		targets = append(targets, addr.IP)
	}
	return targets, ""
}

func clip(text string) string {
	text = strings.Join(strings.Fields(strings.TrimSpace(text)), " ")
	if len(text) > 64 {
		return text[:64]
	}
	return text
}
