package tailscalecore

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"os"
	"path/filepath"
	"runtime"
	"sort"
	"strings"
	"sync"
	"time"

	"tailscale.com/client/local"
	"tailscale.com/ipn"
	"tailscale.com/ipn/ipnstate"
	"tailscale.com/tsnet"
	"tailscale.com/types/logger"
)

// HostBridge is implemented in Android/Kotlin and supplied to Start().
type HostBridge interface {
	GetInterfacesJSON() string
	GetDNSServers() string
	OnStateChanged(statusJSON string)
}

type peerSnapshot struct {
	ID           string   `json:"id"`
	HostName     string   `json:"hostName"`
	DNSName      string   `json:"dnsName"`
	OS           string   `json:"os"`
	TailscaleIPs []string `json:"tailscaleIPs"`
	Online       bool     `json:"online"`
	Active       bool     `json:"active"`
	IsSelf       bool     `json:"isSelf"`
}

type statusSnapshot struct {
	BackendState string         `json:"backendState"`
	AuthURL      string         `json:"authUrl"`
	SelfIP       string         `json:"selfIp"`
	SelfIPs      []string       `json:"selfIps"`
	SelfHostName string         `json:"selfHostName"`
	SelfDNSName  string         `json:"selfDnsName"`
	TailnetName  string         `json:"tailnetName"`
	LoginName    string         `json:"loginName"`
	ProxyPort    int            `json:"proxyPort"`
	Running      bool           `json:"running"`
	Peers        []peerSnapshot `json:"peers"`
	Error        string         `json:"error"`
}

type embeddedEngine struct {
	mu          sync.Mutex
	server      *tsnet.Server
	localClient *local.Client
	proxy       *localConnectProxy
	cancel      context.CancelFunc
	stateDir    string
	authKey     string

	statusMu   sync.RWMutex
	lastStatus statusSnapshot
	loginAsked bool
}

var globalEngine = &embeddedEngine{
	lastStatus: statusSnapshot{BackendState: "Stopped"},
}

// Start initializes or restarts the embedded tsnet Tailscale node.
func Start(stateDir string, hostname string, controlURL string, authKey string, bridge HostBridge) error {
	return globalEngine.start(stateDir, hostname, controlURL, authKey, bridge)
}

// Stop gracefully shuts down the embedded Tailscale node and local proxy.
func Stop() error {
	return globalEngine.stop()
}

// Logout logs out the embedded Tailscale node and stops the engine.
func Logout() error {
	return globalEngine.logout()
}

// StartLoginInteractive requests a fresh browser OAuth login URL from control.
func StartLoginInteractive() error {
	return globalEngine.startLoginInteractive()
}

// NotifyNetworkChanged notifies Tailscale's netmon that Android network interfaces changed.
func NotifyNetworkChanged() {
	globalEngine.notifyNetworkChanged()
}

// GetStatusJSON returns the current status snapshot serialized as JSON.
func GetStatusJSON() string {
	return globalEngine.getStatusJSON()
}

// GetProxyPort returns the local loopback HTTP-CONNECT proxy port (0 if stopped).
func GetProxyPort() int {
	return globalEngine.getProxyPort()
}

// GetProxyToken returns the per-session random Bearer token for the local loopback proxy.
func GetProxyToken() string {
	return globalEngine.getProxyToken()
}

// ResolveHost resolves a Tailscale MagicDNS hostname or peer name to an IP address.
func ResolveHost(host string) string {
	return globalEngine.resolveHost(host)
}

func (e *embeddedEngine) start(stateDir, hostname, controlURL, authKey string, bridge HostBridge) error {
	e.mu.Lock()
	defer e.mu.Unlock()

	if err := e.stopLocked(); err != nil {
		// Best-effort cleanup before restarting
		_ = err
	}

	if strings.TrimSpace(stateDir) == "" {
		return errors.New("stateDir must not be empty")
	}
	if err := os.MkdirAll(stateDir, 0o700); err != nil {
		return fmt.Errorf("create state dir: %w", err)
	}
	if err := ensureAndroidLogsDir(runtime.GOOS, stateDir); err != nil {
		return err
	}

	setHostBridge(bridge)

	cleanHost := strings.TrimSpace(hostname)
	if cleanHost == "" {
		cleanHost = "antigravity-android"
	}

	srv := &tsnet.Server{
		Dir:        stateDir,
		Hostname:   cleanHost,
		ControlURL: strings.TrimSpace(controlURL),
		AuthKey:    strings.TrimSpace(authKey),
		Logf:       logger.Discard,
		UserLogf:   logger.Discard,
	}

	proxy, err := newLocalConnectProxy(func(ctx context.Context, network, address string) (net.Conn, error) {
		return srv.Dial(ctx, network, address)
	})
	if err != nil {
		return err
	}

	e.updateAndEmit(statusSnapshot{
		BackendState: "Starting",
		SelfHostName: cleanHost,
		ProxyPort:    proxy.Port(),
		Running:      false,
	})

	if err := srv.Start(); err != nil {
		_ = proxy.Close()
		e.updateAndEmit(statusSnapshot{
			BackendState: "Stopped",
			Error:        err.Error(),
		})
		return err
	}

	lc, err := srv.LocalClient()
	if err != nil {
		_ = proxy.Close()
		_ = srv.Close()
		e.updateAndEmit(statusSnapshot{
			BackendState: "Stopped",
			Error:        err.Error(),
		})
		return err
	}

	ctx, cancel := context.WithCancel(context.Background())
	e.server = srv
	e.localClient = lc
	e.proxy = proxy
	e.cancel = cancel
	e.stateDir = stateDir
	e.authKey = strings.TrimSpace(authKey)
	e.loginAsked = false

	go e.watchIPNLoop(ctx, srv, lc, proxy.Port())
	return nil
}

