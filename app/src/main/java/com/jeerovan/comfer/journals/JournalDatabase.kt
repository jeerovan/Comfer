package com.jeerovan.comfer.journals

import android.content.Context
import androidx.room.*
import kotlinx.coroutines.flow.Flow
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

@Entity(tableName = "journal_entries", indices = [Index(value = ["day", "createdAt", "id"]), Index("deletedAt"), Index(value = ["deletedAt", "day", "createdAt", "id"])])
@kotlinx.serialization.Serializable
data class JournalEntry(
    @PrimaryKey val id: String = UUID.randomUUID().toString(),
    val day: Long = LocalDate.now().toEpochDay(),
    val zone: String = ZoneId.systemDefault().id,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = createdAt,
    val text: String = "",
    val image: String? = null,
    val revision: Long = 0,
    val deletedAt: Long? = null,
    val needsReview: String? = null,
)

/** Composer and each entry's edit buffer have different keys. IDs survive retries and restarts. */
@Entity(tableName = "journal_drafts")
@kotlinx.serialization.Serializable
data class JournalDraft(
    @PrimaryKey val key: String = "composer",
    val entryId: String = UUID.randomUUID().toString(),
    val day: Long = LocalDate.now().toEpochDay(),
    val zone: String = ZoneId.systemDefault().id,
    val text: String = "",
    val image: String? = null,
    val prompt: Int = 0,
    val language: String = java.util.Locale.getDefault().toLanguageTag(),
    val createdAt: Long? = null,
    val baseRevision: Long = -1,
    val revision: Long = 0,
) {
    val hasContent: Boolean get() = text.isNotBlank() || image != null
}

@Entity(tableName = "journal_segments", primaryKeys = ["sessionId", "segmentId"])
@kotlinx.serialization.Serializable
data class JournalSegment(
    val sessionId: String, val segmentId: Int, val entryId: String,
    val finalized: String, val provisional: String = "", val settled: Boolean = false,
)

/** Local revision identity. Account authorization is checked separately on publication. */
@Entity(tableName = "journal_local_changes", foreignKeys = [ForeignKey(
    entity = JournalEntry::class, parentColumns = ["id"], childColumns = ["entryId"],
    onDelete = ForeignKey.CASCADE)])
data class JournalLocalChange(@PrimaryKey val entryId: String, val revision: Long,
    val mutationId: String, val editedAtMillis: Long)

@Entity(tableName="journal_sync_links",primaryKeys=["scope","entryId"],indices=[Index("entryId")],
    foreignKeys=[ForeignKey(entity=JournalEntry::class,parentColumns=["id"],childColumns=["entryId"],onDelete=ForeignKey.CASCADE)])
data class JournalSyncLink(val scope:String,val entryId:String,val cloudRevision:Long,val localRevision:Long)

/** The installation's enrolled account when this Journal was created. Older rows
 * enter through first merge, which can preserve independently created copies. */
@Entity(tableName = "journal_creation_scopes", foreignKeys = [ForeignKey(
    entity = JournalEntry::class, parentColumns = ["id"], childColumns = ["entryId"],
    onDelete = ForeignKey.CASCADE)], indices = [Index("scope")])
data class JournalCreationScope(@PrimaryKey val entryId: String, val scope: String)

/** A frozen first-merge source. Text and media remain in a protected draft. */
@Entity(tableName = "journal_merge_captures", primaryKeys = ["scope", "copyId"])
data class JournalMergeCapture(val scope: String, val copyId: String, val originalId: String,
    val updatedAt: Long, val deletedAt: Long?, val mutation: String?, val editedAtMillis: Long?)

@Entity(tableName = "journal_read_progress")
data class JournalReadProgress(@PrimaryKey val scope: String, val cursor: String?, val snapshot: String?,
    val page: String?, val finishing: Boolean)

@Entity(tableName="journal_sync_purges",primaryKeys=["scope","entryId"])
data class JournalSyncPurge(val scope:String,val entryId:String,val cloudRevision:Long,val mutation:String,
    val utcMicros:Long,val replacement:String)

data class JournalCloudRevision(val entry: JournalEntry, val localChange: JournalLocalChange?)

