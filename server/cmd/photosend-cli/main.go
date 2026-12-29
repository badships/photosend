package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/netip"
	"os"
	"os/signal"
	"path/filepath"
	"strings"
	"syscall"
	"time"

	"github.com/badships/photosend/server/internal/core"
	"github.com/badships/photosend/server/internal/protocol"
	"github.com/badships/photosend/server/internal/sink"
	"github.com/badships/photosend/server/internal/staging"
	"github.com/badships/photosend/server/internal/store"
)

const (
	defaultDataDir         = "./photosend-data"
	defaultReceiverName    = "PhotoSend Receiver"
	defaultFallbackLANHost = "127.0.0.1"
	shutdownTimeout        = 10 * time.Second
)

var rfc1918Prefixes = []netip.Prefix{
	netip.MustParsePrefix("10.0.0.0/8"),
	netip.MustParsePrefix("172.16.0.0/12"),
	netip.MustParsePrefix("192.168.0.0/16"),
}

type config struct {
	listenAddr       string
	dataDir          string
	destDir          string
	receiverName     string
	deviceSubdirs    bool
	lanHost          string
	tailscaleHost    string
	printPairingJSON bool
}

func main() {
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()

	if err := run(ctx, os.Args[1:], os.Stdout, os.Stderr); err != nil {
		fmt.Fprintf(os.Stderr, "photosend-cli: %v\n", err)
		os.Exit(1)
	}
}

func run(ctx context.Context, args []string, stdout, stderr io.Writer) error {
	if ctx == nil {
		ctx = context.Background()
	}
	if stdout == nil {
		stdout = io.Discard
	}
	if stderr == nil {
		stderr = io.Discard
	}

	cfg, helpRequested, err := parseConfig(args, stderr)
	if err != nil {
		return err
	}
	if helpRequested {
		return nil
	}

	dbPath := filepath.Join(cfg.dataDir, "photosend.db")
	st, err := store.Open(dbPath)
	if err != nil {
		return fmt.Errorf("open store: %w", err)
	}
	storeClosed := false
	closeStore := func() error {
		if storeClosed {
			return nil
		}
		storeClosed = true
		return st.Close()
	}
	defer func() {
		_ = closeStore()
	}()

	stagingDir := filepath.Join(cfg.dataDir, "staging")
	stMgr, err := staging.NewManager(staging.Options{Dir: stagingDir})
	if err != nil {
		return fmt.Errorf("init staging manager: %w", err)
	}

	destSink, err := sink.NewLocalFolderSink(cfg.destDir, cfg.deviceSubdirs)
	if err != nil {
		return fmt.Errorf("init local folder sink: %w", err)
	}

	engine, err := core.NewEngine(core.Config{
		ReceiverName: cfg.receiverName,
		Store:        st,
		Staging:      stMgr,
		Destination:  destSink,
	})
	if err != nil {
		return fmt.Errorf("init engine: %w", err)
	}

	ln, err := net.Listen("tcp", cfg.listenAddr)
	if err != nil {
		return fmt.Errorf("listen on %q: %w", cfg.listenAddr, err)
	}

	tcpAddr, ok := ln.Addr().(*net.TCPAddr)
	if !ok {
		_ = ln.Close()
		return fmt.Errorf("unexpected listener address type %T", ln.Addr())
	}
	actualPort := tcpAddr.Port

	payload, err := engine.PairingPayload(cfg.lanHost, cfg.tailscaleHost, actualPort)
	if err != nil {
		_ = ln.Close()
		return fmt.Errorf("build pairing payload: %w", err)
	}
	encodedPayload, err := protocol.EncodePairingPayload(payload)
	if err != nil {
		_ = ln.Close()
		return fmt.Errorf("encode pairing payload: %w", err)
	}

	cleanupCtx, cancelCleanup := context.WithCancel(ctx)
	defer cancelCleanup()
	stMgr.StartCleanupLoop(cleanupCtx, staging.DefaultCleanupInterval, staging.DefaultOrphanMaxAge)

	serveErrCh := make(chan error, 1)
	go func() {
		serveErrCh <- engine.Serve(ln)
	}()

	listenURL := fmt.Sprintf("http://%s", ln.Addr().String())
	var writeErr error
	if cfg.printPairingJSON {
		_, _ = fmt.Fprintf(stderr, "PhotoSend receiver listening on %s\n", listenURL)
		_, writeErr = fmt.Fprintf(stdout, "%s\n", encodedPayload)
	} else {
		_, writeErr = fmt.Fprintf(stdout, "PhotoSend receiver listening on %s\nPairing JSON:\n%s\n", listenURL, encodedPayload)
	}
	if writeErr != nil {
		cancelCleanup()
		shutdownCtx, cancel := context.WithTimeout(context.Background(), shutdownTimeout)
		shutdownErr := engine.Shutdown(shutdownCtx)
		cancel()
		serveErr := <-serveErrCh
		if errors.Is(serveErr, http.ErrServerClosed) {
			serveErr = nil
		}
		return errors.Join(fmt.Errorf("write output: %w", writeErr), shutdownErr, serveErr, closeStore())
	}

	var serveErr error
	var shutdownErr error
	select {
	case serveErr = <-serveErrCh:
		cancelCleanup()
		if errors.Is(serveErr, http.ErrServerClosed) {
			serveErr = nil
		}
	case <-ctx.Done():
		cancelCleanup()
		_, _ = fmt.Fprintln(stderr, "Shutting down PhotoSend receiver...")
		shutdownCtx, cancel := context.WithTimeout(context.Background(), shutdownTimeout)
		shutdownErr = engine.Shutdown(shutdownCtx)
		cancel()
		serveErr = <-serveErrCh
		if errors.Is(serveErr, http.ErrServerClosed) {
			serveErr = nil
		}
	}

	return errors.Join(shutdownErr, serveErr, closeStore())
}

