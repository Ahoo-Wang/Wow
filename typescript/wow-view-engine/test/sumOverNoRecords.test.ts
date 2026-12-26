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
 * A source answers `null` for a sum over no records and for one over records
 * that hold no value, and only the first is a known 0 (#10469). The question
 * asks beside the sums how many records they read (`askedBeside`), and here
 * it is asked of a source and read back: in the table and its file, on a
 * chart and on a card, over a period the source fills and over the whole.
 */

import {
  AggregationDatePart,
  AggregationDateUnit,
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  FilterOperator,
  SortDirection,
} from '@ahoo-wang/wow-client/dsl';
import { renderHook } from '@testing-library/react';
import { describe, expect, it } from 'vitest';
import {
  builtinFieldKindRegistry,
  compileAnalysis,
  projectAnalysis,
  type AnalysisGroup,
  type AnalysisMetric,
  type AnalysisViewConfig,
  type CartesianData,
  type DataViewDefinition,
  type MetricCardData,
  type RecordData,
} from '../src/index.js';
import { analysisCellValue } from '../src/analysis/chartRows.js';
import { compileAnalysisTotals } from '../src/analysis/compile.js';
import { memorySource } from '../src/testing/index.js';
import { useFilledNote, useValueLabel } from '../src/ui/charts/family.js';
import { readChart } from '../src/ui/charts/reading.js';
import { useViewMessages } from '../src/ui/kit/MessagesProvider.js';
import { analysisConfig, ordersDefinition } from './fixtures.js';

const at = (month: number) => Date.UTC(2026, month - 1, 15);
/** June and October sell; July has orders without an amount, August none, September one unpaid. */
const ORDERS: RecordData[] = [
  { id: '1', createdAt: at(6), status: 'paid', amount: 10 },
  { id: '2', createdAt: at(6), status: 'paid', amount: 5 },
  { id: '3', createdAt: at(7), status: 'paid', amount: null },
  { id: '4', createdAt: at(7), status: 'paid' },
  { id: '5', createdAt: at(9), status: 'unpaid', amount: 7 },
  { id: '6', createdAt: at(10), status: 'paid', amount: 20 },
];
const [JUNE, JULY, AUGUST, SEPTEMBER, OCTOBER] = [0, 1, 2, 3, 4];

const TOTAL: AnalysisMetric = {
  type: AggregationMetricType.NUMERIC,
  alias: 'total',
  function: AggregationFunction.SUM,
  expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
};
const COUNT: AnalysisMetric = {
  type: AggregationMetricType.COUNT,
  alias: 'orders',
};
/** The same sum under a condition of its own, which September's order fails. */
const PAID: AnalysisMetric = {
  ...TOTAL,
  alias: 'paid',
  filter: {
    op: 'and',
    children: [{ field: 'status', operator: FilterOperator.EQ, value: 'paid' }],
  },
};
const MONTH = {
  type: AggregationGroupType.DATE_HISTOGRAM,
  field: 'createdAt',
  alias: 'month',
  unit: AggregationDateUnit.MONTH,
  timeZone: 'UTC',
  dense: true,
} satisfies AnalysisGroup;

function definition(
  analysis: Partial<NonNullable<DataViewDefinition['analysis']>> = {},
): DataViewDefinition {
  const base = ordersDefinition();
  return ordersDefinition({
    fields: [
      ...base.fields,
      { name: 'createdAt', label: 'Created', kind: 'datetime' },
    ],
    analysis: {
      ...base.analysis!,
      fields: [
        ...base.analysis!.fields,
        {
          field: 'createdAt',
          groups: [
            AggregationGroupType.DATE_HISTOGRAM,
            AggregationGroupType.TERMS,
          ],
          functions: [],
        },
      ],
      ...analysis,
    },
  });
}

const CONTEXT = { now: new Date('2026-12-01T00:00:00Z'), timeZone: 'UTC' };

/** `config` asked of a source that holds `records`, its totals too, and projected. */
async function ask(
  overrides: Partial<AnalysisViewConfig>,
  records: readonly RecordData[] = ORDERS,
  of: DataViewDefinition = definition(),
) {
  const config = analysisConfig({
    groups: [MONTH],
    metrics: [TOTAL, PAID],
    sort: [{ alias: 'month', direction: SortDirection.ASC }],
    ...overrides,
  });
  const source = memorySource(records);
  const asked = { kinds: builtinFieldKindRegistry, context: CONTEXT };
  const query = compileAnalysis(of, config, asked);
  const totals = compileAnalysisTotals(of, config, asked);
  const rows = (await source.aggregate(query)).rows as RecordData[];
  const view = projectAnalysis(of, config, rows, {
    kinds: builtinFieldKindRegistry,
    context: CONTEXT,
    ...(totals
      ? { totals: (await source.aggregate(totals)).rows as RecordData[] }
      : {}),
  });
  const cells = (alias: string) =>
    view.rows.map(row => analysisCellValue(row, alias));
  return {
    view,
    config,
    cells,
    asked: query.metrics.map(metric => metric.alias),
  };
}

const BAR: Partial<AnalysisViewConfig> = {
  layout: 'chart',
  chart: {
    type: 'bar',
    cartesian: {
      x: 'month',
      series: [{ metric: 'total' }, { metric: 'paid' }],
    },
  },
};
const card = (
  metric: string,
  headline?: 'whole',
): Partial<AnalysisViewConfig> => ({
  layout: 'chart',
  chart: {
    type: 'metric',
    metric: {
      metric,
      trend: { x: 'month', ...(headline ? { headline } : {}) },
    },
  },
});

/** What the reading table of a bar chart says of `total` and `paid`, by month. */
async function said(overrides: Partial<AnalysisViewConfig>) {
  const { view, config } = await ask({ ...BAR, ...overrides });
  const { result } = renderHook(() => ({
    messages: useViewMessages(undefined, 'en'),
    label: useValueLabel(view.columns),
    filled: useFilledNote(view.columns),
  }));
  const { rows } = readChart(view.chart!, config.chart, {
    ...result.current,
    column: alias => alias,
    locale: 'en',
  });
  return rows.map(([, total, paid]) => [total, paid]);
}

describe('a period the source fills', () => {
  it('without an amount in any of its orders has no number, and without an order is 0', async () => {
    const { cells } = await ask({});
    expect(cells('total')).toEqual([15, null, 0, 7, 20]);
    // September's order is not paid: a known 0 of paid orders.
    expect(cells('paid')).toEqual([15, null, 0, 0, 20]);
  });

  it('is drawn so on a bar chart, each 0 filled in', async () => {
    const { view } = await ask(BAR);
    const { points } = view.chart as CartesianData;
    expect(points.map(point => point.values.total)).toEqual([
      15,
      null,
      0,
      7,
      20,
    ]);
    expect(points.map(point => point.values.paid)).toEqual([
      15,
      null,
      0,
      0,
      20,
    ]);
    // Every 0 is one the kernel filled in, and none measured it.
    expect(points.map(point => point.filled)).toEqual([
      undefined,
      undefined,
      ['total', 'paid'],
      ['paid'],
      undefined,
    ]);
  });

  it('says that a month had no orders of a sum of every order alone', async () => {
    expect(await said({})).toEqual([
      ['15', '15'],
      ['—', '—'],
      ['0 (no records this month)', '0'],
      ['7', '0'],
      ['20', '20'],
    ]);
  });

  it('says it of a count of paid orders too, in a month the source answered no row for', async () => {
    const paid: AnalysisMetric = {
      ...COUNT,
      alias: 'paid',
      filter: PAID.filter,
    };
    const months = [{ ...MONTH, dense: false }];
    const none = '0 (no records this month)';
    expect(
      await said({
        groups: months,
        metrics: [{ ...COUNT, alias: 'total' }, paid],
      }),
    ).toEqual([
      ['2', '2'],
      ['2', '2'],
      [none, none],
      ['1', '0'],
      ['1', '1'],
    ]);
  });

  it('says it along a calendar part too, whose empty months the source lists', async () => {
    const rows = await said({
      groups: [
        {
          type: AggregationGroupType.DATE_PART,
          field: 'createdAt',
          alias: 'month',
          part: AggregationDatePart.MONTH_OF_YEAR,
          timeZone: 'UTC',
          dense: true,
        },
      ],
    });
    // August, then September with its unpaid order.
    expect(rows.slice(7, 9)).toEqual([
      ['0 (no records in this group)', '0'],
      ['7', '0'],
    ]);
  });

  it('is no measured value of a sum with a condition either: no average, no lowest', async () => {
    const line = (metric: string, statistic: 'average' | 'median') => ({
      axis: 'left' as const,
      metric,
      statistic,
    });
    const { view } = await ask({
      layout: 'chart',
      chart: {
        type: 'bar',
        cartesian: {
          ...BAR.chart!.cartesian!,
          extremes: true,
          referenceLines: [
            line('total', 'average'),
            line('paid', 'average'),
            line('paid', 'median'),
          ],
        },
      },
    });
    const { references, extremes } = view.chart as CartesianData;
    expect(references?.map(placed => placed.value)).toEqual([14, 17.5, 17.5]);
    expect(extremes).toEqual({
      total: { high: OCTOBER, low: SEPTEMBER },
      paid: { high: OCTOBER, low: JUNE },
    });
  });

  it.each([
    ['total', [15, null, 0, 7, 20], [AUGUST]],
    ['paid', [15, null, 0, 0, 20], [AUGUST, SEPTEMBER]],
  ])(
    'is drawn so on the trend of a card: %s',
    async (metric, values, filled) => {
      const { view } = await ask(card(metric));
      const trend = (view.chart as MetricCardData).trend ?? [];
      expect(trend.map(point => point.value)).toEqual(values);
      expect(
        trend.flatMap((point, at) => (point.filled === true ? [at] : [])),
      ).toEqual(filled);
    },
  );

  it.each<[string, Partial<NonNullable<DataViewDefinition['analysis']>>]>([
    ['at the limit of its metrics', { limits: { maxMetrics: 2 } }],
    ['of a source that offers no count', { count: false }],
    // Its answer holds no group of no records, so none is asked for (#10806).
    ['of a source that hides small groups', { hidesGroups: true }],
  ])(
    'has no number where nobody can say it had no orders: %s',
    async (_where, analysis) => {
      const { cells, asked } = await ask({}, ORDERS, definition(analysis));
      expect(asked).toEqual(['total', 'paid']);
      expect(cells('total')).toEqual([15, null, null, 7, 20]);
    },
  );

  it('asks for the counts there is room for, in the order of the metrics', async () => {
    const { cells, asked } = await ask(
      {},
      ORDERS,
      definition({ limits: { maxMetrics: 3 } }),
    );
    expect(asked).toEqual(['total', 'paid', 'total__records']);
    expect(cells('total')).toEqual([15, null, 0, 7, 20]);
    expect(cells('paid')).toEqual([15, null, null, null, 20]);
  });
});

describe('one count tells of every sum under its condition', () => {
  const again: AnalysisMetric = { ...TOTAL, alias: 'again' };

  it.each<[string, AnalysisViewConfig['metrics'], number, string[]]>([
    ['two sums of every order', [TOTAL, again], 3, ['total__records']],
    [
      'two under each of two conditions',
      [TOTAL, again, PAID, { ...PAID, alias: 'due' }],
      6,
      ['total__records', 'paid__records'],
    ],
    ['the question’s own', [COUNT, TOTAL, again], 3, []],
    [
      'the question’s own, under the same condition',
      [{ ...COUNT, filter: PAID.filter }, PAID, TOTAL],
      4,
      ['total__records'],
    ],
  ])('%s', async (_how, metrics, maxMetrics, hidden) => {
    const { cells, asked } = await ask(
      { metrics },
      ORDERS,
      definition({ limits: { maxMetrics } }),
    );
    expect(asked).toEqual([...metrics.map(metric => metric.alias), ...hidden]);
    for (const { alias } of metrics)
      expect([alias, cells(alias)[AUGUST]]).toEqual([alias, 0]);
    expect(cells('total')[JULY]).toBeNull();
  });
});

describe('a name the question gave one of its own', () => {
  /** One unpaid order, without an amount: no number, and no paid order. */
  const UNPAID = [
    { id: '1', createdAt: at(6), status: 'unpaid', amount: null },
  ];
  const COUNT_PAID: AnalysisMetric = {
    ...COUNT,
    alias: 'total__records',
    filter: PAID.filter,
  };

  it.each([2, 3])(
    'is no hidden count of a sum, nor read as one: a metric’s, at maxMetrics %i',
    async maxMetrics => {
      const { cells, asked } = await ask(
        { metrics: [TOTAL, COUNT_PAID] },
        UNPAID,
        definition({ limits: { maxMetrics } }),
      );
      expect(asked).toEqual(['total', 'total__records']);
      expect(cells('total')).toEqual([null]);
      expect(cells('total__records')).toEqual([0]);
    },
  );

  it('is no hidden count of a sum: a group’s', async () => {
    const { cells, asked } = await ask({
      groups: [{ ...MONTH, alias: 'total__records' }],
      sort: [{ alias: 'total__records', direction: SortDirection.ASC }],
    });
    expect(asked).toEqual(['total', 'paid', 'paid__records']);
    expect(cells('total__records')[JUNE]).toBe(Date.UTC(2026, 5, 1));
    // Nobody can say that August had no orders.
    expect(cells('total')).toEqual([15, null, null, 7, 20]);
  });
});

describe('the whole', () => {
  const WITHOUT = ORDERS.map(order => ({ ...order, amount: null }));

  it.each<[string, readonly RecordData[], unknown]>([
    ['has no number where none of its orders holds an amount', WITHOUT, null],
    ['is a known 0 where there are no orders', [], 0],
    ['is its sum', ORDERS, 42],
  ])('%s', async (_what, records, expected) => {
    // The totals row under a table, whatever its groups.
    for (const groups of [
      [MONTH],
      [{ type: AggregationGroupType.TERMS, field: 'status', alias: 'month' }],
    ] as AnalysisGroup[][]) {
      const { view } = await ask(
        { groups, table: { columns: [], totals: true } },
        records,
      );
      expect(analysisCellValue(view.totals!, 'total')).toBe(expected);
      expect(analysisCellValue(view.overall!, 'total')).toBe(expected);
    }
    // A card without a dimension, and one read as the whole of its trend.
    const alone = await ask(
      {
        groups: [],
        sort: [],
        layout: 'chart',
        chart: { type: 'metric', metric: { metric: 'total' } },
      },
      records,
    );
    expect((alone.view.chart as MetricCardData).value).toBe(expected);
    expect(alone.cells('total')).toEqual([expected]);
    const { view } = await ask(card('total', 'whole'), records);
    expect((view.chart as MetricCardData).value).toBe(expected);
    expect(analysisCellValue(view.overall!, 'total')).toBe(expected);
  });
});

it('a grouping by value reads no 0 off a fill its old type left behind', async () => {
  const leftover = {
    type: AggregationGroupType.TERMS,
    field: 'createdAt',
    alias: 'month',
    dense: true,
  } as unknown as AnalysisGroup;
  const { cells, asked } = await ask({ groups: [leftover] });
  expect(asked).toEqual(['total', 'paid']);
  expect(cells('total')).toEqual([15, null, 7, 20]);
});