func ensureAndroidLogsDir(goos, stateDir string) error {
	if goos != "android" {
		return nil
	}
	logsDir := filepath.Join(stateDir, "logs")
	if err := os.MkdirAll(logsDir, 0o700); err != nil {
		return fmt.Errorf("create logs dir: %w", err)
	}
	if err := os.Setenv("TS_LOGS_DIR", logsDir); err != nil {
		return fmt.Errorf("set TS_LOGS_DIR: %w", err)
	}
	return nil
}

func (e *embeddedEngine) stop() error {
	e.mu.Lock()
	defer e.mu.Unlock()
	return e.stopLocked()
}

func (e *embeddedEngine) stopLocked() error {
	if e.cancel != nil {
		e.cancel()
		e.cancel = nil
	}
	var firstErr error
	if e.proxy != nil {
		if err := e.proxy.Close(); err != nil && firstErr == nil {
			firstErr = err
		}
		e.proxy = nil
	}
	if e.server != nil {
		if err := e.server.Close(); err != nil && firstErr == nil {
			firstErr = err
		}
		e.server = nil
	}
	e.localClient = nil
	e.loginAsked = false
	e.updateAndEmit(statusSnapshot{BackendState: "Stopped"})
	return firstErr
}

func (e *embeddedEngine) logout() error {
	e.mu.Lock()
	lc := e.localClient
	e.mu.Unlock()

	if lc != nil {
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		_ = lc.Logout(ctx)
		cancel()
	}

	return e.stop()
}

