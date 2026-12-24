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

import type { EChartsCoreOption } from 'echarts/core';
import { metricTrendCurrencyAt } from '../../analysis/chartCurrencies.js';
import type { MetricCardData } from '../../analysis/index.js';
import type { ChartSpec } from '../../model/index.js';
import type { FilledNote, ValueLabel } from './family.js';
import { colorOf } from './palette.js';
import { chartText, type ChartTheme } from './theme.js';
import { tooltipFrame, tooltipHtml } from './tooltip.js';

/** What a metric card's trend reads besides its points. */
interface SparklineContext {
  data?: MetricCardData;
  spec?: ChartSpec;
  label: ValueLabel;
  /** The date dimension the trend runs along. */
  x?: string;
  /** The metric the card headlines. */
  metric?: string;
  /** What a point is called in the tooltip: 「趋势」. */
  name: string;
  animate: boolean;
  /** A filled-in bucket as the tooltip says it (`useFilledNote`). */
  filled?: FilledNote;
}

/**
 * A metric card's trend: a line and a faint fill under it, with no axes,
 * no grid and no dots — the headline is the number, and the line only says
 * which way it has been going. The tooltip still reads each point, its day
 * and its value as the column reads it.
 */
/** A sparkline's fill, as a share of an area chart's: 0.12 of 0.2. */
const SPARK_AREA = 0.6;

export function sparklineOption(
  trend: NonNullable<MetricCardData['trend']>,
  { data, spec, label, x, metric, name, animate, filled }: SparklineContext,
  theme: ChartTheme,
): EChartsCoreOption {
  const stroke = theme.resolve(colorOf(spec, 0, ...(metric ? [metric] : [])));
  const days = trend.map(point => label(x, point.x));
  return {
    animation: animate,
    animationDuration: 300,
    textStyle: chartText(theme),
    grid: { left: 2, right: 2, top: 4, bottom: 4 },
    xAxis: { type: 'category', show: false, boundaryGap: false, data: days },
    yAxis: { type: 'value', show: false, scale: true },
    tooltip: {
      ...tooltipFrame(theme),
      trigger: 'axis',
      axisPointer: {
        type: 'line',
        lineStyle: { color: theme.muted, width: theme.grid.width },
      },
      formatter: (params: { dataIndex: number }[]) => {
        const index = params[0]?.dataIndex ?? -1;
        const point = trend[index];
        if (!point || point.value === null) return '';
        const value = label(
          metric,
          point.value,
          undefined,
          data ? metricTrendCurrencyAt(data, index) : undefined,
        );
        return tooltipHtml(days[index] ?? '', [
          {
            color: stroke,
            name,
            // A bucket filled in with 0 says so (D23, Q14).
            value: point.filled && filled ? filled(x, value, metric) : value,
          },
        ]);
      },
    },
    series: [
      {
        type: 'line',
        data: trend.map(point => point.value),
        showSymbol: false,
        symbol: 'circle',
        symbolSize: 6,
        connectNulls: false,
        lineStyle: { color: stroke, width: theme.line.width },
        itemStyle: { color: stroke },
        // Fainter than an area chart's: the card's number is what is read,
        // the trend under it the backdrop.
        areaStyle: {
          color: stroke,
          opacity: theme.line.areaOpacity * SPARK_AREA,
        },
      },
    ],
  };
}
