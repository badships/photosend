package main

import (
	"fmt"
	"runtime"

	"github.com/badships/photosend/server/internal/store"
	s "github.com/egoist/mygo/style"
	"github.com/egoist/mygo/ui"
)

const (
	flyoutWidth  = 380
	flyoutHeight = 620
)

var (
	panelRootStyle = s.Of(
		s.Width(s.Fill),
		s.Height(s.Fill),
		s.Gap(0),
	)
	scrollBodyStyle = s.Of(
		s.Grow(1),
		s.Height(0),
		s.Width(s.Fill),
	)
	bodyInnerStyle = s.Of(
		s.Width(s.Fill),
		s.Padding(14),
		s.Gap(12),
	)
	sectionStyle = s.Of(
		s.Width(s.Fill),
		s.Gap(8),
	)
	sectionHeaderStyle = s.Of(
		s.FontSize(12),
		s.FontWeight(s.Semibold),
		s.TextColor(s.Palette.TextMuted),
	)
	titleStyle = s.Of(
		s.FontSize(16),
		s.FontWeight(s.Bold),
		s.TextColor(s.Palette.Text),
	)
	mutedStyle = s.Of(
		s.FontSize(11),
		s.TextColor(s.Palette.TextMuted),
	)
	valueTextStyle = s.Of(
		s.FontSize(12),
		s.TextColor(s.Palette.Text),
	)
	errorBannerStyle = s.Of(
		s.Width(s.Fill),
		s.Padding(8, 10),
		s.Radius(6),
		s.Background(s.Palette.Surface),
		s.BorderWidth(1),
		s.BorderColor(s.Palette.Danger),
	)
	errorTextStyle = s.Of(
		s.FontSize(11),
		s.TextColor(s.Palette.Danger),
	)
	noticeTextStyle = s.Of(
		s.FontSize(11),
		s.TextColor(s.Palette.Success),
	)
	qrFrameStyle = s.Of(
		s.Padding(8),
		s.Radius(8),
		s.Background(s.RGB(255, 255, 255)),
		s.BorderWidth(1),
		s.BorderColor(s.Palette.Border),
		s.Align(s.Center),
		s.Justify(s.Center),
	)
	cardRowStyle = s.Of(
		s.Width(s.Fill),
		s.Padding(8, 10),
		s.Radius(6),
		s.Background(s.Palette.Surface),
		s.BorderWidth(1),
		s.BorderColor(s.Palette.Border),
		s.Gap(8),
		s.Align(s.Center),
	)
	footerStyle = s.Of(
		s.Width(s.Fill),
		s.Padding(10, 14),
		s.Align(s.Center),
		s.Gap(10),
	)
	hRowCenter = s.Of(
		s.Width(s.Fill),
		s.Align(s.Center),
		s.Gap(8),
	)
	pathBoxStyle = s.Of(
		s.Grow(1),
		s.MinWidth(0),
		s.FontSize(11),
		s.TextColor(s.Palette.TextMuted),
		s.MaxLines(1),
		s.Ellipsis("…"),
	)
	filenameStyle = s.Of(
		s.FontSize(12),
		s.FontWeight(s.Medium),
		s.TextColor(s.Palette.Text),
		s.MaxLines(1),
		s.Ellipsis("…"),
	)
	degradedBadgeStyle = s.Of(
		s.FontSize(10),
		s.Background(s.Palette.Warning),
		s.TextColor(s.RGB(20, 20, 20)),
		s.Padding(1, 5),
	)
	failedBadgeStyle = s.Of(
		s.FontSize(10),
		s.Background(s.Palette.Danger),
		s.TextColor(s.RGB(255, 255, 255)),
		s.Padding(1, 5),
	)
	importedBadgeStyle = s.Of(
		s.FontSize(10),
		s.Background(s.Palette.Success),
		s.TextColor(s.RGB(255, 255, 255)),
		s.Padding(1, 5),
	)
	countPillStyle = s.Of(
		s.FontSize(12),
		s.FontWeight(s.Semibold),
		s.Background(s.Palette.Accent),
		s.TextColor(s.Palette.AccentText),
		s.Padding(3, 8),
	)
)

func panelSurfaceStyle(vibrant bool) s.Attr {
	switch {
	case vibrant:
		return panelRootStyle
	case runtime.GOOS == "windows":
		return s.Of(panelRootStyle, s.Background(s.Palette.Surface))
	default:
		return s.Of(
			panelRootStyle,
			s.Background(s.Palette.Background),
			s.Radius(10),
			s.BorderWidth(1),
			s.BorderColor(s.Palette.Border),
		)
	}
}

