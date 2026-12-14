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

import { type FilterCapable } from './filter/index.js';
import { queryFilter } from './queryFilter.js';
import { type SortCapable } from './sort.js';
import { DEFAULT_PAGINATION, type Pagination } from './pagination.js';
import { type ProjectionCapable } from './projection.js';

/**
 * A query that filters, projects and sorts with Wow's `FilterExpression`;
 * Kotlin's `Queryable`.
 */
export interface Queryable<FIELDS extends string = string>
  extends
    FilterCapable<FIELDS>,
    ProjectionCapable<FIELDS>,
    SortCapable<FIELDS> {}

/**
 * The body of a `single` query: the first match of the filter, or nothing;
 * Kotlin's `SingleQuery`.
 */
// eslint-disable-next-line @typescript-eslint/no-empty-object-type
export interface SingleQuery<
  FIELDS extends string = string,
> extends Queryable<FIELDS> {}

/** The body of a `list` or `stream` query; Kotlin's `ListQuery`. */
export interface ListQuery<
  FIELDS extends string = string,
> extends Queryable<FIELDS> {
  /**
   * The most rows to return, at least 1. Absent, the server applies its
   * default list size (100 unless it configures another). A limit below 1 is
   * refused with 400 `wow.query.malformed`, and so is a value above the
   * server's maximum list size (1000 by default) with 400
   * `wow.query.invalid`.
   */
  limit?: number;
}

/**
 * What a `list` query answers: the matching records up to the query's limit
 * (the server's default when absent), and whether more records matched than
 * were returned.
 */
export interface ListResult<T> {
  readonly list: readonly T[];
  readonly limited: boolean;
}

/** How a paged query counts its total (`TotalMode`). */
export type TotalMode = 'exact' | 'bounded' | 'none';

/**
 * The body of a `paged` query: a page, and how its total is counted;
 * Kotlin's `PagedQuery`.
 */
export interface PagedQuery<
  FIELDS extends string = string,
> extends Queryable<FIELDS> {
  /** Which page; the first page of ten when absent. */
  pagination?: Pagination;
  /** `bounded` (the server's default) counts up to the budget's limit. */
  total?: TotalMode;
}

/**
 * A page of a paged query: `total` is exact when `exact`, a lower bound
 * otherwise, and null for total `none`. Kotlin's `PagedList`.
 */
export interface PagedList<T> {
  readonly total: number | null;
  readonly exact: boolean;
  readonly list: readonly T[];
}

/** A count of a query route. */
export interface CountQuery<
  FIELDS extends string = string,
> extends FilterCapable<FIELDS> {
  /** The most matches to count; the budget's default when absent. */
  limit?: number;
}

/** What a count answers: exact below its limit, else the limit itself. */
export interface CountResult {
  readonly count: number;
  readonly exact: boolean;
}

/** A projection input accepted by query factories, keeping literal `include` arrays readonly. */
type ProjectionInput = {
  readonly include?: readonly string[];
  readonly exclude?: readonly string[];
};

/** What `singleQuery`, `listQuery` and `pagedQuery` take in common. */
type QueryOptions<
  FIELDS extends string = string,
  P extends ProjectionInput = ProjectionInput,
> = Omit<Partial<Queryable<FIELDS>>, 'projection'> & {
  projection?: P;
};

/** The field paths named by a projection input `P`. */
type ProjectionFields<P extends ProjectionInput> =
  | (P extends { readonly include: readonly (infer I extends string)[] }
      ? I
      : never)
  | (P extends { readonly exclude: readonly (infer E extends string)[] }
      ? E
      : never);

/** The field union of a query built from `FIELDS` and projection input `P`. */
type QueryFields<
  FIELDS extends string,
  P extends ProjectionInput,
> = string extends FIELDS
  ? [ProjectionFields<P>] extends [never]
    ? string
    : ProjectionFields<P>
  : FIELDS | ProjectionFields<P>;

/** A query `Q` whose `projection.include` stays narrow when `P` gives literal `include` paths. */
type NarrowedQuery<Q, P extends ProjectionInput> = P extends {
  readonly include: readonly (infer INCLUDE extends string)[];
}
  ? Q & { readonly projection: { readonly include: readonly INCLUDE[] } }
  : Q;

