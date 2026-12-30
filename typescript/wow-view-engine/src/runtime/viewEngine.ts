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
  Issue,
  RuntimeLimits,
  TextResolver,
  ViewAudience,
  ViewConfig,
  ViewDefinition,
  ViewInstance,
  ViewInstanceSummary,
  ViewPreferences,
} from '../model/index.js';
import type { FieldKindRegistry } from '../filter/index.js';
import type {
  ReadOptions,
  ViewPermissions,
  ViewStore,
} from '../store/ViewStore.js';
import type { RuntimeEnvironment } from './environment.js';
import type {
  ViewEngineOptions,
  ViewListing,
  ViewResource,
} from './viewEngineOptions.js';
import type { OptionSource } from './source.js';
import type {
  AnyViewRuntime,
  CreateInput,
  OpenOptions,
  RuntimeFor,
  SaveAsInput,
  ViewRuntime,
} from './viewRuntimeTypes.js';
import type { DatasetWordingEditor } from './datasetResources.js';
import {
  DashboardViewRuntime,
  type DashboardRuntime,
} from './dashboardRuntime.js';
import type { WriteState } from './write.js';
import type { ConflictChoice, WriteTarget } from './writeLedger.js';
import {
  clearDefinitions,
  initDefinitions,
  notifyDefinitions,
  tellCallerForgotten,
  type ViewChangeListener,
} from './viewChanges.js';
import { callerChangedAbort } from './lifetime.js';
import { resolveDefault } from './preferences.js';
import type { RecordAction } from './actions.js';
import { publishCopy } from './publish.js';
import {
  assembleEngine,
  listEngineViews,
  saveEngineRuntime,
  saveEngineRuntimeAs,
  type EngineInternals,
} from './viewEngineWiring.js';

/**
 * The registry and the command entry point: definitions in, runtimes and
 * writes out.
 *
 * What the commands stand on lives beside this file, one concern each: the
 * definition registry (`definitions.ts`), the permission checks
 * (`permissions.ts`), the preference cache (`preferences.ts`), the summary
 * cache (`summaries.ts`), the open views (`openRuntimes.ts`), how one runtime
 * is assembled (`runtimeFactory.ts`) and the write ledger
 * (`writeLedger.ts`). What is left here is the command surface itself:
 * admission, then one dispatch.
 *
 * Every write goes through one path, so the default UI and a hand-built one
 * behave the same, and every non-success outcome lands in the same three
 * recovery actions: `retryWrite`, `abandonWrite`, `resolveConflict`.
 *
 * A dashboard is opened by the same commands as a data view. What differs is
 * that it composes other instances, so the engine hands it the two things it
 * cannot reach itself: how to read a referenced instance, and how to build a
 * child runtime for it.
 *
 * What the host registered — the definitions, their sources, the words
 * their keys are said in — is held beside it (`resources.ts`), and the
 * members of the same names here hand on to it.
 *
 * Construct it; do not extend it.
 *
 * @sealed
 */
export class ViewEngine {
  /**
   * The host's store as the engine asks it: every call passed on, and every
   * failure told to the host once (`reportingStore`). A stored view is read
   * as the store holds it.
   */
  readonly store: ViewStore;
  readonly environment: RuntimeEnvironment;
  readonly kinds: FieldKindRegistry;
  readonly limits: RuntimeLimits;

  private readonly internals: EngineInternals;
  private readonly runner: EngineInternals['runner'];
  private readonly capabilities: EngineInternals['capabilities'];
  private readonly labels: EngineInternals['labels'];
  private _callerEpoch = 0;

  constructor(options: ViewEngineOptions) {
    this.internals = assembleEngine(options, definitionId =>
      this.preferences(definitionId),
    );
    this.store = this.internals.store;
    this.environment = this.internals.environment;
    this.kinds = this.internals.kinds;
    this.limits = this.internals.limits;
    this.runner = this.internals.runner;
    this.capabilities = this.internals.capabilities;
    this.labels = this.internals.labels;
    initDefinitions(this, this.internals.resources.definitions);
  }

