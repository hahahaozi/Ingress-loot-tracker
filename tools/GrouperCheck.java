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
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * 归组器的离线校验器（M1-1 验收用）。
 *
 * <p>它只依赖 JDK：直接读一目录里的 {@code *.ocr.txt}，用 {@link PanelParser} 解析，
 * 再交给 {@link HackGrouper} 归组，最后打印记录，用来和 PC 端 {@code group-hacks.ps1}
 * 输出的 {@code hacks.json} 对账。</p>
 *
 * <p><b>为什么不用 items.json</b>：那一步是 PC 脚本产出的中间物，直接吃 ocr.txt 才能验证
 * 「解析 + 归组」整条链路，而不是只验证归组。</p>
 *
 * <pre>
 * javac -encoding UTF-8 -d build/tools \
 *   app/src/main/java/io/loottracker/ingress/PanelParser.java \
 *   app/src/main/java/io/loottracker/ingress/HackFrame.java \
 *   app/src/main/java/io/loottracker/ingress/HackRecord.java \
 *   app/src/main/java/io/loottracker/ingress/HackGrouper.java \
 *   tools/GrouperCheck.java
 * java -cp build/tools GrouperCheck captures/m0/ocr-eval/D4e 8 28 20
 * </pre>
 *
 * <p>末三个参数是可选的期望值：hack 数、原始掉落件数、画符奖励件数。
 * 三个都对上退出码为 0，否则为 1——可直接接进脚本。</p>
 */
public final class GrouperCheck {

    private static final DateTimeFormatter HM =
            DateTimeFormatter.ofPattern("HH:mm:ss");

    public static void main(String[] args) throws IOException {
        if (args.length < 1) {
            System.err.println("用法: GrouperCheck <ocr目录> [期望hack数] [期望原始掉落件数] [期望画符奖励件数]");
            System.exit(2);
            return;
        }
        Path dir = Paths.get(args[0]);
        if (!Files.isDirectory(dir)) {
            System.err.println("目录不存在: " + dir.toAbsolutePath());
            System.exit(2);
            return;
        }

        List<HackFrame> frames = new ArrayList<>();
        int total = 0;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "*.ocr.txt")) {
            for (Path p : ds) {
                total++;
                String text = new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
                HackFrame f = HackFrame.fromOcr(p.getFileName().toString(), text);
                if (f != null) {
                    frames.add(f);
                }
            }
        }

        List<HackRecord> hacks = HackGrouper.group(frames, HackGrouper.Options.DEFAULTS);

        int ok = 0;
        int fail = 0;
        int baseSum = 0;
        int bonusSum = 0;
        int dropCount = 0;

        System.out.println("目录: " + dir.toAbsolutePath());
        System.out.println("OCR 文件: " + total + "，可用帧: " + frames.size());
        System.out.println();

        for (HackRecord h : hacks) {
            String time = fmt(h.startedAtMs);
            if (h.kind == HackRecord.Kind.DROP) {
                dropCount++;
            } else if (h.failed) {
                fail++;
            } else {
                ok++;
            }
            baseSum += h.baseCount();
            bonusSum += h.bonusCount();

            System.out.println("  会话" + h.sessionIndex + " #" + h.orderInSession
                    + "  [" + time + "]  " + h.recordId().substring(0, 9) + "…  mode=" + h.mode
                    + "  " + h);
            if (!h.baseItems.isEmpty()) {
                System.out.println("      原始掉落 " + h.baseCount() + ": " + join(h.baseItems));
            }
            if (!h.bonusItems.isEmpty()) {
                System.out.println("      画符奖励 " + h.bonusCount() + ": " + join(h.bonusItems));
            }
        }

        System.out.println();
        System.out.println("记录 " + hacks.size() + " 条：成功 hack " + ok + "、失败 " + fail
                + "、无归属掉落 " + dropCount);
        System.out.println("物品：原始掉落 " + baseSum + " 件、画符奖励 " + bonusSum + " 件");

        boolean pass = true;
        if (args.length >= 2) {
            pass &= check("hack 数", hacks.size() - dropCount, parseInt(args[1]));
        }
        if (args.length >= 3) {
            pass &= check("原始掉落件数", baseSum, parseInt(args[2]));
        }
        if (args.length >= 4) {
            pass &= check("画符奖励件数", bonusSum, parseInt(args[3]));
        }
        System.out.println(pass ? "\n结果: PASS" : "\n结果: FAIL");
        System.exit(pass ? 0 : 1);
    }

    private static boolean check(String name, int actual, int expected) {
        boolean ok = actual == expected;
        System.out.println("  " + (ok ? "OK  " : "FAIL") + "  " + name + "：实测 " + actual
                + (ok ? "" : "，期望 " + expected));
        return ok;
    }

    private static int parseInt(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static String join(List<PanelParser.Item> items) {
        StringBuilder sb = new StringBuilder();
        for (PanelParser.Item it : items) {
            if (sb.length() > 0) {
                sb.append(" | ");
            }
            sb.append(it.level).append(it.count).append(' ').append(it.name);
        }
        return sb.toString();
    }

    private static String fmt(long ms) {
        return LocalDateTime.ofInstant(Instant.ofEpochMilli(ms), ZoneId.systemDefault()).format(HM);
    }
}
