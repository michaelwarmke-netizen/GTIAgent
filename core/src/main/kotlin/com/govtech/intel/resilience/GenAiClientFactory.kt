/**
 * Factory for Google GenAI SDK clients with SDK-level retries disabled so our
 * shared resilience layer owns exact retry counts, jitter, audit logging, and failover.
 */
package com.govtech.intel.resilience

import com.google.genai.Client
import com.google.genai.types.HttpOptions
import com.google.genai.types.HttpRetryOptions

/** Builds configured [Client] instances with hidden SDK retries turned off. */
object GenAiClientFactory {
    /** Creates a Gemini [Client] using [apiKey] with `HttpRetryOptions.attempts = 1`. */
    fun create(apiKey: String): Client = Client.builder()
        .apiKey(apiKey)
        .httpOptions(noRetryHttpOptions())
        .build()

    /** Returns [HttpOptions] configured to execute exactly one attempt (zero SDK retries). */
    fun noRetryHttpOptions(): HttpOptions = HttpOptions.builder()
        .retryOptions(HttpRetryOptions.builder().attempts(1).build())
        .build()
}