  /**
   * Monotonic generation counter incremented every time {@link forgetCaller}
   * runs. Callers that snapshot state before confirmation can compare this
   * epoch at execution time to refuse stale operations after a user or space
   * switch.
   */
  get callerEpoch(): number {
    return this._callerEpoch;
  }

  /**
   * Every registered definition, by id, as it was declared: its keys
   * (`text(key)`) are said where they are shown (`useSay`, `say`).
   */
  get definitions(): ReadonlyMap<string, ViewDefinition> {
    return this.internals.resources.definitions;
  }

  /**
   * Adds a resource at run time, or replaces the one of its definition's
   * id (host-integration.md 3.2): a dataset published after the engine was
   * built, its definition derived from its descriptor (`defineDataset`).
   * It is judged and its findings told as the resources given at
   * construction are; views opened after this run on it, those already
   * open keep the definition they opened on until reopened. Every open
   * board is asked again for the views it could not read for want of a
   * definition: a board over datasets opens before their directory is
   * read, and its panels come back once each dataset registers.
   */
  register(resource: ViewResource): void {
    this.internals.resources.register(resource);
    notifyDefinitions(this, this.internals.resources.definitions);
    for (const runtime of this.internals.runtimes.all())
      if (runtime instanceof DashboardViewRuntime) runtime.retryReferences();
  }

  /**
   * Removes the resource of `definitionId`: a dataset retired, or one the
   * directory no longer lists. Views already open keep running on it;
   * opening another reports the definition as not found, as a saved view
   * of a resource never registered does. `false` when there was none.
   */
  unregister(definitionId: string): boolean {
    const removed = this.internals.resources.unregister(definitionId);
    if (removed) notifyDefinitions(this, this.internals.resources.definitions);
    return removed;
  }

  /**
   * Checks the words a Provider says the definitions' keys in: its
   * `messages`, in its `language` (host-integration.md 3.1). The Provider
   * calls this as they change; nothing is redrawn or rebuilt by it — the
   * keys are said where they are shown.
   *
   * The words set are checked on their own: a key they lack reads as
   * itself (`definition.text.unknown`), or in the words the engine started
   * with (`definition.text.fallback`) — a Chinese page showing an English
   * label is a gap too. A fallback is told only of words that say any of
   * the definitions' keys at all: words that say none (a Provider with no
   * catalogue of the definitions') leave them to the starting words, as
   * the host meant. Each key is told once per language, and again once
   * that language had it and lacks it again.
   */
  setText(text: TextResolver | undefined, language?: string): void {
    this.internals.resources.setText(text, language);
  }

  /**
   * The words the engine was built with for `key` (`ViewEngineOptions.text`),
   * or `undefined`: what a surface says a key in where its Provider's words
   * lack it.
   */
  startingWord(key: string): string | undefined {
    return this.internals.resources.startingWord(key);
  }

  /**
   * Whether a binding the host made (`bind`, host-integration.md 4) names a
   * registered definition. One that names none binds nothing — the routes,
   * the reading and the actions it carries would be lost without a word, a
   * misspelt id looking like a design — so it is told through `onIssue` as
   * `binding.definition.unknown`, once per id. A warning, not an error: a
   * binding may be meant for an engine nested further down (bindings pass
   * to inner hosts), or for a resource a feature flag left out, and a
   * binding that matches nothing breaks nothing. `ViewHost` asks this of
   * every binding it is given.
   *
   * Given the binding's `actions`, it also tells, once per id, of a binding
   * that marks several actions `primary` (`binding.action.primary-extra`, a
   * warning): only the first is drawn as the primary button, the others as
   * ordinary actions.
   */
  checkBinding(
    definitionId: string,
    actions?: readonly RecordAction[],
  ): boolean {
    return this.internals.resources.checkBinding(definitionId, actions);
  }

  /**
   * The editor of a dataset's wording, where its resource was registered
   * with one: what the view manager's wording tab reads and saves.
   */
  wordingOf(definitionId: string): DatasetWordingEditor | undefined {
    return this.internals.resources.wordingOf(definitionId);
  }

  /** The remote candidates of `reference` fields under `key` (`ViewEngineOptions.optionSource`). */
  optionSource(key: string): OptionSource {
    return this.internals.resources.optionSource(key);
  }

