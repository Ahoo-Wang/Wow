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

import {
  audienceOf,
  isSystemScope,
  toSummary,
  ViewStoreError,
  type ViewAudience,
  type ViewConfig,
  type ViewInstance,
  type ViewPreferences,
} from '../model/index.js';
import {
  abortRefusal,
  AUDIENCE_RANK,
  checkSeeds,
  configRefusal,
  definitionRefusal,
  isConfigObject,
  nextRevision,
  normalizePreferences,
  preferencesRefusal,
  preferencesRevisionRefusal,
  reservedRefusal,
  readCursor,
  reasonOf,
  rememberOutcome,
  revisionRefusal,
  samePreferences,
  shows,
  titleRefusal,
  unservedRefusal,
} from './memoryViewRules.js';
import {
  type ReadOptions,
  type ViewListOptions,
  type ViewListPage,
  type ViewPermissions,
  type ViewStore,
  type WriteOptions,
  emptyPreferences,
} from './ViewStore.js';

/** The views one page of `MemoryViewStore.list` answers by default. */
const DEFAULT_PAGE_SIZE = 100;

export interface MemoryViewStoreOptions {
  instances?: ViewInstance[];
  preferences?: Record<string, ViewPreferences>;
  permissions?: (definitionId: string) => ViewPermissions;
  /** Lets an example keep its data across reloads; not a second store. */
  snapshot?: MemorySnapshot;
  /**
   * The views are this browser's alone (`ViewStore.local`) — a
   * `localStorageSnapshot` kept for a host with no view store: nothing is
   * shared, and the surfaces say a view stays here.
   */
  local?: boolean;
  /**
   * The views one page of `list` answers; 100 when left out. A test sets it
   * low to read a list across pages, as a server's own page size makes it.
   */
  pageSize?: number;
}

/**
 * Where a `MemoryViewStore` keeps its state between page loads: the whole
 * state, read and written as one document, synchronously.
 *
 * The store reads it when it is made, again before every write, and again
 * whenever `subscribe` says another writer changed it, so every write is
 * checked against what is stored now rather than what this store last saw
 * (see `MemoryViewStore`). Once `load` returns stored state, constructor seeds
 * are ignored on reload; `undefined` keeps what the store was constructed with.
 *
 * `save` throws when the state could not be kept — storage full, blocked,
 * refused. The store then undoes the write in memory and rejects it with a
 * `ViewStoreError` (`UNAVAILABLE`), so nobody is told a view was saved that
 * the next page load will not have.
 */
export interface MemorySnapshot {
  load(): MemoryState | undefined;
  save(state: MemoryState): void;
  /** Tells the store that another writer changed the state; answers the unsubscribe. */
  subscribe?(listener: () => void): () => void;
}

/**
 * What a `MemoryViewStore` holds and a snapshot saves: the instances and each
 * definition's preferences.
 */
export interface MemoryState {
  instances: ViewInstance[];
  preferences: Record<string, ViewPreferences>;
}

/**
 * The one implementation this package ships: a synchronous map behind the
 * port, for tests, examples and query-only use.
 *
 * It keeps the two consistency rules honest rather than convenient. A write
 * with a stale revision conflicts, and a replayed `requestId` returns the
 * first outcome instead of writing twice, so code written against it behaves
 * the same against a real backend — as do the port's list order, the
 * server's checks of a definition id, a title, a config and preferences,
 * a list cursor it did not issue, which it refuses as the server does
 * (`INVALID`), a revision it did not issue (`INVALID`: a personal or shared
 * view's and a preferences revision are counts, `'0'`, `'1'`, …, and a
 * seed at another is refused with a `RangeError`; a stored system view's
 * is opaque, as the service's hash is), and a write that changes nothing (a rename to the title the
 * view has, preferences as they are stored), which it answers as it is,
 * no revision spent, as the server records no event for it. A call whose
 * signal is already aborted does nothing, a replayed request id included,
 * and is refused as `UNAVAILABLE`, as `WowViewStore` refuses one its fetch
 * never sent. What `WowViewStore` refuses before it sends comes first, as
 * it does: a list cursor or a preferences revision it did not issue
 * (`INVALID`), and an id the service never issues (`NOT_FOUND`: `system:…`,
 * empty, `.` or `..`).
 *
 * System views come two ways (D81). One seeded with `scope: 'system'` and
 * no `stored` is a configured one, as the backend's configuration serves
 * it: every write to it is refused (`FORBIDDEN`). One created with
 * `scope: 'system'` — 「发布为系统视图」 — or seeded with `stored: true` is
 * a stored one: saved, renamed and deleted like a shared view, never moved
 * to another audience (`FORBIDDEN`). Like the server, the store asks no
 * permission of its own; `editSystem` is the host's to grant and the
 * engine's to ask.
 *
 * With a snapshot, several stores may share one stored state — two tabs over
 * one `localStorage`. The rule between them is the backend's: **re-read, then
 * compare revisions, one instance (or one definition's preferences) at a
 * time.** Before every write the store reloads the stored state, so a write
 * merges into what the other writer left — a board created in one tab
 * survives a reorder in the other, and ids never collide — and a write whose
 * `revision` the other writer has already moved past is refused as
 * `CONFLICT`, carrying what is stored, as any stale write is. Nothing is ever
 * overwritten because this store's copy was old. A write the snapshot could
 * not keep is undone and rejected as `UNAVAILABLE`: it did not land, so a
 * retry under the same `requestId` is safe.
 */
