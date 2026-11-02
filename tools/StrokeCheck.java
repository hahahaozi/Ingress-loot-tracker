import io.loottracker.ingress.GlyphDetector;
import io.loottracker.ingress.GlyphStrokeReader;
import io.loottracker.ingress.GlyphTable;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 笔识别 + **序列级**准确性校验（M2）。
 *
 * <p>单帧识别只能说明「这一帧的笔画像某个画符」；真正能说明准确性的是**序列**：
 * 一局画符 hack 画出的若干画符，必须能在 {@code glyph.csv}（官方序列集）里找到对应行。
 * 本工具把录制切成「一局 → 每个笔画 → 名字」，再拿序列去查表。</p>
 *
 * <pre>
 * javac -encoding UTF-8 -d build/tools \
 *   app/src/main/java/io/loottracker/ingress/GlyphGrid.java \
 *   app/src/main/java/io/loottracker/ingress/GlyphDetector.java \
 *   app/src/main/java/io/loottracker/ingress/GlyphTable.java \
 *   app/src/main/java/io/loottracker/ingress/GlyphStrokeReader.java \
 *   tools/StrokeCheck.java
 * java -cp build/tools StrokeCheck captures/glyph-session captures/glyph-data
 * </pre>
 */
public final class StrokeCheck {

    /** 同一笔画内两帧的最大间隔。 */
    private static final long SAME_STROKE_GAP_MS = 1200L;
    /** 两局 hack 之间的最小间隔。 */
    private static final long HACK_GAP_MS = 10_000L;

    public static void main(String[] args) throws Exception {
        String framesDir = args.length > 0 ? args[0] : "captures/glyph-session";
        String dataDir = args.length > 1 ? args[1] : "captures/glyph-data";

        GlyphTable table = GlyphTable.parse(new String(
                Files.readAllBytes(new File(dataDir, "glyph_line.csv").toPath()), StandardCharsets.UTF_8));
        Set<String> sequences = loadSequences(new File(dataDir, "glyph.csv"));
        System.out.println("题库：" + table.size() + " 个画符；官方序列：" + sequences.size() + " 条");

        File[] files = new File(framesDir).listFiles((d, n) -> n.toLowerCase().endsWith(".png"));
        if (files == null) {
            System.out.println("没有帧");
            return;
        }
        Arrays.sort(files, (a, b) -> a.getName().compareTo(b.getName()));

        GlyphDetector.Layout layout = null;
        List<Frame> drawing = new ArrayList<>();

        for (File f : files) {
            BufferedImage img = ImageIO.read(f);
            if (img == null) {
                continue;
            }
            int w = img.getWidth();
            int h = img.getHeight();
            int[] argb = img.getRGB(0, 0, w, h, null, 0, w);
            int stride = Math.max(1, Math.round(w / (float) GlyphDetector.targetWidth()));
            int w2 = w / stride;
            int h2 = h / stride;
            int[] sampled = new int[w2 * h2];
            for (int y = 0; y < h2; y++) {
                int srcRow = Math.min(h - 1, y * stride) * w;
                for (int x = 0; x < w2; x++) {
                    sampled[y * w2 + x] = argb[srcRow + Math.min(w - 1, x * stride)];
                }
            }
            GlyphDetector.Result det = GlyphDetector.detect(sampled, w2, h2, layout);
            if (det.layout != null) {
                layout = det.layout;
            }
            if (!det.found) {
                continue;
            }
            GlyphStrokeReader.Result s = GlyphStrokeReader.read(argb, w, h, det.layout, table);
            if (s.visited.size() < 2) {
                continue;
            }
            Frame fr = new Frame();
            fr.name = f.getName();
            fr.timeMs = timeOf(fr.name);
            fr.glyph = s.name;
            fr.edges = s.edges.size();
            fr.visited = new java.util.LinkedHashSet<>(s.visited);
            fr.slot = GlyphStrokeReader.detectSlot(argb, w, h);
            drawing.add(fr);
        }

        // ---- 1.5) 合并：相邻笔画若后一笔包含前一笔的节点集合，说明是同一次没画完（节点闪断导致误切）

        // ---- 1) 切分：优先用「金色高亮槽位」——它既切分又给顺序；
        //         检测不到金色时退回「被经过节点单调增长」。
        List<Stroke> strokes = new ArrayList<>();
        Stroke cur = null;
        Set<Integer> lastVisited = null;
        for (Frame fr : drawing) {
            boolean newGlyph;
            if (fr.slot >= 0 && cur != null && cur.slot >= 0) {
                newGlyph = fr.slot != cur.slot
                        || fr.timeMs - cur.lastMs > 4000L;
            } else {
                newGlyph = cur == null || lastVisited == null
                        || !fr.visited.containsAll(lastVisited)
                        || fr.timeMs - cur.lastMs > 3000L;
            }
            if (cur == null || newGlyph) {
                cur = new Stroke();
                strokes.add(cur);
            }
            if (cur.slot < 0) {
                cur.slot = fr.slot;
            }
            cur.add(fr);
            cur.lastMs = fr.timeMs;
            lastVisited = fr.visited;
        }
        // ---- 1.5) 合并：相邻笔画若后一笔包含前一笔的节点集合，说明同一次没画完（节点闪断导致误切）
        List<Stroke> merged = new ArrayList<>();
        for (Stroke s : strokes) {
            if (!merged.isEmpty()) {
                Stroke prev = merged.get(merged.size() - 1);
                if (s.firstMs - prev.lastMs <= 1500L
                        && prev.lastVisited().containsAll(s.lastVisited())) {
                    prev.frames.addAll(s.frames);
                    prev.lastMs = s.lastMs;
                    continue;
                }
            }
            merged.add(s);
        }
        strokes = merged;

        System.out.println("切出笔画 " + strokes.size() + " 个：");
        for (int i = 0; i < strokes.size(); i++) {
            Stroke s = strokes.get(i);
            System.out.printf("  #%d  帧%d 最完整帧=%s edges=%d  识别=%s  slot=%d%n",
                    i + 1, s.frames.size(), s.best().name, s.best().edges,
                    s.best().glyph == null ? "?" : s.best().glyph, s.best().slot);
        }

        // ---- 2) 按大间隔切「一局 hack」----
        List<List<Stroke>> hacks = new ArrayList<>();
        List<Stroke> hack = null;
        long last = 0;
        for (Stroke s : strokes) {
            if (hack == null || s.firstMs - last > HACK_GAP_MS) {
                hack = new ArrayList<>();
                hacks.add(hack);
            }
            hack.add(s);
            last = s.lastMs;
        }
        System.out.println();
        System.out.println("切出 " + hacks.size() + " 局 hack：");
        int exact = 0;
        int prefix = 0;
        int setHit = 0;
        int unknown = 0;
        for (int i = 0; i < hacks.size(); i++) {
            List<String> names = new ArrayList<>();
            List<String> partial = new ArrayList<>();
            for (Stroke s : hacks.get(i)) {
                Frame b = s.best();
                if (b.glyph != null) {
                    // 折叠连续重复（切分残留）
                    if (names.isEmpty() || !names.get(names.size() - 1).equals(b.glyph)) {
                        names.add(b.glyph);
                    }
                } else {
                    partial.add("edges=" + b.edges);
                }
            }
            String joined = String.join(",", names);
            boolean hit = sequences.contains(joined);
            boolean pre = false;
            // 集合级：顺序不对但名字全对，说明「识别准、切分次序待修」
            boolean sameSet = false;
            String setRow = null;
            for (String seq : sequences) {
                String[] parts = seq.split(",");
                if (parts.length != names.size() || names.isEmpty()) {
                    continue;
                }
                if (!pre) {
                    boolean ok = true;
                    for (int k = 0; k < names.size() && k < parts.length; k++) {
                        if (!parts[k].equals(names.get(k))) {
                            ok = false;
                            break;
                        }
                    }
                    pre = ok;
                }
                if (new java.util.HashSet<>(Arrays.asList(parts))
                        .equals(new java.util.HashSet<>(names))) {
                    sameSet = true;
                    setRow = seq;
                    break;
                }
            }
            if (hit) {
                exact++;
            } else if (sameSet) {
                setHit++;
            } else if (pre) {
                prefix++;
            } else {
                unknown++;
            }
            System.out.printf("  hack#%d  笔画%d  识别序列 = [%s]%n", i + 1, hacks.get(i).size(), joined);
            System.out.printf("        %s%s%s%n",
                    hit ? "完全命中官方序列" : (sameSet ? "名字全对、顺序不同 → 官方: " + setRow
                            : (pre ? "是某条官方序列的前缀" : "官方序列里没有")),
                    partial.isEmpty() ? "" : "  未识别笔画:" + partial,
                    sameSet && !hit ? "" : "");
        }

        System.out.println();
        System.out.println("序列级：完全命中 " + exact + " 局、名字全对(顺序不同) " + setHit
                + " 局、前缀命中 " + prefix + " 局、无匹配 " + unknown + " 局");
    }

