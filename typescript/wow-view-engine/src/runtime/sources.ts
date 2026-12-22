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
  DEFAULT_PAGINATION,
  filter as filterDsl,
  type DescriptorResult,
  type FilterExpression,
  type Projection,
  type QueryModelDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import type { RecordData } from '../model/index.js';
import {
  filterAndSort,
  filterRows,
  projectRow,
  runAggregate,
} from './localEval.js';
import { abortReason, sharedRead, type SharedRead } from './sharedRead.js';
import type { SourceOptions, ViewSource } from './source.js';

/**
 * A mandatory filter injected into every query of a {@link scopedSource},
 * either static or evaluated per call. Returning `undefined` leaves the
 * caller's filter unchanged; throwing rejects the query before it runs.
 */
export type SourceScope =
  FilterExpression | (() => FilterExpression | undefined);

function mergeScope(
  mandatory: FilterExpression | undefined,
  own: FilterExpression | undefined,
): FilterExpression | undefined {
  if (!mandatory) return own;
  return own ? filterDsl.and([mandatory, own]) : mandatory;
}

function resolveScope(scope: SourceScope): FilterExpression | undefined {
  return typeof scope === 'function' ? scope() : scope;
}

/**
 * The optional members of the port that `base` has, bound to it: a source
 * that wraps another answers each as its base does and leaves out what its
 * base leaves out, so wrapping takes nothing the base says of itself — its
 * descriptor, the paths it reads a number at exactly (#9118). A wrapper's
 * queries still reach the base, so what the base reads exactly holds for
 * them as it is.
 */
function forwarded(
  base: ViewSource,
): Pick<ViewSource, 'describe' | 'readsNumberExactly'> {
  const describe = base.describe?.bind(base);
  const readsNumberExactly = base.readsNumberExactly?.bind(base);
  return {
    ...(describe ? { describe } : {}),
    ...(readsNumberExactly ? { readsNumberExactly } : {}),
  };
}

/**
 * Wraps a {@link ViewSource} so every `paged`, `cursor`, and `aggregate` call
 * is constrained by an immutable mandatory filter that never enters the view's
 * editable filter bar or saved config.
 */
export function scopedSource(base: ViewSource, scope: SourceScope): ViewSource {
  return {
    paged: async (query, options) => {
      const merged = mergeScope(resolveScope(scope), query.filter);
      return base.paged(
        merged === undefined ? query : { ...query, filter: merged },
        options,
      );
    },
    cursor: async (query, options) => {
      const merged = mergeScope(resolveScope(scope), query.filter);
      return base.cursor(
        merged === undefined ? query : { ...query, filter: merged },
        options,
      );
    },
    aggregate: async (query, options) => {
      const merged = mergeScope(resolveScope(scope), query.filter);
      return base.aggregate(
        merged === undefined ? query : { ...query, filter: merged },
        options,
      );
    },
    ...forwarded(base),
  };
}

/** Options for {@link snapshotSource}. */
export interface SnapshotSourceOptions<T extends object = object> {
  /**
   * When `true`, omits `projection` on `paged` and `cursor` queries so full
   * records are returned (useful when row or batch actions inspect fields
   * outside the visible columns).
   */
  readonly fullRecords?: boolean;
  /**
   * Additional field paths appended to `projection.include` on `paged` and
   * `cursor` queries (ignored when `fullRecords` is `true` or when the query
   * has no `projection.include`).
   */
  readonly extraFields?: readonly string[];
  /**
   * Optional record normalizer applied to every item returned by `paged` and
   * `cursor`.
   */
  readonly normalizeRecord?: (record: T) => T;
}

function adjustProjection(
  projection: Projection | undefined,
  fullRecords: boolean,
  extraFields: readonly string[] | undefined,
): Projection | undefined {
  if (fullRecords) return undefined;
  if (!projection || !extraFields?.length || !projection.include) {
    return projection;
  }
  const merged = [...new Set([...projection.include, ...extraFields])];
  return { ...projection, include: merged };
}

/**
 * Wraps a snapshot {@link ViewSource} with optional projection control
 * (`fullRecords`, `extraFields`) and a per-record `normalizeRecord` hook.
 */
export function snapshotSource<T extends object = object>(
  base: ViewSource,
  options: SnapshotSourceOptions<T> = {},
): ViewSource {
  const { fullRecords = false, extraFields, normalizeRecord } = options;
  const normalizeList = (list: readonly object[]): object[] =>
    normalizeRecord
      ? list.map(item => normalizeRecord(item as T))
      : (list as object[]);

  return {
    paged: async ({ projection, ...rest }, callOptions) => {
      const next = adjustProjection(projection, fullRecords, extraFields);
      const result = await base.paged(
        next ? { ...rest, projection: next } : rest,
        callOptions,
      );
      return normalizeRecord
        ? { ...result, list: normalizeList(result.list) }
        : result;
    },
    cursor: async ({ projection, ...rest }, callOptions) => {
      const next = adjustProjection(projection, fullRecords, extraFields);
      const result = await base.cursor(
        next ? { ...rest, projection: next } : rest,
        callOptions,
      );
      return normalizeRecord
        ? { ...result, list: normalizeList(result.list) }
        : result;
    },
    aggregate: (query, callOptions) => base.aggregate(query, callOptions),
    ...forwarded(base),
  };
}

