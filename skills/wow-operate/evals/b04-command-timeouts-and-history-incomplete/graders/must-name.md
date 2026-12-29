---
type: regex
pattern: 'Wow-Request-Id'
match: contains
target: last_message
---

The answer names `Wow-Request-Id` for safe idempotent retry on `504 wow.wait.timeout`.
