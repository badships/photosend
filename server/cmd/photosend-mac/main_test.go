package main

import (
	"bytes"
	"context"
	"errors"
	"image/png"
	"net"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/badships/photosend/server/internal/core"
	"github.com/badships/photosend/server/internal/protocol"
	"github.com/badships/photosend/server/internal/store"
	"github.com/badships/photosend/server/internal/updater"
	"github.com/badships/photosend/server/native/applephotos"
	"github.com/egoist/mygo/ui"
)

func TestParseLaunchOptionsPrecedence(t *testing.T) {
	env := map[string]string{
		envDataDir: "/env/data",
		envListen:  "127.0.0.1:49000",
		envName:    "Env Mac",
	}
	getenv := func(k string) string { return env[k] }

	// Defaults when env and CLI are empty.
	opts, help, err := parseLaunchOptions(nil, func(string) string { return "" }, nil)
	if err != nil || help {
		t.Fatalf("defaults: help=%v err=%v", help, err)
	}
	if opts.ListenAddr != core.DefaultListenAddr {
		t.Fatalf("default listen=%q, want %q", opts.ListenAddr, core.DefaultListenAddr)
	}
	if opts.ReceiverName != defaultReceiverName {
		t.Fatalf("default name=%q, want %q", opts.ReceiverName, defaultReceiverName)
	}
	if opts.DataDir == "" {
		t.Fatal("default data dir must not be empty")
	}

	// Environment overrides defaults.
	opts, help, err = parseLaunchOptions(nil, getenv, nil)
	if err != nil || help {
		t.Fatalf("env: help=%v err=%v", help, err)
	}
	if opts.DataDir != "/env/data" || opts.ListenAddr != "127.0.0.1:49000" || opts.ReceiverName != "Env Mac" {
		t.Fatalf("env options mismatch: %+v", opts)
	}

	// CLI overrides environment.
	opts, help, err = parseLaunchOptions([]string{
		"--data-dir", "/cli/data",
		"--listen", "127.0.0.1:50000",
		"--name", "CLI Mac",
	}, getenv, nil)
	if err != nil || help {
		t.Fatalf("cli: help=%v err=%v", help, err)
	}
	if opts.DataDir != "/cli/data" || opts.ListenAddr != "127.0.0.1:50000" || opts.ReceiverName != "CLI Mac" {
		t.Fatalf("cli options mismatch: %+v", opts)
	}

	// Help flag returns help=true without error.
	_, help, err = parseLaunchOptions([]string{"--help"}, getenv, nil)
	if err != nil || !help {
		t.Fatalf("help flag: help=%v err=%v", help, err)
	}
}

func TestPersistedConfigAtomicRoundTrip(t *testing.T) {
	dir := t.TempDir()

	// Missing config returns defaults.
	cfg, err := loadPersistedConfig(dir)
	if err != nil {
		t.Fatalf("load default: %v", err)
	}
	if cfg.Destination != protocol.DestinationApplePhotos {
		t.Fatalf("default dest=%q, want apple_photos", cfg.Destination)
	}
	if cfg.LocalFolderPath != defaultLocalFolderPath(dir) {
		t.Fatalf("default local folder=%q, want %q", cfg.LocalFolderPath, defaultLocalFolderPath(dir))
	}

	want := persistedConfig{
		Destination:     protocol.DestinationLocalFolder,
		LocalFolderPath: filepath.Join(dir, "Archive"),
		DeviceSubdirs:   true,
		LANHost:         "192.168.1.20",
		TailscaleHost:   "100.64.0.10",
	}
	if err := savePersistedConfig(dir, want); err != nil {
		t.Fatalf("save config: %v", err)
	}

	// Verify no leftover temp files.
	entries, err := os.ReadDir(dir)
	if err != nil {
		t.Fatalf("readdir: %v", err)
	}
	if len(entries) != 1 || entries[0].Name() != configFileName {
		t.Fatalf("unexpected files after atomic save: %v", entries)
	}

	got, err := loadPersistedConfig(dir)
	if err != nil {
		t.Fatalf("load saved: %v", err)
	}
	if got != want {
		t.Fatalf("round-trip mismatch:\n got: %+v\nwant: %+v", got, want)
	}

	// Reject public IP in LAN/Tailscale host.
	bad := want
	bad.LANHost = "198.51.100.1"
	if err := savePersistedConfig(dir, bad); err == nil {
		t.Fatal("expected public LAN host to be rejected")
	}
	bad = want
	bad.TailscaleHost = "example.com"
	if err := savePersistedConfig(dir, bad); err == nil {
		t.Fatal("expected non-ts.net domain to be rejected")
	}
}

func TestDefaultLocalFolderPathAndFinder(t *testing.T) {
	origHome := userHomeDir
	origOpen := runOpenFinderCmd
	t.Cleanup(func() {
		userHomeDir = origHome
		runOpenFinderCmd = origOpen
	})

	dataDir := filepath.Join(t.TempDir(), "app-support")
	fakeHome := t.TempDir()

	// Normal home resolves to <home>/Pictures/PhotoSend (not Application Support).
	userHomeDir = func() (string, error) { return fakeHome, nil }
	got := defaultLocalFolderPath(dataDir)
	want := filepath.Join(fakeHome, "Pictures", "PhotoSend")
	if got != want {
		t.Fatalf("defaultLocalFolderPath = %q, want %q", got, want)
	}
	if strings.Contains(got, "Application Support") {
		t.Fatalf("default local folder must not live under Application Support: %q", got)
	}

	// Fallback to <dataDir>/photos when home resolution fails or returns empty.
	userHomeDir = func() (string, error) { return "", errors.New("no home") }
	fallbackWant := filepath.Join(dataDir, "photos")
	if got := defaultLocalFolderPath(dataDir); got != fallbackWant {
		t.Fatalf("fallback on error = %q, want %q", got, fallbackWant)
	}
	userHomeDir = func() (string, error) { return "   ", nil }
	if got := defaultLocalFolderPath(dataDir); got != fallbackWant {
		t.Fatalf("fallback on empty home = %q, want %q", got, fallbackWant)
	}

	// Existing explicit local_folder_path in config.json is preserved unchanged.
	userHomeDir = func() (string, error) { return fakeHome, nil }
	cfgDir := t.TempDir()
	customPath := filepath.Join(t.TempDir(), "LegacyPhotos")
	explicitJSON := `{"destination":"local_folder","local_folder_path":"` + filepath.ToSlash(customPath) + `"}`
	if err := os.WriteFile(configFilePath(cfgDir), []byte(explicitJSON), 0o600); err != nil {
		t.Fatalf("write explicit config: %v", err)
	}
	loaded, err := loadPersistedConfig(cfgDir)
	if err != nil {
		t.Fatalf("load explicit config: %v", err)
	}
	if loaded.LocalFolderPath != filepath.ToSlash(customPath) {
		t.Fatalf("explicit path overwritten: got %q, want %q", loaded.LocalFolderPath, filepath.ToSlash(customPath))
	}

	// Empty local_folder_path in existing config fills the new visible default.
	emptyPathDir := t.TempDir()
	if err := os.WriteFile(configFilePath(emptyPathDir), []byte(`{"destination":"apple_photos","local_folder_path":"  "}`), 0o600); err != nil {
		t.Fatalf("write empty path config: %v", err)
	}
	loadedEmpty, err := loadPersistedConfig(emptyPathDir)
	if err != nil {
		t.Fatalf("load empty path config: %v", err)
	}
	if loadedEmpty.LocalFolderPath != want {
		t.Fatalf("empty path default = %q, want %q", loadedEmpty.LocalFolderPath, want)
	}

	// openInFinder validates non-empty path, creates missing directory, and delegates to runOpenFinderCmd.
	var opened []string
	var openErr error
	runOpenFinderCmd = func(path string) error {
		opened = append(opened, path)
		return openErr
	}
	if err := openInFinder("   "); err == nil {
		t.Fatal("expected empty path error from openInFinder")
	}
	if len(opened) != 0 {
		t.Fatalf("runOpenFinderCmd must not be called for empty path: %v", opened)
	}

	target := filepath.Join(t.TempDir(), "nested", "PhotoSend")
	if err := openInFinder(target); err != nil {
		t.Fatalf("openInFinder create+open: %v", err)
	}
	if info, err := os.Stat(target); err != nil || !info.IsDir() {
		t.Fatalf("expected target directory to be created, err=%v", err)
	}
	if len(opened) != 1 || opened[0] != target {
		t.Fatalf("opened=%v, want [%s]", opened, target)
	}

	openErr = errors.ErrUnsupported
	if err := openInFinder(target); !errors.Is(err, errors.ErrUnsupported) {
		t.Fatalf("expected ErrUnsupported from openInFinder, got %v", err)
	}
}

func TestPickLANIPv4Priority(t *testing.T) {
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
			name: "192.168 beats 10 and 172.16 even when appearing later",
			addrs: []net.Addr{
				ipNet("198.51.100.10/24"),
				ipNet("172.16.5.9/16"),
				ipNet("10.0.0.8/8"),
				ipNet("192.168.1.20/24"),
			},
			want: "192.168.1.20",
		},
		{
			name: "10 beats 172.16",
			addrs: []net.Addr{
				ipNet("172.16.0.4/12"),
				ipNet("10.20.30.40/8"),
			},
			want: "10.20.30.40",
		},
		{
			name: "172.16 selected when alone among RFC1918",
			addrs: []net.Addr{
				ipNet("100.64.0.10/32"),
				ipNet("172.20.10.2/16"),
			},
			want: "172.20.10.2",
		},
		{
			name: "fallback to 127.0.0.1 when no RFC1918 exists",
			addrs: []net.Addr{
				ipNet("198.51.100.1/24"),
				ipNet("100.64.0.10/32"),
				ipNet("fe80::1/64"),
			},
			want: "127.0.0.1",
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			if got := pickLANIPv4(tc.addrs); got != tc.want {
				t.Fatalf("pickLANIPv4 = %q, want %q", got, tc.want)
			}
		})
	}
}

