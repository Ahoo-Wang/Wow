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
  AggregationDateUnit,
  AggregationGroupType,
  SortDirection,
} from '@ahoo-wang/wow-client/dsl';
import { cleanup, render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it } from 'vitest';
import {
  projectAnalysis,
  text,
  type BoxplotData,
  type CalendarData,
  type CandlestickData,
  type CartesianData,
  type FunnelData,
  type HeatmapData,
  type MapData,
  type MetricCardData,
  type ParallelData,
  type RadarData,
  type RecordData,
  type ScatterData,
} from '../src/index.js';
import {
  cartesianStackCurrencyAt,
  hasMixedChartCurrencies,
} from '../src/analysis/chartCurrencies.js';
import { AnalysisChart } from '../src/ui/analysis/AnalysisChart.js';
import { boxplotOption } from '../src/ui/charts/boxplotOption.js';
import { candlestickOption } from '../src/ui/charts/candlestickOption.js';
import { cartesianFit } from '../src/ui/charts/cartesianFit.js';
import { optionOf } from '../src/ui/charts/cartesianOption.js';
import { cartesianPlan } from '../src/ui/charts/cartesianPlan.js';
import { drawnStages, funnelOption } from '../src/ui/charts/funnelOption.js';
import {
  heatmapLabelsFit,
  heatmapOption,
} from '../src/ui/charts/heatmapOption.js';
import { mapOption } from '../src/ui/charts/mapOption.js';
import { parallelOption, radarOption } from '../src/ui/charts/profileOption.js';
import { readChart } from '../src/ui/charts/reading.js';
import { scatterOption } from '../src/ui/charts/scatterOption.js';
import { sparklineOption } from '../src/ui/charts/sparklineOption.js';
import { CHART_FALLBACK } from '../src/ui/charts/theme.js';
import { calendarOption } from '../src/ui/charts/timeOption.js';
import { ViewSurface, zhCN } from '../src/ui/index.js';
import { analysisConfig } from './fixtures.js';
import {
  BOX_METRICS,
  COUNT_ORDERS,
  EN_NOTE,
  OHLC_METRICS,
  SUM_AMOUNT,
  SUM_COST,
  THEME,
  ZH_NOTE,
  boxRow,
  candleRow,
  cartesianCase,
  columnFor,
  en,
  labelFor,
  moneyDefinition,
  tooltipFormatter,
  type FamilyCase,
} from './fixtures/chartMixedCurrency.js';

afterEach(cleanup);

