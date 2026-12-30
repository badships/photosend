package main

import (
	"context"
	"encoding/json"
	"errors"
	"net"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/badships/photosend/server/internal/protocol"
	"github.com/badships/photosend/server/internal/store"
	"github.com/badships/photosend/server/internal/updater"
	"github.com/egoist/mygo/ui"
)

func TestMygoJSONIdentityAndVersionGuard(t *testing.T) {
	raw, err := os.ReadFile("mygo.json")
	if err != nil {
		t.Fatalf("read mygo.json: %v", err)
	}
	var manifest struct {
		Identifier string `json:"identifier"`
		Version    string `json:"version"`
	}
	if err := json.Unmarshal(raw, &manifest); err != nil {
		t.Fatalf("decode mygo.json: %v", err)
	}
	if appBundleIdentifier != "com.badships.photosend" {
		t.Fatalf("appBundleIdentifier=%q, want com.badships.photosend", appBundleIdentifier)
	}
	if appVersion != "0.2.0" {
		t.Fatalf("appVersion=%q, want 0.2.0", appVersion)
	}
	if manifest.Identifier != appBundleIdentifier {
		t.Fatalf("mygo.json identifier=%q != appBundleIdentifier=%q", manifest.Identifier, appBundleIdentifier)
	}
	if manifest.Version != appVersion {
		t.Fatalf("mygo.json version=%q != appVersion=%q", manifest.Version, appVersion)
	}
}

func TestPickTailscaleIPv4(t *testing.T) {
	ipNet := func(cidr string) net.Addr {
		ip, n, err := net.ParseCIDR(cidr)
		if err != nil {
			t.Fatalf("parse cidr %q: %v", cidr, err)
		}
		n.IP = ip
		return n
	}

	cases := []struct {
		name  string
		addrs []net.Addr
		want  string
	}{
		{
			name: "returns first CGNAT address",
			addrs: []net.Addr{
				ipNet("192.168.1.20/24"),
				ipNet("100.64.0.10/32"),
				ipNet("100.127.255.254/32"),
			},
			want: "100.64.0.10",
		},
		{
			name: "ignores non-CGNAT boundaries and IPv6",
			addrs: []net.Addr{
				ipNet("100.63.255.255/32"),
				ipNet("100.128.0.1/32"),
				ipNet("198.51.100.10/24"),
				ipNet("fd7a:115c:a1e0::1/128"),
			},
			want: "",
		},
		{
			name: "accepts IPAddr form",
			addrs: []net.Addr{
				&net.IPAddr{IP: net.ParseIP("100.100.100.100")},
			},
			want: "100.100.100.100",
		},
		{
			name:  "empty slice returns empty",
			addrs: nil,
			want:  "",
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			if got := pickTailscaleIPv4(tc.addrs); got != tc.want {
				t.Fatalf("pickTailscaleIPv4 = %q, want %q", got, tc.want)
			}
		})
	}
}

func TestParseTailscaleDNSName(t *testing.T) {
	cases := []struct {
		name string
		raw  string
		want string
	}{
		{
			name: "running with trailing dot and mixed case",
			raw:  `{"BackendState":"Running","Self":{"DNSName":"  MacBook.Tail-Example.TS.NET.  "}}`,
			want: "macbook.tail-example.ts.net",
		},
		{
			name: "stopped backend rejected",
			raw:  `{"BackendState":"Stopped","Self":{"DNSName":"mac.tail-example.ts.net."}}`,
			want: "",
		},
		{
			name: "needs login backend rejected",
			raw:  `{"BackendState":"NeedsLogin","Self":{"DNSName":"mac.tail-example.ts.net."}}`,
			want: "",
		},
		{
			name: "non ts.net domain rejected",
			raw:  `{"BackendState":"Running","Self":{"DNSName":"mac.example.com."}}`,
			want: "",
		},
		{
			name: "bare ts.net rejected",
			raw:  `{"BackendState":"Running","Self":{"DNSName":"ts.net."}}`,
			want: "",
		},
		{
			name: "ipv4 string in DNSName rejected",
			raw:  `{"BackendState":"Running","Self":{"DNSName":"100.64.0.10"}}`,
			want: "",
		},
		{
			name: "empty DNSName rejected",
			raw:  `{"BackendState":"Running","Self":{"DNSName":"  "}}`,
			want: "",
		},
		{
			name: "malformed JSON rejected",
			raw:  `{not-json`,
			want: "",
		},
		{
			name: "empty payload rejected",
			raw:  ``,
			want: "",
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			if got := parseTailscaleDNSName([]byte(tc.raw)); got != tc.want {
				t.Fatalf("parseTailscaleDNSName = %q, want %q", got, tc.want)
			}
		})
	}
}

