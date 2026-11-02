# Android 12（API 31）基线：功能对照与限制

> 决策前提：**minSdk = 31（Android 12）**、实时抓屏、全部功能移植、中英双语、非商业开源。
> 说明：「基于 Android 12 开发」按 **最低支持 12** 理解；`targetSdk` 仍需 35/36（2026-08-31 起 Play 要求 36，侧载也建议跟上）。
> **设备现实（2026-11-01）**：项目只有 **Android 16 真机**，因此开发/验收基线为 16；Android 12 为「代码级兼容、未经真机验证」，用 API 31 模拟器与云真机冒烟。

---

## 1. 结论先行

- **绝大多数功能在 Android 12 上都能做**，包括实时抓屏、悬浮窗、OCR、画符识别、统计、导出、小组件、画中画。
- **真正做不了的只有 3 类**：iOS 灵动岛/实时活动、iCloud 同步、Siri/快捷指令级系统集成。它们都有「降级替代」，不是功能缺失到不可用。
- **另有一个与版本无关的硬缺口**：画符识别依赖的第三方题库（`glyph_line.csv`/`glyph.csv`）**无分发许可**，不能随开源项目打包——原 App 也是让用户自行导入。这会让「全部功能开箱即用」缺一块，需要产品上做取舍。
- Android 12 独有的坑集中在：**前台服务后台启动限制、悬浮窗触摸/被游戏屏蔽、分区存储、通知权限（13+）**。

---

## 2. 逐功能对照

图例：✅ 等价实现 ｜ 🟡 近似/降级 ｜ ❌ Android 12 不可实现

### 2.1 捕获与显示

| 原 iOS 功能 | Android 12 实现 | 结论 |
|---|---|---|
| 实时抓屏（ScreenCaptureKit / ReplayKit 广播） | MediaProjection + ImageReader + 前台服务（`mediaProjection` 类型） | ✅（12 上 token 可复用，反而比 14+ 宽松） |
| 悬浮预览窗（PiP 样式浮窗） | `SYSTEM_ALERT_WINDOW` + `TYPE_APPLICATION_OVERLAY` 小窗 | ✅ |
| 画中画序列查看（PiP） | Android PiP（API 26+） | ✅（游戏全屏时 PiP 可悬浮，但会占一块屏幕） |
| 灵动岛 / 实时活动（Live Activity） | 无常驻系统级实时活动；Android 16 才有 Live Updates | ❌ **不可实现**；替代：常驻通知（自定义 RemoteViews）+ 悬浮 HUD |
| 锁屏实时进度 | 普通通知（锁屏可见，但非实时活动样式） | 🟡 |
| 控制中心控制 | Quick Settings Tile（TileService） | 🟡（需用户手动添加磁贴，无法被语音/自动化直接触发） |
| 主屏小组件 / 锁屏小组件 | App Widget（Glance）；锁屏小组件 Android 12 不支持 | 🟡（主屏 ✅，锁屏 ❌） |
| 录屏/存视频（调试） | VirtualDisplay + MediaCodec/MediaRecorder | ✅ |
| 音乐共存 | AudioPlaybackCapture（10+）或不采音频 | ✅ |

### 2.2 识别

| 原 iOS | Android 12 | 结论 |
|---|---|---|
| Vision 文本识别 | ML Kit Text Recognition v2（bundled，中文模型含拉丁；离线） | ✅，但置信度语义与阈值要重标 |
| Vision 文本框坐标 | ML Kit `Text.Element.boundingBox` | ✅（坐标语义不同，需重算） |
| CoreGraphics 像素/裁剪 | Bitmap + Canvas + 像素数组 | ✅ |
| CoreImage 颜色分析 | 自写 RGB/HSV 判定 | ✅ |
| 图像解码（ImageIO） | BitmapFactory / ImageDecoder（12 可用） | ✅ |
| 文本置信度门限 | ML Kit 提供元素级 confidence（版本差异需实测） | 🟡 需验证并重设门限 |

### 2.3 画符识别（全部功能的一部分）

| 能力 | Android 12 | 结论 |
|---|---|---|
| 节点阵列标定、笔画边缘检测、形状匹配 | 纯像素算法，Kotlin 重写 | ✅ |
| 序列预测 | 查表 + 约束，纯逻辑 | ✅（**但题库不能打包，需导入**） |
| 输入校验（接受/拒绝/重画） | 纯逻辑 + 帧时间 | ✅ |
| 20 Hz 采样与调度 | 可做到，取决于机型 | 🟡 中端 12 机型可能只有 5–10 fps 有效分析 |

### 2.4 系统集成

| 原 iOS | Android 12 | 结论 |
|---|---|---|
| App Intents / 快捷指令 / Siri | ShortcutManager 快捷方式、TileService；无 Siri 等价物 | 🟡 手动触发可以，语音/自动化不行 |
| 辅助触控按钮 | 悬浮球（自绘） | ✅ |
| App Group（主 App ↔ 扩展共享） | 同应用内共享（无需扩展机制） | ✅ 反而更简单 |
| iCloud 同步 | 无 iCloud；自建服务/WebDAV/文件导出 | ❌ **不可实现**；替代：本地 + 手动导出/自建同步 |
| 后台常驻抓屏 | 前台服务；Android 12 限制「从后台启动 FGS」 | 🟡 需用户从 App 内启动；被杀后要重新授权 |

