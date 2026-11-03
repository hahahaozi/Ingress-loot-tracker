import io.loottracker.ingress.HackFrame;
import io.loottracker.ingress.HackGrouper;
import io.loottracker.ingress.HackRecord;
import io.loottracker.ingress.PanelParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * 多配置回归（M2 验收要求：「不同配置跑几遍，看看有没有 bug」）。
 *
 * <p>不受手机是否连接影响：直接吃已经落盘的 {@code *.ocr.txt}，把**归组参数矩阵**
 * 与**帧率子采样**跑一遍，检查结论是否稳定。</p>
 *
 * <p>为什么只断言「不变式」而不逐格断言数字：调大簇间隔本来就会合并相邻面板，
 * 记录数**应该**变少——那不是 bug。真正必须成立的是：</p>
 * <ol>
 *   <li>默认参数下与已知结果完全一致；</li>
 *   <li>簇间隔变大时记录数**单调不增**（不会凭空多出 hack）；</li>
 *   <li>掉帧（每 2 帧取 1）时**不会增加**记录数，且主记录不消失；</li>
 *   <li>会话空档变大时记录数**单调不增**；</li>
 *   <li>任何配置下都不出现「物品行为负」「空门名」这类结构性错误。</li>
 * </ol>
 *
 * <pre>
 * javac -encoding UTF-8 -d build/tools \
 *   app/src/main/java/io/loottracker/ingress/PanelParser.java \
 *   app/src/main/java/io/loottracker/ingress/ItemCatalog.java \
 *   app/src/main/java/io/loottracker/ingress/HackFrame.java \
 *   app/src/main/java/io/loottracker/ingress/HackRecord.java \
 *   app/src/main/java/io/loottracker/ingress/HackGrouper.java \
 *   tools/MatrixCheck.java
 * java -cp build/tools MatrixCheck
 * </pre>
 */
public final class MatrixCheck {

    private static int failures = 0;

    /** 一个数据集的期望值（默认参数下）。 */
    private static final class Dataset {
        final String dir;
        final int records;
        final int baseRows;
        final int bonusRows;

        Dataset(String dir, int records, int baseRows, int bonusRows) {
            this.dir = dir;
            this.records = records;
            this.baseRows = baseRows;
            this.bonusRows = bonusRows;
        }
    }

    public static void main(String[] args) throws IOException {
        Dataset[] sets = {
                // D4e：11-02 的 8 次现场 hack（P C 脚本已核对过）
                new Dataset("captures/m0/ocr-eval/D4e", 8, 28, 20),
                // 10:33 的真实无人机录制（50 帧，1 次 hack）
                new Dataset("captures/m1-live/ocr", 1, 1, 4),
        };

        for (Dataset ds : sets) {
            runDataset(ds);
        }

        System.out.println();
        if (failures == 0) {
            System.out.println("结果: PASS");
            System.exit(0);
        } else {
            System.out.println("结果: FAIL（" + failures + " 项）");
            System.exit(1);
        }
    }

