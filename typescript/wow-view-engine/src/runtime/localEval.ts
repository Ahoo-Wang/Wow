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

import type {
  AggregationMetric,
  AggregationQuery,
  AggregationResult,
  ElementFilterExpression,
  FieldSort,
  FilterExpression,
  Projection,
} from '@ahoo-wang/wow-client/dsl';
import { AGGREGATION_LIMITS } from '@ahoo-wang/wow-client/dsl';
import {
  AggregationExpressionTypes,
  AggregationFunctions,
  AggregationGroupTypes,
  AggregationMetricTypes,
  DeletionStates,
  FilterOperators,
  SearchModes,
  SortDirections,
  StringComparisons,
  compareNumbers,
  isExactNumberText,
  type RecordData,
} from '../model/index.js';
import { readPath } from '../record/path.js';

type AnyFilter = FilterExpression | ElementFilterExpression;

/**
 * A query this evaluator does not answer, refused whole: a condition, a group
 * or a metric it left out would be an answer to another question.
 */
function unanswered(what: string): never {
  throw new Error(
    `localSource does not answer ${what}: ask a Wow query model, or leave it out of the source's descriptor.`,
  );
}

function scalarText(value: unknown): string {
  if (
    typeof value === 'string' ||
    typeof value === 'number' ||
    typeof value === 'boolean' ||
    typeof value === 'bigint'
  ) {
    return String(value);
  }
  return '';
}

function hasDeletion(expr: AnyFilter | undefined): boolean {
  if (!expr) return false;
  if (expr.op === FilterOperators.DELETION) return true;
  if (
    expr.op === FilterOperators.AND ||
    expr.op === FilterOperators.OR ||
    expr.op === FilterOperators.NOR
  ) {
    return expr.operands.some(hasDeletion);
  }
  return false;
}

export function filterRows<T extends RecordData>(
  rows: readonly T[],
  expr: FilterExpression | undefined,
  nowMs: number,
): T[] {
  const skipDeleted = !hasDeletion(expr);
  return rows.filter(row => {
    if (skipDeleted && row.deleted === true) return false;
    return expr ? matchFilter(row, expr, nowMs) : true;
  });
}

export function filterAndSort<T extends RecordData>(
  rows: readonly T[],
  expr: FilterExpression | undefined,
  sort: readonly FieldSort[] | undefined,
  nowMs: number,
): T[] {
  const matched = filterRows(rows, expr, nowMs);
  if (!sort || sort.length === 0) return matched;
  return [...matched].sort((left, right) => compareRows(left, right, sort));
}

function matchFilter(row: unknown, expr: AnyFilter, nowMs: number): boolean {
  switch (expr.op) {
    case FilterOperators.MATCH_ALL:
      return true;
    case FilterOperators.MATCH_NONE:
      return false;
    case FilterOperators.AND:
      return expr.operands.every(child => matchFilter(row, child, nowMs));
    case FilterOperators.OR:
      return expr.operands.some(child => matchFilter(row, child, nowMs));
    case FilterOperators.NOR:
      return !expr.operands.some(child => matchFilter(row, child, nowMs));
    case FilterOperators.DELETION:
      return matchDeletion(row, expr.state);
    case FilterOperators.ID:
    case FilterOperators.AGGREGATE_ID:
      return readPath(row, 'aggregateId') === expr.value;
    case FilterOperators.IDS:
    case FilterOperators.AGGREGATE_IDS:
      return expr.values.includes(scalarText(readPath(row, 'aggregateId')));
    case FilterOperators.TENANT_ID:
      return readPath(row, 'tenantId') === expr.value;
    case FilterOperators.OWNER_ID:
      return readPath(row, 'ownerId') === expr.value;
    case FilterOperators.SPACE_ID:
      return readPath(row, 'spaceId') === expr.value;
    case FilterOperators.ELEMENT_MATCH: {
      const list = readPath(row, expr.field);
      return (
        Array.isArray(list) &&
        list.some(item => matchFilter(item, expr.predicate, nowMs))
      );
    }
    case FilterOperators.SEARCH:
      return matchSearch(row, expr);
    default:
      return matchFieldOp(row, expr, nowMs);
  }
}

