# Ingress 掉落物资统计与画符辅助（Android）

移植自 [Dynamic-Glyph](https://github.com/ChestnutLUO/Dynamic-Glyph)（iOS，Swift）的非官方工具：
通过实时抓屏识别 hack 掉落的物资与结果，形成统计；同时保留画符识别与序列预测。

## 当前状态

- 阶段：**M3 进行中**
  - M2 已完成：A CSV 导出 / B 设置页 / C 校准向导 / D 失败原因统计 / E 画符助手，
    外加「进游戏画符 → 自动开录 → 自动停 → 自动 OCR → 自动入库」全自动链路（[M2 收尾报告](docs/M2-收尾报告.md)）
  - M3 已完成第一版：三段状态机（待机 1 fps / 画符 200 ms / 面板监视 1 fps）、
    门等级**颜色识别**（L1–L8 调色板）、结果页百分比；均已装真机，**待真实对局验证**（[M3 交接文档](docs/M3-交接文档.md)）
- ✅ **M2 真机验证要点**：
  - CSV 导出：iOS v1 / 52 列 / CRLF / 无 BOM
  - 本地库：13 项自检、幂等入库、重复面板合并
  - 符阵检测：真机帧 11/11 命中；App 白底界面、掉落面板均不误判
  - **屏幕笔画提取**：从画符截图还原节点/边并查表；单笔画识别 142/142（合成端到端）
  - **序列级验收**：3 局完全命中官方序列（如 `destroy,impure,truth`、`escape,shapers,harm`）
  - 采集间隔 200 ms（实测中位数 218 ms）、JPEG 帧约 200 KB、帧目录保留最近 600 帧
  - 一键离线回归：`powershell -ExecutionPolicy Bypass -File tools/check-all.ps1` → 8/8 PASS
- ✅ **M0 真机实测通过（OnePlus PJE110 / Android 16）**：
  - **Ingress 没有 `FLAG_SECURE`，MediaProjection 能拍到完整清晰的游戏画面**（最关键的未知数，答案是好的）
  - 悬浮窗能盖在游戏上，未被 `HIDE_OVERLAY_WINDOWS` 屏蔽
  - 整屏捕获 1264×2780，2 fps 稳定，CPU ≈18%，3 分钟内 thermal 0 / 31 °C
- 📊 M0 留出样本（6 面板 / 20 件）：物品名 **100%**、数量 **100%**、等级 **100%**、精确率 **100%**
- ✅ **M1 已完成并在真机验证**：
  - **归组进 App**（`HackGrouper`）：与 PC 脚本逐条一致（388 帧 → 8 次 hack，原始 28 / 奖励 20）
  - **本地数据库**（SQLite，字段对齐 iOS 导出规范）：幂等写入 + 内容替换 + 手工标记保留
  - **记录与统计界面**：记录列表、点开明细、长按标记无人机、物品/传送门/按天统计
  - **掉落 HUD**：只显示本次掉落明细，位置不进入 OCR 区域
  - **换机自校准**：`calibrate_roi` 一条命令，结果持久化
  - **真实采集全链路跑通**：50 帧无人机 hack → 自动归组 → 入库 1 条（`mode=DRONE`）
- 🟡 无人机分类：**首个真实样本判对**（面板在无人机界面里弹出时底栏有「召回/遥控机画面」）；
  「中途返回主界面」路径仍需手工标记（ADR-013 / ADR-018）
- 🕒 两项延后（所有者决定，不阻塞）：30–50 面板标注集、连续 10 次 hack 关联
- 👉 **接手必读：[docs/M2-交接文档.md](docs/M2-交接文档.md)**（换机器/换会话可续接：状态、证据、恢复步骤、坑）
- 🧭 **M3 开工看：[docs/M3-交接文档.md](docs/M3-交接文档.md)**（状态、待验三件事、已知问题、恢复命令）
- 范围与差距：[docs/M3-范围与差距.md](docs/M3-范围与差距.md)（CSV 52 列中恒空 26 列的逐项对应）
- 辅助：[docs/决策记录.md](docs/决策记录.md)（ADR-001~027） · [docs/M0-收尾与差距清单.md](docs/M0-收尾与差距清单.md) · [docs/m0-验证报告.md](docs/m0-验证报告.md)
- 基线：minSdk 31（Android 12），target 36；**真机测试用 Android 16**（无 12 设备，12 为代码级兼容）
- 范围：全部功能（物资识别 + 结果 + 指令 + 画符 + 统计 + 导出 + 小组件）
- 输入：实时抓屏（MediaProjection），截图导入作为辅助
- 语言：简体中文 + 英文
- 许可：**PolyForm Noncommercial 1.0.0**（沿用原项目），自签名 APK 侧载

详细结论见 [docs/m0-验证报告.md](docs/m0-验证报告.md)。

## 快速开始

工具链不在 PATH 里，用绝对路径（`scripts/m0.ps1` 里已封好）。

> ⚠️ 本机默认 PowerShell 执行策略禁止直接跑 `.ps1`，所以命令要带 `-ExecutionPolicy Bypass`。
> 脚本文件是 **UTF-8 with BOM**（否则 Windows PowerShell 5.1 会把中文读成乱码并解析失败）。

```powershell
$env:JAVA_HOME    = 'C:\SoftData\toolchains\jdk-17.0.2'
$env:ANDROID_HOME = 'C:\SoftData\toolchains\android-sdk'

# 一键：环境自检 / 构建 / 安装 / 启动 / 拉证据
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\m0.ps1 check
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\m0.ps1 build    # → dist\m0-probe-debug.apk
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\m0.ps1 install  # 需先接上手机
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\m0.ps1 launch
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\m0.ps1 collect  # → captures\m0\
```

没有设备也能验证「能不能编译」：`build` 不依赖真机。

## 目录结构

```
app/                     Android 应用模块（M0 探针；M1 起承载业务）
scripts/m0.ps1           工具链自检 / 构建 / 装机 / 取证据 一键脚本
docs/                    方案、决策、适配策略、M0 报告
_ref/Dynamic-Glyph/      只读参考仓库（不随项目分发，已 gitignore）
captures/                采集数据（截图/帧；不入库，合规要求）
```

## 关键约束（先读）

1. **许可**：本项目**沿用**原项目的 PolyForm Noncommercial 1.0.0——代码与文档禁止商用，名称/图标不授权；必须换名换图标，并附 `Required Notice`。要 MIT/GPL 只能独立实现（已决定不做）。
2. **游戏 ToS**：Niantic 将非官方软件列为作弊，封号风险由使用者承担；本项目与 Niantic 无关。
3. **题库**：画符识别依赖的第三方题库无分发许可，只能由用户导入。
4. **不打包**：游戏截图、第三方题库、原始录制不进入仓库（`captures/`、`_ref/` 已 gitignore）。

## 文档

| 文档 | 内容 |
|---|---|
| [docs/m0-验证报告.md](docs/m0-验证报告.md) | **M0 实测结果**：环境、构建、API 31 冒烟证据、未完成项、待修真缺陷 |
| [docs/可行性评估与移植方案.md](docs/可行性评估与移植方案.md) | 主报告：功能盘点、可移植性、平台对照、风险、路线、里程碑 |
| [docs/android12-功能对照与限制.md](docs/android12-功能对照与限制.md) | **Android 12 能做什么/不能做什么**、替代方案、权限、工程坑 |
| [docs/系统版本适配策略.md](docs/系统版本适配策略.md) | 12–17 自动适配：能力矩阵、策略模式、降级表、测试矩阵 |
| [docs/决策记录.md](docs/决策记录.md) | ADR + 待定项（含 M0 新增的包名/工具链决策） |
| [docs/交接包.md](docs/交接包.md) | 换工作区/换会话的接手说明 |
| [docs/research/code-assets.md](docs/research/code-assets.md) | 代码资产、数据模型、统计口径、Swift→Kotlin 映射、工作量 |
| [docs/research/android-platform.md](docs/research/android-platform.md) | 抓屏/悬浮窗/ML Kit/Play 政策调研 |

## 下一步

1. 接上 Android 16 真机，跑 `scripts/m0.ps1 check → build → install → launch → collect`，确认 **Ingress 是否 `FLAG_SECURE` 黑屏**、悬浮窗能否盖在游戏上且不挡触摸、连续抓屏的功耗/发热曲线。
2. 用探针「连拍 10 帧」采 30–50 张标注截图（简中 + 英文，portal + bonus 面板），标注清单提交成 CSV，原始图不入库。
3. 在探针里加 OCR 调试入口，跑 ML Kit 中英模型，出「物品名/数量/等级」准确率基线。
4. 把 HUD 空间上避开游戏交互区（Android 12+ 的触摸遮挡会让 overlay 区域内的触摸不透传，见 M0 报告 §5.5）；把模拟器冒烟固化成回归命令。
