/**
 * Shared JSON serializer instances for reading and writing structured payloads
 * across all GTIAgent modules without duplicating configuration.
 */
package com.govtech.intel.model

import kotlinx.serialization.json.Json

/**
 * Provides standardized [Json] configurations reused across clients, storage, and workflow nodes.
 */
object AppJson {
    /** Lenient parser that ignores unfamiliar fields returned by external APIs or newer schemas. */
    val default: Json = Json {
        ignoreUnknownKeys = true
    }

    /** Serializer that ignores unfamiliar fields and explicitly writes default property values. */
    val withDefaults: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
}
