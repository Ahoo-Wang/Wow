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
  type AggregationMetric,
  type FilterExpression,
} from '@ahoo-wang/wow-client/dsl';
import {
  type AnalysisMetric,
  type AnalysisViewConfig,
  type DataViewDefinition,
  type FilterTree,
  type RecordData,
  AggregationMetricTypes,
} from '../model/index.js';
import { metricNodes } from '../filter/queryWeight.js';
import {
  companionAliases,
  compileCompanionMetrics,
  currencyCompanions,
} from './currency.js';
import { answersForNone, recordCounts } from './recordCounts.js';

/** What a question asks beside its own metrics (`askedBeside`). */
interface AskedBeside {
  /** The metrics asked with the currencies of their records. */
  money: ReadonlySet<string>;
  /** The compiled hidden metrics, in the order the query asks them. */
  metrics: AggregationMetric[];
  /** How many more hidden metrics fit, for the lines the source computes. */
  room: number;
}

/** What `askedBeside` needs from `compile.ts` to compile and weigh hidden metrics. */
interface BesideCompile {
  /** Filter nodes the question's own conditions leave (`maxQueryFilterNodes`). */
  left: number;
  compileMetric(metric: AnalysisMetric): AggregationMetric;
  compileTree(tree: FilterTree): FilterExpression;
  prefix: string;
}

/**
 * What a question asks beside its own metrics, as far as the source's
 * `maxMetrics` leaves room for it: which currencies each amount is in
 * (`currencyCompanions`), then how many records the sums read
 * (`recordCounts`), and last, in the `room` left, the lines the source
 * computes (`hiddenMetrics`).
 *
 * A source answers `null` for a sum over no records, which is a known 0, and
 * MongoDB and Elasticsearch answer it too for records that are there and
 * hold no value, which is no number. The count, under the sum's own
 * condition, tells them apart (`answeredEmpty`). It is asked where the
 * source answers for no records at all (`answersForNone`), which the totals
 * of any question are (`groups` none). Over a source that offers no count,
 * or without the room, there is none, and the `null` stays no number. Its
 * condition weighs as the sum's does, so the filter nodes the source admits
 * (`nodes`) are room too: a question it answers is not refused for the
 * currency companions or record counts asked beside it. A companion whose
 * three metrics would exceed either the remaining filter-node budget or
 * `maxMetrics` is omitted, and `currencyIssues` flags its metric unchecked. A
 * source that hides the groups of few records (`hidesGroups`) answers for
 * none that way: it leaves the group out, and a count would only take the
 * room its own counts need beside every metric (kernels.md).
 */
export function askedBeside(
  definition: DataViewDefinition,
  config: AnalysisViewConfig,
  compile: BesideCompile,
  groups: AnalysisViewConfig['groups'] = config.groups,
): AskedBeside {
  const capability = definition.analysis;
  const maxMetrics = capability?.limits?.maxMetrics;
  const { companions } = currencyCompanions(definition, config);
  const metrics: AggregationMetric[] = [];
  const money = new Set<string>();
  let left = compile.left;
  const room = () => hiddenMetricRoom(config, metrics.length, maxMetrics);
  for (const companion of companions) {
    const compiled = compileCompanionMetrics(
      config,
      [companion],
      compile.compileTree,
      compile.prefix,
    );
    const weight = compiled.reduce((sum, one) => sum + metricNodes(one), 0);
    if (weight > left || room() < compiled.length) continue;
    left -= weight;
    metrics.push(...compiled);
    money.add(companion.metric);
  }
  if (capability?.count && !capability.hidesGroups && answersForNone(groups)) {
    for (const count of recordCounts(config).hidden) {
      const compiledCount = compile.compileMetric(count);
      const weight = metricNodes(compiledCount);
      if (weight > left || room() === 0) continue;
      left -= weight;
      metrics.push(compiledCount);
    }
  }
  return {
    money,
    metrics,
    room: room(),
  };
}

/**
 * What the query of `rows` asked beside the metrics of `config`, read off
 * the rows: for a draft judged over the answer on screen.
 */
export function carriedBeside(
  config: Pick<AnalysisViewConfig, 'groups' | 'metrics' | 'top'>,
  rows: readonly RecordData[],
  maxMetrics?: number,
): Pick<AskedBeside, 'money' | 'room'> {
  const carried = (hidden: string) => rows.some(row => hidden in row);
  // A derived metric's is the projection's own (`tellCurrencies`): not asked.
  const money = new Set(
    config.metrics
      .filter(metric => metric.type !== AggregationMetricTypes.DERIVED)
      .map(metric => metric.alias)
      .filter(alias => carried(companionAliases(alias).count)),
  );
  const missing = [...money].filter(alias =>
    carried(companionAliases(alias).missing),
  ).length;
  const counts = recordCounts(config).hidden.filter(count =>
    carried(count.alias),
  );
  const beside = money.size * 2 + missing + counts.length;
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
