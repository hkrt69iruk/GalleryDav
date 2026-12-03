package com.muort.gallerydav.sync;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.util.HashMap;
import java.util.Map;

/**
 * 同步账本：记录每个 MediaStore 条目最后一次成功上传时的 (size, date_modified) 与远端路径。
 *
 * 只要 (size, date_modified, 远端路径) 没变就不重传；失败的条目按 tries 做退避重试
 * （retry_at 之前直接跳过，不会被反复硬怼）。
 */
public final class Ledger extends SQLiteOpenHelper {

    public static final int STATE_OK = 1;
    public static final int STATE_FAILED = 2;

    /**
     * files.remote 的前缀：这条本地媒体是「从云端下载下来的」。
     * 上传引擎看到这个前缀就跳过，避免把自己下回来的文件又传回云端形成复制。
     */
    public static final String DOWN_PREFIX = "down:";

    private static final String DB = "ledger.db";
    private static final int VERSION = 3;

    /** 失败退避：第 1/2/3 次分别等 5 分钟 / 15 分钟 / 1 小时，之后每 6 小时。 */
    private static final long[] BACKOFF = {
            5 * 60 * 1000L, 15 * 60 * 1000L, 60 * 60 * 1000L, 6 * 60 * 60 * 1000L
    };

    public Ledger(Context c) {
        this(c, DB);
    }

    /** 每个连接一个账本库：调用方传 {@link com.muort.gallerydav.Prefs#ledgerName(String)}。 */
    public Ledger(Context c, String dbName) {
        super(appCtx(c), dbName == null || dbName.isEmpty() ? DB : dbName, null, VERSION);
    }

    /** attach 阶段 getApplicationContext() 可能为 null，退回 base Context。 */
    private static Context appCtx(Context c) {
        try {
            Context a = c.getApplicationContext();
            if (a != null) {
                return a;
            }
        } catch (Throwable ignored) {
        }
        return c;
    }