func (e *embeddedEngine) startLoginInteractive() error {
	e.mu.Lock()
	lc := e.localClient
	e.mu.Unlock()

	if lc == nil {
		return errors.New("内嵌 Tailscale 尚未启动")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	return lc.StartLoginInteractive(ctx)
}

func (e *embeddedEngine) notifyNetworkChanged() {
	e.mu.Lock()
	srv := e.server
	lc := e.localClient
	proxy := e.proxy
	e.mu.Unlock()

	if srv == nil {
		return
	}
	if sys := srv.Sys(); sys != nil {
		if nm, ok := sys.NetMon.GetOK(); ok && nm != nil {
			nm.InjectEvent()
		}
	}
	if lc != nil && proxy != nil {
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		e.refreshStatusFromLocalClient(ctx, srv, lc, proxy.Port())
		cancel()
	}
}

func (e *embeddedEngine) watchIPNLoop(ctx context.Context, srv *tsnet.Server, lc *local.Client, proxyPort int) {
	// Initial status fetch immediately
	e.refreshStatusFromLocalClient(ctx, srv, lc, proxyPort)

	const mask = ipn.NotifyInitialState | ipn.NotifyInitialStatus | ipn.NotifyPeerChanges | ipn.NotifyNoPrivateKeys
	for {
		if ctx.Err() != nil {
			return
		}
		watcher, err := lc.WatchIPNBus(ctx, mask)
		if err != nil {
			if ctx.Err() != nil {
				return
			}
			select {
			case <-ctx.Done():
				return
			case <-time.After(1 * time.Second):
				continue
			}
		}

		for {
			n, err := watcher.Next()
			if err != nil {
				_ = watcher.Close()
				break
			}
			if n.BrowseToURL != nil && strings.TrimSpace(*n.BrowseToURL) != "" {
				url := strings.TrimSpace(*n.BrowseToURL)
				e.statusMu.Lock()
				next := e.lastStatus
				next.AuthURL = url
				if next.BackendState == "" || next.BackendState == "Starting" || next.BackendState == "Stopped" {
					next.BackendState = "NeedsLogin"
				}
				next.ProxyPort = proxyPort
				e.lastStatus = next
				e.statusMu.Unlock()
				e.emitStatus(next)
			}
			hasStateUpdate := n.State != nil ||
				n.InitialStatus != nil ||
				n.SelfChange != nil ||
				n.LoginFinished != nil ||
				len(n.PeersChanged) > 0 ||
				len(n.PeersRemoved) > 0 ||
				len(n.PeerChangedPatch) > 0 ||
				n.ErrMessage != nil
			if hasStateUpdate {
				errMsg := ""
				if n.ErrMessage != nil {
					errMsg = strings.TrimSpace(*n.ErrMessage)
				}
				e.refreshStatusFromLocalClientWithErr(ctx, srv, lc, proxyPort, errMsg)
			}
		}

		select {
		case <-ctx.Done():
			return
		case <-time.After(750 * time.Millisecond):
		}
	}
}

func (e *embeddedEngine) refreshStatusFromLocalClient(ctx context.Context, srv *tsnet.Server, lc *local.Client, proxyPort int) {
	e.refreshStatusFromLocalClientWithErr(ctx, srv, lc, proxyPort, "")
}

func (e *embeddedEngine) refreshStatusFromLocalClientWithErr(ctx context.Context, srv *tsnet.Server, lc *local.Client, proxyPort int, extraErr string) {
	statusCtx, cancel := context.WithTimeout(ctx, 5*time.Second)
	st, err := lc.Status(statusCtx)
	cancel()
	if err != nil {
		if ctx.Err() != nil {
			return
		}
		e.statusMu.Lock()
		next := e.lastStatus
		if extraErr != "" {
			next.Error = extraErr
		}
		e.lastStatus = next
		e.statusMu.Unlock()
		e.emitStatus(next)
		return
	}

	e.statusMu.RLock()
	prevAuthURL := e.lastStatus.AuthURL
	asked := e.loginAsked
	e.statusMu.RUnlock()

	snap := buildStatusSnapshot(st, srv, proxyPort, prevAuthURL, extraErr)

	// Automatically request interactive browser auth URL if NeedsLogin and no AuthKey was supplied
	if snap.BackendState == "NeedsLogin" && snap.AuthURL == "" && !asked && e.authKey == "" {
		e.statusMu.Lock()
		e.loginAsked = true
		e.statusMu.Unlock()
		go func() {
			loginCtx, loginCancel := context.WithTimeout(ctx, 10*time.Second)
			_ = lc.StartLoginInteractive(loginCtx)
			loginCancel()
		}()
	}

	if snap.BackendState == "Running" {
		snap.AuthURL = ""
	}

	e.updateAndEmit(snap)
}

func buildStatusSnapshot(st *ipnstate.Status, srv *tsnet.Server, proxyPort int, prevAuthURL string, extraErr string) statusSnapshot {
	snap := statusSnapshot{
		BackendState: st.BackendState,
		AuthURL:      strings.TrimSpace(st.AuthURL),
		ProxyPort:    proxyPort,
		Running:      strings.EqualFold(st.BackendState, "Running"),
		Error:        strings.TrimSpace(extraErr),
	}
	if snap.AuthURL == "" && strings.EqualFold(st.BackendState, "NeedsLogin") {
		snap.AuthURL = prevAuthURL
	}

	if st.CurrentTailnet != nil {
		snap.TailnetName = strings.TrimSpace(st.CurrentTailnet.Name)
	}

	var selfIPs []string
	for _, ip := range st.TailscaleIPs {
		if ip.IsValid() {
			selfIPs = append(selfIPs, ip.String())
		}
	}
	if len(selfIPs) == 0 && srv != nil {
		ip4, ip6 := srv.TailscaleIPs()
		if ip4.IsValid() {
			selfIPs = append(selfIPs, ip4.String())
		}
		if ip6.IsValid() {
			selfIPs = append(selfIPs, ip6.String())
		}
	}
	snap.SelfIPs = selfIPs
	for _, ipStr := range selfIPs {
		if addr, err := netip.ParseAddr(ipStr); err == nil && addr.Is4() {
			snap.SelfIP = ipStr
			break
		}
	}
	if snap.SelfIP == "" && len(selfIPs) > 0 {
		snap.SelfIP = selfIPs[0]
	}

	peers := make([]peerSnapshot, 0, len(st.Peer)+1)
	if st.Self != nil {
		snap.SelfHostName = strings.TrimSpace(st.Self.HostName)
		snap.SelfDNSName = strings.TrimSuffix(strings.TrimSpace(st.Self.DNSName), ".")
		if up, ok := st.User[st.Self.UserID]; ok {
			snap.LoginName = strings.TrimSpace(up.LoginName)
		}
		peers = append(peers, peerToSnapshot(st.Self, true))
	}

	for _, peer := range st.Peer {
		if peer == nil {
			continue
		}
		peers = append(peers, peerToSnapshot(peer, false))
	}

	sort.Slice(peers, func(i, j int) bool {
		if peers[i].IsSelf != peers[j].IsSelf {
			return peers[i].IsSelf
		}
		if peers[i].Online != peers[j].Online {
			return peers[i].Online
		}
		return strings.ToLower(peers[i].HostName) < strings.ToLower(peers[j].HostName)
	})
	snap.Peers = peers
	return snap
}

func peerToSnapshot(p *ipnstate.PeerStatus, isSelf bool) peerSnapshot {
	ips := make([]string, 0, len(p.TailscaleIPs))
	for _, ip := range p.TailscaleIPs {
		if ip.IsValid() {
			ips = append(ips, ip.String())
		}
	}
	return peerSnapshot{
		ID:           string(p.ID),
		HostName:     strings.TrimSpace(p.HostName),
		DNSName:      strings.TrimSuffix(strings.TrimSpace(p.DNSName), "."),
		OS:           strings.TrimSpace(p.OS),
		TailscaleIPs: ips,
		Online:       p.Online || isSelf,
		Active:       p.Active,
		IsSelf:       isSelf,
	}
}

func (e *embeddedEngine) updateAndEmit(snap statusSnapshot) {
	e.statusMu.Lock()
	e.lastStatus = snap
	e.statusMu.Unlock()
	e.emitStatus(snap)
}

func (e *embeddedEngine) emitStatus(snap statusSnapshot) {
	bridge := getHostBridge()
	if bridge == nil {
		return
	}
	raw, err := json.Marshal(snap)
	if err != nil {
		return
	}
	bridge.OnStateChanged(string(raw))
}

func (e *embeddedEngine) getStatusJSON() string {
	e.statusMu.RLock()
	snap := e.lastStatus
	e.statusMu.RUnlock()
	raw, err := json.Marshal(snap)
	if err != nil {
		return `{"backendState":"Stopped"}`
	}
	return string(raw)
}

func (e *embeddedEngine) getProxyPort() int {
	e.mu.Lock()
	p := e.proxy
	e.mu.Unlock()
	if p == nil {
		return 0
	}
	return p.Port()
}

func (e *embeddedEngine) getProxyToken() string {
	e.mu.Lock()
	p := e.proxy
	e.mu.Unlock()
	if p == nil {
		return ""
	}
	return p.Token()
}

func (e *embeddedEngine) resolveHost(host string) string {
	clean := strings.TrimSuffix(strings.TrimSpace(strings.Trim(host, "[]")), ".")
	if clean == "" {
		return ""
	}
	if ip := net.ParseIP(clean); ip != nil {
		return ip.String()
	}

	// Fast path: check cached Tailnet peer table (handles both short hostname & MagicDNS FQDN)
	e.statusMu.RLock()
	peers := e.lastStatus.Peers
	e.statusMu.RUnlock()
	if matched := matchPeerHost(peers, clean); matched != "" {
		return matched
	}

	// Fallback: ask tsnet's own MagicDNS resolver
	e.mu.Lock()
	srv := e.server
	e.mu.Unlock()
	if srv == nil {
		return ""
	}

	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	if ips, err := srv.LookupIP(ctx, "ip4", clean); err == nil && len(ips) > 0 {
		return ips[0].String()
	}
	if ips, err := srv.LookupIP(ctx, "ip", clean); err == nil && len(ips) > 0 {
		return ips[0].String()
	}
	return ""
}

func matchPeerHost(peers []peerSnapshot, query string) string {
	target := strings.ToLower(strings.TrimSuffix(strings.TrimSpace(query), "."))
	if target == "" {
		return ""
	}
	for _, p := range peers {
		dns := strings.ToLower(strings.TrimSuffix(strings.TrimSpace(p.DNSName), "."))
		host := strings.ToLower(strings.TrimSpace(p.HostName))
		shortDNS := ""
		if idx := strings.IndexByte(dns, '.'); idx > 0 {
			shortDNS = dns[:idx]
		}
		if target == dns || target == host || (shortDNS != "" && target == shortDNS) {
			for _, ipStr := range p.TailscaleIPs {
				if addr, err := netip.ParseAddr(ipStr); err == nil && addr.Is4() {
					return ipStr
				}
			}
			if len(p.TailscaleIPs) > 0 {
				return p.TailscaleIPs[0]
			}
		}
	}
	return ""
}
