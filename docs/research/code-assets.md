# Dynamic-Glyph 物资识别 + 统计：可复用代码资产盘点

只读克隆于 `_ref/Dynamic-Glyph`；行数 `Measure-Object -Line` 实测（生产代码）。

## 1 模块清单与职责

| 模块（仓库相对路径） | 文件/行 | 职责 | `^import` 框架 |
|---|---|---|---|
| `Packages/GlyphRecognition/Sources/GlyphRecognition` | 57 / 7,531 | core 规则层：解析、投票、状态机、文本包、数据模型 | Foundation(9), Dispatch(1) — **无图像/UI 依赖** |
| `Packages/GlyphRecognition/Sources/GlyphRecognitionImages` | 13 / 1,833 | OCR/图像层：Vision 文本识别、裁剪、颜色读条 | Foundation, CoreGraphics(9), Vision(6), ImageIO, CoreText, os |
| `…/Sources/GlyphRecognize`、`…/GlyphReplay` | 1/79、2/873 | CLI 与录制回放（离线验证） | — |
| `…/Tests` | 53 / 10,887 | 测试（21 个物资 suite） | Testing |
| `Apps/DynamicGlyph/Sources/Results` | 25 / 6,739 | 历史存储、统计、CSV 导出、结果卡片 | SwiftUI(13), SwiftData, CoreData, CloudKit, Charts, WidgetKit, CryptoKit |
| `Apps/DynamicGlyph/Sources/Capture` | 16 / 3,946 | 抓屏会话、单一 OCR 调度、hack 阶段判定 | CoreMedia(7), CoreVideo, ScreenCaptureKit(2), ReplayKit, AVFAudio, CoreImage |
| `Apps/DynamicGlyph/Sources/Diagnostics` | 15 / 2,822 | 证据落盘、会话报告、功耗/基准 | CoreGraphics(4), ImageIO(4), AVFoundation, VideoToolbox, UniformTypeIdentifiers, os |
| `Apps/DynamicGlyph/Shared` | 16 / 2,013 | 统计口径共享（与 Widget 同源） | Foundation, GlyphRecognition |

结论：core 层零 Apple 图像/UI 依赖，可整包改写。

## 2 数据模型与存储

| 类型 | 位置 | 字段 |
|---|---|---|
| `GearDropEntry` | `GearDropFrameEvidence.swift`(87) | `column,row`、`item`(英文白名单名，未知 nil)、`levelState`(known/notApplicable/unreadable)、`level` 1–8、`quantity` 1–9999、`rarity`(common/rare/veryRare/unreadable)?、`multiplied`(Bool)?、`position=row*2+column`；`hasRarityMeter`/`intrinsicRarity`/`fixedRarity`(9 项) |
| `GearDropFrameEvidence` | 同上 | `sourceTime,stage,bounds{top,bottom},entries,unreadableRows,effects?,titleLanguage?` |
| `GearDropStage` | 同上 | absent/unknown/portal/bonus/excluded/unsupported |
| `GearDropSummary` | `GearDropSummary.swift`(68) | `groupID,startedAt,closedAt,closeReason,hackID?,association,panels[]`；Panel=`{stage,entries,partial,effects?}`；派生 `recognizedQuantity`/`unidentifiedQuantity`/`panelsReadInFull`/`bothPanelsRead` |
| `Association` | 同上 | unassociated/ordered/orderedWithoutBonus/bonusExpected/noWaitingHack/uncertainContinuity/repeatedBonus |
| `HackResultSummary` | `HackResultSummary.swift` | `captureSessionID,hackID,state`(awaiting/partial/complete/notObserved)、`isClosed,closeReason`、`hackingBonus/speedBonus`=`{percent,isFinal}`、`slots[]`=`{glyph?,outcome(accepted/rejected/unknown),check?,comparison,drawSeconds?}`、`inputSeconds,commands,origin`(captureMode=glyphAssistance/gearOnly) |
| `HackCommandSummary` | `HackCommandSummary.swift` | `presentation`/`gear` 两路 `Selection{status,lastObserved,samples,language}`，`mode`(unknown/portal/drone)；`HackCommand`=simple/complex/requestKey/noKey/keysOnly |
| `PortalLevelEstimate` | `PortalLevel.swift`(205) | `level?,lowest,highest,confidence`(low/medium/high)、`conflict,resonators?,unreadSlots?,badgeLevels?,glyphCount?` |

存储：SwiftData 三表 `SavedHackResult`/`SavedHackGear`/`SavedGearDrop`（key+date+版本号+JSON blob），可选 CloudKit 镜像；保留 1000 条 / 90 天；旧格式读不出计 `gearUnreadable`。
CSV（`GearExport.swift`，规范见 `Docs/GEAR_EXPORT_FORMAT.md`）：每件物品一行；`record_id`=h/d+SHA-256 前 128 位；空=未知非 0；列：read_status/read_reason/association/observed_panels_read_in_full/both_panels_read/panel/panel_partial/panel_effects/slot/item/level/level_state/rarity/rarity_source/quantity/multiplied/hack_state/hack_glyph_count/两个 bonus(+_final)/command_mode/speed_command/key_command(+status)/portal_level_low,high,confidence,conflict/capture_mode/game_language(+source)/portal_faction/player_faction/portal_alignment。

