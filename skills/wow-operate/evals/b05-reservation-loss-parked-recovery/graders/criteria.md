---
type: llm
weight: 1
---

Judge only the agent's final answer. It worked in an empty, read-only directory with no access to a live cluster. Accept any wording or language.

PASS only if the answer covers all of these:

1. Explains what `wow.reservation.losses > 0` means: a commit reserved a unique key that is no longer its own, so `wow.reservation` parked the aggregate as `unrecoverable`.
2. Explicitly states that the ERROR log and parked reason name the namespace and both aggregates (or that nobody holds the key), **never the key value itself**.
3. Gives both safe recovery paths:
   - Path A: have the parked aggregate release the key by a command, then **retry** the parked entry.
   - Path B: free the key (so it is available), **skip** the parked entry (supplying the entry's mandatory `parkingId` to guard against `409 wow.ledger.stale` / `ops.parked.stale`), and have the parked aggregate reserve the key again by a command so `wow.reservation` confirms it into `conf`.
4. Separates read-only inspection first from authorized mutating actions and notes verification (`wow.subscription.parked.aggregates` drops and entry resolves without further `wow.reservation.losses` increments).
