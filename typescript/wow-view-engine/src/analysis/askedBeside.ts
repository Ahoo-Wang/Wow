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
  AggregationGroupTypes,
  AggregationMetricTypes,
} from '../model/index.js';
import { isEmptyFilter } from '../filter/index.js';
import { isAdditiveMetric } from './additive.js';
import { recordCountAlias } from './chartRows.js';
import {
  companionAliases,
  companionMetrics,
  currencyCompanions,
} from './currency.js';
import { metricFilter } from './metricWindow.js';

/** What a question asks beside its own metrics (`askedBeside`). */
interface AskedBeside {
  /** The metrics asked with the currencies of their records. */
  money: ReadonlySet<string>;
  /** The hidden metrics, in the order the query asks them. */
  metrics: AnalysisMetric[];
  /** How many more hidden metrics fit, for the lines the source computes. */
  room: number;
}

/**
 * What a question asks beside its own metrics, as far as the source's
 * `maxMetrics` leaves room for it: which currencies each amount is in
 * (`currencyCompanions`), then how many records each sum read, and last,
 * in the `room` left, the lines the source computes (`hiddenMetrics`).
 *
 * A source answers `null` for a sum over no records, which is a known 0, and
 * MongoDB and Elasticsearch answer it too for records that are there and
 * hold no value, which is no number. The count, under the sum's own
 * condition, tells them apart (`answeredEmpty`). It is asked where the
 * source answers for no records at all: a question with no groups — the
 * totals of any other are one (`ungrouped`) — and one date group the source
 * fills itself (`dense`; on any other type that setting is a leftover, and
 * counts for nothing). Over a source that offers no count, or without the
 * room, there is none, and the `null` stays no number.
 */
export function askedBeside(
  definition: DataViewDefinition,
  config: AnalysisViewConfig,
  ungrouped = config.groups.length === 0,
): AskedBeside {
  const capability = definition.analysis;
  const maxMetrics = capability?.limits?.maxMetrics;
  const { companions } = currencyCompanions(definition, config);
  const metrics = companionMetrics(config, companions);
  if (capability?.count && (ungrouped || sourceFills(config.groups)))
    metrics.push(
      ...config.metrics
        .filter(isSum)
        .slice(0, hiddenMetricRoom(config, metrics.length, maxMetrics))
        .map(recordCount),
    );
  return {
    money: new Set(companions.map(companion => companion.metric)),
    metrics,
    room: hiddenMetricRoom(config, metrics.length, maxMetrics),
  };
}

/**
 * What the query of `rows` asked beside the metrics of `config`, read off
 * the rows: for a draft judged over the answer on screen.
 */
export function carriedBeside(
  config: Pick<AnalysisViewConfig, 'metrics' | 'top'>,
  rows: readonly RecordData[],
  maxMetrics?: number,
): Pick<AskedBeside, 'money' | 'room'> {
  const carried = (hidden: (alias: string) => string) =>
    config.metrics
      .map(metric => metric.alias)
      .filter(alias => rows.some(row => hidden(alias) in row));
  const money = new Set(carried(alias => companionAliases(alias).count));
  const beside = money.size * 2 + carried(recordCountAlias).length;
  return { money, room: hiddenMetricRoom(config, beside, maxMetrics) };
}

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

/**
 * Whether a known 0 of `metric` says that its bucket had no records: a sum
 * without a condition. The count of one with a condition says nothing of the
 * records the condition left out.
 */
export function readsEveryRecord(metric: AnalysisMetric): boolean {
  const filter = metricFilter(metric);
  return !filter || isEmptyFilter(filter);
}

function recordCount(sum: AnalysisMetric): AnalysisMetric {
  const filter = metricFilter(sum);
  return {
    type: AggregationMetricTypes.COUNT,
    alias: recordCountAlias(sum.alias),
    ...(filter ? { filter } : {}),
  };
}

function isSum(metric: AnalysisMetric): boolean {
  return (
    metric.type !== AggregationMetricTypes.COUNT && isAdditiveMetric(metric)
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