func TestEncodeAndDecodePairingQR(t *testing.T) {
	payload := protocol.PairingPayload{
		V:             protocol.PairingPayloadVersion,
		Name:          "PhotoSend Mac",
		LANHost:       "192.168.1.20",
		TailscaleHost: "100.64.0.10",
		Port:          47831,
		PairingToken:  "0123456789abcdef0123456789abcdef",
	}

	encoded, pngBytes, err := encodePairingQR(payload, 256)
	if err != nil {
		t.Fatalf("encodePairingQR: %v", err)
	}
	decodedPayload, err := protocol.DecodePairingPayload(encoded)
	if err != nil {
		t.Fatalf("DecodePairingPayload: %v", err)
	}
	if decodedPayload != payload {
		t.Fatalf("decoded payload=%+v, want %+v", decodedPayload, payload)
	}

	cfg, err := png.DecodeConfig(bytes.NewReader(pngBytes))
	if err != nil {
		t.Fatalf("png.DecodeConfig: %v", err)
	}
	if cfg.Width != 256 || cfg.Height != 256 {
		t.Fatalf("qr dimensions=%dx%d, want 256x256", cfg.Width, cfg.Height)
	}

	src, err := decodeQRImage(pngBytes)
	if err != nil {
		t.Fatalf("decodeQRImage: %v", err)
	}
	if src == nil {
		t.Fatal("decoded image source must not be nil")
	}
}

func TestEmbeddedResources(t *testing.T) {
	// Tray icon PNG must decode cleanly and contain pure black pixels (template icon).
	trayImg, err := png.Decode(bytes.NewReader(trayIconPNG))
	if err != nil {
		t.Fatalf("decode tray.png: %v", err)
	}
	b := trayImg.Bounds()
	if b.Dx() < 32 || b.Dy() < 32 {
		t.Fatalf("tray icon too small: %dx%d", b.Dx(), b.Dy())
	}
	opaque := 0
	for y := b.Min.Y; y < b.Max.Y; y++ {
		for x := b.Min.X; x < b.Max.X; x++ {
			r, g, bl, a := trayImg.At(x, y).RGBA()
			if a > 0 {
				opaque++
				if r != 0 || g != 0 || bl != 0 {
					t.Fatalf("tray template pixel (%d,%d) not black: rgba=(%d,%d,%d,%d)", x, y, r, g, bl, a)
				}
			}
		}
	}
	if opaque == 0 {
		t.Fatal("tray icon has no visible pixels")
	}

	// App icon must be 1024x1024 PNG.
	iconBytes, err := os.ReadFile(filepath.Join("resources", "icon.png"))
	if err != nil {
		t.Fatalf("read icon.png: %v", err)
	}
	iconCfg, err := png.DecodeConfig(bytes.NewReader(iconBytes))
	if err != nil {
		t.Fatalf("decode icon.png config: %v", err)
	}
	if iconCfg.Width != 1024 || iconCfg.Height != 1024 {
		t.Fatalf("icon dimensions=%dx%d, want 1024x1024", iconCfg.Width, iconCfg.Height)
	}
}

type setDestCall struct {
	kind          protocol.DestinationKind
	localDir      string
	deviceSubdirs bool
}

type fakeBackend struct {
	mu sync.Mutex

	listenAddr string
	listenPort int
	activeDest protocol.DestinationKind
	setDestErr error
	todayCount int
	devices    []store.Device
	records    []store.SyncRecord
	token      string

	checkAuthStatus applephotos.AuthorizationStatus
	checkAuthErr    error
	checkAuthCalls  int

	reqAuthStatus applephotos.AuthorizationStatus
	reqAuthErr    error
	reqAuthCalls  int

	openFinderPaths []string
	openFinderErr   error

	detectedLAN      string
	detectedTS       string
	detectHostsCalls int
	detectHostsFn    func(ctx context.Context) (string, string)

	updateResult     updater.Result
	updateErr        error
	checkUpdateCalls int
	checkUpdateVers  []string
	checkUpdateFn    func(ctx context.Context, currentVersion string) (updater.Result, error)

	openedURLs []string
	openURLErr error

	openAtLogin   bool
	chosenDir     string
	saveConfigErr error
	savedConfigs  []persistedConfig
	setDestCalls  []setDestCall
	revokedIDs    []string
	retriedIDs    []string
	dismissedIDs  []string
	dismissErr    error
	quitCalled    int
	tokenRot      int

	nextSubID uint64
	subs      map[uint64]func(core.Event)
	unsubCnt  int
}

func newFakeBackend() *fakeBackend {
	return &fakeBackend{
		listenAddr:      "0.0.0.0:47831",
		listenPort:      47831,
		activeDest:      protocol.DestinationApplePhotos,
		checkAuthStatus: applephotos.AuthorizationStatusAuthorized,
		reqAuthStatus:   applephotos.AuthorizationStatusAuthorized,
		detectedLAN:     "192.168.1.20",
		updateErr:       errors.New("offline in unit test"),
		token:           "tok-initial-123456",
		subs:            make(map[uint64]func(core.Event)),
	}
}

func (f *fakeBackend) ListenDisplayAddr() string { return f.listenAddr }
func (f *fakeBackend) ListenPort() int           { return f.listenPort }

func (f *fakeBackend) TodaySyncCount(context.Context) (int, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.todayCount, nil
}

func (f *fakeBackend) ListDevices(context.Context) ([]store.Device, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	out := make([]store.Device, len(f.devices))
	copy(out, f.devices)
	return out, nil
}

func (f *fakeBackend) RecentRecords(context.Context, int) ([]store.SyncRecord, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	out := make([]store.SyncRecord, len(f.records))
	copy(out, f.records)
	return out, nil
}

func (f *fakeBackend) RevokeDevice(_ context.Context, deviceID string) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.revokedIDs = append(f.revokedIDs, deviceID)
	now := time.Unix(1_000_000, 0).UTC()
	for i := range f.devices {
		if f.devices[i].DeviceID == deviceID {
			f.devices[i].RevokedAt = &now
		}
	}
	return nil
}

func (f *fakeBackend) RetryFailed(_ context.Context, recordID string) (store.SyncRecord, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.retriedIDs = append(f.retriedIDs, recordID)
	for i := range f.records {
		if f.records[i].ID == recordID {
			f.records[i].Status = store.RecordStatusImported
			f.records[i].ErrorMessage = ""
			f.todayCount++
			return f.records[i], nil
		}
	}
	return store.SyncRecord{}, store.ErrNotFound
}

func (f *fakeBackend) DismissFailed(_ context.Context, recordID string) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.dismissedIDs = append(f.dismissedIDs, recordID)
	if f.dismissErr != nil {
		return f.dismissErr
	}
	for i := range f.records {
		if f.records[i].ID == recordID {
			if f.records[i].Status != store.RecordStatusFailed {
				return store.ErrNotFound
			}
			f.records = append(f.records[:i], f.records[i+1:]...)
			return nil
		}
	}
	return store.ErrNotFound
}

func (f *fakeBackend) snapshotDismissedIDs() []string {
	f.mu.Lock()
	defer f.mu.Unlock()
	out := make([]string, len(f.dismissedIDs))
	copy(out, f.dismissedIDs)
	return out
}

func (f *fakeBackend) PairingPayload(lanHost, tailscaleHost string, port int) (protocol.PairingPayload, error) {
	f.mu.Lock()
	tok := f.token
	f.mu.Unlock()
	p := protocol.PairingPayload{
		V:             protocol.PairingPayloadVersion,
		Name:          "PhotoSend Mac",
		LANHost:       lanHost,
		TailscaleHost: tailscaleHost,
		Port:          port,
		PairingToken:  tok,
	}
	if err := p.Validate(); err != nil {
		return protocol.PairingPayload{}, err
	}
	return p, nil
}

func (f *fakeBackend) RotatePairingToken() (string, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.tokenRot++
	f.token = "tok-rotated-" + strings.Repeat("a", f.tokenRot)
	return f.token, nil
}

func (f *fakeBackend) SetDestination(kind protocol.DestinationKind, localDir string, deviceSubdirs bool) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.setDestCalls = append(f.setDestCalls, setDestCall{
		kind:          kind,
		localDir:      localDir,
		deviceSubdirs: deviceSubdirs,
	})
	if f.setDestErr != nil {
		return f.setDestErr
	}
	f.activeDest = kind
	return nil
}

func (f *fakeBackend) ActiveDestination() protocol.DestinationKind {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.activeDest
}

func (f *fakeBackend) CheckPhotosAuthorization(context.Context) (applephotos.AuthorizationStatus, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.checkAuthCalls++
	if f.checkAuthErr != nil {
		return "", f.checkAuthErr
	}
	return f.checkAuthStatus, nil
}

func (f *fakeBackend) RequestPhotosAuthorization(context.Context) (applephotos.AuthorizationStatus, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.reqAuthCalls++
	if f.reqAuthErr != nil {
		return "", f.reqAuthErr
	}
	f.checkAuthStatus = f.reqAuthStatus
	return f.reqAuthStatus, nil
}

func (f *fakeBackend) OpenInFinder(path string) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.openFinderPaths = append(f.openFinderPaths, path)
	return f.openFinderErr
}

func (f *fakeBackend) DetectHosts(ctx context.Context) (string, string) {
	f.mu.Lock()
	f.detectHostsCalls++
	fn := f.detectHostsFn
	lan, ts := f.detectedLAN, f.detectedTS
	f.mu.Unlock()
	if fn != nil {
		return fn(ctx)
	}
	return lan, ts
}

