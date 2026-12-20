/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import type {
  ReferenceLabelReader,
  ReferenceLabels,
} from './referenceLabels.js';
import type {
  DataViewConfig,
  AnalysisViewConfig,
  DashboardDefinition,
  DashboardFilters,
  DashboardPanel,
  DashboardViewConfig,
  DataViewDefinition,
  FieldDefinition,
  FilterTree,
  Issue,
  RecordPagingMode,
  RecordData,
  RecordKey,
  RecordPageTarget,
  RecordViewConfig,
  RuntimeLimits,
  ViewAudience,
  ViewConfig,
  ViewInstance,
  ViewScope,
} from '../model/index.js';
import type { FieldKindRegistry } from '../filter/index.js';
import type { ReadOptions } from '../store/ViewStore.js';
import type { RuntimeEnvironment } from './environment.js';
import type { RequestRunner } from './requestRunner.js';
import type { OptionSource, ProjectedView, RecordSource } from './source.js';
import type { ExportRowsOptions, ExportedRows } from './exportRows.js';
import type { ValueCandidateSource } from './valueCandidates.js';
import type { WriteState } from './write.js';
import type { DashboardRuntime } from './dashboardRuntime.js';
import type { HeldFilters } from './dashboard/contract.js';

/**
 * One open view. A small store with `subscribe` and `getSnapshot`, so React
 * binds to it with `useSyncExternalStore` and nothing else is needed.
 *
 * The three states it keeps apart are the whole design: `draft` is what the
 * editor shows, `applied` is what was last executed, and `result` is what came
 * back, tagged with the config that produced it.
 */
