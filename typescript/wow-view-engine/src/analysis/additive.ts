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
} from '../model/index.js';
import {
  AggregationExpressionOperators,
  AggregationFunctions,
  AggregationMetricTypes,
  DerivedExpressionTypes,
} from '../model/index.js';

/**
 * Metrics the projection may add up across rows: a pie's "other" slice and a
 * metric card's trend headline are both sums of queried buckets, which only
 * means something for a metric that adds. AVG, MIN, MAX, DISTINCT_COUNT and a
 * percentile cannot be re-aggregated from their parts. A funnel's stages are
 * counts of what entered and remained, so they are these too.
 */
export function isAdditiveMetric(metric: AnalysisMetric | undefined): boolean {
  if (!metric) return false;
  if (metric.type === AggregationMetricTypes.COUNT) return true;
  return (
    metric.type === AggregationMetricTypes.NUMERIC &&
    metric.function === AggregationFunctions.SUM
  );
}

/**
 * Whether a metric's number over any span is read off sums over that span:
 * one that adds, or a derived metric computed from such metrics and
 * numbers alone — 客单价 = GMV ÷ 订单数. The source computes a derived metric
 * from each row's own operands, so a bucket's is its own sums divided and
 * the whole's the whole's sums divided — which is what a metric card's
 * trend and its whole need, though the ratios themselves never add.
 * `metricOf` finds an operand by alias.
 */
export function readsOffSums(
  metric: AnalysisMetric | undefined,
  metricOf: (alias: string) => AnalysisMetric | undefined,
  through: ReadonlySet<string> = new Set(),
): boolean {
  if (isAdditiveMetric(metric)) return true;
  if (
    metric?.type !== AggregationMetricTypes.DERIVED ||
    through.has(metric.alias)
  )
    return false;
  const inside = new Set(through).add(metric.alias);
  return derivedRefs(metric.expression).every(alias =>
    readsOffSums(metricOf(alias), metricOf, inside),
  );
}

/**
 * Whether the groups' numbers of the metric `alias` add up to the whole's: it
 * adds, or is derived by adding, subtracting or scaling metrics that do, as
 * 利润 = 收入 − 成本 is (`degree` 1; 0 is a fixed number, and a ratio neither).
 */
export function isAdditiveSeries(
  alias: string,
  metrics: readonly AnalysisMetric[],
): boolean {
  const metric = metrics.find(one => one.alias === alias);
  if (metric?.type !== AggregationMetricTypes.DERIVED)
    return isAdditiveMetric(metric);
  const others = metrics.filter(one => one !== metric); // So no cycle recurs.
  const degree = (node: AnalysisDerivedExpression | undefined): number => {
    if (node?.type === DerivedExpressionTypes.METRIC_REF)
      return isAdditiveSeries(node.metric, others) ? 1 : NaN;
    if (node?.type !== DerivedExpressionTypes.BINARY)
      return node?.type === DerivedExpressionTypes.CONSTANT ? 0 : NaN;
    const left = degree(node.left);
    const right = degree(node.right);
    if (node.operator === AggregationExpressionOperators.MULTIPLY)
      return left + right;
    if (node.operator === AggregationExpressionOperators.DIVIDE)
      return right === 0 ? left : NaN;
    return left === right ? left : NaN;
  };
  return degree(metric.expression) === 1;
}

/**
 * Every metric a derived expression names, left to right.
 *
 * Walked iteratively and guarded against malformed nodes because `fitCharts`
 * and `chartUnfit` call `readsOffSums` on untrusted stored configs before
 * metric validation rejects a missing or over-deep expression (#7906).
 */
export function derivedRefs(
  expression: AnalysisDerivedExpression | undefined,
): string[] {
  const refs: string[] = [];
  const stack: unknown[] = [expression];
  while (stack.length > 0) {
    const node = stack.pop();
    if (!node || typeof node !== 'object') continue;
    const typed = node as Partial<AnalysisDerivedExpression>;
    if (typed.type === DerivedExpressionTypes.METRIC_REF) {
      if (typeof typed.metric === 'string') refs.push(typed.metric);
    } else if (typed.type === DerivedExpressionTypes.BINARY) {
      stack.push(typed.right, typed.left);
    }
  }
  return refs;
}
