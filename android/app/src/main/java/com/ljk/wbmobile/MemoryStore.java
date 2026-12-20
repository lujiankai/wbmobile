package com.ljk.wbmobile;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;

/**
 * 智能记忆的本机权威数据源（SQLite）。
 *
 * 设计要点（对应开发交接书第 4~5 节）：
 *   · memories 主表 + revisions 历史 + session_memory（会话/上下文代次/注入状态）+ usage_events（只存用量数字）；
 *   · owner_id 是本地哈希映射，不存昵称/手机号/令牌；识别不到账号（owner 为空）时一律不查、不注入；
 *   · 项目严格按显式选择的 project_id 过滤；未选项目只查本账号通用（scope=user）记录；
 *   · 同一范围同一事实键（fact_key）只允许一个有效版本（唯一索引 + 事务）；
 *   · 所有写操作校验业务结果（返回 ok 与真实受影响行数），删除进回收站，可恢复/彻底删除；
 *   · 旧版 Markdown 只读扫描、按来源+内容哈希去重导入，保留原文件。
 *
 * 入口只有 {@link #handle(Context, String, String)} 一个：Flutter 侧走 MethodChannel 'memCall'，
 * args/返回值都是 JSON 字符串，方便单测与日志脱敏。
 */
final class MemoryStore {
    private static final String DB_NAME = "wb_memory.db";
    private static final int DB_VER = 5;

    private static final String[] DDL = {
            "CREATE TABLE IF NOT EXISTS memories ("
                    + "id TEXT PRIMARY KEY, owner_id TEXT NOT NULL, scope TEXT NOT NULL DEFAULT 'user',"
                    + "project_id TEXT NOT NULL DEFAULT '', type TEXT NOT NULL DEFAULT 'pref',"
                    + "fact_key TEXT NOT NULL DEFAULT '', summary TEXT NOT NULL, body TEXT NOT NULL DEFAULT '',"
                    + "tags TEXT NOT NULL DEFAULT '', app_package TEXT NOT NULL DEFAULT '', app_version TEXT NOT NULL DEFAULT '',"
                    + "source_session TEXT NOT NULL DEFAULT '', source_turn TEXT NOT NULL DEFAULT '', source TEXT NOT NULL DEFAULT 'manual',"
                    + "state TEXT NOT NULL DEFAULT 'active', pinned INTEGER NOT NULL DEFAULT 0, revision INTEGER NOT NULL DEFAULT 1,"
                    + "success_count INTEGER NOT NULL DEFAULT 0, fail_count INTEGER NOT NULL DEFAULT 0, use_count INTEGER NOT NULL DEFAULT 0,"
                    + "created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL, expires_at INTEGER, last_used_at INTEGER, deleted_at INTEGER,"
                    + "candidate_reason TEXT NOT NULL DEFAULT '', evidence TEXT NOT NULL DEFAULT '', goal TEXT NOT NULL DEFAULT '',"
                    + "preconditions TEXT NOT NULL DEFAULT '', steps TEXT NOT NULL DEFAULT '', success_criteria TEXT NOT NULL DEFAULT '',"
                    + "review_note TEXT NOT NULL DEFAULT '', last_verified_at INTEGER, share_body INTEGER NOT NULL DEFAULT 0)",
            "CREATE INDEX IF NOT EXISTS ix_mem_owner ON memories(owner_id, state)",
            "CREATE UNIQUE INDEX IF NOT EXISTS ux_mem_fact ON memories(owner_id, scope, project_id, fact_key) "
                    + "WHERE fact_key <> '' AND state <> 'trashed'",
            "CREATE TABLE IF NOT EXISTS revisions (id INTEGER PRIMARY KEY AUTOINCREMENT, memory_id TEXT NOT NULL,"
                    + "revision INTEGER NOT NULL, snapshot TEXT NOT NULL, reason TEXT NOT NULL DEFAULT '', changed_at INTEGER NOT NULL)",
            "CREATE INDEX IF NOT EXISTS ix_rev_mem ON revisions(memory_id)",
            "CREATE TABLE IF NOT EXISTS session_memory (id INTEGER PRIMARY KEY AUTOINCREMENT, session_id TEXT NOT NULL,"
                    + "owner_id TEXT NOT NULL, project_id TEXT NOT NULL DEFAULT '', context_gen INTEGER NOT NULL DEFAULT 0,"
                    + "memory_id TEXT NOT NULL, revision INTEGER NOT NULL, state TEXT NOT NULL, token_est INTEGER NOT NULL DEFAULT 0,"
            + "turn_id TEXT NOT NULL DEFAULT '', created_at INTEGER NOT NULL, fragment TEXT NOT NULL DEFAULT '',"
            + "UNIQUE(session_id, context_gen, memory_id, revision, fragment))",
            "CREATE INDEX IF NOT EXISTS ix_sm_session ON session_memory(session_id, context_gen)",
            "CREATE TABLE IF NOT EXISTS usage_events (id INTEGER PRIMARY KEY AUTOINCREMENT, anon TEXT NOT NULL,"
                    + "owner_id TEXT NOT NULL DEFAULT '', project_id TEXT NOT NULL DEFAULT '', session_id TEXT NOT NULL DEFAULT '',"
                    + "turn_id TEXT NOT NULL, memory_id TEXT NOT NULL DEFAULT '', memory_rev INTEGER NOT NULL DEFAULT 0,"
                    + "model TEXT NOT NULL DEFAULT '', tokens INTEGER NOT NULL DEFAULT 0, kind TEXT NOT NULL DEFAULT 'injected',"
                    + "created_at INTEGER NOT NULL, UNIQUE(turn_id, memory_id, kind))",
            "CREATE TABLE IF NOT EXISTS session_scope (session_id TEXT PRIMARY KEY, owner_id TEXT NOT NULL DEFAULT '',"
                    + "project_id TEXT NOT NULL DEFAULT '', context_gen INTEGER NOT NULL DEFAULT 0,"
                    + "appended_tokens INTEGER NOT NULL DEFAULT 0, last_query TEXT NOT NULL DEFAULT '', updated_at INTEGER NOT NULL)",
            "CREATE TABLE IF NOT EXISTS projects (id TEXT PRIMARY KEY, owner_id TEXT NOT NULL, name TEXT NOT NULL, created_at INTEGER NOT NULL)",
            "CREATE INDEX IF NOT EXISTS ix_proj_owner ON projects(owner_id)",
            "CREATE TABLE IF NOT EXISTS import_log (id INTEGER PRIMARY KEY AUTOINCREMENT, source_path TEXT NOT NULL,"
                    + "content_hash TEXT NOT NULL, memory_id TEXT NOT NULL, imported_at INTEGER NOT NULL,"
            + "owner_id TEXT NOT NULL, UNIQUE(owner_id, source_path, content_hash))",
            // 自动学习：跨会话的「重复偏好」计数信号（只存规整后的哈希 + 用户原话样本）
            "CREATE TABLE IF NOT EXISTS learn_signals (sig TEXT PRIMARY KEY, owner_id TEXT NOT NULL,"
                    + "sample TEXT NOT NULL DEFAULT '', hits INTEGER NOT NULL DEFAULT 0,"
                    + "first_at INTEGER NOT NULL, last_at INTEGER NOT NULL)"
    };

    /** v1 → v2：自动学习/经验字段（ADD COLUMN 逐条 try，重复执行无副作用）。 */
    private static final String[] V2_COLUMNS = {
            "candidate_reason TEXT NOT NULL DEFAULT ''",
            "evidence TEXT NOT NULL DEFAULT ''",
            "goal TEXT NOT NULL DEFAULT ''",
            "preconditions TEXT NOT NULL DEFAULT ''",
            "steps TEXT NOT NULL DEFAULT ''",
            "success_criteria TEXT NOT NULL DEFAULT ''",
            "review_note TEXT NOT NULL DEFAULT ''",
            "last_verified_at INTEGER"
    };

    private final Context app;
    private final Helper helper;

    private MemoryStore(Context ctx) {
        this.app = ctx.getApplicationContext();
        this.helper = new Helper(this.app);
    }

    private static final class Helper extends SQLiteOpenHelper {
        Helper(Context ctx) {
            super(ctx, DB_NAME, null, DB_VER);
        }

        @Override
        public void onCreate(SQLiteDatabase db) {
            for (String sql : DDL) db.execSQL(sql);
        }

        @Override
        public void onUpgrade(SQLiteDatabase db, int oldV, int newV) {
            if (oldV < 2) {
                Set<String> present = new HashSet<>();
                try (Cursor c = db.rawQuery("PRAGMA table_info(memories)", null)) {
                    while (c.moveToNext()) present.add(c.getString(1));
                }
                for (String col : V2_COLUMNS) {
                    if (!present.contains(col.split(" ")[0])) db.execSQL("ALTER TABLE memories ADD COLUMN " + col);
                }
                db.execSQL("CREATE TABLE IF NOT EXISTS learn_signals (sig TEXT PRIMARY KEY, owner_id TEXT NOT NULL,"
                        + " sample TEXT NOT NULL DEFAULT '', hits INTEGER NOT NULL DEFAULT 0,"
                        + " first_at INTEGER NOT NULL, last_at INTEGER NOT NULL)");
            }
            if (oldV < 5) {
                // Existing notes explicitly promised local-only bodies. Only imported Markdown
                // was previously eligible for excerpts. No change to the original files.
                db.execSQL("ALTER TABLE memories ADD COLUMN share_body INTEGER NOT NULL DEFAULT 0");
                db.execSQL("UPDATE memories SET share_body=1 WHERE source='legacy'");
            }
            if (oldV < 4) {
                // 在 SQLiteOpenHelper 的升级事务内替换唯一索引，旧引用保留空片段标识。
                db.execSQL("DROP INDEX IF EXISTS ix_sm_session");
                db.execSQL("ALTER TABLE session_memory RENAME TO session_memory_old");
                if (oldV < 3) db.execSQL("ALTER TABLE import_log RENAME TO import_log_old");
                onCreate(db);
                String cols = "id,session_id,owner_id,project_id,context_gen,memory_id,revision,state,token_est,turn_id,created_at";
                db.execSQL("INSERT INTO session_memory(" + cols + ") SELECT " + cols + " FROM session_memory_old");
                db.execSQL("DROP TABLE session_memory_old");
                if (oldV < 3) {
                    db.execSQL("INSERT INTO import_log(source_path,content_hash,memory_id,imported_at,owner_id)"
                            + " SELECT l.source_path,l.content_hash,l.memory_id,l.imported_at,m.owner_id"
                            + " FROM import_log_old l JOIN memories m ON m.id=l.memory_id");
                    db.execSQL("DROP TABLE import_log_old");
                    db.execSQL("UPDATE session_scope SET last_query=''");
                    db.execSQL("DELETE FROM learn_signals");
                }
            }
        }
    }

