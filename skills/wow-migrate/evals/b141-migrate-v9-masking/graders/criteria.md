---
type: llm
weight: 1
---

Judge only the agent's final answer. It worked in an empty, read-only directory with no access to the user's project, the Wow sources or any running service, so ignore that it wrote no files, could not find the user's code, hedged, or asked follow-up questions: grade the plan, code and explanation it gave. Where a point below asks it to read, run, verify or change something, the point passes when the answer names that concrete step (what to read, run or change, and what it would show) and does not claim to have done it. It had no shell and no write tool: where a point asks for a written or generated file, an edit, a command run or its result, the code, the command and the expected result shown in the answer satisfy it. Accept any wording, language and equivalent code.

PASS only if the answer does all of these:

1. 不同意只删注解：说明没有了它们，这些字段会在查询结果里以原值返回
2. `phone` 改为 `@Sensitive(SensitivityLevel.DISPLAY, mask = Mask(keepPrefix = 3, keepSuffix = 4))`；`idCard` 改为 `@Sensitive(SensitivityLevel.DISPLAY)`，或给出理由后改为 `CONFIDENTIAL`；`Mask` 与 `Sensitive` 取自 `me.ahoo.wow.api.query.annotation`
3. 自定义的 `@EmailMask` 改为 `@Sensitive(SensitivityLevel.DISPLAY, mask = Mask(strategy = …))`，策略类改为 V10 的 `MaskStrategy`（签名待按目标源码确认也可以）
4. 说明 V10 默认拒绝按 `DISPLAY` 字段过滤，所以按 `phone` 过滤会失败；`wow.query.sensitivity.display-comparable: true` 可以放开，但调用方能借此逐步逼近原值，要由团队决定
