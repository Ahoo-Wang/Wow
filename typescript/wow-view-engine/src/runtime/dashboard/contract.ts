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

/**
 * What a dashboard runtime is to the rest of the package: its snapshot, its
 * public face and what it is built from. `DashboardViewRuntime` is the one
 * class behind it.
 */

import type { ReferenceLabels } from '../referenceLabels.js';
import type { EditHistoryState } from './history.js';
import type {
  AggregationDateUnitName,
  DashboardField,
  DashboardDefinition,
  DashboardFilters,
  DashboardViewConfig,
  DataViewConfig,
  DataViewDefinition,
  FieldDefinition,
  FieldOption,
  FilterTree,
  FilterValue,
  Issue,
  RecordData,
  RefreshConfig,
  RuntimeLimits,
  ViewInstance,
  ViewScope,
} from '../../model/index.js';
import type { FieldKindRegistry } from '../../filter/index.js';
import type { PanelDefinition } from '../../dashboard/index.js';
import type { RuntimeEnvironment } from '../environment.js';
import type { HandOver } from '../navigation.js';
import type { ViewRuntime, ViewRuntimeState } from '../viewRuntimeTypes.js';
import type { PanelRuntimeFactory } from './children.js';
import type { DashboardEditing, DashboardFilterEditing } from './editing.js';
import type { DashboardPanelState } from './panels.js';
import type {
  CrossFilterOutcome,
  DestinationDashboard,
  PressDestination,
} from './press.js';
import type { PanelResolver } from './references.js';
import type { ValueCandidateSources } from '../valueCandidates.js';

/**
 * A board's runtime state: the saved and draft config, and each panel's own
 * state.
 */
export interface DashboardRuntimeState extends ViewRuntimeState<DashboardViewConfig> {
  /**
   * The applied panels. Loading, errors and data are each panel's own: a
   * dashboard has no single query state to report.
   */
  panels: DashboardPanelState[];
  /** True while a panel reference is still being loaded. */
  resolving: boolean;
  /**
   * The tab on screen (D22 E): the one asked for (`showTab`) while the board
   * has it, else its first; `null` on a board without tabs. Only its panels
   * run. It is the reader's, not the board's — never in the config, so
   * switching tabs never makes a board dirty.
   */
  tab: string | null;
  /**
   * What the board's filters hold — the values the panels run under, and
   * the time grouping's unit (D22 F). The reader's, like the tab: never in
   * the config, so setting one never makes a board dirty; a host keeps it
   * in its address (`OpenOptions.filters`).
   */
  filters: DashboardFilters;
  /**
   * What building the board can take back and make again (`undo`, `redo`):
   * the step each would, or `null`. Starts empty, and empties on a revert,
   * a save and a board read anew.
   */
  history: EditHistoryState;
  /**
   * Whether the board is being built (D22 A, 「编辑」 to 「完成」 or
   * 「取消」; `setBuilding`). This opening's, like the tab: another opening
   * of the board starts read. While it is on, the board's auto refresh
   * waits (D26 Q39) and an interval chosen is the board's own (Q35).
   */
  building: boolean;
  /**
   * The auto-refresh interval this reader chose for this opening
   * (`setRefreshInterval` while the board is read, D26 Q35), in force over
   * the board's own; `null` while the board's own is. The reader's, like
   * the filters' values: never in the config, so choosing one never makes
   * the board dirty. Building the board lets it go.
   */
  readerRefresh: RefreshConfig | null;
  /**
   * How many times the filters' values have gone out to the panels: one
   * more for each sync that carries values other than the last one's, and
   * for each run of a change of them (`FilterValues`, a moment after it)
   * even when that comes to the values already out — so a change undone
   * within the moment is seen to have run nothing. What a panel runs at
   * that step is what the change asked of it (`useFilterOutcome`).
   */
  filtersRun: number;
}

/**
 * The public face of a dashboard runtime: a view runtime whose snapshot also
 * carries the panels. `open` narrows to it by `kind`, so a caller reaches the
 * panels without knowing the class behind them.
 */
