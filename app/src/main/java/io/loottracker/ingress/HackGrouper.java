package io.loottracker.ingress;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 把连续采集的帧归组成 hack 记录。
 *
 * <p>这是 {@code scripts/group-hacks.ps1} 的 Java 移植（M1-1）。<b>规则逐条对齐原脚本</b>，
 * 因为每一条都是从 M0 的真实误判里长出来的，少一条就会重犯同样的错误：</p>
 *
 * <ol>
 *   <li><b>hack 边界 = 看到带门名的面板</b>（ADR-012），<b>不用时间窗</b>——
 *       传送门密集区 15 秒能 hack 十个门，时间窗一定会错。</li>
 *   <li><b>BONUS 挂到它前面最近的 BASE，不看间隔多久</b>。</li>
 *   <li><b>聚簇</b>：同类型 + 门名相似 + 间隔 ≤ {@code clusterGapMs}；
 *       <b>或物品集合 Jaccard 重合度 ≥ 0.8</b>——后者专治「同一面板某帧标题被识别成乱码」，
 *       否则同一批物品会被记成 BASE + BONUS 两份（M0 里 10 次 hack 变 8 次就是这个原因）。</li>
 *   <li><b>门名相似</b>：编辑距离 ≤ max(1, len/4)，<b>或互为前缀</b>
 *       （实测「冬季花架」被截断成「冬季」，曾凭空多出一次 hack）。</li>
 *   <li><b>噪声</b>：门名含 {@code L<数字>}/{@code x<数字>} 判噪声；无物品的 BASE 不算 hack 起点。</li>
 *   <li><b>断行修复</b>：{@code L2x2 XMP} + {@code x2 XMP 能量炮} 合回一条。</li>
 * </ol>
 */
public final class HackGrouper {

    /** 归组参数。 */
    public static final class Options {
        /** 同一面板多帧之间允许的最大间隔（默认 3 秒）。 */
        public final long clusterGapMs;
        /** 同一目录内两段录制之间的判定空档（默认 20 秒）。 */
        public final long sessionGapMs;

        public Options(long clusterGapMs, long sessionGapMs) {
            this.clusterGapMs = clusterGapMs;
            this.sessionGapMs = sessionGapMs;
        }

        /** 与 PC 脚本默认值一致：3s / 20s。 */
        public static final Options DEFAULTS = new Options(3_000L, 20_000L);
    }

    /** 物品集合重合度阈值：跨类型合并同一面板的门槛。 */
    private static final double OVERLAP_THRESHOLD = 0.8;
    /**
     * 同一个面板「被分成两列/两帧判成两类」的最长间隔（毫秒）。
     *
     * <p>2026-11-03 10:14 实测：奖励面板的标题被 ROI 边界切成「奖励三」+「品:」，
     * 两帧分别被判成 BASE，于是 4 件物品被记成两条 {@code base=4} 的记录（原始掉落凭空翻倍）。
     * 同一面板的两帧必然相邻且内容几乎相同，所以用「物品集合重合 + 秒级间隔」兜底合并。
     * 同一座塔连续两次 hack 至少隔 5 分钟冷却，8 秒内不可能出现两座不同塔的相同掉落。</p>
     */
    private static final long SAME_PANEL_MS = 8_000L;

    private HackGrouper() {
    }

    /**
     * 归组入口。
     *
     * @param frames 帧（顺序无所谓，内部会按时间排序）
     * @param opts   参数
     * @return hack 记录，按时间排序，{@code sessionIndex} / {@code orderInSession} 已填好
     */
    public static List<HackRecord> group(List<HackFrame> frames, Options opts) {
        List<HackRecord> out = new ArrayList<>();
        if (frames == null || frames.isEmpty()) {
            return out;
        }
        List<HackFrame> sorted = new ArrayList<>(frames);
        sorted.sort(Comparator.comparingLong(f -> f.tsMs));

        int sessionNo = 0;
        for (List<HackFrame> session : splitSessions(sorted, opts.sessionGapMs)) {
            sessionNo++;
            List<HackRecord> hs = groupSession(session, opts.clusterGapMs);
            for (int i = 0; i < hs.size(); i++) {
                hs.get(i).sessionIndex = sessionNo;
                hs.get(i).orderInSession = i + 1;
            }
            out.addAll(hs);
        }
        return out;
    }

