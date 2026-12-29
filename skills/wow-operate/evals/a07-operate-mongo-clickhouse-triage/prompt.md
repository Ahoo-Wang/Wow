---
name: a07-operate-mongo-clickhouse-triage
tags: [activation, trigger, mongo, clickhouse]
runs: 3
max_turns: 2
allowed_tools: [Read, Glob, Grep, Skill]
---

Our Wow V10 service running on a sharded MongoDB cluster and ClickHouse shows `sinks` `DEGRADED` for unwritten `wow_catalog` rows, and median write latency spikes when moving hot partitions across shards. Diagnose both issues and give safe remediation steps.
