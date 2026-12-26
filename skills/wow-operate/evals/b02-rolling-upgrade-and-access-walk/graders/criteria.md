---
type: llm
weight: 1
---

Judge only the agent's final answer. It worked in an empty, read-only directory with no access to a live cluster. Accept any wording or language.

PASS only if the answer covers all of these:

1. Explains that the access walk starts only after the last node of the previous access schema stops, warns about MongoDB write-latency impact (tuning `wow.access.walk-share` and scheduling off-peak), and names `wow.access.walk.pending` / `wow.access.walk.walked` to monitor progress.
2. Explains that the access walk stamps ClickHouse's `_state` as well, so the datasets follow it without a rebuild, and that a rebuild of the ClickHouse sink (drop the tables, raise the sink's generation) is for an incompatible table shape.
3. Explains that the raised `stateRevision` triggers an in-place background snapshot rebuild (`Wow-Freshness: rebuilding` until complete) and warns not to trigger a `snapshot.generation` renewal concurrently with an in-place revision rebuild.
4. Explicitly warns not to run `POST /wow/ops/query-indexes/drop-unplanned` until every node runs the new version and planned indexes are settled.
