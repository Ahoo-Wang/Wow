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

import { Query, find } from 'mingo';
import {
  AggregationGroupScope,
  AggregationGroupType,
  AggregationMetricType,
  ComparisonOperator,
  DerivedExpressionType,
  HavingExpressionType,
  SortDirection,
  type AggregationGroup,
  type AggregationMetric,
  type AggregationQuery,
  type DateHistogramAggregationGroup,
  type DatePartAggregationGroup,
  type DerivedExpression,
  type FieldSort,
  type HavingExpression,
} from '@ahoo-wang/wow-client/dsl';
import {
  PART_DOMAINS,
  bucketerOf,
  denseKeys,
  parterOf,
  zoneOf,
} from './calendar.js';
import { arithmetic, evaluated } from './expression.js';
import { compares, criteria } from './filter.js';
import {
  exactMetricAliases,
  exactSortAliases,
  metricOf,
  settleComputed,
} from './metrics.js';
import { withinLimit } from './refusal.js';
import {
  compareNumericValues,
  compareValues,
  histogramBucket,
  instantOf,
  isExactNumberColumn,
  valueAt,
} from './values.js';
import type { RecordData } from '../model/record.js';
import { compareNumbers, isExactNumberText } from '../model/values.js';

/**
 * One aggregation over the records a query's root filter has already
 * matched, with Wow's answer shape and order:
 *
 * 1. `elements` replace the records by the elements of an array, step by
 *    step — each path relative to the step before, each gate filter naming
 *    the element's own fields; what is left is counted as if each element
 *    were a record.
 * 2. The groups key each record; a record joins the group of each
 *    combination of its keys (a `TERMS` field over an array keys it once
 *    per value); a metric's own `filter` decides, per record, whether that
 *    record counts toward that one metric.
 * 3. A `dense` date group fills its empty buckets; the derived metrics are
 *    computed over each grouped row; `having` keeps the rows it admits.
 * 4. The rows are sorted by the query's sort, then by every group alias it
 *    does not name, ascending, as Wow appends them; and held to the limit
 *    ({@link withinLimit}) — after the having, so the top five of what is
 *    kept.
 *
 * An ungrouped aggregation always answers its one row, over nothing too: a
 * count of 0 and null for a value nothing contributed to.
 */
export function summarise(
  matched: readonly RecordData[],
  query: AggregationQuery,
): RecordData[] {
  const rootOf = new Map<RecordData, RecordData>();
  const units = expand(matched, query, rootOf);
  const groupBy = query.groupBy ?? [];
  const dense = denseGroup(groupBy);
  const metrics = query.metrics.filter(
    metric => metric.type !== AggregationMetricType.DERIVED,
  );
  const gates = metrics.map(metric => {
    const filter = 'filter' in metric ? metric.filter : undefined;
    return filter ? new Query(criteria(filter)) : undefined;
  });
  // A ROOT group keys an element by the record it was expanded from.
  const keyers = groupBy.map(group => {
    const keysOf = keyerOf(group);
    return group.scope === AggregationGroupScope.ROOT
      ? (unit: RecordData) => keysOf(rootOf.get(unit) ?? unit)
      : keysOf;
  });
  const groups = new Map<string, { keys: unknown[]; units: RecordData[] }>();
  if (groupBy.length === 0) groups.set('[]', { keys: [], units: [] });
  const dateIndexes = groupBy.flatMap((group, index) =>
    group.type === AggregationGroupType.DATE_HISTOGRAM ||
    group.type === AggregationGroupType.DATE_PART
      ? [index]
      : [],
  );
  for (const unit of units) {
    const keyed = keyers.map(keysOf => keysOf(unit));
    // Wow puts no record without a time into a date-histogram or date-part group.
    if (dateIndexes.some(index => keyed[index][0] === null)) continue;
    for (const keys of combinations(keyed)) {
      const id = JSON.stringify(keys);
      let group = groups.get(id);
      if (!group) groups.set(id, (group = { keys, units: [] }));
      group.units.push(unit);
    }
  }
  let rows = [...groups.values()].map(({ keys, units: members }) =>
    rowOf(groupBy, keys, metrics, gates, members, rootOf),
  );
  if (dense) rows = filled(rows, dense, metrics, rootOf);
  rows = rows.map(row => withDerived(row, query.metrics));
  const exact = exactMetricAliases(query.metrics);
  if (query.having) rows = rows.filter(row => keeps(query.having!, row, exact));
  const answer = withinLimit(
    sorted(rows, query.sort ?? [], groupBy, exactSortAliases(groupBy, exact)),
    query,
  );
  return settleComputed(answer, groupBy, query.metrics);
}

