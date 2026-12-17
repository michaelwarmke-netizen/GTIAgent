/**
 * Helper utilities for binding Kotlin FloatArray embedding vectors to DuckDB JDBC
 * parameters and ensuring JDBC Array resources are always freed.
 */
package com.govtech.intel.storage

import java.sql.Array as SqlArray
import java.sql.Connection

/**
 * Safely converts between Kotlin [FloatArray] embeddings and DuckDB JDBC `FLOAT` arrays.
 */
object DuckDbVectors {
    /** Creates a DuckDB `FLOAT` JDBC array from [vector], passes it to [block], and frees it afterward. */
    inline fun <T> withFloatArray(connection: Connection, vector: FloatArray, block: (SqlArray) -> T): T {
        val boxed = Array(vector.size) { idx -> vector[idx] }
        val sqlArray = connection.createArrayOf("FLOAT", boxed)
        return try {
            block(sqlArray)
        } finally {
            sqlArray.free()
        }
    }

    /** Converts a JDBC array result into a [FloatArray], or returns null if absent or unexpected. */
    fun toFloatArrayOrNull(sqlArray: SqlArray?): FloatArray? {
        val raw = sqlArray?.array as? Array<*> ?: return null
        return FloatArray(raw.size) { idx -> (raw[idx] as Number).toFloat() }
    }
}
