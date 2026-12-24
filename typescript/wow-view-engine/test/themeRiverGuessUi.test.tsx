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

  const foldedRiver = (
    day2Overrides: Record<string, number | null | undefined>,
  ) => {
    const regions = Array.from({ length: 9 }, (_, index) => `w${index}`);
    return shapeChart(
      analysisConfig({
        groups: [
          {
            type: AggregationGroupType.DATE_HISTOGRAM,
            field: 'createdAt',
            alias: 'day',
            unit: AggregationDateUnit.DAY,
            timeZone: 'UTC',
          },
          {
            type: AggregationGroupType.TERMS,
            field: 'region',
            alias: 'region',
          },
        ],
        metrics: [
          {
            type: AggregationMetricType.NUMERIC,
            alias: 'a',
            function: AggregationFunction.SUM,
            expression: {
              type: AggregationExpressionType.FIELD,
              field: 'amount',
            },
          },
        ],
        sort: [],
        layout: 'chart',
        chart: RIVER,
      }),
      [
        ...regions.map((region, index) => ({
          day: '2026-09-01T00:00:00.000Z',
          region,
          a: 90 - index,
        })),
        ...regions.flatMap((region, index) => {
          if (region in day2Overrides) {
            const value = day2Overrides[region];
            return value === undefined
              ? []
              : [{ day: '2026-09-02T00:00:00.000Z', region, a: value }];
          }
          return [{ day: '2026-09-02T00:00:00.000Z', region, a: 90 - index }];
        }),
      ],
      undefined,
      { timeZone: 'UTC' },
    ) as ChartData;
  };

  it('reads a folded "other" by its measured part when at least one folded stream was measured', async () => {
    // w7 is measured (83) and w8 is unmeasured (null): the band is drawn at 83.
    const partialData = foldedRiver({ w8: null });
    const { container } = render(
      <ViewSurface messages={{ 'label.summary.unavailable': 'n/a' }}>
        <AnalysisChart data={partialData} spec={RIVER} />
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
    const tip = option.tooltip[0].formatter([{ value: [1, 83, 'w0'] }]);
    expect(tip).toContain('83');
    expect(tip).toContain('Of the groups with a number only');
    expect(tip).not.toContain('n/a');
    const reading = [
      ...container.querySelectorAll('[data-slot="chart-reading"] tbody tr'),
    ].map(row => [...row.children].map(cell => cell.textContent));
    expect(reading[1]?.[reading[1].length - 1]).toBe(
      '83 · Of the groups with a number only',
    );
    cleanup();

    // w7 is a measured 0 while w8 is unmeasured: still a measured part (0), not "n/a".
    const zeroMeasured = foldedRiver({ w7: 0, w8: null });
    const zeroView = render(
      <ViewSurface messages={{ 'label.summary.unavailable': 'n/a' }}>
        <AnalysisChart data={zeroMeasured} spec={RIVER} />
      </ViewSurface>,
    );
    const zeroReading = [
      ...zeroView.container.querySelectorAll(
        '[data-slot="chart-reading"] tbody tr',
      ),
    ].map(row => [...row.children].map(cell => cell.textContent));
    expect(zeroReading[1]?.[zeroReading[1].length - 1]).toBe(
      '0 · Of the groups with a number only',
    );
    cleanup();

    // Every folded stream unmeasured (both w7 and w8 null): still reads "n/a".
    const allGuessed = foldedRiver({ w7: null, w8: null });
    const noneView = render(
      <ViewSurface messages={{ 'label.summary.unavailable': 'n/a' }}>
        <AnalysisChart data={allGuessed} spec={RIVER} />
      </ViewSurface>,
    );
    const noneReading = [
      ...noneView.container.querySelectorAll(
        '[data-slot="chart-reading"] tbody tr',
      ),
    ].map(row => [...row.children].map(cell => cell.textContent));
    expect(noneReading[1]?.[noneReading[1].length - 1]).toBe('n/a');
  });
});
