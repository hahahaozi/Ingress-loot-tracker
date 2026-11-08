package io.loottracker.ingress;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 无界面的 adb 命令实现（**不依赖 Activity 生命周期**）。
 *
 * <p><b>为什么要有这个类</b>：这些命令原先写在 {@link ProbeActivity} 的自动化分支里，
 * 只能在 Activity 的 {@code onCreate}/{@code onNewIntent} 时被分发。实测遇到过
 * 「屏幕 Dozing 时 {@code am start} 只把任务提到前台、intent 没送到 onNewIntent」，
 * 当时只能用 {@code am force-stop} 冷启动绕过——而 force-stop 会**杀掉正在跑的抓屏服务**，
 * 在真实采集时等于把人家的录制打断了。</p>
 *
 * <p>所以把逻辑抽到这里，由 {@link LootCommandReceiver}（广播）与 {@link ProbeActivity}
 * （意图）共用同一份实现。测试时用广播，不需要前台、不需要重启。</p>
 *
 * <p>输出统一写到 {@code probe/} 目录，方便 {@code adb pull}。</p>
 */
public final class LootCommands {

    private static final String TAG = "M0_PROBE";

    private LootCommands() {
    }

    /** 结果回调（写日志/提示用，可为 null）。 */
    public interface Callback {
        void onResult(String summary);
    }

    /** 把文本写到 {@code probe/} 目录。 */
    public static File writeProbeFile(Context context, String name, String content) {
        try {
            File dir = ProbeReport.probeDir(context);
            if (dir == null) {
                Log.w(TAG, "probe 目录不可用，写 " + name + " 失败");
                return null;
            }
            File out = new File(dir, name);
            try (FileOutputStream fos = new FileOutputStream(out)) {
                fos.write(content.getBytes(StandardCharsets.UTF_8));
            }
            Log.i(TAG, "wrote " + out.getAbsolutePath());
            return out;
        } catch (Throwable t) {
            Log.e(TAG, "写 " + name + " 失败", t);
            return null;
        }
    }

    /** 数据库自检。 */
    public static void dbSelfTest(Context context, Callback cb) {
        String report;
        try {
            report = LootDbSelfTest.run(context);
        } catch (Throwable t) {
            Log.e(TAG, "db selftest failed", t);
            report = "{\"pass\": false, \"error\": \"" + t.getClass().getSimpleName() + "\"}";
        }
        writeProbeFile(context, "db-selftest.json", report);
        if (cb != null) {
            cb.onResult(report.contains("\"pass\": true") ? "db_selftest: PASS" : "db_selftest: FAIL");
        }
    }

