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
 * Money whose currency each record holds, read across records (#7978 b, c).
 * A sum of unlike amounts is no number: the projection takes it away where
 * one row's records mix currencies (`settleRow`). Two places read amounts
 * past one row.
 *
 * - An earlier period reads a bucket the companions were never asked over:
 *   the one before the first point, a year back. Its companion's earlier
 *   period comes beside it (`previousCompanion`), counted in the one tally
 *   of windows; a point whose bucket holds several currencies has no
 *   number, and a line whose companion does not fit under `MAX_WINDOWS` is
 *   asked for neither and reads as one the source does not compute.
 * - A line that adds across rows — a running total, a share, a moving
 *   average, a trend — over rows each in one currency but not the same
 *   one adds yen to dollars: it is `not-additive`, on the chart and on the
 *   options page alike.
 */

import {
  AggregationDateUnit,
  AggregationExpressionOperator,
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  DerivedExpressionType,
  SortDirection,
  WindowFunction,
} from '@ahoo-wang/wow-client/dsl';
import { act, cleanup, render, waitFor } from '@testing-library/react';
import { createElement } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  builtinFieldKindRegistry,
  compileAnalysis,
  projectAnalysis,
  type AnalysisGroup,
  type AnalysisMetric,
  type AnalysisViewConfig,
  type CartesianData,
  type DataViewDefinition,
  type DerivedSeries,
  type RecordData,
} from '../src/index.js';
import type { MetricCardData } from '../src/analysis/metricCard.js';
import { shapeChart } from '../src/analysis/chart.js';
import { draftGap } from '../src/analysis/derived.js';
import { memorySource } from '../src/testing/index.js';
import { DataWorkbench } from '../src/ui/index.js';
import {
  analysisConfig,
  ordersDefinition,
  resourcesOf,
  testSource,
} from './fixtures.js';

afterEach(cleanup);

const D1 = '2026-09-01T00:00:00.000Z';
const D2 = '2026-09-02T00:00:00.000Z';
const D3 = '2026-09-03T00:00:00.000Z';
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
const QTY = sum('qty', 'qty');
const ORDERS: AnalysisMetric = {
  type: AggregationMetricType.COUNT,
  alias: 'orders',
};