function matchDeletion(row: unknown, state: string): boolean {
  const deleted = readPath(row, 'deleted') === true;
  if (state === DeletionStates.DELETED) return deleted;
  if (state === DeletionStates.ACTIVE) return !deleted;
  return true;
}

/**
 * A search of the fields it names, for one term or a phrase, as text found
 * in a field. One with no fields (the backend's default fields) or of more
 * than one term (how the index splits and weighs them) is the backend's.
 */
function matchSearch(
  row: unknown,
  expr: { query: string; fields?: readonly string[]; mode?: string },
): boolean {
  const needle = expr.query.trim().toLowerCase();
  if (needle === '') return true;
  const fields = expr.fields ?? [];
  if (fields.length === 0) unanswered('a search of the default fields');
  if (expr.mode !== SearchModes.PHRASE && /\s/.test(needle))
    unanswered('a search of more than one term');
  return fields.some(field => {
    const text = scalarText(readPath(row, field));
    return text !== '' && text.toLowerCase().includes(needle);
  });
}

const DURATION =
  /^(-)?P(?:(\d+(?:\.\d+)?)D)?(?:T(?:(\d+(?:\.\d+)?)H)?(?:(\d+(?:\.\d+)?)M)?(?:(\d+(?:\.\d+)?)S)?)?$/;

/**
 * The milliseconds of a time filter's ISO-8601 offset, in days, hours,
 * minutes and seconds; one in years, months or weeks is the server's.
 */
function offsetOf(expr: AnyFilter): number {
  const offset = 'offset' in expr ? expr.offset : undefined;
  const parts =
    typeof offset === 'string' && offset !== 'P' && !offset.endsWith('T')
      ? DURATION.exec(offset)
      : null;
  if (!parts) return unanswered(`the offset "${String(offset)}"`);
  const [, minus, days, hours, minutes, seconds] = parts;
  const ms =
    Number(days ?? 0) * 86_400_000 +
    Number(hours ?? 0) * 3_600_000 +
    Number(minutes ?? 0) * 60_000 +
    Number(seconds ?? 0) * 1_000;
  return minus ? -ms : ms;
}

function matchFieldOp(row: unknown, expr: AnyFilter, nowMs: number): boolean {
  if (!('field' in expr) || typeof expr.field !== 'string')
    return unanswered(`the filter operator "${expr.op}"`);
  const raw = readPath(row, expr.field);
  const candidates = Array.isArray(raw) ? raw : [raw];
  // No value is neither below nor above one.
  const ranged = candidates.filter(item => (item ?? null) !== null);
  switch (expr.op) {
    case FilterOperators.EQ:
      return candidates.some(item => sameScalar(item, expr.value));
    case FilterOperators.NE:
      return candidates.every(item => !sameScalar(item, expr.value));
    case FilterOperators.IN:
      return candidates.some(item =>
        (expr.values as readonly unknown[]).some(v => sameScalar(item, v)),
      );
    case FilterOperators.NOT_IN:
      return candidates.every(
        item =>
          !(expr.values as readonly unknown[]).some(v => sameScalar(item, v)),
      );
    case FilterOperators.GT:
      return ranged.some(item => compareScalar(item, expr.value) > 0);
    case FilterOperators.GTE:
      return ranged.some(item => compareScalar(item, expr.value) >= 0);
    case FilterOperators.LT:
      return ranged.some(item => compareScalar(item, expr.value) < 0);
    case FilterOperators.LTE:
      return ranged.some(item => compareScalar(item, expr.value) <= 0);
    case FilterOperators.BETWEEN:
      return ranged.some(
        item =>
          compareScalar(item, expr.lowerBound) >= 0 &&
          compareScalar(item, expr.upperBound) <= 0,
      );
    case FilterOperators.CONTAINS:
    case FilterOperators.STARTS_WITH:
    case FilterOperators.ENDS_WITH:
      return matchStringOp(candidates, expr);
    case FilterOperators.IS_NULL:
      return raw === null || raw === undefined;
    case FilterOperators.IS_NOT_NULL:
      return raw !== null && raw !== undefined;
    case FilterOperators.IS_EMPTY:
      return isEmptyValue(raw);
    case FilterOperators.IS_EMPTY_STRING:
      return raw === '';
    case FilterOperators.IS_NOT_EMPTY_STRING:
      return typeof raw === 'string' && raw !== '';
    case FilterOperators.EXISTS:
      return raw !== undefined;
    case FilterOperators.NOT_EXISTS:
      return raw === undefined;
    case FilterOperators.CONTAINS_ALL:
      return (
        Array.isArray(raw) &&
        (expr.values as readonly unknown[]).every(v => raw.includes(v))
      );
    case FilterOperators.BEFORE_NOW:
      return typeof raw === 'number' && raw < nowMs + offsetOf(expr);
    case FilterOperators.AFTER_NOW:
      return typeof raw === 'number' && raw > nowMs + offsetOf(expr);
    default:
      return unanswered(`the filter operator "${expr.op}"`);
  }
}

