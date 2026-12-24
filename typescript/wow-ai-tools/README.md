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

## Writes and Their Tools' Lifetime

A write that was sent and got no answer is told to the model as `outcome_unknown`, with its request id. `wow_command_execute` and `wow_service_route` remember that id, so that the same call made again is the same request and a command is not applied twice. Three things follow for the host:

- **Keep one set of tools for as long as a conversation lasts**: make them once a page, a process or a session, not once a message. The ids are in the memory of the tools `createWowClientTools` or `composeWowTools` made; after a reload the same call is a new request, and the model is told to look at the state first.
- **Give `conversationId` in the call context** where one set of tools serves several conversations or users. Without it their writes are told apart by their input alone: of two that are alike, the later may go out under the id of one that was lost, and be told that nothing further was applied; the one that lost it then sends a new write when it asks again.
- **Show the warnings of an `ok: true`**: a write sent again that had been applied already says so there, and that the same call from then on is a new write.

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
