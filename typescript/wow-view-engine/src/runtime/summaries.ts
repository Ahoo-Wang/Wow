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
  type ViewInstance,
  type ViewInstanceSummary,
} from '../model/index.js';
import type { ViewListPage, ViewStore } from '../store/ViewStore.js';
import { toIssue } from './failure/issues.js';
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
}> {
  const seen = new Map<string, ViewInstanceSummary>();
  try {
    let cursor: string | null = null;
    do {
      const page: ViewListPage = await store.list(definitionId, {
        ...(cursor === null ? {} : { cursor }),
        ...(signal === undefined ? {} : { signal }),
      });
      for (const summary of page.items) {
        if (isSystemInstanceId(summary.id)) reserved(summary.id);
        else if (!seen.has(summary.id)) seen.set(summary.id, summary);
      }
      cursor = page.nextCursor;
    } while (cursor !== null && seen.size < limit);
    const stored = [...seen.values()].slice(0, limit);
    const cut = cursor !== null || seen.size > limit ? limit : undefined;
    return { stored, failed: null, ...(cut === undefined ? {} : { cut }) };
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
  /** The view ids of each definition known to be gone; see `gone`. */
  private goneIds = new Map<string, Set<string>>();

  /**
   * A definition's list, read through and remembered: the views it declares
   * and what `read` brings from the store — but a view a write of this
   * engine confirmed or deleted while the read was out, or one a read issued
   * after it already told, is listed as it is known now, or not at all once
   * deleted. The listing began before that and says an older state; taken
   * as it came, the next rename went out against a revision this engine had
   * itself moved past and was refused as a conflict nobody caused (#5545).
   *
   * `candidates` are ids this engine knew before the read began: views that
   * existed by then, so one a whole list lacks is gone (`gone`). An id met
   * later may be of a view made after the list was read, and is no candidate.
   */
  listing<
    T extends { stored: ViewInstanceSummary[]; failed?: unknown; cut?: number },
  >(
    definitionId: string,
    declared: readonly ViewInstanceSummary[],
    read: () => Promise<T>,
    candidates: readonly string[] = [],
  ): Promise<Omit<T, 'stored'> & { items: ViewInstanceSummary[] }> {
    // What a listing lands in is what it was issued for; see `forget`.
    const { cache, generations, goneIds } = this;
    return generations.run(listKey(definitionId), async ticket => {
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
          return [summary];
        }
        const cached = cache.get(listed.id);
        return cached ? [cached] : [];
      });
      // What says a view may still be there counts whatever was written while
      // the list was out: every view it holds, and all of them when it did
      // not come whole. Only what says one is gone has to be admitted.
      for (const item of items) unmarkGone(goneIds, definitionId, item.id);
      if (told.failed != null || told.cut !== undefined)
        goneIds.delete(definitionId);
      else if (generations.admit(ticket)) {
        const listed = new Set(items.map(item => item.id));
        for (const id of candidates)
          if (!listed.has(id)) markGone(goneIds, definitionId, id);
      }
      return { items, ...told };
    });
  }

  /** Forgets every summary, those of a listing still on its way included. */
  forget(): void {
    this.cache = new Map();
    this.generations = new Generations();
    this.goneIds = new Map();
  }

  /**
   * Forgets which views of a definition are gone: it was registered anew, or
   * retired, and the views it declares may be others.
   */
  forgetList(definitionId: string): void {
    this.goneIds.delete(definitionId);
    this.generations.confirm(listKey(definitionId));
  }

  /**
   * Remembers the instance a write has just confirmed, as its summary. A
   * listing still out may lack it, so that one never tells a view is gone.
   */
  note(instance: ViewInstance): void {
    this.cache.set(instance.id, toListedSummary(instance));
    this.generations.confirm(instance.id);
    this.generations.confirm(listKey(instance.definitionId));
    this.noteSeen(instance.definitionId, instance.id);
  }

  /** A view of the definition was just met, whatever a list said before. */
  noteSeen(definitionId: string, id: string): void {
    unmarkGone(this.goneIds, definitionId, id);
  }

  /**
   * Forgets a view that is gone; nothing may be written against it again.
   * One never listed is known by the definition its delete names.
   */
  drop(id: string, definitionId?: string): void {
    const from = definitionId ?? this.cache.get(id)?.definitionId;
    this.cache.delete(id);
    this.generations.confirm(id);
    if (from !== undefined) markGone(this.goneIds, from, id);
  }

  /** The last summary seen for `id`, or nothing when none ever was. */
  get(id: string): ViewInstanceSummary | undefined {
    return this.cache.get(id);
  }

  /**
   * The view ids of a definition known to be gone: those this engine
   * deleted, and those it knew before it read a whole list that lacked them
   * (`listing`). An id merely missing from the last list is not among them,
   * for its view may be newer than that list; one met again (`noteSeen`) no
   * longer is.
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

/** The key a definition's listings are judged by, apart from any view's id. */
const listKey = (definitionId: string): string => `list\u0000${definitionId}`;