@Entity(tableName = "journal_state")
data class JournalState(@PrimaryKey val id: Int = 1, val generation: Long = 0,
    @ColumnInfo(defaultValue = "0") val storageVersion: Int = 0,
    @ColumnInfo(defaultValue = "0") val moduleLocked: Boolean = false,
    @ColumnInfo(defaultValue = "0") val cleanupPending: Boolean = false)

internal const val JOURNAL_WIDE_FIELD = "!journal-wide-field!"
private const val JOURNAL_ENTRIES_FIELDS = "id, day, zone, createdAt, updatedAt, CASE WHEN length(CAST(text AS BLOB)) > 262144 THEN '$JOURNAL_WIDE_FIELD' ELSE text END AS text, image, revision, deletedAt, needsReview"
private const val JOURNAL_DRAFTS_FIELDS = "`key`, entryId, day, zone, CASE WHEN length(CAST(text AS BLOB)) > 262144 THEN '$JOURNAL_WIDE_FIELD' ELSE text END AS text, image, prompt, language, createdAt, baseRevision, revision"
private const val JOURNAL_SEGMENTS_FIELDS = "sessionId, segmentId, entryId, CASE WHEN length(CAST(finalized AS BLOB)) > 262144 THEN '$JOURNAL_WIDE_FIELD' ELSE finalized END AS finalized, CASE WHEN length(CAST(provisional AS BLOB)) > 262144 THEN '$JOURNAL_WIDE_FIELD' ELSE provisional END AS provisional, settled"

@Dao
interface JournalRowQueries {
    @Insert suspend fun insertDelivery(row: JournalDelivery): Long
    @Insert suspend fun insertDeliveryPart(row: JournalDeliveryPart)
    @Query("SELECT operation FROM journal_inbox WHERE scope=:scope AND wireId=:wire AND revision=:revision")
    suspend fun deliveryOperation(scope: String, wire: String, revision: Long): String?
    @Query("SELECT * FROM journal_inbox WHERE scope=:scope ORDER BY sequence LIMIT 1")
    suspend fun firstDelivery(scope: String): JournalDelivery?
    @Query("SELECT EXISTS(SELECT 1 FROM journal_inbox WHERE scope=:scope)")
    suspend fun hasDeliveries(scope: String): Boolean
    @Query("SELECT bytes FROM journal_inbox_parts WHERE sequence=:sequence AND kind=:kind ORDER BY part")
    suspend fun deliveryParts(sequence: Long, kind: String): List<ByteArray>
    @Query("DELETE FROM journal_inbox WHERE scope=:scope AND sequence=:sequence")
    suspend fun finishDelivery(scope: String, sequence: Long): Int

    @Query("""SELECT EXISTS(SELECT 1 FROM journal_upload_parts p JOIN journal_local_changes c
        ON c.entryId=p.entryId AND c.mutationId=p.mutation
        WHERE p.scope=:scope AND p.entryId=:id AND p.kind='header' AND p.part=0)""")
    suspend fun hasPreparedUpload(scope: String, id: String): Boolean
    @Insert suspend fun putUploadPart(part: JournalUploadPart)
    @Query("SELECT bytes FROM journal_upload_parts WHERE scope=:scope AND entryId=:id AND mutation=:mutation AND kind=:kind ORDER BY part")
    suspend fun uploadParts(scope: String, id: String, mutation: String, kind: String): List<ByteArray>
    @Query("DELETE FROM journal_upload_parts WHERE scope=:scope AND entryId=:id AND mutation=:mutation")
    suspend fun clearUploadParts(scope: String, id: String, mutation: String)

    @Query("SELECT * FROM journal_read_progress WHERE scope=:scope") suspend fun readProgress(scope: String): JournalReadProgress?
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun saveProgress(progress: JournalReadProgress)
    @Query("""SELECT l.* FROM journal_sync_links l JOIN journal_entries e ON l.entryId=e.id
        JOIN journal_local_changes c ON c.entryId=e.id AND c.revision=e.revision
        WHERE l.scope=:scope AND e.revision!=l.localRevision ORDER BY l.entryId""")
    suspend fun changedLinked(scope: String): List<JournalSyncLink>
    @Query("SELECT entryId FROM journal_sync_purges WHERE scope=:scope ORDER BY entryId")
    suspend fun queuedPurges(scope: String): List<String>

