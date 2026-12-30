package main

import (
	"fmt"
	"runtime"

	"github.com/badships/photosend/server/internal/protocol"
	"github.com/badships/photosend/server/internal/store"
	"github.com/badships/photosend/server/native/applephotos"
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
	pageContainerStyle = s.Of(
		s.Width(s.Fill),
		s.Height(s.Fill),
		s.Gap(0),
	)
	topBarStyle = s.Of(
		s.Width(s.Fill),
		s.Padding(12, 14),
		s.Align(s.Center),
		s.Gap(8),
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
	pageTitleStyle = s.Of(
		s.FontSize(14),
		s.FontWeight(s.Semibold),
		s.TextColor(s.Palette.Text),
	)
	mutedStyle = s.Of(
		s.FontSize(11),
		s.TextColor(s.Palette.TextMuted),
	)
	valueTextStyle = s.Of(
		s.FontSize(12),
		s.FontWeight(s.Medium),
		s.TextColor(s.Palette.Text),
	)
	wrappedPathStyle = s.Of(
		s.Width(s.Fill),
		s.MinWidth(0),
		s.FontSize(11),
		s.TextColor(s.Palette.TextMuted),
	)
	errorBannerStyle = s.Of(
		s.Width(s.Fill),
		s.Padding(8, 10),
		s.Radius(6),
		s.Background(s.Palette.Surface),
		s.BorderWidth(1),
		s.BorderColor(s.Palette.Danger),
	)
	warningBannerStyle = s.Of(
		s.Width(s.Fill),
		s.Padding(8, 10),
		s.Radius(6),
		s.Background(s.Palette.Surface),
		s.BorderWidth(1),
		s.BorderColor(s.Palette.Warning),
		s.Gap(4),
	)
	warningTextStyle = s.Of(
		s.Width(s.Fill),
		s.MinWidth(0),
		s.FontSize(11),
		s.TextColor(s.Palette.Warning),
	)
	errorTextStyle = s.Of(
		s.Width(s.Fill),
		s.MinWidth(0),
		s.FontSize(11),
		s.TextColor(s.Palette.Danger),
	)
	noticeTextStyle = s.Of(
		s.Width(s.Fill),
		s.MinWidth(0),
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
	updateCardStyle = s.Of(
		s.Width(s.Fill),
		s.Padding(10, 12),
		s.Radius(8),
		s.Background(s.Palette.Surface),
		s.BorderWidth(1),
		s.BorderColor(s.Palette.Accent),
		s.Gap(6),
	)
	cardBoxStyle = s.Of(
		s.Width(s.Fill),
		s.Padding(10, 12),
		s.Radius(8),
		s.Background(s.Palette.Surface),
		s.BorderWidth(1),
		s.BorderColor(s.Palette.Border),
		s.Gap(8),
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
		s.Gap(8),
	)
	hRowCenter = s.Of(
		s.Width(s.Fill),
		s.Align(s.Center),
		s.Gap(8),
	)
	wrappedButtonRowStyle = s.Of(
		s.Width(s.Fill),
		s.Align(s.Center),
		s.Gap(6),
		s.Wrap(true),
	)
	filenameStyle = s.Of(
		s.Width(s.Fill),
		s.MinWidth(0),
		s.FontSize(12),
		s.FontWeight(s.Medium),
		s.TextColor(s.Palette.Text),
		s.MaxLines(1),
		s.Ellipsis("…"),
	)
	metaBadgeStyle = s.Of(
		s.FontSize(10),
		s.Background(s.Palette.Surface),
		s.BorderWidth(1),
		s.BorderColor(s.Palette.Border),
		s.TextColor(s.Palette.TextMuted),
		s.Padding(1, 5),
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
		s.FontSize(11),
		s.FontWeight(s.Semibold),
		s.Background(s.Palette.Accent),
		s.TextColor(s.Palette.AccentText),
		s.Padding(3, 8),
	)
	lowWeightBtnStyle = s.Of(
		s.FontSize(11),
		s.TextColor(s.Palette.TextMuted),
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

	// Register lifecycle subscription, initial snapshot load, and Photos permission check.
	m.attach(c)

	ui.Column().Style(s.Dynamic(func() s.Attr { return panelSurfaceStyle(vibrant.Get()) })).Children(func() {
		ui.Show(func() bool { return m.route.Get() == routeHome }, func() {
			ui.Show(func() bool { return len(m.devices.Get()) == 0 }, func() {
				m.onboardingView(c)
			}, func() {
				m.pairedHomeView(c)
			})
		})
		ui.Show(func() bool { return m.route.Get() == routePairDevice }, func() {
			m.pairDeviceView(c)
		})
		ui.Show(func() bool { return m.route.Get() == routeSettings }, func() {
			m.settingsView(c)
		})
	})
}

func (m *panelModel) feedbackBanners() {
	ui.Show(func() bool { return m.errorMsg.Get() != "" }, func() {
		ui.Box().Style(errorBannerStyle).Role(ui.RoleAlert).Children(func() {
			ui.Text(m.errorMsg).Style(errorTextStyle)
		})
	})
	ui.Show(func() bool { return m.noticeMsg.Get() != "" }, func() {
		ui.Text(m.noticeMsg).Style(noticeTextStyle).Role(ui.RoleStatus)
	})
}

func (m *panelModel) photosPermissionBlock(c *ui.Context) {
	ui.Column().Style(s.Width(s.Fill), s.Gap(6)).Children(func() {
		ui.Text(func() string {
			return "照片权限：" + photosAuthStatusText(
				m.photosAuthStatus.Get(),
				m.photosAuthErr.Get(),
				m.photosAuthLoading.Get(),
			)
		}).Style(s.Dynamic(func() s.Attr {
			if isPhotosAuthReady(m.photosAuthStatus.Get(), m.photosAuthErr.Get()) {
				return s.Of(s.Width(s.Fill), s.MinWidth(0), s.FontSize(11), s.TextColor(s.Palette.Success))
			}
			if m.photosAuthErr.Get() != "" ||
				m.photosAuthStatus.Get() == applephotos.AuthorizationStatusDenied ||
				m.photosAuthStatus.Get() == applephotos.AuthorizationStatusRestricted {
				return warningTextStyle
			}
			return wrappedPathStyle
		}))

		ui.Show(func() bool {
			return m.photosAuthErr.Get() == "" &&
				m.photosAuthStatus.Get() == applephotos.AuthorizationStatusNotDetermined
		}, func() {
			ui.Row().Style(wrappedButtonRowStyle).Children(func() {
				ui.Button(func() string {
					if m.photosAuthLoading.Get() {
						return "请求中…"
					}
					return "请求照片权限"
				}).Label("请求照片权限").Disabled(func() bool {
					return m.photosAuthLoading.Get()
				}).OnClick(func() {
					m.requestPhotosAuth(c)
				})
			})
		})

		ui.Show(func() bool {
			st := m.photosAuthStatus.Get()
			return m.photosAuthErr.Get() == "" &&
				(st == applephotos.AuthorizationStatusDenied || st == applephotos.AuthorizationStatusRestricted)
		}, func() {
			ui.Column().Style(s.Width(s.Fill), s.Gap(6)).Children(func() {
				ui.Text("请在「系统设置 → 隐私与安全性 → 照片」中允许 PhotoSend 访问后重新检测。").Style(wrappedPathStyle)
				ui.Row().Style(wrappedButtonRowStyle).Children(func() {
					ui.Button("重新检测权限").Label("重新检测权限").Disabled(func() bool {
						return m.photosAuthLoading.Get()
					}).OnClick(func() {
						m.checkPhotosAuth(c)
					})
				})
			})
		})

		ui.Show(func() bool { return m.photosAuthErr.Get() != "" }, func() {
			ui.Row().Style(wrappedButtonRowStyle).Children(func() {
				ui.Button("重新检测权限").Label("重新检测权限").Disabled(func() bool {
					return m.photosAuthLoading.Get()
				}).OnClick(func() {
					m.checkPhotosAuth(c)
				})
			})
		})
	})
}

func (m *panelModel) qrPairingCore() {
	ui.Column().Style(s.Width(s.Fill), s.Gap(10), s.Align(s.Center)).Children(func() {
		ui.Box().Style(qrFrameStyle).Children(func() {
			ui.Show(func() bool { return m.qrImage.Get() != nil }, func() {
				ui.Image(m.qrImage).
					Fit(ui.Contain).
					Label("配对二维码").
					Style(s.Width(180), s.Height(180))
			}, func() {
				ui.Text("二维码不可用").Style(mutedStyle)
			})
		})
		ui.Text("使用手机 PhotoSend 扫码配对").Style(valueTextStyle)
		ui.Textf("当前局域网地址：%s", m.effectiveLANHost).Style(wrappedPathStyle)
		ui.Show(func() bool { return m.effectiveTailscaleHost.Get() != "" }, func() {
			ui.Textf("Tailscale 地址：%s", m.effectiveTailscaleHost).Style(wrappedPathStyle)
		})
	})
}

func (m *panelModel) advancedNetworkSection(c *ui.Context) {
	ui.Column().Style(sectionStyle).Children(func() {
		ui.Row().Style(hRowCenter).Children(func() {
			ui.Button(func() string {
				if m.advancedNetExpanded.Get() {
					return "高级网络 ▾"
				}
				return "高级网络 ▸"
			}).Label("高级网络").Style(lowWeightBtnStyle).OnClick(func() {
				m.advancedNetExpanded.Set(!m.advancedNetExpanded.Peek())
			})
		})

		ui.Show(func() bool { return m.advancedNetExpanded.Get() }, func() {
			ui.Box().Style(cardBoxStyle).Children(func() {
				ui.Column().Style(s.Width(s.Fill), s.Gap(8)).Children(func() {
					m.hostInputsForm(c)
					ui.Row().Style(wrappedButtonRowStyle).Children(func() {
						ui.Button("应用地址").Label("应用地址").OnClick(func() { m.applyHosts(c) })
						ui.Button("刷新配对码").Label("刷新配对码").OnClick(func() { m.rotatePairingToken(c) })
						ui.Button("复制配对 JSON").Label("复制配对 JSON").OnClick(func() { m.copyPairingJSON(c) })
					})
				})
			})
		})
	})
}

func (m *panelModel) hostInputsForm(c *ui.Context) {
	ui.Column().Style(s.Width(s.Fill), s.Gap(6)).Children(func() {
		ui.Row().Style(hRowCenter).Children(func() {
			ui.Text("LAN 地址").Style(mutedStyle, s.Width(68))
			ui.TextInput(m.lanHostDraft).
				Placeholder("自动探测 LAN 地址").
				OnSubmit(func() { m.applyHosts(c) }).
				Label("LAN 地址").
				Style(s.Grow(1), s.MinWidth(0))
		})
		ui.Row().Style(hRowCenter).Children(func() {
			ui.Text("Tailscale").Style(mutedStyle, s.Width(68))
			ui.TextInput(m.tailscaleHostDraft).
				Placeholder("可选 Tailscale IP 或 *.ts.net").
				OnSubmit(func() { m.applyHosts(c) }).
				Label("Tailscale 地址").
				Style(s.Grow(1), s.MinWidth(0))
		})
	})
}

// State 1: Unpaired onboarding (linear 2-step wizard).
func (m *panelModel) onboardingView(c *ui.Context) {
	ui.Column().Style(pageContainerStyle).Children(func() {
		ui.Row().Style(topBarStyle).Children(func() {
			ui.Column().Style(s.Grow(1), s.MinWidth(0), s.Gap(2)).Children(func() {
				ui.Text("PhotoSend").Style(titleStyle)
				ui.Text("首次使用 · 完成两步即可开始接收照片").Style(mutedStyle)
			})
			ui.Badge(func() string {
				if m.onboardingStep.Get() == onboardingStepPair {
					return "第 2/2 步"
				}
				return "第 1/2 步"
			}).Style(countPillStyle)
		})
		ui.Divider()

		ui.ScrollView().Style(scrollBodyStyle).Children(func() {
			ui.Column().Style(bodyInnerStyle).Children(func() {
				m.feedbackBanners()

				ui.Show(func() bool { return m.onboardingStep.Get() == onboardingStepDestination }, func() {
					m.onboardingStepOne(c)
				}, func() {
					m.onboardingStepTwo(c)
				})
			})
		})

		ui.Divider()
		ui.Row().Style(footerStyle).Children(func() {
			ui.Spacer()
			ui.Button("退出").Label("退出").OnClick(func() {
				m.backend.Quit()
			})
		})
	})
}

func (m *panelModel) onboardingStepOne(c *ui.Context) {
	ui.Column().Style(sectionStyle).Children(func() {
		ui.Text("确认保存位置").Style(sectionHeaderStyle)

		ui.Show(func() bool { return m.preferredDest.Get() == protocol.DestinationApplePhotos }, func() {
			ui.Box().Style(cardBoxStyle).Children(func() {
				ui.Column().Style(s.Width(s.Fill), s.Gap(8)).Children(func() {
					ui.Text("Apple 照片（自动同步 iCloud）").Style(valueTextStyle)
					ui.Text(destinationDescription(protocol.DestinationApplePhotos)).Style(wrappedPathStyle)
					ui.Show(func() bool { return m.isTempFallback() }, func() {
						ui.Box().Style(warningBannerStyle).Role(ui.RoleAlert).Children(func() {
							ui.Text(m.tempFallbackText).Style(warningTextStyle)
						})
					})
					m.photosPermissionBlock(c)
				})
			})
		}, func() {
			ui.Box().Style(cardBoxStyle).Children(func() {
				ui.Column().Style(s.Width(s.Fill), s.Gap(8)).Children(func() {
					ui.Text("本地文件夹").Style(valueTextStyle)
					ui.Text(m.localFolderPath).Style(wrappedPathStyle)
					ui.Row().Style(wrappedButtonRowStyle).Children(func() {
						ui.Button("在访达中打开").Label("在访达中打开").OnClick(func() {
							m.openLocalFolderInFinder(c)
						})
					})
				})
			})
		})

		ui.Show(func() bool { return m.destEditMode.Get() == destEditNone }, func() {
			ui.Row().Style(wrappedButtonRowStyle).Children(func() {
				ui.Show(func() bool { return m.preferredDest.Get() == protocol.DestinationApplePhotos }, func() {
					ui.Button("改为保存到本地文件夹").Label("改为保存到本地文件夹").Style(lowWeightBtnStyle).OnClick(func() {
						m.beginEditToLocalFolder()
					})
				}, func() {
					ui.Button("改为保存到 Apple 照片").Label("改为保存到 Apple 照片").Style(lowWeightBtnStyle).OnClick(func() {
						m.beginEditToApplePhotos(c)
					})
				})
			})
		})

		ui.Show(func() bool { return m.destEditMode.Get() == destEditToLocalFolder }, func() {
			ui.Box().Style(cardBoxStyle).Children(func() {
				ui.Column().Style(s.Width(s.Fill), s.Gap(8)).Children(func() {
					ui.Text("改为保存到本地文件夹").Style(valueTextStyle)
					ui.Text("待保存目录：").Style(mutedStyle)
					ui.Text(m.pendingFolderPath).Style(wrappedPathStyle)
					ui.Show(func() bool { return m.destActionErr.Get() != "" }, func() {
						ui.Text(m.destActionErr).Style(errorTextStyle).Role(ui.RoleAlert)
					})
					ui.Row().Style(wrappedButtonRowStyle).Children(func() {
						ui.Button("选择文件夹").Label("选择文件夹").OnClick(func() {
							m.chooseFolderDraft(c)
						})
						ui.Button("确认改为本地文件夹").Label("确认改为本地文件夹").OnClick(func() {
							m.confirmLocalFolder(c, false)
						})
						ui.Button("取消").Label("取消").OnClick(func() {
							m.cancelDestEdit()
						})
					})
				})
			})
		})

		ui.Show(func() bool { return m.destEditMode.Get() == destEditToApplePhotos }, func() {
			ui.Box().Style(cardBoxStyle).Children(func() {
				ui.Column().Style(s.Width(s.Fill), s.Gap(8)).Children(func() {
					ui.Text("改为保存到 Apple 照片").Style(valueTextStyle)
					m.photosPermissionBlock(c)
					ui.Show(func() bool { return m.destActionErr.Get() != "" }, func() {
						ui.Text(m.destActionErr).Style(errorTextStyle).Role(ui.RoleAlert)
					})
					ui.Row().Style(wrappedButtonRowStyle).Children(func() {
						ui.Button("确认改为 Apple 照片").Label("确认改为 Apple 照片").Disabled(func() bool {
							return m.photosAuthLoading.Get()
						}).OnClick(func() {
							m.confirmApplePhotos(c)
						})
						ui.Button("取消").Label("取消").OnClick(func() {
							m.cancelDestEdit()
						})
					})
				})
			})
		})

		ui.Box().Style(s.Height(4))
		ui.Row().Style(s.Width(s.Fill)).Children(func() {
			ui.Button("下一步：配对手机").Label("下一步：配对手机").Style(s.Width(s.Fill)).OnClick(func() {
				m.goOnboardingStep(c, onboardingStepPair)
			})
		})
	})
}

func (m *panelModel) onboardingStepTwo(c *ui.Context) {
	ui.Column().Style(sectionStyle).Children(func() {
		ui.Row().Style(hRowCenter).Children(func() {
			ui.Button("上一步").Label("上一步").OnClick(func() {
				m.goOnboardingStep(c, onboardingStepDestination)
			})
		})
		m.qrPairingCore()
		ui.Divider()
		m.advancedNetworkSection(c)
	})
}

// State 2: Paired daily status card (main panel).
func (m *panelModel) pairedHomeView(c *ui.Context) {
	ui.Column().Style(pageContainerStyle).Children(func() {
		// Pure read-only top status bar (no 0.0.0.0, no direct destination switcher).
		ui.Row().Style(topBarStyle).Children(func() {
			ui.Column().Style(s.Grow(1), s.MinWidth(0), s.Gap(2)).Children(func() {
				ui.Text("PhotoSend").Style(titleStyle)
				ui.Text(func() string {
					if m.isTempFallback() {
						return "运行中 · 暂用本地文件夹（Apple 照片不可用）"
					}
					return "运行中 · 保存至 " + destinationLabel(m.preferredDest.Get())
				}).Style(wrappedPathStyle)
			})
			ui.Badge(func() string {
				return fmt.Sprintf("今日同步 %d", m.todayCount.Get())
			}).Style(countPillStyle)
		})
		ui.Divider()

		ui.ScrollView().Style(scrollBodyStyle).Children(func() {
			ui.Column().Style(bodyInnerStyle).Children(func() {
				ui.Show(func() bool { return m.isTempFallback() }, func() {
					ui.Box().Style(warningBannerStyle).Role(ui.RoleAlert).Children(func() {
						ui.Text(m.tempFallbackText).Style(warningTextStyle)
					})
				})

				m.updateBannerCard(c)
				m.feedbackBanners()
				m.recordsSection(c)
			})
		})

		ui.Divider()
		ui.Row().Style(footerStyle).Children(func() {
			ui.Button("+ 配对新手机").Label("+ 配对新手机").OnClick(func() {
				m.openPairDevice(c)
			})
			ui.Button("设置").Label("设置").OnClick(func() {
				m.openSettings()
			})
			ui.Spacer()
			ui.Button("退出").Label("退出").OnClick(func() {
				m.backend.Quit()
			})
		})
	})
}

func (m *panelModel) updateBannerCard(c *ui.Context) {
	ui.Show(func() bool { return m.updateAvailable.Get() }, func() {
		ui.Box().Style(updateCardStyle).Role(ui.RoleStatus).Children(func() {
			ui.Column().Style(s.Width(s.Fill), s.Gap(6)).Children(func() {
				ui.Text(func() string {
					return "发现新版本 v" + m.updateLatestVersion.Get()
				}).Style(s.Of(s.Width(s.Fill), s.MinWidth(0), s.FontSize(12), s.FontWeight(s.Semibold), s.TextColor(s.Palette.Text)))
				ui.Show(func() bool { return m.updateSummary.Get() != "" }, func() {
					ui.Text(m.updateSummary).Style(wrappedPathStyle)
				})
				ui.Row().Style(wrappedButtonRowStyle).Children(func() {
					ui.Button("前往下载").Label("前往下载").OnClick(func() {
						m.openUpdateDownload(c)
					})
					ui.Button("忽略此版本").Label("忽略此版本").Style(lowWeightBtnStyle).OnClick(func() {
						m.dismissUpdate()
					})
				})
			})
		})
	})
}

func (m *panelModel) recordsSection(c *ui.Context) {
	ui.Column().Style(sectionStyle).Children(func() {
		ui.Text("近期同步记录").Style(sectionHeaderStyle)

		ui.Show(func() bool { return len(m.records.Get()) > 0 }, func() {
			ui.Column().Style(s.Width(s.Fill), s.Gap(6)).Children(func() {
				ui.For(m.records, func(r store.SyncRecord) string {
					return fmt.Sprintf("%s:%s:%s:%s:%s:%t:%s:%d",
						r.ID,
						r.Filename,
						r.MediaType,
						r.Destination,
						r.Status,
						r.DegradedStatic,
						r.ErrorMessage,
						r.UpdatedAt.UnixNano(),
					)
				}, func(r store.SyncRecord) {
					recordID := r.ID
					isFailed := r.Status == store.RecordStatusFailed
					ui.Box().Style(s.Of(
						s.Width(s.Fill),
						s.Padding(8, 10),
						s.Radius(6),
						s.Background(s.Palette.Surface),
						s.BorderWidth(1),
						s.BorderColor(s.Palette.Border),
					)).Children(func() {
						ui.Row().Style(s.Width(s.Fill), s.Gap(8), s.Align(s.Start)).Children(func() {
							ui.Column().Style(s.Grow(1), s.MinWidth(0), s.Gap(3)).Children(func() {
								ui.Text(r.Filename).Style(filenameStyle)
								ui.Row().Style(s.Width(s.Fill), s.Align(s.Center), s.Gap(5), s.Wrap(true)).Children(func() {
									if isFailed {
										ui.Badge("失败").Style(failedBadgeStyle)
									} else {
										ui.Badge("已导入").Style(importedBadgeStyle)
									}
									if r.DegradedStatic {
										ui.Badge("降级静图").Style(degradedBadgeStyle)
									}
									ui.Badge(destinationLabel(r.Destination)).Style(metaBadgeStyle)
									ui.Badge(mediaTypeLabel(r.MediaType)).Style(metaBadgeStyle)
								})
								ui.Text(fmt.Sprintf("%s · %s", r.DeviceName, formatTimestamp(r.UpdatedAt))).Style(wrappedPathStyle)
								if isFailed && r.ErrorMessage != "" {
									ui.Text(r.ErrorMessage).Style(errorTextStyle)
								} else if !isFailed && r.DegradedStatic && r.ErrorMessage != "" {
									ui.Text("降级原因：" + r.ErrorMessage).Style(warningTextStyle)
								}
							})
							if isFailed {
								ui.Column().Style(s.Align(s.End), s.Gap(4)).Children(func() {
									ui.Button(func() string {
										if m.retryingID.Get() == recordID {
											return "重试中…"
										}
										return "重试"
									}).Label("重试 " + r.Filename).Disabled(func() bool {
										retrying := m.retryingID.Get() != ""
										dismissing := m.dismissingID.Get() != ""
										return retrying || dismissing
									}).OnClick(func() {
										m.retryRecord(c, recordID)
									})
									ui.Button(func() string {
										if m.dismissingID.Get() == recordID {
											return "忽略中…"
										}
										return "忽略"
									}).Label("忽略 " + r.Filename).Style(lowWeightBtnStyle).Disabled(func() bool {
										retrying := m.retryingID.Get() != ""
										dismissing := m.dismissingID.Get() != ""
										return retrying || dismissing
									}).OnClick(func() {
										m.dismissRecord(c, recordID)
									})
								})
							}
						})
					})
				})
			})
		}, func() {
			ui.Text("暂无同步记录").Style(mutedStyle)
		})
	})
}

// Secondary page: Pair a new phone (reached from paired daily status card).
func (m *panelModel) pairDeviceView(c *ui.Context) {
	ui.Column().Style(pageContainerStyle).Children(func() {
		ui.Row().Style(topBarStyle).Children(func() {
			ui.Button("返回").Label("返回").OnClick(func() {
				m.goHome(c)
			})
			ui.Text("配对新手机").Style(pageTitleStyle)
		})
		ui.Divider()

		ui.ScrollView().Style(scrollBodyStyle).Children(func() {
			ui.Column().Style(bodyInnerStyle).Children(func() {
				m.feedbackBanners()
				m.qrPairingCore()
				ui.Divider()
				m.advancedNetworkSection(c)
			})
		})
	})
}

// State 3: Standalone Settings page.
func (m *panelModel) settingsView(c *ui.Context) {
	ui.Column().Style(pageContainerStyle).Children(func() {
		ui.Row().Style(topBarStyle).Children(func() {
			ui.Button("返回").Label("返回").OnClick(func() {
				m.goHome(c)
			})
			ui.Text("设置").Style(pageTitleStyle)
		})
		ui.Divider()

		ui.ScrollView().Style(scrollBodyStyle).Children(func() {
			ui.Column().Style(bodyInnerStyle).Children(func() {
				m.feedbackBanners()

				m.settingsDestinationSection(c)
				ui.Divider()

				m.devicesSection(c)
				ui.Divider()

				m.settingsSystemSection(c)
				ui.Divider()

				m.settingsAdvancedNetworkSection(c)
			})
		})
	})
}

func (m *panelModel) settingsDestinationSection(c *ui.Context) {
	ui.Column().Style(sectionStyle).Children(func() {
		ui.Text("保存位置").Style(sectionHeaderStyle)

		// Default locked read-only view.
		ui.Show(func() bool { return m.destEditMode.Get() == destEditNone }, func() {
			ui.Box().Style(cardBoxStyle).Children(func() {
				ui.Column().Style(s.Width(s.Fill), s.Gap(8)).Children(func() {
					ui.Text(func() string {
						return destinationLabel(m.preferredDest.Get())
					}).Style(valueTextStyle)
					ui.Text(func() string {
						return destinationDescription(m.preferredDest.Get())
					}).Style(wrappedPathStyle)

					ui.Show(func() bool { return m.isTempFallback() }, func() {
						ui.Box().Style(warningBannerStyle).Role(ui.RoleAlert).Children(func() {
							ui.Text("当前暂用本地文件夹").Style(warningTextStyle)
							ui.Text(m.tempFallbackText).Style(warningTextStyle)
							ui.Text(m.localFolderPath).Style(wrappedPathStyle)
							ui.Row().Style(wrappedButtonRowStyle).Children(func() {
								ui.Button("在访达中打开").Label("在访达中打开").OnClick(func() {
									m.openLocalFolderInFinder(c)
								})
							})
						})
					})

					ui.Show(func() bool { return m.preferredDest.Get() == protocol.DestinationLocalFolder }, func() {
						ui.Column().Style(s.Width(s.Fill), s.Gap(6)).Children(func() {
							ui.Text(m.localFolderPath).Style(wrappedPathStyle)
							ui.Row().Style(wrappedButtonRowStyle).Children(func() {
								ui.Button("在访达中打开").Label("在访达中打开").OnClick(func() {
									m.openLocalFolderInFinder(c)
								})
								ui.Button("更改目录").Label("更改目录").OnClick(func() {
									m.beginEditLocalFolderPath()
								})
							})
							ui.Checkbox(m.deviceSubdirs, "按设备名称分子目录").OnChange(func() {
								m.toggleDeviceSubdirs()
							})
						})
					})

					ui.Row().Style(wrappedButtonRowStyle).Children(func() {
						ui.Button("更改…").Label("更改…").OnClick(func() {
							m.beginChangeDestination(c)
						})
					})
				})
			})
		})

		// Confirmation flow for switching destination or changing folder path.
		ui.Show(func() bool { return m.destEditMode.Get() != destEditNone }, func() {
			ui.Box().Style(cardBoxStyle).Children(func() {
				ui.Column().Style(s.Width(s.Fill), s.Gap(8)).Children(func() {
					ui.Box().Style(warningBannerStyle).Role(ui.RoleAlert).Children(func() {
						ui.Text("仅影响之后新同步的照片，已同步照片不会迁移").Style(warningTextStyle)
					})

					ui.Show(func() bool { return m.destEditMode.Get() == destEditToLocalFolder }, func() {
						ui.Column().Style(s.Width(s.Fill), s.Gap(8)).Children(func() {
							ui.Text("目标：本地文件夹").Style(valueTextStyle)
							ui.Text(m.pendingFolderPath).Style(wrappedPathStyle)
							ui.Show(func() bool { return m.destActionErr.Get() != "" }, func() {
								ui.Text(m.destActionErr).Style(errorTextStyle).Role(ui.RoleAlert)
							})
							ui.Row().Style(wrappedButtonRowStyle).Children(func() {
								ui.Button("选择文件夹").Label("选择文件夹").OnClick(func() {
									m.chooseFolderDraft(c)
								})
								ui.Button("确认切换为本地文件夹").Label("确认切换为本地文件夹").OnClick(func() {
									m.confirmLocalFolder(c, false)
								})
								ui.Button("取消").Label("取消").OnClick(func() {
									m.cancelDestEdit()
								})
							})
						})
					})

					ui.Show(func() bool { return m.destEditMode.Get() == destEditToApplePhotos }, func() {
						ui.Column().Style(s.Width(s.Fill), s.Gap(8)).Children(func() {
							ui.Text("目标：Apple 照片").Style(valueTextStyle)
							m.photosPermissionBlock(c)
							ui.Show(func() bool { return m.destActionErr.Get() != "" }, func() {
								ui.Text(m.destActionErr).Style(errorTextStyle).Role(ui.RoleAlert)
							})
							ui.Row().Style(wrappedButtonRowStyle).Children(func() {
								ui.Button("确认切换为 Apple 照片").Label("确认切换为 Apple 照片").Disabled(func() bool {
									return m.photosAuthLoading.Get()
								}).OnClick(func() {
									m.confirmApplePhotos(c)
								})
								ui.Button("取消").Label("取消").OnClick(func() {
									m.cancelDestEdit()
								})
							})
						})
					})

					ui.Show(func() bool { return m.destEditMode.Get() == destEditLocalFolderPath }, func() {
						ui.Column().Style(s.Width(s.Fill), s.Gap(8)).Children(func() {
							ui.Text("更改本地文件夹目录").Style(valueTextStyle)
							ui.Text(m.pendingFolderPath).Style(wrappedPathStyle)
							ui.Show(func() bool { return m.destActionErr.Get() != "" }, func() {
								ui.Text(m.destActionErr).Style(errorTextStyle).Role(ui.RoleAlert)
							})
							ui.Row().Style(wrappedButtonRowStyle).Children(func() {
								ui.Button("选择文件夹").Label("选择文件夹").OnClick(func() {
									m.chooseFolderDraft(c)
								})
								ui.Button("确认更改目录").Label("确认更改目录").OnClick(func() {
									m.confirmLocalFolder(c, true)
								})
								ui.Button("取消").Label("取消").OnClick(func() {
									m.cancelDestEdit()
								})
							})
						})
					})
				})
			})
		})
	})
}

func (m *panelModel) settingsAdvancedNetworkSection(c *ui.Context) {
	ui.Column().Style(sectionStyle).Children(func() {
		ui.Row().Style(hRowCenter).Children(func() {
			ui.Button(func() string {
				if m.settingsAdvancedNetExpanded.Get() {
					return "高级网络覆盖 ▾"
				}
				return "高级网络覆盖 ▸"
			}).Label("高级网络覆盖").Style(lowWeightBtnStyle).OnClick(func() {
				m.settingsAdvancedNetExpanded.Set(!m.settingsAdvancedNetExpanded.Peek())
			})
		})

		ui.Show(func() bool { return m.settingsAdvancedNetExpanded.Get() }, func() {
			ui.Box().Style(cardBoxStyle).Children(func() {
				ui.Column().Style(s.Width(s.Fill), s.Gap(8)).Children(func() {
					m.hostInputsForm(c)
					ui.Row().Style(wrappedButtonRowStyle).Children(func() {
						ui.Button("应用地址").Label("应用地址").OnClick(func() { m.applyHosts(c) })
						ui.Button("恢复自动探测").Label("恢复自动探测").OnClick(func() { m.resetHostsToAuto(c) })
					})
				})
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
							ui.Text(d.DeviceName).Style(filenameStyle)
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

func (m *panelModel) settingsSystemSection(c *ui.Context) {
	ui.Column().Style(sectionStyle).Children(func() {
		ui.Text("系统与启动").Style(sectionHeaderStyle)
		ui.Switch(m.openAtLogin, "开机自启").OnChange(func() {
			m.toggleOpenAtLogin()
		})
		ui.Row().Style(s.Width(s.Fill), s.Align(s.Center), s.Gap(8), s.Wrap(true)).Children(func() {
			ui.Text("当前版本：v" + appVersion).Style(s.Of(s.Grow(1), s.MinWidth(0), s.FontSize(12), s.TextColor(s.Palette.Text)))
			ui.Button(func() string {
				if m.updateChecking.Get() {
					return "检查中…"
				}
				return "检查更新"
			}).Label("检查更新").Disabled(func() bool {
				return m.updateChecking.Get()
			}).OnClick(func() {
				m.checkForUpdateManual(c)
			})
		})
		ui.Show(func() bool { return m.updateStatusKind.Get() == updateStatusUpToDate }, func() {
			ui.Text(m.updateStatusMsg).Style(noticeTextStyle).Role(ui.RoleStatus)
		})
		ui.Show(func() bool { return m.updateStatusKind.Get() == updateStatusError }, func() {
			ui.Text(m.updateStatusMsg).Style(errorTextStyle).Role(ui.RoleAlert)
		})
		ui.Show(func() bool { return m.updateStatusKind.Get() == updateStatusAvailable }, func() {
			ui.Box().Style(updateCardStyle).Role(ui.RoleStatus).Children(func() {
				ui.Column().Style(s.Width(s.Fill), s.Gap(6)).Children(func() {
					ui.Text(m.updateStatusMsg).Style(s.Of(s.Width(s.Fill), s.MinWidth(0), s.FontSize(12), s.FontWeight(s.Semibold), s.TextColor(s.Palette.Text)))
					ui.Show(func() bool { return m.updateSummary.Get() != "" }, func() {
						ui.Text(m.updateSummary).Style(wrappedPathStyle)
					})
					ui.Row().Style(wrappedButtonRowStyle).Children(func() {
						ui.Button("前往下载").Label("前往下载").OnClick(func() {
							m.openUpdateDownload(c)
						})
					})
				})
			})
		})
	})
}