    /**
     * 元数据上下文自检（{@code context_selftest}）。
     *
     * <p><b>为什么需要</b>：2026-11-03 早上的事故是 {@link HackContext} 的静态正则
     * 在 Android 的 ICU 正则引擎上编译失败，导致 {@code <clinit>} 抛
     * {@code ExceptionInInitializerError}，连带 {@code CaptureService} 构造失败——
     * App 根本起不来，而**桌面 JVM 上同一份正则完全正常**。所以凡是「只在真机能验证」
     * 的静态初始化，都要有一条装上手机后能立刻跑的自检。</p>
     *
     * <p>本自检故意走一遍 {@code 构造 → toJson → parse → 字段比对}，
     * 任何一步抛 {@link Throwable}（含类初始化失败）都会写 {@code pass:false}。</p>
     */
    public static void contextSelfTest(Context context, Callback cb) {
        StringBuilder json = new StringBuilder(1024);
        json.append("{\n  \"pass\": ");
        StringBuilder checks = new StringBuilder(1024);
        boolean ok = true;
        int n = 0;
        try {
            HackContext ctx = new HackContext();
            ctx.addPortalLevel(1_700_000_000_000L, 4);
            HackContext.ResultPage r = new HackContext.ResultPage();
            r.tsMs = 1_700_000_060_000L;
            r.state = "success";
            r.glyphCount = 4;
            r.hackingBonus = 120;
            r.speedBonus = 72;
            ctx.addResult(r);

            String text = ctx.toJson();
            n++; ok &= text.contains("\"level\":4");
            checks.append(checks.length() == 0 ? "" : ",\n")
                    .append("    {\"name\": \"toJson 含门等级\", \"ok\": ").append(text.contains("\"level\":4"))
                    .append(", \"detail\": \"").append(text.length()).append(" 字节\"}");

            HackContext back = HackContext.parse(text);
            n++; boolean e1 = back.portalLevels.size() == 1;
            ok &= e1;
            checks.append(",\n    {\"name\": \"parse 回读门等级\", \"ok\": ").append(e1)
                    .append(", \"detail\": \"count=").append(back.portalLevels.size()).append("\"}");

            n++; boolean e2 = back.results.size() == 1;
            ok &= e2;
            checks.append(",\n    {\"name\": \"parse 回读结果页\", \"ok\": ").append(e2)
                    .append(", \"detail\": \"count=").append(back.results.size()).append("\"}");

            int lv = back.portalLevelFor(1_700_000_001_000L);
            n++; boolean e3 = lv == 4;
            ok &= e3;
            checks.append(",\n    {\"name\": \"门等级按时间就近匹配\", \"ok\": ").append(e3)
                    .append(", \"detail\": \"level=").append(lv).append("\"}");

            HackContext.ResultPage got = back.resultFor(1_700_000_001_000L, 1_700_000_061_000L);
            n++; boolean e4 = got != null && got.hackingBonus == 120 && got.speedBonus == 72
                    && "success".equals(got.state) && got.glyphCount == 4;
            ok &= e4;
            checks.append(",\n    {\"name\": \"结果页字段往返\", \"ok\": ").append(e4)
                    .append(", \"detail\": \"")
                    .append(got == null ? "null" : got.hackingBonus + "/" + got.speedBonus + " state=" + got.state)
                    .append("\"}");
        } catch (Throwable t) {
            ok = false;
            checks.append(checks.length() == 0 ? "" : ",\n")
                    .append("    {\"name\": \"静态初始化/解析抛异常\", \"ok\": false, \"detail\": \"")
                    .append(t.getClass().getSimpleName()).append(": ")
                    .append(t.getMessage() == null ? "" : t.getMessage().replace("\"", "'").replace("\n", " "))
                    .append("\"}");
        }
        json.append(ok).append(",\n  \"checks\": [\n").append(checks).append("\n  ]\n}\n");
        String report = json.toString();
        writeProbeFile(context, "context-selftest.json", report);
        if (cb != null) {
            cb.onResult(ok ? "context_selftest: PASS" : "context_selftest: FAIL");
        }
    }

    /** 导出全部记录为 JSON。 */
    public static void dbDump(Context context, Callback cb) {
        String json;
        try {
            LootDb db = LootDb.get(context);
            LootDb.Stats st = db.stats();
            List<HackRecord> list = db.queryRecent(500);
            StringBuilder sb = new StringBuilder(4096);
            sb.append("{\n  \"stats\": {\"records\": ").append(st.records)
                    .append(", \"hacks\": ").append(st.hacks())
                    .append(", \"failed\": ").append(st.failed)
                    .append(", \"drops\": ").append(st.drops)
                    .append(", \"drones\": ").append(st.drones)
                    .append(", \"baseQty\": ").append(st.baseQty)
                    .append(", \"bonusQty\": ").append(st.bonusQty)
                    .append("},\n  \"records\": [\n");
            for (int i = 0; i < list.size(); i++) {
                sb.append("    ").append(list.get(i).toJson())
                        .append(i == list.size() - 1 ? "\n" : ",\n");
            }
            sb.append("  ]\n}\n");
            json = sb.toString();
            if (cb != null) {
                cb.onResult("db_dump: " + st.records + " 条记录");
            }
        } catch (Throwable t) {
            Log.e(TAG, "db dump failed", t);
            json = "{\"error\": \"" + t.getClass().getSimpleName() + "\"}";
        }
        writeProbeFile(context, "records.json", json);
    }

    /** 按 id 删一条记录。 */
    public static void dbDelete(Context context, String id, Callback cb) {
        if (id == null || id.trim().isEmpty()) {
            if (cb != null) {
                cb.onResult("db_delete: 缺少 id");
            }
            return;
        }
        boolean ok = LootDb.get(context).deleteRecord(id.trim());
        Log.i(TAG, "db_delete " + id.trim() + " -> " + ok);
        if (cb != null) {
            cb.onResult("db_delete " + id.trim() + ": " + ok);
        }
    }

