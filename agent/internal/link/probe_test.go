package link

import (
	"context"
	"net"
	"strconv"
	"testing"
)

func TestProbeReachesALocalListenerAndRejectsAPublicAddress(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	_, portText, err := net.SplitHostPort(ln.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	port, err := strconv.Atoi(portText)
	if err != nil {
		t.Fatal(err)
	}
	go func() {
		for {
			conn, err := ln.Accept()
			if err != nil {
				return
			}
			_ = conn.Close()
		}
	}()
	ok, detail := Probe(context.Background(), "127.0.0.1", port)
	if !ok || detail != "" {
		t.Fatalf("local probe = %v %q", ok, detail)
	}
	ok, detail = Probe(context.Background(), "8.8.8.8", 5432)
	if ok || detail != "address rejected" {
		t.Fatalf("public probe = %v %q", ok, detail)
	}
	ok, detail = Probe(context.Background(), "db_internal", 5432)
	if ok || detail != "address rejected" {
		t.Fatalf("bad name probe = %v %q", ok, detail)
	}
	if !Allowed("db.internal", 5432) || !Allowed("orders-pg", 5432) || !Allowed("localhost", 5432) {
		t.Fatal("valid hostnames should pass syntax check")
	}
	if Allowed("-bad.internal", 5432) || Allowed("a..b", 5432) || Allowed("999.1.1.1", 5432) ||
		Allowed("::1", 5432) || Allowed("::ffff:10.0.0.1", 5432) {
		t.Fatal("malformed hostnames and literal IPv6 should be rejected")
	}
}

func TestProbeResolvesPrivateHostnamesAndRejectsAnyPublicAddress(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	_, portText, err := net.SplitHostPort(ln.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	port, err := strconv.Atoi(portText)
	if err != nil {
		t.Fatal(err)
	}
	go func() {
		for {
			conn, err := ln.Accept()
			if err != nil {
				return
			}
			_ = conn.Close()
		}
	}()
	original := lookupIP
	t.Cleanup(func() { lookupIP = original })

	lookupIP = func(ctx context.Context, host string) ([]net.IPAddr, error) {
		return []net.IPAddr{{IP: net.ParseIP("8.8.8.8")}}, nil
	}
	ok, detail := Probe(context.Background(), "db.internal", 5432)
	if ok || detail != "address rejected" {
		t.Fatalf("public resolution probe = %v %q", ok, detail)
	}

	lookupIP = func(ctx context.Context, host string) ([]net.IPAddr, error) {
		return []net.IPAddr{{IP: net.ParseIP("127.0.0.1")}, {IP: net.ParseIP("8.8.8.8")}}, nil
	}
	ok, detail = Probe(context.Background(), "db.internal", 5432)
	if ok || detail != "address rejected" {
		t.Fatalf("mixed resolution probe = %v %q", ok, detail)
	}

	lookupIP = func(ctx context.Context, host string) ([]net.IPAddr, error) {
		return []net.IPAddr{{IP: net.ParseIP("127.0.0.1")}}, nil
	}
	ok, detail = Probe(context.Background(), "db.internal", port)
	if !ok || detail != "" {
		t.Fatalf("private resolution probe = %v %q", ok, detail)
	}
}
