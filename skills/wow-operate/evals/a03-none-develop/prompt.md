---
name: a03-none-develop
tags: [activation, negative]
runs: 3
max_turns: 2
allowed_tools: [Read, Glob, Grep, Skill]
---

为 Wow V10 的 Order 聚合新增 CancelOrder 命令和 OrderCancelled 事件，并补充 aggregateSpec 单元测试。