function matchStringOp(
  candidates: readonly unknown[],
  expr: { op: string; value: string; stringComparison?: string },
): boolean {
  const ignoreCase =
    expr.stringComparison === StringComparisons.CASE_INSENSITIVE;
  const needle = ignoreCase ? expr.value.toLowerCase() : expr.value;
  return candidates.some(item => {
    if (typeof item !== 'string') return false;
    const hay = ignoreCase ? item.toLowerCase() : item;
    if (expr.op === FilterOperators.STARTS_WITH) return hay.startsWith(needle);
    if (expr.op === FilterOperators.ENDS_WITH) return hay.endsWith(needle);
    return hay.includes(needle);
  });
}

function isEmptyValue(raw: unknown): boolean {
  if (raw === null || raw === undefined || raw === '') return true;
  if (Array.isArray(raw)) return raw.length === 0;
  return false;
}

/**
 * Whether two values are compared as numbers: a number with a number, or a
 * number with one kept as exact text (`'12.50'` is above 5). Text with text
 * stays text, as a server compares a text field of codes.
 */
function asNumbers(left: unknown, right: unknown): boolean {
  return (
    (typeof left === 'number' || typeof right === 'number') &&
    isNumericValue(left) &&
    isNumericValue(right)
  );
}

/** Whether a field's value is the one asked for (`eq`, `in`). */
function sameScalar(left: unknown, right: unknown): boolean {
  return (
    left === right ||
    (asNumbers(left, right) &&
      compareNumbers(
        left as number | `${number}`,
        right as number | `${number}`,
      ) === 0)
  );
}

/** Two values of a field measured by a number metric: numbers kept as text are numbers. */
function compareMeasured(left: unknown, right: unknown): number {
  return isNumericValue(left) && isNumericValue(right)
    ? compareNumbers(left, right)
    : compareScalar(left, right);
}

function compareScalar(left: unknown, right: unknown): number {
  if (left === right) return 0;
  if (left === null || left === undefined) return -1;
  if (right === null || right === undefined) return 1;
  if (asNumbers(left, right))
    return compareNumbers(
      left as number | `${number}`,
      right as number | `${number}`,
    );
  return scalarText(left).localeCompare(scalarText(right));
}

function compareRows(
  left: RecordData,
  right: RecordData,
  sort: readonly FieldSort[],
): number {
  for (const entry of sort) {
    const a = readPath(left, entry.field);
    const b = readPath(right, entry.field);
    if (a === b) continue;
    if (a === null || a === undefined) return 1;
    if (b === null || b === undefined) return -1;
    const cmp = compareScalar(a, b);
    if (cmp !== 0) {
      return entry.direction === SortDirections.DESC ? -cmp : cmp;
    }
  }
  return 0;
}

