package com.govtech.intel.cache

import com.govtech.intel.observability.CacheStatsTracker
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.io.Closeable
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.sql.Connection
import java.sql.DriverManager
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant

class ApiCacheStore(
    dbPath: Path,
    private val clock: Clock = Clock.systemUTC(),
    private val statsTracker: CacheStatsTracker? = null,
) : Closeable {
    private val connection: Connection
    private val writeMutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true }

    init {
        dbPath.parent?.let { Files.createDirectories(it) }
        connection = DriverManager.getConnection("jdbc:duckdb:${dbPath.toAbsolutePath()}")
        connection.createStatement().use { stmt ->
            stmt.execute(
                """
                CREATE TABLE IF NOT EXISTS external_api_cache (
                    cache_key VARCHAR PRIMARY KEY,
                    source VARCHAR NOT NULL,
                    endpoint VARCHAR NOT NULL,
                    request_json VARCHAR NOT NULL,
                    http_status INT NOT NULL,
                    response_json VARCHAR NOT NULL,
                    fetched_at TIMESTAMP NOT NULL,
                    expires_at TIMESTAMP NOT NULL
                )
                """.trimIndent(),
            )
        }
    }

    fun computeKey(source: String, endpoint: String, requestJson: String): String {
        val canonical = canonicalizeJson(requestJson)
        val payload = "$source|$endpoint|$canonical"
        val digest = MessageDigest.getInstance("SHA-256").digest(payload.toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    suspend fun get(
        source: String,
        endpoint: String,
        requestJson: String,
        noCache: Boolean = false,
    ): String? {
        if (noCache) {
            statsTracker?.recordCache(source, hit = false)
            return null
        }
        val key = computeKey(source, endpoint, requestJson)
        val now = clock.instant()

        val result = writeMutex.withLock {
            val sql = "SELECT response_json, expires_at FROM external_api_cache WHERE cache_key = ? AND http_status = 200"
            connection.prepareStatement(sql).use { stmt ->
                stmt.setString(1, key)
                stmt.executeQuery().use { rs ->
                    if (!rs.next()) return@withLock null
                    val expiresAt = rs.getTimestamp("expires_at").toInstant()
                    if (!expiresAt.isAfter(now)) return@withLock null
                    rs.getString("response_json")
                }
            }
        }
        statsTracker?.recordCache(source, hit = result != null)
        return result
    }

    suspend fun purgeSource(source: String): Int = writeMutex.withLock {
        val sql = "DELETE FROM external_api_cache WHERE source = ?"
        connection.prepareStatement(sql).use { stmt ->
            stmt.setString(1, source)
            stmt.executeUpdate()
        }
    }

    suspend fun put(
        source: String,
        endpoint: String,
        requestJson: String,
        httpStatus: Int,
        responseJson: String,
        ttl: Duration,
    ) {
        if (httpStatus != 200) return
        val key = computeKey(source, endpoint, requestJson)
        val now = clock.instant()
        val expiresAt = now.plus(ttl)

        writeMutex.withLock {
            val sql = """
                INSERT OR REPLACE INTO external_api_cache (
                    cache_key, source, endpoint, request_json, http_status, response_json, fetched_at, expires_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent()
            connection.prepareStatement(sql).use { stmt ->
                stmt.setString(1, key)
                stmt.setString(2, source)
                stmt.setString(3, endpoint)
                stmt.setString(4, canonicalizeJson(requestJson))
                stmt.setInt(5, httpStatus)
                stmt.setString(6, responseJson)
                stmt.setTimestamp(7, Timestamp.from(now))
                stmt.setTimestamp(8, Timestamp.from(expiresAt))
                stmt.executeUpdate()
            }
        }
    }

    private fun canonicalizeJson(raw: String): String {
        val parsed = runCatching { json.parseToJsonElement(raw) }.getOrNull() ?: return raw.trim()
        return sortJsonElement(parsed).toString()
    }

    private fun sortJsonElement(element: JsonElement): JsonElement = when (element) {
        is JsonObject -> JsonObject(element.entries.sortedBy { it.key }.associate { it.key to sortJsonElement(it.value) })
        is JsonArray -> JsonArray(element.map(::sortJsonElement))
        else -> element
    }

    override fun close() {
        connection.close()
    }
}