  /** What `validateDefinition` said about one definition, for a host to show. */
  definitionIssues(definitionId: string): Issue[] {
    return this.internals.registry.issues(definitionId);
  }

  permissions(definitionId: string): ViewPermissions {
    return this.internals.guard.of(definitionId);
  }

  /**
   * Code-declared system views first, then whatever the store holds. An id in
   * the reserved namespace is dropped and reported: only a definition may
   * declare one.
   */
  async list(
    definitionId: string,
    options: ReadOptions = {},
  ): Promise<ViewListing> {
    return listEngineViews(this.internals, definitionId, options);
  }

  /**
   * Told whenever a write changes what a definition's list holds — a view
   * created, saved, renamed or deleted, the ledger's retries and overwrites
   * included. Returns the way to stop listening.
   *
   * The engine is the one place that knows when a write lands, so it says so
   * rather than leaving every caller to remember (D15).
   */
  subscribe(listener: ViewChangeListener): () => void {
    return this.internals.changes.subscribe(listener);
  }

  async preferences(
    definitionId: string,
    options: ReadOptions = {},
  ): Promise<ViewPreferences> {
    return this.internals.preferenceCache.read(definitionId, options);
  }

  /**
   * The saved view `id` as a rename, a delete, a change of audience or an
   * add to a board reads it: an open view's baseline, else what the last
   * list read, else the store's answer — and a code-declared view as its
   * definition declares it. It opens nothing and runs no query. A read that
   * fails rejects with the store's error, and an id neither a definition
   * declares nor the store holds is `NOT_FOUND`.
   */
  instance(
    id: string,
    options: ReadOptions = {},
  ): Promise<ViewInstanceSummary> {
    return this.internals.writes.read(id, options);
  }

  /** Opens a saved view, or a code-declared one without touching the store. */
  async open(
    instanceId: string,
    options: OpenOptions = {},
  ): Promise<AnyViewRuntime> {
    return this.internals.opening.open(instanceId, options);
  }

  /**
   * An unsaved view. It carries a complete config from the start, produced by
   * `defaultRecordConfig`, `defaultAnalysisConfig` or `emptyDashboardConfig`,
   * and executes at once so the user sees data rather than an empty frame.
   *
   * No permission is asked here: nothing is written until the first save,
   * and `save` asks then. A reader who may create nothing still drills from
   * a chart into the records behind a bar — a view that is only looked at
   * costs the store nothing (H1).
   */
  create<C extends ViewConfig>(
    definitionId: string,
    input: CreateInput<C>,
  ): RuntimeFor<C> {
    return this.internals.opening.create(definitionId, input);
  }

  /** First save creates, later saves overwrite. Both need a clean draft. */
  async save(runtime: ViewRuntime): Promise<ViewInstance> {
    return saveEngineRuntime(this.internals, runtime);
  }

  /**
   * A copy under a new title and scope; the source runtime is untouched.
   * `scope: 'system'` makes it a stored system view, which needs
   * `editSystem` (D81).
   */
  async saveAs(
    runtime: ViewRuntime,
    input: SaveAsInput,
  ): Promise<ViewInstance> {
    return saveEngineRuntimeAs(this.internals, runtime, input);
  }

  /**
   * Saves a view a dashboard owns as a view of its own (「另存为视图」, D22 C)
   * and points the panel at it (`PanelViews`). A view the board does not
   * own, or a panel it lacks, is refused (`dashboard.panel.not-owned`).
   */
  saveOwnedView(
    dashboard: DashboardRuntime,
    panelId: string,
    input: SaveAsInput,
  ): Promise<ViewInstance> {
    return this.internals.panelViews.save(
      this.internals.runtimes.require(dashboard),
      panelId,
      'owned',
      input,
    );
  }

  /**
   * Copies the saved view a dashboard panel shows into another audience and
   * points the panel at the copy (「复制为共享视图并替换」, D22 B,
   * `PanelViews`): a shared board standing on someone's personal view is
   * blank for every other reader, and the copy is what they can open. A
   * panel showing no saved view this reader has open is refused
   * (`dashboard.panel.not-referenced`).
   */
  copyPanelView(
    dashboard: DashboardRuntime,
    panelId: string,
    input: SaveAsInput,
  ): Promise<ViewInstance> {
    return this.internals.panelViews.save(
      this.internals.runtimes.require(dashboard),
      panelId,
      'saved',
      input,
    );
  }

