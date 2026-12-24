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

import type { CursorPage, CursorQuery } from '@ahoo-wang/wow-client/dsl';
import { dequal } from 'dequal';
import { useCallback, useLayoutEffect, useRef, useState } from 'react';
import { useQueryRunner } from '../internal/useQueryRunner.js';
import type {
  QueryExecutor,
  QueryHookOptions,
  QueryHookReturn,
} from '../types.js';

/**
 * Options of {@link useCursorQuery}: a cursor query without its `cursor`,
 * which the hook owns, and an `execute` that reads one page, as a query
 * client's `cursor` does.
 *
 * `onSuccess` receives each page as it arrives.
 *
 * @template R - One row of a page
 * @template FIELDS - The field names the query may use
 * @template Q - The query type: `CursorQuery` without `cursor` by default
 * @experimental
 */
export interface UseCursorQueryOptions<
  R,
  FIELDS extends string = string,
  Q extends Omit<CursorQuery<FIELDS>, 'cursor'> = Omit<
    CursorQuery<FIELDS>,
    'cursor'
  >,
> extends Omit<QueryHookOptions<Q, CursorPage<R>>, 'execute'> {
  /**
   * Reads one page: the query with the `cursor` of the page, `null` for
   * the first.
   */
  execute: QueryExecutor<Q & { cursor: string | null }, CursorPage<R>>;
}

/**
 * What {@link useCursorQuery} returns: the rows of every page read so far,
 * and how to read the next one.
 *
 * - `items` — the rows of the pages read so far, in order. A new query and
 *   `execute()` start again from the first page with no rows; `reset()`
 *   empties them; `abort()` and an error keep them.
 * - `hasMore` — whether a page follows the last one read, for the query
 *   there is: false while a controlled query is `undefined`, when
 *   `fetchNext()` reads nothing.
 * - `fetchNext()` — reads the next page and appends its rows, from where the
 *   pages stand when it is called, whichever render it came from; it does
 *   nothing while a page is loading or when no page follows. A failed
 *   `fetchNext()` keeps the rows, so calling it again retries that page. A
 *   cursor belongs to the query whose page answered it: once the query or
 *   the request options have changed and not run yet (`autoExecute: false`),
 *   `fetchNext()` reads the first page of the query as it now is.
 * @experimental
 */
export interface UseCursorQueryReturn<
  R,
  FIELDS extends string = string,
  Q extends Omit<CursorQuery<FIELDS>, 'cursor'> = Omit<
    CursorQuery<FIELDS>,
    'cursor'
  >,
> extends Omit<QueryHookReturn<Q, CursorPage<R>>, 'result'> {
  /** The rows of every page read so far, a new array at every page. */
  items: R[];
  /** Whether a page follows the last one read. */
  hasMore: boolean;
  /** Reads the next page and appends its rows. */
  fetchNext: () => Promise<void>;
}

/** The rows read so far, and the cursor of the page after them. */
interface Pages<R> {
  items: R[];
  /** `undefined` before the first page, `null` after the last. */
  nextCursor: string | null | undefined;
}

/**
 * Reads a forward-only cursor query page by page and keeps the rows as
 * state: typically a query client's `cursor`, for a list that grows as the
 * reader scrolls.
 *
 * The hook owns the cursor: every run of the query starts at the first page,
 * and `fetchNext()` hands `execute` the `nextCursor` of the page before.
 * `execute` receives the request options of the run, its `signal` included;
 * hand them on so that a newer query, `abort()` or an unmount cancels the
 * request. The first page is read on mount and whenever `query` or
 * `setQuery()` changes the query; set `autoExecute: false` to read it only
 * through `execute()`.
 *
 * @template R - One row of a page
 * @template FIELDS - The field names the query may use. With a client whose
 *   fields are narrower than `string`, as a generated client's are, pass
 *   them here: TypeScript does not infer them from `execute` once `R` is
 *   given
 *
 * @example
 * ```tsx
 * import type { SnapshotQueryClient, Snapshot } from '@ahoo-wang/wow-client';
 * import { filter } from '@ahoo-wang/wow-client/dsl';
 * import { useCursorQuery } from '@ahoo-wang/wow-react';
 *
 * function PaidOrders({ client }: { client: SnapshotQueryClient<OrderState, OrderFields> }) {
 *   const { items, hasMore, loading, error, fetchNext } = useCursorQuery<Snapshot<OrderState>, OrderFields>({
 *     query: { filter: filter.eq('state.status', 'PAID'), size: 50 },
 *     execute: (query, options) =>
 *       client.cursor(query, options),
 *   });
 *   if (error) return <p role="alert">{error.message}</p>;
 *   return (
 *     <>
 *       <ul>{items.map(order => <li key={order.aggregateId}>{order.state.status}</li>)}</ul>
 *       {hasMore && <button disabled={loading} onClick={() => void fetchNext()}>More</button>}
 *     </>
 *   );
 * }
 * ```
 * @experimental
 */