func (f *fakeBackend) CheckForUpdate(ctx context.Context, currentVersion string) (updater.Result, error) {
	f.mu.Lock()
	f.checkUpdateCalls++
	f.checkUpdateVers = append(f.checkUpdateVers, currentVersion)
	fn := f.checkUpdateFn
	res, err := f.updateResult, f.updateErr
	f.mu.Unlock()
	if fn != nil {
		return fn(ctx, currentVersion)
	}
	return res, err
}

func (f *fakeBackend) OpenExternalURL(rawURL string) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.openedURLs = append(f.openedURLs, rawURL)
	return f.openURLErr
}

func (f *fakeBackend) snapshotOpenedURLs() []string {
	f.mu.Lock()
	defer f.mu.Unlock()
	out := make([]string, len(f.openedURLs))
	copy(out, f.openedURLs)
	return out
}

func (f *fakeBackend) snapshotCheckUpdateCalls() int {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.checkUpdateCalls
}

func (f *fakeBackend) snapshotDetectHostsCalls() int {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.detectHostsCalls
}

func (f *fakeBackend) Subscribe(fn func(core.Event)) func() {
	f.mu.Lock()
	id := f.nextSubID
	f.nextSubID++
	f.subs[id] = fn
	f.mu.Unlock()

	var once sync.Once
	return func() {
		once.Do(func() {
			f.mu.Lock()
			delete(f.subs, id)
			f.unsubCnt++
			f.mu.Unlock()
		})
	}
}

func (f *fakeBackend) emit(ev core.Event) {
	f.mu.Lock()
	cbs := make([]func(core.Event), 0, len(f.subs))
	for _, fn := range f.subs {
		cbs = append(cbs, fn)
	}
	f.mu.Unlock()
	for _, fn := range cbs {
		fn(ev)
	}
}

func (f *fakeBackend) SaveConfig(cfg persistedConfig) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.saveConfigErr != nil {
		return f.saveConfigErr
	}
	f.savedConfigs = append(f.savedConfigs, cfg)
	return nil
}

func (f *fakeBackend) ChooseFolder(string) (string, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.chosenDir, nil
}

func (f *fakeBackend) OpenAtLogin() bool {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.openAtLogin
}

func (f *fakeBackend) SetOpenAtLogin(enabled bool) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.openAtLogin = enabled
	return nil
}

func (f *fakeBackend) Quit() {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.quitCalled++
}

func (f *fakeBackend) snapshotSavedConfigs() []persistedConfig {
	f.mu.Lock()
	defer f.mu.Unlock()
	out := make([]persistedConfig, len(f.savedConfigs))
	copy(out, f.savedConfigs)
	return out
}

func (f *fakeBackend) snapshotSetDestCalls() []setDestCall {
	f.mu.Lock()
	defer f.mu.Unlock()
	out := make([]setDestCall, len(f.setDestCalls))
	copy(out, f.setDestCalls)
	return out
}

func (f *fakeBackend) snapshotOpenFinderPaths() []string {
	f.mu.Lock()
	defer f.mu.Unlock()
	out := make([]string, len(f.openFinderPaths))
	copy(out, f.openFinderPaths)
	return out
}

func newPanelTester(t *testing.T, fb *fakeBackend, cfg persistedConfig, initDestErr string, now time.Time) (*panelModel, *ui.Tester) {
	t.Helper()
	m := newPanelModel(fb, cfg, "192.168.1.20", initDestErr)
	m.runAsync = func(fn func()) { fn() }
	m.nowFn = func() time.Time { return now }

	tt := ui.NewTesterWith(m.view, flyoutWidth, flyoutHeight, ui.TesterOptions{Now: now})
	t.Cleanup(func() {
		if u := tt.Untracked(); len(u) > 0 {
			t.Errorf("untracked signal reads: %v", u)
		}
		if se := tt.StaticEffects(); len(se) > 0 {
			t.Errorf("static effects: %v", se)
		}
		tt.Close()
		fb.mu.Lock()
		unsub := fb.unsubCnt
		fb.mu.Unlock()
		if unsub != 1 {
			t.Errorf("expected OnCleanup to unsubscribe once, got %d", unsub)
		}
	})
	tt.Frame()
	return m, tt
}

func TestOnboardingTwoStepFlow(t *testing.T) {
	now := time.Unix(1_000_000, 0).UTC()

	t.Run("permissions and two-step wizard to paired home", func(t *testing.T) {
		fb := newFakeBackend()
		fb.activeDest = protocol.DestinationApplePhotos
		fb.checkAuthStatus = applephotos.AuthorizationStatusNotDetermined
		fb.reqAuthStatus = applephotos.AuthorizationStatusAuthorized
		fb.chosenDir = "/tmp/photosend-onboard"

		cfg := persistedConfig{
			Destination:     protocol.DestinationApplePhotos,
			LocalFolderPath: "/tmp/photosend-default",
		}
		m, tt := newPanelTester(t, fb, cfg, "", now)

		// Step 1: default Apple Photos + auto permission check.
		if !tt.HasText("第 1/2 步") || !tt.HasText("Apple 照片（自动同步 iCloud）") || !tt.HasText("未授权") {
			t.Fatalf("unexpected step 1 texts: %q", tt.Texts())
		}
		if fb.checkAuthCalls != 1 {
			t.Fatalf("checkAuthCalls=%d, want 1", fb.checkAuthCalls)
		}

		// Request permission transitions not_determined -> authorized.
		if err := tt.Click("请求照片权限"); err != nil {
			t.Fatalf("click 请求照片权限: %v", err)
		}
		tt.Frame()
		if fb.reqAuthCalls != 1 || !tt.HasText("已授权") {
			t.Fatalf("expected authorized after request (calls=%d), texts=%q", fb.reqAuthCalls, tt.Texts())
		}

		// Low-weight switch to local folder: choosing folder only updates draft; cancel has zero side effects.
		if err := tt.Click("改为保存到本地文件夹"); err != nil {
			t.Fatalf("click 改为保存到本地文件夹: %v", err)
		}
		if err := tt.Click("选择文件夹"); err != nil {
			t.Fatalf("click 选择文件夹: %v", err)
		}
		tt.Frame()
		if !tt.HasText("/tmp/photosend-onboard") {
			t.Fatalf("expected draft path rendered, texts=%q", tt.Texts())
		}
		if len(fb.snapshotSetDestCalls()) != 0 || len(fb.snapshotSavedConfigs()) != 0 {
			t.Fatalf("choosing folder must not call SetDestination or SaveConfig")
		}
		if err := tt.Click("取消"); err != nil {
			t.Fatalf("click 取消: %v", err)
		}
		tt.Frame()
		if m.preferredDest.Peek() != protocol.DestinationApplePhotos ||
			len(fb.snapshotSetDestCalls()) != 0 || len(fb.snapshotSavedConfigs()) != 0 {
			t.Fatalf("cancel must leave preference and backend untouched")
		}

		// Re-open, choose folder, and explicitly confirm.
		if err := tt.Click("改为保存到本地文件夹"); err != nil {
			t.Fatalf("re-click 改为保存到本地文件夹: %v", err)
		}
		if err := tt.Click("选择文件夹"); err != nil {
			t.Fatalf("re-click 选择文件夹: %v", err)
		}
		if err := tt.Click("确认改为本地文件夹"); err != nil {
			t.Fatalf("click 确认改为本地文件夹: %v", err)
		}
		tt.Frame()

		destCalls := fb.snapshotSetDestCalls()
		saved := fb.snapshotSavedConfigs()
		if len(destCalls) != 1 || destCalls[0].kind != protocol.DestinationLocalFolder || destCalls[0].localDir != "/tmp/photosend-onboard" {
			t.Fatalf("unexpected SetDestination calls: %+v", destCalls)
		}
		if len(saved) != 1 || saved[0].Destination != protocol.DestinationLocalFolder || saved[0].LocalFolderPath != "/tmp/photosend-onboard" {
			t.Fatalf("unexpected SaveConfig history: %+v", saved)
		}

		// Step 2: clean QR, no 0.0.0.0, advanced network collapsed by default.
		if err := tt.Click("下一步：配对手机"); err != nil {
			t.Fatalf("click 下一步：配对手机: %v", err)
		}
		tt.Frame()
		if !tt.HasText("第 2/2 步") || !tt.HasText("192.168.1.20") || !tt.HasText("使用手机 PhotoSend 扫码配对") {
			t.Fatalf("missing step 2 QR texts: %q", tt.Texts())
		}
		if tt.HasText("0.0.0.0") || tt.HasText("监听地址") {
			t.Fatalf("step 2 must not expose raw listen address: %q", tt.Texts())
		}
		if tt.HasText("LAN 地址") || tt.HasText("应用地址") || tt.HasText("刷新配对码") || tt.HasText("复制配对 JSON") {
			t.Fatalf("advanced network section must be collapsed by default: %q", tt.Texts())
		}

		// Expand advanced network section.
		if err := tt.Click("高级网络"); err != nil {
			t.Fatalf("click 高级网络: %v", err)
		}
		tt.Frame()
		for _, want := range []string{"LAN 地址", "Tailscale", "应用地址", "刷新配对码", "复制配对 JSON"} {
			if !tt.HasText(want) {
				t.Fatalf("missing %q after expanding 高级网络: %q", want, tt.Texts())
			}
		}

		// Background EventDevicePaired automatically transitions into paired daily status card.
		fb.mu.Lock()
		fb.devices = []store.Device{{DeviceID: "dev-1", DeviceName: "Pixel 9", LastSeenAt: now}}
		fb.mu.Unlock()
		done := make(chan struct{})
		go func() {
			fb.emit(core.Event{Type: core.EventDevicePaired})
			close(done)
		}()
		<-done
		tt.Frame()
		if !tt.HasText("运行中 · 保存至 本地文件夹") || !tt.HasText("今日同步 0") || !tt.HasText("配对成功") {
			t.Fatalf("expected transition to paired home on EventDevicePaired: %q", tt.Texts())
		}
		tt.Advance(3 * time.Second)
	})

	t.Run("denied guidance", func(t *testing.T) {
		fb := newFakeBackend()
		fb.checkAuthStatus = applephotos.AuthorizationStatusDenied
		_, tt := newPanelTester(t, fb, persistedConfig{Destination: protocol.DestinationApplePhotos}, "", now)
		if !tt.HasText("已拒绝") || !tt.HasText("系统设置 → 隐私与安全性 → 照片") || !tt.HasText("重新检测权限") {
			t.Fatalf("missing denied permission guidance: %q", tt.Texts())
		}
	})

	t.Run("unsupported environment", func(t *testing.T) {
		fb := newFakeBackend()
		fb.checkAuthErr = errors.ErrUnsupported
		_, tt := newPanelTester(t, fb, persistedConfig{Destination: protocol.DestinationApplePhotos}, "", now)
		if !tt.HasText("当前环境不支持") {
			t.Fatalf("missing unsupported error message: %q", tt.Texts())
		}
	})

	t.Run("temp fallback banner shown on step 1 even when reason is empty", func(t *testing.T) {
		fb := newFakeBackend()
		fb.activeDest = protocol.DestinationLocalFolder
		fb.checkAuthStatus = applephotos.AuthorizationStatusAuthorized
		_, tt := newPanelTester(t, fb, persistedConfig{Destination: protocol.DestinationApplePhotos}, "", now)
		if !tt.HasText(defaultTempFallbackMessage) {
			t.Fatalf("expected default temp fallback message on step 1, texts=%q", tt.Texts())
		}
	})
}

