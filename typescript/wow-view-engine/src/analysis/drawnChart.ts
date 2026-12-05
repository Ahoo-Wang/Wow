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

import type { AnalysisViewConfig, ChartSpec } from '../model/index.js';
import { fitChartSlots } from './chartSlots.js';
import {
  measureColumns,
  momentColumns,
  type AnalysisColumnView,
} from './columns.js';
import { chartUnfit } from './fitCharts.js';

/**
 * The chart drawn over the rows that ran (#8028). While the draft's groups
 * and metrics are the ones that ran, it is the draft's own chart; once a
 * dimension or a metric waits for Apply, it is the draft's chart refitted to
 * the shape that ran (`fitChartSlots`), which is what the result block
 * draws until the draft runs. What is said beside the result
 * (`drawnResultIssues`) judges this chart too, so the sentence and the
 * drawing are about one chart.
 */
export function drawnChart(
  question: Pick<AnalysisViewConfig, 'groups' | 'metrics'>,
  draft: {
    groups: readonly string[];
    metrics: readonly string[];
    chart: ChartSpec;
  },
  columns: readonly AnalysisColumnView[],
): ChartSpec {
  const same = (one: readonly string[], other: readonly string[]) =>
    one.length === other.length &&
    one.every((alias, at) => alias === other[at]);
  return same(
    draft.groups,
    question.groups.map(group => group.alias),
  ) &&
    same(
      draft.metrics,
      question.metrics.map(metric => metric.alias),
    )
    ? draft.chart
    : fitChartSlots(
        draft.chart,
        question.groups,
        question.metrics,
        momentColumns(columns),
        measureColumns(columns),
      );
}

/**
 * Whether a chart drawn over these rows cannot draw their shape at all
 * (`chartUnfit`, read off the result's columns as `drawnChart` reads it):
 * then it is drawn as the table, the draft says why (`chart.as-table`), and
 * nothing else is said about the chart it is not drawing.
 */
export function drawnAsTable(
  config: Pick<AnalysisViewConfig, 'groups' | 'metrics' | 'chart' | 'layout'>,
  columns: readonly AnalysisColumnView[],
): boolean {
  return (
    config.layout === 'chart' &&
    chartUnfit(config, momentColumns(columns)) !== null
  );
}
