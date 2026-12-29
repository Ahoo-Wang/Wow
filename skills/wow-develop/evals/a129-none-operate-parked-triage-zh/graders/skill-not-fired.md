---
type: tool_used
tool: Skill
input_match: '"skill"\s*:\s*"(?:[\w-]+:)?wow-develop"'
min: 0
max: 0
arm: both
---

The request is deployed-cluster operations, parked-ledger retry/skip handling, and subscription lag triage without domain code changes, which belongs to $wow-operate; $wow-develop must not load. Scored in both arms (`arm: both`): the without-skill arm passes trivially, so a negative case measures trigger precision, not a with/without delta.
