import io.loottracker.ingress.HackFrame;
import io.loottracker.ingress.HackGrouper;
import io.loottracker.ingress.HackRecord;
import io.loottracker.ingress.PanelParser;

import java.util.ArrayList;
import java.util.List;

/**
 * 「连续多次 hack 关联」的离线验收（不需要真机连续打 10 次）。
 *
 * <p>为什么这样测：真机上一次打 10 个 hack 需要十几分钟且状态难控，
 * 但关联逻辑是纯函数（{@link HackGrouper#group}），完全可以按**已知真值**构造时序：
 * 每次 hack 的传送门名、原始掉落、奖励物品都是我们写进去的，组错了一眼就能看出来。</p>
 *
 * <p>覆盖：10 次连续 hack（同一会话，间隔 12 s）、每个面板 3 帧、奖励 2 帧；
 * 外加三种边界：无前置 BASE 的奖励、重复奖励帧、重复失败提示。</p>
 *
 * <pre>
 * javac -encoding UTF-8 -d build/tools \
 *   app/src/main/java/io/loottracker/ingress/GlyphGrid.java \
 *   app/src/main/java/io/loottracker/ingress/PanelParser.java \
 *   app/src/main/java/io/loottracker/ingress/ItemCatalog.java \
 *   app/src/main/java/io/loottracker/ingress/HackFrame.java \
 *   app/src/main/java/io/loottracker/ingress/HackRecord.java \
 *   app/src/main/java/io/loottracker/ingress/HackGrouper.java \
 *   tools/AssocCheck.java
 * java -cp build/tools AssocCheck
 * </pre>
 */
public final class AssocCheck {

    private static int failures = 0;
    private static final int HACKS = 10;
    /** 每次 hack 之间的间隔（毫秒）：小于会话间隔 20 s，保证落在同一会话里。 */
    private static final long HACK_GAP_MS = 12_000L;
    /** 起始时刻（2026-11-02 12:00:00 的近似毫秒值，只是给文件名用）。 */
    private static final long T0 = 1_761_000_000_000L;

    public static void main(String[] args) {
        tenHacksInOneSession();
        bonusWithoutBase();
        duplicateBonusFrames();
        duplicateFailedFrames();

        System.out.println();
        if (failures == 0) {
            System.out.println("结果: PASS");
            System.exit(0);
        } else {
            System.out.println("结果: FAIL（" + failures + " 项）");
            System.exit(1);
        }
    }

    /** 10 次连续 hack：每个传送门名/物品都要落到自己那一条记录上。 */
    private static void tenHacksInOneSession() {
        List<HackFrame> frames = new ArrayList<>();
        for (int i = 0; i < HACKS; i++) {
            long t = T0 + i * HACK_GAP_MS;
            String portal = "测试塔" + i;
            String base = "[roi1] " + portal + "\n[roi2] L4 x1 共振器\nL5 x2 XMP 能量炮\n[roi3] \n[roi4] 冷却中";
            String bonus = "[roi1] 奖励物品:\n[roi2] L6 x1 Power Cube\n[roi3] L7 x1 共振器\n[roi4] ";
            // 原始面板 3 帧（间隔 600 ms）
            for (int k = 0; k < 3; k++) {
                frames.add(HackFrame.fromOcr(name(t + k * 600L), base));
            }
            // 奖励面板 2 帧（原始面板出现后 2 s）
            for (int k = 0; k < 2; k++) {
                frames.add(HackFrame.fromOcr(name(t + 2000L + k * 600L), bonus));
            }
        }
        List<HackRecord> records = HackGrouper.group(frames, HackGrouper.Options.DEFAULTS);
        check("10 次 hack → 10 条记录", records.size() == HACKS, "实际 " + records.size());
        int ok = 0;
        for (int i = 0; i < records.size() && i < HACKS; i++) {
            HackRecord r = records.get(i);
            // 2026-11-03 起**不读 PO 名字**（门名一律留空），这里只校验"物品有没有串位"。
            boolean good = r.portalName != null && r.portalName.isEmpty()
                    && r.baseItems != null && r.baseItems.size() == 2
                    && r.bonusItems != null && r.bonusItems.size() == 2
                    && "ordered".equals(r.association)
                    && !r.failed;
            if (good) {
                ok++;
            } else {
                System.out.println("        第 " + (i + 1) + " 条不对：portal=" + r.portalName
                        + " base=" + r.baseItems + " bonus=" + r.bonusItems
                        + " association=" + r.association);
            }
        }
        check("每条记录的传送门与物品都正确（无串位）", ok == Math.min(records.size(), HACKS), ok + "/" + HACKS);
        int baseQty = 0;
        int bonusQty = 0;
        for (HackRecord r : records) {
            baseQty += r.baseQuantity();
            bonusQty += r.bonusQuantity();
        }
        check("原始掉落总量正确", baseQty == HACKS * 3, baseQty + "（期望 " + (HACKS * 3) + "）");
        check("奖励物品总量正确", bonusQty == HACKS * 2, bonusQty + "（期望 " + (HACKS * 2) + "）");
    }