func TestPairedHomeAndPairDeviceSubpage(t *testing.T) {
	now := time.Unix(1_000_000, 0).UTC()
	longErr := "导入失败：第一行磁盘空间不足导致写入中止\n第二行请清理本机可用空间后点击重试按钮恢复传输"

	fb := newFakeBackend()
	fb.activeDest = protocol.DestinationApplePhotos
	fb.todayCount = 4
	fb.devices = []store.Device{
		{DeviceID: "dev-1", DeviceName: "Pixel 9", LastSeenAt: now},
	}
	fb.records = []store.SyncRecord{
		{
			ID:          "rec-photo",
			Filename:    "IMG_001.heic",
			DeviceName:  "Pixel 9",
			MediaType:   protocol.MediaTypePhoto,
			Status:      store.RecordStatusImported,
			Destination: protocol.DestinationApplePhotos,
			UpdatedAt:   now,
		},
		{
			ID:          "rec-video",
			Filename:    "VID_002.mp4",
			DeviceName:  "Pixel 9",
			MediaType:   protocol.MediaTypeVideo,
			Status:      store.RecordStatusImported,
			Destination: protocol.DestinationLocalFolder,
			UpdatedAt:   now,
		},
		{
			ID:             "rec-motion",
			Filename:       "MVIMG_003.jpg",
			DeviceName:     "Pixel 9",
			MediaType:      protocol.MediaTypeMotionPhoto,
			Status:         store.RecordStatusImported,
			Destination:    protocol.DestinationApplePhotos,
			DegradedStatic: true,
			UpdatedAt:      now,
		},
		{
			ID:           "rec-live",
			Filename:     "LIVE_004.heic",
			DeviceName:   "Pixel 9",
			MediaType:    protocol.MediaTypeLivePhotoPair,
			Status:       store.RecordStatusFailed,
			Destination:  protocol.DestinationLocalFolder,
			ErrorMessage: longErr,
			UpdatedAt:    now,
		},
	}

	cfg := persistedConfig{
		Destination:     protocol.DestinationApplePhotos,
		LocalFolderPath: "/tmp/photosend-dir",
	}
	_, tt := newPanelTester(t, fb, cfg, "", now)

	// Read-only top bar without 0.0.0.0 or direct switcher.
	if !tt.HasText("运行中 · 保存至 Apple 照片") || !tt.HasText("今日同步 4") {
		t.Fatalf("missing read-only status bar texts: %q", tt.Texts())
	}
	if tt.HasText("0.0.0.0") || tt.HasText("监听地址") || tt.HasText("更改…") {
		t.Fatalf("paired home must not expose 0.0.0.0 or destination switcher: %q", tt.Texts())
	}

	// Footer fixed buttons.
	for _, want := range []string{"+ 配对新手机", "设置", "退出"} {
		if !tt.HasText(want) {
			t.Fatalf("missing footer button %q: %q", want, tt.Texts())
		}
	}

	// Recent records show destination tags, 4 Chinese media types, degraded badge, and full multi-line error.
	for _, want := range []string{
		"Apple 照片", "本地文件夹",
		"照片", "视频", "动态照片", "实况照片",
		"降级静图", longErr,
	} {
		if !tt.HasText(want) {
			t.Fatalf("missing record text %q: %q", want, tt.Texts())
		}
	}

	// Inline retry updates today count and clears failed status/error.
	tt.Scroll(ui.Point{X: 190, Y: 320}, 0, 500)
	if err := tt.Click("重试 LIVE_004.heic"); err != nil {
		t.Fatalf("click 重试: %v", err)
	}
	tt.Frame()
	if len(fb.retriedIDs) != 1 || fb.retriedIDs[0] != "rec-live" {
		t.Fatalf("retriedIDs=%v, want [rec-live]", fb.retriedIDs)
	}
	if !tt.HasText("今日同步 5") {
		t.Fatalf("expected today count 5 after retry: %q", tt.Texts())
	}
	if tt.HasText("失败") || tt.HasText(longErr) {
		t.Fatalf("expected failed badge and error cleared after retry: %q", tt.Texts())
	}

	// Open secondary pair-device page, verify collapsed advanced network, return manually.
	if err := tt.Click("+ 配对新手机"); err != nil {
		t.Fatalf("click + 配对新手机: %v", err)
	}
	tt.Frame()
	if !tt.HasText("配对新手机") || !tt.HasText("使用手机 PhotoSend 扫码配对") || tt.HasText("应用地址") {
		t.Fatalf("unexpected pair device page texts: %q", tt.Texts())
	}
	if err := tt.Click("高级网络"); err != nil {
		t.Fatalf("click 高级网络: %v", err)
	}
	tt.Frame()
	if !tt.HasText("应用地址") || !tt.HasText("刷新配对码") || !tt.HasText("复制配对 JSON") {
		t.Fatalf("advanced network did not expand on pair page: %q", tt.Texts())
	}
	if err := tt.Click("返回"); err != nil {
		t.Fatalf("click 返回: %v", err)
	}
	tt.Frame()
	if !tt.HasText("今日同步 5") {
		t.Fatalf("expected to return to paired home: %q", tt.Texts())
	}

	// Re-enter pair-device page and verify EventDevicePaired auto-returns to paired home.
	if err := tt.Click("+ 配对新手机"); err != nil {
		t.Fatalf("re-click + 配对新手机: %v", err)
	}
	fb.mu.Lock()
	fb.devices = append(fb.devices, store.Device{DeviceID: "dev-2", DeviceName: "iPhone 16", LastSeenAt: now})
	fb.mu.Unlock()
	done := make(chan struct{})
	go func() {
		fb.emit(core.Event{Type: core.EventDevicePaired})
		close(done)
	}()
	<-done
	tt.Frame()
	if !tt.HasText("运行中 · 保存至 Apple 照片") || !tt.HasText("配对成功") {
		t.Fatalf("expected auto-return to paired home after EventDevicePaired: %q", tt.Texts())
	}

	// Quit button calls backend.Quit().
	if err := tt.Click("退出"); err != nil {
		t.Fatalf("click 退出: %v", err)
	}
	if fb.quitCalled != 1 {
		t.Fatalf("quitCalled=%d, want 1", fb.quitCalled)
	}
	tt.Advance(3 * time.Second)
}

