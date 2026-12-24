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
  AggregationDateUnit,
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  ComparisonOperator,
  FilterOperator,
  HavingExpressionType,
  SortDirection,
  WindowFunction,
  type AggregationQuery,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it } from 'vitest';
import {
  builtinFieldKindRegistry,
  DEFAULT_RUNTIME_LIMITS,
  type AnalysisGroup,
  type AnalysisMetric,
  type AnalysisViewConfig,
  type CartesianData,
  type DataViewDefinition,
  type DerivedSeries,
  type RecordData,
  type RuntimeLimits,
} from '../src/index.js';
import {
  compileAnalysis,
  compileAnalysisTotals,
} from '../src/analysis/compile.js';
import { draftGap } from '../src/analysis/derived.js';
import { shapeChart } from '../src/analysis/index.js';
import { hiddenMetricRoom } from '../src/analysis/askedBeside.js';
import { yearAgoGap } from '../src/analysis/serverLines.js';
import { aggregationWeight } from '../src/filter/queryWeight.js';
import { validateDataConfig } from '../src/runtime/execute.js';
import { analysisConfig, ordersDefinition } from './fixtures.js';

const DAY_MS = 86_400_000;
const CONTEXT = { now: new Date('2026-06-01T00:00:00Z'), timeZone: 'UTC' };
const WINDOWS = [
  WindowFunction.RUNNING,
  WindowFunction.TOTAL,
  WindowFunction.PREVIOUS,
];

const ORDERS: AnalysisMetric = {
  type: AggregationMetricType.COUNT,
  alias: 'orders',
};
const AMOUNT: AnalysisMetric = {
  type: AggregationMetricType.NUMERIC,
  alias: 'total',
  function: AggregationFunction.SUM,
  expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
};
const FEE: AnalysisMetric = {
  type: AggregationMetricType.NUMERIC,
  alias: 'fee',
  function: AggregationFunction.SUM,
  expression: { type: AggregationExpressionType.FIELD, field: 'fee' },
};