/**
 * The innermost elements the aggregation counts: the records, when it names
 * none. `rootOf` learns the record each element was expanded from.
 */
function expand(
  matched: readonly RecordData[],
  query: AggregationQuery,
  rootOf: Map<RecordData, RecordData>,
): RecordData[] {
  let scope = [...matched];
  for (const element of query.elements ?? []) {
    scope = scope.flatMap(record => {
      const items = valueAt(record, element.path);
      const root = rootOf.get(record) ?? record;
      return Array.isArray(items)
        ? items.filter((item): item is RecordData => {
            const kept =
              item !== null && typeof item === 'object' && !Array.isArray(item);
            if (kept) rootOf.set(item as RecordData, root);
            return kept;
          })
        : [];
    });
    if (element.filter) scope = find(scope, criteria(element.filter)).all();
  }
  return scope;
}

/**
 * The one dense date group of a query, or none. Wow fills empty buckets only
 * when the date group is the query's only group (`AggregationQuery` refuses
 * `dense` beside another), so that shape is refused here too.
 */
function denseGroup(
  groupBy: readonly AggregationGroup[],
): DateHistogramAggregationGroup | DatePartAggregationGroup | undefined {
  const dense = groupBy.find(
    (
      group,
    ): group is DateHistogramAggregationGroup | DatePartAggregationGroup =>
      (group.type === AggregationGroupType.DATE_HISTOGRAM ||
        group.type === AggregationGroupType.DATE_PART) &&
      group.dense === true,
  );
  if (dense && groupBy.length > 1)
    throw new Error(
      `The memory source fills a dense ${dense.type} only when it is the only group.`,
    );
  return dense;
}

/**
 * Every combination of one key from each group's keys, in group order: a
 * record with two values under one group and three under another joins six
 * groups.
 */
function combinations(keysByGroup: readonly unknown[][]): unknown[][] {
  return keysByGroup.reduce<unknown[][]>(
    (prefixes, keys) =>
      prefixes.flatMap(prefix => keys.map(key => [...prefix, key])),
    [[]],
  );
}

/**
 * The distinct values a `TERMS` field keys a record by: each value of an
 * array once, null aside; the value itself otherwise. None — a missing or
 * null field, an empty array, an array of nulls — keys the record by
 * `missingKey`, or `null`.
 */
function termsOf(value: unknown, missingKey: string | undefined): unknown[] {
  const values = (Array.isArray(value) ? value.flat(Infinity) : [value]).filter(
    each => each !== null && each !== undefined,
  );
  const distinct = [
    ...new Map(values.map(each => [JSON.stringify(each), each])).values(),
  ];
  return distinct.length > 0 ? distinct : [missingKey ?? null];
}

/**
 * The keys one group gives a record, as the service answers them — one,
 * but for a `TERMS` field over an array, which gives one per value:
 *
 * - `TERMS`: each distinct value (`termsOf`) — `null` where there is none,
 *   or the group's `missingKey` there; an expression's number.
 * - `HISTOGRAM`: the lower bound of the band of `interval` the number falls
 *   in, counted from zero.
 * - `DATE_HISTOGRAM`: the start of the unit in the group's zone, in epoch
 *   milliseconds (`bucketerOf`): a week starts on Monday, a quarter in
 *   January, April, July or October.
 * - `DATE_PART`: the part's integer on the zone's wall clock — the ISO
 *   weekday 1 (Monday) to 7, the hour 0 to 23, the day, the month 1 to 12.
 */
function keyerOf(group: AggregationGroup): (unit: RecordData) => unknown[] {
  if (group.type === AggregationGroupType.TERMS) {
    const { field, expression, missingKey } = group;
    return field === undefined
      ? unit => [evaluated(expression, unit) ?? missingKey ?? null]
      : unit => termsOf(valueAt(unit, field), missingKey);
  }
  const keyOf = singleKeyerOf(group);
  return unit => [keyOf(unit)];
}

