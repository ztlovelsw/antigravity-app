package tailscalecore

import (
	"bufio"
	"context"
	"fmt"
	"io"
	"net"
	"strings"
	"testing"
	"time"
)

func TestLocalConnectProxyForwardsWithValidToken(t *testing.T) {
	// Echo TCP server representing a Tailscale peer
	echoLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen echo: %v", err)
	}
	defer echoLn.Close()

	go func() {
		for {
			c, err := echoLn.Accept()
			if err != nil {
				return
			}
			go func(conn net.Conn) {
				defer conn.Close()
				_, _ = io.Copy(conn, conn)
			}(c)
		}
	}()

	var dialedTarget string
	proxy, err := newLocalConnectProxy(func(ctx context.Context, network, address string) (net.Conn, error) {
		dialedTarget = address
		return net.DialTimeout(network, echoLn.Addr().String(), 2*time.Second)
	})
	if err != nil {
		t.Fatalf("start proxy: %v", err)
	}
	defer proxy.Close()

	conn, err := net.DialTimeout("tcp", fmt.Sprintf("127.0.0.1:%d", proxy.Port()), 2*time.Second)
	if err != nil {
		t.Fatalf("dial proxy: %v", err)
	}
	defer conn.Close()

	req := fmt.Sprintf("CONNECT 100.64.0.2:18765 HTTP/1.1\r\nHost: 100.64.0.2:18765\r\nProxy-Authorization: Bearer %s\r\n\r\n", proxy.Token())
	if _, err := io.WriteString(conn, req); err != nil {
		t.Fatalf("write CONNECT: %v", err)
	}

	br := bufio.NewReader(conn)
	statusLine, err := br.ReadString('\n')
	if err != nil {
		t.Fatalf("read status line: %v", err)
	}
	if !strings.HasPrefix(statusLine, "HTTP/1.1 200") {
		t.Fatalf("expected 200 OK, got %q", statusLine)
	}
	// Consume blank line ending headers
	if _, err := br.ReadString('\n'); err != nil {
		t.Fatalf("read blank line: %v", err)
	}

	payload := "hello-antigravity-tsnet"
	if _, err := io.WriteString(conn, payload); err != nil {
		t.Fatalf("write payload: %v", err)
	}
	buf := make([]byte, len(payload))
	if _, err := io.ReadFull(br, buf); err != nil {
		t.Fatalf("read echoed payload: %v", err)
	}
	if string(buf) != payload {
		t.Fatalf("expected %q, got %q", payload, string(buf))
	}
	if dialedTarget != "100.64.0.2:18765" {
		t.Fatalf("expected dial target 100.64.0.2:18765, got %q", dialedTarget)
	}
}

func TestLocalConnectProxyRejectsInvalidToken(t *testing.T) {
	proxy, err := newLocalConnectProxy(func(ctx context.Context, network, address string) (net.Conn, error) {
		t.Fatalf("dial should not be called on invalid token")
		return nil, nil
	})
	if err != nil {
		t.Fatalf("start proxy: %v", err)
	}
	defer proxy.Close()

	conn, err := net.DialTimeout("tcp", fmt.Sprintf("127.0.0.1:%d", proxy.Port()), 2*time.Second)
	if err != nil {
		t.Fatalf("dial proxy: %v", err)
	}
	defer conn.Close()

	req := "CONNECT 100.64.0.2:18765 HTTP/1.1\r\nProxy-Authorization: Bearer wrong-token\r\n\r\n"
	_, _ = io.WriteString(conn, req)
	resp, _ := io.ReadAll(conn)
	if !strings.HasPrefix(string(resp), "HTTP/1.1 403") {
		t.Fatalf("expected 403 Forbidden, got %q", string(resp))
	}
}

func TestParseAndroidInterfacesAndPeerHostMatching(t *testing.T) {
	raw := `[{"name":"wlan0","index":2,"mtu":1500,"up":true,"running":true,"loopback":false,"pointToPoint":false,"multicast":true,"addrs":["192.168.1.50/24","fe80::1/64"]}]`
	ifaces, err := parseAndroidInterfaces(raw)
	if err != nil {
		t.Fatalf("parseAndroidInterfaces failed: %v", err)
	}
	if len(ifaces) != 1 || ifaces[0].Name != "wlan0" || len(ifaces[0].AltAddrs) != 2 {
		t.Fatalf("unexpected parsed interfaces: %+v", ifaces)
	}

	peers := []peerSnapshot{
		{
			HostName:     "Desktop-PC",
			DNSName:      "desktop-pc.tail1234.ts.net",
			TailscaleIPs: []string{"fd7a:115c:a1e0::1", "100.64.0.2"},
			Online:       true,
		},
	}
	if got := matchPeerHost(peers, "desktop-pc.tail1234.ts.net."); got != "100.64.0.2" {
		t.Fatalf("expected IPv4 100.64.0.2 for FQDN, got %q", got)
	}
	if got := matchPeerHost(peers, "desktop-pc"); got != "100.64.0.2" {
		t.Fatalf("expected IPv4 100.64.0.2 for short hostname, got %q", got)
	}
	if got := matchPeerHost(peers, "unknown"); got != "" {
		t.Fatalf("expected empty for unknown host, got %q", got)
	}
}
