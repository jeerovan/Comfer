package com.jeerovan.comfer.tasks

import com.jeerovan.comfer.hasPortableIds
import android.content.Context
import androidx.room.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask

@Entity(tableName = "task_authored_edits")
data class TaskAuthoredEdit(@PrimaryKey val taskId: String, val mutation: String, val utcMicros: Long, val deleted: Boolean, val document: String? = null)

private fun TaskItem.contentForSync() = copy(position = 0, updatedAt = 0, notifiedAt = null, version = 1)

internal fun TaskItem.matchesGeneratedOccurrence(definition: TaskSeries): Boolean {
    if (seriesId!=definition.id || completedAt!=null || snoozedUntil!=null) return false
    val template=taskJson.decodeFromString<TaskItem>(definition.template)
    val rule=taskJson.decodeFromString<TaskRepeat>(definition.rule)
    val anchor=java.time.LocalDate.ofEpochDay(requireNotNull(template.day))
    val scheduled=occurrenceDay(anchor,rule,occurrence)?.toEpochDay() ?: return false
    return template.copy(id="${definition.id}:$occurrence",seriesId=definition.id,occurrence=occurrence,day=scheduled,
        completedAt=null,snoozedUntil=null).contentForSync()==contentForSync()
}

internal fun taskAuthoredMicros(): Long {
    val now = java.time.Instant.now()
    return now.epochSecond * 1_000_000 + now.nano / 1000
}

@Entity(tableName = "task_order_intents", primaryKeys = ["listId", "parentKey", "completed"])
data class TaskOrderIntent(
    val listId: String, val parentKey: String, val completed: Boolean,
    val mutation: String, val utcMicros: Long, val members: String,
)

internal data class TaskDrag(val taskId: String, val mutation: String, val utcMicros: Long) {
    companion object {
        fun atDrop(id: String): TaskDrag {
            return TaskDrag(id, java.util.UUID.randomUUID().toString(), taskAuthoredMicros())
        }
    }

    fun capture(snapshot: TaskSnapshot): TaskOrderIntent {
        val item = snapshot.tasks.single { it.id == taskId }
        val siblings = snapshot.tasks.filter {
            it.listId == item.listId && it.parentId == item.parentId &&
                (it.completedAt != null) == (item.completedAt != null)
        }.sortedBy { it.position }.map { it.id }
        return TaskOrderIntent(item.listId, item.parentId.orEmpty(), item.completedAt != null,
            mutation, utcMicros, taskJson.encodeToString(siblings))
    }
}

// Several physical series IDs can represent successive schedules of one repeating item.
@Entity(tableName = "task_series_lineage")
data class TaskSeriesLineage(@PrimaryKey val seriesId: String, val rootId: String)

@Entity(tableName = "task_schedule_edits", primaryKeys = ["rootId", "mutation"])
data class TaskScheduleEdit(
    val rootId: String, val fromSeries: String, val fromOccurrence: Int,
    val mutation: String, val utcMicros: Long, val replacementId: String?, val replacement: String?, val effectiveDay: Long?,
) {
    fun latest(other: TaskScheduleEdit): TaskScheduleEdit {
        require(rootId == other.rootId)
        val comparison = compareValuesBy(this, other, { it.utcMicros }, { it.mutation })
        if (comparison == 0) require(this == other)
        return if (comparison >= 0) this else other
    }
}

@Entity(tableName = "task_list_deletions", primaryKeys = ["scope", "listId"])
data class TaskListDeletion(
    val scope: String, val listId: String, val name: String,
    val utcMicros: Long, val mutation: String, val destination: String?,
)

@Entity(tableName="task_replica_heads", primaryKeys=["scope","kind","wire"])
data class TaskReplicaHead(val scope: String,val kind: String,val wire: String,val logicalId: String,
    val localId: String,val revision: Long,val document: String)

@Entity(tableName="task_replica_state")
data class TaskReplicaState(@PrimaryKey val scope: String,val cursor: String?,val packet: String?)