func TestDetectTailscaleHostWith(t *testing.T) {
	cgnatAddrs := func() []net.Addr {
		ip, n, _ := net.ParseCIDR("100.64.0.10/32")
		n.IP = ip
		return []net.Addr{n}
	}
	noAddrs := func() []net.Addr { return nil }
	hasCLI := func() string { return "/usr/local/bin/tailscale" }
	noCLI := func() string { return "" }

	t.Run("CLI MagicDNS wins over interface IP and applies <=800ms deadline", func(t *testing.T) {
		var sawDeadline bool
		var remaining time.Duration
		got := detectTailscaleHostWith(
			context.Background(),
			cgnatAddrs,
			hasCLI,
			func(ctx context.Context, cli string) ([]byte, error) {
				if cli != "/usr/local/bin/tailscale" {
					t.Fatalf("unexpected cli=%q", cli)
				}
				deadline, ok := ctx.Deadline()
				sawDeadline = ok
				if ok {
					remaining = time.Until(deadline)
				}
				return []byte(`{"BackendState":"Running","Self":{"DNSName":"Mac.Tail-Example.ts.net."}}`), nil
			},
		)
		if got != "mac.tail-example.ts.net" {
			t.Fatalf("got=%q, want mac.tail-example.ts.net", got)
		}
		if !sawDeadline || remaining <= 0 || remaining > tailscaleCLITimeout {
			t.Fatalf("expected deadline within (0, %v], got ok=%v remaining=%v", tailscaleCLITimeout, sawDeadline, remaining)
		}
	})

	t.Run("CLI failure, timeout, stopped, and invalid JSON fall back to 100.64.0.0/10", func(t *testing.T) {
		cases := []struct {
			name string
			run  func(context.Context, string) ([]byte, error)
		}{
			{
				name: "cli error",
				run:  func(context.Context, string) ([]byte, error) { return nil, errors.New("exit 1") },
			},
			{
				name: "timeout",
				run:  func(context.Context, string) ([]byte, error) { return nil, context.DeadlineExceeded },
			},
			{
				name: "stopped",
				run: func(context.Context, string) ([]byte, error) {
					return []byte(`{"BackendState":"Stopped","Self":{"DNSName":"mac.tail-example.ts.net."}}`), nil
				},
			},
			{
				name: "invalid json",
				run:  func(context.Context, string) ([]byte, error) { return []byte(`broken`), nil },
			},
		}
		for _, tc := range cases {
			t.Run(tc.name, func(t *testing.T) {
				got := detectTailscaleHostWith(context.Background(), cgnatAddrs, hasCLI, tc.run)
				if got != "100.64.0.10" {
					t.Fatalf("got=%q, want 100.64.0.10", got)
				}
			})
		}
	})

	t.Run("missing CLI falls back to interface scan or empty", func(t *testing.T) {
		if got := detectTailscaleHostWith(context.Background(), cgnatAddrs, noCLI, nil); got != "100.64.0.10" {
			t.Fatalf("got=%q, want 100.64.0.10", got)
		}
		if got := detectTailscaleHostWith(context.Background(), noAddrs, noCLI, nil); got != "" {
			t.Fatalf("got=%q, want empty", got)
		}
	})
}

