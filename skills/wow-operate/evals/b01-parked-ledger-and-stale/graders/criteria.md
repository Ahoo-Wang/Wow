---
type: llm
weight: 1
---

Judge only the agent's final answer. It worked in an empty, read-only directory with no access to a live cluster, so accept concrete commands, routes, checks and safety rules. Accept any wording or language.

PASS only if the answer covers all of these:

1. Separates read-only inspection first (such as `POST /wow/ops/parked/list`, `POST /wow/ops/parked/entry`, `GET /wow/ops/subscriptions`, or `/actuator/health/wow`) and requires explicit authorization before mutating actions.
2. Explains fixing the root cause (handler bug or downstream outage) before retrying, and retrying (`POST /wow/ops/parked/retry` or Ops Console Retry) before considering skip.
3. States that skip (`POST /wow/ops/parked/skip`) is only appropriate when the side effect is unnecessary or already compensated (or the entry is `skip-only`), and that the entry's `parkingId` must be supplied to guard against discarding a newer parking (`409 wow.ledger.stale` / `ops.parked.stale`).
4. Notes post-action verification (status `resolved` / `200` vs `202 requested`, `wow.subscription.parked.aggregates` dropping).
