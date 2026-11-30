package tailscalecore

import (
	"bufio"
	"context"
	"crypto/rand"
	"crypto/subtle"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"strings"
	"sync"
	"time"
)

type dialFunc func(ctx context.Context, network, address string) (net.Conn, error)

// localConnectProxy exposes an authenticated HTTP CONNECT tunnel on 127.0.0.1:<ephemeralPort>.
// Only callers presenting the per-session random Bearer token can dial through tsnet.
type localConnectProxy struct {
	listener net.Listener
	token    string
	port     int
	dial     dialFunc

	ctx    context.Context
	cancel context.CancelFunc
	wg     sync.WaitGroup
}

func newLocalConnectProxy(dial dialFunc) (*localConnectProxy, error) {
	tokenBytes := make([]byte, 32)
	if _, err := rand.Read(tokenBytes); err != nil {
		return nil, fmt.Errorf("generate proxy token: %w", err)
	}
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return nil, fmt.Errorf("listen loopback proxy: %w", err)
	}
	tcpAddr, ok := ln.Addr().(*net.TCPAddr)
	if !ok {
		_ = ln.Close()
		return nil, errors.New("unexpected listener address type")
	}

	ctx, cancel := context.WithCancel(context.Background())
	p := &localConnectProxy{
		listener: ln,
		token:    hex.EncodeToString(tokenBytes),
		port:     tcpAddr.Port,
		dial:     dial,
		ctx:      ctx,
		cancel:   cancel,
	}

	p.wg.Add(1)
	go p.acceptLoop()
	return p, nil
}

func (p *localConnectProxy) Port() int     { return p.port }
func (p *localConnectProxy) Token() string { return p.token }

func (p *localConnectProxy) Close() error {
	p.cancel()
	err := p.listener.Close()
	p.wg.Wait()
	return err
}

func (p *localConnectProxy) acceptLoop() {
	defer p.wg.Done()
	for {
		conn, err := p.listener.Accept()
		if err != nil {
			if p.ctx.Err() != nil || errors.Is(err, net.ErrClosed) {
				return
			}
			continue
		}
		p.wg.Add(1)
		go func(c net.Conn) {
			defer p.wg.Done()
			p.handleConn(c)
		}(conn)
	}
}

func (p *localConnectProxy) handleConn(clientConn net.Conn) {
	defer clientConn.Close()

	_ = clientConn.SetReadDeadline(time.Now().Add(10 * time.Second))
	br := bufio.NewReader(io.LimitReader(clientConn, 8192))
	req, err := http.ReadRequest(br)
	if err != nil {
		writeProxyError(clientConn, http.StatusBadRequest, "invalid CONNECT request")
		return
	}
	_ = clientConn.SetReadDeadline(time.Time{})

	if !strings.EqualFold(req.Method, http.MethodConnect) {
		writeProxyError(clientConn, http.StatusMethodNotAllowed, "only CONNECT is supported")
		return
	}

	authHeader := strings.TrimSpace(req.Header.Get("Proxy-Authorization"))
	const prefix = "Bearer "
	if !strings.HasPrefix(authHeader, prefix) {
		writeProxyError(clientConn, http.StatusForbidden, "missing proxy authorization")
		return
	}
	providedToken := strings.TrimSpace(strings.TrimPrefix(authHeader, prefix))
	if subtle.ConstantTimeCompare([]byte(providedToken), []byte(p.token)) != 1 {
		writeProxyError(clientConn, http.StatusForbidden, "invalid proxy authorization")
		return
	}

	target := strings.TrimSpace(req.Host)
	if target == "" {
		target = strings.TrimSpace(req.RequestURI)
	}
	if target == "" {
		writeProxyError(clientConn, http.StatusBadRequest, "missing target host:port")
		return
	}

	dialCtx, cancel := context.WithTimeout(p.ctx, 15*time.Second)
	upstream, err := p.dial(dialCtx, "tcp", target)
	cancel()
	if err != nil {
		writeProxyError(clientConn, http.StatusBadGateway, sanitizeHeaderValue(err.Error()))
		return
	}
	defer upstream.Close()

	if _, err := io.WriteString(clientConn, "HTTP/1.1 200 Connection Established\r\n\r\n"); err != nil {
		return
	}

	// Flush any bytes already buffered in bufio.Reader before switching to raw clientConn
	if buffered := br.Buffered(); buffered > 0 {
		if _, err := io.CopyN(upstream, br, int64(buffered)); err != nil {
			return
		}
	}

	done := make(chan struct{}, 2)
	go func() {
		_, _ = io.Copy(upstream, clientConn)
		closeWrite(upstream)
		done <- struct{}{}
	}()
	go func() {
		_, _ = io.Copy(clientConn, upstream)
		closeWrite(clientConn)
		done <- struct{}{}
	}()

	select {
	case <-p.ctx.Done():
		_ = clientConn.Close()
		_ = upstream.Close()
	case <-done:
		// Wait briefly for the reverse direction to finish flushing
		select {
		case <-done:
		case <-time.After(2 * time.Second):
		}
	}
}

func closeWrite(c net.Conn) {
	if cw, ok := c.(interface{ CloseWrite() error }); ok {
		_ = cw.CloseWrite()
	}
}

func writeProxyError(w io.Writer, statusCode int, detail string) {
	statusText := http.StatusText(statusCode)
	if statusText == "" {
		statusText = "Error"
	}
	safeDetail := sanitizeHeaderValue(detail)
	_, _ = fmt.Fprintf(w, "HTTP/1.1 %d %s\r\nX-Tsnet-Error: %s\r\nConnection: close\r\n\r\n", statusCode, statusText, safeDetail)
}

func sanitizeHeaderValue(v string) string {
	v = strings.ReplaceAll(v, "\r", " ")
	v = strings.ReplaceAll(v, "\n", " ")
	v = strings.TrimSpace(v)
	if len(v) > 240 {
		return v[:240]
	}
	return v
}
