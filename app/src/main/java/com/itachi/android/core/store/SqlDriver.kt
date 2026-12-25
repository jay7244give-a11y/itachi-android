package com.itachi.android.core.store

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.File

interface SqlRow {
    fun str(name: String): String
    fun strOrNull(name: String): String?
    fun long(name: String): Long
    fun longOrNull(name: String): Long?
    fun int(name: String): Int = long(name).toInt()
    fun double(name: String): Double
    fun doubleOrNull(name: String): Double?
    fun bool(name: String): Boolean = long(name) != 0L
}

/**
 * Lightweight SQLite driver mirroring Itachi.Core/Store/Db.cs.
 * Allows running the exact same SQL schema, triggers, and queries on Android SQLite and JVM tests.
 */
interface SqlDriver {
    fun exec(sql: String, args: List<Any?> = emptyList()): Int
    fun scalar(sql: String, args: List<Any?> = emptyList()): Any?
    fun <T> query(sql: String, args: List<Any?> = emptyList(), map: (SqlRow) -> T): List<T>
    fun <T> tx(block: () -> T): T
    fun close()
}

object ItachiSchema {
    /**
     * Ported from src/Itachi.Core/Store/Db.cs (Schema.Steps v1..v3).
     * Uses standard tables + FTS4-safe or indexed text search so every Android OEM build works reliably.
     */
    val statements: List<String> = listOf(
        """CREATE TABLE IF NOT EXISTS events(
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            at INTEGER NOT NULL,
            type TEXT NOT NULL,
            origin TEXT NOT NULL,
            source TEXT NOT NULL,
            payload TEXT NOT NULL,
            dedupe TEXT UNIQUE
        )""",
        "CREATE INDEX IF NOT EXISTS ix_events_type ON events(type, at)",

        """CREATE TABLE IF NOT EXISTS entities(
            id TEXT PRIMARY KEY,
            kind TEXT NOT NULL,
            name TEXT NOT NULL,
            norm TEXT NOT NULL,
            created INTEGER NOT NULL,
            UNIQUE(kind, norm)
        )""",
        """CREATE TABLE IF NOT EXISTS links(
            src TEXT NOT NULL REFERENCES entities(id) ON DELETE CASCADE,
            rel TEXT NOT NULL,
            dst TEXT NOT NULL REFERENCES entities(id) ON DELETE CASCADE,
            at INTEGER NOT NULL,
            PRIMARY KEY(src, rel, dst)
        )""",
        "CREATE INDEX IF NOT EXISTS ix_links_dst ON links(dst, rel)",

        """CREATE TABLE IF NOT EXISTS facts(
            id TEXT PRIMARY KEY,
            entity TEXT NOT NULL REFERENCES entities(id) ON DELETE CASCADE,
            key TEXT NOT NULL,
            value TEXT NOT NULL,
            certainty TEXT NOT NULL,
            confidence REAL NOT NULL,
            origin TEXT NOT NULL,
            source TEXT NOT NULL,
            created INTEGER NOT NULL,
            updated INTEGER NOT NULL,
            expires INTEGER,
            replaced_by TEXT,
            replaced_why TEXT
        )""",
        "CREATE INDEX IF NOT EXISTS ix_facts_entity ON facts(entity, key, replaced_by)",

        """CREATE TABLE IF NOT EXISTS tasks(
            id TEXT PRIMARY KEY,
            title TEXT NOT NULL,
            project TEXT REFERENCES entities(id) ON DELETE SET NULL,
            stage TEXT NOT NULL,
            status TEXT NOT NULL,
            estimate INTEGER NOT NULL,
            actual INTEGER,
            due INTEGER,
            hard INTEGER NOT NULL,
            weight INTEGER NOT NULL,
            actor TEXT NOT NULL,
            certainty TEXT NOT NULL,
            source TEXT NOT NULL,
            created INTEGER NOT NULL,
            updated INTEGER NOT NULL,
            started INTEGER,
            done INTEGER,
            waiting_on TEXT
        )""",
        "CREATE INDEX IF NOT EXISTS ix_tasks_status ON tasks(status, due)",

        """CREATE TABLE IF NOT EXISTS deps(
            task TEXT NOT NULL REFERENCES tasks(id) ON DELETE CASCADE,
            needs TEXT NOT NULL REFERENCES tasks(id) ON DELETE CASCADE,
            PRIMARY KEY(task, needs)
        )""",

        """CREATE TABLE IF NOT EXISTS deals(
            id TEXT PRIMARY KEY,
            brand TEXT NOT NULL REFERENCES entities(id),
            project TEXT REFERENCES entities(id),
            status TEXT NOT NULL,
            deliverables TEXT NOT NULL,
            deadline INTEGER,
            amount REAL,
            currency TEXT,
            certainty TEXT NOT NULL,
            source TEXT NOT NULL,
            created INTEGER NOT NULL,
            updated INTEGER NOT NULL,
            last_inbound INTEGER,
            last_outbound INTEGER
        )""",

        """CREATE TABLE IF NOT EXISTS payments(
            id TEXT PRIMARY KEY,
            deal TEXT NOT NULL REFERENCES deals(id) ON DELETE CASCADE,
            status TEXT NOT NULL,
            amount REAL NOT NULL,
            currency TEXT NOT NULL,
            due INTEGER,
            evidence TEXT,
            created INTEGER NOT NULL,
            updated INTEGER NOT NULL,
            CHECK(status<>'received' OR evidence IS NOT NULL)
        )""",

        """CREATE TABLE IF NOT EXISTS ledger(
            seq INTEGER PRIMARY KEY AUTOINCREMENT,
            action TEXT NOT NULL,
            at INTEGER NOT NULL,
            phase TEXT NOT NULL,
            capability TEXT NOT NULL,
            origin TEXT NOT NULL,
            trigger TEXT NOT NULL,
            objective TEXT NOT NULL,
            detail TEXT NOT NULL,
            prev TEXT NOT NULL,
            hash TEXT NOT NULL
        )""",
        "CREATE INDEX IF NOT EXISTS ix_ledger_action ON ledger(action)",
        """CREATE TRIGGER IF NOT EXISTS ledger_no_update BEFORE UPDATE ON ledger
           BEGIN SELECT RAISE(ABORT, 'the action ledger is append-only'); END""",
        """CREATE TRIGGER IF NOT EXISTS ledger_no_delete BEFORE DELETE ON ledger
           BEGIN SELECT RAISE(ABORT, 'the action ledger is append-only'); END""",

        """CREATE TABLE IF NOT EXISTS approvals(
            id TEXT PRIMARY KEY,
            capability TEXT NOT NULL,
            args TEXT NOT NULL,
            bound TEXT NOT NULL,
            summary TEXT NOT NULL,
            reason TEXT NOT NULL,
            origin TEXT NOT NULL,
            status TEXT NOT NULL,
            created INTEGER NOT NULL,
            expires INTEGER NOT NULL,
            decided INTEGER
        )""",

        """CREATE TABLE IF NOT EXISTS grants(
            capability TEXT NOT NULL,
            scope TEXT NOT NULL,
            mode TEXT NOT NULL,
            created INTEGER NOT NULL,
            expires INTEGER,
            PRIMARY KEY(capability, scope)
        )""",

        """CREATE TABLE IF NOT EXISTS settings(
            key TEXT PRIMARY KEY,
            value TEXT NOT NULL,
            updated INTEGER NOT NULL
        )""",

        """CREATE TABLE IF NOT EXISTS spoken(
            key TEXT PRIMARY KEY,
            at INTEGER NOT NULL,
            count INTEGER NOT NULL,
            helpful INTEGER NOT NULL DEFAULT 0,
            dismissed INTEGER NOT NULL DEFAULT 0
        )""",

        """CREATE TABLE IF NOT EXISTS workflows(
            id TEXT PRIMARY KEY,
            name TEXT NOT NULL UNIQUE,
            body TEXT NOT NULL,
            trusted INTEGER NOT NULL DEFAULT 0,
            runs INTEGER NOT NULL DEFAULT 0,
            failures INTEGER NOT NULL DEFAULT 0,
            updated INTEGER NOT NULL
        )""",

        """CREATE TABLE IF NOT EXISTS usage(
            day TEXT NOT NULL,
            provider TEXT NOT NULL,
            requests INTEGER NOT NULL DEFAULT 0,
            units_in INTEGER NOT NULL DEFAULT 0,
            units_out INTEGER NOT NULL DEFAULT 0,
            cost REAL NOT NULL DEFAULT 0,
            PRIMARY KEY(day, provider)
        )""",

        """CREATE TABLE IF NOT EXISTS connectors(
            id TEXT PRIMARY KEY,
            state TEXT NOT NULL,
            detail TEXT NOT NULL,
            synced INTEGER,
            updated INTEGER NOT NULL
        )""",

        """CREATE TABLE IF NOT EXISTS turns(
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            at INTEGER NOT NULL,
            who TEXT NOT NULL,
            text TEXT NOT NULL,
            lang TEXT,
            session TEXT,
            is_private INTEGER NOT NULL DEFAULT 0
        )""",

        """CREATE TABLE IF NOT EXISTS chats(
            id TEXT PRIMARY KEY,
            source TEXT NOT NULL,
            title TEXT NOT NULL,
            at INTEGER NOT NULL,
            text TEXT NOT NULL,
            imported INTEGER NOT NULL
        )""",

        """CREATE TABLE IF NOT EXISTS reminders(
            id TEXT PRIMARY KEY,
            at INTEGER NOT NULL,
            text TEXT NOT NULL,
            kind TEXT NOT NULL,
            lang TEXT NOT NULL,
            state TEXT NOT NULL,
            created INTEGER NOT NULL
        )""",
        "CREATE INDEX IF NOT EXISTS ix_reminders_state ON reminders(state, at)"
    )

