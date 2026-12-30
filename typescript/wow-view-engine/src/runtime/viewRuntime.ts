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

import { resultRollover } from './resultRollover.js';
import { readSaved, readState } from './storedConfig.js';
import { askLabels } from './labelIds.js';
import type { ReferenceLabels } from './referenceLabels.js';
import { dequal } from 'dequal';
import {
  type DataViewConfig,
  overlaid,
  type FieldDefinition,
  type FilterTree,
  type Issue,
  type RecordPageTarget,
  type RuntimeLimits,
  type ViewInstance,
} from '../model/index.js';
import {
  askedConfig,
  shedOnApply,
  type FieldKindRegistry,
} from '../filter/index.js';
import {
  admitScoped,
  NO_REFUSAL,
  scopeRefusal,
  withScopeFilter,
} from './scope.js';
import type { RuntimeEnvironment } from './environment.js';
import { queryFailureReporter, viewPlace } from './failure/failures.js';
import { hasError, RuntimeStore } from './runtimeStore.js';
import { AUTO_APPLY_DELAY_MS, autoApplyDue } from './autoApply.js';
import { sourceFailure, type SourceFailure } from './failure/sourceReason.js';
import {
  failedExecutionIssue,
  failedQuery,
  isForbiddenQuery,
} from './failure/queryFailure.js';
import { RefreshTimer } from './refreshTimer.js';
import {
  IDLE,
  misreadGroups,
  ScopeHold,
  scopeQueryPatch,
  shouldRunAfterRenarrow,
  syncHidesGroups,
} from './scopeHold.js';
import {
  isRequestSuperseded,
  RequestQueueFullError,
  type RequestRunner,
} from './requestRunner.js';
import type { OptionSource, ProjectedView } from './source.js';
import {
  executeDataConfig,
  validateDataConfig,
  type KernelContext,
} from './execute.js';
import {
  ValueCandidateSources,
  type ValueCandidateSource,
} from './valueCandidates.js';
import type { WriteState } from './write.js';
import { toIssue } from './failure/issues.js';
import { checksDescriptorAgain } from '../capabilities/index.js';
import {
  unavailableIssues,
  withoutUnavailable,
} from './failure/unavailable.js';
import type {
  DefinitionFor,
  ManagedViewRuntime,
  RuntimeCapabilities,
  ViewRuntimeOptions,
  ViewRuntimeState,
} from './viewRuntimeTypes.js';

/**
 * The runtime of a data view: an Analysis view as it is, and the shared
 * half of a Record view (`RecordDataViewRuntime`).
 *
 * It owns no persistence: saving is a command of `ViewEngine`, which calls
 * `markSaved` once the store has confirmed it.
 *
 * The store half of it — the snapshot, the subscribers, the refresh timer and
 * dirty-against-saved — is `RuntimeStore`, which the dashboard runtime holds
 * one of as well; what is left here is what it means to be a data view: ask,
 * run, land. What only a Record view has — a page, a selection, an export, a
 * record read whole — is its subclass's, reached through four hooks
 * (`startOver`, `pageNow`, `settle`, `holds`) rather than kind checks here.
 */
export class DataViewRuntime<
  C extends DataViewConfig = DataViewConfig,
