package main

import (
	"context"
	_ "embed"
	"errors"
	"fmt"
	"log"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"runtime"
	"sync"
	"time"

	"github.com/badships/photosend/server/internal/core"
	"github.com/badships/photosend/server/internal/protocol"
	"github.com/badships/photosend/server/internal/sink"
	"github.com/badships/photosend/server/internal/staging"
	"github.com/badships/photosend/server/internal/store"
	"github.com/badships/photosend/server/internal/updater"
	"github.com/badships/photosend/server/native/applephotos"
	"github.com/egoist/mygo"
	"github.com/egoist/mygo/ui"
)

//go:embed resources/tray.png
var trayIconPNG []byte

const shutdownTimeout = 10 * time.Second

type liveBackend struct {
	dataDir    string
	engine     *core.Engine
	listenAddr string
	listenPort int
	updater    *updater.Checker
	parentWin  func() *mygo.Window
	quitFn     func()
}

func (b *liveBackend) ListenDisplayAddr() string {
	return b.listenAddr
}

func (b *liveBackend) ListenPort() int {
	return b.listenPort
}

func (b *liveBackend) TodaySyncCount(ctx context.Context) (int, error) {
	return b.engine.TodaySyncCount(ctx)
}

func (b *liveBackend) ListDevices(ctx context.Context) ([]store.Device, error) {
	return b.engine.ListDevices(ctx)
}

func (b *liveBackend) RecentRecords(ctx context.Context, limit int) ([]store.SyncRecord, error) {
	return b.engine.RecentRecords(ctx, limit)
}

func (b *liveBackend) RevokeDevice(ctx context.Context, deviceID string) error {
	return b.engine.RevokeDevice(ctx, deviceID)
}

func (b *liveBackend) RetryFailed(ctx context.Context, recordID string) (store.SyncRecord, error) {
	return b.engine.RetryFailed(ctx, recordID)
}

func (b *liveBackend) DismissFailed(ctx context.Context, recordID string) error {
	return b.engine.DismissFailed(ctx, recordID)
}

func (b *liveBackend) PairingPayload(lanHost, tailscaleHost string, port int) (protocol.PairingPayload, error) {
	return b.engine.PairingPayload(lanHost, tailscaleHost, port)
}

func (b *liveBackend) RotatePairingToken() (string, error) {
	return b.engine.RotatePairingToken()
}

func (b *liveBackend) SetDestination(kind protocol.DestinationKind, localDir string, deviceSubdirs bool) error {
	d, err := buildDestination(kind, localDir, deviceSubdirs)
	if err != nil {
		return err
	}
	return b.engine.SetDestination(d)
}

func (b *liveBackend) ActiveDestination() protocol.DestinationKind {
	return b.engine.DestinationKind()
}

func (b *liveBackend) CheckPhotosAuthorization(ctx context.Context) (applephotos.AuthorizationStatus, error) {
	return sink.CheckApplePhotosAuthorization(ctx)
}

func (b *liveBackend) RequestPhotosAuthorization(ctx context.Context) (applephotos.AuthorizationStatus, error) {
	return sink.RequestApplePhotosAuthorization(ctx)
}

func (b *liveBackend) OpenInFinder(path string) error {
	return openInFinder(path)
}

func (b *liveBackend) DetectHosts(ctx context.Context) (string, string) {
	return detectLANHost(), detectTailscaleHost(ctx)
}

func (b *liveBackend) CheckForUpdate(ctx context.Context, currentVersion string) (updater.Result, error) {
	checker := b.updater
	if checker == nil {
		checker = updater.NewChecker()
	}
	return checker.Check(ctx, currentVersion)
}

func (b *liveBackend) OpenExternalURL(rawURL string) error {
	validated, err := updater.ValidateReleaseURL(rawURL)
	if err != nil {
		return err
	}
	return mygo.Shell.OpenExternal(validated)
}

func (b *liveBackend) Subscribe(fn func(core.Event)) func() {
	return b.engine.Subscribe(fn)
}

func (b *liveBackend) SaveConfig(cfg persistedConfig) error {
	return savePersistedConfig(b.dataDir, cfg)
}

func (b *liveBackend) ChooseFolder(defaultPath string) (string, error) {
	var parent *mygo.Window
	if b.parentWin != nil {
		parent = b.parentWin()
	}
	paths, err := mygo.Dialog.Open(mygo.OpenDialogOptions{
		Parent:            parent,
		Title:             "选择照片保存文件夹",
		DefaultPath:       defaultPath,
		Directory:         true,
		CreateDirectories: true,
	})
	if err != nil {
		return "", err
	}
	if len(paths) == 0 {
		return "", nil
	}
	return paths[0], nil
}