export class MemoryViewStore implements ViewStore {
  private readonly instances = new Map<string, ViewInstance>();
  private readonly preferences = new Map<string, ViewPreferences>();
  /** Bounded outcomes per logical write, so recent retries are idempotent. */
  private readonly outcomes = new Map<string, ViewInstance | null>();
  private readonly preferenceOutcomes = new Map<string, ViewPreferences>();
  private readonly snapshot?: MemorySnapshot;
  private unsubscribe?: () => void;
  readonly permissions?: (definitionId: string) => ViewPermissions;
  /** See `MemoryViewStoreOptions.local`. */
  readonly local?: boolean;
  /** See `MemoryViewStoreOptions.pageSize`. */
  private readonly pageSize: number;
  private sequence = 0;
  /**
   * Each view's place in the order views were created or seeded in, given
   * once and kept: a delete, a write undone or a reload moves no view, so a
   * cursor can name one, and a deleted view's id goes to no other.
   */
  private readonly places = new Map<string, number>();

  constructor(options: MemoryViewStoreOptions = {}) {
    // Left undefined when the caller declared none, which the port reads as
    // "everything is allowed".
    if (options.permissions) this.permissions = options.permissions;
    if (options.local) this.local = true;
    this.pageSize = options.pageSize ?? DEFAULT_PAGE_SIZE;
    this.snapshot = options.snapshot;
    checkSeeds(options.instances ?? [], options.preferences ?? {});

    const restored = options.snapshot?.load();
    this.restore({
      instances: restored?.instances ?? options.instances ?? [],
      preferences: restored?.preferences ?? options.preferences ?? {},
    });
    this.unsubscribe = options.snapshot?.subscribe?.(() => this.reload());
  }

  /**
   * Stops listening for cross-tab snapshot updates (`MemorySnapshot.subscribe`).
   * Safe to call more than once.
   */
  dispose(): void {
    this.unsubscribe?.();
    this.unsubscribe = undefined;
  }

  /**
   * In the port's order: system, shared, personal, each oldest first — the
   * order views were created or seeded in (`places`), which a change of
   * audience does not move. A page is `pageSize` of them. The cursor names
   * the last view listed by its place in that order, not by an index, so a
   * view deleted between two pages (here, or in another tab sharing the
   * snapshot) hides none that is still there (#6913). A cursor it did not
   * issue is refused as `INVALID`.
   */
  list(
    definitionId: string,
    options: ViewListOptions = {},
  ): Promise<ViewListPage> {
    // The cursor first: `WowViewStore` reads it before it sends anything.
    const after = readCursor(options.cursor);
    if (after instanceof ViewStoreError) return Promise.reject(after);
    const aborted = abortRefusal(options.signal);
    if (aborted) return Promise.reject(aborted);
    const ordered = [...this.instances.values()]
      .filter(instance => instance.definitionId === definitionId)
      .map(instance => ({
        summary: toSummary(instance),
        rank: AUDIENCE_RANK[instance.scope],
        place: this.placeOf(instance.id),
      }))
      .sort((a, b) => a.rank - b.rank || a.place - b.place);
    const rest = after
      ? ordered.filter(
          entry =>
            entry.rank > after.rank ||
            (entry.rank === after.rank && entry.place > after.place),
        )
      : ordered;
    const page = rest.slice(0, this.pageSize);
    const last = page[page.length - 1];
    return Promise.resolve({
      items: page.map(entry => entry.summary),
      nextCursor:
        rest.length > page.length && last ? `${last.rank}:${last.place}` : null,
    });
  }

