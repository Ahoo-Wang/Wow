---
title: 'Engine and Resources'
description: 'ViewEngine, its options and resources, ViewSource and RuntimeEnvironment — @ahoo-wang/wow-view-engine'
---

# Engine and Resources

`ViewEngine` is the one object a host builds once, at application start, and shares across the application: it registers the definitions (`resources`), holds the `store` that keeps saved views, manages the open runtimes, and is the only entry point for the commands that open, create, save, rename and delete. There is one entry point because every write takes one path — so the default UI and a hand-built one behave the same, and every outcome that is not a success lands in the same three recovery actions (`retryWrite`, `abandonWrite`, `resolveConflict`).

Construct it; do not extend it: it is `@sealed`.

Guides: [Storybook integration walk-through](/storybook/?path=/docs/view-engine-接入导览--docs) (step 2 builds the engine and its resources); [Fitting the View Engine into a Host](../../../typescript/view-engine/host.md) (why one engine serves the whole application); [View Engine Core Concepts](../../../typescript/view-engine/index.md) (the views and runtimes the engine manages).

## Building an engine

Each resource pairs a definition with the source of its data; every page over one source shares its queries, preferences and descriptors. `MemoryViewStore` forgets on reload, which is enough for development and tests; on a Wow service use [`WowViewStore`](../wow-view-store/) instead.

<!-- typecheck-context
declare const ordersDefinition: import('@ahoo-wang/wow-view-engine').DataViewDefinition
declare const source: import('@ahoo-wang/wow-view-engine').ViewSource
-->

```ts
import { MemoryViewStore, ViewEngine } from '@ahoo-wang/wow-view-engine';
import { browserRuntimeEnvironment } from '@ahoo-wang/wow-view-engine/react';

export const engine = new ViewEngine({
  resources: [{ definition: ordersDefinition, source }],
  store: new MemoryViewStore(),
  // A failure is still shown where it happens; this copy is for your logs.
  environment: browserRuntimeEnvironment({
    onError: ({ kind, error }) => console.error(`[view-engine] ${kind}`, error),
  }),
});
```

## Options {#api-ViewEngineOptions}

