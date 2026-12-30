package main

import (
	"context"
	"errors"
	"strings"
	"sync"
	"time"

	"github.com/badships/photosend/server/internal/core"
	"github.com/badships/photosend/server/internal/protocol"
	"github.com/badships/photosend/server/internal/store"
	"github.com/badships/photosend/server/internal/updater"
	"github.com/badships/photosend/server/native/applephotos"
	"github.com/egoist/mygo/ui"
)

const (
	recentRecordsLimit = 20

	onboardingStepDestination = 1
	onboardingStepPair        = 2

	defaultTempFallbackMessage = "Apple 照片当前不可用，已暂用本地文件夹接收（不会覆写您的默认偏好）"
	updateRetryCooldown        = 10 * time.Minute
)

type updateStatusKind int

const (
	updateStatusNone updateStatusKind = iota
	updateStatusAvailable
	updateStatusUpToDate
	updateStatusError
)

type panelRoute int

const (
	routeHome panelRoute = iota
	routePairDevice
	routeSettings
)

type destEditMode int

const (
	destEditNone destEditMode = iota
	destEditToLocalFolder
	destEditToApplePhotos
	destEditLocalFolderPath
)

// receiverBackend abstracts the receiver core engine and desktop services so
// the menu bar view can be exercised headlessly with ui.NewTester.
type receiverBackend interface {
	ListenDisplayAddr() string
	ListenPort() int
	TodaySyncCount(ctx context.Context) (int, error)
	ListDevices(ctx context.Context) ([]store.Device, error)
	RecentRecords(ctx context.Context, limit int) ([]store.SyncRecord, error)
	RevokeDevice(ctx context.Context, deviceID string) error
	RetryFailed(ctx context.Context, recordID string) (store.SyncRecord, error)
	DismissFailed(ctx context.Context, recordID string) error
	PairingPayload(lanHost, tailscaleHost string, port int) (protocol.PairingPayload, error)
	RotatePairingToken() (string, error)
	SetDestination(kind protocol.DestinationKind, localDir string, deviceSubdirs bool) error
	ActiveDestination() protocol.DestinationKind
	CheckPhotosAuthorization(ctx context.Context) (applephotos.AuthorizationStatus, error)
	RequestPhotosAuthorization(ctx context.Context) (applephotos.AuthorizationStatus, error)
	OpenInFinder(path string) error
	DetectHosts(ctx context.Context) (lanHost, tailscaleHost string)
	CheckForUpdate(ctx context.Context, currentVersion string) (updater.Result, error)
	OpenExternalURL(rawURL string) error
	Subscribe(fn func(core.Event)) func()

	SaveConfig(cfg persistedConfig) error
	ChooseFolder(defaultPath string) (string, error)
	OpenAtLogin() bool
	SetOpenAtLogin(enabled bool) error
	Quit()
}

type stateSnapshot struct {
	todayCount int
	devices    []store.Device
	records    []store.SyncRecord
}

type panelModel struct {
	backend receiverBackend

	hostMu      sync.Mutex
	detectedLAN string
	detectedTS  string

	// runAsync runs blocking work off the main thread in production and can be
	// overridden to run synchronously in deterministic unit tests.
	runAsync func(fn func())

	// nowFn returns the current time for update throttling and can be
	// overridden in deterministic unit tests.
	nowFn func() time.Time

	cfgMu sync.Mutex
	cfg   persistedConfig

	genMu      sync.Mutex
	refreshGen uint64
	authGen    uint64
	detectGen  uint64
	updateGen  uint64

	updateMu           sync.Mutex
	autoUpdateInFlight bool
	lastAutoAttemptAt  time.Time

	// UI signals (read/written on main thread only).
	route                       *ui.Signal[panelRoute]
	onboardingStep              *ui.Signal[int]
	advancedNetExpanded         *ui.Signal[bool]
	settingsAdvancedNetExpanded *ui.Signal[bool]

	preferredDest     *ui.Signal[protocol.DestinationKind]
	activeDest        *ui.Signal[protocol.DestinationKind]
	fallbackReason    *ui.Signal[string]
	destEditMode      *ui.Signal[destEditMode]
	pendingFolderPath *ui.Signal[string]
	destActionErr     *ui.Signal[string]

	photosAuthStatus  *ui.Signal[applephotos.AuthorizationStatus]
	photosAuthErr     *ui.Signal[string]
	photosAuthLoading *ui.Signal[bool]

	todayCount             *ui.Signal[int]
	localFolderPath        *ui.Signal[string]
	deviceSubdirs          *ui.Signal[bool]
	lanHostDraft           *ui.Signal[string]
	tailscaleHostDraft     *ui.Signal[string]
	effectiveLANHost       *ui.Signal[string]
	effectiveTailscaleHost *ui.Signal[string]
	pairingJSON            *ui.Signal[string]
	qrImage                *ui.Signal[ui.ImageSource]
	devices                *ui.Signal[[]store.Device]
	records                *ui.Signal[[]store.SyncRecord]
	retryingID             *ui.Signal[string]
	dismissingID           *ui.Signal[string]
	errorMsg               *ui.Signal[string]
	noticeMsg              *ui.Signal[string]
	openAtLogin            *ui.Signal[bool]

	updateAvailable     *ui.Signal[bool]
	updateLatestVersion *ui.Signal[string]
	updateReleaseURL    *ui.Signal[string]
	updateSummary       *ui.Signal[string]
	updateChecking      *ui.Signal[bool]
	updateStatusKind    *ui.Signal[updateStatusKind]
	updateStatusMsg     *ui.Signal[string]
}