/**
 * Builds the body of a `single` query. When `projection.include` names literal
 * paths, they stay narrow so `QueryModelClient.single` narrows its result
 * ({@link Projected}).
 *
 * @param options.filter - What to match. Defaults to `filter.matchAll()`.
 * @param options.projection - Which fields to return. Optional.
 * @param options.sort - Which match counts as the first. Optional.
 * @throws TypeError when `filter` is `null`.
 *
 * @example
 * ```typescript
 * singleQuery({ filter: filter.eq('status', 'ACTIVE') });
 * ```
 */
export function singleQuery<
  FIELDS extends string = string,
  const P extends ProjectionInput = ProjectionInput,
>({
  filter,
  projection,
  sort,
}: QueryOptions<FIELDS, P> = {}): NarrowedQuery<
  SingleQuery<QueryFields<FIELDS, P>>,
  P
> {
  return { filter: queryFilter(filter), projection, sort } as NarrowedQuery<
    SingleQuery<QueryFields<FIELDS, P>>,
    P
  >;
}

/**
 * Builds the body of a `list` or `stream` query. When `projection.include`
 * names literal paths, they stay narrow so `QueryModelClient.list`, `stream`
 * and `streamRows` narrow their records ({@link Projected}).
 *
 * @param options.filter - What to match. Defaults to `filter.matchAll()`.
 * @param options.projection - Which fields to return. Optional.
 * @param options.sort - The order of the rows. Optional.
 * @param options.limit - The most rows to return. Absent is sent as absent:
 *   Wow 9.1.5 and later apply the server's default list size, Wow 8.11 to
 *   9.1.3 reject the query, so pass it for those servers; see
 *   {@link ListQuery.limit}.
 * @throws TypeError when `filter` is `null`.
 *
 * @example
 * ```typescript
 * listQuery({ filter: filter.eq('status', 'ACTIVE'), limit: 20 });
 * ```
 */
export function listQuery<
  FIELDS extends string = string,
  const P extends ProjectionInput = ProjectionInput,
>({
  filter,
  projection,
  sort,
  limit,
}: QueryOptions<FIELDS, P> & { limit?: number } = {}): NarrowedQuery<
  ListQuery<QueryFields<FIELDS, P>>,
  P
> {
  return {
    filter: queryFilter(filter),
    projection,
    sort,
    limit,
  } as NarrowedQuery<ListQuery<QueryFields<FIELDS, P>>, P>;
}

/**
 * Builds the body of a `paged` query. When `projection.include` names literal
 * paths, they stay narrow so `QueryModelClient.paged` narrows its records
 * ({@link Projected}).
 *
 * @param options.filter - What to match. Defaults to `filter.matchAll()`.
 * @param options.projection - Which fields to return. Optional.
 * @param options.sort - The order of the rows. Optional.
 * @param options.pagination - Which page. Defaults to a copy of
 *   {@link DEFAULT_PAGINATION}: the first page of ten.
 * @param options.total - How the total is counted ({@link TotalMode}).
 *   Absent is sent as absent: the server counts `bounded`.
 * @throws TypeError when `filter` is `null`.
 *
 * @example
 * ```typescript
 * pagedQuery({ filter: filter.matchAll(), pagination: { index: 2, size: 20 }, total: 'exact' });
 * ```
 */
export function pagedQuery<
  FIELDS extends string = string,
  const P extends ProjectionInput = ProjectionInput,
>({
  filter,
  projection,
  sort,
  pagination = { ...DEFAULT_PAGINATION },
  total,
}: QueryOptions<FIELDS, P> & {
  pagination?: Pagination;
  total?: TotalMode;
} = {}): NarrowedQuery<PagedQuery<QueryFields<FIELDS, P>>, P> {
  return {
    filter: queryFilter(filter),
    projection,
    sort,
    pagination,
    total,
  } as NarrowedQuery<PagedQuery<QueryFields<FIELDS, P>>, P>;
}
