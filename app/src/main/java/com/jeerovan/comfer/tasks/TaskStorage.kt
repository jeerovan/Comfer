package com.jeerovan.comfer.tasks

import android.content.Context
import android.system.Os
import android.system.OsConstants
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import com.jeerovan.comfer.BillingSessionFile
import net.zetetic.database.DatabaseErrorHandler
import net.zetetic.database.sqlcipher.SQLiteDatabase
import net.zetetic.database.sqlcipher.SQLiteOpenHelper
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.security.SecureRandom

/** Local only. Neither the database key nor the conversion depends on enrollment. */
internal object TaskStorage {
    class LibraryUnavailable(cause: UnsatisfiedLinkError) :
        IllegalStateException("Encrypted task storage is unavailable", cause)

    const val DATABASE = "tasks.db"
    const val STAGE = "tasks.db.encrypting"
    const val WRAPPED_KEY = "tasks.db.key"
    private const val ALIAS = "comfer.tasks.database.v1"
    private val sqlite = "SQLite format 3\u0000".toByteArray()
    // The driver's default handler deletes corrupt files. Never retry with a blank store.
    private val preserve = DatabaseErrorHandler { _, error -> throw error }

    private fun wrappedKey(context: Context, mayCreate: Boolean): ByteArray {
        val store = BillingSessionFile(context, WRAPPED_KEY, ALIAS)
        var saved = store.read()
        if (saved == null) {
            check(mayCreate) { "Tasks key unavailable" }
            val random = ByteArray(32).also { SecureRandom().nextBytes(it) }
            try {
                val password = android.util.Base64.encodeToString(random, android.util.Base64.NO_WRAP)
                store.write(JSONObject().put("password", password))
                saved = checkNotNull(store.read())
                check(saved.getString("password") == password)
            } finally { random.fill(0) }
        }
        return saved.getString("password").toByteArray().also { check(it.size == 44) }
    }

