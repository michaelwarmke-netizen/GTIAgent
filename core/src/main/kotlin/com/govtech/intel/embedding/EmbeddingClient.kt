package com.govtech.intel.embedding

import com.google.genai.Client
import com.google.genai.types.EmbedContentConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.min
import kotlin.math.pow
import kotlin.random.Random

enum class EmbeddingTaskType {
    RETRIEVAL_DOCUMENT,
    RETRIEVAL_QUERY,
}

interface EmbeddingClient {
    val modelName: String
    val dimensions: Int
    suspend fun embedBatch(texts: List<String>, taskType: EmbeddingTaskType): List<FloatArray>
}

class GeminiEmbeddingClient(
    apiKey: String,
    override val modelName: String = "gemini-embedding-001",
    override val dimensions: Int = 768,
    private val maxRpm: Int = 60,
    private val maxRetries: Int = 4,
) : EmbeddingClient {
    private val client: Client = Client.builder().apiKey(apiKey).build()
    private val minDelayMs: Long = if (maxRpm > 0) (60_000L / maxRpm) else 0L
    private var lastRequestEpochMs: Long = 0L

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
                return withContext(Dispatchers.IO) {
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
            } catch (ex: Exception) {
                attempt++
                if (attempt > maxRetries || !isRetryable(ex)) throw ex
                val backoffMs = min(30_000L, (1_000.0 * 2.0.pow(attempt)).toLong()) + Random.nextLong(100, 500)
                delay(backoffMs)
            }
        }
    }

    private suspend fun throttle() {
        if (minDelayMs <= 0L) return
        val now = System.currentTimeMillis()
        val waitMs = (lastRequestEpochMs + minDelayMs) - now
        if (waitMs > 0L) delay(waitMs)
        lastRequestEpochMs = System.currentTimeMillis()
    }

    private fun isRetryable(ex: Exception): Boolean {
        val msg = ex.message.orEmpty()
        return "429" in msg || "RESOURCE_EXHAUSTED" in msg || "503" in msg || "500" in msg
    }
}
