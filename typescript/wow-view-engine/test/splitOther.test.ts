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

import {
  AGGREGATION_LIMITS,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  AggregationExpressionType,
  SortDirection,
  ComparisonOperator,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it, vi } from 'vitest';
import {
  builtinFieldKindRegistry,
  DEFAULT_RUNTIME_LIMITS,
  type AnalysisMetric,
  type AnalysisViewConfig,
  type CartesianData,
  type RecordData,
} from '../src/index.js';
import { fitCharts } from '../src/analysis/fitCharts.js';
import { shapeChart } from '../src/analysis/chart.js';
import { validateChart } from '../src/analysis/validateChart.js';
import { OTHER_SERIES_KEY } from '../src/analysis/chartRows.js';
import {
  foldOther,
  foldsSplit,
  splitWholeConfig,
} from '../src/analysis/splitOther.js';
import { dataViewRuntime } from '../src/runtime/recordRuntime.js';
import { RequestRunner } from '../src/runtime/requestRunner.js';
import { recordSource } from '../src/runtime/source.js';
import {
  analysisConfig,
  nextTask,
  ordersDefinition,
  testEnvironment,
  testLabels,
  testSource,
} from './fixtures.js';

/**
 * A split past the palette (D33 Q56, settling Q9): a metric that adds up
 * draws its seven largest series and a grey 「其他」 measured against the
 * axis's whole, from one more query only when it is needed; one that does
 * not is drawn whole and says its colours repeat; and a pie is only ever of
 * a metric that adds up.
 */

const SUM: AnalysisMetric = {
  alias: 'amount',
  type: AggregationMetricType.NUMERIC,
  function: AggregationFunction.SUM,
  expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
};
const AVG: AnalysisMetric = {
  ...SUM,
  function: AggregationFunction.AVG,
} as AnalysisMetric;

function split(
  metric: AnalysisMetric = SUM,
  overrides: Partial<AnalysisViewConfig> = {},
): AnalysisViewConfig {
  return analysisConfig({
    groups: [
      {
        alias: 'warehouse',
        field: 'warehouse',
        type: AggregationGroupType.TERMS,
      },
      { alias: 'status', field: 'status', type: AggregationGroupType.TERMS },
    ],
    metrics: [metric],
    sort: [{ alias: 'status', direction: SortDirection.ASC }],
    layout: 'chart',
    chart: {
      type: 'bar',
      cartesian: {
        x: 'warehouse',
        splitBy: 'status',
        series: [{ metric: 'amount' }],
      },
    },
    ...overrides,
  });
}

/** Two warehouses, `count` statuses each; status `s<i>` sums to i + 1. */
function rows(count: number): RecordData[] {
  return ['CN', 'US'].flatMap(warehouse =>
    Array.from({ length: count }, (_, index) => ({
      warehouse,
      status: `s${index}`,
      amount: index + 1,
    })),
  );
}

describe('foldsSplit', () => {
  it('asks only of a cartesian split whose metric adds up, past the palette', () => {
    expect(foldsSplit(split(), rows(9))).toBe(true);
    // Eight values each wear a colour of their own.
    expect(foldsSplit(split(), rows(8))).toBe(false);
    // An average of the rest is no average of anything.
    expect(foldsSplit(split(AVG), rows(9))).toBe(false);
    // 「只保留」 dropped groups by their numbers: the whole would count them.
    expect(
      foldsSplit(
        split(SUM, {
          having: {
            type: 'COMPARISON',
            operator: ComparisonOperator.GT,
            left: { type: 'METRIC', alias: 'amount' },
            right: { type: 'LITERAL', value: 0 },
          } as never,
        }),
        rows(9),
      ),
    ).toBe(false);
    const unsplit = split();
    unsplit.chart = {
      type: 'bar',
      cartesian: { x: 'warehouse', series: [{ metric: 'amount' }] },
    };
    expect(foldsSplit(unsplit, rows(9))).toBe(false);
    expect(foldsSplit({ ...split(), chart: { type: 'pie' } }, rows(9))).toBe(
      false,
    );
  });
});

