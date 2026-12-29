# `@ahoo-wang/wow-ai-tools`

[![npm version](https://img.shields.io/npm/v/@ahoo-wang/wow-ai-tools.svg)](https://www.npmjs.com/package/@ahoo-wang/wow-ai-tools)
[![License](https://img.shields.io/badge/license-Apache--2.0-blue.svg)](https://github.com/Ahoo-Wang/Wow/blob/main/LICENSE)
[![Docs](https://img.shields.io/badge/docs-wow.ahoo.me-4f46e5.svg)](https://wow.ahoo.me/typescript/ai-tools)

[简体中文](./README.zh-CN.md)

**Manifest- and runtime-grounded AI tools for [Wow](https://github.com/Ahoo-Wang/Wow) — no DOM scraping, no raw SQL, no unguarded mutations, no silent `int64`/`decimal` rounding, and no duplicate writes on timeout.**

`@ahoo-wang/wow-ai-tools` turns a Wow service's Manifest, live query capability descriptors and `@ahoo-wang/wow-view-engine` runtime into 16 protocol-neutral tools (`WowTool`) that plug into MCP servers, OpenAI, Anthropic or Vercel AI SDK. Write tools are **fail-closed** (disabled until explicitly allowlisted), run through two-phase approval (`runWowToolWithApproval` + `ConfirmationSnapshotStore`), and recover safely from unanswered writes via `outcome_unknown` request-ID deduplication.

## Entries

- **`@ahoo-wang/wow-ai-tools`** — zero-dependency tool contract (`WowTool`, `ToolCallContext`, `WowCatalogProvider`), approval runner (`runWowToolWithApproval`), error/result formatters, 24 KB complete-JSON byte-budget helpers, `ConfirmationSnapshotStore`, deterministic fingerprinting, and sensitive-value redaction.
- **`@ahoo-wang/wow-ai-tools/client`** — headless protocol tools (`createWowClientTools`, `createWowCatalogProvider`) over Manifests, query descriptors, snapshot/event/dataset queries, aggregations, allowlisted commands, and custom service routes. Runs in Node, MCP servers, CLI agents, and browsers with zero React or `wow-view-engine` dependency.
- **`@ahoo-wang/wow-ai-tools/registry`** — lightweight `createViewToolRegistry`, `ToolRegistryProvider`, `ToolSurfaceScope`, and surface/form/detail bridge hooks for wiring browser host shells without eagerly loading tool builders.
- **`@ahoo-wang/wow-ai-tools/view`** — headless view-engine tools (`createViewEngineTools`) and composed multi-tool factory (`composeWowTools`), designed to be lazy-loaded when an assistant opens.

## Install

Headless / Node.js / MCP servers (protocol tools only):

```bash
pnpm add @ahoo-wang/fetcher @ahoo-wang/fetcher-eventstream \
  @ahoo-wang/wow-client @ahoo-wang/wow-ai-tools
```

Browser applications with `@ahoo-wang/wow-view-engine`:

```bash
pnpm add @ahoo-wang/fetcher @ahoo-wang/fetcher-eventstream \
  @ahoo-wang/wow-client @ahoo-wang/wow-view-engine @ahoo-wang/wow-ai-tools react
```

## Quick Start

### Headless / MCP server (fail-closed commands + two-phase approval)

```ts
import { Fetcher } from '@ahoo-wang/fetcher';
import type {
  ToolConfirmationPrompt,
  ToolJsonObject,
} from '@ahoo-wang/wow-ai-tools';
import {
  createWowClientTools,
  runWowToolWithApproval,
} from '@ahoo-wang/wow-ai-tools/client';

const fetcher = new Fetcher({
  baseURL: 'https://ordering.example.com',
  timeout: 30_000,
});

// Create once per session/process so idempotent write tracking persists.
export const tools = createWowClientTools({
  services: { ordering: { fetcher } },
  defaultService: 'ordering',
  includeCatalogTool: true,
  profile: 'operator',
  commandPolicy: {
    enabled: true,
    allowedCommands: ['eshop-ordering.order.CancelOrder'],
    allowDestructive: false,
  },
});

export async function runTool(
  toolName: string,
  args: ToolJsonObject,
  conversationId: string,
  signal: AbortSignal,
  confirm: (prompt: ToolConfirmationPrompt | null) => Promise<boolean>,
) {
  const tool = tools.find(t => t.name === toolName);
  if (!tool) throw new Error(`Unknown tool: ${toolName}`);
  return runWowToolWithApproval(
    tool,
    args,
    { signal, conversationId },
    {
      mode: 'review',
      requestApproval: async ({ prompt }) =>
        (await confirm(prompt))
          ? 'confirmed'
          : { outcome: 'declined', reason: 'User declined' },
    },
  );
}
```

### Browser app with View Engine (lazy-loaded `/view`)

```tsx
import type { ReactNode } from 'react';
import {
  createViewToolRegistry,
  ToolRegistryProvider,
} from '@ahoo-wang/wow-ai-tools/registry';
import type { ViewEngine } from '@ahoo-wang/wow-view-engine';
import { ViewHost } from '@ahoo-wang/wow-view-engine/ui/workbench';

const registry = createViewToolRegistry();

export function App({
  engine,
  children,
}: {
  engine: ViewEngine;
  children: ReactNode;
}) {
  return (
    <ToolRegistryProvider registry={registry}>
      <ViewHost engine={engine}>{children}</ViewHost>
    </ToolRegistryProvider>
  );
}
```

When the assistant drawer opens, lazy-load `composeWowTools` (or `createViewEngineTools`):

```ts
import type { Fetcher } from '@ahoo-wang/fetcher';
import type { Manifest } from '@ahoo-wang/wow-client';
import type { ViewToolRegistry } from '@ahoo-wang/wow-ai-tools/registry';

export async function loadTools(
  registry: ViewToolRegistry,
  fetcher: Fetcher,
  trimmedManifest: Manifest,
) {
  const { composeWowTools } = await import('@ahoo-wang/wow-ai-tools/view');
  return composeWowTools({
    viewEngine: { registry, profile: 'operator' },
    wowClient: {
      services: {
        ordering: {
          fetcher,
          manifest: trimmedManifest,
          allowManifestFetch: false,
        },
      },
      defaultService: 'ordering',
      profile: 'operator',
    },
  });
}
```

## Writes and Their Tools' Lifetime

A write that was sent and got no answer is told to the model as `outcome_unknown`, with its request id. `wow_command_execute` and `wow_service_route` remember that id, so that the same call made again is the same request and a command is not applied twice. Three things follow for the host:

- **Keep one set of tools for as long as a conversation lasts**: make them once a page, a process or a session, not once a message. The ids are in the memory of the tools `createWowClientTools` or `composeWowTools` made; after a reload the same call is a new request, and the model is told to look at the state first.
- **Give `conversationId` in the call context** where one set of tools serves several conversations or users. Without it their writes are told apart by their input alone: of two that are alike, the later may go out under the id of one that was lost, and be told that nothing further was applied; the one that lost it then sends a new write when it asks again.
- **Show the warnings of an `ok: true`**: a write sent again that had been applied already says so there, and that the same call from then on is a new write.

## Documentation

- [AI Tools guide](https://wow.ahoo.me/typescript/ai-tools)
- [AI Agents & Assistants](https://wow.ahoo.me/data/agents)
- [View Engine guide](https://wow.ahoo.me/typescript/view-engine/)
- [wow-ai-tools symbol index](https://wow.ahoo.me/reference/typescript/wow-ai-tools/symbols)
- [Compatibility and versions](https://wow.ahoo.me/typescript/compatibility#experimental-declarations)

[简体中文](./README.zh-CN.md) · [License](https://github.com/Ahoo-Wang/Wow/blob/main/LICENSE)