func TestPairingHostDetectionPriorityAndGeneration(t *testing.T) {
	now := time.Unix(1_700_000_000, 0).UTC()

	t.Run("displays detected LAN and Tailscale and hides empty Tailscale row", func(t *testing.T) {
		fb := newFakeBackend()
		fb.detectedLAN = "192.168.1.20"
		fb.detectedTS = ""
		fb.devices = []store.Device{{DeviceID: "d1", DeviceName: "Phone", LastSeenAt: now}}

		m, tt := newPanelTester(t, fb, persistedConfig{Destination: protocol.DestinationApplePhotos}, "", now)
		if err := tt.Click("+ 配对新手机"); err != nil {
			t.Fatalf("click + 配对新手机: %v", err)
		}
		tt.Frame()
		if !tt.HasText("当前局域网地址：192.168.1.20") {
			t.Fatalf("missing LAN address display: %q", tt.Texts())
		}
		if tt.HasText("Tailscale 地址：") {
			t.Fatalf("must hide Tailscale row when empty: %q", tt.Texts())
		}

		// Now Tailscale comes online; reopening pair page refreshes and displays it + embeds in QR payload.
		fb.mu.Lock()
		fb.detectedTS = "mac.tail-example.ts.net"
		fb.mu.Unlock()
		if err := tt.Click("返回"); err != nil {
			t.Fatalf("click 返回: %v", err)
		}
		if err := tt.Click("+ 配对新手机"); err != nil {
			t.Fatalf("re-click + 配对新手机: %v", err)
		}
		tt.Frame()
		if !tt.HasText("Tailscale 地址：mac.tail-example.ts.net") {
			t.Fatalf("missing Tailscale address display: %q", tt.Texts())
		}
		if !strings.Contains(m.pairingJSON.Peek(), `"tailscale_host":"mac.tail-example.ts.net"`) {
			t.Fatalf("QR payload missing auto-detected Tailscale host: %s", m.pairingJSON.Peek())
		}
		if fb.snapshotDetectHostsCalls() < 2 {
			t.Fatalf("expected DetectHosts called on attach and openPairDevice, got %d", fb.snapshotDetectHostsCalls())
		}
	})

	t.Run("manual override takes precedence over detected hosts", func(t *testing.T) {
		fb := newFakeBackend()
		fb.detectedLAN = "192.168.1.20"
		fb.detectedTS = "mac.tail-example.ts.net"
		cfg := persistedConfig{
			Destination:   protocol.DestinationApplePhotos,
			LANHost:       "10.0.0.5",
			TailscaleHost: "100.64.0.10",
		}
		m, tt := newPanelTester(t, fb, cfg, "", now)
		if err := tt.Click("下一步：配对手机"); err != nil {
			t.Fatalf("click 下一步：配对手机: %v", err)
		}
		tt.Frame()
		if !tt.HasText("当前局域网地址：10.0.0.5") || !tt.HasText("Tailscale 地址：100.64.0.10") {
			t.Fatalf("manual override should win in UI: %q", tt.Texts())
		}
		raw := m.pairingJSON.Peek()
		if !strings.Contains(raw, `"lan_host":"10.0.0.5"`) || !strings.Contains(raw, `"tailscale_host":"100.64.0.10"`) {
			t.Fatalf("manual override should win in QR payload: %s", raw)
		}
	})

	t.Run("stale async detect generation does not overwrite newer result", func(t *testing.T) {
		var uiCtx *ui.Context
		fb := newFakeBackend()
		fb.detectedLAN = "192.168.1.20"
		fb.detectedTS = "old.tail-example.ts.net"
		fb.devices = []store.Device{{DeviceID: "d1", DeviceName: "Phone", LastSeenAt: now}}

		m := newPanelModel(fb, persistedConfig{Destination: protocol.DestinationApplePhotos}, "192.168.1.20", "")
		m.runAsync = func(fn func()) { fn() }
		m.nowFn = func() time.Time { return now }
		tt := ui.NewTesterWith(func() {
			uiCtx = ui.Current()
			m.view()
		}, flyoutWidth, flyoutHeight, ui.TesterOptions{Now: now})
		t.Cleanup(func() { tt.Close() })
		tt.Frame()

		var pending []func()
		m.runAsync = func(fn func()) { pending = append(pending, fn) }

		// Queue two async detections. Run the newer one (pending[1]) first returning
		// fresh hosts, then run the older one (pending[0]) returning stale hosts.
		var nextLAN, nextTS string
		fb.mu.Lock()
		fb.detectHostsFn = func(context.Context) (string, string) {
			return nextLAN, nextTS
		}
		fb.mu.Unlock()

		m.detectHostsAsync(uiCtx)
		m.detectHostsAsync(uiCtx)
		if len(pending) != 2 {
			t.Fatalf("expected 2 queued detect calls, got %d", len(pending))
		}
		// Run newer first (fresh), then stale second (must be discarded).
		nextLAN, nextTS = "192.168.1.50", "fresh.tail-example.ts.net"
		pending[1]()
		nextLAN, nextTS = "192.168.1.10", "stale.tail-example.ts.net"
		pending[0]()
		tt.Frame()

		if m.effectiveLANHost.Peek() != "192.168.1.50" || m.effectiveTailscaleHost.Peek() != "fresh.tail-example.ts.net" {
			t.Fatalf("stale detection overwrote newer hosts: lan=%q ts=%q",
				m.effectiveLANHost.Peek(), m.effectiveTailscaleHost.Peek())
		}
	})
}

