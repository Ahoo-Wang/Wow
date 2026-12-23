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
 * A histogram the source filled itself (`dense`) holds three nulls that read
 * apart (#7900). Wow answers a bucket it cut with no records with counts 0
 * and value metrics null (`EmptyAggregationValues`): a sum is a known 0
 * there, and the count asked beside it says so. It answers a sum null too
 * over records that hold no value, whose count is above 0 (#10469). And the
 * projection writes null itself for a metric out of the question's dates
 * and for a sum of several currencies (`withProjectedNulls`). Those two are
 * a bucket with records nobody measured, which is no number. One reader
 * tells them apart (`answeredEmpty`).
 *
 * The table runs every family of `FAMILY_RULES` over a lone dense date
 * axis, each null in each metric position in turn. A family that cannot
 * stand on one says why: a dense group stands alone
 * (`analysis.group.dense-not-alone`). The projection writing those nulls
 * is test/chartUnmeasuredProjected.test.ts.
 */

import {
  AggregationDatePart,
  AggregationDateUnit,
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  FilterOperator,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it } from 'vitest';
import {
  type AnalysisGroup,
  type AnalysisMetric,
  type ChartData,
  type ChartSpec,
  type RecordData,
} from '../src/index.js';
import type { ChartFamily } from '../src/model/chart.js';
import { shapeChart } from '../src/analysis/chart.js';
import { withProjectedNulls } from '../src/analysis/chartRows.js';
import { FAMILY_RULES } from '../src/analysis/familyRules.js';
import { stepValue } from '../src/analysis/waterfall.js';
import { analysisConfig } from './fixtures.js';
import { overNoRecords } from './fixtures/analysis.js';

const DENSE_DAY: AnalysisGroup = {
  type: AggregationGroupType.DATE_HISTOGRAM,
  field: 'createdAt',
  alias: 'day',
  unit: AggregationDateUnit.DAY,
  timeZone: 'UTC',
  dense: true,
};

/** A sum under a condition of its own: one may read no records where another does. */
const sum = (alias: string): AnalysisMetric => ({
  type: AggregationMetricType.NUMERIC,
  alias,
  function: AggregationFunction.SUM,
  expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
  filter: {
    op: 'and',
    children: [{ field: 'status', operator: FilterOperator.EQ, value: alias }],
  },
});

const D1 = '2026-01-01T00:00:00.000Z';
const D2 = '2026-01-02T00:00:00.000Z';
const D3 = '2026-01-03T00:00:00.000Z';

type Data<T extends ChartData['type']> = Extract<ChartData, { type: T }>;

interface Case {
  name: string;
  chart: ChartSpec;
  /** Every metric alias the spec reads, each a sum; each is nulled in turn. */
  metrics: string[];
  /** Three buckets, every one measured. */
  rows: RecordData[];
  /** The bucket nulled: the first unless said. */
  at?: number;
  /** The numbers the chart gives that bucket's cell for `alias`. */
  numbers(data: ChartData, alias: string): unknown[];
  /** Whether the chart names that cell's number filled, where it does. */
  filled?(data: ChartData, alias: string): boolean;
  /** How many buckets the chart says it left out, where it counts them. */
  told?(data: ChartData): number | undefined;
  /**
   * The numbers the cell gives when the source answered it empty: its known
   * 0 (and what follows from it), or nothing where the family has no mark
   * for it (`LEFT_OUT`).
   */
  empty: readonly number[];
}

const numeric = (values: unknown[]) =>
  values.filter(value => typeof value === 'number');

const first = <T extends { x?: unknown }>(items: readonly T[]) =>
  items.find(item => item.x === D1);

/**
 * No mark for a bucket the source answered empty. A boxplot's and a
 * candle's numbers never add (validation holds them to five numbers and to
 * OHLC), so over no records they have none, and left out is right. A
 * treemap's and a pie's known 0 has no area: left out as not above zero,
 * not as a group without a number (past the table; a pie since #9933).
 */
const LEFT_OUT: readonly number[] = [];

const CASES: { readonly [F in ChartFamily]: readonly Case[] | string } = {
  cartesian: [
    {
      name: 'a line of two series',
      chart: {
        type: 'line',
        cartesian: { x: 'day', series: [{ metric: 'a' }, { metric: 'b' }] },
      },
      metrics: ['a', 'b'],
      rows: [
        { day: D1, a: 3, b: 4 },
        { day: D2, a: 5, b: 6 },
        { day: D3, a: 7, b: 8 },
      ],
      numbers: (data, alias) =>
        numeric([first((data as Data<'cartesian'>).points)?.values[alias]]),
      filled: (data, alias) =>
        first((data as Data<'cartesian'>).points)?.filled?.includes(alias) ===
        true,
      empty: [0],
    },
  ],
  pie: [
    {
      name: 'a slice',
      chart: { type: 'pie', pie: { category: 'day', value: 'a' } },
      metrics: ['a'],
      rows: [
        { day: D1, a: 3 },
        { day: D2, a: 5 },
        { day: D3, a: 7 },
      ],
      numbers: data =>
        (data as Data<'pie'>).slices
          .filter(slice => slice.category === D1)
          .map(slice => slice.value),
      // Left out either way: a known 0 as not above zero (#9933), a null
      // as no number.
      told: data =>
        ((data as Data<'pie'>).omitted ?? 0) +
        ((data as Data<'pie'>).notAboveZero ?? 0),
      empty: LEFT_OUT,
    },
  ],
  heatmap: 'two axes are two groups',
  scatter: [
    {
      name: 'a point, by x, y and size',
      chart: {
        type: 'scatter',
        scatter: { category: 'day', x: 'a', y: 'b', size: 'c' },
      },
      metrics: ['a', 'b', 'c'],
      rows: [
        { day: D1, a: 3, b: 4, c: 5 },
        { day: D2, a: 6, b: 7, c: 8 },
        { day: D3, a: 9, b: 10, c: 11 },
      ],
      numbers: (data, alias) => {
        const point = (data as Data<'scatter'>).points.find(
          entry => entry.category === D1,
        );
        const at = { a: 'x', b: 'y', c: 'size' } as const;
        return numeric([point?.[at[alias as keyof typeof at]]]);
      },
      told: data => (data as Data<'scatter'>).omitted,
      empty: [0],
    },
  ],
  funnel:
    'stages from metrics take no group, and stages from a group take a TERMS one',
  metric: [
    {
      name: 'the card’s last period and its change',
      chart: { type: 'metric', metric: { metric: 'a', trend: { x: 'day' } } },
      metrics: ['a'],
      rows: [
        { day: D1, a: 3 },
        { day: D2, a: 5 },
        { day: D3, a: 7 },
      ],
      at: 2,
      numbers: data => {
        const card = data as Data<'metric'>;
        return numeric([card.value, card.period?.change?.delta]);
      },
      empty: [0, -5],
    },
    {
      name: 'the card’s whole, with no totals row',
      chart: {
        type: 'metric',
        metric: { metric: 'a', trend: { x: 'day', headline: 'whole' } },
      },
      metrics: ['a'],
      rows: [
        { day: D1, a: 4 },
        { day: D2, a: 2 },
        { day: D3, a: 6 },
      ],
      at: 1,
      numbers: data => numeric([(data as Data<'metric'>).value]),
      empty: [10],
    },
    {
      name: 'a point of the card’s trend',
      chart: { type: 'metric', metric: { metric: 'a', trend: { x: 'day' } } },
      metrics: ['a'],
      rows: [
        { day: D1, a: 3 },
        { day: D2, a: 5 },
        { day: D3, a: 7 },
      ],
      numbers: data =>
        numeric([first((data as Data<'metric'>).trend ?? [])?.value]),
      filled: data =>
        first((data as Data<'metric'>).trend ?? [])?.filled === true,
      empty: [0],
    },
  ],
  waterfall: [
    {
      name: 'a step',
      chart: { type: 'waterfall', waterfall: { x: 'day', value: 'a' } },
      metrics: ['a'],
      rows: [
        { day: D1, a: 3 },
        { day: D2, a: 5 },
        { day: D3, a: 7 },
      ],
      numbers: data =>
        numeric([first((data as Data<'waterfall'>).steps)].map(stepOf)),
      empty: [0],
    },
  ],
  treemap: [
    {
      name: 'a tile',
      chart: { type: 'treemap', treemap: { category: 'day', value: 'a' } },
      metrics: ['a'],
      rows: [
        { day: D1, a: 3 },
        { day: D2, a: 5 },
        { day: D3, a: 7 },
      ],
      numbers: data =>
        (data as Data<'treemap'>).tiles
          .filter(tile => tile.group === D1)
          .map(tile => tile.value),
      told: data => (data as Data<'treemap'>).omitted,
      empty: LEFT_OUT,
    },
  ],
  boxplot: [
    {
      name: 'a box, each of its five numbers',
      chart: {
        type: 'boxplot',
        boxplot: {
          category: 'day',
          low: 'a',
          q1: 'b',
          median: 'c',
          q3: 'd',
          high: 'e',
        },
      },
      metrics: ['a', 'b', 'c', 'd', 'e'],
      rows: [
        { day: D1, a: 1, b: 2, c: 3, d: 4, e: 5 },
        { day: D2, a: 2, b: 3, c: 4, d: 5, e: 6 },
        { day: D3, a: 3, b: 4, c: 5, d: 6, e: 7 },
      ],
      numbers: data =>
        (data as Data<'boxplot'>).boxes
          .filter(box => box.group === D1)
          .flatMap(box => [box.low, box.q1, box.median, box.q3, box.high]),
      told: data => (data as Data<'boxplot'>).omitted,
      empty: LEFT_OUT,
    },
  ],
  candlestick: [
    {
      name: 'a candle, each of its four numbers',
      chart: {
        type: 'candlestick',
        candlestick: { x: 'day', open: 'a', high: 'b', low: 'c', close: 'd' },
      },
      metrics: ['a', 'b', 'c', 'd'],
      rows: [
        { day: D1, a: 2, b: 4, c: 1, d: 3 },
        { day: D2, a: 3, b: 5, c: 2, d: 4 },
        { day: D3, a: 4, b: 6, c: 3, d: 5 },
      ],
      numbers: data =>
        (data as Data<'candlestick'>).candles
          .filter(candle => candle.x === D1)
          .flatMap(candle => [
            candle.open,
            candle.high,
            candle.low,
            candle.close,
          ]),
      told: data => (data as Data<'candlestick'>).omitted,
      empty: LEFT_OUT,
    },
  ],
  gauge: 'a gauge takes no group',
  radar: [
    {
      name: 'a shape, on each of its axes',
      chart: {
        type: 'radar',
        radar: { category: 'day', metrics: ['a', 'b', 'c'] },
      },
      metrics: ['a', 'b', 'c'],
      rows: [
        { day: D1, a: 1, b: 2, c: 3 },
        { day: D2, a: 4, b: 5, c: 6 },
        { day: D3, a: 7, b: 8, c: 9 },
      ],
      numbers: (data, alias) =>
        (data as Data<'radar'>).profiles
          .filter(profile => profile.group === D1)
          .map(profile => profile.values[['a', 'b', 'c'].indexOf(alias)]),
      empty: [0],
    },
  ],
  parallel: [
    {
      name: 'a line, on each of its axes',
      chart: {
        type: 'parallel',
        parallel: { category: 'day', metrics: ['a', 'b', 'c'] },
      },
      metrics: ['a', 'b', 'c'],
      rows: [
        { day: D1, a: 1, b: 2, c: 3 },
        { day: D2, a: 4, b: 5, c: 6 },
        { day: D3, a: 7, b: 8, c: 9 },
      ],
      numbers: (data, alias) =>
        (data as Data<'parallel'>).profiles
          .filter(profile => profile.group === D1)
          .map(profile => profile.values[['a', 'b', 'c'].indexOf(alias)]),
      told: data => (data as Data<'parallel'>).omitted,
      empty: [0],
    },
  ],
  sunburst: 'two levels at least are two groups',
  tree: 'two levels at least are two groups',
  sankey: 'two levels at least are two groups',
  calendar: [
    {
      name: 'a day',
      chart: { type: 'calendar', calendar: { date: 'day', value: 'a' } },
      metrics: ['a'],
      rows: [
        { day: D1, a: 3 },
        { day: D2, a: 5 },
        { day: D3, a: 7 },
      ],
      numbers: data =>
        (data as Data<'calendar'>).days
          .filter(day => day.at === D1)
          .map(day => day.value),
      empty: [0],
    },
  ],
  themeRiver: 'a time and a split are two groups',
  map: 'its regions are a TERMS group',
};

function stepOf(step: Data<'waterfall'>['steps'][number] | undefined) {
  return step && stepValue(step);
}

const shape = (entry: Case, rows: RecordData[]) =>
  shapeChart(
    analysisConfig({
      groups: [DENSE_DAY],
      metrics: entry.metrics.map(sum) as [AnalysisMetric, ...AnalysisMetric[]],
      sort: [],
      chart: entry.chart,
    }),
    rows,
    undefined,
    { timeZone: 'UTC' },
  );

const rowsOfTheTable = (Object.keys(FAMILY_RULES) as ChartFamily[]).flatMap(
  family => {
    const cases = CASES[family];
    return typeof cases === 'string'
      ? []
      : cases.flatMap(entry =>
          entry.metrics.map(alias => [family, entry.name, alias, entry]),
        );
  },
) as [ChartFamily, string, string, Case][];

/** `entry`'s rows with `alias` nulled in its bucket, as `write` nulls it. */
const nulled = (
  entry: Case,
  alias: string,
  write: (row: RecordData) => RecordData,
) => {
  // The cell has its number while it is measured, so the questions below
  // are never asked of a cell the chart had no place for.
  const measured = shape(entry, entry.rows);
  expect(entry.numbers(measured!, alias).length).toBeGreaterThan(0);
  const data = shape(
    entry,
    entry.rows.map((row, at) => (at === (entry.at ?? 0) ? write(row) : row)),
  );
  expect(data).toBeDefined();
  return data!;
};

describe('a bucket the source filled, in every family', () => {
  it('has a row, or why it cannot, for every family the kernel shapes', () => {
    expect(Object.keys(CASES).sort()).toEqual(Object.keys(FAMILY_RULES).sort());
  });

  it.each(rowsOfTheTable)(
    '%s, %s: the source’s empty bucket in %s is its known 0',
    (_family, _name, alias, entry) => {
      const data = nulled(entry, alias, row => overNoRecords(row, alias));
      expect(entry.numbers(data, alias)).toEqual(entry.empty);
      const zero = entry.empty.length > 0;
      if (entry.filled) expect(entry.filled(data, alias)).toBe(zero);
      if (entry.told) expect(entry.told(data) ?? 0).toBe(zero ? 0 : 1);
    },
  );

  describe.each<[string, (row: RecordData, alias: string) => RecordData]>([
    ['the projection wrote', (row, alias) => withProjectedNulls(row, [alias])],
    [
      'the source answered over records that hold no value',
      (row, alias) => ({ ...row, [alias]: null, [`${alias}__records`]: 2 }),
    ],
    ['with no count beside it', (row, alias) => ({ ...row, [alias]: null })],
  ])('a null %s', (_null, write) => {
    it.each(rowsOfTheTable)(
      '%s, %s: gives no number in %s',
      (_family, _name, alias, entry) => {
        const data = nulled(entry, alias, row => write(row, alias));
        expect(entry.numbers(data, alias)).toEqual([]);
        if (entry.filled) expect(entry.filled(data, alias)).toBe(false);
        if (entry.told) expect(entry.told(data)).toBe(1);
      },
    );
  });
});

describe('a bucket the source filled, past the table', () => {
  const rows = [
    { day: D1, a: 4, n: 2 },
    { day: D2, a: null, n: 0 },
  ];

  it('is no treemap tile, left out as not above zero rather than unmeasured', () => {
    const treemap = (second: RecordData) =>
      shapeChart(
        analysisConfig({
          groups: [DENSE_DAY],
          metrics: [sum('a')],
          sort: [],
          chart: { type: 'treemap', treemap: { category: 'day', value: 'a' } },
        }),
        [{ day: D1, a: 4 }, second],
        undefined,
        { timeZone: 'UTC' },
      ) as Data<'treemap'>;
    const empty = treemap(overNoRecords({ day: D2 }, 'a'));
    expect([empty.tiles.length, empty.omitted, empty.unmeasured]).toEqual([
      1,
      1,
      undefined,
    ]);
    const nobody = treemap(withProjectedNulls({ day: D2, a: 3 }, ['a']));
    expect([nobody.omitted, nobody.unmeasured]).toEqual([1, 1]);
  });

  it('is still no number where the metric does not add up', () => {
    const average = {
      ...sum('a'),
      function: AggregationFunction.AVG,
    } as AnalysisMetric;
    const config = analysisConfig({
      groups: [DENSE_DAY],
      metrics: [average],
      sort: [],
      chart: { type: 'pie', pie: { category: 'day', value: 'a' } },
    });
    expect(shapeChart(config, rows, undefined, { timeZone: 'UTC' })).toEqual({
      type: 'pie',
      slices: [{ category: D1, value: 4 }],
      omitted: 1,
    });
  });

  it('is still no mark on a calendar, radar, parallel chart or treemap over an average', () => {
    const avg = { ...sum('a'), function: AggregationFunction.AVG };
    const shaped = <T extends ChartData['type']>(chart: ChartSpec) =>
      shapeChart(
        analysisConfig({
          groups: [DENSE_DAY],
          metrics: [avg],
          sort: [],
          chart,
        }),
        rows,
        undefined,
        { timeZone: 'UTC' },
      ) as Data<T>;
    const profile = { category: 'day', metrics: ['a'] };
    expect([
      shaped<'calendar'>({
        type: 'calendar',
        calendar: { date: 'day', value: 'a' },
      }).days,
      shaped<'radar'>({ type: 'radar', radar: profile }).profiles,
      shaped<'parallel'>({ type: 'parallel', parallel: profile }).profiles,
    ]).toEqual([
      [expect.objectContaining({ at: D1 })],
      ...[0, 1].map(() => [{ group: D1, values: [4] }]),
    ]);
    const treemap = { category: 'day', value: 'a' };
    const tiles = shaped<'treemap'>({ type: 'treemap', treemap });
    expect([tiles.omitted, tiles.unmeasured]).toEqual([1, 1]);
  });

  it('is filled on a dense date part too, and not where gaps were asked', () => {
    const HOUR: AnalysisGroup = {
      type: AggregationGroupType.DATE_PART,
      field: 'createdAt',
      alias: 'hour',
      part: AggregationDatePart.HOUR_OF_DAY,
      timeZone: 'UTC',
      dense: true,
    };
    const line = (missing?: 'gap') =>
      shapeChart(
        analysisConfig({
          groups: [HOUR],
          metrics: [sum('a')],
          sort: [],
          chart: {
            type: 'line',
            cartesian: {
              x: 'hour',
              series: [{ metric: 'a' }],
              ...(missing ? { missing } : {}),
            },
          },
        }),
        [{ hour: 0, a: 4 }, overNoRecords({ hour: 1 }, 'a')],
        undefined,
        { timeZone: 'UTC' },
      ) as Data<'cartesian'>;
    expect(line().points.find(point => point.x === 1)).toEqual({
      x: 1,
      values: { a: 0 },
      filled: ['a'],
    });
    expect(line('gap').points.find(point => point.x === 1)).toEqual({
      x: 1,
      values: { a: null },
    });
  });

  it('keeps the marks a row carried when the projection nulls it again', () => {
    const config = analysisConfig({
      groups: [DENSE_DAY],
      metrics: [sum('a'), sum('b')],
      sort: [],
      chart: {
        type: 'line',
        cartesian: { x: 'day', series: [{ metric: 'a' }, { metric: 'b' }] },
      },
    });
    const twice = withProjectedNulls(
      withProjectedNulls({ day: D2, a: 3, b: 4 }, ['a']),
      ['b'],
    );
    const data = shapeChart(
      config,
      [{ day: D1, a: 1, b: 2 }, twice],
      undefined,
      {
        timeZone: 'UTC',
      },
    ) as Data<'cartesian'>;
    expect(data.points[1]).toEqual({ x: D2, values: { a: null, b: null } });
  });
});
