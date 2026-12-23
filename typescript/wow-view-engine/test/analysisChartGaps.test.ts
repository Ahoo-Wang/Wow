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

import { describe, expect, it } from 'vitest';
import {
  type AnalysisGroup,
  type AnalysisMetric,
  type AnalysisViewConfig,
  type CartesianData,
  type ChartData,
  type ChartSpec,
  type HeatmapData,
  type MetricCardData,
  type RecordData,
} from '../src/index.js';
import { shapeChart } from '../src/analysis/chart.js';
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
import { overNoRecords } from './fixtures/analysis.js';

/**
 * What the chart projection puts where the rows have nothing: a group of no
 * records is 0 for a metric that adds and nothing for one that does not,
 * and a time axis runs through every bucket between its first and its last
 * (chart audit 2026-09-23, P0-3 and P0-4).
 */

const GROUPS: Record<string, AnalysisGroup> = {
  wh: { type: AggregationGroupType.TERMS, field: 'warehouse', alias: 'wh' },
};

const METRICS: Record<string, AnalysisMetric> = {
  orders: { type: AggregationMetricType.COUNT, alias: 'orders' },
  total: {
    type: AggregationMetricType.NUMERIC,
    alias: 'total',
    function: AggregationFunction.SUM,
    expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
  },
  average: {
    type: AggregationMetricType.NUMERIC,
    alias: 'average',
    function: AggregationFunction.AVG,
    expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
  },
};

function config(
  chart: ChartSpec,
  groups: AnalysisGroup[],
  metrics: AnalysisMetric[] = [METRICS.orders],
): AnalysisViewConfig {
  return {
    filter: { op: 'and', children: [] },
    filterMode: 'simple',
    refresh: { interval: null },
    kind: 'analysis',
    groups,
    metrics: metrics as [AnalysisMetric, ...AnalysisMetric[]],
    sort: [],
    limit: 100,
    layout: 'chart',
    table: { columns: [] },
    chart,
  };
}