    fun migrate(driver: SqlDriver) {
        driver.tx {
            for (stmt in statements) {
                driver.exec(stmt)
            }
        }
    }
}

class AndroidSqlDriver(context: Context, dbName: String = "itachi.db") : SqlDriver {
    private val gate = Any()
    private val helper = object : SQLiteOpenHelper(context.applicationContext, dbName, null, 1) {
        override fun onConfigure(db: SQLiteDatabase) {
            super.onConfigure(db)
            db.setForeignKeyConstraintsEnabled(true)
            db.enableWriteAheadLogging()
        }

        override fun onCreate(db: SQLiteDatabase) {
            for (stmt in ItachiSchema.statements) {
                db.execSQL(stmt)
            }
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            for (stmt in ItachiSchema.statements) {
                db.execSQL(stmt)
            }
        }
    }

    private val db: SQLiteDatabase = helper.writableDatabase

    init {
        ItachiSchema.migrate(this)
    }

    private fun bind(args: List<Any?>): Array<Any?> = args.map { v ->
        when (v) {
            null -> null
            is Boolean -> if (v) 1L else 0L
            is Enum<*> -> v.name.lowercase()
            else -> v
        }
    }.toTypedArray()

    private fun bindStrings(args: List<Any?>): Array<String> = args.map { v ->
        when (v) {
            null -> throw IllegalArgumentException("Use SQL 'IS NULL' instead of binding null to rawQuery.")
            is Boolean -> if (v) "1" else "0"
            is Enum<*> -> v.name.lowercase()
            else -> v.toString()
        }
    }.toTypedArray()