    /** 按空档切分录制段（同目录内间隔 &gt; gapSec 视为不同录制）。 */
    static List<List<HackFrame>> splitSessions(List<HackFrame> sorted, long gapMs) {
        List<List<HackFrame>> sessions = new ArrayList<>();
        List<HackFrame> cur = null;
        long lastTs = 0;
        for (HackFrame fr : sorted) {
            if (cur == null || (fr.tsMs - lastTs) > gapMs) {
                cur = new ArrayList<>();
                sessions.add(cur);
            }
            cur.add(fr);
            lastTs = fr.tsMs;
        }
        return sessions;
    }

    private static List<HackRecord> groupSession(List<HackFrame> frames, long gapMs) {
        // 无人机判定做「整段会话聚合」：只要任一帧出现无人机控制界面，整段都算无人机。
        // 原因是那个界面的留存时间远短于掉落面板（ADR-013）。
        PanelParser.HackMode sessionMode = PanelParser.HackMode.UNKNOWN;
        for (HackFrame fr : frames) {
            if (fr.mode == PanelParser.HackMode.DRONE) {
                sessionMode = PanelParser.HackMode.DRONE;
                break;
            }
        }

        // ---- 1) 聚簇 ----
        List<Cluster> clusters = new ArrayList<>();
        Cluster last = null;
        for (HackFrame fr : frames) {
            boolean sameType = last != null && last.kind == fr.kind;
            boolean sameName = last != null && testSameHeader(last.header, fr.header);
            boolean closeEnough = last != null && (fr.tsMs - last.lastTs) <= gapMs;

            double overlap = 0;
            if (last != null && closeEnough) {
                overlap = setOverlap(itemKeySet(mergeItems(last.frames)), itemKeySet(fr.items));
            }
            boolean samePanelByItems = last != null && closeEnough && overlap >= OVERLAP_THRESHOLD;

            if ((sameType && sameName && closeEnough) || samePanelByItems) {
                // 跨类型合并时，显式的「奖励物品:」标签优先
                if (samePanelByItems && !(sameType && sameName) && fr.kind == HackFrame.Kind.BONUS) {
                    last.kind = HackFrame.Kind.BONUS;
                    last.header = fr.header;
                }
                last.frames.add(fr);
                last.lastTs = fr.tsMs;
            } else {
                Cluster c = new Cluster(fr, sessionMode);
                clusters.add(c);
                last = c;
            }
        }

        // ---- 2) 簇 → 事件（合并物品） ----
        List<Event> events = new ArrayList<>();
        for (Cluster c : clusters) {
            events.add(new Event(c.kind, c.header, c.firstTs, mergeItems(c.frames),
                    c.reason, c.mode));
        }

        // ---- 3) 切分 hack ----
        List<HackRecord> hacks = new ArrayList<>();
        HackRecord pending = null;
        for (Event ev : events) {
            if (ev.kind == HackFrame.Kind.BOUNTY) {
                continue;
            }
            if (ev.kind == HackFrame.Kind.FAILED) {
                if (pending != null) {
                    hacks.add(pending);
                    pending = null;
                }
                // 同一条失败提示会占多帧（实测「能量塔过热故障」两帧相隔 1 s），
                // 必须合并，否则库里出现两条一模一样的失败记录。
                HackRecord prevFail = hacks.isEmpty() ? null : hacks.get(hacks.size() - 1);
                if (prevFail != null && prevFail.failed && prevFail.kind == HackRecord.Kind.HACK) {
                    String prev = prevFail.failReason == null ? "" : prevFail.failReason;
                    String now = ev.reason == null ? "" : ev.reason;
                    if (prev.equals(now)) {
                        prevFail.closedAtMs = ev.tsMs;
                        continue;
                    }
                }
                HackRecord r = new HackRecord();
                r.kind = HackRecord.Kind.HACK;
                r.portalName = "(hack 失败)";
                r.startedAtMs = ev.tsMs;
                r.mode = sessionMode;
                r.failed = true;
                r.failReason = ev.reason == null ? "" : ev.reason;
                r.readStatus = "notRead";
                r.association = "unassociated";
                hacks.add(r);
                continue;
            }
            if (ev.kind == HackFrame.Kind.UNKNOWN) {
                // 门名是 OCR 噪声的帧：多半是同一面板里识别坏的那几帧。
                // 并入原始掉落会与随后的 BONUS 重复，所以丢弃（同一面板总有识别正常的帧）。
                continue;
            }
            if (ev.kind == HackFrame.Kind.BASE) {
                if (pending != null) {
                    // 同一面板被两帧各判一次 BASE（标题被切碎/读坏）：合并，不要建两条
                    if (setOverlap(itemKeySet(pending.baseItems), itemKeySet(ev.items)) >= OVERLAP_THRESHOLD
                            && ev.tsMs - pending.startedAtMs <= SAME_PANEL_MS) {
                        pending.closedAtMs = ev.tsMs;
                        continue;
                    }
                    hacks.add(pending);
                }
                HackRecord r = new HackRecord();
                r.kind = HackRecord.Kind.HACK;
                // 不读 PO 名字（2026-11-03 所有者决定）：卡片标题常被 OCR 成
                // 「YEL P6」「V 11/2」「这//」这类噪声，当门名落库只会污染 CSV。
                // 标题文本只在 PanelParser 里用于判断"是不是奖励面板"。
                r.portalName = "";
                r.startedAtMs = ev.tsMs;
                r.mode = sessionMode;
                r.baseItems = ev.items;
                r.closedAtMs = ev.tsMs;
                // 只有 BASE、没有 BONUS：普通 hack（ADR-010）
                r.association = "orderedWithoutBonus";
                pending = r;
            } else if (ev.kind == HackFrame.Kind.BONUS) {
                if (pending != null) {
                    // 同一面板被分列误判：BASE 与紧随其后的 BONUS 物品几乎相同 →
                    // 这些物品属于**奖励面板**，不能既算原始掉落又算画符奖励（翻倍）。
                    if (setOverlap(itemKeySet(pending.baseItems), itemKeySet(ev.items)) >= OVERLAP_THRESHOLD
                            && ev.tsMs - pending.startedAtMs <= SAME_PANEL_MS) {
                        pending.baseItems = new ArrayList<>();
                        pending.bonusItems = ev.items;
                        pending.closedAtMs = ev.tsMs;
                        pending.association = "ordered";
                        hacks.add(pending);
                        pending = null;
                        continue;
                    }
                    pending.bonusItems = ev.items;
                    pending.closedAtMs = ev.tsMs;
                    pending.association = "ordered";
                    hacks.add(pending);
                    pending = null;
                } else {
                    // 录制从中间开始，没抓到原始面板。
                    // 同一个奖励面板会占多帧，**必须合并**：实测 14:48:51 与 14:48:52
                    // 两帧内容完全相同，早前各建一条 DROP，库里出现两条重复记录。
                    HackRecord prevDrop = hacks.isEmpty() ? null : hacks.get(hacks.size() - 1);
                    if (prevDrop != null && prevDrop.kind == HackRecord.Kind.DROP
                            && sameItems(prevDrop.bonusItems, ev.items)) {
                        prevDrop.closedAtMs = ev.tsMs;
                        continue;
                    }
                    HackRecord r = new HackRecord();
                    r.kind = HackRecord.Kind.DROP;
                    r.portalName = "(录制从中间开始，未捕获原始面板)";
                    r.startedAtMs = ev.tsMs;
                    r.closedAtMs = ev.tsMs;
                    r.mode = sessionMode;
                    r.bonusItems = ev.items;
                    r.association = "noWaitingHack";
                    hacks.add(r);
                }
            }
        }
        if (pending != null) {
            hacks.add(pending);
        }
        return hacks;
    }