describe('splitWholeConfig', () => {
  it('groups by the axis alone and asks for every category', () => {
    const whole = splitWholeConfig(ordersDefinition(), split());
    expect(whole.groups.map(group => group.alias)).toEqual(['warehouse']);
    expect(whole.sort).toEqual([]);
    // Up to what the server admits (D42), not Wow's own 10,000: a whole a
    // server refuses folds nothing.
    expect(whole.limit).toBe(DEFAULT_RUNTIME_LIMITS.maxAnalysisRows);
    expect(whole.table.totals).toBe(false);
    // A host that raised the guard raises the runtime's with it.
    expect(
      splitWholeConfig(ordersDefinition(), split(), {
        maxAnalysisRows: 5000,
      }).limit,
    ).toBe(5000);
    expect(
      splitWholeConfig(ordersDefinition(), split(), {
        maxAnalysisRows: Number.POSITIVE_INFINITY,
      }).limit,
    ).toBe(AGGREGATION_LIMITS.MAX_LIMIT);
  });
});

describe('shapeChart: a split past the palette', () => {
  const whole = [
    { warehouse: 'CN', amount: 100 },
    { warehouse: 'US', amount: 45 },
  ];

  it('draws the seven largest series, then 「其他」 as the whole less them', () => {
    const data = shapeChart(split(), rows(9), undefined, {
      splitWhole: whole,
    }) as CartesianData;

    expect(data.series).toHaveLength(8);
    // s2 … s8 are the largest, drawn largest first — not in the order
    // they came, which was by key.
    expect(data.series.slice(0, 7).map(entry => entry.label)).toEqual([
      's8',
      's7',
      's6',
      's5',
      's4',
      's3',
      's2',
    ]);
    const other = data.series[7];
    expect(other).toMatchObject({ key: OTHER_SERIES_KEY, other: true });
    // 3 + … + 9 = 42 kept: CN's whole of 100 leaves 58, US's 45 leaves 3.
    expect(data.points.map(point => point.values[OTHER_SERIES_KEY])).toEqual([
      58, 3,
    ]);
    expect(data.crowded).toBeUndefined();
  });

  it('keeps the cents of a rest of eleven digits and more, as a number and as exact text (#9906)', () => {
    // Nine series, so seven are kept: s2 … s8 add up to 1,000,000.00.
    const amounts = [
      1, 2, 100000, 150000, 150000, 150000, 150000, 150000, 150000,
    ];
    const parts = amounts.map((amount, index) => ({
      warehouse: 'CN',
      status: `s${index}`,
      amount,
    }));
    const other = (amount: number | string) =>
      (
        shapeChart(split(), parts, undefined, {
          splitWhole: [{ warehouse: 'CN', amount }],
        }) as CartesianData
      ).points[0].values[OTHER_SERIES_KEY];

    expect(other(98765432109.87)).toBe(98764432109.87);
    expect(other('98765432109.87')).toBe(98764432109.87);
    expect(other('9876543210987.65')).toBe(9876542210987.65);
    // A rest below a billionth of the whole is a rest all the same: only a
    // double sum's residue is nothing.
    expect(other(1000000.0001)).toBe(0.0001);
    expect(other('1000000.0001')).toBe(0.0001);
  });

  it('reads folded split parts from their exact row texts rather than rounded doubles (#10105)', () => {
    // 10000000000000001 exceeds Number.MAX_SAFE_INTEGER (9007199254740991) and
    // rounds to 10000000000000000 as a JS double; exact row texts keep the 1.
    const partTexts = [
      '1',
      '2',
      '10000000000000001',
      '100',
      '100',
      '100',
      '100',
      '100',
      '100',
    ];
    const partRows = partTexts.map((amount, index) => ({
      warehouse: 'CN',
      status: `s${index}`,
      amount,
    }));
    const data = shapeChart(split(), partRows, undefined, {
      // Exact sum of the 7 kept series (s2..s8) is 10000000000000601; plus 3 = 10000000000000604.
      splitWhole: [{ warehouse: 'CN', amount: '10000000000000604' }],
    }) as CartesianData;
    expect(data.points[0].values[OTHER_SERIES_KEY]).toBe(3);
  });

  it('uses the gap-filled zero for a filled kept series rather than reading row text (#10105)', () => {
    const series = Array.from({ length: 9 }, (_, i) => ({
      key: `s${i}`,
      label: `s${i}`,
      metric: 'amount',
    }));
    const cnValues = Object.fromEntries(
      series.map((entry, i) => [entry.key, i === 8 ? 0 : (i + 1) * 10]),
    );
    const usValues = Object.fromEntries(
      series.map((entry, i) => [entry.key, i === 8 ? 1000 : i + 1]),
    );
    const data: CartesianData = {
      type: 'cartesian',
      chart: 'bar',
      series,
      points: [
        { x: 'CN', values: cnValues, filled: ['s8'] },
        { x: 'US', values: usValues },
      ],
    };
    const readOff = new Map([
      ['s8', new Map([['CN', { warehouse: 'CN', amount: '999' }]])],
    ]);
    const folded = foldOther(
      data,
      split(),
      [
        { warehouse: 'CN', amount: 350 },
        { warehouse: 'US', amount: 1050 },
      ],
      ['amount'],
      readOff,
    );
    // On CN, kept series are s8 (filled=0, ignoring readOff 999) + s7..s2 (80+70+60+50+40+30 = 330); 350 - 330 = 20.
    expect(folded.points[0].values[OTHER_SERIES_KEY]).toBe(20);
  });

  it('draws no 「其他」 where the parts make up the whole, float residue and all', () => {
    // Seven parts that add up to the whole, and two more that are nothing:
    // summed in another order, the whole less the seven left 9.3e-12, and
    // the recommended bar chart drew 「-¥0.0000000000349」 (R2-19).
    const amounts = [1234567.89, 0.1, 0.2, 0.3, 123.45, 67.89, 0.07, 0, 0];
    const parts = amounts.map((amount, index) => ({
      warehouse: 'CN',
      status: `s${index}`,
      amount,
    }));
    const total = [...amounts].reverse().reduce((sum, part) => sum + part, 0);
    const data = shapeChart(split(), parts, undefined, {
      splitWhole: [{ warehouse: 'CN', amount: total }],
    }) as CartesianData;
    expect(data.points.map(point => point.values[OTHER_SERIES_KEY])).toEqual([
      0,
    ]);
    // A rest that is there is kept, to the cent.
    const more = shapeChart(split(), parts, undefined, {
      splitWhole: [{ warehouse: 'CN', amount: total + 0.01 }],
    }) as CartesianData;
    expect(more.points[0].values[OTHER_SERIES_KEY]).toBeCloseTo(0.01, 9);
  });

  it('draws nothing for a rest it cannot know', () => {
    const data = shapeChart(split(), rows(9), undefined, {
      splitWhole: [{ warehouse: 'CN', amount: 100 }],
    }) as CartesianData;
    expect(data.points.map(point => point.values[OTHER_SERIES_KEY])).toEqual([
      58,
      null,
    ]);
  });

  it('draws every series of a metric that does not add up, and says so', () => {
    const data = shapeChart(split(AVG), rows(9)) as CartesianData;
    expect(data.series).toHaveLength(9);
    expect(data.series.some(entry => entry.other)).toBe(false);
    expect(data.crowded).toBe(true);
  });

  it('draws every series where the whole never came', () => {
    const data = shapeChart(split(), rows(9)) as CartesianData;
    expect(data.series).toHaveLength(9);
    expect(data.crowded).toBe(true);
  });
});