    override fun exec(sql: String, args: List<Any?>): Int = synchronized(gate) {
        val upper = sql.trimStart().uppercase()
        if (args.isEmpty() && (upper.startsWith("CREATE") || upper.startsWith("DROP") || upper.startsWith("ALTER") || upper.startsWith("PRAGMA"))) {
            db.execSQL(sql)
            return@synchronized 1
        }
        val stmt = db.compileStatement(sql)
        try {
            args.forEachIndexed { idx, raw ->
                val p = idx + 1
                when (raw) {
                    null -> stmt.bindNull(p)
                    is Boolean -> stmt.bindLong(p, if (raw) 1L else 0L)
                    is Int -> stmt.bindLong(p, raw.toLong())
                    is Long -> stmt.bindLong(p, raw)
                    is Float -> stmt.bindDouble(p, raw.toDouble())
                    is Double -> stmt.bindDouble(p, raw)
                    is ByteArray -> stmt.bindBlob(p, raw)
                    is Enum<*> -> stmt.bindString(p, raw.name.lowercase())
                    else -> stmt.bindString(p, raw.toString())
                }
            }
            when {
                upper.startsWith("UPDATE") || upper.startsWith("DELETE") -> stmt.executeUpdateDelete()
                upper.startsWith("INSERT") -> if (stmt.executeInsert() == -1L) 0 else 1
                else -> {
                    stmt.execute()
                    1
                }
            }
        } finally {
            stmt.close()
        }
    }

