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
 * A line drawn from a metric the projection read as null (#7967): out of
 * the question's dates (`withoutOutOfReach`), or a sum of several
 * currencies (`settleRow`). A source that lists the windows computes the
 * line itself, from the numbers it gave — the null one too — and hands it
 * back as a hidden metric (`<metric>__cumulative` …), which the projection
 * never nulls. Such a line is refused as the kernel's own line over the same
 * rows is: the series has a point no one can put a number on (`holes`).
 * Through `projectAnalysis`, per kind of line and per cause, with the
 * source computing the line and without.
 */

import {
  AggregationDateUnit,
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  FilterOperator,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it } from 'vitest';
import {
  projectAnalysis,
  type AnalysisGroup,
  type AnalysisMetric,
  type CartesianData,
  type DataViewDefinition,
  type DerivedSeries,
  type FilterNode,
  type RecordData,
} from '../src/index.js';
import { analysisConfig, ordersDefinition } from './fixtures.js';

const D1 = '2026-09-01T00:00:00.000Z';
const D2 = '2026-09-02T00:00:00.000Z';
const D3 = '2026-09-03T00:00:00.000Z';
const NOW = new Date('2026-09-10T00:00:00.000Z');

const DAY: AnalysisGroup = {
  type: AggregationGroupType.DATE_HISTOGRAM,
  field: 'createdAt',
  alias: 'day',
  unit: AggregationDateUnit.DAY,
  timeZone: 'UTC',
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

const between = (from: string, to: string): FilterNode => ({
  field: 'createdAt',
  operator: FilterOperator.BETWEEN,
  value: { type: 'absolute', from, to },
});

const TOTAL: AnalysisMetric = {
  type: AggregationMetricType.NUMERIC,
  alias: 'total',
  function: AggregationFunction.SUM,
  expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
};

/** Orders counted over August, asked of three days in September: out. */
const AUGUST: AnalysisMetric = {
  type: AggregationMetricType.COUNT,
  alias: 'august',
  filter: { op: 'and', children: [between('2026-08-01', '2026-08-31')] },
};

const KINDS: [DerivedSeries, string][] = [
  [{ kind: 'cumulative', metric: '' }, 'cumulative'],
  [{ kind: 'cumulative-share', metric: '' }, 'share'],
  [{ kind: 'moving-average', metric: '', window: 2 }, 'moving2'],
  [{ kind: 'previous', metric: '' }, 'previous'],
  [{ kind: 'previous-year', metric: '' }, 'previousYear'],
];

const lines = (
  metric: AnalysisMetric,
  line: DerivedSeries,
  rows: RecordData[],
): CartesianData =>
  projectAnalysis(
    definition(),
    analysisConfig({
      filter: { op: 'and', children: [between('2026-09-01', '2026-09-03')] },
      groups: [DAY],
      metrics: [metric],
      sort: [],
      layout: 'chart',
      chart: {
        type: 'line',
        cartesian: {
          x: 'day',
          series: [{ metric: metric.alias }],
          derived: [{ ...line, metric: metric.alias }],
        },
      },
    }),
    rows,
    { context: { timeZone: 'UTC', now: NOW } },
  ).chart as CartesianData;

/** The rows with the line the source computed beside the metric, 1, 2, 3. */
const computed = (rows: RecordData[], metric: string, suffix: string) =>
  rows.map((row, index) => ({ ...row, [`${metric}__${suffix}`]: index + 1 }));

const without = (data: CartesianData) => ({
  drawn: data.derived?.length ?? 0,
  gaps: data.gaps?.map(gap => gap.gap),
});

describe('a line the source computed from a sum of several currencies', () => {
  // The second day's orders are in two currencies: no amount.
  const rows: RecordData[] = [
    { day: D1, total: 4, total__currencies: 1, total__currency: 'USD' },
    { day: D2, total: 1234.5, total__currencies: 2, total__currency: 'JPY' },
    { day: D3, total: 6, total__currencies: 1, total__currency: 'USD' },
  ];

  it.each(KINDS)('is not drawn: %j', (line, suffix) => {
    expect(
      without(lines(TOTAL, line, computed(rows, 'total', suffix))),
    ).toEqual({ drawn: 0, gaps: ['holes'] });
  });

  it.each(KINDS)(
    'is drawn where every day is in one currency: %j',
    (line, suffix) => {
      const single = rows.map(row => ({
        ...row,
        total__currencies: 1,
        total__currency: 'USD',
      }));
      expect(
        without(lines(TOTAL, line, computed(single, 'total', suffix))),
      ).toEqual({ drawn: 1, gaps: undefined });
    },
  );
});

describe('a line the source computed from a metric out of the question’s dates', () => {
  const rows: RecordData[] = [
    { day: D1, august: 0 },
    { day: D2, august: 0 },
    { day: D3, august: 0 },
  ];

  it.each(KINDS)('is not drawn: %j', (line, suffix) => {
    expect(
      without(lines(AUGUST, line, computed(rows, 'august', suffix))),
    ).toEqual({ drawn: 0, gaps: ['holes'] });
  });
});

describe('the same lines from a source that computes none', () => {
  // The kernel's own line over the same rows: the null is a hole; an
  // earlier period is the source's alone.
  it.each(KINDS)('is not drawn either: %j', line => {
    const rows: RecordData[] = [
      { day: D1, total: 4, total__currencies: 1, total__currency: 'USD' },
      { day: D2, total: 9, total__currencies: 2, total__currency: 'JPY' },
      { day: D3, total: 6, total__currencies: 1, total__currency: 'USD' },
    ];
    expect(without(lines(TOTAL, line, rows))).toEqual({
      drawn: 0,
      gaps: [line.kind.startsWith('previous') ? 'unsupported' : 'holes'],
    });
  });
});
