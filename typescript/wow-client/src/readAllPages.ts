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

import type { FilterExpression } from './dsl/filter/types.js';
import type { Projected } from './dsl/projection.js';
import type { PagedList, PagedQuery } from './dsl/queryable.js';
import type { FieldSort } from './dsl/sort.js';
import type { QueryOptions, ReadFreshness } from './freshness.js';
import type { Including } from './queries.js';

const DEFAULT_PAGE_SIZE = 100;
const DEFAULT_MAX_PAGES = 100;
const DEFAULT_TIE_BREAKER = 'aggregateId';
const MATCH_ALL: FilterExpression<never> = { op: 'match-all' };

/**
 * A client (such as `QueryModelClient` or `SnapshotQueryClient`) whose `paged`
 * method fetches one page of records.
 */
export interface PagedClient<R, FIELDS extends string = string> {
  /** Fetches a single page matching `query`. */
  paged(
    query: PagedQuery<FIELDS>,
    options?: QueryOptions,
  ): Promise<Pick<PagedList<R>, 'list'>>;
}

/** A function that fetches a single page matching `query`. */
export type PagedExecutor<R, FIELDS extends string = string> = (
  query: PagedQuery<FIELDS>,
  options?: QueryOptions,
) => Promise<Pick<PagedList<R>, 'list'>>;

/** Either a {@link PagedClient} or a {@link PagedExecutor}. */
export type PagedSource<R, FIELDS extends string = string> =
  PagedClient<R, FIELDS> | PagedExecutor<R, FIELDS>;

/**
 * A paged query without `pagination` or `total`, which {@link iterateAll} and
 * {@link readAllPages} manage automatically.
 */
export type AllPagesQuery<FIELDS extends string = string> = Omit<
  PagedQuery<FIELDS>,
  'filter' | 'pagination' | 'total'
> & {
  /** What to match. Defaults to `filter.matchAll()`. */
  filter?: FilterExpression<FIELDS>;
};

/** Options for {@link iterateAll} and {@link readAllPages}. */
export interface ReadAllPagesOptions extends QueryOptions {
  /**
   * Called once per fetched page in page order with that page's parsed
   * `Wow-Freshness` header (`'unknown'` when absent). Because pages are read
   * one after another, callers aggregating freshness across the whole read
   * should keep the worst value (`'rebuilding' > 'behind' > 'unknown' > 'current'`).
   */
  readonly onFreshness?: (freshness: ReadFreshness) => void;
  /**
   * Rows requested per page. Defaults to `100` (Wow's default maximum page
   * size). Must be a positive integer.
   */
  readonly pageSize?: number;
  /**
   * Maximum number of pages to request before failing with a `RangeError`.
   * Defaults to `100` (reads up to 9,999 rows at the default `pageSize` of
   * `100`, staying within Wow's default `maxPageWindow` of 10,000). Because
   * `total: 'none'` needs one trailing short or empty page to confirm the end
   * of a full page, a result set of `maxPages * pageSize` rows or more fails
   * with `RangeError` unless `maxPages` allows that confirming page. Must be a
   * positive integer.
   */
  readonly maxPages?: number;
  /**
   * Maximum number of records to yield or collect before failing with a
   * `RangeError`. Absent means bounded only by `maxPages`. Must be a positive
   * integer when given.
   */
  readonly maxItems?: number;
  /**
   * Deterministic tie-breaker field appended as `'asc'` when not already
   * present in `query.sort`. Defaults to `'aggregateId'`. Pass `false` to
   * disable appending a tie-breaker sort.
   */
  readonly tieBreaker?: string | false;
}

function assertPositiveInteger(value: number, name: string): void {
  if (!Number.isInteger(value) || value < 1) {
    throw new RangeError(`${name} must be a positive integer, got ${value}`);
  }
}

function buildSort<FIELDS extends string>(
  input: readonly FieldSort<FIELDS>[] | undefined,
  tieBreaker: string | false,
): FieldSort<FIELDS>[] | undefined {
  if (tieBreaker === false) {
    return input === undefined ? undefined : [...input];
  }
  const sort: FieldSort<FIELDS>[] = input === undefined ? [] : [...input];
  if (!sort.some(item => item.field === tieBreaker)) {
    sort.push({ field: tieBreaker as FIELDS, direction: 'asc' });
  }
  return sort;
}

function toRequestOptions(
  options: ReadAllPagesOptions,
): QueryOptions | undefined {
  const copy: Record<string, unknown> = { ...options };
  delete copy.pageSize;
  delete copy.maxPages;
  delete copy.maxItems;
  delete copy.tieBreaker;
  return Object.keys(copy).length === 0 ? undefined : (copy as QueryOptions);
}

/**
 * Iterates all records matching `query` page by page, narrowing each yielded
 * record to `query.projection.include` ({@link Projected}). The pages are
 * offset pages read one after another: not a consistent read of a set that
 * is being written (see the overload below, and `cursor()`).
 */
export function iterateAll<
  R,
  FIELDS extends string = string,
  const INCLUDE extends FIELDS = FIELDS,