func newPanelModel(backend receiverBackend, cfg persistedConfig, detectedLAN, initDestErr string) *panelModel {
	if strings.TrimSpace(detectedLAN) == "" {
		detectedLAN = defaultFallbackLANHost
	}
	if cfg.Destination == "" {
		cfg.Destination = protocol.DestinationApplePhotos
	}
	activeDest := backend.ActiveDestination()
	effectiveLAN := cfg.LANHost
	if effectiveLAN == "" {
		effectiveLAN = detectedLAN
	}

	m := &panelModel{
		backend:                     backend,
		detectedLAN:                 detectedLAN,
		runAsync:                    func(fn func()) { go fn() },
		nowFn:                       time.Now,
		cfg:                         cfg,
		route:                       ui.NewSignal(routeHome),
		onboardingStep:              ui.NewSignal(onboardingStepDestination),
		advancedNetExpanded:         ui.NewSignal(false),
		settingsAdvancedNetExpanded: ui.NewSignal(false),
		preferredDest:               ui.NewSignal(cfg.Destination),
		activeDest:                  ui.NewSignal(activeDest),
		fallbackReason:              ui.NewSignal(initDestErr),
		destEditMode:                ui.NewSignal(destEditNone),
		pendingFolderPath:           ui.NewSignal(resolveFolderDraft(cfg.LocalFolderPath)),
		destActionErr:               ui.NewSignal(""),
		photosAuthStatus:            ui.NewSignal[applephotos.AuthorizationStatus](""),
		photosAuthErr:               ui.NewSignal(""),
		photosAuthLoading:           ui.NewSignal(false),
		todayCount:                  ui.NewSignal(0),
		localFolderPath:             ui.NewSignal(cfg.LocalFolderPath),
		deviceSubdirs:               ui.NewSignal(cfg.DeviceSubdirs),
		lanHostDraft:                ui.NewSignal(cfg.LANHost),
		tailscaleHostDraft:          ui.NewSignal(cfg.TailscaleHost),
		effectiveLANHost:            ui.NewSignal(effectiveLAN),
		effectiveTailscaleHost:      ui.NewSignal(cfg.TailscaleHost),
		pairingJSON:                 ui.NewSignal(""),
		qrImage:                     ui.NewSignal[ui.ImageSource](nil),
		devices:                     ui.NewSignalFunc([]store.Device{}, equalDeviceSlices),
		records:                     ui.NewSignalFunc([]store.SyncRecord{}, equalRecordSlices),
		retryingID:                  ui.NewSignal(""),
		dismissingID:                ui.NewSignal(""),
		errorMsg:                    ui.NewSignal(""),
		noticeMsg:                   ui.NewSignal(""),
		openAtLogin:                 ui.NewSignal(false),
		updateAvailable:             ui.NewSignal(false),
		updateLatestVersion:         ui.NewSignal(""),
		updateReleaseURL:            ui.NewSignal(""),
		updateSummary:               ui.NewSignal(""),
		updateChecking:              ui.NewSignal(false),
		updateStatusKind:            ui.NewSignal(updateStatusNone),
		updateStatusMsg:             ui.NewSignal(""),
	}
	m.rebuildPairingQRSync()
	return m
}

func destinationLabel(kind protocol.DestinationKind) string {
	if kind == protocol.DestinationLocalFolder {
		return "本地文件夹"
	}
	return "Apple 照片"
}

func destinationDescription(kind protocol.DestinationKind) string {
	if kind == protocol.DestinationLocalFolder {
		return "将照片和视频保存为本机可见目录中的文件"
	}
	return "自动导入系统照片图库并同步至 iCloud"
}

func mediaTypeLabel(mt protocol.MediaType) string {
	switch mt {
	case protocol.MediaTypePhoto:
		return "照片"
	case protocol.MediaTypeVideo:
		return "视频"
	case protocol.MediaTypeMotionPhoto:
		return "动态照片"
	case protocol.MediaTypeLivePhotoPair:
		return "实况照片"
	default:
		return string(mt)
	}
}

func formatPhotosAuthErr(err error) string {
	if err == nil {
		return ""
	}
	if errors.Is(err, errors.ErrUnsupported) {
		return "当前环境不支持"
	}
	return "检测照片权限失败：" + err.Error()
}

func photosAuthStatusText(status applephotos.AuthorizationStatus, errText string, loading bool) string {
	if errText != "" {
		return errText
	}
	if loading && status == "" {
		return "检测中…"
	}
	switch status {
	case applephotos.AuthorizationStatusAuthorized:
		return "已授权"
	case applephotos.AuthorizationStatusLimited:
		return "部分照片权限可用"
	case applephotos.AuthorizationStatusNotDetermined:
		return "未授权"
	case applephotos.AuthorizationStatusDenied:
		return "已拒绝"
	case applephotos.AuthorizationStatusRestricted:
		return "受系统限制"
	default:
		return "未检测"
	}
}

