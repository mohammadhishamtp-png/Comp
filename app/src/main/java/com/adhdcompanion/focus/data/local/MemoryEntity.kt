package com.adhdcompanion.focus.data.local

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Room entity storing persistent Kairos memory entries.
 * `key` and `value` are AES-256-GCM encrypted at rest via `MemoryCrypto` before insertion.
 */
@Entity(tableName = "kairos_memories")
data class MemoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val key: String,
    val value: String,
    val category: String = "general",
    val createdAt: Long = System.currentTimeMillis(),
    val lastUsedAt: Long = System.currentTimeMillis(),
    val pinned: Boolean = false
)
