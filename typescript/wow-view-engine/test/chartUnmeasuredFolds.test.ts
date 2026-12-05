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
 * 「其他」 adds up only measured slices, and a split's 「其他」 is a known 0
 * only where every part of it was one. The family table is
 * test/chartUnmeasured.test.ts.
 */

import {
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
  type RecordData,
} from '../src/index.js';
import { shapeChart } from '../src/analysis/chart.js';
import { OTHER_SERIES_KEY } from '../src/analysis/chartRows.js';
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
      totalUnmeasured: data.totalUnmeasured,
    };
  };
  const ROWS = [
    { wh: 'north', a: 3 },
    { wh: 'mid', a: null },
    { wh: 'south', a: 5 },
  ];

  it('is the whole the totals row measured', () => {
    expect(total(ROWS, { a: 10 })).toEqual({
      total: 10,
      totalWhole: true,
      totalUnmeasured: undefined,
    });
  });

  it('is the sum of the steps measured where the whole has no number', () => {
    expect(total(ROWS, { a: null })).toEqual({
      total: 8,
      totalWhole: undefined,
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
    ).toEqual({ total: 8, totalWhole: undefined, totalUnmeasured: undefined });
  });
});

/**
 * Over a histogram the source filled (`dense`), a sum that came back null is
 * a bucket the source cut with no records: a known 0, as the cartesian
 * projection reads it (`rowReader`) — not a value nothing measured.
 */
describe('a bucket the source filled', () => {
  const DENSE_DAY: AnalysisGroup = {
    type: AggregationGroupType.DATE_HISTOGRAM,
    field: 'createdAt',
    alias: 'day',
    unit: AggregationDateUnit.DAY,
    timeZone: 'UTC',
    dense: true,
  };
  const rows = [
    { day: '2026-01-01T00:00:00.000Z', a: 4, n: 2 },
    { day: '2026-01-02T00:00:00.000Z', a: null, n: 0 },
  ];
  const dense = (
    chart: AnalysisViewConfig['chart'],
    metrics: AnalysisMetric[] = [sum('a')],
  ) =>
    shapeChart(
      analysisConfig({
        groups: [DENSE_DAY],
        metrics: metrics as [AnalysisMetric, ...AnalysisMetric[]],
        sort: [],
        chart,
      }),
      rows,
      undefined,
      { timeZone: 'UTC' },
    );
  const COUNT: AnalysisMetric = {
    type: AggregationMetricType.COUNT,
    alias: 'n',
  };

  it('is a slice of 0, a point at 0 and a step of 0', () => {
    expect(
      dense({ type: 'pie', pie: { category: 'day', value: 'a' } }),
    ).toEqual({
      type: 'pie',
      slices: [
        { category: rows[0].day, value: 4 },
        { category: rows[1].day, value: 0 },
      ],
    });
    expect(
      dense({ type: 'scatter', scatter: { category: 'day', x: 'n', y: 'a' } }, [
        sum('a'),
        COUNT,
      ]),
    ).toEqual({
      type: 'scatter',
      points: [
        { category: rows[0].day, x: 2, y: 4 },
        { category: rows[1].day, x: 0, y: 0 },
      ],
    });
    const waterfall = dense({
      type: 'waterfall',
      waterfall: { x: 'day', value: 'a' },
    });
    expect(waterfall?.type).toBe('waterfall');
    if (waterfall?.type !== 'waterfall') return;
    expect(waterfall.steps.map(stepValue)).toEqual([4, 0]);
    expect(waterfall.total).toBe(4);
    expect(waterfall.totalWhole).toBeUndefined();
  });

  it('is still no number where the metric does not add up', () => {
    const average = {
      ...sum('a'),
      function: AggregationFunction.AVG,
    } as AnalysisMetric;
    expect(
      dense({ type: 'pie', pie: { category: 'day', value: 'a' } }, [average]),
    ).toMatchObject({ omitted: 1 });
  });
});
