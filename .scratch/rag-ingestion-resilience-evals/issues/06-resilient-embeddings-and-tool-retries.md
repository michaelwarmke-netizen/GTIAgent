# 06: Resilient embedding calls and bounded single-layer tool retries

**What to build:** Consistent retry and failure handling across the remaining non-chat external boundaries: the Gemini embedding client, the patent Model Context Protocol (MCP) client, the deterministic ADK tool executor, and the shared HTTP transport. Embedding calls reuse the typed retry classifier with exponential backoff and jitter without falling back to a different embedding model (since vectors from different models cannot be compared in the same cosine-similarity space); on exhaustion, ingestion fails cleanly for the affected batch while query-time search degrades to keyword-only search with a clear warning. Tool calls retry only transient, retryable failures in a single bounded layer per call path—avoiding multiplicative retries across the HTTP transport and tool wrapper—and never retry authentication rejections, blocked tools, invalid inputs, or coroutine cancellation.

**Blocked by:** 05: Resilient LLM calls with exponential backoff, jitter, fallback model, and prominent errors

**Status:** ready-for-human

- [x] The Gemini embedding client uses the shared typed retriable-error classification and exponential backoff with jitter (reusing injectable delay/randomness for tests) with no fallback embedding model
- [x] When embedding retries are exhausted, ingestion fails cleanly for the batch rather than storing corrupt or mismatched vectors, while query-time search degrades gracefully to keyword-only search with a logged warning
- [x] Retryable tool failures (rate limited, upstream timeout, upstream 5xx, MCP disconnected) are retried with bounded exponential backoff and jitter in the patent MCP client and for tools in the deterministic tool executor that do not already retry at the HTTP transport layer
- [x] Non-retryable tool errors (auth rejected, tool blocked, invalid input) and coroutine cancellation perform zero retries
- [x] The shared HTTP transport exposes injectable delay/randomness (or proportional jitter) so retry timing is deterministic in unit tests, and total retries along any single USASpending or MCP call path stay bounded within the existing node timeout without double-retrying
- [x] Fast, deterministic unit tests cover embedding retry recovery/exhaustion, tool retry vs. non-retryable pass-through, and MCP transient recovery, and the 200-line file-length convention test remains green
