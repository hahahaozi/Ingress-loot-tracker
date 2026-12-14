# 掉落统计（Ingress 掉落物资统计与画符辅助 · Android）

移植自 [Dynamic-Glyph](https://github.com/ChestnutLUO/Dynamic-Glyph)（iOS，Swift）的**非官方**自用工具：
实时抓屏识别 Ingress 的 hack 掉落（物品 / 数量 / 物品等级 / 稀有度 / 红字倍率 / 结果页），
自动入库、出统计与图表、按 iOS `format_version 1` 导出 CSV；同时保留画符识别与序列预测。

- 包名 `io.loottracker.ingress`，应用名「掉落统计」
- 版本 **0.4.1-m4（build 6）**；`minSdk 31`（Android 12+），`targetSdk 36`
- 真机基线：OnePlus PJE110 / **Android 16**，1264×2780 @560dpi
- 数据**只存在本机**（SQLite + 应用私有目录），不联网、不上传

---

'声明：本网站的产生全靠deepseel-V4.1-Flash蹬的猛，让我们谢谢梁圣！'

---

## 当前状态

**阶段：M5「用户端化」进行中。** M0–M4 已封板并在真机验证，M5 已完成 M5-1/M5-2/M5-3，M5-4/5/6 待做。

现在它已经是一个**能日常用**的 App：装好后进游戏前点一下「开始采集」，之后什么都不用管——
检测到画符界面自动开录，画完自动读面板、自动入库，主界面和统计图表里直接看结果。

| 里程碑 | 内容 | 状态 |
|---|---|---|
| M0 | 可行性探针：Ingress 无 `FLAG_SECURE`、悬浮窗能盖住游戏、整屏抓屏功耗曲线 | ✅ 真机通过 |
| M1 | 归组进 App、SQLite 入库、记录与统计界面、掉落 HUD、换机自校准 | ✅ 真机通过 |
| M2 | CSV 导出、设置页、校准向导、失败原因、画符助手、全自动链路 | ✅ 真机通过 |
| M3 | 三段状态机、门等级颜色识别、结果页百分比、命令频道、面板完整度 | ✅ 封板（0.3.0-m3） |
| M4 | 稀有度（固定表 + 面板斜条）、红字倍率、slot 精确化 | ✅ 封板（0.4.1-m4） |
| M4.5 | 统计可视化（趋势 / 物品排名 / 稀有度 / 门等级） | ✅ 真机验证 |
| M5-1/M5-2 | 首启权限流 + 用户端主界面（探针收进开发者入口） | ✅ 真机验证 |
| M5-3 | 游戏前台检测：不玩时暂停识别，省电 | ✅ 检测部分真机验证 |
| M5-4/5/6 | HUD 用户化 / 设置整理 / 发布工程 | ⬜ 待做 |

### 已验证的关键事实

- **抓屏**：Ingress 没有 `FLAG_SECURE`，MediaProjection 能拍到完整清晰的游戏画面；整屏 1264×2780、2 fps 稳定、CPU ≈18%
- **识别准确率**（M0 留出样本，6 面板 / 20 件）：物品名 / 数量 / 等级 均 **100%**，精确率 **100%**
- **CSV**：iOS v1 规范、52 列、UTF-8 无 BOM、CRLF；**已填 46 列**
- **面板像素读数**（M4）：稀有度斜条与数量红字在真机上读出并用裁剪留证（`probe/rarity/` 下的审计图），
  facts 配对修复后 `factsApplied` 由 3 → 26，普通面板覆盖率 2/6 → 6/6
- **入库规模**：真机累计 212 行物品级导出记录，改动前后逐列比对无丢失
- **离线回归**：`tools/check-all.ps1` 共 **18 项**，全绿（含归组、CSV、画符 142 例、命令频道、稀有度目录、像素读色、数量段定位、图表算数）

### 已知缺口（如实记录）

1. **普通 hack（不画符）的兜底已写、待真机复验**：原实现只认「画符界面」一个入口，跳过画符的 hack 完全不入库；
   现已在待机阶段加面板信号探测（结果页 / 奖励面板标题 / 双列物品行），命中即进入面板监视。
2. **系统浮层会让前台检测误判「离开游戏」**：已加 10 秒宽限 + 系统浮层白名单（侧边栏、游戏助手等），待复验。
3. **无障碍后端**尚未实机观察过暂停行为；默认走「使用情况统计」，无障碍只是可选后端。
4. `slot` 为「行序 × 2 + 列」近似；`panel_effects`（如 `ITO EN (+)` 效果行）未读。
5. 稀有度「像素读数」只在**多稀有度物品**（护盾 / 散热 / 多重入侵 等）上有意义，带等级物品等按固定表留空。

## 快速开始

工具链不在 PATH 里，脚本里已用绝对路径封好。本机默认 PowerShell 执行策略禁止直接跑 `.ps1`，
命令要带 `-ExecutionPolicy Bypass`；脚本文件本身是 **UTF-8 with BOM**。

```powershell
$env:JAVA_HOME    = '%JAVA_HOME%'
$env:ANDROID_HOME = '%ANDROID_HOME%'

powershell -NoProfile -ExecutionPolicy Bypass -File scripts\m0.ps1 check    # 环境自检
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\m0.ps1 build    # → dist\m0-probe-debug.apk
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\m0.ps1 install  # 需先接上手机
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\m0.ps1 launch   # 启动主界面
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\m0.ps1 collect  # → captures\m0\
```

没有设备也能验证「能不能编译」：`build` 不依赖真机；纯逻辑回归用 `tools/check-all.ps1`。

### 首次使用

1. 装好打开，首页「准备情况」会列出四项：**通知 / 悬浮窗 / 电池不优化 / 投屏**，缺哪个点哪个。
2. 点 **开始采集** → 系统投屏对话框：默认「**单个应用**」，选 Ingress 即可（省电、也不碰别的应用的画面）。
   若某机型选单个应用抓不到画面，可在设置里打开「锁定整屏」。
3. 回游戏，正常 hack：画符 / 不画符都会被记录；不玩游戏时自动暂停识别省电。
4. 首页「统计图表」「记录与统计」看结果；设置里可导出 CSV。

> **开发者入口**：连点首页标题 **7 次** 进入探针页（原 M0 探针 + 18 个调试按钮 + 全部 adb 命令）。
>
> 广播命令（不经 Activity 生命周期，测试不用重启 App）：
> `adb shell am broadcast -n io.loottracker.ingress/.LootCommandReceiver -a io.loottracker.ingress.COMMAND -e auto <cmd>`，
> `cmd` ∈ `db_selftest` `context_selftest` `db_dump` `db_delete -e id <id>` `ingest` `fg_check` `backfill_rarity`
> `export_csv` `ocr_one` `hud_on` `hud_off` `auto_record` `stroke_read` `detect_frame`。

## 目录结构

```
app/src/main/java/io/loottracker/ingress/   Android 应用（49 个类，纯逻辑类不依赖 Android，可在 PC 上离线校验）
tools/                                      PC 侧离线回归（Java main + PS 脚本，18 项）
scripts/m0.ps1                              工具链自检 / 构建 / 装机 / 取证据 一键脚本
docs/                                       方案、决策（ADR）、各里程碑报告、真机证据
dist/                                       构建产物（APK，gitignore）
captures/                                   采集数据（帧 / 截图 / 审计图；不提交到仓库，合规要求）
_ref/Dynamic-Glyph/                         只读参考仓库（iOS 原项目，gitignore）
```

## 功能一览

| 能力 | 状态 | 说明 |
|---|---|---|
| 实时抓屏 | ✅ | MediaProjection 连续流；三段状态机：待机 1 fps / 画符 200 ms / 面板监视 1 fps |
| 画符识别 | ✅ | 节点 + 边集几何识别，142 个画符单笔全部命中；序列预测可用 |
| 命令频道 | ✅ | `more/less/simple/complex` 四词，key 类与 speed 类可并存，命令用掉即失效 |
| 门等级 | ✅ | 调色板颜色识别 L1–L8；20 分钟内「最后一次识别到的」持续有效，冲突会标记 |
| 面板 OCR | ✅ | Portal / 奖励双面板、四 ROI、物品名 + 数量 + 物品等级 |
| 稀有度 | ✅ | 固定目录表 + 多稀有度物品读面板斜条；来源记 `fixed` / `read` / `unreadable` |
| 红字倍率 | ✅ | 只认「数量框整段就是 `xN`」时的红字，避免把红色 `L4` 读成倍率 |
| slot | ✅ 近似 | 行序 × 2 + 列；精确化需保留每件物品 bbox（未做） |
| 结果页 | ✅ | 速度奖励 % / hack 加成；`speed_bonus == 0` ⇒ 画符失败 |
| 入库 | ✅ | SQLite（DB v4），内容签名幂等，重复面板合并，门等级冲突标记 |
| 统计 | ✅ | 总体 / 物品累计 / 按传送门 / 按天 / 稀有度 / 红字倍率 + 自绘图表（今日 / 7 天 / 30 天 / 全部） |
| CSV 导出 | ✅ 46/52 | 见下节 |
| HUD | ✅ | 收起时**只占一行**（本次掉落摘要），点一下展开「累计 + 最近 3 次」；可拖动记住位置、触摸穿透可切；位置避开 OCR 区域 |
| 换机自校准 | ✅ | 校准向导：用最新一帧自动对齐面板 ROI，可保存并应用 / 恢复 M0 默认 |
| 前台检测省电 | ✅ | 使用情况统计（默认）/ 无障碍 / 关闭，三选一；不玩时暂停识别 |
| 阵营 / 语言来源 | ⬜ 不做 | 所有者决定不识别（`portal_faction` / `player_faction` / `portal_alignment` / `capture_mode` / `game_language_source`） |

## CSV 导出（52 列，已填 46）

按 iOS `GEAR_EXPORT_FORMAT.md` 的 `format_version 1` 列序输出：UTF-8 **无 BOM**、**CRLF**、RFC 4180、
一个物品一行、按时间排序、表头固定 52 列。规范关键条款：**空白 = 未知，绝不是 0 或 false**。

故意留空的 6 列及原因：

| 列 | 原因 |
|---|---|
| `panel_effects` | 需读取 ITO EN 效果行，当前未解析 |
| `capture_mode` / `game_language_source` | 所有者决定不做 |
| `portal_faction` / `player_faction` / `portal_alignment` | 阵营信息，所有者决定不识别 |

M4 起新填：`rarity` / `rarity_source`（物品目录 + 面板斜条）、`multiplied`（数量红字）、`slot`（行×2+列）。

## 关键约束（先读）

1. **许可**：沿用原项目的 **PolyForm Noncommercial 1.0.0**——代码与文档禁止商用，名称/图标不授权；
   必须换名换图标，并附 `Required Notice`。要 MIT/GPL 只能独立实现（已决定不做）。
   完整条文与上游 `Required Notice` 见 [LICENSE](LICENSE)。
2. **游戏 ToS**：Niantic 将非官方软件列为作弊，封号风险由使用者承担；本项目与 Niantic 无关。
3. **题库**：画符识别依赖的第三方题库无分发许可，只能由用户导入。
4. **不打包**：游戏截图、第三方题库、原始录制不进入仓库（`captures/`、`_ref/`、`dist/` 已 gitignore）。
5. **隐私**：数据只在本机；抓屏内容只在内存中分析，除调试审计图外不落盘（面板帧保留最近 600 帧、自动滚动清理）。

## 文档

| 文档 | 内容 |
|---|---|
| [docs/M5-进展.md](docs/M5-进展.md) | **当前进度**：M5-1/2/3 已做与待做、两个已知缺口、真机证据 |
| [docs/M4-报告.md](docs/M4-报告.md) | M4 收尾：稀有度/红字/slot 的实现、技术决定、验证步骤、边界 |
| [docs/M3-封板报告.md](docs/M3-封板报告.md) | M3 封板：能力表、明确不做项、面板完整度 5 列、CSV 42/52 |
| [docs/决策记录.md](docs/决策记录.md) | **ADR-001 ~ ADR-051**（每个决定的理由，改代码前先查） |
| [docs/可行性评估与移植方案.md](docs/可行性评估与移植方案.md) | 主报告：功能盘点、可移植性、平台对照、风险、里程碑 |
| [docs/android12-功能对照与限制.md](docs/android12-功能对照与限制.md) | Android 12 能做什么/不能做什么、替代方案、权限 |
| [docs/系统版本适配策略.md](docs/系统版本适配策略.md) | 12–17 自动适配：能力矩阵、策略模式、降级表 |
| [docs/M0-收尾与差距清单.md](docs/M0-收尾与差距清单.md) · [docs/m0-验证报告.md](docs/m0-验证报告.md) | M0 实测结果与差距 |
| [docs/M2-收尾报告.md](docs/M2-收尾报告.md) · [docs/M3-交接文档.md](docs/M3-交接文档.md) | M2/M3 交接（换机器/换会话可续接） |
| [docs/交接包.md](docs/交接包.md) | 换工作区/换会话的接手说明 |
| [docs/research/](docs/research/) | 代码资产、数据模型、Swift→Kotlin 映射、Android 平台调研 |

## 版本历史

| 版本 | 内容 |
|---|---|
| 0.3.0-m3 (build 4) | M3 封板：面板完整度 5 列 + 门等级冲突标记，CSV 42/52 |
| 0.4.0-m4 (build 5) | M4：稀有度（固定表 + 斜条）/ 红字倍率 / slot 精确化，CSV 46/52 |
| 0.4.1-m4 (build 6) | M4 真机验证后三处修复（数量段覆盖率 / 右列斜条 / facts 配对）+ 读色留证 |
| — | M4.5 统计可视化、M5-1/2/3 已在主线，**版本号暂不升**（全部做完再升 0.5.0-m5，见 ADR-050/051） |

## 下一步

1. **复验两个已知缺口**：普通 hack（不画符）兜底、系统浮层不再误暂停——各跑一次真实对局确认。
2. **M5-4 HUD 用户化**：现在已有拖动 / 展开 / 穿透，缺的是「默认收起或展开、显示哪些字段、显隐开关」这些用户可配项，以及设置页入口。
3. **M5-5 设置整理**：按「采集 / 识别 / 外观 / 数据」分组，把探针页里常用的调试项收进来。
4. **M5-6 发布工程**：release 签名（当前 `dist` 里的包是 debug 签名）、构建脚本、更新日志与首启引导。
