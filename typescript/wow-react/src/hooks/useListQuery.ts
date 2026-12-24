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

import type { ListQuery, ListResult } from '@ahoo-wang/wow-client/dsl';
import { useQueryRunner } from '../internal/useQueryRunner.js';
import type { QueryHookOptions, QueryHookReturn } from '../types.js';

/**
 * Options of {@link useListQuery}: a list query and an `execute` that resolves
 * to its {@link ListResult}.
 *
 * @template R - One row of the list
 * @template FIELDS - The field names the query may use
 * @template Q - The query type: `ListQuery` by default
 * @experimental
 */
export interface UseListQueryOptions<
  R,
  FIELDS extends string = string,
  Q extends ListQuery<FIELDS> = ListQuery<FIELDS>,
> extends QueryHookOptions<Q, ListResult<R>> {}

/**
 * What {@link useListQuery} returns: the {@link ListResult} (`{ list, limited }`)
 * as `result`.
 *
 * @template R - One row of the list
 * @template FIELDS - The field names the query may use
 * @template Q - The query type: `ListQuery` by default
 * @experimental
 */
export interface UseListQueryReturn<
  R,
  FIELDS extends string = string,
  Q extends ListQuery<FIELDS> = ListQuery<FIELDS>,
> extends QueryHookReturn<Q, ListResult<R>> {}

/**
 * Runs a list query through your own `execute` function and keeps the rows
 * as state: typically a query client's `list` or `listState`.
 *
 * `execute` receives the query and the request options of the run, its
 * `signal` included; hand them on so that a newer query, `abort()`
 * or an unmount cancels the request. The query runs on mount and whenever
 * `query` or `setQuery()` changes it; set `autoExecute: false` to run it only
 * through `execute()`.
 *
 * Returns `result` (`{ list, limited }`, or `undefined` before the first success),
 * `loading`, `error`, `problem`, `status`, `execute`, `abort`, `reset`, `getQuery` and
 * `setQuery`.
 *
 * @template R - One row of the list
 * @template FIELDS - The field names the query may use. With a client whose
 *   fields are narrower than `string`, as a generated client's are, pass
 *   them here: TypeScript does not infer them from `execute` once `R` is given
 *
 * @example
 * ```tsx
 * import type { SnapshotQueryClient, Snapshot } from '@ahoo-wang/wow-client';
 * import { desc, filter, listQuery } from '@ahoo-wang/wow-client/dsl';
 * import { useListQuery } from '@ahoo-wang/wow-react';
 *
 * function LatestOrders({ client }: { client: SnapshotQueryClient<OrderState, OrderFields> }) {
 *   const { result, loading, error } = useListQuery<Snapshot<OrderState>, OrderFields>({
 *     initialQuery: listQuery({
 *       filter: filter.eq('state.status', 'PAID'),
 *       sort: [desc('createTime')],
 *       limit: 20,
 *     }),
 *     execute: (query, options) =>
 *       client.list(query, options),
 *   });
 *   if (error) return <p role="alert">{error.message}</p>;
 *   if (loading || !result) return <p>Loading…</p>;
 *   return <ul>{result.list.map(order => <li key={order.aggregateId}>{order.state.status}</li>)}</ul>;
 * }
 * ```
 * @experimental
 */
export function useListQuery<R, FIELDS extends string = string>(
  options: UseListQueryOptions<R, FIELDS, ListQuery<FIELDS>>,
): UseListQueryReturn<R, FIELDS, ListQuery<FIELDS>>;
/**
 * {@link useListQuery} typed by a query `Q` of your own, a subtype of
 * `ListQuery`, such as one whose literal projection narrows the result.
 */
export function useListQuery<
  R,
  FIELDS extends string = string,
  Q extends ListQuery<FIELDS> = ListQuery<FIELDS>,
>(options: UseListQueryOptions<R, FIELDS, Q>): UseListQueryReturn<R, FIELDS, Q>;
export function useListQuery<
  R,
  FIELDS extends string,
  Q extends ListQuery<FIELDS>,
>(
  options: UseListQueryOptions<R, FIELDS, Q>,
): UseListQueryReturn<R, FIELDS, Q> {
  return useQueryRunner<Q, ListResult<R>>(options);
}
