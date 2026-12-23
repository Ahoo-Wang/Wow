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
 * A value nothing measured reaches no mark as a number (#7900). An average
 * over no record is null in the kernel's answer (kernels.md Q14: 「没有记录
 * 的平均数不是一个数」), and the projection writes null itself for a metric
 * out of the question's dates and for a sum of several currencies. Every
 * family reads a row's number through `measure`, which has no 0 to give for
 * it: a family leaves the row out and counts it, keeps its place with no
 * number, or holds the null its own data type names.
 *
 * The table runs every family of `FAMILY_RULES` — a family added to the
 * model is a compile error here until it has a row — with a null in each
 * metric position in turn, and asks what number the chart gives the cell
 * nothing measured: none.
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
  type AnalysisGroup,
  type AnalysisMetric,
  type ChartData,
  type ChartSpec,
  type HierarchyData,
  type RecordData,
} from '../src/index.js';
import type { ChartFamily } from '../src/model/chart.js';
import { shapeChart } from '../src/analysis/chart.js';
import { FAMILY_RULES } from '../src/analysis/familyRules.js';
import { stageValue } from '../src/analysis/funnel.js';
import { stepValue } from '../src/analysis/waterfall.js';
import { analysisConfig } from './fixtures.js';
import { outOfDates } from './fixtures/analysis.js';

const WH: AnalysisGroup = {
  type: AggregationGroupType.TERMS,
  field: 'warehouse',
  alias: 'wh',
};
const ST: AnalysisGroup = {
  type: AggregationGroupType.TERMS,
  field: 'status',
  alias: 'st',
};
const DAY: AnalysisGroup = {
  type: AggregationGroupType.DATE_HISTOGRAM,
  field: 'createdAt',
  alias: 'day',
  unit: AggregationDateUnit.DAY,
  timeZone: 'UTC',
};

/** A sum of the amount under `alias`, its condition its own: the metric itself is not what is read. */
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

/** One family's data, by its `type`. */
type Data<T extends ChartData['type']> = T extends HierarchyData['type']
  ? HierarchyData
  : Extract<ChartData, { type: T }>;

interface Case {
  /** What the row reads as, beside its family's name. */
  name: string;
  chart: ChartSpec;
  groups: AnalysisGroup[];
  /** Every metric alias the spec reads; each is nulled in `rows[0]` in turn. */
  metrics: string[];
  /** Every row measured; the first is the one nothing will have measured. */
  rows: RecordData[];
  /** The numbers the chart gives the first row's cell for `alias`. */
  numbers(data: ChartData, alias: string): unknown[];
  /** How many rows the chart says it left out, where it counts them. */
  told?(data: ChartData): number | undefined;
}

const numeric = (values: unknown[]) =>
  values.filter(value => typeof value === 'number');