func TestSettingsAdvancedNetworkOverrideAndReset(t *testing.T) {
	now := time.Unix(1_700_000_000, 0).UTC()
	fb := newFakeBackend()
	fb.detectedLAN = "192.168.1.20"
	fb.detectedTS = "mac.tail-example.ts.net"
	fb.devices = []store.Device{{DeviceID: "d1", DeviceName: "Phone", LastSeenAt: now}}
	cfg := persistedConfig{
		Destination:   protocol.DestinationApplePhotos,
		LANHost:       "10.0.0.9",
		TailscaleHost: "100.64.0.99",
	}

	m, tt := newPanelTester(t, fb, cfg, "", now)

	// Open settings: permanent network section gone, advanced override collapsed at bottom.
	if err := tt.Click("设置"); err != nil {
		t.Fatalf("click 设置: %v", err)
	}
	tt.Frame()
	if tt.HasText("网络与 Tailscale 地址") || tt.HasText("LAN 地址") || tt.HasText("应用地址") || tt.HasText("恢复自动探测") {
		t.Fatalf("advanced network override must be collapsed on entering settings: %q", tt.Texts())
	}

	// Expand and verify independence from pair-page advancedNetExpanded.
	tt.Scroll(ui.Point{X: 190, Y: 320}, 0, 500)
	if err := tt.Click("高级网络覆盖"); err != nil {
		t.Fatalf("click 高级网络覆盖: %v", err)
	}
	tt.Frame()
	if !m.settingsAdvancedNetExpanded.Peek() || m.advancedNetExpanded.Peek() {
		t.Fatalf("settings and pair-page expansion signals must be independent")
	}
	if !tt.HasText("应用地址") || !tt.HasText("恢复自动探测") {
		t.Fatalf("missing override buttons after expansion: %q", tt.Texts())
	}

	// Reset to auto-detect clears overrides, drafts, persists config, triggers async detect & QR rebuild.
	beforeDetect := fb.snapshotDetectHostsCalls()
	if err := tt.Click("恢复自动探测"); err != nil {
		t.Fatalf("click 恢复自动探测: %v", err)
	}
	tt.Frame()
	saved := fb.snapshotSavedConfigs()
	if len(saved) == 0 {
		t.Fatal("expected SaveConfig on reset to auto")
	}
	last := saved[len(saved)-1]
	if last.LANHost != "" || last.TailscaleHost != "" {
		t.Fatalf("expected cleared override hosts, got %+v", last)
	}
	if m.lanHostDraft.Peek() != "" || m.tailscaleHostDraft.Peek() != "" {
		t.Fatalf("expected draft inputs cleared, got lan=%q ts=%q", m.lanHostDraft.Peek(), m.tailscaleHostDraft.Peek())
	}
	if fb.snapshotDetectHostsCalls() <= beforeDetect {
		t.Fatal("expected DetectHosts triggered after reset to auto")
	}
	if m.effectiveLANHost.Peek() != "192.168.1.20" || m.effectiveTailscaleHost.Peek() != "mac.tail-example.ts.net" {
		t.Fatalf("expected QR hosts reverted to auto-detected values, got lan=%q ts=%q",
			m.effectiveLANHost.Peek(), m.effectiveTailscaleHost.Peek())
	}
	if !tt.HasText("已恢复自动探测地址") {
		t.Fatalf("missing reset notice: %q", tt.Texts())
	}

	// Return home and re-open settings: must default to collapsed again.
	if err := tt.Click("返回"); err != nil {
		t.Fatalf("click 返回: %v", err)
	}
	if err := tt.Click("设置"); err != nil {
		t.Fatalf("re-click 设置: %v", err)
	}
	tt.Frame()
	if m.settingsAdvancedNetExpanded.Peek() || tt.HasText("LAN 地址") || tt.HasText("应用地址") || !tt.HasText("高级网络覆盖 ▸") {
		t.Fatalf("settingsAdvancedNetExpanded must reset to collapsed on reopen: %q", tt.Texts())
	}
	tt.Advance(3 * time.Second)
}

