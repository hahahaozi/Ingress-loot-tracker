import io.loottracker.ingress.AppInfo;
import io.loottracker.ingress.CsvExporter;
import io.loottracker.ingress.HackRecord;
import io.loottracker.ingress.ItemCatalog;
import io.loottracker.ingress.PanelParser;

import java.util.ArrayList;
import java.util.List;

/**
 * CSV 导出器的离线校验（M2-A）。
 *
 * <p>只依赖 JDK：构造几条记录 → 生成 CSV → 逐条核对规范要求。
 * 这样不用真机就能验证「列数 / CRLF / 无 BOM / 一物品一行 / 空白=未知 / 表格安全」。</p>
 *
 * <pre>
 * javac -encoding UTF-8 -d build/tools \
 *   app/src/main/java/io/loottracker/ingress/AppInfo.java \
 *   app/src/main/java/io/loottracker/ingress/PanelParser.java \
 *   app/src/main/java/io/loottracker/ingress/ItemCatalog.java \
 *   app/src/main/java/io/loottracker/ingress/HackRecord.java \
 *   app/src/main/java/io/loottracker/ingress/CsvExporter.java \
 *   tools/CsvCheck.java
 * java -cp build/tools CsvCheck
 * </pre>
 */
public final class CsvCheck {

    private static int failures = 0;

