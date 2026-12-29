---
type: regex
pattern: 'WaitPlan\.SNAPSHOT|Hop\.snapshot\(\)|Wow-Wait'
match: contains
target: last_message
---

The answer names `WaitPlan.SNAPSHOT`, `Hop.snapshot()`, or the `Wow-Wait` header.