const CASES: { readonly [F in ChartFamily]: readonly Case[] } = {
  cartesian: [
    {
      name: 'a bar of two series',
      chart: {
        type: 'bar',
        cartesian: { x: 'wh', series: [{ metric: 'a' }, { metric: 'b' }] },
      },
      groups: [WH],
      metrics: ['a', 'b'],
      rows: [
        { wh: 'north', a: 3, b: 4 },
        { wh: 'south', a: 5, b: 6 },
      ],
      numbers: (data, alias) =>
        numeric([
          (data as Data<'cartesian'>).points.find(p => p.x === 'north')?.values[
            alias
          ],
        ]),
    },
  ],
  pie: [
    {
      name: 'a slice',
      chart: { type: 'pie', pie: { category: 'wh', value: 'a' } },
      groups: [WH],
      metrics: ['a'],
      rows: [
        { wh: 'north', a: 3 },
        { wh: 'south', a: 5 },
      ],
      numbers: data =>
        (data as Data<'pie'>).slices
          .filter(slice => slice.category === 'north')
          .map(slice => slice.value),
      told: data => (data as Data<'pie'>).omitted,
    },
  ],
  heatmap: [
    {
      name: 'a cell',
      chart: { type: 'heatmap', heatmap: { x: 'wh', y: 'st', value: 'a' } },
      groups: [WH, ST],
      metrics: ['a'],
      rows: [
        { wh: 'north', st: 'paid', a: 3 },
        { wh: 'south', st: 'paid', a: 5 },
      ],
      numbers: data => {
        const heatmap = data as Data<'heatmap'>;
        return numeric([
          heatmap.cells[heatmap.ys.indexOf('paid')]?.[
            heatmap.xs.indexOf('north')
          ],
        ]);
      },
    },
  ],
  scatter: [
    {
      name: 'a point, by x, y and size',
      chart: {
        type: 'scatter',
        scatter: { category: 'wh', x: 'a', y: 'b', size: 'c' },
      },
      groups: [WH],
      metrics: ['a', 'b', 'c'],
      rows: [
        { wh: 'north', a: 3, b: 4, c: 5 },
        { wh: 'south', a: 6, b: 7, c: 8 },
      ],
      numbers: data =>
        (data as Data<'scatter'>).points
          .filter(point => point.category === 'north')
          .flatMap(point => numeric([point.x, point.y, point.size])),
      told: data => (data as Data<'scatter'>).omitted,
    },
  ],
  funnel: [
    {
      name: 'a stage of a metric',
      chart: {
        type: 'funnel',
        funnel: {
          stages: {
            from: 'metrics',
            items: [{ metric: 'a' }, { metric: 'b' }],
          },
        },
      },
      groups: [],
      metrics: ['a', 'b'],
      rows: [{ a: 3, b: 2 }],
      numbers: (data, alias) =>
        stageNumbers(data as Data<'funnel'>, stage => stage.label === alias),
    },
    {
      name: 'a stage of a group',
      chart: {
        type: 'funnel',
        funnel: {
          stages: {
            from: 'group',
            category: 'wh',
            value: 'a',
            order: ['north', 'south'],
          },
        },
      },
      groups: [WH],
      metrics: ['a'],
      rows: [
        { wh: 'north', a: 3 },
        { wh: 'south', a: 2 },
      ],
      numbers: data =>
        stageNumbers(data as Data<'funnel'>, stage => stage.label === 'north'),
    },
  ],
  metric: [
    {
      name: 'a card and its comparison',
      chart: {
        type: 'metric',
        metric: { metric: 'a', compare: { metric: 'b', mode: 'delta' } },
      },
      groups: [],
      metrics: ['a', 'b'],
      rows: [{ a: 3, b: 2 }],
      numbers: (data, alias) => {
        const card = data as Data<'metric'>;
        return numeric([
          alias === 'a' ? card.value : card.compare?.value,
          card.compare?.delta,
        ]);
      },
    },
    {
      name: 'a card read as the whole of its trend, with no totals row',
      chart: {
        type: 'metric',
        metric: { metric: 'a', trend: { x: 'day', headline: 'whole' } },
      },
      groups: [DAY],
      metrics: ['a'],
      rows: [
        { day: D1, a: 3 },
        { day: D2, a: 5 },
      ],
      numbers: data => {
        const card = data as Data<'metric'>;
        return numeric([
          card.value,
          card.trend?.find(point => point.x === D1)?.value,
        ]);
      },
    },
  ],
  waterfall: [
    {
      name: 'a step',
      chart: { type: 'waterfall', waterfall: { x: 'wh', value: 'a' } },
      groups: [WH],
      metrics: ['a'],
      rows: [
        { wh: 'north', a: 3 },
        { wh: 'south', a: 5 },
      ],
      numbers: data =>
        (data as Data<'waterfall'>).steps
          .filter(step => step.x === 'north')
          .flatMap(step => numeric([stepValue(step)])),
    },
  ],
  treemap: [
    {
      name: 'a tile',
      chart: { type: 'treemap', treemap: { category: 'wh', value: 'a' } },
      groups: [WH],
      metrics: ['a'],
      rows: [
        { wh: 'north', a: 3 },
        { wh: 'south', a: 5 },
      ],
      numbers: data =>
        (data as Data<'treemap'>).tiles
          .filter(tile => tile.group === 'north')
          .map(tile => tile.value),
      told: data => (data as Data<'treemap'>).omitted,
    },
  ],
  boxplot: [
    {
      name: 'a box, each of its five numbers',
      chart: {
        type: 'boxplot',
        boxplot: {
          category: 'wh',
          low: 'a',
          q1: 'b',
          median: 'c',
          q3: 'd',
          high: 'e',
        },
      },
      groups: [WH],
      metrics: ['a', 'b', 'c', 'd', 'e'],
      rows: [
        { wh: 'north', a: 1, b: 2, c: 3, d: 4, e: 5 },
        { wh: 'south', a: 2, b: 3, c: 4, d: 5, e: 6 },
      ],
      numbers: data =>
        (data as Data<'boxplot'>).boxes
          .filter(box => box.group === 'north')
          .flatMap(box => [box.low, box.q1, box.median, box.q3, box.high]),
      told: data => (data as Data<'boxplot'>).omitted,
    },
  ],
  candlestick: [
    {
      name: 'a candle, each of its four numbers',
      chart: {
        type: 'candlestick',
        candlestick: { x: 'day', open: 'a', high: 'b', low: 'c', close: 'd' },
      },
      groups: [DAY],
      metrics: ['a', 'b', 'c', 'd'],
      rows: [
        { day: D1, a: 2, b: 4, c: 1, d: 3 },
        { day: D2, a: 3, b: 5, c: 2, d: 4 },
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
    },
  ],
  gauge: [
    {
      name: 'a needle',
      chart: { type: 'gauge', gauge: { metric: 'a', target: 10 } },
      groups: [],
      metrics: ['a'],
      rows: [{ a: 3 }],
      numbers: data => numeric([(data as Data<'gauge'>).value]),
    },
  ],
  radar: [
    {
      name: 'a shape, on each of its axes',
      chart: {
        type: 'radar',
        radar: { category: 'wh', metrics: ['a', 'b', 'c'] },
      },
      groups: [WH],
      metrics: ['a', 'b', 'c'],
      rows: [
        { wh: 'north', a: 1, b: 2, c: 3 },
        { wh: 'south', a: 4, b: 5, c: 6 },
      ],
      numbers: data =>
        (data as Data<'radar'>).profiles
          .filter(profile => profile.group === 'north')
          .flatMap(profile => profile.values),
    },
  ],
  parallel: [
    {
      name: 'a line, on each of its axes',
      chart: {
        type: 'parallel',
        parallel: { category: 'wh', metrics: ['a', 'b', 'c'] },
      },
      groups: [WH],
      metrics: ['a', 'b', 'c'],
      rows: [
        { wh: 'north', a: 1, b: 2, c: 3 },
        { wh: 'south', a: 4, b: 5, c: 6 },
      ],
      numbers: data =>
        (data as Data<'parallel'>).profiles
          .filter(profile => profile.group === 'north')
          .flatMap(profile => profile.values),
      told: data => (data as Data<'parallel'>).omitted,
    },
  ],
  sunburst: [
    {
      name: 'a ring part',
      chart: { type: 'sunburst', sunburst: { levels: ['wh'], value: 'a' } },
      groups: [WH],
      metrics: ['a'],
      rows: [
        { wh: 'north', a: 3 },
        { wh: 'south', a: 5 },
      ],
      numbers: data => hierarchyNumbers(data as Data<'sunburst'>),
      told: data => (data as Data<'sunburst'>).omitted,
    },
  ],
  tree: [
    {
      name: 'a branch',
      chart: { type: 'tree', tree: { levels: ['wh'], value: 'a' } },
      groups: [WH],
      metrics: ['a'],
      rows: [
        { wh: 'north', a: 3 },
        { wh: 'south', a: 5 },
      ],
      numbers: data => hierarchyNumbers(data as Data<'tree'>),
      told: data => (data as Data<'tree'>).omitted,
    },
  ],
  sankey: [
    {
      name: 'a flow',
      chart: { type: 'sankey', sankey: { levels: ['wh', 'st'], value: 'a' } },
      groups: [WH, ST],
      metrics: ['a'],
      rows: [
        { wh: 'north', st: 'paid', a: 3 },
        { wh: 'south', st: 'paid', a: 5 },
      ],
      numbers: data => {
        const sankey = data as Data<'sankey'>;
        const at = sankey.nodes.findIndex(node => node.group === 'north');
        return at < 0
          ? []
          : [
              sankey.nodes[at].value,
              ...sankey.links
                .filter(link => link.from === at)
                .map(link => link.value),
            ];
      },
      told: data => (data as Data<'sankey'>).omitted,
    },
  ],
  calendar: [
    {
      name: 'a day',
      chart: { type: 'calendar', calendar: { date: 'day', value: 'a' } },
      groups: [DAY],
      metrics: ['a'],
      rows: [
        { day: D1, a: 3 },
        { day: D2, a: 5 },
      ],
      numbers: data =>
        (data as Data<'calendar'>).days
          .filter(day => day.at === D1)
          .map(day => day.value),
    },
  ],
  themeRiver: [
    {
      // A stream cannot break: where nothing was measured it runs at 0 and
      // says so (`uncertain`), as it does over a point the rows lack — a 0
      // the chart says it could not know is no measurement.
      name: 'a stream at one time',
      chart: {
        type: 'themeRiver',
        themeRiver: { x: 'day', splitBy: 'wh', value: 'a' },
      },
      groups: [DAY, WH],
      metrics: ['a'],
      rows: [
        { day: D1, wh: 'north', a: 3 },
        { day: D1, wh: 'south', a: 5 },
        { day: D2, wh: 'north', a: 4 },
        { day: D2, wh: 'south', a: 6 },
      ],
      // The declared exception, and nothing looser: the cell drawn at 0
      // and counted as the one point the river could not know. A cell
      // drawn at any other number is a number read off nothing measured.
      numbers: data => {
        const river = data as Data<'themeRiver'>;
        const stream = river.streams.findIndex(s => s.value === 'north');
        const value = river.values[river.times.indexOf(D1)]?.[stream];
        return value === 0 && river.uncertain === 1 ? [] : numeric([value]);
      },
      told: data => (data as Data<'themeRiver'>).uncertain,
    },
  ],
  map: [
    {
      name: 'a region',
      chart: { type: 'map', map: { region: 'wh', value: 'a' } },
      groups: [WH],
      metrics: ['a'],
      rows: [
        { wh: 'north', a: 3 },
        { wh: 'south', a: 5 },
      ],
      numbers: data =>
        (data as Data<'map'>).regions
          .filter(region => region.group === 'north')
          .map(region => region.value),
      told: data => (data as Data<'map'>).omitted,
    },
  ],
};

/**
 * Every number a funnel draws from one stage: its own value, conversion,
 * share and drop; the next stage's conversion and drop, which are against
 * it; every stage's share where it is the first, which they are of; and
 * the largest drop, which in these two-stage funnels is always one of its
 * own or the next stage's.
 */
function stageNumbers(
  data: Data<'funnel'>,
  which: (stage: Data<'funnel'>['stages'][number]) => boolean,
): unknown[] {
  const at = data.stages.findIndex(which);
  const stage = data.stages[at];
  if (stage === undefined) return [];
  const next = data.stages[at + 1];
  return numeric([
    stageValue(stage),
    stage.conversion,
    stage.share,
    stage.drop,
    next?.conversion,
    next?.drop,
    ...(at === 0 ? data.stages.map(each => each.share) : []),
    data.largestDrop,
  ]);
}

/** The north part's size, wherever in the hierarchy it stands. */
function hierarchyNumbers(data: HierarchyData): number[] {
  const found: number[] = [];
  const walk = (nodes: HierarchyData['nodes']) => {
    for (const node of nodes) {
      if (node.group === 'north') found.push(node.value);
      walk(node.children ?? []);
    }
  };
  walk(data.nodes);
  return found;
}

const shape = (entry: Case, rows: RecordData[]) =>
  shapeChart(
    analysisConfig({
      groups: entry.groups,
      metrics: entry.metrics.map(sum) as [AnalysisMetric, ...AnalysisMetric[]],
      sort: [],
      chart: entry.chart,
    }),
    rows,
    undefined,
    { timeZone: 'UTC' },
  );

const rowsOfTheTable = (Object.keys(FAMILY_RULES) as ChartFamily[]).flatMap(
  family =>
    CASES[family].flatMap(entry =>
      entry.metrics.map(alias => ({ family, entry, alias })),
    ),
);

describe('a value nothing measured, in every family', () => {
  it('has a row for every family the kernel shapes', () => {
    expect(Object.keys(CASES).sort()).toEqual(Object.keys(FAMILY_RULES).sort());
  });

  it.each(
    rowsOfTheTable.map(row => [row.family, row.entry.name, row.alias, row]),
  )('%s, %s: a null %s gives no number', (_family, _name, alias, { entry }) => {
    const measured = shape(entry, entry.rows);
    // The cell has its number while it is measured, so the question
    // below is never asked of a cell the chart had no place for.
    expect(measured).toBeDefined();
    expect(entry.numbers(measured!, alias).length).toBeGreaterThan(0);

    // An ungrouped question's null over no records is a known 0 where the
    // metric adds (`answeredEmpty`, #7970), unless the projection wrote it.
    const nobody = (row: RecordData) =>
      entry.groups.length === 0
        ? outOfDates(row, alias)
        : { ...row, [alias]: null };
    const rows = entry.rows.map((row, at) => (at === 0 ? nobody(row) : row));
    const data = shape(entry, rows);
    expect(data).toBeDefined();
    expect(entry.numbers(data!, alias)).toEqual([]);
    // A family that counts what it left out counts this one.
    if (entry.told) expect(entry.told(data!)).toBe(1);
  });
});
