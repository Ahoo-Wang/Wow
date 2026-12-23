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
 * The nulls the projection writes itself, over a histogram the source
 * filled (`dense`), through `projectAnalysis` (#7900): a sum of several
 * currencies (`settleRow`) and a metric out of the question's dates
 * (`withoutOutOfReach`). Nobody measured either, so no chart reads it as the
 * known 0 of a bucket the source answered empty — which, in the same rows,
 * still is one. A sum out of the question's dates read no records, as an
 * empty bucket's did: only the projection's mark tells the two apart, and a
 * copy of its row turns it into a filled 0 here. The family table over such
 * a histogram is test/chartUnmeasuredDense.test.ts.
 *
 * And a group the rows lack after the projection's cut and its one move —
 * the group with no date put last (`undatedLast`): no known 0 where the
 * limit may have left it out, and no whole added up over it (#7970).
 */

import {
  AggregationDateUnit,
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  ComparisonOperator,
  FilterOperator,
  HavingExpressionType,
  SortDirection,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it } from 'vitest';
import {
  projectAnalysis,
  type AnalysisGroup,
  type AnalysisMetric,
  type AnalysisViewConfig,
  type CartesianData,
  type ChartData,
  type DataViewDefinition,
  type FilterNode,
  type MetricCardData,
  type RecordData,
} from '../src/index.js';
import { analysisConfig, ordersDefinition } from './fixtures.js';
import { overNoRecords } from './fixtures/analysis.js';

const D1 = '2026-09-01T00:00:00.000Z';
const D2 = '2026-09-02T00:00:00.000Z';
const D3 = '2026-09-03T00:00:00.000Z';
const NOW = new Date('2026-09-10T00:00:00.000Z');

const DENSE_DAY: AnalysisGroup = {
  type: AggregationGroupType.DATE_HISTOGRAM,
  field: 'createdAt',
  alias: 'day',
  unit: AggregationDateUnit.DAY,
  timeZone: 'UTC',
  dense: true,
};

/** Orders whose amount is money in the currency each order holds, by day. */
function definition(): DataViewDefinition {
  return ordersDefinition({
    fields: [
      { name: 'id', label: 'Order', kind: 'string', sortable: true },
      { name: 'currency', label: 'Currency', kind: 'string' },
      {
        name: 'amount',
        label: 'Amount',
        kind: 'number',
        summary: [AggregationFunction.SUM],
        numeric: { type: 'money', scale: 2, currencyField: 'currency' },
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

const TOTAL: AnalysisMetric = {
  type: AggregationMetricType.NUMERIC,
  alias: 'total',
  function: AggregationFunction.SUM,
  expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
};

const between = (from: string, to: string): FilterNode => ({
  field: 'createdAt',
  operator: FilterOperator.BETWEEN,
  value: { type: 'absolute', from, to },
});

/** Orders counted over August, asked of three days in September: out. */
const AUGUST: AnalysisMetric = {
  type: AggregationMetricType.COUNT,
  alias: 'august',
  filter: { op: 'and', children: [between('2026-08-01', '2026-08-31')] },
};

/** The sales of those orders: the source answers null, over no records. */
const AUGUST_SALES: AnalysisMetric = {
  ...TOTAL,
  alias: 'august',
  filter: AUGUST.filter,
};

const ORDERS: AnalysisMetric = {
  type: AggregationMetricType.COUNT,
  alias: 'orders',
};

const project = (
  metrics: AnalysisMetric[],
  chart: AnalysisViewConfig['chart'],
  rows: RecordData[],
): ChartData | undefined =>
  projectAnalysis(
    definition(),
    analysisConfig({
      filter: { op: 'and', children: [between('2026-09-01', '2026-09-03')] },
      groups: [DENSE_DAY],
      metrics: metrics as [AnalysisMetric, ...AnalysisMetric[]],
      sort: [],
      layout: 'chart',
      chart,
    }),
    rows,
    { context: { timeZone: 'UTC', now: NOW } },
  ).chart;

const line = (...series: string[]): AnalysisViewConfig['chart'] => ({
  type: 'line',
  cartesian: { x: 'day', series: series.map(metric => ({ metric })) },
});

const card = (
  metric: string,
  headline?: 'whole',
): AnalysisViewConfig['chart'] => ({
  type: 'metric',
  metric: {
    metric,
    trend: { x: 'day', ...(headline ? { headline } : {}) },
  },
});

describe('a sum of several currencies, in a bucket the source filled', () => {
  // As Wow answers: the second day's orders are in two currencies, and the
  // third day had none, so the source filled it (counts 0, values null).
  const rows: RecordData[] = [
    {
      day: D1,
      total: 4,
      total__currencies: 1,
      total__currency: 'USD',
      total__records: 1,
    },
    {
      day: D2,
      total: 1234.5,
      total__currencies: 2,
      total__currency: 'JPY',
      total__records: 2,
    },
    overNoRecords(
      { day: D3, total__currencies: 0, total__currency: null },
      'total',
    ),
  ];

  it('is a gap on a line, beside the known 0 of the empty day', () => {
    expect(
      (project([TOTAL], line('total'), rows) as CartesianData).points,
    ).toEqual([
      { x: D1, values: { total: 4 } },
      { x: D2, values: { total: null } },
      { x: D3, values: { total: 0 }, filled: ['total'] },
    ]);
  });

  it('leaves the card’s whole and its trend point with no number', () => {
    const whole = project([TOTAL], card('total', 'whole'), rows);
    expect((whole as MetricCardData).value).toBeNull();
    expect((whole as MetricCardData).trend).toEqual([
      { x: D1, value: 4 },
      { x: D2, value: null },
      { x: D3, value: 0, filled: true },
    ]);
  });

  // The empty day's known 0 is no slice either since #9933: not above zero,
  // counted apart from the day with no number.
  it('is no slice, counted, apart from the empty day’s 0', () => {
    expect(
      project(
        [TOTAL],
        { type: 'pie', pie: { category: 'day', value: 'total' } },
        rows,
      ),
    ).toEqual({
      type: 'pie',
      slices: [{ category: D1, value: 4 }],
      omitted: 1,
      notAboveZero: 1,
    });
  });
});

describe.each<[string, AnalysisMetric, RecordData]>([
  ['count', AUGUST, { august: 0 }],
  ['sum', AUGUST_SALES, overNoRecords({}, 'august')],
])(
  'a %s out of the question’s dates, in a bucket the source filled',
  (_what, metric, answered) => {
    // The second day had no orders, so the source filled it: counts 0.
    const rows: RecordData[] = [
      { day: D1, orders: 3, ...answered },
      { day: D2, orders: 0, ...answered },
      { day: D3, orders: 2, ...answered },
    ];

    it('is a gap on every day of a line, the count beside it measured', () => {
      expect(
        (
          project(
            [ORDERS, metric],
            line('orders', 'august'),
            rows,
          ) as CartesianData
        ).points,
      ).toEqual([
        { x: D1, values: { orders: 3, august: null } },
        { x: D2, values: { orders: 0, august: null } },
        { x: D3, values: { orders: 2, august: null } },
      ]);
    });

    it('leaves the card’s last period with no number and no change', () => {
      const data = project(
        [ORDERS, metric],
        card('august'),
        rows,
      ) as MetricCardData;
      expect(data.value).toBeNull();
      expect(data.period?.change ?? null).toBeNull();
      expect(data.trend?.map(point => point.value)).toEqual([null, null, null]);
      expect(data.trend?.some(point => point.filled)).toBe(false);
    });
  },
);

describe('a bucket the projection nulls twice', () => {
  it('keeps both nulls apart from a known 0', () => {
    // Out of reach first, then mixed currencies on the same row: the second
    // copy carries the first one's mark.
    expect(
      (
        project([TOTAL, AUGUST_SALES], line('total', 'august'), [
          overNoRecords(
            {
              day: D1,
              total: 4,
              total__currencies: 1,
              total__currency: 'USD',
              total__records: 1,
            },
            'august',
          ),
          overNoRecords(
            {
              day: D2,
              total: 9,
              total__currencies: 2,
              total__currency: 'JPY',
              total__records: 2,
            },
            'august',
          ),
        ]) as CartesianData
      ).points,
    ).toEqual([
      { x: D1, values: { total: 4, august: null } },
      { x: D2, values: { total: null, august: null } },
    ]);
  });
});

describe('a group the rows lack, past the projection’s cut', () => {
  const DAY: AnalysisGroup = { ...DENSE_DAY, dense: undefined };
  const cut = (
    config: Partial<AnalysisViewConfig>,
    rows: RecordData[],
    totals?: RecordData[],
  ): ChartData | undefined =>
    projectAnalysis(
      definition(),
      analysisConfig({
        groups: [DAY],
        metrics: [ORDERS],
        sort: [{ alias: 'day', direction: SortDirection.ASC }],
        layout: 'chart',
        ...config,
      }),
      rows,
      {
        context: { timeZone: 'UTC', now: NOW },
        ...(totals ? { totals } : {}),
      },
    ).chart;

  it('is no known 0 at the source’s last dated row once the undated group moves last', () => {
    // Sorted by day ascending, the source answers the group with no date
    // first; the fifth row is the probe: the groups go on past the fourth.
    // The projection draws the undated group last, so the last row is not
    // where the source stopped — the second day is, and its USD orders are
    // the very group the probe row holds.
    const data = cut(
      {
        groups: [
          DAY,
          { type: AggregationGroupType.TERMS, field: 'currency', alias: 'cur' },
        ],
        limit: 4,
        chart: {
          type: 'line',
          cartesian: {
            x: 'day',
            splitBy: 'cur',
            series: [{ metric: 'orders' }],
          },
        },
      },
      [
        { day: null, cur: 'USD', orders: 1 },
        { day: D1, cur: 'JPY', orders: 2 },
        { day: D1, cur: 'USD', orders: 3 },
        { day: D2, cur: 'JPY', orders: 4 },
        { day: D2, cur: 'USD', orders: 5 },
      ],
    ) as CartesianData;
    const second = data.points.find(point => point.x === D2);
    expect(second?.values).toEqual({ JPY: 4, USD: null });
    expect(second?.filled ?? []).toEqual([]);
  });

  const card: AnalysisViewConfig['chart'] = {
    type: 'metric',
    metric: { metric: 'orders', trend: { x: 'day', headline: 'whole' } },
  };
  const DAYS = [
    { day: D1, orders: 1 },
    { day: D2, orders: 2 },
    { day: D3, orders: 3 },
  ];
  const read = (config: Partial<AnalysisViewConfig>, totals?: RecordData[]) =>
    cut({ chart: card, ...config }, DAYS, totals) as MetricCardData;
  const whole = (config: Partial<AnalysisViewConfig>, totals?: RecordData[]) =>
    read(config, totals).value;

  it('adds up no whole over buckets the limit cut or 「只保留」 dropped', () => {
    // The whole's own query did not answer: the two days on hand are not
    // the range, and the days past them are not known to be 0.
    expect(whole({ limit: 2 })).toBeNull();
    expect(
      whole({
        having: {
          type: HavingExpressionType.CONDITION,
          metric: 'orders',
          operator: ComparisonOperator.GT,
          value: 0,
        },
      }),
    ).toBeNull();
    // And says why it has none: not for want of records.
    expect(read({ limit: 2 }).wholeUnknown).toBe(true);
  });

  it('adds up the buckets when they are every group, and reads the whole when it answered', () => {
    expect(whole({ limit: 3 })).toBe(6);
    expect(whole({ limit: 2 }, [{ orders: 40 }])).toBe(40);
    expect(
      [read({ limit: 3 }), read({ limit: 2 }, [{ orders: 40 }])].map(
        data => data.wholeUnknown,
      ),
    ).toEqual([undefined, undefined]);
  });
});