export function useCursorQuery<R, FIELDS extends string = string>(
  options: UseCursorQueryOptions<
    R,
    FIELDS,
    Omit<CursorQuery<FIELDS>, 'cursor'>
  >,
): UseCursorQueryReturn<R, FIELDS, Omit<CursorQuery<FIELDS>, 'cursor'>>;
/**
 * {@link useCursorQuery} typed by a query `Q` of your own, a subtype of
 * `CursorQuery` without `cursor`, such as one whose literal projection
 * narrows the rows.
 */
export function useCursorQuery<
  R,
  FIELDS extends string = string,
  Q extends Omit<CursorQuery<FIELDS>, 'cursor'> = Omit<
    CursorQuery<FIELDS>,
    'cursor'
  >,
>(
  options: UseCursorQueryOptions<R, FIELDS, Q>,
): UseCursorQueryReturn<R, FIELDS, Q>;
export function useCursorQuery<
  R,
  FIELDS extends string,
  Q extends Omit<CursorQuery<FIELDS>, 'cursor'>,
>(
  options: UseCursorQueryOptions<R, FIELDS, Q>,
): UseCursorQueryReturn<R, FIELDS, Q> {
  const [pages, setPages] = useState<Pages<R>>(noPages);
  // The cursor the next run reads from, set by fetchNext() just before it
  // starts the run; any other run (a new query, execute(), setQuery()) finds
  // none and reads the first page.
  const next = useRef<string | null>(null);
  // Where the pages stand as of now, not as of a render: fetchNext() reads
  // them when it is called, so a handler that awaits one fetchNext() and
  // calls the same one again reads on from the page the first one read.
  // `running` is the signal of the run that is reading a page for the rows,
  // until it ends or the runner aborts it: a run a newer query, abort() or an
  // unmount replaced no longer holds fetchNext() back, however long its
  // execute goes on, and its end does not free the hook for a newer run.
  // `readWith` is the query and request options the pages were read with:
  // their cursor goes with them alone.
  const progress = useRef<{
    nextCursor: string | null | undefined;
    running: AbortSignal | undefined;
    readWith: { query: Q; requestOptions: object } | undefined;
  }>({ nextCursor: undefined, running: undefined, readWith: undefined });
  const latest = useRef(options);
  useLayoutEffect(() => {
    latest.current = options;
  });
  const readPage = options.execute;
  const {
    status,
    loading,
    error,
    problem,
    execute,
    abort,
    reset,
    getQuery,
    setQuery,
  } = useQueryRunner<Q, CursorPage<R>>(
    {
      ...options,
      execute: async (query, options) => {
        const cursor = next.current;
        next.current = null;
        if (cursor === null) {
          progress.current.nextCursor = undefined;
          progress.current.readWith = undefined;
          setPages(noPages());
        }
        progress.current.running = options.signal;
        try {
          const page = await readPage({ ...query, cursor }, options);
          // A run that no longer counts was aborted by the runner: its page
          // belongs to a query the rows have moved on from.
          if (!options.signal.aborted) {
            // The request options the page was read with, but the run's own signal.
            const requestOptions: Record<string, unknown> = { ...options };
            delete requestOptions.signal;
            progress.current.nextCursor = page.nextCursor;
            progress.current.readWith = { query, requestOptions };
            setPages(pages => ({
              items:
                cursor === null
                  ? [...page.list]
                  : [...pages.items, ...page.list],
              nextCursor: page.nextCursor,
            }));
          }
          return page;
        } finally {
          if (progress.current.running === options.signal) {
            progress.current.running = undefined;
          }
        }
      },
    },
    false,
  );
  // A controlled query set to `undefined` leaves nothing to read on from.
  const hasMore =
    typeof pages.nextCursor === 'string' &&
    !('query' in options && options.query === undefined);
  const fetchNext = useCallback(async () => {
    const { nextCursor, running, readWith } = progress.current;
    if (running?.aborted === false || typeof nextCursor !== 'string') return;
    // A query or request options changed since the pages were read, and not
    // run yet: the cursor is no position in that query's order, so its first
    // page is read instead.
    const same =
      readWith !== undefined &&
      dequal(readWith.query, getQuery()) &&
      dequal(readWith.requestOptions, { ...latest.current.requestOptions });
    next.current = same ? nextCursor : null;
    // The runner hands the cursor to the executor before it first awaits;
    // clear it in case the run did not start (no query, unmounted).
    const run = execute();
    next.current = null;
    await run;
  }, [execute, getQuery]);
  const resetPages = useCallback(() => {
    reset();
    progress.current.nextCursor = undefined;
    progress.current.readWith = undefined;
    setPages(noPages());
  }, [reset]);
  return {
    items: pages.items,
    hasMore,
    fetchNext,
    loading,
    error,
    problem,
    status,
    execute,
    abort,
    reset: resetPages,
    getQuery,
    setQuery,
  };
}

function noPages<R>(): Pages<R> {
  return { items: [], nextCursor: undefined };
}
