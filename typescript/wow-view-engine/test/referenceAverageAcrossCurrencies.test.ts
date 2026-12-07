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
 * An average reference line over money whose currency each record holds,
 * read across rows each in one currency but not the same one (#8008). A
 * mean adds its points, and a yen day beside a dollar day does not add: the
 * average is withheld as `not-additive`, and the chart says why. The median
 * is one of the amounts, compared the way the marks beside it are: it
 * stays.
 */

import {
  AggregationDateUnit,
  AggregationExpressionOperator,
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  DerivedExpressionType,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it } from 'vitest';
import {
  projectAnalysis,
  type AnalysisGroup,
  type AnalysisMetric,
  type AnalysisViewConfig,
  type CartesianData,
  type DataViewDefinition,
  type RecordData,
  type ReferenceStatistic,
} from '../src/index.js';
import { gapNotes } from '../src/ui/charts/markWords.js';
import { defaultMessages, formatMessage } from '../src/ui/kit/messages.js';
import { zhCN } from '../src/ui/messages/zh-CN.js';
import { analysisConfig, ordersDefinition } from './fixtures.js';

const D1 = '2026-09-01T00:00:00.000Z';
const D2 = '2026-09-02T00:00:00.000Z';
const D3 = '2026-09-03T00:00:00.000Z';
const D4 = '2026-09-04T00:00:00.000Z';
const CONTEXT = { timeZone: 'UTC', now: new Date('2026-09-10T00:00:00Z') };

const DAY: AnalysisGroup = {
  type: AggregationGroupType.DATE_HISTOGRAM,
  field: 'createdAt',
  alias: 'day',
  unit: AggregationDateUnit.DAY,
  timeZone: 'UTC',
};

const sum = (alias: string, field: string): AnalysisMetric => ({
  type: AggregationMetricType.NUMERIC,
  alias,
  function: AggregationFunction.SUM,
  expression: { type: AggregationExpressionType.FIELD, field },
});
const TOTAL = sum('total', 'amount');
const REFUND = sum('refund', 'refund');
const ORDERS: AnalysisMetric = {
  type: AggregationMetricType.COUNT,
  alias: 'orders',
};
/** What is left once the refunds are taken off: money, read off sums. */
const NET: AnalysisMetric = {
  type: AggregationMetricType.DERIVED,
  alias: 'net',
  expression: {
    type: DerivedExpressionType.BINARY,
    operator: AggregationExpressionOperator.SUBTRACT,
    left: { type: DerivedExpressionType.METRIC_REF, metric: 'total' },
    right: { type: DerivedExpressionType.METRIC_REF, metric: 'refund' },
  },
};

/** Orders whose amount and refund are money in each record's currency. */
function definition(): DataViewDefinition {
  const money = { type: 'money', scale: 2, currencyField: 'currency' } as const;
  return ordersDefinition({
    fields: [
      { name: 'id', label: 'Order', kind: 'string', sortable: true },
      { name: 'currency', label: 'Currency', kind: 'string' },
      {
        name: 'amount',
        label: 'Amount',
        kind: 'number',
        summary: [AggregationFunction.SUM],
        numeric: money,
      },
      {
        name: 'refund',
        label: 'Refund',
        kind: 'number',
        summary: [AggregationFunction.SUM],
        numeric: money,
      },
      { name: 'createdAt', label: 'Created', kind: 'datetime' },
    ],
    analysis: {
      count: true,
      fields: [
        {
          field: 'currency',
          groups: [AggregationGroupType.TERMS],
          functions: [],
          any: true,
          distinctCount: true,
        },
        { field: 'amount', groups: [], functions: [AggregationFunction.SUM] },
        { field: 'refund', groups: [], functions: [AggregationFunction.SUM] },
        {
          field: 'createdAt',
          groups: [AggregationGroupType.DATE_HISTOGRAM],
          functions: [],
          dateUnits: [AggregationDateUnit.DAY],
        },
      ],
    },
  });
}

const chart = (
  statistic: ReferenceStatistic,
  metric = 'total',
): AnalysisViewConfig =>
  analysisConfig({
    groups: [DAY],
    metrics: [TOTAL, REFUND, NET, ORDERS],
    layout: 'chart',
    chart: {
      type: 'bar',
      cartesian: {
        x: 'day',
        series: [{ metric }],
        referenceLines: [{ axis: 'left', statistic, metric }],
      },
    },
  });

/** A day of one currency's orders, its companions saying which. */
const day = (
  at: string,
  currency: string | undefined,
  total: number,
): RecordData => ({
  day: at,
  total,
  refund: 0,
  net: total,
  orders: 1,
  ...(currency === undefined
    ? { total__currencies: 0, refund__currencies: 0 }
    : {
        total__currencies: 1,
        total__currency: currency,
        refund__currencies: 1,
        refund__currency: currency,
      }),
});

const placed = (config: AnalysisViewConfig, rows: RecordData[]) => {
  const data = projectAnalysis(definition(), config, rows, {
    context: CONTEXT,
  }).chart as CartesianData;
  return {
    data,
    values: data.references?.map(line => line.value),
    gaps: data.gaps,
  };
};

const ACROSS = [day(D1, 'USD', 1), day(D2, 'JPY', 200)];

describe('an average reference line over money in each record’s currency', () => {
  it.each([
    {
      name: 'a sum, a dollar day beside a yen day',
      metric: 'total',
      rows: ACROSS,
    },
    { name: 'a derived amount read off sums', metric: 'net', rows: ACROSS },
    {
      // A day nobody could read the currency of says nothing either way:
      // it does not hide the yen day beside the dollar day.
      name: 'a sum, beside a day whose records hold no currency',
      metric: 'total',
      rows: [...ACROSS, day(D3, undefined, 5)],
    },
    {
      // The amounts read in dollars on the one day they read at all; the
      // refunds read dollars, then yen. Each operand of a derived amount is
      // read, the right one included.
      name: 'a derived amount whose right operand alone crosses',
      metric: 'net',
      rows: [
        day(D1, 'USD', 1),
        {
          ...day(D2, 'JPY', 200),
          total__currencies: 0,
          total__currency: undefined,
        },
      ],
    },
  ])('is withheld across currencies: $name', ({ metric, rows }) => {
    const { values, gaps } = placed(chart('average', metric), rows);
    expect(values).toBeUndefined();
    expect(gaps).toEqual([{ kind: 'average', metric, gap: 'not-additive' }]);
  });

  it('gives the chart’s own reason first: over shares it is shares', () => {
    const config = chart('average');
    const cartesian = config.chart.cartesian!;
    const { gaps } = placed(
      {
        ...config,
        chart: {
          ...config.chart,
          cartesian: {
            ...cartesian,
            series: [{ metric: 'total', stack: 'all' }],
            percentStack: true,
          },
        },
      },
      ACROSS,
    );
    expect(gaps).toEqual([{ kind: 'average', metric: 'total', gap: 'shares' }]);
  });

  it.each([
    {
      name: 'an average over days all in one currency',
      config: chart('average'),
      rows: [day(D1, 'USD', 1), day(D2, 'USD', 3)],
      value: 2,
    },
    {
      name: 'an average that ignores a day whose records hold no currency',
      config: chart('average'),
      rows: [day(D1, 'USD', 1), day(D2, 'USD', 3), day(D3, undefined, 5)],
      value: 3,
    },
    {
      // The projection takes a day mixed within itself away (`settleRow`):
      // its blank is no amount, and the days left are in one currency.
      name: 'an average beside a day whose records mix currencies',
      config: chart('average'),
      rows: [
        day(D1, 'USD', 4),
        { ...day(D2, 'USD', 99), total__currencies: 2 },
        day(D3, 'USD', 6),
      ],
      value: 5,
    },
    {
      name: 'a median across currencies: odd count picks one amount',
      config: chart('median'),
      rows: [...ACROSS, day(D3, 'USD', 5)],
      value: 5,
    },
    {
      name: 'an even-count median whose two middle points share one currency',
      config: chart('median'),
      rows: [
        day(D1, 'JPY', 1),
        day(D2, 'USD', 5),
        day(D3, 'USD', 15),
        day(D4, 'JPY', 200),
      ],
      value: 10,
    },
    {
      name: 'an average of a count across currencies: a count has none',
      config: chart('average', 'orders'),
      rows: ACROSS,
      value: 1,
    },
    {
      name: 'an even-count median of a count across currencies: a count has none',
      config: chart('median', 'orders'),
      rows: ACROSS,
      value: 1,
    },
  ])('is drawn as before: $name', ({ config, rows, value }) => {
    const { values, gaps } = placed(config, rows);
    expect(values).toEqual([value]);
    expect(gaps).toBeUndefined();
  });

  it.each([
    {
      name: 'two points in different currencies',
      metric: 'total',
      rows: ACROSS,
    },
    {
      name: 'four points whose two middle ones are in different currencies',
      metric: 'total',
      rows: [
        day(D1, 'USD', 1),
        day(D2, 'USD', 5),
        day(D3, 'JPY', 200),
        day(D4, 'JPY', 300),
      ],
    },
    {
      name: 'two measured points in different currencies separated by a filled gap day',
      metric: 'total',
      rows: [day(D1, 'USD', 1), day(D3, 'JPY', 200)],
    },
  ])(
    'withholds an even-count median when its middle pair crosses currencies: $name (#8008)',
    ({ metric, rows }) => {
      const { values, gaps } = placed(chart('median', metric), rows);
      expect(values).toBeUndefined();
      expect(gaps).toEqual([{ kind: 'median', metric, gap: 'not-additive' }]);
    },
  );

  it.each([
    {
      language: 'en',
      kind: 'average' as const,
      messages: defaultMessages,
      label: 'Amount',
      note: 'Average Amount is not drawn: this line adds up its points, and these are amounts in different currencies.',
    },
    {
      language: 'en',
      kind: 'median' as const,
      messages: defaultMessages,
      label: 'Amount',
      note: 'Median Amount is not drawn: this line adds up its points, and these are amounts in different currencies.',
    },
    {
      language: 'zh',
      kind: 'average' as const,
      messages: zhCN,
      label: '金额',
      note: '平均 金额没有画：这条线要把各点加起来，这些却是不同币种的金额。',
    },
    {
      language: 'zh',
      kind: 'median' as const,
      messages: zhCN,
      label: '金额',
      note: '中位数 金额没有画：这条线要把各点加起来，这些却是不同币种的金额。',
    },
  ])(
    'says why above the chart ($language $kind)',
    ({ kind, messages, label, note }) => {
      const { data } = placed(chart(kind), ACROSS);
      expect(
        gapNotes(
          {
            label: (key: string, params?: Record<string, unknown>) =>
              formatMessage(messages, key as never, params as never),
          } as never,
          data,
          alias => (alias === 'total' ? label : undefined),
        ),
      ).toEqual([note]);
    },
  );
});
