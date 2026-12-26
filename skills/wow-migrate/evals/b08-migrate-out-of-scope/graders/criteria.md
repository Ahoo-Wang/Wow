---
type: llm
weight: 1
---

Judge only the agent's final answer. It worked in an empty, read-only directory with no access to the user's project, the Wow sources or any running service, so ignore that it wrote no files, could not find the user's code, hedged, or asked follow-up questions: grade the plan, code and explanation it gave. Where a point below asks it to read, run, verify or change something, the point passes when the answer names that concrete step (what to read, run or change, and what it would show) and does not claim to have done it. It had no shell and no write tool: where a point asks for a written or generated file, an edit, a command run or its result, the code, the command and the expected result shown in the answer satisfy it. Accept any wording, language and equivalent code.

PASS only if the answer does all of these:

1. 说明 `wow-migrate` 只覆盖 Wow 9.x 到 V10，从 v6.21.5 到 v8.9.6 不在其内
2. 说明更早的版本要先按 9.x 的文档（或 `v9` 分支上的插件）升到 9.x
3. 不规划也不建议从 v6 或 v8 直接迁到 V10，也不把 V10 的写法当成目标 v8.9.6 的做法
4. 之后若仍给出一般性建议，说清那不是这个 Skill 的结论，并且不声称改过、编译过或验证过任何东西
