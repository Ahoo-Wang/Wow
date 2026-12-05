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

/**
 * A point the theme river guessed (#7949) is written in the host's own word
 * for "no number" (`label.summary.unavailable`), in the tooltip ECharts is
 * given and in the reading table alike — not in a word of the chart's own.
 */

import {
  AggregationDateUnit,
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
} from '@ahoo-wang/wow-client/dsl';
import { cleanup, render, waitFor } from '@testing-library/react';
import { getInstanceByDom } from 'echarts/core';
import { afterEach, describe, expect, it } from 'vitest';
import type { ChartData, ChartSpec } from '../src/index.js';
import { shapeChart } from '../src/analysis/chart.js';
import { AnalysisChart, ViewSurface } from '../src/ui/index.js';
import { analysisConfig } from './fixtures.js';

afterEach(cleanup);

const RIVER: ChartSpec = {
  type: 'themeRiver',
  themeRiver: { x: 'day', splitBy: 'region', value: 'a' },
};

/** Two regions over two days; the west has no row on the second, and 「只保留」 says nothing of why. */
const data = shapeChart(
  analysisConfig({
    groups: [
      {
        type: AggregationGroupType.DATE_HISTOGRAM,
        field: 'createdAt',
        alias: 'day',
        unit: AggregationDateUnit.DAY,
        timeZone: 'UTC',
      },
      { type: AggregationGroupType.TERMS, field: 'region', alias: 'region' },
    ],
    metrics: [
      {
        type: AggregationMetricType.NUMERIC,
        alias: 'a',
        function: AggregationFunction.SUM,
        expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
      },
    ],
    top: { within: 'region', count: 2, metric: 'a' },
    sort: [],
    layout: 'chart',
    chart: RIVER,
  }),
  [
    { day: '2026-09-01T00:00:00.000Z', region: 'e', a: 3 },
    { day: '2026-09-01T00:00:00.000Z', region: 'w', a: 2 },
    { day: '2026-09-02T00:00:00.000Z', region: 'e', a: 4 },
  ],
  undefined,
  { timeZone: 'UTC' },
) as ChartData;

describe('a river point it guessed', () => {
  it('is written in the host’s word for no number, in the tooltip and the table', async () => {
    const { container } = render(
      <ViewSurface messages={{ 'label.summary.unavailable': 'n/a' }}>
        <AnalysisChart data={data} spec={RIVER} />
      </ViewSurface>,
    );
    const plot = await waitFor(() => {
      const found = container.querySelector<HTMLElement>(
        '[data-slot="chart"][data-chart="themeRiver"] [_echarts_instance_]',
      );
      expect(found).not.toBeNull();
      return found!;
    });
    const option = getInstanceByDom(plot)?.getOption() as {
      tooltip: { formatter: (params: unknown) => string }[];
    };
    const tip = option.tooltip[0].formatter([{ value: [1, 0, 'w'] }]);
    expect(tip).toContain('n/a');
    const reading = [
      ...container.querySelectorAll('[data-slot="chart-reading"] tbody tr'),
    ].map(row => [...row.children].map(cell => cell.textContent));
    expect(reading.flat()).toContain('n/a');
  });
});
