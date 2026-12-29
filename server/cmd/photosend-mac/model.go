package main

import (
	"context"
	"fmt"
	"strings"
	"sync"
	"time"

	"github.com/badships/photosend/server/internal/core"
	"github.com/badships/photosend/server/internal/protocol"
	"github.com/badships/photosend/server/internal/store"
	"github.com/egoist/mygo/ui"
)

const (
	recentRecordsLimit = 20

	destIndexApplePhotos = 0
	destIndexLocalFolder = 1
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
	PairingPayload(lanHost, tailscaleHost string, port int) (protocol.PairingPayload, error)
	RotatePairingToken() (string, error)
	SetDestination(kind protocol.DestinationKind, localDir string, deviceSubdirs bool) error
	ActiveDestination() protocol.DestinationKind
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
	backend     receiverBackend
	detectedLAN string
	initDestErr string

	// runAsync runs blocking work off the main thread in production and can be
	// overridden to run synchronously in deterministic unit tests.
	runAsync func(fn func())

	cfgMu sync.Mutex
	cfg   persistedConfig

	genMu      sync.Mutex
	refreshGen uint64

	// UI signals (read/written on main thread only).
	listenAddr         *ui.Signal[string]
	todayCount         *ui.Signal[int]
	destIndex          *ui.Signal[int]
	localFolderPath    *ui.Signal[string]
	deviceSubdirs      *ui.Signal[bool]
	lanHostDraft       *ui.Signal[string]
	tailscaleHostDraft *ui.Signal[string]
	effectiveLANHost   *ui.Signal[string]
	pairingJSON        *ui.Signal[string]
	qrImage            *ui.Signal[ui.ImageSource]
	devices            *ui.Signal[[]store.Device]
	records            *ui.Signal[[]store.SyncRecord]
	retryingID         *ui.Signal[string]
	errorMsg           *ui.Signal[string]
	noticeMsg          *ui.Signal[string]
	openAtLogin        *ui.Signal[bool]
}

func newPanelModel(backend receiverBackend, cfg persistedConfig, detectedLAN, initDestErr string) *panelModel {
	if strings.TrimSpace(detectedLAN) == "" {
		detectedLAN = defaultFallbackLANHost
	}
	activeDest := backend.ActiveDestination()
	effectiveLAN := cfg.LANHost
	if effectiveLAN == "" {
		effectiveLAN = detectedLAN
	}

	m := &panelModel{
		backend:            backend,
		detectedLAN:        detectedLAN,
		initDestErr:        initDestErr,
		runAsync:           func(fn func()) { go fn() },
		cfg:                cfg,
		listenAddr:         ui.NewSignal(backend.ListenDisplayAddr()),
		todayCount:         ui.NewSignal(0),
		destIndex:          ui.NewSignal(destKindToIndex(activeDest)),
		localFolderPath:    ui.NewSignal(cfg.LocalFolderPath),
		deviceSubdirs:      ui.NewSignal(cfg.DeviceSubdirs),
		lanHostDraft:       ui.NewSignal(cfg.LANHost),
		tailscaleHostDraft: ui.NewSignal(cfg.TailscaleHost),
		effectiveLANHost:   ui.NewSignal(effectiveLAN),
		pairingJSON:        ui.NewSignal(""),
		qrImage:            ui.NewSignal[ui.ImageSource](nil),
		devices:            ui.NewSignalFunc([]store.Device{}, equalDeviceSlices),
		records:            ui.NewSignalFunc([]store.SyncRecord{}, equalRecordSlices),
		retryingID:         ui.NewSignal(""),
		errorMsg:           ui.NewSignal(initDestErr),
		noticeMsg:          ui.NewSignal(""),
		openAtLogin:        ui.NewSignal(false),
	}
	m.rebuildPairingQRSync()
	return m
}

func destKindToIndex(kind protocol.DestinationKind) int {
	if kind == protocol.DestinationLocalFolder {
		return destIndexLocalFolder
	}
	return destIndexApplePhotos
}

