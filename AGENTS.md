# AGENTS.md — `spring-ai-maintainer-agent`

Hard invariants for agents working in this repository.

## Ownership & Governance

1. **Upstream Protection:** `spring-projects/spring-ai` is **100% read-only**. `upstream_automation: false`. Zero automated PRs, issues, or comments may ever be sent upstream. Owner `tuannx` approves any upstream action.
2. **Fork-Only Auto-Merge:** Internal fork PRs on `AIKitLLC/spring-ai` may auto-merge **only** for `auto/arcade-*` or `auto/fix-*` branches when 100% of all 12 Vital Gates, 2 Extended Blocking Gates, and 2 Custom Gates pass on the exact head SHA.
3. **Active vs Historical Targets:** Active open upstream issue target is `spring-projects/spring-ai#7661` (`PROB-ALL-CONTEXT-DROP`). `spring-projects/spring-ai#7510` is closed and kept solely as historical provenance (`status: "historical"`).
4. **No Draft PRs & No Cron:** Every PR must be Ready (never draft). `.github/workflows/maintainer-loop.yml` uses manual `workflow_dispatch` only — never `schedule` / `cron`.
5. **Orphan State Branch:** Persistent metrics, lessons, xref index, and runtime manifest live on the orphan `triage-state` branch (`metrics.jsonl`, `lessons.json`, `xref-index.json`, `runtime-manifest.json`). Never fabricate records.

## Architecture & Runtime Invariants

- **Default LLM (`DeepSeekFlashLlmClient`):** DeepSeek Flash (`deepseek-flash`) on `https://api.deepseek.com/v1/chat/completions`, bearer key from `DEEPSEEK_API_KEY`, overrides `OSM_DEEPSEEK_MODELS`/`OSM_DEEPSEEK_MODEL`/`DEEPSEEK_MODEL`, `max_tokens: 262144`, strictly omitting `response_format: json_object`. Fallbacks: `openrouter`, `gemini`.
- **Mandatory Turn-1 `rul-codegraph` MCP:** When `~/.local/bin/rulite-mcp` is active, call `graph_blast_radius` (`lang: "jvm"`, `k=5`, `hops=1`) and `graph_lookup` before editing.
- **Workspace Safety (`CodingWorkspaceTools` + `MetaInfSpiGuard`):** Path-jailed to target worktree; `git status --porcelain -uall` counts files inside newly created untracked subdirectories; `MetaInfSpiGuard` blocks deleting/moving classes registered in `META-INF/spring.factories`, `META-INF/spring/*.imports`, or `META-INF/services/*`; diff cap `15 files / 400 lines` default (`35 / 2000` hard cap).
- **12 Vital + 2 Extended + 2 Custom Gates:** See `maintainer.yaml` and `.github/PULL_REQUEST_TEMPLATE.md`.
- **Secrets Hygiene:** Never commit secrets or literal secret-like prefixes (`ghp_`, `sk-`, `AIza`, etc.). Scrub environment variables before spawning child processes.

## Local Checks

```bash
mvn -B -ntp verify
java -cp target/classes net.aikit.springaimaintainer.SpringAiMaintainerMain --selfcheck
```