    private static final class Frame {
        String name;
        long timeMs;
        String glyph;
        int edges;
        Set<Integer> visited = new LinkedHashSet<>();
        /** 顶部序列里被金色高亮的那一格（0 起）；-1 = 没检测到。 */
        int slot = -1;
    }


    private static final class Stroke {
        final List<Frame> frames = new ArrayList<>();
        long firstMs;
        long lastMs;
        int slot = -1;

        void add(Frame f) {
            if (frames.isEmpty()) {
                firstMs = f.timeMs;
            }
            frames.add(f);
            lastMs = f.timeMs;
        }

        Frame best() {
            Frame b = frames.get(0);
            for (Frame f : frames) {
                if (f.edges > b.edges || (f.edges == b.edges && f.glyph != null && b.glyph == null)) {
                    b = f;
                }
            }
            return b;
        }

        Set<Integer> lastVisited() {
            return frames.get(frames.size() - 1).visited;
        }
    }

    /** 从文件名 {@code frame_yyyyMMdd_HHmmss_SSS.png} 解析时间。 */
    private static long timeOf(String name) {
        try {
            String s = name.replaceAll(".*frame_(\\d{8})_(\\d{6})_(\\d{3}).*", "$1$2$3");
            java.time.LocalDateTime t = java.time.LocalDateTime.parse(s,
                    java.time.format.DateTimeFormatter.ofPattern("yyyyMMddHHmmssSSS"));
            return t.atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli();
        } catch (Throwable e) {
            return 0L;
        }
    }

    private static Set<String> loadSequences(File f) throws Exception {
        Set<String> out = new LinkedHashSet<>();
        for (String raw : new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).split("\\r?\\n")) {
            String line = raw.trim();
            if (line.isEmpty()) {
                continue;
            }
            List<String> parts = new ArrayList<>();
            for (String p : line.split(",", -1)) {
                String v = p.trim();
                if (!v.isEmpty()) {
                    parts.add(v);
                }
            }
            if (!parts.isEmpty()) {
                out.add(String.join(",", parts));
            }
        }
        return out;
    }
}