    // ------------------------------------------------------------------
    // 物品合并
    // ------------------------------------------------------------------

    /** 两份物品列表是否等价（按规范化后的 key 比较，忽略顺序）。 */
    private static boolean sameItems(List<PanelParser.Item> a, List<PanelParser.Item> b) {
        if (a == null || b == null || a.size() != b.size()) {
            return false;
        }
        Set<String> ka = new LinkedHashSet<>();
        for (PanelParser.Item it : a) {
            ka.add(itemKey(it));
        }
        Set<String> kb = new LinkedHashSet<>();
        for (PanelParser.Item it : b) {
            kb.add(itemKey(it));
        }
        return ka.equals(kb);
    }

    /**
     * 把一个簇里多帧的物品并成一份。四步，每一步都对应 M0 的一个真实 bug：
     * 并集去重 → 前缀折叠 → 断行修复 → 无等级重复项清除。
     */
    static List<PanelParser.Item> mergeItems(Collection<HackFrame> frames) {
        // 并集（保留首次出现顺序，频率只用于稳定排序）
        Map<String, PanelParser.Item> seen = new LinkedHashMap<>();
        for (HackFrame fr : frames) {
            for (PanelParser.Item it : fr.items) {
                seen.putIfAbsent(itemKey(it), it);
            }
        }
        List<PanelParser.Item> all = new ArrayList<>(seen.values());

        // 前缀折叠：`XMP` 是 `XMP 能量炮` 的前缀 → 丢短的（截断识别）
        List<PanelParser.Item> keep = new ArrayList<>();
        for (PanelParser.Item a : all) {
            boolean dropped = false;
            for (PanelParser.Item b : all) {
                if (a == b) {
                    continue;
                }
                if (a.level.equals(b.level) && a.count.equals(b.count)
                        && b.name.startsWith(a.name) && b.name.length() > a.name.length()) {
                    dropped = true;
                    break;
                }
            }
            if (!dropped) {
                keep.add(a);
            }
        }

        // 断行修复：`L2x2 XMP`（有等级、名被截断）+ `x2 XMP 能量炮`（无等级、全名）
        // 并集后仍是两条，这里合回一条。
        List<PanelParser.Item> repaired = new ArrayList<>();
        Set<String> consumed = new HashSet<>();
        for (PanelParser.Item a : keep) {
            String aKey = itemKey(a);
            if (consumed.contains(aKey)) {
                continue;
            }
            if (!a.level.isEmpty()) {
                PanelParser.Item tail = null;
                for (PanelParser.Item b : keep) {
                    if (b.level.isEmpty() && b.count.equals(a.count)
                            && b.name.startsWith(a.name) && b.name.length() > a.name.length()) {
                        tail = b;
                        break;
                    }
                }
                if (tail != null) {
                    repaired.add(new PanelParser.Item(a.level, a.count, tail.name, tail.name, false));
                    consumed.add(aKey);
                    consumed.add(itemKey(tail));
                    continue;
                }
            }
            repaired.add(a);
            consumed.add(aKey);
        }

        // 无等级条目若与某个有等级条目「数量+名称」完全相同，说明是并集/断行残留，丢弃
        List<PanelParser.Item> fin = new ArrayList<>();
        for (PanelParser.Item it : repaired) {
            if (it.level.isEmpty()) {
                boolean dup = false;
                for (PanelParser.Item o : repaired) {
                    if (!o.level.isEmpty() && o.count.equals(it.count) && o.name.equals(it.name)) {
                        dup = true;
                        break;
                    }
                }
                if (dup) {
                    continue;
                }
            }
            fin.add(it);
        }

        fin.sort(ITEM_ORDER);
        return fin;
    }

