package io.loottracker.ingress;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.util.Arrays;

/**
 * 帧目录的清理策略（M2）。
 *
 * <p>背景：0.2 s 间隔下一局画符 hack 就有 60–100 帧；早前帧目录只增不减，
 * 两次录制就累积到 100 MB+。入库完成后清一次，只保留最近 N 帧（含对应 OCR 文本）。</p>
 *
 * <p><b>为什么要单独成类</b>：入库有两条路径——采集服务自动入库（{@link CaptureService}）
 * 和 adb 命令直连入库（{@link LootCommands}）。早前清理只挂在采集服务上，
 * 用广播触发 ingest 时根本不会清理（实测造 700 帧后仍是 700 帧）。</p>
 */
public final class FrameStore {

    /** 默认保留帧数：约 2–3 分钟采集（JPEG 约 200 KB/帧）。 */
    public static final int DEFAULT_KEEP = 600;

    private FrameStore() {
    }

    /**
     * 只保留最新 {@code keep} 帧，删除更早的帧和它们的 OCR 文本。
     *
     * @return 实际删除的帧数
     */
    public static int prune(Context context, int keep) {
        File dir = CaptureService.framesDir(context);
        if (dir == null) {
            return 0;
        }
        File[] frames = dir.listFiles((d, n) -> n.endsWith(".png") || n.endsWith(".jpg"));
        if (frames == null || frames.length <= keep) {
            return 0;
        }
        // 文件名里带时间戳，字典序即时间序
        Arrays.sort(frames, (a, b) -> a.getName().compareTo(b.getName()));
        int toRemove = frames.length - keep;
        int removed = 0;
        File ocrDir = new File(dir, "ocr");
        for (int i = 0; i < toRemove; i++) {
            String base = frames[i].getName().replaceAll("\\.(png|jpg)$", "");
            if (frames[i].delete()) {
                removed++;
            }
            File ocr = new File(ocrDir, base + ".roi.ocr.txt");
            if (ocr.isFile()) {
                ocr.delete();
            }
        }
        if (removed > 0) {
            Log.i("M0_PROBE", "prune frames: 删除 " + removed + " 帧，保留最近 " + keep + " 帧");
        }
        return removed;
    }
}
