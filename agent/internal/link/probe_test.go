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
		conn, err := ln.Accept()
		if err == nil {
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
	ok, detail = Probe(context.Background(), "db.internal", 5432)
	if ok || detail != "address rejected" {
		t.Fatalf("name probe = %v %q", ok, detail)
	}
}