  /**
   * 「发布为系统视图」 (D81): a copy of the saved view `id`, as it is saved —
   * not the draft of an open one — under its own title, created as a stored
   * system view. The view it was made from is left as it is; the copy is
   * the one everyone sees, and the one an admin edits from then on.
   *
   * Asked before anything is sent: `editSystem` (`view.create.forbidden`),
   * and the config's size, as for any create. The manager offers it on
   * personal and shared rows only; a system view is published already.
   */
  publishAsSystem(id: string): Promise<ViewInstance> {
    const read = async () =>
      this.internals.runtimes.saved(id) ?? this.store.get(id);
    return publishCopy(this.internals.guard, this.internals.ledger, id, read);
  }

  /** Renaming carries no config, so a draft with errors does not block it. */
  rename(id: string, title: string): Promise<ViewInstance> {
    return this.internals.writes.rename(id, title);
  }

  /**
   * 设为共享／设为个人 (D18 item 10): the saved view moves to `audience` in
   * place, id kept, through the store's optional `changeAudience` — a store
   * without it is refused here (`view.changeAudience.unsupported`), and the
   * manager offers no such button. Like a rename it carries no config, so a
   * draft with errors does not block it, and every open view of the
   * instance moves to the new baseline.
   *
   * Asked before anything is sent: the instance permission and the create
   * permission of the audience it goes to (`instanceAbilities`). Asked for
   * the audience it already has, it answers the view as it is and writes
   * nothing.
   *
   * A board shared over a personal view is not refused, as a shared board's
   * save is not (`validateDashboard`, D22 B): the panel is blank for other
   * readers and says so (`dashboard.panel.scope-too-narrow`, a warning the
   * open board takes up as it moves). The one refusal between the two is the
   * store's: a view a shared board shows is not made personal (`INVALID`).
   */
  changeAudience(id: string, audience: ViewAudience): Promise<ViewInstance> {
    return this.internals.writes.changeAudience(id, audience);
  }

  /**
   * 放进仪表盘 (R2-98): the saved view `instanceId` as one more panel on the
   * saved board `boardId`, at the first free place of its first tab and at
   * the size such a view starts at (`addPanel`), written as a save of the
   * board in place — its permission, its revision, its outcome.
   *
   * Refused before anything is sent: a board this reader may not save, an
   * id that is no board, a board as full as admission lets it be
   * (`view.addToDashboard.full`), and a board open on this page with edits
   * not yet saved (`view.addToDashboard.unsaved`) — a save under it would
   * either take those edits or leave them over a baseline they were not
   * made on. A board open and unedited takes the new board as it lands.
   */
  addToDashboard(
    dashboardId: string,
    instanceId: string,
  ): Promise<ViewInstance> {
    return this.internals.writes.addToDashboard(dashboardId, instanceId);
  }

  delete(id: string): Promise<void> {
    return this.internals.writes.delete(id);
  }

  /** Submits the full visible order, with the revision it was read at. */
  async reorder(
    definitionId: string,
    order: string[],
  ): Promise<ViewPreferences> {
    return this.internals.preferenceCommands.reorder(definitionId, order);
  }

  async setDefault(
    definitionId: string,
    instanceId: string | null,
  ): Promise<ViewPreferences> {
    return this.internals.preferenceCommands.setDefault(
      definitionId,
      instanceId,
    );
  }

  /**
   * Whether this user's analyses of the definition run again on their own as
   * they are edited (D20 改了就跑). A personal preference like the order and
   * the default, kept beside them; no permission gates it, because it
   * changes nothing anyone else sees.
   */
  async setAutoRun(
    definitionId: string,
    autoRun: boolean,
  ): Promise<ViewPreferences> {
    return this.internals.preferenceCommands.setAutoRun(definitionId, autoRun);
  }