## 3 统计能力

`HackStatistics`(497) + `StatisticsRange`(384) + `Shared/StatisticsParts`(275)/`StatisticsFigures`(206)/`StatisticsPeriod`(34)。

| 指标/分组 | 口径 |
|---|---|
| 周期 today/week/all；任意区间 | 本地日；week=滚动 7 天；比较期=昨日/前 7 天；区间比较需 `StatisticsHistory` 判前段是否完整保留 |
| 平均/最佳 Hacking、Speed Bonus | 只计 `isFinal:true` 终值 |
| 接受率 | accepted / (outcome≠unknown)，给分母与未读量 |
| 每 glyph 输入秒 | 总输入秒 / 总 glyph 数（池化） |
| 传送门等级 | 仅该长度对应多等级时拆 `LevelPart`，等级来自物资读数 |
| hack 长度 | 按 slots 数；混合长度禁用 Bonus 环比 |
| 指令 | keys 用 gear 指令、speed 用 presentation 指令；drone/none/uncertain 分列；未读指令的历史排除 |
| keys vs 非 keys | 仅「两面板全读、无 unreadable、无 multiplied」进分母 |
| 稀有度/等级 | 有等级按等级；无等级看读条（固定稀有度优先于像素）；未读进 unreadable 桶 |
| 倍率 | `multipliedItems`，仅红字确认 |
| 每 hack 收益 | `items / (gearComplete+gearPartial)`，非 `drops` |
| 覆盖率 | gearComplete/Partial/NotRead/NotKept、resultsComplete/Partial/NotSeen |

口径坑：未读≠0，nil 一律排除，只有 measured zero 参与环比；`partial` 取各次读 `unreadableRows` 最小值；稀有度/等级未读不使 panel partial；multiplied 行不进 key 分母；前段不完整不出 `itemChange`；组→hack 仅 FIFO 关联。

## 4 可改写成规格的核心规则

| 规则 | 位置 | 要点 | 依赖 Vision |
|---|---|---|---|
| 物资面板候选 | `GearDropPanelDetector`(90) | 宽高比 2.1–2.25、宽≥280；淡紫边框 74/80、标题暗底 34/40、双高侧边；band=0.275–0.62 帧高 | 否（需复核比例） |
| 结果面板候选 | `ResultPanelDetector`(21) | 宽高比 2.1–2.25、两侧亮柱 16/20 | 否 |
| 两读确认 | `GearDropTracker.Policy` | ≥2 读且跨度≥0.1s；`maximumReadingGap`1.2s、`departureSpan`0.15s、`bonusReturnWindow`2.0s、`groupLimit`5.0s | 门限依赖置信度 |
| 泛化投票 | `GearDropEntry.generalizations/refines` | 一次读同时为弱版本（丢名字/等级/稀有度）投票；丢细节不算矛盾；两确认值互不精化→丢弃 | 否 |
| 名称匹配 | `GameText.item` | 归一化后精确匹配；`…` 或贴列边 5% 才按截断名；须唯一命中、≥3 字符、≥全名 50%；日语可丢末词但不可贴边；ITO EN 须带符号 | 否（换 OCR 需重验） |
| 行位/数量 | `GearDropTextParser`(152) | `row=round((y-top-0.067)/0.036)` 限 0–6；`x<0.5` 判左列；`x/X/×`+数字唯一；量 1–9999；`" AP"` 行丢弃 | 框坐标 |
| 稀有度读条 | `GearRarityReader`(60) | 7.4%×2.6% 裁剪；三中心 0.216/0.459/0.702；±4/±3 容差；每 15 点≥11 判色；须见暗间隔 | 是（裁剪几何） |
| 颜色判倍率 | `GearQuantityColorReader`(33) | 只读 `x2` 的 OCR 框；亮度≥90 计墨；饱和度<0.3 判白；色相±20° 判红；≥85% 才定论 | 是（用 OCR 框） |
| 部分覆盖 | `panelsReadInFull`/`bothPanelsRead` | 只声明「所见」覆盖；被浮窗遮挡即 partial | 否 |
| 语言 | `GameText`(361)、`GameLanguageMemory`(104)、`Docs/GAME_LANGUAGES.md` | 5 语种包；CJK 置信度粗档 0.3/0.5；中/日里的英文仍读 | 是（语言+置信度） |

替换 OCR 后须重新标定：①`Confidence.line/title/notice/header` 下限；②OCR 框坐标（颜色判倍率、行裁剪）；③行列几何与 5% 贴边阈值；④两读跨度与 1.2s 容忍（ML Kit 延迟不同）。