func isPhotosAuthReady(status applephotos.AuthorizationStatus, errText string) bool {
	if errText != "" {
		return false
	}
	return status == applephotos.AuthorizationStatusAuthorized ||
		status == applephotos.AuthorizationStatusLimited
}

func resolveFolderDraft(configured string) string {
	if trimmed := strings.TrimSpace(configured); trimmed != "" {
		return trimmed
	}
	return defaultLocalFolderPath("")
}

func equalDeviceSlices(a, b []store.Device) bool {
	if len(a) != len(b) {
		return false
	}
	for i := range a {
		if a[i].DeviceID != b[i].DeviceID ||
			a[i].DeviceName != b[i].DeviceName ||
			!a[i].LastSeenAt.Equal(b[i].LastSeenAt) {
			return false
		}
		if (a[i].RevokedAt == nil) != (b[i].RevokedAt == nil) {
			return false
		}
		if a[i].RevokedAt != nil && !a[i].RevokedAt.Equal(*b[i].RevokedAt) {
			return false
		}
	}
	return true
}

func equalRecordSlices(a, b []store.SyncRecord) bool {
	if len(a) != len(b) {
		return false
	}
	for i := range a {
		if a[i].ID != b[i].ID ||
			a[i].Filename != b[i].Filename ||
			a[i].DeviceName != b[i].DeviceName ||
			a[i].MediaType != b[i].MediaType ||
			a[i].Status != b[i].Status ||
			a[i].Destination != b[i].Destination ||
			a[i].DegradedStatic != b[i].DegradedStatic ||
			a[i].ErrorMessage != b[i].ErrorMessage ||
			!a[i].UpdatedAt.Equal(b[i].UpdatedAt) {
			return false
		}
	}
	return true
}

func filterActiveDevices(all []store.Device) []store.Device {
	active := make([]store.Device, 0, len(all))
	for _, d := range all {
		if d.RevokedAt == nil {
			active = append(active, d)
		}
	}
	return active
}

func (m *panelModel) snapshotConfig() persistedConfig {
	m.cfgMu.Lock()
	defer m.cfgMu.Unlock()
	return m.cfg
}

func (m *panelModel) setConfig(cfg persistedConfig) {
	m.cfgMu.Lock()
	m.cfg = cfg
	m.cfgMu.Unlock()
}

func (m *panelModel) nextRefreshGen() uint64 {
	m.genMu.Lock()
	m.refreshGen++
	gen := m.refreshGen
	m.genMu.Unlock()
	return gen
}

func (m *panelModel) isLatestRefreshGen(gen uint64) bool {
	m.genMu.Lock()
	latest := m.refreshGen
	m.genMu.Unlock()
	return gen == latest
}

func (m *panelModel) nextAuthGen() uint64 {
	m.genMu.Lock()
	m.authGen++
	gen := m.authGen
	m.genMu.Unlock()
	return gen
}

func (m *panelModel) isLatestAuthGen(gen uint64) bool {
	m.genMu.Lock()
	latest := m.authGen
	m.genMu.Unlock()
	return gen == latest
}

func (m *panelModel) nextDetectGen() uint64 {
	m.genMu.Lock()
	m.detectGen++
	gen := m.detectGen
	m.genMu.Unlock()
	return gen
}

func (m *panelModel) isLatestDetectGen(gen uint64) bool {
	m.genMu.Lock()
	latest := m.detectGen
	m.genMu.Unlock()
	return gen == latest
}

func (m *panelModel) nextUpdateGen() uint64 {
	m.genMu.Lock()
	m.updateGen++
	gen := m.updateGen
	m.genMu.Unlock()
	return gen
}

func (m *panelModel) isLatestUpdateGen(gen uint64) bool {
	m.genMu.Lock()
	latest := m.updateGen
	m.genMu.Unlock()
	return gen == latest
}

func (m *panelModel) snapshotDetectedHosts() (lan, ts string) {
	m.hostMu.Lock()
	lan = m.detectedLAN
	ts = m.detectedTS
	m.hostMu.Unlock()
	return lan, ts
}

func (m *panelModel) setDetectedHosts(lan, ts string) {
	lan = strings.TrimSpace(lan)
	if lan == "" {
		lan = defaultFallbackLANHost
	}
	ts = strings.TrimSpace(ts)
	m.hostMu.Lock()
	m.detectedLAN = lan
	m.detectedTS = ts
	m.hostMu.Unlock()
}

func (m *panelModel) now() time.Time {
	if m.nowFn != nil {
		return m.nowFn()
	}
	return time.Now()
}

// isTempFallback reports whether runtime active destination is local_folder
// while the user's persisted preference remains apple_photos. Read inside reactive closures.
func (m *panelModel) isTempFallback() bool {
	return m.preferredDest.Get() == protocol.DestinationApplePhotos &&
		m.activeDest.Get() == protocol.DestinationLocalFolder
}

func (m *panelModel) tempFallbackText() string {
	if reason := strings.TrimSpace(m.fallbackReason.Get()); reason != "" {
		return reason
	}
	return defaultTempFallbackMessage
}