    private fun factory(key: ByteArray) = SupportSQLiteOpenHelper.Factory { config ->
        val callback = config.callback
        object : SQLiteOpenHelper(config.context, config.name, key, null, callback.version,
            0, preserve, null, false) {
            override fun onConfigure(db: SQLiteDatabase) = callback.onConfigure(db)
            override fun onCreate(db: SQLiteDatabase) = callback.onCreate(db)
            override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) = callback.onUpgrade(db,old,new)
            override fun onDowngrade(db: SQLiteDatabase, old: Int, new: Int) = callback.onDowngrade(db,old,new)
            override fun onOpen(db: SQLiteDatabase) = callback.onOpen(db)
        }
    }

    private fun room(context: Context, path: File, key: ByteArray, staging: Boolean): TaskDatabase {
        val builder = Room.databaseBuilder(context.applicationContext, TaskDatabase::class.java, path.absolutePath)
            .openHelperFactory(factory(key)).addMigrations(*TaskDatabase.migrations)
        if (staging) builder.setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
        val db = builder.build()
        try {
            val connection = db.openHelper.writableDatabase
            if (staging) {
                check(connection.scalar("PRAGMA integrity_check") == "ok")
                connection.query("PRAGMA cipher_integrity_check").use { check(!it.moveToFirst()) }
                connection.query("PRAGMA foreign_key_check").use { check(!it.moveToFirst()) }
            }
            return db
        } catch (e: Throwable) {
            db.close()
            throw e
        }
    }

    private fun SupportSQLiteDatabase.scalar(sql: String): String =
        query(sql).use { check(it.moveToFirst()); it.getString(0) }

    private fun export(source: File, stage: File, key: ByteArray) {
        SQLiteDatabase.openDatabase(source.absolutePath, ByteArray(0), null,
            SQLiteDatabase.OPEN_READWRITE, preserve, null).use { db ->
            // Fold committed WAL frames into the old database before replacing its inode.
            check(db.scalar("PRAGMA wal_checkpoint(TRUNCATE)") == "0")
            check(db.scalar("PRAGMA journal_mode=DELETE").equals("delete", true))
            check(db.scalar("PRAGMA integrity_check") == "ok")
            val version = db.version
            check(version > 0)
            val tables = db.query("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' AND name <> 'android_metadata'").use { rows ->
                buildList { while (rows.moveToNext()) add(rows.getString(0)) }
            }
            check("tasks" in tables)
            // Android may retain a rollback journal after a successful commit.
            // Once SQLite has recovered and checked the source, let its pager
            // retire that journal under its own lock. Never unlink it ourselves.
            val journal = File(source.path + "-journal")
            if (journal.exists()) {
                check(db.scalar("PRAGMA main.journal_mode=TRUNCATE").equals("truncate", true))
                check(db.scalar("PRAGMA main.journal_mode=DELETE").equals("delete", true))
                check(!journal.exists()) { "Legacy task journal is still in use" }
            }
            // ATTACH inherits OPEN_READWRITE without CREATE from the existing source.
            check(stage.createNewFile())
            // Bind the key as data. Never put key material in SQL or exception messages.
            db.execSQL("ATTACH DATABASE ? AS encrypted KEY ?", arrayOf(stage.absolutePath, key))
            db.query("SELECT sqlcipher_export('encrypted')").use { check(it.moveToFirst()) }
            db.execSQL("PRAGMA encrypted.user_version=$version")
            for (table in tables) {
                check(table.matches(Regex("[a-zA-Z0-9_]+")))
                val original = "main.`$table`"
                val copy = "encrypted.`$table`"
                check(db.scalar("SELECT count(*) FROM $original") == db.scalar("SELECT count(*) FROM $copy"))
                check(db.scalar("SELECT EXISTS(SELECT * FROM $original EXCEPT SELECT * FROM $copy)") == "0")
                check(db.scalar("SELECT EXISTS(SELECT * FROM $copy EXCEPT SELECT * FROM $original)") == "0")
            }
            db.execSQL("DETACH DATABASE encrypted")
        }
    }

    private fun discardStage(stage: File) {
        for (suffix in listOf("", "-wal", "-shm", "-journal")) {
            val file = File(stage.path + suffix)
            check(!file.exists() || file.delete())
        }
    }

    @Synchronized fun open(context: Context, beforeSwitch: () -> Unit = {}): TaskDatabase {
        // Fail before inspecting or changing any files. A later open can retry the load.
        try {
            System.loadLibrary("sqlcipher")
        } catch (failure: UnsatisfiedLinkError) {
            throw LibraryUnavailable(failure)
        }
        val dir = context.noBackupFilesDir
        val source = File(dir, DATABASE)
        val stage = File(dir, STAGE)
        val empty = !source.exists() || source.length() == 0L
        val legacy = !empty && source.inputStream().use {
            val header = ByteArray(sqlite.size)
            check(it.read(header) == header.size)
            header.contentEquals(sqlite)
        }
        val key = wrappedKey(context, empty || legacy)
        try {
            discardStage(stage)
            if (legacy || empty) {
                if (legacy) export(source, stage, key)
                check(listOf("-wal","-journal","-shm").none { File(source.path + it).exists() })
                room(context, stage, key.copyOf(), true).close()
                stage.inputStream().use {
                    val header = ByteArray(sqlite.size)
                    check(it.read(header) == header.size && !header.contentEquals(sqlite))
                }
                RandomAccessFile(stage, "rw").use { it.fd.sync() }
                beforeSwitch()
                // One same-directory atomic rename. Until this point the old file
                // is authoritative, including after a failed schema migration.
                Os.rename(stage.absolutePath, source.absolutePath)
                val fd = Os.open(dir.absolutePath, OsConstants.O_RDONLY, 0)
                try { Os.fsync(fd) } finally { Os.close(fd) }
                discardStage(stage)
            }
            return room(context,source,key,false)
        } catch (e: Throwable) {
            key.fill(0)
            throw e
        }
    }
}
