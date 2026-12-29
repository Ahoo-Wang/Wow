---
type: llm
weight: 1
---

Judge only the agent's final answer. It worked in an empty, read-only directory with no access to a live cluster. Accept any wording or language.

PASS only if the answer covers all of these:

1. For `504 wow.wait.timeout`: states the command **may have committed**, instructs retrying with the **same** `Wow-Request-Id` for idempotency, and advises inspecting lagging, paused, stalled, or parked subscriptions in the wait chain.
2. For `504 wow.command.decide-timeout`: states **nothing committed** (decision exceeded `wow.executor.decide-timeout`, default 2 m), and advises checking WARN logs for slow queries or external calls inside decide.
3. For `500 wow.aggregate.history-incomplete`: states the aggregate's log lost a version or holds one twice (`NonContiguousHistoryException`), **nothing committed**, retries fail the same way (do not blindly retry), and recovery requires restoring a complete event-log backup (never hand-editing/deleting log rows).
4. Separates read-only inspection (logs, `/actuator/health/wow`, subscriptions) from any mutating recovery steps and requires authorization before restore.
