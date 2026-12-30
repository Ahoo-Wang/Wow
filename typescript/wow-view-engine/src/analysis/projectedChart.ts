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
  AnalysisViewConfig,
  FieldDefinition,
  RecordData,
} from '../model/index.js';
import { shapeChart, type ChartData, type ShapeContext } from './chart.js';
import { chartUnfit } from './fitCharts.js';
import { momentMetrics } from './metricFormat.js';
import { listedValues } from './projectRows.js';
import { shareRefusals } from './shareCurrency.js';

/**
 * The chart data when the layout is `'chart'`, the shape fits (`chartUnfit`),
 * and the chart adds up no rows in different currencies and no groups that
 * overlap (`shareRefusals`); `context.overlapping` names those groups.
 */
export function projectedChart(
  config: AnalysisViewConfig,
  cut: {
    rows: readonly RecordData[];
    truncated: boolean;
    atLimit?: number;
  },
  overall: RecordData | undefined,
  splitWhole: readonly RecordData[] | undefined,
  approximate: ShapeContext['approximate'],
  hidesGroups: boolean,
  byName: ReadonlyMap<string, FieldDefinition>,
  groupFields: ReadonlyMap<string, FieldDefinition>,
  numericMetrics: ReadonlySet<string>,
  context: ShapeContext,
): { chart?: ChartData } {
  const { overlapping } = context;
  const moments = momentMetrics(config.metrics, byName);
  if (
    config.layout !== 'chart' ||
    chartUnfit(config, moments, overlapping) !== null ||
    shareRefusals(config, cut.rows, numericMetrics, overlapping).length > 0
  ) {
    return {};
  }
  return {
    chart: shapeChart(config, cut.rows, overall, {
      ...context,
      ...(splitWhole ? { splitWhole } : {}),
      approximate,
      cutShort: cut.truncated || cut.atLimit !== undefined,
      hidesGroups,
      valueOrder: listedValues(config.groups, groupFields),
      ...(numericMetrics.size > 0
        ? { numericMetrics: [...numericMetrics] }
        : {}),
    }),
  };
}
