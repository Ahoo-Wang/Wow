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
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  SortDirection,
} from '@ahoo-wang/wow-client/dsl';
import type {
  AnalysisColumnView,
  AnalysisViewConfig,
  CartesianData,
  ChartData,
  DataViewDefinition,
  RecordData,
} from '../../src/index.js';
import { inCurrency } from '../../src/model/currency.js';
import { formatNumber } from '../../src/runtime/reading/numbers.js';
import { cartesianOption } from '../../src/ui/charts/cartesianOption.js';
import type { ValueLabel } from '../../src/ui/charts/family.js';
import { CHART_FALLBACK, type ChartTheme } from '../../src/ui/charts/theme.js';
import { zhCN } from '../../src/ui/index.js';
import { valueText } from '../../src/ui/kit/display.js';
import { defaultMessages } from '../../src/ui/kit/messages.js';
import { compactFormat } from '../../src/ui/kit/numbers.js';
import { analysisConfig, ordersDefinition } from '../fixtures.js';
import { formattersFor } from './columns.js';

export const en = formattersFor(defaultMessages);
export const EN_NOTE = defaultMessages['label.chart.mixed-currencies'];
export const ZH_NOTE = zhCN['label.chart.mixed-currencies'];
export const THEME: ChartTheme = {
  ...CHART_FALLBACK,
  key: 'test',
  resolve: color => color,
};

export function moneyDefinition(): DataViewDefinition {
  return ordersDefinition({
    fields: [
      { name: 'id', label: 'Order', kind: 'string', sortable: true },
      { name: 'region', label: 'Region', kind: 'string' },
      { name: 'channel', label: 'Channel', kind: 'string' },
      { name: 'day', label: 'Day', kind: 'date' },
      { name: 'currency', label: 'Currency', kind: 'string' },
      {
        name: 'amount',
        label: 'Amount',
        kind: 'number',
        summary: [AggregationFunction.SUM],
        numeric: { type: 'money', scale: 2, currencyField: 'currency' },
      },
      {
        name: 'cost',
        label: 'Cost',
        kind: 'number',
        summary: [AggregationFunction.SUM],
        numeric: { type: 'money', scale: 2, currencyField: 'currency' },
      },
    ],
    analysis: {
      count: true,
      fields: [
        {
          field: 'region',
          groups: [AggregationGroupType.TERMS],
          functions: [],
        },
        {
          field: 'channel',
          groups: [AggregationGroupType.TERMS],
          functions: [],
        },
        {
          field: 'day',
          groups: [AggregationGroupType.DATE_HISTOGRAM],
          functions: [],
        },
        {
          field: 'currency',
          groups: [AggregationGroupType.TERMS],
          functions: [],
          distinctCount: true,
          any: true,
        },
        {
          field: 'amount',
          groups: [],
          functions: [
            AggregationFunction.SUM,
            AggregationFunction.MIN,
            AggregationFunction.MAX,
          ],
          percentile: true,
          any: true,
        },
        {
          field: 'cost',
          groups: [],
          functions: [AggregationFunction.SUM],
          any: true,
        },
      ],
    },
  });
}

export function labelFor(
  columns: readonly AnalysisColumnView[],
  locale = 'en-US',
): ValueLabel {
  const byAlias = new Map(columns.map(column => [column.alias, column]));
  return (alias, value, compact, currency) => {
    const column = alias === undefined ? undefined : byAlias.get(alias);
    const format =
      currency !== undefined && column?.currency?.writes === true
        ? inCurrency(column.numberFormat, currency)
        : column?.numberFormat;
    if (compact && typeof value === 'number') {
      return formatNumber(value, compactFormat(format), locale);
    }
    return valueText(value, en, format, locale);
  };
}

export function columnFor(columns: readonly AnalysisColumnView[]) {
  const byAlias = new Map(columns.map(column => [column.alias, column]));
  return (alias: string | undefined) =>
    alias === undefined ? undefined : (byAlias.get(alias)?.label ?? alias);
}

export const SUM_AMOUNT = {
  alias: 'total',
  type: AggregationMetricType.NUMERIC,
  function: AggregationFunction.SUM,
  expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
} as const;

export const SUM_COST = {
  alias: 'cost',
  type: AggregationMetricType.NUMERIC,
  function: AggregationFunction.SUM,
  expression: { type: AggregationExpressionType.FIELD, field: 'cost' },
} as const;

export const COUNT_ORDERS = {
  alias: 'orders',
  type: AggregationMetricType.COUNT,
} as const;