export interface ViewRuntime<C extends ViewConfig = ViewConfig> {
  /** Runtime identity, distinct from the instance id: an unsaved view has one too. */
  readonly id: string;
  readonly kind: C['kind'];
  readonly definition: DefinitionFor<C>;
  /**
   * Fields the filter editor edits against: a data view's own, a dashboard's
   * declared global ones. A dashboard's set follows its draft, so read this
   * on every render rather than once per runtime.
   */
  readonly fields: readonly FieldDefinition[];
  /** The registry admission used, which an editor must edit against. */
  readonly kinds: FieldKindRegistry;
  /**
   * The budgets this view was admitted under. An editor offers within them
   * rather than offering a choice the kernel will then refuse: a page size
   * above `maxPageSize` is an error the user made by picking from a list the
   * UI drew, which is the UI's fault and not theirs.
   */
  readonly limits: RuntimeLimits;
  /**
   * The remote candidates behind a `reference` field's `remote` key, or
   * `null` when the host wired no `optionSource`. The editor asks here
   * rather than reaching for the engine: a runtime is what a workbench
   * holds, and a value editor two levels down has no engine to reach.
   */
  optionSource(remote: string): OptionSource | null;
  /**
   * What reference ids read as, read from the engine's one cache:
   * the engine asks for the ids of each page and result it shows, and a
   * cell, legend or pill reads its id here — the id itself until the name
   * arrives, or where it never does.
   */
  readonly labels: ReferenceLabelReader;
  /**
   * The values a condition on `field` may be picked from, counted from this
   * view's data within the injected scope (`ValueCandidateSources`), or
   * `null` where they are not offered: a field the definition does not let
   * be grouped by value, one with `options` or `remote` of its own, and every
   * field of a dashboard, which has no data of its own to count.
   */
  valueCandidates(field: string): ValueCandidateSource | null;
  getSnapshot(): ViewRuntimeState<C>;
  subscribe(listener: () => void): () => void;
  /**
   * Changes the draft only, synchronously.
   *
   * A member given as `undefined` is **removed** rather than set to it. A
   * config is JSON, where a member that is not there and one that is
   * `undefined` are the same config but not the same object — and `dirty`
   * is an equality against the saved one, so setting it left a view
   * permanently unsaved and the leave guard asking about an edit the user
   * had already undone. An editor that takes the last entry out of an
   * optional list therefore says `undefined` and gets the config back as it
   * was.
   */
  edit(patch: Partial<C>): void;
  /**
   * What the draft uses that its source no longer admits (capabilities.md
   * Q2): the errors admission raises against the definition as the source
   * narrows it and not against the definition as declared. The view waits
   * to be fixed, as for any error, and sends nothing. Empty when nothing
   * narrows the definition, and on a dashboard.
   */
  unavailable(): Issue[];
  /**
   * 「移除不可用的条件」: takes out of the draft what `unavailable` names
   * and can go — a condition, a sort entry, 「只保留」, a dimension's
   * missing-value group or filled gaps — and leaves the rest, which would
   * change the question rather than trim it, to the reader. Nothing runs
   * until the draft is applied.
   */
  removeUnavailable(): void;
  /**
   * Promotes a valid draft to `applied` and executes it.
   *
   * Given `only`, it is those conditions alone which are put in force, the
   * rest of what is in force kept: a control that edits one condition and
   * runs it (Enter in the search box, the ✕ on a condition in force)
   * applies its own change and leaves whatever else waits in the draft
   * waiting. The caller has written the same change to the draft, so the
   * two agree on it. Refused like any apply when what it would put in
   * force has an error.
   */
  apply(only?: { filter: FilterTree }): void;
  /**
   * Takes the draft back to the saved baseline and puts it in force again. A
   * view that was never saved has no baseline to return to, so it is a no-op
   * there; what is on screen is all there is.
   */
  revert(): void;
  /**
   * Re-runs `applied` from the first page. A no-op while `applied` was never
   * admitted: a view opened on a config the definition refuses waits for a
   * fix, and no command runs it as it stands.
   */
  refresh(): void;
  /** Called when an editor takes or loses focus; pauses auto-refresh. */
  setEditing(active: boolean): void;
  /**
   * Whether the view refreshes itself on the interval it applied (on when
   * opened). Off, the timer is held for good — the interval stays what it
   * was, and saving writes it unchanged — until it is on again: an embed
   * whose host asked for no auto-refresh (`EmbeddedView`'s `autoRefresh`).
   * A refresh asked for still runs.
   */
  setAutoRefresh(on: boolean): void;
  /**
   * Whether the draft runs on its own a moment after its question changes
   * (`autoApply.ts`); which members are the question is declared per kind
   * by the model (`autoRunMembers`), and the range still waits for `apply`.
   * Off by default: the workbench switches it on from the user's preference.
   */
  setAutoApply(on: boolean): void;
  /**
   * An outer condition ANDed onto the applied filter; never touches the draft.
   *
   * Returns what the condition was refused for, which is empty when it is in
   * force. A refusal changes nothing: the scope in force stays in force, the
   * result on screen stays on screen, and the host is told — the one thing
   * this view must never do is narrow less than the page asked without
   * saying so.
   */
  setScopeFilter(tree: FilterTree | null): Issue[];
  /**
   * What the scope last asked for was refused for, or empty while what was
   * asked for is in force.
   *
   * A refusal is the host's condition and not the view's defect, so it is not
   * among `state.issues`. A view opened under a scope its definition cannot
   * take asks nothing, and its query says so (`runtime.scope.refused`), until
   * `setScopeFilter` gives one it can, `null` included; one refused later
   * leaves the scope before it in force.
   * Read rather than only returned by `setScopeFilter`, because a scope goes
   * in at construction as well, and a host that opened one through
   * `ViewEngine.open` has no return value to read it from.
   */
  readonly refusedScopeFilter: Issue[];
  /**
   * The outer condition in force, as it was last admitted, or `null` while
   * none is — including a scope that was asked for and refused.
   *
   * It is read rather than only written because the conditions the rows came
   * back under are two things and not one: the view's own, which the editor
   * addresses and may take out, and the host's, which are in force and are
   * nobody's here to remove. A summary that reads the merged tree can tell
   * neither apart — see `ViewResult.own`.
   */
  readonly scopeFilter: FilterTree | null;
  /**
   * The host this view runs against: its clock, its timers, its visibility.
   *
   * Read rather than only written because `nextRefreshAt` is a reading of
   * *this* clock and means nothing against another one. A countdown that
   * asked the system clock would drift away from the timer it claims to be
   * counting to the moment a test, a demo or a server-rendered page injected
   * a clock of its own — which is the whole reason the environment exists.
   * `ViewEngine` already hands the same object out for its time zone.
   */
  readonly environment: RuntimeEnvironment;
  dispose(): void;
  /** True once disposed: every command is a no-op from then on. */
  readonly disposed: boolean;
}

/**
 * The definition a config belongs to. A dashboard owns no data, so its
 * definition is a catalogue entry with no fields and no capabilities.
 */
export type DefinitionFor<C extends ViewConfig> = C extends DashboardViewConfig
  ? DashboardDefinition
  : DataViewDefinition;

/** Paging and selection belong to Record alone. */
export interface RecordViewRuntime<
  P extends RecordPagingMode = RecordPagingMode,
