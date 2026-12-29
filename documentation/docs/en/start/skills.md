---
title: Agent Skills
description: Install the seven Wow 10 Agent Skills so AI coding and operations agents write verified Kotlin services, TypeScript clients, views, runbooks, and read-only business answers.
---

# Agent Skills

Generic coding agents often guess outdated Wow 9.x APIs, invent configuration keys, or suggest anti-patterns like manual outbox tables or direct database edits. Wow ships **seven specialized Agent Skills** that give your AI coding and operations agents Wow 10 workflows, architectural invariants, authorization boundaries, and verification checklists — checking every symbol and default against the exact Wow version in your repository.

::: tip Agent Skills vs. `@ahoo-wang/wow-ai-tools`
- **Agent Skills (this page)** teach *developer and SRE coding agents* (such as Claude Code or IDE agents) how to build, migrate, operate, and query Wow 10 applications.
- **[`@ahoo-wang/wow-ai-tools`](../typescript/ai-tools)** is a runtime TypeScript library for embedding *AI assistants and MCP servers* directly into your own Wow applications.
:::

## Install

All seven Skills live in the `ahoo-wow-skills` plugin and under [`skills/`](https://github.com/Ahoo-Wang/Wow/tree/main/skills) in the Wow repository.

**Option 1 — Install via Ahoo Skills Hub plugin:**

Install the `ahoo-wow-skills` plugin with your agent's plugin manager (for Wow 9.x applications, install the `v9` branch plugin instead; this plugin targets Wow 10 only).

**Option 2 — Copy directly into your project's skills directory (pinned to your Wow tag):**

```bash
git clone --depth 1 --branch v10.0.0-rc.37 https://github.com/Ahoo-Wang/Wow.git /tmp/wow-skills
mkdir -p .claude/skills
for skill in wow-develop wow-operate wow-client wow-data-query wow-view-definition wow-view-host wow-migrate; do
  cp -R "/tmp/wow-skills/skills/$skill" ".claude/skills/$skill"
  rm -rf ".claude/skills/$skill/evals"
done
```

Each installed Skill is self-contained inside its own directory (`SKILL.md`, `agents/`, `references/`, and optional `assets/` or `scripts/`; copy into `.claude/skills/` or `.agents/skills/` depending on your agent). When you upgrade Wow, refresh the plugin or re-copy from the new tag so every Skill stays aligned.

## What you can ask

Once installed, ask in plain language — the agent automatically selects the matching Skill and verifies its work:

- **Build a feature (`wow-develop`):** *"Add a `FreezeAccount` command to `Account` with a `409 already-frozen` rejection, block withdrawals while frozen, and add `aggregateSpec` tests."*
- **Triage production (`wow-operate`):** *"Order `SO-261031-42` is parked on `OrderSummaryProjection`. Give me a read-only diagnosis and the safe replay steps."*
- **Answer a live business question (`wow-data-query`):** *"How many orders shipped late last week by warehouse? Show the exact read-only query and any caveats."*

## Pick by deliverable

| Your goal | Skill | What it delivers | Leaves to others |
| --- | --- | --- | --- |
| Build, review, or diagnose a Wow 10 Kotlin service (aggregates, rejections, sagas, projections, queries, tests, Spring Boot host) | `wow-develop` | Verified code & tests, review findings, or root-cause analysis (fixes only when authorized) | 9.x migration (`wow-migrate`), production ops (`wow-operate`), TypeScript |
| Deploy, operate, upgrade, rebuild, scale, or troubleshoot a running service or cluster (parked aggregates, subscriptions, snapshots, stores, alerts) | `wow-operate` | Read-only triage report or verified runbook; mutations only after authorization | Domain code (`wow-develop`), 9.x migration (`wow-migrate`), business questions (`wow-data-query`) |
| Write TypeScript calling a Wow service (Manifest-generated clients, `WaitPlan` streams, queries, React hooks, CoSec) | `wow-client` | Generated or hand-written client code plus CI regeneration checks | Service code, View Engine definitions/hosts, 9.x client migration |
| Answer a business question from live service data | `wow-data-query` | Direct answer, exact read-only queries executed, and honesty caveats | Client code (`wow-client`), debugging failing queries (`wow-develop`) |
| Define View Engine views (fields, wording, narrowing, system views, dashboards) | `wow-view-definition` | `defineView` definitions, committed descriptor snapshot, i18n messages, `admit` tests | Host wiring (`wow-view-host`), client code |
| Wire View Engine into a React host (sources, datasets, `WowViewStore`, `ViewHost`, routes, record actions) | `wow-view-host` | Host wiring with `actionHarness`, `resolveNavigation`, and `admit` tests | View definitions (`wow-view-definition`) |
| Migrate a Wow 9.x service to Wow 10 (Kotlin source, config, HTTP/TS clients, data import, cut-over, rollback) | `wow-migrate` | Rewritten source + `migration-map.json`, rehearsal & cut-over evidence, rollback plan | Greenfield adoption (`wow-develop`), upgrades within 10.x |

## Guardrails built into every Skill

- **Scoped activation:** Skills activate only in repositories or tasks targeting Wow (`me.ahoo.wow` / `wow-*` / `@ahoo-wang/wow-*`), never hijacking unrelated DDD or Spring projects.
- **Explicit authorization boundaries:** Reviews and diagnoses stay strictly read-only until you authorize edits. For migrations, rewriting code, importing data, and cutting over production are three separate permissions — one never implies another.
- **Evidence over assumptions:** Whenever a store, log, or deployment is unreachable, the Skill reports the missing evidence rather than guessing.

Found a Skill inaccuracy or missed trigger? Update the plugin first, then [open an issue](https://github.com/Ahoo-Wang/Wow/issues/new?template=skill.md) titled `[Skill] <name>: <summary>` (without sharing private application data).