describe('shapeChart', () => {
  /**
   * A warehouse with no cancelled orders drew as "no data": a stacked area
   * of lone dots floating at the stack's height, where the answer was 0
   * (chart audit P0-3).
   */
  describe('a split fills the combinations it lacks', () => {
    const split = (
      metric: AnalysisMetric,
      overrides: Partial<AnalysisViewConfig> = {},
    ): AnalysisViewConfig => ({
      ...config(
        {
          type: 'area',
          cartesian: {
            x: 'wh',
            splitBy: 'status',
            series: [{ metric: metric.alias }],
          },
        },
        [
          GROUPS.wh,
          {
            type: AggregationGroupType.TERMS,
            field: 'status',
            alias: 'status',
          },
        ],
        [metric],
      ),
      ...overrides,
    });
    const statusRows: RecordData[] = [
      { wh: 'SH', status: 'open', orders: 3, total: 30, average: 30 },
      { wh: 'SH', status: 'cancelled', orders: 1, total: 10, average: 10 },
      { wh: 'BJ', status: 'open', orders: 2, total: 20, average: 20 },
    ];
    const bj = (data: ChartData | undefined) =>
      (data as CartesianData).points.find(point => point.x === 'BJ')!.values;

    it('with 0 for a metric that adds', () => {
      expect(bj(shapeChart(split(METRICS.orders), statusRows))).toEqual({
        open: 2,
        cancelled: 0,
      });
      expect(bj(shapeChart(split(METRICS.total), statusRows))).toEqual({
        open: 20,
        cancelled: 0,
      });
    });

    it('with nothing when the chart asks for gaps', () => {
      const asked = split(METRICS.orders);
      const gapped = {
        ...asked,
        chart: {
          ...asked.chart,
          cartesian: { ...asked.chart.cartesian!, missing: 'gap' as const },
        },
      };
      expect(bj(shapeChart(gapped, statusRows))).toEqual({
        open: 2,
        cancelled: null,
      });
    });

    // A split value is any text, one an object already answers to included.
    it('by the combinations the rows hold, whatever the split value is called', () => {
      const data = shapeChart(split(METRICS.orders), [
        { wh: 'SH', status: 'toString', orders: 3 },
        { wh: 'BJ', status: 'open', orders: 2 },
      ]) as CartesianData;
      expect(data.points.map(point => point.values)).toEqual([
        { toString: 3, open: 0 },
        { toString: 0, open: 2 },
      ]);
    });

    it('with nothing for a metric that does not: an average of no rows is no number', () => {
      expect(bj(shapeChart(split(METRICS.average), statusRows))).toEqual({
        open: 20,
        cancelled: null,
      });
    });

    it('with nothing where 「只保留」 may have dropped it', () => {
      const kept = split(METRICS.orders, {
        having: {
          type: HavingExpressionType.CONDITION,
          metric: 'orders',
          operator: ComparisonOperator.GT,
          value: 1,
        },
      });
      expect(bj(shapeChart(kept, statusRows)).cancelled).toBeNull();
    });

    it('with nothing where the limit may have cut it, unless the sort puts the cut elsewhere', () => {
      // Three rows at a limit of three: more groups may exist.
      const byCount = split(METRICS.orders, {
        limit: 3,
        sort: [{ alias: 'orders', direction: SortDirection.DESC }],
      });
      expect(bj(shapeChart(byCount, statusRows)).cancelled).toBeNull();

      // Sorted by warehouse first, the limit cuts inside the last warehouse
      // the rows reach at most; every one before it is whole.
      const byWarehouse = split(METRICS.orders, {
        limit: 2,
        sort: [{ alias: 'wh', direction: SortDirection.ASC }],
      });
      const cut = shapeChart(byWarehouse, [
        { wh: 'BJ', status: 'open', orders: 2 },
        { wh: 'SH', status: 'cancelled', orders: 1 },
      ]) as CartesianData;
      expect(cut.points.map(point => point.values)).toEqual([
        { open: 2, cancelled: 0 },
        { open: null, cancelled: 1 },
      ]);
    });
  });

  /**
   * 「每日重试成功」 ran 8/20 straight into 8/23: a category axis of the days
   * that had rows, so the bars read as consecutive days and the line
   * smoothed three days of zero into a slope (chart audit P0-4).
   */
  describe('a date axis runs without holes', () => {
    const day = (n: number) => Date.UTC(2026, 8, n);
    const daily = (
      overrides: Partial<
        Extract<
          AnalysisGroup,
          { type: typeof AggregationGroupType.DATE_HISTOGRAM }
        >
      > = {},
    ): AnalysisGroup => ({
      type: AggregationGroupType.DATE_HISTOGRAM,
      field: 'createdAt',
      alias: 'day',
      unit: AggregationDateUnit.DAY,
      timeZone: 'UTC',
      ...overrides,
    });
    const line = (
      group: AnalysisGroup = daily(),
      metric: AnalysisMetric = METRICS.orders,
      overrides: Partial<AnalysisViewConfig> = {},
    ): AnalysisViewConfig => ({
      ...config(
        {
          type: 'line',
          cartesian: { x: 'day', series: [{ metric: metric.alias }] },
        },
        [group],
        [metric],
      ),
      ...overrides,
    });
    const xs = (data: ChartData | undefined) =>
      (data as CartesianData).points.map(point => point.x);
    const values = (data: ChartData | undefined, key = 'orders') =>
      (data as CartesianData).points.map(point => point.values[key]);
    const sparse: RecordData[] = [
      { day: day(5), orders: 5, average: 50 },
      { day: day(1), orders: 1, average: 10 },
      { day: day(2), orders: 2, average: 20 },
    ];

    it('fills every missing bucket between the first and the last with 0', () => {
      const data = shapeChart(line(), sparse);
      expect(xs(data)).toEqual([day(1), day(2), day(3), day(4), day(5)]);
      expect(values(data)).toEqual([1, 2, 0, 0, 5]);
    });

    it('leaves a gap for a metric that does not add', () => {
      const data = shapeChart(line(daily(), METRICS.average), sparse);
      expect(values(data, 'average')).toEqual([10, 20, null, null, 50]);
    });

    // 「缺值：留空（断开）」 (audit P1-10): the holes still stand where their
    // days are, and none of them is drawn as a number — the rows the same.
    it('leaves every hole empty when the chart asks for gaps', () => {
      const asked = line();
      const gapped: AnalysisViewConfig = {
        ...asked,
        chart: {
          ...asked.chart,
          cartesian: { ...asked.chart.cartesian!, missing: 'gap' },
        },
      };
      const data = shapeChart(gapped, sparse);
      expect(xs(data)).toEqual([day(1), day(2), day(3), day(4), day(5)]);
      expect(values(data)).toEqual([1, 2, null, null, 5]);
      // Said as the default, the rule stands.
      const zero: AnalysisViewConfig = {
        ...asked,
        chart: {
          ...asked.chart,
          cartesian: { ...asked.chart.cartesian!, missing: 'zero' },
        },
      };
      expect(values(shapeChart(zero, sparse))).toEqual([1, 2, 0, 0, 5]);
    });

    it('fills every series of a split at a missing bucket', () => {
      const data = shapeChart(
        config(
          {
            type: 'bar',
            cartesian: {
              x: 'day',
              splitBy: 'wh',
              series: [{ metric: 'orders' }],
            },
          },
          [daily(), GROUPS.wh],
        ),
        [
          { day: day(1), wh: 'SH', orders: 1 },
          { day: day(3), wh: 'BJ', orders: 3 },
        ],
      ) as CartesianData;
      // Each filled value is named as filled: a known 0, not one the source
      // counted (D23, Q14) — the combination and the whole missing day.
      expect(data.points).toEqual([
        { x: day(1), values: { SH: 1, BJ: 0 }, filled: ['BJ'] },
        { x: day(2), values: { SH: 0, BJ: 0 }, filled: ['SH', 'BJ'] },
        { x: day(3), values: { SH: 0, BJ: 3 }, filled: ['SH'] },
      ]);
    });

    it('keeps the bucket that names no moment after the last one', () => {
      const data = shapeChart(line(), [
        { day: null, orders: 7 },
        { day: day(3), orders: 3 },
        { day: day(1), orders: 1 },
      ]);
      expect(xs(data)).toEqual([day(1), day(2), day(3), null]);
      expect(values(data)).toEqual([1, 0, 3, 7]);
    });

    it('writes a missing bucket as the buckets are written', () => {
      expect(
        xs(
          shapeChart(line(), [
            { day: '2026-09-04', orders: 4 },
            { day: '2026-09-01', orders: 1 },
          ]),
        ),
      ).toEqual(['2026-09-01', '2026-09-02', '2026-09-03', '2026-09-04']);
      expect(
        xs(
          shapeChart(line(daily({ unit: AggregationDateUnit.HOUR })), [
            { day: '2026-09-01 10:00', orders: 1 },
            { day: '2026-09-01 12:00', orders: 1 },
          ]),
        ),
      ).toEqual(['2026-09-01 10:00', '2026-09-01 11:00', '2026-09-01 12:00']);
      expect(
        xs(
          shapeChart(line(), [
            { day: String(day(1)), orders: 1 },
            { day: String(day(3)), orders: 3 },
          ]),
        ),
      ).toEqual([String(day(1)), String(day(2)), String(day(3))]);
      const iso = [day(1), day(2), day(3)].map(ms =>
        new Date(ms).toISOString(),
      );
      expect(
        xs(
          shapeChart(line(), [
            { day: iso[0], orders: 1 },
            { day: iso[2], orders: 3 },
          ]),
        ),
      ).toEqual(iso);
      expect(
        xs(
          shapeChart(line(), [
            { day: new Date(day(1)), orders: 1 },
            { day: new Date(day(3)), orders: 3 },
          ]),
        ),
      ).toEqual([day(1), day(2), day(3)].map(ms => new Date(ms)));
    });

    it('steps a calendar unit in the zone the histogram was cut in', () => {
      // Shanghai's month starts, as epoch milliseconds: 16:00 UTC the day before.
      const month = (m: number) => Date.UTC(2026, m - 1, 1) - 8 * 3_600_000;
      const monthly = daily({
        unit: AggregationDateUnit.MONTH,
        timeZone: undefined,
      });
      const rows = [
        { day: month(1), orders: 1 },
        { day: month(4), orders: 4 },
      ];
      const expected = [month(1), month(2), month(3), month(4)];
      // The engine's zone, handed in…
      expect(
        xs(
          shapeChart(line(monthly), rows, undefined, {
            timeZone: 'Asia/Shanghai',
          }),
        ),
      ).toEqual(expected);
      // …or the group's own, which wins over it.
      expect(
        xs(
          shapeChart(
            line(
              daily({
                unit: AggregationDateUnit.MONTH,
                timeZone: 'Asia/Shanghai',
              }),
            ),
            rows,
            undefined,
            { timeZone: 'America/New_York' },
          ),
        ),
      ).toEqual(expected);
    });

    it('steps a day across a daylight-saving change as the calendar does', () => {
      // New York's midnights around 8 March 2026, when the clocks go forward.
      const est = (n: number) => Date.UTC(2026, 2, n, 5);
      const edt = (n: number) => Date.UTC(2026, 2, n, 4);
      const data = shapeChart(line(daily({ timeZone: 'America/New_York' })), [
        { day: est(7), orders: 7 },
        { day: edt(10), orders: 10 },
      ]);
      expect(xs(data)).toEqual([est(7), est(8), edt(9), edt(10)]);
    });

    it('fills nothing it cannot place', () => {
      // A bucket off the zone's grid: cut somewhere else, or not a day.
      const off = [
        { day: day(1), orders: 1 },
        { day: day(3) + 3_600_000, orders: 3 },
      ];
      expect(xs(shapeChart(line(), off))).toEqual(off.map(row => row.day));
      // A histogram the source filled itself.
      expect(xs(shapeChart(line(daily({ dense: true })), sparse))).toEqual([
        day(1),
        day(2),
        day(5),
      ]);
      // More buckets than any dense answer could hold.
      const seconds = shapeChart(
        line(daily({ unit: AggregationDateUnit.SECOND })),
        [
          { day: 0, orders: 1 },
          { day: 20_000_000, orders: 1 },
        ],
      );
      expect(xs(seconds)).toEqual([0, 20_000_000]);
      // One bucket is no run.
      expect(xs(shapeChart(line(), [{ day: day(1), orders: 1 }]))).toEqual([
        day(1),
      ]);
    });

    it('fills with nothing where the rows are a pick rather than a run', () => {
      // The busiest three days of a longer history: a missing day may be a
      // busy one the limit left out.
      const busiest = line(daily(), METRICS.orders, {
        limit: 3,
        sort: [{ alias: 'orders', direction: SortDirection.DESC }],
      });
      expect(values(shapeChart(busiest, sparse))).toEqual([
        1,
        2,
        null,
        null,
        5,
      ]);
      // The last three days of a longer history, newest first: whole days.
      const latest = line(daily(), METRICS.orders, {
        limit: 3,
        sort: [{ alias: 'day', direction: SortDirection.DESC }],
      });
      const newestFirst = [sparse[0], sparse[2], sparse[1]];
      expect(values(shapeChart(latest, newestFirst))).toEqual([1, 2, 0, 0, 5]);
    });

    it('runs a card’s sparkline and a heatmap’s time axis the same way', () => {
      const card = shapeChart(
        config(
          { type: 'metric', metric: { metric: 'orders', trend: { x: 'day' } } },
          [daily()],
        ),
        sparse,
      ) as MetricCardData;
      // The quiet days are filled, and said to be (D23, Q14).
      expect(card.trend).toEqual([
        { x: day(1), value: 1 },
        { x: day(2), value: 2 },
        { x: day(3), value: 0, filled: true },
        { x: day(4), value: 0, filled: true },
        { x: day(5), value: 5 },
      ]);
      // The last period is the latest day; the one before it, a quiet day, is 0.
      expect(card.value).toBe(5);
      expect(card.period?.change).toEqual({ delta: 5, ratio: null });

      const matrix = shapeChart(
        config(
          { type: 'heatmap', heatmap: { x: 'wh', y: 'day', value: 'orders' } },
          [GROUPS.wh, daily()],
        ),
        [
          { wh: 'SH', day: day(3), orders: 3 },
          { wh: 'SH', day: day(1), orders: 1 },
        ],
      ) as HeatmapData;
      expect(matrix.ys).toEqual([day(1), day(2), day(3)]);
      // A heatmap draws no group as no cell, a filled bucket included.
      expect(matrix.cells).toEqual([[1], [null], [3]]);
    });

    /**
     * A histogram Wow filled itself (`dense`) answers an empty bucket the
     * way `EmptyAggregationValues` does: counts 0, value metrics null. The
     * count asked beside a sum says that it read no records, so it is 0 as a
     * count is (Q14: 0 only where it is known) — filled and said so, which
     * also keeps a running total going through it. A metric that does not
     * add is still no number there (retail scenes, scenarios.md 6.4 item 9).
     */
    describe('over a histogram the source filled (dense)', () => {
      const dense = daily({ dense: true });
      const answered: RecordData[] = [
        { day: day(1), orders: 1, total: 10, average: 10 },
        overNoRecords({ day: day(2), orders: 0, average: null }, 'total'),
        { day: day(3), orders: 3, total: 30, average: 10 },
      ];

      it('reads a sum over an empty bucket as a filled 0', () => {
        const data = shapeChart(line(dense, METRICS.total), answered);
        expect(values(data, 'total')).toEqual([10, 0, 30]);
        expect((data as CartesianData).points[1]!.filled).toEqual(['total']);
        expect((data as CartesianData).points[0]!.filled).toBeUndefined();
      });

      it('leaves a metric that does not add empty there', () => {
        const data = shapeChart(line(dense, METRICS.average), answered);
        expect(values(data, 'average')).toEqual([10, null, 10]);
      });

      it('leaves it empty when the chart asks for gaps', () => {
        const asked = line(dense, METRICS.total);
        const data = shapeChart(
          {
            ...asked,
            chart: {
              ...asked.chart,
              cartesian: { ...asked.chart.cartesian!, missing: 'gap' },
            },
          },
          answered,
        );
        expect(values(data, 'total')).toEqual([10, null, 30]);
      });

      it('draws a running total through it', () => {
        const asked = line(dense, METRICS.total);
        const data = shapeChart(
          {
            ...asked,
            chart: {
              ...asked.chart,
              cartesian: {
                ...asked.chart.cartesian!,
                derived: [{ kind: 'cumulative', metric: 'total' }],
              },
            },
          },
          answered,
        ) as CartesianData;
        expect(data.gaps).toBeUndefined();
        expect(data.derived?.[0]?.values).toEqual([10, 10, 40]);
      });
    });
  });
});

