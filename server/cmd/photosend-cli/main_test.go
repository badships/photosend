package main

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/badships/photosend/server/internal/protocol"
)

type notifyWriter struct {
	mu       sync.Mutex
	buf      bytes.Buffer
	ch       chan struct{}
	notified bool
}

func newNotifyWriter() *notifyWriter {
	return &notifyWriter{ch: make(chan struct{})}
}

func (w *notifyWriter) Write(p []byte) (int, error) {
	w.mu.Lock()
	defer w.mu.Unlock()
	n, err := w.buf.Write(p)
	if !w.notified && bytes.Contains(w.buf.Bytes(), []byte("\n")) {
		w.notified = true
		close(w.ch)
	}
	return n, err
}

func (w *notifyWriter) String() string {
	w.mu.Lock()
	defer w.mu.Unlock()
	return w.buf.String()
}

func TestRunPrintPairingJSONAndEndpoints(t *testing.T) {
	dataDir := t.TempDir()
	stdout := newNotifyWriter()
	var stderr bytes.Buffer

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	errCh := make(chan error, 1)
	go func() {
		errCh <- run(ctx, []string{
			"--listen", "127.0.0.1:0",
			"--data-dir", dataDir,
			"--name", "Studio Receiver",
			"--lan-host", "192.168.1.20",
			"--tailscale-host", "100.64.0.10",
			"--print-pairing-json",
		}, stdout, &stderr)
	}()

	select {
	case <-stdout.ch:
	case err := <-errCh:
		t.Fatalf("run exited before printing pairing JSON: %v (stderr=%s)", err, stderr.String())
	case <-time.After(5 * time.Second):
		cancel()
		t.Fatalf("timed out waiting for pairing JSON output (stderr=%s)", stderr.String())
	}

	rawStdout := stdout.String()
	trimmed := strings.TrimSuffix(rawStdout, "\n")
	if strings.Contains(trimmed, "\n") {
		t.Fatalf("expected single-line pairing JSON on stdout, got %q", rawStdout)
	}

	payload, err := protocol.DecodePairingPayload([]byte(trimmed))
	if err != nil {
		t.Fatalf("DecodePairingPayload(%q) failed: %v", trimmed, err)
	}
	if payload.V != protocol.PairingPayloadVersion {
		t.Fatalf("got payload.V=%d, want %d", payload.V, protocol.PairingPayloadVersion)
	}
	if payload.Name != "Studio Receiver" {
		t.Fatalf("got payload.Name=%q, want %q", payload.Name, "Studio Receiver")
	}
	if payload.LANHost != "192.168.1.20" {
		t.Fatalf("got payload.LANHost=%q, want %q", payload.LANHost, "192.168.1.20")
	}
	if payload.TailscaleHost != "100.64.0.10" {
		t.Fatalf("got payload.TailscaleHost=%q, want %q", payload.TailscaleHost, "100.64.0.10")
	}
	if payload.Port <= 0 || payload.Port > 65535 {
		t.Fatalf("got invalid ephemeral port %d", payload.Port)
	}
	if payload.PairingToken == "" {
		t.Fatal("expected non-empty pairing_token")
	}

	baseURL := fmt.Sprintf("http://127.0.0.1:%d", payload.Port)
	client := &http.Client{Timeout: 5 * time.Second}

	healthResp, err := client.Get(baseURL + "/api/v1/health")
	if err != nil {
		t.Fatalf("GET /api/v1/health failed: %v", err)
	}
	defer healthResp.Body.Close()
	if healthResp.StatusCode != http.StatusOK {
		t.Fatalf("GET /api/v1/health status=%d, want 200", healthResp.StatusCode)
	}
	var health protocol.HealthResponse
	if err := json.NewDecoder(healthResp.Body).Decode(&health); err != nil {
		t.Fatalf("decode health response: %v", err)
	}
	if health.Status != "ok" || health.Version != protocol.ProtocolVersion || health.ReceiverName != "Studio Receiver" {
		t.Fatalf("unexpected health response: %+v", health)
	}

	pairBody, err := json.Marshal(protocol.PairRequest{
		PairingToken: payload.PairingToken,
		DeviceID:     "device-001",
		DeviceName:   "Test Phone",
	})
	if err != nil {
		t.Fatalf("marshal pair request: %v", err)
	}
	pairResp, err := client.Post(baseURL+"/api/v1/pair", "application/json", bytes.NewReader(pairBody))
	if err != nil {
		t.Fatalf("POST /api/v1/pair failed: %v", err)
	}
	defer pairResp.Body.Close()
	if pairResp.StatusCode != http.StatusOK {
		t.Fatalf("POST /api/v1/pair status=%d, want 200", pairResp.StatusCode)
	}
	var paired protocol.PairResponse
	if err := json.NewDecoder(pairResp.Body).Decode(&paired); err != nil {
		t.Fatalf("decode pair response: %v", err)
	}
	if paired.DeviceID != "device-001" || paired.DeviceToken == "" || paired.ReceiverName != "Studio Receiver" {
		t.Fatalf("unexpected pair response: %+v", paired)
	}

	// Verify expected data layout was created under dataDir.
	for _, p := range []string{
		filepath.Join(dataDir, "photosend.db"),
		filepath.Join(dataDir, "staging"),
		filepath.Join(dataDir, "photos"),
	} {
		if _, err := os.Stat(p); err != nil {
			t.Fatalf("expected %s to exist: %v", p, err)
		}
	}

	cancel()
	select {
	case err := <-errCh:
		if err != nil {
			t.Fatalf("expected graceful shutdown with nil error, got %v", err)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("timed out waiting for graceful shutdown")
	}

	if !strings.Contains(stderr.String(), fmt.Sprintf("127.0.0.1:%d", payload.Port)) {
		t.Fatalf("expected stderr to contain listening address, got %q", stderr.String())
	}
}

func TestRunDefaultOutputAndFlags(t *testing.T) {
	dataDir := t.TempDir()
	destDir := filepath.Join(t.TempDir(), "custom-photos")
	stdout := newNotifyWriter()
	var stderr bytes.Buffer

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	errCh := make(chan error, 1)
	go func() {
		errCh <- run(ctx, []string{
			"--listen", "127.0.0.1:0",
			"--data-dir", dataDir,
			"--dest-dir", destDir,
			"--device-subdirs",
		}, stdout, &stderr)
	}()

	deadline := time.After(5 * time.Second)
	var out string
	for {
		out = stdout.String()
		if strings.Contains(out, "Pairing JSON:\n") && strings.HasSuffix(out, "\n") && strings.Count(out, "\n") >= 3 {
			break
		}
		select {
		case err := <-errCh:
			t.Fatalf("run exited early: %v (stderr=%s)", err, stderr.String())
		case <-deadline:
			cancel()
			t.Fatalf("timed out waiting for full output, got %q", out)
		default:
			time.Sleep(10 * time.Millisecond)
		}
	}

	lines := strings.Split(strings.TrimSuffix(out, "\n"), "\n")
	if len(lines) != 3 {
		t.Fatalf("expected 3 output lines, got %d: %q", len(lines), out)
	}
	if !strings.Contains(lines[0], "http://127.0.0.1:") {
		t.Fatalf("expected listening URL on line 1, got %q", lines[0])
	}
	payload, err := protocol.DecodePairingPayload([]byte(lines[2]))
	if err != nil {
		t.Fatalf("DecodePairingPayload(%q) failed: %v", lines[2], err)
	}
	if payload.Name != "PhotoSend Receiver" {
		t.Fatalf("expected default name %q, got %q", "PhotoSend Receiver", payload.Name)
	}
	if _, err := os.Stat(destDir); err != nil {
		t.Fatalf("expected custom destDir %s to exist: %v", destDir, err)
	}

	cancel()
	select {
	case err := <-errCh:
		if err != nil {
			t.Fatalf("expected nil error on shutdown, got %v", err)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("timed out waiting for shutdown")
	}
}

func TestRunValidationErrors(t *testing.T) {
	cases := []struct {
		name string
		args []string
	}{
		{
			name: "public tailscale host rejected",
			args: []string{"--tailscale-host", "198.51.100.1"},
		},
		{
			name: "non-ts domain rejected",
			args: []string{"--tailscale-host", "photos.example.com"},
		},
		{
			name: "public lan host rejected",
			args: []string{"--lan-host", "198.51.100.1"},
		},
		{
			name: "empty name rejected",
			args: []string{"--name", "   "},
		},
		{
			name: "empty data dir rejected",
			args: []string{"--data-dir", "   "},
		},
		{
			name: "unexpected positional arg rejected",
			args: []string{"extra-arg"},
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			var stdout, stderr bytes.Buffer
			if err := run(context.Background(), tc.args, &stdout, &stderr); err == nil {
				t.Fatalf("expected error for args %v, got nil", tc.args)
			}
		})
	}
}

func TestRunHelpReturnsNil(t *testing.T) {
	var stdout, stderr bytes.Buffer
	if err := run(context.Background(), []string{"--help"}, &stdout, &stderr); err != nil {
		t.Fatalf("expected nil error for --help, got %v", err)
	}
	if !strings.Contains(stderr.String(), "-print-pairing-json") {
		t.Fatalf("expected help text to mention flags, got %q", stderr.String())
	}
}

func TestPickRFC1918IPv4(t *testing.T) {
	cases := []struct {
		name  string
		addrs []net.Addr
		want  string
	}{
		{
			name:  "empty falls back to loopback",
			addrs: nil,
			want:  "127.0.0.1",
		},
		{
			name: "ignores loopback link-local cgnat doc and ipv6",
			addrs: []net.Addr{
				mustIPNet("127.0.0.1/8"),
				mustIPNet("169.254.1.2/16"),
				mustIPNet("100.64.0.10/32"),
				mustIPNet("198.51.100.1/24"),
				mustIPNet("fe80::1/64"),
			},
			want: "127.0.0.1",
		},
		{
			name: "picks first RFC1918 192.168",
			addrs: []net.Addr{
				mustIPNet("127.0.0.1/8"),
				mustIPNet("100.64.0.10/32"),
				mustIPNet("192.168.1.20/24"),
				mustIPNet("10.0.0.5/8"),
			},
			want: "192.168.1.20",
		},
		{
			name: "picks RFC1918 10/8 IPAddr",
			addrs: []net.Addr{
				&net.IPAddr{IP: net.ParseIP("10.0.0.5")},
			},
			want: "10.0.0.5",
		},
		{
			name: "picks RFC1918 172.16/12",
			addrs: []net.Addr{
				mustIPNet("172.16.0.9/12"),
			},
			want: "172.16.0.9",
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			if got := pickRFC1918IPv4(tc.addrs); got != tc.want {
				t.Fatalf("pickRFC1918IPv4() = %q, want %q", got, tc.want)
			}
		})
	}
}

func mustIPNet(cidr string) *net.IPNet {
	ip, ipNet, err := net.ParseCIDR(cidr)
	if err != nil {
		panic(err)
	}
	ipNet.IP = ip
	return ipNet
}