### 2.5 数据与统计（与平台无关）

| 能力 | Android 12 | 结论 |
|---|---|---|
| 本地历史（SwiftData） | Room | ✅ |
| 统计口径 / 图表 | 纯逻辑 + Compose/图表库 | ✅ |
| CSV 导出（v1 schema） | 同 schema | ✅（可与 iOS 数据合并） |
| 小组件摘要 | Glance App Widget | ✅ |

---

## 3. Android 12 上确实做不到的事（清单）

1. **灵动岛 / Live Activity**：系统没有常驻、可实时更新的「岛」；最多用常驻通知 + 悬浮窗模拟，观感与交互都不同。
2. **iCloud 同步**：只能用本地存储 + 导出/自建同步；跨设备无缝同步要自己搭服务。
3. **Siri / 快捷指令 / 控制中心原生集成**：只有磁贴与桌面快捷方式，无法做到语音或系统级一键触发。
4. **锁屏小组件**：Android 12 不支持（后续版本也未全面开放）。
5. **单应用捕获（Android 14+）**：12 只能整屏捕获——对本项目无影响，反而够用。
6. **免授权/静默抓屏**：任何版本都要用户授权；12 每次启动都要走一次授权弹窗。
7. **绕过游戏屏蔽**：若 Ingress 使用 `HIDE_OVERLAY_WINDOWS`，悬浮窗会被隐藏，且无合法绕过手段。
8. **免 root 后台自启抓屏**：12 禁止后台启动前台服务，必须用户手势触发。

> 另外两条不是"Android 12 做不到"，但会影响"全部功能"的完整性：
> - **画符题库**：第三方数据无许可、不可再分发 → 必须「用户导入」或「自建题库」。
> - **准确率**：换 OCR 后所有阈值要重新标定，12 时代中端机的算力也更弱。

---

## 4. 权限与系统配置清单（12 为基线，13+ 需额外处理）

| 权限/配置 | 用途 | 说明 |
|---|---|---|
| `FOREGROUND_SERVICE` + `foregroundServiceType="mediaProjection"` | 抓屏常驻 | 12 不强制校验类型，14+ 强制；先声明 |
| `SYSTEM_ALERT_WINDOW` | 悬浮 HUD | 特殊权限，需引导用户去设置页开启 |
| `POST_NOTIFICATIONS` | 前台服务通知 | **13+ 运行时权限**；12 无需，但代码要兼容 |
| 通知渠道 | 常驻通知 | 12 必须建渠道 |
| 存储：SAF / MediaStore | 导入截图、导出 CSV | 分区存储（11+），不要用 `WRITE_EXTERNAL_STORAGE` |
| `SCHEDULE_EXACT_ALARM` | 定时任务 | 本项目不需要，别加 |
| 电池优化白名单 | 长时间抓屏 | 引导用户关闭省电限制（厂商 ROM 差异大） |
| 无障碍服务 | 不使用 | 不引入，减少审核与合规风险 |

---

## 5. Android 12 特有的工程坑

1. **前台服务后台启动限制（Android 12）**：从后台/广播里 `startForegroundService` 会抛 `ForegroundServiceStartNotAllowedException`。所有启动都必须来自用户可见操作。
2. **悬浮窗触摸**：Android 12 起，非可信悬浮窗若遮挡触摸会被系统拦截；**小尺寸 HUD 不影响游戏操作**，全屏不透明覆盖层会。游戏还可用 `HIDE_OVERLAY_WINDOWS` 直接隐藏你的窗——必须 M0 实测 Ingress 是否这么做。
3. **分区存储**：截图导入走 SAF/Photo Picker（13+ 有系统选择器，12 用 SAF），导出走 `ACTION_CREATE_DOCUMENT`。
4. **通知权限**：Android 13+ 要动态申请 `POST_NOTIFICATIONS`，否则前台服务通知不可见（服务仍可跑，但用户看不到状态，体验差且易被系统清理）。
5. **VirtualDisplay 生命周期**：12 上 token 可复用，但旋转/分辨率变化仍建议重建；锁屏/切后台可能触发 `onStop`，要能优雅恢复。
6. **算力**：Android 12 时代的中端机（骁龙 7 系/天玑 8 系）连续抓屏 + OCR 会明显发热降频，采样率要自适应。

---

## 6. 建议的测试矩阵

| 版本 | 目的 |
|---|---|
| Android 12（基线真机） | 主验收：抓屏、悬浮窗、OCR、功耗 |
| Android 13/14 | 通知权限、单应用捕获默认值差异、FGS 类型强制 |
| Android 15/16 | 会话重新授权、共享提示条、锁屏中断、Live Updates（可选增强） |

> 只测 12 不够：targetSdk 36 的应用在 15/16 上行为不同，尤其抓屏授权与 FGS。

---

## 7. 一句话总结

**Android 12 能承载「全部功能」的 90%**：抓屏、悬浮窗、OCR、画符、统计、导出、小组件都能做；丢掉的是灵动岛、iCloud、Siri 三件「苹果生态专属」，用「常驻通知 + 悬浮 HUD + 本地/自建同步 + 磁贴」替代。真正需要提前决策的是：**画符题库怎么来**（导入 or 自建），以及**要不要为了灵动岛体验把最低版本抬到 Android 16**（不推荐）。
