# 05: Resilient LLM calls with exponential backoff, jitter, fallback model, and prominent errors

**What to build:** Reliable, well-behaved model execution across every LLM call in the agent (intake scoping, Dossier synthesis, and human-in-the-loop fallback parsing). Duplicate hidden retries inside the Gemini SDK client are disabled so a single shared resilience executor—reusing Google ADK's exponential backoff with jitter—owns exact retry counts, jitter, audit logging, and fallback triggers. Transient, retriable errors retry on the primary model and automatically fail over to a configurable fallback model (`gemini-2.5-flash` by default) once primary retries are exhausted. Non-retriable errors fail immediately with zero retries and no fallback. Whenever a non-retriable error occurs—or when both the primary and fallback models exhaust retries—the agent surfaces a prominent, secret-redacted error message directly to the user, logs an audit event, and stops the workflow cleanly at both intake and synthesis without silently falling back to the deterministic Dossier template.

**Blocked by:** None (can start immediately)

**Status:** ready-for-agent

- [ ] The Gemini client is configured with SDK-level retries disabled so retries are not silently multiplied beneath the shared wrapper
- [ ] A shared resilient model-call executor (reusing ADK's retry policy / exponential backoff with jitter and accepting injectable delay and randomness for deterministic testing) wraps intake, synthesis, and human-in-the-loop fallback parsing
- [ ] Retriable errors (HTTP 408, 429, 500, 502, 503, 504, 529, and transient I/O or timeout exceptions, classified via typed SDK status codes first) are retried with exponential backoff and jitter on the primary model
- [ ] When primary-model retries are exhausted for a retriable error, the executor runs the same retry policy against the configured fallback model (`gemini-2.5-flash` by default, configurable via environment variables for intake and synthesis) and logs the failover event to the structured audit logger
- [ ] Non-retriable errors (HTTP 400, 401, 403, 404, 422, invalid credentials, policy/safety blocks, and coroutine cancellation) perform zero retries and do not invoke the fallback model
- [ ] Both non-retriable errors and dual exhaustion (primary and fallback both fail) emit a prominent, secret-redacted error message event to the user, record an audit event, and terminate the workflow cleanly at both intake and synthesis without falling back to the deterministic template (preserving deterministic fallback strictly for citation-guardrail exhaustion)
- [ ] Fast, deterministic virtual-time unit tests cover transient retry recovery, jittered exponential backoff bounds, non-retriable immediate bubbling, primary-to-fallback failover, and dual exhaustion, and the 200-line file-length convention test remains green
