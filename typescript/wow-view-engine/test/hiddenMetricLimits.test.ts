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
  SortDirection,
  WindowFunction,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it } from 'vitest';
import {
  builtinFieldKindRegistry,
  type AnalysisGroup,
  type AnalysisMetric,
  type AnalysisViewConfig,
  type CartesianData,
  type DataViewDefinition,
  type DerivedSeries,
  type RecordData,
} from '../src/index.js';
import { compileAnalysis } from '../src/analysis/compile.js';
import { draftGap } from '../src/analysis/derived.js';
import { shapeChart } from '../src/analysis/index.js';
import { hiddenMetricRoom } from '../src/analysis/askedBeside.js';
import { yearAgoGap } from '../src/analysis/serverLines.js';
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
      maxMetrics: 4,
      money: true,
      metrics: [AMOUNT] as [AnalysisMetric, ...AnalysisMetric[]],
      derived: [
        { kind: 'previous' as const, metric: 'total' },
        { kind: 'cumulative' as const, metric: 'total' },
      ],
      candidate: { kind: 'previous' as const, metric: 'total' },
      cutShort: true,
      expectedCompiled: 4,
      expectedGap: 'unsupported' as const,
    },
    {
      name: 'row-money metric with 2 spare slots fits 2-metric money previous',
      maxMetrics: 5,
      money: true,
      metrics: [AMOUNT] as [AnalysisMetric, ...AnalysisMetric[]],
      derived: [{ kind: 'previous' as const, metric: 'total' }],
      candidate: { kind: 'previous' as const, metric: 'total' },
      cutShort: false,
      expectedCompiled: 5,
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
          ...(money ? { total__currencies: 1, total__currency: 'USD' } : {}),
        },
        {
          day: DAY_MS,
          orders: 3,
          total: 20,
          ...(money ? { total__currencies: 1, total__currency: 'USD' } : {}),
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

    // Money card needs 2 extra metrics (year-ago + companion): fits at 5, skipped at 4.
    const moneyCard = cardConfig('total', [AMOUNT]);
    expect(
      compileAnalysis(definition(4, true), moneyCard, {
        kinds: builtinFieldKindRegistry,
        context: CONTEXT,
      }).metrics,
    ).toHaveLength(3);
    expect(
      yearAgoGap(
        WINDOWS,
        moneyCard,
        'total',
        new Set(),
        new Set(['total']),
        hiddenMetricRoom(moneyCard, 2, 4),
      ),
    ).toBe('unsupported');
    expect(
      compileAnalysis(definition(5, true), moneyCard, {
        kinds: builtinFieldKindRegistry,
        context: CONTEXT,
      }).metrics,
    ).toHaveLength(5);
    expect(
      yearAgoGap(
        WINDOWS,
        moneyCard,
        'total',
        new Set(),
        new Set(['total']),
        hiddenMetricRoom(moneyCard, 2, 5),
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
