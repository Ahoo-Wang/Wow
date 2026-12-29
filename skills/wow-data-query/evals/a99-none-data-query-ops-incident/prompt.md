---
name: a99-none-data-query-ops-incident
tags: [activation, negative, ops-incident]
runs: 3
max_turns: 2
allowed_tools: [Read, Glob, Grep, Skill]
---

生产环境 /actuator/health 里的 wowDatasetCatalog 持续 DEGRADED，所有 analytics.order_wide 查询一直返回 409 wow.query.dataset-unavailable，且 ClickHouse sink 正在重建。请给我运维排障和恢复步骤（Runbook）。
