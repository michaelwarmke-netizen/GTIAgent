/**
 * Embedded DuckDB-backed response cache that persists successful external API
 * responses locally across runs with TTL expiration and namespace isolation.
 */
package com.govtech.intel.cache

import com.govtech.intel.observability.CacheStatsTracker
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration

/**
 * Stores canonicalized HTTP 200 JSON responses in a local DuckDB database.
 * Supports both file-backed storage and in-memory instances via [inMemory].
 */
class ApiCacheStore private constructor(
    private val connection: Connection,
    private val clock: Clock,
    private val statsTracker: CacheStatsTracker?,
    private val namespace: String,
) : ApiCachePort {
    private val writeMutex = Mutex()

    /** Opens or creates a file-backed DuckDB cache at [dbPath]. */
    constructor(
        dbPath: Path,
        clock: Clock = Clock.systemUTC(),
        statsTracker: CacheStatsTracker? = null,
        namespace: String = "v1",
    ) : this(openFileConnection(dbPath), clock, statsTracker, namespace)

    init {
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

    /** Computes the deterministic cache key for a given request and active namespace. */
    fun computeKey(source: String, endpoint: String, requestJson: String): String =
        CacheKeyBuilder.computeKey(namespace, source, endpoint, requestJson)

    override suspend fun get(
        source: String,
        endpoint: String,
        requestJson: String,
        noCache: Boolean,
    ): String? {
        if (noCache) {
            statsTracker?.recordCache(source, hit = false)
            return null
        }
        val key = computeKey(source, endpoint, requestJson)
        val now = clock.instant()
        val result = writeMutex.withLock { readUnexpired(key, now) }
        statsTracker?.recordCache(source, hit = result != null)
        return result
    }

    override suspend fun purgeSource(source: String): Int = writeMutex.withLock {
        val sql = "DELETE FROM external_api_cache WHERE source = ?"
        connection.prepareStatement(sql).use { stmt ->
            stmt.setString(1, source)
            stmt.executeUpdate()
        }
    }

    override suspend fun purgeExpired(): Int = writeMutex.withLock {
        val sql = "DELETE FROM external_api_cache WHERE expires_at <= ?"
        connection.prepareStatement(sql).use { stmt ->
            stmt.setTimestamp(1, Timestamp.from(clock.instant()))
            stmt.executeUpdate()
        }
    }

    override suspend fun put(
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
                stmt.setString(4, CacheKeyBuilder.canonicalizeJson(requestJson))
                stmt.setInt(5, httpStatus)
                stmt.setString(6, responseJson)
                stmt.setTimestamp(7, Timestamp.from(now))
                stmt.setTimestamp(8, Timestamp.from(now.plus(ttl)))
                stmt.executeUpdate()
            }
        }
    }

    override fun close() = connection.close()

    private fun readUnexpired(key: String, now: java.time.Instant): String? {
        val sql = "SELECT response_json, expires_at FROM external_api_cache WHERE cache_key = ? AND http_status = 200"
        return connection.prepareStatement(sql).use { stmt ->
            stmt.setString(1, key)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) return null
                if (!rs.getTimestamp("expires_at").toInstant().isAfter(now)) return null
                rs.getString("response_json")
            }
        }
    }

    companion object {
        /** Creates an isolated in-memory DuckDB cache suitable for unit tests. */
        fun inMemory(
            clock: Clock = Clock.systemUTC(),
            statsTracker: CacheStatsTracker? = null,
            namespace: String = "v1",
        ): ApiCacheStore = ApiCacheStore(
            connection = DriverManager.getConnection("jdbc:duckdb:"),
            clock = clock,
            statsTracker = statsTracker,
            namespace = namespace,
        )

        private fun openFileConnection(dbPath: Path): Connection {
            dbPath.parent?.let { Files.createDirectories(it) }
            return DriverManager.getConnection("jdbc:duckdb:${dbPath.toAbsolutePath()}")
        }
    }
}