/** The one key every group but `TERMS` gives a record. */
function singleKeyerOf(group: AggregationGroup): (unit: RecordData) => unknown {
  switch (group.type) {
    case AggregationGroupType.HISTOGRAM: {
      const { field, expression, interval } = group;
      if (field !== undefined) {
        return unit => histogramBucket(valueAt(unit, field), interval);
      }
      return unit => {
        const value = evaluated(expression, unit);
        if (value === null) return null;
        const bucket = Math.floor(value / interval) * interval;
        return Number.isFinite(bucket) ? (bucket === 0 ? 0 : bucket) : null;
      };
    }
    case AggregationGroupType.DATE_HISTOGRAM: {
      const bucketOf = bucketerOf(group.unit, zoneOf(group));
      return unit => {
        const at = instantOf(valueAt(unit, group.field));
        return at === null ? null : bucketOf(at);
      };
    }
    case AggregationGroupType.DATE_PART: {
      const partOf = parterOf(group.part, zoneOf(group));
      return unit => {
        const at = instantOf(valueAt(unit, group.field));
        return at === null ? null : partOf(at);
      };
    }
    default:
      throw new Error(
        `The memory source does not group by ${(group as { type: string }).type}.`,
      );
  }
}

/** One grouped row: the group keys, then each metric over its members. */
function rowOf(
  groupBy: readonly AggregationGroup[],
  keys: readonly unknown[],
  metrics: readonly AggregationMetric[],
  gates: readonly (Query | undefined)[],
  members: readonly RecordData[],
  rootOf: ReadonlyMap<RecordData, RecordData>,
): RecordData {
  const row: RecordData = {};
  groupBy.forEach((group, index) => (row[group.alias] = keys[index]));
  metrics.forEach((metric, index) => {
    const gate = gates[index];
    row[metric.alias] = metricOf(
      metric,
      gate ? members.filter(unit => gate.test(unit)) : members,
      rootOf,
    );
  });
  return row;
}

/**
 * What each metric answers over no record at all: a count of 0, and null
 * for everything that has no value without one.
 */
function emptyValues(
  metrics: readonly AggregationMetric[],
  rootOf: ReadonlyMap<RecordData, RecordData>,
): RecordData {
  return Object.fromEntries(
    metrics.map(metric => [metric.alias, metricOf(metric, [], rootOf)]),
  );
}

/**
 * The grouped rows of a dense group with its empty keys filled in, in key
 * order, as Wow answers `dense`: a date part runs through its whole domain,
 * a date histogram through every bucket between its first and last (see
 * `denseKeys`); a filled key answers what its metrics answer over nothing.
 */
function filled(
  rows: readonly RecordData[],
  group: DateHistogramAggregationGroup | DatePartAggregationGroup,
  metrics: readonly AggregationMetric[],
  rootOf: ReadonlyMap<RecordData, RecordData>,
): RecordData[] {
  const byKey = new Map<unknown, RecordData>(
    rows.map(row => [row[group.alias], row]),
  );
  let keys: number[];
  if (group.type === AggregationGroupType.DATE_PART) {
    const [first, last] = PART_DOMAINS[group.part];
    keys = Array.from(
      { length: last - first + 1 },
      (_, index) => first + index,
    );
  } else keys = denseKeys([...byKey.keys()] as number[], group);
  return keys.map(
    key =>
      byKey.get(key) ?? { [group.alias]: key, ...emptyValues(metrics, rootOf) },
  );
}

/**
 * The derived metrics of one grouped row, in declaration order, so a derived
 * metric may read one declared before it. A number that cannot be computed —
 * a missing operand, a division by zero — is `null`.
 */
function withDerived(
  row: RecordData,
  metrics: readonly AggregationMetric[],
): RecordData {
  const answer: RecordData = { ...row };
  for (const metric of metrics)
    if (metric.type === AggregationMetricType.DERIVED)
      answer[metric.alias] = derive(metric.expression, answer);
  return answer;
}

function derive(expression: DerivedExpression, row: RecordData): number | null {
  switch (expression.type) {
    case DerivedExpressionType.CONSTANT:
      return expression.value;
    case DerivedExpressionType.METRIC_REF: {
      const value = row[expression.metric];
      if (typeof value === 'number')
        return Number.isFinite(value) ? value : null;
      if (isExactNumberText(value)) {
        const parsed = Number(value);
        return Number.isFinite(parsed) ? parsed : null;
      }
      return null;
    }
    case DerivedExpressionType.BINARY: {
      const left = derive(expression.left, row);
      const right = derive(expression.right, row);
      if (left === null || right === null) return null;
      const value = arithmetic(expression.operator, left, right);
      return value !== null && Number.isFinite(value) ? value : null;
    }
    default:
      throw new Error(
        `The memory source does not derive ${(expression as { type: string }).type}.`,
      );
  }
}

