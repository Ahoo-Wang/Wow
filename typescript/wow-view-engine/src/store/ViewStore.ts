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
  ViewAudience,
  ViewConfig,
  ViewInstance,
  ViewInstanceSummary,
  ViewPreferences,
} from '../model/index.js';
import type { ReadFreshness } from '../model/freshness.js';

/**
 * The only port a backend must satisfy. Its failure type is `ViewStoreError`
 * from `model`, so both sides of the port speak it.
 *
 * Eight methods, and two a store may leave out (`changeAudience`, and
 * `permissions`, whose absence intentionally treats standard view operations
 * as allowed while leaving tenant-wide `editSystem` and `editDatasetWording`
 * absent, which reads as `false` — #9930); two consistency rules: a write
 * carries the revision it expects, and a retry reuses its `requestId` so the
 * server can recognise the same intent.
 *
 * Authorization, visibility filtering and deduplication belong to the server,
 * which remains the authorization boundary regardless of whether `permissions`
 * is provided. `permissions` only drives UI affordances and early client-side
 * checks.
 */
export interface ViewStore {
  /**
   * The definition's views this user sees, as summaries, **in a fixed
   * order**: the backend's system views first, as it declares them, then
   * the shared views, then the user's personal ones, each audience oldest
   * first (the order they were created in; a view moved to the other
   * audience keeps its place by age there). With no preferences, the first
   * of the list is the view that opens by default (`resolveDefault`), so
   * every store answers the same one.
   *
   * A page at a time: the first without a `cursor`, each next one with the
   * `nextCursor` the page before answered, until that is `null`. The order
   * holds across pages. A store chooses its own page size; the engine reads
   * pages in turn until the end or `RuntimeLimits.maxListedViews`.
   */
  list(definitionId: string, options?: ViewListOptions): Promise<ViewListPage>;
  get(id: string, options?: ReadOptions): Promise<ViewInstance>;
  /**
   * Creates a view for the scope `input` names. `scope: 'system'` creates a
   * **stored system view** (D81) — what 「发布为系统视图」 and 另存为 send
   * when the host grants `editSystem` — and answers it with `stored: true`;
   * a store that keeps no system views refuses it (`FORBIDDEN` or
   * `INVALID`). Publishing is a copy: the view it was made from is not
   * touched. The engine never sends `stored` itself; the store sets it.
   *
   * The id it answers is never another view's, not even a deleted one's: the
   * boards that show a deleted view and the preferences keep naming it, and
   * would show the new view in its place.
   */
  create(
    input: Omit<ViewInstance, 'id' | 'revision'>,
    options: WriteOptions,
  ): Promise<ViewInstance>;
  save(
    id: string,
    config: ViewConfig,
    revision: string,
    options: WriteOptions,
  ): Promise<ViewInstance>;
  /**
   * Stores the title trimmed. A title blank once trimmed, or longer than
   * `MAX_VIEW_TITLE_LENGTH`, is refused as `INVALID` — so is one passed to
   * `create`, and a config of more than `MAX_VIEW_CONFIG_BYTES` passed to
   * `create` or `save`. The engine refuses both before sending; the store
   * keeps them for every other caller.
   */
  rename(
    id: string,
    title: string,
    revision: string,
    options: WriteOptions,
  ): Promise<ViewInstance>;
  delete(id: string, revision: string, options: WriteOptions): Promise<void>;
  getPreferences(
    definitionId: string,
    options?: ReadOptions,
  ): Promise<ViewPreferences>;
  setPreferences(
    definitionId: string,
    preferences: ViewPreferences,
    options: WriteOptions,
  ): Promise<ViewPreferences>;
  /**
   * Moves a view to the other audience in place (设为共享／设为个人, D18
   * item 10): the id stays, so a board that shows it keeps showing it.
   *
   * Optional: a store without it has no such entry in the manager, and the
   * engine refuses the command before anything is sent
   * (`view.changeAudience.unsupported`). One that has it keeps the rules of
   * every other instance write — the expected `revision` (`CONFLICT`
   * carrying `instance`), a replayed `requestId` answering the first
   * outcome, a system view refused (`FORBIDDEN`) — a stored one too: a
   * system view never moves audience — a missing one
   * `NOT_FOUND` — and two of its own:
   *
   * - **No change is no write.** Asked for the audience the view already
   *   has, it answers the view as it is, revision unmoved (after the
   *   revision check, so a stale one still conflicts).
   * - **A view a shared board shows stays shared.** Made personal, it would
   *   be blank on that board for every other reader, so the store refuses
   *   it as `INVALID` with **`boards`, those boards' titles** as stored (a
   *   title written as a key stays one): the engine says the refusal in
   *   its own words around them (`view.changeAudience.invalid.shared-boards`),
   *   so an adapter whose server answers with ids reads the titles. Only the
   *   store sees every board.
   *   Deleting such a view stays allowed (the panel alone breaks).
   */
  changeAudience?(
    id: string,
    audience: ViewAudience,
    revision: string,
    options: WriteOptions,
  ): Promise<ViewInstance>;
  /**
   * Synchronous, because the application fetched it before creating the engine.
   *
   * Optional by design (#9930): omitting `permissions` treats standard view
   * operations (`createPersonal`, `createShared`, `reorder`, `setDefault`, and
   * instance `save`, `rename`, `delete`, `changeAudience`) as allowed, while
   * leaving tenant-wide flags (`editSystem`, `editDatasetWording`) absent
   * (which reads as `false`). A store with `local: true` still disables both
   * `createShared` and audience moves, while omitting `changeAudience`
   * disables only audience moves (leaving `createShared` allowed). The server
   * remains the authorization boundary; this method only informs UI controls
   * and early client-side checks.
   */
  permissions?(definitionId: string): ViewPermissions;
  /**
   * Drops caller-scoped caches held by this store (such as remembered view
   * scopes, revisions, or retry routing) when who is calling changes
   * (`ViewEngine.forgetCaller`).
   */
  forgetCaller?(): void;
  /**
   * `true` when the views are kept where only this browser reads them — a
   * `MemoryViewStore` over a `localStorageSnapshot`, for a host with no view
   * store of its own. Nobody else sees a view kept so, so the engine shares
   * none: `createShared` and every `changeAudience` are refused whatever
   * `permissions` answers, a copy is saved without asking who it is for
   * and says it stays in this browser, and a saved view offers no link (its
   * address opens nothing elsewhere; a system view's still does). Absent is
   * a store others read too.
   */
  readonly local?: boolean;
}