    private static final Comparator<PanelParser.Item> ITEM_ORDER =
            Comparator.comparing((PanelParser.Item i) -> i.level)
                    .thenComparing(i -> i.count)
                    .thenComparing(i -> i.name);

    private static String itemKey(PanelParser.Item it) {
        return it.level + "|" + it.count + "|" + it.name;
    }

    private static Set<String> itemKeySet(List<PanelParser.Item> items) {
        Set<String> s = new HashSet<>();
        for (PanelParser.Item it : items) {
            s.add(itemKey(it));
        }
        return s;
    }

    /** Jaccard 重合度。任一方为空 → 0。 */
    static double setOverlap(Set<String> a, Set<String> b) {
        if (a.isEmpty() || b.isEmpty()) {
            return 0;
        }
        int inter = 0;
        for (String x : a) {
            if (b.contains(x)) {
                inter++;
            }
        }
        int union = a.size() + b.size() - inter;
        return union <= 0 ? 0 : (double) inter / union;
    }

    // ------------------------------------------------------------------
    // 门名相似度
    // ------------------------------------------------------------------

    /**
     * 两个门名是否同一个门。
     *
     * <p>容忍 OCR 的繁简/个别字差异（{@code 薔薇长廊} vs {@code 蔷薇长廊}，距离 1），
     * 也容忍**截断**（{@code 冬季花架} → {@code 冬季}，互为前缀）。</p>
     */
    static boolean testSameHeader(String a, String b) {
        String na = normalizeHeader(a);
        String nb = normalizeHeader(b);
        if (na.isEmpty() || nb.isEmpty()) {
            return true;
        }
        if (na.equals(nb)) {
            return true;
        }
        if (na.startsWith(nb) || nb.startsWith(na)) {
            return true;
        }
        int len = Math.max(na.length(), nb.length());
        int thr = Math.max(1, len / 4);
        return levenshtein(na, nb) <= thr;
    }

