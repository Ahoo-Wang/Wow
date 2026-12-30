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
 * Personal preferences per definition: the order of the list, and which view
 * opens by default.
 *
 * A preference write submits the full state, so it needs the state it is
 * changing. Re-reading the store before every reorder would race with the
 * write that just confirmed, so the last value read or confirmed is kept
 * here and a write starts from it.
 */

import type { ViewInstanceSummary, ViewPreferences } from '../model/index.js';
import type {
  ReadOptions,
  ViewPermissions,
  ViewStore,
} from '../store/ViewStore.js';
import { Generations } from './generations.js';
import { readFor } from './lifetime.js';
import type { PermissionGuard } from './permissions.js';
import type { WritePayload } from './write.js';

export class PreferenceCache {
  private readonly store: ViewStore;
  private cache = new Map<string, ViewPreferences>();
  /** Which read of a definition's preferences may still be applied (`Generations`). */
  private generations = new Generations<string>();

  constructor(store: ViewStore) {
    this.store = store;
  }

  /**
   * Reads through to the store, and remembers what came back — unless a
   * write confirmed newer preferences while the read was on its way, or a
   * read issued after it landed first: the read answers an older state, so
   * it answers the cached one instead, and the next reorder does not start
   * from a revision already gone.
   */
  read(
    definitionId: string,
    options: ReadOptions = {},
  ): Promise<ViewPreferences> {
    // What a read lands in is what it was issued for: `forget` leaves both
    // behind, so an earlier caller's answer is never a later one's.
    const { cache, generations } = this;
    return generations.run(definitionId, async ticket => {
      const preferences = await this.store.getPreferences(
        definitionId,
        options,
      );
      const newer = cache.get(definitionId);
      if (!generations.admit(ticket) && newer) return newer;
      cache.set(definitionId, preferences);
      return preferences;
    });
  }

  /** Forgets every preference read, those still on their way included. */
  forget(): void {
    this.cache = new Map();
    this.generations = new Generations();
  }

  /** Remembers preferences a write has just confirmed. */
  note(definitionId: string, preferences: ViewPreferences): void {
    this.cache.set(definitionId, preferences);
    this.generations.confirm(definitionId);
  }

  /** What a write starts from: the last value known, else a read. */
  async current(definitionId: string): Promise<ViewPreferences> {
    return this.cache.get(definitionId) ?? (await this.read(definitionId));
  }
}

/**
 * Preferred order first, then whatever the server returned. An id that no
 * longer exists is ignored rather than removed: the next reorder leaves it out.
 */
export function orderSummaries(
  summaries: readonly ViewInstanceSummary[],
  preferences: ViewPreferences,
): ViewInstanceSummary[] {
  const byId = new Map(summaries.map(summary => [summary.id, summary]));
  const ordered = preferences.order.flatMap(id => {
    const summary = byId.get(id);
    if (summary) byId.delete(id);
    return summary ? [summary] : [];
  });
  return [...ordered, ...byId.values()];
}

/**
 * The effective default: an explicit id, else the stored one when it still
 * exists, else the first of the ordered list, which is usually the first
 * system view.
 */
export function resolveDefault(
  summaries: readonly ViewInstanceSummary[],
  preferences: ViewPreferences,
  explicit?: string,
): string | null {
  const ids = new Set(summaries.map(summary => summary.id));
  if (explicit && ids.has(explicit)) return explicit;
  if (preferences.defaultInstanceId && ids.has(preferences.defaultInstanceId))
    return preferences.defaultInstanceId;
  return orderSummaries(summaries, preferences)[0]?.id ?? null;
}

/**
 * The remembered tabs but for those of the views in `gone`, `keepId`'s kept
 * even so; `undefined` when none is left.
 */
export function pruneLastTabs(
  lastTabs: Record<string, string> | undefined,
  gone: ReadonlySet<string> | undefined,
  keepId?: string,
): Record<string, string> | undefined {
  const kept = Object.entries(lastTabs ?? {}).filter(
    ([id]) => id === keepId || !gone?.has(id),
  );
  return kept.length === 0 ? undefined : Object.fromEntries(kept);
}

/** Hands one write to the ledger, for the caller its command began under. */
type Dispatch = ((payload: WritePayload) => Promise<unknown>) & {
  /** Refuses the command once another caller is asking (`readFor`). */
  readonly stillCalling: () => void;
};

/** What `PreferenceCommands` writes with: the engine's own parts. */
export interface PreferenceCommandsParts {
  readonly cache: PreferenceCache;
  readonly guard: PermissionGuard;
  /** The definition's permissions, as `ViewEngine.permissions` answers. */
  permissions(definitionId: string): ViewPermissions;
  /** The definition's view ids known to be gone (`SummaryCache.gone`). */
  goneViewIds(definitionId: string): ReadonlySet<string> | undefined;
  /**
   * The way a command that begins now hands its write to the engine's
   * ledger, which settles its outcome (`WriteLedger.begin`).
   */
  begin(): Dispatch;
}

