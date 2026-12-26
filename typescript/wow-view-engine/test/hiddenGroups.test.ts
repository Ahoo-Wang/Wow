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
 * A dataset policy's minimum group count leaves the groups of few records
 * out of the answer, and an empty one with them. The engine read the missing
 * group as one of no records and drew it as a known 0: a month of three
 * orders was a month of none (#10806). The descriptor says that groups may
 * be hidden (`analysis.hidesGroups`), and every reading of a missing group
 * then is that it is not known. Each case here is shaped twice from the same
 * rows, over a source that hides small groups and over one that hides none.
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
import { describe, expect, it } from 'vitest';
import { bucketChange } from '../src/analysis/bucketChange.js';
import { shapeChart, type ShapeContext } from '../src/analysis/chart.js';
import { absenceReader } from '../src/analysis/chartRows.js';
import { draftGap } from '../src/analysis/derived.js';
import { stageValue } from '../src/analysis/funnel.js';
import { cutPeriodBuckets } from '../src/analysis/timeAxis.js';
import { narrowDefinition } from '../src/capabilities/index.js';
import {
  builtinFieldKindRegistry,
  projectAnalysis,
  type AnalysisGroup,
  type AnalysisMetric,
  type AnalysisViewConfig,
  type CartesianData,
  type ChartData,
  type ChartSpec,
  type DerivedSeries,
  type FilterTree,
  type FunnelData,
  type HeatmapData,
  type MetricCardData,
  type RecordData,
  type ThemeRiverData,
} from '../src/index.js';
import { analysisConfig, namedOrdersDefinition } from './fixtures.js';
import { overNoRecords } from './fixtures/analysis.js';
import { describedField, ordersDescriptor } from './fixtures/descriptor.js';

const month = (n: number) => Date.UTC(2026, n - 1, 1);

const MONTH = {
  type: AggregationGroupType.DATE_HISTOGRAM,
  field: 'createdAt',
  alias: 'month',
  unit: AggregationDateUnit.MONTH,
  timeZone: 'UTC',
} satisfies AnalysisGroup;
const STATUS: AnalysisGroup = {
  type: AggregationGroupType.TERMS,
  field: 'status',
  alias: 'st',
};
const ORDERS: AnalysisMetric = {
  type: AggregationMetricType.COUNT,
  alias: 'orders',
};
const TOTAL: AnalysisMetric = {
  type: AggregationMetricType.NUMERIC,
  alias: 'total',
  function: AggregationFunction.SUM,
  expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
};

/** Orders by month: July's group did not come back, hidden or empty. */
const MONTHS: RecordData[] = [
  { month: month(5), orders: 12 },
  { month: month(6), orders: 9 },
  { month: month(8), orders: 7 },
  { month: month(9), orders: 11 },
];

const between = (from: string, to: string): FilterTree => ({
  op: 'and',
  children: [
    {
      field: 'createdAt',
      operator: FilterOperator.BETWEEN,
      value: { type: 'absolute', from, to },
    },
  ],
});

function byMonth(
  chart: ChartSpec,
  overrides: Partial<AnalysisViewConfig> = {},
): AnalysisViewConfig {
  return analysisConfig({
    groups: [MONTH],
    metrics: [ORDERS],
    layout: 'chart',
    chart,
    ...overrides,
  });
}

const cartesian = (
  type: ChartSpec['type'] = 'bar',
  slots: Partial<NonNullable<ChartSpec['cartesian']>> = {},
): ChartSpec => ({
  type,
  cartesian: { x: 'month', series: [{ metric: 'orders' }], ...slots },
});

/** `rows` shaped over a source that hides small groups, and over one that hides none. */
function shaped<T extends ChartData>(
  config: AnalysisViewConfig,
  rows: readonly RecordData[],
  context: ShapeContext = {},
  totals?: RecordData,
): { hidden: T; whole: T } {
  const over = (hidesGroups: boolean) =>
    shapeChart(config, rows, totals, {
      timeZone: 'UTC',
      ...context,
      hidesGroups,
    }) as T;
  return { hidden: over(true), whole: over(false) };
}

const values = (data: CartesianData, key = 'orders') =>
  data.points.map(point => point.values[key]);

describe('orders by month, where the answer lacks July', () => {
  it.each<ChartSpec['type']>(['bar', 'line', 'area'])(
    'leaves July empty on a %s chart, and writes 0 only where none is hidden',
    type => {
      const { hidden, whole } = shaped<CartesianData>(
        byMonth(cartesian(type)),
        MONTHS,
      );
      expect(hidden.points[2]).toEqual({
        x: month(7),
        values: { orders: null },
      });
      expect(hidden.hidesGroups).toBe(true);
      expect(whole.points[2]).toEqual({
        x: month(7),
        values: { orders: 0 },
        filled: ['orders'],
      });
      expect(whole).not.toHaveProperty('hidesGroups');
      // July keeps its place on the axis either way.
      for (const data of [hidden, whole]) {
        expect(data.points.map(point => point.x)).toEqual(
          [5, 6, 7, 8, 9].map(month),
        );
        expect(data.timeline).toBe(true);
      }
    },
  );

  it('compares August with nothing, where July is not known', () => {
    const { hidden, whole } = shaped<CartesianData>(
      byMonth(cartesian()),
      MONTHS,
    );
    expect(bucketChange(hidden, 'orders', 3)).toBeUndefined();
    expect(bucketChange(whole, 'orders', 3)).toEqual({ delta: 7, ratio: null });
    // June against May, both measured, is compared all the same.
    expect(bucketChange(hidden, 'orders', 1)).toEqual({
      delta: -3,
      ratio: -0.25,
    });
  });

  it('runs to the months asked about, and does not know the ends either', () => {
    const { hidden, whole } = shaped<CartesianData>(
      byMonth(cartesian(), { filter: between('2026-04-01', '2026-10-31') }),
      MONTHS,
      { now: new Date('2026-12-01T00:00:00Z') },
    );
    expect(hidden.points.map(point => point.x)).toEqual(
      [4, 5, 6, 7, 8, 9, 10].map(month),
    );
    expect(values(hidden)).toEqual([null, 12, 9, null, 7, 11, null]);
    expect(hidden.points.some(point => point.filled)).toBe(false);
    expect(values(whole)).toEqual([0, 12, 9, 0, 7, 11, 0]);
  });

  it('places July itself where the source was asked to fill it in', () => {
    const dense = byMonth(cartesian(), {
      groups: [{ ...MONTH, dense: true }],
      metrics: [ORDERS, TOTAL],
    });
    // The source drops the month it filled with the ones it hides.
    const { hidden } = shaped<CartesianData>(dense, MONTHS);
    expect(hidden.points.map(point => point.x)).toEqual(
      [5, 6, 7, 8, 9].map(month),
    );
    expect(values(hidden)).toEqual([12, 9, null, 7, 11]);
    expect(hidden.points[2]).not.toHaveProperty('filled');
    // One that hides none answers it over no records, a known 0.
    const { whole } = shaped<CartesianData>(
      { ...dense, chart: cartesian('bar', { series: [{ metric: 'total' }] }) },
      [
        { month: month(6), orders: 9, total: 90 },
        overNoRecords({ month: month(7), orders: 0 }, 'total'),
      ],
    );
    expect(whole.points[1].values.total).toBe(0);
  });
});

describe('a group the rows lack, by what it stands on', () => {
  it('is a combination of a split', () => {
    const { hidden, whole } = shaped<CartesianData>(
      byMonth(cartesian('bar', { splitBy: 'st' }), {
        groups: [MONTH, STATUS],
      }),
      [
        { month: month(5), st: 'open', orders: 4 },
        { month: month(5), st: 'paid', orders: 6 },
        { month: month(6), st: 'open', orders: 5 },
      ],
    );
    expect(hidden.points[1]).toEqual({
      x: month(6),
      values: { open: 5, paid: null },
    });
    expect(whole.points[1]).toEqual({
      x: month(6),
      values: { open: 5, paid: 0 },
      filled: ['paid'],
    });
  });

  it('is a day of the week', () => {
    const { hidden, whole } = shaped<CartesianData>(
      byMonth(cartesian('bar', { x: 'weekday' }), {
        groups: [
          {
            type: AggregationGroupType.DATE_PART,
            field: 'createdAt',
            alias: 'weekday',
            part: AggregationDatePart.DAY_OF_WEEK,
            dense: true,
          },
        ],
      }),
      [1, 2, 4, 5, 6].map(weekday => ({ weekday, orders: weekday * 10 })),
    );
    expect(values(hidden)).toEqual([10, 20, null, 40, 50, 60, null]);
    expect(values(whole)).toEqual([10, 20, 0, 40, 50, 60, 0]);
    expect(hidden.cycle).toBe(true);
  });

  it('is a cell of a heatmap, which claims nothing in either', () => {
    const { hidden, whole } = shaped<HeatmapData>(
      byMonth(
        { type: 'heatmap', heatmap: { x: 'month', y: 'st', value: 'orders' } },
        { groups: [MONTH, STATUS] },
      ),
      [
        { month: month(5), st: 'open', orders: 4 },
        { month: month(7), st: 'open', orders: 5 },
      ],
    );
    expect(hidden.cells).toEqual([[4, null, 5]]);
    expect(whole.cells).toEqual(hidden.cells);
  });

  it('is a stage of a funnel, which then converts nothing', () => {
    const { hidden, whole } = shaped<FunnelData>(
      byMonth(
        {
          type: 'funnel',
          funnel: {
            stages: {
              from: 'group',
              category: 'st',
              value: 'orders',
              order: ['open', 'paid', 'shipped'],
            },
          },
        },
        { groups: [STATUS] },
      ),
      [
        { st: 'open', orders: 20 },
        { st: 'shipped', orders: 5 },
      ],
    );
    expect(hidden.stages.map(stageValue)).toEqual([20, null, 5]);
    expect(hidden.stages[1]).toMatchObject({ unmeasured: true });
    expect(hidden.stages[1]).not.toHaveProperty('conversion');
    expect(hidden).not.toHaveProperty('largestDrop');
    expect(whole.stages.map(stageValue)).toEqual([20, 0, 5]);
    expect(whole.largestDrop).toBe(1);
  });

  it('is the one row of an ungrouped question', () => {
    const { hidden, whole } = shaped<FunnelData>(
      byMonth(
        {
          type: 'funnel',
          funnel: {
            stages: {
              from: 'metrics',
              items: [{ metric: 'orders' }, { metric: 'total' }],
            },
          },
        },
        { groups: [], metrics: [ORDERS, TOTAL] },
      ),
      [],
    );
    expect(hidden.stages.map(stageValue)).toEqual([null, null]);
    expect(whole.stages.map(stageValue)).toEqual([0, 0]);
  });

  it('is a point of a theme river, drawn at 0 and said to be a guess', () => {
    const { hidden, whole } = shaped<ThemeRiverData>(
      byMonth(
        {
          type: 'themeRiver',
          themeRiver: { x: 'month', splitBy: 'st', value: 'orders' },
        },
        { groups: [MONTH, STATUS] },
      ),
      [
        { month: month(5), st: 'open', orders: 4 },
        { month: month(5), st: 'paid', orders: 2 },
        { month: month(6), st: 'open', orders: 5 },
      ],
    );
    expect(hidden.values).toEqual([
      [4, 2],
      [5, 0],
    ]);
    expect(hidden.uncertain).toBe(1);
    expect(hidden.guessed).toEqual([
      [false, false],
      [false, true],
    ]);
    expect(whole.uncertain).toBe(0);
    expect(whole).not.toHaveProperty('guessed');
  });

  it('is told by one reader, whatever the limit says', () => {
    const config = byMonth(cartesian());
    expect(absenceReader(config, MONTHS, false)({ month: month(7) })).toBe(
      true,
    );
    expect(absenceReader(config, MONTHS, true)({ month: month(7) })).toBe(
      false,
    );
    // Rows that fill the limit, July before the last of them.
    const cut = byMonth(cartesian(), {
      limit: MONTHS.length,
      sort: [{ alias: 'month', direction: SortDirection.ASC }],
    });
    expect(absenceReader(cut, MONTHS, false)({ month: month(7) })).toBe(true);
    expect(absenceReader(cut, MONTHS, true)({ month: month(7) })).toBe(false);
  });
});

describe('a metric card over the months', () => {
  const card = (headline?: 'whole', dense?: boolean) =>
    byMonth(
      {
        type: 'metric',
        metric: {
          metric: 'orders',
          trend: { x: 'month', ...(headline ? { headline } : {}) },
        },
      },
      {
        filter: between('2026-05-01', '2026-09-30'),
        ...(dense ? { groups: [{ ...MONTH, dense }] } : {}),
      },
    );
  const NOW = { now: new Date('2026-10-05T00:00:00Z') };
  /** Neither July nor September came back. */
  const ROWS = MONTHS.slice(0, 3);

  it.each([undefined, true])(
    'has no number for a last month that may be hidden (dense: %s)',
    dense => {
      const { hidden } = shaped<MetricCardData>(
        card(undefined, dense),
        ROWS,
        NOW,
      );
      expect(hidden.value).toBeNull();
      // September, not August read as the latest month there is.
      expect(hidden.period).toMatchObject({
        at: month(9),
        previous: { at: month(8), value: 7 },
        change: null,
      });
      expect(hidden.trend).toEqual([
        { x: month(5), value: 12 },
        { x: month(6), value: 9 },
        { x: month(7), value: null },
        { x: month(8), value: 7 },
        { x: month(9), value: null },
      ]);
    },
  );

  it('is a month with no orders over a source that hides none', () => {
    const { whole } = shaped<MetricCardData>(card(), ROWS, NOW);
    expect(whole.value).toBe(0);
    expect(whole.period?.change).toEqual({ delta: -7, ratio: -1 });
    expect(whole.trend?.[2]).toEqual({ x: month(7), value: 0, filled: true });
  });

  it('adds the months up to no whole, and takes the total the source gave', () => {
    const summed = shaped<MetricCardData>(card('whole'), ROWS, NOW);
    expect(summed.hidden).toMatchObject({ value: null, wholeUnknown: true });
    expect(summed.whole.value).toBe(28);
    expect(summed.whole).not.toHaveProperty('wholeUnknown');
    const { hidden } = shaped<MetricCardData>(card('whole'), ROWS, NOW, {
      orders: 31,
    });
    expect(hidden.value).toBe(31);
    expect(hidden).not.toHaveProperty('wholeUnknown');
  });
});

/**
 * With no lower bound the axis ran between the months that came back: a
 * hidden latest month was not on it, and the month before read as the latest.
 */
describe('the latest month hidden, and no date the question starts at', () => {
  const NOW = { now: new Date('2026-10-05T00:00:00Z') };
  /** Neither July nor September came back, nor October so far. */
  const ROWS = MONTHS.slice(0, 3);
  const CARD: ChartSpec = {
    type: 'metric',
    metric: { metric: 'orders', trend: { x: 'month' } },
  };
  const until = (day: string): FilterTree => ({
    op: 'and',
    children: [
      {
        field: 'createdAt',
        operator: FilterOperator.LTE,
        value: { type: 'absolute', from: day },
      },
    ],
  });
  const months = (data: CartesianData) => data.points.map(point => point.x);
  const LATEST_FIRST = {
    limit: ROWS.length,
    sort: [{ alias: 'month', direction: SortDirection.DESC }],
  };

  it('runs a chart to now, each month there not known', () => {
    const { hidden, whole } = shaped<CartesianData>(
      byMonth(cartesian()),
      ROWS,
      NOW,
    );
    expect(months(hidden)).toEqual([5, 6, 7, 8, 9, 10].map(month));
    expect(values(hidden)).toEqual([12, 9, null, 7, null, null]);
    // Where the question starts nothing says, so no month before May is drawn.
    expect(months(whole)).toEqual([5, 6, 7, 8].map(month));
  });

  it.each([
    ['whole', {}],
    ['cut to the latest months', LATEST_FIRST],
  ])('reads a card as the hidden month, the result %s', (_, overrides) => {
    const { hidden, whole } = shaped<MetricCardData>(
      byMonth(CARD, overrides),
      ROWS,
      { ...NOW, cutShort: 'limit' in overrides },
    );
    expect(hidden.value).toBeNull();
    expect(hidden.period).toMatchObject({
      at: month(9),
      previous: { at: month(8), value: 7 },
      change: null,
    });
    expect(hidden.trend?.map(point => point.x)).toEqual(
      [5, 6, 7, 8, 9, 10].map(month),
    );
    expect(whole.value).toBe(7);
    expect(whole.period?.at).toBe(month(8));
  });

  it('stops at the last month that came back where the limit cut there', () => {
    const { hidden } = shaped<CartesianData>(
      byMonth(cartesian(), {
        limit: ROWS.length,
        sort: [{ alias: 'month', direction: SortDirection.ASC }],
      }),
      ROWS,
      NOW,
    );
    expect(months(hidden)).toEqual([5, 6, 7, 8].map(month));
  });

  it('stops where the question ends, and marks the month it ends in', () => {
    const { hidden, whole } = shaped<CartesianData>(
      byMonth(cartesian(), { filter: until('2026-09-15') }),
      ROWS,
      NOW,
    );
    expect(months(hidden)).toEqual([5, 6, 7, 8, 9].map(month));
    expect(months(whole)).toEqual([5, 6, 7, 8].map(month));
    const cutAt = (hidesGroups: boolean) =>
      cutPeriodBuckets(
        byMonth(cartesian(), { filter: until('2026-09-15') }),
        'month',
        ROWS.map(row => row.month),
        ROWS.length,
        'UTC',
        NOW.now,
        hidesGroups,
      );
    expect(cutAt(true)).toEqual([month(9)]);
    expect(cutAt(false)).toEqual([]);
  });

  it('is the month under way alone where no month came back', () => {
    const chart = shaped<CartesianData>(byMonth(cartesian()), [], NOW);
    expect(months(chart.hidden)).toEqual([month(10)]);
    expect(months(chart.whole)).toEqual([]);
    const card = shaped<MetricCardData>(byMonth(CARD), [], NOW);
    expect(card.hidden.value).toBeNull();
    expect(card.hidden.trend).toEqual([{ x: month(10), value: null }]);
    expect(card.whole.trend).toEqual([]);
  });

  it('keeps its column, or its row, on a heatmap', () => {
    const rows = [
      { month: month(7), st: 'open', orders: 4 },
      { month: month(8), st: 'open', orders: 5 },
    ];
    const over = (heatmap: NonNullable<ChartSpec['heatmap']>) =>
      shaped<HeatmapData>(
        byMonth({ type: 'heatmap', heatmap }, { groups: [MONTH, STATUS] }),
        rows,
        NOW,
      );
    const across = over({ x: 'month', y: 'st', value: 'orders' });
    expect(across.hidden.xs).toEqual([7, 8, 9, 10].map(month));
    expect(across.hidden.cells).toEqual([[4, 5, null, null]]);
    expect(across.whole.xs).toEqual([7, 8].map(month));
    const down = over({ x: 'st', y: 'month', value: 'orders' });
    expect(down.hidden.ys).toEqual([7, 8, 9, 10].map(month));
    expect(down.whole.ys).toEqual([7, 8].map(month));
  });
});

describe('a line computed over the months', () => {
  const LINES: DerivedSeries[] = [
    { kind: 'cumulative', metric: 'orders' },
    { kind: 'cumulative-share', metric: 'orders' },
    { kind: 'trend', metric: 'orders' },
    { kind: 'moving-average', metric: 'orders', window: 2 },
  ];
  const lines = byMonth(cartesian('line', { derived: LINES }));
  const kinds = (data: CartesianData) => data.derived?.map(line => line.kind);
  const reasons = (data: CartesianData) =>
    data.gaps?.map(({ kind, gap }) => [kind, gap]);

  it('is not drawn where it adds up every month, and is where it reads those there', () => {
    const { hidden, whole } = shaped<CartesianData>(lines, [
      { month: month(5), orders: 12 },
      { month: month(6), orders: 9 },
      { month: month(7), orders: 7 },
    ]);
    // Every month between is there, but one before or after may be hidden.
    expect(kinds(hidden)).toEqual(['trend', 'moving-average']);
    expect(reasons(hidden)).toEqual([
      ['cumulative', 'hidden'],
      ['cumulative-share', 'hidden'],
    ]);
    expect(kinds(whole)).toEqual(LINES.map(line => line.kind));
    expect(whole).not.toHaveProperty('gaps');
  });

  it('is not drawn across a month that is not known', () => {
    const { hidden, whole } = shaped<CartesianData>(lines, MONTHS);
    expect(hidden).not.toHaveProperty('derived');
    expect(reasons(hidden)).toEqual([
      ['cumulative', 'hidden'],
      ['cumulative-share', 'hidden'],
      ['trend', 'holes'],
      ['moving-average', 'holes'],
    ]);
    expect(kinds(whole)).toEqual(LINES.map(line => line.kind));
  });

  it('is refused before it is asked for, for the same reason', () => {
    const config = byMonth(cartesian('line'));
    const { hidden, whole } = shaped<CartesianData>(config, MONTHS);
    const line = LINES[0];
    expect(draftGap(config, hidden, line, false, [])).toBe('hidden');
    expect(draftGap(config, whole, line, false, [])).toBeUndefined();
  });

  it('says first what the reader can change: a result cut short', () => {
    const { hidden } = shaped<CartesianData>(lines, MONTHS, { cutShort: true });
    expect(reasons(hidden)?.[0]).toEqual(['cumulative', 'cut-short']);
  });

  it('is no Pareto over categories, some of which may be hidden', () => {
    const { hidden, whole } = shaped<CartesianData>(
      byMonth(
        cartesian('bar', {
          x: 'st',
          derived: [{ kind: 'cumulative-share', metric: 'orders' }],
        }),
        {
          groups: [STATUS],
          sort: [{ alias: 'orders', direction: SortDirection.DESC }],
        },
      ),
      [
        { st: 'open', orders: 6 },
        { st: 'paid', orders: 2 },
      ],
    );
    expect(reasons(hidden)).toEqual([['cumulative-share', 'hidden']]);
    expect(whole.derived?.[0].values).toEqual([0.75, 1]);
  });
});

describe('from the descriptor to the chart', () => {
  /** The orders definition as a source narrows it that says `hidesGroups`. */
  function definition(hidesGroups?: boolean) {
    const base = ordersDescriptor();
    const declared = namedOrdersDefinition();
    return narrowDefinition(
      declared,
      {
        ...base,
        fields: declared.fields.map(field => describedField(field.name)),
        elements: [],
        analysis: {
          ...base.analysis,
          ...(hidesGroups === undefined ? {} : { hidesGroups }),
        },
      },
      builtinFieldKindRegistry,
    ).definition;
  }
  const context = { timeZone: 'UTC', now: new Date('2026-12-01T00:00:00Z') };

  it('draws the month not known, and says on the result that groups may be hidden', () => {
    const view = projectAnalysis(
      definition(true),
      byMonth(cartesian()),
      MONTHS,
      { context },
    );
    expect(view.hidesGroups).toBe(true);
    expect((view.chart as CartesianData).points[2]).toEqual({
      x: month(7),
      values: { orders: null },
    });
  });

  it.each([undefined, false])(
    'draws a known 0 where the descriptor hides none (%s)',
    hidesGroups => {
      const view = projectAnalysis(
        definition(hidesGroups),
        byMonth(cartesian()),
        MONTHS,
        { context },
      );
      expect(view).not.toHaveProperty('hidesGroups');
      expect((view.chart as CartesianData).points[2]).toEqual({
        x: month(7),
        values: { orders: 0 },
        filled: ['orders'],
      });
    },
  );

  it('marks a month cut short on the axis the chart runs, one asked to be filled in too', () => {
    const config = byMonth(cartesian(), {
      groups: [{ ...MONTH, dense: true }],
      filter: between('2026-04-15', '2026-09-30'),
    });
    const view = projectAnalysis(definition(true), config, MONTHS, { context });
    expect((view.chart as CartesianData).points[0]).toEqual({
      x: month(4),
      values: { orders: null },
    });
    expect(view.columns[0].cutPeriods).toEqual([month(4)]);
  });
});
