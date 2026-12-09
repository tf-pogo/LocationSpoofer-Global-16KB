package com.vincenthzr.locationspoofer.data.db

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface SavedRouteDao {
    @Query("SELECT * FROM saved_routes ORDER BY timestamp DESC")
    fun getAllSavedRoutes(): Flow<List<SavedRouteEntity>>

    @Query("SELECT * FROM saved_routes ORDER BY timestamp DESC")
    suspend fun getAllSavedRoutesList(): List<SavedRouteEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSavedRoute(route: SavedRouteEntity)

    /** 按录制草稿 UUID 查找已保存路线（用于"保存后草稿去重/恢复"判定） */
    @Query("SELECT * FROM saved_routes WHERE syncId = :syncId LIMIT 1")
    suspend fun findBySyncId(syncId: String): SavedRouteEntity?

    @Delete
    suspend fun deleteSavedRoute(route: SavedRouteEntity)
}