func TestPersistedConfigUpdateFieldsBackwardCompat(t *testing.T) {
	t.Run("old config without update fields loads cleanly", func(t *testing.T) {
		dir := t.TempDir()
		if err := os.WriteFile(configFilePath(dir), []byte(`{"destination":"apple_photos"}`), 0o600); err != nil {
			t.Fatalf("write old config: %v", err)
		}
		cfg, err := loadPersistedConfig(dir)
		if err != nil {
			t.Fatalf("load old config: %v", err)
		}
		if cfg.LastUpdateCheckAt != "" || cfg.DismissedUpdateVersion != "" {
			t.Fatalf("expected empty update fields, got %+v", cfg)
		}
	})

	t.Run("invalid last_update_check_at is cleared without blocking startup", func(t *testing.T) {
		dir := t.TempDir()
		raw := `{"destination":"apple_photos","last_update_check_at":"not-a-timestamp","dismissed_update_version":"v0.3.0"}`
		if err := os.WriteFile(configFilePath(dir), []byte(raw), 0o600); err != nil {
			t.Fatalf("write config: %v", err)
		}
		cfg, err := loadPersistedConfig(dir)
		if err != nil {
			t.Fatalf("expected tolerant load, got error: %v", err)
		}
		if cfg.LastUpdateCheckAt != "" {
			t.Fatalf("invalid last_update_check_at should reset to empty, got %q", cfg.LastUpdateCheckAt)
		}
		if cfg.DismissedUpdateVersion != "0.3.0" {
			t.Fatalf("dismissed_update_version=%q, want 0.3.0", cfg.DismissedUpdateVersion)
		}
	})

	t.Run("valid update fields round-trip atomically", func(t *testing.T) {
		dir := t.TempDir()
		want := persistedConfig{
			Destination:            protocol.DestinationApplePhotos,
			LocalFolderPath:        filepath.Join(dir, "Photos"),
			LastUpdateCheckAt:      "2026-12-30T06:00:00Z",
			DismissedUpdateVersion: "v0.3.1",
		}
		if err := savePersistedConfig(dir, want); err != nil {
			t.Fatalf("save config: %v", err)
		}
		got, err := loadPersistedConfig(dir)
		if err != nil {
			t.Fatalf("load config: %v", err)
		}
		if got.LastUpdateCheckAt != "2026-12-30T06:00:00Z" || got.DismissedUpdateVersion != "0.3.1" {
			t.Fatalf("round-trip mismatch: %+v", got)
		}
	})
}

func TestUpdateAutoCheckThrottleAndSilentFailure(t *testing.T) {
	now := time.Date(2026, 12, 30, 12, 0, 0, 0, time.UTC)

	t.Run("skips auto check within 24h", func(t *testing.T) {
		fb := newFakeBackend()
		fb.updateErr = nil
		fb.updateResult = updater.Result{HasUpdate: true, CurrentVersion: appVersion, LatestVersion: "0.3.0"}
		cfg := persistedConfig{
			Destination:       protocol.DestinationApplePhotos,
			LastUpdateCheckAt: now.Add(-23 * time.Hour).Format(time.RFC3339),
		}
		_, _ = newPanelTester(t, fb, cfg, "", now)
		if got := fb.snapshotCheckUpdateCalls(); got != 0 {
			t.Fatalf("expected 0 update checks within 24h, got %d", got)
		}
	})

	t.Run("runs after 24h and persists timestamp without overwriting destination preference", func(t *testing.T) {
		fb := newFakeBackend()
		fb.activeDest = protocol.DestinationLocalFolder // temp fallback active!
		fb.updateErr = nil
		fb.updateResult = updater.Result{
			HasUpdate:      false,
			CurrentVersion: appVersion,
			LatestVersion:  appVersion,
		}
		cfg := persistedConfig{
			Destination:       protocol.DestinationApplePhotos,
			LastUpdateCheckAt: now.Add(-25 * time.Hour).Format(time.RFC3339),
		}
		_, _ = newPanelTester(t, fb, cfg, "", now)
		if got := fb.snapshotCheckUpdateCalls(); got != 1 {
			t.Fatalf("expected 1 update check after 24h, got %d", got)
		}
		saved := fb.snapshotSavedConfigs()
		if len(saved) != 1 {
			t.Fatalf("expected 1 SaveConfig, got %d", len(saved))
		}
		if saved[0].Destination != protocol.DestinationApplePhotos {
			t.Fatalf("auto update check overwrote Destination: %q", saved[0].Destination)
		}
		if saved[0].LastUpdateCheckAt != now.Format(time.RFC3339) {
			t.Fatalf("LastUpdateCheckAt=%q, want %q", saved[0].LastUpdateCheckAt, now.Format(time.RFC3339))
		}
	})

	t.Run("failure is completely silent and throttled within cooldown", func(t *testing.T) {
		var uiCtx *ui.Context
		fb := newFakeBackend()
		fb.updateErr = errors.New("network unreachable")
		fb.devices = []store.Device{{DeviceID: "d1", DeviceName: "Phone", LastSeenAt: now}}

		m := newPanelModel(fb, persistedConfig{Destination: protocol.DestinationApplePhotos}, "192.168.1.20", "")
		m.runAsync = func(fn func()) { fn() }
		m.nowFn = func() time.Time { return now }
		tt := ui.NewTesterWith(func() {
			uiCtx = ui.Current()
			m.view()
		}, flyoutWidth, flyoutHeight, ui.TesterOptions{Now: now})
		t.Cleanup(func() { tt.Close() })
		tt.Frame()

		if tt.HasText("network unreachable") || tt.HasText("检查更新失败") {
			t.Fatalf("auto-check failure must be silent, texts=%q", tt.Texts())
		}
		if len(fb.snapshotSavedConfigs()) != 0 {
			t.Fatalf("failed auto-check must not persist last_update_check_at")
		}
		if got := fb.snapshotCheckUpdateCalls(); got != 1 {
			t.Fatalf("checkUpdateCalls=%d, want 1", got)
		}

		// Re-attempt within cooldown does not storm the endpoint.
		m.nowFn = func() time.Time { return now.Add(2 * time.Minute) }
		m.maybeAutoCheckUpdate(uiCtx)
		tt.Frame()
		if got := fb.snapshotCheckUpdateCalls(); got != 1 {
			t.Fatalf("cooldown must block retry within window, got %d calls", got)
		}

		// After cooldown passes, retry is allowed.
		m.nowFn = func() time.Time { return now.Add(updateRetryCooldown + time.Second) }
		m.maybeAutoCheckUpdate(uiCtx)
		tt.Frame()
		if got := fb.snapshotCheckUpdateCalls(); got != 2 {
			t.Fatalf("expected retry after cooldown, got %d calls", got)
		}
	})
}

