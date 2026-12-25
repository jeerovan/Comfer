package com.jeerovan.comfer

import com.jeerovan.comfer.data.AppFolderEntity
import com.jeerovan.comfer.data.AppListEntity
import com.jeerovan.comfer.data.RoomDataSnapshot
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Source order survives missing apps. Only the projected rows belong in
 * comfer.db. Device inventory changes must never replace the source order. */
@Serializable
internal data class LauncherAppPlacement(
    val inventory: List<String>,
    val quick: List<String>,
    val primary: List<String>,
    val rest: List<String>,
    val folders: List<Folder>,
) {
    @Serializable data class Folder(val id: String, val title: String, val members: List<String>)
    data class Projection(val appLists: List<AppListEntity>, val folders: List<AppFolderEntity>)

    init {
        val ids = folders.map { it.id }.toSet()
        require(ids.size == folders.size && ids.all { it.startsWith("folder_") && it.length > 7 })
        fun checkList(names: List<String>, allowFolders: Boolean = false) {
            require(names.distinct().size == names.size)
            require(names.all { name -> name.isNotBlank() && name.length <= 512 &&
                (!name.startsWith("folder_") || (allowFolders && name in ids)) })
        }
        checkList(inventory)
        checkList(quick, true)
        checkList(primary, true)
        checkList(rest)
        folders.forEach { checkList(it.members) }
    }

    fun project(installed: Collection<String>): Projection {
        val actual = installed.toSet()
        require(actual.isNotEmpty()) // An empty inventory scan isn't a restore target.
        val ids = folders.mapTo(mutableSetOf()) { it.id }
        val placed = (quick + primary).toSet()
        // Rest includes folder members. Its saved row supplies order, never membership.
        val visibleRest = (rest + actual).distinct().filter { it in actual && it !in placed }
        fun row(name: String, values: List<String>) =
            AppListEntity(name, Json.encodeToString(values.filter { it in actual || it in ids }))
        return Projection(
            listOf(
                row(AppInfoManager.ALL_APPS_LIST_NAME, actual.toList()),
                row(AppInfoManager.QUICK_APPS_LIST_NAME, quick),
                row(AppInfoManager.PRIMARY_APPS_LIST_NAME, primary),
                row(AppInfoManager.REST_APPS_LIST_NAME, visibleRest),
            ),
            folders.map { AppFolderEntity(it.id,it.title,Json.encodeToString(it.members.filter(actual::contains))) }
        )
    }

    /** Apply one deliberate action using the local rows immediately before and
     * after the action. Do not pass an inventory scan or a remote restore here. */
    fun recordPlacementEdit(before: LauncherAppPlacement, after: LauncherAppPlacement): LauncherAppPlacement {
        require(before.inventory == after.inventory)
        val installed = after.inventory.toSet()
        val oldFolders = before.folders.associateBy { it.id }
        val newFolders = after.folders.associateBy { it.id }
        val removed = oldFolders.keys - newFolders.keys
        val additions = linkedSetOf<String>()
        fun update(source: List<String>, old: List<String>, new: List<String>): List<String> {
            if (old == new) return source
            val visible = new.filter { it in installed || it in newFolders }
            require(visible.size == new.size)
            additions.addAll(visible.filter { it in installed && it !in old })
            val result = visible.toMutableList()
            for ((index, name) in source.withIndex()) {
                if (name !in installed && !name.startsWith("folder_"))
                    result.add(index.coerceAtMost(result.size), name)
            }
            return result
        }
        val changed = folders.associateByTo(linkedMapOf()) { it.id }
        removed.forEach(changed::remove)
        for (folder in after.folders) {
            val old = oldFolders[folder.id]
            if (old == folder) continue
            val source = changed[folder.id]
            if (old == null) {
                require(source == null)
                changed[folder.id] = folder
                additions.addAll(folder.members)
            } else {
                requireNotNull(source)
                changed[folder.id] = source.copy(
                    title = if (old.title == folder.title) source.title else folder.title,
                    members = update(source.members, old.members, folder.members),
                )
            }
        }
        val desired = update(quick, before.quick, after.quick)
        // The move was already checked against the visible Quick list. Preserve
        // its newly placed items, displacing only unavailable packages. Keep
        // earlier missing slots first if there is space for some but not all.
        val overflow = (desired.size - MAX_QUICK_APPS).coerceAtLeast(0)
        val displaced = if (overflow == 0) emptyList() else
            desired.filter { it !in installed && !it.startsWith("folder_") }.takeLast(overflow)
        require(displaced.size == overflow)
        val nextQuick = desired - displaced.toSet()
        val nextPrimary = (displaced + update(primary, before.primary, after.primary)).distinct()
        val nextRest = update(rest, before.rest, after.rest)
        return LauncherAppPlacement((inventory + additions).distinct(), nextQuick, nextPrimary, nextRest,
            changed.values.sortedBy { it.id })
    }

    companion object {
        fun capture(snapshot: RoomDataSnapshot): LauncherAppPlacement {
            val lists = snapshot.appLists.associate { it.id to Json.decodeFromString<List<String>>(it.packagesJson) }
            require(lists.size == snapshot.appLists.size)
            return LauncherAppPlacement(
                lists.getValue(AppInfoManager.ALL_APPS_LIST_NAME).also { require(it.isNotEmpty()) },
                lists.getValue(AppInfoManager.QUICK_APPS_LIST_NAME),
                lists.getValue(AppInfoManager.PRIMARY_APPS_LIST_NAME),
                lists[AppInfoManager.REST_APPS_LIST_NAME].orEmpty(),
                snapshot.folders.sortedBy { it.id }.map { Folder(it.id,it.title,Json.decodeFromString(it.packagesJson)) }
            )
        }
    }
}