// attach binds the model to the active UI context, loads initial state,
// checks Photos authorization, refreshes detected network hosts, triggers
// a rate-limited silent update check, and subscribes to receiver engine events.
func (m *panelModel) attach(c *ui.Context) {
	m.refresh(c, false)
	m.checkPhotosAuth(c)
	m.detectHostsAsync(c)
	m.maybeAutoCheckUpdate(c)

	unsub := m.backend.Subscribe(func(ev core.Event) {
		c.Post(func() {
			m.refresh(c, ev.Type == core.EventDevicePaired)
		})
	})
	ui.OnCleanup(unsub)
}

func (m *panelModel) refresh(c *ui.Context, pairedEvent bool) {
	gen := m.nextRefreshGen()
	m.runAsync(func() {
		ctx := context.Background()
		today, errCount := m.backend.TodaySyncCount(ctx)
		allDevices, errDev := m.backend.ListDevices(ctx)
		records, errRec := m.backend.RecentRecords(ctx, recentRecordsLimit)

		var errs []string
		if errCount != nil {
			errs = append(errs, errCount.Error())
		}
		if errDev != nil {
			errs = append(errs, errDev.Error())
		}
		if errRec != nil {
			errs = append(errs, errRec.Error())
		}
		snap := stateSnapshot{
			todayCount: today,
			devices:    filterActiveDevices(allDevices),
			records:    records,
		}
		c.Post(func() {
			if !m.isLatestRefreshGen(gen) {
				return
			}
			cfg := m.snapshotConfig()
			prevCount := len(m.devices.Peek())
			m.todayCount.Set(snap.todayCount)
			m.devices.Set(snap.devices)
			m.records.Set(snap.records)
			// Never overwrite persisted preferredDest with runtime ActiveDestination().
			m.preferredDest.Set(cfg.Destination)
			m.activeDest.Set(m.backend.ActiveDestination())
			m.localFolderPath.Set(cfg.LocalFolderPath)
			m.deviceSubdirs.Set(cfg.DeviceSubdirs)
			m.openAtLogin.Set(m.backend.OpenAtLogin())
			if len(errs) > 0 {
				m.setError("刷新状态失败：" + strings.Join(errs, "；"))
			}

			newCount := len(snap.devices)
			route := m.route.Peek()
			if route == routePairDevice && (pairedEvent || (prevCount == 0 && newCount > 0)) && newCount > 0 {
				m.route.Set(routeHome)
				m.destEditMode.Set(destEditNone)
				m.destActionErr.Set("")
				m.advancedNetExpanded.Set(false)
				m.settingsAdvancedNetExpanded.Set(false)
				m.errorMsg.Set("")
				m.showNotice(c, "配对成功")
			} else if route == routeHome && prevCount == 0 && newCount > 0 {
				m.destEditMode.Set(destEditNone)
				m.destActionErr.Set("")
				m.onboardingStep.Set(onboardingStepDestination)
				if pairedEvent {
					m.errorMsg.Set("")
					m.showNotice(c, "配对成功")
				}
			}
		})
	})
}

func (m *panelModel) checkPhotosAuth(c *ui.Context) {
	gen := m.nextAuthGen()
	m.photosAuthStatus.Set("")
	m.photosAuthErr.Set("")
	m.photosAuthLoading.Set(true)
	m.runAsync(func() {
		status, err := m.backend.CheckPhotosAuthorization(context.Background())
		c.Post(func() {
			if !m.isLatestAuthGen(gen) {
				return
			}
			m.photosAuthLoading.Set(false)
			if err != nil {
				m.photosAuthStatus.Set("")
				m.photosAuthErr.Set(formatPhotosAuthErr(err))
				return
			}
			m.photosAuthErr.Set("")
			m.photosAuthStatus.Set(status)
			if isPhotosAuthReady(status, "") {
				m.destActionErr.Set("")
			}
		})
	})
}

func (m *panelModel) requestPhotosAuth(c *ui.Context) {
	gen := m.nextAuthGen()
	m.photosAuthStatus.Set("")
	m.photosAuthErr.Set("")
	m.photosAuthLoading.Set(true)
	m.destActionErr.Set("")
	m.runAsync(func() {
		status, err := m.backend.RequestPhotosAuthorization(context.Background())
		c.Post(func() {
			if !m.isLatestAuthGen(gen) {
				return
			}
			m.photosAuthLoading.Set(false)
			if err != nil {
				m.photosAuthStatus.Set("")
				m.photosAuthErr.Set(formatPhotosAuthErr(err))
				return
			}
			m.photosAuthErr.Set("")
			m.photosAuthStatus.Set(status)
			if isPhotosAuthReady(status, "") {
				m.destActionErr.Set("")
			}
		})
	})
}

func (m *panelModel) detectHostsAsync(c *ui.Context) {
	gen := m.nextDetectGen()
	m.runAsync(func() {
		lan, ts := m.backend.DetectHosts(context.Background())
		c.Post(func() {
			if !m.isLatestDetectGen(gen) {
				return
			}
			m.setDetectedHosts(lan, ts)
			m.rebuildPairingQRSync()
		})
	})
}