func (m *panelModel) view() {
	c := ui.Current()
	c.Root().Style(s.Background(s.Transparent))
	vibrant := c.Vibrancy()

	// Register lifecycle subscription and load initial snapshot.
	m.attach(c)

	ui.Column().Style(s.Dynamic(func() s.Attr { return panelSurfaceStyle(vibrant.Get()) })).Children(func() {
		ui.ScrollView().Style(scrollBodyStyle).Children(func() {
			ui.Column().Style(bodyInnerStyle).Children(func() {
				m.headerSection()

				ui.Show(func() bool { return m.errorMsg.Get() != "" }, func() {
					ui.Box().Style(errorBannerStyle).Role(ui.RoleAlert).Children(func() {
						ui.Text(m.errorMsg).Style(errorTextStyle)
					})
				})

				ui.Show(func() bool { return m.noticeMsg.Get() != "" }, func() {
					ui.Text(m.noticeMsg).Style(noticeTextStyle).Role(ui.RoleStatus)
				})

				ui.Divider()
				m.destinationSection(c)

				ui.Divider()
				m.pairingSection(c)

				ui.Divider()
				m.devicesSection(c)

				ui.Divider()
				m.recordsSection(c)
			})
		})

		ui.Divider()
		m.footerSection()
	})
}

func (m *panelModel) headerSection() {
	ui.Row().Style(hRowCenter).Children(func() {
		ui.Column().Style(s.Grow(1), s.Gap(2)).Children(func() {
			ui.Text("PhotoSend").Style(titleStyle)
			ui.Textf("监听地址：%s", m.listenAddr).Style(mutedStyle)
		})
		ui.Badge(func() string {
			return fmt.Sprintf("今日同步 %d", m.todayCount.Get())
		}).Style(countPillStyle)
	})
}

func (m *panelModel) destinationSection(c *ui.Context) {
	ui.Column().Style(sectionStyle).Children(func() {
		ui.Text("保存位置").Style(sectionHeaderStyle)

		seg := ui.Segmented(m.destIndex, "Apple 照片", "本地文件夹").FillEqually()
		seg.Label("保存位置").OnChange(func() {
			m.setDestination(indexToDestKind(m.destIndex.Peek()))
		})

		ui.Show(func() bool { return m.destIndex.Get() == destIndexLocalFolder }, func() {
			ui.Column().Style(s.Width(s.Fill), s.Gap(6)).Children(func() {
				ui.Row().Style(hRowCenter).Children(func() {
					ui.Text(m.localFolderPath).Style(pathBoxStyle)
					ui.Button("选择文件夹").OnClick(func() {
						m.chooseLocalFolder(c)
					})
				})
				ui.Checkbox(m.deviceSubdirs, "按设备名称分子目录").OnChange(func() {
					m.toggleDeviceSubdirs()
				})
			})
		})
	})
}

func (m *panelModel) pairingSection(c *ui.Context) {
	ui.Column().Style(sectionStyle).Children(func() {
		ui.Row().Style(hRowCenter).Children(func() {
			ui.Text("配对二维码").Style(sectionHeaderStyle).Style(s.Grow(1))
			ui.Textf("当前 LAN：%s", m.effectiveLANHost).Style(mutedStyle)
		})

		ui.Row().Style(s.Width(s.Fill), s.Justify(s.Center)).Children(func() {
			ui.Box().Style(qrFrameStyle).Children(func() {
				ui.Show(func() bool { return m.qrImage.Get() != nil }, func() {
					ui.Image(m.qrImage).
						Fit(ui.Contain).
						Label("配对二维码").
						Style(s.Width(160), s.Height(160))
				}, func() {
					ui.Text("二维码不可用").Style(mutedStyle)
				})
			})
		})

		ui.Column().Style(s.Width(s.Fill), s.Gap(6)).Children(func() {
			ui.Row().Style(hRowCenter).Children(func() {
				ui.Text("LAN 地址").Style(mutedStyle, s.Width(72))
				ui.TextInput(m.lanHostDraft).
					Placeholder("自动探测 LAN 地址").
					OnSubmit(func() { m.applyHosts(c) }).
					Label("LAN 地址").
					Style(s.Grow(1), s.MinWidth(0))
			})
			ui.Row().Style(hRowCenter).Children(func() {
				ui.Text("Tailscale").Style(mutedStyle, s.Width(72))
				ui.TextInput(m.tailscaleHostDraft).
					Placeholder("可选 Tailscale IP 或 *.ts.net").
					OnSubmit(func() { m.applyHosts(c) }).
					Label("Tailscale 地址").
					Style(s.Grow(1), s.MinWidth(0))
			})
			ui.Row().Style(s.Width(s.Fill), s.Gap(6)).Children(func() {
				ui.Button("应用地址").OnClick(func() { m.applyHosts(c) })
				ui.Button("复制配对 JSON").OnClick(func() { m.copyPairingJSON(c) })
				ui.Button("刷新配对码").OnClick(func() { m.rotatePairingToken(c) })
			})
		})
	})
}