    @Query("""SELECT e.id FROM journal_entries e WHERE e.needsReview IS NULL
        AND (e.deletedAt IS NULL OR e.deletedAt > :archiveCutoff)
        AND NOT EXISTS (SELECT 1 FROM journal_sync_links l WHERE l.entryId=e.id)
        AND NOT EXISTS (SELECT 1 FROM journal_creation_scopes s WHERE s.entryId=e.id)
        AND NOT EXISTS (SELECT 1 FROM journal_merge_captures m WHERE m.copyId=e.id)
        ORDER BY e.id""")
    suspend fun unassignedMergeIds(archiveCutoff: Long): List<String>

    @Query("SELECT * FROM journal_merge_captures WHERE scope=:scope AND copyId=:id")
    suspend fun mergeCapture(scope: String, id: String): JournalMergeCapture?

    @Insert suspend fun rememberMerge(capture: JournalMergeCapture)
    @Query("SELECT * FROM journal_merge_captures WHERE scope=:scope ORDER BY copyId")
    suspend fun capturedMerges(scope: String): List<JournalMergeCapture>
    @Query("DELETE FROM journal_merge_captures WHERE scope=:scope AND copyId=:id")
    suspend fun finishMerge(scope: String, id: String)
    @Query("SELECT scope FROM journal_creation_scopes WHERE entryId=:id") suspend fun creationOwner(id: String): String?
    @Insert suspend fun rememberCreation(scope: JournalCreationScope)
    @Query("""SELECT s.entryId FROM journal_creation_scopes s
        JOIN journal_entries e ON e.id=s.entryId
        JOIN journal_local_changes c ON c.entryId=e.id AND c.revision=e.revision
        WHERE s.scope=:scope AND NOT EXISTS
        (SELECT 1 FROM journal_sync_links l WHERE l.entryId=s.entryId)
        AND NOT EXISTS (SELECT 1 FROM journal_merge_captures m WHERE m.copyId=s.entryId)
        ORDER BY s.entryId""")
    suspend fun unpublishedCreations(scope: String): List<String>

    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun recordChange(change: JournalLocalChange)
    @Query("SELECT * FROM journal_local_changes WHERE entryId=:id") suspend fun localChange(id: String): JournalLocalChange?
    @Query("SELECT * FROM journal_state WHERE id=1") suspend fun storageState(): JournalState?
    @Query("SELECT $JOURNAL_SEGMENTS_FIELDS FROM journal_segments ORDER BY sessionId,segmentId") suspend fun allSegments(): List<JournalSegment>
    @Query("SELECT COALESCE(MAX(generation),0) FROM journal_state") suspend fun generation(): Long
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun state(state: JournalState)
    @Query("SELECT $JOURNAL_SEGMENTS_FIELDS FROM journal_segments WHERE entryId IN (SELECT id FROM journal_entries) ORDER BY sessionId,segmentId") suspend fun exportSegments(): List<JournalSegment>
    @Query("SELECT $JOURNAL_ENTRIES_FIELDS FROM journal_entries ORDER BY day,createdAt,id") suspend fun exportEntries(): List<JournalEntry>
    @Query("SELECT $JOURNAL_DRAFTS_FIELDS FROM journal_drafts ORDER BY `key`") suspend fun exportDrafts(): List<JournalDraft>
    @Query("DELETE FROM journal_entries") suspend fun clearEntries()
    @Query("DELETE FROM journal_drafts") suspend fun clearDrafts()
    @Query("SELECT image FROM journal_entries WHERE image IS NOT NULL UNION SELECT image FROM journal_drafts WHERE image IS NOT NULL") suspend fun referencedImages(): List<String>
    @Query("DELETE FROM journal_segments WHERE entryId NOT IN (SELECT id FROM journal_entries)") suspend fun removeOrphanSegments()
    @Query("DELETE FROM journal_segments") suspend fun clearSegments()