func (m *panelModel) rebuildPairingQRSync() {
	cfg := m.snapshotConfig()
	detLAN, detTS := m.snapshotDetectedHosts()
	lan := strings.TrimSpace(cfg.LANHost)
	if lan == "" {
		lan = strings.TrimSpace(detLAN)
	}
	if lan == "" {
		lan = defaultFallbackLANHost
	}
	ts := strings.TrimSpace(cfg.TailscaleHost)
	if ts == "" {
		ts = strings.TrimSpace(detTS)
	}
	payload, err := m.backend.PairingPayload(lan, ts, m.backend.ListenPort())
	if err != nil {
		m.setError("生成配对信息失败：" + err.Error())
		return
	}
	encoded, pngBytes, err := encodePairingQR(payload, defaultQRCodeSize)
	if err != nil {
		m.setError("生成配对二维码失败：" + err.Error())
		return
	}
	img, err := decodeQRImage(pngBytes)
	if err != nil {
		m.setError("解码配对二维码失败：" + err.Error())
		return
	}
	m.effectiveLANHost.Set(lan)
	m.effectiveTailscaleHost.Set(ts)
	m.pairingJSON.Set(string(encoded))
	m.qrImage.Set(img)
}

func (m *panelModel) openPairDevice(c *ui.Context) {
	m.destEditMode.Set(destEditNone)
	m.destActionErr.Set("")
	m.advancedNetExpanded.Set(false)
	m.route.Set(routePairDevice)
	m.rebuildPairingQRSync()
	m.detectHostsAsync(c)
}

func (m *panelModel) openSettings() {
	m.destEditMode.Set(destEditNone)
	m.destActionErr.Set("")
	m.settingsAdvancedNetExpanded.Set(false)
	m.route.Set(routeSettings)
}

func (m *panelModel) goHome(c *ui.Context) {
	m.destEditMode.Set(destEditNone)
	m.destActionErr.Set("")
	m.advancedNetExpanded.Set(false)
	m.settingsAdvancedNetExpanded.Set(false)
	m.route.Set(routeHome)
	if len(m.devices.Peek()) == 0 {
		m.onboardingStep.Set(onboardingStepDestination)
		m.checkPhotosAuth(c)
	}
}

func (m *panelModel) goOnboardingStep(c *ui.Context, step int) {
	m.destEditMode.Set(destEditNone)
	m.destActionErr.Set("")
	m.onboardingStep.Set(step)
	if step == onboardingStepDestination {
		m.checkPhotosAuth(c)
	}
	if step == onboardingStepPair {
		m.advancedNetExpanded.Set(false)
		m.rebuildPairingQRSync()
		m.detectHostsAsync(c)
	}
}

func (m *panelModel) beginEditToLocalFolder() {
	cfg := m.snapshotConfig()
	m.pendingFolderPath.Set(resolveFolderDraft(cfg.LocalFolderPath))
	m.destActionErr.Set("")
	m.destEditMode.Set(destEditToLocalFolder)
}

func (m *panelModel) beginEditLocalFolderPath() {
	cfg := m.snapshotConfig()
	m.pendingFolderPath.Set(resolveFolderDraft(cfg.LocalFolderPath))
	m.destActionErr.Set("")
	m.destEditMode.Set(destEditLocalFolderPath)
}

func (m *panelModel) beginEditToApplePhotos(c *ui.Context) {
	m.destActionErr.Set("")
	m.destEditMode.Set(destEditToApplePhotos)
	m.checkPhotosAuth(c)
}

func (m *panelModel) beginChangeDestination(c *ui.Context) {
	if m.snapshotConfig().Destination == protocol.DestinationApplePhotos {
		m.beginEditToLocalFolder()
		return
	}
	m.beginEditToApplePhotos(c)
}

func (m *panelModel) cancelDestEdit() {
	cfg := m.snapshotConfig()
	m.pendingFolderPath.Set(resolveFolderDraft(cfg.LocalFolderPath))
	m.destActionErr.Set("")
	m.destEditMode.Set(destEditNone)
}

func (m *panelModel) chooseFolderDraft(c *ui.Context) {
	defaultPath := m.pendingFolderPath.Peek()
	m.runAsync(func() {
		chosen, err := m.backend.ChooseFolder(defaultPath)
		if err != nil {
			c.Post(func() {
				m.destActionErr.Set("选择文件夹失败：" + err.Error())
			})
			return
		}
		chosen = strings.TrimSpace(chosen)
		if chosen == "" {
			return
		}
		// Only update draft; do not call SetDestination or SaveConfig until confirmed.
		c.Post(func() {
			m.destActionErr.Set("")
			m.pendingFolderPath.Set(chosen)
		})
	})
}

