package com.govtech.intel.clients

import com.govtech.intel.cache.ApiCacheStore
import com.govtech.intel.model.MatchConfidence
import com.govtech.intel.model.ScopeSpec
import com.govtech.intel.model.SourceStatus
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ApiCacheAndClientsTest {

    private class MutableClock(var current: Instant) : Clock() {
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId) = this
        override fun instant(): Instant = current
    }

    private class FakeHttpTransport(
        private val handler: suspend (HttpRequest) -> HttpResponse,
    ) : HttpTransport {
        val requests = mutableListOf<HttpRequest>()
        override suspend fun send(request: HttpRequest): HttpResponse {
            requests.add(request)
            return handler(request)
        }
    }

    @Test
    fun `api cache canonicalizes keys, caches HTTP 200 only, respects TTL, and supports noCache bypass`(@TempDir tempDir: Path) = runTest {
        val clock = MutableClock(Instant.parse("2026-12-10T00:00:00Z"))
        val db = tempDir.resolve("api_cache.duckdb")

        ApiCacheStore(db, clock = clock).use { cache ->
            val key1 = cache.computeKey("USPTO", "/search", """{"b":2,"a":1}""")
            val key2 = cache.computeKey("USPTO", "/search", """{"a":1,"b":2}""")
            assertEquals(key1, key2)

            // Non-200 responses are never cached
            cache.put("USPTO", "/search", """{"a":1}""", 429, """{"error":"rate limited"}""", Duration.ofDays(14))
            assertNull(cache.get("USPTO", "/search", """{"a":1}"""))

            // HTTP 200 is cached
            cache.put("USPTO", "/search", """{"a":1,"b":2}""", 200, """{"count":3}""", Duration.ofDays(14))
            assertEquals("""{"count":3}""", cache.get("USPTO", "/search", """{"b":2,"a":1}"""))

            // Bypass when noCache = true
            assertNull(cache.get("USPTO", "/search", """{"a":1,"b":2}""", noCache = true))

            // Expires after 14 days
            clock.current = clock.current.plus(Duration.ofDays(15))
            assertNull(cache.get("USPTO", "/search", """{"a":1,"b":2}"""))
        }
    }

    @Test
    fun `UsptoClient serializes concurrent requests, classifies active expired pending patents, and caches 200 responses`(@TempDir tempDir: Path) = runTest {
        val activeCalls = AtomicInteger(0)
        val maxObservedConcurrency = AtomicInteger(0)

        val transport = FakeHttpTransport { req ->
            val current = activeCalls.incrementAndGet()
            maxObservedConcurrency.accumulateAndGet(current, ::maxOf)
            delay(25)
            activeCalls.decrementAndGet()

            assertEquals("test-uspto-key", req.headers["X-API-KEY"])
            assertTrue(req.body.orEmpty().contains("applicantNameText"))
            assertTrue(req.body.orEmpty().contains("assigneeNameText"))

            HttpResponse(
                statusCode = 200,
                body = """
                {
                  "count": 3,
                  "patentFileWrapperDataBag": [
                    {
                      "applicationNumberText": "16330077",
                      "applicationMetaData": {
                        "inventionTitle": "Edge Sensor Fusion",
                        "grantDate": "2022-05-10",
                        "patentNumber": "11328000",
                        "applicationStatusCode": 150
                      }
                    },
                    {
                      "applicationNumberText": "14111222",
                      "applicationMetaData": {
                        "inventionTitle": "Legacy Sensor",
                        "grantDate": "2016-01-10",
                        "patentNumber": "9234567",
                        "applicationStatusCode": 250
                      }
                    },
                    {
                      "applicationNumberText": "18999001",
                      "applicationMetaData": {
                        "inventionTitle": "Pending Fusion",
                        "applicationStatusCode": 30
                      }
                    }
                  ]
                }
                """.trimIndent(),
            )
        }

        ApiCacheStore(tempDir.resolve("api_cache.duckdb")).use { cache ->
            val client = UsptoClient(apiKey = "test-uspto-key", transport = transport, cache = cache)

            val results = listOf(
                async { client.lookupVendor("ata engineering", null) },
                async { client.lookupVendor("gamma reality", null) },
            ).awaitAll()

            assertEquals(1, maxObservedConcurrency.get())

            val first = results.first()
            assertEquals(SourceStatus.VERIFIED_MATCH, first.ipSummary.sourceStatus)
            assertEquals(1, first.ipSummary.activeGrantedPatents)
            assertEquals(1, first.ipSummary.expiredGrantedPatents)
            assertEquals(1, first.ipSummary.pendingApplications)
            assertTrue(first.citations.any { it.identifier == "11328000" })
            assertTrue(first.citations.any { it.identifier == "9234567" })

            // Second lookup for same vendor hits cache (no additional HTTP call)
            val beforeCalls = transport.requests.size
            client.lookupVendor("ata engineering", null)
            assertEquals(beforeCalls, transport.requests.size)
        }
    }

    @Test
    fun `UsptoClient degrades gracefully to SOURCE_UNAVAILABLE on HTTP 503`(@TempDir tempDir: Path) = runTest {
        val transport = FakeHttpTransport { HttpResponse(503, """{"error":"down"}""") }
        ApiCacheStore(tempDir.resolve("api_cache.duckdb")).use { cache ->
            val client = UsptoClient(apiKey = "k", transport = transport, cache = cache)
            val res = client.lookupVendor("ata engineering", null)
            assertEquals(SourceStatus.SOURCE_UNAVAILABLE, res.ipSummary.sourceStatus)
            assertEquals(0, res.ipSummary.activeGrantedPatents)
        }
    }

    @Test
    fun `UsaSpendingClient splits Contracts and IDVs, detects SR3 Phase III, active IDV, and non-SBIR incumbents`(@TempDir tempDir: Path) = runTest {
        val transport = FakeHttpTransport { req ->
            when {
                req.url.endsWith("/search/spending_by_award/") && req.body.orEmpty().contains("\"IDV_A\"") -> {
                    assertFalse(req.body.orEmpty().contains("\"A\""))
                    HttpResponse(
                        200,
                        """
                        {
                          "results": [
                            {
                              "Award ID": "FA864920D0001",
                              "Recipient Name": "ATA ENGINEERING INC",
                              "Recipient UEI": "UEIATA123456",
                              "Award Amount": 6500000.0,
                              "Awarding Agency": "Department of Defense",
                              "generated_internal_id": "CONT_IDV_FA864920D0001_9700"
                            }
                          ]
                        }
                        """.trimIndent(),
                    )
                }
                req.url.endsWith("/search/spending_by_award/") -> {
                    assertFalse(req.body.orEmpty().contains("\"IDV_A\""))
                    HttpResponse(
                        200,
                        """
                        {
                          "results": [
                            {
                              "Award ID": "FA864924C0055",
                              "Recipient Name": "ATA ENGINEERING INC",
                              "Recipient UEI": "UEIATA123456",
                              "Award Amount": 2500000.0,
                              "Awarding Agency": "Department of Defense",
                              "generated_internal_id": "CONT_AWD_FA864924C0055_9700"
                            }
                          ]
                        }
                        """.trimIndent(),
                    )
                }
                req.url.endsWith("/idvs/activity/") -> HttpResponse(
                    200,
                    """{"results": [{"award_id": "FA864924F0001", "obligated_amount": 1200000.0}]}""",
                )
                req.url.contains("/awards/CONT_AWD_FA864924C0055_9700/") -> HttpResponse(
                    200,
                    """{"latest_transaction_contract_data": {"research": "SR3"}}""",
                )
                else -> HttpResponse(200, """{"results": []}""")
            }
        }

        ApiCacheStore(tempDir.resolve("api_cache.duckdb")).use { cache ->
            val client = UsaSpendingClient(transport = transport, cache = cache)
            val result = client.lookupVendor(
                dunsClean = "081315312",
                normalizedName = "ata engineering",
                dbaAlias = null,
                knownSbirContracts = emptySet(),
            )

            assertEquals(SourceStatus.VERIFIED_MATCH, result.spendSummary.sourceStatus)
            assertEquals(MatchConfidence.HIGH, result.spendSummary.matchConfidence)
            assertEquals("UEIATA123456", result.canonicalUei)
            assertEquals(2_500_000.0, result.spendSummary.sr3St3Obligations)
            assertEquals(2_500_000.0, result.spendSummary.postPhase2NonSbirDodObligations)
            assertTrue(result.spendSummary.activeDodIdv)
            assertTrue(result.spendSummary.hasProductionTransition)
            assertTrue(result.citations.any { it.identifier == "FA864924C0055" })
            assertTrue(result.citations.any { it.identifier == "FA864920D0001" })

            // Non-SBIR incumbent discovery excludes already-known SBIR vendors
            val incumbents = client.searchNonSbirIncumbents(
                scope = ScopeSpec(
                    capabilityAreaSummary = "Edge sensor fusion",
                    semanticQuery = "edge sensor fusion",
                    keywords = listOf("sensor fusion"),
                    naicsCodes = listOf("541715"),
                ),
                excludeNormalizedNames = setOf("some other vendor"),
                limit = 5,
            )
            assertNotNull(incumbents)
            assertEquals(1, incumbents.size)
            assertEquals("UEIATA123456", incumbents.first().uei)
        }
    }
}
