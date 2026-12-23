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
  AnalysisMetric,
  AnalysisViewConfig,
  FilterTree,
} from '../model/index.js';
import {
  AggregationGroupTypes,
  AggregationMetricTypes,
} from '../model/index.js';
import { isEmptyFilter, sameFilterTree } from '../filter/index.js';
import { isAdditiveMetric } from './additive.js';

/** The counts that say how many records the sums of a question read. */
interface RecordCounts {
  /** The alias of the count that tells of each sum, by the sum's alias. */
  of: ReadonlyMap<string, string>;
  /** The counts the question does not hold itself (`askedBeside`). */
  hidden: AnalysisMetric[];
}

/**
 * The `COUNT` that says how many records each sum of `config` read. Sums
 * under one condition read the same records, so one count tells of them all:
 * the question's own where it holds one under that condition, otherwise a
 * hidden one, named `<alias>__records` after the first of those sums. A sum
 * whose question gives that name to a group or a metric of its own has none:
 * asked twice, the source refuses it, and read back, it counts other records.
 */
export function recordCounts({
  groups,
  metrics,
}: Pick<AnalysisViewConfig, 'groups' | 'metrics'>): RecordCounts {
  const taken = new Set([...groups, ...metrics].map(one => one.alias));
  const counts = metrics.filter(isCount);
  const hidden: AnalysisMetric[] = [];
  const of = new Map<string, string>();
  for (const sum of metrics) {
    if (isCount(sum) || !isAdditiveMetric(sum)) continue;
    const condition = conditionOf(sum);
    let count = [...counts, ...hidden].find(one =>
      sameCondition(conditionOf(one), condition),
    );
    if (!count) {
      const alias = `${sum.alias}__records`;
      if (taken.has(alias)) continue;
      count = {
        type: AggregationMetricTypes.COUNT,
        alias,
        ...(condition ? { filter: condition } : {}),
      };
      hidden.push(count);
    }
    of.set(sum.alias, count.alias);
  }
  return { of, hidden };
}

/**
 * Whether the source answers a question grouped so for no records at all:
 * one with no groups, whose one row it always answers, and a date group it
 * fills itself (`dense`, which stands alone; on any other type the setting
 * is a leftover, and counts for nothing).
 */
export function answersForNone(groups: AnalysisViewConfig['groups']): boolean {
  return (
    groups.length === 0 ||
    groups.some(
      group =>
        (group.type === AggregationGroupTypes.DATE_HISTOGRAM ||
          group.type === AggregationGroupTypes.DATE_PART) &&
        group.dense === true,
    )
  );
}

function isCount(metric: AnalysisMetric): boolean {
  return metric.type === AggregationMetricTypes.COUNT;
}

/** A metric's own condition, where it leaves any record out. */
function conditionOf(metric: AnalysisMetric): FilterTree | undefined {
  const filter = 'filter' in metric ? metric.filter : undefined;
  return filter && !isEmptyFilter(filter) ? filter : undefined;
}

function sameCondition(
  one: FilterTree | undefined,
  other: FilterTree | undefined,
): boolean {
  return one && other ? sameFilterTree(one, other) : one === other;
}
