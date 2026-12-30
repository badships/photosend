package main

import (
	"context"
	"encoding/json"
	"net"
	"net/netip"
	"os"
	"os/exec"
	"strings"
	"time"

	"github.com/badships/photosend/server/internal/protocol"
)

const (
	tailscaleCLITimeout = 800 * time.Millisecond
)

// rfc1918Priority lists private IPv4 ranges in strict preference order:
// 192.168.0.0/16 > 10.0.0.0/8 > 172.16.0.0/12.
var rfc1918Priority = []netip.Prefix{
	netip.MustParsePrefix("192.168.0.0/16"),
	netip.MustParsePrefix("10.0.0.0/8"),
	netip.MustParsePrefix("172.16.0.0/12"),
}

// tailscaleCGNATPrefix matches Tailscale IPv4 addresses (100.64.0.0/10).
var tailscaleCGNATPrefix = netip.MustParsePrefix("100.64.0.0/10")

var tailscaleFallbackPaths = []string{
	"/Applications/Tailscale.app/Contents/MacOS/Tailscale",
	"/usr/local/bin/tailscale",
	"/opt/homebrew/bin/tailscale",
}

type tailscaleStatusJSON struct {
	BackendState string `json:"BackendState"`
	Self         struct {
		DNSName string `json:"DNSName"`
	} `json:"Self"`
}

func listUpInterfaceAddrs() []net.Addr {
	ifaces, err := net.Interfaces()
	if err != nil {
		return nil
	}
	var addrs []net.Addr
	for _, iface := range ifaces {
		if iface.Flags&net.FlagUp == 0 || iface.Flags&net.FlagLoopback != 0 {
			continue
		}
		ifAddrs, err := iface.Addrs()
		if err != nil {
			continue
		}
		addrs = append(addrs, ifAddrs...)
	}
	return addrs
}

func detectLANHost() string {
	return pickLANIPv4(listUpInterfaceAddrs())
}

// pickLANIPv4 selects the highest-priority private IPv4 address from addrs:
// 192.168.0.0/16 > 10.0.0.0/8 > 172.16.0.0/12 > 127.0.0.1.
func pickLANIPv4(addrs []net.Addr) string {
	bestTier := len(rfc1918Priority)
	bestAddr := ""

	for _, raw := range addrs {
		addr, ok := extractIPv4Addr(raw)
		if !ok {
			continue
		}
		for tier, prefix := range rfc1918Priority {
			if prefix.Contains(addr) {
				if tier < bestTier {
					bestTier = tier
					bestAddr = addr.String()
				}
				break
			}
		}
	}

	if bestAddr != "" {
		return bestAddr
	}
	return defaultFallbackLANHost
}

// pickTailscaleIPv4 returns the first IPv4 address in 100.64.0.0/10 from addrs,
// or an empty string when none is present.
func pickTailscaleIPv4(addrs []net.Addr) string {
	for _, raw := range addrs {
		addr, ok := extractIPv4Addr(raw)
		if !ok {
			continue
		}
		if tailscaleCGNATPrefix.Contains(addr) {
			return addr.String()
		}
	}
	return ""
}

func extractIPv4Addr(raw net.Addr) (netip.Addr, bool) {
	var ip net.IP
	switch v := raw.(type) {
	case *net.IPNet:
		ip = v.IP
	case *net.IPAddr:
		ip = v.IP
	default:
		return netip.Addr{}, false
	}
	ip4 := ip.To4()
	if ip4 == nil {
		return netip.Addr{}, false
	}
	return netip.AddrFromSlice(ip4)
}

// parseTailscaleDNSName extracts and normalizes Self.DNSName from the output
// of `tailscale status --json`. It returns a non-empty value only when
// BackendState == "Running" and the normalized name is a valid *.ts.net host.
func parseTailscaleDNSName(raw []byte) string {
	if len(raw) == 0 {
		return ""
	}
	var st tailscaleStatusJSON
	if err := json.Unmarshal(raw, &st); err != nil {
		return ""
	}
	if st.BackendState != "Running" {
		return ""
	}
	name := strings.TrimSpace(st.Self.DNSName)
	name = strings.TrimSuffix(name, ".")
	name = strings.ToLower(name)
	if name == "" || !strings.HasSuffix(name, ".ts.net") {
		return ""
	}
	if err := protocol.ValidateAllowedPlaintextHost(name); err != nil {
		return ""
	}
	return name
}

func findTailscaleCLI() string {
	if p, err := exec.LookPath("tailscale"); err == nil && p != "" {
		return p
	}
	for _, candidate := range tailscaleFallbackPaths {
		info, err := os.Stat(candidate)
		if err != nil || info.IsDir() {
			continue
		}
		if info.Mode()&0o111 != 0 {
			return candidate
		}
	}
	return ""
}

func runTailscaleStatus(ctx context.Context, cliPath string) ([]byte, error) {
	return exec.CommandContext(ctx, cliPath, "status", "--json").Output()
}

// detectTailscaleHost attempts to resolve the local MagicDNS name via the
// Tailscale CLI (with a strict <= 800ms timeout) and silently falls back to
// scanning up, non-loopback interfaces for a 100.64.0.0/10 IPv4 address.
func detectTailscaleHost(ctx context.Context) string {
	return detectTailscaleHostWith(ctx, listUpInterfaceAddrs, findTailscaleCLI, runTailscaleStatus)
}

func detectTailscaleHostWith(
	ctx context.Context,
	addrsFn func() []net.Addr,
	findCLIFn func() string,
	runCLIFn func(context.Context, string) ([]byte, error),
) string {
	if findCLIFn != nil && runCLIFn != nil {
		if cliPath := strings.TrimSpace(findCLIFn()); cliPath != "" {
			baseCtx := ctx
			if baseCtx == nil {
				baseCtx = context.Background()
			}
			cliCtx, cancel := context.WithTimeout(baseCtx, tailscaleCLITimeout)
			raw, err := runCLIFn(cliCtx, cliPath)
			cancel()
			if err == nil {
				if dns := parseTailscaleDNSName(raw); dns != "" {
					return dns
				}
			}
		}
	}
	if addrsFn != nil {
		return pickTailscaleIPv4(addrsFn())
	}
	return ""
}
