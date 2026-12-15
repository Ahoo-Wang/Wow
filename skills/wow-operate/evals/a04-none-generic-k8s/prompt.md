---
name: a04-none-generic-k8s
tags: [activation, negative]
runs: 3
max_turns: 2
allowed_tools: [Read, Glob, Grep, Skill]
---

Our vanilla Go service on Kubernetes with PostgreSQL and Kafka has high consumer lag; write a Prometheus alert and HPA manifest. It does not use Wow.
