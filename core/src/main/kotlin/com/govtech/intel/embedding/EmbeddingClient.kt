/**
 * Text-embedding contract and Google Gemini implementation used to vectorize
 * SBIR award abstracts, supporting documents, and user queries.
 */
package com.govtech.intel.embedding

import com.google.genai.Client
import com.google.genai.types.EmbedContentConfig
import com.govtech.intel.resilience.BackoffConfig
import com.govtech.intel.resilience.GenAiClientFactory
import com.govtech.intel.resilience.RetryClassifier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.time.Clock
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
 * Gemini-backed [EmbeddingClient] with client-side rate limiting, shared typed retry
 * classification, and exponential backoff with jitter. Never falls back to another
 * embedding model because vectors from different models are not comparable.
 */
class GeminiEmbeddingClient internal constructor(
    override val modelName: String,
    override val dimensions: Int,
    maxRpm: Int,
    private val backoff: BackoffConfig,
    private val clock: Clock,
    private val delayFn: suspend (Long) -> Unit,
    private val randomUnit: () -> Double,
    private val executeFn: suspend (List<String>, EmbedContentConfig) -> List<FloatArray>,
) : EmbeddingClient {
    private val minDelayMs: Long = if (maxRpm > 0) (60_000L / maxRpm) else 0L
    private var lastRequestEpochMs: Long = 0L

    /** Creates an embedding client backed by a shared [Client] (which should disable SDK retries). */
    constructor(
        client: Client,
        modelName: String = "gemini-embedding-001",
        dimensions: Int = 768,
        maxRpm: Int = 60,
        maxRetries: Int = 4,
        clock: Clock = Clock.systemUTC(),
        delayFn: suspend (Long) -> Unit = { delay(it) },
        randomUnit: () -> Double = { Random.nextDouble() },
    ) : this(
        modelName = modelName,
        dimensions = dimensions,
        maxRpm = maxRpm,
        backoff = BackoffConfig(maxAttempts = maxRetries + 1, initialDelayMs = 1_000L, maxDelayMs = 30_000L),
        clock = clock,
        delayFn = delayFn,
        randomUnit = randomUnit,
        executeFn = { texts, config -> invokeGemini(client, modelName, texts, config) },
    )

    /** Convenience constructor creating a dedicated [Client] with SDK retries disabled. */
    constructor(
        apiKey: String,
        modelName: String = "gemini-embedding-001",
        dimensions: Int = 768,
        maxRpm: Int = 60,
        maxRetries: Int = 4,
    ) : this(GenAiClientFactory.create(apiKey), modelName, dimensions, maxRpm, maxRetries)

    override suspend fun embedBatch(texts: List<String>, taskType: EmbeddingTaskType): List<FloatArray> {
        if (texts.isEmpty()) return emptyList()
        throttle()
        val config = EmbedContentConfig.builder()
            .outputDimensionality(dimensions)
            .taskType(taskType.name)
            .build()

        var attempt = 0
        while (true) {
            attempt++
            try {
                return executeFn(texts, config)
            } catch (ex: Exception) {
                if (ex is CancellationException && ex !is TimeoutCancellationException) throw ex
                if (attempt >= backoff.maxAttempts || !RetryClassifier.isRetriable(ex)) throw ex
                delayFn(backoff.delayMillis(attempt, randomUnit))
            }
        }
    }

    private suspend fun throttle() {
        if (minDelayMs <= 0L) return
        val waitMs = (lastRequestEpochMs + minDelayMs) - clock.millis()
        if (waitMs > 0L) delayFn(waitMs)
        lastRequestEpochMs = clock.millis()
    }

    private companion object {
        suspend fun invokeGemini(
            client: Client,
            modelName: String,
            texts: List<String>,
            config: EmbedContentConfig,
        ): List<FloatArray> = withContext(Dispatchers.IO) {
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
    }
}
