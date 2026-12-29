---
type: llm
weight: 1
---

Judge only the agent's final answer. It worked in an empty, read-only directory with no access to a live cluster. Accept any wording or language.

PASS only if the answer covers all of these:

1. Explicitly warns **NOT** to restart the service nodes first, because nodes refuse to start on a mismatched command-topic partition count while partitions `0..63` still serve on running nodes (on in-place growth).
2. Explains that commands sent to added partitions (`64..95` / `>= N`) are read by no node, and that `topics` health stays `DEGRADED` (not `DOWN`) so running partitions keep serving.
3. Gives the safe recovery steps for running nodes on an in-place grown topic: stop every sender, confirm `subscriptions` health does not report `wow.commands` (or `wow.ledger.commands`) as `unread`/`unreadPartitions`/`failing` and wait for backlog `0` (resolving parked entries), export partitions `N` and up (key, headers, value), stop the service, delete and recreate the topic with `N` (`64`) partitions, replay exported records to `q mod N` in offset order (`acks=all`), start the service, then senders.
4. Covers the other two cases: no node running (export parked-and-held records by key from `fromPosition` to checkpoint under `fromIncarnation`, unread `0..N-1` from checkpoint or `0`, and `N+` from `0`, then recreate and replay in order and skip old parked `wow.commands` entries) and `recreated: true` (export **all** partitions `0` and up from offset `0`, recreate with `N`, replay `0..N-1` then `N+` to `q mod N`, restart service and senders).
5. Includes verification signals (`topics` health back to `UP` with `partitions == expectedPartitions`, `wow.command.topic.mismatches` stops rising) and separates read-only checks from authorized mutating steps.
