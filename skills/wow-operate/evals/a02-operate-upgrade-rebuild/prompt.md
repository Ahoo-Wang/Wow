---
name: a02-operate-upgrade-rebuild
tags: [activation, trigger, upgrade, rebuild]
runs: 3
max_turns: 2
allowed_tools: [Read, Glob, Grep, Skill]
---

Plan a zero-downtime rolling upgrade of our Wow 10 service that adds a new @Access attribute and raises snapshot stateRevision on MongoDB + ClickHouse.