    // ================================================================== 入口

    static synchronized String handle(Context ctx, String op, String argsJson) throws Exception {
        JSONObject args;
        try {
            args = argsJson == null || argsJson.isEmpty() ? new JSONObject() : new JSONObject(argsJson);
        } catch (Exception e) {
            args = new JSONObject();
        }
        MemoryStore store = new MemoryStore(ctx);
        try {
            switch (op == null ? "" : op) {
                case "ownerId": return ownerId(args).toString();
                case "receipt": return store.receipt(args).toString();
                case "preview": return store.preview(args).toString();
                case "commit": return store.commit(args).toString();
                case "rollback": return store.rollback(args).toString();
                case "compacted": return store.compacted(args).toString();
                case "checkSession": return store.checkSession(args).toString();
                case "sessionProject": return store.sessionProject(args).toString();
                case "setProject": return store.setProject(args).toString();
                case "projects": return store.projects(args).toString();
                case "createProject": return store.createProject(args).toString();
                case "list": return store.list(args).toString();
                case "get": return store.get(args).toString();
                case "save": return store.save(args).toString();
                case "learn": return store.learn(args).toString();
                case "reject": return store.reject(args).toString();
                case "verifyExp": return store.verifyExp(args).toString();
                case "pin": return store.pin(args).toString();
                case "state": return store.setState(args).toString();
                case "trash": return store.trash(args).toString();
                case "restore": return store.restore(args).toString();
                case "purge": return store.purge(args).toString();
                case "stats": return store.stats(args).toString();
                case "legacyScan": return store.legacyScan(args).toString();
                case "legacyImport": return store.legacyImport(args).toString();
                case "export": return store.exportAll(args).toString();
                default: return err("未知操作：" + op).toString();
            }
        } finally {
            try {
                store.helper.close();
            } catch (Throwable ignored) {
            }
        }
    }

    // ================================================================== owner

    /** 账号稳定本地映射：只存哈希，不存原始 uid/昵称/手机号/令牌。 */
    static JSONObject ownerId(JSONObject args) throws Exception {
        String uid = str(args, "uid", "").trim();
        JSONObject out = new JSONObject();
        out.put("owner", uid.isEmpty() ? "" : "u_" + sha256("wbmem|" + uid).substring(0, 16));
        return out;
    }

    // ================================================================== 会话 / 项目

    private static boolean ensureSession(SQLiteDatabase db, String sid, String owner) {
        if (sid.isEmpty() || owner.isEmpty()) return false;
        db.execSQL("INSERT OR IGNORE INTO session_scope(session_id,owner_id,updated_at) VALUES(?,?,?)",
                new Object[]{sid, owner, System.currentTimeMillis()});
        try (Cursor c = db.rawQuery("SELECT owner_id FROM session_scope WHERE session_id=?", new String[]{sid})) {
            return c.moveToFirst() && owner.equals(c.getString(0));
        }
    }

    private static boolean matchesScope(SQLiteDatabase db, String sid, String owner, String project) {
        try (Cursor c = db.rawQuery("SELECT 1 FROM session_scope WHERE session_id=? AND owner_id=? AND project_id=?",
                new String[]{sid, owner, project})) {
            return c.moveToFirst();
        }
    }

    // Keep private bodies and stale summaries out of the UI activity log.
    private JSONObject receipt(JSONObject args) throws Exception {
        String owner = str(args, "owner", "");
        String sid = str(args, "sessionId", "");
        String project = str(args, "projectId", "");
        String turn = str(args, "turnId", "");
        SQLiteDatabase db = helper.getReadableDatabase();
        if (owner.isEmpty() || sid.isEmpty() || !turn.matches("t_[0-9]+")
                || !matchesScope(db, sid, owner, project)) return err("记忆范围不符");
        JSONArray items = new JSONArray();
        int total = 0;
        String prefix = turn + ":tool:";
        try (Cursor c = db.rawQuery("SELECT kind,tokens,memory_id,memory_rev FROM usage_events"
                + " WHERE owner_id=? AND session_id=? AND project_id=?"
                + " AND (turn_id=? OR substr(turn_id,1,length(?))=?) ORDER BY id",
                new String[]{owner, sid, project, turn, prefix, prefix})) {
            while (c.moveToNext()) {
                total += c.getInt(1);
                items.put(receiptRow(db, owner, project, c.getString(2), c.getInt(3), c.getString(0)));
            }
        }
        JSONArray skipped = args.optJSONArray("omitted");
        if (skipped != null) {
            for (int i = 0; i < Math.min(10, skipped.length()); i++) {
                JSONObject ref = skipped.optJSONObject(i);
                if (ref != null) items.put(receiptRow(db, owner, project, ref.optString("id"),
                        ref.optInt("revision"), "omitted"));
            }
        }
        int pending = 0;
        try (Cursor c = db.rawQuery("SELECT COUNT(*) FROM memories WHERE owner_id=? AND project_id=?"
                + " AND source_session=? AND source_turn=? AND state='pending'",
                new String[]{owner, project, sid, turn})) {
            if (c.moveToFirst()) pending = c.getInt(0);
        }
        return new JSONObject().put("items", items).put("tokens", total).put("pending", pending);
    }

    private static JSONObject receiptRow(SQLiteDatabase db, String owner, String project, String id,
                                         int revision, String kind) throws Exception {
        JSONObject row = new JSONObject().put("kind", kind);
        try (Cursor c = db.rawQuery("SELECT summary FROM memories WHERE owner_id=? AND id=? AND revision=?"
                + " AND (project_id='' OR project_id=?) AND state='active'"
                + " AND (expires_at IS NULL OR expires_at=0 OR expires_at>?)",
                new String[]{owner, id, String.valueOf(revision), project, String.valueOf(System.currentTimeMillis())})) {
            if (c.moveToFirst()) row.put("summary", c.getString(0));
        }
        return row;
    }

    private JSONObject checkSession(JSONObject args) throws Exception {
        String owner = str(args, "owner", "");
        String sid = str(args, "sessionId", "");
        if (owner.isEmpty() || sid.isEmpty()) return err("缺少账号或会话");
        try (Cursor c = helper.getReadableDatabase().rawQuery(
                "SELECT owner_id FROM session_scope WHERE session_id=?", new String[]{sid})) {
            return new JSONObject().put("ok", !c.moveToFirst() || owner.equals(c.getString(0)));
        }
    }

    private JSONObject sessionProject(JSONObject args) throws Exception {
        String owner = str(args, "owner", "");
        String sessionId = str(args, "sessionId", "");
        JSONObject out = new JSONObject();
        JSONArray projects = new JSONArray();
        JSONObject row = new JSONObject();
        row.put("projectId", "");
        row.put("projectName", "");
        row.put("projects", projects);
        if (owner.isEmpty()) return row;
        SQLiteDatabase db = helper.getWritableDatabase();
        List<String[]> ps = loadProjects(db, owner);
        for (String[] p : ps) projects.put(new JSONObject().put("id", p[0]).put("name", p[1]));
        if (sessionId.isEmpty()) return row;
        if (!ensureSession(db, sessionId, owner)) return err("这个会话属于其他账号，请新建会话");
        Cursor c = db.rawQuery("SELECT project_id FROM session_scope WHERE session_id=? AND owner_id=?", new String[]{sessionId, owner});
        String pid = "";
        try {
            if (c.moveToFirst()) pid = c.getString(0) == null ? "" : c.getString(0);
        } finally {
            c.close();
        }
        if (!pid.isEmpty() && !projectBelongs(db, owner, pid)) pid = "";
        row.put("projectId", pid);
        for (String[] p : ps) {
            if (p[0].equals(pid)) {
                row.put("projectName", p[1]);
                break;
            }
        }
        return row;
    }

