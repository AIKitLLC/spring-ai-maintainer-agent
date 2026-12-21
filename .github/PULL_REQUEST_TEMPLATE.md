<!--
  Every claim must map to verifiable evidence (test name, artifact field, or commit SHA).
  Upstream spring-projects/spring-ai is 100% read-only (upstream_automation: false).
-->

## 1. Seven Mandatory Axes

| Axis | Summary & Verifiable Evidence |
| --- | --- |
| **WHY** | |
| **SKY** | |
| **Goals** | |
| **Rules** | |
| **Gates** | |
| **Arch** | |
| **Sec** | |

## 2. Vital, Extended & Custom Gates (Before → After → Delta)

| Gate | Canonical ID | Before | After | Delta | Passed? |
| --- | --- | --- | --- | --- | --- |
| Build & Test | `GATE-BUILD-TEST` | | | | [ ] |
| Lint & Format | `GATE-LINT-FORMAT` | | | | [ ] |
| Arcade L1/L2 | `GATE-ARCADE-L1-L2` | | | | [ ] |
| ArcadeAttest | `GATE-ARCADE-ATTEST` | | | | [ ] |
| Redteam Doctrine | `GATE-REDTEAM-DOCTRINE` | | | | [ ] |
| Persistence Symmetry | `GATE-DEFECT-PERSISTENCE-SYMMETRY` | | | | [ ] |
| Multi-Pass / N+1 Guard | `GATE-DEFECT-MULTIPASS-GUARD` | | | | [ ] |
| Exception Contract | `GATE-DEFECT-EXCEPTION-CONTRACT` | | | | [ ] |
| Observability & Trajectory | `GATE-DEFECT-OBSERVABILITY-TRAJECTORY` | | | | [ ] |
| `rul-codegraph` MCP | `GATE-RUL-CODEGRAPH` | | | | [ ] |
| Dogfood Self-Host | `GATE-DOGFOOD-SELFHOST` | | | | [ ] |
| Self-Rebuild & Re-Run | `GATE-SELF-REBUILD-RERUN` | | | | [ ] |
| Public API Compat | `GATE-PUBLIC-API-COMPAT` | | | | [ ] |
| Supply-Chain Hygiene | `GATE-SUPPLYCHAIN-HYGIENE` | | | | [ ] |
| Multi-`SystemMessage` (`#7661`) | `GATE-CUSTOM-SPRINGAI-ADVISOR-SYSTEM-MESSAGES` | | | | [ ] |
| Empty-Stream Context (`#7510`) | `GATE-CUSTOM-SPRINGAI-STREAM-CONTEXT` | | | | [ ] |

## 3. Governance Checklist

- [ ] Target is `AIKitLLC/spring-ai` (or this repo); zero upstream writes to `spring-projects/spring-ai`.
- [ ] Fork auto-merge only on `auto/arcade-*` / `auto/fix-*` with 100% gate pass.
- [ ] Manual `workflow_dispatch` only (zero cron/schedule triggers).
- [ ] Zero secrets or literal secret-like prefixes committed.
- [ ] `MetaInfSpiGuard` respected (`spring.factories`, `META-INF/spring/*.imports`, `META-INF/services/*`).
