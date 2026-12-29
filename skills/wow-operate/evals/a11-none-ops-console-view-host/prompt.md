---
name: a11-none-ops-console-view-host
tags: [activation, negative]
runs: 3
max_turns: 2
allowed_tools: [Read, Glob, Grep, Skill]
---

In `platform/ops/console/src/views/parkedActions.ts`, wire a new declared action into the Ops Console View Engine host and add an `actionHarness` test for it.
