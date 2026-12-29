---
name: b04-command-timeouts-and-history-incomplete
tags: [behavior, triage, timeouts, history]
runs: 3
max_turns: 8
allowed_tools: [Read, Glob, Grep, Skill]
---

在生产环境 Wow V10 服务里，客户端同时报告了三类错误：
1. `504 wow.wait.timeout`
2. `504 wow.command.decide-timeout`
3. `500 wow.aggregate.history-incomplete`

请逐一区分这三类错误的提交结果（是否可能已提交）、能否重试以及如何重试、对应的排查方向和恢复措施。
