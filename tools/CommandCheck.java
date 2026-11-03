import io.loottracker.ingress.CommandLog;
import io.loottracker.ingress.CommandVocab;

import java.io.File;
import java.util.Arrays;

/**
 * M3-3 命令频道的离线校验：4 个指令词的笔迹归类 + 时间线文件读写。
 *
 * <p>词表来自所有者 2026-11-03 给出的「画符助手点位」：</p>
 * <pre>
 *   more    = 6→5→7     requestKey（提高出 key）
 *   less    = 3→5→4     noKey（肯定没有 key）
 *   simple  = 6→7       speed = simple（glyph 变慢）
 *   complex = 4→3→5→6   speed = complex（glyph 变快）
 * </pre>
 */
public final class CommandCheck {

    private static int bad = 0;

    public static void main(String[] args) {
        // 1) 四条标准笔迹
        check("more 657 → MORE",
                CommandVocab.classifyEdges(Arrays.asList("5-6", "5-7")), CommandVocab.Kind.MORE);
        check("less 354 → LESS",
                CommandVocab.classifyEdges(Arrays.asList("3-5", "4-5")), CommandVocab.Kind.LESS);
        check("simple 67 → SIMPLE",
                CommandVocab.classifyEdges(Arrays.asList("6-7")), CommandVocab.Kind.SIMPLE);
        check("complex 4356 → COMPLEX",
                CommandVocab.classifyEdges(Arrays.asList("3-4", "3-5", "5-6")), CommandVocab.Kind.COMPLEX);

        // 2) 反向绘制也必须认（玩家可能反着画）
        check("less 反着画（4-5,3-5）仍是 LESS",
                CommandVocab.classifyEdges(Arrays.asList("4-5", "3-5")), CommandVocab.Kind.LESS);

        // 3) 子集不能误判：less 的节点 {3,4,5} 是 complex 的子集，
        //    但少了 3-4 和 5-6 两条边 → 必须判 less，不能判 complex
        check("只有 less 的三点不能判成 complex",
                CommandVocab.classifyEdges(Arrays.asList("3-5", "4-5")), CommandVocab.Kind.LESS);

        // 4) 噪声/残笔不认
        check("只有一条无关边 → UNKNOWN",
                CommandVocab.classifyEdges(Arrays.asList("1-2")), CommandVocab.Kind.UNKNOWN);
        check("空笔迹 → UNKNOWN",
                CommandVocab.classifyEdges(Arrays.<String>asList()), CommandVocab.Kind.UNKNOWN);

        // 5) 列映射
        check("more → key_command=requestKey",
                CommandVocab.keyCommand(CommandVocab.Kind.MORE), "requestKey");
        check("less → key_command=noKey",
                CommandVocab.keyCommand(CommandVocab.Kind.LESS), "noKey");
        check("simple → speed_command=simple",
                CommandVocab.speedCommand(CommandVocab.Kind.SIMPLE), "simple");
        check("complex → speed_command=complex",
                CommandVocab.speedCommand(CommandVocab.Kind.COMPLEX), "complex");
        check("钥匙命令不填速度列",
                CommandVocab.speedCommand(CommandVocab.Kind.LESS), "");
        check("速度命令不填钥匙列",
                CommandVocab.keyCommand(CommandVocab.Kind.SIMPLE), "");

        // 6) 节点字符串（日志里能直接看到点位）
        check("more 的点位串 = 657",
                CommandVocab.nodesOf(CommandVocab.Kind.MORE), "657");
        check("complex 的点位串 = 4356",
                CommandVocab.nodesOf(CommandVocab.Kind.COMPLEX), "4356");

        // 7) 时间线文件往返 + 就近匹配
        try {
            File f = File.createTempFile("commands", ".json");
            f.delete();
            CommandLog.Entry a = new CommandLog.Entry();
            a.tsMs = 1_000_000L;
            a.kind = CommandVocab.Kind.LESS;
            a.status = "confirmed";
            CommandLog.append(f, a);
            CommandLog.Entry b = new CommandLog.Entry();
            b.tsMs = 1_500_000L;
            b.kind = CommandVocab.Kind.SIMPLE;
            b.status = "confirmed";
            CommandLog.append(f, b);

            CommandLog log = CommandLog.load(f);
            check("时间线读写 2 条", log.entries.size(), 2);
            CommandLog.Entry near = log.nearest(1_520_000L, 60_000L);
            check("就近匹配取到 simple", near == null ? null : near.kind.name(), "SIMPLE");
            check("窗口外返回 null", log.nearest(9_000_000L, 60_000L) == null, true);
            f.delete();
        } catch (Exception e) {
            System.out.println("  FAIL 时间线文件测试异常：" + e);
            bad++;
        }

        System.out.println(bad == 0 ? "CommandCheck: PASS" : "CommandCheck: FAIL " + bad);
        System.exit(bad == 0 ? 0 : 1);
    }

    private static void check(String name, Object actual, Object want) {
        boolean ok = (actual == null) ? want == null : actual.equals(want);
        if (ok) {
            System.out.println("  ok   " + name);
        } else {
            System.out.println("  FAIL " + name + "（期望 " + want + "，实际 " + actual + "）");
            bad++;
        }
    }
}
