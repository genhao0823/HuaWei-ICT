// Package link dials a listen address that the control plane froze from a
// node-written instance manifest. It does not resolve DNS names and does not
// attempt application login.
package link

import (
	"context"
	"net"
	"strconv"
	"strings"
	"time"
)

// Allowed reports whether host is an IPv4 loopback or RFC1918 address and port
// is a TCP port. Names, public addresses and IPv6 are rejected before a dial.
func Allowed(host string, port int) bool {
	if port < 1 || port > 65535 {
		return false
	}
	ip := net.ParseIP(host)
	if ip == nil || ip.To4() == nil || ip.IsUnspecified() || ip.IsMulticast() {
		return false
	}
	return ip.IsLoopback() || ip.IsPrivate()
}

// Probe opens one TCP connection. A rejected address does not leave the process.
// The boolean is the dial outcome; the string is empty when the port accepted it.
func Probe(ctx context.Context, host string, port int) (bool, string) {
	if !Allowed(host, port) {
		return false, "address rejected"
	}
	dialer := net.Dialer{Timeout: 3 * time.Second}
	conn, err := dialer.DialContext(ctx, "tcp", net.JoinHostPort(host, strconv.Itoa(port)))
	if err != nil {
		return false, clip(err.Error())
	}
	_ = conn.Close()
	return true, ""
}

func clip(text string) string {
	text = strings.TrimSpace(text)
	if len(text) > 64 {
		return text[:64]
	}
	return text
}
