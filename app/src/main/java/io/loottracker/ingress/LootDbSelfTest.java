package io.loottracker.ingress;

import android.content.Context;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;

/**
 * 数据库层的运行期自检：**不需要游戏画面**，在真机上直接验证
 * 「建表 → 写入 → 读回 → 手工标记 → 聚合 → 清理」整条路径。
 *
 * <p>为什么需要它：{@link LootDb} 依赖 {@code android.database}，JVM 侧编译校验不了行为。
 * 而归组的端到端验证需要真实帧（要开游戏录制），所以把数据库单独做一次自检，
 * 让「表结构/列名/外键级联/枚举读写」这类错误在**不开游戏**的时候就能暴露。</p>
 *
 * <p>自检用固定的 {@code session=9999} 与 {@code [自检]} 门名，结束后**删除全部自检记录**，
 * 不会污染真实数据。</p>
 */
public final class LootDbSelfTest {

    private static final String TAG = "M0_PROBE";
    private static final int SESSION = 9999;
    private static final long START = 946_684_800_000L;

    private LootDbSelfTest() {
    }

    /** 执行自检，返回 JSON 报告（可直接写成文件 pull 回来）。 */
    public static String run(Context context) {
        List<String[]> checks = new ArrayList<>();
        StringBuilder extra = new StringBuilder();

        LootDb db = LootDb.get(context);
        int before = db.recordCount();

        List<HackRecord> records = buildSamples();
        java.util.List<String> totals = new ArrayList<>();
        LootDb.SaveResult first = db.saveSession(records);
        checks.add(check("首次写入 3 条", first.inserted == 3, "inserted=" + first.inserted));

        LootDb.SaveResult again = db.saveSession(records);
        checks.add(check("重复写入幂等（应为 0 新增 0 更新）",
                again.inserted == 0 && again.updated == 0,
                "inserted=" + again.inserted + " updated=" + again.updated));

        List<HackRecord> back = db.queryRecent(200);
        HackRecord a = find(back, records.get(0).recordId());
        HackRecord b = find(back, records.get(1).recordId());
        HackRecord c = find(back, records.get(2).recordId());
        checks.add(check("三条记录都能读回", a != null && b != null && c != null,
                "a=" + (a != null) + " b=" + (b != null) + " c=" + (c != null)));

        if (a != null) {
            checks.add(check("原始掉落 2 件 / 画符奖励 2 件（ADR-011 分桶）",
                    a.baseCount() == 2 && a.bonusCount() == 2,
                    "base=" + a.baseCount() + " bonus=" + a.bonusCount()));
            checks.add(check("门名与时间往返一致",
                    "[自检] 健身器材一组".equals(a.portalName) && a.startedAtMs == START,
                    "portal=" + a.portalName + " ts=" + a.startedAtMs));
        }
        if (b != null) {
            checks.add(check("失败 hack 的 failed / 原因持久化",
                    b.failed && b.failReason != null && b.failReason.contains("过热"),
                    "failed=" + b.failed + " reason=" + b.failReason));
        }
        if (c != null) {
            checks.add(check("无归属掉落的 kind=drop",
                    c.kind == HackRecord.Kind.DROP, "kind=" + c.kind));
        }

        // 手工标记（ADR-018）：DRONE_MANUAL 必须原样留存，同时生效模式是 DRONE
        boolean tagged = a != null && db.setCommandMode(a.recordId(), "DRONE_MANUAL");
        HackRecord a2 = a == null ? null : find(db.queryRecent(200), a.recordId());
        checks.add(check("手工标记 DRONE_MANUAL 可写可读",
                tagged && a2 != null
                        && "DRONE_MANUAL".equals(a2.commandModeOverride)
                        && a2.mode == PanelParser.HackMode.DRONE,
                a2 == null ? "读回失败" : "command_mode=" + a2.commandModeOverride
                        + " mode=" + a2.mode));

        // 内容变了（规则改进后重跑）时要「替换」而不是静默丢弃，且不能覆盖手工标记（ADR-018）
        if (a2 != null) {
            HackRecord a3 = find(db.queryRecent(200), a2.recordId());
            if (a3 != null) {
                a3.baseItems.add(item("L1", "x1", "破甲弹"));
                LootDb.SaveResult upd = db.saveSession(java.util.Collections.singletonList(a3));
                HackRecord a4 = find(db.queryRecent(200), a3.recordId());
                checks.add(check("内容变化时替换并保留手工标记",
                        upd.updated == 1 && a4 != null && a4.baseCount() == 3
                                && "DRONE_MANUAL".equals(a4.commandModeOverride),
                        "updated=" + upd.updated + " base=" + (a4 == null ? "-" : a4.baseCount())
                                + " mode=" + (a4 == null ? "-" : a4.commandModeOverride)));
            }
        }

        // 规范名映射（ADR-016）：中文 → 英文词表
        int resonatorQty = 0;
        int xmpQty = 0;
        for (LootDb.ItemTotal t : db.itemTotals()) {
            totals.add(t.toString());
            if ("Resonator".equals(t.item)) {
                resonatorQty += t.quantity;
            }
            if ("XMP Burster".equals(t.item)) {
                xmpQty += t.quantity;
            }
        }
        checks.add(check("中文名映射到规范英文名（共振器→Resonator，共 4 个）",
                resonatorQty >= 4, "Resonator 数量=" + resonatorQty));
        checks.add(check("XMP 能量炮 → XMP Burster", xmpQty >= 1, "XMP Burster 数量=" + xmpQty));

        // 清理：删掉自检记录，计数回到自检前
        int cleaned = 0;
        for (HackRecord r : records) {
            if (db.deleteRecord(r.recordId())) {
                cleaned++;
            }
        }
        int after = db.recordCount();
        checks.add(check("自检记录已清理，记录数回到自检前",
                cleaned == 3 && after == before,
                "cleaned=" + cleaned + " before=" + before + " after=" + after));

        // 物品是否随记录级联删除
        int leftover = 0;
        for (LootDb.ItemTotal t : db.itemTotals()) {
            if (t.item.startsWith("[自检]")) {
                leftover++;
            }
        }
        checks.add(check("外键级联删除生效（无残留自检物品）", leftover == 0, "残留=" + leftover));

        boolean pass = true;
        for (String[] chk : checks) {
            if (!"true".equals(chk[1])) {
                pass = false;
            }
        }

        StringBuilder sb = new StringBuilder(512);
        sb.append("{\n  \"pass\": ").append(pass).append(",\n  \"checks\": [\n");
        for (int i = 0; i < checks.size(); i++) {
            String[] chk = checks.get(i);
            sb.append("    {\"name\": ").append(q(chk[0]))
                    .append(", \"ok\": ").append(chk[1])
                    .append(", \"detail\": ").append(q(chk[2])).append('}')
                    .append(i == checks.size() - 1 ? "\n" : ",\n");
        }
        sb.append("  ],\n  \"itemTotals\": [");
        for (int i = 0; i < totals.size(); i++) {
            sb.append(i == 0 ? "\n" : ",\n").append("    ").append(q(totals.get(i)));
        }
        sb.append("\n  ]\n}\n");

        String report = sb.toString();
        Log.i(TAG, "db selftest pass=" + pass + "\n" + report);
        return report;
    }

