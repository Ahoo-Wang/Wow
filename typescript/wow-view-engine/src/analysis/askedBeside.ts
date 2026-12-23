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

import { AGGREGATION_LIMITS } from '@ahoo-wang/wow-client/dsl';
import type {
  AnalysisMetric,
  AnalysisViewConfig,
  DataViewDefinition,
  RecordData,
} from '../model/index.js';
import {
  AggregationFunctions,
  AggregationGroupTypes,
  AggregationMetricTypes,
} from '../model/index.js';

/*
 * What a question asks beside its own metrics, and the room the source's
 * `maxMetrics` leaves for it: the currency companions first
 * (`currencyCompanions`), then the count of the records each sum read
 * (`countedSums`), then the lines the source computes (`hiddenMetrics`).
 */

/**
 * How many hidden metrics may still be added without exceeding the query's
 * `maxMetrics` ceiling (the capability's limit and Wow's own `MAX_METRICS`),
 * after the config's own metrics, the `beside` ones asked already, and a
 * per-group top-N rank metric are counted (#8014).
 */
export function hiddenMetricRoom(
  config: Pick<AnalysisViewConfig, 'metrics' | 'top'>,
  beside: number,
  maxMetrics?: number,
): number {
  const ceiling = Math.min(
    maxMetrics ?? Number.POSITIVE_INFINITY,
    AGGREGATION_LIMITS.MAX_METRICS,
  );
  return Math.max(
    0,
    ceiling - config.metrics.length - beside - (config.top ? 1 : 0),
  );
}

/** The alias of the hidden count beside the sum `alias` (`countedSums`). */
export function recordCountAlias(alias: string): string {
  return `${alias}__records`;
}

/**
 * The sums of `config` asked with a count of the records each one read,
 * under its own condition: a source answers `null` for a sum over no
 * records, which is a known 0, and MongoDB and Elasticsearch answer it too
 * for records that are there and hold no value, which is no number. The
 * count is what tells them apart (`answeredEmpty`).
 *
 * It is asked where the source answers for no records at all: a question
 * with no groups — the totals of any other (`ungrouped`) — and one date
 * group the source fills itself (`dense`; on any other type the setting is a
 * leftover, and counts for nothing). A source that offers no count, or a
 * question without the room, has none, and its `null` stays no number.
 */
export function countedSums(
  definition: DataViewDefinition,
  config: Pick<AnalysisViewConfig, 'groups' | 'metrics' | 'top'>,
  companions: number,
  ungrouped = config.groups.length === 0,
): AnalysisMetric[] {
  const capability = definition.analysis;
  if (!capability?.count || !(ungrouped || sourceFills(config.groups)))
    return [];
  return config.metrics
    .filter(isSum)
    .slice(
      0,
      hiddenMetricRoom(config, companions * 2, capability.limits?.maxMetrics),
    );
}

/** `countedSums` as the metrics the query asks beside its own. */
export function recordCounts(
  sums: readonly AnalysisMetric[],
): AnalysisMetric[] {
  return sums.map(sum => {
    const filter = conditionOf(sum);
    return {
      type: AggregationMetricTypes.COUNT,
      alias: recordCountAlias(sum.alias),
      ...(filter === undefined ? {} : { filter }),
    };
  });
}

/** How many of the metrics of `config` the rows carry a record count of. */
export function countsCarried(
  config: Pick<AnalysisViewConfig, 'metrics'>,
  rows: readonly RecordData[],
): number {
  return config.metrics.filter(metric =>
    rows.some(row => recordCountAlias(metric.alias) in row),
  ).length;
}

/**
 * Whether a known 0 of `metric` says that its bucket had no records: a sum
 * without a condition. The count of one with a condition says nothing of the
 * records the condition left out.
 */
export function readsEveryRecord(metric: AnalysisMetric | undefined): boolean {
  return metric !== undefined && conditionOf(metric) === undefined;
}

/** A metric's own condition, where it has one. */
function conditionOf(metric: AnalysisMetric) {
  return 'filter' in metric ? (metric.filter ?? undefined) : undefined;
}

function isSum(metric: AnalysisMetric): boolean {
  return (
    metric.type === AggregationMetricTypes.NUMERIC &&
    metric.function === AggregationFunctions.SUM
  );
}

/** Whether the source fills the one date group there is (`dense`). */
function sourceFills(groups: AnalysisViewConfig['groups']): boolean {
  const [group, ...others] = groups;
  return (
    others.length === 0 &&
    (group?.type === AggregationGroupTypes.DATE_HISTOGRAM ||
      group?.type === AggregationGroupTypes.DATE_PART) &&
    group.dense === true
  );
}