    /** 删除某条连接的账本库（含 -journal / -wal / -shm）。删连接时用户可选。 */
    public static void deleteDb(Context c, String connId) {
        try {
            Context app = appCtx(c);
            if (app == null) {
                return;
            }
            String name = com.muort.gallerydav.Prefs.ledgerName(connId);
            SQLiteDatabase.deleteDatabase(app.getDatabasePath(name));
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE files(" +
                "media_id INTEGER PRIMARY KEY," +
                "size INTEGER NOT NULL," +
                "mtime INTEGER NOT NULL," +
                "remote TEXT," +
                "state INTEGER NOT NULL," +
                "updated INTEGER NOT NULL," +
                "err TEXT," +
                "tries INTEGER NOT NULL DEFAULT 0," +
                "retry_at INTEGER NOT NULL DEFAULT 0)");
        createDown(db);
    }

    private static void createDown(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS down(" +
                "remote TEXT PRIMARY KEY," +
                "size INTEGER NOT NULL," +
                "mtime INTEGER NOT NULL," +
                "path TEXT," +
                "updated INTEGER NOT NULL)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion < 2) {
            try {
                db.execSQL("ALTER TABLE files ADD COLUMN tries INTEGER NOT NULL DEFAULT 0");
            } catch (Throwable ignored) {
            }
            try {
                db.execSQL("ALTER TABLE files ADD COLUMN retry_at INTEGER NOT NULL DEFAULT 0");
            } catch (Throwable ignored) {
            }
        }
        if (oldVersion < 3) {
            try {
                createDown(db);
            } catch (Throwable ignored) {
            }
        }
    }

    /** 账本里的一条记录。 */
    public static final class Entry {
        public final long size;
        public final long mtime;
        public final String remote;
        public final int state;
        public final int tries;
        /** 毫秒时间戳，在此之前不要再重试。 */
        public final long retryAt;

        Entry(long size, long mtime, String remote, int state, int tries, long retryAt) {
            this.size = size;
            this.mtime = mtime;
            this.remote = remote;
            this.state = state;
            this.tries = tries;
            this.retryAt = retryAt;
        }
    }

    /** 一次性把整个账本读进内存，避免上千条逐个查库。 */
    public Map<Long, Entry> snapshot() {
        Map<Long, Entry> map = new HashMap<>(1024);
        Cursor cur = getReadableDatabase().query("files",
                new String[]{"media_id", "size", "mtime", "remote", "state", "tries", "retry_at"},
                null, null, null, null, null);
        try {
            while (cur.moveToNext()) {
                map.put(cur.getLong(0), new Entry(
                        cur.getLong(1), cur.getLong(2), cur.getString(3),
                        cur.getInt(4), cur.getInt(5), cur.getLong(6)));
            }
        } finally {
            cur.close();
        }
        return map;
    }

    public Entry get(long mediaId) {
        Cursor cur = getReadableDatabase().query("files",
                new String[]{"size", "mtime", "remote", "state", "tries", "retry_at"},
                "media_id=?", new String[]{String.valueOf(mediaId)}, null, null, null);
        try {
            if (cur.moveToFirst()) {
                return new Entry(cur.getLong(0), cur.getLong(1), cur.getString(2),
                        cur.getInt(3), cur.getInt(4), cur.getLong(5));
            }
            return null;
        } finally {
            cur.close();
        }
    }

    public void markOk(long mediaId, long size, long mtime, String remote) {
        write(mediaId, size, mtime, remote, STATE_OK, null, 0, 0);
    }

    /** 失败：tries 自增，并按退避表算下一次允许重试的时间。 */
    public void markFailed(long mediaId, long size, long mtime, String remote, String err) {
        int tries = 1;
        Entry old = get(mediaId);
        if (old != null && old.state == STATE_FAILED) {
            tries = old.tries + 1;
        }
        int idx = Math.min(tries, BACKOFF.length) - 1;
        long retryAt = System.currentTimeMillis() + BACKOFF[idx];
        write(mediaId, size, mtime, remote, STATE_FAILED, err, tries, retryAt);
    }

    private void write(long mediaId, long size, long mtime, String remote, int state,
                       String err, int tries, long retryAt) {
        ContentValues cv = new ContentValues();
        cv.put("media_id", mediaId);
        cv.put("size", size);
        cv.put("mtime", mtime);
        cv.put("remote", remote);
        cv.put("state", state);
        cv.put("updated", System.currentTimeMillis());
        cv.put("err", err);
        cv.put("tries", tries);
        cv.put("retry_at", retryAt);
        getWritableDatabase().insertWithOnConflict("files", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
    }

    /** 媒体已彻底删除（本地 / 远端），账本记录一起清掉。 */
    public void remove(long mediaId) {
        try {
            getWritableDatabase().delete("files", "media_id=?",
                    new String[]{String.valueOf(mediaId)});
        } catch (Throwable ignored) {
        }
    }

    /** 标记「这条本地媒体是从云端下载的」，上传引擎据此跳过。 */
    public void markOwned(long mediaId, long size, long mtime, String remotePath) {
        write(mediaId, size, mtime, DOWN_PREFIX + remotePath, STATE_OK, null, 0, 0);
    }

    public static boolean isOwned(Entry e) {
        return e != null && e.state == STATE_OK
                && e.remote != null && e.remote.startsWith(DOWN_PREFIX);
    }

    /** 这条远端路径是否已经下载过（size 与 mtime 都一样才算）。 */
    public boolean downSeen(String remote, long size, long mtime) {
        Cursor cur = null;
        try {
            cur = getReadableDatabase().query("down", new String[]{"size", "mtime"},
                    "remote=?", new String[]{remote}, null, null, null);
            if (cur.moveToFirst()) {
                long s = cur.getLong(0);
                long m = cur.getLong(1);
                boolean same = (size <= 0 || s == size) && (mtime <= 0 || m == mtime);
                return same;
            }
            return false;
        } catch (Throwable t) {
            return false;
        } finally {
            if (cur != null) {
                cur.close();
            }
        }
    }

    /** 云端那份已经删掉了，下载记录也要清掉，否则同一路径再出现时会被当成「已下载」。 */
    public void removeDown(String remote) {
        try {
            getWritableDatabase().delete("down", "remote=?", new String[]{remote});
        } catch (Throwable ignored) {
        }
    }

    public void putDown(String remote, long size, long mtime, String localPath) {        ContentValues cv = new ContentValues();
        cv.put("remote", remote);
        cv.put("size", size);
        cv.put("mtime", mtime);
        cv.put("path", localPath);
        cv.put("updated", System.currentTimeMillis());
        try {
            getWritableDatabase().insertWithOnConflict("down", null, cv,
                    SQLiteDatabase.CONFLICT_REPLACE);
        } catch (Throwable ignored) {
        }
    }

    public int countOk() {        Cursor cur = getReadableDatabase().rawQuery(
                "SELECT COUNT(*) FROM files WHERE state=" + STATE_OK, null);
        try {
            return cur.moveToFirst() ? cur.getInt(0) : 0;
        } finally {
            cur.close();
        }
    }
}
