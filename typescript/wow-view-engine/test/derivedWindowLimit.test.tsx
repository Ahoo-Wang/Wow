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
 * A chart whose server-computed lines exceed Wow's `MAX_WINDOWS` (8) is
 * refused at admission with `chart.derived.windows` (#8009, D532 ④) instead
 * of silently skipping lines and misreporting earlier periods as
 * `unsupported`.
 *
 * Previously saved views that exceed `MAX_WINDOWS` open refused in chart
 * layout without issuing a query; switching to the table (D20, where chart
 * rules are not judged and `serverLineMetrics` still caps at `MAX_WINDOWS`)
 * or removing the overflowing lines recovers them cleanly.
 */

import {
  AGGREGATION_LIMITS,
  AggregationDateUnit,
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  WindowFunction,
} from '@ahoo-wang/wow-client/dsl';
import { renderHook, waitFor } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import {
  builtinFieldKindRegistry,
  compileAnalysis,
  MemoryViewStore,
  validateAnalysis,
  ViewEngine,
  type AnalysisMetric,
  type AnalysisViewConfig,
  type DataViewDefinition,
  type DerivedSeries,
  type ViewRuntime,
} from '../src/index.js';
import {
  useAnalysisEditor,
  useAnalysisResult,
  useOpenView,
  useViewRuntime,
} from '../src/react/index.js';
import { en, formatIssue, zhCN } from '../src/ui/index.js';
import {
  analysisConfig,
  ordersDefinition,
  resourcesOf,
  testSource,
} from './fixtures.js';

const ALL_WINDOWS = [
  WindowFunction.RUNNING,
  WindowFunction.TOTAL,
  WindowFunction.PREVIOUS,
];

const ORDERS: AnalysisMetric = {
  type: AggregationMetricType.COUNT,
  alias: 'orders',
};
const QTY: AnalysisMetric = {
  type: AggregationMetricType.NUMERIC,
  alias: 'qty',
  function: AggregationFunction.SUM,
  expression: { type: AggregationExpressionType.FIELD, field: 'qty' },
};
const TOTAL: AnalysisMetric = {
  type: AggregationMetricType.NUMERIC,
  alias: 'total',
  function: AggregationFunction.SUM,
  expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
};

function definition(
  windows: readonly WindowFunction[] | null = ALL_WINDOWS,
  money = false,
): DataViewDefinition {
  return ordersDefinition({
    fields: [
      { name: 'id', label: 'Order', kind: 'string', sortable: true },
      { name: 'cur', label: 'Currency', kind: 'string' },
      {
        name: 'qty',
        label: 'Qty',
        kind: 'number',
        summary: [AggregationFunction.SUM],
      },
      {
        name: 'amount',
        label: 'Amount',
        kind: 'number',
        summary: [AggregationFunction.SUM],
        ...(money
          ? {
              numeric: {
                type: 'money' as const,
                scale: 2,
                currencyField: 'cur',
              },
            }
          : {}),
      },
      { name: 'createdAt', label: 'Created', kind: 'datetime' },
    ],
    analysis: {
      count: true,
      ...(windows === null ? {} : { windows: [...windows] }),
      fields: [
        {
          field: 'cur',
          groups: [AggregationGroupType.TERMS],
          functions: [],
          any: true,
          distinctCount: true,
        },
        { field: 'qty', groups: [], functions: [AggregationFunction.SUM] },
        { field: 'amount', groups: [], functions: [AggregationFunction.SUM] },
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
  overrides: Partial<AnalysisViewConfig> = {},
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
    sort: [],
    layout: 'chart',
    chart: {
      type: 'line',
      cartesian: {
        x: 'day',
        series: metrics.map(metric => ({ metric: metric.alias })),
        derived,
      },
    },
    ...overrides,
  });
}

function movingAverages(count: number): DerivedSeries[] {
  return Array.from({ length: count }, (_, index) => ({
    kind: 'moving-average' as const,
    metric: 'orders',
    window: index + 2,
  }));
}

describe('chart.derived.windows admission rule (#8009, D532 ④)', () => {
  it('admits exactly MAX_WINDOWS and refuses MAX_WINDOWS + 1 with path and max param', () => {
    const def = definition();
    const atLimit = daily(movingAverages(AGGREGATION_LIMITS.MAX_WINDOWS));
    expect(validateAnalysis(def, atLimit, builtinFieldKindRegistry)).toEqual(
      [],
    );

    const overByOne = daily(movingAverages(AGGREGATION_LIMITS.MAX_WINDOWS + 1));
    expect(validateAnalysis(def, overByOne, builtinFieldKindRegistry)).toEqual([
      {
        code: 'chart.derived.windows',
        path: ['chart', 'cartesian', 'derived', AGGREGATION_LIMITS.MAX_WINDOWS],
        params: { max: AGGREGATION_LIMITS.MAX_WINDOWS },
        severity: 'error',
      },
    ]);

    const overByTwo = daily(movingAverages(AGGREGATION_LIMITS.MAX_WINDOWS + 2));
    expect(validateAnalysis(def, overByTwo, builtinFieldKindRegistry)).toEqual([
      {
        code: 'chart.derived.windows',
        path: ['chart', 'cartesian', 'derived', AGGREGATION_LIMITS.MAX_WINDOWS],
        params: { max: AGGREGATION_LIMITS.MAX_WINDOWS },
        severity: 'error',
      },
      {
        code: 'chart.derived.windows',
        path: [
          'chart',
          'cartesian',
          'derived',
          AGGREGATION_LIMITS.MAX_WINDOWS + 1,
        ],
        params: { max: AGGREGATION_LIMITS.MAX_WINDOWS },
        severity: 'error',
      },
    ]);
  });

  it('does not count client-only trend lines against MAX_WINDOWS', () => {
    const def = definition();
    const withTrend = daily([
      ...movingAverages(AGGREGATION_LIMITS.MAX_WINDOWS),
      { kind: 'trend', metric: 'orders' },
    ]);
    expect(validateAnalysis(def, withTrend, builtinFieldKindRegistry)).toEqual(
      [],
    );
  });

  it('counts cumulative-share as 2 windows and money earlier-period lines with their companion as 2 windows', () => {
    // 3 cumulative-share lines (6) + 1 cumulative (1) = 7 windows.
    // A row-currency money `previous` line spends 2 windows (7 + 2 = 9 > 8),
    // while the moving-average line after it fits in the remaining 8th slot.
    const config = daily(
      [
        { kind: 'cumulative-share', metric: 'orders' },
        { kind: 'cumulative-share', metric: 'qty' },
        { kind: 'cumulative-share', metric: 'total' },
        { kind: 'cumulative', metric: 'orders' },
        { kind: 'previous', metric: 'total' },
        { kind: 'moving-average', metric: 'qty', window: 2 },
      ],
      [ORDERS, QTY, TOTAL],
    );

    // With row-currency money, index 4 overflows (7 + 2 > 8) and index 5 fits (7 + 1 = 8).
    expect(
      validateAnalysis(
        definition(ALL_WINDOWS, true),
        config,
        builtinFieldKindRegistry,
      ),
    ).toEqual([
      {
        code: 'chart.derived.windows',
        path: ['chart', 'cartesian', 'derived', 4],
        params: { max: AGGREGATION_LIMITS.MAX_WINDOWS },
        severity: 'error',
      },
    ]);

    // Without row-currency money, index 4 spends 1 window (7 + 1 = 8) so index 5 overflows.
    expect(
      validateAnalysis(
        definition(ALL_WINDOWS, false),
        config,
        builtinFieldKindRegistry,
      ),
    ).toEqual([
      {
        code: 'chart.derived.windows',
        path: ['chart', 'cartesian', 'derived', 5],
        params: { max: AGGREGATION_LIMITS.MAX_WINDOWS },
        severity: 'error',
      },
    ]);

    // Removing the moving-average leaves 7 + 1 = 8 windows when plain money: admitted.
    const plainAtLimit = daily(config.chart.cartesian!.derived!.slice(0, 5), [
      ORDERS,
      QTY,
      TOTAL,
    ]);
    expect(
      validateAnalysis(
        definition(ALL_WINDOWS, false),
        plainAtLimit,
        builtinFieldKindRegistry,
      ),
    ).toEqual([]);

    // Same 5 lines with row-currency money still need 9 windows: refused at index 4.
    expect(
      validateAnalysis(
        definition(ALL_WINDOWS, true),
        plainAtLimit,
        builtinFieldKindRegistry,
      ),
    ).toEqual([
      {
        code: 'chart.derived.windows',
        path: ['chart', 'cartesian', 'derived', 4],
        params: { max: AGGREGATION_LIMITS.MAX_WINDOWS },
        severity: 'error',
      },
    ]);
  });

  it('does not refuse when the source offers no windows or lacks the needed window function', () => {
    const overConfig = daily(
      movingAverages(AGGREGATION_LIMITS.MAX_WINDOWS + 2),
    );
    expect(
      validateAnalysis(
        definition([], false),
        overConfig,
        builtinFieldKindRegistry,
      ),
    ).toEqual([]);
    expect(
      validateAnalysis(
        definition(null, false),
        overConfig,
        builtinFieldKindRegistry,
      ),
    ).toEqual([]);

    // Only PREVIOUS offered: running moving averages spend 0 server windows.
    expect(
      validateAnalysis(
        definition([WindowFunction.PREVIOUS], false),
        overConfig,
        builtinFieldKindRegistry,
      ),
    ).toEqual([]);
  });

  it('does not throw when validating malformed derived entries alongside windows', () => {
    const malformed = daily([
      ...movingAverages(AGGREGATION_LIMITS.MAX_WINDOWS),
      { kind: 'forecast' as 'trend', metric: 'orders' },
      { kind: 'moving-average', metric: 'orders', window: 1.5 },
    ]);
    const codes = validateAnalysis(
      definition(),
      malformed,
      builtinFieldKindRegistry,
    ).map(found => found.code);
    expect(codes).toContain('chart.derived.kind-unknown');
    expect(codes).toContain('chart.derived.window');
    expect(codes).toContain('chart.derived.windows');
  });

  it('words chart.derived.windows in both English and Chinese catalogues', () => {
    const found = {
      code: 'chart.derived.windows',
      path: ['chart', 'cartesian', 'derived', AGGREGATION_LIMITS.MAX_WINDOWS],
      params: { max: AGGREGATION_LIMITS.MAX_WINDOWS },
      severity: 'error' as const,
    };
    const enText = formatIssue(en, found);
    const zhText = formatIssue(zhCN, found);
    expect(enText).toContain(String(AGGREGATION_LIMITS.MAX_WINDOWS));
    expect(zhText).toContain(String(AGGREGATION_LIMITS.MAX_WINDOWS));
    expect(enText).not.toBe('chart.derived.windows');
    expect(zhText).not.toBe('chart.derived.windows');
    expect(zhText).not.toBe(enText);
  });
});

describe('opening a previously saved over-window view (#8009)', () => {
  const savedOverLimit = daily([
    ...movingAverages(AGGREGATION_LIMITS.MAX_WINDOWS),
    { kind: 'previous', metric: 'orders' },
  ]);

  async function openSavedOverLimit() {
    const source = testSource();
    vi.spyOn(source, 'aggregate');
    const def = definition();
    const engine = new ViewEngine({
      resources: resourcesOf([def], () => source),
      store: new MemoryViewStore({
        instances: [
          {
            id: 'orders-over-windows',
            definitionId: def.id,
            title: 'Orders per day',
            scope: 'personal',
            revision: '1',
            config: savedOverLimit,
          },
        ],
      }),
    });
    const hook = renderHook(() => {
      const open = useOpenView(engine, 'orders-over-windows');
      const runtime = open.runtime as ViewRuntime<AnalysisViewConfig> | null;
      const state = useViewRuntime(runtime);
      const analysis = useAnalysisEditor(runtime);
      return {
        runtime,
        analysis,
        result: useAnalysisResult(runtime, {
          analysis,
          workbench: {
            state,
            canDrill: true,
            drill: vi.fn(),
            follow: vi.fn(),
          },
        }),
      };
    });
    await waitFor(() => expect(hook.result.current.runtime).not.toBeNull());
    return { ...hook, source, def };
  }

  it('refuses at admission on open without querying, and lets the user recover via table or trimming lines', async () => {
    const { result, source, def } = await openSavedOverLimit();

    // Opened in chart layout: refused with chart.derived.windows, no query sent.
    expect(result.current.analysis.issues).toEqual([
      {
        code: 'chart.derived.windows',
        path: ['chart', 'cartesian', 'derived', AGGREGATION_LIMITS.MAX_WINDOWS],
        params: { max: AGGREGATION_LIMITS.MAX_WINDOWS },
        severity: 'error',
      },
    ]);
    expect(source.aggregate).not.toHaveBeenCalled();
    expect(result.current.result.view).toBeNull();

    // Way out 1: switching to table runs cleanly (D20 — chart rules skipped under table,
    // and compileAnalysis still caps serverLineMetrics at MAX_WINDOWS).
    const tableCompiled = compileAnalysis(
      def,
      { ...savedOverLimit, layout: 'table' },
      {
        kinds: builtinFieldKindRegistry,
        context: { now: new Date('2026-06-01T00:00:00Z'), timeZone: 'UTC' },
      },
    );
    expect(tableCompiled.metrics).toHaveLength(
      1 + AGGREGATION_LIMITS.MAX_WINDOWS,
    );

    result.current.result.choose('table');
    await waitFor(() => expect(result.current.result.view).not.toBeNull());
    expect(source.aggregate).toHaveBeenCalledTimes(1);
    expect(result.current.analysis.issues).toEqual([]);
    expect(result.current.result.picked).toBe('table');
    // Saved chart stays intact on the draft.
    expect(result.current.analysis.chart.cartesian?.derived).toHaveLength(
      AGGREGATION_LIMITS.MAX_WINDOWS + 1,
    );

    // Way out 2: removing the overflowing line and returning to chart admits and runs.
    result.current.analysis.updateChart({
      ...result.current.analysis.chart,
      cartesian: {
        ...result.current.analysis.chart.cartesian!,
        derived: movingAverages(AGGREGATION_LIMITS.MAX_WINDOWS),
      },
    });
    result.current.analysis.setLayout('chart');
    await waitFor(() => expect(result.current.analysis.issues).toEqual([]));
    result.current.analysis.submit();
    await waitFor(() => expect(result.current.result.picked).toBe('line'));
    expect(result.current.analysis.issues).toEqual([]);
  });
});