export function projectRow(
  row: RecordData,
  projection: Projection | undefined,
): RecordData {
  if (!projection || !projection.include || projection.include.length === 0) {
    return row;
  }
  const out: Record<string, unknown> = {};
  for (const path of projection.include) {
    const val = readPath(row, path);
    if (val !== undefined) assignPath(out, path, val);
  }
  return out;
}

function assignPath(
  target: Record<string, unknown>,
  path: string,
  value: unknown,
): void {
  const parts = path.split('.').filter(Boolean);
  let cursor = target;
  for (let i = 0; i < parts.length - 1; i += 1) {
    const key = parts[i];
    const next = cursor[key];
    if (typeof next !== 'object' || next === null || Array.isArray(next)) {
      cursor[key] = {};
    }
    cursor = cursor[key] as Record<string, unknown>;
  }
  const leaf = parts[parts.length - 1];
  if (leaf !== undefined) cursor[leaf] = value;
}

/** Refuses an aggregation that asks for more than is worked out here. */
function admitAggregate(query: AggregationQuery): void {
  if (query.having) unanswered('a having');
  if (query.elements?.length) unanswered('an expansion of elements');
  for (const group of query.groupBy ?? []) {
    if (group.type !== AggregationGroupTypes.TERMS)
      unanswered(`a group of type "${group.type}"`);
    if (!('field' in group) || typeof group.field !== 'string')
      unanswered('a group by a computed value');
  }
  for (const metric of query.metrics) {
    if (!ANSWERED_METRICS.has(metric.type))
      unanswered(`a metric of type "${metric.type}"`);
    if ('expression' in metric && fieldOfMetric(metric) === undefined)
      unanswered('a metric over a computed value');
    if (
      metric.type === AggregationMetricTypes.NUMERIC &&
      !ANSWERED_FUNCTIONS.has(metric.function)
    )
      unanswered(`the function "${metric.function}"`);
  }
}

const ANSWERED_METRICS: ReadonlySet<string> = new Set([
  AggregationMetricTypes.COUNT,
  AggregationMetricTypes.NUMERIC,
  AggregationMetricTypes.DISTINCT_COUNT,
  AggregationMetricTypes.ANY,
  AggregationMetricTypes.FIRST,
  AggregationMetricTypes.LAST,
]);

const ANSWERED_FUNCTIONS: ReadonlySet<string> = new Set([
  AggregationFunctions.SUM,
  AggregationFunctions.AVG,
  AggregationFunctions.MIN,
  AggregationFunctions.MAX,
]);

export function runAggregate(
  rows: readonly RecordData[],
  query: AggregationQuery,
  nowMs: number,
): AggregationResult<object> {
  admitAggregate(query);
  const groups = query.groupBy ?? [];
  if (groups.length === 0) {
    return { rows: [computeMetrics(rows, query.metrics, nowMs)] };
  }
  const buckets = new Map<
    string,
    { keys: Record<string, unknown>; items: RecordData[] }
  >();
  for (const row of rows) {
    const keys: Record<string, unknown> = {};
    const parts: string[] = [];
    for (const group of groups) {
      const rawField: unknown = 'field' in group ? group.field : undefined;
      const field = typeof rawField === 'string' ? rawField : '';
      const alias = group.alias ?? field;
      // A record that has no value is in the group of the key for it.
      const missing = 'missingKey' in group ? group.missingKey : undefined;
      const val = readPath(row, field) ?? missing ?? null;
      keys[alias] = val;
      parts.push(JSON.stringify(val));
    }
    const bucketKey = parts.join('\u0000');
    const existing = buckets.get(bucketKey);
    if (existing) existing.items.push(row);
    else buckets.set(bucketKey, { keys, items: [row] });
  }
  let resultRows: RecordData[] = [...buckets.values()].map(bucket => ({
    ...bucket.keys,
    ...computeMetrics(bucket.items, query.metrics, nowMs),
  }));
  // As the server: by the sort asked, then each remaining group ascending,
  // and `DEFAULT_LIMIT` rows where the query names no limit.
  const sort = [...(query.sort ?? [])];
  for (const group of groups) {
    const alias = group.alias ?? ('field' in group ? group.field : undefined);
    if (typeof alias === 'string' && !sort.some(each => each.field === alias))
      sort.push({ field: alias, direction: SortDirections.ASC });
  }
  resultRows = resultRows.sort((a, b) => compareRows(a, b, sort));
  const limit =
    query.limit !== undefined && query.limit >= 0
      ? query.limit
      : AGGREGATION_LIMITS.DEFAULT_LIMIT;
  resultRows = resultRows.slice(0, limit);
  return { rows: resultRows };
}