func TestUpdateBannerDismissManualCheckAndURLGuard(t *testing.T) {
	now := time.Date(2026, 12, 30, 12, 0, 0, 0, time.UTC)

	t.Run("banner displays update, opens validated URL, and persists dismissal", func(t *testing.T) {
		fb := newFakeBackend()
		fb.updateErr = nil
		fb.updateResult = updater.Result{
			HasUpdate:      true,
			CurrentVersion: appVersion,
			LatestVersion:  "0.3.0",
			ReleaseURL:     "https://github.com/badships/photosend/releases/tag/v0.3.0",
			Summary:        "新增 Tailscale 自动探测与更精简的设置页",
		}
		fb.devices = []store.Device{{DeviceID: "d1", DeviceName: "Phone", LastSeenAt: now}}

		m, tt := newPanelTester(t, fb, persistedConfig{Destination: protocol.DestinationApplePhotos}, "", now)
		if !tt.HasText("发现新版本 v0.3.0") || !tt.HasText("新增 Tailscale 自动探测与更精简的设置页") {
			t.Fatalf("missing update banner card: %q", tt.Texts())
		}

		// Click download opens allowlisted URL.
		if err := tt.Click("前往下载"); err != nil {
			t.Fatalf("click 前往下载: %v", err)
		}
		if urls := fb.snapshotOpenedURLs(); len(urls) != 1 || urls[0] != "https://github.com/badships/photosend/releases/tag/v0.3.0" {
			t.Fatalf("unexpected openedURLs: %v", urls)
		}

		// Tampered non-allowlisted URL is blocked before calling OpenExternalURL.
		m.updateReleaseURL.Set("https://evil.example/photosend")
		if err := tt.Click("前往下载"); err != nil {
			t.Fatalf("click 前往下载 (invalid url): %v", err)
		}
		tt.Frame()
		if urls := fb.snapshotOpenedURLs(); len(urls) != 1 {
			t.Fatalf("invalid URL must not reach OpenExternalURL, got %v", urls)
		}
		if !tt.HasText("下载链接无效，已阻止打开") {
			t.Fatalf("expected invalid URL error banner: %q", tt.Texts())
		}

		// Dismiss persists normalized version and hides banner.
		if err := tt.Click("忽略此版本"); err != nil {
			t.Fatalf("click 忽略此版本: %v", err)
		}
		tt.Frame()
		if tt.HasText("发现新版本 v0.3.0") {
			t.Fatalf("banner must hide after dismiss: %q", tt.Texts())
		}
		saved := fb.snapshotSavedConfigs()
		last := saved[len(saved)-1]
		if last.DismissedUpdateVersion != "0.3.0" {
			t.Fatalf("dismissed_update_version=%q, want 0.3.0", last.DismissedUpdateVersion)
		}
	})

	t.Run("auto check keeps dismissed version hidden while manual check re-surfaces it", func(t *testing.T) {
		fb := newFakeBackend()
		fb.updateErr = nil
		fb.updateResult = updater.Result{
			HasUpdate:      true,
			CurrentVersion: appVersion,
			LatestVersion:  "0.3.0",
			ReleaseURL:     "https://github.com/badships/photosend/releases/tag/v0.3.0",
			Summary:        "修复问题",
		}
		fb.devices = []store.Device{{DeviceID: "d1", DeviceName: "Phone", LastSeenAt: now}}
		cfg := persistedConfig{
			Destination:            protocol.DestinationApplePhotos,
			DismissedUpdateVersion: "0.3.0",
		}

		_, tt := newPanelTester(t, fb, cfg, "", now)
		if tt.HasText("发现新版本 v0.3.0") {
			t.Fatalf("dismissed version must stay hidden on auto check: %q", tt.Texts())
		}

		// Manual check in settings re-surfaces update on both settings and main panel.
		if err := tt.Click("设置"); err != nil {
			t.Fatalf("click 设置: %v", err)
		}
		tt.Frame()
		if !tt.HasText("当前版本：v0.2.0") {
			t.Fatalf("missing current version text in settings: %q", tt.Texts())
		}
		tt.Scroll(ui.Point{X: 190, Y: 320}, 0, 500)
		if err := tt.Click("检查更新"); err != nil {
			t.Fatalf("click 检查更新: %v", err)
		}
		tt.Frame()
		if !tt.HasText("发现新版本 v0.3.0") || !tt.HasText("前往下载") {
			t.Fatalf("manual check should show update card in settings: %q", tt.Texts())
		}
		if err := tt.Click("返回"); err != nil {
			t.Fatalf("click 返回: %v", err)
		}
		tt.Frame()
		if !tt.HasText("发现新版本 v0.3.0") {
			t.Fatalf("manual check should re-surface main panel banner even when previously dismissed: %q", tt.Texts())
		}
	})

	t.Run("manual check shows up-to-date, error feedback, and blocks reentrancy", func(t *testing.T) {
		fb := newFakeBackend()
		fb.devices = []store.Device{{DeviceID: "d1", DeviceName: "Phone", LastSeenAt: now}}
		cfg := persistedConfig{
			Destination:       protocol.DestinationApplePhotos,
			LastUpdateCheckAt: now.Format(time.RFC3339),
		}
		m, tt := newPanelTester(t, fb, cfg, "", now)

		if err := tt.Click("设置"); err != nil {
			t.Fatalf("click 设置: %v", err)
		}
		tt.Frame()
		tt.Scroll(ui.Point{X: 190, Y: 320}, 0, 500)

		// Hold async check to verify disabled / reentrancy guard.
		var pending []func()
		m.runAsync = func(fn func()) { pending = append(pending, fn) }
		fb.mu.Lock()
		fb.updateErr = nil
		fb.updateResult = updater.Result{HasUpdate: false, CurrentVersion: appVersion, LatestVersion: appVersion}
		fb.mu.Unlock()

		if err := tt.Click("检查更新"); err != nil {
			t.Fatalf("click 检查更新: %v", err)
		}
		tt.Frame()
		if !tt.HasText("检查中…") {
			t.Fatalf("expected 检查中… while checking: %q", tt.Texts())
		}
		_ = tt.Click("检查更新")
		m.checkForUpdateManual(nil)
		if len(pending) != 1 {
			t.Fatalf("expected reentrant manual check blocked, pending=%d", len(pending))
		}
		pending[0]()
		pending = nil
		tt.Frame()
		if !tt.HasText("当前已是最新版本") {
			t.Fatalf("expected up-to-date message: %q", tt.Texts())
		}

		// Failure stays in settings update section without raising global errorMsg.
		m.runAsync = func(fn func()) { fn() }
		fb.mu.Lock()
		fb.updateErr = errors.New("timeout")
		fb.mu.Unlock()
		if err := tt.Click("检查更新"); err != nil {
			t.Fatalf("re-click 检查更新 (error): %v", err)
		}
		tt.Frame()
		if !tt.HasText("检查更新失败：timeout") {
			t.Fatalf("expected settings update error feedback: %q", tt.Texts())
		}
		if m.errorMsg.Peek() != "" {
			t.Fatalf("manual check error should not trigger global errorMsg, got %q", m.errorMsg.Peek())
		}
	})
}

