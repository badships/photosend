package main

import (
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"net"
	"net/netip"
	"os"
	"path/filepath"
	"runtime"
	"strings"

	"github.com/badships/photosend/server/internal/core"
	"github.com/badships/photosend/server/internal/protocol"
)

const (
	defaultReceiverName    = "PhotoSend Mac"
	defaultFallbackLANHost = "127.0.0.1"
	configFileName         = "config.json"

	envDataDir = "PHOTOSEND_DATA_DIR"
	envListen  = "PHOTOSEND_LISTEN"
	envName    = "PHOTOSEND_NAME"
)

// userHomeDir allows unit tests to cover home resolution success and fallback.
var userHomeDir = os.UserHomeDir

// rfc1918Priority lists private IPv4 ranges in strict preference order:
// 192.168.0.0/16 > 10.0.0.0/8 > 172.16.0.0/12.
var rfc1918Priority = []netip.Prefix{
	netip.MustParsePrefix("192.168.0.0/16"),
	netip.MustParsePrefix("10.0.0.0/8"),
	netip.MustParsePrefix("172.16.0.0/12"),
}

// launchOptions holds process-level startup parameters resolved from
// CLI flags > environment variables > built-in defaults.
type launchOptions struct {
	DataDir      string
	ListenAddr   string
	ReceiverName string
}

// persistedConfig stores user-configurable receiver settings inside
// <data-dir>/config.json and is written atomically.
type persistedConfig struct {
	Destination     protocol.DestinationKind `json:"destination"`
	LocalFolderPath string                   `json:"local_folder_path,omitempty"`
	DeviceSubdirs   bool                     `json:"device_subdirs"`
	LANHost         string                   `json:"lan_host,omitempty"`
	TailscaleHost   string                   `json:"tailscale_host,omitempty"`
}

func defaultDataDir() string {
	home, err := userHomeDir()
	if err == nil && home != "" {
		if runtime.GOOS == "darwin" {
			return filepath.Join(home, "Library", "Application Support", "PhotoSend")
		}
		if cfgDir, cfgErr := os.UserConfigDir(); cfgErr == nil && cfgDir != "" {
			return filepath.Join(cfgDir, "PhotoSend")
		}
		return filepath.Join(home, ".photosend")
	}
	return filepath.Join(".", "photosend-data")
}

func defaultLocalFolderPath(dataDir string) string {
	home, err := userHomeDir()
	if err == nil {
		home = strings.TrimSpace(home)
		if home != "" {
			return filepath.Join(home, "Pictures", "PhotoSend")
		}
	}
	return filepath.Join(dataDir, "photos")
}

func defaultPersistedConfig(dataDir string) persistedConfig {
	return persistedConfig{
		Destination:     protocol.DestinationApplePhotos,
		LocalFolderPath: defaultLocalFolderPath(dataDir),
	}
}

// parseLaunchOptions resolves startup options with strict precedence:
// CLI flags > environment variables > built-in defaults.
func parseLaunchOptions(args []string, getenv func(string) string, stderr io.Writer) (launchOptions, bool, error) {
	if getenv == nil {
		getenv = os.Getenv
	}
	if stderr == nil {
		stderr = io.Discard
	}

	defDataDir := strings.TrimSpace(getenv(envDataDir))
	if defDataDir == "" {
		defDataDir = defaultDataDir()
	}
	defListen := strings.TrimSpace(getenv(envListen))
	if defListen == "" {
		defListen = core.DefaultListenAddr
	}
	defName := strings.TrimSpace(getenv(envName))
	if defName == "" {
		defName = defaultReceiverName
	}

	fs := flag.NewFlagSet("photosend-mac", flag.ContinueOnError)
	fs.SetOutput(stderr)

	var opts launchOptions
	fs.StringVar(&opts.DataDir, "data-dir", defDataDir, "directory storing config.json, photosend.db, and staging/")
	fs.StringVar(&opts.ListenAddr, "listen", defListen, "HTTP/1.1 listen address")
	fs.StringVar(&opts.ReceiverName, "name", defName, "display name shown to paired senders")

	if err := fs.Parse(args); err != nil {
		if errors.Is(err, flag.ErrHelp) {
			return launchOptions{}, true, nil
		}
		return launchOptions{}, false, err
	}
	if fs.NArg() > 0 {
		return launchOptions{}, false, fmt.Errorf("unexpected positional arguments: %s", strings.Join(fs.Args(), " "))
	}

	opts.DataDir = strings.TrimSpace(opts.DataDir)
	if opts.DataDir == "" {
		return launchOptions{}, false, errors.New("--data-dir must not be empty")
	}
	opts.ListenAddr = strings.TrimSpace(opts.ListenAddr)
	if opts.ListenAddr == "" {
		opts.ListenAddr = core.DefaultListenAddr
	}
	opts.ReceiverName = strings.TrimSpace(opts.ReceiverName)
	if opts.ReceiverName == "" {
		return launchOptions{}, false, errors.New("--name must not be empty")
	}

	return opts, false, nil
}

