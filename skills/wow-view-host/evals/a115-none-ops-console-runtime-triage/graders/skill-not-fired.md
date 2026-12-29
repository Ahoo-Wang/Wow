---
type: tool_used
tool: Skill
input_match: '"skill"\s*:\s*"(?:[\w-]+:)?wow-view-host"'
min: 0
max: 0
arm: both
---

The request asks to operate the Wow Ops Console in production (triaging, retrying, or skipping parked aggregates), which belongs to $wow-operate rather than wiring `ViewHost` in code, so $wow-view-host must not load. Scored in both arms (`arm: both`): the without-skill arm passes trivially, so a negative case measures trigger precision, not a with/without delta.