func indexToDestKind(idx int) protocol.DestinationKind {
	if idx == destIndexLocalFolder {
		return protocol.DestinationLocalFolder
	}
	return protocol.DestinationApplePhotos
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

// attach binds the model to the active UI context, loads initial state, and
// subscribes to receiver engine events. Unsubscribes automatically on cleanup.
func (m *panelModel) attach(c *ui.Context) {
	m.refresh(c)

	unsub := m.backend.Subscribe(func(core.Event) {
		c.Post(func() {
			m.refresh(c)
		})
	})
	ui.OnCleanup(unsub)
}

func (m *panelModel) refresh(c *ui.Context) {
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
			m.todayCount.Set(snap.todayCount)
			m.devices.Set(snap.devices)
			m.records.Set(snap.records)
			m.destIndex.Set(destKindToIndex(m.backend.ActiveDestination()))
			m.localFolderPath.Set(cfg.LocalFolderPath)
			m.deviceSubdirs.Set(cfg.DeviceSubdirs)
			m.openAtLogin.Set(m.backend.OpenAtLogin())
			if len(errs) > 0 {
				m.setError("刷新状态失败：" + strings.Join(errs, "；"))
			}
		})
	})
}

func (m *panelModel) rebuildPairingQRSync() {
	cfg := m.snapshotConfig()
	lan := cfg.LANHost
	if lan == "" {
		lan = m.detectedLAN
	}
	payload, err := m.backend.PairingPayload(lan, cfg.TailscaleHost, m.backend.ListenPort())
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
	m.pairingJSON.Set(string(encoded))
	m.qrImage.Set(img)
}

func (m *panelModel) setDestination(kind protocol.DestinationKind) {
	cfg := m.snapshotConfig()
	if err := m.backend.SetDestination(kind, cfg.LocalFolderPath, cfg.DeviceSubdirs); err != nil {
		m.setError(fmt.Sprintf("切换保存位置失败：%v", err))
		m.destIndex.Set(destKindToIndex(m.backend.ActiveDestination()))
		return
	}
	cfg.Destination = kind
	if err := m.backend.SaveConfig(cfg); err != nil {
		m.setError("保存配置失败：" + err.Error())
	} else {
		m.errorMsg.Set("")
	}
	m.setConfig(cfg)
	m.destIndex.Set(destKindToIndex(kind))
}

func (m *panelModel) toggleDeviceSubdirs() {
	enabled := m.deviceSubdirs.Peek()
	cfg := m.snapshotConfig()
	prev := cfg.DeviceSubdirs
	if err := m.backend.SetDestination(m.backend.ActiveDestination(), cfg.LocalFolderPath, enabled); err != nil {
		m.setError("更新目录结构失败：" + err.Error())
		m.deviceSubdirs.Set(prev)
		return
	}
	cfg.DeviceSubdirs = enabled
	if err := m.backend.SaveConfig(cfg); err != nil {
		m.setError("保存配置失败：" + err.Error())
	} else {
		m.errorMsg.Set("")
	}
	m.setConfig(cfg)
}

func (m *panelModel) chooseLocalFolder(c *ui.Context) {
	defaultPath := m.localFolderPath.Peek()
	m.runAsync(func() {
		chosen, err := m.backend.ChooseFolder(defaultPath)
		if err != nil {
			c.Post(func() {
				m.setError("选择文件夹失败：" + err.Error())
			})
			return
		}
		chosen = strings.TrimSpace(chosen)
		if chosen == "" {
			return
		}

		// Apply destination switch and persist config even if the popover
		// closed while the system folder picker was open.
		cfg := m.snapshotConfig()
		if err := m.backend.SetDestination(protocol.DestinationLocalFolder, chosen, cfg.DeviceSubdirs); err != nil {
			c.Post(func() {
				m.setError("切换本地文件夹失败：" + err.Error())
			})
			return
		}
		cfg.Destination = protocol.DestinationLocalFolder
		cfg.LocalFolderPath = chosen
		saveErr := m.backend.SaveConfig(cfg)
		m.setConfig(cfg)

		c.Post(func() {
			if saveErr != nil {
				m.setError("保存配置失败：" + saveErr.Error())
			} else {
				m.errorMsg.Set("")
			}
			m.localFolderPath.Set(chosen)
			m.destIndex.Set(destIndexLocalFolder)
		})
	})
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
			m.refresh(c)
		})
	})
}

func (m *panelModel) retryRecord(c *ui.Context, recordID string) {
	if m.retryingID.Peek() != "" {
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
			m.refresh(c)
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
