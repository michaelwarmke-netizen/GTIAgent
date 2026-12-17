package com.govtech.intel.agent

import com.google.adk.kt.retry.ExponentialBackoff
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.types.Content
import com.google.genai.errors.ApiException
import com.govtech.intel.clients.NonSbirIncumbent
import com.govtech.intel.clients.UsaSpendingLookupPort
import com.govtech.intel.clients.UsaSpendingLookupResult
import com.govtech.intel.clients.UsptoLookupPort
import com.govtech.intel.clients.UsptoLookupResult
import com.govtech.intel.model.IpSummary
import com.govtech.intel.model.ScopeSpec
import com.govtech.intel.model.SourceStatus
import com.govtech.intel.model.SpendSummary
import com.govtech.intel.observability.AuditLogger
import com.govtech.intel.resilience.GenAiClientFactory
import com.govtech.intel.resilience.LlmCallException
import com.govtech.intel.resilience.RetryClassifier
import com.govtech.intel.storage.SbirSearchPort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ResilientModelCallerTest {
    private val testPolicy = ExponentialBackoff.builder()
        .maxAttempts(3)
        .initialDelayMillis(100L)
        .maxDelayMillis(1_000L)
        .backoffFactor(2.0)
        .jitter(0.2)
        .build()

    @Test
    fun `GenAiClientFactory disables hidden SDK retries`() {
        val opts = GenAiClientFactory.noRetryHttpOptions()
        assertEquals(1, opts.retryOptions().get().attempts().get())
    }

    @Test
    fun `retries transient errors with bounded jittered exponential backoff and recovers on primary`() = runTest {
        val delays = mutableListOf<Long>()
        val caller = ResilientModelCaller(
            policy = testPolicy,
            delayFn = { d -> delays.add(d.inWholeMilliseconds); delay(d) },
            randomUnit = { 0.5 }, // midpoint = exact base delay (no jitter offset)
        )
        var attempts = 0
        val result = caller.execute("intake", "primary-model", "fallback-model") { model ->
            assertEquals("primary-model", model)
            attempts++
            when (attempts) {
                1 -> throw ApiException(429, "RESOURCE_EXHAUSTED", "rate limit")
                2 -> throw IOException("connection reset")
                else -> "recovered"
            }
        }
        assertEquals("recovered", result)
        assertEquals(3, attempts)
        assertEquals(listOf(100L, 200L), delays)
    }

    @Test
    fun `jitter stays strictly within configured bounds`() = runTest {
        val minDelays = mutableListOf<Long>()
        val maxDelays = mutableListOf<Long>()
        val minCaller = ResilientModelCaller(testPolicy, delayFn = { minDelays.add(it.inWholeMilliseconds) }, randomUnit = { 0.0 })
        val maxCaller = ResilientModelCaller(testPolicy, delayFn = { maxDelays.add(it.inWholeMilliseconds) }, randomUnit = { 1.0 })

        assertFailsWith<LlmCallException> { minCaller.execute("op", "m1") { throw ApiException(503, "UNAVAILABLE", "down") } }
        assertFailsWith<LlmCallException> { maxCaller.execute("op", "m1") { throw ApiException(503, "UNAVAILABLE", "down") } }

        assertEquals(listOf(80L, 160L), minDelays)
        assertEquals(listOf(120L, 240L), maxDelays)
    }

    @Test
    fun `non-retriable errors fail immediately with zero retries and no fallback, and cancellation rethrows`() = runTest {
        val audit = mutableListOf<String>()
        val caller = ResilientModelCaller(
            policy = testPolicy,
            auditLogger = AuditLogger(knownSecrets = listOf("sk-super-secret"), sink = audit::add),
            knownSecrets = listOf("sk-super-secret"),
            delayFn = { error("Should never delay on non-retriable error") },
        )
        for (code in listOf(400, 401, 403, 404, 422)) {
            val modelsCalled = mutableListOf<String>()
            val ex = assertFailsWith<LlmCallException> {
                caller.execute("intake", "primary", "fallback") { m ->
                    modelsCalled.add(m)
                    throw ApiException(code, "ERR", "bad key sk-super-secret")
                }
            }
            assertEquals(listOf("primary"), modelsCalled)
            assertFalse(ex.retriable)
            assertEquals(1, ex.attemptsMade)
            assertFalse("sk-super-secret" in ex.redactedUserMessage)
        }
        assertFalse(audit.any { "MODEL_FAILOVER" in it })
        assertTrue(audit.none { "sk-super-secret" in it })

        // CancellationException propagates immediately without wrapping or fallback.
        var called = 0
        assertFailsWith<CancellationException> {
            caller.execute("intake", "primary", "fallback") {
                called++
                throw CancellationException("cancelled by caller")
            }
        }
        assertEquals(1, called)
        assertFalse(RetryClassifier.isRetriable(RuntimeException("Blocked by SAFETY policy")))
    }

    @Test
    fun `fails over to fallback model after primary exhaustion and reports dual exhaustion cleanly`() = runTest {
        val audit = mutableListOf<String>()
        val caller = ResilientModelCaller(
            policy = testPolicy,
            auditLogger = AuditLogger(knownSecrets = listOf("secret-token"), sink = audit::add),
            knownSecrets = listOf("secret-token"),
            delayFn = { },
            randomUnit = { 0.5 },
        )

        // Failover recovery: 3 failures on primary, 1 failure on fallback, then success.
        val sequence = mutableListOf<String>()
        val ok = caller.execute("synth", "gemini-primary", "gemini-2.5-flash") { model ->
            sequence.add(model)
            if (sequence.size <= 4) throw ApiException(529, "OVERLOADED", "busy")
            "from-fallback"
        }
        assertEquals("from-fallback", ok)
        assertEquals(listOf("gemini-primary", "gemini-primary", "gemini-primary", "gemini-2.5-flash", "gemini-2.5-flash"), sequence)
        assertEquals(1, audit.count { "MODEL_FAILOVER" in it })

        // Dual exhaustion: both primary and fallback fail all 3 attempts.
        audit.clear()
        val dualCalls = mutableListOf<String>()
        val ex = assertFailsWith<LlmCallException> {
            caller.execute("synth", "gemini-primary", "gemini-2.5-flash") { model ->
                dualCalls.add(model)
                throw ApiException(503, "UNAVAILABLE", "still down for secret-token")
            }
        }
        assertEquals(6, dualCalls.size)
        assertEquals(6, ex.attemptsMade)
        assertEquals("gemini-2.5-flash", ex.fallbackModel)
        assertTrue(ex.redactedUserMessage.contains("gemini-primary") && ex.redactedUserMessage.contains("gemini-2.5-flash"))
        assertFalse("secret-token" in ex.redactedUserMessage)
        assertEquals(1, audit.count { "MODEL_FAILOVER" in it })
        assertEquals(1, audit.count { "MODEL_FAILURE" in it })
    }

    @Test
    fun `workflow emits prominent redacted error and terminates cleanly without deterministic fallback at intake and synthesis`() = runTest {
        // 1. Intake error terminates before SBIR search.
        var sbirCalled = false
        val intakeAudit = mutableListOf<String>()
        val intakeDeps = baseDeps(
            intakeLlm = IntakeLlmPort { throw ApiException(401, "UNAUTHENTICATED", "invalid key my-secret-key") },
            sbirSearch = SbirSearchPort { _, _, _ -> sbirCalled = true; emptyList() },
            synthesizerLlm = SynthesizerLlmPort { _, _, _, _ -> error("should not reach synth") },
            audit = intakeAudit,
        )
        val intakeRunner = InMemoryRunner(GovTechWorkflowFactory.createApp(intakeDeps, "err-intake"))
        val intakeKey = SessionKey("err-intake", "u1", "s1")
        intakeRunner.sessionService.createSession(intakeKey)
        val intakeEvents = intakeRunner.runAsync(intakeKey.userId, intakeKey.id!!, newMessage = Content.fromText("user", "sonar")).toList()
        assertFalse(sbirCalled)
        val intakeText = intakeEvents.mapNotNull { it.content?.text() }.joinToString("\n")
        assertTrue("Error" in intakeText && "intake_agent" in intakeText)
        assertFalse("my-secret-key" in intakeText)
        assertTrue(intakeAudit.any { "MODEL_FAILURE" in it })

        // 2. Synthesis error terminates without emitting a fallback deterministic Dossier.
        val synthAudit = mutableListOf<String>()
        val synthDeps = baseDeps(
            intakeLlm = IntakeLlmPort { ScopeSpec("sonar", "sonar", listOf("sonar"), inScope = true) },
            sbirSearch = SbirSearchPort { _, _, _ -> emptyList() },
            synthesizerLlm = SynthesizerLlmPort { _, _, _, _ ->
                throw LlmCallException("synthesizer_agent", "p", "f", 6, true, "**Error — Language Model Call Failed:** exhausted for my-secret-key")
            },
            audit = synthAudit,
        )
        val synthRunner = InMemoryRunner(GovTechWorkflowFactory.createApp(synthDeps, "err-synth"))
        val synthKey = SessionKey("err-synth", "u1", "s2")
        synthRunner.sessionService.createSession(synthKey)
        val synthEvents = synthRunner.runAsync(synthKey.userId, synthKey.id!!, newMessage = Content.fromText("user", "sonar")).toList()
        val synthText = synthEvents.mapNotNull { it.content?.text() }.joinToString("\n")
        assertTrue("Error" in synthText && "exhausted" in synthText)
        assertFalse("my-secret-key" in synthText)
        assertFalse("GUARDRAIL_FALLBACK" in synthText)
        val session = synthRunner.sessionService.getSession(synthKey)!!
        assertNull(session.state[SessionKeys.DOSSIER_JSON])
    }

    private fun baseDeps(
        intakeLlm: IntakeLlmPort,
        sbirSearch: SbirSearchPort,
        synthesizerLlm: SynthesizerLlmPort,
        audit: MutableList<String>,
    ) = WorkflowDependencies(
        intakeLlm = intakeLlm,
        sbirSearch = sbirSearch,
        embeddingClient = null,
        usptoLookup = UsptoLookupPort { _, _ -> UsptoLookupResult(IpSummary(sourceStatus = SourceStatus.VERIFIED_ZERO), emptyList()) },
        usaSpendingLookup = object : UsaSpendingLookupPort {
            override suspend fun lookupVendor(dunsClean: String?, normalizedName: String, dbaAlias: String?, knownSbirContracts: Set<String>) =
                UsaSpendingLookupResult(null, SpendSummary(sourceStatus = SourceStatus.VERIFIED_ZERO), emptyList())
            override suspend fun searchNonSbirIncumbents(scope: ScopeSpec, excludeNormalizedNames: Set<String>, limit: Int) =
                emptyList<NonSbirIncumbent>()
        },
        synthesizerLlm = synthesizerLlm,
        skipHitl = true,
        auditLogger = AuditLogger(knownSecrets = listOf("my-secret-key"), sink = audit::add),
        knownSecrets = listOf("my-secret-key"),
    )
}