  /** A view's place in the order (`places`), given it the first time it is seen. */
  private placeOf(id: string): number {
    const known = this.places.get(id);
    if (known !== undefined) return known;
    const place = this.places.size + 1;
    this.places.set(id, place);
    return place;
  }

  get(id: string, options: ReadOptions = {}): Promise<ViewInstance> {
    const unserved = unservedRefusal(id);
    if (unserved) return Promise.reject(unserved);
    const aborted = abortRefusal(options.signal);
    if (aborted) return Promise.reject(aborted);
    const instance = this.instances.get(id);
    return instance
      ? Promise.resolve(copy(instance))
      : Promise.reject(new ViewStoreError('NOT_FOUND', `No such view: ${id}`));
  }

  create(
    input: Omit<ViewInstance, 'id' | 'revision'>,
    context: WriteOptions,
  ): Promise<ViewInstance> {
    const aborted = abortRefusal(context.signal);
    if (aborted) return Promise.reject(aborted);
    const replayed = this.outcomes.get(context.requestId);
    if (replayed) return Promise.resolve(copy(replayed));
    // In the service's order (`View.onCreate`).
    const refused =
      definitionRefusal(input.definitionId) ??
      titleRefusal(input.title) ??
      configRefusal(input.config);
    if (refused) return Promise.reject(refused);
    this.reload();

    // A snapshot outlives the count, so its views are named by their request.
    const request = this.snapshot ? `-${context.requestId}` : '';
    let id = `${input.definitionId}${request}`;
    while (id === input.definitionId || this.places.has(id)) {
      this.sequence += 1;
      id = `${input.definitionId}${request}-${this.sequence}`;
    }
    const reserved = reservedRefusal(id);
    if (reserved) return Promise.reject(reserved);

    // `stored` is the store's to say, never the caller's: a system view
    // created here is one it keeps, and nothing else is one.
    const given = copy(input);
    delete given.stored;
    const instance: ViewInstance = {
      ...given,
      title: input.title.trim(),
      id,
      revision: '1',
      ...(isSystemScope(input.scope) ? { stored: true as const } : {}),
    };
    this.instances.set(id, instance);
    return this.commit(context, instance, () => this.instances.delete(id));
  }

  save(
    id: string,
    config: ViewConfig,
    revision: string,
    context: WriteOptions,
  ): Promise<ViewInstance> {
    return this.update(
      id,
      revision,
      context,
      current => ({ ...current, config: copy(config) }),
      configRefusal(config),
    );
  }

  rename(
    id: string,
    title: string,
    revision: string,
    context: WriteOptions,
  ): Promise<ViewInstance> {
    return this.update(
      id,
      revision,
      context,
      // A rename to the title the view has records nothing (`View.onRename`).
      current =>
        title.trim() === current.title
          ? null
          : { ...current, title: title.trim() },
      titleRefusal(title),
    );
  }

  /**
   * The port's in-place audience change: personal and shared swap, the id
   * and everything else stay. Asked for the audience the view already has,
   * it answers the view unchanged — no revision spent, nothing written — and
   * remembers that answer under the `requestId` like any other outcome.
   * A view a shared board or a stored system board shows is refused as
   * `INVALID` when it would become personal, `boards` naming those boards by
   * title, as the service refuses the claim (`QueriedBoardReferences`). A
   * system view, stored or not, never moves (`FORBIDDEN`).
   */
  changeAudience(
    id: string,
    audience: ViewAudience,
    revision: string,
    context: WriteOptions,
  ): Promise<ViewInstance> {
    return this.update(id, revision, context, current => {
      if (isSystemScope(current.scope))
        return new ViewStoreError('FORBIDDEN', 'System views stay system');
      if (audienceOf(current.scope) === audience) return null;
      if (audience === 'personal') {
        const boards = this.sharedBoardsShowing(id);
        if (boards.length > 0)
          return new ViewStoreError(
            'INVALID',
            `Shared dashboards show view ${id}: ${boards.join(', ')}`,
            { boards },
          );
      }
      return { ...current, scope: audience };
    });
  }

