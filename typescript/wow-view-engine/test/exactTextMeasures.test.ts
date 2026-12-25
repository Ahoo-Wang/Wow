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
  AggregationDateUnit,
  AggregationExpressionOperator,
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  DerivedExpressionType,
  SortDirection,
} from '@ahoo-wang/wow-client/dsl';
import {
  projectAnalysis,
  type AnalysisMetric,
  type DataViewDefinition,
  type MetricCardData,
  type RecordData,
} from '../src/index.js';
import {
  exactDecimalDiff,
  exactDecimalSum,
  measuredNumber,
  settleExact,
} from '../src/model/values.js';
import {
  measuresExactText,
  metricReader,
  rowReader,
  UNMEASURED,
  wholeReader,
} from '../src/analysis/chartRows.js';
import { shapeChart } from '../src/analysis/chart.js';
import { numericColumns } from '../src/analysis/columns.js';
import { currenciesAcross } from '../src/analysis/currency.js';
import { numericValueMetrics } from '../src/analysis/metricFormat.js';
import { serverLineValues } from '../src/analysis/serverLines.js';
import { shareRefusals } from '../src/analysis/shareCurrency.js';
import { drawnResultIssues } from '../src/runtime/execute.js';
import {
  analysisDefinition,
  analysisKernelConfig,
} from './fixtures/analysis.js';

const BIG_INT = '9007199254740993';
const BIG_INT_PLUS_2 = '9007199254740995';
const BIG_EVEN = '9007199254740994';
const BIG_DOUBLE = Number(BIG_INT); // 9007199254740992
const BIG_DEC = '123456789012345.6789';
const BIG_DEC_DOUBLE = Number(BIG_DEC);

const sumMetric = (alias = 'total', field = 'amount'): AnalysisMetric => ({
  type: AggregationMetricType.NUMERIC,
  function: AggregationFunction.SUM,
  expression: { type: AggregationExpressionType.FIELD, field },
  alias,
});

const fieldMetric = (
  type:
    | typeof AggregationMetricType.ANY
    | typeof AggregationMetricType.FIRST
    | typeof AggregationMetricType.LAST,
  alias: string,
  field: string,
): AnalysisMetric => ({ type, alias, field });

function typedDefinition(): DataViewDefinition {
  return analysisDefinition({
    fields: [
      { name: 'warehouse', label: 'Warehouse', kind: 'string' },
      { name: 'category', label: 'Category', kind: 'string' },
      { name: 'storeCode', label: 'Store Code', kind: 'string' },
      { name: 'createdAt', label: 'Created', kind: 'datetime' },
      { name: 'amount', label: 'Amount', kind: 'number' },
      { name: 'cost', label: 'Cost', kind: 'number' },
    ],
    analysis: {
      count: true,
      fields: [
        {
          field: 'warehouse',
          groups: [AggregationGroupType.TERMS],
          functions: [],
        },
        {
          field: 'category',
          groups: [AggregationGroupType.TERMS],
          functions: [],
        },
        {
          field: 'storeCode',
          groups: [AggregationGroupType.TERMS],
          functions: [],
          any: true,
        },
        {
          field: 'createdAt',
          groups: [AggregationGroupType.DATE_HISTOGRAM],
          functions: [],
          dateUnits: [AggregationDateUnit.DAY, AggregationDateUnit.MONTH],
        },
        {
          field: 'amount',
          groups: [AggregationGroupType.HISTOGRAM],
          functions: [
            AggregationFunction.SUM,
            AggregationFunction.AVG,
            AggregationFunction.MIN,
            AggregationFunction.MAX,
          ],
          distinctCount: true,
          percentile: true,
          any: true,
        },
        {
          field: 'cost',
          groups: [],
          functions: [AggregationFunction.SUM],
          any: true,
        },
      ],
      expressions: true,
      having: true,
    },
  });
}

describe('model exact-number helpers (#9149)', () => {
  it('measures numbers and exact texts only when text is enabled', () => {
    expect(measuredNumber(42, false)).toBe(42);
    expect(measuredNumber(0, false)).toBe(0);
    expect(measuredNumber(BIG_INT, true)).toBe(BIG_DOUBLE);
    expect(measuredNumber(BIG_DEC, true)).toBe(BIG_DEC_DOUBLE);
    expect(measuredNumber(BIG_INT, false)).toBeUndefined();
    expect(measuredNumber('42', false)).toBeUndefined();
    expect(measuredNumber('007', true)).toBeUndefined();
    expect(measuredNumber('abc', true)).toBeUndefined();
    expect(measuredNumber(null, true)).toBeUndefined();
  });

  it('adds and subtracts finite numbers and exact decimal texts without rounding', () => {
    expect(exactDecimalSum([])).toBe('0');
    expect(exactDecimalSum(['0', '-0', '0.00'])).toBe('0');
    expect(exactDecimalSum([BIG_EVEN, 1])).toBe(BIG_INT_PLUS_2);
    expect(exactDecimalSum([BIG_INT, 1])).toBe(BIG_EVEN);
    expect(exactDecimalSum([BIG_DEC, '0.0001'])).toBe('123456789012345.679');
    expect(exactDecimalSum([1, '0.0001'])).toBe('1.0001');
    expect(exactDecimalSum(['0.0005', '0.0005'])).toBe('0.001');
    expect(exactDecimalSum(['-0.0002', '0.0001'])).toBe('-0.0001');
    expect(exactDecimalSum(['-5.25', '5.25'])).toBe('0');
    expect(exactDecimalSum([1e22, 1e22])).toBe('20000000000000000000000');
    expect(exactDecimalSum([Number.NaN, 1])).toBeNull();
    expect(exactDecimalSum([Number.POSITIVE_INFINITY, 1])).toBeNull();

    expect(exactDecimalDiff(BIG_INT_PLUS_2, BIG_INT)).toBe('2');
    expect(exactDecimalDiff(BIG_INT, BIG_INT_PLUS_2)).toBe('-2');
    expect(exactDecimalDiff(`-${BIG_INT}`, `-${BIG_INT_PLUS_2}`)).toBe('2');
    expect(exactDecimalDiff(BIG_INT, 9007199254740992)).toBe('1');
    expect(exactDecimalDiff(BIG_INT, 0)).toBe(BIG_INT);
    expect(exactDecimalDiff(BIG_INT, Number.NaN)).toBeNull();

    expect(settleExact(null)).toBeNull();
    expect(settleExact('30.3')).toBe(30.3);
    expect(settleExact(BIG_INT_PLUS_2)).toBe(BIG_INT_PLUS_2);
    expect(settleExact(exactDecimalSum([1e308, 1e308]))).toBe(
      `2${'0'.repeat(308)}`,
    );
    expect(
      settleExact(exactDecimalSum(['9'.repeat(400) as `${number}`, 1])),
    ).toBeNull();
  });
});

