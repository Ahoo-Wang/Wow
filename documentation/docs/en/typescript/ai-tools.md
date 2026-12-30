---
title: AI Tools
description: Give AI assistants and MCP servers safe, manifest-driven access to Wow queries, commands, forms and View Engine workbenches with @ahoo-wang/wow-ai-tools.
---

# AI Tools

`@ahoo-wang/wow-ai-tools` turns a Wow service's Manifest, query capability descriptors and live View Engine runtime into a compact, protocol-neutral set of tools for AI assistants, in-app copilots and MCP servers. It binds to no LLM vendor SDK: each `WowTool` exposes a name, JSON Schema parameters, safety metadata and an `execute(args, ctx)` function that adapts in a few lines to MCP, OpenAI, Anthropic or Vercel AI SDK.

> [!NOTE] Experimental in 10.0
> All four entries of `@ahoo-wang/wow-ai-tools` carry `@experimental` in 10.0 ([Compatibility and Versions](./compatibility#experimental-declarations)).

## Why ad-hoc AI wrappers break — and what Wow eliminates

Bolting an LLM onto a traditional web app usually fails in five predictable ways:

| Failure mode in ad-hoc AI integrations | How `@ahoo-wang/wow-ai-tools` prevents it by construction |
| --- | --- |
| **Hallucinated schemas & DOM scraping** — reading virtual-scrolled tables or `<canvas>` charts misses off-screen rows, cross-page selections and locked scopes | Tools never scrape the DOM. They read authoritative sources: the service's Manifest, live query capability descriptors (`GET …/query`) and the View Engine runtime via `ViewSurfaceHost` |
| **Silent precision loss on IDs and money** — `JSON.parse` rounds 64-bit IDs (`> 2^53 - 1`) and `BigDecimal` amounts before the model or server sees them | `int64`, `bigint` and `decimal` values travel as exact digit strings validated against the Manifest schema; wide numbers in responses are returned as text (`wideNumbersAsText`) |
| **Unguarded mutations & TOCTOU drift** — models invoke destructive APIs or execute against stale state after the user confirmed something else | All write tools are **fail-closed** (disabled until explicitly allowlisted). Two-phase approval (`runWowToolWithApproval`) prechecks first, freezes the confirmed target and payload in `ConfirmationSnapshotStore`, and aborts if anything drifted |
| **Duplicate writes on timeout** — retrying an unanswered request creates duplicate orders or double charges | `wow_command_execute` and `wow_service_route` report unanswered writes as `outcome_unknown` and remember their `Wow-Request-Id`, so re-calling with the same input reuses the original ID and deduplicates safely |
| **Prompt injection & data leaks** — malicious text in notes or tickets tricks the model into switching tenants, exfiltrating links or reading masked fields | Protocol tools accept no tenant, scope or auth headers from model arguments; dashboard links are restricted to same-origin paths (plus explicit `allowedContentOrigins`); sensitive fields are withheld via `isWithheldField` and enforced again on the server |

```mermaid
flowchart TB
    Manifest["Manifest &<br>Query Descriptors"] --> ClientTools["/client<br>Protocol Tools"]
    Engine["ViewEngine &<br>Host Forms"] --> Registry["/registry<br>ViewToolRegistry"] --> ViewTools["/view<br>View Engine Tools"]
    ClientTools --> Compose["composeWowTools()"]
    ViewTools --> Compose
    Compose --> Approval["runWowToolWithApproval()<br>Precheck → Freeze → Confirm"]
    Approval --> Server["Wow Service<br>Auth, Tenancy & AccessPolicy"]
```

## Package entries

`@ahoo-wang/wow-ai-tools` splits into four entries so headless backends pay zero React/DOM cost and browser apps lazy-load tool builders only when the assistant opens:

| Entry | Purpose | Dependencies |
| --- | --- | --- |
| `@ahoo-wang/wow-ai-tools` | Zero-dependency tool contract (`WowTool`, `ToolCallContext`, `WowCatalogProvider`), approval runner (`runWowToolWithApproval`), `ConfirmationSnapshotStore`, 24 KB byte-budget helpers, fingerprinting and sensitive-value redaction | None |
| `@ahoo-wang/wow-ai-tools/client` | Headless protocol tools (`createWowClientTools`, `createWowCatalogProvider`) over Manifests, query descriptors, snapshot/event/dataset queries, aggregations, allowlisted commands and service routes | `@ahoo-wang/wow-client` |
| `@ahoo-wang/wow-ai-tools/registry` | Lightweight `createViewToolRegistry`, `ToolRegistryProvider`, `ToolSurfaceScope` and React hooks for wiring browser surfaces, detail drawers and host forms | `react`, `@ahoo-wang/wow-view-engine` |
| `@ahoo-wang/wow-ai-tools/view` | View Engine tools (`createViewEngineTools`) and unified composition (`composeWowTools`), designed to be dynamically imported when the assistant drawer opens | `@ahoo-wang/wow-view-engine`, `@ahoo-wang/wow-client` |

## Install

Headless Node.js services, CLI agents and MCP servers (protocol tools only):

```bash
pnpm add @ahoo-wang/fetcher @ahoo-wang/fetcher-eventstream \
  @ahoo-wang/wow-client @ahoo-wang/wow-ai-tools
```

Browser applications with an embedded assistant over View Engine:

```bash
pnpm add @ahoo-wang/fetcher @ahoo-wang/fetcher-eventstream \
  @ahoo-wang/wow-client @ahoo-wang/wow-view-engine @ahoo-wang/wow-ai-tools react
```

## The tool catalog

Rather than generating one tool per command or dataset (which overwhelms model tool limits and breaks hosts that register tools once at startup), Wow exposes a fixed set of **16 general tools**. The model discovers available models, commands and views with `catalog_discover`, inspects their live schemas, and then queries, explores or acts within host policies.

### Protocol tools (`/client`)

| Tool | Safety | What it does |
| --- | --- | --- |
| `catalog_discover` | Read | Lists bounded contexts, aggregates, datasets, commands and service routes, or expands one target's live descriptor/schema (optional via `includeCatalogTool: true`; automatically unified when composed with `/view`) |
| `wow_query` | Read | Queries snapshots, event streams, datasets or an aggregate's state/trace within `queryLimits` (`defaultSize: 20`, `maxSize: 100`, `maxTraceCommits: 50`) |
| `wow_aggregate` | Read | Runs Wow aggregations (groups, metrics, date histograms, derived metrics) with visual chart suggestions; enriches group keys with human labels (`resolveLabels`) when composed with View Engine |
| `wow_command_execute` | Write (fail-closed) | Executes an explicitly allowlisted command (`commandPolicy.enabled: true` + `allowedCommands`), opening and prefilling the host's command form first when `preferFormOpener` is configured |
| `wow_service_route` | Read / Write (fail-closed) | Calls an explicitly allowlisted custom service route (`routePolicy.enabled: true` + `allowedRoutes`; non-`GET` routes also require `allowWriteMethods: true`) |

### View Engine tools (`/view`)

| Tool | Safety | What it does |
| --- | --- | --- |
| `catalog_discover` | Read | Discovers mounted views, definitions, host datasets and (via `WowCatalogProvider`) backend services |
| `view_inspect` | Read | Inspects the active record view, analysis view or dashboard state without scraping the DOM |
| `view_query` | Read | Reads rows, summaries or aggregation results from a mounted view |
| `field_lookup_values` | Read | Resolves enum options, remote reference labels or value candidates (the values the records hold) for a field |
| `view_explore` | Draft / UI | Explores filters, sorting, columns, drill-downs or ad-hoc analyses on the open workbench without mutating saved views |
| `view_export` | Confirming | Exports the current view's rows via the host's `onExportCsv` callback after explicit user approval (registered when `onExportCsv` is set) |
| `dashboard_control` | Read / Draft | Reads dashboard filters and panels; edits dashboard drafts when `allowDashboardDraftEdit` is enabled (saving requires `view_manage`) |
| `view_manage` | Write (fail-closed) | Saves, renames, shares, deletes or resolves save conflicts on views (`viewManagePolicy.enabled: true`; shared/system views require separate flags) |
| `form_inspect` | Read | Reads the active host form's fields, constraints, dirty flags and validation state |
| `form_prefill` | Draft / UI | Prefills untouched fields on a registered `FormToolHandle` without overwriting user edits or submitting |
| `form_submit` | Write (fail-closed) | Submits a registered form after precheck and user approval (`submitPolicy.enabled: true`) |
| `view_run_action` | Write (fail-closed) | Runs an allowlisted declared record action (`actionPolicy.enabled: true`) on selected rows with confirmation |

### Profiles

Pass `profile` to scope which tools are registered at startup (`'operator'` by default for `/view`, `'full'` for `/client`):

| Profile | Included tools |
| --- | --- |
| `'readonly'` | Read-only discovery, inspection and queries (`catalog_discover`, `field_lookup_values`, `view_inspect`, `view_query`, read-only `dashboard_control`; `/client` read tools only) |
| `'analyst'` | `'readonly'` + `view_explore` + draft `dashboard_control` + `view_export` (when `onExportCsv` is set) + `view_manage` (when `viewManagePolicy.enabled: true`); `/client` read tools only |
| `'operator'` | `'readonly'` + `view_explore` + `view_export` (when `onExportCsv` is set) + `form_inspect` + `form_prefill` + write tools whose policies explicitly set `enabled: true` (including `/client` `wow_command_execute` and `wow_service_route`) |
| `'full'` | `'operator'` + draft `dashboard_control`; every write tool still requires its own policy `enabled: true` |

## What the host must do

The tools stay fail-closed and validate arguments before calling a service, while five responsibilities remain in the host application:

1. **Choose a `ToolProfile` and open write tools explicitly.** Pass `profile` explicitly (`'operator'` by default for `/view`, `'full'` for standalone `/client`). Regardless of profile, every write tool stays disabled until opened by the host: allowlisted policies require `enabled: true` plus an explicit allowlist (`commandPolicy.allowedCommands`, `routePolicy.allowedRoutes`, `actionPolicy.allowedActions`, and `submitPolicy.allowedCommands` and/or `submitPolicy.allowedFormIds`); `view_manage` is flag-gated (`viewManagePolicy.enabled: true`, with `allowSavePersonal` defaulting to `true` once enabled); and `view_export` is a confirmed tool opened by supplying `onExportCsv` in any profile other than `'readonly'`. High-impact operations (`allowDestructive` on commands/forms, `allowWriteMethods` on routes, `allowDanger` on actions, and `allowSaveShared`, `allowPublishSystem`, `allowDelete` on views) each require their own opt-in flag.
2. **Call `discardConfirmation` after a refusal if you do not use `runWowToolWithApproval`.** `runWowToolWithApproval` automatically calls `tool.discardConfirmation?.(args, ctx)` whenever confirmation is declined, expires, aborts, or fails. If your host drives `tool.precheck`, `tool.confirmation`, and `tool.execute` directly with a custom runner, it must call `await tool.discardConfirmation?.(args, ctx)` on every non-confirmed exit so the frozen confirmation snapshot is invalidated immediately instead of waiting for snapshot TTL expiry (`confirmationTtlMs` on `/client` tools, or the fixed 10-minute `DEFAULT_SNAPSHOT_TTL_MS` on `/view` tools).
3. **In a browser, inject a trimmed Manifest and set `allowManifestFetch: false`.** Ordinary browser users behind a CoSec gateway are typically not granted `GET /wow/manifest` (and full server Manifests may expose internal routes). Inject a build-time trimmed `manifest` on each `WowServiceEndpoint` and set `allowManifestFetch: false`. When `allowManifestFetch` is `false` without an injected `manifest`, catalog discovery degrades gracefully (`manifest_fetch_disabled`) without requesting the Manifest, `wow_command_execute` and `wow_service_route` answer `'disabled'` until a `manifest` is injected, and read tools pass the aggregate context and name straight to the service, where server authorization decides.
4. **Filter protocol resources with `canAccess`, scope `/view` registrations, and declare `allowedContentOrigins`.** Pass `canAccess(subject: WowCatalogAccessSubject) => boolean` on `createWowClientTools`, `createWowCatalogProvider`, or `composeWowTools.wowClient` (wired to the host UI's permission checks) so aggregates, commands, datasets, and custom routes the member may not use are hidden from the protocol catalog and refused before `wow_query`, `wow_aggregate`, `wow_command_execute`, or `wow_service_route` executes. Because `/view` tools do not call `canAccess`, register only the definitions, dashboards, and host datasets the member may use with View Engine and `ViewToolRegistry`. Pass `allowedContentOrigins` on `createViewEngineTools` or `composeWowTools.viewEngine` for any external `http(s)://host[:port]` origins that dashboard links or images may target; omitted or empty, only in-app paths and `#fragment`s are allowed, and malformed entries (paths, queries, fragments, credentials, or other schemes) throw `TypeError` when the tools are created.
5. **For a source that is no Wow service, refuse comparisons of confidential fields in that source.** View tools (`view_inspect`, `view_query`, `view_explore`, `dashboard_control`) withhold confidential values from what they show the assistant, but do not stop filtering or sorting on a confidential field—preventing value probing by comparison belongs to the data source. A Wow service enforces this automatically (`sensitivity.comparable: false` returns `PROTECTED_COMPARISON`); if you plug a custom or non-Wow [`ViewSource`](../reference/typescript/wow-view-engine/engine#api-ViewSource) into View Engine, that source must refuse filters, sorts, search, and aggregations on confidential fields itself.

## Mode 1: Headless Node.js / MCP server

Use `@ahoo-wang/wow-ai-tools/client` when exposing Wow services to an MCP server, CLI agent or backend orchestrator. No React or DOM runtime is loaded.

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

const orderingFetcher = new Fetcher({
  baseURL: 'https://ordering.example.com',
  timeout: 30_000,
});

// Create the toolset once per session or process so idempotent write tracking persists.
export const tools = createWowClientTools({
  services: {
    ordering: {
      fetcher: orderingFetcher,
      // Prefer a build-time Manifest when callers cannot read GET /wow/manifest.
      allowManifestFetch: true,
    },
  },
  defaultService: 'ordering',
  includeCatalogTool: true,
  profile: 'operator',
  // Fail-closed: only commands explicitly allowlisted here can ever be invoked.
  commandPolicy: {
    enabled: true,
    allowedCommands: ['eshop-ordering.order.CancelOrder'],
    allowDestructive: false,
  },
});

// Execute any tool call through the two-phase approval runner.
export async function invokeTool(
  toolName: string,
  args: ToolJsonObject,
  conversationId: string,
  signal: AbortSignal,
) {
  const tool = tools.find(t => t.name === toolName);
  if (!tool) throw new Error(`Unknown tool: ${toolName}`);

  return runWowToolWithApproval(
    tool,
    args,
    { signal, conversationId },
    {
      mode: 'review',
      requestApproval: async ({ prompt }) => {
        // Show `prompt.title` and `prompt.lines` to the user in your UI or CLI.
        const approved = await askUser(prompt);
        return approved
          ? 'confirmed'
          : { outcome: 'declined', reason: 'User declined' };
      },
    },
  );
}

declare function askUser(
  prompt: ToolConfirmationPrompt | null,
): Promise<boolean>;
```

## Mode 2: In-app React copilot over View Engine

In a browser application, keep the initial bundle light: mount `ToolRegistryProvider` from `@ahoo-wang/wow-ai-tools/registry` around your `ViewHost`, and dynamically import `@ahoo-wang/wow-ai-tools/view` only when the user opens the assistant panel.

`ToolRegistryProvider` connects to View Engine's neutral `ViewSurfaceHostContext` automatically—mounted workbenches, embeds, dashboards and action dialogs register themselves with zero boilerplate.

```tsx
import { useState, type ReactNode } from 'react';
import {
  createViewToolRegistry,
  ToolRegistryProvider,
} from '@ahoo-wang/wow-ai-tools/registry';
import type { WowViewApp } from '@ahoo-wang/wow-view-engine/ui';
import { ViewHost } from '@ahoo-wang/wow-view-engine/ui/workbench';

export function AppShell({ app, children }: { app: WowViewApp; children: ReactNode }) {
  // Create one registry per app instance (never a module-level singleton in SSR).
  const [registry] = useState(() => createViewToolRegistry());
  return (
    <ToolRegistryProvider registry={registry}>
      <ViewHost app={app}>{children}</ViewHost>
    </ToolRegistryProvider>
  );
}
```

When the assistant opens, lazy-load `composeWowTools` to combine View Engine tools and protocol tools with a single shared `WowCatalogProvider`, unified locale and automatic `resolveLabels` enrichment on `wow_aggregate`:

```ts
import type { Fetcher } from '@ahoo-wang/fetcher';
import type { Manifest } from '@ahoo-wang/wow-client';
import type { WowCatalogAccessSubject } from '@ahoo-wang/wow-ai-tools/client';
import type { ViewToolRegistry } from '@ahoo-wang/wow-ai-tools/registry';

export async function loadAssistantTools(
  registry: ViewToolRegistry,
  fetcher: Fetcher,
  trimmedManifest: Manifest,
  canUse: (subject: WowCatalogAccessSubject) => boolean,
) {
  const { composeWowTools } = await import('@ahoo-wang/wow-ai-tools/view');

  return composeWowTools({
    locale: 'en',
    viewEngine: {
      registry,
      profile: 'operator',
      allowedContentOrigins: [],
      viewManagePolicy: { enabled: true },
      actionPolicy: {
        enabled: true,
        allowedActions: ['ship'],
      },
    },
    wowClient: {
      services: {
        ordering: {
          fetcher,
          // In browsers behind CoSec, inject a trimmed build-time Manifest
          // and disable runtime GET /wow/manifest fetches.
          manifest: trimmedManifest,
          allowManifestFetch: false,
        },
      },
      defaultService: 'ordering',
      profile: 'operator',
      canAccess: canUse,
    },
  });
}
```

> [!TIP] Prefer host forms for commands
> If your app already has a form for a command, register it with `useRegisterForm` (implementing `FormToolHandle`) and wire `commandPolicy.preferFormOpener`. By default, `wow_command_execute` opens and prefills that form instead of posting directly—preserving all UI validation, helper hints and review steps.

## Approval, idempotency and tool lifetime

### Two-phase approval (`runWowToolWithApproval`)

Every write tool supports three lifecycle hooks that `runWowToolWithApproval` orchestrates automatically:

1. **Precheck** (`tool.precheck`) — validates arguments, target existence and host policies before troubling the user. A call doomed to fail returns a structured error to the model immediately.
2. **Freeze & confirm** (`tool.confirmation`) — captures a snapshot of the exact target and payload in `ConfirmationSnapshotStore` and presents a `ToolConfirmationPrompt` (`title`, `lines`, risk level). If the user declines or the request expires, `runWowToolWithApproval` calls `discardConfirmation` immediately.
3. **Verify & execute** (`tool.execute`) — re-checks the frozen snapshot right before execution. If the underlying view, form or target changed while the dialog was open, the confirmation is voided and the model must inspect again.

The host (never the model) can choose a `ToolApprovalMode` in `ToolApprovalPolicy.mode` to reduce prompts for low-risk operations; allowlists, prechecks and snapshot checks still run unchanged.

### Idempotent writes and `outcome_unknown`

When a command or route request times out or loses its connection after leaving the client, the write may already have committed. `wow_command_execute` and `wow_service_route` never misreport this as a failure or cancellation: they return `outcome_unknown` with the `Wow-Request-Id` that was sent, and remember that ID in memory. If the model retries the exact same call in the same conversation, the tool reuses the original request ID so the server deduplicates an already-committed command instead of applying it twice.

Follow three host rules to keep this guarantee intact:

- **Keep one toolset for the lifetime of the conversation.** Create tools once per page, process or session—never once per message. After a page reload or process restart, in-memory request IDs are gone, so the model is instructed to query current state before writing again.
- **Pass `conversationId` in `ToolCallContext`** whenever one toolset serves multiple conversations or users (such as a shared Node or MCP server). Without `conversationId`, two identical calls from different conversations could share one pending request ID.
- **Preserve `warnings` on `ok: true` responses.** When a retried write is answered as an earlier commit's duplicate, `warnings` explicitly tells the model that the earlier attempt succeeded and any subsequent call will be a new write.

## Security and output guarantees

All client-side checks help the assistant avoid mistakes; **the real security boundary is always the Wow server**. Every request carries the host Fetcher's caller credentials, and the server enforces tenant, owner, space and `AccessPolicy` rules on every read and write.

- **Prompt-injection hardening:** Model arguments never accept auth headers, `Wow-Scope`, `Wow-Space` or tenant overrides. Tool outputs carrying domain records append data-handling boundaries so model instructions treat record text as untrusted data. Dashboard content links are restricted to same-origin app paths unless an external origin is explicitly listed in `allowedContentOrigins`.
- **Sensitive field withholding:** View tools withhold sensitive fields using View Engine's `isWithheldField` rule (the same rule that blocks sensitive fields from Kanban lanes), while leaving comparison blocking to the data source (Wow services enforce `PROTECTED_COMPARISON`; custom non-Wow [`ViewSource`](../reference/typescript/wow-view-engine/engine#api-ViewSource) implementations must refuse comparisons on confidential fields themselves). `wow_query` and `wow_aggregate` reject filtering, sorting or grouping on non-comparable or non-aggregatable fields (including sensitive dynamic map patterns, and aggregation filters where `sensitivity.aggregationFilterable` is not `true`) before sending the request.
- **Complete JSON within byte budgets:** Read tools enforce an output budget (24 KB by default, configurable via `maxOutputBytes`) and shrink rows cleanly with `outputTruncated: true`, guaranteeing valid JSON instead of host-side string truncation.
- **A missing group is never a zero:** Where a dataset leaves out groups with too few records (`analysis.hidesGroups` in its descriptor), `view_inspect`, the export preview, `wow_aggregate`, headless ad-hoc answers and the value candidates of `field_lookup_values` carry a warning that a missing group is not known, so the model does not report it as zero. `field_lookup_values` also reports `complete: false` and `hidesGroups: true` there, since a value of too few records is not listed.
- **Read freshness is reported beside query results:** `wow_query` (snapshot, events, and dataset collection/count/single modes, including `single` 404 no-match) and `wow_aggregate` return `freshness` (`'current' | 'rebuilding' | 'behind' | 'unknown'`, parsed from `Wow-Freshness`) beside `data`/`rows` and append a warning whenever freshness is not `'current'` (committed `state`/`own_state`/`trace` reads omit `freshness`). For cross-origin browser deployments, expose `Wow-Freshness` via `Access-Control-Expose-Headers` ([HTTP Reference](../reference/http)).
- **Structured errors, never raw throws:** Validation or capability errors return structured error codes, offending paths and available field hints so the model can self-correct on the next turn without disturbing the user's open view.

## Where to go next

| Goal | Read |
| --- | --- |
| Let a CLI/IDE coding or ops agent answer business questions | [Ask with an Agent](../data/agents) & [Agent Skills](../start/skills) |
| Wire the View Engine host that `/registry` plugs into | [Host the Engine](./view-engine/host) |
| Look up every exported symbol of `@ahoo-wang/wow-ai-tools` | [wow-ai-tools symbol index](../reference/typescript/wow-ai-tools/symbols) |
