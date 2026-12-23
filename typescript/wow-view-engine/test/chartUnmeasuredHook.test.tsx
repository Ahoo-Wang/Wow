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
 * The projection marks the nulls it writes by the row it writes them in
 * (`withProjectedNulls`), and a bucket the source filled reads a marked
 * null as no number rather than as its known 0 (#7900). The mark holds by
 * identity, so it reaches a chart only while nothing copies the row on the
 * way. Every surface draws the chart `useAnalysisResult` shapes from the
 * rows the runtime stored, so this follows one answer from the source
 * through `ViewEngine`, the runtime and the hook: a copy of a row anywhere
 * on that path turns August's sales below, which read no records of these
 * days, into a filled 0, and this fails. The projection alone is
 * test/chartUnmeasuredProjected.test.ts.
 */

import { renderHook, waitFor } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import {
  AggregationDateUnit,
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  FilterOperator,
} from '@ahoo-wang/wow-client/dsl';
import {
  MemoryViewStore,
  ViewEngine,
  defaultRuntimeEnvironment,
  type AnalysisMetric,
  type AnalysisViewConfig,
  type CartesianData,
  type DataViewDefinition,
  type FilterTree,
  type ViewInstance,
  type ViewRuntime,
} from '../src/index.js';
import {
  useAnalysisEditor,
  useAnalysisResult,
  useOpenView,
  useViewRuntime,
} from '../src/react/index.js';
import { memorySource } from '../src/testing/index.js';
import { analysisConfig, ordersDefinition, resourcesOf } from './fixtures.js';

const day = (date: number) => Date.UTC(2026, 8, date);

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

const TOTAL: AnalysisMetric = {
  type: AggregationMetricType.NUMERIC,
  alias: 'total',
  function: AggregationFunction.SUM,
  expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
};

/** Orders whose amount is money in the currency each order holds, by day. */
function definition(): DataViewDefinition {
  return ordersDefinition({
    fields: [
      { name: 'id', label: 'Order', kind: 'string', sortable: true },
      { name: 'currency', label: 'Currency', kind: 'string' },
      {
        name: 'amount',
        label: 'Amount',
        kind: 'number',
        summary: [AggregationFunction.SUM],
        numeric: { type: 'money', scale: 2, currencyField: 'currency' },
      },
      { name: 'createdAt', label: 'Created', kind: 'datetime' },
    ],
    analysis: {
      count: true,
      fields: [
        {
          field: 'currency',
          groups: [AggregationGroupType.TERMS],
          functions: [],
          any: true,
          distinctCount: true,
        },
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

const CONFIG: AnalysisViewConfig = analysisConfig({
  filter: between('2026-09-01', '2026-09-04'),
  groups: [
    {
      type: AggregationGroupType.DATE_HISTOGRAM,
      field: 'createdAt',
      alias: 'day',
      unit: AggregationDateUnit.DAY,
      timeZone: 'UTC',
      dense: true,
    },
  ],
  // August's sales, asked of four days in September.
  metrics: [
    TOTAL,
    {
      ...TOTAL,
      alias: 'august',
      filter: between('2026-08-01', '2026-08-31'),
    },
  ],
  layout: 'chart',
  chart: {
    type: 'line',
    cartesian: {
      x: 'day',
      series: [{ metric: 'total' }, { metric: 'august' }],
    },
  },
});

// The second day's orders are in two currencies, and the third day has none.
const ORDERS = [
  { id: '1', createdAt: day(1), amount: 4, currency: 'USD' },
  { id: '2', createdAt: day(2), amount: 34.5, currency: 'USD' },
  { id: '3', createdAt: day(2), amount: 1200, currency: 'JPY' },
  { id: '4', createdAt: day(4), amount: 6, currency: 'USD' },
];

describe('a null the projection wrote, through the runtime and the hook', () => {
  it('is a gap in the chart every surface draws, beside a filled 0', async () => {
    const view: ViewInstance = {
      id: 'orders-daily',
      definitionId: 'orders',
      title: 'Daily',
      scope: 'personal',
      revision: '1',
      config: CONFIG,
    };
    const engine = new ViewEngine({
      resources: resourcesOf([definition()], () => memorySource(ORDERS)),
      store: new MemoryViewStore({ instances: [view] }),
      environment: defaultRuntimeEnvironment({
        timeZone: 'UTC',
        now: () => new Date('2026-09-10T00:00:00.000Z'),
      }),
    });
    const { result } = renderHook(() => {
      const open = useOpenView(engine, 'orders-daily');
      const runtime = open.runtime as ViewRuntime<AnalysisViewConfig> | null;
      const state = useViewRuntime(runtime);
      const analysis = useAnalysisEditor(runtime);
      return useAnalysisResult(runtime, {
        analysis,
        workbench: { state, canDrill: true, drill: vi.fn(), follow: vi.fn() },
      });
    });
    await waitFor(() => expect(result.current.chartData).toBeDefined());

    const points = [
      { x: day(1), values: { total: 4, august: null } },
      { x: day(2), values: { total: null, august: null } },
      { x: day(3), values: { total: 0, august: null }, filled: ['total'] },
      { x: day(4), values: { total: 6, august: null } },
    ];
    // The runtime's projection, and the hook's own shaping of the rows the
    // runtime stored, which is what the workbench, a panel and an embed draw.
    expect((result.current.view?.chart as CartesianData).points).toEqual(
      points,
    );
    expect((result.current.chartData as CartesianData).points).toEqual(points);
  });
});