@Entity(tableName="task_snapshot_pages", primaryKeys=["scope", "page"])
data class TaskSnapshotPage(val scope: String, val page: Int, val base: String?, val body: String)

@Dao
interface TaskDao {
    @Query("SELECT * FROM task_snapshot_pages WHERE scope=:slot ORDER BY page")
    suspend fun snapshotPages(slot: String): List<TaskSnapshotPage>
    @Insert suspend fun stagePage(row: TaskSnapshotPage)
    @Query("DELETE FROM task_snapshot_pages WHERE scope=:slot") suspend fun clearPages(slot: String)
    @Query("SELECT * FROM task_lists ORDER BY position, id") suspend fun lists(): List<TaskList>
    @Query("SELECT * FROM tasks ORDER BY position, id") suspend fun tasks(): List<TaskItem>
    @Query("SELECT * FROM task_series ORDER BY id") suspend fun series(): List<TaskSeries>
    @Query("SELECT * FROM task_preferences WHERE id=1") suspend fun preferences(): TaskPreferences?
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun lists(items: List<TaskList>)
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun tasks(items: List<TaskItem>)
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun series(items: List<TaskSeries>)
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun preferences(item: TaskPreferences)
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun orderIntent(intent: TaskOrderIntent)
    @Query("SELECT * FROM task_order_intents") suspend fun orderIntents(): List<TaskOrderIntent>
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun authoredEdits(rows: List<TaskAuthoredEdit>)
    @Query("SELECT * FROM task_authored_edits WHERE deleted=1 AND utcMicros<=:cutoff ORDER BY utcMicros,taskId")
    suspend fun pendingDeletes(cutoff:Long):List<TaskAuthoredEdit>
    @Query("DELETE FROM task_replica_heads WHERE scope=:slot AND kind='task' AND wire=:wire")
    suspend fun removeReplicaTask(slot:String,wire:String)
    @Query("SELECT * FROM task_authored_edits WHERE taskId = :id") suspend fun authoredEdit(id: String): TaskAuthoredEdit?
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun saveLineage(row: TaskSeriesLineage)
    @Insert suspend fun saveScheduleEdit(row: TaskScheduleEdit)
    @Query("DELETE FROM task_schedule_edits WHERE mutation=:mutation AND replacement IS NULL AND replacementId IS NULL")
    suspend fun cancelStop(mutation:String): Int
    @Query("SELECT * FROM task_series_lineage") suspend fun lineages(): List<TaskSeriesLineage>
    @Query("SELECT rootId FROM task_series_lineage WHERE seriesId = :series") suspend fun rootOf(series: String): String?
    @Query("SELECT * FROM task_schedule_edits WHERE rootId=:root ORDER BY utcMicros DESC, mutation DESC LIMIT 1")
    suspend fun scheduleEdit(root: String): TaskScheduleEdit?
    @Query("""SELECT * FROM task_schedule_edits WHERE rootId=:root AND effectiveDay<=:day
        ORDER BY utcMicros DESC, mutation DESC LIMIT 1""")
    suspend fun scheduleOn(root: String, day: Long): TaskScheduleEdit?
    @Query("SELECT * FROM task_schedule_edits WHERE rootId=:root")
    suspend fun scheduleHistory(root: String): List<TaskScheduleEdit>
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun listDeletion(deletion: TaskListDeletion)
    @Query("DELETE FROM task_list_deletions WHERE scope=:slot AND listId=:id")
    suspend fun cancelListDeletion(slot: String, id: String)
    @Query("SELECT EXISTS(SELECT 1 FROM task_replica_heads WHERE scope=:slot AND kind='task-list' AND logicalId=:id)")
    suspend fun hasPublishedList(slot: String, id: String): Boolean
    @Query("SELECT * FROM task_list_deletions WHERE scope=:slot")
    suspend fun listDeletions(slot: String): List<TaskListDeletion>
    @Query("SELECT * FROM task_replica_state") suspend fun replicaState(): List<TaskReplicaState>
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun replicaState(value: TaskReplicaState)
    @Query("DELETE FROM task_replica_heads WHERE scope=:slot AND kind=:kind AND wire=:wire")
    suspend fun retireContainer(slot: String, kind: String, wire: String)
    @Query("SELECT * FROM task_replica_heads WHERE scope=:scope") suspend fun replicaHeads(scope: String): List<TaskReplicaHead>
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun replicaHead(value: TaskReplicaHead)
    @Query("DELETE FROM task_authored_edits WHERE taskId=:id AND mutation=:mutation") suspend fun acknowledgeEdit(id:String,mutation:String)
    @Query("DELETE FROM task_order_intents WHERE mutation=:mutation") suspend fun acknowledgeOrder(mutation:String)
    @Query("DELETE FROM task_lists") suspend fun clearLists()
    @Query("DELETE FROM tasks WHERE id = :id") suspend fun removeTask(id: String)
    @Query("DELETE FROM tasks") suspend fun clearTasks()
    @Query("DELETE FROM task_series") suspend fun clearSeries()
}

