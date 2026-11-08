package io.loottracker.ingress;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 面板「逐行像素读数」的落盘格式（M4）：稀有度、红字倍率、slot。
 *
 * <h3>为什么必须落盘，而不是只放内存</h3>
 * 读色只能发生在**面板命中的那一帧**（那一刻才拿得到 ARGB 像素与 OCR 包围盒），
 * 但入库（{@link HackIngest}）是**事后从磁盘上的 .ocr.txt 重跑**的：
 * <ul>
 *   <li>广播 {@code ingest} 会把所有历史 txt 重新归组一遍；</li>
 *   <li>改规则后也要能重跑，不能要求重新采集。</li>
 * </ul>
 * 所以像素读数必须跟着文本一起落盘，否则重跑一次就全丢了。
 *
 * <h3>为什么是「tab 分隔的文本」而不是 JSON</h3>
 * ① 不依赖 {@code org.json}（离线工具 {@code tools/*Check.java} 只引 JDK，引不到 Android 的包）；
 * ② 一个物品一行，人眼直接可读，出问题时 {@code adb pull} 回来一眼就能看出是不是读错了；
 * ③ 物品名里不可能出现 tab 与换行（{@link PanelParser} 会把空白全删掉），所以不需要转义。
 *
 * <h3>文件名与 .ocr.txt 的对应</h3>
 * <pre>
 *   frame_20261108_132424_060_e3_base.roi.ocr.txt   ← 面板文本（base / bonus 各一个）
 *   frame_20261108_132424_060_e3.facts.txt          ← 同一 episode 的读数（base+bonus 合一个）
 * </pre>
 * 两份文本共享一个 facts 文件：读数是「这个 episode 里这些行读到了什么」，与 base/bonus 无关。
 *
 * <p>本类**只依赖 JDK**，可在 PC 上离线校验。</p>
 */
public final class PanelFacts {

    /** 文件头：格式变化时用来判断能不能读。 */
    private static final String HEADER = "# loot-tracker panel facts v1";

    /**
     * 面板取值。
     *
     * <p>刻意**不引用 {@link LootDb#PANEL_PORTAL}**：那个类依赖 {@code android.database}，
     * 一旦引用，本类就没法在 PC 上离线编译校验了。值必须与 {@code LootDb} 保持一致。</p>
     */
    public static final String PANEL_PORTAL = "portal";
    public static final String PANEL_BONUS = "bonus";

    /** 一行读数。 */
    public static final class Row {
        /** {@code portal} / {@code bonus}。 */
        public String panel;
        public String level;      // "L4" 或 ""
        public String count;      // "x1"
        public String name;       // 规范化后的物品名（与 PanelParser 输出一致）
        /** 红字倍率；{@code null} = 没读。 */
        public Boolean multiplied;
        /** 读出的稀有度；{@code null} = 没读出来。 */
        public String readRarity;
        /** 规范 slot（行×2+列）；{@code null} = 没算出来。 */
        public Integer slot;

        // ---- 以下只用于采集期合并，**不落盘** ----
        /** 锚点：数量文本框的中心（算 slot 用）。 */
        public float anchorX;
        public float anchorY;
        /** 两帧读数互相矛盾 → 该字段永久置空（不写错的）。 */
        public boolean multipliedConflict;
        public boolean rarityConflict;

        /** 身份键：{@code panel|level|count|name}。 */
        public String key() {
            return panel + "|" + safe(level) + "|" + safe(count) + "|" + safe(name);
        }

        @Override
        public String toString() {
            StringBuilder sb = new StringBuilder();
            sb.append(safe(level)).append(' ').append(safe(count)).append(' ').append(safe(name));
            if (multiplied != null) {
                sb.append(multiplied ? " [红字]" : " [白字]");
            }
            if (readRarity != null) {
                sb.append(" [").append(readRarity).append(']');
            }
            if (slot != null) {
                sb.append(" slot=").append(slot);
            }
            return sb.toString();
        }
    }

    private PanelFacts() {
    }

    /** episode 的 facts 文件名：{@code frame_20261108_132424_060_e3.facts.txt}。 */
    public static String fileName(long episodeTs, int episode) {
        java.text.SimpleDateFormat fmt =
                new java.text.SimpleDateFormat("yyyyMMdd_HHmmss_SSS", java.util.Locale.US);
        return "frame_" + fmt.format(new java.util.Date(episodeTs)) + "_e" + episode + ".facts.txt";
    }

    /**
     * 由面板文本文件名推出配套的 facts 文件名。
     *
     * <p>去掉 {@code .roi.ocr.txt}/{@code .ocr.txt}，再去掉 {@code _base}/{@code _bonus}。</p>
     */
    public static String factsNameOf(String ocrFileName) {
        if (ocrFileName == null) {
            return null;
        }
        String base = ocrFileName;
        if (base.endsWith(".roi.ocr.txt")) {
            base = base.substring(0, base.length() - ".roi.ocr.txt".length());
        } else if (base.endsWith(".ocr.txt")) {
            base = base.substring(0, base.length() - ".ocr.txt".length());
        } else {
            return null;
        }
        if (base.endsWith("_base")) {
            base = base.substring(0, base.length() - "_base".length());
        } else if (base.endsWith("_bonus")) {
            base = base.substring(0, base.length() - "_bonus".length());
        }
        return base + ".facts.txt";
    }

    /** 写文件（覆盖）。行里所有字段都为空时也要写头，方便确认「这一帧确实读过、只是没读出来」。 */
    public static void save(File file, long episodeTs, int episode, List<Row> rows) {
        if (file == null) {
            return;
        }
        StringBuilder sb = new StringBuilder(256);
        sb.append(HEADER).append('\n');
        sb.append("episode=").append(episodeTs).append('\n');
        sb.append("episodeIndex=").append(episode).append('\n');
        if (rows != null) {
            for (Row r : rows) {
                appendRow(sb, r);
            }
        }
        try {
            Files.write(file.toPath(), sb.toString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {
            // 读数写失败不该影响入库：最坏退化成「没读到」，导出留空
        }
    }

    /** 单行序列化：{@code panel \t level \t count \t name \t mul=1 \t R=rare \t S=3}。 */
    public static String lineOf(Row r) {
        StringBuilder sb = new StringBuilder(96);
        appendRow(sb, r);
        return sb.toString();
    }

    private static void appendRow(StringBuilder sb, Row r) {
        if (r == null || r.name == null || r.name.isEmpty()) {
            return;
        }
        sb.append(safe(r.panel)).append('\t')
                .append(safe(r.level)).append('\t')
                .append(safe(r.count)).append('\t')
                .append(safe(r.name));
        if (r.multiplied != null) {
            sb.append("\tmul=").append(r.multiplied ? '1' : '0');
        }
        if (r.readRarity != null && !r.readRarity.isEmpty()) {
            sb.append("\tR=").append(r.readRarity);
        }
        if (r.slot != null && r.slot >= 0) {
            sb.append("\tS=").append(r.slot);
        }
        sb.append('\n');
    }

    /** 读一个 facts 文件；不存在或格式不符时返回空表。 */
    public static Map<String, Row> load(File file) {
        if (file == null || !file.isFile()) {
            return new LinkedHashMap<>();
        }
        List<String> lines;
        try {
            lines = Files.readAllLines(file.toPath(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return new LinkedHashMap<>();
        }
        return index(parse(lines));
    }

    /** 把行列表按身份键索引（{@link #applyTo} 需要的就是这个）。 */
    public static Map<String, Row> index(List<Row> rows) {
        Map<String, Row> out = new LinkedHashMap<>();
        if (rows != null) {
            for (Row r : rows) {
                out.put(r.key(), r);
            }
        }
        return out;
    }

    /** 解析行列表（给离线校验直接用，不必落盘）。 */
    public static List<Row> parse(List<String> lines) {
        List<Row> out = new ArrayList<>();
        if (lines == null) {
            return out;
        }
        for (String raw : lines) {
            if (raw == null) {
                continue;
            }
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("episode")) {
                continue;
            }
            String[] f = line.split("\t", -1);
            if (f.length < 4) {
                continue;
            }
            Row r = new Row();
            r.panel = f[0].trim();
            r.level = f[1].trim();
            r.count = f[2].trim();
            r.name = f[3].trim();
            if (r.name.isEmpty()) {
                continue;
            }
            for (int i = 4; i < f.length; i++) {
                String kv = f[i].trim();
                if (kv.startsWith("mul=")) {
                    r.multiplied = "1".equals(kv.substring(4).trim());
                } else if (kv.startsWith("R=")) {
                    r.readRarity = kv.substring(2).trim();
                } else if (kv.startsWith("S=")) {
                    try {
                        r.slot = Integer.parseInt(kv.substring(2).trim());
                    } catch (NumberFormatException ignored) {
                        // 坏值当没算出来
                    }
                }
            }
            out.add(r);
        }
        return out;
    }

    /**
     * 把读数挂到已解析的物品行上。
     *
     * @param items 解析出的物品（原地修改 {@code multiplied}/{@code readRarity}/{@code slot}）
     * @param panel {@code portal} / {@code bonus}；为空时两种都试
     * @return 挂上的条数
     */
    public static int applyTo(List<PanelParser.Item> items, String panel, Map<String, Row> facts) {
        if (items == null || facts == null || facts.isEmpty()) {
            return 0;
        }
        int applied = 0;
        for (PanelParser.Item it : items) {
            String id = "|" + safe(it.level) + "|" + safe(it.count) + "|" + safe(it.name);
            Row row = facts.get(panel + id);
            if (row == null) {
                // episode 文本可能被归成 BASE 但读数存在另一个桶里（面板类型判定会随帧变化）
                row = facts.get(PANEL_BONUS + id);
                if (row == null) {
                    row = facts.get(PANEL_PORTAL + id);
                }
            }
            if (row == null) {
                continue;
            }
            if (row.multiplied != null) {
                it.multiplied = row.multiplied;
            }
            if (row.readRarity != null && !row.readRarity.isEmpty()) {
                it.readRarity = row.readRarity;
            }
            if (row.slot != null) {
                it.slot = row.slot;
            }
            applied++;
        }
        return applied;
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }
}
