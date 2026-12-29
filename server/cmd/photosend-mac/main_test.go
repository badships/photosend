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

type fakeBackend struct {
	mu sync.Mutex

	listenAddr  string
	listenPort  int
	activeDest  protocol.DestinationKind
	setDestErr  error
	todayCount  int
	devices     []store.Device
	records     []store.SyncRecord
	token       string
	openAtLogin bool
	chosenDir   string
	savedCfg    persistedConfig
	saveCount   int
	revokedIDs  []string
	retriedIDs  []string
	quitCalled  int
	tokenRot    int

	nextSubID uint64
	subs      map[uint64]func(core.Event)
	unsubCnt  int
}

func newFakeBackend() *fakeBackend {
	return &fakeBackend{
		listenAddr: "0.0.0.0:47831",
		listenPort: 47831,
		activeDest: protocol.DestinationLocalFolder,
		token:      "tok-initial-123456",
		subs:       make(map[uint64]func(core.Event)),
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

func (f *fakeBackend) SetDestination(kind protocol.DestinationKind, _ string, _ bool) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.setDestErr != nil && kind == protocol.DestinationApplePhotos {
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
	f.savedCfg = cfg
	f.saveCount++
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

func TestPanelViewInteractionsAndSignalHygiene(t *testing.T) {
	now := time.Unix(1_000_000, 0).UTC()
	fb := newFakeBackend()
	fb.todayCount = 3
	fb.setDestErr = errors.ErrUnsupported
	fb.chosenDir = "/tmp/photosend-chosen"
	fb.devices = []store.Device{
		{DeviceID: "dev-1", DeviceName: "Pixel 9", LastSeenAt: now},
	}
	fb.records = []store.SyncRecord{
		{
			ID:             "rec-1",
			Filename:       "IMG_001.jpg",
			DeviceName:     "Pixel 9",
			Status:         store.RecordStatusImported,
			Destination:    protocol.DestinationLocalFolder,
			DegradedStatic: true,
			UpdatedAt:      now,
		},
		{
			ID:           "rec-2",
			Filename:     "VID_002.mp4",
			DeviceName:   "Pixel 9",
			Status:       store.RecordStatusFailed,
			Destination:  protocol.DestinationLocalFolder,
			ErrorMessage: "disk full",
			UpdatedAt:    now,
		},
	}

	cfg := persistedConfig{
		Destination:     protocol.DestinationLocalFolder,
		LocalFolderPath: "/tmp/photosend-initial",
		DeviceSubdirs:   false,
	}
	m := newPanelModel(fb, cfg, "192.168.1.20", "Apple 照片不可用，已暂用本地文件夹")
	m.runAsync = func(fn func()) { fn() }

	tt := ui.NewTesterWith(m.view, flyoutWidth, flyoutHeight, ui.TesterOptions{Now: now})
	t.Cleanup(func() {
		tt.Close()
		fb.mu.Lock()
		unsub := fb.unsubCnt
		fb.mu.Unlock()
		if unsub != 1 {
			t.Errorf("expected OnCleanup to unsubscribe once, got %d", unsub)
		}
	})
	tt.Frame()

	// Initial state rendered.
	if !tt.HasText("今日同步 3") || !tt.HasText("0.0.0.0:47831") {
		t.Fatalf("missing header status texts: %q", tt.Texts())
	}
	if !tt.HasText("降级静图") || !tt.HasText("Pixel 9") || !tt.HasText("VID_002.mp4") {
		t.Fatalf("missing expected device/record texts: %q", tt.Texts())
	}

	// Switching to Apple Photos surfaces ErrUnsupported and reverts cleanly.
	if err := tt.Click("Apple 照片"); err != nil {
		t.Fatalf("click Apple 照片: %v", err)
	}
	if !tt.HasText("切换保存位置失败") || m.destIndex.Peek() != destIndexLocalFolder {
		t.Fatalf("expected destination error and revert, idx=%d texts=%q", m.destIndex.Peek(), tt.Texts())
	}

	// Choose folder & toggle device subdirectories.
	if err := tt.Click("选择文件夹"); err != nil {
		t.Fatalf("click 选择文件夹: %v", err)
	}
	tt.Frame()
	if m.localFolderPath.Peek() != "/tmp/photosend-chosen" || !tt.HasText("/tmp/photosend-chosen") {
		t.Fatalf("folder not updated: %q", m.localFolderPath.Peek())
	}
	if err := tt.Click("按设备名称分子目录"); err != nil {
		t.Fatalf("click device subdirs checkbox: %v", err)
	}
	if !fb.savedCfg.DeviceSubdirs {
		t.Fatal("expected DeviceSubdirs persisted as true")
	}

	// Copy pairing JSON & rotate token.
	initialJSON := m.pairingJSON.Peek()
	if err := tt.Click("复制配对 JSON"); err != nil {
		t.Fatalf("click 复制配对 JSON: %v", err)
	}
	if tt.Clipboard() != initialJSON {
		t.Fatalf("clipboard=%q, want %q", tt.Clipboard(), initialJSON)
	}
	if err := tt.Click("刷新配对码"); err != nil {
		t.Fatalf("click 刷新配对码: %v", err)
	}
	if m.pairingJSON.Peek() == initialJSON {
		t.Fatal("expected pairing JSON to change after token rotation")
	}

	// Host validation: reject public IP, accept Tailscale IP.
	if err := tt.Click("LAN 地址"); err != nil {
		t.Fatalf("focus LAN 地址: %v", err)
	}
	tt.Type("198.51.100.1")
	if err := tt.Click("应用地址"); err != nil {
		t.Fatalf("click 应用地址 (invalid): %v", err)
	}
	if !tt.HasText("局域网地址无效") {
		t.Fatalf("expected LAN host validation error, texts=%q", tt.Texts())
	}
	m.lanHostDraft.Set("192.168.1.30")
	m.tailscaleHostDraft.Set("100.64.0.10")
	tt.Frame()
	if err := tt.Click("应用地址"); err != nil {
		t.Fatalf("click 应用地址 (valid): %v", err)
	}
	if !strings.Contains(m.pairingJSON.Peek(), `"lan_host":"192.168.1.30"`) ||
		!strings.Contains(m.pairingJSON.Peek(), `"tailscale_host":"100.64.0.10"`) {
		t.Fatalf("updated hosts missing in pairing JSON: %s", m.pairingJSON.Peek())
	}

	// Scroll down to reach recent records inside the ScrollView, then retry failed item.
	tt.Scroll(ui.Point{X: 190, Y: 300}, 0, 600)
	if err := tt.Click("重试 VID_002.mp4"); err != nil {
		t.Fatalf("click 重试: %v", err)
	}
	tt.Frame()
	if len(fb.retriedIDs) != 1 || fb.retriedIDs[0] != "rec-2" {
		t.Fatalf("retriedIDs=%v, want [rec-2]", fb.retriedIDs)
	}
	if !tt.HasText("今日同步 4") {
		t.Fatalf("expected today count to increment to 4, texts=%q", tt.Texts())
	}
	if tt.HasText("失败") || tt.HasText("disk full") {
		t.Fatalf("expected retried record row to transition out of failed state, texts=%q", tt.Texts())
	}

	// Engine event pushed from background goroutine updates UI safely via c.Post.
	fb.mu.Lock()
	fb.todayCount = 7
	fb.mu.Unlock()
	done := make(chan struct{})
	go func() {
		fb.emit(core.Event{Type: core.EventRecordImported})
		close(done)
	}()
	<-done
	tt.Frame()
	if !tt.HasText("今日同步 7") {
		t.Fatalf("expected background event to refresh count to 7, texts=%q", tt.Texts())
	}

	// Revoke device removes it from active list.
	if err := tt.Click("吊销 Pixel 9"); err != nil {
		t.Fatalf("click 吊销: %v", err)
	}
	tt.Frame()
	if len(fb.revokedIDs) != 1 || fb.revokedIDs[0] != "dev-1" {
		t.Fatalf("revokedIDs=%v, want [dev-1]", fb.revokedIDs)
	}
	if !tt.HasText("暂无已配对设备") {
		t.Fatalf("expected empty devices placeholder after revoke, texts=%q", tt.Texts())
	}

	// Open-at-login toggle & Quit button.
	if err := tt.Click("开机自启"); err != nil {
		t.Fatalf("click 开机自启: %v", err)
	}
	if !fb.OpenAtLogin() {
		t.Fatal("expected OpenAtLogin to become true")
	}
	if err := tt.Click("退出"); err != nil {
		t.Fatalf("click 退出: %v", err)
	}
	if fb.quitCalled != 1 {
		t.Fatalf("quitCalled=%d, want 1", fb.quitCalled)
	}

	// Advance virtual clock to settle transient notices/toasts.
	tt.Advance(3 * time.Second)

	if u := tt.Untracked(); len(u) > 0 {
		t.Errorf("untracked signal reads: %v", u)
	}
	if se := tt.StaticEffects(); len(se) > 0 {
		t.Errorf("static effects: %v", se)
	}
}