/** Orders whose amount is money in each record's own currency. */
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
      {
        name: 'qty',
        label: 'Quantity',
        kind: 'number',
        summary: [AggregationFunction.SUM],
      },
      { name: 'createdAt', label: 'Created', kind: 'datetime' },
    ],
    analysis: {
      count: true,
      windows: [
        WindowFunction.RUNNING,
        WindowFunction.TOTAL,
        WindowFunction.PREVIOUS,
      ],
      fields: [
        {
          field: 'currency',
          groups: [AggregationGroupType.TERMS],
          functions: [],
          any: true,
          distinctCount: true,
        },
        { field: 'amount', groups: [], functions: [AggregationFunction.SUM] },
        { field: 'qty', groups: [], functions: [AggregationFunction.SUM] },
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

const lines = (
  derived: DerivedSeries[],
  metrics: AnalysisViewConfig['metrics'] = [TOTAL],
): AnalysisViewConfig =>
  analysisConfig({
    groups: [DAY],
    metrics,
    layout: 'chart',
    chart: {
      type: 'line',
      cartesian: {
        x: 'day',
        series: metrics.map(metric => ({ metric: metric.alias })),
        derived,
      },
    },
  });

const card = (metric = 'total'): AnalysisViewConfig =>
  analysisConfig({
    groups: [DAY],
    metrics: [TOTAL, ORDERS],
    layout: 'chart',
    chart: {
      type: 'metric',
      metric: { metric, trend: { x: 'day', against: 'previous-year' } },
    },
  });

/** The hidden metrics a config asks the source for, by alias. */
const hidden = (config: AnalysisViewConfig) => {
  const asked = new Set([
    ...config.metrics.map(metric => metric.alias),
    'total__currencies',
    'total__currency',
    'total__currencyMissing',
  ]);
  return compileAnalysis(definition(), config, {
    kinds: builtinFieldKindRegistry,
    context: CONTEXT,
  }).metrics.filter(metric => !asked.has(metric.alias));
};

const usd = (day: string, total: number): RecordData => ({
  day,
  total,
  total__currencies: 1,
  total__currency: 'USD',
});
const jpy = (day: string, total: number): RecordData => ({
  ...usd(day, total),
  total__currency: 'JPY',
});

const drawn = (config: AnalysisViewConfig, rows: RecordData[]) => {
  const chart = projectAnalysis(definition(), config, rows, {
    context: CONTEXT,
  }).chart as CartesianData;
  return {
    values: chart.derived?.map(line => line.values),
    gaps: chart.gaps?.map(gap => gap.gap),
  };
};

describe('an earlier period of money is asked with its own currencies', () => {
  it.each([
    {
      name: 'the previous period: its bucket’s currencies a bucket back',
      line: { kind: 'previous', metric: 'total' } as DerivedSeries,
      alias: 'total__previous',
      period: {},
    },
    {
      name: 'the same period a year earlier: its bucket’s currencies a year back',
      line: { kind: 'previous-year', metric: 'total' } as DerivedSeries,
      alias: 'total__previousYear',
      period: { period: AggregationDateUnit.YEAR },
    },
  ])('$name', ({ line, alias, period }) => {
    expect(hidden(lines([line]))).toEqual([
      {
        type: AggregationMetricType.DERIVED,
        alias,
        expression: {
          type: DerivedExpressionType.PREVIOUS,
          metric: 'total',
          along: 'day',
          ...period,
        },
      },
      {
        type: AggregationMetricType.DERIVED,
        alias: `${alias}__currencies`,
        expression: {
          type: DerivedExpressionType.PREVIOUS,
          metric: 'total__currencies',
          along: 'day',
          ...period,
        },
      },
    ]);
  });

  it('a card’s year-ago over money asks the year-ago bucket’s currencies', () => {
    expect(hidden(card()).map(metric => metric.alias)).toEqual([
      'total__previousYear',
      'total__previousYear__currencies',
    ]);
  });

  it('a count is in no currency and asks no companion', () => {
    expect(
      hidden(lines([{ kind: 'previous', metric: 'orders' }], [ORDERS])).map(
        metric => metric.alias,
      ),
    ).toEqual(['orders__previous']);
    expect(hidden(card('orders')).map(metric => metric.alias)).toEqual([
      'orders__previousYear',
    ]);
  });

  it('a line whose companion would pass MAX_WINDOWS is asked for neither, and the lines after it still count', () => {
    // Three shares spend six windows, a running total the seventh: the
    // previous period and its companion would make nine. The moving average
    // after it takes the eighth.
    const config = lines(
      [
        { kind: 'cumulative-share', metric: 'orders' },
        { kind: 'cumulative-share', metric: 'qty' },
        { kind: 'cumulative-share', metric: 'total' },
        { kind: 'cumulative', metric: 'orders' },
        { kind: 'previous', metric: 'total' },
        { kind: 'moving-average', metric: 'qty', window: 2 },
      ],
      [ORDERS, QTY, TOTAL],
    );
    expect(hidden(config).map(metric => metric.alias)).toEqual([
      'orders__share',
      'qty__share',
      'total__share',
      'orders__cumulative',
      'qty__moving2',
    ]);
    // Drawn over the rows that query answers: the previous period is one
    // the source did not compute.
    const rows = [D1, D2, D3].map((day, index) => ({
      ...usd(day, index + 1),
      orders: 1,
      qty: 1,
      orders__share: (index + 1) / 3,
      qty__share: (index + 1) / 3,
      total__share: (index + 1) / 6,
      orders__cumulative: index + 1,
      qty__moving2: 1,
    }));
    const chart = projectAnalysis(definition(), config, rows, {
      context: CONTEXT,
    }).chart as CartesianData;
    expect(chart.gaps).toEqual([
      { kind: 'previous', metric: 'total', gap: 'unsupported' },
    ]);
    expect(chart.derived).toHaveLength(5);
  });
});

describe('a point whose earlier bucket holds several currencies has no number', () => {
  it.each([
    {
      // The first point's earlier bucket lies before the question's range,
      // and its records are in two currencies. Every other point's earlier
      // bucket is a row of the result, each in one currency, and says so.
      name: 'the previous period: the bucket before the first point',
      line: { kind: 'previous', metric: 'total' } as DerivedSeries,
      alias: 'total__previous',
      counts: [2, 1, 1],
      values: [null, 1, 2],
    },
    {
      // A year back, the first and the third point's buckets are each in
      // two currencies.
      name: 'the same period a year earlier',
      line: { kind: 'previous-year', metric: 'total' } as DerivedSeries,
      alias: 'total__previousYear',
      counts: [2, 1, 2],
      values: [null, 1, null],
    },
  ])('$name', ({ line, alias, counts, values }) => {
    const rows = [usd(D1, 1), usd(D2, 2), usd(D3, 3)].map((row, index) => ({
      ...row,
      [alias]: [9, 1, 2][index],
      [`${alias}__currencies`]: counts[index],
    }));
    expect(drawn(lines([line]), rows)).toEqual({
      values: [values],
      gaps: undefined,
    });
  });

  it('an earlier period beside rows each in their own currency is still drawn', () => {
    // A point is the earlier bucket's own amount: it adds nothing across
    // rows, so a yen day beside a dollar day leaves it a number.
    const rows = [usd(D1, 1), jpy(D2, 200), usd(D3, 3)].map((row, index) => ({
      ...row,
      total__previous: [9, 1, 200][index],
      total__previous__currencies: 1,
    }));
    expect(drawn(lines([{ kind: 'previous', metric: 'total' }]), rows)).toEqual(
      { values: [[9, 1, 200]], gaps: undefined },
    );
  });

  it('a previous period over rows cut short is read by its own companion, not vouched by a whole', () => {
    // Two groups asked, three came back: cut short, and no totals row ran
    // to vouch for one currency. Each point's bucket says its own.
    const rows = [usd(D1, 1), usd(D2, 2), usd(D3, 3)].map((row, index) => ({
      ...row,
      total__previous: [9, 1, 2][index],
      total__previous__currencies: 1,
    }));
    const config = {
      ...lines([{ kind: 'previous', metric: 'total' }]),
      limit: 2,
    };
    expect(drawn(config, rows)).toEqual({ values: [[9, 1]], gaps: undefined });
  });

  it('a line whose companion the rows lack is one the source did not compute', () => {
    const rows = [usd(D1, 1), usd(D2, 2)].map(row => ({
      ...row,
      total__previous: 1,
    }));
    expect(drawn(lines([{ kind: 'previous', metric: 'total' }]), rows)).toEqual(
      { values: undefined, gaps: ['unsupported'] },
    );
  });

  it('a card’s change against a year-ago bucket over row-currency money has no number', () => {
    const rows = [usd(D1, 10), usd(D2, 12)].map(row => ({
      ...row,
      day: Date.parse(row.day as string),
      total__previousYear: 8,
      total__previousYear__currencies: 2,
    }));
    const data = shapeChart(card(), rows, undefined, {
      timeZone: 'UTC',
    }) as MetricCardData;
    expect(data.period?.change).toBeNull();
    const one = rows.map(row => ({
      ...row,
      total__previousYear__currencies: 1,
    }));
    const measured = shapeChart(card(), one, undefined, {
      timeZone: 'UTC',
    }) as MetricCardData;
    expect(measured.period?.change).toBeNull();
  });

  it('a card over money whose year-ago bucket came without its currencies measures against nothing', () => {
    const rows = [usd(D1, 10), usd(D2, 12)].map(row => ({
      ...row,
      day: Date.parse(row.day as string),
      total__previousYear: 8,
    }));
    const data = shapeChart(card(), rows, undefined, {
      timeZone: 'UTC',
    }) as MetricCardData;
    expect(data.period?.against).toBe('previous-year');
    expect(data.period).not.toHaveProperty('change');
  });
});

describe('a line that adds across rows in different currencies is not-additive', () => {
  // Each day is in one currency, but not the same one.
  const mixed = [usd(D1, 1), jpy(D2, 200), usd(D3, 3)];
  const KINDS: { line: DerivedSeries; suffix: string }[] = [
    { line: { kind: 'cumulative', metric: 'total' }, suffix: 'cumulative' },
    { line: { kind: 'cumulative-share', metric: 'total' }, suffix: 'share' },
    {
      line: { kind: 'moving-average', metric: 'total', window: 2 },
      suffix: 'moving2',
    },
  ];

  it.each([
    ...KINDS,
    { line: { kind: 'trend', metric: 'total' } as DerivedSeries, suffix: '' },
  ])('computed over the rows: $line.kind', ({ line }) => {
    const config = lines([line]);
    const data = projectAnalysis(definition(), config, mixed, {
      context: CONTEXT,
    }).chart as CartesianData;
    expect(data.gaps?.map(gap => gap.gap)).toEqual(['not-additive']);
    // The options page greys it for the same reason.
    expect(draftGap(config, data, line, false, [], mixed)).toBe('not-additive');
  });

  it('a day whose currency nobody could read hides neither of the others', () => {
    // The third day's records hold no currency: its count is 0. The first
    // two are still a dollar day and a yen day.
    const rows = [
      ...mixed.slice(0, 2),
      { day: D3, total: 3, total__currencies: 0, total__currency: null },
    ];
    expect(drawn(lines([KINDS[0].line]), rows).gaps).toEqual(['not-additive']);
  });

  it('a metric computed from money is read by its operand’s currencies', () => {
    const HALF: AnalysisMetric = {
      type: AggregationMetricType.DERIVED,
      alias: 'half',
      expression: {
        type: DerivedExpressionType.BINARY,
        operator: AggregationExpressionOperator.DIVIDE,
        left: { type: DerivedExpressionType.METRIC_REF, metric: 'total' },
        right: { type: DerivedExpressionType.CONSTANT, value: 2 },
      },
    };
    const config = analysisConfig({
      ...lines([{ kind: 'trend', metric: 'half' }], [TOTAL, HALF]),
      chart: {
        type: 'line',
        cartesian: {
          x: 'day',
          series: [{ metric: 'half' }],
          derived: [{ kind: 'trend', metric: 'half' }],
        },
      },
    });
    const rows = mixed.map(row => ({ ...row, half: Number(row.total) / 2 }));
    expect(drawn(config, rows).gaps).toEqual(['not-additive']);
    const one = [usd(D1, 1), usd(D2, 2), usd(D3, 3)].map(row => ({
      ...row,
      half: Number(row.total) / 2,
    }));
    expect(drawn(config, one).gaps).toBeUndefined();
  });

  it.each(KINDS)('computed by the source: $line.kind', ({ line, suffix }) => {
    const rows = mixed.map((row, index) => ({
      ...row,
      [`total__${suffix}`]: index + 1,
    }));
    expect(drawn(lines([line]), rows).gaps).toEqual(['not-additive']);
  });

  it.each(KINDS)(
    'is drawn where every day is in one currency: $line.kind',
    ({ line, suffix }) => {
      const rows = [usd(D1, 1), usd(D2, 2), usd(D3, 3)].map((row, index) => ({
        ...row,
        [`total__${suffix}`]: index + 1,
      }));
      expect(drawn(lines([line]), rows).gaps).toBeUndefined();
    },
  );
});

describe('a tie at the cut edge (#7978 e)', () => {
  // `readsKept` vouches for a running line the source computed over rows
  // cut short because the result's ties stand in the window's order: the
  // effective sort appends the group ascending, and a running window breaks
  // ties by the group ascending. `/testing` holds the first half (it
  // computes no windows); the server's two halves, #8012.
  it('keeps the tied groups in ascending key order, whatever order the records come in', async () => {
    const records = [
      { id: '1', warehouse: 'C' },
      { id: '2', warehouse: 'B' },
      { id: '3', warehouse: 'A' },
      { id: '4', warehouse: 'A' },
    ];
    const config = analysisConfig({
      metrics: [ORDERS],
      sort: [{ alias: 'orders', direction: SortDirection.DESC }],
      limit: 2,
    });
    const query = compileAnalysis(ordersDefinition(), config, {
      kinds: builtinFieldKindRegistry,
      context: CONTEXT,
    });
    const result = await memorySource(records).aggregate(query);
    const view = projectAnalysis(
      ordersDefinition(),
      config,
      result.rows as RecordData[],
      { context: CONTEXT },
    );
    expect(view.rows.map(row => row.warehouse)).toEqual(['A', 'B']);
    expect(view.truncated).toBe(true);
  });
});

describe('a chart edit that frees the windows a line and its companion need', () => {
  it('runs the question again for the line and its companion', async () => {
    // Asked with three shares and a running total, the previous period and
    // its companion would make nine windows: neither went. Dropping the
    // running total frees two, so the edit asks for both — though without
    // the companion the line alone was already within the eight.
    const source = testSource({
      aggregate: vi.fn(() =>
        Promise.resolve({ rows: [usd(D1, 1), usd(D2, 2)] as RecordData[] }),
      ),
    });
    const before = [
      { kind: 'cumulative-share', metric: 'orders' },
      { kind: 'cumulative-share', metric: 'qty' },
      { kind: 'cumulative-share', metric: 'total' },
      { kind: 'cumulative', metric: 'orders' },
      { kind: 'previous', metric: 'total' },
    ] as DerivedSeries[];
    // Under chart layout, 9 windows is now refused at admission (#8009, D532 ④);
    // under table layout (D20), the saved chart is not judged so the table runs
    // with `serverLineMetrics` skipping `total__previous` and its companion.
    // Dropping the running total and turning to the chart frees two windows,
    // so `asksMore` asks for both — though without the companion the line alone
    // would have looked within the eight.
    const config = {
      ...lines(before, [ORDERS, QTY, TOTAL]),
      layout: 'table' as const,
    };
    const engine = new ViewEngine({
      resources: resourcesOf([definition()], () => source),
      store: new MemoryViewStore({
        instances: [
          {
            id: 'orders-1',
            definitionId: definition().id,
            title: 'Orders per day',
            scope: 'personal',
            revision: '1',
            config,
          },
        ],
      }),
    });
    render(
      createElement(DataWorkbench, {
        engine,
        definitionId: definition().id,
        instanceId: 'orders-1',
        viewKinds: ['analysis'],
      }),
    );
    await waitFor(() => expect(source.aggregate).toHaveBeenCalled());
    const asked = () =>
      vi
        .mocked(source.aggregate)
        .mock.calls.map(([query]) =>
          query.metrics.map((metric: { alias: string }) => metric.alias),
        );
    expect(asked()[0]).not.toContain('total__previous');
    const calls = asked().length;
    act(() =>
      engine.openRuntimes()[0].edit({
        layout: 'chart',
        chart: {
          ...config.chart,
          cartesian: {
            ...config.chart.cartesian!,
            derived: before.filter(line => line.kind !== 'cumulative'),
          },
        },
      }),
    );
    await waitFor(() => expect(asked()).toHaveLength(calls + 1));
    expect(asked()[calls]).toEqual(
      expect.arrayContaining([
        'total__previous',
        'total__previous__currencies',
      ]),
    );
  });
});