    /** 把 {@code frames/ocr/*.ocr.txt} 重新归组落库。 */
    public static void ingest(Context context, Callback cb) {
        File frames = CaptureService.framesDir(context);
        File ocr = frames == null ? null : new File(frames, "ocr");
        if (ocr == null || !ocr.isDirectory()) {
            if (cb != null) {
                cb.onResult("ingest: 还没有 OCR 结果（先跑 ocr_all）");
            }
            return;
        }
        try {
            FrameStore.prune(context, FrameStore.DEFAULT_KEEP);
            HackIngest.Summary s = HackIngest.ingest(ocr, LootDb.get(context),
                    SettingsPrefs.groupingOptions(context), SettingsPrefs.hudMaxItems(context), 0L);
            writeProbeFile(context, "ingest.json", s.toJson());
            Log.i(TAG, "ingest: " + s.brief());
            if (cb != null) {
                cb.onResult("ingest: " + s.brief());
            }
        } catch (Throwable t) {
            Log.e(TAG, "ingest failed", t);
            if (cb != null) {
                cb.onResult("ingest 失败: " + t.getClass().getSimpleName());
            }
        }
    }

    /**
     * M5-3 诊断：把「当前检测方式 / 是否就绪 / 当前前台包名 / 会不会暂停」打出来。
     *
     * <p>为什么需要它：暂停逻辑跑在采集循环里，没有采集就看不到；而「前台检测」本身
     * 又只能靠日志判断对错。有了这条命令，可以先单独确认检测准不准，再去看整条链路。</p>
     */
    public static void fgCheck(Context context, Callback cb) {
        try {
            String mode = SettingsPrefs.gameDetectMode(context);
            boolean ready = ForegroundWatcher.ready(context);
            String fg = ForegroundWatcher.currentForeground(context);
            String game = SettingsPrefs.gamePackage(context);
            boolean wouldPause = fg != null && !fg.equals(game);
            String msg = "fg_check: mode=" + mode + " ready=" + ready
                    + " foreground=" + (fg == null ? "null" : fg)
                    + " game=" + game
                    + " wouldPause=" + wouldPause;
            Log.i(TAG, msg);
            if (cb != null) {
                cb.onResult(msg);
            }
        } catch (Throwable t) {
            Log.e(TAG, "fg_check failed", t);
            if (cb != null) {
                cb.onResult("fg_check 失败: " + t.getClass().getSimpleName());
            }
        }
    }

    /**
     * M4-2：按固定稀有度目录回填历史记录。
     *
     * <p>稀有度是物品类型的固有属性，所以老数据也能补；<b>红字倍率与 slot 补不了</b>——
     * 它们要看采集那一刻的像素与包围盒，帧清掉之后就没有了。</p>
     */
    public static void backfillRarity(Context context, Callback cb) {
        try {
            int updated = LootDb.get(context).backfillRarity();
            LootDb.MultipliedTotal mult = LootDb.get(context).multipliedTotals();
            String msg = "backfill_rarity: 回填 " + updated + " 行；红字读数覆盖 "
                    + mult.known + " 行";
            if (cb != null) {
                cb.onResult(msg);
            }
            Log.i(TAG, msg);
        } catch (Throwable t) {
            Log.e(TAG, "backfill_rarity failed", t);
            if (cb != null) {
                cb.onResult("backfill_rarity 失败: " + t.getClass().getSimpleName());
            }
        }
    }

    /**
     * 对指定帧跑「画符界面检测」，输出结果 JSON（不落库、不开录）。
     *
     * <p>用途：自动采集的判据要在真机帧上验证。采集需要用户授权 MediaProjection，
     * 没法自动化，所以用这条命令对已经落盘的帧跑检测器。</p>
     */
    /** 读使用者放到 files/glyph-table.csv 的题库（没有就返回空表）。 */
    private static GlyphTable loadGlyphTable(Context context) {
        File dir = context.getExternalFilesDir(null);
        File f = dir == null ? null : new File(dir, "glyph-table.csv");
        if (f == null || !f.isFile()) {
            return GlyphTable.empty();
        }
        try {
            String csv = new String(java.nio.file.Files.readAllBytes(f.toPath()),
                    java.nio.charset.StandardCharsets.UTF_8);
            return GlyphTable.parse(csv);
        } catch (Throwable t) {
            Log.w(TAG, "glyph table load failed", t);
            return GlyphTable.empty();
        }
    }

    /** frames 目录里最新的一帧（按文件名时间戳）。 */
    private static File latestFrame(Context context) {
        File dir = CaptureService.framesDir(context);
        if (dir == null) {
            return null;
        }
        File[] files = dir.listFiles((d, n) -> n.endsWith(".jpg") || n.endsWith(".png"));
        if (files == null || files.length == 0) {
            return null;
        }
        File newest = files[0];
        for (File f : files) {
            if (f.getName().compareTo(newest.getName()) > 0) {
                newest = f;
            }
        }
        return newest;
    }

