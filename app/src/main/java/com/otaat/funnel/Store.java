package com.otaat.funnel;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The canonical store: every log event, the sorted set, the seen index, the Later list, Up next,
 * per-day counts and the file writer's bookkeeping. A port of the extension's background/db.js on SQLite,
 * which keeps everything across crashes and reboots. Only used from the app's single I/O thread.
 */
public final class Store extends SQLiteOpenHelper {
    private static final int VERSION = 4;

    public Store(Context context) {
        super(context, "otaat.db", null, VERSION);
        setWriteAheadLoggingEnabled(true);
    }

    @Override
    public void onConfigure(SQLiteDatabase db) {
        // Every commit reaches the disk before the page is told it is saved (WAL's default would not survive
        // a power cut), and the file writer's bookkeeping is never behind the files themselves.
        db.execPerConnectionSQL("PRAGMA synchronous = FULL", null);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        // AUTOINCREMENT: ids only ever increase, even after deletes (the file writer relies on it).
        db.execSQL("CREATE TABLE events (id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER NOT NULL, day TEXT NOT NULL,"
                + " action TEXT NOT NULL, site TEXT, key TEXT NOT NULL, kind TEXT, url TEXT, title TEXT, author TEXT,"
                + " snippet TEXT, surface TEXT, pageUrl TEXT, thumb TEXT, extra TEXT, note TEXT, uid TEXT,"
                + " undoes INTEGER)");
        db.execSQL("CREATE UNIQUE INDEX events_uid ON events(uid)");
        db.execSQL("CREATE INDEX events_day ON events(day)");
        db.execSQL("CREATE INDEX events_key ON events(key)");
        db.execSQL("CREATE TABLE sorted (key TEXT PRIMARY KEY, action TEXT, ts INTEGER, source TEXT)");
        db.execSQL("CREATE TABLE seen (key TEXT PRIMARY KEY, ts INTEGER)");
        db.execSQL("CREATE TABLE later (key TEXT PRIMARY KEY, item TEXT NOT NULL, addedTs INTEGER, done INTEGER DEFAULT 0, doneTs INTEGER)");
        db.execSQL("CREATE TABLE queue (pos INTEGER PRIMARY KEY AUTOINCREMENT, key TEXT UNIQUE NOT NULL, item TEXT NOT NULL, addedTs INTEGER)");
        db.execSQL("CREATE TABLE counts (day TEXT, action TEXT, n INTEGER, PRIMARY KEY (day, action))");
        db.execSQL("CREATE TABLE kv (k TEXT PRIMARY KEY, v TEXT)");
        // File writer: per folder and file, the highest event id written; and the one write in progress.
        db.execSQL("CREATE TABLE written (folder TEXT, path TEXT, lastId INTEGER, PRIMARY KEY (folder, path))");
        db.execSQL("CREATE TABLE journal (folder TEXT, path TEXT, sizeBefore INTEGER, data BLOB, maxId INTEGER, PRIMARY KEY (folder, path))");
        // Other devices' events.jsonl files already read (for items sorted elsewhere).
        db.execSQL("CREATE TABLE imports (folder TEXT, path TEXT, offset INTEGER, PRIMARY KEY (folder, path))");
        createHistory(db);
    }

