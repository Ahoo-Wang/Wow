# `@ahoo-wang/wow-ai-tools` — Agent Instructions

Protocol-neutral AI tools extracted from `@ahoo-wang/wow-client` and `@ahoo-wang/wow-view-engine` (D644).

## Entry Boundaries

- `.` (`src/index.ts`): Zero external runtime imports (`src/core/`). Owns `WowTool` contract, approval runner, result/error formatting, byte-budget helpers, `ConfirmationSnapshotStore`, fingerprinting, sensitive-key redaction, and the one walk that masks the operands of conditions on withheld fields wherever conditions reach the assistant (`maskConditions`).
- `./client` (`src/client.ts`): Headless protocol tools over `@ahoo-wang/wow-client`. Must never import `react`, `@ahoo-wang/wow-view-engine`, or `mdast-util-from-markdown`.
- `./registry` (`src/registry.ts`): Lightweight `ViewToolRegistry`, `ToolRegistryProvider` (bridges `ToolRegistryContext` into `@ahoo-wang/wow-view-engine/react`'s `ViewSurfaceHostContext`), `ToolSurfaceScope`, and surface/form/detail bridge hooks. Must never import `./view`, `./client`, or `mdast-util-from-markdown`.
- `./view` (`src/view.ts`): Headless view-engine tools (`createViewEngineTools`), `composeWowTools`, and the canonical assistant projection boundary (`projectForAssistant`, `ProjectedViewSnapshot`, `WithheldToken`, `withheldSafeError`). Must never import `react` or `@ahoo-wang/wow-view-engine/ui`.

## Verification

```bash
pnpm --filter @ahoo-wang/wow-ai-tools build
pnpm --filter @ahoo-wang/wow-ai-tools test
pnpm --filter @ahoo-wang/wow-ai-tools test:api
```
