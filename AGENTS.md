# Project Guidelines

## Stack

- **Language**: Kotlin
- **Framework**: Google ADK (Kotlin)

## Coding Style

This codebase is read and reviewed extensively by a human. Optimize for immediate readability.

- **Guard clauses**: Check preconditions, invalid states, and edge cases at the top of a function and exit early (`return`, `throw`, `continue`) so the happy path stays unindented.
- **Flat control flow (never-nester)**: Keep control flow shallow (at most 1–2 levels of indentation). Flatten branching and loops with early exits, `when` expressions, standard collection operations, or extracted helper functions.
- **Short, focused functions**: Keep each function short and single-purpose. Extract a helper whenever a block represents a distinct step or would otherwise add nesting.
- **Self-documenting code**: Express intent through clear, domain-accurate names for types, functions, and variables rather than explanatory comments. Write comments only to explain *why* (non-obvious invariants, trade-offs, or external constraints).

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