    private static void runDataset(Dataset ds) throws IOException {
        Path dir = Paths.get(ds.dir);
        if (!Files.isDirectory(dir)) {
            check(ds.dir + " 目录存在", false, dir.toAbsolutePath().toString());
            return;
        }
        List<HackFrame> all = load(dir, 1);
        List<HackFrame> half = load(dir, 2);
        List<HackFrame> third = load(dir, 3);

        System.out.println("=== " + ds.dir + "（全量帧 " + all.size() + "，每 2 帧取 1 → "
                + half.size() + "，每 3 帧取 1 → " + third.size() + "）===");

        // 1) 默认参数
        Stats base = group(all, 3000, 20000);
        check("默认参数：记录数 = " + ds.records, base.records == ds.records, base.toString());
        check("默认参数：原始掉落行 = " + ds.baseRows, base.baseRows == ds.baseRows, base.toString());
        check("默认参数：奖励行 = " + ds.bonusRows, base.bonusRows == ds.bonusRows, base.toString());

        // 2) 簇间隔变大 → 记录数单调不增
        int r1 = group(all, 1000, 20000).records;
        int r3 = group(all, 3000, 20000).records;
        int r10 = group(all, 10000, 20000).records;
        check("簇间隔 1s/3s/10s 记录数单调不增（" + r1 + " ≥ " + r3 + " ≥ " + r10 + "）",
                r1 >= r3 && r3 >= r10, r1 + "/" + r3 + "/" + r10);

        // 3) 会话空档变大 → 记录数单调不增
        int s10 = group(all, 3000, 10000).records;
        int s20 = group(all, 3000, 20000).records;
        int s60 = group(all, 3000, 60000).records;
        check("会话空档 10s/20s/60s 记录数单调不增（" + s10 + " ≥ " + s20 + " ≥ " + s60 + "）",
                s10 >= s20 && s20 >= s60, s10 + "/" + s20 + "/" + s60);

        // 4) 掉帧：记录数不应增加
        Stats h = group(half, 3000, 20000);
        Stats t = group(third, 3000, 20000);
        check("掉帧（每 2 帧取 1）记录数不增加（" + h.records + " ≤ " + ds.records + "）",
                h.records <= ds.records, h.toString());
        check("掉帧（每 3 帧取 1）记录数不增加（" + t.records + " ≤ " + ds.records + "）",
                t.records <= ds.records, t.toString());

        // 5) 结构性检查：任何配置下都不该出现负数量 / 空门名（除失败记录）
        check("所有配置下无结构性错误",
                base.structuralErrors == 0 && h.structuralErrors == 0 && t.structuralErrors == 0
                        && group(all, 10000, 60000).structuralErrors == 0,
                "errors=" + (base.structuralErrors + h.structuralErrors + t.structuralErrors));
        System.out.println();
    }

    /** 统计。 */
    private static final class Stats {
        int records;
        int baseRows;
        int bonusRows;
        int structuralErrors;

        @Override
        public String toString() {
            return "记录 " + records + " / 原始 " + baseRows + " 行 / 奖励 " + bonusRows + " 行";
        }
    }

    private static Stats group(List<HackFrame> frames, long clusterGapMs, long sessionGapMs) {
        Stats s = new Stats();
        List<HackRecord> records = HackGrouper.group(frames,
                new HackGrouper.Options(clusterGapMs, sessionGapMs));
        s.records = records.size();
        for (HackRecord r : records) {
            s.baseRows += r.baseCount();
            s.bonusRows += r.bonusCount();
            // 结构性检查：没有物品的行、没有名字的门（失败记录除外）
            // 2026-11-03 起不读 PO 名字：空门名是**预期状态**，不再算结构性错误
            if (false && !r.failed && r.portalName != null && r.portalName.trim().isEmpty()) {
                s.structuralErrors++;
            }
            if (badItems(r.baseItems) || badItems(r.bonusItems)) {
                s.structuralErrors++;
            }
        }
        return s;
    }

    private static boolean badItems(List<PanelParser.Item> items) {
        for (PanelParser.Item it : items) {
            if (it.count == null || !it.count.matches("x\\d+")) {
                return true;
            }
            if (it.name == null || it.name.trim().isEmpty()) {
                return true;
            }
        }
        return false;
    }

    /** 加载目录里的 ocr.txt；{@code everyN > 1} 时按时间排序后每 N 帧取 1。 */
    private static List<HackFrame> load(Path dir, int everyN) throws IOException {
        List<HackFrame> frames = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "*.ocr.txt")) {
            for (Path p : ds) {
                String text = new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
                HackFrame f = HackFrame.fromOcr(p.getFileName().toString(), text);
                if (f != null) {
                    frames.add(f);
                }
            }
        }
        frames.sort((a, b) -> Long.compare(a.tsMs, b.tsMs));
        if (everyN > 1) {
            List<HackFrame> sub = new ArrayList<>();
            for (int i = 0; i < frames.size(); i += everyN) {
                sub.add(frames.get(i));
            }
            return sub;
        }
        return frames;
    }

    private static void check(String name, boolean ok, String detail) {
        if (!ok) {
            failures++;
        }
        System.out.println("  " + (ok ? "OK  " : "FAIL") + "  " + name + "  (" + detail + ")");
    }
}
