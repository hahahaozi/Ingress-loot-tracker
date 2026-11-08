package io.loottracker.ingress;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.util.ArrayList;
import java.util.List;

/**
 * 本地数据库：采集到的 hack 记录与掉落物品。
 *
 * <p><b>设计约束（ADR-016）</b>：表名/列名直接采用 iOS 导出规范
 * （{@code _ref/Dynamic-Glyph/Docs/GEAR_EXPORT_FORMAT.md}）的命名与语义。
 * M1 不写导出器，但先对齐命名，将来写 CSV 是「填空」而不是「重写 + 数据迁移」。</p>
 *
 * <p><b>ADR-011 的落地方式</b>：一次 hack 一条 {@link #TABLE_RECORD} 记录，
 * 它的原始掉落（{@code panel='portal'}）与画符奖励（{@code panel='bonus'}）分别存进
 * {@link #TABLE_ITEM} 的两种 {@code panel} 值里——同一个 hack，两个独立的桶，随时能分开统计。</p>
 *
 * <p><b>关于 {@code slot}</b>：iOS 的 slot 定义是「行×2+列」，我们只有 OCR 的文本行顺序，
 * 拿不到可靠的二维位置，所以留空（规范允许空白=未知），改用 {@code seq} 保证展示顺序稳定。</p>
 */
public final class LootDb extends SQLiteOpenHelper {

    public static final String DB_NAME = "loot.db";
    public static final int DB_VERSION = 3;

    /**
     * 写进 {@code source_app_version} 的版本号。
     *
     * <p>真正的值在 {@link AppInfo}（纯 Java，供 CSV 导出器离线复用）；
     * 这里保留常量是为了库里其它地方读起来顺手。</p>
     */
    public static final String SOURCE_APP_VERSION = AppInfo.VERSION;

    public static final String TABLE_RECORD = "hack_record";
    public static final String TABLE_ITEM = "hack_item";

    /** 面板取值（对齐 iOS 的 panel 列）。 */
    public static final String PANEL_PORTAL = "portal";
    public static final String PANEL_BONUS = "bonus";

    private static volatile LootDb instance;

    /** 进程内单例（SQLiteOpenHelper 本身线程安全，重复打开没必要）。 */
    public static LootDb get(Context context) {
        LootDb local = instance;
        if (local == null) {
            synchronized (LootDb.class) {
                local = instance;
                if (local == null) {
                    local = new LootDb(context.getApplicationContext());
                    instance = local;
                }
            }
        }
        return local;
    }

    public LootDb(Context context) {
        super(context, DB_NAME, null, DB_VERSION);
    }