export const BOX_METRICS = [
  {
    alias: 'amount_min',
    type: AggregationMetricType.NUMERIC,
    function: AggregationFunction.MIN,
    expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
  },
  {
    alias: 'amount_p25',
    type: AggregationMetricType.PERCENTILE,
    percentile: 25,
    expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
  },
  {
    alias: 'amount_p50',
    type: AggregationMetricType.PERCENTILE,
    percentile: 50,
    expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
  },
  {
    alias: 'amount_p75',
    type: AggregationMetricType.PERCENTILE,
    percentile: 75,
    expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
  },
  {
    alias: 'amount_max',
    type: AggregationMetricType.NUMERIC,
    function: AggregationFunction.MAX,
    expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
  },
] as const;

export const OHLC_METRICS = [
  {
    alias: 'amount_open',
    type: AggregationMetricType.FIRST,
    field: 'amount',
    orderBy: 'day',
  },
  {
    alias: 'amount_high',
    type: AggregationMetricType.NUMERIC,
    function: AggregationFunction.MAX,
    expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
  },
  {
    alias: 'amount_low',
    type: AggregationMetricType.NUMERIC,
    function: AggregationFunction.MIN,
    expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
  },
  {
    alias: 'amount_close',
    type: AggregationMetricType.LAST,
    field: 'amount',
    orderBy: 'day',
  },
] as const;

export function boxRow(
  region: string,
  values: readonly [number, number, number, number, number],
  currency: string,
): RecordData {
  const row: RecordData = { region };
  BOX_METRICS.forEach((metric, index) => {
    row[metric.alias] = values[index];
    row[`${metric.alias}__currencies`] = 1;
    row[`${metric.alias}__currency`] = currency;
  });
  return row;
}

export function candleRow(
  day: string,
  values: readonly [number, number, number, number],
  currency: string,
): RecordData {
  const row: RecordData = { day };
  OHLC_METRICS.forEach((metric, index) => {
    row[metric.alias] = values[index];
    row[`${metric.alias}__currencies`] = 1;
    row[`${metric.alias}__currency`] = currency;
  });
  return row;
}

export interface FamilyCase {
  family: string;
  config: AnalysisViewConfig;
  mixedRows: RecordData[];
  singleRows: RecordData[];
  tooltips: (
    chart: ChartData,
    config: AnalysisViewConfig,
    columns: readonly AnalysisColumnView[],
  ) => string[];
  labels?: (
    chart: ChartData,
    config: AnalysisViewConfig,
    columns: readonly AnalysisColumnView[],
  ) => string[];
}

export function tooltipFormatter(option: Record<string, unknown>) {
  return (option.tooltip as { formatter: (params: unknown) => string })
    .formatter;
}

export function cartesianCase(
  type: 'bar' | 'line' | 'area' | 'combo',
): FamilyCase {
  return {
    family: `unstacked cartesian (${type})`,
    config: analysisConfig({
      groups: [
        { alias: 'region', field: 'region', type: AggregationGroupType.TERMS },
      ],
      metrics: type === 'combo' ? [SUM_AMOUNT, COUNT_ORDERS] : [SUM_AMOUNT],
      sort: [{ alias: 'total', direction: SortDirection.DESC }],
      layout: 'chart',
      chart: {
        type,
        labels: true,
        cartesian: {
          x: 'region',
          series:
            type === 'combo'
              ? [
                  { metric: 'total', type: 'bar' },
                  { metric: 'orders', type: 'line', axis: 'right' },
                ]
              : [{ metric: 'total' }],
        },
      },
    }),
    mixedRows: [
      {
        region: 'US',
        total: 1,
        total__currencies: 1,
        total__currency: 'USD',
        orders: 5,
      },
      {
        region: 'JP',
        total: 200,
        total__currencies: 1,
        total__currency: 'JPY',
        orders: 8,
      },
    ],
    singleRows: [
      {
        region: 'US',
        total: 1,
        total__currencies: 1,
        total__currency: 'USD',
        orders: 5,
      },
      {
        region: 'CA',
        total: 200,
        total__currencies: 1,
        total__currency: 'USD',
        orders: 8,
      },
    ],
    tooltips(chart, config, columns) {
      const option = cartesianOption(
        chart as CartesianData,
        {
          spec: config.chart,
          label: labelFor(columns),
          column: columnFor(columns),
          locale: 'en-US',
          animate: false,
          pickable: false,
        },
        THEME,
      );
      const format = tooltipFormatter(option);
      return [format([{ dataIndex: 0 }]), format([{ dataIndex: 1 }])];
    },
    labels(chart, config, columns) {
      const option = cartesianOption(
        chart as CartesianData,
        {
          spec: config.chart,
          label: labelFor(columns),
          column: columnFor(columns),
          locale: 'en-US',
          animate: false,
          pickable: false,
        },
        THEME,
      );
      const series = (
        option.series as {
          label: {
            formatter: (p: { value: number; dataIndex: number }) => string;
          };
        }[]
      )[0];
      return [
        series.label.formatter({ value: 1, dataIndex: 0 }),
        series.label.formatter({ value: 200, dataIndex: 1 }),
      ];
    },
  };
}
