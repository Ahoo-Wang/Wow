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
  AGGREGATION_LIMITS,
  DEFAULT_PAGINATION,
  FilterOperator,
  HavingExpressionType,
  QueryErrorCodes,
  type AggregationQuery,
  type CursorQuery,
  type ElementFilterExpression,
  type FilterExpression,
  type HavingExpression,
  type PagedQuery,
} from '@ahoo-wang/wow-client/dsl';

const MAX_PAGE_SIZE = 100;
const MAX_PAGE_WINDOW = 10_000;
const MAX_FILTER_NODES = 128;
const MAX_FILTER_VALUES = 1_000;

/** What a refused query breaks, as the service names it (`QueryViolation`). */
interface Violation {
  readonly path: string;
  readonly code: string;
  readonly message: string;
}

/**
 * A query the source refuses, shaped as the `WowProblemError` a query
 * client rejects with (its `problem`, `status`, `code` and `violations`),
 * which the engine reads by its shape: the engine speaks Wow's query
 * language alone and imports none of its clients.
 */
class QueryRefusal extends Error {
  override readonly name = 'QueryRefusal';
  readonly status = 400;
  readonly retry = 'none';
  readonly violations: readonly Violation[];
  readonly problem: Readonly<Record<string, unknown>>;

  constructor(
    readonly code: string,
    title: string,
    violation: Violation,
  ) {
    super(`[${code}] ${violation.message}`);
    this.violations = [violation];
    this.problem = {
      type: `urn:wow:error:${code}`,
      title,
      status: 400,
      code,
      detail: violation.message,
      retry: 'none',
      violations: this.violations,
    };
  }
}

function invalidQuery(path: string, code: string, message: string): Error {
  return new QueryRefusal('wow.query.invalid', 'Invalid query', {
    path,
    code,
    message,
  });
}

/** A cursor the service did not issue (`QueryViolation.InvalidCursor`). */
export const invalidCursor = (): Error =>
  invalidQuery('cursor', QueryErrorCodes.INVALID_CURSOR, 'Invalid cursor.');

/** More groups than the query or entry allows (`QueryViolation.TooManyGroups`). */
export const tooManyGroups = (limit: number): Error =>
  new QueryRefusal('wow.query.too-many-groups', 'Too many groups', {
    path: 'limit',
    code: QueryErrorCodes.TOO_MANY_GROUPS,
    message: `Aggregation has more than [${limit}] groups: name a sort and a limit for a top-N, or raise the limit.`,
  });

function requireRange(
  value: number,
  min: number,
  max: number,
  path: string,
  label: string,
): void {
  if (!Number.isInteger(value) || value < min || value > max)
    throw invalidQuery(
      path,
      QueryErrorCodes.SIZE_OUT_OF_RANGE,
      `${label} must be between ${min} and ${max}, got [${value}].`,
    );
}

/** Enforces the HTTP default page index, size, window, and filter budgets. */
export function checkPagedBudget(query: PagedQuery): void {
  const { index, size } = query.pagination ?? DEFAULT_PAGINATION;
  if (!Number.isInteger(index) || index < 1)
    throw invalidQuery(
      'pagination.index',
      QueryErrorCodes.SIZE_OUT_OF_RANGE,
      `Page index must be at least 1, got [${index}].`,
    );
  requireRange(size, 1, MAX_PAGE_SIZE, 'pagination.size', 'Page size');
  requireRange(index * size, 1, MAX_PAGE_WINDOW, 'pagination', 'Page window');
  checkFilters([query.filter]);
}

/** Enforces the HTTP default cursor size and filter budgets. */
export function checkCursorBudget(query: CursorQuery): void {
  if (query.size !== undefined)
    requireRange(query.size, 1, MAX_PAGE_SIZE, 'size', 'Cursor size');
  checkFilters([query.filter]);
}

/** Enforces the entry's aggregation limit, filter, and having budgets. */
export function checkAggregationBudget(query: AggregationQuery): void {
  if (query.limit !== undefined)
    requireRange(
      query.limit,
      1,
      AGGREGATION_LIMITS.MAX_LIMIT,
      'limit',
      'Aggregation limit',
    );
  const filters: (FilterExpression | ElementFilterExpression)[] = [
    ...(query.filter ? [query.filter] : []),
    ...(query.elements ?? []).flatMap(el => (el.filter ? [el.filter] : [])),
    ...query.metrics.flatMap(m =>
      'filter' in m && m.filter ? [m.filter] : [],
    ),
  ];
  const nodes = checkFilters(filters);
  if (query.having) checkHaving(query.having, nodes);
}

function checkBudgetTree(
  path: string,
  count: { nodes: number },
  values: readonly unknown[] | undefined,
): void {
  if (++count.nodes > MAX_FILTER_NODES)
    throw invalidQuery(
      path,
      QueryErrorCodes.FILTER_TOO_LARGE,
      `Query ${path} exceeds the maximum of ${MAX_FILTER_NODES} nodes.`,
    );
  if (values && values.length > MAX_FILTER_VALUES)
    throw invalidQuery(
      path,
      QueryErrorCodes.FILTER_TOO_LARGE,
      `Query ${path} exceeds the maximum of ${MAX_FILTER_VALUES} values.`,
    );
}

function checkFilters(
  filters: readonly (FilterExpression | ElementFilterExpression)[],
): number {
  const count = { nodes: 0 };
  const walk = (filter: FilterExpression | ElementFilterExpression) => {
    const values =
      'values' in filter && Array.isArray(filter.values)
        ? filter.values
        : undefined;
    checkBudgetTree('filter', count, values);
    if (
      filter.op === FilterOperator.AND ||
      filter.op === FilterOperator.OR ||
      filter.op === FilterOperator.NOR
    )
      for (const child of filter.operands) walk(child);
    else if (filter.op === FilterOperator.ELEMENT_MATCH) walk(filter.predicate);
  };
  for (const filter of filters) walk(filter);
  return count.nodes;
}

function checkHaving(having: HavingExpression, sharedNodes: number): void {
  const count = { nodes: sharedNodes };
  const walk = (node: HavingExpression) => {
    checkBudgetTree(
      'having',
      count,
      node.type === HavingExpressionType.IN ? node.values : undefined,
    );
    if (
      node.type === HavingExpressionType.AND ||
      node.type === HavingExpressionType.OR
    )
      for (const child of node.operands) walk(child);
  };
  walk(having);
}

/**
 * The sorted groups `rows` a query is answered with. One that names both a
 * sort and a limit asks for a top N, and is cut to it; any other with more
 * groups than its limit, Wow's default when it names none, is refused as the
 * service refuses it (`QueryViolation.TooManyGroups`).
 */
export function withinLimit<T>(rows: T[], query: AggregationQuery): T[] {
  const limit = query.limit ?? AGGREGATION_LIMITS.DEFAULT_LIMIT;
  const topN = query.limit !== undefined && (query.sort ?? []).length > 0;
  if (topN || rows.length <= limit) return rows.slice(0, limit);
  throw tooManyGroups(limit);
}