    /** 屏幕笔画提取：从 frames 目录最新一帧还原（界面按钮用）。 */
    public static GlyphStrokeReader.Result readLatestStroke(Context context) {
        return readStroke(context, null);
    }

    /**
     * 屏幕笔画提取的真机入口：从一帧画符界面里还原「哪些节点被经过、连了哪些边」并识别。
     *
     * <p>不给 {@code frameName} 时取 frames 目录里最新的一帧，方便「刚画完就识别」。
     * 结果同时写入 {@code probe/stroke.json}，并返回结构化结果供界面使用。</p>
     */
    public static GlyphStrokeReader.Result readStroke(Context context, String frameName) {
        File file;
        if (frameName == null || frameName.trim().isEmpty()) {
            file = latestFrame(context);
        } else {
            File dir = CaptureService.framesDir(context);
            file = dir == null ? null : new File(dir, frameName.trim());
        }
        if (file == null || !file.isFile()) {
            Log.w(TAG, "stroke_read: 帧不存在 " + frameName);
            return null;
        }
        Bitmap bmp;
        try {
            bmp = BitmapFactory.decodeFile(file.getAbsolutePath());
        } catch (Throwable t) {
            Log.e(TAG, "decode failed", t);
            bmp = null;
        }
        if (bmp == null) {
            Log.w(TAG, "stroke_read: 解码失败 " + file.getName());
            return null;
        }
        try {
            int w = bmp.getWidth();
            int h = bmp.getHeight();
            int step = Math.max(1, Math.round(w / (float) GlyphDetector.targetWidth()));
            int w2 = Math.max(1, w / step);
            int h2 = Math.max(1, h / step);
            int[] full = new int[w * h];
            bmp.getPixels(full, 0, w, 0, 0, w, h);
            int[] argb = new int[w2 * h2];
            for (int y = 0; y < h2; y++) {
                int srcRow = Math.min(h - 1, y * step) * w;
                for (int x = 0; x < w2; x++) {
                    argb[y * w2 + x] = full[srcRow + Math.min(w - 1, x * step)];
                }
            }
            GlyphDetector.Layout layout = SettingsPrefs.loadGlyphLayout(context);
            GlyphDetector.Result det = GlyphDetector.detect(argb, w2, h2, layout);
            if (det.layout != null) {
                SettingsPrefs.saveGlyphLayout(context, det.layout);
                layout = det.layout;
            }
            GlyphTable table = loadGlyphTable(context);
            int slot = GlyphStrokeReader.detectSlot(argb, w2, h2);
            GlyphStrokeReader.Result r;
            if (!det.found) {
                // 不是符阵界面：别报「没提取到边」，直接说明原因，免得误以为是算法问题
                r = new GlyphStrokeReader.Result();
                r.detail = "不是符阵界面（" + det.detail + "）";
            } else {
                r = GlyphStrokeReader.read(argb, w2, h2, layout, table);
                if (slot < 0 && r.name != null) {
                    // 没有金色槽位高亮 = 不是「进行中的落笔」。
                    // 实测「命令频道正在打开…」过渡画面的淡入光晕会被误提取成短笔画，
                    // 在真机上表现为凭空冒出一个画符名。
                    r.detail = "没有金色槽位高亮（过渡画面或还没开始画）：暂不判定为 " + r.name;
                    r.name = null;
                }
            }
            StringBuilder sb = new StringBuilder();
            sb.append("{\n  \"frame\": \"").append(file.getName()).append("\",\n");
            sb.append("  \"glyphScreen\": ").append(det.found).append(",\n");
            sb.append("  \"layoutKnown\": ").append(layout != null).append(",\n");
            sb.append("  \"visited\": ").append(r.visited).append(",\n");
            sb.append("  \"edges\": [");
            int i = 0;
            for (String e : r.edges) {
                if (i++ > 0) {
                    sb.append(", ");
                }
                sb.append('"').append(e).append('"');
            }
            sb.append("],\n  \"name\": ")
                    .append(r.name == null ? "null" : "\"" + r.name + "\"")
                    .append(",\n  \"tableSize\": ").append(table.size())
                    .append(",\n  \"detail\": \"").append(r.detail).append("\"\n}\n");
            writeProbeFile(context, "stroke.json", sb.toString());
            Log.i(TAG, "stroke_read " + file.getName() + " -> " + r);
            return r;
        } finally {
            bmp.recycle();
        }
    }

