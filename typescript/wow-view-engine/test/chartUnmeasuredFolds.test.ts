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
 * Where a value nothing measured meets a fold, a sum or the projection
 * (#7900): a scatter the projection shaped leaves the group out, a pie's
 * 「其他」 adds up only measured slices, a split's 「其他」 is a known 0
 * only where every part of it was one, and a funnel stage no row holds is
 * 0 only where it is known to be. The family table is
 * test/chartUnmeasured.test.ts; a bucket the source filled is
 * test/chartUnmeasuredDense.test.ts.
 */

import {
  AggregationDatePart,
  AggregationDateUnit,
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  SortDirection,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it } from 'vitest';
import {
  projectAnalysis,
  type AnalysisGroup,
  type AnalysisMetric,
  type AnalysisViewConfig,
  type FunnelData,
  type RecordData,
} from '../src/index.js';
import { shapeChart } from '../src/analysis/chart.js';
import {
  OTHER_SERIES_KEY,
  withProjectedNulls,
} from '../src/analysis/chartRows.js';
import { stageValue } from '../src/analysis/funnel.js';
import { stepValue } from '../src/analysis/waterfall.js';
import { analysisConfig } from './fixtures.js';
import { analysisDefinition as definition } from './fixtures/analysis.js';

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

const sum = (alias: string): AnalysisMetric => ({
  type: AggregationMetricType.NUMERIC,
  alias,
  function: AggregationFunction.SUM,
  expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
});

type FunnelStages = NonNullable<
  AnalysisViewConfig['chart']['funnel']
>['stages'];

const shape = (
  chart: AnalysisViewConfig['chart'],
  aliases: string[],
  rows: RecordData[],
) =>
  shapeChart(
    analysisConfig({
      groups: [WH],
      metrics: aliases.map(sum) as [AnalysisMetric, ...AnalysisMetric[]],
      sort: [],
      chart,
    }),
    rows,
    undefined,
    { timeZone: 'UTC' },
  );

describe('a scatter over a value nothing measured', () => {
  it('leaves out a group whose average the kernel answered null', () => {
    const average: AnalysisMetric = {
      ...sum('avg'),
      function: AggregationFunction.AVG,
    } as AnalysisMetric;
    const projection = projectAnalysis(
      definition(),
      analysisConfig({
        groups: [WH],
        metrics: [average, { type: AggregationMetricType.COUNT, alias: 'n' }],
        sort: [{ alias: 'n', direction: SortDirection.DESC }],
        layout: 'chart',
        chart: {
          type: 'scatter',
          scatter: { category: 'wh', x: 'avg', y: 'n' },
        },
      }),
      [
        { wh: 'north', avg: null, n: 3 },
        { wh: 'south', avg: 10, n: 2 },
      ],
    );
    expect(projection.chart).toEqual({
      type: 'scatter',
      points: [{ category: 'south', x: 10, y: 2 }],
      omitted: 1,
    });
  });

  it('keeps a measured 0 as a point, and counts nothing when all are measured', () => {
    const data = shape(
      {
        type: 'scatter',
        scatter: { category: 'wh', x: 'a', y: 'b', size: 'c' },
      },
      ['a', 'b', 'c'],
      [
        { wh: 'north', a: 0, b: 0, c: 0 },
        { wh: 'south', a: 6, b: 7, c: 8 },
      ],
    );
    expect(data).toEqual({
      type: 'scatter',
      points: [
        { category: 'north', x: 0, y: 0, size: 0 },
        { category: 'south', x: 6, y: 7, size: 8 },
      ],
    });
  });
});

describe('a pie over a value nothing measured', () => {
  it('folds only measured slices into the rest', () => {
    const data = shape(
      { type: 'pie', pie: { category: 'wh', value: 'a', maxSlices: 2 } },
      ['a'],
      [
        { wh: 'a', a: 30 },
        { wh: 'b', a: null },
        { wh: 'c', a: 20 },
        { wh: 'd', a: 10 },
      ],
    );
    expect(data).toEqual({
      type: 'pie',
      slices: [
        { category: 'a', value: 30 },
        { category: null, value: 30, other: true },
      ],
      omitted: 1,
    });
  });
});

describe('a split past the palette, at a category nothing measured', () => {
  const statuses = Array.from({ length: 9 }, (_, index) => `s${index}`);
  const split = (rows: RecordData[]) =>
    shapeChart(
      analysisConfig({
        groups: [WH, ST],
        metrics: [sum('a')],
        sort: [{ alias: 'st', direction: SortDirection.ASC }],
        chart: {
          type: 'bar',
          cartesian: { x: 'wh', splitBy: 'st', series: [{ metric: 'a' }] },
        },
      }),
      rows,
      undefined,
      {
        splitWhole: [
          { wh: 'north', a: 100 },
          { wh: 'south', a: null },
        ],
      },
    );

  it('draws its 「其他」 as nothing rather than as a known 0', () => {
    const data = split([
      ...statuses.map((st, index) => ({ wh: 'north', st, a: index + 1 })),
      ...statuses.map(st => ({ wh: 'south', st, a: null })),
    ]);
    expect(data?.type).toBe('cartesian');
    const points = data?.type === 'cartesian' ? data.points : [];
    const south = points.find(point => point.x === 'south');
    expect(south?.values[OTHER_SERIES_KEY]).toBeNull();
    expect(south?.filled ?? []).not.toContain(OTHER_SERIES_KEY);
    // North measured every part: its rest is the whole less the seven.
    expect(
      points.find(point => point.x === 'north')?.values[OTHER_SERIES_KEY],
    ).toBe(100 - (3 + 4 + 5 + 6 + 7 + 8 + 9));
  });
});

/**
 * A waterfall's total past a step with no number: the whole the totals row
 * measured, else the sum of the steps measured, else none — never the sum
 * read as if every step had been measured, and never a 0 for nothing.
 */
describe('a waterfall closing past a step nothing measured', () => {
  const chart: AnalysisViewConfig['chart'] = {
    type: 'waterfall',
    waterfall: { x: 'wh', value: 'a' },
  };
  const total = (rows: RecordData[], totals?: RecordData) => {
    const data = shapeChart(
      analysisConfig({ groups: [WH], metrics: [sum('a')], sort: [], chart }),
      rows,
      totals,
      { timeZone: 'UTC' },
    );
    expect(data?.type).toBe('waterfall');
    if (data?.type !== 'waterfall') return undefined;
    expect(data.steps.map(stepValue)).toEqual(
      rows.map(row => (typeof row.a === 'number' ? row.a : null)),
    );
    return {
      total: data.total,
      totalWhole: data.totalWhole,
      totalPartial: data.totalPartial,
      totalUnmeasured: data.totalUnmeasured,
    };
  };
  const ROWS = [
    { wh: 'north', a: 3 },
    { wh: 'mid', a: null },
    { wh: 'south', a: 5 },
  ];

  it('stands a step with no number where the running total is, and the next on it', () => {
    const data = shapeChart(
      analysisConfig({ groups: [WH], metrics: [sum('a')], sort: [], chart }),
      [{ wh: 'first', a: null }, ...ROWS],
      undefined,
      { timeZone: 'UTC' },
    );
    if (data?.type !== 'waterfall') throw new Error('not a waterfall');
    // [start, end] of each: a step with no number changes nothing it can
    // say, first or between, and the step after it starts where it stands.
    expect(data.steps.map(step => [step.start, step.end])).toEqual([
      [0, 0],
      [0, 3],
      [3, 3],
      [3, 8],
    ]);
    expect(data.steps.map(step => step.unmeasured)).toEqual([
      true,
      undefined,
      true,
      undefined,
    ]);
  });

  it('is the whole the totals row measured', () => {
    expect(total(ROWS, { a: 10 })).toEqual({
      total: 10,
      totalWhole: true,
      totalPartial: undefined,
      totalUnmeasured: undefined,
    });
  });

  it('is the sum of the steps measured where the whole has no number, and says so', () => {
    // The data alone tell a sum of some steps from the total: a reader of
    // `total` is not left to scan the steps for one with no number.
    // A whole the projection read as null (several currencies, say).
    for (const totals of [withProjectedNulls({ a: 9 }, ['a']), undefined])
      expect(total(ROWS, totals)).toEqual({
        total: 8,
        totalWhole: undefined,
        totalPartial: true,
        totalUnmeasured: undefined,
      });
  });

  it('is none where nothing measured a step or the whole', () => {
    expect(
      total([
        { wh: 'north', a: null },
        { wh: 'south', a: null },
      ]),
    ).toEqual({
      total: undefined,
      totalWhole: undefined,
      totalPartial: undefined,
      totalUnmeasured: true,
    });
  });

  it('is the steps’ sum while every step was measured, whole or not', () => {
    expect(
      total(
        [
          { wh: 'north', a: 3 },
          { wh: 'south', a: 5 },
        ],
        { a: 10 },
      ),
    ).toEqual({
      total: 8,
      totalWhole: undefined,
      totalPartial: undefined,
      totalUnmeasured: undefined,
    });
  });
});

/**
 * A funnel stage the rows do not hold is 0 only where the metric adds and
 * the group is known to have had no records (`absenceReader`, the cartesian
 * hole rule); otherwise it has no number. A stage that accumulates has none
 * from the first later stage nothing measured.
 */
describe('a funnel stage no row holds', () => {
  const funnel = (
    stages: FunnelStages,
    groups: AnalysisGroup[],
    rows: RecordData[],
    limit = 100,
    sort: AnalysisViewConfig['sort'] = [],
  ) => {
    const data = shapeChart(
      analysisConfig({
        groups,
        metrics: [sum('a'), sum('b')],
        sort,
        limit,
        chart: { type: 'funnel', funnel: { stages } },
      }),
      rows,
      undefined,
      { timeZone: 'UTC' },
    );
    expect(data?.type).toBe('funnel');
    return (data as FunnelData).stages.map(stageValue);
  };
  const order: FunnelStages = {
    from: 'group',
    category: 'wh',
    value: 'a',
    order: ['north', 'south', 'east'],
  };

  it('is 0 for a question with no group that came back with no row', () => {
    expect(
      funnel(
        { from: 'metrics', items: [{ metric: 'a' }, { metric: 'b' }] },
        [],
        [],
      ),
    ).toEqual([0, 0]);
  });

  it('is 0 for a group known empty, and no number for one the limit cut', () => {
    const rows = [
      { wh: 'north', a: 5 },
      { wh: 'south', a: 3 },
    ];
    expect(funnel(order, [WH], rows)).toEqual([5, 3, 0]);
    expect(funnel(order, [WH], rows, 2)).toEqual([5, 3, null]);
  });

  const DAY: AnalysisGroup = {
    type: AggregationGroupType.DATE_HISTOGRAM,
    field: 'createTime',
    alias: 'day',
    unit: AggregationDateUnit.DAY,
    timeZone: 'UTC',
  };
  const by = (alias: string, direction: SortDirection) => [
    { alias, direction },
  ];

  // The limit cuts the rows at the end of the sort's leading dimension: a
  // stage no row holds is whole only where it sorts before the last row in
  // the sort's own direction, and only where the engine knows the source's
  // order of the two — a day's, not a warehouse name's, whose collation is
  // the source's.
  it.each([
    // [direction, rows in the sort's order, stage order, stages]
    [
      'ascending, a day before the edge and one past it',
      SortDirection.ASC,
      [
        { day: '2026-01-01', a: 5 },
        { day: '2026-01-03', a: 3 },
      ],
      ['2026-01-01', '2026-01-02', '2026-01-03', '2026-01-04'],
      [5, 0, 3, null],
    ],
    [
      'descending, a day before the edge and one past it',
      SortDirection.DESC,
      [
        { day: '2026-01-04', a: 3 },
        { day: '2026-01-02', a: 5 },
      ],
      ['2026-01-01', '2026-01-02', '2026-01-03', '2026-01-04'],
      [null, 5, 0, 3],
    ],
  ])('over a limit filled %s', (_name, direction, rows, keys, stages) => {
    expect(
      funnel(
        { from: 'group', category: 'day', value: 'a', order: keys },
        [DAY],
        rows,
        2,
        by('day', direction),
      ),
    ).toEqual(stages);
  });

  it.each([
    ['ascending', SortDirection.ASC, ['north', 'south']],
    ['descending', SortDirection.DESC, ['south', 'north']],
  ])(
    'has no number past a filled limit sorted %s by a name',
    (_name, direction, held) => {
      const rows = held.map(wh => ({ wh, a: wh === 'north' ? 5 : 3 }));
      // `west` sorts past `south`, `east` before `north`: either may be a
      // group the limit cut, as far as the engine can tell.
      expect(
        funnel(
          { ...order, order: ['north', 'south', 'west', 'east'] },
          [WH],
          rows,
          2,
          by('wh', direction),
        ),
      ).toEqual([5, 3, null, null]);
    },
  );

  it('leaves an hour no row holds with no number past a filled limit', () => {
    // A calendar part's cycle is filled whole (`alongPart`), but an engine
    // may number a part its own way before Wow names it, so where an hour
    // sorts in the source is not the engine's to say: past a filled limit,
    // an hour the rows lack is no known 0, before the last row or after.
    const HOUR: AnalysisGroup = {
      type: AggregationGroupType.DATE_PART,
      field: 'createdAt',
      alias: 'hour',
      part: AggregationDatePart.HOUR_OF_DAY,
      timeZone: 'UTC',
    };
    const bars = (limit: number) => {
      const data = shapeChart(
        analysisConfig({
          groups: [HOUR],
          metrics: [sum('a')],
          sort: by('hour', SortDirection.ASC),
          limit,
          chart: {
            type: 'bar',
            cartesian: { x: 'hour', series: [{ metric: 'a' }] },
          },
        }),
        [
          { hour: 0, a: 1 },
          { hour: 2, a: 2 },
          { hour: 3, a: 3 },
        ],
        undefined,
        { timeZone: 'UTC' },
      );
      if (data?.type !== 'cartesian') throw new Error('not cartesian');
      return [1, 4].map(hour => data.points[hour]?.values.a);
    };
    expect(bars(3)).toEqual([null, null]);
    // Short of the limit, every group there is came back.
    expect(bars(4)).toEqual([0, 0]);
  });

  it('accumulates to no number from the first later stage with none', () => {
    expect(
      funnel(
        { ...order, cumulative: true },
        [WH],
        [
          { wh: 'north', a: 5 },
          { wh: 'south', a: null },
          { wh: 'east', a: 2 },
        ],
      ),
    ).toEqual([null, null, 2]);
  });

  it('names no largest drop where a stage has no number', () => {
    // 100, then none, then 10: one of the two steps around the stage with
    // no number lost at least two thirds, more than 10 → 9 lost.
    const largest = (values: (number | null)[]) => {
      const aliases = values.map((_, index) => `m${index}`);
      const data = shapeChart(
        analysisConfig({
          groups: [],
          metrics: aliases.map(sum) as [AnalysisMetric, ...AnalysisMetric[]],
          sort: [],
          chart: {
            type: 'funnel',
            funnel: {
              stages: {
                from: 'metrics',
                items: aliases.map(metric => ({ metric })),
              },
            },
          },
        }),
        // The ungrouped row's nulls are the projection's: a null the
        // source answered over no records is a known 0 (#7970).
        [
          withProjectedNulls(
            Object.fromEntries(
              aliases.map((alias, i) => [alias, values[i] ?? 1]),
            ),
            aliases.filter((_alias, i) => values[i] === null),
          ),
        ],
        undefined,
        { timeZone: 'UTC' },
      ) as FunnelData;
      return data.largestDrop;
    };
    expect(largest([100, null, 10, 9])).toBeUndefined();
    expect(largest([100, 90, null, 10, 9])).toBeUndefined();
    expect(largest([100, 90, 10, null])).toBeUndefined();
    expect(largest([null, 100, 10, 9])).toBeUndefined();
    // Every step known: the one that lost the most.
    expect(largest([100, 90, 10, 9])).toBe(2);
  });
});

/**
 * A theme river past the palette folds its smallest streams into one
 * 「其他」: a folded cell nothing measured is drawn 0 there, as a stream's
 * own cell is, and counted.
 */
describe('a theme river’s 「其他」 over a cell nothing measured', () => {
  it('adds the folded cells it measured, and counts the one it did not', () => {
    const houses = Array.from({ length: 9 }, (_, index) => `w${index}`);
    const data = shapeChart(
      analysisConfig({
        groups: [
          {
            type: AggregationGroupType.DATE_HISTOGRAM,
            field: 'createTime',
            alias: 'day',
            unit: AggregationDateUnit.DAY,
            timeZone: 'UTC',
          },
          WH,
        ],
        metrics: [sum('a')],
        sort: [],
        chart: {
          type: 'themeRiver',
          themeRiver: { x: 'day', splitBy: 'wh', value: 'a' },
        },
      }),
      [
        // Larger streams first; the last two fold, and on the second day
        // nothing measured w8.
        ...houses.map((wh, index) => ({
          day: '2026-01-01',
          wh,
          a: 90 - index,
        })),
        ...houses.map((wh, index) => ({
          day: '2026-01-02',
          wh,
          a: wh === 'w8' ? null : 90 - index,
        })),
      ],
      undefined,
      { timeZone: 'UTC' },
    );
    if (data?.type !== 'themeRiver') throw new Error('not a theme river');
    expect(data.streams[data.streams.length - 1]).toEqual({
      key: OTHER_SERIES_KEY,
      other: true,
    });
    expect(data.values.map(values => values[values.length - 1])).toEqual([
      83 + 82,
      83 + 0,
    ]);
    expect(data.uncertain).toBe(1);
  });
});