  /**
   * Remembers the tab this reader last read a dashboard on (D22 E), kept
   * with their other preferences for the board's definition and read back
   * by `open`. A convenience: it never rejects and never leaves an outcome
   * behind (`TabMemory`).
   */
  rememberTab(
    definitionId: string,
    instanceId: string,
    tabId: string,
  ): Promise<void> {
    return this.internals.tabs.remember(definitionId, instanceId, tabId);
  }

  /**
   * The effective default: an explicit id, else the stored one when it still
   * exists, else the first of the ordered list, which is usually the first
   * system view.
   */
  resolveDefault(
    summaries: readonly ViewInstanceSummary[],
    preferences: ViewPreferences,
    explicit?: string,
  ): string | null {
    return resolveDefault(summaries, preferences, explicit);
  }

  /** Writes still waiting for a decision, by handle id. */
  pendingWrites(): ReadonlyMap<string, WriteState> {
    return this.internals.ledger.pendingWrites();
  }

  /** Replays the original intent under its original `requestId`. */
  async retryWrite(
    target: WriteTarget,
  ): Promise<ViewInstance | ViewPreferences | void> {
    return this.internals.ledger.retryWrite(target);
  }

  /** Drops the outcome and keeps the draft; a later save is a new intent. */
  abandonWrite(target: WriteTarget): void {
    this.internals.ledger.abandonWrite(target);
  }

  /**
   * `reload` takes the server's state, losing the draft; `overwrite` replays
   * the original intent against the revision the conflict reported, which is a
   * new logical write and so takes a new `requestId`.
   */
  async resolveConflict(
    target: WriteTarget,
    choice: ConflictChoice,
  ): Promise<ViewInstance | ViewPreferences | void> {
    return this.internals.ledger.resolveConflict(target, choice);
  }

  /** Open runtimes, for a workbench that tracks its own tabs. */
  openRuntimes(): readonly ViewRuntime[] {
    return this.internals.runtimes.all();
  }

  /**
   * Closes one open view: disposes it and drops it from the registry.
   *
   * A caller that only calls `runtime.dispose()` leaves the engine holding a
   * dead runtime, which then answers `locate` with a revision nobody can write
   * against, so this is the way to let one go.
   */
  close(runtime: ViewRuntime): void {
    this.internals.runtimes.close(runtime);
  }

  /**
   * Forgets the names reference ids were read as: of one remote, or
   * of all; of some ids, or every one. The views on screen read the ids
   * again as they draw, so a host that renamed a customer calls this and
   * every view says the new name.
   */
  invalidateLabels(remote?: string, ids?: Iterable<string | number>): void {
    this.labels.invalidate(remote, ids);
  }

  /**
   * Forgets what was read and written for the caller so far: the lists and
   * preferences, the names of reference ids, every write not settled and its
   * draft's outcome; a source's description is asked again. A host that keeps one engine while who is asking changes
   * — another user signs in, the reader switches space — calls it at the
   * change, and draws its views anew (a `key` of the caller on each surface):
   * an open view holds the rows it read until it is closed. What is on its
   * way for the earlier caller lands in nothing — a view opening, an export
   * or a record read is called off — and a command of theirs that has sent
   * nothing yet is refused (`view.write.caller-changed`). A write already
   * sent is the store's to answer, so the same caller back at once may read
   * a list older than it.
   */
  forgetCaller(): void {
    this._callerEpoch += 1;
    this.internals.caller.renew(callerChangedAbort());
    this.runner.cancelAll();
    this.internals.ledger.forget();
    this.internals.tabs.forget();
    this.internals.preferenceCommands.forget();
    this.internals.preferenceCache.forget();
    this.internals.summaries.forget();
    this.labels.forget(callerChangedAbort());
    this.capabilities.forgetCaller();
    this.store.forgetCaller?.();
    tellCallerForgotten(this);
  }

  dispose(): void {
    this.internals.caller.renew(callerChangedAbort());
    this.internals.runtimes.disposeAll();
    this.runner.cancelAll();
    this.capabilities.dispose();
    // Nothing more will be written through it, so nothing more is announced:
    // a host that forgot to unsubscribe leaves no listener behind here.
    this.internals.changes.clear();
    clearDefinitions(this);
  }
}