    /** 广播入口：跑一次并把一句话回执给调用方。 */
    public static void readStroke(Context context, String frameName, Callback cb) {
        GlyphStrokeReader.Result r = readStroke(context, frameName);
        if (cb != null) {
            cb.onResult("stroke_read: " + (r == null ? "帧不存在或解码失败" : r.toString()));
        }
    }
    public static void detectFrame(Context context, String frameName, Callback cb) {
        if (frameName == null || frameName.trim().isEmpty()) {
            if (cb != null) {
                cb.onResult("detect_frame: 缺少 frame");
            }
            return;
        }
        File dir = CaptureService.framesDir(context);
        File file = dir == null ? null : new File(dir, frameName.trim());
        if (file == null || !file.isFile()) {
            if (cb != null) {
                cb.onResult("detect_frame: 帧不存在 " + frameName);
            }
            return;
        }
        Bitmap bmp;
        try {
            bmp = BitmapFactory.decodeFile(file.getAbsolutePath());
        } catch (Throwable t) {
            Log.e(TAG, "decode failed", t);
            bmp = null;
        }
        if (bmp == null) {
            if (cb != null) {
                cb.onResult("detect_frame: 解码失败");
            }
            return;
        }
        try {
            int w = bmp.getWidth();
            int h = bmp.getHeight();
            final int step = 4;
            int w2 = Math.max(1, w / step);
            int h2 = Math.max(1, h / step);
            // 一次性取全图再抽样：Bitmap.getPixel 逐像素调用要几秒，getPixels 是毫秒级
            int[] full = new int[w * h];
            bmp.getPixels(full, 0, w, 0, 0, w, h);
            int[] argb = new int[w2 * h2];
            for (int y = 0; y < h2; y++) {
                int srcRow = Math.min(h - 1, y * step) * w;
                for (int x = 0; x < w2; x++) {
                    argb[y * w2 + x] = full[srcRow + Math.min(w - 1, x * step)];
                }
            }
            GlyphDetector.Result r = GlyphDetector.detect(argb, w2, h2,
                    SettingsPrefs.loadGlyphLayout(context));
            if (r.layout != null) {
                SettingsPrefs.saveGlyphLayout(context, r.layout);
            }
            String json = "{\n  \"frame\": \"" + frameName + "\",\n  \"found\": " + r.found
                    + ",\n  \"blobs\": " + r.blobs + ",\n  \"matched\": " + r.matched
                    + ",\n  \"score\": " + String.format(java.util.Locale.US, "%.3f", r.score)
                    + ",\n  \"detail\": \"" + r.detail + "\"\n}\n";
            writeProbeFile(context, "detect.json", json);
            Log.i(TAG, "detect_frame " + frameName + " -> " + r);
            if (cb != null) {
                cb.onResult("detect_frame: " + r);
            }
        } finally {
            bmp.recycle();
        }
    }

    /** 导出 CSV。 */
    public static void exportCsv(Context context, Callback cb) {
        try {
            LootDb db = LootDb.get(context);
            List<HackRecord> all = db.queryAll();
            String csv = CsvExporter.toCsv(all);
            File base = context.getExternalFilesDir(null);
            if (base == null) {
                throw new java.io.IOException("外部文件目录不可用");
            }
            File dir = new File(base, "exports");
            if (!dir.isDirectory() && !dir.mkdirs()) {
                throw new java.io.IOException("无法创建导出目录");
            }
            File out = new File(dir, CsvExporter.fileName(System.currentTimeMillis()));
            try (FileOutputStream fos = new FileOutputStream(out)) {
                fos.write(csv.getBytes(StandardCharsets.UTF_8));
            }
            String json = "{\"ok\": true, \"path\": \"" + out.getAbsolutePath()
                    + "\", \"records\": " + all.size() + ", \"bytes\": " + out.length() + "}";
            writeProbeFile(context, "export.json", json);
            Log.i(TAG, "csv exported: " + out.getAbsolutePath());
            if (cb != null) {
                cb.onResult("export_csv: " + all.size() + " 条 → " + out.getName());
            }
        } catch (Throwable t) {
            Log.e(TAG, "export csv failed", t);
            writeProbeFile(context, "export.json",
                    "{\"ok\": false, \"error\": \"" + t.getClass().getSimpleName() + "\"}");
            if (cb != null) {
                cb.onResult("export_csv 失败: " + t.getClass().getSimpleName());
            }
        }
    }

