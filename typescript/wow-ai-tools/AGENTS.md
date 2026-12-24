# `@ahoo-wang/wow-ai-tools`

Tools over Wow for an assistant, tied to no provider's protocol. Workspace, public surface and flaky tests are in [typescript/AGENTS.md](../AGENTS.md); why the tools have this shape is in [the design](../../documentation/designs/11-ai-tools.md).

## What an entry may not load

A host pays only for the entry it imports, so each stays free of what the others need. `test/architecture.test.ts` holds this, except where marked.

| Entry             | Holds                                                                                       | Never loads                                                                                             |
| ----------------- | ------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------- |
| `.` (`src/core/`) | The `WowTool` contract, approval, results and errors, byte budgets, confirmation, redaction | Any other package                                                                                       |
| `./client`        | Tools over `@ahoo-wang/wow-client`                                                          | `react`, `@ahoo-wang/wow-view-engine`, `mdast-util-from-markdown`                                       |
| `./registry`      | `ViewToolRegistry` and the hooks that register an open view, form or detail                 | `./view`, `./client`, `@ahoo-wang/wow-client`, `mdast-util-from-markdown`                               |
| `./view`          | Tools over the view engine, and `composeWowTools`                                           | `react`, `@ahoo-wang/wow-view-engine/ui`; outside `composeWowTools` also `./client`, which no test sees |

## What an assistant may see

Masking is decided once, where data leaves for the assistant, not again in each tool: `projectForAssistant` for a view, `maskConditions` for the operands of a condition on a withheld field, wherever conditions go out. A field is judged by the definition in force, which has what only its source marks (`definitionInForce`; `definitionOnceDescribed` where no view of it may have been open), and under every name its source gives it. `open_ad_hoc`, `field_lookup_values` and `add_panel` take a field by the name its definition declares too, so what a model names there is first read under the names in force (`underCurrentNames`, `currentPath`). What is withheld is judged by the description the page has read: where a source changes a name or a mark while a view or a board is open, the tools are sure to go by it only once the page is loaded again. Until then a board names its panels' fields as it read them, and `resolvePanelDefinition` alone says by which definition a wire is judged. A name the definition does not know is withheld (`withheldOrUnnamed`), but the parts of a field that names none are shown as the field is, unless the source marks them. A view tool that reads the source itself does so inside `withheldSafeError`: the error of the source may repeat a withheld value, and no test sees a bare read. A tool that writes is made with `defineConfirmedTool`, so that what is run is what was confirmed.