func (m *panelModel) devicesSection(c *ui.Context) {
	ui.Column().Style(sectionStyle).Children(func() {
		ui.Text("已配对设备").Style(sectionHeaderStyle)

		ui.Show(func() bool { return len(m.devices.Get()) > 0 }, func() {
			ui.Column().Style(s.Width(s.Fill), s.Gap(6)).Children(func() {
				ui.For(m.devices, func(d store.Device) string {
					return fmt.Sprintf("%s:%s:%d", d.DeviceID, d.DeviceName, d.LastSeenAt.UnixNano())
				}, func(d store.Device) {
					deviceID := d.DeviceID
					ui.Row().Style(cardRowStyle).Children(func() {
						ui.Column().Style(s.Grow(1), s.MinWidth(0), s.Gap(2)).Children(func() {
							ui.Text(d.DeviceName).Style(valueTextStyle)
							ui.Text("最近活跃：" + formatTimestamp(d.LastSeenAt)).Style(mutedStyle)
						})
						ui.Button("吊销").Label("吊销 " + d.DeviceName).OnClick(func() {
							m.revokeDevice(c, deviceID)
						})
					})
				})
			})
		}, func() {
			ui.Text("暂无已配对设备").Style(mutedStyle)
		})
	})
}

func (m *panelModel) recordsSection(c *ui.Context) {
	ui.Column().Style(sectionStyle).Children(func() {
		ui.Text("近期记录").Style(sectionHeaderStyle)

		ui.Show(func() bool { return len(m.records.Get()) > 0 }, func() {
			ui.Column().Style(s.Width(s.Fill), s.Gap(6)).Children(func() {
				ui.For(m.records, func(r store.SyncRecord) string {
					return fmt.Sprintf("%s:%s:%t:%s:%d", r.ID, r.Status, r.DegradedStatic, r.ErrorMessage, r.UpdatedAt.UnixNano())
				}, func(r store.SyncRecord) {
					recordID := r.ID
					isFailed := r.Status == store.RecordStatusFailed
					ui.Row().Style(cardRowStyle).Children(func() {
						ui.Column().Style(s.Grow(1), s.MinWidth(0), s.Gap(2)).Children(func() {
							ui.Row().Style(s.Align(s.Center), s.Gap(6)).Children(func() {
								ui.Text(r.Filename).Style(filenameStyle, s.Shrink(1))
								if isFailed {
									ui.Badge("失败").Style(failedBadgeStyle)
								} else {
									ui.Badge("已导入").Style(importedBadgeStyle)
								}
								if r.DegradedStatic {
									ui.Badge("降级静图").Style(degradedBadgeStyle)
								}
							})
							ui.Text(fmt.Sprintf("%s · %s", r.DeviceName, formatTimestamp(r.UpdatedAt))).Style(mutedStyle)
							if isFailed && r.ErrorMessage != "" {
								ui.Text(r.ErrorMessage).Style(errorTextStyle, s.MaxLines(1), s.Ellipsis("…"))
							}
						})
						if isFailed {
							ui.Button(func() string {
								if m.retryingID.Get() == recordID {
									return "重试中"
								}
								return "重试"
							}).Label("重试 " + r.Filename).Disabled(func() bool {
								return m.retryingID.Get() != ""
							}).OnClick(func() {
								m.retryRecord(c, recordID)
							})
						}
					})
				})
			})
		}, func() {
			ui.Text("暂无同步记录").Style(mutedStyle)
		})
	})
}

func (m *panelModel) footerSection() {
	ui.Row().Style(footerStyle).Children(func() {
		ui.Switch(m.openAtLogin, "开机自启").OnChange(func() {
			m.toggleOpenAtLogin()
		})
		ui.Spacer()
		ui.Button("退出").OnClick(func() {
			m.backend.Quit()
		})
	})
}