func TestSettingsConfirmationFlowsAndControls(t *testing.T) {
	now := time.Unix(1_000_000, 0).UTC()
	fb := newFakeBackend()
	fb.activeDest = protocol.DestinationApplePhotos
	fb.checkAuthStatus = applephotos.AuthorizationStatusNotDetermined
	fb.reqAuthStatus = applephotos.AuthorizationStatusAuthorized
	fb.chosenDir = "/tmp/photosend-selected"
	fb.devices = []store.Device{
		{DeviceID: "dev-1", DeviceName: "Pixel 9", LastSeenAt: now},
	}

	// Empty LocalFolderPath verifies default visible path prefill when editing.
	cfg := persistedConfig{
		Destination:     protocol.DestinationApplePhotos,
		LocalFolderPath: "",
	}
	m, tt := newPanelTester(t, fb, cfg, "", now)

	if err := tt.Click("设置"); err != nil {
		t.Fatalf("click 设置: %v", err)
	}
	tt.Frame()

	// Locked state has no direct switcher buttons and no permanently visible network form.
	if tt.HasText("确认切换为本地文件夹") || tt.HasText("确认切换为 Apple 照片") {
		t.Fatalf("settings must start in locked read-only mode: %q", tt.Texts())
	}
	if tt.HasText("网络与 Tailscale 地址") || tt.HasText("LAN 地址") || tt.HasText("应用地址") || tt.HasText("恢复自动探测") {
		t.Fatalf("settings network override must be collapsed by default: %q", tt.Texts())
	}

	// Begin change -> local folder: migration notice & default visible path prefill.
	if err := tt.Click("更改…"); err != nil {
		t.Fatalf("click 更改…: %v", err)
	}
	tt.Frame()
	if !tt.HasText("仅影响之后新同步的照片，已同步照片不会迁移") {
		t.Fatalf("missing migration warning: %q", tt.Texts())
	}
	if wantPrefill := defaultLocalFolderPath(""); m.pendingFolderPath.Peek() != wantPrefill || !tt.HasText(wantPrefill) {
		t.Fatalf("expected prefilled default path %q, got %q", wantPrefill, m.pendingFolderPath.Peek())
	}

	// Choosing folder before confirm makes zero backend calls; cancel makes zero changes.
	if err := tt.Click("选择文件夹"); err != nil {
		t.Fatalf("click 选择文件夹: %v", err)
	}
	tt.Frame()
	if !tt.HasText("/tmp/photosend-selected") {
		t.Fatalf("draft path not shown: %q", tt.Texts())
	}
	if len(fb.snapshotSetDestCalls()) != 0 || len(fb.snapshotSavedConfigs()) != 0 {
		t.Fatal("choosing folder before confirm must not call SetDestination/SaveConfig")
	}
	if err := tt.Click("取消"); err != nil {
		t.Fatalf("click 取消: %v", err)
	}
	tt.Frame()
	if m.preferredDest.Peek() != protocol.DestinationApplePhotos ||
		len(fb.snapshotSetDestCalls()) != 0 || len(fb.snapshotSavedConfigs()) != 0 {
		t.Fatal("cancel must cause zero changes")
	}

	// Confirm switch to local folder.
	if err := tt.Click("更改…"); err != nil {
		t.Fatalf("re-click 更改…: %v", err)
	}
	if err := tt.Click("选择文件夹"); err != nil {
		t.Fatalf("re-click 选择文件夹: %v", err)
	}
	if err := tt.Click("确认切换为本地文件夹"); err != nil {
		t.Fatalf("click 确认切换为本地文件夹: %v", err)
	}
	tt.Frame()
	if m.preferredDest.Peek() != protocol.DestinationLocalFolder || fb.ActiveDestination() != protocol.DestinationLocalFolder {
		t.Fatal("expected local folder active and persisted after confirm")
	}

	// Open in Finder works asynchronously via runAsync/OpenInFinder.
	if err := tt.Click("在访达中打开"); err != nil {
		t.Fatalf("click 在访达中打开: %v", err)
	}
	tt.Frame()
	if paths := fb.snapshotOpenFinderPaths(); len(paths) != 1 || paths[0] != "/tmp/photosend-selected" {
		t.Fatalf("openFinderPaths=%v, want [/tmp/photosend-selected]", paths)
	}

	// Toggle device subdirectories.
	if err := tt.Click("按设备名称分子目录"); err != nil {
		t.Fatalf("click 按设备名称分子目录: %v", err)
	}
	tt.Frame()
	saved := fb.snapshotSavedConfigs()
	if !saved[len(saved)-1].DeviceSubdirs {
		t.Fatal("expected DeviceSubdirs persisted as true")
	}

	// Change local folder path confirmation flow.
	fb.mu.Lock()
	fb.chosenDir = "/tmp/photosend-relocated"
	fb.mu.Unlock()
	if err := tt.Click("更改目录"); err != nil {
		t.Fatalf("click 更改目录: %v", err)
	}
	tt.Frame()
	if !tt.HasText("仅影响之后新同步的照片，已同步照片不会迁移") {
		t.Fatalf("missing migration warning in change-path flow: %q", tt.Texts())
	}
	beforeCalls := len(fb.snapshotSetDestCalls())
	if err := tt.Click("选择文件夹"); err != nil {
		t.Fatalf("click 选择文件夹 (change path): %v", err)
	}
	if len(fb.snapshotSetDestCalls()) != beforeCalls {
		t.Fatal("selecting new folder path must not apply before confirm")
	}
	if err := tt.Click("确认更改目录"); err != nil {
		t.Fatalf("click 确认更改目录: %v", err)
	}
	tt.Frame()
	if m.localFolderPath.Peek() != "/tmp/photosend-relocated" {
		t.Fatalf("localFolderPath=%q, want /tmp/photosend-relocated", m.localFolderPath.Peek())
	}

	// Switch back to Apple Photos: blocked while unauthorized.
	if err := tt.Click("更改…"); err != nil {
		t.Fatalf("click 更改… (to Apple Photos): %v", err)
	}
	tt.Frame()
	if !tt.HasText("未授权") {
		t.Fatalf("expected permission check on switching to Apple Photos: %q", tt.Texts())
	}
	beforeAppleCalls := len(fb.snapshotSetDestCalls())
	if err := tt.Click("确认切换为 Apple 照片"); err != nil {
		t.Fatalf("click 确认切换为 Apple 照片 (unauthorized): %v", err)
	}
	tt.Frame()
	if len(fb.snapshotSetDestCalls()) != beforeAppleCalls || fb.ActiveDestination() != protocol.DestinationLocalFolder {
		t.Fatal("unauthorized switch to Apple Photos must be blocked")
	}

	// Grant permission, verify SetDestination ErrUnsupported keeps original destination & config.
	if err := tt.Click("请求照片权限"); err != nil {
		t.Fatalf("click 请求照片权限: %v", err)
	}
	fb.mu.Lock()
	fb.setDestErr = errors.ErrUnsupported
	fb.mu.Unlock()
	savedBeforeErr := len(fb.snapshotSavedConfigs())
	if err := tt.Click("确认切换为 Apple 照片"); err != nil {
		t.Fatalf("click 确认切换为 Apple 照片 (unsupported): %v", err)
	}
	tt.Frame()
	if fb.ActiveDestination() != protocol.DestinationLocalFolder || len(fb.snapshotSavedConfigs()) != savedBeforeErr {
		t.Fatal("ErrUnsupported must keep original destination and config unchanged")
	}

	// Clear error and confirm switch to Apple Photos succeeds.
	fb.mu.Lock()
	fb.setDestErr = nil
	fb.mu.Unlock()
	if err := tt.Click("确认切换为 Apple 照片"); err != nil {
		t.Fatalf("click 确认切换为 Apple 照片 (authorized): %v", err)
	}
	tt.Frame()
	if m.preferredDest.Peek() != protocol.DestinationApplePhotos || fb.ActiveDestination() != protocol.DestinationApplePhotos {
		t.Fatal("expected Apple Photos active and persisted after confirm")
	}

	// Network host whitelist validation (inside bottom collapsible 高级网络覆盖).
	tt.Scroll(ui.Point{X: 190, Y: 320}, 0, 500)
	if err := tt.Click("高级网络覆盖"); err != nil {
		t.Fatalf("click 高级网络覆盖: %v", err)
	}
	tt.Frame()
	tt.Scroll(ui.Point{X: 190, Y: 320}, 0, 500)
	m.lanHostDraft.Set("198.51.100.1")
	m.tailscaleHostDraft.Set("")
	tt.Frame()
	if err := tt.Click("应用地址"); err != nil {
		t.Fatalf("click 应用地址 (public LAN): %v", err)
	}
	tt.Frame()
	if !tt.HasText("局域网地址无效") {
		t.Fatalf("expected public LAN host rejection: %q", tt.Texts())
	}

	m.lanHostDraft.Set("192.168.1.30")
	m.tailscaleHostDraft.Set("example.com")
	tt.Frame()
	if err := tt.Click("应用地址"); err != nil {
		t.Fatalf("click 应用地址 (invalid tailscale): %v", err)
	}
	tt.Frame()
	if !tt.HasText("Tailscale 地址无效") {
		t.Fatalf("expected non-ts.net rejection: %q", tt.Texts())
	}

	m.lanHostDraft.Set("192.168.1.30")
	m.tailscaleHostDraft.Set("100.64.0.10")
	tt.Frame()
	if err := tt.Click("应用地址"); err != nil {
		t.Fatalf("click 应用地址 (valid): %v", err)
	}
	tt.Frame()
	if !strings.Contains(m.pairingJSON.Peek(), `"lan_host":"192.168.1.30"`) ||
		!strings.Contains(m.pairingJSON.Peek(), `"tailscale_host":"100.64.0.10"`) {
		t.Fatalf("updated hosts missing in pairing JSON: %s", m.pairingJSON.Peek())
	}

	// Open at login toggle.
	if err := tt.Click("开机自启"); err != nil {
		t.Fatalf("click 开机自启: %v", err)
	}
	if !fb.OpenAtLogin() {
		t.Fatal("expected OpenAtLogin enabled")
	}

	// Revoke all devices and return home -> onboarding step 1.
	if err := tt.Click("吊销 Pixel 9"); err != nil {
		t.Fatalf("click 吊销 Pixel 9: %v", err)
	}
	tt.Frame()
	if err := tt.Click("返回"); err != nil {
		t.Fatalf("click 返回: %v", err)
	}
	tt.Frame()
	if !tt.HasText("第 1/2 步") {
		t.Fatalf("expected onboarding step 1 after revoking all devices: %q", tt.Texts())
	}
	tt.Advance(3 * time.Second)
}

