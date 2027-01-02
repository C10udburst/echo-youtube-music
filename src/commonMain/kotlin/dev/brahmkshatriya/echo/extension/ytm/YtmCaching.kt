package dev.brahmkshatriya.echo.extension.ytm

import dev.brahmkshatriya.echo.dsl.EchoStorage
import dev.brahmkshatriya.echo.models.QuickSearchItem
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/**
 * TTL cache backed by EchoStorage. Every operation is best-effort:
 * storage failures degrade to uncached behaviour instead of failing requests.
 */
internal class YtmResponseCache(private val storage: EchoStorage) {
    suspend fun get(key: String, ttlMillis: Long): String? = runCatching {
        val raw = storage.readText(EchoStorage.StorageArea.Cache, key) ?: return null
        val sep = raw.indexOf('|')
        if (sep <= 0) return null
        val timestamp = raw.substring(0, sep).toLongOrNull() ?: return null
        if (nowEpochMs() - timestamp > ttlMillis) {
            try {
                storage.delete(EchoStorage.StorageArea.Cache, key)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Best-effort cache eviction.
            }
            return null
        }
        raw.substring(sep + 1)
    }.getOrNull()

    suspend fun put(key: String, value: String) {
        try {
            storage.writeText(EchoStorage.StorageArea.Cache, key, "${nowEpochMs()}|$value")
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Best-effort cache write.
        }
    }
}

/** Parsed JSON object paired with its raw HTTP response text so caching avoids re-serialization. */
internal data class YtmRawJson(
    val raw: String,
    val root: JsonObject,
)

/** Fetch [fetch] only when [cacheKey] has no fresh entry; parse failures refetch. */
internal suspend fun cachedJsonObject(
    cache: YtmResponseCache,
    json: Json,
    cacheKey: String,
    ttlMillis: Long,
    authState: Boolean,
    fetch: suspend () -> JsonObject,
): JsonObject = cachedJsonObjectIf(cache, json, cacheKey, ttlMillis, authState, { true }, fetch)

/**
 * Like [cachedJsonObject], but stores the answer only when [worthCaching] accepts it. A refusal
 * or a shape YouTube changed parses as an empty page, and caching that would blank the screen
 * for the whole TTL; declining to store it makes the next open retry instead.
 */
internal suspend fun cachedJsonObjectIf(
    cache: YtmResponseCache,
    json: Json,
    cacheKey: String,
    ttlMillis: Long,
    authState: Boolean,
    worthCaching: (JsonObject) -> Boolean,
    fetch: suspend () -> JsonObject,
): JsonObject {
    val key = "r_${Sha1.hex("$cacheKey|$authState")}"
    val cached = cache.get(key, ttlMillis)
    if (cached != null) {
        runCatching { json.parseToJsonElement(cached).jsonObject }.getOrNull()
            ?.let { return it }
    }
    val fresh = fetch()
    if (worthCaching(fresh)) {
        try {
            cache.put(key, json.encodeToString(JsonObject.serializer(), fresh))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Best-effort cache write.
        }
    }
    return fresh
}

/**
 * Like [cachedJsonObject], but accepts a [YtmRawJson] so the raw HTTP response string is written
 * directly to disk cache without re-encoding a parsed [JsonObject] tree inside Wasm.
 */
internal suspend fun cachedRawJsonObject(
    cache: YtmResponseCache,
    json: Json,
    cacheKey: String,
    ttlMillis: Long,
    authState: Boolean,
    fetch: suspend () -> YtmRawJson,
): JsonObject = cachedRawJsonObjectIf(cache, json, cacheKey, ttlMillis, authState, { true }, fetch)

/**
 * Conditional variant of [cachedRawJsonObject] that writes [YtmRawJson.raw] only when
 * [worthCaching] accepts [YtmRawJson.root].
 */
internal suspend fun cachedRawJsonObjectIf(
    cache: YtmResponseCache,
    json: Json,
    cacheKey: String,
    ttlMillis: Long,
    authState: Boolean,
    worthCaching: (JsonObject) -> Boolean,
    fetch: suspend () -> YtmRawJson,
): JsonObject {
    val key = "r_${Sha1.hex("$cacheKey|$authState")}"
    val cached = cache.get(key, ttlMillis)
    if (cached != null) {
        runCatching { json.parseToJsonElement(cached).jsonObject }.getOrNull()
            ?.let { return it }
    }
    val fresh = fetch()
    if (worthCaching(fresh.root) && fresh.raw.isNotEmpty()) {
        try {
            cache.put(key, fresh.raw)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Best-effort cache write.
        }
    }
    return fresh.root
}

/**
 * Client-side set of removed history suggestions, persisted in
 * persistent storage so deletions survive restarts.
 */
internal class YtmSuggestionPrefs(private val storage: EchoStorage) {
    private val area = EchoStorage.StorageArea.Persistent
    private val key = "deleted_suggestions"

    private suspend fun deleted(): Set<String> = runCatching {
        storage.readText(area, key)
            ?.split('\n')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.toSet()
            .orEmpty()
    }.getOrDefault(emptySet())

    suspend fun add(query: String) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return
        val updated = deleted() + trimmed
        try {
            storage.writeText(area, key, updated.joinToString("\n"))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Best-effort persistence.
        }
    }

    suspend fun filter(items: List<QuickSearchItem>): List<QuickSearchItem> {
        val removed = deleted()
        if (removed.isEmpty()) return items
        return items.filterNot {
            it is QuickSearchItem.Query && it.isHistory && it.query in removed
        }
    }
}