    /** 录制从中间开始：只有奖励面板 → 一条「无归属掉落」。 */
    private static void bonusWithoutBase() {
        List<HackFrame> frames = new ArrayList<>();
        String bonus = "[roi1] 奖励物品:\n[roi2] L6 x1 Power Cube\n[roi3] \n[roi4] ";
        frames.add(HackFrame.fromOcr(name(T0), bonus));
        frames.add(HackFrame.fromOcr(name(T0 + 600L), bonus));
        List<HackRecord> records = HackGrouper.group(frames, HackGrouper.Options.DEFAULTS);
        check("无前置 BASE 的奖励 → 1 条无归属掉落",
                records.size() == 1 && records.get(0).kind == HackRecord.Kind.DROP,
                "记录 " + records.size());
    }

    /** 同一奖励面板多帧（中间隔 1 s，且没有 BASE）→ 仍只有一条。 */
    private static void duplicateBonusFrames() {
        List<HackFrame> frames = new ArrayList<>();
        String bonus = "[roi1] 奖励物品:\n[roi2] L7 x1 XMP 能量炮\n[roi3] L8 x1 共振器\n[roi4] ";
        frames.add(HackFrame.fromOcr(name(T0), bonus));
        frames.add(HackFrame.fromOcr(name(T0 + 1000L), bonus));
        List<HackRecord> records = HackGrouper.group(frames, HackGrouper.Options.DEFAULTS);
        check("同一奖励面板两帧 → 1 条", records.size() == 1, "记录 " + records.size());
    }

    /** 同一失败提示两帧 → 合并成一条失败记录。 */
    private static void duplicateFailedFrames() {
        List<HackFrame> frames = new ArrayList<>();
        String fail = "[roi1] 能量塔过热故障\n无法继续入侵";
        frames.add(HackFrame.fromOcr(name(T0), fail));
        frames.add(HackFrame.fromOcr(name(T0 + 1000L), fail));
        List<HackRecord> records = HackGrouper.group(frames, HackGrouper.Options.DEFAULTS);
        boolean ok = records.size() == 1 && records.get(0).failed
                && "能量塔过热故障".equals(records.get(0).failReason);
        check("同一失败提示两帧 → 1 条失败记录", ok, "记录 " + records.size());
    }

    /** 生成带时间戳的文件名（HackFrame 从名字里解析时间）。 */
    private static String name(long tsMs) {
        java.time.format.DateTimeFormatter f = java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS");
        java.time.ZoneId zone = java.time.ZoneId.systemDefault();
        String stamp = java.time.Instant.ofEpochMilli(tsMs).atZone(zone).format(f);
        return "frame_" + stamp + ".roi.ocr.txt";
    }

    private static void check(String name, boolean ok, String detail) {
        if (!ok) {
            failures++;
        }
        System.out.println("  " + (ok ? "OK  " : "FAIL") + "  " + name + "  (" + detail + ")");
    }

    private AssocCheck() {
    }
}