describe('a pie of a metric that does not add up (Q9)', () => {
  it('is greyed with why, and refused when saved', () => {
    const fits = fitCharts({
      groups: [
        {
          alias: 'warehouse',
          field: 'warehouse',
          type: AggregationGroupType.TERMS,
        },
      ],
      metrics: [AVG],
    });
    expect(fits.pie).toEqual({
      available: false,
      reason: 'chart.fit.needs-share',
    });
    const pie = analysisConfig({
      metrics: [AVG],
      chart: { type: 'pie', pie: { category: 'warehouse', value: 'amount' } },
    });
    expect(validateChart(pie).map(found => found.code)).toEqual([
      'chart.pie.not-additive',
    ]);
  });
});

describe('the runtime asks for the whole only when a split needs it', () => {
  function run(
    config: AnalysisViewConfig,
    answer: RecordData[],
    whole: () => Promise<{ rows: RecordData[] }> = () =>
      Promise.resolve({ rows: [{ warehouse: 'CN', amount: 100 }] }),
  ) {
    const aggregate = vi
      .fn()
      .mockImplementationOnce((_query, options) => {
        options?.onFreshness?.('current');
        return Promise.resolve({ rows: answer });
      })
      .mockImplementationOnce((_query, options) =>
        whole().then(result => {
          options?.onFreshness?.('current');
          return result;
        }),
      );
    const failures: unknown[] = [];
    const runtime = dataViewRuntime({
      id: 'split-1',
      definition: ordersDefinition({
        analysis: {
          count: true,
          fields: [
            {
              field: 'warehouse',
              groups: [AggregationGroupType.TERMS],
              functions: [],
            },
            {
              field: 'status',
              groups: [AggregationGroupType.TERMS],
              functions: [],
            },
            {
              field: 'amount',
              groups: [],
              functions: [AggregationFunction.SUM],
            },
          ],
        },
      }),
      config,
      title: 'Split',
      scope: 'personal',
      saved: null,
      kinds: builtinFieldKindRegistry,
      limits: DEFAULT_RUNTIME_LIMITS,
      environment: {
        ...testEnvironment().environment,
        onError: event => failures.push(event),
      },
      source: recordSource(testSource({ aggregate })),
      runner: new RequestRunner(),
      labels: testLabels(),
    });
    return { runtime, aggregate, failures };
  }

  it('runs one more query, grouped by the axis, past the palette', async () => {
    const { runtime, aggregate } = run(split(), rows(9).slice(0, 9));
    runtime.apply();
    await nextTask();
    await nextTask();

    expect(runtime.getSnapshot().issues).toEqual([]);
    expect(aggregate).toHaveBeenCalledTimes(2);
    const second = aggregate.mock.calls[1][0] as { groupBy?: unknown[] };
    expect(second.groupBy).toHaveLength(1);
    const data = runtime.getSnapshot().result?.data;
    if (data?.kind !== 'analysis') throw new Error('expected an analysis');
    expect(data.view.splitWhole).toEqual([{ warehouse: 'CN', amount: 100 }]);
    const chart = data.view.chart as CartesianData;
    expect(chart.series[chart.series.length - 1]?.other).toBe(true);
  });

  it('says so when the source refuses the whole, and draws every series (D42)', async () => {
    const { runtime, aggregate, failures } = run(split(), rows(9), () =>
      Promise.reject(
        new Error(
          'HTTP aggregation query limit[10000] must be between 1 and 1000.',
        ),
      ),
    );
    runtime.apply();
    await nextTask();
    await nextTask();
    await nextTask();

    expect(aggregate).toHaveBeenCalledTimes(2);
    // Asked for no more than a default server admits.
    expect(aggregate.mock.calls[1][0]).toMatchObject({
      limit: DEFAULT_RUNTIME_LIMITS.maxAnalysisRows,
    });
    const result = runtime.getSnapshot().result;
    if (result?.data.kind !== 'analysis')
      throw new Error('expected an analysis');
    // The rows are there; the chart is the crowded one, and it says why.
    expect(result.data.view.splitWhole).toBeUndefined();
    expect((result.data.view.chart as CartesianData).crowded).toBe(true);
    expect(result.data.issues).toEqual([
      {
        code: 'analysis.split.whole-failed',
        path: ['chart', 'cartesian', 'splitBy'],
        params: {
          reason:
            'HTTP aggregation query limit[10000] must be between 1 and 1000.',
        },
        severity: 'warning',
      },
    ]);
    // And the host is told, as of any query that failed beside the rows.
    expect(failures).toEqual([
      expect.objectContaining({
        kind: 'query',
        context: expect.objectContaining({ operation: 'split' }),
      }),
    ]);
  });

  it('runs no second query within the palette', async () => {
    const { runtime, aggregate } = run(split(), rows(8));
    runtime.apply();
    await nextTask();
    await nextTask();
    expect(aggregate).toHaveBeenCalledTimes(1);
  });
});