/** Separate schema avoids rewriting the launcher's existing database on task feature rollout. */
@Database(entities = [TaskList::class, TaskItem::class, TaskSeries::class, TaskPreferences::class, TaskOrderIntent::class, TaskAuthoredEdit::class, TaskSeriesLineage::class, TaskScheduleEdit::class, TaskReplicaState::class, TaskReplicaHead::class, TaskListDeletion::class, TaskSnapshotPage::class], version = 12, exportSchema = true)
abstract class TaskDatabase : RoomDatabase() {
    abstract fun dao(): TaskDao
    companion object {
        val MIGRATION_1_2 = object : androidx.room.migration.Migration(1, 2) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE task_preferences ADD COLUMN guidanceDismissed INTEGER NOT NULL DEFAULT 0")
            }
        }
        val MIGRATION_2_3 = object : androidx.room.migration.Migration(2, 3) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE task_preferences ADD COLUMN swipeGuideShown INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE task_preferences ADD COLUMN reorderGuideShown INTEGER NOT NULL DEFAULT 0")
            }
        }
        val MIGRATION_3_4 = object : androidx.room.migration.Migration(3, 4) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE task_preferences ADD COLUMN listGuideShown INTEGER NOT NULL DEFAULT 0")
            }
        }
        val MIGRATION_4_5 = object : androidx.room.migration.Migration(4, 5) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("""CREATE TABLE IF NOT EXISTS task_order_intents (
                    listId TEXT NOT NULL, parentKey TEXT NOT NULL, completed INTEGER NOT NULL,
                    mutation TEXT NOT NULL, utcMicros INTEGER NOT NULL, members TEXT NOT NULL,
                    PRIMARY KEY(listId,parentKey,completed))""")
                db.execSQL("""CREATE TABLE IF NOT EXISTS task_authored_edits (
                    taskId TEXT NOT NULL PRIMARY KEY, mutation TEXT NOT NULL, utcMicros INTEGER NOT NULL, deleted INTEGER NOT NULL)""")
            }
        }
        val MIGRATION_5_6 = object : androidx.room.migration.Migration(5, 6) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS task_series_lineage (seriesId TEXT NOT NULL PRIMARY KEY, rootId TEXT NOT NULL)")
                db.execSQL("""CREATE TABLE IF NOT EXISTS task_schedule_edits (
                    rootId TEXT NOT NULL PRIMARY KEY, fromSeries TEXT NOT NULL, fromOccurrence INTEGER NOT NULL,
                    mutation TEXT NOT NULL, utcMicros INTEGER NOT NULL, replacementId TEXT, replacement TEXT)""")
            }
        }
        val MIGRATION_6_7 = object : androidx.room.migration.Migration(6, 7) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE task_authored_edits ADD COLUMN document TEXT")
            }
        }
        val MIGRATION_7_8 = object : androidx.room.migration.Migration(7, 8) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS task_replica_state(scope TEXT NOT NULL PRIMARY KEY,cursor TEXT,packet TEXT)")
                db.execSQL("""CREATE TABLE IF NOT EXISTS task_replica_heads(scope TEXT NOT NULL,kind TEXT NOT NULL,wire TEXT NOT NULL,
                    logicalId TEXT NOT NULL,localId TEXT NOT NULL,revision INTEGER NOT NULL,document TEXT NOT NULL,
                    PRIMARY KEY(scope,kind,wire))""")
            }
        }
        val MIGRATION_8_9 = object : androidx.room.migration.Migration(8, 9) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE task_schedule_edits RENAME TO prior_schedule_edits")
                db.execSQL("""CREATE TABLE task_schedule_edits (
                    rootId TEXT NOT NULL, fromSeries TEXT NOT NULL, fromOccurrence INTEGER NOT NULL,
                    mutation TEXT NOT NULL, utcMicros INTEGER NOT NULL, replacementId TEXT, replacement TEXT,
                    effectiveDay INTEGER, PRIMARY KEY(rootId,mutation))""")
                // v8 kept only a head and did not capture the pre-edit calendar day.
                // An occurrence-only reschedule could differ from the series template.
                db.execSQL("""INSERT INTO task_schedule_edits
                    SELECT rootId,fromSeries,fromOccurrence,mutation,utcMicros,replacementId,replacement,NULL
                    FROM prior_schedule_edits""")
                db.execSQL("DROP TABLE prior_schedule_edits")
            }
        }
        val MIGRATION_9_10 = object : androidx.room.migration.Migration(9, 10) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE task_lists ADD COLUMN renameMicros INTEGER")
                db.execSQL("ALTER TABLE task_lists ADD COLUMN renameId TEXT")
            }
        }
        val MIGRATION_10_11 = object : androidx.room.migration.Migration(10, 11) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("""CREATE TABLE task_list_deletions(
                    scope TEXT NOT NULL, listId TEXT NOT NULL, name TEXT NOT NULL,
                    utcMicros INTEGER NOT NULL, mutation TEXT NOT NULL, destination TEXT,
                    PRIMARY KEY(scope,listId))""")
            }
        }
        val MIGRATION_11_12 = object : androidx.room.migration.Migration(11, 12) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("""CREATE TABLE IF NOT EXISTS task_snapshot_pages(
                    scope TEXT NOT NULL, page INTEGER NOT NULL, base TEXT, body TEXT NOT NULL,
                    PRIMARY KEY(scope,page))""")
            }
        }
        internal val migrations = arrayOf<androidx.room.migration.Migration>(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12)
        private val opener = TaskDatabaseOpener { TaskStorage.open(it) }
        fun get(context: Context): TaskDatabase = opener.get(context)
    }
}