func TestUpdateBannerAndSettingsLayoutBounds380x620(t *testing.T) {
	now := time.Date(2026, 12, 30, 12, 0, 0, 0, time.UTC)
	longSummary := "这是非常长的更新摘要文案，用于在 380x620 飞出面板中验证自动换行与防横向溢出表现，确保按钮和文字不会相互遮挡或超出边界。"

	fb := newFakeBackend()
	fb.updateErr = nil
	fb.updateResult = updater.Result{
		HasUpdate:      true,
		CurrentVersion: appVersion,
		LatestVersion:  "0.3.0",
		ReleaseURL:     "https://github.com/badships/photosend/releases/tag/v0.3.0",
		Summary:        longSummary,
	}
	fb.devices = []store.Device{{DeviceID: "d1", DeviceName: "Phone", LastSeenAt: now}}

	_, tt := newPanelTester(t, fb, persistedConfig{Destination: protocol.DestinationApplePhotos}, "", now)

	// Main panel update card bounds.
	titleRect, ok := tt.Find("发现新版本 v0.3.0")
	if !ok {
		t.Fatalf("update card title not found: %q", tt.Texts())
	}
	summaryRect, ok := tt.Find(longSummary)
	if !ok {
		t.Fatalf("update summary not found: %q", tt.Texts())
	}
	dlRect, ok := tt.Find("前往下载")
	if !ok {
		t.Fatalf("download button not found: %q", tt.Texts())
	}
	dismissRect, ok := tt.Find("忽略此版本")
	if !ok {
		t.Fatalf("dismiss button not found: %q", tt.Texts())
	}
	for name, r := range map[string]ui.Rect{
		"title":    titleRect,
		"summary":  summaryRect,
		"download": dlRect,
		"dismiss":  dismissRect,
	} {
		if right := r.X + r.W; right > float32(flyoutWidth) {
			t.Errorf("main panel update %s overflows right edge: rect=%+v right=%.1f > %d", name, r, right, flyoutWidth)
		}
	}
	if inter := dlRect.Intersect(dismissRect); !inter.Empty() {
		t.Errorf("download and dismiss buttons overlap: dl=%+v dismiss=%+v inter=%+v", dlRect, dismissRect, inter)
	}
	if inter := summaryRect.Intersect(dlRect); !inter.Empty() {
		t.Errorf("summary overlaps download button: summary=%+v dl=%+v inter=%+v", summaryRect, dlRect, inter)
	}

	// Settings page version + check update + expanded advanced network bounds.
	if err := tt.Click("设置"); err != nil {
		t.Fatalf("click 设置: %v", err)
	}
	tt.Frame()
	tt.Scroll(ui.Point{X: 190, Y: 320}, 0, 500)
	if err := tt.Click("高级网络覆盖"); err != nil {
		t.Fatalf("click 高级网络覆盖: %v", err)
	}
	tt.Frame()
	tt.Scroll(ui.Point{X: 190, Y: 320}, 0, 500)

	verRect, ok := tt.Find("当前版本：v0.2.0")
	if !ok {
		t.Fatalf("version text not found in settings: %q", tt.Texts())
	}
	checkRect, ok := tt.Find("检查更新")
	if !ok {
		t.Fatalf("check update button not found in settings: %q", tt.Texts())
	}
	applyRect, ok := tt.Find("应用地址")
	if !ok {
		t.Fatalf("apply hosts button not found in settings: %q", tt.Texts())
	}
	resetRect, ok := tt.Find("恢复自动探测")
	if !ok {
		t.Fatalf("reset hosts button not found in settings: %q", tt.Texts())
	}
	for name, r := range map[string]ui.Rect{
		"version": verRect,
		"check":   checkRect,
		"apply":   applyRect,
		"reset":   resetRect,
	} {
		if right := r.X + r.W; right > float32(flyoutWidth) {
			t.Errorf("settings %s overflows right edge: rect=%+v right=%.1f > %d", name, r, right, flyoutWidth)
		}
	}
	if inter := verRect.Intersect(checkRect); !inter.Empty() {
		t.Errorf("version text overlaps check update button: ver=%+v check=%+v inter=%+v", verRect, checkRect, inter)
	}
	if inter := applyRect.Intersect(resetRect); !inter.Empty() {
		t.Errorf("apply and reset buttons overlap: apply=%+v reset=%+v inter=%+v", applyRect, resetRect, inter)
	}
}