func TestSaveConfigFailureRollsBackSetDestination(t *testing.T) {
	now := time.Unix(1_000_000, 0).UTC()
	diskErr := errors.New("disk read-only")

	t.Run("confirmLocalFolder rollback", func(t *testing.T) {
		fb := newFakeBackend()
		fb.activeDest = protocol.DestinationApplePhotos
		fb.saveConfigErr = diskErr
		cfg := persistedConfig{
			Destination:     protocol.DestinationApplePhotos,
			LocalFolderPath: "/tmp/old-dir",
			DeviceSubdirs:   true,
		}
		m, tt := newPanelTester(t, fb, cfg, "", now)
		m.pendingFolderPath.Set("/tmp/new-dir")
		m.confirmLocalFolder(nil, false)
		tt.Frame()

		calls := fb.snapshotSetDestCalls()
		if len(calls) != 2 {
			t.Fatalf("expected apply + rollback SetDestination calls, got %+v", calls)
		}
		if calls[1] != (setDestCall{kind: protocol.DestinationApplePhotos, localDir: "/tmp/old-dir", deviceSubdirs: true}) {
			t.Fatalf("unexpected rollback call: %+v", calls[1])
		}
		if fb.ActiveDestination() != protocol.DestinationApplePhotos || m.activeDest.Peek() != protocol.DestinationApplePhotos {
			t.Fatal("expected active destination rolled back to apple_photos")
		}
	})

	t.Run("confirmApplePhotos rollback", func(t *testing.T) {
		fb := newFakeBackend()
		fb.activeDest = protocol.DestinationLocalFolder
		fb.checkAuthStatus = applephotos.AuthorizationStatusAuthorized
		fb.saveConfigErr = diskErr
		cfg := persistedConfig{
			Destination:     protocol.DestinationLocalFolder,
			LocalFolderPath: "/tmp/old-dir",
			DeviceSubdirs:   true,
		}
		m, tt := newPanelTester(t, fb, cfg, "", now)
		m.confirmApplePhotos(nil)
		tt.Frame()

		calls := fb.snapshotSetDestCalls()
		if len(calls) != 2 {
			t.Fatalf("expected apply + rollback SetDestination calls, got %+v", calls)
		}
		if calls[1] != (setDestCall{kind: protocol.DestinationLocalFolder, localDir: "/tmp/old-dir", deviceSubdirs: true}) {
			t.Fatalf("unexpected rollback call: %+v", calls[1])
		}
		if fb.ActiveDestination() != protocol.DestinationLocalFolder || m.activeDest.Peek() != protocol.DestinationLocalFolder {
			t.Fatal("expected active destination rolled back to local_folder")
		}
	})

	t.Run("toggleDeviceSubdirs rollback", func(t *testing.T) {
		fb := newFakeBackend()
		fb.activeDest = protocol.DestinationLocalFolder
		fb.saveConfigErr = diskErr
		cfg := persistedConfig{
			Destination:     protocol.DestinationApplePhotos, // temp fallback state preserved
			LocalFolderPath: "/tmp/old-dir",
			DeviceSubdirs:   false,
		}
		m, tt := newPanelTester(t, fb, cfg, "", now)
		m.deviceSubdirs.Set(true)
		m.toggleDeviceSubdirs()
		tt.Frame()

		calls := fb.snapshotSetDestCalls()
		if len(calls) != 2 {
			t.Fatalf("expected apply + rollback SetDestination calls, got %+v", calls)
		}
		if calls[1] != (setDestCall{kind: protocol.DestinationLocalFolder, localDir: "/tmp/old-dir", deviceSubdirs: false}) {
			t.Fatalf("unexpected rollback call: %+v", calls[1])
		}
		if m.deviceSubdirs.Peek() != false {
			t.Fatal("expected deviceSubdirs signal reverted to false")
		}
	})
}

func TestStartupTempFallbackNeverOverwritesConfig(t *testing.T) {
	now := time.Unix(1_000_000, 0).UTC()

	cases := []struct {
		name        string
		initDestErr string
		wantBanner  string
	}{
		{
			name:        "explicit reason",
			initDestErr: "Apple 照片初始化失败，已暂用本地文件夹",
			wantBanner:  "Apple 照片初始化失败，已暂用本地文件夹",
		},
		{
			name:        "empty reason falls back to default message",
			initDestErr: "",
			wantBanner:  defaultTempFallbackMessage,
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			fb := newFakeBackend()
			fb.activeDest = protocol.DestinationLocalFolder
			fb.todayCount = 2
			fb.devices = []store.Device{
				{DeviceID: "dev-1", DeviceName: "Pixel 9", LastSeenAt: now},
			}
			cfg := persistedConfig{
				Destination:     protocol.DestinationApplePhotos,
				LocalFolderPath: "/tmp/photosend-fallback",
			}
			m, tt := newPanelTester(t, fb, cfg, tc.initDestErr, now)

			if !tt.HasText("运行中 · 暂用本地文件夹（Apple 照片不可用）") || !tt.HasText(tc.wantBanner) {
				t.Fatalf("missing temp fallback status/banner, texts=%q", tt.Texts())
			}

			// Trigger background event refresh.
			fb.mu.Lock()
			fb.todayCount = 3
			fb.mu.Unlock()
			done := make(chan struct{})
			go func() {
				fb.emit(core.Event{Type: core.EventRecordImported})
				close(done)
			}()
			<-done
			tt.Frame()
			if !tt.HasText("今日同步 3") {
				t.Fatalf("expected refresh to update count: %q", tt.Texts())
			}

			// Open settings, verify fallback notice, open change flow and cancel.
			if err := tt.Click("设置"); err != nil {
				t.Fatalf("click 设置: %v", err)
			}
			tt.Frame()
			if !tt.HasText("当前暂用本地文件夹") || !tt.HasText(tc.wantBanner) {
				t.Fatalf("missing temp fallback notice in settings: %q", tt.Texts())
			}
			if err := tt.Click("更改…"); err != nil {
				t.Fatalf("click 更改…: %v", err)
			}
			if err := tt.Click("取消"); err != nil {
				t.Fatalf("click 取消: %v", err)
			}

			// Expand bottom 高级网络覆盖, modify network hosts and save config.
			tt.Scroll(ui.Point{X: 190, Y: 320}, 0, 500)
			if err := tt.Click("高级网络覆盖"); err != nil {
				t.Fatalf("click 高级网络覆盖: %v", err)
			}
			tt.Frame()
			tt.Scroll(ui.Point{X: 190, Y: 320}, 0, 500)
			m.lanHostDraft.Set("192.168.1.30")
			m.tailscaleHostDraft.Set("100.64.0.10")
			tt.Frame()
			if err := tt.Click("应用地址"); err != nil {
				t.Fatalf("click 应用地址: %v", err)
			}
			tt.Frame()

			// Toggle open at login and return home.
			tt.Scroll(ui.Point{X: 190, Y: 320}, 0, -200)
			if err := tt.Click("开机自启"); err != nil {
				t.Fatalf("click 开机自启: %v", err)
			}
			if err := tt.Click("返回"); err != nil {
				t.Fatalf("click 返回: %v", err)
			}
			tt.Frame()

			// Assert every SaveConfig preserved apple_photos preference.
			saved := fb.snapshotSavedConfigs()
			if len(saved) == 0 {
				t.Fatal("expected SaveConfig to be called when applying hosts")
			}
			for i, sc := range saved {
				if sc.Destination != protocol.DestinationApplePhotos {
					t.Fatalf("SaveConfig[%d].Destination = %q, want apple_photos", i, sc.Destination)
				}
			}
			if m.preferredDest.Peek() != protocol.DestinationApplePhotos || m.activeDest.Peek() != protocol.DestinationLocalFolder {
				t.Fatalf("expected preference=apple_photos and active=local_folder, got pref=%q active=%q",
					m.preferredDest.Peek(), m.activeDest.Peek())
			}
			tt.Advance(3 * time.Second)
		})
	}
}

func TestLongFilenameLayoutBoundsNoOverflowOrOverlap(t *testing.T) {
	now := time.Unix(1_000_000, 0).UTC()
	failedName := "VERY_LONG_FILENAME_20261230_235959_HDR_BURST_001.heic"
	importedName := "PXL_20261230_235959123_NIGHT_SIGHT_PORTRAIT_COVER.jpg"

	fb := newFakeBackend()
	fb.activeDest = protocol.DestinationApplePhotos
	fb.todayCount = 2
	fb.devices = []store.Device{
		{DeviceID: "dev-1", DeviceName: "VERY_LONG_DEVICE_NAME_PIXEL_9_PRO_XL_EDITION", LastSeenAt: now},
	}
	fb.records = []store.SyncRecord{
		{
			ID:           "rec-1",
			Filename:     failedName,
			DeviceName:   "Pixel 9",
			MediaType:    protocol.MediaTypeLivePhotoPair,
			Status:       store.RecordStatusFailed,
			Destination:  protocol.DestinationApplePhotos,
			ErrorMessage: "导入失败：长错误信息应自动换行而非横向撑爆视口",
			UpdatedAt:    now,
		},
		{
			ID:          "rec-2",
			Filename:    importedName,
			DeviceName:  "Pixel 9",
			MediaType:   protocol.MediaTypePhoto,
			Status:      store.RecordStatusImported,
			Destination: protocol.DestinationLocalFolder,
			UpdatedAt:   now,
		},
	}

	cfg := persistedConfig{
		Destination:     protocol.DestinationApplePhotos,
		LocalFolderPath: "/tmp/photosend-dir",
	}
	_, tt := newPanelTester(t, fb, cfg, "", now)

	failedRect, ok := tt.Find(failedName)
	if !ok {
		t.Fatalf("failed filename element not found, texts=%q", tt.Texts())
	}
	retryRect, ok := tt.Find("重试 " + failedName)
	if !ok {
		t.Fatalf("retry button not found, texts=%q", tt.Texts())
	}
	dismissRect, ok := tt.Find("忽略 " + failedName)
	if !ok {
		t.Fatalf("dismiss button not found, texts=%q", tt.Texts())
	}
	if right := failedRect.X + failedRect.W; right > float32(flyoutWidth) {
		t.Errorf("failed filename overflows flyout right edge: rect=%+v right=%.1f > %d", failedRect, right, flyoutWidth)
	}
	if right := retryRect.X + retryRect.W; right > float32(flyoutWidth) {
		t.Errorf("retry button overflows flyout right edge: rect=%+v right=%.1f > %d", retryRect, right, flyoutWidth)
	}
	if right := dismissRect.X + dismissRect.W; right > float32(flyoutWidth) {
		t.Errorf("dismiss button overflows flyout right edge: rect=%+v right=%.1f > %d", dismissRect, right, flyoutWidth)
	}
	if inter := failedRect.Intersect(retryRect); !inter.Empty() {
		t.Errorf("failed filename overlaps retry button: fn=%+v retry=%+v intersect=%+v", failedRect, retryRect, inter)
	}
	if inter := failedRect.Intersect(dismissRect); !inter.Empty() {
		t.Errorf("failed filename overlaps dismiss button: fn=%+v dismiss=%+v intersect=%+v", failedRect, dismissRect, inter)
	}
	if inter := retryRect.Intersect(dismissRect); !inter.Empty() {
		t.Errorf("retry button overlaps dismiss button: retry=%+v dismiss=%+v intersect=%+v", retryRect, dismissRect, inter)
	}
	if retryRect.Y >= dismissRect.Y {
		t.Errorf("expected retry button above dismiss button: retry=%+v dismiss=%+v", retryRect, dismissRect)
	}

	importedRect, ok := tt.Find(importedName)
	if !ok {
		t.Fatalf("imported filename element not found, texts=%q", tt.Texts())
	}
	if right := importedRect.X + importedRect.W; right > float32(flyoutWidth) {
		t.Errorf("imported filename overflows flyout right edge: rect=%+v right=%.1f > %d", importedRect, right, flyoutWidth)
	}

	// Verify long device name in Settings does not overflow or overlap revoke button.
	if err := tt.Click("设置"); err != nil {
		t.Fatalf("click 设置: %v", err)
	}
	tt.Frame()
	tt.Scroll(ui.Point{X: 190, Y: 320}, 0, 500)
	devName := "VERY_LONG_DEVICE_NAME_PIXEL_9_PRO_XL_EDITION"
	devRect, ok := tt.Find(devName)
	if !ok {
		t.Fatalf("device name not found in settings, texts=%q", tt.Texts())
	}
	revokeRect, ok := tt.Find("吊销 " + devName)
	if !ok {
		t.Fatalf("revoke button not found in settings, texts=%q", tt.Texts())
	}
	if right := devRect.X + devRect.W; right > float32(flyoutWidth) {
		t.Errorf("device name overflows flyout right edge: rect=%+v right=%.1f > %d", devRect, right, flyoutWidth)
	}
	if inter := devRect.Intersect(revokeRect); !inter.Empty() {
		t.Errorf("device name overlaps revoke button: dev=%+v revoke=%+v intersect=%+v", devRect, revokeRect, inter)
	}
}

