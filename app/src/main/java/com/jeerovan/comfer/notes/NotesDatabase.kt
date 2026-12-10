package com.jeerovan.comfer.notes

import android.content.Context
import androidx.room.*
import kotlinx.coroutines.flow.Flow
import java.io.File

@Entity(tableName = "notes", indices = [Index("notebook"), Index("deletedAt")])
data class NoteRow(@PrimaryKey val id: String, val payload: ByteArray, val protected: Boolean, val revision: Long,
    val notebook: String, val deletedAt: Long?, val authoredEdit: ByteArray? = null)
@Entity(tableName = "note_drafts")
data class NoteDraftRow(@PrimaryKey val id: String, val noteId: String, val payload: ByteArray, val protected: Boolean, val revision: Long, val authoredEdit: ByteArray? = null, val creationScope:String? = null)
@Entity(tableName = "note_labels")
data class NoteLabelRow(@PrimaryKey val id: String, val payload: ByteArray)
@Entity(tableName = "notes_state")
data class NotesStateRow(@PrimaryKey val id: Int = 1, val payload: ByteArray, val generation: Long = 0, val moduleLocked: Boolean = false, @ColumnInfo(defaultValue="''") val keyGeneration:String="",
    val rankFloor:Long? = null)

@Entity(tableName = "note_sync_heads", primaryKeys = ["scope","noteId"], indices = [Index("noteId")],
    foreignKeys = [ForeignKey(entity=NoteRow::class, parentColumns=["id"], childColumns=["noteId"], onDelete=ForeignKey.CASCADE)])
data class NoteSyncHead(val scope: String, val noteId: String, val cloudRevision: Long, val payloadHash: ByteArray, val pendingUpload: ByteArray? = null)

// Independent of the visible row. A lost reply must survive its removal.
@Entity(tableName = "note_purges", primaryKeys = ["scope","noteId"])
data class NotePurge(val scope:String, val noteId:String, val base:Long,
    val operation:String, val creation:String? = null, val expiredBinTime:Long? = null)

@Entity(tableName = "note_merge")
data class NoteMergeRow(@PrimaryKey val scope: String, val device: String, val safety: ByteArray?, val members: ByteArray?,
    val discoveryCursor: String? = null, @ColumnInfo(defaultValue="0") val discoveryReady: Boolean = false)

@Entity(tableName = "note_order_intents")
data class NoteOrderIntentRow(@PrimaryKey val groupId: String, val payload: ByteArray)

@Entity(tableName = "note_photos", indices = [Index("noteId"), Index("draftId")],
    foreignKeys = [
        ForeignKey(entity = NoteRow::class, parentColumns = ["id"], childColumns = ["noteId"], onDelete = ForeignKey.CASCADE),
        ForeignKey(entity = NoteDraftRow::class, parentColumns = ["id"], childColumns = ["draftId"], onDelete = ForeignKey.CASCADE)
    ])
data class NotePhotoRow(@PrimaryKey val id: String, val noteId: String?, val draftId: String?, val payload: ByteArray)

// CursorWindow limits individual result rows even when SQLite can store the complete BLOB.
internal const val NOTE_READ_BYTES = 512 * 1024
private const val NOTE_COLUMNS = "n.id,substr(n.payload,1,$NOTE_READ_BYTES) AS payload,n.protected,n.revision,n.notebook,n.deletedAt,n.authoredEdit"
private const val DRAFT_COLUMNS = "id,noteId,substr(payload,1,$NOTE_READ_BYTES) AS payload,protected,revision,authoredEdit,creationScope"

private suspend fun completePayload(first: ByteArray, next: suspend (Int) -> ByteArray): ByteArray {
    if (first.size < NOTE_READ_BYTES) return first
    val output = java.io.ByteArrayOutputStream(first.size)
    output.write(first)
    var part = first
    while (part.size == NOTE_READ_BYTES) {
        part = next(output.size() + 1) // SQLite substr offsets start at one.
        output.write(part)
    }
    return output.toByteArray()
}

