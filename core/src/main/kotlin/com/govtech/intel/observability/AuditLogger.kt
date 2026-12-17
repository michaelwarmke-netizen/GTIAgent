/**
 * Structured JSON audit logger for workflow node completions, security refusals,
 * and final run summaries, with secret redaction before output.
 */
package com.govtech.intel.observability

import com.govtech.intel.model.AppJson
import com.govtech.intel.security.SecretRedactor
import kotlinx.serialization.encodeToString
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.slf4j.MDC

/**
 * Emits structured JSON observability events to stdout via SLF4J/Logback,
 * scrubbing secrets and sensitive patterns before any log line is written.
 */
class AuditLogger(
    private val knownSecrets: Collection<String> = emptyList(),
    private val logger: Logger = LoggerFactory.getLogger("com.govtech.intel.audit"),
    private val sink: ((String) -> Unit)? = null,
) {
    private val json = AppJson.withDefaults

    fun logNodeCompletion(event: NodeCompletionEvent) {
        val payload = json.encodeToString(event)
        emitStructured(
            eventType = event.eventType,
            traceId = event.traceId,
            sessionId = event.sessionId,
            nodeName = event.nodeName,
            payload = payload,
        )
    }

    fun logSecurityRefusal(
        traceId: String,
        sessionId: String,
        rawPrompt: String,
        rejectionReason: String,
    ): SecurityRefusalEvent {
        val event = SecurityRefusalEvent(
            traceId = traceId,
            sessionId = sessionId,
            rejectionReason = SecretRedactor.sanitizeSummary(rejectionReason, knownSecrets),
            inputSha256 = SecretRedactor.sha256Hex(rawPrompt),
        )
        val payload = json.encodeToString(event)
        emitStructured(
            eventType = event.eventType,
            traceId = traceId,
            sessionId = sessionId,
            nodeName = "refusal_node",
            payload = payload,
        )
        return event
    }

    fun logModelFailover(event: ModelFailoverEvent) {
        val sanitized = event.copy(reason = SecretRedactor.sanitizeSummary(event.reason, knownSecrets))
        emitStructured(sanitized.eventType, sanitized.traceId, sanitized.sessionId, sanitized.operation, json.encodeToString(sanitized))
    }

    fun logModelFailure(event: ModelFailureEvent) {
        val sanitized = event.copy(reason = SecretRedactor.sanitizeSummary(event.reason, knownSecrets))
        emitStructured(sanitized.eventType, sanitized.traceId, sanitized.sessionId, sanitized.operation, json.encodeToString(sanitized))
    }

    fun logContextBudget(event: ContextBudgetEvent) {
        emitStructured(event.eventType, event.traceId, event.sessionId, event.operation, json.encodeToString(event))
    }

    fun logRunAudit(record: RunAuditRecord): RunAuditRecord {
        val sanitized = record.copy(
            capabilityAreaSummary = SecretRedactor.sanitizeSummary(record.capabilityAreaSummary, knownSecrets),
            rejectionReason = record.rejectionReason?.let { SecretRedactor.sanitizeSummary(it, knownSecrets) },
        )
        val payload = SecretRedactor.redact(json.encodeToString(sanitized), knownSecrets)
        emitStructured(
            eventType = sanitized.eventType,
            traceId = sanitized.traceId,
            sessionId = sanitized.sessionId,
            nodeName = "workflow_complete",
            payload = payload,
        )
        return sanitized
    }

    private fun emitStructured(
        eventType: String,
        traceId: String,
        sessionId: String,
        nodeName: String,
        payload: String,
    ) {
        val redacted = SecretRedactor.redact(payload, knownSecrets)
        if (sink != null) {
            sink.invoke(redacted)
            return
        }
        MDC.put("eventType", eventType)
        MDC.put("traceId", traceId)
        MDC.put("sessionId", sessionId)
        MDC.put("nodeName", nodeName)
        try {
            logger.info(redacted)
        } finally {
            MDC.remove("eventType")
            MDC.remove("traceId")
            MDC.remove("sessionId")
            MDC.remove("nodeName")
        }
    }
}
