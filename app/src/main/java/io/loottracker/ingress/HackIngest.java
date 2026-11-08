package io.loottracker.ingress;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * 把一次批量 OCR 的产物（{@code *.ocr.txt}）归组并落库——M1-2 的链路层。
 *
 * <p>为什么吃 {@code .ocr.txt} 而不是再解析 PNG：OCR 已经跑完并把原文落在磁盘上，
 * 归组只需要文本。这样归组可以**反复重跑**（改规则后不用重新识别 388 张图），
 * 也让离线校验器（{@code tools/GrouperCheck.java}）与 App 走**完全相同**的代码路径。</p>
 */
public final class HackIngest {

    private HackIngest() {
    }

    /** 一次归组落库的统计。 */
    public static final class Summary {
        /** 扫到的 OCR 文件数。 */
        public int ocrFiles;
        /** 可用帧（有物品或是失败提示）数。 */
        public int usableFrames;
        /** 归组出的记录条数。 */
        public int records;
        /** 其中成功 hack。 */
        public int hacks;
        /** 其中失败的 hack。 */
        public int failed;
        /** 其中无归属掉落（录制从中间开始）。 */
        public int drops;
        /** 原始掉落件数。 */
        public int baseItems;
        /** 画符奖励件数。 */
        public int bonusItems;
        /** 实际新增到数据库的条数（重复归组时为 0）。 */
        public int inserted;
        /** 内容变化而被替换的条数（规则改进后重跑时会出现）。 */
        public int updated;
        /** M4：挂上像素读数（稀有度 / 红字倍率 / slot）的物品行数。 */
        public int factsApplied;
        /** M4：找到读数文件的帧数。 */
        public int factsFiles;

        /** 一行摘要，写日志用。 */
        public String brief() {
            return "OCR " + ocrFiles + " 文件 / 可用帧 " + usableFrames
                    + " → 记录 " + records + "（成功 " + hacks + "、失败 " + failed
                    + "、无归属 " + drops + "），原始掉落 " + baseItems
                    + " 件、画符奖励 " + bonusItems + " 件，入库 " + inserted + " 条（更新 " + updated + " 条）"
                    + "，像素读数 " + factsApplied + " 行/" + factsFiles + " 个文件";
        }

        /** 结构化输出，方便 adb pull 回来对账。 */
        public String toJson() {
            return "{\n"
                    + "  \"ocrFiles\": " + ocrFiles + ",\n"
                    + "  \"usableFrames\": " + usableFrames + ",\n"
                    + "  \"records\": " + records + ",\n"
                    + "  \"hacks\": " + hacks + ",\n"
                    + "  \"failed\": " + failed + ",\n"
                    + "  \"drops\": " + drops + ",\n"
                    + "  \"baseItems\": " + baseItems + ",\n"
                    + "  \"bonusItems\": " + bonusItems + ",\n"
                    + "  \"inserted\": " + inserted + ",\n"
                    + "  \"updated\": " + updated + ",\n"
                    + "  \"factsApplied\": " + factsApplied + ",\n"
                    + "  \"factsFiles\": " + factsFiles + "\n"
                    + "}\n";
        }
    }

    /**
     * 归组并落库（使用 M1 的默认参数）。
     *
     * @deprecated 请用带 {@link HackGrouper.Options} 的重载，参数来自用户设置（M2-B）。
     */
    @Deprecated
    public static Summary ingest(File ocrDir, LootDb db) throws IOException {
        return ingest(ocrDir, db, HackGrouper.Options.DEFAULTS, 4, 0L);
    }