func (b *liveBackend) OpenAtLogin() bool {
	return mygo.App.OpenAtLogin()
}

func (b *liveBackend) SetOpenAtLogin(enabled bool) error {
	return mygo.App.SetOpenAtLogin(enabled)
}

func (b *liveBackend) Quit() {
	if b.quitFn != nil {
		b.quitFn()
	}
}

func buildDestination(kind protocol.DestinationKind, localDir string, deviceSubdirs bool) (sink.Destination, error) {
	switch kind {
	case protocol.DestinationApplePhotos:
		return sink.NewApplePhotosSink()
	case protocol.DestinationLocalFolder:
		return sink.NewLocalFolderSink(localDir, deviceSubdirs)
	default:
		return nil, fmt.Errorf("unsupported destination %q", kind)
	}
}

type receiverApp struct {
	opts          launchOptions
	cfg           persistedConfig
	st            *store.Store
	stagingMgr    *staging.Manager
	engine        *core.Engine
	ln            net.Listener
	cleanupCancel context.CancelFunc
	serveDone     chan error

	shutdownOnce sync.Once

	panelMu sync.Mutex
	tray    *mygo.Tray
	panel   *mygo.Window
	model   *panelModel
}

func startReceiverApp(opts launchOptions) (*receiverApp, error) {
	if err := os.MkdirAll(opts.DataDir, 0o700); err != nil {
		return nil, fmt.Errorf("create data directory: %w", err)
	}

	cfg, err := loadPersistedConfig(opts.DataDir)
	if err != nil {
		return nil, err
	}

	dbPath := filepath.Join(opts.DataDir, "photosend.db")
	st, err := store.Open(dbPath)
	if err != nil {
		return nil, fmt.Errorf("open store: %w", err)
	}

	stagingDir := filepath.Join(opts.DataDir, "staging")
	stMgr, err := staging.NewManager(staging.Options{Dir: stagingDir})
	if err != nil {
		_ = st.Close()
		return nil, fmt.Errorf("init staging manager: %w", err)
	}

	var initDestErr string
	dest, err := buildDestination(cfg.Destination, cfg.LocalFolderPath, cfg.DeviceSubdirs)
	if err != nil {
		if cfg.Destination == protocol.DestinationApplePhotos {
			initDestErr = fmt.Sprintf("Apple 照片不可用（%v），已暂用本地文件夹", err)
			dest, err = sink.NewLocalFolderSink(cfg.LocalFolderPath, cfg.DeviceSubdirs)
		}
		if err != nil {
			_ = st.Close()
			return nil, fmt.Errorf("init destination sink: %w", err)
		}
	}

	engine, err := core.NewEngine(core.Config{
		ReceiverName: opts.ReceiverName,
		Store:        st,
		Staging:      stMgr,
		Destination:  dest,
	})
	if err != nil {
		_ = st.Close()
		return nil, fmt.Errorf("init engine: %w", err)
	}

	ln, err := net.Listen("tcp", opts.ListenAddr)
	if err != nil {
		_ = st.Close()
		return nil, fmt.Errorf("listen on %q: %w", opts.ListenAddr, err)
	}

	tcpAddr, ok := ln.Addr().(*net.TCPAddr)
	if !ok {
		_ = ln.Close()
		_ = st.Close()
		return nil, fmt.Errorf("unexpected listener address type %T", ln.Addr())
	}

	listenDisplay := fmt.Sprintf("0.0.0.0:%d", tcpAddr.Port)
	if tcpAddr.IP != nil && !tcpAddr.IP.IsUnspecified() {
		listenDisplay = ln.Addr().String()
	}

	cleanupCtx, cleanupCancel := context.WithCancel(context.Background())
	stMgr.StartCleanupLoop(cleanupCtx, staging.DefaultCleanupInterval, staging.DefaultOrphanMaxAge)

	serveDone := make(chan error, 1)
	go func() {
		serveDone <- engine.Serve(ln)
	}()

	app := &receiverApp{
		opts:          opts,
		cfg:           cfg,
		st:            st,
		stagingMgr:    stMgr,
		engine:        engine,
		ln:            ln,
		cleanupCancel: cleanupCancel,
		serveDone:     serveDone,
	}

	backend := &liveBackend{
		dataDir:    opts.DataDir,
		engine:     engine,
		listenAddr: listenDisplay,
		listenPort: tcpAddr.Port,
		updater:    updater.NewChecker(),
		parentWin: func() *mygo.Window {
			return app.currentPanel()
		},
		quitFn: func() {
			app.shutdown()
			mygo.App.Quit()
		},
	}

	app.model = newPanelModel(backend, cfg, detectLANHost(), initDestErr)
	return app, nil
}

