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

import type { ReferenceLabelReader } from './referenceLabels.js';
import {
  overlaid,
  type DashboardDefinition,
  type DashboardViewConfig,
  type FieldDefinition,
  type FilterTree,
  type Issue,
  type RuntimeLimits,
  type ViewInstance,
  type ViewScope,
} from '../model/index.js';
import { issue, type FieldKindRegistry } from '../filter/index.js';
import {
  filtersOf,
  panelsOf,
  referencedInstance,
  type DataPanelSource,
  type PanelTime,
} from '../dashboard/index.js';
import { boardFieldsOf } from '../dashboard/boardFields.js';
import {
  canonicalBoard,
  canonicalSaved,
  canonicalState,
  panelTime,
  type BoardReading,
} from './dashboard/canonical.js';
import { boardHandOver } from './dashboard/panelRun.js';
import { isForbiddenQuery } from './failure/queryFailure.js';
import { FilterValues } from './dashboard/filterValues.js';
import { PanelPresses } from './dashboard/press.js';
import { boardEditing, type BoardEdits } from './dashboard/editing.js';
import { BoardCommands, BoardRules } from './dashboard/commands.js';
import { outsideHistory, type EditHistoryState } from './dashboard/history.js';
import type { ValueCandidateSource } from './valueCandidates.js';
import type { RuntimeEnvironment } from './environment.js';
import { RuntimeStore } from './runtimeStore.js';
import type { OptionSource } from './source.js';
import {
  PanelChildren,
  panelView,
  type PanelView,
} from './dashboard/children.js';
import { blocksBoard, reissued, shownTab } from './dashboard/panels.js';
import { PanelReferenceLoads } from './dashboard/references.js';
import { openingState } from './dashboard/opening.js';
import { boardRehearsal, type BoardRehearsal } from './dashboard/rehearsal.js';
import { admitBoard } from './dashboard/owned.js';
import { PanelSync } from './dashboard/panelSync.js';
import type { WriteState } from './write.js';
import type { DataViewRuntime } from './viewRuntime.js';
import type { ManagedViewRuntime } from './viewRuntimeTypes.js';
import type { HandOver } from './navigation.js';

export type { PanelResolver } from './dashboard/references.js';
export type { PanelRuntimeFactory, PanelView } from './dashboard/children.js';
export type { DashboardPanelState } from './dashboard/panels.js';
export { blocksBoard, boardFindings, stopsSave } from './dashboard/panels.js';
export type {
  DashboardEditing,
  DashboardFilterEditing,
} from './dashboard/editing.js';
export type { PanelGrouping } from './dashboard/grouping.js';
export type {
  HeldFilters,
  DashboardRuntime,
  DashboardRuntimeOptions,
  DashboardRuntimeState,
} from './dashboard/contract.js';
export type {
  CrossFilterOutcome,
  DestinationDashboard,
  PressDestination,
} from './dashboard/press.js';
import type {
  DashboardRuntimeOptions,
  DashboardRuntimeState,
} from './dashboard/contract.js';

/**
 * The runtime of a dashboard: N child runtimes and the board's filters.
 *
 * What it adds over a data view is composition, and its rules follow from
 * that. The board's filters reach a panel as an injected scope, so the
 * referenced view never becomes dirty and a dashboard's condition is never
 * saved back into it. Every panel keeps its own loading, error and result,
 * because one slow or broken panel must not decide what the others show. And
 * the timer lives here rather than in the children: a referenced view's own
 * refresh interval is ignored inside a dashboard, so there is one clock.
 *
 * The store half of it — the snapshot, the subscribers, that one timer and
 * dirty-against-saved — is the `RuntimeStore` a data view holds as well; what
 * is left here is composition.
 */
