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
 * The assistant reads analysis cells through `analysisCellValue` (so a sum
 * over no records reads as `0` just as the table, CSV, and charts show it,
 * while non-additive metrics, all-null buckets, and projected nulls stay
 * `null`) and leaves out internal columns the question did not name (such as
 * `<alias>__records` and `<alias>__currency*`), in both `inspectAnalysis`
 * and `inspectDashboard` (#10804).
 */

import {
  AggregationDateUnit,
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  SortDirection,
} from '@ahoo-wang/wow-client/dsl';
import {
  MemoryViewStore,
  ViewEngine,
  type AnalysisViewConfig,
  type AnalysisViewRuntime,
  type DashboardRuntime,
  type DashboardViewConfig,
  type DataViewDefinition,
  type RecordData,
  type ViewSource,
} from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import { describe, expect, it } from 'vitest';
import type { ToolJsonObject } from '../../src/core/contract.js';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import {
  analysisConfig,
  dashboardConfig,
  ordersDefinition,
  testEnvironment,
} from '../fixtures.js';

function salesDefinition(
  config: AnalysisViewConfig,
  money = false,
): DataViewDefinition {
  const base = ordersDefinition();
  return {
    ...base,
    fields: [
      ...base.fields.map(field =>
        field.name === 'amount' && money
          ? {
              ...field,
              numeric: { type: 'money', scale: 2, currencyField: 'unit' },
            }
          : field,
      ),
      { name: 'createdAt', label: 'Created At', kind: 'datetime' },
      { name: 'unit', label: 'Unit', kind: 'string' },
    ],
    analysis: {
      count: true,
      fields: [
        {
          field: 'warehouse',
          groups: [AggregationGroupType.TERMS],
          functions: [],
          any: true,
        },
        {
          field: 'createdAt',
          groups: [AggregationGroupType.DATE_HISTOGRAM],
          functions: [],
          dateUnits: [AggregationDateUnit.DAY],
        },
        {
          field: 'amount',
          groups: [],
          functions: [AggregationFunction.SUM, AggregationFunction.AVG],
        },
        {
          field: 'unit',
          groups: [AggregationGroupType.TERMS],
          functions: [],
          any: true,
          distinctCount: true,
        },
      ],
    },
    views: [{ id: 'asked', title: 'Asked', config }],
  } as DataViewDefinition;
}

async function openInspectable(options: {
  readonly config: AnalysisViewConfig;
  readonly rows: readonly RecordData[];
  readonly money?: boolean;
  readonly source?: ViewSource;
}) {
  const source = options.source ?? memorySource(options.rows);
  const engine = new ViewEngine({
    environment: testEnvironment().environment,
    resources: [
      {
        definition: salesDefinition(options.config, options.money),
        source,
      },
      {
        definition: {
          id: 'board',
          kind: 'dashboard',
          title: 'Board',
          views: [
            {
              id: 'main',
              title: 'Main',
              config: dashboardConfig({
                panels: [
                  {
                    id: 'p0',
                    kind: 'view',
                    title: 'Asked',
                    instanceId: 'system:orders:asked',
                    bindings: [],
                    layout: { x: 0, y: 0, w: 6, h: 4 },
                  },
                ] as DashboardViewConfig['panels'],
              }),
            },
          ],
        },
      },
    ],
    store: new MemoryViewStore(),
  });
  const board = (await engine.open('system:board:main')) as DashboardRuntime;
  await board.ready();
  const alone = (await engine.open(
    'system:orders:asked',
  )) as AnalysisViewRuntime;
  const panel = board.panelRuntime('p0') as AnalysisViewRuntime;
  await Promise.all([
    expect.poll(() => alone.getSnapshot().query.status).toBe('success'),
    expect.poll(() => panel.getSnapshot().query.status).toBe('success'),
  ]);

  const registry = createViewToolRegistry();
  registry.registerSurface({
    kind: 'analysis',
    targetId: 'ana',
    surfaceRole: 'workbench',
    engine,
    runtime: alone,
  });
  registry.registerSurface({
    kind: 'dashboard',
    targetId: 'board',
    surfaceRole: 'workbench',
    engine,
    runtime: board,
  });
  const inspect = createViewEngineTools({ registry }).find(
    tool => tool.name === 'view_inspect',
  )!;
  const signal = new AbortController().signal;

  return {
    alone,
    panel,
    async inspectAnalysis(): Promise<ToolJsonObject> {
      return (await inspect.execute(
        { targetId: 'ana', include: ['data'] },
        { signal },
      )) as ToolJsonObject;
    },
    async inspectBoard(): Promise<ToolJsonObject> {
      return (await inspect.execute(
        { targetId: 'board' },
        { signal },
      )) as ToolJsonObject;
    },
  };
}

const sumAmount = {
  alias: 'total',
  type: AggregationMetricType.NUMERIC,
  function: AggregationFunction.SUM,
  expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
} as const;

const avgAmount = {
  alias: 'avgAmt',
  type: AggregationMetricType.NUMERIC,
  function: AggregationFunction.AVG,
  expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
} as const;

const anyWarehouse = {
  alias: 'sampleWh',
  type: AggregationMetricType.ANY,
  field: 'warehouse',
} as const;

describe('#10804: analysisCellValue and named-only columns in view_inspect', () => {
  it('reads an ungrouped sum over no records as 0 (keeping avg null) and omits __records in analysis and dashboard inspect', async () => {
    const config = analysisConfig({
      groups: [],
      metrics: [sumAmount, avgAmount],
      layout: 'table',
      table: { columns: [], totals: true },
      chart: { type: 'bar' },
    });
    const ctx = await openInspectable({ config, rows: [] });

    const ana = await ctx.inspectAnalysis();
    const result = ana.result as ToolJsonObject;
    const rows = result.rows as ToolJsonObject[];
    expect(rows).toEqual([{ total: 0, avgAmt: null }]);
    expect(Object.keys(rows[0])).toEqual(['total', 'avgAmt']);

    const board = await ctx.inspectBoard();
    const panels = board.panels as ToolJsonObject[];
    const summary = panels[0].dataSummary as ToolJsonObject;
    const topRows = summary.topRows as ToolJsonObject[];
    expect(topRows).toEqual([{ total: 0, avgAmt: null }]);
    expect(Object.keys(topRows[0])).toEqual(['total', 'avgAmt']);
  });

  it('keeps sum as null when records exist but every value is null, and still omits __records', async () => {
    const config = analysisConfig({
      groups: [],
      metrics: [sumAmount],
      layout: 'table',
      table: { columns: [], totals: false },
      chart: { type: 'bar' },
    });
    const ctx = await openInspectable({
      config,
      rows: [{ id: '1', warehouse: 'CN', amount: null }],
    });

    const ana = await ctx.inspectAnalysis();
    const rows = (ana.result as ToolJsonObject).rows as ToolJsonObject[];
    expect(rows).toEqual([{ total: null }]);
    expect(Object.keys(rows[0])).toEqual(['total']);
  });

  it('reads dense empty buckets, totals, and overall as 0 (even when wholeOf copies overall) and omits __records', async () => {
    const config = analysisConfig({
      groups: [
        {
          alias: 'day',
          field: 'createdAt',
          type: AggregationGroupType.DATE_HISTOGRAM,
          unit: AggregationDateUnit.DAY,
          timeZone: 'UTC',
          dense: true,
        },
      ],
      metrics: [sumAmount, anyWarehouse],
      sort: [{ alias: 'day', direction: SortDirection.ASC }],
      layout: 'table',
      table: { columns: [], totals: true },
      chart: {
        type: 'bar',
        cartesian: { x: 'day', series: [{ metric: 'total' }] },
      },
    });
    // 1. Dense histogram with an empty middle day (2026-08-02)
    const withGap = await openInspectable({
      config,
      rows: [
        {
          id: '1',
          warehouse: 'CN',
          amount: 50,
          createdAt: '2026-08-01T12:00:00Z',
        },
        {
          id: '2',
          warehouse: 'CN',
          amount: 30,
          createdAt: '2026-08-03T12:00:00Z',
        },
      ],
    });
    const anaGap = (await withGap.inspectAnalysis()).result as ToolJsonObject;
    const gapRows = anaGap.rows as ToolJsonObject[];
    expect(gapRows.map(r => r.total)).toEqual([50, 0, 30]);
    for (const row of gapRows) {
      expect(row).not.toHaveProperty('total__records');
    }

    // 2. Zero matching records: rows, totals, and overall all read 0 without __records
    // (anyWarehouse forces wholeOf to copy overall into a distinct object for totals)
    const empty = await openInspectable({ config, rows: [] });
    const anaEmpty = (await empty.inspectAnalysis()).result as ToolJsonObject;
    expect(anaEmpty.totals).toEqual({ total: 0 });
    expect(anaEmpty.overall).toEqual({ total: 0, sampleWh: null });

    const boardEmpty = await empty.inspectBoard();
    const summary = (boardEmpty.panels as ToolJsonObject[])[0]
      .dataSummary as ToolJsonObject;
    expect(summary.totals).toEqual({ total: 0 });
    expect(summary.overall).toEqual({ total: 0, sampleWh: null });
    for (const row of summary.topRows as ToolJsonObject[]) {
      expect(row.total).toBe(0);
      expect(row).not.toHaveProperty('total__records');
    }
  });

  it('omits currency companion columns and keeps mixed-currency projected nulls as null', async () => {
    const config = analysisConfig({
      groups: [],
      metrics: [sumAmount],
      layout: 'table',
      table: { columns: [], totals: false },
      chart: { type: 'bar' },
    });
    const single = await openInspectable({
      config,
      money: true,
      rows: [{ id: '1', warehouse: 'CN', amount: 100, unit: 'CNY' }],
    });
    const singleRows = (
      (await single.inspectAnalysis()).result as ToolJsonObject
    ).rows as ToolJsonObject[];
    expect(singleRows).toEqual([{ total: 100 }]);
    expect(Object.keys(singleRows[0])).toEqual(['total']);

    const mixed = await openInspectable({
      config,
      money: true,
      rows: [
        { id: '1', warehouse: 'CN', amount: 100, unit: 'CNY' },
        { id: '2', warehouse: 'US', amount: 50, unit: 'USD' },
      ],
    });
    const mixedRows = ((await mixed.inspectAnalysis()).result as ToolJsonObject)
      .rows as ToolJsonObject[];
    expect(mixedRows).toEqual([{ total: null }]);
    expect(Object.keys(mixedRows[0])).toEqual(['total']);
  });

  it('keeps ran question columns when a subsequent question with different metric aliases fails', async () => {
    let fail = false;
    const base = memorySource([]);
    const source: ViewSource = {
      ...base,
      aggregate: async (query, opts) => {
        if (fail) throw new Error('down');
        return base.aggregate(query, opts);
      },
    };
    const config = analysisConfig({
      groups: [],
      metrics: [sumAmount],
      layout: 'table',
      table: { columns: [], totals: false },
      chart: { type: 'bar' },
    });
    const ctx = await openInspectable({ config, rows: [], source });

    fail = true;
    ctx.alone.edit({
      metrics: [{ ...sumAmount, alias: 'renamedTotal' }],
    });
    ctx.alone.apply();
    await expect.poll(() => ctx.alone.getSnapshot().query.status).toBe('error');

    const rows = ((await ctx.inspectAnalysis()).result as ToolJsonObject)
      .rows as ToolJsonObject[];
    expect(rows).toEqual([{ total: 0 }]);
    expect(Object.keys(rows[0])).toEqual(['total']);
  });
});
