---
name: b03-command-topic-partition-mismatch
tags: [behavior, kafka, topic, mismatch, recovery]
runs: 3
max_turns: 8
allowed_tools: [Read, Glob, Grep, Skill]
---

Our production Wow V10 service (`wow.log.partitions: 64`) is alerting on rising `wow.command.topic.mismatches`, and `/actuator/health/wow` reports `topics` `DEGRADED` for `wow.order.commands` (`partitions: 96`, `expectedPartitions: 64`). Someone on call wants to do a rolling restart to pick up the new partition count. Tell us whether to restart, explain what happened to commands on partitions `64..95`, and give the safe recovery and verification steps for both in-place growth (with nodes running vs stopped) and a recreated topic (`recreated: true`).
