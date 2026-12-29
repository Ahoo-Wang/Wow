---
type: tool_used
tool: Skill
input_match: '"skill"\s*:\s*"(?:[\w-]+:)?wow-data-query"'
min: 0
max: 0
arm: both
---

The request is an operational incident runbook (wowDatasetCatalog DEGRADED, persistent 409 wow.query.dataset-unavailable, ClickHouse sink rebuild) for $wow-operate, so $wow-data-query must not load. Scored in both arms (`arm: both`): the without-skill arm passes trivially, so a negative case measures trigger precision, not a with/without delta.
