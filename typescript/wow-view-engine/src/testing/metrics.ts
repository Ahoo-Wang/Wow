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
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  type AggregationGroup,
  type AggregationMetric,
} from '@ahoo-wang/wow-client/dsl';
import type { RecordData } from '../model/record.js';
import { evaluated } from './expression.js';
import {
  avgField,
  compareValues,
  extremeField,
  isExactNumberColumn,
  orderValueOf,
  sumField,
  tieOrder,
  valueAt,
} from './values.js';

/** One expanded element paired with the root record it came from. */
export interface ExpandedUnit {
  readonly unit: RecordData;
  readonly root: RecordData;
}

/**
 * One metric over the records that count toward it. Only finite numbers
 * contribute to a numeric one (`evaluated`); a metric nothing contributed to
 * answers null, a count 0.
 *
 * - `STDDEV` and `VARIANCE` are the population's, as `$stdDevPop`.
 * - `PERCENTILE` is exact: sorted values, the rank `(n − 1) · p / 100`, and
 *   linear interpolation between the two values either side of it. The
 *   service's is an estimate that lands between those same two values (the
 *   bounds its TCK holds each backend to).
 * - `DISTINCT_COUNT` counts the distinct values, null aside; an array field
 *   contributes each of its elements.
 * - `ANY` answers the value of the first member by the record's tie key
 *   (`aggregateId`, `tenantId`, `version`), keeping the first of a tie.
 * - `FIRST` / `LAST` order by `orderBy`, or `lastEventTime` / `commitTime`
 *   when omitted, breaking ties by the record's tie key (ascending for
 *   `FIRST`, descending for `LAST`), keeping the first when that ties too.
 */
export function metricOf(
  metric: AggregationMetric,
  members: readonly ExpandedUnit[],
): unknown {
  switch (metric.type) {
    case AggregationMetricType.COUNT:
      return members.length;
    case AggregationMetricType.NUMERIC:
    case AggregationMetricType.PERCENTILE: {
      const units = members.map(entry => entry.unit);
      if (
        metric.type === AggregationMetricType.NUMERIC &&
        metric.expression.type === AggregationExpressionType.FIELD
      ) {
        if (
          metric.function === AggregationFunction.MIN ||
          metric.function === AggregationFunction.MAX
        )
          return extremeField(
            units,
            metric.expression.field,
            metric.function === AggregationFunction.MAX,
          );
        if (metric.function === AggregationFunction.SUM)
          return sumField(units, metric.expression.field);
        if (metric.function === AggregationFunction.AVG)
          return avgField(units, metric.expression.field);
      }
      const values = units
        .map(unit => evaluated(metric.expression, unit))
        .filter((value): value is number => value !== null);
      if (values.length === 0) return null;
      if (metric.type === AggregationMetricType.PERCENTILE)
        return percentileOf(values, metric.percentile);
      return numericOf(values, metric.function);
    }
    case AggregationMetricType.DISTINCT_COUNT: {
      const { expression } = metric;
      const seen = new Set<string>();
      for (const { unit } of members) {
        const value =
          expression.type === AggregationExpressionType.FIELD
            ? valueAt(unit, expression.field)
            : evaluated(expression, unit);
        for (const each of Array.isArray(value) ? value : [value])
          if (each !== null && each !== undefined)
            seen.add(JSON.stringify(each));
      }
      return seen.size;
    }
    case AggregationMetricType.ANY: {
      let best: { root: RecordData; value: unknown } | undefined;
      for (const { unit, root } of members) {
        const value = valueAt(unit, metric.field);
        if (value === null || value === undefined) continue;
        if (!best || tieOrder(root, best.root) < 0) best = { root, value };
      }
      return best ? best.value : null;
    }
    case AggregationMetricType.FIRST:
    case AggregationMetricType.LAST: {
      const first = metric.type === AggregationMetricType.FIRST;
      const exactNumbers =
        metric.orderBy !== undefined &&
        isExactNumberColumn(
          members.map(({ unit }) => valueAt(unit, metric.orderBy!)),
        );
      let best:
        | { root: RecordData; at: number | string | boolean; value: unknown }
        | undefined;
      for (const { unit, root } of members) {
        const at = orderValueOf(unit, metric.orderBy, exactNumbers);
        const value = valueAt(unit, metric.field);
        if (at === null || value === null || value === undefined) continue;
        if (!best) {
          best = { root, at, value };
          continue;
        }
        const byOrder = compareValues(at, best.at, exactNumbers);
        const cmp = byOrder !== 0 ? byOrder : tieOrder(root, best.root);
        if (first ? cmp < 0 : cmp > 0) best = { root, at, value };
      }
      return best ? best.value : null;
    }
    default:
      throw new Error(
        `The memory source does not compute ${(metric as { alias: string }).alias}.`,
      );
  }
}

