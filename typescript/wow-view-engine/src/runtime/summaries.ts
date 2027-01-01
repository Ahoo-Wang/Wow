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
 * What the engine knows about instances it is not holding open: the last
 * summary each one was seen as.
 *
 * A command given only an id needs the revision to write against, the
 * definition whose list the view belongs to, and the scope the permission
 * guard judges by. An open runtime carries all three; a view that was only
 * ever listed does not, and re-reading the store for every rename in a list
 * of forty would be forty round trips for state the list just handed over.
 * So a listing is remembered here, a confirmed write updates it, and a
 * delete drops it — and a listing that was out while either landed does not
 * put back what it said before them (`listing`) — the same shape `preferences.ts` has, for the same
 * reason: a cache is one thing and a command surface is another.
 *
 * It is a cache and not a source of truth. `ViewEngine.locate` asks an open
 * runtime first, this second and the store last, and every write it feeds
 * still carries the revision the store will check.
 */

import {
  isSystemInstanceId,
  toSummary,
  type Issue,
  type ReadFreshness,
  type ViewInstance,
  type ViewInstanceSummary,
} from '../model/index.js';
import type { ViewListPage, ViewStore } from '../store/ViewStore.js';
import { toIssue } from './failure/issues.js';
import { mergeFreshness } from './freshness.js';
import { Generations } from './generations.js';

/**
 * The stored half of a definition's list, which may fail on its own: a
 * store that is down takes the saved views with it and nothing else, so the
 * failure is answered beside an empty list rather than thrown (management.md).
 * An id in the reserved `system:` namespace is dropped and handed to
 * `reserved`: only a definition may declare one.
 *
 * The store's pages are read in turn, the next asked for only once the one
 * before has landed, until the last or `limit` views: a list that reaches
 * the limit is `cut` there, and the rest are not read. A view seen on an
 * earlier page is not listed twice.
 */
export async function storedSummaries(
  store: ViewStore,
  definitionId: string,
  reserved: (id: string) => void,
  { limit, signal }: { limit: number; signal?: AbortSignal },
): Promise<{
  stored: ViewInstanceSummary[];
  failed: Issue | null;
  cut?: number;
  freshness?: ReadFreshness;
}> {
  const seen = new Map<string, ViewInstanceSummary>();
  let freshness: ReadFreshness | null = null;
  try {
    let cursor: string | null = null;
    do {
      let pageFreshness: ReadFreshness | null = null;
      const page: ViewListPage = await store.list(definitionId, {
        ...(cursor === null ? {} : { cursor }),
        ...(signal === undefined ? {} : { signal }),
        onFreshness: reported => {
          pageFreshness = mergeFreshness(pageFreshness, reported);
        },
      });
      if (pageFreshness !== null)
        freshness = mergeFreshness(freshness, pageFreshness);
      for (const summary of page.items) {
        if (isSystemInstanceId(summary.id)) reserved(summary.id);
        else if (!seen.has(summary.id)) seen.set(summary.id, summary);
      }
      cursor = page.nextCursor;
    } while (cursor !== null && seen.size < limit);
    const stored = [...seen.values()].slice(0, limit);
    const cut = cursor !== null || seen.size > limit ? limit : undefined;
    return {
      stored,
      failed: null,
      ...(cut === undefined ? {} : { cut }),
      ...(freshness === null ? {} : { freshness }),
    };
  } catch (error) {
    // Called off is no failure of the store's: the caller hears the abort.
    if (signal?.aborted) throw error;
    return { stored: [], failed: toIssue(error, 'view.list.failed') };
  }
}

/**
 * A view the engine lists with the config it has at hand (a declared view,
 * one it wrote): `toSummary` with the config.
 */
export function toListedSummary(instance: ViewInstance): ViewInstanceSummary {
  const summary = toSummary(instance);
  return summary.kind === undefined
    ? summary
    : { ...summary, config: instance.config };
}

export class SummaryCache {
  private cache = new Map<string, ViewInstanceSummary>();
  /** Which listing may still say what a view is (`Generations.admit`). */
  private generations = new Generations<string>();
  /** The view ids of each definition this engine deleted; see `gone`. */
  private goneIds = new Map<string, Set<string>>();
  /** The views whose revision a write left open; see `note`. */
  private unsure = new Set<string>();