    /** Videos played in the app, for the History page. Not part of the logs (they keep the extension's format). */
    private static void createHistory(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE history (videoId TEXT PRIMARY KEY, title TEXT, channel TEXT, firstTs INTEGER,"
                + " lastTs INTEGER, position INTEGER, duration INTEGER)");
        db.execSQL("CREATE INDEX history_last ON history(lastTs)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE events ADD COLUMN uid TEXT");
            db.execSQL("CREATE UNIQUE INDEX events_uid ON events(uid)");
        }
        if (oldVersion < 3) createHistory(db);
        // Undo (extension 1.2.0): an `undone` entry names the entry it took back.
        if (oldVersion < 4) db.execSQL("ALTER TABLE events ADD COLUMN undoes INTEGER");
    }

    // ------------------------------------------------------------------ events

    private static final String[][] ITEM_FIELDS = {
        {"key", "300"}, {"site", "20"}, {"kind", "20"}, {"url", "2000"}, {"title", "500"},
        {"author", "200"}, {"snippet", "1000"}, {"thumb", "2000"},
    };

    private static String str(Object v) {
        if (v == null || v == JSONObject.NULL) return null;
        String s = String.valueOf(v);
        return s.isEmpty() ? null : s;
    }

    /** The item fields the extension keeps (db.js pickItem), length-capped and well-formed. */
    static JSONObject pickItem(JSONObject item) throws JSONException {
        JSONObject out = new JSONObject();
        if (item == null) return out;
        for (String[] f : ITEM_FIELDS) {
            String v = str(item.opt(f[0]));
            if (v != null) out.put(f[0], Format.cut(v, Integer.parseInt(f[1])));
        }
        JSONObject extra = item.optJSONObject("extra");
        if (extra != null) {
            JSONObject e = new JSONObject();
            Iterator<String> keys = extra.keys();
            while (keys.hasNext() && e.length() < 12) {
                String k = keys.next();
                String v = str(extra.opt(k));
                if (v != null) e.put(Format.cut(k, 40), Format.cut(v, 500));
            }
            out.put("extra", e);
        }
        return out;
    }

    static Map<String, String> extraMap(String json) {
        if (json == null) return null;
        Map<String, String> m = new LinkedHashMap<>();
        try {
            JSONObject o = new JSONObject(json);
            Iterator<String> keys = o.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                m.put(k, o.optString(k));
            }
        } catch (JSONException e) {
            return m;
        }
        return m;
    }

    /**
     * Store log entries: { action, item, surface, pageUrl, note, localLater, ts }. A repeat sighting
     * inside the seenRepeatHours window is dropped. Returns the stored events, in order; `ids` (if given) gets
     * the id of every entry that is in the store after this, a resent one included (Undo names a press by it).
     */
    public List<Format.Event> addEvents(JSONArray entries, double seenRepeatHours, int[] repeats, List<Long> ids) throws JSONException {
        long windowMs = (long) (Math.max(0, seenRepeatHours) * 3600 * 1000);
        List<Format.Event> stored = new ArrayList<>();
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            for (int i = 0; i < entries.length(); i++) {
                JSONObject entry = entries.optJSONObject(i);
                if (entry == null) continue;
                JSONObject item = pickItem(entry.optJSONObject("item"));
                String action = entry.optString("action");
                String key = item.optString("key");
                // `undone` entries are only ever written by undo() below, which checks what is being undone.
                if (key.isEmpty() || !Format.isAction(action) || action.equals("undone")) continue;
                // The same entry sent again (a resend after a slow answer): it is stored already.
                String uid = str(entry.opt("uid"));
                if (uid != null) uid = Format.cut(uid, 80);
                Long already = uid == null ? null : longQuery(db, "SELECT id FROM events WHERE uid = ?", uid);
                if (already != null) {
                    if (repeats != null) repeats[0]++;
                    if (ids != null) ids.add(already);
                    continue;
                }
                long ts = entry.optLong("ts", 0);
                if (ts <= 0) ts = System.currentTimeMillis();
                if (action.equals("seen")) {
                    Long prev = longQuery(db, "SELECT ts FROM seen WHERE key = ?", key);
                    if (prev != null && windowMs > 0 && ts - prev < windowMs) continue;
                    ContentValues s = new ContentValues();
                    s.put("key", key);
                    s.put("ts", ts);
                    db.insertWithOnConflict("seen", null, s, SQLiteDatabase.CONFLICT_REPLACE);
                }
                Format.Event ev = new Format.Event();
                ev.ts = ts;
                ev.day = Format.localDate(ts);
                ev.action = action;
                ev.key = key;
                ev.site = item.optString("site", null);
                ev.kind = item.optString("kind", null);
                ev.url = item.optString("url", null);
                ev.title = item.optString("title", null);
                ev.author = item.optString("author", null);
                ev.snippet = item.optString("snippet", null);
                ev.thumb = item.optString("thumb", null);
                JSONObject extra = item.optJSONObject("extra");
                ev.extra = extra == null ? null : extraMap(extra.toString());
                ev.surface = Format.cut(entry.optString("surface", ""), 40);
                ev.pageUrl = Format.cut(entry.optString("pageUrl", ""), 2000);
                String note = str(entry.opt("note"));
                if (note != null) ev.note = Format.cut(note, 200);

                ContentValues v = new ContentValues();
                v.put("ts", ev.ts);
                v.put("day", ev.day);
                v.put("action", ev.action);
                v.put("site", ev.site);
                v.put("key", ev.key);
                v.put("kind", ev.kind);
                v.put("url", ev.url);
                v.put("title", ev.title);
                v.put("author", ev.author);
                v.put("snippet", ev.snippet);
                v.put("surface", ev.surface);
                v.put("pageUrl", ev.pageUrl);
                v.put("thumb", ev.thumb);
                v.put("extra", extra == null ? null : extra.toString());
                v.put("note", ev.note);
                v.put("uid", uid);
                ev.id = db.insertOrThrow("events", null, v);
                stored.add(ev);
                if (ids != null) ids.add(ev.id);

                // What this press replaces (an earlier sorted mark, an earlier Later-list entry) is kept beside it,
                // so that Undo can put it back instead of losing an earlier press that still stands.
                JSONObject replaced = new JSONObject();
                if (Format.isDisposition(action)) {
                    JSONObject prev = sortedRow(db, key);
                    if (prev != null) replaced.put("sorted", prev);
                    ContentValues s = new ContentValues();
                    s.put("key", key);
                    s.put("action", action);
                    s.put("ts", ts);
                    s.put("source", "here");
                    db.insertWithOnConflict("sorted", null, s, SQLiteDatabase.CONFLICT_REPLACE);
                }
                if (action.equals("deferred") && entry.optBoolean("localLater", true)) {
                    JSONObject prev = laterRow(db, key);
                    if (prev != null) replaced.put("later", prev);
                    JSONObject later = new JSONObject(item.toString());
                    later.put("surface", ev.surface);
                    ContentValues l = new ContentValues();
                    l.put("key", key);
                    l.put("item", later.toString());
                    l.put("addedTs", ts);
                    l.put("done", 0);
                    db.insertWithOnConflict("later", null, l, SQLiteDatabase.CONFLICT_REPLACE);
                }
                if (replaced.length() > 0) kvPut(db, "replaced:" + ev.id, replaced.toString());
                // (No UPSERT: Android 10's SQLite predates it.)
                db.execSQL("INSERT OR IGNORE INTO counts (day, action, n) VALUES (?, ?, 0)", new Object[] {ev.day, action});
                db.execSQL("UPDATE counts SET n = n + 1 WHERE day = ? AND action = ?", new Object[] {ev.day, action});
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        return stored;
    }

    private static Long longQuery(SQLiteDatabase db, String sql, String... args) {
        try (Cursor c = db.rawQuery(sql, args)) {
            return c.moveToFirst() && !c.isNull(0) ? c.getLong(0) : null;
        }
    }

    /** The sorted row for a key as JSON ({ key, action, ts, source }), or null. */
    private static JSONObject sortedRow(SQLiteDatabase db, String key) throws JSONException {
        try (Cursor c = db.rawQuery("SELECT key, action, ts, source FROM sorted WHERE key = ?", new String[] {key})) {
            if (!c.moveToFirst()) return null;
            JSONObject o = new JSONObject();
            o.put("key", c.getString(0));
            o.putOpt("action", col(c, 1));
            o.put("ts", c.getLong(2));
            o.putOpt("source", col(c, 3));
            return o;
        }
    }

    /** The Later-list row for a key as JSON ({ key, item, addedTs, done, doneTs }), or null. */
    private static JSONObject laterRow(SQLiteDatabase db, String key) throws JSONException {
        try (Cursor c = db.rawQuery("SELECT key, item, addedTs, done, doneTs FROM later WHERE key = ?", new String[] {key})) {
            if (!c.moveToFirst()) return null;
            JSONObject o = new JSONObject();
            o.put("key", c.getString(0));
            o.put("item", c.getString(1));
            if (!c.isNull(2)) o.put("addedTs", c.getLong(2));
            o.put("done", c.getInt(3));
            if (!c.isNull(4)) o.put("doneTs", c.getLong(4));
            return o;
        }
    }

    private static void putSortedRow(SQLiteDatabase db, JSONObject row) {
        ContentValues s = new ContentValues();
        s.put("key", row.optString("key"));
        s.put("action", row.optString("action", null));
        s.put("ts", row.optLong("ts"));
        s.put("source", row.optString("source", "here"));
        db.insertWithOnConflict("sorted", null, s, SQLiteDatabase.CONFLICT_REPLACE);
    }

    private static void putLaterRow(SQLiteDatabase db, JSONObject row) {
        ContentValues l = new ContentValues();
        l.put("key", row.optString("key"));
        l.put("item", row.optString("item"));
        if (row.has("addedTs")) l.put("addedTs", row.optLong("addedTs"));
        l.put("done", row.optInt("done"));
        if (row.has("doneTs")) l.put("doneTs", row.optLong("doneTs"));
        db.insertWithOnConflict("later", null, l, SQLiteDatabase.CONFLICT_REPLACE);
    }

    private static String kvGet(SQLiteDatabase db, String k) {
        try (Cursor c = db.rawQuery("SELECT v FROM kv WHERE k = ?", new String[] {k})) {
            return c.moveToFirst() && !c.isNull(0) ? c.getString(0) : null;
        }
    }

    private static void kvPut(SQLiteDatabase db, String k, String v) {
        ContentValues cv = new ContentValues();
        cv.put("k", k);
        cv.put("v", v);
        db.insertWithOnConflict("kv", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
    }

    /** What undo() did, for the caller: the `undone` event, and whether the item still counts as sorted. */
    public static final class Undone {
        public Format.Event event;
        public boolean stillSorted;
    }

    /**
     * Take back one Next / Later / Queue (by its event id), as the extension's db.js undo() does. The original
     * entry stays in the log; an `undone` entry is added after it, the item stops counting as sorted (unless
     * it was sorted again since), its copy on the Later list goes, and that day's count for the action drops
     * by one. If the press had replaced an earlier one (a second Later on the same item), the earlier mark and
     * Later entry come back.
     * The app's own addition: a Queue press also put the video on Up next (the app's play queue, which the
     * extension doesn't have: it leaves YouTube's queue alone). That copy goes too, if it is still waiting and
     * was put there by this press. Returns null if there is nothing to undo (unknown id, not a press, done twice).
     */
    public Undone undo(long id, String surface, String pageUrl) throws JSONException {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            // An id handed out before the log was renumbered (see shiftIdsAbove) moves with its entry. Ids only
            // ever grow, so each shift, in order, applies to exactly the ids that existed when it happened.
            String shifts = kvGet(db, "idShifts");
            if (shifts != null) {
                JSONArray list = new JSONArray(shifts);
                for (int i = 0; i < list.length(); i++) {
                    JSONArray sh = list.getJSONArray(i);
                    if (id <= sh.getLong(0)) id += sh.getLong(1);
                }
            }
            Format.Event ev;
            try (Cursor c = db.rawQuery("SELECT " + EVENT_COLS + " FROM events WHERE id = ?", new String[] {String.valueOf(id)})) {
                ev = c.moveToFirst() ? readEvent(c) : null;
            }
            if (ev == null || !Format.isDisposition(ev.action)) return null;
            String mark = "undone:" + ev.id;
            if (kvGet(db, mark) != null) return null;
            kvPut(db, mark, "true");

            String r = kvGet(db, "replaced:" + ev.id);
            JSONObject replaced = r == null ? new JSONObject() : new JSONObject(r);
            Undone out = new Undone();
            JSONObject sorted = sortedRow(db, ev.key);
            out.stillSorted = sorted != null;
            // Only if the mark is still this press's: a later press (or another device's) stands.
            if (sorted != null && ev.action.equals(sorted.optString("action")) && sorted.optLong("ts") == ev.ts) {
                JSONObject prev = replaced.optJSONObject("sorted");
                if (prev != null) putSortedRow(db, prev);
                else {
                    db.delete("sorted", "key = ?", new String[] {ev.key});
                    out.stillSorted = false;
                }
            }
            if (ev.action.equals("deferred")) {
                Long added = longQuery(db, "SELECT addedTs FROM later WHERE key = ?", ev.key);
                if (added != null && added == ev.ts) {
                    JSONObject prev = replaced.optJSONObject("later");
                    if (prev != null) putLaterRow(db, prev);
                    else db.delete("later", "key = ?", new String[] {ev.key});
                }
            }
            if (ev.action.equals("queued")) {
                // The engine takes the press's time before asking for Up next, so a copy this press added is
                // no older than it; an older one was already waiting (and stays). A later Queue press of the
                // same item that still stands owns whatever is there now.
                boolean laterPress = longQuery(db, "SELECT 1 FROM events e WHERE e.key = ? AND e.action = 'queued' AND e.id > ?"
                        + " AND NOT EXISTS (SELECT 1 FROM kv WHERE kv.k = 'undone:' || e.id)", ev.key, String.valueOf(ev.id)) != null;
                if (!laterPress) {
                    db.delete("queue", "key = ? AND addedTs >= ?", new String[] {ev.key, String.valueOf(ev.ts)});
                }
            }
            String day = Format.dayOf(ev);
            db.execSQL("UPDATE counts SET n = MAX(0, n - 1) WHERE day = ? AND action = ?", new Object[] {day, ev.action});

            long ts = System.currentTimeMillis();
            Format.Event u = new Format.Event();
            u.ts = ts;
            u.day = Format.localDate(ts);
            u.action = "undone";
            u.key = ev.key;
            u.site = ev.site;
            u.kind = ev.kind;
            u.url = ev.url;
            u.title = ev.title;
            u.author = ev.author;
            u.snippet = ev.snippet;
            u.thumb = ev.thumb;
            u.extra = ev.extra;
            u.surface = Format.cut(surface != null && !surface.isEmpty() ? surface : ev.surface == null ? "" : ev.surface, 40);
            u.pageUrl = Format.cut(pageUrl != null && !pageUrl.isEmpty() ? pageUrl : ev.pageUrl == null ? "" : ev.pageUrl, 2000);
            u.note = "undid " + Format.buttonName(ev.action) + " from " + Format.localStamp(ev.ts);
            u.undoes = ev.id;
            ContentValues v = new ContentValues();
            v.put("ts", u.ts);
            v.put("day", u.day);
            v.put("action", u.action);
            v.put("site", u.site);
            v.put("key", u.key);
            v.put("kind", u.kind);
            v.put("url", u.url);
            v.put("title", u.title);
            v.put("author", u.author);
            v.put("snippet", u.snippet);
            v.put("surface", u.surface);
            v.put("pageUrl", u.pageUrl);
            v.put("thumb", u.thumb);
            v.put("extra", u.extra == null ? null : new JSONObject(u.extra).toString());
            v.put("note", u.note);
            v.put("undoes", u.undoes);
            u.id = db.insertOrThrow("events", null, v);
            db.execSQL("INSERT OR IGNORE INTO counts (day, action, n) VALUES (?, 'undone', 0)", new Object[] {u.day});
            db.execSQL("UPDATE counts SET n = n + 1 WHERE day = ? AND action = 'undone'", new Object[] {u.day});
            db.setTransactionSuccessful();
            out.event = u;
            return out;
        } finally {
            db.endTransaction();
        }
    }

    private static final String EVENT_COLS =
            "id, ts, day, action, site, key, kind, url, title, author, snippet, surface, pageUrl, thumb, extra, note, undoes";

    private static String col(Cursor c, int i) {
        return c.isNull(i) ? null : c.getString(i);
    }

    private static Format.Event readEvent(Cursor c) {
        Format.Event ev = new Format.Event();
        ev.id = c.getLong(0);
        ev.ts = c.getLong(1);
        ev.day = col(c, 2);
        ev.action = col(c, 3);
        ev.site = col(c, 4);
        ev.key = col(c, 5);
        ev.kind = col(c, 6);
        ev.url = col(c, 7);
        ev.title = col(c, 8);
        ev.author = col(c, 9);
        ev.snippet = col(c, 10);
        ev.surface = col(c, 11);
        ev.pageUrl = col(c, 12);
        ev.thumb = col(c, 13);
        ev.extra = extraMap(col(c, 14));
        ev.note = col(c, 15);
        ev.undoes = c.isNull(16) ? null : c.getLong(16);
        return ev;
    }

    public List<Format.Event> eventsAfter(long afterId, int limit) {
        List<Format.Event> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT " + EVENT_COLS + " FROM events WHERE id > ? ORDER BY id LIMIT " + limit,
                new String[] {String.valueOf(afterId)})) {
            while (c.moveToNext()) out.add(readEvent(c));
        }
        return out;
    }

    public long firstEventId() {
        Long v = longQuery(getReadableDatabase(), "SELECT MIN(id) FROM events");
        return v == null ? 0 : v;
    }

    /**
     * After the app's data was cleared, ids would start again at 1 and repeat ids already in this device's
     * files. Moves every stored id (and the counter) above `floor`, so the files keep increasing ids.
     */
    public void shiftIdsAbove(long floor) {
        long first = firstEventId();
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            if (first != 0 && first <= floor) {
                long by = floor - first + 1;
                long oldMax = lastId(db);
                db.execSQL("UPDATE events SET id = -id");
                db.execSQL("UPDATE events SET id = -id + ?", new Object[] {by});
                // Everything that names an entry by its id moves with it: an `undone` entry's `undoes`, and the
                // marks Undo keeps per press (via a temporary prefix, so no new key meets an old one).
                db.execSQL("UPDATE events SET undoes = undoes + ? WHERE undoes IS NOT NULL", new Object[] {by});
                for (String prefix : new String[] {"replaced:", "undone:"}) {
                    int from = prefix.length() + 1;
                    db.execSQL("UPDATE kv SET k = 'moving-' || ? || (CAST(substr(k, ?) AS INTEGER) + ?) WHERE k LIKE ? || '%'",
                            new Object[] {prefix, from, by, prefix});
                    db.execSQL("UPDATE kv SET k = substr(k, 8) WHERE k LIKE 'moving-' || ? || '%'", new Object[] {prefix});
                }
                // The page may still hold ids from before (its Undo list): undo() translates them through this.
                try {
                    String was = kvGet(db, "idShifts");
                    JSONArray shifts = was == null ? new JSONArray() : new JSONArray(was);
                    shifts.put(new JSONArray().put(oldMax).put(by));
                    kvPut(db, "idShifts", shifts.toString());
                } catch (JSONException e) {
                    kvPut(db, "idShifts", new JSONArray().put(new JSONArray().put(oldMax).put(by)).toString());
                }
            }
            Long seq = longQuery(db, "SELECT seq FROM sqlite_sequence WHERE name = 'events'");
            long want = Math.max(floor, lastId(db));
            if (seq == null) db.execSQL("INSERT INTO sqlite_sequence (name, seq) VALUES ('events', ?)", new Object[] {want});
            else if (seq < want) db.execSQL("UPDATE sqlite_sequence SET seq = ? WHERE name = 'events'", new Object[] {want});
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    private static long lastId(SQLiteDatabase db) {
        Long v = longQuery(db, "SELECT MAX(id) FROM events");
        return v == null ? 0 : v;
    }

    public boolean anythingWritten(String folder) {
        return longQuery(getReadableDatabase(), "SELECT 1 FROM written WHERE folder = ? LIMIT 1", folder) != null;
    }

    public long lastEventId() {
        Long v = longQuery(getReadableDatabase(), "SELECT MAX(id) FROM events");
        return v == null ? 0 : v;
    }

    /** An event as the extension's pages expect it (logs.js). */
    public static JSONObject eventJson(Format.Event ev) throws JSONException {
        JSONObject o = new JSONObject();
        o.put("id", ev.id);
        o.put("ts", ev.ts);
        o.put("day", ev.day);
        o.put("action", ev.action);
        o.putOpt("site", ev.site);
        o.put("key", ev.key);
        o.putOpt("kind", ev.kind);
        o.putOpt("url", ev.url);
        o.putOpt("title", ev.title);
        o.putOpt("author", ev.author);
        o.putOpt("snippet", ev.snippet);
        o.putOpt("surface", ev.surface);
        o.putOpt("pageUrl", ev.pageUrl);
        o.putOpt("thumb", ev.thumb);
        if (ev.extra != null) o.put("extra", new JSONObject(ev.extra));
        o.putOpt("note", ev.note);
        if (ev.undoes != null) o.put("undoes", ev.undoes.longValue());
        return o;
    }

    private static String likeArg(String q) {
        return "%" + q.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
    }

    /** Newest first. filter: { action, site, q, beforeId, limit, fromTs, toTs } (logs.js). */
    public JSONObject queryEvents(JSONObject filter) throws JSONException {
        int limit = (int) Math.min(Math.max(filter.optLong("limit", 100), 1), 100000);
        StringBuilder where = new StringBuilder("1");
        List<String> args = new ArrayList<>();
        String action = filter.optString("action", "");
        if (!action.isEmpty()) {
            where.append(" AND action = ?");
            args.add(action);
        }
        String site = filter.optString("site", "");
        if (!site.isEmpty()) {
            where.append(" AND site = ?");
            args.add(site);
        }
        long beforeId = filter.optLong("beforeId", 0);
        if (beforeId > 0) {
            where.append(" AND id < ?");
            args.add(String.valueOf(beforeId));
        }
        long fromTs = filter.optLong("fromTs", 0);
        if (fromTs > 0) {
            where.append(" AND ts >= ?");
            args.add(String.valueOf(fromTs));
        }
        long toTs = filter.optLong("toTs", 0);
        if (toTs > 0) {
            where.append(" AND ts <= ?");
            args.add(String.valueOf(toTs));
        }
        String q = filter.optString("q", "").trim();
        if (!q.isEmpty()) {
            where.append(" AND (title LIKE ? ESCAPE '\\' OR author LIKE ? ESCAPE '\\' OR snippet LIKE ? ESCAPE '\\'"
                    + " OR url LIKE ? ESCAPE '\\' OR surface LIKE ? ESCAPE '\\' OR extra LIKE ? ESCAPE '\\')");
            String like = likeArg(q);
            for (int i = 0; i < 6; i++) args.add(like);
        }
        JSONArray events = new JSONArray();
        try (Cursor c = getReadableDatabase().rawQuery("SELECT " + EVENT_COLS + " FROM events WHERE " + where
                + " ORDER BY id DESC LIMIT " + limit, args.toArray(new String[0]))) {
            while (c.moveToNext()) events.put(eventJson(readEvent(c)));
        }
        JSONObject res = new JSONObject();
        res.put("events", events);
        res.put("scanned", events.length());
        return res;
    }

    public JSONObject countsFor(String day) throws JSONException {
        JSONObject out = new JSONObject();
        for (String a : Format.ACTIONS) out.put(a, 0);
        try (Cursor c = getReadableDatabase().rawQuery("SELECT action, n FROM counts WHERE day = ?", new String[] {day})) {
            while (c.moveToNext()) out.put(c.getString(0), c.getLong(1));
        }
        return out;
    }

    private long count(String table) {
        Long v = longQuery(getReadableDatabase(), "SELECT COUNT(*) FROM " + table);
        return v == null ? 0 : v;
    }

    public JSONObject totals() throws JSONException {
        JSONObject o = new JSONObject();
        o.put("events", count("events"));
        o.put("sorted", count("sorted"));
        o.put("later", count("later"));
        return o;
    }

    // ------------------------------------------------------------------ sorted

    public List<String> filterSorted(Collection<String> keys) {
        List<String> out = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        for (String k : keys) {
            try (Cursor c = db.rawQuery("SELECT 1 FROM sorted WHERE key = ?", new String[] {k})) {
                if (c.moveToFirst()) out.add(k);
            }
        }
        return out;
    }

    /**
     * Items sorted on another device, in the order its file lists them. Never replaces this device's own
     * record. An `undone` line there (Undo, extension 1.2.0) is not a sort: it takes back what that device's
     * files had marked here, so the item can come up again (this device's own mark is left alone). Returns the
     * keys now newly sorted; `unsorted` (if given) gets the keys that stopped being sorted.
     */
    public List<String> importSorted(List<String[]> keyActionTs, List<String> unsorted) {
        // key -> sorted now? Only the end result counts (a press and its Undo read in one go cancel out).
        Map<String, Boolean> changed = new LinkedHashMap<>();
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            for (String[] k : keyActionTs) {
                if (k[1].equals("undone")) {
                    if (db.delete("sorted", "key = ? AND source = 'other'", new String[] {k[0]}) > 0) {
                        if (Boolean.TRUE.equals(changed.get(k[0]))) changed.remove(k[0]);
                        else changed.put(k[0], false);
                    }
                    continue;
                }
                ContentValues v = new ContentValues();
                v.put("key", k[0]);
                v.put("action", k[1]);
                v.put("ts", Long.parseLong(k[2]));
                v.put("source", "other");
                if (db.insertWithOnConflict("sorted", null, v, SQLiteDatabase.CONFLICT_IGNORE) != -1) {
                    if (Boolean.FALSE.equals(changed.get(k[0]))) changed.remove(k[0]);
                    else changed.put(k[0], true);
                }
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        List<String> added = new ArrayList<>();
        for (Map.Entry<String, Boolean> e : changed.entrySet()) {
            if (e.getValue()) added.add(e.getKey());
            else if (unsorted != null) unsorted.add(e.getKey());
        }
        return added;
    }

    public long importedCount() {
        Long v = longQuery(getReadableDatabase(), "SELECT COUNT(*) FROM sorted WHERE source = 'other'");
        return v == null ? 0 : v;
    }

    public void resetSorted() {
        getWritableDatabase().delete("sorted", null, null);
        getWritableDatabase().delete("imports", null, null); // so other devices' files are read again later
    }

    // ------------------------------------------------------------------ Later list

    public JSONArray laterList() throws JSONException {
        JSONArray out = new JSONArray();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT key, item, addedTs, done, doneTs FROM later ORDER BY addedTs DESC", null)) {
            while (c.moveToNext()) {
                JSONObject o = new JSONObject(c.getString(1));
                o.put("key", c.getString(0));
                o.put("addedTs", c.getLong(2));
                o.put("done", c.getInt(3) != 0);
                if (!c.isNull(4)) o.put("doneTs", c.getLong(4));
                out.put(o);
            }
        }
        return out;
    }

    public void laterSetDone(String key, boolean done) {
        ContentValues v = new ContentValues();
        v.put("done", done ? 1 : 0);
        if (done) v.put("doneTs", System.currentTimeMillis());
        else v.putNull("doneTs");
        getWritableDatabase().update("later", v, "key = ?", new String[] {key});
    }

    public void laterRemove(String key) {
        getWritableDatabase().delete("later", "key = ?", new String[] {key});
    }

    // ------------------------------------------------------------------ Up next (the app's play queue)

    /** Adds a video to Up next; `added[0]` says whether it is new there (false: it was waiting already). */
    public int queueAdd(JSONObject item, boolean[] added) throws JSONException {
        JSONObject it = pickItem(item);
        String key = it.optString("key");
        // Only YouTube videos: Up next opens these addresses by itself.
        if (key.isEmpty() || !it.optString("url").matches("https://(www\\.|m\\.)?youtube\\.com/(watch\\?v=|shorts/)[\\w-]+.*")) return -1;
        it.putOpt("id", item.optString("videoId", null));
        ContentValues v = new ContentValues();
        v.put("key", key);
        v.put("item", it.toString());
        v.put("addedTs", System.currentTimeMillis());
        SQLiteDatabase db = getWritableDatabase();
        if (added != null) added[0] = longQuery(db, "SELECT 1 FROM queue WHERE key = ?", key) == null;
        db.insertWithOnConflict("queue", null, v, SQLiteDatabase.CONFLICT_IGNORE);
        return queueSize();
    }

    public int queueSize() {
        return (int) count("queue");
    }

    public JSONArray queueList() throws JSONException {
        JSONArray out = new JSONArray();
        try (Cursor c = getReadableDatabase().rawQuery("SELECT key, item, addedTs FROM queue ORDER BY pos", null)) {
            while (c.moveToNext()) {
                JSONObject o = new JSONObject(c.getString(1));
                o.put("key", c.getString(0));
                o.put("addedTs", c.getLong(2));
                out.put(o);
            }
        }
        return out;
    }

    /** Takes an item off Up next (the first one when key is null) and returns it, or null. */
    public JSONObject queueTake(String key) throws JSONException {
        String sql = key == null ? "SELECT key, item FROM queue ORDER BY pos LIMIT 1" : "SELECT key, item FROM queue WHERE key = ?";
        JSONObject item = null;
        String k = null;
        try (Cursor c = getReadableDatabase().rawQuery(sql, key == null ? null : new String[] {key})) {
            if (c.moveToFirst()) {
                k = c.getString(0);
                item = new JSONObject(c.getString(1));
            }
        }
        if (k != null) getWritableDatabase().delete("queue", "key = ?", new String[] {k});
        return item;
    }

    // ------------------------------------------------------------------ key/value

    public String kvGet(String k, String fallback) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT v FROM kv WHERE k = ?", new String[] {k})) {
            return c.moveToFirst() && !c.isNull(0) ? c.getString(0) : fallback;
        }
    }

    public void kvSet(String k, String v) {
        ContentValues cv = new ContentValues();
        cv.put("k", k);
        cv.put("v", v);
        getWritableDatabase().insertWithOnConflict("kv", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
    }

    // ------------------------------------------------------------------ file writer bookkeeping

    public long writtenUpTo(String folder, String path) {
        Long v = longQuery(getReadableDatabase(), "SELECT lastId FROM written WHERE folder = ? AND path = ?", folder, path);
        return v == null ? 0 : v;
    }

    /** Before appending: what is about to be written, so a crash mid-write can be finished (never redone). */
    public void journalPut(String folder, String path, long sizeBefore, byte[] data, long maxId) {
        ContentValues v = new ContentValues();
        v.put("folder", folder);
        v.put("path", path);
        v.put("sizeBefore", sizeBefore);
        v.put("data", data);
        v.put("maxId", maxId);
        getWritableDatabase().insertWithOnConflict("journal", null, v, SQLiteDatabase.CONFLICT_REPLACE);
    }

    /** After appending: the file has every line up to maxId; the journal entry is done with. */
    public void markWritten(String folder, String path, long maxId) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            ContentValues v = new ContentValues();
            v.put("folder", folder);
            v.put("path", path);
            v.put("lastId", maxId);
            db.insertWithOnConflict("written", null, v, SQLiteDatabase.CONFLICT_REPLACE);
            db.delete("journal", "folder = ? AND path = ?", new String[] {folder, path});
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    public void journalDrop(String folder, String path) {
        getWritableDatabase().delete("journal", "folder = ? AND path = ?", new String[] {folder, path});
    }

    public static final class Journal {
        public String path;
        public long sizeBefore;
        public byte[] data;
        public long maxId;
    }

    public List<Journal> journal(String folder) {
        List<Journal> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT path, sizeBefore, data, maxId FROM journal WHERE folder = ?", new String[] {folder})) {
            while (c.moveToNext()) {
                Journal j = new Journal();
                j.path = c.getString(0);
                j.sizeBefore = c.getLong(1);
                j.data = c.getBlob(2);
                j.maxId = c.getLong(3);
                out.add(j);
            }
        }
        return out;
    }

    public long importOffset(String folder, String path) {
        Long v = longQuery(getReadableDatabase(), "SELECT offset FROM imports WHERE folder = ? AND path = ?", folder, path);
        return v == null ? 0 : v;
    }

    public void setImportOffset(String folder, String path, long offset) {
        ContentValues v = new ContentValues();
        v.put("folder", folder);
        v.put("path", path);
        v.put("offset", offset);
        getWritableDatabase().insertWithOnConflict("imports", null, v, SQLiteDatabase.CONFLICT_REPLACE);
    }

    // ------------------------------------------------------------------ history

    private static final int HISTORY_KEEP = 2000;

    /** A video is playing (or was): adds it, or moves it to the top with its latest position. */
    public void historyTouch(String videoId, String title, String channel, long position, long duration, long now) {
        if (videoId == null || !videoId.matches("[A-Za-z0-9_-]{6,20}")) return;
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            ContentValues v = new ContentValues();
            v.put("lastTs", now);
            v.put("position", Math.max(0, position));
            if (duration > 0) v.put("duration", duration);
            // A title read before YouTube filled it in is not allowed to wipe a good one.
            if (title != null && !title.isEmpty()) v.put("title", cap(title, 500));
            if (channel != null && !channel.isEmpty()) v.put("channel", cap(channel, 200));
            if (db.update("history", v, "videoId = ?", new String[] {videoId}) == 0) {
                v.put("videoId", videoId);
                v.put("firstTs", now);
                db.insert("history", null, v);
                db.execSQL("DELETE FROM history WHERE videoId NOT IN (SELECT videoId FROM history ORDER BY lastTs DESC LIMIT "
                        + HISTORY_KEEP + ")");
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    private static String cap(String s, int n) {
        return s.length() > n ? s.substring(0, n) : s;
    }

    /** Newest first; `beforeTs` (0 for the start) pages through. */
    public JSONObject historyList(long beforeTs, int limit) throws JSONException {
        JSONArray items = new JSONArray();
        String where = beforeTs > 0 ? " WHERE lastTs < " + beforeTs : "";
        try (Cursor c = getReadableDatabase().rawQuery("SELECT videoId, title, channel, firstTs, lastTs, position, duration"
                + " FROM history" + where + " ORDER BY lastTs DESC LIMIT " + Math.min(Math.max(limit, 1), 500), null)) {
            while (c.moveToNext()) {
                JSONObject o = new JSONObject();
                o.put("videoId", c.getString(0));
                o.putOpt("title", c.getString(1));
                o.putOpt("channel", c.getString(2));
                o.put("firstTs", c.getLong(3));
                o.put("lastTs", c.getLong(4));
                o.put("position", c.getLong(5));
                o.put("duration", c.getLong(6));
                items.put(o);
            }
        }
        JSONObject r = new JSONObject();
        r.put("items", items);
        r.put("total", count("history"));
        return r;
    }

    public void historyRemove(String videoId) {
        getWritableDatabase().delete("history", "videoId = ?", new String[] {videoId});
    }

    public void historyClear() {
        getWritableDatabase().delete("history", null, null);
    }
}