    @Query("SELECT $JOURNAL_ENTRIES_FIELDS FROM journal_entries WHERE day=:day AND deletedAt IS NULL ORDER BY createdAt,id LIMIT :limit OFFSET :offset")
    suspend fun page(day: Long, limit: Int = 50, offset: Int = 0): List<JournalEntry>
    @Query("SELECT * FROM (SELECT $JOURNAL_ENTRIES_FIELDS FROM journal_entries WHERE day<=:day AND deletedAt IS NULL ORDER BY day DESC,createdAt DESC,id DESC LIMIT :limit OFFSET :offset) ORDER BY day,createdAt,id")
    fun observeDay(day: Long, limit: Int, offset: Int = 0): Flow<List<JournalEntry>>
    @Query("SELECT * FROM (SELECT $JOURNAL_ENTRIES_FIELDS FROM journal_entries WHERE day<=:day AND deletedAt IS NULL ORDER BY day DESC,createdAt DESC,id DESC LIMIT :limit OFFSET :offset) ORDER BY day,createdAt,id")
    suspend fun observeDayRows(day: Long, limit: Int, offset: Int = 0): List<JournalEntry>
    @Query("SELECT DISTINCT day FROM journal_entries WHERE deletedAt IS NULL AND day<:day ORDER BY day DESC LIMIT 1")
    suspend fun previousDay(day: Long): Long?
    @Query("SELECT DISTINCT day FROM journal_entries WHERE deletedAt IS NULL AND day>:day ORDER BY day LIMIT 1")
    suspend fun nextDay(day: Long): Long?
    @Query("SELECT $JOURNAL_ENTRIES_FIELDS FROM journal_entries WHERE id=:id") suspend fun entry(id: String): JournalEntry?
    @Query("SELECT entryId FROM journal_drafts WHERE `key`=:key") suspend fun draftEntryId(key: String): String?
    @Query("SELECT $JOURNAL_DRAFTS_FIELDS FROM journal_drafts WHERE `key`=:key") suspend fun draft(key: String = "composer"): JournalDraft?
    @Query("SELECT $JOURNAL_DRAFTS_FIELDS FROM journal_drafts WHERE `key`='composer'") fun observeDraft(): Flow<JournalDraft?>
    @Insert(onConflict = OnConflictStrategy.ABORT) suspend fun insert(entry: JournalEntry)
    @Update suspend fun update(entry: JournalEntry)
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putDraft(draft: JournalDraft)
    @Query("DELETE FROM journal_drafts WHERE `key`=:key") suspend fun removeDraft(key: String)
    @Query("SELECT $JOURNAL_ENTRIES_FIELDS FROM journal_entries WHERE deletedAt IS NOT NULL AND (deletedAt>:cutoff OR id IN (SELECT entryId FROM journal_drafts WHERE `key` LIKE 'edit:%')) ORDER BY deletedAt DESC LIMIT :limit OFFSET :offset")
    fun trash(cutoff: Long = System.currentTimeMillis() - 7L * 24 * 60 * 60 * 1000, limit: Int = 100, offset: Int = 0): Flow<List<JournalEntry>>
    @Query("SELECT $JOURNAL_ENTRIES_FIELDS FROM journal_entries WHERE deletedAt IS NOT NULL AND (deletedAt>:cutoff OR id IN (SELECT entryId FROM journal_drafts WHERE `key` LIKE 'edit:%')) ORDER BY deletedAt DESC LIMIT :limit OFFSET :offset")
    suspend fun trashRows(cutoff: Long = System.currentTimeMillis() - 7L * 24 * 60 * 60 * 1000, limit: Int = 100, offset: Int = 0): List<JournalEntry>
    @Query("SELECT $JOURNAL_ENTRIES_FIELDS FROM journal_entries WHERE deletedAt IS NOT NULL AND deletedAt<=:cutoff AND id NOT IN (SELECT entryId FROM journal_drafts WHERE `key` LIKE 'edit:%') LIMIT 100")
    suspend fun expired(cutoff: Long): List<JournalEntry>
    @Query("SELECT $JOURNAL_ENTRIES_FIELDS FROM journal_entries WHERE deletedAt IS NOT NULL LIMIT 100") suspend fun trashForPurge(): List<JournalEntry>
    @Query("DELETE FROM journal_entries WHERE id=:id AND revision=:expected AND deletedAt IS NOT NULL AND NOT EXISTS (SELECT 1 FROM journal_merge_captures WHERE copyId=:id)")
    suspend fun deletePermanently(id: String, expected: Long): Int
    @Query("DELETE FROM journal_segments WHERE entryId=:id") suspend fun deleteSegments(id: String)
    @Insert(onConflict=OnConflictStrategy.REPLACE) suspend fun link(link:JournalSyncLink)
    @Query("SELECT * FROM journal_sync_links WHERE entryId=:id") suspend fun links(id:String):List<JournalSyncLink>
    @Query("DELETE FROM journal_entries WHERE id=:id AND revision=:revision") suspend fun removeAcceptedPurge(id:String,revision:Long):Int
    @Query("UPDATE journal_sync_purges SET cloudRevision=:base WHERE scope=:scope AND entryId=:id AND mutation=:edit")
    suspend fun rebasePurge(scope: String, id: String, edit: String, base: Long)
    @Insert suspend fun queuePurge(purge:JournalSyncPurge)
    @Query("SELECT * FROM journal_sync_purges WHERE scope=:scope AND entryId=:id") suspend fun pendingPurge(scope:String,id:String):JournalSyncPurge?
    @Query("DELETE FROM journal_sync_purges WHERE scope=:scope AND entryId=:id AND mutation=:op")
    suspend fun acknowledgePurge(scope:String,id:String,op:String)
    @Transaction suspend fun purge(id: String, expected: Long): Int {
        val shared = links(id)
        if(shared.isNotEmpty() && draftEntryId("edit:$id")!=null) return 0
        val deleted = deletePermanently(id, expected)
        if(deleted==1) for(link in shared){
            queuePurge(JournalSyncPurge(link.scope,id,link.cloudRevision,UUID.randomUUID().toString(),
                System.currentTimeMillis()*1000L,UUID.randomUUID().toString()))
        }
        if (deleted == 1) { removeDraft("edit:$id"); deleteSegments(id) }
        return deleted
    }
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun segment(segment: JournalSegment)
    @Query("SELECT $JOURNAL_SEGMENTS_FIELDS FROM journal_segments WHERE entryId=:id ORDER BY sessionId,segmentId") suspend fun segments(id: String): List<JournalSegment>
}