    private JSONObject setProject(JSONObject args) throws Exception {
        String owner = str(args, "owner", "");
        String sessionId = str(args, "sessionId", "");
        String projectId = str(args, "projectId", "");
        if (owner.isEmpty() || sessionId.isEmpty()) return err("缺少账号或会话");
        SQLiteDatabase db = helper.getWritableDatabase();
        if (!projectId.isEmpty() && !projectBelongs(db, owner, projectId)) return err("项目不存在或不属于当前账号");
        db.beginTransaction();
        try {
            if (!ensureSession(db, sessionId, owner)) return err("这个会话属于其他账号，请新建会话");
            if (!matchesScope(db, sessionId, owner, projectId)) {
                // 旧上下文不能撤回，已有项目或已引用过记忆的会话不能就地换项目。
                try (Cursor c = db.rawQuery("SELECT 1 FROM session_scope s WHERE session_id=? AND "
                        + "(project_id<>'' OR EXISTS(SELECT 1 FROM session_memory WHERE session_id=s.session_id))",
                        new String[]{sessionId})) {
                    if (c.moveToFirst()) return err("此会话已有项目或引用记录，请新建会话后选择项目");
                }
            }
            ContentValues cv = new ContentValues();
            cv.put("project_id", projectId);
            cv.put("updated_at", System.currentTimeMillis());
            int n = db.update("session_scope", cv, "session_id=? AND owner_id=?", new String[]{sessionId, owner});
            if (n != 1) return err("会话不存在");
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("projectId", projectId);
        return out;
    }

    private static List<String[]> loadProjects(SQLiteDatabase db, String owner) {
        List<String[]> out = new ArrayList<>();
        Cursor c = db.rawQuery("SELECT id, name FROM projects WHERE owner_id=? ORDER BY created_at ASC", new String[]{owner});
        try {
            while (c.moveToNext()) out.add(new String[]{c.getString(0), c.getString(1)});
        } finally {
            c.close();
        }
        return out;
    }

    private static boolean projectBelongs(SQLiteDatabase db, String owner, String projectId) {
        Cursor c = db.rawQuery("SELECT 1 FROM projects WHERE id=? AND owner_id=? LIMIT 1", new String[]{projectId, owner});
        try {
            return c.moveToFirst();
        } finally {
            c.close();
        }
    }

    private JSONObject projects(JSONObject args) throws Exception {
        String owner = str(args, "owner", "");
        JSONArray items = new JSONArray();
        if (!owner.isEmpty()) {
            for (String[] p : loadProjects(helper.getReadableDatabase(), owner)) {
                items.put(new JSONObject().put("id", p[0]).put("name", p[1]));
            }
        }
        return new JSONObject().put("items", items);
    }

    private JSONObject createProject(JSONObject args) throws Exception {
        String owner = str(args, "owner", "");
        String name = str(args, "name", "").trim();
        if (owner.isEmpty()) return err("未识别账号");
        if (name.isEmpty()) return err("项目名不能为空");
        if (name.length() > 40) name = name.substring(0, 40);
        SQLiteDatabase db = helper.getWritableDatabase();
        Cursor c = db.rawQuery("SELECT id FROM projects WHERE owner_id=? AND name=?", new String[]{owner, name});
        try {
            if (c.moveToFirst()) {
                return new JSONObject().put("ok", true).put("id", c.getString(0)).put("name", name);
            }
        } finally {
            c.close();
        }
        String id = "p_" + uuid();
        long now = System.currentTimeMillis();
        db.execSQL("INSERT INTO projects(id, owner_id, name, created_at) VALUES(?,?,?,?)", new Object[]{id, owner, name, now});
        return new JSONObject().put("ok", true).put("id", id).put("name", name);
    }

    // ================================================================== 预览 / 提交注入

    private JSONObject preview(JSONObject args) throws Exception {
        String owner = str(args, "owner", "");
        String sessionId = str(args, "sessionId", "");
        String projectId = str(args, "projectId", "");
        String input = str(args, "input", "");
        JSONObject out = emptyPreview(0);
        if (owner.isEmpty() || sessionId.isEmpty() || input.trim().isEmpty() || PromptParts.isCommand(input)
                || MemoryGuard.excludeTurn(input)) return out;
        long now = System.currentTimeMillis();
        SQLiteDatabase db = helper.getWritableDatabase();
        if (!matchesScope(db, sessionId, owner, projectId)) return out;

        long gen = 0, appended = 0;
        String lastQuery = str(args, "lastQuery", "");
        if (MemoryGuard.excludeTurn(lastQuery)) lastQuery = "";
        if (!sessionId.isEmpty()) {
            Cursor c = db.rawQuery("SELECT context_gen, appended_tokens FROM session_scope WHERE session_id=? AND owner_id=?",
                    new String[]{sessionId, owner});
            try {
                if (c.moveToFirst()) {
                    gen = c.getLong(0);
                    appended = c.getLong(1);
                }
            } finally {
                c.close();
            }
        }

        Map<String, Integer> injected = loadInjected(db, sessionId, gen);

        List<MemoryRanking.Item> items = loadActive(db, owner, now);
        MemoryRanking.Req req = new MemoryRanking.Req();
        req.input = input;
        req.projectId = projectId;
        req.lastQuery = lastQuery;
        req.experienceId = str(args, "experienceId", "");
        req.now = now;
        req.injected = injected;
        req.remaining = Math.max(0, MemoryRanking.HARD_BUDGET - (int) appended);
        JSONArray repeat = args.optJSONArray("repeat");
        if (repeat != null) {
            for (int i = 0; i < repeat.length(); i++) req.repeat.add(repeat.optString(i, ""));
        }
        JSONArray excluded = args.optJSONArray("excluded");
        if (excluded != null) {
            for (int i = 0; i < excluded.length(); i++) {
                String id = excluded.optString(i, "");
                if (!id.isEmpty()) req.excluded.add(id);
            }
        }
        MemoryRanking.Result res = MemoryRanking.select(items, req);
        out = emptyPreview(gen);
        out.put("eligible", true);
        out.put("remaining", req.remaining);
        out.put("appended", appended);
        JSONArray arr = new JSONArray();
        for (MemoryRanking.Pick p : res.picks) {
            arr.put(pickJson(p));
        }
        out.put("items", arr);
        JSONArray previous = new JSONArray();
        for (MemoryRanking.Pick p : res.previous) {
            if (previous.length() == 10) break;
            // 单独再次引用时，说明和包装也要计入预算。
            int needed = MemoryRanking.estimateTokens(
                    MemoryRanking.buildBlock(java.util.Collections.singletonList(p.line)));
            previous.put(pickJson(p).put("requiredTokens", needed));
        }
        out.put("previous", previous);
        out.put("totalTokens", res.totalTokens);
        out.put("block", res.block);
        JSONArray dropped = new JSONArray();
        for (String[] d : res.dropped) dropped.put(new JSONObject().put("id", d[0]).put("why", d[1]));
        out.put("dropped", dropped);
        return out;
    }

    private static JSONObject emptyPreview(long gen) throws Exception {
        JSONObject out = new JSONObject();
        out.put("items", new JSONArray());
        out.put("totalTokens", 0);
        out.put("block", "");
        out.put("remaining", 0);
        out.put("appended", 0);
        out.put("gen", gen);
        out.put("dropped", new JSONArray());
        return out;
    }

    private static Map<String, Integer> loadInjected(SQLiteDatabase db, String sid, long gen) {
        Map<String, Integer> injected = new LinkedHashMap<>();
        try (Cursor c = db.rawQuery("SELECT memory_id, revision, fragment FROM session_memory"
                + " WHERE session_id=? AND context_gen=? AND state='injected' ORDER BY revision",
                new String[]{sid, String.valueOf(gen)})) {
            while (c.moveToNext()) {
                injected.put(MemoryRanking.injectionKey(c.getString(0), c.getString(2)), c.getInt(1));
            }
        }
        return injected;
    }

    private static JSONObject pickJson(MemoryRanking.Pick p) throws Exception {
        JSONObject o = new JSONObject();
        o.put("id", p.item.id);
        o.put("revision", p.item.revision);
        o.put("type", p.item.type);
        o.put("scope", p.item.scope);
        o.put("projectId", p.item.projectId);
        o.put("factKey", p.item.factKey);
        o.put("summary", p.summary);
        o.put("tokens", p.tokens);
        o.put("score", Math.round(p.score * 10.0) / 10.0);
        o.put("repeated", p.repeated);
        JSONArray rs = new JSONArray();
        for (String r : p.reasons) rs.put(r);
        o.put("reasons", rs);
        return o;
    }

    /**
     * 发送前冻结：按预览选中的 (id, revision) 重新核对一遍状态/版本/预算，
     * 通过后写 session_memory（同会话同上下文代次不重复）、usage_events（只存数字），
     * 并把累计追加 token 记到 session_scope 上（两次压缩之间合计不超过 1000）。
     */
    private JSONObject commit(JSONObject args) throws Exception {
        String owner = str(args, "owner", "");
        String sessionId = str(args, "sessionId", "");
        String projectId = str(args, "projectId", "");
        String turnId = str(args, "turnId", "");
        String model = str(args, "model", "");
        String input = str(args, "input", "");
        JSONArray items = args.optJSONArray("items");
        JSONObject out = new JSONObject();
        out.put("block", "");
        out.put("totalTokens", 0);
        out.put("items", new JSONArray());
        out.put("dropped", new JSONArray());
        if (input.trim().isEmpty() || PromptParts.isCommand(input) || MemoryGuard.excludeTurn(input)
                || owner.isEmpty() || sessionId.isEmpty() || turnId.isEmpty() || items == null || items.length() == 0) {
            return out;
        }
        long now = System.currentTimeMillis();
        SQLiteDatabase db = helper.getWritableDatabase();
        db.beginTransaction();
        try {
            if (!matchesScope(db, sessionId, owner, projectId)) return out;
            long gen = 0, appended = 0;
            String sessOwner = "";
            Cursor c = db.rawQuery("SELECT owner_id, context_gen, appended_tokens FROM session_scope WHERE session_id=?",
                    new String[]{sessionId});
            try {
                if (c.moveToFirst()) {
                    sessOwner = c.getString(0) == null ? "" : c.getString(0);
                    gen = c.getLong(1);
                    appended = c.getLong(2);
                }
            } finally {
                c.close();
            }
            if (!owner.equals(sessOwner) || args.optLong("gen", -1) != gen) {
                db.setTransactionSuccessful();
                return out;
            }
            Map<String, Integer> injected = loadInjected(db, sessionId, gen);
            Set<String> terms = MemoryRanking.queryTerms(input, str(args, "lastQuery", ""));

            int remaining = Math.max(0, MemoryRanking.HARD_BUDGET - (int) appended);
            int[] typeSpent = new int[5];
            List<MemoryRanking.Item> accepted = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            Set<String> repeats = new HashSet<>();
            List<String> lines = new ArrayList<>();
            JSONArray picked = new JSONArray();
            JSONArray dropped = new JSONArray();
            for (int i = 0; i < items.length(); i++) {
                JSONObject o = items.optJSONObject(i);
                if (o == null) continue;
                String id = o.optString("id", "");
                if (!seen.add(id)) continue;
                int rev = o.optInt("revision", -1);
                MemoryRanking.Item it = loadById(db, id);
                if (it == null) {
                    dropped.put(new JSONObject().put("id", id).put("why", "不存在"));
                    continue;
                }
                if (!owner.equals(it.ownerId)) {
                    dropped.put(new JSONObject().put("id", id).put("why", "账号不符"));
                    continue;
                }
                if (!"active".equals(it.state)) {
                    dropped.put(new JSONObject().put("id", id).put("why", "已停用或已删除"));
                    continue;
                }
                if (it.expiresAt > 0 && it.expiresAt <= now) {
                    dropped.put(new JSONObject().put("id", id).put("why", "已过期"));
                    continue;
                }
                if ("project".equals(it.scope)) {
                    if (projectId.isEmpty() || !projectId.equals(it.projectId)) {
                        dropped.put(new JSONObject().put("id", id).put("why", "项目范围不符"));
                        continue;
                    }
                } else if (!"user".equals(it.scope)) {
                    dropped.put(new JSONObject().put("id", id).put("why", "范围不明"));
                    continue;
                }
                if (it.revision != rev) {
                    dropped.put(new JSONObject().put("id", id).put("why", "版本已变"));
                    continue;
                }
                String selected = LegacyMemoryText.select(it, terms);
                if (selected == null) continue;
                String line = MemoryRanking.buildLine(it, selected);
                String key = MemoryRanking.injectionKey(it.id, LegacyMemoryText.fingerprint(it, line));
                Integer already = injected.get(key);
                boolean repeated = already != null && already == it.revision;
                if (repeated != o.optBoolean("repeat", false)) {
                    dropped.put(new JSONObject().put("id", id).put("why", "引用记录已变化"));
                    continue;
                }
                if (repeated) repeats.add(id);
                if (accepted.size() >= MemoryRanking.MAX_ITEMS) {
                    dropped.put(new JSONObject().put("id", id).put("why", "超过 5 条上限"));
                    continue;
                }
                int tk = MemoryRanking.estimateTokens(line) + 1;
                int ti = typeIndex(it.type);
                if (typeSpent[ti] + tk > MemoryRanking.capOf(it.type)) {
                    dropped.put(new JSONObject().put("id", id).put("why", "分类预算不足"));
                    continue;
                }
                List<String> trial = new ArrayList<>(lines);
                trial.add(line);
                int trialTokens = MemoryRanking.estimateTokens(MemoryRanking.buildBlock(trial));
                if (trialTokens > remaining) {
                    dropped.put(new JSONObject().put("id", id).put("why", "预算不足"));
                    continue;
                }
                typeSpent[ti] += tk;
                accepted.add(it);
                injected.put(key, it.revision);
                lines.add(line);
                picked.put(new JSONObject().put("id", it.id).put("revision", it.revision).put("tokens", tk));
            }
            if (accepted.isEmpty()) {
                db.setTransactionSuccessful();
                return out;
            }
            String block = MemoryRanking.buildBlock(lines);
            int total = MemoryRanking.estimateTokens(block);
            String anon = sha256(sessionId + "|" + turnId).substring(0, 12);
            int remainingCost = total;
            for (int i = 0; i < accepted.size(); i++) {
                MemoryRanking.Item it = accepted.get(i);
                // Include the wrapper once so an aborted turn refunds the exact same estimate.
                int charge = i == accepted.size() - 1 ? remainingCost
                        : Math.min(remainingCost, picked.getJSONObject(i).getInt("tokens"));
                remainingCost -= charge;
                // 再次引用有独立的用量行，撤销本轮时不影响原来的去重记录。
                boolean repeated = repeats.contains(it.id);
                String kind = repeated ? "repeated" : "injected";
                String fragment = repeated ? "repeat:" + turnId : LegacyMemoryText.fingerprint(it, lines.get(i));
                recordUsage(db, sessionId, owner, projectId, gen, turnId, it, fragment, kind, kind,
                        charge, model, anon, now);
            }
            db.execSQL("UPDATE session_scope SET appended_tokens=appended_tokens+?, updated_at=? WHERE session_id=?",
                    new Object[]{total, now, sessionId});
            out.put("block", block);
            out.put("totalTokens", total);
            out.put("items", picked);
            out.put("dropped", dropped);
            db.setTransactionSuccessful();
            return out;
        } finally {
            db.endTransaction();
        }
    }

    private static void recordUsage(SQLiteDatabase db, String sessionId, String owner, String projectId,
                                    long gen, String turnId, MemoryRanking.Item it, String fragment,
                                    String state, String kind, int charge, String model, String anon, long now) {
        ContentValues sm = new ContentValues();
        sm.put("session_id", sessionId);
        sm.put("owner_id", owner);
        sm.put("project_id", projectId);
        sm.put("context_gen", gen);
        sm.put("memory_id", it.id);
        sm.put("revision", it.revision);
        sm.put("fragment", fragment);
        sm.put("state", state);
        sm.put("token_est", charge);
        sm.put("turn_id", turnId);
        sm.put("created_at", now);
        db.insertOrThrow("session_memory", null, sm);

        ContentValues ue = new ContentValues();
        ue.put("anon", anon);
        ue.put("owner_id", owner);
        ue.put("project_id", projectId);
        ue.put("session_id", sessionId);
        ue.put("turn_id", turnId);
        ue.put("memory_id", it.id);
        ue.put("memory_rev", it.revision);
        ue.put("model", model == null ? "" : model);
        ue.put("tokens", charge);
        ue.put("kind", kind);
        ue.put("created_at", now);
        db.insertOrThrow("usage_events", null, ue);

        db.execSQL("UPDATE memories SET use_count=use_count+1, last_used_at=? WHERE id=?", new Object[]{now, it.id});
    }

    /** MCP 查询与普通预览共用账号、项目、压缩代次和预算。没有通用数据库读写入口。 */
    static synchronized String tool(Context ctx, MemoryToolTurn turn, String name, String value,
                                    java.util.function.BooleanSupplier live) throws Exception {
        if (turn == null || !live.getAsBoolean()) return null;
        MemoryStore store = new MemoryStore(ctx);
        try {
            SQLiteDatabase db = store.helper.getWritableDatabase();
            db.beginTransaction();
            try {
                int remaining;
                try (Cursor c = db.rawQuery("SELECT appended_tokens FROM session_scope"
                        + " WHERE session_id=? AND owner_id=? AND project_id=? AND context_gen=?",
                        new String[]{turn.session, turn.owner, turn.project, String.valueOf(turn.gen)})) {
                    if (!c.moveToFirst()) return null;
                    remaining = Math.max(0, MemoryRanking.HARD_BUDGET - c.getInt(0));
                }
                long now = System.currentTimeMillis();
                String text;
                if ("suggest".equals(name)) {
                    MemoryLearn.Candidate candidate = turn.suggest(value);
                    if (candidate == null) return "只能建议本轮用户原话，每轮限一条，未保存。";
                    JSONObject out = insertCandidates(db, turn.owner, turn.session, turn.project, turn.turnId,
                            java.util.Collections.singletonList(candidate), now);
                    text = out.getJSONArray("created").length() == 0
                            ? "没有新增候选，可能已有相近记忆。"
                            : "已加入侧栏「记忆」的待确认列表，用户确认前不会生效。";
                } else {
                    MemoryToolTurn.Result response = turn.query(name, value, loadActive(db, turn.owner, now),
                            loadInjected(db, turn.session, turn.gen), remaining);
                    if (response.tokens > remaining) return "记忆预算不足。";
                    if (!response.hits.isEmpty()) {
                        String id = turn.chargeId();
                        String anon = sha256(turn.session + "|" + id).substring(0, 12);
                        boolean read = "read".equals(name);
                        int left = response.tokens;
                        for (int i = 0; i < response.hits.size(); i++) {
                            MemoryRanking.Pick p = response.hits.get(i);
                            int charge = left / (response.hits.size() - i);
                            left -= charge;
                            // 检索只给短提示，读取完整片段后才参与会话去重。
                            recordUsage(db, turn.session, turn.owner, turn.project, turn.gen, id, p.item,
                                    read ? LegacyMemoryText.fingerprint(p.item, p.line) : "search:" + id,
                                    read ? "injected" : "search", "tool_" + name, charge, "", anon, now);
                        }
                        db.execSQL("UPDATE session_scope SET appended_tokens=appended_tokens+?, updated_at=?"
                                + " WHERE session_id=?", new Object[]{response.tokens, now, turn.session});
                    }
                    text = response.text;
                }
                if (!live.getAsBoolean()) return null;
                db.setTransactionSuccessful();
                return text;
            } finally {
                db.endTransaction();
            }
        } finally {
            store.helper.close();
        }
    }

    /** 发送失败时回滚本轮记录（按轮次，避免重试重复计数）。 */
    private JSONObject rollback(JSONObject args) throws Exception {
        String sessionId = str(args, "sessionId", "");
        String turnId = str(args, "turnId", "");
        JSONObject out = new JSONObject();
        String owner = str(args, "owner", "");
        if (owner.isEmpty() || sessionId.isEmpty() || turnId.isEmpty()) return out.put("ok", false);
        SQLiteDatabase db = helper.getWritableDatabase();
        db.beginTransaction();
        try {
            String where = "owner_id=? AND session_id=? AND turn_id=?";
            String[] keys = {owner, sessionId, turnId};
            db.execSQL("UPDATE session_scope SET appended_tokens=MAX(0,appended_tokens-"
                    + "(SELECT COALESCE(SUM(token_est),0) FROM session_memory WHERE " + where
                    + " AND context_gen=session_scope.context_gen)) WHERE owner_id=? AND session_id=?",
                    new Object[]{owner, sessionId, turnId, owner, sessionId});
            int removed = db.delete("session_memory", where, keys);
            if (removed > 0) {
                db.execSQL("UPDATE memories SET use_count=MAX(0,use_count-1),"
                        + " last_used_at=(SELECT MAX(created_at) FROM session_memory WHERE memory_id=memories.id)"
                        + " WHERE owner_id=? AND id IN (SELECT memory_id FROM usage_events WHERE " + where + ")",
                        new Object[]{owner, owner, sessionId, turnId});
                db.delete("usage_events", where, keys);
            }
            db.setTransactionSuccessful();
            out.put("ok", true);
            out.put("removed", removed);
        } finally {
            db.endTransaction();
        }
        return out;
    }

    /** 确认压缩成功（收到 &lt;cb_summary&gt; 摘要）后调用：开新上下文代次、清零累计追加预算。 */
    private JSONObject compacted(JSONObject args) throws Exception {
        String sessionId = str(args, "sessionId", "");
        String owner = str(args, "owner", "");
        JSONObject out = new JSONObject();
        if (owner.isEmpty() || sessionId.isEmpty()) return err("缺少会话");
        SQLiteDatabase db = helper.getWritableDatabase();
        db.beginTransaction();
        try {
                db.execSQL("UPDATE session_scope SET context_gen=context_gen+1, appended_tokens=0, updated_at=? WHERE session_id=? AND owner_id=?",
                        new Object[]{System.currentTimeMillis(), sessionId, owner});
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        Cursor c = db.rawQuery("SELECT context_gen, appended_tokens FROM session_scope WHERE session_id=? AND owner_id=?", new String[]{sessionId, owner});
        try {
            if (c.moveToFirst()) {
                out.put("gen", c.getLong(0));
                out.put("appended", c.getLong(1));
            }
        } finally {
            c.close();
        }
        out.put("ok", true);
        return out;
    }

    // ================================================================== CRUD

    private JSONObject list(JSONObject args) throws Exception {
        String owner = str(args, "owner", "");
        String projectId = str(args, "projectId", "");
        String query = str(args, "query", "").trim();
        String type = str(args, "type", "all");
        String scopeFilter = str(args, "scope", "all"); // all | user | project | trash | pending | rejected
        JSONArray arr = new JSONArray();
        JSONObject out = new JSONObject();
        if (owner.isEmpty()) {
            return out.put("items", arr).put("total", 0).put("trashCount", 0).put("pendingCount", 0);
        }
        SQLiteDatabase db = helper.getReadableDatabase();
        boolean trash = "trash".equals(scopeFilter);
        boolean pending = "pending".equals(scopeFilter);   // 自动学习：待确认候选
        boolean rejected = "rejected".equals(scopeFilter); // 已忽略候选（默认不展示）
        Set<String> qterms = query.isEmpty() ? null : MemoryRanking.terms(query);
        String qlower = query.toLowerCase(Locale.ROOT);
        int trashCount = 0, pendingCount = 0;
        Cursor c = db.rawQuery("SELECT * FROM memories WHERE owner_id=? ORDER BY pinned DESC, updated_at DESC", new String[]{owner});
        try {
            while (c.moveToNext()) {
                MemoryRanking.Item it = itemOf(c);
                if ("trashed".equals(it.state)) {
                    trashCount++;
                    if (!trash) continue;
                } else if ("pending".equals(it.state)) {
                    pendingCount++;
                    if (!pending) continue;
                } else if ("rejected".equals(it.state)) {
                    if (!rejected) continue;
                } else if (trash || pending || rejected) {
                    continue;
                }
                if (!trash && !pending && !rejected) {
                    if ("user".equals(scopeFilter) && !"user".equals(it.scope)) continue;
                    if ("project".equals(scopeFilter)) {
                        if (!"project".equals(it.scope)) continue;
                        if (!projectId.isEmpty() && !projectId.equals(it.projectId)) continue;
                    }
                }
                if (!"all".equals(type) && !type.isEmpty() && !type.equals(it.type)) continue;
                if (qterms != null && !matchesQuery(it, qterms, qlower)) continue;
                arr.put(itemJson(it, true));
            }
        } finally {
            c.close();
        }
        out.put("items", arr);
        out.put("total", arr.length());
        out.put("trashCount", trashCount);
        out.put("pendingCount", pendingCount);
        return out;
    }

    private static boolean matchesQuery(MemoryRanking.Item it, Set<String> qterms, String qlower) {
        String hay = ((it.summary == null ? "" : it.summary) + "\n" + (it.tags == null ? "" : it.tags)
                + "\n" + (it.factKey == null ? "" : it.factKey) + "\n" + (it.body == null ? "" : it.body))
                .toLowerCase(Locale.ROOT);
        if (!qlower.isEmpty() && hay.contains(qlower)) return true;
        for (String t : qterms) {
            for (String v : MemoryRanking.variants(t)) {
                if (hay.contains(v)) return true;
            }
        }
        return false;
    }

    private JSONObject get(JSONObject args) throws Exception {
        String id = str(args, "id", "");
        JSONObject out = new JSONObject();
        SQLiteDatabase db = helper.getReadableDatabase();
        MemoryRanking.Item it = loadById(db, id);
        if (it == null || !it.ownerId.equals(str(args, "owner", ""))) return out.put("ok", false).put("error", "没有这条记忆");
        out.put("ok", true);
        out.put("item", itemJson(it, true));
        JSONArray revs = new JSONArray();
        Cursor c = db.rawQuery("SELECT revision, snapshot, reason, changed_at FROM revisions WHERE memory_id=? ORDER BY id DESC LIMIT 20",
                new String[]{id});
        try {
            while (c.moveToNext()) {
                JSONObject r = new JSONObject();
                r.put("revision", c.getInt(0));
                r.put("reason", c.getString(2) == null ? "" : c.getString(2));
                r.put("changedAt", c.getLong(3));
                String snap = c.getString(1);
                try {
                    r.put("summary", new JSONObject(snap).optString("summary", ""));
                } catch (Exception ignored) {
                }
                revs.put(r);
            }
        } finally {
            c.close();
        }
        out.put("revisions", revs);
        return out;
    }

    private JSONObject save(JSONObject args) throws Exception {
        String owner = str(args, "owner", "");
        String id = str(args, "id", "");
        String summary = str(args, "summary", "").trim();
        if (owner.isEmpty()) return err("未识别账号，不能保存记忆");
        if (summary.isEmpty()) return err("摘要不能为空");
        if (summary.length() > 400) summary = summary.substring(0, 400);
        String body = str(args, "body", "");
        String tags = str(args, "tags", "").trim();
        String type = str(args, "type", "pref");
        if (!isType(type)) type = "pref";
        String scope = str(args, "scope", "user");
        if (!"project".equals(scope)) scope = "user";
        String projectId = "project".equals(scope) ? str(args, "projectId", "") : "";
        String factKey = str(args, "factKey", "").trim();
        if (factKey.length() > 80) factKey = factKey.substring(0, 80);
        String appPackage = str(args, "appPackage", "").trim();
        String appVersion = str(args, "appVersion", "").trim();
        String source = str(args, "source", "manual");
        String sourceSession = str(args, "sourceSession", "");
        String sourceTurn = str(args, "sourceTurn", "");
        int pinned = args.optInt("pinned", 0) != 0 ? 1 : 0;
        long expiresAt = args.optLong("expiresAt", 0L);
        boolean force = args.optBoolean("force", false);
        String goal = str(args, "goal", "");
        String preconditions = str(args, "preconditions", "");
        String steps = str(args, "steps", "");
        String successCriteria = str(args, "successCriteria", "");
        boolean confirm = args.optBoolean("confirm", false);
        boolean shareBody = args.optBoolean("shareBody", false) && !"exp".equals(type);
        // 经验步骤不得长期依赖绝对点击坐标：入库前统一换成“按语义定位”
        if ("exp".equals(type) && steps != null && MemoryGuard.hasAbsoluteCoords(steps)) {
            steps = MemoryGuard.stripAbsoluteCoords(steps);
        }
        // 凭证、验证码、Cookie、令牌和敏感支付信息不得入库（手动保存也拦）
        if (MemoryGuard.looksSecret(summary + "\n" + body + "\n" + steps + "\n" + successCriteria + "\n" + tags + "\n" + factKey + "\n" + appPackage + "\n" + appVersion + "\n" + goal + "\n" + preconditions)) {
            return err("疑似包含凭证/验证码/令牌/卡号等敏感信息，记忆库不保存");
        }
        String reason = str(args, "reason", id.isEmpty() ? "create" : "edit");
        long now = System.currentTimeMillis();
        SQLiteDatabase db = helper.getWritableDatabase();
        if ("project".equals(scope) && (projectId.isEmpty() || !projectBelongs(db, owner, projectId))) {
            return err("项目范围必须选择当前账号下的项目");
        }
        db.beginTransaction();
        try {
            if (id.isEmpty()) {
                String conflictId = findFactConflict(db, owner, scope, projectId, factKey, "");
                if (conflictId != null && !force) {
                    db.setTransactionSuccessful();
                    JSONObject conf = loadById(db, conflictId) == null ? null : itemJson(loadById(db, conflictId), false);
                    return new JSONObject().put("ok", false).put("conflict", true)
                            .put("existingId", conflictId).put("existing", conf == null ? new JSONObject() : conf);
                }
                if (conflictId != null) {
                    // 覆盖同键旧值：旧版本进 revisions，版本号 +1
                    MemoryRanking.Item old = loadById(db, conflictId);
                    if (old == null) return err("旧版本读取失败");
                    if (!owner.equals(old.ownerId)) return err("账号不符");
                    writeRevision(db, old, "replace-same-key", now);
                    updateRow(db, old.id, summary, body, tags, type, appPackage, appVersion,
                            goal, preconditions, steps, successCriteria, pinned, expiresAt, now, old.revision + 1, shareBody);
                    db.setTransactionSuccessful();
                    return new JSONObject().put("ok", true).put("id", old.id).put("revision", old.revision + 1).put("updated", true);
                }
                String newId = "m_" + uuid();
                ContentValues cv = new ContentValues();
                cv.put("id", newId);
                cv.put("owner_id", owner);
                cv.put("scope", scope);
                cv.put("project_id", projectId);
                cv.put("type", type);
                cv.put("fact_key", factKey);
                cv.put("summary", summary);
                cv.put("body", body == null ? "" : body);
                cv.put("share_body", shareBody ? 1 : 0);
                cv.put("tags", tags == null ? "" : tags);
                cv.put("app_package", appPackage == null ? "" : appPackage);
                cv.put("app_version", appVersion == null ? "" : appVersion);
                cv.put("source_session", sourceSession == null ? "" : sourceSession);
                cv.put("source_turn", sourceTurn == null ? "" : sourceTurn);
                cv.put("source", source == null || source.isEmpty() ? "manual" : source);
                cv.put("state", "active");
                cv.put("goal", goal == null ? "" : goal);
                cv.put("preconditions", preconditions == null ? "" : preconditions);
                cv.put("steps", steps == null ? "" : steps);
                cv.put("success_criteria", successCriteria == null ? "" : successCriteria);
                cv.put("pinned", pinned);
                cv.put("revision", 1);
                cv.put("created_at", now);
                cv.put("updated_at", now);
                if (expiresAt > 0) cv.put("expires_at", expiresAt);
                long rowId = db.insertOrThrow("memories", null, cv);
                if (rowId < 0) return err("保存失败");
                ContentValues rv = new ContentValues();
                rv.put("memory_id", newId);
                rv.put("revision", 1);
                rv.put("snapshot", buildSnapshot(summary, body, tags, type, scope, projectId, factKey, stateStr("active", pinned)));
                rv.put("reason", reason);
                rv.put("changed_at", now);
                db.insertOrThrow("revisions", null, rv);
                db.setTransactionSuccessful();
                return new JSONObject().put("ok", true).put("id", newId).put("revision", 1);
            }
            MemoryRanking.Item old = loadById(db, id);
            if (old == null || !owner.equals(old.ownerId)) return err("记忆不存在");
                if (args.has("revision") && old.revision != args.optInt("revision", -1)) return err("此条记忆已被修改，请重新打开");
                if ("trashed".equals(old.state)) return err("回收站里的记忆请先恢复再编辑");
            if ("rejected".equals(old.state)) return err("该候选已忽略，不再编辑");
            String conflictId = findFactConflict(db, owner, scope, projectId, factKey, id);
            if (conflictId != null) {
                return err("这条事实键已被另一条记忆占用");
            }
            writeRevision(db, old, reason, now);
            updateRow(db, id, summary, body, tags, type, appPackage, appVersion,
                    goal, preconditions, steps, successCriteria, pinned, expiresAt, now, old.revision + 1, shareBody);
            // 允许改范围/键（来源不改，保留原 provenance）
            ContentValues sc = new ContentValues();
            sc.put("scope", scope);
            sc.put("project_id", projectId);
            sc.put("fact_key", factKey);
            if (confirm && "pending".equals(old.state)) {
                // 待确认候选：编辑后保存即视为确认转正
                sc.put("state", "active");
                sc.put("review_note", "");
            }
            db.update("memories", sc, "id=?", new String[]{id});
            db.setTransactionSuccessful();
            return new JSONObject().put("ok", true).put("id", id).put("revision", old.revision + 1);
        } catch (Exception e) {
            return err("保存失败：" + e.getMessage());
        } finally {
            db.endTransaction();
        }
    }

    private static String stateStr(String state, int pinned) {
        return state + "|" + pinned;
    }

    private void updateRow(SQLiteDatabase db, String id, String summary, String body, String tags, String type,
                           String appPackage, String appVersion, String goal, String preconditions,
                           String steps, String successCriteria, int pinned, long expiresAt, long now, int revision, boolean shareBody) {
        ContentValues cv = new ContentValues();
        cv.put("summary", summary);
        cv.put("body", body == null ? "" : body);
        cv.put("tags", tags == null ? "" : tags);
        cv.put("type", type);
        cv.put("app_package", appPackage == null ? "" : appPackage);
        cv.put("app_version", appVersion == null ? "" : appVersion);
        cv.put("goal", goal == null ? "" : goal);
        cv.put("preconditions", preconditions == null ? "" : preconditions);
        cv.put("steps", steps == null ? "" : steps);
        cv.put("success_criteria", successCriteria == null ? "" : successCriteria);
        cv.put("pinned", pinned);
        cv.put("revision", revision);
        cv.put("share_body", shareBody ? 1 : 0);
        cv.put("updated_at", now);
        if (expiresAt > 0) {
            cv.put("expires_at", expiresAt);
        } else {
            cv.putNull("expires_at");
        }
        db.update("memories", cv, "id=?", new String[]{id});
    }

    private void writeRevision(SQLiteDatabase db, MemoryRanking.Item old, String reason, long now) {
        ContentValues rv = new ContentValues();
        rv.put("memory_id", old.id);
        rv.put("revision", old.revision);
        rv.put("snapshot", buildSnapshot(old.summary, old.body, old.tags, old.type, old.scope, old.projectId, old.factKey, stateStr(old.state, old.pinned)));
        rv.put("reason", reason == null ? "" : reason);
        rv.put("changed_at", now);
        db.insert("revisions", null, rv);
    }

    private static String buildSnapshot(String summary, String body, String tags, String type, String scope,
                                        String projectId, String factKey, String statePinned) {
        try {
            return new JSONObject().put("summary", summary == null ? "" : summary)
                    .put("body", body == null ? "" : body).put("tags", tags == null ? "" : tags)
                    .put("type", type).put("scope", scope).put("projectId", projectId == null ? "" : projectId)
                    .put("factKey", factKey == null ? "" : factKey).put("state", statePinned).toString();
        } catch (Exception e) {
            return "{}";
        }
    }

    private static String findFactConflict(SQLiteDatabase db, String owner, String scope, String projectId,
                                           String factKey, String excludeId) {
        if (factKey == null || factKey.isEmpty()) return null;
        Cursor c = db.rawQuery("SELECT id FROM memories WHERE owner_id=? AND scope=? AND project_id=? AND fact_key=?"
                        + " AND state<>'trashed' AND id<>? LIMIT 1",
                new String[]{owner, scope, projectId == null ? "" : projectId, factKey, excludeId == null ? "" : excludeId});
        try {
            return c.moveToFirst() ? c.getString(0) : null;
        } finally {
            c.close();
        }
    }

    private JSONObject pin(JSONObject args) throws Exception {
        String id = str(args, "id", "");
        String owner = str(args, "owner", "");
        if (id.isEmpty() || owner.isEmpty()) return err("缺少 id");
        ContentValues cv = new ContentValues();
        cv.put("pinned", args.optInt("pinned", 0) != 0 ? 1 : 0);
        cv.put("updated_at", System.currentTimeMillis());
        int n = helper.getWritableDatabase().update("memories", cv, "id=? AND owner_id=?", new String[]{id, owner});
        return new JSONObject().put("ok", n == 1).put("changed", n);
    }

    private JSONObject setState(JSONObject args) throws Exception {
        String id = str(args, "id", "");
        String owner = str(args, "owner", "");
        String state = str(args, "state", "");
        if (!"active".equals(state) && !"disabled".equals(state)) return err("状态不合法");
        if (id.isEmpty() || owner.isEmpty()) return err("缺少 id");
        ContentValues cv = new ContentValues();
        cv.put("state", state);
        cv.put("updated_at", System.currentTimeMillis());
        int n = helper.getWritableDatabase().update("memories", cv, "id=? AND owner_id=? AND state IN ('active','disabled')", new String[]{id, owner});
        return new JSONObject().put("ok", n == 1).put("changed", n);
    }

    private JSONObject trash(JSONObject args) throws Exception {
        String id = str(args, "id", "");
        String owner = str(args, "owner", "");
        if (id.isEmpty() || owner.isEmpty()) return err("缺少 id");
        SQLiteDatabase db = helper.getWritableDatabase();
        ContentValues cv = new ContentValues();
        cv.put("state", "trashed");
        cv.put("deleted_at", System.currentTimeMillis());
        cv.put("updated_at", System.currentTimeMillis());
        int n = db.update("memories", cv, "id=? AND owner_id=? AND state IN ('active','disabled')", new String[]{id, owner});
        return new JSONObject().put("ok", n == 1).put("changed", n);
    }

    private JSONObject restore(JSONObject args) throws Exception {
        String id = str(args, "id", "");
        String owner = str(args, "owner", "");
        if (id.isEmpty() || owner.isEmpty()) return err("缺少 id");
        SQLiteDatabase db = helper.getWritableDatabase();
        MemoryRanking.Item it = loadById(db, id);
        if (it == null || !owner.equals(it.ownerId)) return err("记忆不存在");
        if (!"trashed".equals(it.state)) return new JSONObject().put("ok", true).put("changed", 0);
        if (findFactConflict(db, owner, it.scope, it.projectId, it.factKey, it.id) != null) {
            return new JSONObject().put("ok", false).put("conflict", true).put("error", "已存在同键的有效记忆，不能直接恢复");
        }
        ContentValues cv = new ContentValues();
        cv.put("state", "active");
        cv.putNull("deleted_at");
        cv.put("updated_at", System.currentTimeMillis());
        int n = db.update("memories", cv, "id=? AND owner_id=?", new String[]{id, owner});
        return new JSONObject().put("ok", n == 1).put("changed", n);
    }

    private JSONObject purge(JSONObject args) throws Exception {
        String id = str(args, "id", "");
        String owner = str(args, "owner", "");
        if (id.isEmpty() || owner.isEmpty()) return err("缺少 id");
        SQLiteDatabase db = helper.getWritableDatabase();
        db.beginTransaction();
        try {
            int n = db.delete("memories", "id=? AND owner_id=? AND state='trashed'", new String[]{id, owner});
            if (n == 1) {
                db.delete("revisions", "memory_id=?", new String[]{id});
                db.delete("session_memory", "memory_id=?", new String[]{id});
                db.delete("usage_events", "memory_id=?", new String[]{id});
                db.delete("import_log", "memory_id=?", new String[]{id});
            }
            db.setTransactionSuccessful();
            return new JSONObject().put("ok", n == 1).put("changed", n);
        } finally {
            db.endTransaction();
        }
    }

    private JSONObject stats(JSONObject args) throws Exception {
        String owner = str(args, "owner", "");
        JSONObject out = new JSONObject();
        int active = 0, disabled = 0, trash = 0, pending = 0;
        if (!owner.isEmpty()) {
            Cursor c = helper.getReadableDatabase().rawQuery(
                    "SELECT state, COUNT(*) FROM memories WHERE owner_id=? GROUP BY state", new String[]{owner});
            try {
                while (c.moveToNext()) {
                    String st = c.getString(0);
                    int n = c.getInt(1);
                    if ("active".equals(st)) active = n;
                    else if ("disabled".equals(st)) disabled = n;
                    else if ("trashed".equals(st)) trash = n;
                    else if ("pending".equals(st)) pending = n;
                }
            } finally {
                c.close();
            }
        }
        out.put("active", active);
        out.put("disabled", disabled);
        out.put("trash", trash);
        out.put("pending", pending);
        return out;
    }

    // ================================================================== 自动学习（第二阶段）

    /**
     * 本地规则学习：只读用户本轮输入 + 最近几条用户消息 + 上一轮 App 侧记录的工具摘要，
     * 产生「待确认」候选（state=pending），绝不直接变成 active，也绝不调模型。
     */
    private JSONObject learn(JSONObject args) throws Exception {
        String owner = str(args, "owner", "");
        String sessionId = str(args, "sessionId", "");
        String projectId = str(args, "projectId", "");
        String text = str(args, "text", "");
        JSONObject out = new JSONObject();
        JSONArray created = new JSONArray();
        out.put("created", created);
        out.put("pending", 0);
        if (owner.isEmpty() || sessionId.isEmpty() || text.length() > 500 || PromptParts.isCommand(text)
                || text.trim().isEmpty() || MemoryGuard.excludeTurn(text)) return out;

        MemoryLearn.Input in = new MemoryLearn.Input();
        in.text = text;
        in.projectId = projectId;
        JSONArray rec = args.optJSONArray("recent");
        if (rec != null) {
            for (int i = 0; i < rec.length(); i++) {
                String r = rec.optString(i, "");
                if (!r.isEmpty() && !MemoryGuard.excludeTurn(r)) in.recent.add(r);
            }
        }
        JSONObject prev = args.optJSONObject("prevTurn");
        if (prev != null) {
            in.prevHadTools = prev.optBoolean("hadTools", false);
            in.prevToolsOk = prev.optBoolean("toolsOk", false);
            in.prevGoal = prev.optString("goal", "");
            if (MemoryGuard.excludeTurn(in.prevGoal)) in.prevGoal = "";
            JSONArray st = prev.optJSONArray("steps");
            if (st != null) {
                for (int i = 0; i < st.length(); i++) {
                    String step = st.optString(i, "");
                    if (!step.isEmpty()) in.prevSteps.add(step);
                }
            }
        }
        long now = System.currentTimeMillis();
        SQLiteDatabase db = helper.getWritableDatabase();
        if (!matchesScope(db, sessionId, owner, projectId)) return out;

        String turnId = str(args, "turnId", "");
        // 工具已保存过的本轮候选沿用原有提示，避免再生成一条或把同一轮当成两次证据。
        if (!turnId.isEmpty()) {
            try (Cursor c = db.rawQuery("SELECT id,type,summary,candidate_reason FROM memories"
                    + " WHERE owner_id=? AND project_id=? AND source_session=? AND source_turn=? AND state='pending'",
                    new String[]{owner, projectId, sessionId, turnId})) {
                while (c.moveToNext()) {
                    created.put(new JSONObject().put("id", c.getString(0)).put("type", c.getString(1))
                            .put("summary", c.getString(2)).put("reason", c.getString(3)));
                }
            }
            if (created.length() > 0) return out.put("pending", countState(db, owner, "pending"));
        }
        List<MemoryLearn.Candidate> cands = new ArrayList<>(MemoryLearn.analyze(in));

        // 「重复偏好」跨会话计数：同一句偏好原话第二次出现 → 生成候选
        String cleaned = MemoryLearn.clean(text);
        String sigNorm = MemoryLearn.signal(cleaned);
        if (sigNorm.length() >= 4 && MemoryLearn.looksPreference(cleaned)) {
            String sig = owner + "|" + sha256(projectId + "|" + sigNorm).substring(0, 24);
            int hits = 0;
            Cursor c = db.rawQuery("SELECT hits FROM learn_signals WHERE sig=?", new String[]{sig});
            try {
                if (c.moveToFirst()) hits = c.getInt(0);
            } finally {
                c.close();
            }
            if (hits >= 1 && cands.isEmpty()) {
                MemoryLearn.Candidate d = new MemoryLearn.Candidate();
                d.type = "pref";
                d.scope = projectId.isEmpty() ? "user" : "project";
                d.summary = MemoryRanking.oneLine(cleaned, 120);
                d.reason = "重复偏好（第 " + (hits + 1) + " 次出现）";
                cands.add(d);
            }
            if (hits == 0) {
                db.execSQL("INSERT OR IGNORE INTO learn_signals(sig, owner_id, sample, hits, first_at, last_at) VALUES(?,?,?,1,?,?)",
                        new Object[]{sig, owner, "", now, now});
            } else {
                db.execSQL("UPDATE learn_signals SET hits=hits+1, last_at=?, sample=? WHERE sig=?",
                        new Object[]{now, "", sig});
            }
        }

        return insertCandidates(db, owner, sessionId, projectId, turnId, cands, now);
    }

    private static JSONObject insertCandidates(SQLiteDatabase db, String owner, String sessionId,
                                                String projectId, String turnId, List<MemoryLearn.Candidate> cands,
                                                long now) throws Exception {
        JSONArray created = new JSONArray();
        JSONObject out = new JSONObject().put("created", created);
        for (MemoryLearn.Candidate cand : cands) {
            if (cand.summary == null || cand.summary.trim().isEmpty()) continue;
            if (MemoryGuard.looksSecret(cand.summary + "\n" + cand.body + "\n" + cand.goal + "\n" + cand.steps
                    + "\n" + cand.preconditions + "\n" + cand.successCriteria)) continue;
            boolean isProject = "project".equals(cand.scope) && !projectId.isEmpty();
            MemoryRanking.Item dup = findSimilar(db, owner, isProject ? projectId : "", cand.summary);
            if (dup != null) {
                if ("pending".equals(dup.state)) bumpEvidence(db, dup, now);
                continue;
            }
            String newId = "m_" + uuid();
            ContentValues cv = new ContentValues();
            cv.put("id", newId);
            cv.put("owner_id", owner);
            cv.put("scope", isProject ? "project" : "user");
            cv.put("project_id", isProject ? projectId : "");
            cv.put("type", isType(cand.type) ? cand.type : "pref");
            cv.put("fact_key", "");
            cv.put("summary", cand.summary);
            cv.put("body", cand.body == null ? "" : cand.body);
            cv.put("tags", cand.tags == null ? "" : cand.tags);
            cv.put("app_package", cand.appPackage == null ? "" : cand.appPackage);
            cv.put("app_version", cand.appVersion == null ? "" : cand.appVersion);
            cv.put("source_session", sessionId);
            cv.put("source_turn", turnId);
            cv.put("source", "auto");
            // 默认先进入待确认列表：state=pending，不参与任何注入
            cv.put("state", "pending");
            cv.put("candidate_reason", cand.reason == null ? "" : cand.reason);
            cv.put("evidence", "{\"hits\":1}");
            cv.put("goal", cand.goal == null ? "" : cand.goal);
            cv.put("preconditions", cand.preconditions == null ? "" : cand.preconditions);
            cv.put("steps", cand.steps == null ? "" : cand.steps);
            cv.put("success_criteria", cand.successCriteria == null ? "" : cand.successCriteria);
            cv.put("pinned", 0);
            cv.put("revision", 1);
            cv.put("created_at", now);
            cv.put("updated_at", now);
            db.beginTransaction();
            try {
                db.insertOrThrow("memories", null, cv);
                ContentValues rv = new ContentValues();
                rv.put("memory_id", newId);
                rv.put("revision", 1);
                rv.put("snapshot", buildSnapshot(cand.summary, cand.body, cand.tags, cand.type,
                        isProject ? "project" : "user", isProject ? projectId : "", "",
                        stateStr("pending", 0)));
                rv.put("reason", "candidate");
                rv.put("changed_at", now);
                db.insertOrThrow("revisions", null, rv);
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
            created.put(new JSONObject().put("id", newId).put("type", cand.type)
                    .put("summary", cand.summary).put("reason", cand.reason == null ? "" : cand.reason));
        }
        out.put("pending", countState(db, owner, "pending"));
        return out;
    }

    private static int countState(SQLiteDatabase db, String owner, String state) {
        Cursor c = db.rawQuery("SELECT COUNT(*) FROM memories WHERE owner_id=? AND state=?", new String[]{owner, state});
        try {
            return c.moveToFirst() ? c.getInt(0) : 0;
        } finally {
            c.close();
        }
    }

    private static MemoryRanking.Item findSimilar(SQLiteDatabase db, String owner, String project, String summary) {
        Cursor c = db.rawQuery("SELECT * FROM memories WHERE owner_id=? AND project_id=? AND state IN ('pending','active','disabled','rejected')"
                + " ORDER BY updated_at DESC LIMIT 300", new String[]{owner, project});
        try {
            while (c.moveToNext()) {
                MemoryRanking.Item it = itemOf(c);
                if (MemoryLearn.similarity(it.summary, summary) >= 0.6) return it;
            }
        } finally {
            c.close();
        }
        return null;
    }

    private static void bumpEvidence(SQLiteDatabase db, MemoryRanking.Item it, long now) {
        int hits = 1;
        try {
            if (it.evidence != null && !it.evidence.isEmpty()) {
                JSONObject o = new JSONObject(it.evidence);
                hits = o.optInt("hits", 1) + 1;
                o.put("hits", hits);
                ContentValues cv = new ContentValues();
                cv.put("evidence", o.toString());
                cv.put("updated_at", now);
                db.update("memories", cv, "id=?", new String[]{it.id});
                return;
            }
        } catch (Exception ignored) {
        }
        ContentValues cv = new ContentValues();
        cv.put("evidence", "{\"hits\":" + (hits + 1) + "}");
        cv.put("updated_at", now);
        db.update("memories", cv, "id=?", new String[]{it.id});
    }

    /** 忽略一条待确认候选（不再展示，也不会被再次提出）。 */
    private JSONObject reject(JSONObject args) throws Exception {
        String id = str(args, "id", "");
        String owner = str(args, "owner", "");
        if (id.isEmpty() || owner.isEmpty()) return err("缺少 id");
        ContentValues cv = new ContentValues();
        cv.put("state", "rejected");
        cv.put("updated_at", System.currentTimeMillis());
        int n = helper.getWritableDatabase().update("memories", cv, "id=? AND owner_id=? AND state='pending'", new String[]{id, owner});
        return new JSONObject().put("ok", n == 1).put("changed", n);
    }

    /** 经验记忆：验证成功 / 失败计数；连续失败 3 次自动停用并留下复核提示。 */
    private JSONObject verifyExp(JSONObject args) throws Exception {
        String id = str(args, "id", "");
        String owner = str(args, "owner", "");
        boolean ok = args.optBoolean("ok", false);
        if (id.isEmpty() || owner.isEmpty() || !args.has("ok")) return err("缺少账号、经验或结果");
        SQLiteDatabase db = helper.getWritableDatabase();
        MemoryRanking.Item it = loadById(db, id);
        if (it == null || !owner.equals(it.ownerId)) return err("记忆不存在");
        if (args.has("revision") && (!"active".equals(it.state)
                || it.revision != args.optInt("revision", -1))) return err("操作经验已变化");
        if (!"exp".equals(it.type)) return err("只有经验记忆可以验证");
        if ("trashed".equals(it.state) || "pending".equals(it.state) || "rejected".equals(it.state)) {
            return err("当前状态不能验证");
        }
        long now = System.currentTimeMillis();
        ContentValues cv = new ContentValues();
        cv.put("last_verified_at", now);
        cv.put("updated_at", now);
        int fail = it.failCount, succ = it.successCount;
        String state = it.state;
        String note = it.reviewNote == null ? "" : it.reviewNote;
        if (ok) {
            succ = succ + 1;
            fail = 0;
            cv.put("success_count", succ);
            cv.put("fail_count", 0);
            if ("disabled".equals(state) && !note.isEmpty()) {
                // 用户复核后验证成功 → 恢复启用
                state = "active";
                note = "";
                cv.put("state", state);
                cv.put("review_note", "");
            }
        } else {
            fail = fail + 1;
            cv.put("fail_count", fail);
            if (fail >= 3 && "active".equals(state)) {
                state = "disabled";
                note = "连续失败 " + fail + " 次，已停用，请复核步骤是否仍适用（界面/版本可能变了）";
                cv.put("state", state);
                cv.put("review_note", note);
            }
        }
        db.update("memories", cv, "id=? AND owner_id=?", new String[]{id, owner});
        return new JSONObject().put("ok", true).put("state", state).put("failCount", fail)
                .put("successCount", succ).put("reviewNote", note);
    }

    // ================================================================== 旧文件扫描 / 导入 / 导出

    private JSONObject legacyScan(JSONObject args) throws Exception {
        String owner = str(args, "owner", "");
        if (owner.isEmpty()) return err("请先登录");
        List<LegacyMemoryScanner.Entry> entries = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (File home : candidateHomes()) {
            for (LegacyMemoryScanner.Entry e : LegacyMemoryScanner.scan(new File(home, ".codebuddy"))) {
                if (seen.add(e.path)) entries.add(e);
            }
        }
        Set<String> imported = new HashSet<>();
        Cursor c = helper.getReadableDatabase().rawQuery("SELECT source_path || '|' || content_hash FROM import_log WHERE owner_id=?", new String[]{owner});
        try {
            while (c.moveToNext()) imported.add(c.getString(0));
        } finally {
            c.close();
        }
        JSONArray arr = new JSONArray();
        for (LegacyMemoryScanner.Entry e : entries) {
            JSONObject o = new JSONObject();
            o.put("path", e.path);
            o.put("scope", e.scope);
            o.put("name", e.name);
            o.put("bytes", e.bytes);
            o.put("mtime", e.mtime);
            o.put("preview", e.preview);
            o.put("hash", e.hash);
            o.put("oversized", e.oversized);
            o.put("imported", imported.contains(e.path + "|" + e.hash));
            arr.put(o);
        }
        return new JSONObject().put("items", arr);
    }

    private List<File> candidateHomes() {
        List<File> homes = new ArrayList<>();
        File h1 = new File(app.getFilesDir(), "home");
        File h2 = new File(app.getFilesDir(), "home2");
        // 和 Engine.homeDir 的取舍规则一致：优先可写的那个，另一个也扫一遍（升级前的旧数据可能留在那）
        try {
            File pri = Engine.homeDir(app);
            if (pri != null && pri.isDirectory()) homes.add(pri);
        } catch (Throwable ignored) {
        }
        for (File h : new File[]{h1, h2}) {
            if (h.isDirectory() && !homes.contains(h)) homes.add(h);
        }
        return homes;
    }

    private JSONObject legacyImport(JSONObject args) throws Exception {
        String owner = str(args, "owner", "");
        JSONArray picks = args.optJSONArray("picks");
        JSONObject out = new JSONObject();
        if (owner.isEmpty() || picks == null) return out.put("imported", 0).put("skipped", 0);
        long now = System.currentTimeMillis();
        SQLiteDatabase db = helper.getWritableDatabase();
        int imported = 0, skipped = 0;
        List<String> ids = new ArrayList<>();
        List<File> roots = new ArrayList<>();
        for (File h : candidateHomes()) roots.add(new File(h, ".codebuddy"));
        for (int i = 0; i < picks.length(); i++) {
            JSONObject p = picks.optJSONObject(i);
            if (p == null) continue;
            String path = p.optString("path", "");
            File f = new File(path);
            try {
                if (!f.isFile() || !f.getName().endsWith(".md") || f.length() > LegacyMemoryScanner.MAX_READ
                        || !f.getCanonicalFile().equals(f.getAbsoluteFile())) {
                    skipped++;
                    continue;
                }
                String canon = f.getCanonicalPath();
                boolean allowed = false;
                for (File r : roots) {
                    if (canon.startsWith(r.getCanonicalPath() + File.separator)) {
                        allowed = true;
                        break;
                    }
                }
                if (!allowed) {
                    skipped++;
                    continue;
                }
                byte[] data = LegacyMemoryScanner.readAll(f);
                if (data.length == 0 || data.length != f.length()) {
                    skipped++;
                    continue;
                }
                String hash = LegacyMemoryScanner.sha256(data);
            if (!hash.equals(p.optString("hash", ""))) {
                skipped++;
                continue;
            }
            Cursor c = db.rawQuery("SELECT 1 FROM import_log WHERE source_path=? AND content_hash=? AND owner_id=? LIMIT 1",
                    new String[]{canon, hash, owner});
                boolean dup;
                try {
                    dup = c.moveToFirst();
                } finally {
                    c.close();
                }
                if (dup) {
                    skipped++;
                    continue;
                }
                String text = new String(data, StandardCharsets.UTF_8);
                // 旧文件里可能抄了密码/令牌：这类内容不导入数据库
                if (MemoryGuard.looksSecret(text)) {
                    skipped++;
                    continue;
                }
                String scope = "project".equals(p.optString("scope", "")) ? "project" : "user";
                String pid = "project".equals(scope) ? p.optString("projectId", "") : "";
                if ("project".equals(scope) && (pid.isEmpty() || !projectBelongs(db, owner, pid))) {
                    skipped++;
                    continue;
                }
                String type = p.optString("type", "project".equals(scope) ? "project" : "pref");
                if (!isType(type)) type = "project".equals(scope) ? "project" : "pref";
                String summary = summarize(text, p.optString("name", ""));
                String tags = p.optString("name", "").replaceFirst("\\.md$", "");
                String newId = "m_" + uuid();
                ContentValues cv = new ContentValues();
                cv.put("id", newId);
                cv.put("owner_id", owner);
                cv.put("scope", scope);
                cv.put("project_id", pid);
                cv.put("type", type);
                cv.put("fact_key", "");
                cv.put("summary", summary);
                cv.put("body", text);
                cv.put("tags", tags);
                cv.put("source", "legacy");
                cv.put("share_body", 1);
                cv.put("state", "active");
                cv.put("pinned", 0);
                cv.put("revision", 1);
                cv.put("created_at", now);
                cv.put("updated_at", now);
                db.beginTransaction();
                try {
                    db.insertOrThrow("memories", null, cv);
                    ContentValues rv = new ContentValues();
                    rv.put("memory_id", newId);
                    rv.put("revision", 1);
                    rv.put("snapshot", buildSnapshot(summary, text, tags, type, scope, pid, "", stateStr("active", 0)));
                    rv.put("reason", "import-legacy");
                    rv.put("changed_at", now);
                    db.insertOrThrow("revisions", null, rv);
                    ContentValues lg = new ContentValues();
                lg.put("owner_id", owner);
                lg.put("source_path", canon);
                    lg.put("content_hash", hash);
                    lg.put("memory_id", newId);
                    lg.put("imported_at", now);
                    db.insertOrThrow("import_log", null, lg);
                    db.setTransactionSuccessful();
                } finally {
                    db.endTransaction();
                }
                imported++;
                ids.add(newId);
            } catch (Exception e) {
                skipped++;
            }
        }
        JSONArray arr = new JSONArray();
        for (String id : ids) arr.put(id);
        return new JSONObject().put("imported", imported).put("skipped", skipped).put("ids", arr);
    }

    private static String summarize(String text, String fileName) {
        if (text != null) {
            for (String raw : text.split("\\r?\\n")) {
                String line = raw.trim();
                if (line.isEmpty()) continue;
                if (line.startsWith("#")) line = line.replaceFirst("^#+\\s*", "").trim();
                if (!line.isEmpty()) return MemoryRanking.oneLine(line, 100);
            }
        }
        String n = fileName == null ? "" : fileName.replaceFirst("\\.md$", "");
        return n.isEmpty() ? "旧版记忆文件" : n;
    }

    private JSONObject exportAll(JSONObject args) throws Exception {
        String owner = str(args, "owner", "");
        JSONArray arr = new JSONArray();
        if (!owner.isEmpty()) {
            Cursor c = helper.getReadableDatabase().rawQuery(
                    "SELECT * FROM memories WHERE owner_id=? AND state IN ('active','disabled') ORDER BY updated_at DESC", new String[]{owner});
            try {
                while (c.moveToNext()) arr.put(itemJson(itemOf(c), true));
            } finally {
                c.close();
            }
        }
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT);
        fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        return new JSONObject().put("json", new JSONObject()
                .put("version", 1)
                .put("exportedAt", fmt.format(new Date()))
                .put("items", arr).toString());
    }

    // ================================================================== 行映射

    private static MemoryRanking.Item itemOf(Cursor c) {
        MemoryRanking.Item it = new MemoryRanking.Item();
        it.id = col(c, "id");
        it.ownerId = col(c, "owner_id");
        it.scope = col(c, "scope");
        it.projectId = col(c, "project_id");
        it.type = col(c, "type");
        it.factKey = col(c, "fact_key");
        it.summary = col(c, "summary");
        it.body = col(c, "body");
        it.shareBody = colL(c, "share_body") != 0;
        it.tags = col(c, "tags");
        it.appPackage = col(c, "app_package");
        it.appVersion = col(c, "app_version");
        it.state = col(c, "state");
        it.source = col(c, "source");
        it.sourceSession = col(c, "source_session");
        it.sourceTurn = col(c, "source_turn");
        it.candidateReason = col(c, "candidate_reason");
        it.evidence = col(c, "evidence");
        it.goal = col(c, "goal");
        it.preconditions = col(c, "preconditions");
        it.steps = col(c, "steps");
        it.successCriteria = col(c, "success_criteria");
        it.reviewNote = col(c, "review_note");
        it.lastVerifiedAt = colL(c, "last_verified_at");
        it.pinned = (int) colL(c, "pinned");
        it.revision = (int) colL(c, "revision");
        it.successCount = (int) colL(c, "success_count");
        it.failCount = (int) colL(c, "fail_count");
        it.useCount = (int) colL(c, "use_count");
        it.createdAt = colL(c, "created_at");
        it.updatedAt = colL(c, "updated_at");
        it.expiresAt = colL(c, "expires_at");
        return it;
    }

    private static JSONObject itemJson(MemoryRanking.Item it, boolean full) throws Exception {
        JSONObject o = new JSONObject();
        o.put("id", it.id);
        o.put("scope", it.scope);
        o.put("projectId", it.projectId);
        o.put("type", it.type);
        o.put("factKey", it.factKey);
        o.put("summary", it.summary);
        if (full) o.put("body", it.body);
        o.put("shareBody", Boolean.TRUE.equals(it.shareBody));
        o.put("tags", it.tags);
        o.put("appPackage", it.appPackage);
        o.put("appVersion", it.appVersion);
        o.put("state", it.state);
        o.put("source", it.source);
        o.put("sourceSession", it.sourceSession);
        o.put("sourceTurn", it.sourceTurn);
        o.put("candidateReason", it.candidateReason);
        o.put("evidence", it.evidence);
        o.put("goal", it.goal);
        o.put("preconditions", it.preconditions);
        o.put("steps", it.steps);
        o.put("successCriteria", it.successCriteria);
        o.put("reviewNote", it.reviewNote);
        o.put("lastVerifiedAt", it.lastVerifiedAt);
        o.put("pinned", it.pinned);
        o.put("revision", it.revision);
        o.put("successCount", it.successCount);
        o.put("failCount", it.failCount);
        o.put("useCount", it.useCount);
        o.put("createdAt", it.createdAt);
        o.put("updatedAt", it.updatedAt);
        o.put("expiresAt", it.expiresAt);
        return o;
    }

    private static MemoryRanking.Item loadById(SQLiteDatabase db, String id) {
        if (id == null || id.isEmpty()) return null;
        Cursor c = db.rawQuery("SELECT * FROM memories WHERE id=?", new String[]{id});
        try {
            return c.moveToFirst() ? itemOf(c) : null;
        } finally {
            c.close();
        }
    }

    private static List<MemoryRanking.Item> loadActive(SQLiteDatabase db, String owner, long now) {
        List<MemoryRanking.Item> out = new ArrayList<>();
        Cursor c = db.rawQuery("SELECT * FROM memories WHERE owner_id=? AND state='active'", new String[]{owner});
        try {
            while (c.moveToNext()) out.add(itemOf(c));
        } finally {
            c.close();
        }
        return out;
    }

    // ================================================================== 小工具

    private static int typeIndex(String type) {
        if ("core".equals(type)) return 0;
        if ("pref".equals(type)) return 1;
        if ("project".equals(type)) return 2;
        if ("exp".equals(type)) return 3;
        return 4;
    }

    private static boolean isType(String t) {
        return "core".equals(t) || "pref".equals(t) || "project".equals(t) || "exp".equals(t) || "short".equals(t);
    }

    private static String str(JSONObject o, String key, String def) {
        if (o == null || !o.has(key) || o.isNull(key)) return def;
        Object v = o.opt(key);
        return v == null ? def : String.valueOf(v);
    }

    private static JSONObject err(String msg) throws Exception {
        return new JSONObject().put("ok", false).put("error", msg == null ? "" : msg);
    }

    private static String col(Cursor c, String name) {
        int i = c.getColumnIndex(name);
        if (i < 0 || c.isNull(i)) return "";
        return c.getString(i);
    }

    private static long colL(Cursor c, String name) {
        int i = c.getColumnIndex(name);
        if (i < 0 || c.isNull(i)) return 0L;
        return c.getLong(i);
    }

    private static String uuid() {
        return java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    static String sha256(String s) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        for (byte b : d) sb.append(Character.forDigit((b >> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
        return sb.toString();
    }
}