export interface DashboardRuntime
  extends
    ViewRuntime<DashboardViewConfig>,
    DashboardEditing,
    DashboardFilterEditing {
  getSnapshot(): DashboardRuntimeState;
  /** Resolves once every panel reference has been loaded or refused. */
  ready(): Promise<void>;
  /** The child runtime of one panel, for a host that drives a panel itself. */
  panelRuntime(panelId: string): ViewRuntime<DataViewConfig> | null;
  /** Re-runs one panel on what it has applied — a retry after it failed. */
  refreshPanel(panelId: string): void;
  /**
   * Starts or ends building the board (`DashboardRuntimeState.building`):
   * on as 「编辑」 is pressed, off as 「完成」 saves or 「取消」 reverts. While
   * it is on the board's auto refresh waits — the author's panels are not
   * re-run under them — and it resumes as it goes off (D26 Q39). Starting
   * lets go of the reader's own interval. Every edit is the building's:
   * outside it `DashboardEditing` and `DashboardFilterEditing` refuse
   * (Q-02), and ending it forgets the history.
   */
  setBuilding(active: boolean): void;
  /**
   * Sets how often the board refreshes itself — `null` for never. While the
   * board is built it is the board's own interval, into the draft and saved
   * with it; while it is read it is this reader's for this opening
   * (`readerRefresh`), in force at once and never in the draft, so the
   * board does not turn 「已修改」 (D26 Q35). An interval the limits refuse
   * is ignored while reading; the draft's admission reports one while
   * building.
   */
  setRefreshInterval(interval: number | null): void;
  /**
   * Loads a saved view a panel is about to show, and resolves once it has
   * settled — read or found unreadable, never rejecting. `addPanel` sizes a
   * saved view by what it shows only once it is loaded (a metric card a
   * quarter, a table the full width), so the board's 「添加」 waits for this
   * first; the child then starts on the reference already in hand.
   */
  preload(instanceId: string): Promise<void>;
  /**
   * Shows one tab: its panels run — those shown before keep their rows and
   * run only when what they ask changed, or a refresh went by while they
   * were away — and the other tabs' panels stand still (D22 E). A tab the
   * board lacks shows its first.
   */
  showTab(tabId: string | null): void;
  /**
   * Sets what one filter holds — `null` clears it, and a required one
   * clearing goes back to its default — and the panels it reaches run on
   * it a moment later on their own (「改了就跑」: a burst of keystrokes is
   * one query). Returns why a value was refused, taking nothing then; `[]`
   * when it took.
   */
  setFilterValue(name: string, value: FilterValue | null): Issue[];
  /** Sets the time grouping's unit; one the board does not offer is ignored. */
  setGroupingUnit(unit: AggregationDateUnitName): void;
  /**
   * Clears every filter (「清空」): the required ones go back to their
   * defaults, the time grouping to its default unit — but for what the host
   * holds (`holdFilters`), which stays.
   */
  clearFilters(): void;
  /**
   * The filters a host holds — an embed's locked and hidden ones (D22) —
   * and what they hold (`HeldFilters`): the values go in at once, and the
   * reader's commands leave them as they are — `setFilterValue` refuses one
   * (`dashboard.filter.held`), `clearFilters` and `setGroupingUnit` pass it
   * by, and a panel whose click sets one opens the follow-up menu instead
   * (`DashboardPanelState.click`). Each call replaces the last; a filter let
   * go keeps its value and is the reader's again. The values a text filter
   * offers are counted under what the host holds. Answers what the board
   * refused of the values, left out — every time it is asked.
   */
  holdFilters(held: HeldFilters | null): Issue[];
  /** Whether the host currently holds filter `name` via {@link holdFilters}. */
  holdsFilter?(name: string): boolean;
  /** Whether the host currently holds the time grouping unit via {@link holdFilters}. */
  holdsTimeGrouping?(): boolean;
  /**
   * Puts every filter at once, as a host's address has them: what the
   * board takes goes in, and what it does not — a filter it no longer has,
   * a value its filter refuses — is left out and said in the answer, so one
   * stale entry never costs the rest. `setFilterValue` is all or nothing.
   */
  setFilters(filters: DashboardFilters): Issue[];
  /**
   * What the board refused of the filters it opened on (`OpenOptions.filters`
   * and `OpenOptions.held`) — left out, the rest in force from the first
   * query — so a host can say its address went partly stale; `[]` when it
   * took them all. Written as the board opens, never after.
   */
  readonly refusedFilters: Issue[];
  /**
   * The list a filter without one of its own picks from: the options the
   * fields it is wired to declare, merged, labels shown and codes stored
   * (`wiredOptions`); `null` when none declares one.
   */
  wiredOptions(name: string): FieldOption[] | null;
  /**
   * The fields a filter is wired to on the applied board, each with the
   * definition it is of: every field `wiredOptions` and `valueCandidates`
   * read their values from. A wire that cannot be read is there too, its
   * `definition` or `field` `null`: the panel's view is not known (not read
   * yet, or not to be read), or has no such field.
   */
  wiredFields(name: string): readonly {
    panelId: string;
    definition: DataViewDefinition | null;
    field: FieldDefinition | null;
  }[];
  /**
   * The definition of the view a panel of the applied board shows, its tab
   * shown yet or not; `null` for a content panel, and for a view not known.
   */
  panelDefinition(panelId: string): DataViewDefinition | null;
  /**
   * A press on one group of a panel whose click sets a filter (D22 I,
   * cross-filtering): the filter takes the group's value — every other
   * panel wired to it runs under it, this one does not and marks the group
   * — and the same group pressed again clears it. `row` is the group as
   * the chart or the table hands it back, keyed by alias.
   */
  crossFilter(panelId: string, row: RecordData): CrossFilterOutcome;
  /**
   * Whether this group is one a press on this panel set a filter to — its
   * click's, or a span of its time axis (`pressSpan`), inside which every
   * bucket is pressed.
   */
  pressed(panelId: string, row: RecordData): boolean;
  /**
   * The date filters a span of a panel's time axis can set (D33 Q52, the
   * follow-up menu's 「设为〈筛选〉」): each wired to it through the field
   * of a date dimension its rows ran with, and not held by the host.
   */
  spanFilters(panelId: string): DashboardField[];
  /**
   * A span of a panel's time axis — every bucket from `row`'s to
   * `through`'s, as one range — set into one of its `spanFilters`, as a
   * press sets a filter: every other panel wired to it runs under it, this
   * one keeps every group and marks the ones inside it (D23 Q18).
   */
  pressSpan(
    panelId: string,
    name: string,
    row: RecordData,
    through: RecordData,
  ): CrossFilterOutcome;
  /**
   * Where a press on one group of a panel with a custom destination goes
   * (D22 I, 「去另一个视图或页面」), for the host's route; `null` for a
   * panel whose press goes nowhere of the kind.
   */
  destination(
    panelId: string,
    row: RecordData,
  ): Promise<PressDestination | null>;
  /**
   * Another board a panel's click opens, read (D23 Q17): for 「点击时…」 to
   * list its filters, and — the same read — to judge the click against it,
   * so a mapping gone stale warns on the panel from then on. Never read
   * when this board opens. `null` for one gone, unreadable or not a board.
   */
  destinationDashboard(
    instanceId: string,
  ): Promise<DestinationDashboard | null>;
  /**
   * What one data panel's view takes with it off the board (D26 Q30), in
   * its own field names: the board's fixed scope and the filters the page
   * holds (`holdFilters`) as `scopeFilter`, the reader's values as
   * `filter`, a value pressed on this very panel left out as the panel
   * leaves it out — and, for a saved board, the way back to it as it stands
   * (`from`, Q33). `null` for a panel that is no data panel.
   */
  handOver(panelId: string): HandOver | null;
}

