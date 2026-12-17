/**
 * ADK session-compaction helpers: a deterministic zero-cost [EventSummarizer]
 * for mock-LLM and offline tests, a resilient Gemini ADK [Model] wrapper for live
 * [LlmEventSummarizer], and a session history extractor for intake follow-ups.
 */
package com.govtech.intel.agent

import com.google.adk.kt.events.Event
import com.google.adk.kt.events.EventActions
import com.google.adk.kt.events.EventCompaction
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.models.Model
import com.google.adk.kt.sessions.Session
import com.google.adk.kt.summarizer.EventSummarizer
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FinishReason
import com.google.genai.Client
import com.google.genai.types.GenerateContentConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import java.util.UUID

/** Zero-cost deterministic [EventSummarizer] used in `--mock-llm` and offline tests. */
class DeterministicEventSummarizer(
    private val maxSnippetChars: Int = 120,
    private val maxEntries: Int = 12,
    private val onSummarized: ((Int) -> Unit)? = null,
) : EventSummarizer {
    override suspend fun summarizeEvents(events: List<Event>): Event? {
        if (events.isEmpty()) return null
        val startTs = events.minOf { it.timestamp }
        val endTs = events.maxOf { it.timestamp }
        val lines = events.mapNotNull { ev ->
            val text = ev.content?.text()?.replace(Regex("""\s+"""), " ")?.trim().orEmpty()
            if (text.isEmpty()) null else "${ev.author}: ${text.take(maxSnippetChars)}"
        }.take(maxEntries)
        if (lines.isEmpty()) return null
        onSummarized?.invoke(events.size)

        val summary = "Summary of ${events.size} earlier events:\n" + lines.joinToString("\n") { "- $it" }
        val compaction = EventCompaction(
            startTimestamp = startTs,
            endTimestamp = endTs,
            compactedContent = Content.fromText("model", summary),
        )
        return Event(
            id = UUID.randomUUID().toString(),
            invocationId = "compaction-${UUID.randomUUID()}",
            author = "user",
            actions = EventActions(compaction = compaction),
            timestamp = System.currentTimeMillis(),
        )
    }
}

/**
 * Thin ADK [Model] adapter delegating to [Client] through [ResilientModelCaller]
 * so ADK's built-in `LlmEventSummarizer` inherits retry, jitter, and model failover.
 */
class ResilientGeminiAdkModel(
    private val client: Client,
    override val name: String,
    private val fallbackModel: String?,
    private val modelCaller: ResilientModelCaller,
) : Model {
    override fun generateContent(llmRequest: LlmRequest, stream: Boolean): Flow<LlmResponse> = flow {
        val prompt = llmRequest.contents
            .mapNotNull { content -> content.text()?.takeIf { it.isNotBlank() }?.let { "${content.role}: $it" } }
            .joinToString("\n\n")
        val text = withContext(Dispatchers.IO) {
            modelCaller.execute("session_compaction", name, fallbackModel) { model ->
                client.models.generateContent(model, prompt, GenerateContentConfig.builder().build()).text().orEmpty()
            }
        }
        emit(
            LlmResponse(
                content = Content.fromText("model", text),
                finishReason = FinishReason.STOP,
                turnComplete = true,
            ),
        )
    }
}

/** Extracted session-level summary and recent conversational turns for intake scoping. */
data class SessionConversationContext(
    val compactedSummary: String?,
    val priorTurns: List<String>,
)

/** Reads the latest compacted summary and prior turns from an ADK [Session]. */
object SessionContextExtractor {
    /** Extracts the latest compaction summary and prior non-compaction turns preceding [currentInvocationId]. */
    fun extract(session: Session, currentInvocationId: String): SessionConversationContext {
        val events = session.events
        val latestCompaction = events.mapNotNull { it.actions.compaction }.lastOrNull()
        val compactedSummary = latestCompaction?.compactedContent?.text()?.trim()?.takeIf { it.isNotEmpty() }
        val cutoffTs = latestCompaction?.endTimestamp ?: Long.MIN_VALUE

        val priorTurns = events.asSequence()
            .filter { it.invocationId != currentInvocationId }
            .filter { it.actions.compaction == null }
            .filter { it.timestamp > cutoffTs }
            .mapNotNull { ev ->
                val text = ev.content?.text()?.replace(Regex("""\s+"""), " ")?.trim().orEmpty()
                if (text.isEmpty()) null else "${ev.author}: $text"
            }
            .toList()

        return SessionConversationContext(compactedSummary, priorTurns)
    }
}
