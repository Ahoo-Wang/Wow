---
name: b01-parked-ledger-and-stale
tags: [behavior, ops, parked, read-only]
runs: 3
max_turns: 8
allowed_tools: [Read, Glob, Grep, Skill]
---

我们的 Wow V10 服务在生产环境开启了 `wow.http.ops.enabled: true`，`wow.subscription.parked.aggregates` 持续大于 0，部分条目处于 `exhausted` 状态。请给出完整的只读排查与安全处置方案（说明什么时候应该 retry、什么时候才能 skip、如何防止误跳过新停放的提交）。不要直接执行任何变更。