> extends ViewRuntime<RecordViewConfig> {
  page(target: RecordPageTarget<P>): void;
  select(keys: RecordKey[]): void;
  /**
   * Every row the **applied** conditions match, paged out behind the screen
   * for an export — the same filter and sort, without the page on screen.
   *
   * It runs beside the view rather than through it: no scheduler slot, no
   * `apply`, and `state.result` is untouched, so the rows the user is reading
   * stay exactly as they are while a long export runs. Stopped by
   * `options.signal`, capped at `limits.maxExportRows`.
   */
  exportRows(options?: ExportRowsOptions): Promise<ExportedRows>;
  /**
   * One record, whole, by its row key — for a detail panel (`fetchRecord`):
   * every field, within the injected scope and not the page's conditions.
   * `null` when it is no longer there.
   */
  fetchRecord(
    key: RecordKey,
    options?: ReadOptions,
  ): Promise<RecordData | null>;
  /**
   * A kanban lane's next page, put after the cards it has (「加载更多」, D83):
   * asked quietly, so the board stays drawn, and only that lane moves. A
   * no-op unless the result on screen is a settled kanban whose lane `laneId`
   * has more to load. A refresh or an apply starts every lane over.
   */
  loadLane(laneId: string): void;
}

/**
 * An analysis view: a question asked of one source, and its answer.
 */
export type AnalysisViewRuntime = ViewRuntime<AnalysisViewConfig>;

/**
 * Whether `runtime` is an analysis view, read off its `kind`: what narrows
 * a runtime held as any data view (a board panel's, say) to one, where
 * `isRecordRuntime` narrows it to a record view.
 */
export function isAnalysisRuntime(
  runtime: ViewRuntime | null | undefined,
): runtime is AnalysisViewRuntime {
  return runtime?.kind === 'analysis';
}

/** What opening an instance returns; narrow it by `runtime.kind`. */
export type AnyViewRuntime =
  RecordViewRuntime | AnalysisViewRuntime | DashboardRuntime;

/**
 * What `ViewEngine` needs beyond the public contract: admission at the scope
 * a write is headed for, and the three ways an outcome reaches an open view.
 * Both runtime classes implement it, which is how the engine stays
 * indifferent to the kind.
 */
export interface ManagedViewRuntime<
  C extends ViewConfig = ViewConfig,
> extends ViewRuntime<C> {
  /**
   * Admission of the draft as it would stand at a target scope, which is what
   * "save as shared" has to ask: a dashboard may reference views the people it
   * would be shared with cannot read.
   */
  issuesAt(scope: ViewScope): Issue[];
  /** Advances the saved baseline once the store has confirmed this view's write. */
  markSaved(instance: ViewInstance): void;
  /**
   * Advances the baseline because a write elsewhere moved it: the same
   * instance open in another view, or renamed from the list. Whatever write
   * of this view's own is still unsettled stays so, for its recovery actions.
   */
  moveBaseline(instance: ViewInstance): void;
  /** Replaces the draft with the store's state, for "reload" on a conflict. */
  adoptSaved(instance: ViewInstance): void;
  /**
   * A config as it is written to the store, where that differs from how
   * the view reads it: a board stores no time wire it derives (D1). Left
   * out, as it is.
   */
  stored?(config: C): C;
  setWrite(write: WriteState | null): void;
}

/**
 * What a confirmed write's effect asks of an open board
 * (`applyWriteEffect`): carry a panel the write added onto the draft, and
 * point a panel at a view saved from it. Declared here, beside the runtime
 * the ledger holds, so the ledger's effects ask a board for these and depend
 * on no board's class.
 */
export interface ManagedBoardRuntime extends ManagedViewRuntime<DashboardViewConfig> {
  readonly kind: 'dashboard';
  carryPanel(panel: DashboardPanel): void;
  referToSaved(panelId: string, instance: ViewInstance): void;
}

/** Whether an open view is a board, by its own kind. */
export function isManagedBoard(
  runtime: ManagedViewRuntime | undefined,
): runtime is ManagedBoardRuntime {
  return runtime?.kind === 'dashboard';
}

/**
 * Keeps the narrow type through `create`, which knows its config statically
 * — and, for a config whose kind only the value knows (a union), is what
 * `open` hands back (`AnyViewRuntime`), so no caller has to say it again.
 */
export type RuntimeFor<C extends ViewConfig> = [C] extends [RecordViewConfig]
  ? RecordViewRuntime
  : [C] extends [AnalysisViewConfig]
    ? AnalysisViewRuntime
    : [C] extends [DashboardViewConfig]
      ? DashboardRuntime
      : AnyViewRuntime;

/** Where a view's query stands. */
export type QueryStatus = 'idle' | 'loading' | 'success' | 'error';