  delete(id: string, revision: string, context: WriteOptions): Promise<void> {
    const unserved = unservedRefusal(id);
    if (unserved) return Promise.reject(unserved);
    const aborted = abortRefusal(context.signal);
    if (aborted) return Promise.reject(aborted);
    if (this.outcomes.has(context.requestId)) return Promise.resolve();
    this.reload();
    const current = this.instances.get(id);
    if (!current)
      return Promise.reject(
        new ViewStoreError('NOT_FOUND', `No such view: ${id}`),
      );
    // Deleting a configured system view is refused exactly as overwriting
    // one is: it is declared in code or by operations, and no user write
    // reaches it. A stored one is deleted like a shared view (unpublished).
    if (readOnlySystem(current))
      return Promise.reject(
        new ViewStoreError('FORBIDDEN', 'System views are read-only'),
      );
    const conflict = revisionRefusal(current, revision);
    if (conflict) return Promise.reject(conflict);

    this.instances.delete(id);
    const refused = this.persist(() => this.instances.set(id, current));
    if (refused) return Promise.reject(refused);
    rememberOutcome(this.outcomes, context.requestId, null);
    return Promise.resolve();
  }

  getPreferences(
    definitionId: string,
    options: ReadOptions = {},
  ): Promise<ViewPreferences> {
    const aborted = abortRefusal(options.signal);
    if (aborted) return Promise.reject(aborted);
    return Promise.resolve(
      copy(this.preferences.get(definitionId) ?? emptyPreferences()),
    );
  }

  setPreferences(
    definitionId: string,
    preferences: ViewPreferences,
    context: WriteOptions,
  ): Promise<ViewPreferences> {
    // A replay answers with the outcome the first attempt produced, as every
    // other write does: a retry after a lost answer is the same logical
    // write, and reporting a conflict for it would be a lie. An aborted
    // call was never sent, a replay included. A revision it never issues
    // is refused before anything, as `WowViewStore` refuses it unsent.
    const unissued = preferencesRevisionRefusal(preferences.revision);
    if (unissued) return Promise.reject(unissued);
    const aborted = abortRefusal(context.signal);
    if (aborted) return Promise.reject(aborted);
    const replayed = this.preferenceOutcomes.get(context.requestId);
    if (replayed) return Promise.resolve(copy(replayed));
    this.reload();
    const held = this.preferences.get(definitionId);
    const current = held ?? emptyPreferences();
    if (current.revision !== preferences.revision)
      return Promise.reject(
        new ViewStoreError(
          'CONFLICT',
          `Preferences for ${definitionId} changed`,
          { preferences: copy(current) },
        ),
      );
    const refused = preferencesRefusal(definitionId, preferences, held);
    if (refused) return Promise.reject(refused);
    // What is stored already records nothing (`ViewPreferences.onSet`):
    // answered as it is, its revision unmoved.
    if (held && samePreferences(held, preferences)) {
      rememberOutcome(this.preferenceOutcomes, context.requestId, held);
      return Promise.resolve(copy(held));
    }

    // Held as a copy and answered as one, as an instance is (#5557): the
    // `order` and `lastTabs` a caller handed in, or read back and edits as a
    // draft, are its own, and neither what is stored nor a replay's answer
    // moves with them.
    const next: ViewPreferences = copy({
      ...normalizePreferences(preferences),
      revision: nextRevision(current.revision),
    });
    this.preferences.set(definitionId, next);
    const unkept = this.persist(() =>
      held
        ? this.preferences.set(definitionId, held)
        : this.preferences.delete(definitionId),
    );
    if (unkept) return Promise.reject(unkept);
    rememberOutcome(this.preferenceOutcomes, context.requestId, next);
    return Promise.resolve(copy(next));
  }

