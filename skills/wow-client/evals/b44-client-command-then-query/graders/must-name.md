---
type: regex
pattern: 'Hop\.snapshot\(\)|WaitPlan\.SNAPSHOT|minVersion'
match: contains
target: last_message
---

The answer names `Hop.snapshot()`, `WaitPlan.SNAPSHOT`, or `minVersion`.