| Option         | Role                                                                                                                                                                                                                                                                                                                                                                                                                   |
| -------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `resources`    | Every resource the host registers: each definition, with the source of its data. A board's definition has no source — it queries nothing of its own                                                                                                                                                                                                                                                                    |
| `store`        | The port that keeps saved views and preferences ([persistence port](./store))                                                                                                                                                                                                                                                                                                                                          |
| `optionSource` | Where the remote candidates of `reference` fields come from, by the same key                                                                                                                                                                                                                                                                                                                                           |
| `kinds`        | The field kind registry; the built-in kinds when left out ([definitions and field kinds](./definitions#api-FieldKind))                                                                                                                                                                                                                                                                                                 |
| `text`         | How the definitions' keys (`text(key)`) are said in the language the engine starts in, for a host with no Provider; under a `ViewHost` or `MessagesProvider` they are said in its language. Left out, a key reads as itself until a language is set                                                                                                                                                                    |
| `limits`       | The host's budgets over `DEFAULT_RUNTIME_LIMITS`; what is left out keeps its default. The source budgets (`maxPageSize`, `maxPageWindow`, `maxAnalysisRows`, `maxQueryFilterNodes`, `maxFilterValues`) come from a source's descriptor, and one given here only lowers it — leave them out unless the engine should ask for less than the server admits                                                                |
| `environment`  | The only interface between a runtime and its host: clock, time zone, timers, page visibility, failure reports ([`RuntimeEnvironment`](#api-RuntimeEnvironment))                                                                                                                                                                                                                                                        |
| `newRequestId` | Makes a write's request id, its idempotency key; overridden in tests to keep them readable. It must never answer an id twice, across page loads too: a store may take the second write for the first sent again, and one kept in the browser may give a deleted view's id to a new view                                                                                                                                |
| `onIssue`      | Findings with no caller to reject and nothing thrown behind them: a definition's admission, a list entry that was dropped, a change listener that threw. Failures — a query, a store call, an export, a render — go to `environment.onError` instead. Left out, a development build (`NODE_ENV` of `development`) writes them to the console, grouped by resource, each with how to fix it; any other build drops them |

**Give your fetcher a timeout.** `@ahoo-wang/fetcher` sets none by default, and the engine does not time a query out either: a server that takes the connection and never answers leaves a view opening for ever, and a few such queries hold every slot of the engine's queue (`maxConcurrentQueries`), so the other panels of a board never ask. Set one on the fetcher your sources and store use — `fetcher.timeout = 60_000`, or `new Fetcher({ timeout })` — and a query past it fails as any other does, with its retry. This needs `@ahoo-wang/fetcher` 6 or later: fetcher 5 ignores its timeout when a request carries a `signal`, and every query of the engine carries one. The only wait the engine bounds itself is the first read of a source's descriptor: past ten seconds the view opens on the definition as declared, as it does when the read fails, and the descriptor narrows it when it lands.

**Exported files neutralize formulas.** A CSV leaves the page and is opened in a spreadsheet, often by someone other than whoever exported it, so every export — a record view's rows and an analysis's **Export data…** — writes a cell whose text starts with `=`, `+`, `-`, `@`, a tab or a carriage return with a leading `'` (OWASP, CSV Injection), header labels included. A cell whose text is a formatted reading of a number (such as `-$12.00` or `-1,204.50`), and one whose text is a plain number such as `-12.5`, is left as it is; a label resolved from data or options for a numeric id or code is neutralized like any other text. Where the file never reaches a spreadsheet, turn it off with `limits: { exportNeutralizeFormulas: false }`, or with `{ neutralizeFormulas: false }` when you call `serializeCsv` yourself.

Why two channels, `onIssue` and `onError`: the first is the host's declarations being wrong, fixed in code; the second is a failure met at run time, which the screen has already said in place — this copy is for monitoring.

```ts
export interface ViewEngineOptions {
  environment?: RuntimeEnvironment;
  kinds?: FieldKindRegistry;
  limits?: Partial<RuntimeLimits>;
  newRequestId?(): string;
  onIssue?(issue: Issue): void;
  optionSource?(key: string): OptionSource;
  resources: readonly ViewResource[];
  store: ViewStore;
  text?(key: string): string | undefined;
}
```

### ViewResource {#api-ViewResource}

One thing a host registers: a definition, and where its data comes from. A data definition's `source` is where its rows come from; a board has none.

```ts
export interface ViewResource {
  definition: ViewDefinition;
  source?: ViewSource;
  wording?: DatasetWordingEditor;
}
```

## Data source {#api-ViewSource}

`ViewSource` is the reads of one Wow query route in wow-client's own shapes, so any `QueryModelClient` (a generated `…SnapshotQueryClient`, a dataset's `DatasetClient.dataset(…)`) is a source as it is, with no adapter; another backend, or a test, writes one by hand (a test uses [`/testing`'s `memorySource`](./testing#api-memorySource)).

- Each read takes `SourceOptions` (`{ readonly signal?: AbortSignal; readonly onFreshness?: (freshness: ReadFreshness) => void }`). `options.signal` is aborted when a newer read takes this one's place or the view that asked is disposed; a source written by hand hands it on to its request. `options.onFreshness` reports how current the answered data is (`current`, `rebuilding`, `behind`, or `unknown`); a Wow query client invokes it from the `Wow-Freshness` response header, `/testing`'s `memorySource` reports `current`, and a source that resolves without calling it is treated as `unknown`. Across the queries of one view (page, summaries, totals, split rest, kanban lanes and counts), the engine merges the reported values by precedence (`behind > rebuilding > unknown > current`) and emits a single `runtime.freshness.*` warning issue when the result is anything but `current`.
- Rows are `object`: a client's record type is an interface, and the engine reads every value through a field's path and kind rather than trusting a row type.
- `describe` is optional: the source's capability descriptor. The engine reads it once per source before the first view over it runs, narrows each definition to what it admits and takes its limits, and checks it again on its own schedule; asked with the version already held, an unchanged one answers `notModified`. A wow-client query client's own `describe` is it. Left out, a view runs on the definition and the default limits alone.
- `readsNumberExactly` is optional: whether the source reads a field's numbers exactly; a wow-client query client answers it, and a wrapper hands it on as it does `describe`.

```ts
export interface ViewSource {
  aggregate(
    query: AggregationQuery,
    options?: SourceOptions,
  ): Promise<AggregationResult<object>>;
  cursor(
    query: CursorQuery,
    options?: SourceOptions,
  ): Promise<CursorPage<object>>;
  describe?(
    version?: string,
    options?: SourceOptions,
  ): Promise<DescriptorResult>;
  paged(query: PagedQuery, options?: SourceOptions): Promise<PagedList<object>>;
  readsNumberExactly?(path: string): boolean;
}
```

A source over a Wow service is Storybook's integration walk-through's [`wowSource.ts`](https://github.com/Ahoo-Wang/Wow/blob/main/typescript/storybook/stories/view-engine/integration/wowSource.ts): the `SnapshotQueryClient` itself, as it is.

## Runtime environment {#api-RuntimeEnvironment}

The only interface between a runtime and its host. Relative dates, the refresh timer, the "is anyone looking" question and the failures a host wants to hear about all pass through it, so the layers from `model` to `store` stay free of the DOM and of the system clock, and a test drives time without faking globals. In a browser use `/react`'s `browserRuntimeEnvironment(overrides?)`; without a screen, the root entry's `defaultRuntimeEnvironment(overrides?)`.

- `timeZone`: the IANA zone relative and preset dates are resolved in.
- `onError`: told once of every failure the engine meets doing its work — a query, a store call, an export, a render, a chart, a declared action's command (including `optionsFor` load failures). The failure is still answered on screen; this is the host's copy. Whatever it throws is dropped, and left out, nothing is logged anywhere.

```ts
export interface RuntimeEnvironment {
  clearTimeout(handle: unknown): void;
  now(): Date;
  onError?(event: ViewErrorEvent): void;
  setTimeout(callback: () => void, ms: number): unknown;
  timeZone: string;
  visibility: VisibilitySource;
}
```

## ViewEngine {#api-ViewEngine}

The members a host uses most; the full signature is in the [API report](https://github.com/Ahoo-Wang/Wow/blob/main/typescript/wow-view-engine/test/api/root.api.md). The default UI already calls them for you; call them yourself when you build your own UI or write a test.

| Member                                          | Role                                                                                                                                                                                                                                                                                                                                                                                                                            |
| ----------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `list(definitionId)`                            | The system views declared in code first, then what the store holds. An id in the reserved namespace is dropped and reported: only a definition declares a system view. When the store fails, `failed` says why, and the declared system views are still in `items`                                                                                                                                                              |
| `instance(id, options?)`                        | One saved view's summary as a rename, a delete, a change of audience or an add to a board reads it: an open view's baseline, else what the last list read, else the store — a code-declared view as its definition declares it. It opens nothing and runs no query; a read that fails rejects with the store's error, and an id nobody holds is `NOT_FOUND`. `view_manage` reads the view it shows in its confirmation this way |
| `open(instanceId, options?)`                    | Opens a saved view, or a view declared in code without touching the store. `options.scopeFilter` is admitted with the config, in force from the first query                                                                                                                                                                                                                                                                     |
| `create(definitionId, input)`                   | An unsaved view, carrying a complete config (from `defaultRecordConfig` and its kin), executed at once. It writes nothing to the store, unlike the store's `create`: the first `save` creates the stored view, and asks for permission then                                                                                                                                                                                     |
| `save(runtime)`, `saveAs(runtime, input)`       | The first save creates, later saves overwrite; both need a draft without errors. `saveAs` with `scope: 'system'` makes a stored system view, which needs `editSystem`                                                                                                                                                                                                                                                           |
| `rename`, `delete`, `changeAudience`            | Renaming carries no config, so a draft with errors does not block it. `changeAudience` needs the store's optional method of that name, or it is refused (`view.changeAudience.unsupported`)                                                                                                                                                                                                                                     |
| `publishAsSystem(id)`                           | "Publish as system view": copies the saved view — as saved, not an open draft — into a stored system view; needs `editSystem`                                                                                                                                                                                                                                                                                                   |
| `retryWrite`, `abandonWrite`, `resolveConflict` | The three recovery actions: replay under the original `requestId`; drop the outcome and keep the draft; `reload` the server's state, or `overwrite` against the revision the conflict reported (a new logical write, so a new `requestId`)                                                                                                                                                                                      |
| `close(runtime)`                                | Closes one open view: disposes it and drops it from the registry. Calling only `runtime.dispose()` leaves the engine holding a dead runtime                                                                                                                                                                                                                                                                                     |
| `subscribe(listener)`                           | Told whenever a write changes what a definition's list holds; answers the way to stop listening                                                                                                                                                                                                                                                                                                                                 |
| `permissions(definitionId)`                     | The permissions the store gives ([`ViewPermissions`](./store#api-ViewPermissions))                                                                                                                                                                                                                                                                                                                                              |
| `setText(text, language?)`                      | Changes how the definitions' keys are said, and in which language; `ViewHost` calls it for you                                                                                                                                                                                                                                                                                                                                  |

```ts
export declare class ViewEngine {
  constructor(options: ViewEngineOptions);
  abandonWrite(target: WriteTarget): void;
  changeAudience(id: string, audience: ViewAudience): Promise<ViewInstance>;
  close(runtime: ViewRuntime): void;
  create<C extends ViewConfig>(
    definitionId: string,
    input: CreateInput<C>,
  ): RuntimeFor<C>;
  definitionIssues(definitionId: string): Issue[];
  delete(id: string): Promise<void>;
  dispose(): void;
  readonly environment: RuntimeEnvironment;
  instance(id: string, options?: ReadOptions): Promise<ViewInstanceSummary>;
  readonly kinds: FieldKindRegistry;
  readonly limits: RuntimeLimits;
  list(definitionId: string, options?: ReadOptions): Promise<ViewListing>;
  open(instanceId: string, options?: OpenOptions): Promise<AnyViewRuntime>;
  openRuntimes(): readonly ViewRuntime[];
  pendingWrites(): ReadonlyMap<string, WriteState>;
  permissions(definitionId: string): ViewPermissions;
  preferences(
    definitionId: string,
    options?: ReadOptions,
  ): Promise<ViewPreferences>;
  publishAsSystem(id: string): Promise<ViewInstance>;
  rename(id: string, title: string): Promise<ViewInstance>;
  reorder(definitionId: string, order: string[]): Promise<ViewPreferences>;
  resolveConflict(
    target: WriteTarget,
    choice: ConflictChoice,
  ): Promise<ViewInstance | ViewPreferences | void>;
  retryWrite(
    target: WriteTarget,
  ): Promise<ViewInstance | ViewPreferences | void>;
  save(runtime: ViewRuntime): Promise<ViewInstance>;
  saveAs(runtime: ViewRuntime, input: SaveAsInput): Promise<ViewInstance>;
  setAutoRun(definitionId: string, autoRun: boolean): Promise<ViewPreferences>;
  setDefault(
    definitionId: string,
    instanceId: string | null,
  ): Promise<ViewPreferences>;
  setText(text: TextResolver | undefined, language?: string): void;
  readonly store: ViewStore;
  subscribe(listener: ViewChangeListener): () => void;
}
```

### What opening and creating take {#api-OpenOptions}

- `scopeFilter`: an outer condition in the view's own field names, admitted with the config — an order page scoped to one customer never lets an unscoped query leave, and never shows a row outside its scope. One the definition cannot take holds the view: it loads nothing and says which condition and why, until it is given one it can take (`null` included); one refused later leaves the scope before it in force.
- `definitionId`: the definition whose views the caller draws; an instance of another is refused before anything runs (`view.open.other-definition`).
- `signal`: cancels the opening; the reads it waits on are aborted, and a view opened by then is disposed rather than handed back.
- `onFreshness`: called once before `open` resolves with the store's reported `ReadFreshness` (`current`, `rebuilding`, `behind`, `unknown`), when the store reports one.
- `tab`, `filters`, `held`: for a dashboard only — the tab it opens on, what its filters start at, the filters the host holds.

```ts
export interface OpenOptions {
  definitionId?: string;
  filters?: DashboardFilters | null;
  held?: HeldFilters | null;
  readonly onFreshness?: (freshness: ReadFreshness) => void;
  scopeFilter?: FilterTree | null;
  signal?: AbortSignal;
  tab?: string | null;
}
```

```ts
export interface CreateInput<C extends ViewConfig> {
  audience: ViewAudience;
  config: C;
  scopeFilter?: FilterTree | null;
  title: string;
}
```

`CreateInput.audience` is `personal` or `shared`: a user creates for an audience, and only a definition declares a system view. `SaveAsInput.scope` is a scope, `system` included, which needs `editSystem`.

### ViewListing {#api-ViewListing}

```ts
export interface ViewListing {
  cut?: number;
  failed: Issue | null;
  freshness?: ReadFreshness;
  items: ViewInstanceSummary[];
}
```

## The full working version

- Storybook's [integration walk-through](/storybook/?path=/docs/view-engine-接入导览--docs) wires an order object in the same steps; the bottom of the page is it running.
- Source files: [`ordersEngine.ts`](https://github.com/Ahoo-Wang/Wow/blob/main/typescript/storybook/stories/view-engine/integration/ordersEngine.ts), [`wowSource.ts`](https://github.com/Ahoo-Wang/Wow/blob/main/typescript/storybook/stories/view-engine/integration/wowSource.ts); the engine itself is [`src/runtime/viewEngine.ts`](https://github.com/Ahoo-Wang/Wow/blob/main/typescript/wow-view-engine/src/runtime/viewEngine.ts).