@Database(entities = [JournalEntry::class, JournalDraft::class, JournalSegment::class, JournalState::class, JournalLocalChange::class, JournalSyncLink::class, JournalSyncPurge::class, JournalCreationScope::class, JournalReadProgress::class, JournalMergeCapture::class, JournalUploadPart::class, JournalDelivery::class, JournalDeliveryPart::class], version = 12, exportSchema = true)
abstract class JournalDatabase : RoomDatabase() {
    private val activeJournalEditors = java.util.WeakHashMap<JournalStore, String>()
    @Synchronized internal fun openedEditor(store: JournalStore, id: String) { activeJournalEditors[store] = id }
    @Synchronized internal fun closedEditor(store: JournalStore, id: String? = null) {
        if (id == null || activeJournalEditors[store] == id) activeJournalEditors.remove(store)
    }
    @Synchronized internal fun editing(id: String): Boolean = activeJournalEditors.containsValue(id)

    abstract fun rowQueries(): JournalRowQueries
    private val windowReader by lazy { JournalRawDao(this, rowQueries()) }
    fun rawDao(): JournalRawDao = windowReader
    internal var storageContext: Context? = null
    internal var cipher: JournalCipher = KeystoreJournalCipher()
    private val contentDao by lazy { JournalDao(this) }
    fun dao(): JournalDao = contentDao
    companion object {
        @Volatile private var instance: JournalDatabase? = null
        fun get(context: Context): JournalDatabase = instance ?: synchronized(this) {
            instance ?: open(context, File(context.noBackupFilesDir, "journals.db").absolutePath)
                .also { instance = it }
        }
        /** Shared production/test factory so upgrade tests cover the registered paths. */
        internal fun open(context: Context, path: String): JournalDatabase =
            Room.databaseBuilder(context.applicationContext, JournalDatabase::class.java, path)
                .addMigrations(*JOURNAL_MIGRATIONS)
                .addCallback(object : Callback() {
                    override fun onOpen(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                        db.query("PRAGMA secure_delete=ON").use { it.moveToFirst() }
                    }
                }).build().also { it.storageContext = context.applicationContext }
    }
}

class JournalConflict : IllegalStateException("Journal changed; reopen it before saving")

/** A transaction either consumes this exact durable draft or leaves it available for retry. */
class JournalStore(val db: JournalDatabase, private val creationScope: () -> String? = { null }) {
    internal var prepareConfirmed: (suspend (JournalDatabase, JournalCloudRevision) -> Unit)? = null
    private suspend fun insertCreation(entry: JournalEntry) {
        dao.insert(entry)
        creationScope()?.let { db.rawDao().rememberCreation(JournalCreationScope(entry.id, it)) }
    }