func parseConfig(args []string, stderr io.Writer) (config, bool, error) {
	fs := flag.NewFlagSet("photosend-cli", flag.ContinueOnError)
	fs.SetOutput(stderr)

	var cfg config
	fs.StringVar(&cfg.listenAddr, "listen", core.DefaultListenAddr, "HTTP/1.1 listen address")
	fs.StringVar(&cfg.dataDir, "data-dir", defaultDataDir, "directory storing photosend.db and staging/")
	fs.StringVar(&cfg.destDir, "dest-dir", "", "destination directory for local folder sink (defaults to <data-dir>/photos)")
	fs.StringVar(&cfg.receiverName, "name", defaultReceiverName, "display name shown to paired senders")
	fs.BoolVar(&cfg.deviceSubdirs, "device-subdirs", false, "organize imported files under <device>/YYYY/MM/")
	fs.StringVar(&cfg.lanHost, "lan-host", "", "LAN IPv4 address for pairing JSON (auto-detects first RFC1918 IPv4, falls back to 127.0.0.1)")
	fs.StringVar(&cfg.tailscaleHost, "tailscale-host", "", "optional Tailscale IPv4 or *.ts.net host for pairing JSON")
	fs.BoolVar(&cfg.printPairingJSON, "print-pairing-json", false, "print only a single-line v1 pairing JSON to stdout and write logs to stderr")

	if err := fs.Parse(args); err != nil {
		if errors.Is(err, flag.ErrHelp) {
			return config{}, true, nil
		}
		return config{}, false, err
	}
	if fs.NArg() > 0 {
		return config{}, false, fmt.Errorf("unexpected positional arguments: %s", strings.Join(fs.Args(), " "))
	}

	cfg.listenAddr = strings.TrimSpace(cfg.listenAddr)
	if cfg.listenAddr == "" {
		cfg.listenAddr = core.DefaultListenAddr
	}

	cfg.dataDir = strings.TrimSpace(cfg.dataDir)
	if cfg.dataDir == "" {
		return config{}, false, errors.New("--data-dir must not be empty")
	}

	cfg.destDir = strings.TrimSpace(cfg.destDir)
	if cfg.destDir == "" {
		cfg.destDir = filepath.Join(cfg.dataDir, "photos")
	}

	cfg.receiverName = strings.TrimSpace(cfg.receiverName)
	if cfg.receiverName == "" {
		return config{}, false, errors.New("--name must not be empty")
	}

	cfg.lanHost = strings.TrimSpace(cfg.lanHost)
	if cfg.lanHost == "" {
		cfg.lanHost = detectLANHost()
	} else if err := protocol.ValidateAllowedPlaintextHost(cfg.lanHost); err != nil {
		return config{}, false, fmt.Errorf("invalid --lan-host: %w", err)
	}

	cfg.tailscaleHost = strings.TrimSpace(cfg.tailscaleHost)
	if cfg.tailscaleHost != "" {
		if err := protocol.ValidateAllowedPlaintextHost(cfg.tailscaleHost); err != nil {
			return config{}, false, fmt.Errorf("invalid --tailscale-host: %w", err)
		}
	}

	return cfg, false, nil
}

func detectLANHost() string {
	ifaces, err := net.Interfaces()
	if err != nil {
		return defaultFallbackLANHost
	}
	var candidateAddrs []net.Addr
	for _, iface := range ifaces {
		if iface.Flags&net.FlagUp == 0 || iface.Flags&net.FlagLoopback != 0 {
			continue
		}
		addrs, err := iface.Addrs()
		if err != nil {
			continue
		}
		candidateAddrs = append(candidateAddrs, addrs...)
	}
	return pickRFC1918IPv4(candidateAddrs)
}

func pickRFC1918IPv4(addrs []net.Addr) string {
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
		for _, prefix := range rfc1918Prefixes {
			if prefix.Contains(addr) {
				return addr.String()
			}
		}
	}
	return defaultFallbackLANHost
}
