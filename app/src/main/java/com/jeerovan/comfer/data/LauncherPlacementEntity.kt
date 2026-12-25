package com.jeerovan.comfer.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import com.jeerovan.comfer.LauncherAppPlacement
import kotlinx.serialization.json.Json

/** Lives with the active owner's comfer.db, outside portable backup snapshots.
 * Only the package/folder data already owned by Home is recorded here. */
@Entity(tableName = "launcher_placement")
data class LauncherPlacementEntity(
    @PrimaryKey val singleton: Int = 1,
    val scope: String,
    val revision: String,
    val placementJson: String,
    val edit: String? = null,
) {
    internal fun placement() = Json.decodeFromString<LauncherAppPlacement>(placementJson)
}

@Dao
interface LauncherPlacementDao {
    @Query("SELECT * FROM launcher_placement WHERE singleton = 1")
    suspend fun current(): LauncherPlacementEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun save(row: LauncherPlacementEntity)

    @Query("DELETE FROM launcher_placement")
    suspend fun clear()
}
