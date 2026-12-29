---
name: a129-none-operate-parked-triage-zh
tags: [activation, negative, operate, conflict]
runs: 3
max_turns: 2
allowed_tools: [Read, Glob, Grep, Skill]
---

生产环境里 Wow V10 的 `ordering` 服务在 Ops Console 里有 12 条停放（parked）台账条目，且 `OrderProcessSaga.onOrderSubmitted` 订阅出现持续延迟。不要改领域代码，直接给我停放条目的 `retry` / `skip` 处置方案、前置授权边界和订阅 lag 排查步骤（`GET /wow/ops/subscriptions`、`POST /wow/ops/parked/list`）。
