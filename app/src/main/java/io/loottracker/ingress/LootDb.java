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
    public static final int DB_VERSION = 1;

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
                + "source_app_version TEXT"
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
        // 目前只有 v1。加版本时在这里写逐版迁移；不要在升级时静默清库。
        if (oldVersion < 1) {
            onCreate(db);
        }
    }

    // ------------------------------------------------------------------
    // 写入
    // ------------------------------------------------------------------

    /**
     * 在一个事务里保存一次采集会话的归组结果。
     *
     * @return 实际新增的记录条数（已存在的 {@code record_id} 会被跳过，便于重复归组时幂等）
     */
    public int saveSession(List<HackRecord> records) {
        if (records == null || records.isEmpty()) {
            return 0;
        }
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        int inserted = 0;
        try {
            for (HackRecord r : records) {
                if (insertRecord(db, r)) {
                    inserted++;
                }
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        return inserted;
    }

    private boolean insertRecord(SQLiteDatabase db, HackRecord r) {
        String id = r.recordId();
        if (exists(db, id)) {
            return false;
        }
        ContentValues cv = new ContentValues();
        cv.put("record_id", id);
        cv.put("kind", r.kind == HackRecord.Kind.DROP ? "drop" : "hack");
        cv.put("command_mode", r.sqlCommandMode());
        cv.put("time_basis", r.kind == HackRecord.Kind.DROP ? "drop_closed" : "hack_first_seen");
        cv.put("started_at_utc", r.startedAtMs);
        cv.put("closed_at_utc", r.closedAtMs > 0 ? r.closedAtMs : null);
        cv.put("utc_offset_minutes", utcOffsetMinutes(r.startedAtMs));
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
        cv.put("source_app_version", "0.1.0-m0");
        db.insertOrThrow(TABLE_RECORD, null, cv);

        int seq = 0;
        seq = insertItems(db, id, PANEL_PORTAL, r.baseItems, seq);
        insertItems(db, id, PANEL_BONUS, r.bonusItems, seq);
        return true;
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
        r._recordId = c.getString(c.getColumnIndexOrThrow("record_id"));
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