    /**
     * 只归组「本次会话」的帧。
     *
     * @param sinceMs 只处理时间戳 ≥ 它的帧；{@code <= 0} 表示不限（历史数据重跑用）。
     */
    public static Summary ingest(File ocrDir, LootDb db,
                                 HackGrouper.Options options, int hudMaxItems,
                                 long sinceMs) throws IOException {
        Summary s = new Summary();
        if (ocrDir == null || !ocrDir.isDirectory()) {
            return s;
        }
        File[] files = ocrDir.listFiles((d, name) -> name.endsWith(".ocr.txt"));
        if (files == null) {
            return s;
        }

        List<HackFrame> frames = new ArrayList<>();
        // M4：像素读数（稀有度条 / 数量红字 / slot）落在与 .ocr.txt 配套的 .facts.txt 里。
        // 同一个 episode 的 base/bonus 两份文本共享一个 facts 文件，所以按文件名缓存，
        // 避免同一份文件读两遍。
        java.util.Map<String, java.util.Map<String, PanelFacts.Row>> factsCache =
                new java.util.HashMap<>();
        // 同一个 episode 的 base/bonus 共享一个 facts 文件，计数时按文件名去重
        java.util.Set<String> countedFacts = new java.util.HashSet<>();
        // 结果页在真机只停 1~2 秒，实时探测容易踩空；但**帧已经录下来了**，
        // 而且这些帧的 ROI 文本就在这儿，顺手捡一遍即可（不需要额外 OCR）。
        // 见 ADR-038：这是"结果页太短"的兜底，不依赖探测时机。
        List<HackContext.ResultPage> frameResults = new ArrayList<>();
        for (File f : files) {
            s.ocrFiles++;
            String text = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            long frameTs = HackFrame.parseTs(f.getName());
            if (sinceMs > 0 && frameTs > 0 && frameTs < sinceMs) {
                continue;
            }
            if (frameTs > 0 && ResultPageReader.isResultPage(text)) {
                int[] b = ResultPageReader.parseBonuses(text);
                if (b[0] >= 0 || b[1] >= 0) {
                    HackContext.ResultPage rp = new HackContext.ResultPage();
                    rp.tsMs = frameTs;
                    rp.state = "success";
                    rp.glyphCount = -1;
                    rp.hackingBonus = b[0];
                    rp.speedBonus = b[1];
                    frameResults.add(rp);
                }
            }
            HackFrame frame = HackFrame.fromOcr(f.getName(), text);
            if (frame != null) {
                // 会话窗口：老帧不再参与归组（否则会重复入库，见 ADR-032）
                if (sinceMs > 0 && frame.tsMs > 0 && frame.tsMs < sinceMs) {
                    continue;
                }
                attachFacts(frame, ocrDir, factsCache, countedFacts, s);
                frames.add(frame);
            }
        }
        s.usableFrames = frames.size();

        List<HackRecord> records = HackGrouper.group(frames, options);
        // M3：把采集期间顺带读到的门等级 / 结果页成绩按时间就近挂到记录上（ADR-028：只读不猜）
        applyHackContext(records, ocrDir, frameResults);
        s.records = records.size();
        // 命令**一次 hack 用掉就失效**（所有者 2026-11-03）：按时间顺序推进游标，
        // 每条记录只能看到「上一次 hack 结束之后」画出来的命令。
        List<HackRecord> ordered = new ArrayList<>(records);
        ordered.sort(java.util.Comparator.comparingLong(x -> x.startedAtMs));
        long consumedThroughMs = 0L;
        // 结果页也是一次性的：连续两次 hack 间隔 <60 s 时，不能让同一条结果页挂两次
        java.util.Set<Long> usedResultTs = new java.util.HashSet<>();
        for (HackRecord r : ordered) {
            if (r.kind == HackRecord.Kind.DROP) {
                s.drops++;
            } else if (r.failed) {
                s.failed++;
            } else {
                s.hacks++;
            }
            s.baseItems += r.baseCount();
            s.bonusItems += r.bonusCount();
        }
        LootDb.SaveResult saved = db.saveSession(records);
        s.inserted = saved.inserted;
        s.updated = saved.updated;

        // HUD 只显示「本次掉落明细」（ADR-017）：取本次归组里最后一条成功 hack。
        HackRecord latest = null;
        for (HackRecord r : records) {
            if (!r.failed) {
                latest = r;
            }
        }
        if (latest == null && !records.isEmpty()) {
            latest = records.get(records.size() - 1);
        }
        ProbeState state = ProbeState.get();
        state.lastLootSummary = latest == null ? "" : latest.hudText(hudMaxItems);
        state.notifyChanged();

        return s;
    }

