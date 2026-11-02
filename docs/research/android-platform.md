# Android 端可行性调研：Ingress 物资识别移植

**结论**：可行，但只能自签名 APK 侧载；抓屏、图像/OCR 管道、悬浮窗须全部重写。基线 Android 16（API 36）/17（API 37）已发布；Android 更开放，代价是会话级授权与合规风险。

## 1 实时抓屏

- **硬约束**：target 14+ 须声明 `FOREGROUND_SERVICE_MEDIA_PROJECTION` 与 `foregroundServiceType="mediaProjection"`；顺序：`createScreenCaptureIntent()` → 启前台服务 → `getMediaProjection()`，未声明类型会抛 `MissingForegroundServiceTypeException`（[媒体投影](https://developer.android.com/media/grow/media-projection)、[FGS 类型](https://developer.android.com/develop/background-work/services/fgs/service-types)）。
- **每次会话授权**：token 只能调一次 `createVirtualDisplay()`，14+ 重复用抛 `SecurityException`；旋转需重开会话。
- 14+ 默认单应用捕获（排除状态栏/通知），可用 `MediaProjectionConfig` 强制整屏，OEM 可覆盖（[应用共享](https://developer.android.com/about/versions/14/features/app-screen-sharing)）。
- 15 QPR1+ 常驻共享 chip、锁屏即停；target 35+ 禁止 `BOOT_COMPLETED` 启 mediaProjection FGS；靠悬浮窗豁免后台启 FGS 须先可见（[Android 15 变更](https://developer.android.com/about/versions/15/behavior-changes-15)）。
- `FLAG_SECURE` 窗口捕获为黑屏（[FLAG_SECURE](https://developer.android.com/reference/android/view/WindowManager.LayoutParams#FLAG_SECURE)）；Ingress 是否启用需实测。
- **帧率/分辨率**：可自定 VirtualDisplay 宽高降采样；帧率随屏幕合成、无保证。1080p RGBA 每帧 8 MB，读帧+OCR 实际仅 2–10 fps（估），需 `acquireLatestImage` 丢帧；耗电属重负载，官方无量化数据。
- **更轻替代**：无障碍 `takeScreenshot`（需开启、有间隔、FLAG_SECURE 报错），但读节点对 Unity 渲染基本无文本（[AccessibilityService](https://developer.android.com/reference/android/accessibilityservice/AccessibilityService)）；Shizuku/root 走 adb 截图（非 root 重启需重配）（[Shizuku](https://shizuku.rikka.app/guide/setup/)）。悬浮窗自绘不算采集。

## 2 悬浮窗

- `SYSTEM_ALERT_WINDOW` 是特殊权限：`canDrawOverlays()` + 跳 `ACTION_MANAGE_OVERLAY_PERMISSION` 手动开启；`TYPE_APPLICATION_OVERLAY` 可盖全屏游戏（[权限](https://developer.android.com/reference/android/Manifest.permission#SYSTEM_ALERT_WINDOW)）。
- **触摸冲突**：Android 12+ 起 `TYPE_APPLICATION_OVERLAY` 不被信任，触摸穿透被拦截——全屏透明 `FLAG_NOT_TOUCHABLE` 层会让游戏点不动（[Android 12 变更](https://developer.android.com/about/versions/12/behavior-changes-all)）；游戏可用 `HIDE_OVERLAY_WINDOWS` 屏蔽悬浮窗（[权限](https://developer.android.com/reference/android/Manifest.permission#HIDE_OVERLAY_WINDOWS)）。
- 录屏 chip 只提示不阻断；悬浮窗会入画需实测。只做小 HUD。

## 3 端上 OCR

- ML Kit Text Recognition v2：中/日/韩/拉丁/天城文；bundled 约 4 MB/脚本/架构（离线、无 GMS 可用），unbundled 约 260 KB 走 Play Services 动态下载；minSdk 23；中/日/韩各需单独脚本库，包体叠加；返回块/行/元素与边界框，便于按槽位过滤；官方称拉丁多数设备实时，其他文种更慢（[v2](https://developers.google.com/ml-kit/vision/text-recognition/v2)、[接入](https://developers.google.com/ml-kit/vision/text-recognition/v2/android)）。
- 推理全在端上、图像不上传；受 Google APIs ToS 约束（[条款](https://developers.google.com/ml-kit/terms)）。
- **选型**：先 bundled 中文模型；需自定义词表/更高精度再上 PaddleOCR（Apache-2.0）+ onnxruntime（MIT）（[PaddleOCR](https://github.com/PaddlePaddle/PaddleOCR)、[onnxruntime](https://github.com/microsoft/onnxruntime)）；Tesseract 对游戏字体与中文偏弱。
- 系统 OCR：Android 无公开系统级 OCR API，实际只能选 ML Kit 或自建。
- 单帧延迟：1080p 裁剪图约几十~几百 ms。

## 4 Google Play 政策

Play 未见「屏幕捕获 App」专门条款，风险来自：

- D&NA 明列「影响其他应用玩法的游戏作弊 App」与「违反第三方 ToS 使用 API」（[Device and Network Abuse](https://support.google.com/googleplay/android-developer/answer/9888379)）；**真实执法**：Niantic 称已与应用商店合作下架数百个第三方应用，使用修改版可永久封号（[存档](https://web.archive.org/web/20220922144757/https://nianticlabs.com/news/cheatingupdate-121919)）；Yaba Sanshiro 疑因 cheat 被同政策下架（[记录](https://emulation.gametechwiki.com/index.php/Yaba_Sanshiro)）。
- 上架须尊重 `FLAG_SECURE`、不得绕过（同页；无障碍工具仅豁免且不得外传）。
- 无障碍需权限声明表+显著披露，自动化用途受限（[无障碍政策](https://support.google.com/googleplay/android-developer/answer/10964491)）。
- 悬浮窗无专门条款，遮挡/干扰其他应用可落入 D&NA。
- mediaProjection FGS 需在 Play Console 声明用途、可能交演示视频（[FGS 声明](https://support.google.com/googleplay/android-developer/answer/13392821)）；2026-08-31 起新应用/更新须 target 36（[target API](https://support.google.com/googleplay/android-developer/answer/11926878)）。
- **不上架差异**：侧载绕过审核，仍受 Play Protect 扫描、未知来源安装限制；Niantic ToS 封号风险不变。

## 5 结论表

| 能力 | Android vs iOS |
|---|---|
| 抓屏 | 略易：可编程取帧；但每次授权、锁屏即停 |
| OCR | 相近：ML Kit 端侧 vs iOS Vision |
| 悬浮窗 | 更易：全局可盖（iOS 无） |
| 后台保活 | 更难：FGS 类型+厂商杀后台 |
| 上架合规 | 更难：Play 明确禁游戏辅助 |
| 存储/同步 | 存储相近；同步更难（无 CloudKit 等价） |
| UI | 全重写 |

**移植必须重写**：抓屏（MediaProjection+ImageReader）、图像管道（解码/裁剪/缩放/读条）、OCR（ML Kit）、悬浮窗（WindowManager+触摸策略）、后台保活（FGS/电池白名单/自启）、存储同步（Room/文件）、UI（Compose）。

## 不确定 / 需真机实测

- 机型实际 fps、端到端延迟、功耗、发热
- 悬浮窗是否入画
- Ingress 是否 FLAG_SECURE、`HIDE_OVERLAY_WINDOWS`、过滤遮挡触摸
- 无障碍 `takeScreenshot` 最小间隔与 ROM 可用性
- Android 17 官方变更未见抓屏新限制，需回归（[Android 17](https://developer.android.com/about/versions/17)）
- ML Kit 中文游戏字体准确率（需样本集）
- 厂商 ROM 对 FGS/自启/悬浮窗限制