>(
  source: PagedSource<R, FIELDS>,
  query: Including<AllPagesQuery<FIELDS>, INCLUDE>,
  options?: ReadAllPagesOptions,
): AsyncGenerator<Projected<R, INCLUDE>, void, undefined>;
/**
 * Iterates all records matching `query` page by page using `total: 'none'` and
 * a deterministic tie-breaker sort (`aggregateId` ascending by default).
 *
 * Throws `RangeError` if the result set exceeds `maxItems` or does not end with
 * a short page within `maxPages` requests (reading up to
 * `maxPages * pageSize - 1` rows — 9,999 at the defaults — because a full page
 * needs one more page to confirm the end), avoiding silently truncated
 * collections. Honors `options.signal` before each page request and stops
 * fetching when the caller breaks out of iteration.
 *
 * The pages are numbered and read one after another, each against the set as
 * it stands when it is asked for: a record added, removed or moved by its
 * sort key between two pages shifts every later page, so a record may be
 * missed or returned twice, and the result is not a consistent read of a set
 * that is being written. The tie-breaker makes the order deterministic, not
 * the set still. Read such a set with the query client's forward-only
 * `cursor()`, which additions and removals do not shift; sorted by a key
 * that does not change, it misses nothing (#9884).
 */
export function iterateAll<R, FIELDS extends string = string>(
  source: PagedSource<R, FIELDS>,
  query?: AllPagesQuery<FIELDS>,
  options?: ReadAllPagesOptions,
): AsyncGenerator<R, void, undefined>;
export async function* iterateAll<R, FIELDS extends string = string>(
  source: PagedSource<R, FIELDS>,
  query: AllPagesQuery<FIELDS> = {},
  options: ReadAllPagesOptions = {},
): AsyncGenerator<R, void, undefined> {
  const pageSize = options.pageSize ?? DEFAULT_PAGE_SIZE;
  const maxPages = options.maxPages ?? DEFAULT_MAX_PAGES;
  const maxItems = options.maxItems;
  const tieBreaker =
    options.tieBreaker === undefined ? DEFAULT_TIE_BREAKER : options.tieBreaker;

  assertPositiveInteger(pageSize, 'pageSize');
  assertPositiveInteger(maxPages, 'maxPages');
  if (maxItems !== undefined) {
    assertPositiveInteger(maxItems, 'maxItems');
  }

  const sort = buildSort(query.sort, tieBreaker);
  const requestOptions = toRequestOptions(options);
  const signal = options.signal;
  let yielded = 0;

  for (let index = 1; index <= maxPages; index += 1) {
    signal?.throwIfAborted();
    const pageQuery: PagedQuery<FIELDS> = {
      ...query,
      filter: query.filter ?? MATCH_ALL,
      ...(sort === undefined ? {} : { sort }),
      total: 'none',
      pagination: { index, size: pageSize },
    };
    const page =
      typeof source === 'function'
        ? await source(pageQuery, requestOptions)
        : await source.paged(pageQuery, requestOptions);
    if (!Array.isArray(page?.list)) {
      throw new TypeError(
        'Expected paged query result to contain a list array',
      );
    }
    for (const item of page.list) {
      signal?.throwIfAborted();
      yielded += 1;
      if (maxItems !== undefined && yielded > maxItems) {
        throw new RangeError(`readAllPages exceeded maxItems (${maxItems})`);
      }
      yield item;
    }
    if (page.list.length < pageSize) {
      return;
    }
  }

  throw new RangeError(`readAllPages exceeded maxPages (${maxPages})`);
}

/**
 * Collects all records matching `query` across pages into an array, narrowing
 * each record to `query.projection.include` ({@link Projected}). The pages are
 * offset pages read one after another: not a consistent read of a set that
 * is being written (see the overload below, and `cursor()`).
 */
export function readAllPages<
  R,
  FIELDS extends string = string,
  const INCLUDE extends FIELDS = FIELDS,
>(
  source: PagedSource<R, FIELDS>,
  query: Including<AllPagesQuery<FIELDS>, INCLUDE>,
  options?: ReadAllPagesOptions,
): Promise<Projected<R, INCLUDE>[]>;
/**
 * Collects all records matching `query` across pages into an array using
 * {@link iterateAll}, with `total: 'none'`, deterministic tie-breaker sorting
 * (`aggregateId` ascending by default), `AbortSignal` support, and configurable
 * `maxPages` / `maxItems` bounds.
 *
 * The pages are numbered and read one after another, each against the set as
 * it stands when it is asked for: a record added, removed or moved by its
 * sort key between two pages shifts every later page, so a record may be
 * missed or returned twice, and the result is not a consistent read of a set
 * that is being written. The tie-breaker makes the order deterministic, not
 * the set still. Read such a set with the query client's forward-only
 * `cursor()`, which additions and removals do not shift; sorted by a key
 * that does not change, it misses nothing (#9884).
 */
export function readAllPages<R, FIELDS extends string = string>(
  source: PagedSource<R, FIELDS>,
  query?: AllPagesQuery<FIELDS>,
  options?: ReadAllPagesOptions,
): Promise<R[]>;
export async function readAllPages<R, FIELDS extends string = string>(
  source: PagedSource<R, FIELDS>,
  query: AllPagesQuery<FIELDS> = {},
  options: ReadAllPagesOptions = {},
): Promise<R[]> {
  const items: R[] = [];
  for await (const item of iterateAll(source, query, options)) {
    items.push(item);
  }
  return items;
}