const CASES: FamilyCase[] = [
  cartesianCase('bar'),
  cartesianCase('line'),
  cartesianCase('area'),
  cartesianCase('combo'),
  {
    family: 'heatmap',
    config: analysisConfig({
      groups: [
        { alias: 'region', field: 'region', type: AggregationGroupType.TERMS },
        {
          alias: 'channel',
          field: 'channel',
          type: AggregationGroupType.TERMS,
        },
      ],
      metrics: [SUM_AMOUNT],
      sort: [{ alias: 'total', direction: SortDirection.DESC }],
      layout: 'chart',
      chart: {
        type: 'heatmap',
        labels: true,
        heatmap: { x: 'region', y: 'channel', value: 'total' },
      },
    }),
    mixedRows: [
      {
        region: 'US',
        channel: 'Web',
        total: 1,
        total__currencies: 1,
        total__currency: 'USD',
      },
      {
        region: 'JP',
        channel: 'Web',
        total: 200,
        total__currencies: 1,
        total__currency: 'JPY',
      },
    ],
    singleRows: [
      {
        region: 'US',
        channel: 'Web',
        total: 1,
        total__currencies: 1,
        total__currency: 'USD',
      },
      {
        region: 'CA',
        channel: 'Web',
        total: 200,
        total__currencies: 1,
        total__currency: 'USD',
      },
    ],
    tooltips(chart, config, columns) {
      const option = heatmapOption(
        chart as HeatmapData,
        {
          spec: config.chart,
          label: labelFor(columns),
          column: columnFor(columns),
          animate: false,
          pickable: false,
        },
        THEME,
      );
      const format = tooltipFormatter(option);
      return [
        format({ value: [0, 0, 1, 1] }),
        format({ value: [1, 0, 200, 200] }),
      ];
    },
    labels(chart, config, columns) {
      const data = chart as HeatmapData;
      const label = labelFor(columns);
      expect(
        heatmapLabelsFit(
          data,
          { spec: config.chart, label },
          600,
          300,
          text => text.length * 7,
        ),
      ).toBe(true);
      const option = heatmapOption(
        data,
        {
          spec: config.chart,
          label,
          column: columnFor(columns),
          animate: false,
          pickable: false,
        },
        THEME,
      );
      const series = (
        option.series as {
          label: { formatter: (p: { value: number[] }) => string };
        }[]
      )[0];
      return [
        series.label.formatter({ value: [0, 0, 1, 1] }),
        series.label.formatter({ value: [1, 0, 200, 200] }),
      ];
    },
  },
  {
    family: 'calendar',
    config: analysisConfig({
      groups: [
        {
          alias: 'day',
          field: 'day',
          type: AggregationGroupType.DATE_HISTOGRAM,
          unit: AggregationDateUnit.DAY,
          timeZone: 'UTC',
        },
      ],
      metrics: [SUM_AMOUNT],
      sort: [{ alias: 'day', direction: SortDirection.ASC }],
      layout: 'chart',
      chart: {
        type: 'calendar',
        calendar: { date: 'day', value: 'total' },
      },
    }),
    mixedRows: [
      {
        day: '2026-09-01T00:00:00Z',
        total: 1,
        total__currencies: 1,
        total__currency: 'USD',
      },
      {
        day: '2026-09-02T00:00:00Z',
        total: 200,
        total__currencies: 1,
        total__currency: 'JPY',
      },
    ],
    singleRows: [
      {
        day: '2026-09-01T00:00:00Z',
        total: 1,
        total__currencies: 1,
        total__currency: 'USD',
      },
      {
        day: '2026-09-02T00:00:00Z',
        total: 200,
        total__currencies: 1,
        total__currency: 'USD',
      },
    ],
    tooltips(chart, config, columns) {
      const option = calendarOption(
        chart as CalendarData,
        {
          spec: config.chart,
          label: labelFor(columns),
          column: columnFor(columns),
          locale: 'en-US',
          animate: false,
          pickable: false,
          other: 'Other',
        },
        THEME,
      );
      const format = tooltipFormatter(option);
      return [format({ data: { id: 'd0' } }), format({ data: { id: 'd1' } })];
    },
  },
  {
    family: 'map',
    config: analysisConfig({
      groups: [
        { alias: 'region', field: 'region', type: AggregationGroupType.TERMS },
      ],
      metrics: [SUM_AMOUNT],
      sort: [{ alias: 'total', direction: SortDirection.DESC }],
      layout: 'chart',
      chart: {
        type: 'map',
        map: { region: 'region', value: 'total', map: 'world' },
      },
    }),
    mixedRows: [
      { region: 'US', total: 1, total__currencies: 1, total__currency: 'USD' },
      {
        region: 'JP',
        total: 200,
        total__currencies: 1,
        total__currency: 'JPY',
      },
    ],
    singleRows: [
      { region: 'US', total: 1, total__currencies: 1, total__currency: 'USD' },
      {
        region: 'CA',
        total: 200,
        total__currencies: 1,
        total__currency: 'USD',
      },
    ],
    tooltips(chart, config, columns) {
      const option = mapOption(
        chart as MapData,
        'world',
        {
          spec: config.chart,
          label: labelFor(columns),
          column: columnFor(columns),
          animate: false,
          pickable: false,
        },
        THEME,
      );
      const format = tooltipFormatter(option);
      return [format({ name: 'US' }), format({ name: 'JP' })];
    },
  },
  {
    family: 'scatter',
    config: analysisConfig({
      groups: [
        { alias: 'region', field: 'region', type: AggregationGroupType.TERMS },
      ],
      metrics: [SUM_AMOUNT, SUM_COST],
      sort: [{ alias: 'total', direction: SortDirection.DESC }],
      layout: 'chart',
      chart: {
        type: 'scatter',
        scatter: {
          category: 'region',
          x: 'total',
          y: 'cost',
          size: 'total',
        },
      },
    }),
    mixedRows: [
      {
        region: 'US',
        total: 1,
        total__currencies: 1,
        total__currency: 'USD',
        cost: 2,
        cost__currencies: 1,
        cost__currency: 'USD',
      },
      {
        region: 'JP',
        total: 200,
        total__currencies: 1,
        total__currency: 'JPY',
        cost: 300,
        cost__currencies: 1,
        cost__currency: 'JPY',
      },
    ],
    singleRows: [
      {
        region: 'US',
        total: 1,
        total__currencies: 1,
        total__currency: 'USD',
        cost: 2,
        cost__currencies: 1,
        cost__currency: 'USD',
      },
      {
        region: 'CA',
        total: 200,
        total__currencies: 1,
        total__currency: 'USD',
        cost: 300,
        cost__currencies: 1,
        cost__currency: 'USD',
      },
    ],
    tooltips(chart, config, columns) {
      const option = scatterOption(
        chart as ScatterData,
        {
          spec: config.chart,
          label: labelFor(columns),
          column: columnFor(columns),
          fallback: { x: 'X', y: 'Y' },
          animate: false,
          pickable: false,
          locale: 'en-US',
        },
        THEME,
      );
      const format = tooltipFormatter(option);
      return [format({ dataIndex: 0 }), format({ dataIndex: 1 })];
    },
  },
  {
    family: 'radar',
    config: analysisConfig({
      groups: [
        { alias: 'region', field: 'region', type: AggregationGroupType.TERMS },
      ],
      metrics: [SUM_AMOUNT, SUM_COST, COUNT_ORDERS],
      sort: [{ alias: 'total', direction: SortDirection.DESC }],
      layout: 'chart',
      chart: {
        type: 'radar',
        radar: { category: 'region', metrics: ['total', 'cost', 'orders'] },
      },
    }),
    mixedRows: [
      {
        region: 'US',
        total: 1,
        total__currencies: 1,
        total__currency: 'USD',
        cost: 2,
        cost__currencies: 1,
        cost__currency: 'USD',
        orders: 5,
      },
      {
        region: 'JP',
        total: 200,
        total__currencies: 1,
        total__currency: 'JPY',
        cost: 300,
        cost__currencies: 1,
        cost__currency: 'JPY',
        orders: 10,
      },
    ],
    singleRows: [
      {
        region: 'US',
        total: 1,
        total__currencies: 1,
        total__currency: 'USD',
        cost: 2,
        cost__currencies: 1,
        cost__currency: 'USD',
        orders: 5,
      },
      {
        region: 'CA',
        total: 200,
        total__currencies: 1,
        total__currency: 'USD',
        cost: 300,
        cost__currencies: 1,
        cost__currency: 'USD',
        orders: 10,
      },
    ],
    tooltips(chart, config, columns) {
      const option = radarOption(
        chart as RadarData,
        {
          spec: config.chart,
          label: labelFor(columns),
          column: columnFor(columns),
          animate: false,
          pickable: false,
        },
        THEME,
      );
      const format = tooltipFormatter(option);
      return [format({ dataIndex: 0 }), format({ dataIndex: 1 })];
    },
  },
  {
    family: 'parallel coordinates',
    config: analysisConfig({
      groups: [
        { alias: 'region', field: 'region', type: AggregationGroupType.TERMS },
      ],
      metrics: [SUM_AMOUNT, SUM_COST, COUNT_ORDERS],
      sort: [{ alias: 'total', direction: SortDirection.DESC }],
      layout: 'chart',
      chart: {
        type: 'parallel',
        parallel: { category: 'region', metrics: ['total', 'cost', 'orders'] },
      },
    }),
    mixedRows: [
      {
        region: 'US',
        total: 1,
        total__currencies: 1,
        total__currency: 'USD',
        cost: 2,
        cost__currencies: 1,
        cost__currency: 'USD',
        orders: 5,
      },
      {
        region: 'JP',
        total: 200,
        total__currencies: 1,
        total__currency: 'JPY',
        cost: 300,
        cost__currencies: 1,
        cost__currency: 'JPY',
        orders: 10,
      },
    ],
    singleRows: [
      {
        region: 'US',
        total: 1,
        total__currencies: 1,
        total__currency: 'USD',
        cost: 2,
        cost__currencies: 1,
        cost__currency: 'USD',
        orders: 5,
      },
      {
        region: 'CA',
        total: 200,
        total__currencies: 1,
        total__currency: 'USD',
        cost: 300,
        cost__currencies: 1,
        cost__currency: 'USD',
        orders: 10,
      },
    ],
    tooltips(chart, config, columns) {
      const option = parallelOption(
        chart as ParallelData,
        {
          spec: config.chart,
          label: labelFor(columns),
          column: columnFor(columns),
          animate: false,
          pickable: false,
        },
        THEME,
      );
      const format = tooltipFormatter(option);
      return [format({ dataIndex: 0 }), format({ dataIndex: 1 })];
    },
  },
  {
    family: 'boxplot',
    config: analysisConfig({
      groups: [
        { alias: 'region', field: 'region', type: AggregationGroupType.TERMS },
      ],
      metrics: [...BOX_METRICS],
      sort: [{ alias: 'amount_p50', direction: SortDirection.DESC }],
      layout: 'chart',
      chart: {
        type: 'boxplot',
        boxplot: {
          category: 'region',
          low: 'amount_min',
          q1: 'amount_p25',
          median: 'amount_p50',
          q3: 'amount_p75',
          high: 'amount_max',
        },
      },
    }),
    mixedRows: [
      boxRow('US', [1, 2, 3, 4, 5], 'USD'),
      boxRow('JP', [100, 150, 200, 250, 300], 'JPY'),
    ],
    singleRows: [
      boxRow('US', [1, 2, 3, 4, 5], 'USD'),
      boxRow('CA', [100, 150, 200, 250, 300], 'USD'),
    ],
    tooltips(chart, config, columns) {
      const option = boxplotOption(
        chart as BoxplotData,
        {
          spec: config.chart,
          label: labelFor(columns),
          column: columnFor(columns),
          animate: false,
          pickable: false,
        },
        THEME,
      );
      const format = tooltipFormatter(option);
      return [format({ dataIndex: 0 }), format({ dataIndex: 1 })];
    },
  },
  {
    family: 'candlestick',
    config: analysisConfig({
      groups: [
        {
          alias: 'day',
          field: 'day',
          type: AggregationGroupType.DATE_HISTOGRAM,
          unit: AggregationDateUnit.DAY,
          timeZone: 'UTC',
        },
      ],
      metrics: [...OHLC_METRICS],
      sort: [{ alias: 'day', direction: SortDirection.ASC }],
      layout: 'chart',
      chart: {
        type: 'candlestick',
        candlestick: {
          x: 'day',
          open: 'amount_open',
          high: 'amount_high',
          low: 'amount_low',
          close: 'amount_close',
        },
      },
    }),
    mixedRows: [
      candleRow('2026-09-01T00:00:00Z', [10, 50, 10, 40], 'USD'),
      candleRow('2026-09-02T00:00:00Z', [100, 300, 5, 200], 'JPY'),
    ],
    singleRows: [
      candleRow('2026-09-01T00:00:00Z', [10, 50, 10, 40], 'USD'),
      candleRow('2026-09-02T00:00:00Z', [100, 300, 5, 200], 'USD'),
    ],
    tooltips(chart, config, columns) {
      const option = candlestickOption(
        chart as CandlestickData,
        {
          spec: config.chart,
          label: labelFor(columns),
          column: columnFor(columns),
          animate: false,
          pickable: false,
          words: { rise: 'Rise', fall: 'Fall', flat: 'Flat' },
        },
        THEME,
      );
      const format = tooltipFormatter(option);
      return [format({ dataIndex: 0 }), format({ dataIndex: 1 })];
    },
  },
  {
    family: 'funnel by group',
    config: analysisConfig({
      groups: [
        { alias: 'region', field: 'region', type: AggregationGroupType.TERMS },
      ],
      metrics: [SUM_AMOUNT],
      sort: [{ alias: 'total', direction: SortDirection.DESC }],
      layout: 'chart',
      chart: {
        type: 'funnel',
        funnel: {
          stages: {
            from: 'group',
            category: 'region',
            value: 'total',
            order: ['East', 'West'],
          },
        },
      },
    }),
    mixedRows: [
      {
        region: 'East',
        total: 1,
        total__currencies: 1,
        total__currency: 'USD',
      },
      {
        region: 'West',
        total: 200,
        total__currencies: 1,
        total__currency: 'JPY',
      },
    ],
    singleRows: [
      {
        region: 'East',
        total: 1,
        total__currencies: 1,
        total__currency: 'USD',
      },
      {
        region: 'West',
        total: 200,
        total__currencies: 1,
        total__currency: 'USD',
      },
    ],
    tooltips(chart, config, columns) {
      const option = funnelOption(
        chart as FunnelData,
        {
          spec: config.chart,
          label: labelFor(columns),
          column: columnFor(columns),
          locale: 'en-US',
          animate: false,
          words: {
            value: 'Value',
            fromPrevious: 'From previous',
            fromFirst: 'From first',
            drop: 'Drop',
            largest: 'Largest drop',
          },
        },
        THEME,
      );
      const format = tooltipFormatter(option);
      return [format({ dataIndex: 0 }), format({ dataIndex: 1 })];
    },
    labels(chart, config, columns) {
      return drawnStages(chart as FunnelData, {
        spec: config.chart,
        label: labelFor(columns),
        column: columnFor(columns),
        locale: 'en-US',
      }).map(stage => stage.text);
    },
  },
  {
    family: 'metric card with trend',
    config: analysisConfig({
      groups: [
        {
          alias: 'day',
          field: 'day',
          type: AggregationGroupType.DATE_HISTOGRAM,
          unit: AggregationDateUnit.DAY,
          timeZone: 'UTC',
        },
      ],
      metrics: [SUM_AMOUNT],
      sort: [{ alias: 'day', direction: SortDirection.ASC }],
      layout: 'chart',
      chart: {
        type: 'metric',
        metric: { metric: 'total', trend: { x: 'day' } },
      },
    }),
    mixedRows: [
      {
        day: '2026-09-01T00:00:00Z',
        total: 1,
        total__currencies: 1,
        total__currency: 'USD',
      },
      {
        day: '2026-09-02T00:00:00Z',
        total: 200,
        total__currencies: 1,
        total__currency: 'JPY',
      },
      {
        day: '2026-09-03T00:00:00Z',
        total: 300,
        total__currencies: 1,
        total__currency: 'JPY',
      },
    ],
    singleRows: [
      {
        day: '2026-09-01T00:00:00Z',
        total: 1,
        total__currencies: 1,
        total__currency: 'USD',
      },
      {
        day: '2026-09-02T00:00:00Z',
        total: 200,
        total__currencies: 1,
        total__currency: 'USD',
      },
      {
        day: '2026-09-03T00:00:00Z',
        total: 300,
        total__currencies: 1,
        total__currency: 'USD',
      },
    ],
    tooltips(chart, config, columns) {
      const data = chart as MetricCardData;
      const option = sparklineOption(
        data.trend!,
        {
          data,
          spec: config.chart,
          label: labelFor(columns),
          x: 'day',
          metric: 'total',
          name: 'Trend',
          animate: false,
        },
        THEME,
      );
      const format = tooltipFormatter(option);
      return [format([{ dataIndex: 0 }]), format([{ dataIndex: 1 }])];
    },
  },
];