internal class TaskDatabaseOpener(private val open: (Context) -> TaskDatabase) {
    @Volatile private var attempt: FutureTask<TaskDatabase>? = null

    fun get(context: Context): TaskDatabase {
        val current = attempt ?: synchronized(this) {
            attempt ?: FutureTask { open(context) }.also { attempt = it }
        }
        // Startup and reminder workers share one conversion, including its failure.
        // FutureTask runs inline once. A successful open stays cached for this process.
        current.run()
        try {
            return current.get()
        } catch (failure: ExecutionException) {
            // An older waiter must never clear a newer retry.
            synchronized(this) { if (attempt === current) attempt = null }
            throw failure.cause ?: failure
        }
    }
}

class TaskUndo internal constructor(val before: TaskSnapshot, val after: TaskSnapshot, internal val pendingStop: String? = null, internal val stopLifetime:kotlinx.coroutines.DisposableHandle?=null)

object TaskStore {
    internal val mutex = Mutex()
    private val undoableStops = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    internal fun canPublishStop(mutation:String) = mutation !in undoableStops
    internal fun releaseUndo(token:TaskUndo?) {
        token?.stopLifetime?.dispose()
        if (token?.pendingStop?.let(undoableStops::remove)==true) localChanges.tryEmit(Unit)
    }
    internal val localChanges = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST)
    internal fun onUndoExpired() { localChanges.tryEmit(Unit) }
    private val mutable = MutableStateFlow(TaskSnapshot())
    val state = mutable.asStateFlow()
    private var loaded = false
    private suspend fun load(context: Context) {
        if (loaded) return
        val db = TaskDatabase.get(context)
        val snapshot = db.withTransaction {
            val dao = db.dao()
            val prefs = dao.preferences()
            if (prefs == null) {
                val initial = TaskSnapshot()
                dao.lists(initial.lists); dao.preferences(initial.preferences)
                initial
            } else {
                val series = dao.series()
                val roots = if (series.isEmpty()) emptyMap() else dao.lineages().associate { it.seriesId to it.rootId }
                TaskSnapshot(lists = dao.lists().displayLabels(), tasks = dao.tasks(), series = series, preferences = prefs, seriesRoots = roots)
            }
        }
        snapshot.validate()
        mutable.value = snapshot
        loaded = true
    }

    suspend fun initialize(context: Context) = withContext(Dispatchers.IO) { mutex.withLock { load(context) } }
    suspend fun snapshot(context: Context): TaskSnapshot = withContext(Dispatchers.IO) { mutex.withLock { load(context); mutable.value } }

    suspend fun change(context: Context, transform: (TaskSnapshot) -> TaskSnapshot): TaskUndo =
        change(context, null, transform = transform)

    internal suspend fun change(context: Context, drag: TaskDrag?, authored: Long? = taskAuthoredMicros(), futureFrom: String? = null, holdStop: Boolean = false, cancelStop: String? = null, undoOwner:kotlinx.coroutines.Job?=null, transform: (TaskSnapshot) -> TaskSnapshot): TaskUndo = withContext(Dispatchers.IO) {
        mutex.withLock {
            load(context)
            val before = mutable.value
            if (drag != null && before.preferences.sort != "manual") return@withLock TaskUndo(before, before)
            val next = transform(before)
            if(next == before && futureFrom==null && cancelStop==null) return@withLock TaskUndo(before, before)
            if(cancelStop!=null) check(!canPublishStop(cancelStop)) { "Undo is no longer available" }
            val after = next.copy(preferences = next.preferences.copy(revision = before.preferences.revision + 1))
            val command=writeWithCommand(context, after, drag?.capture(after), authored, futureFrom, cancelStop)
            val held=command?.takeIf { holdStop && it.replacement==null && it.replacementId==null }?.mutation
            if(held!=null) undoableStops.add(held)
            val lifetime=if(held==null) null else undoOwner?.invokeOnCompletion {
                if(undoableStops.remove(held)) localChanges.tryEmit(Unit)
            }
            TaskUndo(before, mutable.value, held, lifetime)
        }
    }.also {
        TaskReminders.request(context)
        if (futureFrom!=null || cancelStop!=null || it.before.tasks != it.after.tasks || it.before.series != it.after.series || it.before.lists != it.after.lists) localChanges.tryEmit(Unit)
    }

    internal suspend fun <T> exclusive(context: Context, block: suspend (TaskSnapshot) -> T): T = withContext(Dispatchers.IO) {
        mutex.withLock { load(context); block(mutable.value) }
    }

    internal suspend fun replicaTransaction(context: Context, acceptedTaskRemovals:Set<String> = emptySet(), apply: suspend TaskDao.(TaskSnapshot) -> TaskSnapshot) =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                load(context)
                val before=mutable.value
                val db=TaskDatabase.get(context)
                val next=db.withTransaction {
                    val dao=db.dao()
                    val raw = before.copy(lists = before.lists.map { it.authored() })
                    val result = dao.apply(raw)
                    val after = if (result.lists == raw.lists) result.copy(lists = before.lists)
                        else result.copy(lists = result.lists.displayLabels())
                    if (after!=before) {
                        after.validate()
                        if (after.lists != before.lists) {
                            dao.clearLists()
                            dao.lists(result.lists)
                        }
                        if (after.preferences != before.preferences) dao.preferences(after.preferences)
                        val prior=before.tasks.associateBy { it.id }
                        val changed=after.tasks.filter { prior[it.id]!=it }
                        if (changed.isNotEmpty()) dao.tasks(changed)
                        val ids=after.tasks.mapTo(hashSetOf()) { it.id }
                        for (removed in before.tasks.filter { it.id !in ids }) {
                            val expiredOccurrence = removed.seriesId != null && removed.completedAt == null
                            val accepted = removed.id in acceptedTaskRemovals && removed.seriesId == null
                            // A child may be pruned only with its retired list. The
                            // validated snapshot still requires every surviving parent.
                            require(expiredOccurrence || (accepted && (removed.parentId == null ||
                                after.lists.none { it.id == removed.listId })))
                            dao.removeTask(removed.id)
                        }
                        val priorSeries=before.series.associateBy { it.id }
                        val definitions=after.series.filter { priorSeries[it.id]!=it }
                        if (definitions.isNotEmpty()) dao.series(definitions)
                    }
                    after
                }
                mutable.value=next
                if(next!=before) TaskReminders.request(context)
            }
        }

    suspend fun undo(context: Context, undo: TaskUndo) = change(context, null, cancelStop=undo.pendingStop) { current ->
        // Only revert affected rows; unrelated reminders and edits must not be overwritten.
        fun <T, K> revert(now: List<T>, before: List<T>, after: List<T>, id: (T) -> K): List<T> {
            val b = before.associateBy(id); val a = after.associateBy(id); val n = now.associateBy(id)
            val changed = (b.keys + a.keys).filter { b[it] != a[it] }.toSet()
            require(changed.all { n[it] == a[it] }) { "This item changed again; Undo is no longer available" }
            return now.filterNot { id(it) in changed } + before.filter { id(it) in changed }
        }
        val lists = revert(current.lists, undo.before.lists, undo.after.lists) { it.id }
        val selected = if(current.preferences.selectedList == undo.after.preferences.selectedList && undo.before.preferences.selectedList != undo.after.preferences.selectedList) undo.before.preferences.selectedList else current.preferences.selectedList
        current.copy(tasks = revert(current.tasks, undo.before.tasks, undo.after.tasks) { it.id },
            lists = lists,
            series = revert(current.series, undo.before.series, undo.after.series) { it.id },
            preferences = current.preferences.copy(selectedList = selected.takeIf { id -> lists.any { it.id == id } } ?: lists.first().id))
    }

    internal suspend fun write(context: Context, value: TaskSnapshot, order: TaskOrderIntent? = null, authored: Long? = null, futureFrom: String? = null) {
        writeWithCommand(context,value,order,authored,futureFrom,null)
    }

    private suspend fun writeWithCommand(context: Context, value: TaskSnapshot, order: TaskOrderIntent?, authored: Long?, futureFrom: String?, cancelledStop: String?): TaskScheduleEdit? {
        var command:TaskScheduleEdit?=null
        value.validate()
        var persisted = value
        val db = TaskDatabase.get(context)
        db.withTransaction {
            db.dao().apply {
                if(cancelledStop!=null) check(cancelStop(cancelledStop)==1) { "Undo is no longer available" }
                val previous = (if (loaded) mutable.value.tasks else tasks()).associateBy { it.id }
                val current = value.tasks.associateBy { it.id }
                val definitions=value.series.associateBy { it.id }
                val changes = if (authored == null) emptyList() else (previous.keys + current.keys).mapNotNull { id ->
                    val item = current[id]
                    // Removing a superseded projection is part of the schedule command.
                    // A completed occurrence received later must still be able to claim its day.
                    if (futureFrom!=null && item==null && previous[id]?.seriesId!=null) return@mapNotNull null
                    if (item?.seriesId!=null && definitions[item.seriesId]?.let(item::matchesGeneratedOccurrence)==true) {
                        val prior = previous[id] ?: return@mapNotNull null
                        // A list-only change on a projected date belongs to the schedule.
                        // Do not overwrite a completion received during the offline interval.
                        if (prior.listId!=item.listId && prior.copy(listId=item.listId).contentForSync()==item.contentForSync() &&
                            value.lists.none { it.id==prior.listId } && authoredEdit(id)==null) return@mapNotNull null
                    }
                    if (previous[id]?.contentForSync() == item?.contentForSync()) return@mapNotNull null
                    val mutation = taskId()
                    val document = item?.takeIf { it.hasPortableIds() }?.let {
                        com.jeerovan.comfer.TaskDocument(it,com.jeerovan.comfer.notes.NoteEdit(authored,mutation)).document().toString()
                    }
                    TaskAuthoredEdit(id, mutation, authored, item == null, document)
                }
                if (futureFrom != null) {
                    val source = previous.getValue(futureFrom)
                    val origin = requireNotNull(source.seriesId)
                    val root = rootOf(origin) ?: origin
                    val newSeries = value.series.filter { next -> mutable.value.series.none { it.id == next.id } }
                    require(newSeries.size <= 1)
                    val branch = newSeries.singleOrNull()
                    val replacement = branch?.let { taskJson.encodeToString(it) }
                        ?: value.tasks.singleOrNull { (it.id == source.id || it.id !in previous) && it.seriesId == null }?.let { taskJson.encodeToString(it) }
                    val effectiveDay = source.day ?: mutable.value.series.single { it.id == origin }.let { series ->
                        val template = taskJson.decodeFromString<TaskItem>(series.template)
                        val rule = taskJson.decodeFromString<TaskRepeat>(series.rule)
                        occurrenceDay(java.time.LocalDate.ofEpochDay(requireNotNull(template.day)),rule,source.occurrence)?.toEpochDay()
                    }
                    val edit = TaskScheduleEdit(root, origin, source.occurrence, taskId(), requireNotNull(authored),
                        branch?.id, replacement, effectiveDay)
                    val currentEdit = effectiveDay?.let { scheduleOn(root, it) }
                    check(currentEdit == null || currentEdit.latest(edit) == edit) { "A newer schedule change is already saved" }
                    saveLineage(TaskSeriesLineage(origin, root))
                    if (branch != null) saveLineage(TaskSeriesLineage(branch.id, root))
                    saveScheduleEdit(edit)
                    command=edit
                    if (effectiveDay != null) {
                        persisted = value.applyScheduleRanges(root,scheduleHistory(root))
                        persisted.validate()
                    }
                }
                if (authored != null) {
                    val priorLists = (if (loaded) mutable.value.lists else lists()).associateBy { it.id }
                    val remaining = persisted.lists.mapTo(hashSetOf()) { it.id }
                    if (priorLists.keys != remaining) {
                        // Local-only deletions before first enrollment cannot
                        // delete another installation's original Tasks list.
                        for (state in replicaState()) {
                            for (id in remaining - priorLists.keys) cancelListDeletion(state.scope, id)
                            for (id in priorLists.keys - remaining) {
                                if (state.packet == null && !hasPublishedList(state.scope, id)) continue
                                val destination = previous.values.firstNotNullOfOrNull {
                                    if (it.listId == id) current[it.id]?.listId else null
                                }
                                listDeletion(TaskListDeletion(state.scope, id, priorLists.getValue(id).authored().name,
                                    authored, taskId(), destination))
                            }
                        }
                    }
                    persisted = persisted.copy(lists = persisted.lists.map { list ->
                        val prior = priorLists[list.id]
                        if (prior != null && prior.name != list.name)
                            list.copy(renameMicros = authored, renameId = taskId(), authoredName = null)
                        else list
                    })
                }
                if (changes.isNotEmpty()) {
                    val saved = persisted.tasks.associateBy { it.id }
                    authoredEdits(changes.filter { saved[it.taskId]?.contentForSync() == current[it.taskId]?.contentForSync() })
                }
                clearTasks(); clearSeries(); clearLists()
                val rawLists = persisted.lists.map { it.authored() }
                persisted = persisted.copy(lists = rawLists.displayLabels())
                lists(rawLists); tasks(persisted.tasks); series(persisted.series); preferences(persisted.preferences)
                if (order != null) orderIntent(order)
            }
        }
        mutable.value = persisted
        loaded = true
        return command
    }
}