export class DashboardViewRuntime
  extends BoardCommands
  implements ManagedViewRuntime<DashboardViewConfig>
{
  readonly id: string;
  readonly kind = 'dashboard' as const;
  readonly definition: DashboardDefinition;
  readonly kinds: FieldKindRegistry;
  readonly limits: RuntimeLimits;
  readonly environment: RuntimeEnvironment;

  private readonly store: RuntimeStore<DashboardRuntimeState>;
  private readonly options: DashboardRuntimeOptions;
  /** What the panels point at, as far as it is known; see `PanelReferenceLoads`. */
  private readonly references: PanelReferenceLoads;
  /** The child runtime of each data panel that runs; see `PanelChildren`. */
  private readonly children: PanelChildren;
  /** Building the board; see `runtime/dashboard/editing.ts`. */
  protected readonly edits: BoardEdits;
  /** What the board's filters hold; see `FilterValues`. */
  protected readonly values: FilterValues;
  /** A press on a panel's group; see `PanelPresses`. */
  protected readonly presses: PanelPresses;
  /** The rules that span the parts above; see `BoardRules`. */
  protected readonly rules: BoardRules;

  /** Bringing the panels in line with what is applied; see `PanelSync`. */
  private readonly panelSync: PanelSync;
  /** The board under the paths its panels rename aliases to. */
  private readonly canonical: BoardReading;
  /** What each panel's view says of time (`panelTime`). */
  private readonly timeOf: PanelTime = panelTime(panel => this.viewOf(panel));

  constructor(options: DashboardRuntimeOptions) {
    super();
    this.options = options;
    this.id = options.id;
    this.definition = options.definition;
    this.kinds = options.kinds;
    this.limits = options.limits;
    this.environment = options.environment;
    // Both talk back only through the runtime's own re-sync: a reference
    // settling re-judges the draft, and a child notifying re-times the board
    // and rebuilds its panel's issues.
    this.references = new PanelReferenceLoads(options.resolve, () =>
      this.settled(),
    );
    this.canonical = canonicalBoard(panel => this.viewOf(panel));
    this.children = new PanelChildren(options.createPanelRuntime, panelId => {
      this.store.retime();
      this.refreshPanelIssues(panelId);
    });
    this.edits = boardEditing({
      building: () => this.rules.building(),
      draft: () => (this.disposed ? null : this.state.draft),
      maxPanels: options.limits.maxDashboardPanels,
      viewConfig: id => this.references.get(id)?.instance.config,
      seed: instance => {
        const found = options.definitions(instance.definitionId);
        if (found) this.references.seed({ ...found, instance });
      },
      timeOf: panel => this.timeOf(panel),
      fieldsOf: panel => {
        const view = this.viewOf(panel);
        return view
          ? boardFieldsOf(view.config.kind, view.definition.fields)
          : null;
      },
      applied: () => (this.disposed ? null : this.state.applied),
      commit: (draft, applied, history) => this.commit(draft, applied, history),
    });
    this.values = new FilterValues({
      kinds: options.kinds,
      environment: options.environment,
      candidateSources: options.candidateSources,
      labels: options.labels,
      applied: () => this.state.applied,
      current: () => this.state.filters,
      commit: filters => this.store.setState({ filters }),
      started: () => this.panelSync.started,
      run: () => this.sync({ filtersRun: this.state.filtersRun + 1 }),
      viewOf: panel => this.viewOf(panel),
    });
    this.presses = new PanelPresses({
      kinds: options.kinds,
      applied: () => this.state.applied,
      filters: () => this.state.filters,
      child: panelId => this.panelRuntime(panelId),
      press: (name, value, panelId) => this.values.press(name, value, panelId),
      held: name => this.values.holds(name),
      panel: panelId =>
        this.state.panels.find(entry => entry.id === panelId) ?? null,
      handOver: panelId => this.handOver(panelId),
      reference: async id => {
        await this.references.fetch(id);
        return this.references.get(id) ?? null;
      },
    });
    this.rules = new BoardRules({
      limits: options.limits,
      edits: this.edits,
      values: this.values,
      disposed: () => this.disposed,
      snapshot: () => this.state,
      patch: state => this.store.setState(state),
      retime: () => this.store.retime(),
      reread: () => {
        if (this.panelSync.started) this.sync();
      },
      edit: patch => this.edit(patch),
      apply: () => this.apply(),
      showTab: tab => this.showTab(tab),
    });

    this.panelSync = new PanelSync({
      kinds: options.kinds,
      limits: options.limits,
      environment: options.environment,
      disposed: () => this.disposed,
      state: () => this.state,
      setState: patch => this.store.setState(patch),
      admit: (config, scope) => this.admit(config, scope),
      viewOf: (panel, scope) => this.viewOf(panel, scope),
      values: () => this.values,
      children: () => this.children,
      references: () => this.references,
    });

    // A board is read under the paths its panels' definitions rename
    // aliases to, the baseline with it, as far as they are known yet: an
    // owned view's now, a referenced one's once it loads (`settled`).
    const saved = canonicalSaved(options.saved ?? null, this.canonical);
    const config = this.canonical(options.config);
    this.store = new RuntimeStore<DashboardRuntimeState>({
      state: openingState({
        saved,
        title: options.title,
        scope: options.scope,
        config,
        issues: this.admit(config, options.scope),
        kinds: options.kinds,
      }),
      environment: options.environment,
      admit: draft => this.admit(draft, this.state.scope),
      // A panel's own error stops that panel, not the board's timer.
      blocking: blocksBoard,
      apply: () => this.apply(),
      // The board's clock asks again of every panel but one whose source
      // refused the reader: that would only be refused again, and told to
      // the host each time. A press of refresh still asks it.
      refresh: () => this.rerun(refusedTheReader),
      // One clock for the whole board, so a request in flight is any panel's;
      // and it keeps the reader's own interval over the board's (D26 Q35).
      holding: () => this.rules.holdsTimer() || this.children.loading(),
      interval: () => this.rules.intervalInForce(),
      // And one moment a card on the tab shown moves on, the soonest.
      expiresAt: () => this.children.rolloverAt(this.onTab()),
      release: () => {
        this.values.stop();
        this.children.disposeAll();
      },
      // A restored draft may name panels this opening has not resolved yet,
      // so it goes through `load` exactly as an edit does.
      restored: draft => this.load(draft),
    });
    this.load(config, true);
  }

  get disposed(): boolean {
    return this.store.disposed;
  }

  /** See `ViewRuntime.refusedScopeFilter`; the store keeps it. */
  get refusedScopeFilter(): Issue[] {
    return this.store.refusedScopeFilter;
  }

  /** The snapshot the store holds; every command reads it and patches it back. */
  private get state(): DashboardRuntimeState {
    return this.store.state;
  }

  /**
   * A dashboard declares its own filters; there is no definition to ask.
   * Only the well-formed entries: a stored `fields` may hold something that
   * is no field, which admission reports, and an editor mapping fields by
   * name must not be the second place to find out.
   */
  get fields(): readonly FieldDefinition[] {
    return filtersOf(this.state.draft);
  }

  /**
   * Always `null`: a board takes no outer condition (D26 Q32). A host
   * narrows one filter by filter, through what it holds (`holdFilters`).
   */
  get scopeFilter(): FilterTree | null {
    return null;
  }

  getSnapshot(): DashboardRuntimeState {
    return this.store.getSnapshot();
  }

  subscribe(listener: () => void): () => void {
    return this.store.subscribe(listener);
  }

  optionSource(remote: string): OptionSource | null {
    return this.options.labels.sourceOf(remote);
  }

  /** See `ViewRuntime.labels`: the panels and the board read the one cache. */
  get labels(): ReferenceLabelReader {
    return this.options.labels;
  }

  /** What a text filter offers to pick from; see `FilterValues.candidatesOf`. */
  valueCandidates(name: string): ValueCandidateSource | null {
    return this.values.candidatesOf(name);
  }

  /**
   * Resolves once every reference the current config needs has been loaded or
   * found unreadable, so `open` can hand back a dashboard that is ready to
   * run rather than one that fills in a moment later.
   */
  async ready(): Promise<void> {
    await this.references.ready();
  }

  /**
   * The draft with `patch` over it, a member given as `undefined` taken
   * out (`overlaid`), as a data view's is. What building writes — the
   * panels, the tabs, the filters and the time grouping — is not taken
   * here (`outsideHistory`): each is written by its own command, one step
   * of the history, and an undo puts back the whole member a step changed,
   * so a list this changed underneath it would silently be put back too
   * (A-10). The rest — the fixed scope, a refresh interval — is.
   */
  edit(patch: Partial<DashboardViewConfig>): void {
    if (this.disposed) return;
    const draft = overlaid(this.state.draft, outsideHistory(patch));
    this.store.setState({
      draft,
      issues: this.admit(draft, this.state.scope),
      dirty: this.store.isDirty(draft, this.state.saved),
    });
  }

  /**
   * Promotes the draft and brings the panels in line with it.
   *
   * Only an error about the board itself refuses it (`blocksBoard`). A
   * panel in error is promoted with the rest and stays out on its own —
   * `sync` runs nothing for it and its issues say why — so one broken panel
   * cannot hold the global filter back from all the others.
   */
  apply(): void {
    if (this.disposed || blocksBoard(this.state.issues)) return;
    // Promotion and the panels that follow from it commit together, so a
    // subscriber is notified once and never sees the two disagree.
    this.sync({ applied: this.state.draft });
  }

  /**
   * Discards the edits and re-runs what was saved; see `RuntimeStore.revert`.
   * The history goes with them: there is nothing left to undo.
   */
  revert(): void {
    if (this.disposed) return;
    this.store.revert();
    this.store.setState({ history: this.edits.forget() });
  }

  /**
   * One clock for every panel; a referenced view's own interval is ignored.
   *
   * Like a data view's, this re-runs what was applied, so an invalid draft
   * does not block it: the children that exist are the ones `sync` admitted.
   */
  refresh(): void {
    this.rerun();
  }

  /**
   * Asks again for the views a panel could not read just now — one of a
   * definition registered since (D93) — without re-running the others.
   */
  retryReferences(): void {
    if (this.disposed) return;
    if (this.references.retryFailed(this.neededReferences()))
      this.store.setState({ resolving: true });
  }

  /** `refresh`, leaving out the panels `skip` names. */
  private rerun(skip?: (panel: DataViewRuntime) => boolean): void {
    if (this.disposed) return;
    // A view a panel still on the board could not read just now is asked for
    // again; views of removed panels are skipped (#9134).
    if (this.references.retryFailed(this.neededReferences()))
      this.store.setState({ resolving: true });
    // An anchored card's window was read off the clock at the last sync
    // (D39): 「昨日」 read again after midnight is another day, so the board
    // is brought in line first, as every other panel reads its relative
    // dates again when it runs.
    if (this.panelSync.anchored) this.sync();
    this.children.refresh(this.onTab(), skip);
  }

  /** The saved view ids the current draft or applied board still names. */
  private neededReferences(): ReadonlySet<string> {
    const ids = new Set<string>();
    for (const config of [this.state.draft, this.state.applied])
      for (const panel of panelsOf(config)) {
        const id = referencedInstance(panel);
        if (id !== undefined) ids.add(id);
      }
    return ids;
  }

  /** Whether a panel is on the tab shown. */
  private onTab(): (panelId: string) => boolean {
    const { panels, tab } = this.state;
    return id => panels.some(panel => panel.id === id && panel.tab === tab);
  }

  showTab(tabId: string | null): void {
    if (this.disposed) return;
    this.panelSync.request(tabId);
    // Before the first sync this only says where the board opens: nothing
    // has run yet, and the first sync starts on this tab rather than on the
    // first and then here.
    if (!this.panelSync.started) {
      this.store.setState({ tab: shownTab(this.state.applied, tabId) });
      return;
    }
    this.sync();
  }

  /**
   * One edit to the board, or one step of its history taken back or made
   * again, applied as a placement is: into the draft and into what is on
   * screen alike, and nothing else of either moves — a global filter still
   * being composed stays pending (D22 A: the panels run on the draft as it
   * is built; saving writes it, `revert` undoes it). A panel the edit adds
   * is loaded like any the draft names.
   *
   * A placement is a gesture that lands at once, like sorting a table, but
   * it is not an apply of the whole draft: going through `edit` + `apply`
   * would also run whatever else was waiting — a global filter the user was
   * still composing ran the moment they nudged a panel. So the layout is
   * written into both the draft and the applied config, the panels it
   * pushes with it, and nothing else in either moves.
   */
  private commit(
    edited: DashboardViewConfig,
    shown: DashboardViewConfig,
    history: EditHistoryState,
  ): void {
    // A step taken back may be one written before a reference had loaded.
    const draft = this.canonical(edited);
    const applied = this.canonical(shown);
    this.sync({
      draft,
      applied,
      issues: this.admit(draft, this.state.scope),
      dirty: this.store.isDirty(draft, this.state.saved),
      history,
    });
    this.load(draft);
  }

  /** This board to try edits on, none of which is put in force (`rehearsalOf`). */
  rehearsal(): BoardRehearsal {
    return boardRehearsal({
      state: this.state,
      edits: this.edits,
      canonical: this.canonical,
      filtersOn: config => this.values.on(config),
      definitionOf: panel => this.viewOf(panel)?.definition ?? null,
      awaitsDefinition: ({ owned, instanceId }) =>
        owned
          ? this.options.definitions(owned.definitionId) === null
          : this.references.awaitsDefinition(instanceId ?? ''),
    });
  }

  async preload(instanceId: string): Promise<void> {
    if (this.disposed) return;
    const loading = this.references.fetch(instanceId);
    if (!loading) return;
    this.store.setState({ resolving: true });
    await loading;
  }

  /**
   * Re-runs one panel — the retry a panel whose query failed offers. It is
   * the board's refresh narrowed to one child, so a panel that cannot run
   * has nothing to re-run and this does nothing for it.
   */
  refreshPanel(panelId: string): void {
    if (this.disposed) return;
    // A panel whose view could not be read asks for it again: its retry.
    const panel = this.state.panels.find(entry => entry.id === panelId);
    if (this.references.retry(referencedInstance(panel?.panel)))
      this.store.setState({ resolving: true });
    else this.children.runtimeOf(panelId)?.refresh();
  }

  protected patch(state: Partial<DashboardRuntimeState>): void {
    this.store.setState(state);
  }

  /**
   * Refuses any condition (D26 Q32): a board is narrowed filter by filter,
   * through what the host holds (`holdFilters`), never by a tree it would
   * have to map onto every panel. `null` is what it has, and is taken.
   */
  setScopeFilter(tree: FilterTree | null): Issue[] {
    if (this.disposed) return this.refusedScopeFilter;
    return this.store.refuse(
      tree ? [issue('dashboard.scope.unsupported', [])] : [],
    );
  }

  /** See `DashboardRuntime.handOver`. */
  handOver(panelId: string): HandOver | null {
    if (this.disposed) return null;
    return boardHandOver(panelId, this.state, {
      definitionId: this.definition.id,
      held: name => this.values.holds(name),
      kinds: this.kinds,
      anchor: panelId => this.panelSync.anchorOf(panelId),
    });
  }

  /**
   * What the draft would be judged as at another scope. Sharing a dashboard
   * widens who sees it, and a panel on a personal view would be blank for
   * them, so the target scope decides rather than the current one.
   */
  issuesAt(scope: ViewScope): Issue[] {
    return scope === this.state.scope
      ? this.state.issues
      : this.admit(this.state.draft, scope);
  }

  /**
   * A save is where the history starts again: the board is left as saved
   * (「完成」), and the next building begins from it.
   */
  markSaved(instance: ViewInstance): void {
    if (this.disposed) return;
    this.moveBaseline(instance);
    this.store.setState({ write: null, history: this.edits.forget() });
  }

  /**
   * The baseline as this board is read (`canonicalBoard`): a board stores
   * no time wire made from a view (D1), so what came back is read with them.
   */
  moveBaseline(stored: ViewInstance): void {
    if (this.disposed) return;
    const instance = canonicalSaved(stored, this.canonical) ?? stored;
    // A board moved to the other audience (设为共享／设为个人) is judged at
    // the audience it is in now: whether a panel's view is visible where
    // the board is depends on it (`coversScope`). Bring the panels in line
    // in the same change so their findings and children agree with the
    // board's own (#9132).
    const baseline = this.store.baseline(instance);
    if (instance.scope !== this.state.scope) {
      const issues = this.admit(this.state.draft, instance.scope);
      if (this.panelSync.started) this.sync({ ...baseline, issues });
      else this.store.setState({ ...baseline, issues });
      return;
    }
    this.store.setState(baseline);
  }

  /**
   * The board as the store now holds it, on screen — 「重新载入」 on a save
   * conflict, 放进仪表盘 on a board open and clean here (#9067). What is
   * adopted is what is shown: the draft and the applied board are the
   * stored config, written in one state with the panels brought in line
   * (`sync`), as `commit` writes an edit, so no subscriber sees a draft the
   * screen does not show. It is not an apply: a board the stored config
   * stops (`blocksBoard`) is shown with its panels, none running, and its
   * error above them, rather than leaving the board it replaced running
   * under it. Nothing is recorded: no step of the
   * history (it starts again), not dirty.
   */
  adoptSaved(stored: ViewInstance): void {
    if (this.disposed) return;
    const instance = canonicalSaved(stored, this.canonical) ?? stored;
    const draft = instance.config as DashboardViewConfig;
    // Leave `write` alone: `WriteLedger.settle` clears the resolved write on
    // reload, while an adopt from 放进仪表盘 must not wipe an unrelated
    // pending outcome the ledger still holds (#9133).
    this.sync({
      saved: instance,
      title: instance.title,
      scope: instance.scope,
      draft,
      applied: draft,
      issues: this.admit(draft, instance.scope),
      dirty: false,
      history: this.edits.forget(),
    });
    this.load(draft);
  }

  /** A board narrows nothing itself; each panel's view answers for its own. */
  unavailable(): Issue[] {
    return [];
  }

  /** See `unavailable`: nothing of the board's own to take out. */
  removeUnavailable(): void {}

  setWrite(write: WriteState | null): void {
    if (this.disposed) return;
    this.store.setState({ write });
  }

  dispose(): void {
    this.store.dispose();
  }

  /** The child runtime of one panel, for a host that drives a panel itself. */
  panelRuntime(panelId: string): DataViewRuntime | null {
    return this.children.runtimeOf(panelId);
  }

  /**
   * Admission of a config at a scope, against the references known: the
   * dashboard kernel's, then each analysis the board owns through the
   * analysis kernel (`ownedRefusals`), which the dashboard kernel may not
   * import. Only what `blocksBoard` reads — a finding no panel owns —
   * stops the board; everything under `['panels', i]` is that panel's. A
   * view whose read failed is said as that failure (`restate`).
   */
  private admit(config: DashboardViewConfig, scope: ViewScope): Issue[] {
    return admitBoard(config, scope, this.references.known, this.kinds, {
      limits: this.options.limits,
      definitions: this.options.definitions,
    }).map(found => this.references.restate(found));
  }

  /**
   * Starts loading the references a config needs; each one re-judges the
   * draft as it settles (`settled`). `awaited` says whether anyone waits on
   * the outcome — see `PanelReferenceLoads.load`.
   */
  private load(config: DashboardViewConfig, awaited = false): void {
    if (this.references.load(config, awaited))
      this.store.setState({ resolving: true });
  }

  /** A reference settled — loaded, unreadable or failed — so the draft is re-judged. */
  private settled(): void {
    if (this.disposed) return;
    const canonical = canonicalState(this.state, this.canonical, this.store);
    this.sync({
      ...canonical,
      issues: this.admit(canonical.draft ?? this.state.draft, this.state.scope),
      resolving: this.references.resolving,
    });
  }

  /** Brings the panels in line with what is applied; see `PanelSync.sync`. */
  private sync(patch: Partial<DashboardRuntimeState> = {}): void {
    this.panelSync.sync(patch);
  }

  /** The view a data panel shows, once there is one; see `panelView`. */
  private viewOf(panel: DataPanelSource, scope?: ViewScope): PanelView | null {
    return panelView(
      panel,
      id => this.references.get(id),
      this.options.definitions,
      scope ??
        // The board is read once before its store is made, at its own scope.
        (this.store as typeof this.store | undefined)?.getSnapshot().scope ??
        this.options.scope,
    );
  }

  /**
   * A child's findings change under a host that drives it through
   * `panelRuntime` — an edit, an apply — and nothing re-syncs the dashboard
   * for that. The panel's issues are rebuilt from what the last sync knew
   * and what the child says now, so a header marker is never a sync behind
   * the body it sits over. Mid-sync the array still holds the previous
   * child, if any, and the sync in progress reports for the new one.
   */
  private refreshPanelIssues(panelId: string): void {
    const panels = reissued(this.state.panels, this.children.get(panelId));
    if (panels) this.store.setState({ panels });
  }
}

/** A panel whose last query its source refused the reader for. */
function refusedTheReader(panel: DataViewRuntime): boolean {
  return isForbiddenQuery(panel.getSnapshot().query.error);
}
