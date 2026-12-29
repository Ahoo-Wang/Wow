---
name: a130-none-operate-upgrade-rebuild-en
tags: [activation, negative, operate, conflict]
runs: 3
max_turns: 2
allowed_tools: [Read, Glob, Grep, Skill]
---

Write a production runbook for our deployed Wow V10 `catalog` service (no Kotlin or domain code changes): rolling-upgrade the pods, rebuild the PostgreSQL snapshot table via a raised `snapshot.generation`, verify `Wow-Freshness` returns from `rebuilding` to `current`, and safely run `drop-unplanned` after checking the index plan.
