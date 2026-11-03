package io.loottracker.ingress;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * 命令频道识别结果的时间线（{@code probe/commands.json}）。
 *
 * <p>为什么单独一个文件：命令频道出现在 **hack 之前**（画符之前读那句话），
 * 和门等级一样属于「采集期间顺带读到的元数据」，不该塞进掉落面板的 OCR 文本里。
 * 归组时按时间就近挂到记录上（与 {@link HackContext} 同一套思路）。</p>
 *
 * <p>格式极小，自己拼 JSON，不引第三方库：</p>
 * <pre>{"commands":[{"ts":1793684051852,"kind":"LESS","status":"confirmed"}]}</pre>
 */
public final class CommandLog {

    /** 最多保留多少条（防止文件无限增长）。 */
    public static final int MAX_ENTRIES = 200;

    /** 一条观测。 */
    public static final class Entry {
        public long tsMs;
        public CommandVocab.Kind kind = CommandVocab.Kind.UNKNOWN;
        /** confirmed / unresolved / noCommandObserved / notApplicable */
        public String status = "unresolved";
    }

    public final List<Entry> entries = new ArrayList<>();

    /** 追加一条并写回文件（失败静默：命令识别不该拖垮采集）。 */
    public static void append(File file, Entry e) {
        if (file == null || e == null || e.tsMs <= 0) {
            return;
        }
        CommandLog log = load(file);
        log.entries.add(e);
        while (log.entries.size() > MAX_ENTRIES) {
            log.entries.remove(0);
        }
        log.save(file);
    }

    /**
     * 一次 hack 解析出来的两个命令（钥匙类 + 速度类，**可以并存**）。
     *
     * <p>所有者 2026-11-03 的口径：
     * <ul>
     *   <li>{@code more} 与 {@code less} **互斥**，{@code simple} 与 {@code complex} **互斥**；</li>
     *   <li>同一类里**最后出现的那个生效**（先画 more 再画 less → less）；</li>
     *   <li>{@code more/less}（钥匙类）与 {@code simple/complex}（速度类）**并存**：
     *       可以两个都有，也可以只有一个。</li>
     * </ul>
     */
    public static final class Resolution {
        /** 钥匙类里最后一条（more/less）。 */
        public Entry key;
        /** 速度类里最后一条（simple/complex）。 */
        public Entry speed;
        /** 窗口里是否出现过「看到了但没归类出来」的笔迹。 */
        public boolean sawUnresolved;
    }

    /** 按「两类各自取最后一条」解析这次 hack 生效的命令（不区分是否已被用掉）。 */
    public Resolution resolve(long hackStartMs, long lookBackMs) {
        return resolveAfter(0L, hackStartMs, lookBackMs);
    }

    /**
     * 同上，但只认 {@code afterTs **之后**}画出来的命令 —— 用于「命令**一次 hack 用掉就失效**」。
     *
     * <p>所有者 2026-11-03 的口径：hack B 必须重新画，不管间隔多短；
     * 只要退出 glyph 界面命令就失效。所以归组时按记录时间顺序推进一个「已消费到哪」的游标，
     * 每次 hack 只能看到游标之后画出来的命令。</p>
     *
     * @param afterTs    只考虑 {@code ts > afterTs} 的命令（上一次 hack 的结束时刻）
     * @param hackStartMs 本次 hack 的开始时刻
     */
    public Resolution resolveAfter(long afterTs, long hackStartMs, long lookBackMs) {
        Resolution r = new Resolution();
        long from = Math.max(hackStartMs - Math.max(1_000L, lookBackMs), afterTs);
        for (Entry e : entries) {
            if (e.tsMs > hackStartMs + 2_000L || e.tsMs <= from) {
                continue;
            }
            if (e.kind == CommandVocab.Kind.UNKNOWN) {
                r.sawUnresolved = true;
                continue;
            }
            if (CommandVocab.isKeyClass(e.kind)) {
                if (r.key == null || e.tsMs > r.key.tsMs) {
                    r.key = e;
                }
            } else if (CommandVocab.isSpeedClass(e.kind)) {
                if (r.speed == null || e.tsMs > r.speed.tsMs) {
                    r.speed = e;
                }
            }
        }
        return r;
    }

    /**
     * 取「这次 hack 用的命令」：时间不晚于 {@code hackStartMs} 且在其前 {@code lookBackMs} 内、
     * 离 hack 最近的那一条（旧接口，保留给单条查询）。
     */
    public Entry nearest(long hackStartMs, long lookBackMs) {
        Entry best = null;
        long from = hackStartMs - Math.max(1_000L, lookBackMs);
        for (Entry e : entries) {
            if (e.tsMs > hackStartMs + 2_000L) {
                continue;   // 允许比 hack 开始晚一点点（判定的那一拍）
            }
            if (e.tsMs < from) {
                continue;
            }
            if (best == null || e.tsMs > best.tsMs) {
                best = e;
            }
        }
        return best;
    }

    public String toJson() {
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\"commands\":[");
        for (int i = 0; i < entries.size(); i++) {
            Entry e = entries.get(i);
            if (i > 0) {
                sb.append(',');
            }
            sb.append("{\"ts\":").append(e.tsMs)
                    .append(",\"kind\":\"").append(e.kind.name())
                    .append("\",\"status\":\"").append(e.status).append("\"}");
        }
        sb.append("]}");
        return sb.toString();
    }

    public void save(File file) {
        if (file == null) {
            return;
        }
        try {
            File parent = file.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
                return;
            }
            Files.write(file.toPath(), toJson().getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
            // 元数据丢失不影响掉落数据
        }
    }

    public static CommandLog load(File file) {
        CommandLog log = new CommandLog();
        if (file == null || !file.isFile()) {
            return log;
        }
        try {
            String json = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            // 简易解析：按条目切分，逐字段抠（格式由本类自己产出，不用通用 JSON 解析器）
            int idx = 0;
            while (true) {
                int start = json.indexOf("{\"ts\":", idx);
                if (start < 0) {
                    break;
                }
                int end = json.indexOf('}', start);
                if (end < 0) {
                    break;
                }
                String body = json.substring(start + 1, end);
                idx = end + 1;
                Entry e = new Entry();
                String ts = value(body, "ts");
                String kind = value(body, "kind");
                String status = value(body, "status");
                try {
                    e.tsMs = Long.parseLong(ts);
                } catch (NumberFormatException ex) {
                    continue;
                }
                try {
                    e.kind = CommandVocab.Kind.valueOf(kind);
                } catch (RuntimeException ex) {
                    e.kind = CommandVocab.Kind.UNKNOWN;
                }
                e.status = status == null || status.isEmpty() ? "unresolved" : status;
                log.entries.add(e);
            }
        } catch (Throwable ignored) {
            // 文件坏了当空
        }
        return log;
    }

    /** 抠 {@code "key":value} 里的 value（去引号）。 */
    private static String value(String body, String key) {
        String needle = "\"" + key + "\":";
        int at = body.indexOf(needle);
        if (at < 0) {
            return "";
        }
        int p = at + needle.length();
        boolean quoted = p < body.length() && body.charAt(p) == '"';
        if (quoted) {
            p++;
            int q = body.indexOf('"', p);
            return q > p ? body.substring(p, q) : "";
        }
        int q = p;
        while (q < body.length() && "0123456789-".indexOf(body.charAt(q)) >= 0) {
            q++;
        }
        return body.substring(p, q);
    }
}