describe('metric readers and field-kind awareness (#9149, #9152)', () => {
  it('measures non-value metrics and number-field value metrics, leaving string digits unmeasured', () => {
    const metrics: [AnalysisMetric, ...AnalysisMetric[]] = [
      sumMetric('sum'),
      { type: AggregationMetricType.COUNT, alias: 'cnt' },
      {
        type: AggregationMetricType.DISTINCT_COUNT,
        alias: 'dc',
        expression: {
          type: AggregationExpressionType.FIELD,
          field: 'amount',
        },
      },
      {
        type: AggregationMetricType.PERCENTILE,
        alias: 'p95',
        percentile: 95,
        expression: {
          type: AggregationExpressionType.FIELD,
          field: 'amount',
        },
      },
      {
        type: AggregationMetricType.DERIVED,
        alias: 'derived',
        expression: { type: DerivedExpressionType.METRIC_REF, metric: 'sum' },
      },
      fieldMetric(AggregationMetricType.LAST, 'lastNum', 'amount'),
      fieldMetric(AggregationMetricType.FIRST, 'firstNum', 'amount'),
      fieldMetric(AggregationMetricType.ANY, 'anyStr', 'storeCode'),
    ];
    const fields = new Map(typedDefinition().fields.map(f => [f.name, f]));
    const numeric = numericValueMetrics(metrics, fields);
    expect([...numeric]).toEqual(['lastNum', 'firstNum']);

    expect(measuresExactText(undefined)).toBe(false);
    expect(measuresExactText(metrics[0])).toBe(true);
    expect(measuresExactText(metrics[3])).toBe(true);
    expect(measuresExactText(metrics[5])).toBe(false);
    expect(measuresExactText(metrics[5], numeric)).toBe(true);
    expect(measuresExactText(metrics[5], [...numeric])).toBe(true);
    expect(measuresExactText(metrics[7], numeric)).toBe(false);

    const row: RecordData = {
      sum: BIG_INT,
      cnt: '100',
      dc: '50',
      p95: BIG_DEC,
      derived: BIG_DEC,
      lastNum: BIG_INT,
      firstNum: BIG_DEC,
      anyStr: BIG_INT,
      unknown: BIG_INT,
    };
    const withoutKinds = metricReader({ metrics });
    expect(withoutKinds(row, 'sum')).toBe(BIG_DOUBLE);
    expect(withoutKinds(row, 'p95')).toBe(BIG_DEC_DOUBLE);
    expect(withoutKinds(row, 'lastNum')).toBe(UNMEASURED);
    expect(withoutKinds(row, 'anyStr')).toBe(UNMEASURED);
    expect(withoutKinds(row, 'unknown')).toBe(UNMEASURED);

    const withKinds = metricReader({ metrics }, numeric);
    expect(withKinds(row, 'lastNum')).toBe(BIG_DOUBLE);
    expect(withKinds(row, 'firstNum')).toBe(BIG_DEC_DOUBLE);
    expect(withKinds(row, 'anyStr')).toBe(UNMEASURED);

    const withArray = rowReader({ groups: [], metrics }, [...numeric]);
    expect(withArray(row, 'lastNum')).toBe(BIG_DOUBLE);
    expect(wholeReader({ metrics }, numeric)(row, 'firstNum')).toBe(
      BIG_DEC_DOUBLE,
    );
  });

  it('derives numeric value metric aliases from projected columns', () => {
    const config = analysisKernelConfig({
      metrics: [
        fieldMetric(AggregationMetricType.LAST, 'lastNum', 'amount'),
        fieldMetric(AggregationMetricType.ANY, 'anyStr', 'storeCode'),
        sumMetric('total'),
      ],
      layout: 'table',
    });
    const view = projectAnalysis(typedDefinition(), config, [
      { wh: 'A', lastNum: BIG_INT, anyStr: BIG_INT, total: BIG_DEC },
    ]);
    expect([...numericColumns(view.schema ?? view.columns)]).toEqual([
      'lastNum',
    ]);
  });
});