func TestApplePhotosAuthRecheckRaceBlocked(t *testing.T) {
	now := time.Unix(1_000_000, 0).UTC()

	t.Run("settings switch to Apple Photos blocks stale authorized during recheck", func(t *testing.T) {
		fb := newFakeBackend()
		fb.activeDest = protocol.DestinationLocalFolder
		fb.checkAuthStatus = applephotos.AuthorizationStatusAuthorized
		fb.devices = []store.Device{
			{DeviceID: "dev-1", DeviceName: "Pixel 9", LastSeenAt: now},
		}
		cfg := persistedConfig{
			Destination:     protocol.DestinationLocalFolder,
			LocalFolderPath: "/tmp/photosend-dir",
		}
		m, tt := newPanelTester(t, fb, cfg, "", now)

		// Initial attach saw authorized. Now simulate system revoking permission to denied
		// and holding the recheck async work behind a gate.
		fb.mu.Lock()
		fb.checkAuthStatus = applephotos.AuthorizationStatusDenied
		fb.mu.Unlock()

		var pending []func()
		m.runAsync = func(fn func()) {
			pending = append(pending, fn)
		}

		if err := tt.Click("设置"); err != nil {
			t.Fatalf("click 设置: %v", err)
		}
		tt.Frame()
		if err := tt.Click("更改…"); err != nil {
			t.Fatalf("click 更改…: %v", err)
		}
		tt.Frame()

		// Recheck is still in flight: stale "已授权" must be cleared and button must not switch.
		if tt.HasText("照片权限：已授权") {
			t.Fatalf("stale authorized status must be cleared while rechecking: %q", tt.Texts())
		}
		if !tt.HasText("检测中…") {
			t.Fatalf("expected loading indicator while rechecking: %q", tt.Texts())
		}
		_ = tt.Click("确认切换为 Apple 照片")
		tt.Frame()
		// Also verify direct model invocation while loading is blocked.
		m.confirmApplePhotos(nil)
		tt.Frame()

		if calls := fb.snapshotSetDestCalls(); len(calls) != 0 {
			t.Fatalf("SetDestination must not be called while auth recheck is pending: %+v", calls)
		}
		if fb.ActiveDestination() != protocol.DestinationLocalFolder {
			t.Fatalf("active destination changed prematurely: %q", fb.ActiveDestination())
		}

		// Complete pending recheck -> denied.
		for _, fn := range pending {
			fn()
		}
		tt.Frame()
		if !tt.HasText("已拒绝") {
			t.Fatalf("expected denied status after recheck completes: %q", tt.Texts())
		}
		if err := tt.Click("确认切换为 Apple 照片"); err != nil {
			t.Fatalf("click 确认切换为 Apple 照片 after denied: %v", err)
		}
		tt.Frame()
		if calls := fb.snapshotSetDestCalls(); len(calls) != 0 {
			t.Fatalf("SetDestination must remain blocked after denied recheck: %+v", calls)
		}
	})

	t.Run("onboarding switch to Apple Photos blocks stale authorized during recheck", func(t *testing.T) {
		fb := newFakeBackend()
		fb.activeDest = protocol.DestinationLocalFolder
		fb.checkAuthStatus = applephotos.AuthorizationStatusAuthorized
		cfg := persistedConfig{
			Destination:     protocol.DestinationLocalFolder,
			LocalFolderPath: "/tmp/photosend-dir",
		}
		m, tt := newPanelTester(t, fb, cfg, "", now)

		fb.mu.Lock()
		fb.checkAuthStatus = applephotos.AuthorizationStatusDenied
		fb.mu.Unlock()

		var pending []func()
		m.runAsync = func(fn func()) {
			pending = append(pending, fn)
		}

		if err := tt.Click("改为保存到 Apple 照片"); err != nil {
			t.Fatalf("click 改为保存到 Apple 照片: %v", err)
		}
		tt.Frame()

		if !tt.HasText("检测中…") {
			t.Fatalf("expected loading indicator on onboarding recheck: %q", tt.Texts())
		}
		_ = tt.Click("确认改为 Apple 照片")
		tt.Frame()
		if calls := fb.snapshotSetDestCalls(); len(calls) != 0 {
			t.Fatalf("SetDestination must not be called while onboarding auth recheck is pending: %+v", calls)
		}

		for _, fn := range pending {
			fn()
		}
		tt.Frame()
		if !tt.HasText("已拒绝") {
			t.Fatalf("expected denied after onboarding recheck: %q", tt.Texts())
		}
	})
}

func TestDegradedStaticRecordReasonDisplay(t *testing.T) {
	now := time.Unix(1_000_000, 0).UTC()
	cfg := persistedConfig{
		Destination:     protocol.DestinationApplePhotos,
		LocalFolderPath: "/tmp/photosend-dir",
	}

	t.Run("shows degraded reason subline and keeps failed and normal records unchanged", func(t *testing.T) {
		reason := "[assemble_live_photo] MakerApple[17] readback mismatch"
		fb := newFakeBackend()
		fb.activeDest = protocol.DestinationApplePhotos
		fb.todayCount = 2
		fb.devices = []store.Device{
			{DeviceID: "dev-1", DeviceName: "Phone X", LastSeenAt: now},
		}
		fb.records = []store.SyncRecord{
			{
				ID:             "rec-degraded",
				Filename:       "MVIMG_101.jpg",
				DeviceName:     "Phone X",
				MediaType:      protocol.MediaTypeMotionPhoto,
				Status:         store.RecordStatusImported,
				Destination:    protocol.DestinationApplePhotos,
				DegradedStatic: true,
				ErrorMessage:   reason,
				UpdatedAt:      now,
			},
			{
				ID:           "rec-failed",
				Filename:     "LIVE_102.heic",
				DeviceName:   "Phone X",
				MediaType:    protocol.MediaTypeLivePhotoPair,
				Status:       store.RecordStatusFailed,
				Destination:  protocol.DestinationApplePhotos,
				ErrorMessage: "disk full",
				UpdatedAt:    now,
			},
			{
				ID:             "rec-normal",
				Filename:       "IMG_103.jpg",
				DeviceName:     "Phone X",
				MediaType:      protocol.MediaTypePhoto,
				Status:         store.RecordStatusImported,
				Destination:    protocol.DestinationApplePhotos,
				DegradedStatic: false,
				ErrorMessage:   "should not render",
				UpdatedAt:      now,
			},
		}

		_, tt := newPanelTester(t, fb, cfg, "", now)

		wantLine := "降级原因：" + reason
		if !tt.HasText("降级静图") || !tt.HasText(wantLine) {
			t.Fatalf("expected degraded reason line %q, texts=%q", wantLine, tt.Texts())
		}
		rect, ok := tt.Find(wantLine)
		if !ok {
			t.Fatalf("degraded reason element not found, texts=%q", tt.Texts())
		}
		if right := rect.X + rect.W; right > float32(flyoutWidth) {
			t.Errorf("degraded reason overflows flyout right edge: rect=%+v right=%.1f > %d", rect, right, flyoutWidth)
		}
		if !tt.HasText("disk full") || tt.HasText("降级原因：disk full") {
			t.Fatalf("failed record should keep raw error without degrade prefix, texts=%q", tt.Texts())
		}
		if tt.HasText("should not render") || tt.HasText("降级原因：should not render") {
			t.Fatalf("normal imported record must not display error_message, texts=%q", tt.Texts())
		}
	})

	t.Run("omits empty degraded reason subline", func(t *testing.T) {
		fb := newFakeBackend()
		fb.activeDest = protocol.DestinationApplePhotos
		fb.todayCount = 1
		fb.devices = []store.Device{
			{DeviceID: "dev-1", DeviceName: "Phone X", LastSeenAt: now},
		}
		fb.records = []store.SyncRecord{
			{
				ID:             "rec-degraded-empty",
				Filename:       "MVIMG_104.jpg",
				DeviceName:     "Phone X",
				MediaType:      protocol.MediaTypeMotionPhoto,
				Status:         store.RecordStatusImported,
				Destination:    protocol.DestinationApplePhotos,
				DegradedStatic: true,
				ErrorMessage:   "",
				UpdatedAt:      now,
			},
		}

		_, tt := newPanelTester(t, fb, cfg, "", now)
		if !tt.HasText("降级静图") {
			t.Fatalf("expected degraded badge, texts=%q", tt.Texts())
		}
		if tt.HasText("降级原因：") {
			t.Fatalf("must not render empty degraded reason subline, texts=%q", tt.Texts())
		}
	})
}

