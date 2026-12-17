package com.govtech.intel.cache

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ApiCacheIsolationTest {
    private class MutableClock(var current: Instant) : Clock() {
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId) = this
        override fun instant(): Instant = current
    }

    @Test
    fun `in-memory DuckDB cache purges expired entries and isolates namespaces`() = runTest {
        val clock = MutableClock(Instant.parse("2026-12-10T00:00:00Z"))
        val v1 = ApiCacheStore.inMemory(clock = clock, namespace = "v1")
        val v2 = ApiCacheStore.inMemory(clock = clock, namespace = "v2")

        v1.put("USPTO", "/search", """{"q":"acme"}""", 200, """{"ok":1}""", Duration.ofMinutes(5))
        assertEquals("""{"ok":1}""", v1.get("USPTO", "/search", """{"q":"acme"}"""))
        assertNull(v2.get("USPTO", "/search", """{"q":"acme"}"""))
        assert(v1.computeKey("USPTO", "/search", "{}") != v2.computeKey("USPTO", "/search", "{}"))

        clock.current = clock.current.plus(Duration.ofMinutes(6))
        assertEquals(1, v1.purgeExpired())
        assertEquals(0, v1.purgeExpired())
        v1.close()
        v2.close()
    }

    @Test
    fun `InMemoryApiCache supports TTL, source purge, and expired purge`() = runTest {
        val clock = MutableClock(Instant.parse("2026-12-10T00:00:00Z"))
        InMemoryApiCache(clock = clock).use { cache ->
            cache.put("USPTO", "/a", "{}", 200, "one", Duration.ofMinutes(5))
            cache.put("USASPENDING", "/b", "{}", 200, "two", Duration.ofHours(1))
            cache.put("USPTO", "/err", "{}", 500, "ignored", Duration.ofHours(1))

            assertNull(cache.get("USPTO", "/err", "{}"))
            assertEquals("one", cache.get("USPTO", "/a", "{}"))

            clock.current = clock.current.plus(Duration.ofMinutes(10))
            assertEquals(1, cache.purgeExpired())
            assertEquals(1, cache.purgeSource("USASPENDING"))
        }
    }
}