    public static void main(String[] args) {
        // 1) 一条普通 hack（1 个原始 + 2 个奖励）
        HackRecord a = new HackRecord();
        a.kind = HackRecord.Kind.HACK;
        a.portalName = "青蛙滑梯";
        a.startedAtMs = 1793586827416L;   // 2026-11-02 10:33:47 +08:00
        a.closedAtMs = a.startedAtMs + 2000;
        a.sessionIndex = 1;
        a.orderInSession = 1;
        a.utcOffsetMinutes = 480;
        a.mode = PanelParser.HackMode.DRONE;
        a.baseItems.add(item("L6", "x3", "共振器"));
        a.bonusItems.add(item("", "x1", "能量塔护盾"));
        a.bonusItems.add(item("L5", "x1", "XMP 能量炮"));

        // 2) 一条失败 hack（没有物品，也要占一行）
        HackRecord b = new HackRecord();
        b.kind = HackRecord.Kind.HACK;
        b.portalName = "(hack 失败)";
        b.startedAtMs = 1793586900000L;
        b.sessionIndex = 1;
        b.orderInSession = 2;
        b.utcOffsetMinutes = 480;
        b.failed = true;
        b.failReason = "能量塔过热。尚需3秒冷却。";
        b.readStatus = "notRead";
        b.association = "unassociated";

        // 3) 一条无归属掉落（DROP）
        HackRecord c = new HackRecord();
        c.kind = HackRecord.Kind.DROP;
        c.portalName = "(录制从中间开始，未捕获原始面板)";
        c.startedAtMs = 1793587000000L;
        c.sessionIndex = 1;
        c.orderInSession = 3;
        c.utcOffsetMinutes = 480;
        c.association = "noWaitingHack";
        c.bonusItems.add(item("L1", "x1", "破甲弹"));

        List<HackRecord> records = new ArrayList<>();
        records.add(a);
        records.add(b);
        records.add(c);

        // 4) M4：固定稀有度 + 红字倍率 + slot 都有的行
        HackRecord d = new HackRecord();
        d.kind = HackRecord.Kind.HACK;
        d.portalName = "青蛙滑梯";
        d.startedAtMs = 1793587100000L;
        d.sessionIndex = 1;
        d.orderInSession = 4;
        d.utcOffsetMinutes = 480;
        d.baseItems.add(itemM("", "x2", "埃癸斯盾", Boolean.TRUE, null, 3));
        records.add(d);

        String csv = CsvExporter.toCsv(records);

        // ---- 校验 ----
        check("表头是 52 列", CsvExporter.HEADER.length == 52, "len=" + CsvExporter.HEADER.length);
        check("无 BOM", csv.length() > 0 && csv.charAt(0) != '\uFEFF', "first=" + (int) csv.charAt(0));
        check("使用 CRLF 换行", csv.contains("\r\n") && !csv.replace("\r\n", "").contains("\n"),
                "lfOnly=" + csv.replace("\r\n", "").contains("\n"));

        String[] lines = csv.split("\r\n", -1);
        // 表头 + a(1 原始 + 2 奖励 = 3 行) + b(失败, 1 行) + c(掉落, 1 行) + d(1 行) = 7 行，
        // 末尾 \r\n 让 split 多出一个空串 → 8
        check("行数 = 表头 + 6 数据行", lines.length == 8 && lines[7].isEmpty(), "lines=" + lines.length);

        String header = lines[0];
        check("表头首列是 format_version", header.startsWith("format_version,"), header.substring(0, 30));
        check("表头含全部关键列",
                header.contains(",record_id,") && header.contains(",panel,")
                        && header.contains(",quantity,") && header.endsWith(",portal_alignment"),
                "len=" + header.length());

        for (int i = 1; i < 7; i++) {
            String line = lines[i];
            int cols = countFields(line);
            check("第 " + i + " 行字段数 = 52", cols == 52, "cols=" + cols);
        }

        // 第一条记录：base 行在前，bonus 行在后
        String r1 = lines[1];
        check("第 1 行 panel=portal", field(r1, "panel").equals("portal"), field(r1, "panel"));
        check("第 1 行 item=Resonator（已映射英文）",
                field(r1, "item").equals("Resonator"), field(r1, "item"));
        check("第 1 行 level=6", field(r1, "level").equals("6"), field(r1, "level"));
        check("第 1 行 quantity=3", field(r1, "quantity").equals("3"), field(r1, "quantity"));
        check("第 1 行 command_mode=DRONE", field(r1, "command_mode").equals("DRONE"),
                field(r1, "command_mode"));
        check("第 1 行 time_basis=hack_first_seen",
                field(r1, "time_basis").equals("hack_first_seen"), field(r1, "time_basis"));
        check("第 1 行本地日期 = 2026-11-02", field(r1, "local_date").equals("2026-11-02"),
                field(r1, "local_date"));
        check("第 1 行本地小时 = 10", field(r1, "local_hour").equals("10"), field(r1, "local_hour"));
        check("第 1 行 utc_offset_minutes = 480", field(r1, "utc_offset_minutes").equals("480"),
                field(r1, "utc_offset_minutes"));
        check("时间桶是整点且带 Z",
                field(r1, "time_bucket_start_utc").matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:00:00Z"),
                field(r1, "time_bucket_start_utc"));
        check("record_id 以 h 开头且 33 字符",
                field(r1, "record_id").startsWith("h") && field(r1, "record_id").length() == 33,
                field(r1, "record_id"));
        // slot 现在填了（M4：行×2+列；没有 bbox 时退化成面板内行序）
        check("slot 已填（0 起）",
                "0".equals(field(r1, "slot")) || "1".equals(field(r1, "slot")),
                "slot=" + field(r1, "slot"));
        // 带等级物品没有稀有度条：rarity / rarity_source 必须留空（空白=不适用，而不是 false）
        check("带等级物品 rarity 留空",
                field(r1, "rarity").isEmpty() && field(r1, "rarity_source").isEmpty(),
                "rarity=" + field(r1, "rarity") + " source=" + field(r1, "rarity_source"));
        // 没读像素时 multiplied 必须**留空**（不能写成 false）
        check("没读像素时 multiplied 留空", field(r1, "multiplied").isEmpty(),
                "multiplied=" + field(r1, "multiplied"));

        // 第二条记录（BONUS 面板的两件）
        check("第 2 行 panel=bonus", field(lines[2], "panel").equals("bonus"), field(lines[2], "panel"));
        check("第 2 行 level_state=notApplicable",
                field(lines[2], "level_state").equals("notApplicable"), field(lines[2], "level_state"));
        // Portal Shield 是「多种稀有度」物品：名字定不了，没读像素 → unreadable / read
        check("多稀有度物品未读 → rarity=unreadable / source=read",
                "unreadable".equals(field(lines[2], "rarity"))
                        && "read".equals(field(lines[2], "rarity_source")),
                "rarity=" + field(lines[2], "rarity") + " source=" + field(lines[2], "rarity_source"));
        check("第 3 行 item=XMP Burster",
                field(lines[3], "item").equals("XMP Burster"), field(lines[3], "item"));

        // 失败记录：一行，物品列留空，read_status=notRead
        String fail = lines[4];
        check("失败记录也占一行", countFields(fail) == 52, "cols=" + countFields(fail));
        check("失败记录 panel 留空", field(fail, "panel").isEmpty(), field(fail, "panel"));
        check("失败记录 read_status=notRead",
                field(fail, "read_status").equals("notRead"), field(fail, "read_status"));
        check("失败记录 association=unassociated",
                field(fail, "association").equals("unassociated"), field(fail, "association"));

        // 第三条记录：无归属掉落（DROP）
        String drop = lines[5];
        check("掉落记录 kind=drop / time_basis=drop_closed",
                field(drop, "kind").equals("drop")
                        && field(drop, "time_basis").equals("drop_closed"),
                field(drop, "kind") + " / " + field(drop, "time_basis"));
        check("掉落记录 association=noWaitingHack",
                field(drop, "association").equals("noWaitingHack"), field(drop, "association"));
        check("掉落记录 record_id 以 d 开头", field(drop, "record_id").startsWith("d"),
                field(drop, "record_id"));

        // 第四条记录：M4 的固定稀有度 + 红字倍率 + slot
        String m4 = lines[6];
        check("Aegis Shield 固定稀有度 = veryRare / fixed",
                "veryRare".equals(field(m4, "rarity")) && "fixed".equals(field(m4, "rarity_source")),
                "rarity=" + field(m4, "rarity") + " source=" + field(m4, "rarity_source"));
        check("红字倍率导出为 true", "true".equals(field(m4, "multiplied")),
                "multiplied=" + field(m4, "multiplied"));
        check("slot 用算出来的规范值（行×2+列 = 3）", "3".equals(field(m4, "slot")),
                "slot=" + field(m4, "slot"));
        check("Aegis Shield 的 level_state=notApplicable",
                field(m4, "level_state").equals("notApplicable"), field(m4, "level_state"));

        // 表格安全：以 = 开头的文本要加单引号
        String dangerous = CsvExporter.escape("=SUM(A1)");
        check("危险前缀被转义", CsvExporter.safeText("=SUM(A1)").startsWith("'="),
                CsvExporter.safeText("=SUM(A1)"));

        // 含逗号的文本要加引号
        HackRecord q = new HackRecord();
        q.kind = HackRecord.Kind.HACK;
        q.portalName = "a,b\"c";
        q.startedAtMs = 1793586827416L;
        q.sessionIndex = 1;
        q.orderInSession = 1;
        q.utcOffsetMinutes = 480;
        q.baseItems.add(item("L1", "x1", "共振器"));
        String qcsv = CsvExporter.toCsv(java.util.Collections.singletonList(q));
        check("含逗号/引号的门名不破坏列数",
                countFields(qcsv.split("\r\n")[1]) == 52, "cols=" + countFields(qcsv.split("\r\n")[1]));

        check("导出器版本来自 AppInfo",
                CsvExporter.toCsv(records).contains(AppInfo.VERSION), AppInfo.VERSION);

        System.out.println();
        if (failures == 0) {
            System.out.println("结果: PASS");
            System.exit(0);
        } else {
            System.out.println("结果: FAIL（" + failures + " 项）");
            System.exit(1);
        }
    }

