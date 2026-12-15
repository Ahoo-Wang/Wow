---
name: b02-rolling-upgrade-and-access-walk
tags: [behavior, upgrade, access-walk, rebuild]
runs: 3
max_turns: 8
allowed_tools: [Read, Glob, Grep, Skill]
---

We are rolling out a new version of our Wow 10 service on MongoDB + ClickHouse that adds a new `@Access` attribute, raises `@AggregateRoot(stateRevision = 2)`, and replaces an old query index. Give the operational runbook, monitoring signals, ClickHouse follow-up, and when it is safe to drop the old query index.