/** Where a view's query stands, and its error when it failed. */
export interface ViewQueryState {
  status: QueryStatus;
  error?: Issue;
  requestId?: string;
  /**
   * On a failure: the result still on screen was asked under other
   * conditions than the query that failed — the reader changed them (in
   * either filter mode) or a board's filter did, and the new ones did not
   * come back. A failed refresh of the same conditions leaves it out: its
   * rows are only older. The rows stay either way (a view that empties
   * itself on a dropped connection loses what the user was reading), and
   * this is what lets the screen say which conditions they belong to.
   */
  conditionsChanged?: true;
}

/** A view's result: the data, and the config that produced it. */
export interface ViewResult<C> {
  /** The config that produced this data, scope filter included. */
  config: C;
  /**
   * The view's own half of it: the `applied` config as it was promoted,
   * before the scope filter was merged in.
   *
   * A summary of the conditions in force addresses the draft through this one.
   * `mergeFilters` appends the scope as a trailing group, and wraps an `or` or
   * `nor` draft as the first child of an `and`, so a path into `config.filter`
   * addresses neither the draft's tree nor anything the editor may remove —
   * and the host's own condition would sit in the bar looking removable.
   * Equal to `config` when nothing is injected, and for a dashboard, which
   * runs no query of its own.
   */
  own: C;
  data: ProjectedView;
  receivedAt: number;
  /**
   * How long the answer took, in milliseconds on the environment's clock:
   * from the moment it was asked to the moment it landed, a wait in the
   * engine's queue included — that is time the person waited too. A page
   * re-asked because the result shrank out from under it counts from the
   * first asking. The analysis result's footer says it («耗时 0.4 秒»).
   */
  elapsedMs: number;
}

/**
 * A view runtime's state: the saved view, the draft, the applied config and its
 * result.
 */
export interface ViewRuntimeState<C> {
  /** The saved baseline; `null` while the view has never been saved. */
  saved: ViewInstance | null;
  title: string;
  scope: ViewScope;
  draft: C;
  applied: C;
  /**
   * Admission of the draft as it would run: with the injected scope filter
   * ANDed in, because that is the config `apply` executes. An `error` blocks
   * `apply` and every write. The scope is appended after the draft's own
   * conditions, so a path into the draft's tree is unchanged by it.
   */
  issues: Issue[];
  dirty: boolean;
  query: ViewQueryState;
  result: ViewResult<C> | null;
  /** Row keys of the current result only; cleared when the result changes. */
  selection: RecordKey[];
  write: WriteState | null;
  editing: boolean;
  /** See `ViewRuntime.setAutoApply`. */
  autoApply: boolean;
  /**
   * When the next automatic refresh is due, on the environment's clock, or
   * `null` while no timer is armed — no interval in force, or one of the four
   * reasons the runtime holds it.
   *
   * It is the timer's own due time rather than a second opinion about it: set
   * where the timer is armed, cleared where it is stopped. A control counting
   * down to the next refresh reads this against `environment.now()`, so what
   * it says and what will happen cannot come apart; a countdown run off a
   * clock of its own would.
   */
  nextRefreshAt: number | null;
}

/**
 * Whether this view ever got a result, even one that is now out of date.
 *
 * Not `rows.length > 0` and not `status === 'success'`: a failed refresh
 * keeps the rows it could not replace and turns to `error`, and a successful
 * result matching zero rows has no rows at all. The table, the applied bar
 * and the result block all ask the same question of the same member, so they
 * ask it here — a spelling of `state.result != null` at every call site is
 * one place each for it to start meaning something else.
 *
 * Structural in its argument, because it is asked of whatever holds a
 * snapshot: a runtime's state, a controller's, or nothing yet.
 */
export function hasResult(
  state: { result: unknown } | null | undefined,
): boolean {
  return state?.result != null;
}

/**
 * Whether this view has put a question to its source: a result came back,
 * one is on its way, or the last one failed.
 *
 * It is the wider question the chrome around a result asks — the applied
 * conditions, a toolbar that reads the question out — because each of those
 * has something true to say from the moment a query is sent, not only from
 * the moment one lands. Drawn only once rows arrived, they appeared under
 * the reader's eyes as the first answer landed and pushed the result down
 * the page, and a first query that failed left the failure standing alone
 * with nothing around it to act on. A query that was sent was admitted, so
 * `applied` is a config the screen may describe.
 *
 * What it is not: a view whose config was refused before it ran. Nothing
 * was asked there, and the status line is what speaks.
 */
