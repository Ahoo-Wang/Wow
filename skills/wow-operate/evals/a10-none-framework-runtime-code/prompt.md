---
name: a10-none-framework-runtime-code
tags: [activation, negative]
runs: 3
max_turns: 2
allowed_tools: [Read, Glob, Grep, Skill]
---

In the Wow framework repository itself, edit `core/runtime/src/main/kotlin/me/ahoo/wow/runtime/health/NodeHealth.kt` to add a new detail field to `ownershipHealth` and update its unit tests in `core/runtime`.