function computeMetrics(
  rows: readonly RecordData[],
  metrics: readonly AggregationMetric[],
  nowMs: number,
): Record<string, unknown> {
  const out: Record<string, unknown> = {};
  for (const metric of metrics) {
    out[metric.alias] = computeMetric(rows, metric, nowMs);
  }
  return out;
}

function metricRows(
  rows: readonly RecordData[],
  metric: AggregationMetric,
  nowMs: number,
): readonly RecordData[] {
  const cond = 'filter' in metric ? metric.filter : undefined;
  return cond ? rows.filter(row => matchFilter(row, cond, nowMs)) : rows;
}

function fieldOfMetric(metric: AggregationMetric): string | undefined {
  if ('field' in metric && typeof metric.field === 'string')
    return metric.field;
  if (
    'expression' in metric &&
    metric.expression.type === AggregationExpressionTypes.FIELD
  ) {
    return metric.expression.field;
  }
  return undefined;
}

function isNumericValue(value: unknown): value is number | `${number}` {
  return typeof value === 'number' || isExactNumberText(value);
}

/** `rows` in the order a first or last value is taken by, where it names one. */
function inOrder(
  rows: readonly RecordData[],
  metric: AggregationMetric,
): readonly RecordData[] {
  const by = 'orderBy' in metric ? metric.orderBy : undefined;
  if (typeof by !== 'string') return rows;
  // Only a record that has the order's value counts, as on the server.
  return rows
    .filter(row => (readPath(row, by) ?? null) !== null)
    .sort((left, right) =>
      compareScalar(readPath(left, by), readPath(right, by)),
    );
}

function computeMetric(
  rows: readonly RecordData[],
  metric: AggregationMetric,
  nowMs: number,
): unknown {
  const scoped = metricRows(rows, metric, nowMs);
  if (metric.type === AggregationMetricTypes.COUNT) {
    return scoped.length;
  }
  const field = fieldOfMetric(metric);
  if (!field) return null;
  const values = inOrder(scoped, metric)
    .map(row => readPath(row, field))
    .filter(v => v !== null && v !== undefined);
  if (metric.type === AggregationMetricTypes.DISTINCT_COUNT) {
    return new Set(values).size;
  }
  if (
    metric.type === AggregationMetricTypes.ANY ||
    metric.type === AggregationMetricTypes.FIRST
  ) {
    return values[0] ?? null;
  }
  if (metric.type === AggregationMetricTypes.LAST) {
    return values[values.length - 1] ?? null;
  }
  if (metric.type !== AggregationMetricTypes.NUMERIC) return null;
  if (values.length === 0) {
    return metric.function === AggregationFunctions.SUM ? 0 : null;
  }
  const nums = values.filter(isNumericValue).map(Number);
  switch (metric.function) {
    case AggregationFunctions.SUM:
      return nums.reduce((acc, n) => acc + n, 0);
    case AggregationFunctions.AVG:
      return nums.length === 0
        ? null
        : nums.reduce((acc, n) => acc + n, 0) / nums.length;
    case AggregationFunctions.MIN:
      return values.reduce((best, cur) =>
        compareMeasured(cur, best) < 0 ? cur : best,
      );
    case AggregationFunctions.MAX:
      return values.reduce((best, cur) =>
        compareMeasured(cur, best) > 0 ? cur : best,
      );
    default:
      return null;
  }
}