    override fun scalar(sql: String, args: List<Any?>): Any? = synchronized(gate) {
        db.rawQuery(sql, bindStrings(args)).use { c ->
            if (!c.moveToFirst() || c.isNull(0)) return null
            return when (c.getType(0)) {
                Cursor.FIELD_TYPE_INTEGER -> c.getLong(0)
                Cursor.FIELD_TYPE_FLOAT -> c.getDouble(0)
                Cursor.FIELD_TYPE_STRING -> c.getString(0)
                Cursor.FIELD_TYPE_BLOB -> c.getBlob(0)
                else -> null
            }
        }
    }

    override fun <T> query(sql: String, args: List<Any?>, map: (SqlRow) -> T): List<T> = synchronized(gate) {
        val out = mutableListOf<T>()
        db.rawQuery(sql, bindStrings(args)).use { c ->
            val row = CursorSqlRow(c)
            while (c.moveToNext()) {
                out.add(map(row))
            }
        }
        out
    }

    override fun <T> tx(block: () -> T): T = synchronized(gate) {
        db.beginTransactionNonExclusive()
        try {
            val res = block()
            db.setTransactionSuccessful()
            res
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Pro Audit Critical Fix #5: flush WAL journal cleanly via wal_checkpoint(TRUNCATE) before copying.
     */
    fun backupTo(dest: File) = synchronized(gate) {
        dest.parentFile?.mkdirs()
        db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
        val tmp = File(dest.parentFile, "${dest.name}.tmp")
        File(db.path).copyTo(tmp, overwrite = true)
        if (dest.exists()) dest.delete()
        if (!tmp.renameTo(dest)) {
            tmp.copyTo(dest, overwrite = true)
            tmp.delete()
        }
    }

    override fun close() = synchronized(gate) {
        helper.close()
    }

    private class CursorSqlRow(private val c: Cursor) : SqlRow {
        private fun idx(name: String): Int = c.getColumnIndexOrThrow(name)
        override fun str(name: String): String = c.getString(idx(name)) ?: ""
        override fun strOrNull(name: String): String? {
            val i = idx(name)
            return if (c.isNull(i)) null else c.getString(i)
        }
        override fun long(name: String): Long = c.getLong(idx(name))
        override fun longOrNull(name: String): Long? {
            val i = idx(name)
            return if (c.isNull(i)) null else c.getLong(i)
        }
        override fun double(name: String): Double = c.getDouble(idx(name))
        override fun doubleOrNull(name: String): Double? {
            val i = idx(name)
            return if (c.isNull(i)) null else c.getDouble(i)
        }
    }
}
