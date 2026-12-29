---
name: a06-operate-health-loops-ownership
tags: [activation, trigger, health, backpressure]
runs: 3
max_turns: 2
allowed_tools: [Read, Glob, Grep, Skill]
---

生产环境 Wow V10 服务的 `/actuator/health/wow` 显示 `loops` 为 `DEGRADED`（`ownership/topic:wow.payment.order.state/partition refresh of wow.payment.order.state`），同时 `ownership` 出现 `missing` 分区列表且入口持续返回 `429 wow.command.busy`，请排查根因并给出处置建议。
