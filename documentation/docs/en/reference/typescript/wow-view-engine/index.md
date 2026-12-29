---
title: 'wow-view-engine reference'
description: 'Entries, concepts, persistence port, and extension points of the @ahoo-wang/wow-view-engine package.'
---

# wow-view-engine reference

::: info On npm since Wow 9.2.0
`@ahoo-wang/wow-view-engine` is on npm since Wow 9.2.0, released from the same tag and with the same version as Wow. From 10.0.0 on, only a major release breaks the frozen public surface: view definitions, the host-facing exports in use with the types they bring (including the `ViewStore` port), the CSS contract, and the `wow-view-engine` command, but for the shape of what `theme-check --json` prints. `/spi` (except `MetricFunction` and `NewFilter`, which the root entry also exports) and every other export, with the message keys, the issue codes and the data a chart draws, carry `@experimental`: a minor may change or remove them, and the release notes list each change ([compatibility](../../../typescript/compatibility.md#experimental-declarations)). The [design documents](https://github.com/Ahoo-Wang/Wow/tree/main/typescript/wow-view-engine/docs/design) are the source of truth for the model. The symbols a host uses most are described by hand in the [topic pages](#topics) below; every name each entry exports is in the generated [symbol index](./symbols).
:::

For what the engine does, read the [View Engine guide](../../../typescript/view-engine/index.md); for a runnable five-step walkthrough that wires one business object from zero, see the [Storybook integration walk-through](/storybook/?path=/docs/view-engine-接入导览--docs).

## Entries

| Entry | Exports |
|---|---|
| `@ahoo-wang/wow-view-engine` | Model types, pure kernels (`validate*`, `compile*`, `project*`), runtime, the `ViewStore` port, `MemoryViewStore`, `localStorageSnapshot` |
| `/react` | `useCreateViewEngine`, `useEngine`, `useOpenView`, `useViewRuntime`, `useViewList`, `useViewManager`, `useWorkbench`, `useLeaveGuard`, `useFilterEditor`, `useRecordTable`, `useAnalysisEditor`, `useAnalysisResult`, `useDashboard`, `useSaveCommands`, `useRecordActions`, `RecordActionSlots` |
| `/react/surface-host` | `ViewSurfaceHostContext`, `SurfaceScope`, `useSurfaceHost`, `useRegisterMountedSurface`, `useRegisterMountedActionController` and types; zero-engine React entry shared with `/react` and `/ui` |
| `/spi` | `@experimental` kernel, filter, action and ledger primitives for companion integrations such as `@ahoo-wang/wow-ai-tools` ([`/spi` symbols](./symbols-spi)) |
| `/ui` | Full UI barrel: workbenches (`DataWorkbench`, `DashboardWorkbench`, `DatasetWorkbench`), embeds (`EmbeddedView`, `EmbeddedDashboard`, `QuickTable`, `QuickAnalysis`), host wiring (`ViewHost`, `createWowViewApp`, `bind`, `useViewNavigation`, `useColorMode`), view management (`ViewHeader`, `SaveActions`, `ViewManager`, `LeaveDialog`), editing and results (`FilterPanel`, `RecordTable`, `RecordCards`, `RecordKanban`, `RecordPagination`, `AnalysisTable`, `AnalysisChart`, `DashboardGrid`), content panels, and `MessagesProvider` |
| `/ui/embed` | Lightweight embed slice (`QuickTable`, `QuickAnalysis`, `EmbeddedView`, tables, cards, charts, `FilterPanel`, `MessagesProvider`) without dashboard grid or drag-and-drop dependencies |
| `/ui/workbench` | Data and dataset workbenches (`createWowViewApp`, `DataWorkbench`, `DatasetWorkbench`, `DatasetPlaza`, `RecordKanban`, `ViewHost`, `bind`, `useViewNavigation`, `useColorMode`) |
| `/ui/dashboard` | Dashboard surfaces (`DashboardWorkbench`, `EmbeddedDashboard`, `DashboardGrid`, `useDashboardExtensions`, content panels) |
| `/testing` | For a host's tests: `memorySource` and `matches` (an in-memory `ViewSource` with Wow's query semantics), `resolveNavigation`, `admit`, `actionHarness` |
| `/react-router` | `useReactRouter`: React Router as the router port a host hands its `ViewHost` |
| `/styles.css` | The full theme for workbenches and dashboards. Import it explicitly; no JavaScript entry imports CSS |
| `/embed.css` | Lightweight stylesheet paired with `/ui/embed` (omits workbench and dashboard chrome rules) |
| `/themes.css` | Optional presets, selected by `data-fve-preset` |
| `/themes/<name>.css` | One optional preset alone |
| `/shadcn-bridge.css` | Optional: a host's shadcn tokens read into the view's variables, except `input`, `ring`, the status and the chart colours |

The root entry has no React or DOM dependency. `react` and `react-dom` are optional peer dependencies needed only by `/react` and `/ui`; `@base-ui/react`, `lucide-react` and `react-error-boundary` are optional peers needed only by `/ui` (so headless and `/react`-only hosts do not install them, and `/ui` hosts share one copy with their own app); `react-router` is optional and needed only by `/react-router`; and `mingo` is optional and needed only by `/testing`. The UI's remaining direct dependencies (`@tanstack/react-virtual`, `react-day-picker`, `react-grid-layout`, `react-markdown`) still require React as a peer, so a package manager that installs peers brings React in even for a host of the root entry alone, and one that does not warns that it is missing; the root entry never loads it. The package's command, `wow-view-engine theme-check`, checks a host's theme against the registry ([checking a theme](../../../typescript/view-engine/theming.md#checking-a-theme)).

## Concepts

What each type does and where it lives — code, data, the store or memory — together with system, shared and personal views, revisions and conflicts: [View Engine Core Concepts](../../../typescript/view-engine/index.md).

Built-in field kinds: `string`, `number`, `boolean`, `date`, `datetime`, `enum`, `reference`, `array`, `elementMatch`, `search`, and the kinds backed by Wow's metadata filters: `documentId`, `aggregateId`, `tenantId`, `ownerId`, `spaceId`, and `deletion`.

## Persistence {#persistence}

`ViewStore` is the only port a backend must satisfy:

```ts
interface ViewStore {
  list(definitionId: string, options?: ViewListOptions): Promise<ViewListPage>;
  get(id: string, options?: ReadOptions): Promise<ViewInstance>;
  create(input: Omit<ViewInstance, 'id' | 'revision'>, options: WriteOptions): Promise<ViewInstance>;
  save(id: string, config: ViewConfig, revision: string, options: WriteOptions): Promise<ViewInstance>;
  rename(id: string, title: string, revision: string, options: WriteOptions): Promise<ViewInstance>;
  delete(id: string, revision: string, options: WriteOptions): Promise<void>;
  // Optional: without it the view manager offers no "Make shared" / "Make personal".
  changeAudience?(id: string, audience: ViewAudience, revision: string, options: WriteOptions): Promise<ViewInstance>;
  getPreferences(definitionId: string, options?: ReadOptions): Promise<ViewPreferences>;
  setPreferences(definitionId: string, preferences: ViewPreferences, options: WriteOptions): Promise<ViewPreferences>;
  permissions?(definitionId: string): ViewPermissions;
  // Set by a store kept in this browser alone: the engine then shares none of its views.
  readonly local?: boolean;
}
```

| Rule | Behavior |
|---|---|
| Optimistic revision | Writes carry the expected `revision`; a mismatch throws `ViewStoreError` with code `CONFLICT`, and the UI offers reload, overwrite, or save as |
| Idempotent `requestId` | Each logical write gets one `requestId` in `WriteOptions`; a retry after a timeout reuses it and the server deduplicates |
| Permissions | `permissions` only drives button availability. Authorization, visibility filtering, and deduplication are server responsibilities |
| Changing the audience | `changeAudience` moves a saved view between personal and shared in place, keeping its id, under the same two rules. A request for the audience the view already has answers it unchanged; a view a shared dashboard shows cannot become personal (`INVALID`, the dashboards' titles in `boards`) |

What each method must do, the six `ViewStoreError` codes, and `ViewPermissions` with `editSystem` are on the [persistence port](./store) page.

`MemoryViewStore` is for tests, examples, and query-only use. On a Wow server, use [`WowViewStore`](../wow-view-store/) from `@ahoo-wang/wow-view-store`, over the view store server; only a backend that is not Wow implements the port itself.

## Layering

```mermaid
flowchart LR
    Model["model"] --> Filter["filter"]
    Filter --> Record["record"]
    Filter --> Analysis["analysis"]
    Filter --> Dashboard["dashboard"]
    Record --> Runtime["runtime"]
    Analysis --> Runtime
    Dashboard --> Runtime
    Runtime --> ReactEntry["react"]
    ReactEntry --> UIEntry["ui"]
    Store["store"] --> Model
```

Architecture tests enforce the dependency rules: `model` imports nothing; `filter` imports only `model`; `record`, `analysis`, and `dashboard` import only `model` and `filter`; `runtime` never imports `react` or `ui`; `store` imports only `model`; `react` never imports `ui`. Only the non-deprecated `FilterExpression` APIs of `wow-client` are used.

## Extension points

| Axis | Mechanism |
|---|---|
| Field type | Register a `FieldKind`: operators, validation, `compile` to `FilterExpression`, and an editor descriptor that names one of the built-in value inputs |
| Data source | Each entry of `resources` pairs a definition with its source, a `wow-client` query client |
| Persistence | `WowViewStore` on a Wow server; implement `ViewStore` for any other backend |
| Actions | Declare them with `actions()` and bind them (`bind(id, { actions })`): the engine places, confirms, runs and reports them; `slots` (`global`, `bulk`, `row` render functions) are the escape hatch. They are code and are never saved |
| Appearance | CSS variables, presets and the shadcn bridge (see [Theming the View Engine](../../../typescript/view-engine/theming.md)); replace components by composing the `/react` hooks |
| Wording | `en` and `zhCN` catalogues, merged through the `messages` prop or `MessagesProvider` |

## Topics {#topics}

| Topic | Covers |
|---|---|
| [Engine and Resources](./engine) | `ViewEngine`, its options and `resources`, `ViewSource`, `RuntimeEnvironment` |
| [Definitions and Field Kinds](./definitions) | `defineView` and its spec, `rowFields`, `text` keys, `FieldKind` and the registry |
| [Host Wiring](./host) | `ViewHost`, `bind`, the router port and `useReactRouter`, declared actions with `actions()`, `MessagesProvider` and wording |
| [Workbenches and Embeds](./components) | The props of `DataWorkbench`, `DashboardWorkbench`, `EmbeddedView`, `EmbeddedDashboard` |
| [React Hooks](./react) | The `/react` hooks |
| [Persistence Port](./store) | `ViewStore`, the `ViewStoreError` codes, `ViewPermissions`, `MemoryViewStore`, `localStorageSnapshot` |
| [Testing Helpers](./testing) | `/testing`'s `admit`, `actionHarness`, `memorySource`, `resolveNavigation`, and the port conformance suite |
| [Issue Codes](./issues) | Every code the engine can raise with its default wording, generated from the public surface list |
| [Symbol Index](./symbols) | Every name each entry exports, its kind and the first sentence of its TSDoc, generated from the built declarations |

## Source

[typescript/wow-view-engine](https://github.com/Ahoo-Wang/Wow/tree/main/typescript/wow-view-engine) · [README](https://github.com/Ahoo-Wang/Wow/blob/main/typescript/wow-view-engine/README.md) · [Design documents](https://github.com/Ahoo-Wang/Wow/tree/main/typescript/wow-view-engine/docs/design) · [Storybook](/storybook/?path=/docs/view-engine-首页--docs)
