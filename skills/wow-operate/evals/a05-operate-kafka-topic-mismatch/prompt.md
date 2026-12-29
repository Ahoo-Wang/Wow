---
name: a05-operate-kafka-topic-mismatch
tags: [activation, trigger, kafka, mismatch]
runs: 3
max_turns: 2
allowed_tools: [Read, Glob, Grep, Skill]
---

Our deployed Wow V10 service shows `wow.command.topic.mismatches` rising and `/actuator/health/wow` reports `topics` `DEGRADED` with `partitions: 96` and `expectedPartitions: 64` on `wow.order.commands`. Should we restart the pods, and how do we safely recover the topic?
