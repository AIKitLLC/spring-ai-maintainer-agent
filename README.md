# `spring-ai-maintainer-agent`

Standalone Java 21 native self-dogfooding OSS maintainer agent for **`AIKitLLC/spring-ai`** (upstream **`spring-projects/spring-ai`** is 100% read-only; `upstream_automation: false`).

## Features

- **Native Spring AI Dogfooding:** `ToolCallback`, `CallAdvisor`, `StreamAdvisor` abstractions, `SpringAiAdvisorDogfoodHarness` (dynamic reflection bridge to `org.springframework.ai.chat.client.advisor.ToolCallingAdvisor` under `-Pdogfood-fork`), and `SpringAiSelfRebuildRunner` (`gen N -> gen N+1` drift detection, `sha256:` tree digest, rebuild, re-run, fail-closed rollback).
- **Custom Spring AI Gates:**
  - `GATE-CUSTOM-SPRINGAI-ADVISOR-SYSTEM-MESSAGES` (`#7661`, `PROB-ALL-CONTEXT-DROP`)
  - `GATE-CUSTOM-SPRINGAI-STREAM-CONTEXT` (`#7510` historical, `PROB-ALL-EMPTY-STREAM`)
- **Sandboxed Coding Workspace Tools:** `list_files`, `search_code`, `read_file`, `edit_file`, `create_file`, `delete_file`, `move_file`, `revert_file`, `git_diff_summary` (with `git status --porcelain -uall` and `git diff HEAD --numstat`), `MetaInfSpiGuard` (`spring.factories`, `META-INF/spring/*.imports`, `META-INF/services/*`), Apache-2.0 header checks, and diff caps (`15f/400L` default, `35f/2000L` hard cap).
- **Codegraph MCP (`rul-codegraph`):** Secret-scrubbed stdio JSON-RPC 2.0 client for `~/.local/bin/rulite-mcp --rows 0` (`lang: "jvm"`, mandatory Turn-1 `graph_blast_radius`, `graph_lookup`, `vector_search` semantic search, `codegraph-receipt.json`).
- **Meta Model API Default LLM:** `MetaMuseLlmClient` (`muse-ember-1.1` -> `muse-ember-1.0` on `https://api.meta.ai/v1`, `META_API_KEY` / `MODEL_API_KEY`, `max_tokens: 262144`, omitting `response_format`), plus OpenRouter and Gemini fallbacks in `FreeLlmClient`.
- **Autonomous Optimizer & Fork Review Agent:** `SpringAiCodeOptimizerAgent` (batched JSON tool loop, subtree cooldown, Reflector lesson distillation) and `ForkPrReviewMergeAgent` (fork-only `auto/arcade-*`/`auto/fix-*`, 12 Vital + 2 Extended + 2 Custom gates, `osm-pr-audit:<sha>:<VERDICT>` marker).
- **Inbound MCP Server (`oss-maintainer-mcp`):** Stdio JSON-RPC 2.0 server exposing `osm.list_pairs`, `osm.detect_drift`, `osm.run_dogfood_selfcheck`, `osm.self_rebuild_rerun`, `osm.cross_compare`, and `osm.query_lessons`.

## Quick Start

```bash
# Build and run all JUnit 5 tests (zero private repo deps required)
mvn -B -ntp verify

# Run selfcheck CLI
java -cp target/classes net.aikit.springaimaintainer.SpringAiMaintainerMain --selfcheck

# Start inbound stdio MCP server
java -cp target/classes net.aikit.springaimaintainer.SpringAiMaintainerMain --serve-mcp-stdio

# Link & build against a local AIKitLLC/spring-ai checkout
SPRING_AI_FORK_DIR=/path/to/spring-ai bash scripts/install-fork-spring-ai.sh
mvn -B -ntp -Pdogfood-fork test
```

## Persistent State

Metrics, distilled lessons, xref index, and runtime manifests are stored on the orphan `triage-state` branch (`metrics.jsonl`, `lessons.json`, `xref-index.json`, `runtime-manifest.json`).
