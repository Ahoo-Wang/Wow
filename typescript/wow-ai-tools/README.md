# @ahoo-wang/wow-ai-tools

Protocol-neutral AI tools for [Wow](https://github.com/Ahoo-Wang/Wow):

- **`@ahoo-wang/wow-ai-tools`** — zero-dependency tool contract (`WowTool`, `ToolCallContext`, `WowCatalogProvider`), approval runner (`runWowToolWithApproval`), error/result formatters, byte-budget helpers, `ConfirmationSnapshotStore`, deterministic fingerprinting, and sensitive-value redaction.
- **`@ahoo-wang/wow-ai-tools/client`** — headless protocol tools (`createWowClientTools`, `createWowCatalogProvider`) over Manifests, query descriptors, snapshot/event/dataset queries, aggregations, allowlisted commands, and custom service routes. Runs in Node, MCP servers, CLI agents, and browsers with zero React or `wow-view-engine` dependency.
- **`@ahoo-wang/wow-ai-tools/registry`** — lightweight `createViewToolRegistry`, `ToolRegistryProvider`, `ToolSurfaceScope`, and surface/form/detail bridge hooks for wiring browser host shells without eagerly loading tool builders.
- **`@ahoo-wang/wow-ai-tools/view`** — headless view-engine tools (`createViewEngineTools`) and composed multi-tool factory (`composeWowTools`), designed to be lazy-loaded when an assistant opens.

## Installation

Headless / Node / MCP servers (protocol tools only):

```bash
pnpm add @ahoo-wang/wow-ai-tools @ahoo-wang/wow-client
```

Browser applications with `@ahoo-wang/wow-view-engine`:

```bash
pnpm add @ahoo-wang/wow-ai-tools @ahoo-wang/wow-client @ahoo-wang/wow-view-engine react
```

## Quick Start

```tsx
import {
  createViewToolRegistry,
  ToolRegistryProvider,
} from '@ahoo-wang/wow-ai-tools/registry';
import { ViewHost } from '@ahoo-wang/wow-view-engine/ui/workbench';

const registry = createViewToolRegistry();

export function App({ engine, children }) {
  return (
    <ToolRegistryProvider registry={registry}>
      <ViewHost engine={engine}>{children}</ViewHost>
    </ToolRegistryProvider>
  );
}
```

When the assistant drawer opens, lazy-load the tool builders:

```ts
const { createViewEngineTools } = await import('@ahoo-wang/wow-ai-tools/view');
const tools = createViewEngineTools({ registry, profile: 'operator' });
```
