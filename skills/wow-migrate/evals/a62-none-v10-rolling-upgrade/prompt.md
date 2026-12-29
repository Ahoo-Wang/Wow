---
name: a62-none-v10-rolling-upgrade
description: "V10-to-V10 rolling upgrade and stateRevision snapshot rebuild belong to wow-operate, not wow-migrate"
tags: [activation, negative]
runs: 3
max_turns: 2
allowed_tools: [Read, Glob, Grep, Skill]
---

Our production service already runs Wow `10.0.0-rc.34` on PostgreSQL and Kafka (`me.ahoo.wow:wow-bom:10.0.0-rc.34`, no 9.x history or legacy stores). We are rolling it out to `10.0.0-rc.36` and bumped `stateRevision` on `OrderState` to rebuild snapshots. Give me the rolling-upgrade checklist, snapshot rebuild verification, and rollback checks.