@Dao interface NotesDao {
    @Query("SELECT id FROM note_photos ORDER BY id") suspend fun allPhotoIds(): List<String>
    @Insert suspend fun addPhoto(row: NotePhotoRow)
    @Query("SELECT * FROM note_photos WHERE id=:id") suspend fun photo(id: String): NotePhotoRow?
    @Query("SELECT id FROM note_photos WHERE noteId=:id") suspend fun notePhotoIds(id: String): List<String>
    @Query("SELECT id FROM note_photos WHERE draftId=:id") suspend fun draftPhotoIds(id: String): List<String>
    @Query("DELETE FROM note_photos WHERE id=:id") suspend fun deletePhoto(id: String)
    @Query("SELECT * FROM note_order_intents WHERE groupId=:groupId")
    suspend fun orderIntent(groupId:String):NoteOrderIntentRow?
    @Upsert suspend fun putOrderIntent(row:NoteOrderIntentRow)
    @Query("DELETE FROM note_order_intents WHERE groupId=:groupId") suspend fun removeOrderIntent(groupId:String)
    @Query("DELETE FROM note_order_intents") suspend fun clearOrderIntents()
    @Query("SELECT * FROM note_purges WHERE scope=:scope ORDER BY noteId")
    suspend fun purges(scope:String):List<NotePurge>
    @Query("SELECT EXISTS(SELECT 1 FROM note_purges)") suspend fun hasPurges():Boolean
    @Query("SELECT EXISTS(SELECT 1 FROM note_purges WHERE scope=:scope AND noteId=:id)")
    suspend fun purging(scope:String,id:String):Boolean
    @Insert suspend fun queuePurge(purge:NotePurge)
    @Query("UPDATE note_purges SET base=:base, operation=:next, creation=NULL WHERE scope=:scope AND noteId=:id AND operation=:previous")
    suspend fun advancePurge(scope:String,id:String,previous:String,base:Long,next:String):Int
    @Query("DELETE FROM note_purges WHERE scope=:scope AND noteId=:id AND operation=:operation")
    suspend fun finishPurge(scope:String,id:String,operation:String):Int
    @Query("SELECT * FROM note_sync_heads WHERE noteId=:id")
    suspend fun headsFor(id:String):List<NoteSyncHead>
    @Query("SELECT * FROM note_merge WHERE scope=:scope") suspend fun mergeState(scope: String): NoteMergeRow?
    @Query("UPDATE note_merge SET discoveryReady=1, discoveryCursor=:cursor WHERE scope=:scope AND device=:device")
    suspend fun checkpointDiscovery(scope: String, device: String, cursor: String?)
    @Query("SELECT EXISTS(SELECT 1 FROM note_merge)") suspend fun hasMerge(): Boolean
    @Query("SELECT * FROM note_merge WHERE safety IS NOT NULL") suspend fun pendingMerges(): List<NoteMergeRow>
    @Update suspend fun updateMerge(row: NoteMergeRow)
    @Insert suspend fun startMerge(row: NoteMergeRow)
    @Query("UPDATE note_merge SET safety=NULL, members=NULL WHERE scope=:scope AND device=:device")
    suspend fun finishMerge(scope: String, device: String)
    @Query("DELETE FROM note_merge") suspend fun clearMerge()

    @Query("SELECT * FROM note_sync_heads WHERE scope=:scope AND noteId=:id")
    suspend fun syncHead(scope:String, id:String): NoteSyncHead?
    @Query("SELECT noteId FROM note_sync_heads WHERE scope=:scope AND cloudRevision=0 ORDER BY noteId")
    suspend fun newPublications(scope:String): List<String>
    @Query("SELECT EXISTS(SELECT 1 FROM note_sync_heads WHERE cloudRevision=0)")
    suspend fun hasNewPublications(): Boolean
    @Query("""SELECT n.id FROM notes n JOIN note_sync_heads h ON h.noteId=n.id
        WHERE h.scope=:scope AND h.cloudRevision>0 AND n.protected=0 AND n.deletedAt IS NULL""")
    suspend fun sharedActiveIds(scope: String): List<String>
    @Query("""SELECT $NOTE_COLUMNS FROM notes n JOIN note_sync_heads h ON n.id=h.noteId
        WHERE h.scope=:scope AND h.cloudRevision>0 AND n.protected=0 AND n.deletedAt IS NULL
        ORDER BY n.id LIMIT 100 OFFSET :offset""")
    suspend fun sharedActivePrefixes(scope:String,offset:Int):List<NoteRow>
    @Transaction suspend fun sharedActivePage(scope:String,offset:Int):List<NoteRow> =
        sharedActivePrefixes(scope,offset).map { completeNote(it) }
    @Query("""SELECT noteId FROM note_sync_heads WHERE scope=:scope AND pendingUpload IS NOT NULL
        UNION SELECT noteId FROM note_purges WHERE scope=:scope""")
    suspend fun pendingOrderPacketOwners(scope:String):List<String>
    @Query("SELECT * FROM note_sync_heads") suspend fun allSyncHeads(): List<NoteSyncHead>
    @Upsert suspend fun putSyncHead(head:NoteSyncHead)
    @Query("SELECT EXISTS(SELECT 1 FROM note_drafts WHERE noteId=:id)")
    suspend fun hasDraftFor(id:String): Boolean
    @Query("SELECT $NOTE_COLUMNS FROM notes n WHERE n.id=:id") suspend fun notePrefix(id: String): NoteRow?
    @Query("SELECT $NOTE_COLUMNS FROM notes n ORDER BY n.id LIMIT :limit OFFSET :offset")
    suspend fun pagePrefixes(limit: Int, offset: Int): List<NoteRow>
    @Query("SELECT $NOTE_COLUMNS FROM notes n ORDER BY n.id") fun observeRowPrefixes(): Flow<List<NoteRow>>
    @Query("SELECT $DRAFT_COLUMNS FROM note_drafts WHERE noteId=:id") suspend fun draftPrefixesFor(id:String):List<NoteDraftRow>
    @Query("SELECT $DRAFT_COLUMNS FROM note_drafts ORDER BY id") suspend fun draftPrefixes(): List<NoteDraftRow>
    @Query("SELECT $DRAFT_COLUMNS FROM note_drafts WHERE id=:id") suspend fun draftPrefix(id: String): NoteDraftRow?
    @Query("SELECT substr(payload,:offset,$NOTE_READ_BYTES) FROM notes WHERE id=:id")
    suspend fun notePart(id: String, offset: Int): ByteArray
    @Query("SELECT substr(payload,:offset,$NOTE_READ_BYTES) FROM note_drafts WHERE id=:id")
    suspend fun draftPart(id: String, offset: Int): ByteArray

