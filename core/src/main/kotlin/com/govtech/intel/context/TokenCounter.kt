/**
 * Token-counting abstraction and Google Gemini implementation used by
 * [PromptBudgeter] to request exact model token counts before falling back
 * to the local character-based heuristic.
 */
package com.govtech.intel.context

import com.google.genai.Client
import com.google.genai.types.CountTokensConfig
import com.govtech.intel.resilience.RetryClassifier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory

/**
 * Strategy for measuring prompt token counts for a specific language model.
 * Implementations return `null` when counting is unsupported or unavailable so
 * callers can safely fall back to [PromptBudgeter.estimateTokens].
 */
interface TokenCounter {
    /** Returns true when this counter supports exact token counting for [modelName]. */
    fun supportsModel(modelName: String): Boolean

    /**
     * Counts tokens in [text] using the tokenizer for [modelName], or returns `null`
     * if [modelName] is unsupported or the lookup fails.
     */
    suspend fun countTokens(text: String, modelName: String): Int?
}

/**
 * [TokenCounter] backed by the Google GenAI SDK's `models.countTokens` endpoint.
 * Supports Gemini model identifiers (with or without a `models/` prefix) and returns
 * `null` on unsupported models or non-cancellation errors so budgeting falls back
 * to the local heuristic without blocking prompt assembly.
 */
class GeminiTokenCounter internal constructor(
    private val countFn: suspend (modelName: String, text: String) -> Int?,
    private val logger: Logger = LoggerFactory.getLogger(GeminiTokenCounter::class.java),
) : TokenCounter {
    /** Creates a token counter backed by a shared Gemini [Client]. */
    constructor(client: Client) : this(
        countFn = { model, text -> invokeGemini(client, model, text) },
    )

    override fun supportsModel(modelName: String): Boolean {
        val normalized = modelName.trim().lowercase().removePrefix("models/")
        return normalized.startsWith("gemini-")
    }

    override suspend fun countTokens(text: String, modelName: String): Int? {
        if (text.isEmpty()) return 0
        if (!supportsModel(modelName)) return null
        return try {
            countFn(modelName, text)?.takeIf { it >= 0 }
        } catch (ex: Exception) {
            if (ex is CancellationException && ex !is TimeoutCancellationException) throw ex
            logger.warn(
                "Gemini countTokens failed for model '{}' ({}); falling back to local heuristic.",
                modelName,
                RetryClassifier.describe(ex),
            )
            null
        }
    }

    private companion object {
        val EMPTY_CONFIG: CountTokensConfig = CountTokensConfig.builder().build()

        suspend fun invokeGemini(client: Client, modelName: String, text: String): Int? =
            withContext(Dispatchers.IO) {
                client.models.countTokens(modelName, text, EMPTY_CONFIG).totalTokens().orElse(null)
            }
    }
}