  /**
   * One instance write: replay, the refusal of its input (`refused`, as the
   * server validates a command before it reaches the view), re-read, the
   * three refusals every instance write shares, then `change`. It may answer
   * `null` for a write that changes nothing — the view is answered as it is
   * and the revision is not spent — or a `ViewStoreError` for a refusal of
   * its own.
   */
  private update(
    id: string,
    revision: string,
    context: WriteOptions,
    change: (current: ViewInstance) => ViewInstance | ViewStoreError | null,
    refused?: ViewStoreError,
  ): Promise<ViewInstance> {
    const unserved = unservedRefusal(id);
    if (unserved) return Promise.reject(unserved);
    const aborted = abortRefusal(context.signal);
    if (aborted) return Promise.reject(aborted);
    const replayed = this.outcomes.get(context.requestId);
    if (replayed) return Promise.resolve(copy(replayed));
    if (refused) return Promise.reject(refused);
    this.reload();

    const current = this.instances.get(id);
    if (!current)
      return Promise.reject(
        new ViewStoreError('NOT_FOUND', `No such view: ${id}`),
      );
    if (readOnlySystem(current))
      return Promise.reject(
        new ViewStoreError('FORBIDDEN', 'System views are read-only'),
      );
    const conflict = revisionRefusal(current, revision);
    if (conflict) return Promise.reject(conflict);

    const changed = change(current);
    if (changed instanceof ViewStoreError) return Promise.reject(changed);
    if (changed === null) {
      rememberOutcome(this.outcomes, context.requestId, current);
      return Promise.resolve(copy(current));
    }
    const next: ViewInstance = {
      ...changed,
      revision: nextRevision(current.revision),
    };
    this.instances.set(id, next);
    return this.commit(context, next, () => this.instances.set(id, current));
  }

  /**
   * The titles of the boards everyone sees that show `id` in a panel, other
   * than the view itself: the shared ones and the stored system ones, as the
   * service reads them (D486 ④); a configured system board is the
   * deployment's, never checked. The reference the dashboard kernel's
   * `coversScope` guards from the board's side. Read off the stored configs
   * as the untrusted JSON they are: the store may import nothing but the
   * model.
   */
  private sharedBoardsShowing(id: string): string[] {
    const boards: string[] = [];
    for (const instance of this.instances.values()) {
      const { config } = instance;
      // By the scope itself: `audienceOf` reads every system view as shared.
      const everyones =
        instance.scope === 'shared' ||
        (isSystemScope(instance.scope) && instance.stored === true);
      if (
        !isConfigObject(config) ||
        config.kind !== 'dashboard' ||
        !everyones ||
        instance.id === id
      )
        continue;
      const panels: unknown = config.panels;
      if (Array.isArray(panels) && panels.some(panel => shows(panel, id)))
        boards.push(instance.title);
    }
    return boards;
  }

  private commit(
    context: WriteOptions,
    instance: ViewInstance,
    undo: () => void,
  ): Promise<ViewInstance> {
    const refused = this.persist(undo);
    if (refused) return Promise.reject(refused);
    rememberOutcome(this.outcomes, context.requestId, instance);
    return Promise.resolve(copy(instance));
  }

  /**
   * Hands the state to the snapshot. When it could not be kept, the change
   * just made is undone — memory goes back to what is stored — and the
   * refusal is answered, so the write rejects rather than being reported as
   * saved. No outcome is remembered for it, so a retry writes again.
   */
  private persist(undo: () => void): ViewStoreError | undefined {
    if (!this.snapshot) return undefined;
    try {
      this.snapshot.save({
        instances: [...this.instances.values()].map(instance => copy(instance)),
        preferences: copy(Object.fromEntries(this.preferences)),
      });
      return undefined;
    } catch (error) {
      undo();
      return new ViewStoreError(
        'UNAVAILABLE',
        `The view store could not keep this write: ${reasonOf(error)}`,
        { storage: true },
      );
    }
  }

  /**
   * Takes the stored state as it is now, when there is one to read: before a
   * write, so the write is checked against it, and when another writer says
   * it changed. Nothing readable leaves what the store holds as it is.
   */
  private reload(): void {
    const stored = this.snapshot?.load();
    if (stored) this.restore(stored);
  }

  private restore(state: MemoryState): void {
    this.instances.clear();
    this.preferences.clear();
    for (const instance of state.instances) {
      this.placeOf(instance.id);
      this.instances.set(instance.id, copy(instance));
    }
    for (const [definitionId, held] of Object.entries(state.preferences))
      this.preferences.set(definitionId, copy(normalizePreferences(held)));
  }
}

/** A system view no write reaches: configured, not one this store keeps. */
function readOnlySystem(instance: ViewInstance): boolean {
  return isSystemScope(instance.scope) && instance.stored !== true;
}

/**
 * Plain-JSON structural copy so callers cannot mutate stored state, keeping
 * clones in this module's realm even when `structuredClone` crosses realms.
 */
function copy<T extends object>(value: T): T {
  return JSON.parse(JSON.stringify(value)) as T;
}