    private static PanelParser.Item item(String level, String count, String name) {
        return PanelParser.Item.of(level, count, name);
    }

    /** M4：带像素读数的物品行（稀有度 / 红字倍率 / slot）。 */
    private static PanelParser.Item itemM(String level, String count, String name,
                                          Boolean multiplied, String readRarity, Integer slot) {
        PanelParser.Item it = PanelParser.Item.of(level, count, name);
        it.multiplied = multiplied;
        it.readRarity = readRarity;
        it.slot = slot;
        return it;
    }

    private static void check(String name, boolean ok, String detail) {
        if (!ok) {
            failures++;
        }
        System.out.println("  " + (ok ? "OK  " : "FAIL") + "  " + name + "  (" + detail + ")");
    }

    /** 简单 CSV 字段计数（处理引号内的逗号）。 */
    private static int countFields(String line) {
        int n = 1;
        boolean inQuote = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '"') {
                inQuote = !inQuote;
            } else if (c == ',' && !inQuote) {
                n++;
            }
        }
        return n;
    }

    /** 取某列的值（按表头名）。 */
    private static String field(String line, String name) {
        int idx = -1;
        for (int i = 0; i < CsvExporter.HEADER.length; i++) {
            if (CsvExporter.HEADER[i].equals(name)) {
                idx = i;
                break;
            }
        }
        if (idx < 0) {
            return "?";
        }
        List<String> cells = splitFields(line);
        return idx < cells.size() ? cells.get(idx) : "?";
    }

    private static List<String> splitFields(String line) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inQuote = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (inQuote) {
                if (c == '"') {
                    if (i + 1 < line.length() && line.charAt(i + 1) == '"') {
                        cur.append('"');
                        i++;
                    } else {
                        inQuote = false;
                    }
                } else {
                    cur.append(c);
                }
            } else if (c == '"') {
                inQuote = true;
            } else if (c == ',') {
                out.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        out.add(cur.toString());
        return out;
    }
}
