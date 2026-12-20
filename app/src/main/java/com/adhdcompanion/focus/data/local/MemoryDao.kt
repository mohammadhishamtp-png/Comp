package com.adhdcompanion.focus.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface MemoryDao {
    @Query("SELECT * FROM kairos_memories ORDER BY pinned DESC, lastUsedAt DESC, id DESC")
    fun observeAll(): Flow<List<MemoryEntity>>

    @Query("SELECT * FROM kairos_memories ORDER BY pinned DESC, lastUsedAt DESC, id DESC")
    suspend fun getAll(): List<MemoryEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entity: MemoryEntity): Long

    @Update
    suspend fun update(entity: MemoryEntity)

    @Query("DELETE FROM kairos_memories WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM kairos_memories")
    suspend fun clearAll()

    @Query("UPDATE kairos_memories SET lastUsedAt = :timestamp WHERE id IN (:ids)")
    suspend fun markUsed(ids: List<Long>, timestamp: Long)
}