    @Override
    public void onConfigure(SQLiteDatabase db) {
        super.onConfigure(db);
        db.setForeignKeyConstraintsEnabled(true);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE " + TABLE_RECORD + " ("
                + "record_id TEXT PRIMARY KEY,"          // h|d + sha256 前 128 位
                + "kind TEXT NOT NULL,"                   // hack | drop
                + "command_mode TEXT NOT NULL,"           // ONSITE|DRONE|DRONE_MANUAL|ONSITE_MANUAL|UNKNOWN
                + "time_basis TEXT NOT NULL,"             // hack_first_seen | drop_closed
                + "started_at_utc INTEGER NOT NULL,"
                + "closed_at_utc INTEGER,"
                + "utc_offset_minutes INTEGER NOT NULL,"
                + "session INTEGER NOT NULL,"
                + "order_in_session INTEGER NOT NULL,"
                + "read_status TEXT NOT NULL,"            // read | notRead | unavailable | unsupported
                + "read_reason TEXT,"
                + "association TEXT,"
                + "observed_panels_read_in_full INTEGER,"
                + "both_panels_read INTEGER,"
                + "failed INTEGER NOT NULL DEFAULT 0,"
                + "fail_reason TEXT,"
                + "portal_name TEXT,"
                + "portal_level_low INTEGER,"              // M1 暂空，预留 iOS 同名
                + "portal_level_high INTEGER,"
                + "portal_level_confidence TEXT,"
                + "portal_level_conflict INTEGER,"
                + "capture_mode TEXT,"
                + "game_language TEXT,"
                + "source_app_version TEXT,"
                // ---- v2（M3）：结果页 + 门等级 ----
                + "hack_state TEXT,"
                + "hack_glyph_count INTEGER,"
                + "hacking_bonus INTEGER,"
                + "speed_bonus INTEGER,"
                + "hacking_bonus_final INTEGER,"
                + "speed_bonus_final INTEGER,"
                + "portal_level_source TEXT"
                + ")");

        db.execSQL("CREATE TABLE " + TABLE_ITEM + " ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "record_id TEXT NOT NULL REFERENCES " + TABLE_RECORD + "(record_id) ON DELETE CASCADE,"
                + "panel TEXT NOT NULL,"                   // portal | bonus
                + "panel_partial INTEGER,"
                + "slot INTEGER,"                          // 留空（见类注释）
                + "item TEXT,"                             // 规范英文名，认不出时为空
                + "item_raw TEXT,"                         // 面板上显示的名字（纠错后）
                + "level INTEGER,"
                + "level_state TEXT,"                      // known | notApplicable | unreadable
                + "rarity TEXT,"
                + "rarity_source TEXT,"
                + "quantity INTEGER,"
                + "multiplied INTEGER,"
                + "panel_effects TEXT,"
                + "seq INTEGER NOT NULL"
                + ")");

        db.execSQL("CREATE INDEX idx_item_record ON " + TABLE_ITEM + "(record_id)");
        db.execSQL("CREATE INDEX idx_record_started ON " + TABLE_RECORD + "(started_at_utc DESC)");
        db.execSQL("CREATE INDEX idx_item_name ON " + TABLE_ITEM + "(item, level)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        // 逐版迁移，**不清库**（清库会丢掉用户已采集的数据）。
        if (oldVersion < 1) {
            onCreate(db);
            return;
        }
        if (oldVersion < 2) {
            // v2：M3 的结果页与门等级字段
            addColumnIfMissing(db, "hack_state", "TEXT");
            addColumnIfMissing(db, "hack_glyph_count", "INTEGER");
            addColumnIfMissing(db, "hacking_bonus", "INTEGER");
            addColumnIfMissing(db, "speed_bonus", "INTEGER");
            addColumnIfMissing(db, "hacking_bonus_final", "INTEGER");
            addColumnIfMissing(db, "speed_bonus_final", "INTEGER");
            addColumnIfMissing(db, "portal_level_source", "TEXT");
        }
        if (oldVersion < 3) {
            // v3：命令频道（M3-3），两列命令 + 两列状态
            addColumnIfMissing(db, "speed_command", "TEXT");
            addColumnIfMissing(db, "key_command", "TEXT");
            addColumnIfMissing(db, "speed_command_status", "TEXT");
            addColumnIfMissing(db, "key_command_status", "TEXT");
        }
    }

    /** SQLite 不支持 ADD COLUMN IF NOT EXISTS，重复执行会抛异常，这里吞掉。 */
    private static void addColumnIfMissing(SQLiteDatabase db, String column, String type) {
        try {
            db.execSQL("ALTER TABLE " + TABLE_RECORD + " ADD COLUMN " + column + " " + type);
        } catch (Throwable ignored) {
            // 列已存在
        }
    }

    // ------------------------------------------------------------------
    // 写入
    // ------------------------------------------------------------------

    /**
     * 在一个事务里保存一次采集会话的归组结果。
     *
     * <p><b>幂等与更新的边界</b>：{@code record_id} 由「会话 / 序号 / 起始时刻 / 门名」决定，
     * 所以规则变化后同一 id 可能对应**不同内容**。这里按内容比较：</p>
     * <ul>
     *   <li>内容完全相同 → 跳过（重复归组不会写库，也不产生脏数据）；</li>
     *   <li>内容变了 → 先删后插（替换，不是静默丢弃）；</li>
     *   <li>用户手工标记过（{@code *_MANUAL}）→ **保留标记**，不被归组结果覆盖（ADR-018）。</li>
     * </ul>
     */
    public SaveResult saveSession(List<HackRecord> records) {
        SaveResult result = new SaveResult();
        if (records == null || records.isEmpty()) {
            return result;
        }
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            for (HackRecord r : records) {
                int code = upsert(db, r);
                if (code == CODE_INSERTED) {
                    result.inserted++;
                } else if (code == CODE_UPDATED) {
                    result.updated++;
                }
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        return result;
    }

    /** 写入结果。 */
    public static final class SaveResult {
        public int inserted;
        public int updated;

        public boolean changed() {
            return inserted + updated > 0;
        }

        @Override
        public String toString() {
            return "新增 " + inserted + " 条、更新 " + updated + " 条";
        }
    }

    private static final int CODE_SKIPPED = 0;
    private static final int CODE_INSERTED = 1;
    private static final int CODE_UPDATED = 2;

    private int upsert(SQLiteDatabase db, HackRecord r) {
        String id = r.recordId();
        String prevMode = existingCommandMode(db, id);
        if (prevMode == null) {
            // 内容级兜底去重（ADR-032）：record_id 含会话/序号，重跑老帧时会变，
            // 于是同一时刻的同一件事会被插成两条。用「起始时刻 + 类型」认人：
            // 两次不同的 hack 不可能在同一毫秒开始。
            String twin = existingIdAt(db, r.startedAtMs, r.kind == HackRecord.Kind.DROP ? "drop" : "hack");
            if (twin != null) {
                id = twin;
                prevMode = existingCommandMode(db, id);
            }
        }
        int code = CODE_INSERTED;
        String mode = r.sqlCommandMode();
        if (prevMode != null) {
            if (dbSignatureEquals(db, id, r)) {
                return CODE_SKIPPED;
            }
            db.delete(TABLE_RECORD, "record_id = ?", new String[]{id});
            code = CODE_UPDATED;
            // 手工标记属于用户数据，替换内容时保留
            if (prevMode.endsWith("_MANUAL")) {
                mode = prevMode;
            }
        }
        insertRecord(db, r, mode, id);
        return code;
    }

    /** 找「同一起始时刻 + 同一类型」的已有记录 id；没有返回 null。 */
    private static String existingIdAt(SQLiteDatabase db, long startedAtMs, String kind) {
        try (Cursor c = db.rawQuery("SELECT record_id FROM " + TABLE_RECORD
                + " WHERE started_at_utc = ? AND kind = ? LIMIT 1",
                new String[]{String.valueOf(startedAtMs), kind})) {
            return c.moveToFirst() ? c.getString(0) : null;
        }
    }

    /** 把 M3 的字段写进 ContentValues：未知用 NULL，导出时就是空列（ADR-023）。 */
    private static void putM3Fields(ContentValues cv, HackRecord r) {
        cv.put("hack_state", emptyToNull(r.hackState));
        cv.put("hack_glyph_count", r.hackGlyphCount > 0 ? r.hackGlyphCount : null);
        cv.put("hacking_bonus", r.hackingBonus >= 0 ? r.hackingBonus : null);
        cv.put("speed_bonus", r.speedBonus >= 0 ? r.speedBonus : null);
        cv.put("hacking_bonus_final", r.hackingBonusFinal >= 0 ? r.hackingBonusFinal : null);
        cv.put("speed_bonus_final", r.speedBonusFinal >= 0 ? r.speedBonusFinal : null);
        cv.put("portal_level_low", r.portalLevelLow > 0 ? r.portalLevelLow : null);
        cv.put("portal_level_high", r.portalLevelHigh > 0 ? r.portalLevelHigh : null);
        cv.put("portal_level_confidence", emptyToNull(r.portalLevelConfidence));
        cv.put("portal_level_conflict", r.portalLevelConflict ? 1 : null);
        cv.put("portal_level_source", emptyToNull(r.portalLevelSource));
        cv.put("speed_command", emptyToNull(r.speedCommand));
        cv.put("key_command", emptyToNull(r.keyCommand));
        cv.put("speed_command_status", emptyToNull(r.speedCommandStatus));
        cv.put("key_command_status", emptyToNull(r.keyCommandStatus));
    }
    private void insertRecord(SQLiteDatabase db, HackRecord r, String commandMode, String id) {
        ContentValues cv = new ContentValues();
        cv.put("record_id", id);
        cv.put("kind", r.kind == HackRecord.Kind.DROP ? "drop" : "hack");
        cv.put("command_mode", commandMode);
        cv.put("time_basis", r.kind == HackRecord.Kind.DROP ? "drop_closed" : "hack_first_seen");
        cv.put("started_at_utc", r.startedAtMs);
        cv.put("closed_at_utc", r.closedAtMs > 0 ? r.closedAtMs : null);
        cv.put("utc_offset_minutes", r.utcOffsetMinutes != 0
                ? r.utcOffsetMinutes : utcOffsetMinutes(r.startedAtMs));
        cv.put("session", r.sessionIndex);
        cv.put("order_in_session", r.orderInSession);
        cv.put("read_status", r.readStatus);
        cv.put("read_reason", emptyToNull(r.readReason));
        cv.put("association", emptyToNull(r.association));
        cv.put("both_panels_read", (r.baseCount() > 0 && r.bonusCount() > 0) ? 1 : 0);
        cv.put("failed", r.failed ? 1 : 0);
        cv.put("fail_reason", emptyToNull(r.failReason));
        cv.put("portal_name", emptyToNull(r.portalName));
        cv.put("game_language", "zh-Hans");
        cv.put("source_app_version", SOURCE_APP_VERSION);
        putM3Fields(cv, r);
        db.insertOrThrow(TABLE_RECORD, null, cv);

        int seq = 0;
        seq = insertItems(db, id, PANEL_PORTAL, r.baseItems, seq);
        insertItems(db, id, PANEL_BONUS, r.bonusItems, seq);
    }

    /** 记录内容签名（不含手工标记，只比货物）。 */
    private static String recordSignature(HackRecord r) {
        StringBuilder sb = new StringBuilder(128);
        appendSignature(sb, PANEL_PORTAL, r.baseItems);
        appendSignature(sb, PANEL_BONUS, r.bonusItems);
        // M3 元数据也参与签名：否则「先入库记录、后补结果页/门等级」会被当成内容未变而跳过
        sb.append("m3|").append(r.hackState).append('|').append(r.hackGlyphCount).append('|')
                .append(r.hackingBonus).append('|').append(r.speedBonus).append('|')
                .append(r.portalLevelLow).append('|').append(r.portalLevelHigh).append('|')
                .append(r.speedCommand).append('|').append(r.keyCommand).append('|')
                .append(r.speedCommandStatus).append('|').append(r.keyCommandStatus).append('|')
                .append(r.readStatus).append('|').append(r.readReason).append('|')
                .append(r.portalLevelConflict ? 1 : 0).append('x');
        return sb.toString();
    }

    private static void appendSignature(StringBuilder sb, String panel, List<PanelParser.Item> items) {
        if (items == null) {
            return;
        }
        for (PanelParser.Item it : items) {
            sb.append(panel).append('|').append(levelToInt(it.level)).append('|')
                    .append(countToInt(it.count)).append('|').append(it.name).append('\n');
        }
    }

    /** 库里已存的内容签名。 */
    private static String signatureOf(SQLiteDatabase db, String id) {
        StringBuilder sb = new StringBuilder(128);
        try (Cursor c = db.query(TABLE_ITEM, new String[]{"panel", "level", "quantity", "item_raw"},
                "record_id = ?", new String[]{id}, null, null, "panel DESC, seq ASC")) {
            while (c.moveToNext()) {
                sb.append(c.getString(0)).append('|').append(c.getInt(1)).append('|')
                        .append(c.getInt(2)).append('|').append(c.getString(3)).append('\n');
            }
        }
        // M3 元数据必须用**同样的格式**参与比较，否则库里那条永远对不上、每次都被判成「内容变了」
        try (Cursor c = db.query(TABLE_RECORD,
                new String[]{"hack_state", "hack_glyph_count", "hacking_bonus", "speed_bonus",
                        "speed_command", "key_command", "speed_command_status", "key_command_status",
                        "read_status", "read_reason", "portal_level_conflict",
                        "portal_level_low", "portal_level_high"},
                "record_id = ?", new String[]{id}, null, null, null)) {
            if (c.moveToFirst()) {
                sb.append("m3|").append(nullToEmpty(getStringOrNull(c, "hack_state"))).append('|')
                        .append(getIntOrMinus1(c, "hack_glyph_count")).append('|')
                        .append(getIntOrMinus1(c, "hacking_bonus")).append('|')
                        .append(getIntOrMinus1(c, "speed_bonus")).append('|')
                        .append(getIntOrMinus1(c, "portal_level_low")).append('|')
                        .append(getIntOrMinus1(c, "portal_level_high")).append('|')
                        .append(nullToEmpty(getStringOrNull(c, "speed_command"))).append('|')
                        .append(nullToEmpty(getStringOrNull(c, "key_command"))).append('|')
                        .append(nullToEmpty(getStringOrNull(c, "speed_command_status"))).append('|')
                        .append(nullToEmpty(getStringOrNull(c, "key_command_status"))).append('|')
                        .append(nullToEmpty(getStringOrNull(c, "read_status"))).append('|')
                        .append(nullToEmpty(getStringOrNull(c, "read_reason"))).append('|')
                        .append(getIntOrMinus1(c, "portal_level_conflict") == 1 ? 1 : 0).append('x');
            }
        }
        return sb.toString();
    }

    private static boolean dbSignatureEquals(SQLiteDatabase db, String id, HackRecord r) {
        return signatureOf(db, id).equals(recordSignature(r));
    }

    private int insertItems(SQLiteDatabase db, String recordId, String panel,
                            List<PanelParser.Item> items, int startSeq) {
        if (items == null) {
            return startSeq;
        }
        int seq = startSeq;
        for (PanelParser.Item it : items) {
            ContentValues cv = new ContentValues();
            cv.put("record_id", recordId);
            cv.put("panel", panel);
            cv.put("item", emptyToNull(ItemCatalog.canonical(it.name)));
            cv.put("item_raw", it.name);
            int level = levelToInt(it.level);
            cv.put("level", level > 0 ? level : null);
            cv.put("level_state", level > 0 ? "known" : "notApplicable");
            cv.put("quantity", countToInt(it.count));
            cv.put("seq", seq++);
            db.insertOrThrow(TABLE_ITEM, null, cv);
        }
        return seq;
    }

    // ------------------------------------------------------------------
    // 读取
    // ------------------------------------------------------------------

    /** 最近若干条记录（新的在前）。 */
    public List<HackRecord> queryRecent(int limit) {
        SQLiteDatabase db = getReadableDatabase();
        List<HackRecord> out = new ArrayList<>();
        try (Cursor c = db.query(TABLE_RECORD, null, null, null, null, null,
                "started_at_utc DESC", String.valueOf(limit))) {
            while (c.moveToNext()) {
                out.add(readRecord(c));
            }
        }
        // 物品单独取，避免 JOIN 造成笛卡尔展开
        for (HackRecord r : out) {
            loadItems(db, r);
        }
        return out;
    }

    /** 总记录数。 */
    public int recordCount() {
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor c = db.rawQuery("SELECT COUNT(*) FROM " + TABLE_RECORD, null)) {
            return c.moveToFirst() ? c.getInt(0) : 0;
        }
    }

    /** 手工标记现场 / 无人机（ADR-018）。 */
    public boolean setCommandMode(String recordId, String mode) {
        ContentValues cv = new ContentValues();
        cv.put("command_mode", mode);
        return getWritableDatabase().update(TABLE_RECORD, cv,
                "record_id = ?", new String[]{recordId}) > 0;
    }

    /** 删除一条记录（外键级联删除其物品）。自检与「误录删除」用。 */
    public boolean deleteRecord(String recordId) {
        return getWritableDatabase().delete(TABLE_RECORD, "record_id = ?",
                new String[]{recordId}) > 0;
    }

    /** 物品累计（按规范名 + 等级聚合），供统计视图使用。 */
    public List<ItemTotal> itemTotals() {
        SQLiteDatabase db = getReadableDatabase();
        List<ItemTotal> out = new ArrayList<>();
        String sql = "SELECT COALESCE(item, item_raw), level, SUM(COALESCE(quantity, 0)), COUNT(*) "
                + "FROM " + TABLE_ITEM + " GROUP BY COALESCE(item, item_raw), level "
                + "ORDER BY SUM(COALESCE(quantity, 0)) DESC";
        try (Cursor c = db.rawQuery(sql, null)) {
            while (c.moveToNext()) {
                out.add(new ItemTotal(c.getString(0), c.getInt(1), c.getInt(2), c.getInt(3)));
            }
        }
        return out;
    }

    /** 列不存在或为 NULL 时返回 null（老库升级后也安全）。 */
    private static String getStringOrNull(Cursor c, String column) {
        int idx = c.getColumnIndex(column);
        return idx < 0 || c.isNull(idx) ? null : c.getString(idx);
    }

    /** 列不存在或为 NULL 时返回 -1。 */
    private static int getIntOrMinus1(Cursor c, String column) {
        int idx = c.getColumnIndex(column);
        return idx < 0 || c.isNull(idx) ? -1 : c.getInt(idx);
    }
    private HackRecord readRecord(Cursor c) {
        HackRecord r = new HackRecord();
        r.kind = "drop".equals(c.getString(c.getColumnIndexOrThrow("kind")))
                ? HackRecord.Kind.DROP : HackRecord.Kind.HACK;
        r.portalName = nullToEmpty(c.getString(c.getColumnIndexOrThrow("portal_name")));
        r.startedAtMs = c.getLong(c.getColumnIndexOrThrow("started_at_utc"));
        r.closedAtMs = c.getLong(c.getColumnIndexOrThrow("closed_at_utc"));
        r.mode = parseMode(c.getString(c.getColumnIndexOrThrow("command_mode")));
        r.commandModeOverride = nullToEmpty(c.getString(c.getColumnIndexOrThrow("command_mode")));
        r.failed = c.getInt(c.getColumnIndexOrThrow("failed")) != 0;
        r.failReason = nullToEmpty(c.getString(c.getColumnIndexOrThrow("fail_reason")));
        r.readStatus = nullToEmpty(c.getString(c.getColumnIndexOrThrow("read_status")));
        r.readReason = nullToEmpty(c.getString(c.getColumnIndexOrThrow("read_reason")));
        r.association = nullToEmpty(c.getString(c.getColumnIndexOrThrow("association")));
        r.sessionIndex = c.getInt(c.getColumnIndexOrThrow("session"));
        r.orderInSession = c.getInt(c.getColumnIndexOrThrow("order_in_session"));
        r.utcOffsetMinutes = c.getInt(c.getColumnIndexOrThrow("utc_offset_minutes"));
        r._recordId = c.getString(c.getColumnIndexOrThrow("record_id"));
        r.hackState = nullToEmpty(getStringOrNull(c, "hack_state"));
        r.hackGlyphCount = getIntOrMinus1(c, "hack_glyph_count");
        r.hackingBonus = getIntOrMinus1(c, "hacking_bonus");
        r.speedBonus = getIntOrMinus1(c, "speed_bonus");
        r.hackingBonusFinal = getIntOrMinus1(c, "hacking_bonus_final");
        r.speedBonusFinal = getIntOrMinus1(c, "speed_bonus_final");
        r.portalLevelLow = getIntOrMinus1(c, "portal_level_low");
        r.portalLevelHigh = getIntOrMinus1(c, "portal_level_high");
        r.portalLevelConfidence = nullToEmpty(getStringOrNull(c, "portal_level_confidence"));
        r.portalLevelConflict = getIntOrMinus1(c, "portal_level_conflict") == 1;
        r.portalLevelSource = nullToEmpty(getStringOrNull(c, "portal_level_source"));
        r.speedCommand = nullToEmpty(getStringOrNull(c, "speed_command"));
        r.keyCommand = nullToEmpty(getStringOrNull(c, "key_command"));
        r.speedCommandStatus = nullToEmpty(getStringOrNull(c, "speed_command_status"));
        r.keyCommandStatus = nullToEmpty(getStringOrNull(c, "key_command_status"));
        return r;
    }

    private void loadItems(SQLiteDatabase db, HackRecord r) {
        try (Cursor c = db.query(TABLE_ITEM, null, "record_id = ?",
                new String[]{r._recordId}, null, null, "seq ASC")) {
            while (c.moveToNext()) {
                String panel = c.getString(c.getColumnIndexOrThrow("panel"));
                String display = nullToEmpty(c.getString(c.getColumnIndexOrThrow("item_raw")));
                int level = c.getInt(c.getColumnIndexOrThrow("level"));
                int qty = c.getInt(c.getColumnIndexOrThrow("quantity"));
                PanelParser.Item it = new PanelParser.Item(
                        level > 0 ? "L" + level : "",
                        qty > 0 ? "x" + qty : "",
                        display, display, false);
                if (PANEL_BONUS.equals(panel)) {
                    r.bonusItems.add(it);
                } else {
                    r.baseItems.add(it);
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // 统计（M1-5）
    // ------------------------------------------------------------------

    /** 总体统计。 */
    public static final class Stats {
        public int records;
        public int failed;
        public int drops;
        public int drones;
        public int baseQty;
        public int bonusQty;

        /** 成功 hack 次数 = 总记录 − 无归属掉落 − 失败。 */
        public int hacks() {
            return records - drops - failed;
        }

        public String summary() {
            return "记录 " + records + " 条（成功 " + hacks() + "、失败 " + failed
                    + "、无归属 " + drops + "、无人机 " + drones + "）\n"
                    + "原始掉落 " + baseQty + " 个 / 画符奖励 " + bonusQty + " 个";
        }
    }

    /** 一条按传送门的统计。 */
    public static final class PortalTotal {
        public final String portal;
        public int hacks;
        public int baseQty;
        public int bonusQty;

        PortalTotal(String portal) {
            this.portal = portal;
        }

        @Override
        public String toString() {
            return portal + "：hack " + hacks + " 次，原始 " + baseQty + " 个，奖励 " + bonusQty + " 个";
        }
    }

    /** 一天的统计。 */
    public static final class DayTotal {
        public final String day;
        public final int hacks;
        public final int failed;

        DayTotal(String day, int hacks, int failed) {
            this.day = day;
            this.hacks = hacks;
            this.failed = failed;
        }

        @Override
        public String toString() {
            return day + "：hack " + hacks + " 次" + (failed > 0 ? "（失败 " + failed + "）" : "");
        }
    }

    /** 总体统计。 */
    public Stats stats() {
        SQLiteDatabase db = getReadableDatabase();
        Stats s = new Stats();
        s.records = scalarInt(db, "SELECT COUNT(*) FROM " + TABLE_RECORD, null);
        s.failed = scalarInt(db, "SELECT COUNT(*) FROM " + TABLE_RECORD + " WHERE failed = 1", null);
        s.drops = scalarInt(db, "SELECT COUNT(*) FROM " + TABLE_RECORD + " WHERE kind = 'drop'", null);
        s.drones = scalarInt(db, "SELECT COUNT(*) FROM " + TABLE_RECORD
                + " WHERE command_mode LIKE 'DRONE%'", null);
        s.baseQty = scalarInt(db, "SELECT COALESCE(SUM(quantity), 0) FROM " + TABLE_ITEM
                + " WHERE panel = ?", new String[]{PANEL_PORTAL});
        s.bonusQty = scalarInt(db, "SELECT COALESCE(SUM(quantity), 0) FROM " + TABLE_ITEM
                + " WHERE panel = ?", new String[]{PANEL_BONUS});
        return s;
    }

    /** 按传送门聚合（次数多的在前）。 */
    public List<PortalTotal> portalTotals() {
        SQLiteDatabase db = getReadableDatabase();
        java.util.LinkedHashMap<String, PortalTotal> map = new java.util.LinkedHashMap<>();

        try (Cursor c = db.rawQuery("SELECT COALESCE(portal_name, ''), COUNT(*) FROM "
                + TABLE_RECORD + " GROUP BY COALESCE(portal_name, '')", null)) {
            while (c.moveToNext()) {
                PortalTotal t = new PortalTotal(c.getString(0));
                t.hacks = c.getInt(1);
                map.put(c.getString(0), t);
            }
        }
        String sql = "SELECT COALESCE(r.portal_name, ''), i.panel, COALESCE(SUM(i.quantity), 0) "
                + "FROM " + TABLE_ITEM + " i JOIN " + TABLE_RECORD + " r ON r.record_id = i.record_id "
                + "GROUP BY COALESCE(r.portal_name, ''), i.panel";
        try (Cursor c = db.rawQuery(sql, null)) {
            while (c.moveToNext()) {
                PortalTotal t = map.get(c.getString(0));
                if (t == null) {
                    t = new PortalTotal(c.getString(0));
                    map.put(c.getString(0), t);
                }
                if (PANEL_BONUS.equals(c.getString(1))) {
                    t.bonusQty += c.getInt(2);
                } else {
                    t.baseQty += c.getInt(2);
                }
            }
        }
        List<PortalTotal> out = new ArrayList<>(map.values());
        out.sort((a, b) -> Integer.compare(b.hacks, a.hacks));
        return out;
    }

    /** 按天聚合（最近的在前，最多 30 天）。 */
    public List<DayTotal> dailyTotals() {
        SQLiteDatabase db = getReadableDatabase();
        List<DayTotal> out = new ArrayList<>();
        String sql = "SELECT strftime('%Y-%m-%d', started_at_utc / 1000, 'unixepoch', 'localtime') AS day, "
                + "COUNT(*), SUM(failed) FROM " + TABLE_RECORD
                + " GROUP BY day ORDER BY day DESC LIMIT 30";
        try (Cursor c = db.rawQuery(sql, null)) {
            while (c.moveToNext()) {
                out.add(new DayTotal(c.getString(0), c.getInt(1), c.getInt(2)));
            }
        }
        return out;
    }

    /** 全部记录，**按时间正序**（CSV 规范要求按时间排序）。 */
    public List<HackRecord> queryAll() {
        SQLiteDatabase db = getReadableDatabase();
        List<HackRecord> out = new ArrayList<>();
        try (Cursor c = db.query(TABLE_RECORD, null, null, null, null, null, "started_at_utc ASC", null)) {
            while (c.moveToNext()) {
                out.add(readRecord(c));
            }
        }
        for (HackRecord r : out) {
            loadItems(db, r);
        }
        return out;
    }

    /** 失败原因分布（M2-D）。 */
    public static final class FailTotal {
        public final String reason;
        public final int count;

        FailTotal(String reason, int count) {
            this.reason = reason;
            this.count = count;
        }

        @Override
        public String toString() {
            return reason + "：" + count + " 次";
        }
    }

    /** 失败 hack 的原因分布（按次数降序）。 */
    public List<FailTotal> failReasonTotals() {
        SQLiteDatabase db = getReadableDatabase();
        List<FailTotal> out = new ArrayList<>();
        String sql = "SELECT COALESCE(NULLIF(fail_reason, ''), '（未记录原因）'), COUNT(*) FROM "
                + TABLE_RECORD + " WHERE failed = 1 GROUP BY 1 ORDER BY COUNT(*) DESC";
        try (Cursor c = db.rawQuery(sql, null)) {
            while (c.moveToNext()) {
                out.add(new FailTotal(c.getString(0), c.getInt(1)));
            }
        }
        return out;
    }

    /** 删除早于 {@code days} 天的记录（对应设置里的「数据保留天数」）。0 或负数=不删。 */
    public int purgeOlderThan(int days) {
        if (days <= 0) {
            return 0;
        }
        long cutoff = System.currentTimeMillis() - days * 86_400_000L;
        return getWritableDatabase().delete(TABLE_RECORD, "started_at_utc < ?",
                new String[]{String.valueOf(cutoff)});
    }

    private static int scalarInt(SQLiteDatabase db, String sql, String[] args) {
        try (Cursor c = db.rawQuery(sql, args)) {
            return c.moveToFirst() ? c.getInt(0) : 0;
        }
    }

    // ------------------------------------------------------------------
    // 小工具
    // ------------------------------------------------------------------

    /** 物品累计行。 */
    public static final class ItemTotal {
        public final String item;
        public final int level;
        public final int quantity;
        public final int rows;

        ItemTotal(String item, int level, int quantity, int rows) {
            this.item = item;
            this.level = level;
            this.quantity = quantity;
            this.rows = rows;
        }

        @Override
        public String toString() {
            return item + (level > 0 ? " L" + level : "") + "  ×" + quantity;
        }
    }

    private static boolean exists(SQLiteDatabase db, String recordId) {
        try (Cursor c = db.rawQuery("SELECT 1 FROM " + TABLE_RECORD + " WHERE record_id = ? LIMIT 1",
                new String[]{recordId})) {
            return c.moveToFirst();
        }
    }

    /** 已存在记录的 {@code command_mode}；不存在返回 null。 */
    private static String existingCommandMode(SQLiteDatabase db, String recordId) {
        try (Cursor c = db.rawQuery("SELECT command_mode FROM " + TABLE_RECORD
                + " WHERE record_id = ? LIMIT 1", new String[]{recordId})) {
            return c.moveToFirst() ? c.getString(0) : null;
        }
    }

    private static PanelParser.HackMode parseMode(String s) {
        if (s == null) {
            return PanelParser.HackMode.UNKNOWN;
        }
        try {
            return PanelParser.HackMode.valueOf(s);
        } catch (IllegalArgumentException e) {
            // DRONE_MANUAL / ONSITE_MANUAL 也归到对应模式
            if (s.startsWith("DRONE")) {
                return PanelParser.HackMode.DRONE;
            }
            return PanelParser.HackMode.UNKNOWN;
        }
    }

    private static int levelToInt(String level) {
        if (level == null || level.length() < 2) {
            return 0;
        }
        try {
            return Integer.parseInt(level.substring(1));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static int countToInt(String count) {
        if (count == null || count.length() < 2) {
            return 0;
        }
        try {
            return Integer.parseInt(count.substring(1));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static int utcOffsetMinutes(long epochMs) {
        return java.util.TimeZone.getDefault().getOffset(epochMs) / 60_000;
    }

    private static String emptyToNull(String s) {
        return (s == null || s.isEmpty()) ? null : s;
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }
}