> implements ManagedViewRuntime<C> {
  readonly id: string;
  readonly kind: C['kind'];
  readonly kinds: FieldKindRegistry;
  readonly environment: RuntimeEnvironment;

  protected readonly store: RuntimeStore<ViewRuntimeState<C>>;
  protected readonly context: KernelContext;
  private readonly runner: RequestRunner;
  /** See `ViewRuntime.labels`; the engine's one cache. */
  readonly labels: ReferenceLabels;
  /** The names the result on screen asked for. */
  private labelReads?: AbortController;
  private readonly autoRefresh: boolean;
  /** What the source admits, followed while open; see `renarrow`. */
  private readonly capabilities: RuntimeCapabilities | undefined;
  private readonly stopFollowing: () => void;
  /**
   * Why the definition cannot run at all under the source's current
   * descriptor, said at the head of every admission until it changes again.
   */
  private refusal: Issue | null = null;
  /** Whether a host lets the view refresh itself (`setAutoRefresh`). */
  private refreshing = true;
  /** The one timer behind 「改了就跑」, stopped whenever nothing is due. */
  private readonly autoTimer: RefreshTimer;
  private readonly candidates: ValueCandidateSources;

  private injectedScope: FilterTree | null = null;
  /** The scope it was opened on and cannot take, asking nothing meanwhile. */
  readonly hold: ScopeHold;
  /**
   * Whether `applied` merged with the scope passed admission. `apply` and
   * `setScopeFilter` only promote what did, so this is false only for the
   * config a runtime opened on, and it keeps `refresh` and `page` from running
   * what `apply` would refuse.
   */
  protected appliedAdmitted: boolean;
  private requestSeq = 0;

  constructor(options: ViewRuntimeOptions<C>) {
    this.id = options.id;
    this.kind = options.config.kind;
    this.kinds = options.kinds;
    this.labels = options.labels;
    this.runner = options.runner;
    this.environment = options.environment;
    this.autoRefresh = options.autoRefresh ?? true;
    this.capabilities = options.capabilities;
    this.autoTimer = new RefreshTimer(options.environment, () => this.apply());
    this.context = {
      definition: options.definition,
      kinds: options.kinds,
      limits: options.limits,
      environment: options.environment,
      source: options.source,
      queryFailed: queryFailureReporter(options.environment, () =>
        viewPlace(this),
      ),
    };
    this.candidates = new ValueCandidateSources(
      this.context,
      () => this.injectedScope,
    );

    const saved = options.saved ?? null;
    // An injected condition is in force from the first query, so it is
    // admitted with the config rather than after it. Without this, a host
    // that scopes a view to one customer would have its opening query go
    // out unscoped. What the definition refuses, though, is the host's
    // condition and not this view's defect, so it is left out rather than
    // written into the view's issues: the view is held (`hold`) and
    // `refusedScopeFilter` says which condition did not take — the same answer a
    // scope refused later gets, said in the same words.
    const wanted = options.scopeFilter ?? null;
    const own = this.admit(options.config, null);
    const merged = wanted === null ? own : this.admit(options.config, wanted);
    const refusedScopeFilter = scopeRefusal(own, merged);
    const refused = refusedScopeFilter.length > 0;
    this.injectedScope = refused ? null : wanted;
    this.hold = new ScopeHold(refused ? wanted : null, () => this.fields);
    const issues = refused ? own : merged;
    this.appliedAdmitted = !hasError(issues);
    this.store = new RuntimeStore<ViewRuntimeState<C>>({
      state: {
        saved,
        title: options.title,
        scope: options.scope,
        draft: options.config,
        applied: options.config,
        issues,
        dirty: saved === null,
        query: this.hold.query(hasError(issues)),
        result: null,
        selection: [],
        write: null,
        editing: false,
        autoApply: false,
        nextRefreshAt: null,
      },
      environment: options.environment,
      refusedScopeFilter,
      admit: draft => this.admit(draft),
      apply: () => this.apply(),
      refresh: () => this.refresh(),
      asked: config => askedConfig(config, this.fields, this.kinds),
      // A panel inside a dashboard is timed by the board, so it holds its own
      // timer for good; otherwise it is held while its one request is in
      // flight, and for whatever reason of its own the kind has (`holds`).
      holding: () =>
        !this.autoRefresh ||
        this.hold.refused !== null ||
        !this.refreshing ||
        this.state.query.status === 'loading' ||
        // Refused the reader: asking again on a clock would only be refused
        // again, and told to the host each time. A press of refresh, or an
        // apply, still asks.
        isForbiddenQuery(this.state.query.error) ||
        this.holds(),
      release: () => this.runner.cancel(this.id),
      // A panel inside a dashboard is asked again by the board, which reads
      // this for each panel on screen (`rolloverAt`).
      expiresAt: () => (this.autoRefresh ? this.rolloverAt() : null),
    });
    this.stopFollowing =
      options.capabilities?.watch(() => this.renarrow()) ?? (() => {});
  }

  /**
   * When the answer on screen stops being true of its own accord: a metric
   * card over a trend skipped the period under way when it was asked, and
   * that period has ended by then (`periodRollover`). The chart read is the
   * draft's — how the rows are looked at is the draft's to say (D20) — over
   * the config that ran them. `null` for anything else.
   */
  rolloverAt(): number | null {
    return resultRollover(this.state, this.environment.timeZone);
  }

  /** The definition in force: the declared one as the source narrows it now. */
  get definition(): DefinitionFor<C> {
    // `C extends DataViewConfig` makes `DefinitionFor<C>` a data definition,
    // which the compiler cannot prove while `C` is still a parameter.
    return this.context.definition as DefinitionFor<C>;
  }

  /** The budgets in force: the host's, and the source's where it says them. */
  get limits(): RuntimeLimits {
    return this.context.limits;
  }

  get disposed(): boolean {
    return this.store.disposed;
  }

  /** See `ViewRuntime.refusedScopeFilter`; the store keeps it. */
  get refusedScopeFilter(): Issue[] {
    return this.store.refusedScopeFilter;
  }

  /** The snapshot the store holds; every command reads it and patches it back. */
  protected get state(): ViewRuntimeState<C> {
    return this.store.state;
  }

  get fields(): readonly FieldDefinition[] {
    return this.context.definition.fields;
  }

  /** The injected condition in force; see `ViewRuntime.scopeFilter`. */
  get scopeFilter(): FilterTree | null {
    return this.injectedScope;
  }

  getSnapshot(): ViewRuntimeState<C> {
    return this.store.getSnapshot();
  }

  subscribe(listener: () => void): () => void {
    return this.store.subscribe(listener);
  }

  optionSource(remote: string): OptionSource | null {
    return this.labels.sourceOf(remote);
  }

  valueCandidates(field: string): ValueCandidateSource | null {
    return this.hold.refused ? null : this.candidates.of(field);
  }

  edit(patch: Partial<C>): void {
    if (this.disposed) return;
    // A member given as `undefined` is taken out (`overlaid`): an editor
    // that took the last entry out of an optional list left the view
    // unsaved for the rest of the session otherwise, `dirty` being an
    // equality against the saved config.
    this.store.setState(this.drafted(overlaid(this.state.draft, patch)));
    this.syncAutoApply();
  }

  /** `draft` as the draft on screen: admitted, and compared with the saved view. */
  private drafted(draft: C): Partial<ViewRuntimeState<C>> {
    return {
      draft,
      issues: this.admit(draft),
      dirty: this.store.isDirty(draft, this.state.saved),
    };
  }

  apply(only?: { filter: FilterTree }): void {
    if (this.disposed) return;
    const asked = only ? { ...this.state.applied, ...only } : this.state.draft;
    if (hasError(only ? this.admit(asked) : this.state.issues)) return;
    this.appliedAdmitted = true;
    this.autoTimer.stop();
    // A removal's wrapper around a lone `or` goes from both trees, in the
    // same change, so the draft still equals what is in force (#7992).
    const { applied, draft, saved } = this.state;
    const shed = shedOnApply(applied, asked, draft, saved?.config, this);
    const next = shed?.inForce ?? asked;
    // A config the rows on screen already answer lands with no fetch
    // (`restyle`); what still waits keeps its own timer (`syncAutoApply`).
    const restyle = this.restyle(next);
    const over = restyle ? {} : this.startOver();
    const drafted = shed && this.drafted(shed.draft);
    this.store.setState({ applied: next, ...drafted, ...over });
    if (this.hold.refused) this.setScopeFilter(this.hold.refused);
    else if (restyle) restyle();
    else this.execute();
    if (only) this.syncAutoApply();
  }

  /**
   * How `draft` lands when it changes only how the rows on screen are drawn,
   * or `null` when it is a new question and runs whole. A Record view
   * answers for its columns and its summary row (`restyledOnly`); an
   * analysis has nothing of the kind.
   */
  protected restyle(draft: C): (() => void) | null {
    void draft;
    return null;
  }

  /** Discards the edits and re-runs what was saved; see `RuntimeStore.revert`. */
  revert(): void {
    this.store.revert();
    this.syncAutoApply();
  }

  setAutoApply(on: boolean): void {
    if (this.disposed || this.state.autoApply === on) return;
    this.store.setState({ autoApply: on });
    this.syncAutoApply();
  }

  /**
   * Arms the auto-apply timer while the draft is due to run on its own and
   * stops it otherwise. Re-arming on every edit is what merges a burst of
   * edits into one query: the timer restarts from the last one.
   */
  private syncAutoApply(): void {
    if (this.disposed || !autoApplyDue(this.state)) {
      this.autoTimer.stop();
      return;
    }
    this.autoTimer.stop();
    this.autoTimer.sync(AUTO_APPLY_DELAY_MS);
  }

  /**
   * Re-runs what was applied, which was admitted before it ran. An invalid
   * draft therefore does not block it: the editor may be mid-edit and wrong,
   * while the results on screen answer a question that was legal when asked.
   * Auto-refresh still pauses on an invalid draft — it is one of the reasons
   * `syncTimer` below holds the timer — but a user pressing Refresh has asked
   * for exactly this.
   */
  refresh(): void {
    if (this.disposed || !this.appliedAdmitted) return;
    // A refresh is a moment to check what the source admits; a descriptor
    // younger than its maximum age is left alone, so the timer's refreshes
    // cost nothing here (capabilities.md 6).
    this.capabilities?.revalidate();
    // The values a condition is offered are the data's, and a refresh is
    // the data read again: offering them from before it would list values
    // the rows no longer hold, with counts they no longer have.
    this.candidates.reset();
    // A refresh reads the page the reader is on again — the timer's, the
    // button's and the one a command asks for after writing alike: sending
    // them to the first page lost their place in a list they were working
    // through. The selection keeps whatever rows survive.
    this.execute();
  }

  setEditing(active: boolean): void {
    if (this.disposed || this.state.editing === active) return;
    this.store.setState({ editing: active });
  }

  setAutoRefresh(on: boolean): void {
    if (this.disposed || this.refreshing === on) return;
    this.refreshing = on;
    this.store.retime();
  }

  setScopeFilter(tree: FilterTree | null): Issue[] {
    if (this.disposed) return this.refusedScopeFilter;
    const held = this.hold.refused !== null;
    // Re-injecting the same condition changes nothing, and a dashboard does
    // exactly that whenever a layout edit is applied. What is asked for is
    // what is in force, so nothing stands refused either.
    if (!held && dequal(tree ?? null, this.injectedScope))
      return this.store.refuse(NO_REFUSAL);
    const own = this.admit(this.state.applied, null);
    const merged = this.admit(this.state.applied, tree);
    // An injected condition is admitted exactly like a user's own — but only
    // what it alone breaks keeps it out. A view already waiting to be fixed
    // is not fixed by refusing the host's condition too.
    if (this.store.refuse(scopeRefusal(own, merged)).length > 0) {
      const query = held && this.hold.again(tree, hasError(own), this.state);
      if (query) this.store.setState({ query });
      return this.refusedScopeFilter;
    }

    this.injectedScope = tree ?? null;
    this.hold.refused = null;
    this.candidates.reset();
    this.appliedAdmitted = !hasError(merged);
    // The draft is judged with the scope too, so its issues move with it.
    this.store.setState({
      issues: this.admit(this.state.draft),
      ...this.startOver(),
      ...scopeQueryPatch(this.appliedAdmitted, held),
    });
    if (this.appliedAdmitted) this.execute();
    else {
      this.runner.cancel(this.id);
      this.labelReads?.abort();
    }
    return this.refusedScopeFilter;
  }

  /** A record or an analysis config means the same thing in every scope. */
  issuesAt(): Issue[] {
    return this.state.issues;
  }

  /** Called by `ViewEngine` once a write has been confirmed by the store. */
  markSaved(instance: ViewInstance): void {
    if (this.disposed) return;
    this.moveBaseline(instance);
    this.store.setState({ write: null });
  }

  moveBaseline(stored: ViewInstance): void {
    if (this.disposed) return;
    // Read as opening reads it: under the paths aliases rename (#3519, #9131).
    const instance = readSaved(stored, this.context.definition, this.kinds);
    this.store.setState(this.store.baseline(instance));
  }

  /**
   * Replaces the draft with the store's state, used by "reload" on a
   * conflict, read as opening reads it (`readSaved`). The adopted draft
   * lands as an edit to it would (#9067, `syncAutoApply`): with 改了就跑 on
   * a changed question that admits runs, and one refused keeps the one
   * applied, as `revert` does; a changed range, a record view and 改了就跑
   * off wait for Apply, which the 正在显示 band and the Apply dot say.
   */
  adoptSaved(stored: ViewInstance): void {
    if (this.disposed) return;
    // Read as opening reads it: under the paths aliases rename (#3519).
    // Leave `write` alone: `WriteLedger.settle` clears the resolved write on
    // reload without clobbering an unrelated pending write (#9133).
    const instance = readSaved(stored, this.context.definition, this.kinds);
    const draft = instance.config as C;
    this.store.setState({
      saved: instance,
      title: instance.title,
      scope: instance.scope,
      draft,
      issues: this.admit(draft),
      dirty: false,
    });
    this.syncAutoApply();
  }

  /** Called by `ViewEngine` with the outcome of a write it dispatched. */
  setWrite(write: WriteState | null): void {
    if (this.disposed) return;
    this.store.setState({ write });
  }

  dispose(): void {
    this.labelReads?.abort();
    this.stopFollowing();
    this.autoTimer.stop();
    this.candidates.reset();
    this.store.dispose();
  }

  /** See `ViewRuntime.unavailable`. */
  unavailable(): Issue[] {
    const declared = this.capabilities?.declared;
    if (!declared || declared === this.context.definition) return [];
    return this.unavailableOf(this.state.draft, this.state.issues);
  }

  /** See `ViewRuntime.removeUnavailable`. */
  removeUnavailable(): void {
    if (this.disposed) return;
    const draft = withoutUnavailable(this.state.draft, config =>
      this.unavailableOf(config),
    );
    if (draft === this.state.draft) return;
    this.store.setState(this.drafted(draft));
    this.syncAutoApply();
  }

  /**
   * Takes the source's current descriptor: the definition and the limits
   * narrowed again, the draft and the applied config judged again. A config
   * still admitted keeps its result on screen — only what the editors offer
   * moves, but for an analysis whose missing groups now read otherwise
   * (`misreadGroups`), which is asked again; one that is not waits to be
   * fixed like any error, and nothing more is sent for it (capabilities.md
   * 6「版本变了」, Q2). Refused whole, it still says which groups are hidden.
   */
  private renarrow(): void {
    if (this.disposed || !this.capabilities) return;
    const before = this.context.definition;
    try {
      const { definition, limits } = this.capabilities.effective();
      this.refusal = null;
      this.context.definition = definition;
      this.context.limits = limits;
      // Read under paths a new narrowing renames aliases to (#3519).
      const patch = readState(this.state, definition.narrowing?.renamed ?? {});
      if (patch) this.store.setState(patch);
    } catch (error) {
      this.refusal = toIssue(error, 'view.definition.invalid');
      const now = this.capabilities.inForce?.();
      this.context.definition = syncHidesGroups(this.context.definition, now);
    }
    this.candidates.reset();
    const misread = misreadGroups(before, this.context.definition, this.state);
    if (misread) this.runner.cancel(this.id);
    const ran = this.appliedAdmitted && !misread;
    this.appliedAdmitted = !hasError(this.admit(this.state.applied));
    this.store.setState({ issues: this.admit(this.state.draft), ...misread });
    this.store.retime();
    if (this.hold.refused) this.setScopeFilter(this.hold.refused);
    else if (shouldRunAfterRenarrow(ran, this.appliedAdmitted, this.state))
      this.execute();
  }

  private unavailableOf(draft: C, issues = this.admit(draft)): Issue[] {
    const declared = this.capabilities?.declared;
    if (!declared) return [];
    const scoped = withScopeFilter(draft, this.injectedScope);
    return unavailableIssues(
      issues,
      validateDataConfig({ ...this.context, definition: declared }, scoped),
    );
  }

  /**
   * What a new question starts from, merged into the state it is put in
   * force with — by `apply`, and by a new injected scope. An analysis has
   * nothing to reset; a Record view goes back to its first page and lets
   * its selection go.
   */
  protected startOver(): Partial<ViewRuntimeState<C>> {
    return {};
  }

  /** The page a query asks for; an analysis has none. */
  protected pageNow(): RecordPageTarget | undefined {
    return undefined;
  }

  /**
   * What else a landed answer changes, or `null` to ask again instead — a
   * Record view whose page the result shrank out from under asks for the
   * last page there is.
   */
  protected settle(data: ProjectedView): Partial<ViewRuntimeState<C>> | null {
    void data;
    return {};
  }

  /**
   * What a landed answer answers: by default the config it was asked on. A
   * kind whose rows can be redrawn while a quiet request is out puts the
   * answer on what is drawn now instead (a Record view's lane page that
   * lands after a redraw, #6909).
   */
  protected landOn(landed: { config: C; own: C; data: ProjectedView }): {
    config: C;
    own: C;
    data: ProjectedView;
  } {
    return landed;
  }

  /** A reason of the kind's own to hold the refresh timer. */
  protected holds(): boolean {
    return false;
  }

  /**
   * Admission of a config together with the scope it would run under. Every
   * judgement in this class goes through here, so the draft, the applied
   * config and an injected condition are all held to one rule.
   */
  protected admit(
    config: C,
    scope: FilterTree | null = this.injectedScope,
  ): Issue[] {
    const found = admitScoped(this.context, config, scope);
    return this.refusal ? [this.refusal, ...found] : found;
  }

  protected execute(
    options: {
      /** When the question was first asked, for a page asked again. */
      askedAt?: number;
      /**
       * What is fetched, when it is less than the whole config: the summary
       * row alone over the rows on screen (`restyle`). The whole query when
       * left out.
       */
      fetch?: (
        config: C,
        controller: AbortController,
      ) => Promise<ProjectedView>;
      /**
       * Asked without the query turning `loading`: the rows on screen stay the
       * answer while the rest arrives, so nothing says 「正在查询」 over them
       * or draws the table as waiting (the summary row alone, `restyle`).
       */
      quiet?: boolean;
    } = {},
  ): void {
    if (this.hold.refused)
      return this.store.setState({ query: this.hold.query() });
    const askedAt = options.askedAt ?? this.environment.now().getTime();
    // Both halves travel with the request: what ran, and the view's own
    // config it was merged from. `applied` may move on before the answer
    // arrives, and a summary reading it would describe another question.
    const own = this.state.applied;
    const config = withScopeFilter(own, this.injectedScope);
    const requestId = `${this.id}:${(this.requestSeq += 1)}`;
    const status = options.quiet ? 'success' : 'loading';
    this.store.setState({ query: { status, requestId } });

    this.runner
      .run(this.id, controller =>
        options.fetch
          ? options.fetch(config, controller)
          : executeDataConfig(this.context, config, this.pageNow(), controller),
      )
      .then(
        data => this.onSuccess(requestId, config, own, data, askedAt),
        error => this.onFailure(requestId, own, config, error),
      );
  }

  private onSuccess(
    requestId: string,
    config: C,
    own: C,
    data: ProjectedView,
    askedAt: number,
  ): void {
    if (!this.isCurrent(requestId)) return;
    const landed = this.landOn({ config, own, data });
    const settled = this.settle(landed.data);
    if (settled === null) return this.execute({ askedAt });
    const receivedAt = this.environment.now().getTime();
    const elapsedMs = Math.max(0, receivedAt - askedAt);
    const result = { ...landed, receivedAt, elapsedMs };
    this.store.setState({
      query: { status: 'success', requestId },
      result,
      ...settled,
    });
    this.labelReads = askLabels(this, result, this.labelReads);
  }

  private onFailure(
    requestId: string,
    own: C,
    config: C,
    error: unknown,
  ): void {
    // A superseded request is the normal outcome of typing; it is not an error.
    if (!this.isCurrent(requestId)) return;
    if (isRequestSuperseded(error)) return this.store.setState({ query: IDLE });
    if (error instanceof RequestQueueFullError)
      return this.failed(requestId, own, config, error);
    // The query stays in flight until the body is read, and a newer
    // request that started meanwhile wins. A kind may take the failure
    // back first (`recovers`): then nobody is told of it.
    void sourceFailure(error).then(failure => {
      // A refusal for a capability the descriptor admitted: the descriptor
      // may be behind, so it is checked again now (C5). A new version
      // narrows this view like any other (`renarrow`), and what it asked
      // with then waits to be fixed (Q2); the refusal is said either way,
      // at the condition its path names.
      if (this.capabilities && checksDescriptorAgain(failure.violation?.code))
        void this.capabilities.recheck(failure.violation?.code);
      if (!this.isCurrent(requestId)) return;
      if (this.recovers(failure)) {
        this.execute();
        return;
      }
      this.failed(requestId, own, config, error);
    });
  }

  private failed(requestId: string, own: C, config: C, error: unknown): void {
    // Told once, of a failure that was current when it landed: the host
    // hears of no request that had already been replaced. The report waits
    // for the body the source answered with, so it can say which rule a Wow
    // service said the query broke (D40); the Issue reads the same body.
    void this.context.queryFailed('query', error);
    const { definition } = this.context;
    void failedExecutionIssue(error, definition, own.filter).then(issue => {
      if (!this.isCurrent(requestId)) return;
      const query = failedQuery(issue, requestId, this.state.result, config);
      this.store.setState({ query });
    });
  }

  /**
   * Whether a kind takes a failure back and asks again instead: a Record
   * view whose cursor the source no longer reads starts over from the
   * first page, once. Nothing else does.
   */
  protected recovers(failure: SourceFailure): boolean {
    void failure;
    return false;
  }

  private isCurrent(requestId: string): boolean {
    return !this.disposed && this.state.query.requestId === requestId;
  }
}