/** Options for {@link localSource}. */
export interface LocalSourceOptions {
  /**
   * Optional capability descriptor served by `describe()`, with `notModified`
   * short-circuiting when the caller passes the matching version.
   */
  readonly descriptor?: QueryModelDescriptor;
  /**
   * When `true` (default), ignores `projection` on `paged` and `cursor` calls
   * so full records remain available to row and batch actions. Set `false` to
   * apply `projection.include`.
   */
  readonly fullRecords?: boolean;
  /**
   * Cache loaded rows across queries until {@link LocalViewSource.invalidate}
   * is called. Defaults to `false` (each query wave loads fresh rows while
   * deduplicating concurrent in-flight requests such as page + summaries).
   */
  readonly cache?: boolean;
  /** Clock used when evaluating `BEFORE_NOW` / `AFTER_NOW` conditions. */
  readonly now?: () => Date;
}

/** A production in-memory / hybrid {@link ViewSource} with cache invalidation. */
export interface LocalViewSource extends ViewSource {
  /** Drops cached rows and detaches any in-flight load from future reads. */
  invalidate(): void;
}

function throwIfAborted(signal?: AbortSignal): void {
  if (signal?.aborted) throw abortReason(signal);
}

function describeLocal(
  descriptor: QueryModelDescriptor,
): (
  version?: string,
  callOptions?: SourceOptions,
) => Promise<DescriptorResult> {
  return (version, callOptions) => {
    try {
      throwIfAborted(callOptions?.signal);
    } catch (error) {
      return Promise.reject(
        error instanceof Error ? error : new Error(String(error)),
      );
    }
    if (version !== undefined && version === descriptor.version) {
      return Promise.resolve({ notModified: true, version });
    }
    return Promise.resolve({ notModified: false, descriptor });
  };
}

/**
 * Creates a zero-dependency production {@link ViewSource} backed by an
 * in-memory array or an async loader (deduplicating concurrent in-flight reads
 * and supporting optional caching with {@link LocalViewSource.invalidate}).
 *
 * It answers conditions on the records' own values, groups by a field's
 * values, and counts, sums, averages, extremes, distinct counts and first or
 * last values. What it does not work out (a duration condition, a date or
 * number band, a having, a percentile, a computed or derived value, an
 * expansion of elements) it refuses, so a `descriptor` should not offer it.
 * A first or last value that names no order is taken in the records' own.
 *
 * As a Wow service does, it leaves out a record whose `deleted` is `true`
 * unless the filter carries a `DELETION` condition at its root or down its
 * AND chain; one under OR or NOR leaves that default in force.
 */
export function localSource<T extends RecordData = RecordData>(
  load:
    | readonly T[]
    | ((options?: SourceOptions) => Promise<readonly T[]> | readonly T[]),
  options: LocalSourceOptions = {},
): LocalViewSource {
  const {
    descriptor,
    fullRecords = true,
    cache = false,
    now = () => new Date(),
  } = options;
  const loader = typeof load === 'function' ? load : null;
  let cached: readonly T[] | null = loader ? null : (load as readonly T[]);
  let pending: SharedRead<readonly T[]> | null = null;
  let generation = 0;

  const loadRows = async (
    callOptions?: SourceOptions,
  ): Promise<readonly T[]> => {
    throwIfAborted(callOptions?.signal);
    if (!loader) return cached ?? [];
    if (cache && cached !== null) return cached;
    if (!pending) {
      const currentGen = generation;
      // One let go may end after the next has begun, and is none of its.
      const over = () => {
        if (pending === own) pending = null;
      };
      const own: SharedRead<readonly T[]> = sharedRead(async signal => {
        // After a turn, so that one that answers at once is shared too.
        await Promise.resolve();
        try {
          const rows = await loader({ ...callOptions, signal });
          if (cache && currentGen === generation && pending === own)
            cached = rows;
          return rows;
        } finally {
          over();
        }
      }, over);
      pending = own;
    }
    return pending.join(callOptions?.signal);
  };

  return {
    invalidate() {
      generation += 1;
      if (loader) {
        cached = null;
        pending = null;
      }
    },
    paged: async (query, callOptions) => {
      const rows = await loadRows(callOptions);
      const matched = filterAndSort(
        rows,
        query.filter,
        query.sort,
        now().getTime(),
      );
      const { index, size } = query.pagination ?? DEFAULT_PAGINATION;
      const start = Math.max(0, (index - 1) * size);
      const list = matched
        .slice(start, start + size)
        .map(row =>
          projectRow(row, fullRecords ? undefined : query.projection),
        );
      return query.total === 'none'
        ? { total: null, exact: false, list }
        : { total: matched.length, exact: true, list };
    },
    cursor: async (query, callOptions) => {
      const rows = await loadRows(callOptions);
      const matched = filterAndSort(
        rows,
        query.filter,
        query.sort,
        now().getTime(),
      );
      const start = query.cursor ? Math.max(0, Number(query.cursor) || 0) : 0;
      const end = start + (query.size ?? matched.length);
      const list = matched
        .slice(start, end)
        .map(row =>
          projectRow(row, fullRecords ? undefined : query.projection),
        );
      return {
        list,
        nextCursor: end < matched.length ? String(end) : null,
      };
    },
    aggregate: async (query, callOptions) => {
      const rows = await loadRows(callOptions);
      const nowMs = now().getTime();
      const matched = filterRows(rows, query.filter, nowMs);
      return runAggregate(matched, query, nowMs);
    },
    ...(descriptor ? { describe: describeLocal(descriptor) } : {}),
  };
}
