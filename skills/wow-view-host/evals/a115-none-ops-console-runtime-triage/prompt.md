---
name: a115-none-ops-console-runtime-triage
tags: [activation, negative, ops-console]
runs: 3
max_turns: 2
allowed_tools: [Read, Glob, Grep, Skill]
---

In production, the Wow Ops Console shows 120 exhausted parked aggregates for the order-projection subscription. Walk me through triaging the failure cluster in the Ops Console and deciding which entries to retry or skip safely.