export function hasAsked(
  state: { result: unknown; query: { status: QueryStatus } } | null | undefined,
): boolean {
  if (hasResult(state)) return true;
  const status = state?.query.status;
  return status === 'loading' || status === 'error';
}

export interface ViewRuntimeOptions<C extends DataViewConfig> {
  id: string;
  definition: DataViewDefinition;
  config: C;
  title: string;
  scope: ViewScope;
  saved?: ViewInstance | null;
  kinds: FieldKindRegistry;
  limits: RuntimeLimits;
  environment: RuntimeEnvironment;
  source: RecordSource;
  runner: RequestRunner;
  /** See `ViewRuntime.optionSource` and `ViewRuntime.labels`. */
  labels: ReferenceLabels;
  /** An outer condition in force from the first execution on. */
  scopeFilter?: FilterTree | null;
  /**
   * False inside a dashboard, which times the refresh of every panel itself
   * rather than letting each one run a timer of its own.
   */
  autoRefresh?: boolean;
  /**
   * What the source admits, followed while the view is open
   * (capabilities.md 6); left out, the view runs on `definition` for good.
   */
  capabilities?: RuntimeCapabilities;
}

/** How one open data view follows its source's capability descriptor. */
export interface RuntimeCapabilities {
  /** The definition as the application declared it, before any narrowing. */
  readonly declared: DataViewDefinition;
  /**
   * The definition and the limits in force now; throws the refusal when
   * the descriptor contradicts the definition.
   */
  effective(): { definition: DataViewDefinition; limits: RuntimeLimits };
  /** Tells `listener` when the descriptor changes; returns the way to stop. */
  watch(listener: () => void): () => void;
  /** Checks the descriptor again when it is stale; a refresh is one moment to. */
  revalidate(): void;
  /**
   * Checks the descriptor again at once after the source refused a query
   * for a capability (`checksDescriptorAgain`); resolves whether it changed.
   */
  recheck(code: string | undefined): Promise<boolean>;
}

/** What `ViewEngine.create` makes a view from: nothing is saved until `save`. */
export interface CreateInput<C extends ViewConfig> {
  title: string;
  /** A user creates for an audience; only a definition declares a system view. */
  audience: ViewAudience;
  config: C;
  /**
   * The host's injected condition, as `open` takes it: a view made from an
   * open one — a drill-through — inherits the scope its origin ran under,
   * so it never shows a row the page around it was narrowed away from; one
   * refused holds the view, as `OpenOptions.scopeFilter` does.
   */
  scopeFilter?: FilterTree | null;
}

/**
 * Where a copy of a view is saved: its title and the scope it is saved
 * into (`ViewEngine.saveAs`, and a board panel's view saved as its own).
 * `'system'` makes a stored system view, which needs `editSystem`.
 */
export interface SaveAsInput {
  title: string;
  scope: ViewScope;
}

/** How `ViewEngine.open` opens a view, beyond which one. */
export interface OpenOptions {
  /**
   * Cancels the opening: the reads it waits on are aborted, and a view
   * opened by then is disposed rather than handed back. A hook aborts it
   * when the component that asked unmounts.
   */
  signal?: AbortSignal;
  /**
   * An outer condition in force from the first query, in the view's own field
   * names. It is admitted with the config rather than after it, so a host that
   * scopes a view — an order page showing one customer's shipments — never
   * lets an unscoped query leave, and never shows rows outside its scope: one
   * the definition refuses holds the view (`ViewRuntime.refusedScopeFilter`).
   */
  scopeFilter?: FilterTree | null;
  /**
   * The tab a dashboard opens on (D22 E) — a host's route says it. Left out,
   * the one this reader last read the board on (`ViewPreferences.lastTabs`);
   * a tab the board lacks opens its first. Nothing else reads it.
   */
  tab?: string | null;
  /**
   * What a dashboard's filters hold as it opens (D22 F) — a host's address
   * keeps them. Left out, every filter at its default; what the board does
   * not take is left out, the rest taken (`DashboardRuntime.refusedFilters`
   * says what was left out). Nothing else reads it.
   */
  filters?: DashboardFilters | null;
  /**
   * The filters a host holds as the dashboard opens (`holdFilters`): in
   * force from the first query, over `filters` or the defaults. Nothing
   * else reads it.
   */
  held?: HeldFilters | null;
  /**
   * The definition the caller draws views of — a workbench's. An instance
   * of another is refused (`view.open.other-definition`) before anything
   * runs: an id handed over by an address two workbenches share, or by a
   * host, is no view of this page's, and opening it would show another
   * page's view under this one's list. Left out, any definition's.
   */
  definitionId?: string;
}