    static String normalizeHeader(String s) {
        if (s == null) {
            return "";
        }
        return s.replaceAll("[\\s|*」]", "").replace('：', ':').toLowerCase(Locale.ROOT);
    }

    static int levenshtein(String a, String b) {
        int n = a.length();
        int m = b.length();
        if (n == 0) {
            return m;
        }
        if (m == 0) {
            return n;
        }
        int[] prev = new int[m + 1];
        int[] cur = new int[m + 1];
        for (int j = 0; j <= m; j++) {
            prev[j] = j;
        }
        for (int i = 1; i <= n; i++) {
            cur[0] = i;
            for (int j = 1; j <= m; j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                cur[j] = Math.min(Math.min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost);
            }
            int[] tmp = prev;
            prev = cur;
            cur = tmp;
        }
        return prev[m];
    }

    // ------------------------------------------------------------------
    // 内部结构
    // ------------------------------------------------------------------

    private static final class Cluster {
        HackFrame.Kind kind;
        String header;
        final long firstTs;
        long lastTs;
        final String reason;
        PanelParser.HackMode mode;
        final List<HackFrame> frames = new ArrayList<>();

        Cluster(HackFrame fr, PanelParser.HackMode sessionMode) {
            this.kind = fr.kind;
            this.header = fr.header;
            this.firstTs = fr.tsMs;
            this.lastTs = fr.tsMs;
            this.reason = fr.failReason;
            // 逐帧 mode 在会话聚合时会被 sessionMode 覆盖，这里先留逐帧值
            this.mode = sessionMode != PanelParser.HackMode.UNKNOWN ? sessionMode : fr.mode;
            this.frames.add(fr);
        }
    }

    private static final class Event {
        final HackFrame.Kind kind;
        final String header;
        final long tsMs;
        final List<PanelParser.Item> items;
        final String reason;
        final PanelParser.HackMode mode;

        Event(HackFrame.Kind kind, String header, long tsMs,
              List<PanelParser.Item> items, String reason, PanelParser.HackMode mode) {
            this.kind = kind;
            this.header = header;
            this.tsMs = tsMs;
            this.items = items == null ? Collections.emptyList() : items;
            this.reason = reason;
            this.mode = mode;
        }
    }
}