describe('every chart family measures exact text (#9149, #9152)', () => {
  const def = typedDefinition();

  it('charts cartesian, split foldOther, reference lines, and server lines from exact text', () => {
    const config = analysisKernelConfig({
      groups: [
        {
          type: AggregationGroupType.DATE_HISTOGRAM,
          field: 'createdAt',
          unit: AggregationDateUnit.DAY,
          alias: 'day',
        },
      ],
      metrics: [sumMetric('total')],
      sort: [{ alias: 'day', direction: SortDirection.ASC }],
      chart: {
        type: 'line',
        cartesian: {
          x: 'day',
          series: [{ metric: 'total' }],
          referenceLines: [
            { axis: 'left', statistic: 'average', metric: 'total' },
            { axis: 'left', statistic: 'median', metric: 'total' },
          ],
          derived: [
            { kind: 'cumulative', metric: 'total' },
            { kind: 'previous', metric: 'total' },
          ],
        },
      },
    });
    const rows: RecordData[] = [
      {
        day: '2026-09-01',
        total: BIG_INT,
        total__cumulative: BIG_INT,
        total__previous: null,
      },
      {
        day: '2026-09-02',
        total: BIG_DEC,
        total__cumulative: '9130656043753338.6789',
        total__previous: BIG_INT,
      },
    ];
    const view = projectAnalysis(def, config, rows);
    expect(view.chart?.type).toBe('cartesian');
    if (view.chart?.type === 'cartesian') {
      expect(view.chart.points.map(p => p.values.total)).toEqual([
        BIG_DOUBLE,
        BIG_DEC_DOUBLE,
      ]);
      expect(view.chart.references?.map(r => r.statistic)).toEqual([
        'average',
        'median',
      ]);
      expect(view.chart.derived?.map(d => d.values)).toEqual([
        [BIG_DOUBLE, Number('9130656043753338.6789')],
        [null, BIG_DOUBLE],
      ]);
    }
    expect(
      serverLineValues(rows, 'day', 'total__cumulative', true)?.get(
        '2026-09-01',
      ),
    ).toBe(BIG_DOUBLE);
    expect(
      serverLineValues(rows, 'day', 'total__cumulative')?.get('2026-09-01'),
    ).toBeNull();
  });

  it('folds splitOther with exact text in splitWhole', () => {
    const config = analysisKernelConfig({
      groups: [
        { type: AggregationGroupType.TERMS, field: 'warehouse', alias: 'wh' },
        { type: AggregationGroupType.TERMS, field: 'category', alias: 'cat' },
      ],
      metrics: [sumMetric('total')],
      chart: {
        type: 'bar',
        cartesian: { x: 'wh', splitBy: 'cat', series: [{ metric: 'total' }] },
      },
    });
    const categories = ['c1', 'c2', 'c3', 'c4', 'c5', 'c6', 'c7', 'c8', 'c9'];
    const rows: RecordData[] = categories.map((cat, idx) => ({
      wh: 'A',
      cat,
      total: idx === 0 ? BIG_INT : String(100 - idx),
    }));
    const view = projectAnalysis(def, config, rows, {
      context: { splitWhole: [{ wh: 'A', total: '9007199254741757' }] },
    });
    expect(view.chart?.type).toBe('cartesian');
    if (view.chart?.type === 'cartesian') {
      const other = view.chart.series.find(s => s.other === true);
      expect(other).toBeDefined();
      expect(view.chart.points[0]?.values[other!.key]).toBeTypeOf('number');
    }
  });

  it('charts pie, heatmap, scatter, funnel, waterfall, treemap, gauge, radar, parallel, hierarchy, sankey, calendar, themeRiver, map, boxplot, and candlestick', () => {
    const pie = projectAnalysis(
      def,
      analysisKernelConfig({
        metrics: [sumMetric('total')],
        chart: { type: 'pie', pie: { category: 'wh', value: 'total' } },
      }),
      [{ wh: 'A', total: BIG_INT }],
    ).chart;
    expect(pie?.type === 'pie' && pie.slices[0]?.value).toBe(BIG_DOUBLE);

    const heatmap = projectAnalysis(
      def,
      analysisKernelConfig({
        groups: [
          { type: AggregationGroupType.TERMS, field: 'warehouse', alias: 'wh' },
          { type: AggregationGroupType.TERMS, field: 'category', alias: 'cat' },
        ],
        metrics: [sumMetric('total')],
        chart: {
          type: 'heatmap',
          heatmap: { x: 'wh', y: 'cat', value: 'total' },
        },
      }),
      [{ wh: 'A', cat: 'X', total: BIG_DEC }],
    ).chart;
    expect(heatmap?.type === 'heatmap' && heatmap.cells[0]?.[0]).toBe(
      BIG_DEC_DOUBLE,
    );

    const scatter = projectAnalysis(
      def,
      analysisKernelConfig({
        metrics: [sumMetric('x', 'amount'), sumMetric('y', 'cost')],
        chart: { type: 'scatter', scatter: { category: 'wh', x: 'x', y: 'y' } },
      }),
      [{ wh: 'A', x: BIG_INT, y: BIG_DEC }],
    ).chart;
    expect(scatter?.type === 'scatter' && scatter.points[0]).toMatchObject({
      x: BIG_DOUBLE,
      y: BIG_DEC_DOUBLE,
    });

    const funnel = projectAnalysis(
      def,
      analysisKernelConfig({
        metrics: [sumMetric('total')],
        chart: {
          type: 'funnel',
          funnel: {
            stages: {
              from: 'group',
              category: 'wh',
              value: 'total',
              order: ['A', 'B'],
            },
          },
        },
      }),
      [
        { wh: 'A', total: BIG_INT },
        { wh: 'B', total: BIG_DEC },
      ],
    ).chart;
    expect(
      funnel?.type === 'funnel' && funnel.stages.map(s => s.value),
    ).toEqual([BIG_DOUBLE, BIG_DEC_DOUBLE]);

    const waterfall = projectAnalysis(
      def,
      analysisKernelConfig({
        metrics: [sumMetric('total')],
        chart: {
          type: 'waterfall',
          waterfall: { x: 'wh', value: 'total' },
        },
      }),
      [
        { wh: 'A', total: BIG_INT },
        { wh: 'B', total: null },
      ],
      { totals: [{ total: BIG_INT_PLUS_2 }] },
    ).chart;
    expect(waterfall?.type === 'waterfall' && waterfall.steps[0]?.value).toBe(
      BIG_DOUBLE,
    );
    expect(waterfall?.type === 'waterfall' && waterfall.total).toBe(
      Number(BIG_INT_PLUS_2),
    );

    const treemap = projectAnalysis(
      def,
      analysisKernelConfig({
        metrics: [sumMetric('total')],
        chart: {
          type: 'treemap',
          treemap: { category: 'wh', value: 'total' },
        },
      }),
      [{ wh: 'A', total: BIG_INT }],
    ).chart;
    expect(treemap?.type === 'treemap' && treemap.tiles[0]?.value).toBe(
      BIG_DOUBLE,
    );

    const gauge = projectAnalysis(
      def,
      analysisKernelConfig({
        groups: [],
        metrics: [sumMetric('total')],
        sort: [],
        chart: { type: 'gauge', gauge: { metric: 'total', max: 1e16 } },
      }),
      [{ total: BIG_INT }],
    ).chart;
    expect(gauge?.type === 'gauge' && gauge.value).toBe(BIG_DOUBLE);

    const profileMetrics: [AnalysisMetric, ...AnalysisMetric[]] = [
      sumMetric('m1', 'amount'),
      sumMetric('m2', 'cost'),
      {
        type: AggregationMetricType.COUNT,
        alias: 'm3',
      } satisfies AnalysisMetric,
    ];
    const radar = projectAnalysis(
      def,
      analysisKernelConfig({
        metrics: profileMetrics,
        chart: {
          type: 'radar',
          radar: { category: 'wh', metrics: ['m1', 'm2', 'm3'] },
        },
      }),
      [{ wh: 'A', m1: BIG_INT, m2: BIG_DEC, m3: '10' }],
    ).chart;
    expect(radar?.type === 'radar' && radar.profiles[0]?.values).toEqual([
      BIG_DOUBLE,
      BIG_DEC_DOUBLE,
      10,
    ]);

    const parallel = projectAnalysis(
      def,
      analysisKernelConfig({
        metrics: profileMetrics,
        chart: {
          type: 'parallel',
          parallel: { category: 'wh', metrics: ['m1', 'm2', 'm3'] },
        },
      }),
      [{ wh: 'A', m1: BIG_INT, m2: BIG_DEC, m3: '10' }],
    ).chart;
    expect(
      parallel?.type === 'parallel' && parallel.profiles[0]?.values,
    ).toEqual([BIG_DOUBLE, BIG_DEC_DOUBLE, 10]);

    const levelGroups = [
      { type: AggregationGroupType.TERMS, field: 'warehouse', alias: 'wh' },
      { type: AggregationGroupType.TERMS, field: 'category', alias: 'cat' },
    ];
    const sunburst = projectAnalysis(
      def,
      analysisKernelConfig({
        groups: levelGroups,
        metrics: [sumMetric('total')],
        chart: {
          type: 'sunburst',
          sunburst: { levels: ['wh', 'cat'], value: 'total' },
        },
      }),
      [{ wh: 'A', cat: 'X', total: BIG_INT }],
    ).chart;
    expect(sunburst?.type === 'sunburst' && sunburst.nodes[0]?.value).toBe(
      BIG_DOUBLE,
    );

    const sankey = projectAnalysis(
      def,
      analysisKernelConfig({
        groups: levelGroups,
        metrics: [sumMetric('total')],
        chart: {
          type: 'sankey',
          sankey: { levels: ['wh', 'cat'], value: 'total' },
        },
      }),
      [{ wh: 'A', cat: 'X', total: BIG_INT }],
    ).chart;
    expect(sankey?.type === 'sankey' && sankey.links[0]?.value).toBe(
      BIG_DOUBLE,
    );

    const calendar = projectAnalysis(
      def,
      analysisKernelConfig({
        groups: [
          {
            type: AggregationGroupType.DATE_HISTOGRAM,
            field: 'createdAt',
            unit: AggregationDateUnit.DAY,
            alias: 'day',
          },
        ],
        metrics: [sumMetric('total')],
        sort: [{ alias: 'day', direction: SortDirection.ASC }],
        chart: {
          type: 'calendar',
          calendar: { date: 'day', value: 'total' },
        },
      }),
      [{ day: '2026-09-01', total: BIG_INT }],
    ).chart;
    expect(calendar?.type === 'calendar' && calendar.days[0]?.value).toBe(
      BIG_DOUBLE,
    );

    const river = projectAnalysis(
      def,
      analysisKernelConfig({
        groups: [
          {
            type: AggregationGroupType.DATE_HISTOGRAM,
            field: 'createdAt',
            unit: AggregationDateUnit.DAY,
            alias: 'day',
          },
          { type: AggregationGroupType.TERMS, field: 'warehouse', alias: 'wh' },
        ],
        metrics: [sumMetric('total')],
        sort: [{ alias: 'day', direction: SortDirection.ASC }],
        chart: {
          type: 'themeRiver',
          themeRiver: { x: 'day', splitBy: 'wh', value: 'total' },
        },
      }),
      [{ day: '2026-09-01', wh: 'A', total: BIG_INT }],
    ).chart;
    expect(river?.type === 'themeRiver' && river.values[0]?.[0]).toBe(
      BIG_DOUBLE,
    );

    const map = projectAnalysis(
      def,
      analysisKernelConfig({
        metrics: [sumMetric('total')],
        chart: {
          type: 'map',
          map: { region: 'wh', value: 'total', map: 'china' },
        },
      }),
      [{ wh: 'Beijing', total: BIG_INT }],
    ).chart;
    expect(map?.type === 'map' && map.regions[0]?.value).toBe(BIG_DOUBLE);

    const boxplot = projectAnalysis(
      def,
      analysisKernelConfig({
        metrics: [
          {
            type: AggregationMetricType.NUMERIC,
            function: AggregationFunction.MIN,
            expression: {
              type: AggregationExpressionType.FIELD,
              field: 'amount',
            },
            alias: 'low',
          },
          {
            type: AggregationMetricType.PERCENTILE,
            percentile: 25,
            expression: {
              type: AggregationExpressionType.FIELD,
              field: 'amount',
            },
            alias: 'q1',
          },
          {
            type: AggregationMetricType.PERCENTILE,
            percentile: 50,
            expression: {
              type: AggregationExpressionType.FIELD,
              field: 'amount',
            },
            alias: 'med',
          },
          {
            type: AggregationMetricType.PERCENTILE,
            percentile: 75,
            expression: {
              type: AggregationExpressionType.FIELD,
              field: 'amount',
            },
            alias: 'q3',
          },
          {
            type: AggregationMetricType.NUMERIC,
            function: AggregationFunction.MAX,
            expression: {
              type: AggregationExpressionType.FIELD,
              field: 'amount',
            },
            alias: 'high',
          },
        ],
        chart: {
          type: 'boxplot',
          boxplot: {
            category: 'wh',
            low: 'low',
            q1: 'q1',
            median: 'med',
            q3: 'q3',
            high: 'high',
          },
        },
      }),
      [
        {
          wh: 'A',
          low: BIG_INT,
          q1: BIG_INT,
          med: BIG_INT,
          q3: BIG_INT,
          high: BIG_INT_PLUS_2,
        },
      ],
    ).chart;
    expect(boxplot?.type === 'boxplot' && boxplot.boxes[0]).toMatchObject({
      low: BIG_DOUBLE,
      high: Number(BIG_INT_PLUS_2),
    });

    const candle = projectAnalysis(
      def,
      analysisKernelConfig({
        groups: [
          {
            type: AggregationGroupType.DATE_HISTOGRAM,
            field: 'createdAt',
            unit: AggregationDateUnit.DAY,
            alias: 'day',
          },
        ],
        metrics: [
          fieldMetric(AggregationMetricType.FIRST, 'open', 'amount'),
          {
            type: AggregationMetricType.NUMERIC,
            function: AggregationFunction.MAX,
            expression: {
              type: AggregationExpressionType.FIELD,
              field: 'amount',
            },
            alias: 'high',
          },
          {
            type: AggregationMetricType.NUMERIC,
            function: AggregationFunction.MIN,
            expression: {
              type: AggregationExpressionType.FIELD,
              field: 'amount',
            },
            alias: 'low',
          },
          fieldMetric(AggregationMetricType.LAST, 'close', 'amount'),
        ],
        sort: [{ alias: 'day', direction: SortDirection.ASC }],
        chart: {
          type: 'candlestick',
          candlestick: {
            x: 'day',
            open: 'open',
            high: 'high',
            low: 'low',
            close: 'close',
          },
        },
      }),
      [
        {
          day: '2026-09-01',
          open: BIG_INT,
          high: BIG_INT_PLUS_2,
          low: BIG_INT,
          close: BIG_INT_PLUS_2,
        },
      ],
    ).chart;
    // Both FIRST and LAST over `amount` (`kind: 'number'`) are charted (#9152)!
    expect(candle?.type === 'candlestick' && candle.candles[0]).toMatchObject({
      open: BIG_DOUBLE,
      close: Number(BIG_INT_PLUS_2),
    });
  });

  it('charts ANY/FIRST/LAST of a number field past 2^53 but leaves a string field unmeasured (#9152)', () => {
    const config = analysisKernelConfig({
      metrics: [
        fieldMetric(AggregationMetricType.LAST, 'lastAmount', 'amount'),
        fieldMetric(AggregationMetricType.ANY, 'anyCode', 'storeCode'),
      ],
      chart: {
        type: 'bar',
        cartesian: {
          x: 'wh',
          series: [{ metric: 'lastAmount' }, { metric: 'anyCode' }],
        },
      },
    });
    const view = projectAnalysis(def, config, [
      { wh: 'A', lastAmount: BIG_INT, anyCode: BIG_INT },
      { wh: 'B', lastAmount: BIG_DEC, anyCode: '42' },
    ]);
    expect(view.chart?.type).toBe('cartesian');
    if (view.chart?.type === 'cartesian') {
      expect(view.chart.points[0]?.values).toEqual({
        lastAmount: BIG_DOUBLE,
        anyCode: null,
      });
      expect(view.chart.points[1]?.values).toEqual({
        lastAmount: BIG_DEC_DOUBLE,
        anyCode: null,
      });
    }
    // Without numericMetrics in ShapeContext, direct shapeChart leaves value metrics unmeasured.
    const direct = shapeChart(config, [
      { wh: 'A', lastAmount: BIG_INT, anyCode: BIG_INT },
    ]);
    expect(
      direct?.type === 'cartesian' && direct.points[0]?.values.lastAmount,
    ).toBeNull();
  });
});

