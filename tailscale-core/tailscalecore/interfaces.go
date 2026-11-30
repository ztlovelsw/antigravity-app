package tailscalecore

import (
	"context"
	"encoding/json"
	"net"
	"runtime"
	"strings"
	"sync"
	"time"

	"tailscale.com/net/netmon"
)

type androidInterfaceSnapshot struct {
	Name         string   `json:"name"`
	Index        int      `json:"index"`
	MTU          int      `json:"mtu"`
	Up           bool     `json:"up"`
	Running      bool     `json:"running"`
	Loopback     bool     `json:"loopback"`
	PointToPoint bool     `json:"pointToPoint"`
	Multicast    bool     `json:"multicast"`
	Addrs        []string `json:"addrs"`
}

var (
	bridgeMu      sync.RWMutex
	currentBridge HostBridge
)

func setHostBridge(b HostBridge) {
	bridgeMu.Lock()
	currentBridge = b
	bridgeMu.Unlock()
}

func getHostBridge() HostBridge {
	bridgeMu.RLock()
	defer bridgeMu.RUnlock()
	return currentBridge
}

func init() {
	// Override netmon interface enumeration to prevent Android netlinkrib permission denied errors.
	netmon.RegisterInterfaceGetter(getAndroidSafeInterfaces)
	if runtime.GOOS == "android" {
		configureAndroidDNSResolver()
	}
}

func getAndroidSafeInterfaces() ([]netmon.Interface, error) {
	if bridge := getHostBridge(); bridge != nil {
		raw := strings.TrimSpace(bridge.GetInterfacesJSON())
		if raw != "" {
			if parsed, err := parseAndroidInterfaces(raw); err == nil && len(parsed) > 0 {
				return parsed, nil
			}
		}
	}

	// Desktop / non-Android fallback (e.g., go test)
	if runtime.GOOS != "android" {
		if sysIfs, err := net.Interfaces(); err == nil && len(sysIfs) > 0 {
			out := make([]netmon.Interface, 0, len(sysIfs))
			for i := range sysIfs {
				iface := sysIfs[i]
				out = append(out, netmon.Interface{Interface: &iface})
			}
			return out, nil
		}
	}

	// Minimal safe loopback fallback so netmon never crashes on Android startup
	return []netmon.Interface{syntheticLoopbackInterface()}, nil
}

func parseAndroidInterfaces(rawJSON string) ([]netmon.Interface, error) {
	var snapshots []androidInterfaceSnapshot
	if err := json.Unmarshal([]byte(rawJSON), &snapshots); err != nil {
		return nil, err
	}
	out := make([]netmon.Interface, 0, len(snapshots))
	for i, s := range snapshots {
		if strings.TrimSpace(s.Name) == "" {
			continue
		}
		var flags net.Flags
		if s.Up {
			flags |= net.FlagUp
		}
		if s.Running {
			flags |= net.FlagRunning
		}
		if s.Loopback {
			flags |= net.FlagLoopback
		}
		if s.PointToPoint {
			flags |= net.FlagPointToPoint
		}
		if s.Multicast {
			flags |= net.FlagMulticast
		}
		idx := s.Index
		if idx <= 0 {
			idx = i + 1
		}
		mtu := s.MTU
		if mtu <= 0 {
			mtu = 1500
		}

		altAddrs := make([]net.Addr, 0, len(s.Addrs))
		for _, cidr := range s.Addrs {
			trimmed := strings.TrimSpace(cidr)
			if trimmed == "" {
				continue
			}
			if ip, ipNet, err := net.ParseCIDR(trimmed); err == nil && ipNet != nil {
				altAddrs = append(altAddrs, &net.IPNet{IP: ip, Mask: ipNet.Mask})
			} else if ip := net.ParseIP(trimmed); ip != nil {
				mask := net.CIDRMask(32, 32)
				if ip.To4() == nil {
					mask = net.CIDRMask(128, 128)
				}
				altAddrs = append(altAddrs, &net.IPNet{IP: ip, Mask: mask})
			}
		}

		netIf := &net.Interface{
			Index: idx,
			MTU:   mtu,
			Name:  s.Name,
			Flags: flags,
		}
		out = append(out, netmon.Interface{
			Interface: netIf,
			AltAddrs:  altAddrs,
		})
	}
	return out, nil
}

func syntheticLoopbackInterface() netmon.Interface {
	_, ip4Net, _ := net.ParseCIDR("127.0.0.1/8")
	_, ip6Net, _ := net.ParseCIDR("::1/128")
	return netmon.Interface{
		Interface: &net.Interface{
			Index: 1,
			MTU:   65536,
			Name:  "lo",
			Flags: net.FlagUp | net.FlagRunning | net.FlagLoopback,
		},
		AltAddrs: []net.Addr{ip4Net, ip6Net},
	}
}

func configureAndroidDNSResolver() {
	net.DefaultResolver = &net.Resolver{
		PreferGo: true,
		Dial: func(ctx context.Context, network, _ string) (net.Conn, error) {
			servers := currentAndroidDNSServers()
			dialer := &net.Dialer{Timeout: 3 * time.Second}
			var lastErr error
			for _, server := range servers {
				addr := net.JoinHostPort(server, "53")
				conn, err := dialer.DialContext(ctx, network, addr)
				if err == nil {
					return conn, nil
				}
				lastErr = err
			}
			if lastErr != nil {
				return nil, lastErr
			}
			return dialer.DialContext(ctx, network, "1.1.1.1:53")
		},
	}
}

func currentAndroidDNSServers() []string {
	var servers []string
	if bridge := getHostBridge(); bridge != nil {
		raw := strings.TrimSpace(bridge.GetDNSServers())
		for _, part := range strings.Split(raw, ",") {
			ip := strings.TrimSpace(part)
			if ip != "" && net.ParseIP(ip) != nil {
				servers = append(servers, ip)
			}
		}
	}
	if len(servers) == 0 {
		servers = []string{"223.5.5.5", "1.1.1.1", "8.8.8.8"}
	}
	return servers
}
