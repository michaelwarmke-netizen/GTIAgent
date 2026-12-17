/**
 * Text-embedding contract and Google Gemini implementation used to vectorize
 * SBIR award abstracts during ingestion and user queries at search time.
 */
package com.govtech.intel.embedding

import com.google.genai.Client
import com.google.genai.types.EmbedContentConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.time.Clock
import kotlin.math.min
import kotlin.math.pow
import kotlin.random.Random

/** Hint passed to the embedding model distinguishing indexed documents from search queries. */
enum class EmbeddingTaskType {
    RETRIEVAL_DOCUMENT,
    RETRIEVAL_QUERY,
}

/** Port interface for converting batches of text into fixed-length float vectors. */
interface EmbeddingClient {
    /** Identifier of the underlying embedding model (used to partition stored vectors). */
    val modelName: String

    /** Expected length of each returned embedding vector. */
    val dimensions: Int

    /** Embeds [texts] for the given [taskType], returning one vector per input in matching order. */
    suspend fun embedBatch(texts: List<String>, taskType: EmbeddingTaskType): List<FloatArray>
}

/**
 * Gemini-backed [EmbeddingClient] with client-side rate limiting and exponential backoff retries.
 */
class GeminiEmbeddingClient(
    private val client: Client,
    override val modelName: String = "gemini-embedding-001",
    override val dimensions: Int = 768,
    maxRpm: Int = 60,
    private val maxRetries: Int = 4,
    private val clock: Clock = Clock.systemUTC(),
    private val jitterProvider: () -> Long = { Random.nextLong(100, 500) },
) : EmbeddingClient {
    private val minDelayMs: Long = if (maxRpm > 0) (60_000L / maxRpm) else 0L
    private var lastRequestEpochMs: Long = 0L

    /** Convenience constructor creating a dedicated [Client] from an [apiKey]. */
    constructor(
        apiKey: String,
        modelName: String = "gemini-embedding-001",
        dimensions: Int = 768,
        maxRpm: Int = 60,
        maxRetries: Int = 4,
    ) : this(Client.builder().apiKey(apiKey).build(), modelName, dimensions, maxRpm, maxRetries)

    override suspend fun embedBatch(texts: List<String>, taskType: EmbeddingTaskType): List<FloatArray> {
        if (texts.isEmpty()) return emptyList()
        throttle()
        val config = EmbedContentConfig.builder()
            .outputDimensionality(dimensions)
            .taskType(taskType.name)
            .build()

        var attempt = 0
        while (true) {
            try {
                return executeBatch(texts, config)
            } catch (ex: Exception) {
                attempt++
                if (attempt > maxRetries || !isRetryable(ex)) throw ex
                val backoffMs = min(30_000L, (1_000.0 * 2.0.pow(attempt)).toLong()) + jitterProvider()
                delay(backoffMs)
            }
        }
    }

    private suspend fun executeBatch(texts: List<String>, config: EmbedContentConfig): List<FloatArray> =
        withContext(Dispatchers.IO) {
            val response = client.models.embedContent(modelName, texts, config)
            val embeddings = response.embeddings().orElse(emptyList())
            if (embeddings.size != texts.size) {
                throw IllegalStateException("Expected ${texts.size} embeddings, got ${embeddings.size}")
            }
            embeddings.map { emb ->
                val values = emb.values().orElse(emptyList())
                FloatArray(values.size) { idx -> values[idx] }
            }
        }

    private suspend fun throttle() {
        if (minDelayMs <= 0L) return
        val waitMs = (lastRequestEpochMs + minDelayMs) - clock.millis()
        if (waitMs > 0L) delay(waitMs)
        lastRequestEpochMs = clock.millis()
    }

    private fun isRetryable(ex: Exception): Boolean {
        val msg = ex.message.orEmpty()
        return "429" in msg || "RESOURCE_EXHAUSTED" in msg || "503" in msg || "500" in msg
    }
}