    private static List<HackRecord> buildSamples() {
        List<HackRecord> list = new ArrayList<>();

        // 1) 普通 hack：BASE 2 件 + BONUS 2 件
        HackRecord a = new HackRecord();
        a.kind = HackRecord.Kind.HACK;
        a.portalName = "[自检] 健身器材一组";
        a.startedAtMs = START;
        a.closedAtMs = START + 5_000;
        a.sessionIndex = SESSION;
        a.orderInSession = 1;
        a.association = "ordered";
        a.baseItems.add(item("L4", "x2", "共振器"));
        a.baseItems.add(item("", "x1", "Portal Key"));
        a.bonusItems.add(item("L6", "x1", "XMP 能量炮"));
        a.bonusItems.add(item("L3", "x2", "共振器"));
        list.add(a);

        // 2) 失败 hack
        HackRecord b = new HackRecord();
        b.kind = HackRecord.Kind.HACK;
        b.portalName = "(hack 失败)";
        b.startedAtMs = START + 60_000;
        b.sessionIndex = SESSION;
        b.orderInSession = 2;
        b.failed = true;
        b.failReason = "能量塔过热。尚需3秒冷却。";
        b.readStatus = "notRead";
        b.association = "unassociated";
        list.add(b);

        // 3) 无归属掉落（录制从中间开始）
        HackRecord c = new HackRecord();
        c.kind = HackRecord.Kind.DROP;
        c.portalName = "(录制从中间开始，未捕获原始面板)";
        c.startedAtMs = START + 120_000;
        c.sessionIndex = SESSION;
        c.orderInSession = 3;
        c.association = "noWaitingHack";
        c.bonusItems.add(item("L1", "x1", "破甲弹"));
        list.add(c);

        return list;
    }

    private static PanelParser.Item item(String level, String count, String name) {
        return new PanelParser.Item(level, count, name, name, false);
    }

    private static HackRecord find(List<HackRecord> list, String id) {
        for (HackRecord r : list) {
            if (id.equals(r.recordId())) {
                return r;
            }
        }
        return null;
    }

    private static String[] check(String name, boolean ok, String detail) {
        return new String[]{name, String.valueOf(ok), detail == null ? "" : detail};
    }

    private static String q(String s) {
        return "\"" + (s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"")) + "\"";
    }
}