## 5 缺口与风险

| 项 | 说明 |
|---|---|
| 截图 fixture 未分发 | `Tests/…/Fixtures/Assets` 是 submodule（未克隆，空）；仅存 annotation JSON，无原始像素可回归 |
| 第三方 glyph 表 | `glyph_line.csv`/`glyph.csv` 无许可证、不分发（仅与画符有关） |
| 私有文档缺失 | `GEAR_DROP_RECOGNITION.md` 在私有 assets 仓库；只能由代码反推 |
| 准确率无通用结论 | 仅逐 fixture 验证；文档明言 synthetic 覆盖不能证明真实截图准确率；稀有度仅 `five-base` Turret（紫×2）实测 |
| i18n 覆盖 | en 已验证；zh-Hans/ja 部分；zh-Hant/ko 未验证；依赖 `GameText.swift`+`Localizable.xcstrings` |
| 许可证 | PolyForm Noncommercial 1.0.0：仅非商业用途、须附 Required Notice；名称/图标不授权（NOTICE.md），须换名换图标；游戏文本/商标不授权 |

## 6 关键文件 → Android/Kotlin 映射

档位：A=逻辑可照搬，B=需按平台重写，C=需重新标定参数。

| Swift（行） | Kotlin 职责 | 档 |
|---|---|---|
| `GearDropScreenReader.swift`(557) | `OcrGearPanelReader.kt` | B |
| `GearDropTextParser.swift`(152) | `GearPanelTextParser.kt` | A |
| `GearDropPanelDetector.swift`(90) | `GearPanelDetector.kt` | A |
| `GearDropTracker.swift`(338) | `GearDropVoter.kt` | A |
| `GearDropSummary/FrameEvidence`(68+87) | `GearDropModels.kt` | A |
| `GearDropObservationSession.swift`(156) | `GearDropQueue.kt` | A |
| `GearRarityReader.swift`(60) | `RarityBarReader.kt` | C |
| `GearQuantityColorReader.swift`(33) | `QuantityColorReader.kt` | C |
| `GameText.swift`(361) | `GameTextPacks.kt` | A |
| `GameLanguageMemory.swift`(104) | `GameLanguageMemory.kt` | A |
| `GameUILayout.swift`(76) | `UiGeometry.kt` | C |
| `AnalysisGate.swift`(322) | `FrameLumaGate.kt` | C |
| `ResultScreenReader.swift`(151) | `OcrResultReader.kt` | B |
| `ResultTextParser.swift`(45) | `ResultTextParser.kt` | A |
| `CommandNoticeReader.swift`(278) | `OcrNoticeReader.kt` | B |
| `PortalScreenReader.swift`(120)+`PortalLevel.swift`(205) | `OcrPortalReader.kt`+`PortalLevelRules.kt` | B/A |
| `HackResultStore.swift`(402) | `HistoryStore.kt`(Room) | B |
| `HackStatistics.swift`(497) | `HackStatistics.kt` | A |
| `StatisticsParts/Figures/Period`(515) | `StatsAggregator.kt` | A |
| `StatisticsRange.swift`(384) | `RangeFilter.kt` | A |
| `GearExport.swift`(481) | `GearCsvExporter.kt` | A |
| `GearReport.swift`(232) | `GearReportBuilder.kt` | B |
| `GameHeaderReader.swift`(514) | `OcrCoordinator.kt` | B |
| `CaptureEngine/ScreenCaptureBackend/ReplayKitBackend`(894+200+435) | `MediaProjectionEngine.kt` | B |
| `LiveGlyphOutput.swift`(1,218) | 画符反馈，可整体砍掉 | 不移植 |

## 7 工作量粗估

实测基准：规则层 gear 相关约 2,270 行；OCR 层 gear 相关约 726 行（全层 1,833）；存储+统计+导出约 1,895 行；物资/统计 UI 约 2,500 行；抓屏层 3,946 行（含 `LiveGlyphOutput` 1,218）；测试约 7,200 行（约 1.6×）。

| 范围 | Swift 行数基准 | Kotlin 估算（×1.2） | 人月 |
|---|---|---|---|
| A：仅物资识别+统计（离线图片输入，不含画符/抓屏） | ≈5,900 | ≈7,000 | 1.5–2.5 |
| B：A + 实时抓屏（MediaProjection 前台服务、帧环、OCR 调度、诊断） | ≈9,000–11,000 | ≈11,000–13,000 | 3.5–5.5 |

假设：1 名 Android 工程师；ML Kit 替代 Vision；Room 替代 SwiftData，无 iCloud；不做画符识别与预测（省 core 包约 60%）；不做 Widget/通知；多语种只保留 en+zh-Hans。要求 zh-Hant/ko 或实机准确率达标，各 +0.5–1 人月。
