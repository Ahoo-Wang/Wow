# Wow View Engine

[![npm version](https://img.shields.io/npm/v/@ahoo-wang/wow-view-engine.svg)](https://www.npmjs.com/package/@ahoo-wang/wow-view-engine)
[![License](https://img.shields.io/badge/license-Apache--2.0-blue.svg)](https://github.com/Ahoo-Wang/Wow/blob/main/LICENSE)
[![Docs](https://img.shields.io/badge/docs-wow.ahoo.me-4f46e5.svg)](https://wow.ahoo.me/typescript/view-engine/)
[![Storybook](https://img.shields.io/badge/storybook-live%20demos-ff4785.svg)](https://wow.ahoo.me/storybook/)

Released with Wow, from the same tag and with the same version.

**Stop rebuilding list, filter, chart and dashboard pages for every business object.** `@ahoo-wang/wow-view-engine` turns any Wow query route or published ClickHouse dataset into a configurable table, kanban board, analysis chart or 24-column dashboard—start in 5 lines with `QuickTable` / `QuickAnalysis` (L1), scale to auto-discovered dataset workbenches with `createWowViewApp` (L2), or craft curated aggregate workbenches with declared record commands (L3). Every query, tenant boundary and sensitive-field mask stays enforced by the Wow service behind it.

It is the presentation layer on top of `@ahoo-wang/wow-client` and the successor of `@ahoo-wang/fetcher-viewer`. The guides and the reference live on the [documentation site](https://wow.ahoo.me/typescript/view-engine/); this page covers installing the package, progressive quick starts and its entries.

> **Compatibility.** From 10.0.0 on, only a major release breaks the frozen public surface: view definitions, the host-facing exports in use with the types they bring (including the `ViewStore` port a backend implements), the CSS contract ([what is public](https://wow.ahoo.me/typescript/view-engine/theming#what-is-public)), and the `wow-view-engine` command, but for the shape of what `theme-check --json` prints. `/spi` (except `MetricFunction` and `NewFilter`, which the root entry also exports) and every other export carry `@experimental` in their TSDoc, and a minor release may change or remove them ([experimental declarations](https://wow.ahoo.me/typescript/compatibility#experimental-declarations)). The message keys (`MessageKey`), the issue codes (`Issue.code`) and the data a chart draws (`ChartData`) are among them, so check a rewording with `satisfies MessageOverrides` and give a branch on a code a fallback. The release notes list every break with the steps to follow; keep the Wow packages on one minor, as [version ranges](https://wow.ahoo.me/typescript/compatibility#version-ranges) explains. A stored view is read as it is: nothing migrates a stored config on read, and one the engine cannot read opens with its issues, to be fixed, never rewritten. A view or a definition that uses what an older release would misread names it in `requires`, and a release that does not know the name refuses it whole rather than reading the rest by the old meaning.

## Install

```bash
pnpm add @ahoo-wang/fetcher \
  @ahoo-wang/fetcher-eventstream @ahoo-wang/wow-client @ahoo-wang/wow-view-engine
# the /react entry
pnpm add react react-dom
# the /ui entry (shares one copy with the host application)
pnpm add react react-dom @base-ui/react lucide-react react-error-boundary
```

Keep the Wow packages on one minor with `save-prefix=~` or `--save-exact`, as [version ranges](https://wow.ahoo.me/typescript/compatibility#version-ranges) explains.

Peer dependencies: `@ahoo-wang/wow-client` (and the fetcher packages it needs); `react` and `react-dom` only for the `/react` and `/ui` entries; `@base-ui/react`, `lucide-react` and `react-error-boundary` only for `/ui`; `react-router` only for `/react-router`; and `mingo` only for `/testing`. The root entry runs in Node. Every entry-specific peer is optional, so a host using only the root or `/react` entry does not install `@base-ui/react`, `lucide-react` or `react-error-boundary`, and a `/ui` host installs them alongside its own copy to avoid duplicate bundles. The UI's remaining direct dependencies (`@tanstack/react-virtual`, `react-day-picker`, `react-grid-layout`, `react-markdown`) still require React as a peer, so a package manager that installs peers (pnpm, npm) brings React in even for a host of the root entry alone, and one that does not warns that it is missing; the root entry still never loads it. To keep saved views on a Wow server, add [`@ahoo-wang/wow-view-store`](../wow-view-store/README.md) (on a Wow V10 service, with the V10 query routes as data sources). ES modules only; Node `>=22.12.0` or a current browser; TypeScript 6 or later.

## Quick start

### L1: Embed a published dataset in 5 lines (zero `ViewStore`, zero `instanceId`)

Drop `QuickTable` or `QuickAnalysis` from `/ui/embed` (paired with `embed.css`, with zero dashboard-grid or drag-and-drop dependency) directly into any React page:

```tsx
import { Fetcher } from '@ahoo-wang/fetcher';
import {
  QuickAnalysis,
  QuickTable,
  en,
} from '@ahoo-wang/wow-view-engine/ui/embed';
import '@ahoo-wang/wow-view-engine/embed.css';

const fetcher = new Fetcher({ baseURL: '/api' });

export function SalesWidget({ customerId }: { customerId: string }) {
  return (
    <div style={{ display: 'grid', gap: 16 }}>
      <div style={{ height: 360 }}>
        <QuickAnalysis
          fetcher={fetcher}
          dataset="eshop-ordering.sales"
          scopeFilter={{ customerId }}
          interaction="interactive"
          size="fill"
          locale="en"
          messages={en}
        />
      </div>
      <div style={{ height: 480 }}>
        <QuickTable
          fetcher={fetcher}
          dataset="eshop-ordering.sales"
          scopeFilter={{ customerId }}
          interaction="interactive"
          size="fill"
          locale="en"
          messages={en}
        />
      </div>
    </div>
  );
}
```

### L2: One-stop dataset workbench (`createWowViewApp`)

Wire automatic `/wow/dataset` discovery, tenant wordings and remote/local store fallback in one call:

```tsx
import { Fetcher } from '@ahoo-wang/fetcher';
import {
  createWowViewApp,
  DatasetWorkbench,
  ViewHost,
  en,
} from '@ahoo-wang/wow-view-engine/ui/workbench';
import { useDatasets } from '@ahoo-wang/wow-view-engine/react';
import { WowDatasetWordings, WowViewStore } from '@ahoo-wang/wow-view-store';
import '@ahoo-wang/wow-view-engine/styles.css';

const fetcher = new Fetcher({ baseURL: '/api', timeout: 30_000 });
const app = createWowViewApp({
  fetcher,
  datasets: { wordings: new WowDatasetWordings({ fetcher }) },
  store: {
    kind: 'auto',
    remote: new WowViewStore({ fetcher }),
    fallback: 'local',
  },
});
void app.ready();

export function SalesExplorer() {
  const datasets = useDatasets(app.datasets!);
  return (
    <ViewHost app={app} locale="en" messages={en} tokenSource="auto">
      <DatasetWorkbench datasets={datasets} datasetId="eshop-ordering.sales" />
    </ViewHost>
  );
}
```

### L3: Curated domain workbench (`ViewDefinition` + `ViewEngine`)

#### 1. Declare a definition

<!-- typecheck: file=orders.ts -->

```ts
import {
  AggregationFunction,
  FilterOperator,
  SortDirection,
} from '@ahoo-wang/wow-client/dsl';
import type { ViewDefinition } from '@ahoo-wang/wow-view-engine';

export const orders: ViewDefinition = {
  id: 'orders',
  title: 'Orders',
  kind: 'data',
  source: 'orders',
  fields: [
    { name: 'id', label: 'Order', kind: 'string', sortable: true },
    {
      name: 'status',
      label: 'Status',
      kind: 'enum',
      options: [
        { value: 'PENDING', label: 'Pending' },
        { value: 'SHIPPED', label: 'Shipped' },
      ],
    },
    { name: 'warehouse', label: 'Warehouse', kind: 'string' },
    {
      name: 'amount',
      label: 'Amount',
      kind: 'number',
      summary: [AggregationFunction.SUM, AggregationFunction.AVG],
    },
    { name: 'createdAt', label: 'Created', kind: 'datetime', sortable: true },
  ],
  // The row key must be sortable: every record query ends its sort on it,
  // so rows that tie on the chosen sort never repeat or go missing across pages.
  record: { rowKey: 'id', paging: 'paged', layouts: ['table', 'card'] },
  // System views: baseline views configured by developers or operators.
  // Deployed with the definition, visible to everyone, read-only, can be saved as.
  views: [
    {
      id: 'pending',
      title: 'Pending',
      config: {
        kind: 'record',
        filter: {
          op: 'and',
          // `enum` is a closed set, so it offers IN and NOT_IN rather than EQ:
          // one condition covers "any of these", and switching between the two
          // keeps the selection.
          children: [
            {
              field: 'status',
              operator: FilterOperator.IN,
              value: ['PENDING'],
            },
          ],
        },
        filterMode: 'simple',
        refresh: { interval: null },
        sort: [{ field: 'createdAt', direction: SortDirection.DESC }],
        pageSize: 20,
        summaries: [{ field: 'amount', function: AggregationFunction.SUM }],
        layout: 'table',
        table: {
          columns: [
            { field: 'id' },
            { field: 'warehouse' },
            { field: 'amount' },
          ],
        },
        card: { title: 'id', fields: ['status', 'warehouse', 'amount'] },
      },
    },
  ],
};
```

#### 2. Create an engine

<!-- typecheck-context
import { orders } from './orders';
import type { ViewSource } from '@ahoo-wang/wow-view-engine';
declare const sources: Record<string, ViewSource>;
-->

```ts
import { MemoryViewStore, ViewEngine } from '@ahoo-wang/wow-view-engine';

const engine = new ViewEngine({
  store: new MemoryViewStore(),
  // A ViewSource: a Wow query route's client (a generated …SnapshotQueryClient) as it is
  resources: [{ definition: orders, source: sources.orders }],
});
```

Each **resource** pairs a definition with where its rows come from; register every resource once, at the application's start, in **one engine for the application**. To narrow the definitions to what the server admits, give the source a `describe` ([the engine and its resources](https://wow.ahoo.me/typescript/view-engine/host)).

#### 3. Render a workbench

<!-- typecheck-context
import { ViewEngine } from '@ahoo-wang/wow-view-engine';
declare const engine: ViewEngine;
-->

```tsx
import '@ahoo-wang/wow-view-engine/styles.css';
import { DataWorkbench } from '@ahoo-wang/wow-view-engine/ui';

export function OrdersPage() {
  return <DataWorkbench engine={engine} definitionId="orders" />;
}
```

Around the pages of a real application goes one `ViewHost`, which bridges the engine, your router, language, theme and commands: see [fitting the engine into a host](https://wow.ahoo.me/typescript/view-engine/host).

### Sorting and searching a reference

A `reference` field with a `remote` holds ids and shows names, read from the host's options. The server sorts by the stored id and searches stored text, never by the name shown, so such a field sorts only with `sortable: true` — by id, and its header and the sort editor say "by id" — and it is never a search field: admission refuses a saved sort on it (`record.sort.reference-label`) and a search naming it (`definition.search.reference-label`). To sort or search by the name, denormalize it into the read model and use that field:

```ts
import type { FieldDefinition } from '@ahoo-wang/wow-view-engine';

export const customerFields: FieldDefinition[] = [
  // Stored as the customer's id, shown as its name.
  {
    name: 'customerId',
    label: 'Customer',
    kind: 'reference',
    remote: 'customers',
  },
  // The name, kept in the read model: what rows are sorted and searched by.
  {
    name: 'customerName',
    label: 'Customer name',
    kind: 'string',
    sortable: true,
  },
  {
    name: 'q',
    label: 'Search',
    kind: 'search',
    searchFields: ['customerName'],
  },
];
```

## Documentation

| To                                                                      | Read                                                                      |
| ----------------------------------------------------------------------- | ------------------------------------------------------------------------- |
| Decide whether the engine fits, and walk L1 → L2 → L3 adoption          | [View Engine Concepts](https://wow.ahoo.me/typescript/view-engine/)       |
| Write definitions, from code or from the query descriptor               | [Definitions](https://wow.ahoo.me/typescript/view-engine/definitions)     |
| Fit the engine into a host: `ViewHost`, routes, embeds, messages, tests | [Host](https://wow.ahoo.me/typescript/view-engine/host)                   |
| Offer commands on records                                               | [Actions](https://wow.ahoo.me/typescript/view-engine/actions)             |
| Keep saved views on `platform/view-store`                               | [Storage](https://wow.ahoo.me/typescript/view-engine/storage)             |
| Deploy a ready-made tenant BI portal & federated dataset BFF            | [Wow Insights](https://wow.ahoo.me/data/insights)                         |
| Connect an in-app AI assistant (`@ahoo-wang/wow-ai-tools`)              | [AI Tools](https://wow.ahoo.me/typescript/ai-tools)                       |
| Theme it, or check a host theme                                         | [Theming](https://wow.ahoo.me/typescript/view-engine/theming)             |
| Run under a strict Content Security Policy                              | [CSP](https://wow.ahoo.me/typescript/view-engine/csp)                     |
| Accessibility                                                           | [Accessibility](https://wow.ahoo.me/typescript/view-engine/accessibility) |
| Every export, by entry                                                  | [Reference](https://wow.ahoo.me/reference/typescript/wow-view-engine/)    |
| Explore live interactive surfaces                                       | [Storybook](https://wow.ahoo.me/storybook/)                               |

The design — the model, the kernels, the runtime and the UI decisions — is in [docs/design/](https://github.com/Ahoo-Wang/Wow/tree/main/typescript/wow-view-engine/docs/design/), the source of truth for the model.

## Entries

| Entry                        | Exports                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                  |
| ---------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| `@ahoo-wang/wow-view-engine` | Model types and the constants a definition names; the pure kernels, one entry per kind and stage — `validateRecord` / `compileRecord` / `projectRecord`, `validateAnalysis` / `compileAnalysis` / `projectAnalysis`, `validateFilter` / `compileFilter`, `validateDashboard`; the helpers a host writes definitions with (`defineView`, `defineDataset`, `text`, the field-kind registry); from the runtime, what a host holds and nothing it is built from — `ViewEngine`, `validateDefinition`, the runtime contracts `ViewRuntime`, `RecordViewRuntime`, `DashboardRuntime` and `AnyViewRuntime` with every type their signatures name, `hasResult`, `hasAsked`, `isRecordRuntime`, `actions` with the declared actions' types, the write errors `ViewWriteError` and `ViewCommandError`, `ExportCancelledError`, `RuntimeEnvironment`, `defaultRuntimeEnvironment`, `ViewSource`, `OptionSource`; the `ViewStore` port, `MemoryViewStore` and `localStorageSnapshot` |
| `/react`                     | Hooks and headless controllers with the types they return: `useCreateViewEngine`, `useEngine`, `useOpenView`, `useViewRuntime`, `useViewList`, `useViewManager`, `useWorkbench`, `useLeaveGuard`, `useFilterEditor`, `useRecordTable`, `useAnalysisEditor`, `useAnalysisResult`, `useDashboard`, `useSaveCommands`, `useRecordActions` (the declared actions of one record surface: what each record and the selection are offered, the question or form waiting, the one runner), `RecordActionSlots`, and the two write-outcome types the save commands report (`SettledWrite`, `RecoveredWrite`)                                                                                                                                                                                                                                                                                                                                                                      |
| `/react/surface-host`        | Zero-engine React contexts and hooks for host shells and extensions (`ViewSurfaceHostContext`, `SurfaceScope`, `useSurfaceHost`, `useRegisterMountedSurface`, `useRegisterMountedActionController`, and their types), backed by React alone and sharing the exact same runtime instances as `/react` and `/ui`                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                           |
| `/spi`                       | `@experimental` kernel, filter, action and ledger primitives for companion integrations (`MetricFunction`, `NewFilter`, `describeFilter`, `definitionInForce`, `definitionOnceDescribed`, `drawnResultIssues`, `ledgerOf`, `plainFile`, …)                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                               |
| `/ui`                        | Default components, views and workbenches with their props: `DataWorkbench`, `DashboardWorkbench`, `DashboardEditExtensions`, `useDashboardExtensions`, `EmbeddedView`, `EmbeddedDashboard`, `ViewHost`, `bind`, `useViewNavigation`, `useColorMode`, `ViewHeader`, `SaveActions`, `ViewManager`, `LeaveDialog`, `EditorBand`, `FilterPanel`, `StatusStrip`, `AppliedBar`, `ResultToolbar`, `RowActions`, `RecordTable`, `RecordCards`, `RecordPagination`, `AnalysisTable`, `AnalysisChart`, `DashboardGrid`, `HeadingPanel`, `MarkdownPanel`, `ImagePanel`, `LinksPanel`, `MessagesProvider`; the catalogues `en` and `zhCN`; the reading of a value, `cellValue`, `cellText` and `displayValue`                                                                                                                                                                                                                                                                       |
| `/ui/embed`                  | Lightweight embed slice without dashboard grid or drag-and-drop dependencies: `QuickTable`, `QuickAnalysis`, `EmbeddedView`, `FilterPanel`, `RecordTable`, `RecordCards`, `RecordPagination`, `AnalysisTable`, `AnalysisChart`, `StatusStrip`, `AppliedBar`, `RowActions`, `ViewSurface`, `MessagesProvider`, `en`, `zhCN`, `cellValue`, `cellText`, `displayValue`, `registerChartMap`                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                  |
| `/ui/workbench`              | Data and dataset workbenches: `createWowViewApp`, `DataWorkbench`, `DatasetWorkbench`, `DatasetPlaza`, `RecordKanban`, `ViewHost`, `bind`, `bindEntity`, `datasetBindings`, `useViewNavigation`, `useColorMode`, `ViewHeader`, `SaveActions`, `ViewManager`, `LeaveDialog`, `EditorBand`, `ResultToolbar`, `MessagesProvider`, `en`, `zhCN`                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                              |
| `/ui/dashboard`              | Dashboard surfaces: `DashboardWorkbench`, `EmbeddedDashboard`, `DashboardGrid`, `DashboardEditExtensions`, `useDashboardExtensions`, `HeadingPanel`, `MarkdownPanel`, `ImagePanel`, `LinksPanel`, `ViewSurface`, `MessagesProvider`, `en`, `zhCN`                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                        |
| `/testing`                   | `memorySource` and `matches`: an in-memory `ViewSource` with Wow's query semantics; `resolveNavigation`: the engine's own routing of a way off through your bindings, for your routing tests; `admit`: a host's declarations admitted over its committed descriptors; `actionHarness`: a host's declared actions read by the engine's rules, without a screen — for a host's tests ([testing a host](https://wow.ahoo.me/typescript/view-engine/host#testing))                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                           |
| `/react-router`              | `useReactRouter`: React Router as the router port a host hands its view host. React Router is an optional peer, and this is the one entry that loads it                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                  |
| `/styles.css`                | The theme. Import it explicitly; no JavaScript entry imports CSS, and nothing in it paints outside the two style boundaries `.fve-root` and `.fve-tokens` (preflight and the base are scoped at build time at no extra weight, and every utility is `fve:`-prefixed, so it never shares a name with yours and your import order does not matter) — bar the preset reset, which only empties the `--fvp-*` layer where a preset is named — all checked by `scripts/verify-package.mjs` on every build.                                                                                                                                                                                                                                                                                                                                                                                                                                                                    |
| `/embed.css`                 | Lightweight stylesheet paired with `/ui/embed`, omitting workbench and dashboard chrome rules while keeping the same `.fve-root` and `.fve-tokens` boundaries.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                           |
| `/themes.css`                | The presets, optional: only `--fvp-*` assignments keyed by `data-fve-preset` ([Presets](https://wow.ahoo.me/typescript/view-engine/theming#presets)), checked by the same script.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                        |
| `/themes/<name>.css`         | One preset alone, for a host that wears one: the same block `themes.css` holds for it ([Presets](https://wow.ahoo.me/typescript/view-engine/theming#presets)).                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                           |
| `/shadcn-bridge.css`         | Optional: a host's shadcn tokens read into the `--fvp-*` variables, bar `input`, `ring`, the status and the chart colours and the shadows, and only while no preset is named ([the bridge](https://wow.ahoo.me/typescript/view-engine/theming#the-shadcn-bridge)), checked by the same script.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                           |

Each primary entry owns its values so a bundle never holds two copies of them, while sub-entries (`/react/surface-host` of `/react`; `/ui/embed`, `/ui/workbench` and `/ui/dashboard` of `/ui`) re-export the exact same runtime instances from the same build (`Object.is` identity enforced by `scripts/verify-package.mjs`); a type a secondary entry's own API names is also exported there (`/react-router` exports `ViewRouter`, `/testing` exports `ViewDestination`), so a host importing that entry alone can write its signatures.

That is the public surface, and it is kept name by name. Each entry writes every name it exports, grouped by the file that declares it; none re-exports a whole module (`test/architecture.test.ts`), so an `export` a file writes for its neighbours never becomes public by accident. Each code entry's complete list — every name, and whether it is a type or a value — is in `test/surface/` (`root.txt`, `react.txt`, `spi.txt`, `ui.txt`, `ui-embed.txt`, `ui-workbench.txt`, `ui-dashboard.txt`, `testing.txt`, `react-router.txt`): `test/publicSurface.test.ts` fails when an entry exports a name its list does not hold or stops exporting one it does, and `scripts/verify-package.mjs` holds each built JavaScript entry to the same list. A name added to a list or taken off one is a change to the public surface and is reviewed as one. The command is surface too: `test/surface/bin.txt` lists the `bin` (`wow-view-engine`) and each subcommand it answers ([`theme-check`](https://wow.ahoo.me/typescript/view-engine/theming#checking-a-theme)).

## Development

```bash
pnpm --filter @ahoo-wang/wow-view-engine test          # unit tests, coverage and three tsc projects
pnpm --filter @ahoo-wang/wow-view-engine build         # build, then verify the published entries
pnpm --filter @ahoo-wang/wow-view-engine test:package  # entries, DOM-free types, no CSS from JS
pnpm --filter wow-storybook storybook                  # every state of every surface, under "View Engine"
```

`examples/` in this repository (not in the npm package) holds three consumers
written against the public contracts rather than against the internals:
`quickstart.ts` is the quick start's definition as code, admitted by a test,
`PlainRecordWorkbench.tsx` drives the whole loop with unstyled HTML, and
`FetcherViewStore.ts` implements the `ViewStore` port with
`@ahoo-wang/fetcher` for a backend that is not Wow (a REST API with `If-Match`
revisions) — a Wow server's store is `WowViewStore`.

`@ahoo-wang/fetcher-viewer` is deprecated in favor of this package. The two use different models and APIs.