func (m *panelModel) confirmLocalFolder(c *ui.Context, pathOnly bool) {
	chosen := strings.TrimSpace(m.pendingFolderPath.Peek())
	if chosen == "" {
		m.destActionErr.Set("请先选择有效的本地文件夹")
		return
	}
	cfg := m.snapshotConfig()
	prevActive := m.backend.ActiveDestination()
	prevLocalDir := cfg.LocalFolderPath
	prevSubdirs := cfg.DeviceSubdirs
	if err := m.backend.SetDestination(protocol.DestinationLocalFolder, chosen, cfg.DeviceSubdirs); err != nil {
		m.destActionErr.Set("切换本地文件夹失败：" + err.Error())
		m.activeDest.Set(m.backend.ActiveDestination())
		return
	}
	cfg.Destination = protocol.DestinationLocalFolder
	cfg.LocalFolderPath = chosen
	if err := m.backend.SaveConfig(cfg); err != nil {
		_ = m.backend.SetDestination(prevActive, prevLocalDir, prevSubdirs)
		m.activeDest.Set(m.backend.ActiveDestination())
		m.destActionErr.Set("保存配置失败：" + err.Error())
		return
	}
	m.setConfig(cfg)
	m.preferredDest.Set(protocol.DestinationLocalFolder)
	m.activeDest.Set(protocol.DestinationLocalFolder)
	m.localFolderPath.Set(chosen)
	m.pendingFolderPath.Set(chosen)
	m.fallbackReason.Set("")
	m.destActionErr.Set("")
	m.destEditMode.Set(destEditNone)
	m.errorMsg.Set("")
	if pathOnly {
		m.showNotice(c, "已更改本地文件夹目录")
	} else {
		m.showNotice(c, "已切换为本地文件夹")
	}
}

func (m *panelModel) confirmApplePhotos(c *ui.Context) {
	if m.photosAuthLoading.Peek() {
		m.destActionErr.Set("正在检测照片权限，请稍候完成后再确认")
		return
	}
	authErr := m.photosAuthErr.Peek()
	authStatus := m.photosAuthStatus.Peek()
	if authErr != "" {
		m.destActionErr.Set("无法切换为 Apple 照片：" + authErr)
		return
	}
	switch authStatus {
	case applephotos.AuthorizationStatusAuthorized, applephotos.AuthorizationStatusLimited:
		// Ready to switch.
	case applephotos.AuthorizationStatusNotDetermined:
		m.destActionErr.Set("请先点击「请求照片权限」并完成授权")
		return
	case applephotos.AuthorizationStatusDenied, applephotos.AuthorizationStatusRestricted:
		m.destActionErr.Set("未获得照片权限，请在「系统设置 → 隐私与安全性 → 照片」中授权后重新检测")
		return
	default:
		m.destActionErr.Set("照片权限尚未就绪，请先重新检测权限")
		return
	}

	cfg := m.snapshotConfig()
	prevActive := m.backend.ActiveDestination()
	prevLocalDir := cfg.LocalFolderPath
	prevSubdirs := cfg.DeviceSubdirs
	if err := m.backend.SetDestination(protocol.DestinationApplePhotos, cfg.LocalFolderPath, cfg.DeviceSubdirs); err != nil {
		m.destActionErr.Set("切换为 Apple 照片失败：" + err.Error())
		m.activeDest.Set(m.backend.ActiveDestination())
		return
	}
	cfg.Destination = protocol.DestinationApplePhotos
	if err := m.backend.SaveConfig(cfg); err != nil {
		_ = m.backend.SetDestination(prevActive, prevLocalDir, prevSubdirs)
		m.activeDest.Set(m.backend.ActiveDestination())
		m.destActionErr.Set("保存配置失败：" + err.Error())
		return
	}
	m.setConfig(cfg)
	m.preferredDest.Set(protocol.DestinationApplePhotos)
	m.activeDest.Set(protocol.DestinationApplePhotos)
	m.fallbackReason.Set("")
	m.destActionErr.Set("")
	m.destEditMode.Set(destEditNone)
	m.errorMsg.Set("")
	m.showNotice(c, "已切换为 Apple 照片")
}

func (m *panelModel) openLocalFolderInFinder(c *ui.Context) {
	target := strings.TrimSpace(m.localFolderPath.Peek())
	if target == "" {
		target = defaultLocalFolderPath("")
	}
	m.runAsync(func() {
		err := m.backend.OpenInFinder(target)
		c.Post(func() {
			if err != nil {
				m.setError("打开访达失败：" + err.Error())
				return
			}
			m.errorMsg.Set("")
		})
	})
}

func (m *panelModel) toggleDeviceSubdirs() {
	enabled := m.deviceSubdirs.Peek()
	cfg := m.snapshotConfig()
	prev := cfg.DeviceSubdirs
	prevActive := m.backend.ActiveDestination()
	prevLocalDir := cfg.LocalFolderPath
	// Preserve cfg.Destination so temporary fallback never overwrites user preference.
	if err := m.backend.SetDestination(prevActive, prevLocalDir, enabled); err != nil {
		m.setError("更新目录结构失败：" + err.Error())
		m.deviceSubdirs.Set(prev)
		return
	}
	cfg.DeviceSubdirs = enabled
	if err := m.backend.SaveConfig(cfg); err != nil {
		_ = m.backend.SetDestination(prevActive, prevLocalDir, prev)
		m.activeDest.Set(m.backend.ActiveDestination())
		m.setError("保存配置失败：" + err.Error())
		m.deviceSubdirs.Set(prev)
		return
	}
	m.errorMsg.Set("")
	m.setConfig(cfg)
}