    val dao = db.dao()
    private var observedGeneration: Long? = null
    private suspend fun verifyGeneration() {
        val current = dao.generation()
        if(observedGeneration != null && observedGeneration != current) throw JournalConflict()
        observedGeneration = current
    }
    private suspend fun recordChange(entry: JournalEntry, editedAtMillis: Long) {
        if (entry.needsReview != null) return
        val change = JournalLocalChange(entry.id, entry.revision, UUID.randomUUID().toString(), editedAtMillis)
        db.rawDao().recordChange(change)
        if (db.rawDao().storageState()?.moduleLocked == true)
            prepareConfirmed?.invoke(db, JournalCloudRevision(entry, change))
    }

    /** Resolve a complete local revision under the Journal lock before staging text or media.
     * A legacy eligible entry has no recorded mutation until first merge assigns it one. */
    suspend fun cloudRevision(id: String): JournalCloudRevision? = db.withTransaction {
        val entry = dao.entry(id) ?: return@withTransaction null
        if (entry.needsReview != null) return@withTransaction null
        val change = db.rawDao().localChange(id)?.takeIf { it.revision == entry.revision }
        JournalCloudRevision(entry, change)
    }

    suspend fun beginEdit(entry: JournalEntry): JournalDraft = db.withTransaction {
        verifyGeneration()
        val current = dao.entry(entry.id) ?: throw JournalConflict()
        if(current.revision != entry.revision || current.deletedAt != null) throw JournalConflict()
        val draft = dao.draft("edit:${entry.id}") ?: JournalDraft(key = "edit:${entry.id}", entryId = entry.id,
            day = entry.day, zone = entry.zone, createdAt = entry.createdAt, text = entry.text, image = entry.image, baseRevision = entry.revision).also { dao.putDraft(it) }
        db.openedEditor(this@JournalStore, entry.id)
        draft
    }

    /** An edit buffer also exists after merely viewing a row. Discard it only
     * when no editor can still type into it and every editable field is unchanged. */
    internal suspend fun retainedEditDraft(entry: JournalEntry): JournalDraft? {
        val draft = dao.draft("edit:${entry.id}") ?: return null
        if (db.editing(entry.id) || draft.entryId != entry.id || draft.text != entry.text ||
            draft.image != entry.image || draft.day != entry.day || draft.createdAt != entry.createdAt) return draft
        dao.removeDraft(draft.key)
        return null
    }