/**
 * The commands that change a reader's preferences for a definition: the
 * order of the list, the default view, whether analyses run on their own.
 * Each writes the whole state over the last one read or confirmed
 * (`PreferenceCache.current`), through the ledger. `ViewEngine.reorder`,
 * `setDefault` and `setAutoRun` hand on to them. A delete writes no
 * preferences, so each leaves out the tabs remembered of views known to be
 * gone (`pruneLastTabs`).
 *
 * The ledger lets one preferences write of a definition out at a time, and
 * refuses another as `view.write.in-flight`. A change no reader made (a
 * remembered tab, `quietly`) never takes that from a reader: it waits behind
 * the reader's write, and the reader's command waits behind it, so both land
 * (#6911).
 */
export class PreferenceCommands {
  /** Each definition's reader write while it is out. */
  private own = new Map<string, Promise<unknown>>();
  /** Each definition's quiet changes, the last one queued. */
  private quiet = new Map<string, Promise<unknown>>();

  constructor(private readonly parts: PreferenceCommandsParts) {}

  /** Waits for none of the writes out: they are an earlier caller's. */
  forget(): void {
    this.own = new Map();
    this.quiet = new Map();
  }

  /** See `ViewEngine.reorder`. */
  async reorder(
    definitionId: string,
    order: string[],
  ): Promise<ViewPreferences> {
    this.parts.guard.require(
      this.parts.permissions(definitionId).reorder,
      'view.preferences.reorder-forbidden',
    );
    const write = this.begin();
    const current = await readFor(
      write.stillCalling,
      this.current(definitionId, write.stillCalling),
    );
    return write(definitionId, { ...current, order });
  }

  /** See `ViewEngine.setDefault`. */
  async setDefault(
    definitionId: string,
    instanceId: string | null,
  ): Promise<ViewPreferences> {
    this.parts.guard.require(
      this.parts.permissions(definitionId).setDefault,
      'view.preferences.default-forbidden',
    );
    const write = this.begin();
    const current = await readFor(
      write.stillCalling,
      this.current(definitionId, write.stillCalling),
    );
    return write(definitionId, {
      ...current,
      defaultInstanceId: instanceId,
    });
  }

  /** See `ViewEngine.setAutoRun`. */
  async setAutoRun(
    definitionId: string,
    autoRun: boolean,
  ): Promise<ViewPreferences> {
    const write = this.begin();
    const current = await readFor(
      write.stillCalling,
      this.current(definitionId, write.stillCalling),
    );
    return write(definitionId, { ...current, autoRun });
  }

  /**
   * A change no reader made, written once whatever is out for the
   * definition has settled, over the preferences as they are then. `change`
   * answers `null` when there is nothing to write by then, and is never asked
   * for a caller who is gone. Its outcome is the caller's to let go of
   * (`TabMemory`).
   */
  quietly(
    definitionId: string,
    change: (current: ViewPreferences) => ViewPreferences | null,
  ): Promise<void> {
    const before = [this.own.get(definitionId), this.quiet.get(definitionId)];
    const dispatch = this.parts.begin();
    const { stillCalling } = dispatch;
    const run = (async () => {
      await readFor(stillCalling, Promise.all(before.map(settled)));
      const current = await readFor(
        stillCalling,
        this.parts.cache.current(definitionId),
      );
      const next = change(current);
      if (next) await dispatch(preferencesOf(definitionId, next));
    })();
    hold(this.quiet, definitionId, run);
    return run;
  }

  /**
   * The preferences a reader's command starts from, once no quiet change is
   * out: without the tabs of views known to be gone. Nothing is read for a
   * caller who left during that wait: the store would answer the next one's.
   */
  private async current(
    definitionId: string,
    stillCalling: () => void,
  ): Promise<ViewPreferences> {
    await settled(this.quiet.get(definitionId));
    stillCalling();
    const { lastTabs, ...rest } = await this.parts.cache.current(definitionId);
    const kept = pruneLastTabs(lastTabs, this.parts.goneViewIds(definitionId));
    return kept === undefined ? rest : { ...rest, lastTabs: kept };
  }

  /**
   * A reader's preferences write, dispatched through the ledger: for the
   * caller its command began under, and kept among that caller's.
   */
  private begin() {
    const { own } = this;
    const dispatch = this.parts.begin();
    const write = (
      definitionId: string,
      next: ViewPreferences,
    ): Promise<ViewPreferences> => {
      const written = dispatch(preferencesOf(definitionId, next));
      hold(own, definitionId, written);
      return written as Promise<ViewPreferences>;
    };
    return Object.assign(write, { stillCalling: dispatch.stillCalling });
  }
}

const preferencesOf = (
  definitionId: string,
  next: ViewPreferences,
): WritePayload => ({ action: 'preferences', definitionId, next });

/** Keeps `promise` under `key` while it is the last one put there. */
function hold(
  map: Map<string, Promise<unknown>>,
  key: string,
  promise: Promise<unknown>,
): void {
  map.set(key, promise);
  const release = () => {
    if (map.get(key) === promise) map.delete(key);
  };
  promise.then(release, release);
}

/** Waits for a promise to settle, whichever way. */
async function settled(promise: Promise<unknown> | undefined): Promise<void> {
  try {
    await promise;
  } catch {
    // Its outcome is its own command's to report.
  }
}
