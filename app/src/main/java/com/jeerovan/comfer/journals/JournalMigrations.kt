package com.jeerovan.comfer.journals

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/** Only a verified schema-1..4 upgrade can opt into plaintext conversion. */
internal const val LEGACY_JOURNAL_STORAGE = -1

internal val JOURNAL_MIGRATIONS = arrayOf(
    object : Migration(1, 2) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("CREATE TABLE IF NOT EXISTS journal_state (id INTEGER NOT NULL, generation INTEGER NOT NULL, PRIMARY KEY(id))")
        }
    },
    object : Migration(2, 3) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("CREATE INDEX IF NOT EXISTS index_journal_entries_deletedAt_day_createdAt_id ON journal_entries(deletedAt,day,createdAt,id)")
        }
    },
    object : Migration(3, 4) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE journal_drafts ADD COLUMN createdAt INTEGER")
        }
    },
    object : Migration(4, 5) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE journal_state ADD COLUMN storageVersion INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE journal_state ADD COLUMN moduleLocked INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE journal_state ADD COLUMN cleanupPending INTEGER NOT NULL DEFAULT 0")
            db.execSQL("INSERT OR IGNORE INTO journal_state (id,generation) VALUES (1,0)")
            // Do not mark old plaintext as encrypted. Conversion runs transactionally
            // through JournalDao on IO, using the existing device encryption format.
            db.execSQL("UPDATE journal_state SET storageVersion=$LEGACY_JOURNAL_STORAGE WHERE id=1")
        }
    },
    object : Migration(5, 6) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("""CREATE TABLE IF NOT EXISTS journal_local_changes (
                entryId TEXT NOT NULL PRIMARY KEY, revision INTEGER NOT NULL,
                mutationId TEXT NOT NULL, editedAtMillis INTEGER NOT NULL,
                FOREIGN KEY(entryId) REFERENCES journal_entries(id) ON UPDATE NO ACTION ON DELETE CASCADE)""")
        }
    },
    object : Migration(6, 7) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("""CREATE TABLE journal_sync_links(scope TEXT NOT NULL,entryId TEXT NOT NULL,
                cloudRevision INTEGER NOT NULL,localRevision INTEGER NOT NULL,PRIMARY KEY(scope,entryId),
                FOREIGN KEY(entryId) REFERENCES journal_entries(id) ON UPDATE NO ACTION ON DELETE CASCADE)""")
            db.execSQL("CREATE INDEX index_journal_sync_links_entryId ON journal_sync_links(entryId)")
            db.execSQL("""CREATE TABLE journal_sync_purges(scope TEXT NOT NULL,entryId TEXT NOT NULL,
                cloudRevision INTEGER NOT NULL,mutation TEXT NOT NULL,utcMicros INTEGER NOT NULL,replacement TEXT NOT NULL,
                PRIMARY KEY(scope,entryId))""")
        }
    },
    object : Migration(7, 8) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("""CREATE TABLE journal_creation_scopes(entryId TEXT NOT NULL PRIMARY KEY,
                scope TEXT NOT NULL, FOREIGN KEY(entryId) REFERENCES journal_entries(id)
                ON UPDATE NO ACTION ON DELETE CASCADE)""")
            db.execSQL("CREATE INDEX index_journal_creation_scopes_scope ON journal_creation_scopes(scope)")
        }
    },
    object : Migration(8, 9) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("""CREATE TABLE journal_read_progress(scope TEXT NOT NULL PRIMARY KEY, cursor TEXT,
                snapshot TEXT, page TEXT, finishing INTEGER NOT NULL)""")
        }
    },
    object : Migration(9, 10) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("""CREATE TABLE journal_merge_captures(scope TEXT NOT NULL, copyId TEXT NOT NULL,
                originalId TEXT NOT NULL, updatedAt INTEGER NOT NULL, deletedAt INTEGER, mutation TEXT,
                editedAtMillis INTEGER, PRIMARY KEY(scope,copyId))""")
        }
    },
    object : Migration(10, 11) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("""CREATE TABLE journal_upload_parts(entryId TEXT NOT NULL, kind TEXT NOT NULL,
                part INTEGER NOT NULL, scope TEXT NOT NULL, mutation TEXT NOT NULL, bytes BLOB NOT NULL,
                PRIMARY KEY(entryId,kind,part), FOREIGN KEY(entryId) REFERENCES journal_local_changes(entryId)
                ON UPDATE NO ACTION ON DELETE CASCADE)""")
        }
    },
    object : Migration(11, 12) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("""CREATE TABLE journal_inbox(sequence INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                scope TEXT NOT NULL, wireId TEXT NOT NULL, revision INTEGER NOT NULL, operation TEXT NOT NULL, member TEXT NOT NULL)""")
            db.execSQL("CREATE UNIQUE INDEX index_journal_inbox_scope_wireId_revision ON journal_inbox(scope,wireId,revision)")
            db.execSQL("""CREATE TABLE journal_inbox_parts(sequence INTEGER NOT NULL, kind TEXT NOT NULL, part INTEGER NOT NULL,
                bytes BLOB NOT NULL, PRIMARY KEY(sequence,kind,part), FOREIGN KEY(sequence) REFERENCES journal_inbox(sequence)
                ON UPDATE NO ACTION ON DELETE CASCADE)""")
        }
    },
)
