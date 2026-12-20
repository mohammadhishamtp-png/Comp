package com.adhdcompanion.focus.memory

import com.adhdcompanion.focus.data.local.MemoryDao
import com.adhdcompanion.focus.data.local.MemoryEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

sealed interface MemorySaveResult {
    data class Saved(val entity: MemoryEntity) : MemorySaveResult
    data class Rejected(val message: String) : MemorySaveResult
}

/**
 * Encrypted-at-rest Room repository for Kairos long-term memory.
 *
 * Guarantees:
 * - All database work executes strictly on [Dispatchers.IO].
 * - `key` and `value` are AES-256-GCM encrypted with a Keystore key via [MemoryCrypto].
 * - Secret/credential patterns are blocked by [MemorySecretGuard].
 * - Memory contents are never logged.
 */
class MemoryRepository(private val dao: MemoryDao) {

    val memoriesFlow: Flow<List<MemoryEntity>> = dao.observeAll()
        .map { rows -> rows.mapNotNull(::decryptSafely) }
        .flowOn(Dispatchers.IO)

    suspend fun getAllDecrypted(): List<MemoryEntity> = withContext(Dispatchers.IO) {
        dao.getAll().mapNotNull(::decryptSafely)
    }

    suspend fun remember(
        key: String,
        value: String,
        category: String = "general",
        pinned: Boolean = false
    ): MemorySaveResult = withContext(Dispatchers.IO) {
        val cleanKey = key.trim().ifBlank { deriveShortKey(value) }.take(80)
        val cleanValue = value.trim().take(500)
        if (cleanValue.isEmpty()) {
            return@withContext MemorySaveResult.Rejected("Nothing to remember.")
        }
        val check = MemorySecretGuard.validate(cleanKey, cleanValue)
        if (check is MemorySecretGuard.ValidationResult.Rejected) {
            return@withContext MemorySaveResult.Rejected(check.reason)
        }

        val now = System.currentTimeMillis()
        // Update existing fact with matching key (case-insensitive) to avoid duplicates
        val existing = dao.getAll()
            .mapNotNull(::decryptSafely)
            .firstOrNull { it.key.equals(cleanKey, ignoreCase = true) }

        val toPersist = if (existing != null) {
            existing.copy(
                key = MemoryCrypto.encrypt(cleanKey),
                value = MemoryCrypto.encrypt(cleanValue),
                category = category.trim().ifBlank { existing.category },
                lastUsedAt = now,
                pinned = existing.pinned || pinned
            )
        } else {
            MemoryEntity(
                key = MemoryCrypto.encrypt(cleanKey),
                value = MemoryCrypto.encrypt(cleanValue),
                category = category.trim().ifBlank { "general" },
                createdAt = now,
                lastUsedAt = now,
                pinned = pinned
            )
        }

        val id = if (existing != null) {
            dao.update(toPersist)
            existing.id
        } else {
            dao.insert(toPersist)
        }

        MemorySaveResult.Saved(
            MemoryEntity(
                id = id,
                key = cleanKey,
                value = cleanValue,
                category = toPersist.category,
                createdAt = toPersist.createdAt,
                lastUsedAt = now,
                pinned = toPersist.pinned
            )
        )
    }

    suspend fun updateMemory(
        existingId: Long,
        key: String,
        value: String,
        category: String,
        createdAt: Long,
        pinned: Boolean
    ): MemorySaveResult = withContext(Dispatchers.IO) {
        val cleanKey = key.trim().ifBlank { deriveShortKey(value) }.take(80)
        val cleanValue = value.trim().take(500)
        if (cleanValue.isEmpty()) {
            return@withContext MemorySaveResult.Rejected("Memory value cannot be empty.")
        }
        val check = MemorySecretGuard.validate(cleanKey, cleanValue)
        if (check is MemorySecretGuard.ValidationResult.Rejected) {
            return@withContext MemorySaveResult.Rejected(check.reason)
        }

        val now = System.currentTimeMillis()
        dao.update(
            MemoryEntity(
                id = existingId,
                key = MemoryCrypto.encrypt(cleanKey),
                value = MemoryCrypto.encrypt(cleanValue),
                category = category.trim().ifBlank { "general" },
                createdAt = createdAt,
                lastUsedAt = now,
                pinned = pinned
            )
        )
        MemorySaveResult.Saved(
            MemoryEntity(
                id = existingId,
                key = cleanKey,
                value = cleanValue,
                category = category.trim().ifBlank { "general" },
                createdAt = createdAt,
                lastUsedAt = now,
                pinned = pinned
            )
        )
    }

    suspend fun togglePinned(entity: MemoryEntity) = withContext(Dispatchers.IO) {
        dao.update(
            entity.copy(
                key = MemoryCrypto.encrypt(entity.key),
                value = MemoryCrypto.encrypt(entity.value),
                pinned = !entity.pinned,
                lastUsedAt = System.currentTimeMillis()
            )
        )
    }

    suspend fun deleteById(id: Long) = withContext(Dispatchers.IO) {
        dao.deleteById(id)
    }

    suspend fun forgetByQuery(query: String): List<MemoryEntity> = withContext(Dispatchers.IO) {
        val norm = query.trim().lowercase()
        if (norm.isEmpty()) return@withContext emptyList()
        val tokens = norm.split(Regex("\\s+")).filter { it.length >= 2 }
        val matches = getAllDecrypted().filter { item ->
            val hay = "${item.key} ${item.value}".lowercase()
            hay.contains(norm) || (tokens.isNotEmpty() && tokens.all { hay.contains(it) })
        }
        matches.forEach { dao.deleteById(it.id) }
        matches
    }

    suspend fun clearAll() = withContext(Dispatchers.IO) {
        dao.clearAll()
    }

    suspend fun markUsed(ids: List<Long>) = withContext(Dispatchers.IO) {
        if (ids.isEmpty()) return@withContext
        dao.markUsed(ids, System.currentTimeMillis())
    }

    suspend fun exportAsJson(): String = withContext(Dispatchers.IO) {
        val arr = JSONArray()
        getAllDecrypted().forEach { item ->
            arr.put(
                JSONObject().apply {
                    put("key", item.key)
                    put("value", item.value)
                    put("category", item.category)
                    put("pinned", item.pinned)
                    put("createdAt", item.createdAt)
                    put("lastUsedAt", item.lastUsedAt)
                }
            )
        }
        arr.toString(2)
    }

    private fun decryptSafely(entity: MemoryEntity): MemoryEntity? {
        val decKey = MemoryCrypto.decrypt(entity.key)
        val decValue = MemoryCrypto.decrypt(entity.value)
        if (decValue.isBlank()) return null
        return entity.copy(key = decKey, value = decValue)
    }

    private fun deriveShortKey(raw: String): String {
        val words = raw.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        return words.take(4).joinToString(" ").take(48).ifBlank { "note" }
    }
}