/**
 * An operand as the service meets an exact metric with it: the number its
 * text spells, but 0 for one a double cannot tell from 0 (`'1e-400'`), as
 * the service compares it.
 */
function exactOperand(operand: number | string): number | `${number}` {
  return Number(operand) === 0 ? 0 : (operand as number | `${number}`);
}

/**
 * Whether one grouped row survives the having. A metric with no number
 * passes no comparison, range or set — there is nothing to compare — and
 * only `IS_NULL` asks about that. A metric is compared as the service
 * compares it (#9037, #9136, #10459): an exact metric (`COUNT`,
 * `DISTINCT_COUNT`, or a plain field's `SUM`, `AVG`, `MIN`, `MAX`), or any
 * metric held as exact number text, meets the operand exactly; a computed
 * double metric (`STDDEV`, `VARIANCE`, `PERCENTILE`, `DERIVED`, or an
 * expression metric) meets the operand's double.
 */
function keeps(
  having: HavingExpression,
  row: RecordData,
  exactMetrics: ReadonlySet<string>,
): boolean {
  const numberAt = (metric: string) => {
    const value = row[metric];
    if (typeof value === 'number') return Number.isFinite(value) ? value : null;
    return isExactNumberText(value) ? value : null;
  };
  /** Whether `value` meets `operand` by `operator`, as the service compares it. */
  const meets = (
    metric: string,
    operator: ComparisonOperator,
    value: number | `${number}`,
    operand: number | string,
  ) =>
    exactMetrics.has(metric) || typeof value !== 'number'
      ? compares(operator, compareNumbers(value, exactOperand(operand)), 0)
      : compares(operator, value, Number(operand));
  switch (having.type) {
    case HavingExpressionType.AND:
      return having.operands.every(operand =>
        keeps(operand, row, exactMetrics),
      );
    case HavingExpressionType.OR:
      return having.operands.some(operand => keeps(operand, row, exactMetrics));
    case HavingExpressionType.CONDITION: {
      const value = numberAt(having.metric);
      return (
        value !== null &&
        meets(having.metric, having.operator, value, having.value)
      );
    }
    case HavingExpressionType.BETWEEN: {
      const value = numberAt(having.metric);
      return (
        value !== null &&
        meets(having.metric, ComparisonOperator.GTE, value, having.lower) &&
        meets(having.metric, ComparisonOperator.LTE, value, having.upper)
      );
    }
    case HavingExpressionType.IN: {
      const value = numberAt(having.metric);
      return (
        value !== null &&
        having.values.some(operand =>
          meets(having.metric, ComparisonOperator.EQ, value, operand),
        )
      );
    }
    case HavingExpressionType.IS_NULL:
      return (numberAt(having.metric) === null) !== (having.negated === true);
    default:
      throw new Error(
        `The memory source does not evaluate ${(having as { type: string }).type}.`,
      );
  }
}

/**
 * The rows in the query's order, then by each group alias the sort does not
 * name, ascending — Wow appends them so ties come out the same every time.
 * Values compare in Wow's total order: null before any number, exact numbers
 * and metrics numerically, and strings by Unicode code point.
 */
function sorted(
  rows: readonly RecordData[],
  sort: readonly FieldSort[],
  groupBy: readonly AggregationGroup[],
  exactMetrics: ReadonlySet<string>,
): RecordData[] {
  const named = new Set(sort.map(({ field }) => field));
  const order = [
    ...sort.map(({ field, direction }) => ({
      field,
      sign: direction === SortDirection.DESC ? -1 : 1,
    })),
    ...groupBy
      .filter(({ alias }) => !named.has(alias))
      .map(({ alias }) => ({ field: alias, sign: 1 })),
  ];
  if (order.length === 0) return [...rows];
  const specs = order.map(({ field, sign }) => ({
    field,
    sign,
    exactMetric: exactMetrics.has(field),
    exactNumbers:
      !exactMetrics.has(field) &&
      isExactNumberColumn(rows.map(row => row[field])),
  }));
  return [...rows].sort((left, right) => {
    for (const { field, sign, exactMetric, exactNumbers } of specs) {
      const by = exactMetric
        ? compareNumericValues(left[field], right[field])
        : compareValues(left[field], right[field], exactNumbers);
      if (by !== 0) return by * sign;
    }
    return 0;
  });
}