/**
 * A chart's time axis runs out to the window its conditions pin, as a trend
 * card's sparkline does (D39): 「近 7 天」 with records on one day alone is
 * seven days on the axis, the six quiet ones filled — not an axis of one day
 * (the pre-release review's 「分析视图的时间轴只补首尾之间的洞」).
 */
describe('a time axis over its own window', () => {
  const day = (n: number) => Date.UTC(2026, 8, n);
  const DAY: AnalysisGroup = {
    type: AggregationGroupType.DATE_HISTOGRAM,
    field: 'createdAt',
    alias: 'day',
    unit: AggregationDateUnit.DAY,
    timeZone: 'UTC',
  };
  const STATUS: AnalysisGroup = {
    type: AggregationGroupType.TERMS,
    field: 'status',
    alias: 'status',
  };
  const lastWeek: AnalysisViewConfig['filter'] = {
    op: 'and',
    children: [
      {
        field: 'createdAt',
        operator: FilterOperator.BETWEEN,
        value: { type: 'relative', amount: 7, unit: 'day' },
      } as never,
    ],
  };
  // Asked a moment into the 23rd: the window is the 17th to the 23rd.
  const ASKED = { timeZone: 'UTC', now: new Date(Date.UTC(2026, 8, 23, 0, 5)) };
  const WEEK = [17, 18, 19, 20, 21, 22, 23].map(day);

  const bars = (
    metrics: AnalysisMetric[] = [METRICS.orders, METRICS.average],
    patch: Partial<AnalysisViewConfig> = {},
  ): AnalysisViewConfig => ({
    ...config(
      {
        type: 'bar',
        cartesian: {
          x: 'day',
          series: metrics.map(metric => ({ metric: metric.alias })),
        },
      },
      [DAY],
      metrics,
    ),
    filter: lastWeek,
    ...patch,
  });
  const ONE_DAY: RecordData[] = [{ day: day(21), orders: 4, average: 25 }];

  it('fills the axis to both ends: 0 for what adds, filled; nothing for the rest', () => {
    const data = shapeChart(bars(), ONE_DAY, undefined, ASKED) as CartesianData;
    expect(data.points.map(point => point.x)).toEqual(WEEK);
    expect(data.points.map(point => point.values.orders)).toEqual([
      0, 0, 0, 0, 4, 0, 0,
    ]);
    expect(data.points.map(point => point.values.average)).toEqual([
      null,
      null,
      null,
      null,
      25,
      null,
      null,
    ]);
    expect(data.points.filter(point => point.filled)).toHaveLength(6);
    expect(data.points[0].filled).toEqual(['orders']);
  });

  // #5517: a window of only the second 01:00 of the night New York's clocks
  // go back (06:00Z–06:59Z, EST) is that one hour; the first 01:00 (05:00Z,
  // EDT) was never asked about, and is no known 0.
  it.each([
    ['the second repeated hour', '2026-11-01T06:00:00.000Z'],
    ['the first repeated hour', '2026-11-01T05:00:00.000Z'],
    ['an ordinary hour', '2026-11-01T07:00:00.000Z'],
  ])('keeps a window of %s to that hour', (_, from) => {
    const start = Date.parse(from);
    const zone = 'America/New_York';
    const hourly: AnalysisViewConfig = {
      ...bars([METRICS.orders]),
      groups: [
        {
          ...DAY,
          alias: 'hour',
          unit: AggregationDateUnit.HOUR,
          timeZone: zone,
        },
      ],
      chart: {
        type: 'bar',
        cartesian: { x: 'hour', series: [{ metric: 'orders' }] },
      },
      filter: {
        op: 'and',
        children: [
          {
            field: 'createdAt',
            operator: FilterOperator.BETWEEN,
            value: {
              type: 'absolute',
              from,
              to: new Date(start + 3_600_000 - 1).toISOString(),
            },
          } as never,
        ],
      },
    };
    const data = shapeChart(hourly, [{ hour: start, orders: 7 }], undefined, {
      timeZone: zone,
      now: new Date('2026-11-01T08:00:00Z'),
    }) as CartesianData;
    expect(data.points.map(point => [point.x, point.values.orders])).toEqual([
      [start, 7],
    ]);
  });

  // #6903: Santiago's 7 September 2025 has no midnight; Wow keys it at the
  // transition, 01:00 -03:00, and the axis steps onto that key.
  it('fills the day whose midnight was skipped at the key Wow gives it', () => {
    const zone = 'America/Santiago';
    const sep5 = Date.parse('2025-09-05T04:00:00.000Z');
    const sep6 = Date.parse('2025-09-06T04:00:00.000Z');
    const sep7 = Date.parse('2025-09-07T04:00:00.000Z');
    // 8 September, 00:00 -03:00.
    const sep8 = Date.parse('2025-09-08T03:00:00.000Z');
    const daily = bars([METRICS.orders], {
      groups: [{ ...DAY, timeZone: zone }],
      filter: undefined,
    });
    const data = shapeChart(
      daily,
      [
        { day: sep5, orders: 5 },
        { day: sep8, orders: 8 },
      ],
      undefined,
      { timeZone: 'UTC' },
    ) as CartesianData;
    expect(data.points.map(point => point.x)).toEqual([sep5, sep6, sep7, sep8]);
    expect(data.points.map(point => point.values.orders)).toEqual([5, 0, 0, 8]);
  });

  it('fills a split one combination at a time', () => {
    const split: AnalysisViewConfig = {
      ...config(
        {
          type: 'bar',
          cartesian: {
            x: 'day',
            splitBy: 'status',
            series: [{ metric: 'orders' }],
          },
        },
        [DAY, STATUS],
      ),
      filter: lastWeek,
    };
    const data = shapeChart(
      split,
      [
        { day: day(20), status: 'open', orders: 2 },
        { day: day(22), status: 'shipped', orders: 1 },
      ],
      undefined,
      ASKED,
    ) as CartesianData;
    expect(data.points.map(point => point.x)).toEqual(WEEK);
    expect(data.points[0].values).toEqual({ open: 0, shipped: 0 });
    expect(data.points[0].filled).toEqual(['open', 'shipped']);
  });

  it('runs a heatmap’s time rows to the window, their cells empty', () => {
    const matrix = shapeChart(
      {
        ...config(
          { type: 'heatmap', heatmap: { x: 'wh', y: 'day', value: 'orders' } },
          [GROUPS.wh, DAY],
        ),
        filter: lastWeek,
      },
      [{ wh: 'SH', day: day(21), orders: 3 }],
      undefined,
      ASKED,
    ) as HeatmapData;
    expect(matrix.ys).toEqual(WEEK);
    expect(matrix.cells).toEqual([
      [null],
      [null],
      [null],
      [null],
      [3],
      [null],
      [null],
    ]);
  });

  it('stays between the buckets that came back where the result may be cut', () => {
    const between = (data: ChartData | undefined) =>
      (data as CartesianData).points.map(point => point.x);
    // A limit reached may have cut buckets off an end.
    expect(
      between(
        shapeChart(bars(undefined, { limit: 1 }), ONE_DAY, undefined, ASKED),
      ),
    ).toEqual([day(21)]);
    // 「只保留」 dropped buckets by their numbers.
    expect(
      between(
        shapeChart(
          bars(undefined, {
            having: {
              op: 'and',
              children: [
                { metric: 'orders', operator: ComparisonOperator.GT, value: 0 },
              ],
            } as never,
          }),
          ONE_DAY,
          undefined,
          ASKED,
        ),
      ),
    ).toEqual([day(21)]);
    // No moment to read 「近 7 天」 at, or no window on the axis's field.
    expect(between(shapeChart(bars(), ONE_DAY))).toEqual([day(21)]);
    expect(
      between(
        shapeChart(
          bars(undefined, { filter: { op: 'and', children: [] } }),
          ONE_DAY,
          undefined,
          ASKED,
        ),
      ),
    ).toEqual([day(21)]);
  });
});