func (m *panelModel) applyHosts(c *ui.Context) {
	lanDraft := strings.TrimSpace(m.lanHostDraft.Peek())
	tsDraft := strings.TrimSpace(m.tailscaleHostDraft.Peek())

	if lanDraft != "" {
		if err := protocol.ValidateAllowedPlaintextHost(lanDraft); err != nil {
			m.setError("局域网地址无效：仅支持私网 IPv4、127.0.0.1 或 *.ts.net")
			return
		}
	}
	if tsDraft != "" {
		if err := protocol.ValidateAllowedPlaintextHost(tsDraft); err != nil {
			m.setError("Tailscale 地址无效：仅支持 Tailscale（100.64.0.0/10、*.ts.net）或内网地址")
			return
		}
	}

	cfg := m.snapshotConfig()
	cfg.LANHost = lanDraft
	cfg.TailscaleHost = tsDraft
	if err := m.backend.SaveConfig(cfg); err != nil {
		m.setError("保存地址配置失败：" + err.Error())
		return
	}
	m.setConfig(cfg)
	m.errorMsg.Set("")
	m.rebuildPairingQRSync()
	m.showNotice(c, "已更新配对地址")
}

func (m *panelModel) resetHostsToAuto(c *ui.Context) {
	cfg := m.snapshotConfig()
	cfg.LANHost = ""
	cfg.TailscaleHost = ""
	if err := m.backend.SaveConfig(cfg); err != nil {
		m.setError("保存地址配置失败：" + err.Error())
		return
	}
	m.setConfig(cfg)
	m.lanHostDraft.Set("")
	m.tailscaleHostDraft.Set("")
	m.errorMsg.Set("")
	m.rebuildPairingQRSync()
	m.detectHostsAsync(c)
	m.showNotice(c, "已恢复自动探测地址")
}

func (m *panelModel) maybeAutoCheckUpdate(c *ui.Context) {
	if m.updateChecking.Peek() {
		return
	}
	now := m.now()
	cfg := m.snapshotConfig()

	m.updateMu.Lock()
	if m.autoUpdateInFlight {
		m.updateMu.Unlock()
		return
	}
	if !m.lastAutoAttemptAt.IsZero() {
		sinceAttempt := now.Sub(m.lastAutoAttemptAt)
		if sinceAttempt >= 0 && sinceAttempt < updateRetryCooldown {
			m.updateMu.Unlock()
			return
		}
	}
	if cfg.LastUpdateCheckAt != "" {
		if lastCheck, err := time.Parse(time.RFC3339, cfg.LastUpdateCheckAt); err == nil {
			elapsed := now.Sub(lastCheck)
			if elapsed >= 0 && elapsed < updater.CheckInterval {
				m.updateMu.Unlock()
				return
			}
		}
	}
	m.autoUpdateInFlight = true
	m.lastAutoAttemptAt = now
	m.updateMu.Unlock()

	gen := m.nextUpdateGen()
	checkedAt := now.UTC().Format(time.RFC3339)
	m.runAsync(func() {
		defer func() {
			m.updateMu.Lock()
			m.autoUpdateInFlight = false
			m.updateMu.Unlock()
		}()
		res, err := m.backend.CheckForUpdate(context.Background(), appVersion)
		c.Post(func() {
			if !m.isLatestUpdateGen(gen) {
				return
			}
			// Auto-check failures remain completely silent.
			if err != nil {
				return
			}
			m.persistLastUpdateCheckAt(checkedAt)
			m.applyUpdateResult(res, false)
		})
	})
}

func (m *panelModel) checkForUpdateManual(c *ui.Context) {
	if m.updateChecking.Peek() {
		return
	}
	m.updateChecking.Set(true)
	m.updateStatusKind.Set(updateStatusNone)
	m.updateStatusMsg.Set("")

	gen := m.nextUpdateGen()
	checkedAt := m.now().UTC().Format(time.RFC3339)
	m.runAsync(func() {
		res, err := m.backend.CheckForUpdate(context.Background(), appVersion)
		c.Post(func() {
			if !m.isLatestUpdateGen(gen) {
				m.updateChecking.Set(false)
				return
			}
			m.updateChecking.Set(false)
			if err != nil {
				m.updateStatusKind.Set(updateStatusError)
				m.updateStatusMsg.Set("检查更新失败：" + err.Error())
				return
			}
			m.persistLastUpdateCheckAt(checkedAt)
			m.applyUpdateResult(res, true)
		})
	})
}

func (m *panelModel) persistLastUpdateCheckAt(rfc3339 string) {
	cfg := m.snapshotConfig()
	cfg.LastUpdateCheckAt = rfc3339
	if err := m.backend.SaveConfig(cfg); err != nil {
		return
	}
	m.setConfig(cfg)
}