    /**
     * 用指定 ROI 识别**单帧**，输出结构化结果，**不落库**。
     *
     * <p>用于 ROI 鲁棒性回归：同一帧换几种 roiSpec 跑，比较识别到的物品数。
     * 用 {@code ocr_batch} 做不到这点——它跑完会自动触发归组落库。</p>
     */
    public static void ocrOne(Context context, String frameName, String roiSpec, Callback cb) {
        if (frameName == null || frameName.trim().isEmpty()) {
            if (cb != null) {
                cb.onResult("ocr_one: 缺少 frame");
            }
            return;
        }
        final String spec = (roiSpec == null || roiSpec.trim().isEmpty())
                ? RoiPrefs.get(context) : roiSpec.trim();
        File dir = CaptureService.framesDir(context);
        File file = dir == null ? null : new File(dir, frameName.trim());
        if (file == null || !file.isFile()) {
            if (cb != null) {
                cb.onResult("ocr_one: 帧不存在 " + frameName);
            }
            return;
        }
        Bitmap bmp;
        try {
            bmp = BitmapFactory.decodeFile(file.getAbsolutePath());
        } catch (Throwable t) {
            Log.e(TAG, "decode failed", t);
            bmp = null;
        }
        if (bmp == null) {
            if (cb != null) {
                cb.onResult("ocr_one: 解码失败");
            }
            return;
        }
        Log.i(TAG, "ocr_one " + frameName + " roiSpec=" + spec);
        List<float[]> rects = RoiCalibrator.parseSpec(spec);
        recognizeRegions(context, bmp, rects, 0, new StringBuilder(), spec, file.getName(), cb);
    }

    private static void recognizeRegions(final Context context, final Bitmap source,
                                         final List<float[]> rects, final int index,
                                         final StringBuilder acc, final String spec,
                                         final String frameName, final Callback cb) {
        if (index >= rects.size()) {
            PanelParser.Result parsed = PanelParser.parse(acc.toString());
            StringBuilder sb = new StringBuilder(1024);
            sb.append("{\n  \"frame\": \"").append(frameName)
                    .append("\",\n  \"roiSpec\": \"").append(spec)
                    .append("\",\n  \"panelType\": \"").append(parsed.type.name())
                    .append("\",\n  \"header\": \"").append(parsed.header)
                    .append("\",\n  \"itemCount\": ").append(parsed.items.size())
                    .append(",\n  \"items\": [");
            for (int i = 0; i < parsed.items.size(); i++) {
                PanelParser.Item it = parsed.items.get(i);
                sb.append(i == 0 ? "\n" : ",\n")
                        .append("    {\"level\": \"").append(it.level)
                        .append("\", \"count\": \"").append(it.count)
                        .append("\", \"name\": \"").append(it.name).append("\"}");
            }
            sb.append("\n  ]\n}\n");
            writeProbeFile(context, "ocr-one.json", sb.toString());
            Log.i(TAG, "ocr_one " + frameName + " type=" + parsed.type + " items=" + parsed.items.size());
            source.recycle();
            if (cb != null) {
                cb.onResult("ocr_one: " + parsed.items.size() + " 件 / " + parsed.type);
            }
            return;
        }
        float[] f = rects.get(index);
        if (index > 0) {
            acc.append('\n');
        }
        final Bitmap crop;
        try {
            int l = Math.round(f[0] * source.getWidth());
            int t = Math.round(f[1] * source.getHeight());
            int r = Math.round(f[2] * source.getWidth());
            int b = Math.round(f[3] * source.getHeight());
            l = Math.max(0, Math.min(source.getWidth() - 2, l));
            t = Math.max(0, Math.min(source.getHeight() - 2, t));
            r = Math.max(l + 2, Math.min(source.getWidth(), r));
            b = Math.max(t + 2, Math.min(source.getHeight(), b));
            crop = Bitmap.createBitmap(source, l, t, r - l, b - t);
        } catch (Throwable t) {
            recognizeRegions(context, source, rects, index + 1, acc, spec, frameName, cb);
            return;
        }
        ProbeOcr.get().recognize(crop, 0, new ProbeOcr.Callback() {
            @Override
            public void onDone(ProbeOcr.Result result) {
                acc.append(result.text);
                crop.recycle();
                recognizeRegions(context, source, rects, index + 1, acc, spec, frameName, cb);
            }

            @Override
            public void onError(Throwable t) {
                crop.recycle();
                recognizeRegions(context, source, rects, index + 1, acc, spec, frameName, cb);
            }
        });
    }
}