    private suspend fun completeNote(row: NoteRow): NoteRow = if (row.payload.size < NOTE_READ_BYTES) row
        else row.copy(payload = completePayload(row.payload) { notePart(row.id, it) })
    private suspend fun completeDraft(row: NoteDraftRow): NoteDraftRow = if (row.payload.size < NOTE_READ_BYTES) row
        else row.copy(payload = completePayload(row.payload) { draftPart(row.id, it) })

    @Transaction suspend fun note(id: String): NoteRow? = notePrefix(id)?.let { completeNote(it) }
    @Transaction suspend fun page(limit: Int = 100, offset: Int = 0): List<NoteRow> =
        pagePrefixes(limit, offset).map { completeNote(it) }
    @Transaction suspend fun draft(id: String): NoteDraftRow? = draftPrefix(id)?.let { completeDraft(it) }
    @Transaction suspend fun drafts(): List<NoteDraftRow> = draftPrefixes().map { completeDraft(it) }
    @Transaction suspend fun draftsFor(id:String): List<NoteDraftRow> = draftPrefixesFor(id).map { completeDraft(it) }
    @Query("SELECT * FROM note_labels ORDER BY id") suspend fun labels(): List<NoteLabelRow>
    @Query("SELECT EXISTS(SELECT 1 FROM notes WHERE protected=1) OR EXISTS(SELECT 1 FROM note_drafts WHERE protected=1)")
    suspend fun hasProtectedContent(): Boolean
    @Query("""SELECT id FROM notes n WHERE deletedAt<=:cutoff AND (:unlocked OR protected=0)
        AND NOT EXISTS(SELECT 1 FROM note_drafts d WHERE d.noteId=n.id)""")
    suspend fun expiredNoteIds(cutoff: Long, unlocked: Boolean): List<String>
    @Query("SELECT * FROM notes_state WHERE id=1") suspend fun state(): NotesStateRow?
    @Query("UPDATE notes_state SET rankFloor=:floor WHERE id=1 AND (rankFloor IS NULL OR rankFloor>:floor)")
    suspend fun lowerRankFloor(floor:Long)
    @Upsert suspend fun put(row: NoteRow)
    @Upsert suspend fun putDraft(row: NoteDraftRow)
    @Upsert suspend fun putLabel(row: NoteLabelRow)
    @Upsert suspend fun putState(row: NotesStateRow)
    @Query("DELETE FROM notes WHERE id=:id") suspend fun delete(id: String)
    @Query("DELETE FROM note_drafts WHERE id=:id") suspend fun deleteDraft(id: String)
    @Query("DELETE FROM note_labels WHERE id=:id") suspend fun deleteLabel(id: String)
    @Query("DELETE FROM notes_state") suspend fun clearState()
    @Query("DELETE FROM notes") suspend fun clearNotes()
    @Query("DELETE FROM note_drafts") suspend fun clearDrafts()
    @Query("DELETE FROM note_labels") suspend fun clearLabels()
}
@Database(entities = [NoteRow::class, NoteDraftRow::class, NoteLabelRow::class, NotesStateRow::class, NoteSyncHead::class, NoteMergeRow::class, NotePurge::class, NoteOrderIntentRow::class, NotePhotoRow::class], version = 13, exportSchema = true)
abstract class NotesDatabase : RoomDatabase() {
    abstract fun dao(): NotesDao
    companion object {
        val MIGRATION_1_2 = object:androidx.room.migration.Migration(1,2) {
            override fun migrate(db:androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE notes_state ADD COLUMN keyGeneration TEXT NOT NULL DEFAULT ''")
            }
        }
        val MIGRATION_2_3 = object:androidx.room.migration.Migration(2,3) {
            override fun migrate(db:androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE note_sync_heads (scope TEXT NOT NULL, noteId TEXT NOT NULL, cloudRevision INTEGER NOT NULL, payloadHash BLOB NOT NULL, PRIMARY KEY(scope,noteId), FOREIGN KEY(noteId) REFERENCES notes(id) ON UPDATE NO ACTION ON DELETE CASCADE)")
                db.execSQL("CREATE INDEX index_note_sync_heads_noteId ON note_sync_heads(noteId)")
            }
        }
        val MIGRATION_3_4 = object:androidx.room.migration.Migration(3,4) {
            override fun migrate(db:androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE notes ADD COLUMN authoredEdit BLOB")
                db.execSQL("ALTER TABLE note_drafts ADD COLUMN authoredEdit BLOB")
            }
        }
        val MIGRATION_4_5 = object:androidx.room.migration.Migration(4,5) {
            override fun migrate(db:androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE note_sync_heads ADD COLUMN pendingUpload BLOB")
            }
        }
        val MIGRATION_5_6 = object:androidx.room.migration.Migration(5,6) {
            override fun migrate(db:androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE note_drafts ADD COLUMN creationScope TEXT")
            }
        }
        val MIGRATION_6_7 = object:androidx.room.migration.Migration(6,7) {
            override fun migrate(db:androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE note_merge (scope TEXT NOT NULL PRIMARY KEY, device TEXT NOT NULL, safety BLOB, members BLOB)")
            }
        }
        val MIGRATION_7_8 = object: androidx.room.migration.Migration(7,8) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE note_merge ADD COLUMN discoveryCursor TEXT")
                db.execSQL("ALTER TABLE note_merge ADD COLUMN discoveryReady INTEGER NOT NULL DEFAULT 0")
            }
        }
        val MIGRATION_8_9 = object: androidx.room.migration.Migration(8,9) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE note_purges (scope TEXT NOT NULL, noteId TEXT NOT NULL, base INTEGER NOT NULL, operation TEXT NOT NULL, creation TEXT, PRIMARY KEY(scope,noteId))")
            }
        }
        val MIGRATION_9_10 = object: androidx.room.migration.Migration(9,10) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE note_purges ADD COLUMN expiredBinTime INTEGER")
            }
        }
        val MIGRATION_10_11 = object: androidx.room.migration.Migration(10,11) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS note_order_intents (groupId TEXT NOT NULL PRIMARY KEY, payload BLOB NOT NULL)")
            }
        }
        val MIGRATION_11_12 = object: androidx.room.migration.Migration(11,12) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE notes_state ADD COLUMN rankFloor INTEGER")
            }
        }
        val MIGRATION_12_13 = object: androidx.room.migration.Migration(12,13) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("""CREATE TABLE note_photos (id TEXT NOT NULL PRIMARY KEY, noteId TEXT, draftId TEXT, payload BLOB NOT NULL,
                    FOREIGN KEY(noteId) REFERENCES notes(id) ON UPDATE NO ACTION ON DELETE CASCADE,
                    FOREIGN KEY(draftId) REFERENCES note_drafts(id) ON UPDATE NO ACTION ON DELETE CASCADE)""")
                db.execSQL("CREATE INDEX index_note_photos_noteId ON note_photos(noteId)")
                db.execSQL("CREATE INDEX index_note_photos_draftId ON note_photos(draftId)")
            }
        }
        @Volatile private var instance: NotesDatabase? = null
        fun get(context: Context) = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(context.applicationContext, NotesDatabase::class.java,
                File(context.noBackupFilesDir, "notes.db").absolutePath).addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12, MIGRATION_12_13).build().also { instance = it }
        }
    }
}