/** What every read of a store takes: the signal that cancels it, and optional freshness reporting. */
export interface ReadOptions {
  readonly signal?: AbortSignal;
  /**
   * Called once per answered read with the store's reported freshness
   * (`current`, `rebuilding`, `behind`, or `unknown`), and never on a failure
   * or abort. A store that does not report freshness leaves it uncalled.
   */
  readonly onFreshness?: (freshness: ReadFreshness) => void;
}

/** One page of `ViewStore.list` to read. */
export interface ViewListOptions extends ReadOptions {
  /** The `nextCursor` of the page before; absent or `null` for the first. */
  readonly cursor?: string | null;
}

/** One page of a definition's views, in the port's order. */
export interface ViewListPage {
  items: ViewInstanceSummary[];
  /** The cursor of the next page, or `null` after the last. */
  nextCursor: string | null;
}

/**
 * One logical write. A retry after a timeout reuses the same `requestId` and
 * the same payload, which is what lets a server deduplicate it.
 */
export interface WriteOptions extends ReadOptions {
  readonly requestId: string;
}

/**
 * What the current user may do with one definition's views.
 *
 * When a `ViewStore` omits `permissions`, standard operations below default to
 * allowed (`ALLOW_ALL`) while tenant-wide elevated flags (`editSystem`,
 * `editDatasetWording`) stay absent, which reads as `false` (#9930). The
 * server remains the authorization boundary; these flags drive UI controls and
 * early client-side checks.
 */
export interface ViewPermissions {
  /**
   * Set by the engine from `ViewStore.local`, for a surface to say where a
   * view is kept; a store does not answer it.
   */
  local?: boolean;
  createPersonal: boolean;
  createShared: boolean;
  reorder: boolean;
  setDefault: boolean;
  /**
   * Whether this user edits the definition's **stored** system views
   * (`stored: true`) and creates new ones (`create({ scope: 'system' })`,
   * 「发布为系统视图」), D81. **Absent is false** — unlike everything else
   * here, where silence allows: a system view reaches every user, so only a
   * host that says so opens it, and a store without `permissions` does not.
   * When true, the `instance(id)` answer below applies to a stored system
   * view (save, rename, delete); a system view never moves audience, and
   * one declared in code or in the backend's configuration stays read-only.
   */
  editSystem?: boolean;
  /**
   * Whether this user edits the wording of the definition's dataset — its
   * title, record noun and field labels, order and hiding — in the view
   * manager (D91), where the dataset was registered with a store of wording.
   * **Absent is false**, as `editSystem`: the wording reaches every reader
   * of the tenant.
   */
  editDatasetWording?: boolean;
  instance(id: string): InstancePermissions;
}

export interface InstancePermissions {
  save: boolean;
  rename: boolean;
  delete: boolean;
  /**
   * Whether the view may be moved to the other audience. Absent reads as
   * allowed — silence is not a refusal, as with the rest — and moving it
   * also asks the create permission of the audience it goes to
   * (`createShared` to share it, `createPersonal` to take it back), and a
   * shared view's move, as its other writes, `createShared` too: only a
   * shared writer changes a shared view.
   */
  changeAudience?: boolean;
}

/**
 * An empty preference record, which is what an untouched definition has.
 * @experimental
 */
export function emptyPreferences(): ViewPreferences {
  return { order: [], defaultInstanceId: null, revision: '0' };
}
