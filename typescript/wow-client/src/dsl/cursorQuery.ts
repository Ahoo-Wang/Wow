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

import type { FilterExpression } from './filter/index.js';
import { queryFilter } from './queryFilter.js';
import type { Projection } from './projection.js';
import type { FieldSort } from './sort.js';

/**
 * The largest page size the cursor model admits (`CursorQuery` in Wow).
 * Over HTTP the server enforces a smaller, configurable page limit — 100 by
 * default — and answers a larger size with a 400.
 */
const MAX_CURSOR_SIZE = 2_147_483_646;
/** The most sort fields a cursor query may name. */
export const MAX_CURSOR_SORT_FIELDS = 32;

/**
 * The body of a forward-only cursor query, which `QueryModelClient.cursor`
 * sends; build it with {@link cursorQuery}. Unlike a paged query it returns
 * no total, and each page starts where the one before ended.
 */
export interface CursorQuery<FIELDS extends string = string> {
  /** What to match. */
  filter: FilterExpression<FIELDS>;
  /** Which fields to return; all of them when absent. */
  projection?: Projection<FIELDS>;
  /**
   * The order of the rows. The server appends a unique field, so each field
   * may appear once.
   */
  sort?: FieldSort<FIELDS>[];
  /**
   * The rows of one page. Absent, the server's default list size, at most
   * its page size: the descriptor's `limits.defaultListSize` and
   * `limits.maxPageSize` (100 and 100 unless the server configures others).
   */
  size?: number;
  /**
   * Where the page starts: `null` or absent for the first page, then the
   * `nextCursor` of the page before, with the same filter and sort.
   */
  cursor?: string | null;
}

/**
 * What {@link cursorQuery} takes: a cursor query whose `filter` may be
 * absent.
 */
export type CursorQueryOptions<FIELDS extends string = string> = Omit<
  CursorQuery<FIELDS>,
  'filter'
> & {
  /** What to match. Defaults to `filter.matchAll()`. */
  filter?: FilterExpression<FIELDS>;
};

/** One page of a cursor query. */
export interface CursorPage<T> {
  /** The rows of this page. */
  readonly list: readonly T[];
  /** The `cursor` of the next page, or `null` after the last page. */
  readonly nextCursor: string | null;
}

/** A projection input accepted by {@link cursorQuery}, keeping literal `include` arrays readonly. */
type CursorProjectionInput = {
  readonly include?: readonly string[];
  readonly exclude?: readonly string[];
};

/** The field paths named by a cursor projection input `P`. */
type CursorProjectionFields<P extends CursorProjectionInput> =
  | (P extends { readonly include: readonly (infer I extends string)[] }
      ? I
      : never)
  | (P extends { readonly exclude: readonly (infer E extends string)[] }
      ? E
      : never);

/** The field union of a cursor query built from `FIELDS` and projection input `P`. */
type CursorQueryFields<
  FIELDS extends string,
  P extends CursorProjectionInput,
> = string extends FIELDS
  ? [CursorProjectionFields<P>] extends [never]
    ? string
    : CursorProjectionFields<P>
  : FIELDS | CursorProjectionFields<P>;

/** A cursor query whose `projection.include` stays narrow when `P` gives literal `include` paths. */
type NarrowedCursorQuery<
  FIELDS extends string,
  P extends CursorProjectionInput,
> = P extends {
  readonly include: readonly (infer INCLUDE extends string)[];
}
  ? CursorQuery<CursorQueryFields<FIELDS, P>> & {
      readonly projection: { readonly include: readonly INCLUDE[] };
    }
  : CursorQuery<CursorQueryFields<FIELDS, P>>;

/**
 * Builds the body of a cursor query, with the defaults filled in: every
 * record, all fields, no sort, from the start. A `size` is sent only when
 * given; absent, the server pages by its default list size. When
 * `projection.include` names literal paths, they stay narrow so
 * `QueryModelClient.cursor` narrows its records ({@link Projected}).
 *
 * @throws TypeError when `filter` is `null`, `size` is not an integer from 1 to
 *   2,147,483,646, or `sort` names more than
 *   {@link MAX_CURSOR_SORT_FIELDS} fields or a field twice.
 *
 * @example
 * ```typescript
 * const first = await snapshots.cursor(
 *   cursorQuery({ filter: filter.eq('state.status', 'ACTIVE'), size: 50 }),
 * );
 * if (first.nextCursor !== null) {
 *   await snapshots.cursor(
 *     cursorQuery({
 *       filter: filter.eq('state.status', 'ACTIVE'),
 *       size: 50,
 *       cursor: first.nextCursor,
 *     }),
 *   );
 * }
 * ```
 */
export function cursorQuery<
  FIELDS extends string = string,
  const P extends CursorProjectionInput = CursorProjectionInput,
>({
  filter,
  projection = {} as P,
  sort = [],
  size,
  cursor = null,
}: Omit<CursorQueryOptions<FIELDS>, 'projection'> & {
  projection?: P;
} = {}): NarrowedCursorQuery<FIELDS, P> {
  if (
    size !== undefined &&
    (!Number.isInteger(size) || size < 1 || size > MAX_CURSOR_SIZE)
  ) {
    throw new TypeError(`size must be between 1 and ${MAX_CURSOR_SIZE}.`);
  }
  if (sort.length > MAX_CURSOR_SORT_FIELDS) {
    throw new TypeError(
      `sort must contain at most ${MAX_CURSOR_SORT_FIELDS} fields.`,
    );
  }
  // A cursor is a position in one total order, so the gateway appends a unique
  // field and then refuses a repeated one: two directions for the same field
  // would leave the position ambiguous and a page could repeat or skip rows.
  const fields = sort.map(entry => entry.field);
  if (new Set(fields).size !== fields.length) {
    throw new TypeError('Cursor sort fields must be unique.');
  }
  return {
    filter: queryFilter(filter),
    projection,
    sort,
    size,
    cursor,
  } as unknown as NarrowedCursorQuery<FIELDS, P>;
}