describe('metric card exact text, sums, and deltas (#9149, #9152)', () => {
  const def = typedDefinition();

  it('keeps exact headline text, exposes measured double, and leaves string digits unmeasured', () => {
    const ungrouped = analysisKernelConfig({
      groups: [],
      metrics: [
        sumMetric('total'),
        fieldMetric(AggregationMetricType.ANY, 'code', 'storeCode'),
      ],
      sort: [],
      chart: {
        type: 'metric',
        metric: { metric: 'total', target: 1e16 },
      },
    });
    const view = projectAnalysis(def, ungrouped, [{ total: BIG_INT }]);
    expect(view.chart).toMatchObject({
      type: 'metric',
      value: BIG_INT,
      measured: BIG_DOUBLE,
      target: 1e16,
    });

    const plain = projectAnalysis(def, ungrouped, [{ total: 42 }])
      .chart as MetricCardData;
    expect(plain.value).toBe(42);
    expect(plain.measured).toBeUndefined();

    const stringCard = projectAnalysis(
      def,
      analysisKernelConfig({
        groups: [],
        metrics: [fieldMetric(AggregationMetricType.ANY, 'code', 'storeCode')],
        sort: [],
        chart: { type: 'metric', metric: { metric: 'code', target: 100 } },
      }),
      [{ code: BIG_INT }],
    ).chart as MetricCardData;
    expect(stringCard.value).toBe(BIG_INT);
    expect(stringCard.measured).toBeUndefined();
  });

  it('sums buckets in exact decimal arithmetic when headline is whole without totals', () => {
    const wholeConfig = analysisKernelConfig({
      groups: [
        {
          type: AggregationGroupType.DATE_HISTOGRAM,
          field: 'createdAt',
          unit: AggregationDateUnit.DAY,
          alias: 'day',
        },
      ],
      metrics: [sumMetric('total')],
      sort: [{ alias: 'day', direction: SortDirection.ASC }],
      chart: {
        type: 'metric',
        metric: {
          metric: 'total',
          trend: { x: 'day', headline: 'whole' },
        },
      },
    });

    // Held values whose sum crosses 2^53: '9007199254740994' + 1 = '9007199254740995' (exact, never 9007199254740996!)
    const crossed = projectAnalysis(def, wholeConfig, [
      { day: '2026-09-01', total: BIG_EVEN },
      { day: '2026-09-02', total: 1 },
    ]).chart as MetricCardData;
    expect(crossed.value).toBe(BIG_INT_PLUS_2);
    expect(crossed.measured).toBe(Number(BIG_INT_PLUS_2));
    expect(crossed.trend?.map(p => p.value)).toEqual([Number(BIG_EVEN), 1]);

    // Unheld + held whose exact sum fits in a double: '9007199254740993' + 1 = 9007199254740994
    const heldAgain = projectAnalysis(def, wholeConfig, [
      { day: '2026-09-01', total: BIG_INT },
      { day: '2026-09-02', total: 1 },
    ]).chart as MetricCardData;
    expect(heldAgain.value).toBe(9007199254740994);
    expect(heldAgain.measured).toBeUndefined();

    // High-precision decimal sum
    const decimal = projectAnalysis(def, wholeConfig, [
      { day: '2026-09-01', total: BIG_DEC },
      { day: '2026-09-02', total: '0.0001' },
    ]).chart as MetricCardData;
    expect(decimal.value).toBe('123456789012345.679');
    expect(decimal.measured).toBe(Number('123456789012345.679'));

    // Derived metrics over summed exact-text operands (ADD, SUBTRACT, MULTIPLY, DIVIDE)
    const derivedConfig = (
      operator: (typeof AggregationExpressionOperator)[keyof typeof AggregationExpressionOperator],
    ) =>
      analysisKernelConfig({
        groups: [
          {
            type: AggregationGroupType.DATE_HISTOGRAM,
            field: 'createdAt',
            unit: AggregationDateUnit.DAY,
            alias: 'day',
          },
        ],
        metrics: [
          sumMetric('a', 'amount'),
          sumMetric('b', 'cost'),
          {
            type: AggregationMetricType.DERIVED,
            alias: 'expr',
            expression: {
              type: DerivedExpressionType.BINARY,
              operator,
              left: { type: DerivedExpressionType.METRIC_REF, metric: 'a' },
              right: { type: DerivedExpressionType.METRIC_REF, metric: 'b' },
            },
          },
        ],
        sort: [{ alias: 'day', direction: SortDirection.ASC }],
        chart: {
          type: 'metric',
          metric: { metric: 'expr', trend: { x: 'day', headline: 'whole' } },
        },
      });

    const addCard = projectAnalysis(
      def,
      derivedConfig(AggregationExpressionOperator.ADD),
      [{ day: '2026-09-01', a: BIG_EVEN, b: 1 }],
    ).chart as MetricCardData;
    expect(addCard.value).toBe(BIG_INT_PLUS_2);

    const subCard = projectAnalysis(
      def,
      derivedConfig(AggregationExpressionOperator.SUBTRACT),
      [{ day: '2026-09-01', a: BIG_INT_PLUS_2, b: BIG_INT }],
    ).chart as MetricCardData;
    expect(subCard.value).toBe(2);

    const mulCard = projectAnalysis(
      def,
      derivedConfig(AggregationExpressionOperator.MULTIPLY),
      [{ day: '2026-09-01', a: BIG_EVEN, b: 2 }],
    ).chart as MetricCardData;
    expect(mulCard.value).toBe(Number(BIG_EVEN) * 2);

    const divCard = projectAnalysis(
      def,
      derivedConfig(AggregationExpressionOperator.DIVIDE),
      [{ day: '2026-09-01', a: BIG_EVEN, b: 2 }],
    ).chart as MetricCardData;
    expect(divCard.value).toBe(Number(BIG_EVEN) / 2);

    const divZeroCard = projectAnalysis(
      def,
      derivedConfig(AggregationExpressionOperator.DIVIDE),
      [{ day: '2026-09-01', a: BIG_EVEN, b: 0 }],
    ).chart as MetricCardData;
    expect(divZeroCard.value).toBeNull();

    // Mixed-currency exact-text buckets in whole sum yield null; single-currency keeps sum
    const mixedWhole = projectAnalysis(def, wholeConfig, [
      {
        day: '2026-09-01',
        total: 100,
        total__currencies: 1,
        total__currency: 'CNY',
      },
      {
        day: '2026-09-02',
        total: BIG_INT,
        total__currencies: 1,
        total__currency: 'JPY',
      },
    ]).chart as MetricCardData;
    expect(mixedWhole.value).toBeNull();

    const singleCurrencyWhole = projectAnalysis(def, wholeConfig, [
      {
        day: '2026-09-01',
        total: BIG_EVEN,
        total__currencies: 1,
        total__currency: 'JPY',
      },
      {
        day: '2026-09-02',
        total: 1,
        total__currencies: 1,
        total__currency: 'JPY',
      },
    ]).chart as MetricCardData;
    expect(singleCurrencyWhole.value).toBe(BIG_INT_PLUS_2);

    // Held exact diff from 0 yields ratio: null
    const fromZeroPeriod = projectAnalysis(
      def,
      analysisKernelConfig({
        groups: [
          {
            type: AggregationGroupType.DATE_HISTOGRAM,
            field: 'createdAt',
            unit: AggregationDateUnit.DAY,
            alias: 'day',
          },
        ],
        metrics: [sumMetric('total')],
        sort: [{ alias: 'day', direction: SortDirection.ASC }],
        chart: {
          type: 'metric',
          metric: { metric: 'total', trend: { x: 'day', headline: 'last' } },
        },
      }),
      [
        { day: '2026-09-01', total: 0 },
        { day: '2026-09-02', total: '10' },
      ],
      { context: { now: new Date('2026-09-05T00:00:00Z'), timeZone: 'UTC' } },
    ).chart as MetricCardData;
    expect(fromZeroPeriod.period?.change).toEqual({ delta: 10, ratio: null });
  });

  it('computes exact period, year-ago, and compare deltas without double cancellation or rounded lies', () => {
    const periodConfig = analysisKernelConfig({
      groups: [
        {
          type: AggregationGroupType.DATE_HISTOGRAM,
          field: 'createdAt',
          unit: AggregationDateUnit.DAY,
          alias: 'day',
        },
      ],
      metrics: [sumMetric('total')],
      sort: [{ alias: 'day', direction: SortDirection.ASC }],
      chart: {
        type: 'metric',
        metric: { metric: 'total', trend: { x: 'day', headline: 'last' } },
      },
    });

    // Exact diff +2 (double subtraction would give +4)
    const exactDiff = projectAnalysis(
      def,
      periodConfig,
      [
        { day: '2026-09-01', total: BIG_INT },
        { day: '2026-09-02', total: BIG_INT_PLUS_2 },
      ],
      { context: { now: new Date('2026-09-05T00:00:00Z'), timeZone: 'UTC' } },
    ).chart as MetricCardData;
    expect(exactDiff.value).toBe(BIG_INT_PLUS_2);
    expect(exactDiff.period?.change).toEqual({
      delta: 2,
      ratio: 2 / BIG_DOUBLE,
    });

    // Diff exceeding double precision ('9007199254740993' - 0) yields null rather than a rounded delta
    const unheldDiff = projectAnalysis(
      def,
      periodConfig,
      [
        { day: '2026-09-01', total: 0 },
        { day: '2026-09-02', total: BIG_INT },
      ],
      { context: { now: new Date('2026-09-05T00:00:00Z'), timeZone: 'UTC' } },
    ).chart as MetricCardData;
    expect(unheldDiff.period?.change).toBeNull();

    // Year-ago change over exact text (SUM via projectAnalysis, and LAST of a number field via shapeChart, #9152)
    const yearAgoSumConfig = analysisKernelConfig({
      groups: [
        {
          type: AggregationGroupType.DATE_HISTOGRAM,
          field: 'createdAt',
          unit: AggregationDateUnit.DAY,
          alias: 'day',
        },
      ],
      metrics: [sumMetric('total')],
      sort: [{ alias: 'day', direction: SortDirection.ASC }],
      chart: {
        type: 'metric',
        metric: {
          metric: 'total',
          trend: { x: 'day', headline: 'last', against: 'previous-year' },
        },
      },
    });
    const yearAgoSumCard = projectAnalysis(
      def,
      yearAgoSumConfig,
      [
        {
          day: '2026-09-02',
          total: BIG_INT_PLUS_2,
          total__previousYear: BIG_INT,
        },
      ],
      { context: { now: new Date('2026-09-05T00:00:00Z'), timeZone: 'UTC' } },
    ).chart as MetricCardData;
    expect(yearAgoSumCard.value).toBe(BIG_INT_PLUS_2);
    expect(yearAgoSumCard.period?.change).toEqual({
      delta: 2,
      ratio: 2 / BIG_DOUBLE,
    });

    const yearAgoLastConfig = analysisKernelConfig({
      groups: [
        {
          type: AggregationGroupType.DATE_HISTOGRAM,
          field: 'createdAt',
          unit: AggregationDateUnit.DAY,
          alias: 'day',
        },
      ],
      metrics: [
        fieldMetric(AggregationMetricType.LAST, 'lastAmount', 'amount'),
      ],
      sort: [{ alias: 'day', direction: SortDirection.ASC }],
      chart: {
        type: 'metric',
        metric: {
          metric: 'lastAmount',
          trend: { x: 'day', headline: 'last', against: 'previous-year' },
        },
      },
    });
    const yearAgoCard = shapeChart(
      yearAgoLastConfig,
      [
        {
          day: '2026-09-02',
          lastAmount: BIG_INT_PLUS_2,
          lastAmount__previousYear: BIG_INT,
        },
      ],
      undefined,
      {
        now: new Date('2026-09-05T00:00:00Z'),
        timeZone: 'UTC',
        numericMetrics: ['lastAmount'],
      },
    ) as MetricCardData;
    expect(yearAgoCard.value).toBe(BIG_INT_PLUS_2);
    expect(yearAgoCard.period?.change).toEqual({
      delta: 2,
      ratio: 2 / BIG_DOUBLE,
    });

    // Compare delta & percent modes
    const compareConfig = (mode: 'delta' | 'percent') =>
      analysisKernelConfig({
        groups: [],
        metrics: [sumMetric('a', 'amount'), sumMetric('b', 'cost')],
        sort: [],
        chart: {
          type: 'metric',
          metric: { metric: 'a', compare: { metric: 'b', mode } },
        },
      });

    expect(
      (
        projectAnalysis(def, compareConfig('delta'), [
          { a: BIG_INT_PLUS_2, b: BIG_INT },
        ]).chart as MetricCardData
      ).compare?.delta,
    ).toBe(2);

    expect(
      (
        projectAnalysis(def, compareConfig('delta'), [{ a: BIG_INT, b: 0 }])
          .chart as MetricCardData
      ).compare?.delta,
    ).toBeNull();

    expect(
      (
        projectAnalysis(def, compareConfig('percent'), [
          { a: '18014398509481986', b: BIG_INT },
        ]).chart as MetricCardData
      ).compare?.delta,
    ).toBeCloseTo(1, 10);

    expect(
      (
        projectAnalysis(def, compareConfig('percent'), [{ a: BIG_INT, b: 0 }])
          .chart as MetricCardData
      ).compare?.delta,
    ).toBeNull();
  });
});