  /**
   * A definition's list, read through and remembered: the views it declares
   * and what `read` brings from the store — but a view a write of this
   * engine confirmed or deleted while the read was out, or one a read issued
   * after it already told, is listed as it is known now, or not at all once
   * deleted. The listing began before that and says an older state; taken
   * as it came, the next rename went out against a revision this engine had
   * itself moved past and was refused as a conflict nobody caused (#5545).
   *
   * A view it holds is not gone (`gone`); one it lacks is not told gone.
   */
  listing<T extends { stored: ViewInstanceSummary[] }>(
    definitionId: string,
    declared: readonly ViewInstanceSummary[],
    read: () => Promise<T>,
  ): Promise<Omit<T, 'stored'> & { items: ViewInstanceSummary[] }> {
    // What a listing lands in is what it was issued for; see `forget`.
    const { cache, generations, goneIds, unsure } = this;
    return generations.run(`list\u0000${definitionId}`, async ticket => {
      const { stored, ...told } = await read();
      const items = [...declared, ...stored].flatMap(listed => {
        if (generations.admit(ticket, listed.id)) {
          // The config this engine wrote stays with the revision it wrote.
          const known = cache.get(listed.id);
          const summary =
            listed.config === undefined &&
            known?.config !== undefined &&
            known.revision === listed.revision
              ? { ...listed, config: known.config }
              : listed;
          cache.set(summary.id, summary);
          unsure.delete(summary.id);
          return [summary];
        }
        const cached = cache.get(listed.id);
        if (cached) return [cached];
        // Still there, but what it is now nobody could say when a write of it
        // landed (`note`): listed as it was read, and not remembered.
        return unsure.has(listed.id) ? [listed] : [];
      });
      for (const item of items) unmarkGone(goneIds, definitionId, item.id);
      return { items, ...told };
    });
  }

  /** Forgets every summary, those of a listing still on its way included. */
  forget(): void {
    this.cache = new Map();
    this.generations = new Generations();
    this.goneIds = new Map();
    this.unsure = new Set();
  }

  /**
   * Remembers the instance a write has just confirmed, as its summary.
   *
   * `from` is the revision the write was made on, `null` for a create. A
   * summary held at neither that one nor the one it landed as came from a
   * read or a write this landing knows nothing of: a retry may answer what
   * its first attempt left, long after others wrote. Which of the two is
   * newer cannot be told, so neither is kept, and the next command by id reads
   * the store. One that may be old (`late`) is kept over a held one alone.
   */
  note(instance: ViewInstance, from?: string | null, late = false): void {
    const held = this.cache.get(instance.id)?.revision;
    if (late && held === undefined) return;
    const unrelated = held !== from && held !== instance.revision;
    if (from !== undefined && held !== undefined && unrelated) {
      this.cache.delete(instance.id);
      this.unsure.add(instance.id);
    } else {
      this.cache.set(instance.id, toListedSummary(instance));
      this.unsure.delete(instance.id);
    }
    this.generations.confirm(instance.id);
    this.noteSeen(instance.definitionId, instance.id);
  }

  /** A view of the definition was just met, so it is not gone. */
  noteSeen(definitionId: string, id: string): void {
    unmarkGone(this.goneIds, definitionId, id);
  }

  /**
   * Forgets a view that is gone; nothing may be written against it again.
   * One never listed is known by the definition its delete names. A
   * `system:` id is never marked gone: code declares its view, here or in
   * another build of the frontend, and no delete ends it.
   */
  drop(id: string, definitionId?: string): void {
    const resolvedDef = definitionId ?? this.cache.get(id)?.definitionId;
    this.cache.delete(id);
    this.unsure.delete(id);
    this.generations.confirm(id);
    if (resolvedDef !== undefined && !isSystemInstanceId(id))
      markGone(this.goneIds, resolvedDef, id);
  }

  /** The last summary seen for `id`, or nothing when none ever was. */
  get(id: string): ViewInstanceSummary | undefined {
    return this.cache.get(id);
  }

  /**
   * The revision `id` was last met at; `null` where it was met and is not
   * known now (`drop`, or left open by `note`), `undefined` where never met.
   */
  knownRevision(id: string): string | null | undefined {
    const gone = [...this.goneIds.values()].some(ids => ids.has(id));
    const lost = gone || this.unsure.has(id) ? null : undefined;
    return this.cache.get(id)?.revision ?? lost;
  }

  /**
   * The view ids of a definition known to be gone: those this engine deleted
   * (`drop`) and has not met again since (`noteSeen`). An id missing from a
   * list is not among them: the list may be read in parts a view moved
   * between, lag behind, be cut short, or come from a build that does not
   * declare the view.
   */
  gone(definitionId: string): ReadonlySet<string> | undefined {
    return this.goneIds.get(definitionId);
  }
}

function markGone(
  goneIds: Map<string, Set<string>>,
  definitionId: string,
  id: string,
): void {
  const gone = goneIds.get(definitionId);
  if (gone) gone.add(id);
  else goneIds.set(definitionId, new Set([id]));
}

function unmarkGone(
  goneIds: Map<string, Set<string>>,
  definitionId: string,
  id: string,
): void {
  const gone = goneIds.get(definitionId);
  if (gone?.delete(id) && gone.size === 0) goneIds.delete(definitionId);
}