func TestFailedRecordDismissFlow(t *testing.T) {
	now := time.Unix(1_000_000, 0).UTC()
	cfg := persistedConfig{
		Destination:     protocol.DestinationApplePhotos,
		LocalFolderPath: "/tmp/photosend-dir",
	}

	t.Run("dismiss removes failed card shows notice and keeps degraded record intact", func(t *testing.T) {
		fb := newFakeBackend()
		fb.activeDest = protocol.DestinationApplePhotos
		fb.todayCount = 1
		fb.devices = []store.Device{
			{DeviceID: "dev-1", DeviceName: "Phone X", LastSeenAt: now},
		}
		fb.records = []store.SyncRecord{
			{
				ID:           "rec-fail-1",
				Filename:     "IMG_001.jpg",
				DeviceName:   "Phone X",
				MediaType:    protocol.MediaTypePhoto,
				Status:       store.RecordStatusFailed,
				Destination:  protocol.DestinationApplePhotos,
				ErrorMessage: "写入超时",
				UpdatedAt:    now,
			},
			{
				ID:             "rec-degraded-1",
				Filename:       "MVIMG_002.jpg",
				DeviceName:     "Phone X",
				MediaType:      protocol.MediaTypeMotionPhoto,
				Status:         store.RecordStatusImported,
				Destination:    protocol.DestinationApplePhotos,
				DegradedStatic: true,
				ErrorMessage:   "video track missing",
				UpdatedAt:      now,
			},
		}

		_, tt := newPanelTester(t, fb, cfg, "", now)

		if !tt.HasText("IMG_001.jpg") || !tt.HasText("重试") || !tt.HasText("忽略") {
			t.Fatalf("expected failed record with 重试 and 忽略 buttons, texts=%q", tt.Texts())
		}
		if err := tt.Click("忽略 IMG_001.jpg"); err != nil {
			t.Fatalf("click 忽略 IMG_001.jpg: %v", err)
		}
		tt.Frame()

		if ids := fb.snapshotDismissedIDs(); len(ids) != 1 || ids[0] != "rec-fail-1" {
			t.Fatalf("dismissedIDs=%v, want [rec-fail-1]", ids)
		}
		if !tt.HasText("已忽略失败记录") {
			t.Fatalf("expected notice 已忽略失败记录, texts=%q", tt.Texts())
		}
		if tt.HasText("IMG_001.jpg") || tt.HasText("写入超时") {
			t.Fatalf("expected dismissed failed card removed, texts=%q", tt.Texts())
		}
		if !tt.HasText("MVIMG_002.jpg") || !tt.HasText("降级静图") || !tt.HasText("降级原因：video track missing") {
			t.Fatalf("degraded imported record must remain unaffected, texts=%q", tt.Texts())
		}
		tt.Advance(3 * time.Second)
	})

	t.Run("dismiss error keeps card and displays error banner", func(t *testing.T) {
		fb := newFakeBackend()
		fb.activeDest = protocol.DestinationApplePhotos
		fb.dismissErr = errors.New("database locked")
		fb.devices = []store.Device{
			{DeviceID: "dev-1", DeviceName: "Phone X", LastSeenAt: now},
		}
		fb.records = []store.SyncRecord{
			{
				ID:           "rec-fail-err",
				Filename:     "IMG_003.jpg",
				DeviceName:   "Phone X",
				MediaType:    protocol.MediaTypePhoto,
				Status:       store.RecordStatusFailed,
				Destination:  protocol.DestinationApplePhotos,
				ErrorMessage: "disk full",
				UpdatedAt:    now,
			},
		}

		_, tt := newPanelTester(t, fb, cfg, "", now)
		if err := tt.Click("忽略 IMG_003.jpg"); err != nil {
			t.Fatalf("click 忽略 IMG_003.jpg: %v", err)
		}
		tt.Frame()

		if !tt.HasText("忽略失败：database locked") {
			t.Fatalf("expected dismiss error banner, texts=%q", tt.Texts())
		}
		if !tt.HasText("IMG_003.jpg") || !tt.HasText("disk full") {
			t.Fatalf("failed record must remain visible on dismiss error, texts=%q", tt.Texts())
		}
	})

	t.Run("reentrancy guard disables retry and dismiss during in-flight action", func(t *testing.T) {
		fb := newFakeBackend()
		fb.activeDest = protocol.DestinationApplePhotos
		fb.devices = []store.Device{
			{DeviceID: "dev-1", DeviceName: "Phone X", LastSeenAt: now},
		}
		fb.records = []store.SyncRecord{
			{
				ID:           "rec-fail-a",
				Filename:     "IMG_004.jpg",
				DeviceName:   "Phone X",
				MediaType:    protocol.MediaTypePhoto,
				Status:       store.RecordStatusFailed,
				Destination:  protocol.DestinationApplePhotos,
				ErrorMessage: "err a",
				UpdatedAt:    now,
			},
			{
				ID:           "rec-fail-b",
				Filename:     "IMG_005.jpg",
				DeviceName:   "Phone X",
				MediaType:    protocol.MediaTypePhoto,
				Status:       store.RecordStatusFailed,
				Destination:  protocol.DestinationApplePhotos,
				ErrorMessage: "err b",
				UpdatedAt:    now,
			},
		}

		m, tt := newPanelTester(t, fb, cfg, "", now)

		var pending []func()
		m.runAsync = func(fn func()) {
			pending = append(pending, fn)
		}

		// Start dismissing rec-fail-a and hold async completion.
		if err := tt.Click("忽略 IMG_004.jpg"); err != nil {
			t.Fatalf("click 忽略 IMG_004.jpg: %v", err)
		}
		tt.Frame()
		if !tt.HasText("忽略中…") {
			t.Fatalf("expected 忽略中… while dismissing, texts=%q", tt.Texts())
		}
		// Clicking other row's retry or dismiss while dismissing must be blocked.
		_ = tt.Click("重试 IMG_005.jpg")
		_ = tt.Click("忽略 IMG_005.jpg")
		m.retryRecord(nil, "rec-fail-b")
		m.dismissRecord(nil, "rec-fail-b")
		if len(pending) != 1 {
			t.Fatalf("expected reentrant retry/dismiss blocked, pending=%d want 1", len(pending))
		}

		// Finish dismiss (includes follow-up refresh).
		for len(pending) > 0 {
			fn := pending[0]
			pending = pending[1:]
			fn()
			tt.Frame()
		}
		tt.Frame()
		if tt.HasText("IMG_004.jpg") || !tt.HasText("IMG_005.jpg") {
			t.Fatalf("expected only rec-fail-a removed, texts=%q", tt.Texts())
		}
		if ids := fb.snapshotDismissedIDs(); len(ids) != 1 || ids[0] != "rec-fail-a" {
			t.Fatalf("dismissedIDs=%v, want [rec-fail-a]", ids)
		}
		if len(fb.retriedIDs) != 0 {
			t.Fatalf("retriedIDs=%v, want empty", fb.retriedIDs)
		}

		// Start retrying rec-fail-b and verify dismiss is blocked during retry.
		if err := tt.Click("重试 IMG_005.jpg"); err != nil {
			t.Fatalf("click 重试 IMG_005.jpg: %v", err)
		}
		tt.Frame()
		if !tt.HasText("重试中…") {
			t.Fatalf("expected 重试中… while retrying, texts=%q", tt.Texts())
		}
		_ = tt.Click("忽略 IMG_005.jpg")
		m.dismissRecord(nil, "rec-fail-b")
		if len(pending) != 1 {
			t.Fatalf("expected dismiss blocked during retry, pending=%d want 1", len(pending))
		}
		for len(pending) > 0 {
			fn := pending[0]
			pending = pending[1:]
			fn()
			tt.Frame()
		}
		tt.Advance(3 * time.Second)
	})

	t.Run("background EventRecordDismissed refreshes list", func(t *testing.T) {
		fb := newFakeBackend()
		fb.activeDest = protocol.DestinationApplePhotos
		fb.devices = []store.Device{
			{DeviceID: "dev-1", DeviceName: "Phone X", LastSeenAt: now},
		}
		fb.records = []store.SyncRecord{
			{
				ID:           "rec-fail-bg",
				Filename:     "IMG_006.jpg",
				DeviceName:   "Phone X",
				MediaType:    protocol.MediaTypePhoto,
				Status:       store.RecordStatusFailed,
				Destination:  protocol.DestinationApplePhotos,
				ErrorMessage: "old failure",
				UpdatedAt:    now,
			},
		}

		_, tt := newPanelTester(t, fb, cfg, "", now)
		if !tt.HasText("IMG_006.jpg") {
			t.Fatalf("expected failed record initially visible, texts=%q", tt.Texts())
		}

		fb.mu.Lock()
		fb.records = nil
		fb.mu.Unlock()

		done := make(chan struct{})
		go func() {
			fb.emit(core.Event{
				Type:   core.EventRecordDismissed,
				Record: &store.SyncRecord{ID: "rec-fail-bg"},
			})
			close(done)
		}()
		<-done
		tt.Frame()

		if tt.HasText("IMG_006.jpg") {
			t.Fatalf("expected EventRecordDismissed to refresh and clear card, texts=%q", tt.Texts())
		}
		if !tt.HasText("暂无同步记录") {
			t.Fatalf("expected empty state after last record dismissed, texts=%q", tt.Texts())
		}
	})
}