    /**
     * 把一帧的像素读数挂到它的物品行上（M4）。
     *
     * <p>读数只在**采集那一刻**可取（那时才拿得到 ARGB 像素与 OCR 包围盒），
     * 所以跟着文本一起落盘，入库时按「面板 + 等级 + 数量 + 名字」的同一身份认回来。</p>
     */
    private static void attachFacts(HackFrame frame, File ocrDir,
                                    java.util.Map<String, java.util.Map<String, PanelFacts.Row>> cache,
                                    java.util.Set<String> counted, Summary s) {
        // 文件名可能有 ±1 s 的邻居（奖励面板文本故意 +1 s 好排序），所以按候选顺序找
        java.util.Map<String, PanelFacts.Row> facts = null;
        String usedName = null;
        for (String candidate : PanelFacts.factsCandidates(frame.fileName)) {
            java.util.Map<String, PanelFacts.Row> hit = cache.get(candidate);
            if (hit == null) {
                hit = PanelFacts.load(new File(ocrDir, candidate));
                cache.put(candidate, hit);
            }
            if (!hit.isEmpty()) {
                facts = hit;
                usedName = candidate;
                break;
            }
        }
        if (facts == null || facts.isEmpty()) {
            return;
        }
        if (usedName != null && counted.add(usedName)) {
            s.factsFiles++;
        }
        String panel;
        if (frame.kind == HackFrame.Kind.BONUS) {
            panel = LootDb.PANEL_BONUS;
        } else if (frame.kind == HackFrame.Kind.BASE) {
            panel = LootDb.PANEL_PORTAL;
        } else {
            // 面板类型随帧变化（同一张卡片被 ROI 切成不同标题），两种桶都试
            panel = "";
        }
        s.factsApplied += PanelFacts.applyTo(frame.items, panel, facts);
    }

    /**
     * 把 {@link HackContext} 里的门等级与结果页成绩挂到对应记录上。
     *
     * <p>元数据文件在 probe 目录（{@code frames/ocr} 的上两级）；找不到就什么都不做。</p>
     */
    /**
    /**
     * 取结果页并标记为已用。
     *
     * <p>为什么不能"窗口内取最新"：结果页总是出现在**面板之前**（早 5~30 s），
     * 而窗口往后还留了 120 s 的余量——那会把**下一次** hack 的结果页抢过来。
     * 实测 13:22:57 那条抢了 13:24:19 的成绩、13:24:24 又抢了 13:23:44 的。
     * 所以取「离本次 hack 开始时刻最近」的那一条，且最多允许晚 5 s。</p>
     */
    private static HackContext.ResultPage pickUnusedResult(HackContext ctx, long startMs,
                                                          long closedMs, long lookBackMs,
                                                          java.util.Set<Long> used) {
        long from = startMs - Math.max(2_000L, lookBackMs);
        long to = startMs + 5_000L;
        HackContext.ResultPage best = null;
        for (HackContext.ResultPage rp : ctx.results) {
            if (used.contains(rp.tsMs) || rp.tsMs < from || rp.tsMs > to) {
                continue;
            }
            if (best == null
                    || Math.abs(rp.tsMs - startMs) < Math.abs(best.tsMs - startMs)) {
                best = rp;
            }
        }
        if (best != null) {
            used.add(best.tsMs);
        }
        return best;
    }

