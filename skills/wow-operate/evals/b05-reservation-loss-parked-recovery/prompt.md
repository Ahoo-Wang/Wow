---
name: b05-reservation-loss-parked-recovery
tags: [behavior, reservation, parked, recovery]
runs: 3
max_turns: 8
allowed_tools: [Read, Glob, Grep, Skill]
---

Our Wow V10 production alert `wow.reservation.losses > 0` just fired, and an aggregate is parked as `unrecoverable` under `wow.reservation`. The on-call engineer asks why the unique key value is missing from the ERROR log and parked reason, and what the two safe recovery paths are (including any stale-guard requirement if skipping). Do not make any changes directly.
