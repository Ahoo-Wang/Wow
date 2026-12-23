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
  AnalysisDerivedExpression,
  AnalysisMetric,
  AnalysisViewConfig,
  RecordData,
} from '../model/index.js';
import {
  AggregationGroupTypes,
  AggregationMetricTypes,
  DerivedExpressionTypes,
} from '../model/index.js';
import { filterFields } from '../filter/index.js';
import { appliedWindow, bucketSpan, type DateGroup } from './timeAxis.js';
import { withProjectedNulls } from './chartRows.js';

/**
 * How a metric's own dates sit in the question's: `out` where the two do
 * not meet at all — 「上月同期」 on a board narrowed to one day this month
 * counts nothing, and a 0 there reads as a month with no sales — and
 * `clipped` where the question's dates cut the metric's short, so it
 * counts only part of the span its name says.
 */
type MetricReach = 'out' | 'clipped';

/**
 * Each metric whose own conditions pin a date the question's conditions
 * narrow (`appliedWindow` on both, at the moment the question was asked),
 * by alias: `out` where the two windows do not meet, `clipped` where the
 * question's cut the metric's short. A derived metric reads what its
 * operands read: out when one is out, clipped when one is clipped. Nothing
 * without that moment.
 */
export function metricReach(
  config: AnalysisViewConfig,
  context: { now?: Date; timeZone: string },
): Map<string, MetricReach> {
  const reach = new Map<string, MetricReach>();
  const { now, timeZone } = context;
  if (!now || !Array.isArray(config.metrics)) return reach;
  for (const metric of config.metrics) {
    if (metric.type === AggregationMetricTypes.DERIVED) {
      const read = [...operands(metric.expression)].map(alias =>
        reach.get(alias),
      );
      if (read.includes('out')) reach.set(metric.alias, 'out');
      else if (read.includes('clipped')) reach.set(metric.alias, 'clipped');
      continue;
    }
    const own = metricFilter(metric);
    if (!own) continue;
    for (const field of filterFields(own)) {
      const mine = appliedWindow(own, field, now, timeZone);
      if (mine.from === null && mine.to === null) continue;
      const asked = appliedWindow(config.filter, field, now, timeZone);
      const from = maxOf(mine.from, asked.from);
      const to = minOf(mine.to, asked.to);
      if (from !== null && to !== null && to <= from) {
        reach.set(metric.alias, 'out');
        break;
      }
      if (from !== mine.from || to !== mine.to)
        reach.set(metric.alias, 'clipped');
    }
  }
  return reach;
}

/**
 * `rows` with every metric out of the question's dates (`metricReach`)
 * read as null: it was not measured over any of them, and its 0 is no
 * number of the period it names; and each metric its row's own bucket puts
 * out of reach (`inBucket`, `bucketReach`). The nulls are marked as the
 * projection's (`withProjectedNulls`), so a bucket the source filled does
 * not read one as its known 0.
 */
export function withoutOutOfReach(
  rows: readonly RecordData[],
  reach: ReadonlyMap<string, MetricReach>,
  inBucket: (row: RecordData) => readonly string[],
): RecordData[] {
  const out = [...reach]
    .filter(([, how]) => how === 'out')
    .map(([alias]) => alias);
  return rows.map(row =>
    withProjectedNulls(
      row,
      [...new Set([...out, ...inBucket(row)])].filter(alias => alias in row),
    ),
  );
}

/**
 * The metrics each row's own date bucket puts out of reach: where the rows
 * are grouped by a date bucket of a field a metric's own conditions pin,
 * a bucket wholly outside the metric's window (`appliedWindow`, at the
 * moment the question was asked) counted nothing of what the metric names
 * — 「上月销售额」 on a day of this month — and its 0 is no number of that
 * day (#7970). A derived metric is out where an operand is. A bucket the
 * window only cuts short is still measured, as a clipped whole is; a metric
 * out of the whole question's dates is `withoutOutOfReach`'s already.
 * A row needs only its date buckets: a hole the kernel places reads so
 * too, and is no known 0 of such a metric. Nothing without that moment.
 */
export function bucketReach(
  config: AnalysisViewConfig,
  context: { now?: Date; timeZone: string },
): (row: RecordData) => string[] {
  const { now, timeZone } = context;
  const buckets = config.groups.filter(
    (group): group is DateGroup =>
      group.type === AggregationGroupTypes.DATE_HISTOGRAM,
  );
  if (!now || buckets.length === 0 || !Array.isArray(config.metrics))
    return () => [];
  const windows = config.metrics.flatMap(metric => {
    const own = metricFilter(metric);
    if (!own) return [];
    const fields = new Set(filterFields(own));
    const pinned = buckets.flatMap(group => {
      if (!fields.has(group.field)) return [];
      const window = appliedWindow(own, group.field, now, timeZone);
      return window.from === null && window.to === null
        ? []
        : [{ group, window }];
    });
    return pinned.length > 0 ? [{ alias: metric.alias, pinned }] : [];
  });
  if (windows.length === 0) return () => [];
  const derived = config.metrics.filter(
    metric => metric.type === AggregationMetricTypes.DERIVED,
  );
  return row => {
    const out = new Set(
      windows
        .filter(({ pinned }) =>
          pinned.some(({ group, window }) => {
            const span = bucketSpan(group, row[group.alias], timeZone);
            return (
              span !== undefined &&
              ((window.to !== null && window.to <= span.from) ||
                (window.from !== null && window.from >= span.to))
            );
          }),
        )
        .map(({ alias }) => alias),
    );
    if (out.size === 0) return [];
    for (const metric of derived)
      if (
        metric.type === AggregationMetricTypes.DERIVED &&
        [...operands(metric.expression)].some(alias => out.has(alias))
      )
        out.add(metric.alias);
    return [...out];
  };
}

/** A metric's own condition, where it has one. */
export function metricFilter(
  metric: AnalysisMetric,
): AnalysisViewConfig['filter'] | undefined {
  return 'filter' in metric ? metric.filter : undefined;
}

function* operands(expression: AnalysisDerivedExpression): Generator<string> {
  switch (expression.type) {
    case DerivedExpressionTypes.METRIC_REF:
      yield expression.metric;
      return;
    case DerivedExpressionTypes.BINARY:
      yield* operands(expression.left);
      yield* operands(expression.right);
      return;
    default:
      return;
  }
}

function maxOf(one: number | null, other: number | null): number | null {
  if (one === null) return other;
  return other === null ? one : Math.max(one, other);
}

function minOf(one: number | null, other: number | null): number | null {
  if (one === null) return other;
  return other === null ? one : Math.min(one, other);
}