func (a *receiverApp) shutdown() {
	a.shutdownOnce.Do(func() {
		if a.cleanupCancel != nil {
			a.cleanupCancel()
		}
		if a.engine != nil {
			ctx, cancel := context.WithTimeout(context.Background(), shutdownTimeout)
			_ = a.engine.Shutdown(ctx)
			cancel()
		}
		if a.serveDone != nil {
			select {
			case err := <-a.serveDone:
				if err != nil && !errors.Is(err, http.ErrServerClosed) {
					log.Printf("photosend-mac: server stopped with error: %v", err)
				}
			case <-time.After(shutdownTimeout):
				log.Printf("photosend-mac: timed out waiting for HTTP server shutdown")
			}
		}
		if a.st != nil {
			if err := a.st.Close(); err != nil {
				log.Printf("photosend-mac: close store: %v", err)
			}
		}
		if a.tray != nil {
			a.tray.Destroy()
		}
	})
}

func (a *receiverApp) currentPanel() *mygo.Window {
	a.panelMu.Lock()
	defer a.panelMu.Unlock()
	return a.panel
}

func (a *receiverApp) togglePanel() {
	if p := a.currentPanel(); p != nil {
		p.Close()
		return
	}
	a.openPanel()
}

func (a *receiverApp) openPanel() {
	if p := a.currentPanel(); p != nil {
		p.Show()
		return
	}
	p := mygo.NewFlyout(mygo.FlyoutOptions{
		Tray:      a.tray,
		Placement: mygo.PlacementBottom,
		Gap:       4,
		Width:     flyoutWidth,
		Height:    flyoutHeight,
		Focusable: true,
		Shadow:    true,
		Popover:   true,
		Content:   ui.View(a.model.view),
	})
	a.panelMu.Lock()
	a.panel = p
	a.panelMu.Unlock()
	p.OnClosed(func() {
		a.panelMu.Lock()
		if a.panel == p {
			a.panel = nil
		}
		a.panelMu.Unlock()
	})
}

func (a *receiverApp) ready() {
	var err error
	a.tray, err = mygo.NewTray(mygo.TrayOptions{
		ID:             "photosend-status",
		Icon:           trayIconPNG,
		IconIsTemplate: true,
		ToolTip:        "PhotoSend",
	})
	if err != nil {
		a.shutdown()
		log.Fatalf("photosend-mac: create tray icon: %v", err)
	}

	menu := mygo.NewMenu([]*mygo.MenuItem{
		{Label: "打开状态面板", Click: func(*mygo.MenuItem, *mygo.Window) { a.openPanel() }},
		mygo.Separator(),
		{Label: "退出 PhotoSend", Click: func(*mygo.MenuItem, *mygo.Window) {
			a.shutdown()
			mygo.App.Quit()
		}},
	})

	if runtime.GOOS == "linux" {
		a.tray.SetMenu(menu)
	} else {
		a.tray.OnClick(a.togglePanel)
		a.tray.OnRightClick(func() {
			if p := a.currentPanel(); p != nil {
				p.Close()
			}
			a.tray.SetMenu(menu)
			defer a.tray.SetMenu(nil)
			a.tray.PopUpMenu()
		})
	}

	mygo.App.OnWillQuit(func(*mygo.QuitEvent) {
		a.shutdown()
	})
}

func main() {
	opts, helpRequested, err := parseLaunchOptions(os.Args[1:], os.Getenv, os.Stderr)
	if err != nil {
		fmt.Fprintf(os.Stderr, "photosend-mac: %v\n", err)
		os.Exit(1)
	}
	if helpRequested {
		return
	}

	app, err := startReceiverApp(opts)
	if err != nil {
		fmt.Fprintf(os.Stderr, "photosend-mac: %v\n", err)
		os.Exit(1)
	}

	mygo.App.SetName("PhotoSend")
	mygo.App.SetActivationPolicy(mygo.ActivationPolicyAccessory)
	mygo.App.OnWindowAllClosed(func() {})
	mygo.App.WhenReady(app.ready)

	if err := mygo.App.Run(); err != nil {
		app.shutdown()
		fmt.Fprintf(os.Stderr, "photosend-mac: %v\n", err)
		os.Exit(1)
	}
	app.shutdown()
}