/** Metrics computed in exact decimals/integers rather than doubles (#9136, #10459). */
export function exactMetricAliases(
  metrics: readonly AggregationMetric[],
): ReadonlySet<string> {
  const exact = new Set<string>();
  for (const metric of metrics) {
    if (
      metric.type === AggregationMetricType.COUNT ||
      metric.type === AggregationMetricType.DISTINCT_COUNT ||
      (metric.type === AggregationMetricType.NUMERIC &&
        metric.expression.type === AggregationExpressionType.FIELD &&
        (metric.function === AggregationFunction.SUM ||
          metric.function === AggregationFunction.AVG ||
          metric.function === AggregationFunction.MIN ||
          metric.function === AggregationFunction.MAX))
    )
      exact.add(metric.alias);
  }
  return exact;
}

/**
 * Row aliases (metrics and plain-field `HISTOGRAM` groups) held in exact
 * decimal/integer form during sorting (#9136, #10459).
 */
export function exactSortAliases(
  groupBy: readonly AggregationGroup[],
  exactMetrics: ReadonlySet<string>,
): ReadonlySet<string> {
  const exact = new Set(exactMetrics);
  for (const group of groupBy) {
    if (
      group.type === AggregationGroupType.HISTOGRAM &&
      group.field !== undefined
    )
      exact.add(group.alias);
  }
  return exact;
}

/**
 * Converts plain-field `AVG` metrics and plain-field `HISTOGRAM` group keys
 * from their exact decimal text (used for grouping, HAVING and sorting) to
 * the nearest finite double as the client reads them (`rowNumbers`, #10459).
 */
export function settleComputed(
  rows: RecordData[],
  groupBy: readonly AggregationGroup[],
  metrics: readonly AggregationMetric[],
): RecordData[] {
  const aliases = [
    ...groupBy
      .filter(
        group =>
          group.type === AggregationGroupType.HISTOGRAM &&
          group.field !== undefined,
      )
      .map(group => group.alias),
    ...metrics
      .filter(
        metric =>
          metric.type === AggregationMetricType.NUMERIC &&
          metric.expression.type === AggregationExpressionType.FIELD &&
          metric.function === AggregationFunction.AVG,
      )
      .map(metric => metric.alias),
  ];
  if (aliases.length === 0) return rows;
  return rows.map(row => {
    const settled: RecordData = { ...row };
    for (const alias of aliases) {
      const value = settled[alias];
      if (typeof value === 'string') {
        const number = Number(value);
        settled[alias] = Number.isFinite(number)
          ? number === 0
            ? 0
            : number
          : null;
      }
    }
    return settled;
  });
}

function numericOf(values: number[], fn: AggregationFunction): number | null {
  const sum = values.reduce((total, value) => total + value, 0);
  const mean = sum / values.length;
  let answer: number;
  switch (fn) {
    case AggregationFunction.SUM:
      answer = sum;
      break;
    case AggregationFunction.AVG:
      answer = mean;
      break;
    case AggregationFunction.MIN:
      answer = Math.min(...values);
      break;
    case AggregationFunction.MAX:
      answer = Math.max(...values);
      break;
    case AggregationFunction.STDDEV:
    case AggregationFunction.VARIANCE: {
      const variance =
        values.reduce((total, value) => total + (value - mean) ** 2, 0) /
        values.length;
      answer =
        fn === AggregationFunction.VARIANCE ? variance : Math.sqrt(variance);
      break;
    }
    default:
      throw new Error(`The memory source does not compute ${String(fn)}.`);
  }
  return Number.isFinite(answer) ? answer : null;
}

function percentileOf(values: number[], percentile: number): number {
  const sorted = [...values].sort((left, right) => left - right);
  const rank = ((sorted.length - 1) * percentile) / 100;
  const below = Math.floor(rank);
  const above = Math.min(below + 1, sorted.length - 1);
  return sorted[below] + (rank - below) * (sorted[above] - sorted[below]);
}
