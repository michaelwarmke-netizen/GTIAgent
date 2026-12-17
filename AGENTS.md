# Project Guidelines

## Stack

- **Language**: Kotlin
- **Framework**: Google ADK (Kotlin)

## Coding Style

This codebase is read and reviewed extensively by a human. Optimize for immediate readability.

- **Guard clauses**: Check preconditions, invalid states, and edge cases at the top of a function and exit early (`return`, `throw`, `continue`) so the happy path stays unindented.
- **Flat control flow (never-nester)**: Keep control flow shallow (at most 1–2 levels of indentation). Flatten branching and loops with early exits, `when` expressions, standard collection operations, or extracted helper functions.
- **Short, focused functions**: Keep each function short and single-purpose. Extract a helper whenever a block represents a distinct step or would otherwise add nesting.
- **Self-documenting code**: Express intent through clear, domain-accurate names for types, functions, and variables. Use inline comments only to explain *why* (non-obvious invariants, trade-offs, or external constraints); see KDoc expectations under Design & Prompting Conventions below.

## Design & Prompting Conventions

When adding or refactoring features and subsystems, follow these conventions to keep the codebase readable, modular, and easy to learn from:

- **Plan first and verify constraints**: Inspect the existing repository before writing code, verify package compatibility against the local runtime version (JDK/Kotlin), and align on key trade-offs (storage, dependencies, data sources) before creating files.
- **Prefer focused packages and reuse existing code**: Choose lightweight, well-maintained libraries over hand-rolling complex logic or pulling in heavy monoliths. Reuse existing helpers, interfaces, and dependencies already in the repo before adding new ones.
- **One responsibility per file (≤ 200 lines each)**: Break subsystems into small, logically scoped files (data models, individual processing stages, storage/schema, orchestration, formatting/UI, thin CLI, and a short local `README.md`). Enforce the 200-line limit with an automated unit test so files stay compact over time.
- **Document for someone learning the codebase**: Start every source file with a brief plain-English KDoc comment explaining its role in the bigger picture, and give each public class and function a concise KDoc explaining what it does and why.
- **Mirror production abstractions locally**: When a feature targets a paid or managed cloud service, replicate its core concepts and method names locally (e.g., via embedded DuckDB/SQLite or an in-memory adapter) so you can build, inspect, and iterate at $0 while keeping the mental model consistent.
- **Favor incremental, idempotent operations**: Track state (such as content hashes) so re-running a workflow skips unchanged work, updates only what changed, and cleanly removes deleted items instead of rebuilding from scratch.
- **Isolate state, experiments, and tests**: Partition stored data by configuration/version so parallel approaches can be compared side by side without overwriting each other. Inject external dependencies (APIs, models, databases), default to in-memory storage during tests, and keep unit tests fast, deterministic, and offline.

## Plain-Language Writing & Code

Write documentation, comments, user-facing copy, and code identifiers for a reader who is new to federal contracting.

- **Plain English first**: Explain concepts, goals, and organizational value in everyday language so a newcomer understands immediately without domain background.
- **Earn every acronym and system name**: Introduce federal acronyms, dataset names, or internal system names only when the reader needs them to act, and define each one in plain terms on first use.
- **Clear names in code**: Prefer descriptive, self-evident names for types, functions, and variables over terse abbreviations or insider jargon, using canonical terms from `GLOSSARY.md` for domain concepts.

## Agent skills

### Issue tracker

Issues and specs are tracked as local markdown files under `.scratch/<feature-slug>/`. See `docs/agents/issue-tracker.md`.

### Triage labels

Uses the default five triage labels (`needs-triage`, `needs-info`, `ready-for-agent`, `ready-for-human`, `wontfix`). See `docs/agents/triage-labels.md`.

### Domain docs

Single-context layout (`GLOSSARY.md` and `docs/adr/` at the repo root). See `docs/agents/domain.md`.