    suspend fun discardDraft(key: String) = db.withTransaction {
        verifyGeneration()
        dao.removeDraft(key)
        if (key.startsWith("edit:")) db.closedEditor(this@JournalStore, key.removePrefix("edit:"))
    }
    suspend fun ensureDraft(): JournalDraft = db.withTransaction {
        verifyGeneration()
        val existing = dao.draft()
        if (existing != null && dao.entry(existing.entryId) == null) existing
        else JournalDraft().also { dao.putDraft(it) }
    }
    suspend fun saveDraft(draft: JournalDraft): JournalDraft = db.withTransaction {
        verifyGeneration()
        val current = dao.draft(draft.key)
        if (current != null && (current.entryId != draft.entryId || current.revision != draft.revision)) throw JournalConflict()
        if (current == draft) return@withTransaction current
        draft.copy(revision = draft.revision + 1).also { dao.putDraft(it) }
    }
    suspend fun submit(draft: JournalDraft, now: Long = System.currentTimeMillis()): JournalEntry = db.withTransaction {
        verifyGeneration()
        // A retry after commit returns the same row without consuming a newer composer.
        dao.entry(draft.entryId)?.let { return@withTransaction it }
        checkJournalTextSize(draft.text)
        require(draft.hasContent) { "Write something or add an image" }
        val current = dao.draft(draft.key) ?: throw JournalConflict()
        if (current != draft) throw JournalConflict()
        val entry = JournalEntry(id = draft.entryId, day = draft.day, zone = draft.zone,
            createdAt = draft.creationTime(now), updatedAt = now, text = draft.text, image = draft.image)
        insertCreation(entry)
        recordChange(entry, now)
        dao.removeDraft(draft.key)
        if (draft.key == "composer") dao.putDraft(JournalDraft(language = draft.language, prompt = (draft.prompt + 1 + kotlin.random.Random.nextInt(3)) % 4))
        entry
    }
    suspend fun speech(draft: JournalDraft, session: String, segment: Int, committed: String, provisional: String, finished: Boolean, review: Boolean, reason: String? = null, segmentFinal: String = committed, segmentRecovery: String = provisional, segmentSettled: Boolean = finished): JournalEntry? = db.withTransaction {
        verifyGeneration()
        // Closing a capture rotates its composer. Late recognition and retries after
        // reopening cannot replace a recovery decision, recreate a purged row or publish a prefix.
        val current = dao.entry(draft.entryId)
        if (current?.deletedAt != null || db.rawDao().draftEntryId(draft.key) != draft.entryId ||
            (current != null && current.needsReview == null)) return@withTransaction current
        val text = listOf(committed, provisional).filter { it.isNotBlank() }.joinToString(" ")
        checkJournalTextSize(text)
        if (text.isBlank() && draft.image == null) return@withTransaction null
        val entry = (current ?: JournalEntry(id = draft.entryId, day = draft.day, zone = draft.zone, createdAt = draft.creationTime(), image = draft.image)).copy(
            text = text, updatedAt = System.currentTimeMillis(), revision = (current?.revision ?: -1) + 1,
            needsReview = if (!finished || review) reason ?: "Interrupted or unconfirmed dictation" else null)
        if (current == null) insertCreation(entry) else {
            dao.update(entry)
        }
        recordChange(entry, entry.updatedAt)
        dao.segment(JournalSegment(session, segment, entry.id, segmentFinal, segmentRecovery, segmentSettled))
        if (finished) {
            if (draft.key == "composer") dao.putDraft(JournalDraft(language = draft.language, prompt = (draft.prompt + 1) % 4))
            else dao.removeDraft(draft.key)
        }
        entry
    }
    suspend fun saveEdit(entry: JournalEntry, text: String, image: String?, createdAt: Long = entry.createdAt, day: Long = entry.day): JournalEntry = db.withTransaction {
        verifyGeneration()
        require(text.isNotBlank() || image != null)
        val current = dao.entry(entry.id) ?: throw JournalConflict()
        if (current.revision != entry.revision || current.deletedAt != null) throw JournalConflict()
        if (current.text != text) checkJournalTextSize(text)
        if (current.needsReview != null || current.text != text || current.image != image || current.createdAt != createdAt || current.day != day) {
            val saved = current.copy(text = text, image = image, createdAt = createdAt, day = day,
                updatedAt = System.currentTimeMillis(), revision = current.revision + 1, needsReview = null)
            dao.update(saved)
            recordChange(saved, saved.updatedAt)
        }
        dao.removeDraft("edit:${entry.id}")
        db.closedEditor(this@JournalStore, entry.id)
        dao.entry(entry.id)!!
    }
    suspend fun delete(entry: JournalEntry, now: Long = System.currentTimeMillis()): JournalEntry = db.withTransaction {
        verifyGeneration()
        val current = dao.entry(entry.id) ?: throw JournalConflict()
        // A repeated swipe callback for the exact successful deletion is harmless.
        // Any edit, restore or replacement still changes the revision/content and is rejected.
        if (entry.deletedAt == null && current.deletedAt != null &&
            current == entry.copy(deletedAt = current.deletedAt, revision = entry.revision + 1)) return@withTransaction current
        if (entry.deletedAt != null || dao.setDeleted(entry.id, entry.revision, now) != 1) throw JournalConflict()
        dao.entry(entry.id)!!.also { recordChange(it, now) }
    }
    suspend fun restore(entry: JournalEntry): JournalEntry = db.withTransaction {
        verifyGeneration()
        if (entry.deletedAt == null || dao.setDeleted(entry.id, entry.revision, null) != 1) throw JournalConflict()
        dao.entry(entry.id)!!.also { recordChange(it, System.currentTimeMillis()) }
    }
}

/** An unset time means the current local time on the composer’s selected calendar day. */
internal fun JournalDraft.creationTime(now: Long = System.currentTimeMillis()): Long = createdAt
    ?: java.time.Instant.ofEpochMilli(now).atZone(ZoneId.of(zone)).let {
        LocalDate.ofEpochDay(day).atTime(it.toLocalTime()).atZone(ZoneId.of(zone)).toInstant().toEpochMilli()
    }