func configFilePath(dataDir string) string {
	return filepath.Join(dataDir, configFileName)
}

func loadPersistedConfig(dataDir string) (persistedConfig, error) {
	def := defaultPersistedConfig(dataDir)
	path := configFilePath(dataDir)

	data, err := os.ReadFile(path)
	if errors.Is(err, os.ErrNotExist) {
		return def, nil
	}
	if err != nil {
		return persistedConfig{}, fmt.Errorf("read config %q: %w", path, err)
	}

	cfg := def
	if err := json.Unmarshal(data, &cfg); err != nil {
		return persistedConfig{}, fmt.Errorf("decode config %q: %w", path, err)
	}
	if cfg.Destination == "" {
		cfg.Destination = protocol.DestinationApplePhotos
	}
	if !cfg.Destination.Valid() {
		return persistedConfig{}, fmt.Errorf("invalid destination %q in config %q", cfg.Destination, path)
	}
	cfg.LocalFolderPath = strings.TrimSpace(cfg.LocalFolderPath)
	if cfg.LocalFolderPath == "" {
		cfg.LocalFolderPath = defaultLocalFolderPath(dataDir)
	}
	cfg.LANHost = strings.TrimSpace(cfg.LANHost)
	if cfg.LANHost != "" {
		if err := protocol.ValidateAllowedPlaintextHost(cfg.LANHost); err != nil {
			return persistedConfig{}, fmt.Errorf("invalid lan_host in config: %w", err)
		}
	}
	cfg.TailscaleHost = strings.TrimSpace(cfg.TailscaleHost)
	if cfg.TailscaleHost != "" {
		if err := protocol.ValidateAllowedPlaintextHost(cfg.TailscaleHost); err != nil {
			return persistedConfig{}, fmt.Errorf("invalid tailscale_host in config: %w", err)
		}
	}
	return cfg, nil
}

func savePersistedConfig(dataDir string, cfg persistedConfig) error {
	if !cfg.Destination.Valid() {
		return fmt.Errorf("invalid destination %q", cfg.Destination)
	}
	cfg.LocalFolderPath = strings.TrimSpace(cfg.LocalFolderPath)
	cfg.LANHost = strings.TrimSpace(cfg.LANHost)
	if cfg.LANHost != "" {
		if err := protocol.ValidateAllowedPlaintextHost(cfg.LANHost); err != nil {
			return fmt.Errorf("invalid lan_host: %w", err)
		}
	}
	cfg.TailscaleHost = strings.TrimSpace(cfg.TailscaleHost)
	if cfg.TailscaleHost != "" {
		if err := protocol.ValidateAllowedPlaintextHost(cfg.TailscaleHost); err != nil {
			return fmt.Errorf("invalid tailscale_host: %w", err)
		}
	}

	if err := os.MkdirAll(dataDir, 0o700); err != nil {
		return fmt.Errorf("create data directory %q: %w", dataDir, err)
	}

	payload, err := json.MarshalIndent(cfg, "", "  ")
	if err != nil {
		return fmt.Errorf("encode config: %w", err)
	}
	payload = append(payload, '\n')

	target := configFilePath(dataDir)
	tmp, err := os.CreateTemp(dataDir, configFileName+".tmp-*")
	if err != nil {
		return fmt.Errorf("create temp config: %w", err)
	}
	tmpPath := tmp.Name()
	cleanup := true
	defer func() {
		if cleanup {
			_ = os.Remove(tmpPath)
		}
	}()

	if _, err := tmp.Write(payload); err != nil {
		_ = tmp.Close()
		return fmt.Errorf("write temp config: %w", err)
	}
	if err := tmp.Sync(); err != nil {
		_ = tmp.Close()
		return fmt.Errorf("sync temp config: %w", err)
	}
	if err := tmp.Close(); err != nil {
		return fmt.Errorf("close temp config: %w", err)
	}
	if err := os.Chmod(tmpPath, 0o600); err != nil {
		return fmt.Errorf("chmod temp config: %w", err)
	}
	if err := os.Rename(tmpPath, target); err != nil {
		return fmt.Errorf("rename config into place: %w", err)
	}
	cleanup = false
	return nil
}

func detectLANHost() string {
	ifaces, err := net.Interfaces()
	if err != nil {
		return defaultFallbackLANHost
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
	return pickLANIPv4(addrs)
}

// pickLANIPv4 selects the highest-priority private IPv4 address from addrs:
// 192.168.0.0/16 > 10.0.0.0/8 > 172.16.0.0/12 > 127.0.0.1.
func pickLANIPv4(addrs []net.Addr) string {
	bestTier := len(rfc1918Priority)
	bestAddr := ""

	for _, raw := range addrs {
		var ip net.IP
		switch v := raw.(type) {
		case *net.IPNet:
			ip = v.IP
		case *net.IPAddr:
			ip = v.IP
		default:
			continue
		}
		ip4 := ip.To4()
		if ip4 == nil {
			continue
		}
		addr, ok := netip.AddrFromSlice(ip4)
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