    private static void applyHackContext(List<HackRecord> records, File ocrDir,
                                         List<HackContext.ResultPage> frameResults) {
        File frames = ocrDir == null ? null : ocrDir.getParentFile();
        File probe = frames == null ? null : frames.getParentFile();
        File ctxFile = probe == null ? null : new File(probe, "hack-context.json");
        HackContext ctx = ctxFile != null && ctxFile.isFile()
                ? HackContext.load(ctxFile) : new HackContext();
        // 命令频道时间线（M3-3）：与 hack-context.json 同目录
        File cmdFile = probe == null ? null : new File(probe, "commands.json");
        CommandLog cmdLog = CommandLog.load(cmdFile);
        // 帧里捡到的结果页（实时探测没赶上时用这个兜底）；去重后并入上下文
        if (frameResults != null) {
            for (HackContext.ResultPage rp : frameResults) {
                boolean dup = false;
                for (HackContext.ResultPage ex : ctx.results) {
                    if (Math.abs(ex.tsMs - rp.tsMs) <= 2000L) {
                        dup = true;
                        break;
                    }
                }
                if (!dup) {
                    ctx.results.add(rp);
                }
            }
        }
        // 注意：不能因为"没有门等级/结果页"就整段跳过——命令频道（M3-3）也可能有值。
        // 命令**一次 hack 用掉就失效**（所有者 2026-11-03）：按时间顺序推进游标，
        // 每条记录只能看到「上一次 hack 结束之后」画出来的命令。
        List<HackRecord> ordered = new ArrayList<>(records);
        ordered.sort(java.util.Comparator.comparingLong(x -> x.startedAtMs));
        long consumedThroughMs = 0L;
        // 结果页也是一次性的：连续两次 hack 间隔 <60 s 时，不能让同一条结果页挂两次
        java.util.Set<Long> usedResultTs = new java.util.HashSet<>();
        for (HackRecord r : ordered) {
            // DROP（录制从中间开始、没抓到原始面板）同样要挂门等级/结果页：
            // 实测 13:34 那次只有「奖励物品」卡片，被归成 DROP，结果页 10%/0% 就白白丢掉了。
            if (r.failed) {
                continue;
            }
            // M3-3：命令频道。两类可以**并存**、同类**最后一条生效**（ADR-042）。
            CommandLog.Resolution cmd = cmdLog.resolveAfter(consumedThroughMs, r.startedAtMs, 60_000L);
            consumedThroughMs = Math.max(consumedThroughMs,
                    r.closedAtMs > 0 ? r.closedAtMs : r.startedAtMs);
            if (r.kind == HackRecord.Kind.DROP) {
                r.speedCommandStatus = "notApplicable";
                r.keyCommandStatus = "notApplicable";
            } else {
                if (cmd.key != null) {
                    r.keyCommand = CommandVocab.keyCommand(cmd.key.kind);
                    r.keyCommandStatus = r.keyCommand.isEmpty() ? "unresolved" : "confirmed";
                } else {
                    r.keyCommandStatus = cmd.sawUnresolved ? "unresolved" : "noCommandObserved";
                }
                if (cmd.speed != null) {
                    r.speedCommand = CommandVocab.speedCommand(cmd.speed.kind);
                    r.speedCommandStatus = r.speedCommand.isEmpty() ? "unresolved" : "confirmed";
                } else {
                    r.speedCommandStatus = cmd.sawUnresolved ? "unresolved" : "noCommandObserved";
                }
            }
            // 面板完整度 + 门等级冲突（ADR-046，按示范工程 GEAR_EXPORT_FORMAT 的语义）：
            //   read_status: read | notRead；notRead 时 read_reason 说明原因
            r.portalLevelConflict = ctx.portalLevelConflictFor(r.startedAtMs);
            boolean hasBase = r.baseCount() > 0;
            boolean hasBonus = r.bonusCount() > 0;
            if (r.failed) {
                r.readStatus = "notRead";
                r.readReason = "captureStopped";
            } else if (!hasBase && !hasBonus) {
                r.readStatus = "notRead";
                r.readReason = "waitTimeout";
            } else {
                r.readStatus = "read";
                r.readReason = "";
            }
            // 只读到一面 -> 部分读取
            if (r.readStatus.equals("read") && (hasBase != hasBonus)) {
                r.readReason = "frameGap";
            }

            // hack_glyph_count 以**提示屏**为准（ADR-045）：结果页那排符格爆光粘连数不准
            int slots = ctx.glyphSlotsFor(r.startedAtMs);
            if (slots > 0) {
                r.hackGlyphCount = slots;
            }
            int level = ctx.portalLevelFor(r.startedAtMs);
            if (level > 0) {
                r.portalLevelLow = level;
                r.portalLevelHigh = level;
                r.portalLevelConfidence = "1.0";
                r.portalLevelSource = "portalScreen";
            }
            // 结果页（画符成绩）：窗口放宽到 60 s —— 结果页总比面板早出现（实测早 7 s）
            HackContext.ResultPage rp = pickUnusedResult(ctx, r.startedAtMs, r.closedAtMs,
                    60_000L, usedResultTs);
            if (rp != null) {
                if (rp.state != null && !rp.state.isEmpty()) {
                    r.hackState = rp.state;
                }
                if (rp.glyphCount > 0) {
                    r.hackGlyphCount = rp.glyphCount;
                }
                if (rp.hackingBonus >= 0) {
                    r.hackingBonus = rp.hackingBonus;
                    r.hackingBonusFinal = rp.hackingBonus;
                }
                if (rp.speedBonus >= 0) {
                    r.speedBonus = rp.speedBonus;
                    r.speedBonusFinal = rp.speedBonus;
                }
            }
        }

        // 画符失败、又没弹掉落面板的 hack 也要留一条记录（所有者 2026-11-08 要求）。
        // 判据：窗口里有一条**没人认领**的结果页，且 speed=0%（画符失败的定义）。
        java.util.List<HackContext.ResultPage> orphans = new java.util.ArrayList<>();
        for (HackContext.ResultPage rp : ctx.results) {
            if (usedResultTs.contains(rp.tsMs)) {
                continue;
            }
            if (rp.speedBonus != 0) {
                continue;
            }
            orphans.add(rp);
        }
        for (HackContext.ResultPage rp : orphans) {
            HackRecord r = new HackRecord();
            r.kind = HackRecord.Kind.HACK;
            r.portalName = "";
            r.startedAtMs = rp.tsMs;
            r.closedAtMs = rp.tsMs;
            r.mode = PanelParser.HackMode.UNKNOWN;
            r.hackState = rp.state == null ? "" : rp.state;
            r.hackingBonus = rp.hackingBonus;
            r.hackingBonusFinal = rp.hackingBonus;
            r.speedBonus = rp.speedBonus;
            r.speedBonusFinal = rp.speedBonus;
            // 画符失败 -> 面板没弹出来，属于「等超时也没等到面板」
            r.readStatus = "notRead";
            r.readReason = "waitTimeout";
            r.association = "unassociated";
            int slots = ctx.glyphSlotsFor(rp.tsMs);
            if (slots > 0) {
                r.hackGlyphCount = slots;
            }
            int lv = ctx.portalLevelFor(rp.tsMs);
            if (lv > 0) {
                r.portalLevelLow = lv;
                r.portalLevelHigh = lv;
                r.portalLevelConfidence = "1.0";
            }
            CommandLog.Resolution c2 = cmdLog.resolveAfter(0L, rp.tsMs, 60_000L);
            if (c2.key != null) {
                r.keyCommand = CommandVocab.keyCommand(c2.key.kind);
                r.keyCommandStatus = r.keyCommand.isEmpty() ? "unresolved" : "confirmed";
            }
            if (c2.speed != null) {
                r.speedCommand = CommandVocab.speedCommand(c2.speed.kind);
                r.speedCommandStatus = r.speedCommand.isEmpty() ? "unresolved" : "confirmed";
            }
            records.add(r);
        }
    }
}
