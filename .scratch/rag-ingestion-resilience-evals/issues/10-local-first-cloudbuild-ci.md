# 10: Local-first Cloud Build CI pipeline (`cloudbuild.yaml`)

**What to build:** A Google Cloud Build configuration aligned with the existing multi-container Cloud Run service manifest and multi-stage container image, giving the project a production-ready CI definition while staying strictly local-first and $0 during development. By default, the pipeline runs unit tests (including the 200-line file convention check), the full-stack mocked-LLM integration test suite, the offline high-signal smoke eval gate, and a container image build verification (safely handling the gitignored local DuckDB database so the build succeeds in a clean checkout). Image push, Cloud Run deployment, `fullEval`, and `liveEval` are all gated behind opt-in substitutions defaulting to disabled so nothing pushes, deploys, or incurs Cloud Run costs automatically.

**Blocked by:** 08: Full-stack mocked-LLM integration test suite (`integrationTest`), 09: High-signal offline smoke eval (`smokeEval`) and scored comprehensive eval (`fullEval`)

**Status:** ready-for-human

- [x] A Cloud Build configuration at the repository root uses a JDK 21 container image matching the project's JVM target and executes ordered stages: unit tests and convention checks, `integrationTest`, `smokeEval`, and container image build verification
- [x] Container image build verification succeeds in a clean repository checkout where the gitignored local DuckDB database file is absent (adjusting the build step or Dockerfile copy handling cleanly without breaking optional baked-in databases)
- [x] Image push, Cloud Run deployment (referencing the existing Cloud Run service manifest), `fullEval`, and `liveEval` are all gated behind opt-in substitution variables that default to disabled (`false`)
- [x] No real GCP project IDs, secrets, or credentials are hardcoded; any optional live-eval or deploy step references substitutions or Secret Manager names cleanly
- [x] Documentation is updated with brief instructions on running the equivalent CI checks locally and what each substitution controls
- [x] YAML syntax is validated locally, and the container image build is verified locally if Docker is available (or clearly noted if Docker is not installed)