func (m *panelModel) applyUpdateResult(res updater.Result, manual bool) {
	if !res.HasUpdate {
		m.updateAvailable.Set(false)
		m.updateLatestVersion.Set("")
		m.updateReleaseURL.Set("")
		m.updateSummary.Set("")
		if manual {
			m.updateStatusKind.Set(updateStatusUpToDate)
			m.updateStatusMsg.Set("当前已是最新版本")
		}
		return
	}

	normLatest := updater.NormalizeVersion(res.LatestVersion)
	releaseURL := updater.SanitizeReleaseURL(res.ReleaseURL)
	summary := strings.TrimSpace(res.Summary)
	cfg := m.snapshotConfig()
	dismissed := updater.NormalizeVersion(cfg.DismissedUpdateVersion)

	m.updateLatestVersion.Set(normLatest)
	m.updateReleaseURL.Set(releaseURL)
	m.updateSummary.Set(summary)

	// Manual checks always surface the update banner even if previously dismissed.
	if manual || normLatest != dismissed {
		m.updateAvailable.Set(true)
		m.updateStatusKind.Set(updateStatusAvailable)
		m.updateStatusMsg.Set("发现新版本 v" + normLatest)
	} else {
		m.updateAvailable.Set(false)
	}
}

func (m *panelModel) dismissUpdate() {
	normLatest := updater.NormalizeVersion(m.updateLatestVersion.Peek())
	if normLatest == "" {
		m.updateAvailable.Set(false)
		return
	}
	cfg := m.snapshotConfig()
	cfg.DismissedUpdateVersion = normLatest
	if err := m.backend.SaveConfig(cfg); err != nil {
		m.setError("保存更新偏好失败：" + err.Error())
		return
	}
	m.setConfig(cfg)
	m.updateAvailable.Set(false)
	if m.updateStatusKind.Peek() == updateStatusAvailable {
		m.updateStatusKind.Set(updateStatusNone)
		m.updateStatusMsg.Set("")
	}
	m.errorMsg.Set("")
}

func (m *panelModel) openUpdateDownload(c *ui.Context) {
	rawURL := strings.TrimSpace(m.updateReleaseURL.Peek())
	validated, err := updater.ValidateReleaseURL(rawURL)
	if err != nil {
		m.setError("下载链接无效，已阻止打开")
		return
	}
	m.runAsync(func() {
		err := m.backend.OpenExternalURL(validated)
		if err != nil {
			c.Post(func() {
				m.setError("打开下载页面失败：" + err.Error())
			})
		}
	})
}

func (m *panelModel) rotatePairingToken(c *ui.Context) {
	if _, err := m.backend.RotatePairingToken(); err != nil {
		m.setError("刷新配对码失败：" + err.Error())
		return
	}
	m.errorMsg.Set("")
	m.rebuildPairingQRSync()
	m.showNotice(c, "已刷新配对码")
}

func (m *panelModel) copyPairingJSON(c *ui.Context) {
	raw := m.pairingJSON.Peek()
	if raw == "" {
		return
	}
	c.WriteClipboard(raw)
	m.errorMsg.Set("")
	m.showNotice(c, "已复制配对 JSON")
}

func (m *panelModel) revokeDevice(c *ui.Context, deviceID string) {
	m.runAsync(func() {
		err := m.backend.RevokeDevice(context.Background(), deviceID)
		c.Post(func() {
			if err != nil {
				m.setError("吊销设备失败：" + err.Error())
				return
			}
			m.errorMsg.Set("")
			m.showNotice(c, "已吊销设备")
			m.refresh(c, false)
		})
	})
}

func (m *panelModel) retryRecord(c *ui.Context, recordID string) {
	if m.retryingID.Peek() != "" || m.dismissingID.Peek() != "" {
		return
	}
	m.retryingID.Set(recordID)
	m.runAsync(func() {
		_, err := m.backend.RetryFailed(context.Background(), recordID)
		c.Post(func() {
			m.retryingID.Set("")
			if err != nil {
				m.setError("重试失败：" + err.Error())
			} else {
				m.errorMsg.Set("")
				m.showNotice(c, "重试成功")
			}
			m.refresh(c, false)
		})
	})
}

func (m *panelModel) dismissRecord(c *ui.Context, recordID string) {
	if m.retryingID.Peek() != "" || m.dismissingID.Peek() != "" {
		return
	}
	m.dismissingID.Set(recordID)
	m.runAsync(func() {
		err := m.backend.DismissFailed(context.Background(), recordID)
		c.Post(func() {
			m.dismissingID.Set("")
			if err != nil {
				m.setError("忽略失败：" + err.Error())
			} else {
				m.errorMsg.Set("")
				m.showNotice(c, "已忽略失败记录")
			}
			m.refresh(c, false)
		})
	})
}

func (m *panelModel) toggleOpenAtLogin() {
	target := m.openAtLogin.Peek()
	if err := m.backend.SetOpenAtLogin(target); err != nil {
		m.setError("设置开机自启失败：" + err.Error())
		m.openAtLogin.Set(!target)
		return
	}
	m.errorMsg.Set("")
}

func (m *panelModel) setError(msg string) {
	m.noticeMsg.Set("")
	m.errorMsg.Set(msg)
}

func (m *panelModel) showNotice(c *ui.Context, msg string) {
	m.noticeMsg.Set(msg)
	c.After(2*time.Second, func() {
		if m.noticeMsg.Peek() == msg {
			m.noticeMsg.Set("")
		}
	})
}

func formatTimestamp(t time.Time) string {
	if t.IsZero() {
		return "-"
	}
	return t.Local().Format("01-02 15:04")
}