function definition(maxMetrics?: number, money = false): DataViewDefinition {
  const moneyField = (name: string, label: string) => ({
    name,
    label,
    kind: 'number' as const,
    summary: [AggregationFunction.SUM],
    ...(money
      ? { numeric: { type: 'money' as const, scale: 2, currencyField: 'cur' } }
      : {}),
  });
  return ordersDefinition({
    fields: [
      { name: 'id', label: 'Order', kind: 'string', sortable: true },
      { name: 'cur', label: 'Currency', kind: 'string' },
      moneyField('amount', 'Amount'),
      moneyField('fee', 'Fee'),
      { name: 'createdAt', label: 'Created', kind: 'datetime' },
    ],
    analysis: {
      count: true,
      having: true,
      windows: WINDOWS,
      ...(maxMetrics === undefined ? {} : { limits: { maxMetrics } }),
      fields: [
        {
          field: 'cur',
          groups: [AggregationGroupType.TERMS],
          functions: [],
          any: true,
          distinctCount: true,
        },
        { field: 'amount', groups: [], functions: [AggregationFunction.SUM] },
        { field: 'fee', groups: [], functions: [AggregationFunction.SUM] },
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

function daily(
  derived: DerivedSeries[],
  metrics: [AnalysisMetric, ...AnalysisMetric[]] = [ORDERS],
  extra: Partial<AnalysisViewConfig> = {},
): AnalysisViewConfig {
  return analysisConfig({
    groups: [
      {
        type: AggregationGroupType.DATE_HISTOGRAM,
        field: 'createdAt',
        alias: 'day',
        unit: AggregationDateUnit.DAY,
        timeZone: 'UTC',
      },
    ],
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
    ...extra,
  });
}

function shaped(
  config: AnalysisViewConfig,
  rows: RecordData[],
  cutShort = false,
): CartesianData {
  return shapeChart(config, rows, undefined, {
    timeZone: 'UTC',
    cutShort,
  }) as CartesianData;
}

describe('hidden metric and window limits agree between compile and draft (#8014)', () => {
  it.each([
    {
      name: 'plain metric at exact maxMetrics leaves no room for previous',
      maxMetrics: 1,
      money: false,
      metrics: [ORDERS] as [AnalysisMetric, ...AnalysisMetric[]],
      derived: [{ kind: 'previous' as const, metric: 'orders' }],
      candidate: { kind: 'previous' as const, metric: 'orders' },
      cutShort: false,
      expectedCompiled: 1,
      expectedGap: 'unsupported' as const,
    },
    {
      name: 'plain metric with 1 spare slot fits previous',
      maxMetrics: 2,
      money: false,
      metrics: [ORDERS] as [AnalysisMetric, ...AnalysisMetric[]],
      derived: [{ kind: 'previous' as const, metric: 'orders' }],
      candidate: { kind: 'previous' as const, metric: 'orders' },
      cutShort: false,
      expectedCompiled: 2,
      expectedGap: undefined,
    },
    {
      name: 'row-money metric with 1 spare slot skips 2-metric money previous but fits 1-metric cumulative',
      maxMetrics: 5,
      money: true,
      metrics: [AMOUNT] as [AnalysisMetric, ...AnalysisMetric[]],
      derived: [
        { kind: 'previous' as const, metric: 'total' },
        { kind: 'cumulative' as const, metric: 'total' },
      ],
      candidate: { kind: 'previous' as const, metric: 'total' },
      cutShort: true,
      expectedCompiled: 5,
      expectedGap: 'unsupported' as const,
    },
    {
      name: 'row-money metric with 2 spare slots fits 2-metric money previous',
      maxMetrics: 6,
      money: true,
      metrics: [AMOUNT] as [AnalysisMetric, ...AnalysisMetric[]],
      derived: [{ kind: 'previous' as const, metric: 'total' }],
      candidate: { kind: 'previous' as const, metric: 'total' },
      cutShort: false,
      expectedCompiled: 6,
      expectedGap: undefined,
    },
    {
      name: 'cut-short cumulative at maxMetrics falls back to cut-short gap in draft',
      maxMetrics: 1,
      money: false,
      metrics: [ORDERS] as [AnalysisMetric, ...AnalysisMetric[]],
      derived: [{ kind: 'cumulative' as const, metric: 'orders' }],
      candidate: { kind: 'cumulative' as const, metric: 'orders' },
      cutShort: true,
      expectedCompiled: 1,
      expectedGap: 'cut-short' as const,
    },
  ])(
    'maxMetrics limit: $name',
    ({
      maxMetrics,
      money,
      metrics,
      derived,
      candidate,
      cutShort,
      expectedCompiled,
      expectedGap,
    }) => {
      const def = definition(maxMetrics, money);
      const config = daily(derived, metrics);
      const query = compileAnalysis(def, config, {
        kinds: builtinFieldKindRegistry,
        context: CONTEXT,
      });
      expect(query.metrics.length).toBeLessThanOrEqual(maxMetrics);
      expect(query.metrics).toHaveLength(expectedCompiled);

      const rows: RecordData[] = [
        {
          day: 0,
          orders: 2,
          total: 10,
          ...(money
            ? {
                total__currencies: 1,
                total__currency: 'USD',
                total__currencyMissing: 0,
              }
            : {}),
        },
        {
          day: DAY_MS,
          orders: 3,
          total: 20,
          ...(money
            ? {
                total__currencies: 1,
                total__currency: 'USD',
                total__currencyMissing: 0,
              }
            : {}),
        },
      ];
      const data = shaped(config, rows, cutShort);
      expect(
        draftGap(
          config,
          data,
          candidate,
          cutShort,
          WINDOWS,
          rows,
          undefined,
          maxMetrics,
        ),
      ).toBe(expectedGap);
    },
  );

  it.each([
    { maxMetrics: 2, asked: [], gap: 'unsupported' as const },
    { maxMetrics: 3, asked: ['total__previous'], gap: undefined },
  ])(
    'gives the record count beside a sum its slot before a line, at maxMetrics $maxMetrics',
    ({ maxMetrics, asked, gap }) => {
      const previous = { kind: 'previous' as const, metric: 'total' };
      const [day] = daily([]).groups;
      const config = daily([previous], [AMOUNT], {
        groups: [{ ...day, dense: true } as AnalysisGroup],
      });
      const query = compileAnalysis(definition(maxMetrics), config, {
        kinds: builtinFieldKindRegistry,
        context: CONTEXT,
      });
      expect(query.metrics.map(metric => metric.alias)).toEqual([
        'total',
        'total__records',
        ...asked,
      ]);
      const rows = [0, DAY_MS].map(at => ({
        day: at,
        total: 10,
        total__records: 2,
      }));
      expect(
        draftGap(
          config,
          shaped(config, rows),
          previous,
          false,
          WINDOWS,
          rows,
          undefined,
          maxMetrics,
        ),
      ).toBe(gap);
    },
  );

  it('asks one count of two sums, and keeps the slot it saves for a line', () => {
    const previous = { kind: 'previous' as const, metric: 'total' };
    const [day] = daily([]).groups;
    const config = daily([previous], [AMOUNT, FEE], {
      groups: [{ ...day, dense: true } as AnalysisGroup],
    });
    const query = compileAnalysis(definition(4), config, {
      kinds: builtinFieldKindRegistry,
      context: CONTEXT,
    });
    expect(query.metrics.map(metric => metric.alias)).toEqual([
      'total',
      'fee',
      'total__records',
      'total__previous',
    ]);
    // The draft counts what the rows carry as the query counted what it asked.
    const rows = [0, DAY_MS].map(at => ({
      day: at,
      total: 10,
      fee: 1,
      total__records: 2,
    }));
    const gap = (maxMetrics: number) =>
      draftGap(
        config,
        shaped(config, rows),
        previous,
        false,
        WINDOWS,
        rows,
        undefined,
        maxMetrics,
      );
    expect([gap(3), gap(4)]).toEqual(['unsupported', undefined]);
  });

  it('counts top rank metric and card year-ago hidden metrics against maxMetrics', () => {
    expect(
      hiddenMetricRoom(
        daily([], [ORDERS], {
          top: {
            within: 'day',
            metric: 'orders',
            count: 3,
            direction: SortDirection.DESC,
          },
        }),
        0,
        2,
      ),
    ).toBe(0);

    const cardConfig = (
      metric: string,
      metrics: [AnalysisMetric, ...AnalysisMetric[]],
    ) =>
      analysisConfig({
        groups: [
          {
            type: AggregationGroupType.DATE_HISTOGRAM,
            field: 'createdAt',
            alias: 'day',
            unit: AggregationDateUnit.DAY,
            timeZone: 'UTC',
          },
        ],
        metrics,
        layout: 'chart',
        chart: {
          type: 'metric',
          metric: {
            metric,
            trend: { x: 'day', headline: 'last', against: 'previous-year' },
          },
        },
      });

    // Plain card at maxMetrics=1 cannot add year-ago hidden metric.
    const plainCard = cardConfig('orders', [ORDERS]);
    const compiledPlain = compileAnalysis(definition(1, false), plainCard, {
      kinds: builtinFieldKindRegistry,
      context: CONTEXT,
    });
    expect(compiledPlain.metrics).toHaveLength(1);
    expect(
      yearAgoGap(
        WINDOWS,
        plainCard,
        'orders',
        new Set(),
        new Set(),
        hiddenMetricRoom(plainCard, 0, 1),
      ),
    ).toBe('unsupported');
    expect(
      yearAgoGap(
        WINDOWS,
        plainCard,
        'orders',
        new Set(),
        new Set(),
        hiddenMetricRoom(plainCard, 0, 2),
      ),
    ).toBeUndefined();

    // Money card needs 2 extra metrics (year-ago + companion) on top of 1 own + 3 currency companions: fits at 6, skipped at 5.
    const moneyCard = cardConfig('total', [AMOUNT]);
    expect(
      compileAnalysis(definition(5, true), moneyCard, {
        kinds: builtinFieldKindRegistry,
        context: CONTEXT,
      }).metrics,
    ).toHaveLength(4);
    expect(
      yearAgoGap(
        WINDOWS,
        moneyCard,
        'total',
        new Set(),
        new Set(['total']),
        hiddenMetricRoom(moneyCard, 3, 5),
      ),
    ).toBe('unsupported');
    expect(
      compileAnalysis(definition(6, true), moneyCard, {
        kinds: builtinFieldKindRegistry,
        context: CONTEXT,
      }).metrics,
    ).toHaveLength(6);
    expect(
      yearAgoGap(
        WINDOWS,
        moneyCard,
        'total',
        new Set(),
        new Set(['total']),
        hiddenMetricRoom(moneyCard, 3, 6),
      ),
    ).toBeUndefined();
  });

  it('counts every derived line together against MAX_WINDOWS in draftGap', () => {
    const fullWindows: DerivedSeries[] = Array.from(
      { length: AGGREGATION_LIMITS.MAX_WINDOWS },
      (_, index) => ({
        kind: 'moving-average' as const,
        metric: 'orders',
        window: index + 2,
      }),
    );
    const config = daily(fullWindows, [ORDERS, AMOUNT, FEE]);
    const rows: RecordData[] = Array.from({ length: 10 }, (_, index) => ({
      day: index * DAY_MS,
      orders: index + 2,
      total: (index + 1) * 10,
      fee: index + 1,
    }));
    const data = shaped(config, rows, true);

    // Each of the 8 existing lines fits within MAX_WINDOWS.
    for (const line of fullWindows) {
      expect(draftGap(config, data, line, true, WINDOWS, rows)).toBeUndefined();
    }

    // A 9th unticked line would exceed MAX_WINDOWS: draftGap reports the same
    // gap the compiled query and chart will show.
    expect(
      draftGap(
        config,
        data,
        { kind: 'previous', metric: 'orders' },
        true,
        WINDOWS,
        rows,
      ),
    ).toBe('unsupported');
    expect(
      draftGap(
        config,
        data,
        { kind: 'cumulative', metric: 'orders' },
        true,
        WINDOWS,
        rows,
      ),
    ).toBe('cut-short');

    // A saved 9th line past MAX_WINDOWS is also judged unsupported, not drawable.
    const extraLine: DerivedSeries = { kind: 'previous', metric: 'orders' };
    const overConfig = daily(
      [...fullWindows, extraLine],
      [ORDERS, AMOUNT, FEE],
    );
    const overQuery = compileAnalysis(
      definition(undefined, false),
      overConfig,
      {
        kinds: builtinFieldKindRegistry,
        context: CONTEXT,
      },
    );
    expect(overQuery.metrics.some(m => m.alias === 'orders__previous')).toBe(
      false,
    );
    expect(draftGap(overConfig, data, extraLine, true, WINDOWS, rows)).toBe(
      'unsupported',
    );

    // Money earlier-period line spends 2 windows: when 7 windows are already
    // taken, a 2-window money previous does not fit while a 1-window plain
    // previous still does.
    const sevenWindows = fullWindows.slice(
      0,
      AGGREGATION_LIMITS.MAX_WINDOWS - 1,
    );
    const moneyRows: RecordData[] = [
      {
        day: 0,
        orders: 2,
        total: 10,
        total__currencies: 1,
        total__currency: 'USD',
      },
      {
        day: DAY_MS,
        orders: 3,
        total: 20,
        total__currencies: 1,
        total__currency: 'USD',
      },
    ];
    const sevenConfig = daily(sevenWindows, [ORDERS, AMOUNT]);
    const sevenData = shaped(sevenConfig, moneyRows, false);
    expect(
      draftGap(
        sevenConfig,
        sevenData,
        { kind: 'previous', metric: 'total' },
        false,
        WINDOWS,
        moneyRows,
      ),
    ).toBe('unsupported');
    expect(
      draftGap(
        sevenConfig,
        sevenData,
        { kind: 'previous', metric: 'orders' },
        false,
        WINDOWS,
        moneyRows,
      ),
    ).toBeUndefined();
  });
});

/**
 * A count carries the condition of its sums, and a source weighs it with
 * every other: a count is left out before it makes the source refuse the
 * question. That holds for the counts only: the currency companions are asked
 * whatever their conditions weigh (#9910).
 */
describe('hidden counts fit the filter nodes a source admits', () => {
  /** `count` sums, each under a condition of its own that weighs 4 nodes. */
  const sums = (count: number) =>
    Array.from({ length: count }, (_, at) => ({
      ...AMOUNT,
      alias: `s${at}`,
      filter: {
        op: 'and',
        children: [
          { field: 'id', operator: FilterOperator.NE, value: `o${at}` },
          { field: 'cur', operator: FilterOperator.NE, value: `c${at}` },
          { field: 'amount', operator: FilterOperator.NE, value: at },
        ],
      },
    })) as [AnalysisMetric, ...AnalysisMetric[]];
  const asked = (
    metrics: [AnalysisMetric, ...AnalysisMetric[]],
    money: boolean,
    extra: Partial<AnalysisViewConfig> = {},
    limits: Partial<RuntimeLimits> = {},
  ) => {
    const config = analysisConfig({ groups: [], sort: [], metrics, ...extra });
    const options = {
      kinds: builtinFieldKindRegistry,
      context: CONTEXT,
      limits,
    };
    const of = definition(undefined, money);
    const read = (query: AggregationQuery | null) =>
      query && {
        nodes: aggregationWeight(query).nodes,
        counts: query.metrics
          .map(metric => metric.alias)
          .filter(alias => alias.endsWith('__records')),
      };
    return {
      main: read(compileAnalysis(of, config, options)),
      totals: read(compileAnalysisTotals(of, config, options)),
      refused: validateDataConfig(
        {
          definition: of,
          kinds: builtinFieldKindRegistry,
          limits: { ...DEFAULT_RUNTIME_LIMITS, ...limits },
        },
        config,
      )
        .filter(found => found.severity === 'error')
        .map(found => found.code),
    };
  };

  it('for the question, whose own conditions come first', () => {
    // 1 for the question, 4 for each sum, 4 for each of its two currency
    // companions, and 6 for its missing-currency count (18 per money sum).
    expect(asked(sums(6), true)).toEqual({
      main: {
        nodes: 1 + 6 * 18 + 4 * 4,
        counts: ['s0__records', 's1__records', 's2__records', 's3__records'],
      },
      totals: null,
      refused: [],
    });
    expect(asked(sums(16), false).main).toEqual({
      nodes: 1 + 16 * 4 + 15 * 4,
      counts: sums(15).map(sum => `${sum.alias}__records`),
    });
  });

  it('for the totals, which no admission weighs', () => {
    const { main, totals, refused } = asked(sums(6), true, {
      groups: [
        { type: AggregationGroupType.TERMS, field: 'cur', alias: 'cur' },
      ],
      table: { columns: [], totals: true },
    });
    expect(refused).toEqual([]);
    expect(main).toEqual({ nodes: 109, counts: [] });
    expect(totals?.counts).toHaveLength(4);
    expect(totals?.nodes).toBe(109 + 4 * 4);
  });

  it('beside the nodes of what the question keeps', () => {
    const [day] = daily([]).groups;
    const kept = (maxQueryFilterNodes: number) =>
      asked(
        sums(2),
        false,
        {
          groups: [{ ...day, dense: true } as AnalysisGroup],
          having: {
            type: HavingExpressionType.CONDITION,
            metric: 's0',
            operator: ComparisonOperator.GT,
            value: 0,
          },
        },
        { maxQueryFilterNodes },
      );
    // 1 for the question, 1 for what it keeps, 4 for each sum and its count.
    expect(kept(18).main).toEqual({
      nodes: 18,
      counts: ['s0__records', 's1__records'],
    });
    expect(kept(17)).toEqual({
      main: { nodes: 14, counts: ['s0__records'] },
      totals: null,
      refused: [],
    });
  });

  it('at the limit itself, and one count without a condition past it', () => {
    const metrics = [...sums(2), AMOUNT] as [
      AnalysisMetric,
      ...AnalysisMetric[],
    ];
    const at = (maxQueryFilterNodes: number) =>
      asked(metrics, false, {}, { maxQueryFilterNodes }).main;
    const all = ['s0__records', 's1__records', 'total__records'];
    expect(at(17)).toEqual({ nodes: 17, counts: all });
    expect(at(16)).toEqual({ nodes: 13, counts: [all[0], all[2]] });
    expect(at(9)).toEqual({ nodes: 9, counts: [all[2]] });
  });
});