/**
 * What a host holds of a board's filters (`DashboardRuntime.holdFilters`):
 * each filter named, at the value given — `null` for its default — and,
 * with `unit` present, the time grouping at that unit (`null` for its
 * default).
 */
export interface HeldFilters {
  values: Readonly<Record<string, FilterValue | null>>;
  unit?: AggregationDateUnitName | null;
}

export interface DashboardRuntimeOptions {
  id: string;
  definition: DashboardDefinition;
  config: DashboardViewConfig;
  title: string;
  scope: ViewScope;
  saved?: ViewInstance | null;
  kinds: FieldKindRegistry;
  limits: RuntimeLimits;
  environment: RuntimeEnvironment;
  resolve: PanelResolver;
  /**
   * The definition a view the board owns is of; `null` for one this release
   * does not declare. Definitions are code, so this answers at once.
   */
  definitions(definitionId: string): PanelDefinition | null;
  /**
   * Whether the source of that definition leaves out the groups of few
   * records now, also where `definitions` answers `null` for one its
   * descriptor contradicts; `undefined` for one no longer declared.
   */
  hidesGroups?(definitionId: string): boolean | undefined;
  createPanelRuntime: PanelRuntimeFactory;
  /** See `ViewRuntime.optionSource` and `ViewRuntime.labels`. */
  labels: ReferenceLabels;
  /**
   * The values a definition's fields hold, counted, asked under `scope`
   * (`ValueCandidateSources`) — what a text filter offers from the fields it
   * is wired to (D22 G). Without it a filter's value is typed.
   */
  candidateSources?(
    definition: DataViewDefinition,
    scope: () => FilterTree | null,
  ): ValueCandidateSources;
}