describe('mixed-currency comparison charts (#8019)', () => {
  it.each(CASES)(
    '$family labels each value in its own currency across labels, tooltips, screen-reader table, and note',
    ({ config, mixedRows, tooltips, labels }) => {
      const projected = projectAnalysis(moneyDefinition(), config, mixedRows);
      expect(projected.chart).toBeDefined();
      const chart = projected.chart!;
      expect(hasMixedChartCurrencies(chart)).toBe(true);

      // Tooltips carry each row's currency ($ for USD, ¥ for JPY).
      const tips = tooltips(chart, config, projected.columns);
      expect(tips[0]).toContain('$');
      expect(tips[1]).toContain('¥');

      // On-mark labels carry each value's currency when the family writes them.
      if (labels) {
        const markLabels = labels(chart, config, projected.columns);
        expect(markLabels[0]).toContain('$');
        expect(markLabels[1]).toContain('¥');
      }

      // Screen-reader table and sentence carry each row's currency.
      const reading = readChart(chart, config.chart, {
        messages: en,
        label: labelFor(projected.columns),
        column: columnFor(projected.columns),
        locale: 'en-US',
      });
      const flatCells = reading.rows.flat().join(' ');
      expect(flatCells).toContain('$');
      expect(flatCells).toContain('¥');
      expect(reading.sentence).toContain('$');
      expect(reading.sentence).toContain('¥');

      // Rendered chart shows the mixed-currency note and formatted reading table in EN.
      const { unmount } = render(
        <ViewSurface locale="en-US">
          <AnalysisChart
            data={chart}
            spec={config.chart}
            columns={projected.columns}
          />
        </ViewSurface>,
      );
      expect(screen.getByText(EN_NOTE)).toBeTruthy();
      const tableText = screen.getByRole('table').textContent ?? '';
      expect(tableText).toContain('$');
      expect(tableText).toContain('¥');
      unmount();

      // Rendered chart shows the localized Chinese note in zh-CN.
      render(
        <ViewSurface locale="zh-CN" messages={zhCN}>
          <AnalysisChart
            data={chart}
            spec={config.chart}
            columns={projected.columns}
          />
        </ViewSurface>,
      );
      expect(screen.getByText(ZH_NOTE)).toBeTruthy();
    },
  );

  it.each(CASES)(
    '$family keeps single-currency charts clean with no mixed-currency note',
    ({ config, singleRows }) => {
      const projected = projectAnalysis(moneyDefinition(), config, singleRows);
      const chart = projected.chart!;
      expect(hasMixedChartCurrencies(chart)).toBe(false);

      render(
        <ViewSurface locale="en-US">
          <AnalysisChart
            data={chart}
            spec={config.chart}
            columns={projected.columns}
          />
        </ViewSurface>,
      );
      expect(screen.queryByText(EN_NOTE)).toBeNull();
      const tableText = screen.getByRole('table').textContent ?? '';
      expect(tableText).toContain('$');
      expect(tableText).not.toContain('¥');
    },
  );

  it('does not guess a currency for rows without a readable currency code', () => {
    const config = CASES[0].config;
    const partialMixed = projectAnalysis(moneyDefinition(), config, [
      { region: 'US', total: 1, total__currencies: 1, total__currency: 'USD' },
      {
        region: 'JP',
        total: 200,
        total__currencies: 1,
        total__currency: 'JPY',
      },
      { region: 'Unknown', total: 50, total__currencies: 0 },
    ]);
    const reading = readChart(partialMixed.chart!, config.chart, {
      messages: en,
      label: labelFor(partialMixed.columns),
      column: columnFor(partialMixed.columns),
      locale: 'en-US',
    });
    expect(hasMixedChartCurrencies(partialMixed.chart!)).toBe(true);
    expect(reading.rows[0][1]).toContain('$1.00');
    expect(reading.rows[1][1]).toContain('¥200');
    expect(reading.rows[2][1]).toBe('50.00');

    // Only one known currency plus an unknown row: row 0 keeps its currency, no mixed note.
    const singleWithUnknown = projectAnalysis(moneyDefinition(), config, [
      { region: 'US', total: 1, total__currencies: 1, total__currency: 'USD' },
      { region: 'Unknown', total: 50, total__currencies: 0 },
    ]);
    expect(hasMixedChartCurrencies(singleWithUnknown.chart!)).toBe(false);
    const readingSingle = readChart(singleWithUnknown.chart!, config.chart, {
      messages: en,
      label: labelFor(singleWithUnknown.columns),
      column: columnFor(singleWithUnknown.columns),
      locale: 'en-US',
    });
    expect(readingSingle.rows[0][1]).toContain('$1.00');
    expect(readingSingle.rows[1][1]).toBe('50.00');
  });

  it('updates the mixed-currency note when toggling a split cartesian series off while keeping visible currency labels', async () => {
    const user = userEvent.setup();
    const config = analysisConfig({
      groups: [
        {
          alias: 'channel',
          field: 'channel',
          type: AggregationGroupType.TERMS,
        },
        { alias: 'region', field: 'region', type: AggregationGroupType.TERMS },
      ],
      metrics: [SUM_AMOUNT],
      sort: [{ alias: 'total', direction: SortDirection.DESC }],
      layout: 'chart',
      chart: {
        type: 'bar',
        labels: true,
        cartesian: {
          x: 'channel',
          splitBy: 'region',
          series: [{ metric: 'total' }],
        },
      },
    });
    const projected = projectAnalysis(moneyDefinition(), config, [
      {
        channel: 'Web',
        region: 'US',
        total: 10,
        total__currencies: 1,
        total__currency: 'USD',
      },
      {
        channel: 'Web',
        region: 'JP',
        total: 2000,
        total__currencies: 1,
        total__currency: 'JPY',
      },
    ]);
    render(
      <ViewSurface locale="en-US">
        <AnalysisChart
          data={projected.chart!}
          spec={config.chart}
          columns={projected.columns}
        />
      </ViewSurface>,
    );
    expect(screen.getByText(EN_NOTE)).toBeTruthy();
    // Hide the JP series in the legend: only USD remains visible, so the note hides
    // while the remaining US reading cell keeps its $ currency.
    await user.click(screen.getByRole('button', { name: 'JP' }));
    expect(screen.queryByText(EN_NOTE)).toBeNull();
    const tableText = screen.getByRole('table').textContent ?? '';
    expect(tableText).toContain('$10.00');
    expect(tableText).not.toContain('¥');
  });

  it('formats cartesian peak marks, zoomed labels, stack totals, and unfinished calendar days in row currency', () => {
    // 1. Long cartesian bar chart with peaksOnly + extremes + cartesianFit zoom
    const longConfig = analysisConfig({
      groups: [
        { alias: 'region', field: 'region', type: AggregationGroupType.TERMS },
      ],
      metrics: [SUM_AMOUNT],
      sort: [{ alias: 'total', direction: SortDirection.DESC }],
      layout: 'chart',
      chart: {
        type: 'bar',
        cartesian: {
          x: 'region',
          orientation: 'vertical',
          extremes: true,
          series: [{ metric: 'total' }],
        },
      },
    });
    const longRows: RecordData[] = Array.from({ length: 16 }, (_, i) => ({
      region: i === 0 ? text('label.chart.other') : `R${i}`,
      total: i === 0 ? 1 : (i + 1) * 100,
      total__currencies: 1,
      total__currency: i === 0 ? 'USD' : 'JPY',
    }));
    const projectedLong = projectAnalysis(
      moneyDefinition(),
      longConfig,
      longRows,
    );
    const longChart = projectedLong.chart as CartesianData;
    const plan = cartesianPlan(longChart, {
      spec: longConfig.chart,
      label: labelFor(projectedLong.columns),
      column: columnFor(projectedLong.columns),
      locale: 'en-US',
      animate: false,
      pickable: false,
    });
    const opt = optionOf(plan, THEME);
    const markPoints = (
      (
        opt.series as {
          markPoint?: { data: { label: { formatter: string } }[] };
        }[]
      )[0].markPoint?.data ?? []
    ).map(item => item.label.formatter);
    expect(markPoints.some(t => t.includes('¥'))).toBe(true);
    expect(markPoints.some(t => t.includes('$'))).toBe(true);
    const fitPatch = cartesianFit(
      plan,
      600,
      300,
      str => str.length * 7,
      { start: 0, end: 25 },
      CHART_FALLBACK.text,
    );
    const zoomedFormatter = (
      fitPatch.series as {
        label?: {
          formatter?: (p: { value: number; dataIndex: number }) => string;
        };
      }[]
    )[0]?.label?.formatter;
    expect(zoomedFormatter?.({ value: 1, dataIndex: 0 })).toContain('$');
    expect(zoomedFormatter?.({ value: 200, dataIndex: 1 })).toContain('¥');

    // Verify sayAll preserves currencies even when a translated message key is inside data.
    render(
      <ViewSurface locale="en-US">
        <AnalysisChart
          data={longChart}
          spec={longConfig.chart}
          columns={projectedLong.columns}
        />
      </ViewSurface>,
    );
    expect(screen.getByText(EN_NOTE)).toBeTruthy();

    // 2. Stacked bar where each x point is single-currency (Day 1 USD+USD, Day 2 JPY+JPY)
    const stackedConfig = analysisConfig({
      groups: [
        {
          alias: 'channel',
          field: 'channel',
          type: AggregationGroupType.TERMS,
        },
        { alias: 'region', field: 'region', type: AggregationGroupType.TERMS },
      ],
      metrics: [SUM_AMOUNT],
      sort: [{ alias: 'total', direction: SortDirection.DESC }],
      layout: 'chart',
      chart: {
        type: 'bar',
        labels: true,
        cartesian: {
          x: 'channel',
          splitBy: 'region',
          series: [{ metric: 'total', stack: 'total' }],
        },
      },
    });
    const projectedStacked = projectAnalysis(moneyDefinition(), stackedConfig, [
      {
        channel: 'US-Day',
        region: 'A',
        total: 10,
        total__currencies: 1,
        total__currency: 'USD',
      },
      {
        channel: 'US-Day',
        region: 'B',
        total: 20,
        total__currencies: 1,
        total__currency: 'USD',
      },
      {
        channel: 'JP-Day',
        region: 'A',
        total: 100,
        total__currencies: 1,
        total__currency: 'JPY',
      },
      {
        channel: 'JP-Day',
        region: 'B',
        total: 200,
        total__currencies: 1,
        total__currency: 'JPY',
      },
    ]);
    const stackedChart = projectedStacked.chart as CartesianData;
    const stackedPlan = cartesianPlan(stackedChart, {
      spec: stackedConfig.chart,
      label: labelFor(projectedStacked.columns),
      column: columnFor(projectedStacked.columns),
      locale: 'en-US',
      animate: false,
      pickable: false,
    });
    expect(cartesianStackCurrencyAt(stackedChart, stackedChart.series, 0)).toBe(
      'USD',
    );
    expect(cartesianStackCurrencyAt(stackedChart, stackedChart.series, 1)).toBe(
      'JPY',
    );
    expect(stackedPlan.totals[0]?.every[0]).toContain('$30');
    expect(stackedPlan.totals[0]?.every[1]).toContain('¥300');

    // 3. Calendar with unfinished bucket (`withUnfinished` preserves currencies)
    const calendarCase = CASES.find(c => c.family === 'calendar')!;
    const projectedUnfinished = projectAnalysis(
      moneyDefinition(),
      calendarCase.config,
      calendarCase.mixedRows,
      { context: { now: new Date('2026-09-02T12:00:00Z'), timeZone: 'UTC' } },
    );
    expect(
      (projectedUnfinished.chart as CalendarData).unfinished,
    ).toBeDefined();
    expect(hasMixedChartCurrencies(projectedUnfinished.chart!)).toBe(true);
  });

  it('writes a metric card headline, change, target, and compare value in their currencies when the trend mixes currencies', () => {
    const config = analysisConfig({
      groups: [
        {
          alias: 'day',
          field: 'day',
          type: AggregationGroupType.DATE_HISTOGRAM,
          unit: AggregationDateUnit.DAY,
          timeZone: 'UTC',
        },
      ],
      metrics: [SUM_AMOUNT, SUM_COST],
      sort: [{ alias: 'day', direction: SortDirection.ASC }],
      layout: 'chart',
      chart: {
        type: 'metric',
        metric: {
          metric: 'total',
          target: 500,
          compare: { metric: 'cost', mode: 'delta' },
          trend: { x: 'day' },
        },
      },
    });
    const projected = projectAnalysis(moneyDefinition(), config, [
      {
        day: '2026-09-01T00:00:00Z',
        total: 1,
        total__currencies: 1,
        total__currency: 'USD',
        cost: 1,
        cost__currencies: 1,
        cost__currency: 'USD',
      },
      {
        day: '2026-09-02T00:00:00Z',
        total: 200,
        total__currencies: 1,
        total__currency: 'JPY',
        cost: 50,
        cost__currencies: 1,
        cost__currency: 'EUR',
      },
      {
        day: '2026-09-03T00:00:00Z',
        total: 300,
        total__currencies: 1,
        total__currency: 'JPY',
        cost: 80,
        cost__currencies: 1,
        cost__currency: 'EUR',
      },
    ]);
    render(
      <ViewSurface locale="en-US">
        <AnalysisChart
          data={projected.chart!}
          spec={config.chart}
          columns={projected.columns}
        />
      </ViewSurface>,
    );
    expect(
      document.querySelector('[data-slot="metric-value"]')?.textContent,
    ).toBe('¥300.00');
    expect(
      document.querySelector('[data-slot="metric-change"]')?.textContent,
    ).toContain('+¥100.00');
    expect(screen.getByText(EN_NOTE)).toBeTruthy();
    const tableText = screen.getByRole('table').textContent ?? '';
    expect(tableText).toContain('€80.00');
    expect(tableText).toContain('¥500.00');
  });
});