describe('currency-crossing checks over exact text (#9149, #9039)', () => {
  it('detects mixed currencies across rows in currenciesAcross, shareRefusals, and drawnResultIssues', () => {
    const config = analysisKernelConfig({
      metrics: [sumMetric('total')],
      chart: { type: 'pie', pie: { category: 'wh', value: 'total' } },
    });
    const rows: RecordData[] = [
      { wh: 'A', total: 100, total__currencies: 1, total__currency: 'CNY' },
      { wh: 'B', total: BIG_INT, total__currencies: 1, total__currency: 'JPY' },
    ];
    expect(currenciesAcross('total', config, rows)).toBe(true);
    expect(shareRefusals(config, rows).map(i => i.code)).toEqual([
      'chart.pie.not-additive',
    ]);

    const stackedConfig = analysisKernelConfig({
      groups: [
        { type: AggregationGroupType.TERMS, field: 'warehouse', alias: 'wh' },
        { type: AggregationGroupType.TERMS, field: 'category', alias: 'cat' },
      ],
      metrics: [sumMetric('total')],
      chart: {
        type: 'bar',
        cartesian: {
          x: 'wh',
          splitBy: 'cat',
          series: [{ metric: 'total', stack: 's' }],
        },
      },
    });
    const stackedRows: RecordData[] = [
      {
        wh: 'A',
        cat: 'X',
        total: 100,
        total__currencies: 1,
        total__currency: 'CNY',
      },
      {
        wh: 'A',
        cat: 'Y',
        total: BIG_INT,
        total__currencies: 1,
        total__currency: 'JPY',
      },
    ];
    expect(shareRefusals(stackedConfig, stackedRows).map(i => i.code)).toEqual([
      'chart.cartesian.percent-not-additive',
    ]);

    // drawnResultIssues uses numericColumns from view columns
    const view = projectAnalysis(
      typedDefinition(),
      { ...config, layout: 'table' },
      rows,
    );
    const issues = drawnResultIssues({
      draft: config,
      result: {
        config: { ...config, layout: 'table' },
        data: { kind: 'analysis', view, issues: [] },
      },
    });
    expect(issues.map(i => i.code)).toContain('chart.pie.not-additive');
  });
});
