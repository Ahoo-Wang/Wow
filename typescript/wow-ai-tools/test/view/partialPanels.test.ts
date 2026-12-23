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
 * A board panel's `dataSummary` in `view_inspect` says in what it is not the
 * whole or the exact answer: a bound, a page, a cut, an estimate, a period
 * under way (#10679).
 */

import {
  AggregationDateUnit,
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  ComparisonOperator,
  HavingExpressionType,
} from '@ahoo-wang/wow-client/dsl';
import {
  MemoryViewStore,
  ViewEngine,
  type AnalysisViewConfig,
  type DashboardField,
  type DataViewConfig,
  type DataViewDefinition,
  type RecordData,
  type ViewSource,
} from '@ahoo-wang/wow-view-engine';
import { expect, describe, it } from 'vitest';
import type { ToolJsonObject } from '../../src/core/contract.js';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import {
  analysisConfig,
  dashboardConfig,
  ordersDefinition,
  recordConfig,
  testEnvironment,
  testSource,
} from '../fixtures.js';

const pii = { level: 'pii', comparable: true } as const;
const AUGUST = '2026-08-01T00:00:00.000Z';
/** The month `testEnvironment` stands in. */
const SEPTEMBER = '2026-09-01T00:00:00.000Z';
/** A board's date filter, over part of August and all of September. */
const WHEN = {
  name: 'when',
  label: 'When',
  kind: 'datetime',
  default: {
    type: 'absolute',
    from: '2026-08-11T00:00:00.000Z',
    to: '2026-09-30T23:59:59.999Z',
  },
} as unknown as DashboardField;

function definition(config: DataViewConfig): DataViewDefinition {
  const base = ordersDefinition();
  const months = (field: string) => ({
    field,
    groups: [AggregationGroupType.DATE_HISTOGRAM],
    functions: [],
    dateUnits: [AggregationDateUnit.MONTH],
  });
  return {
    ...base,
    fields: [
      ...base.fields.map(field =>
        field.name === 'status'
          ? {
              ...field,
              kind: 'enum',
              options: Array.from({ length: 8 }, (_, at) => ({
                value: `S${at}`,
                label: `Status ${at}`,
              })),
            }
          : field,
      ),
      // Withheld by its name alone, so admitted as a lane field.
      {
        name: 'secretTier',
        label: 'Tier',
        kind: 'enum',
        options: [{ value: 'GOLD', label: 'Gold' }],
      },
      { name: 'createdAt', label: 'Created', kind: 'datetime' },
      { name: 'born', label: 'Born', kind: 'datetime', sensitivity: pii },
    ],
    record: {
      rowKey: 'id',
      paging: 'paged',
      layouts: ['table', 'card', 'kanban'],
    },
    analysis: {
      ...base.analysis!,
      having: true,
      limits: { maxLimit: 100 },
      fields: [
        ...base.analysis!.fields.map(field =>
          field.field === 'amount' ? { ...field, percentile: true } : field,
        ),
        months('createdAt'),
        months('born'),
      ],
    },
    views: [
      { id: 'all', title: 'All', config: recordConfig() },
      { id: 'asked', title: 'Asked', config },
    ],
  } as DataViewDefinition;
}

async function inspected(
  engine: ViewEngine,
  runtime: Awaited<ReturnType<ViewEngine['open']>>,
  args: ToolJsonObject = {},
  maxOutputBytes?: number,
): Promise<ToolJsonObject> {
  const registry = createViewToolRegistry();
  registry.registerSurface({
    kind: runtime.kind,
    targetId: 'it',
    surfaceRole: 'workbench',
    engine,
    runtime,
  } as Parameters<typeof registry.registerSurface>[0]);
  return (await createViewEngineTools({ registry, maxOutputBytes })
    .find(tool => tool.name === 'view_inspect')!
    .execute(args, {
      signal: new AbortController().signal,
    })) as ToolJsonObject;
}

/** What the tool says of one panel over `source`, and of the panel alone. */
async function panelOf(
  config: DataViewConfig,
  source: Partial<ViewSource>,
  /** Whether the board's date filter is on the panel, shown or withheld. */
  dates: 'none' | 'shown' | 'withheld' = 'none',
) {
  const orders = definition(config);
  const wiredTo = (panelField: string) => [
    { dashboardField: 'when', panelField },
  ];
  const layout = { x: 0, y: 0, w: 6, h: 4 };
  const engine = new ViewEngine({
    environment: testEnvironment().environment,
    resources: [
      { definition: orders, source: testSource(source) },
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
                fields: dates === 'none' ? [] : [WHEN],
                panels: [
                  {
                    id: 'p1',
                    kind: 'view',
                    instanceId: 'system:orders:asked',
                    bindings: dates === 'none' ? [] : wiredTo('createdAt'),
                    layout,
                  },
                  // Wired to a withheld field here, the date is withheld.
                  {
                    id: 'p2',
                    kind: 'view',
                    instanceId: 'system:orders:all',
                    bindings: dates === 'withheld' ? wiredTo('born') : [],
                    layout,
                  },
                ],
              }),
            },
          ],
        },
      },
    ],
    store: new MemoryViewStore(),
  });
  const runtime = await engine.open('system:board:main');
  if (runtime.kind !== 'dashboard') throw new Error('expected dashboard');
  await runtime.ready();
  runtime.apply();
  await expect
    .poll(() => runtime.panelRuntime('p1')?.getSnapshot().query.status)
    .toBe('success');
  const out = await inspected(engine, runtime, { panelId: 'p1' });
  const [panel] = out.panels as readonly ToolJsonObject[];
  return {
    summary: panel!.dataSummary as ToolJsonObject,
    detail: out.panelDetail as ToolJsonObject,
  };
}

const answers = (rows: readonly RecordData[]): Partial<ViewSource> => ({
  aggregate: () => Promise.resolve({ rows: [...rows] }) as never,
});

const byMonth = (field: string, config: Partial<AnalysisViewConfig> = {}) =>
  analysisConfig({
    groups: [
      {
        alias: 'month',
        field,
        type: AggregationGroupType.DATE_HISTOGRAM,
        unit: AggregationDateUnit.MONTH,
      },
    ],
    chart: {
      type: 'bar',
      cartesian: { x: 'month', series: [{ metric: 'orders' }] },
    },
    ...config,
  });

const MONTHS = [
  { month: AUGUST, orders: 300 },
  { month: SEPTEMBER, orders: 90 },
];

const byWarehouse = (count: number) =>
  Array.from({ length: count }, (_, at) => ({
    warehouse: `W${at}`,
    orders: count - at,
  }));

const pie = {
  layout: 'chart',
  chart: { type: 'pie', pie: { category: 'warehouse', value: 'orders' } },
} as const satisfies Partial<AnalysisViewConfig>;

const trend = {
  layout: 'chart',
  chart: {
    type: 'metric',
    metric: { metric: 'orders', trend: { x: 'month' } },
  },
} as const satisfies Partial<AnalysisViewConfig>;

describe('a record panel', () => {
  it.each<[string, object, number | null, boolean]>([
    ['a lower bound', { total: 10_000, exact: false }, 10_000, false],
    ['an exact total', { total: 2, exact: true }, 2, true],
    ['a total the source says nothing of', { total: 2 }, 2, true],
    ['no total', { exact: false }, null, false],
  ])('says whether its total is exact: %s', async (_n, facts, total, exact) => {
    const { summary } = await panelOf(recordConfig(), {
      paged: () => Promise.resolve({ list: [{ id: 'o1' }], ...facts }) as never,
    });
    expect(summary).toMatchObject({ kind: 'record', total, exact });
  });

  it.each<[string, Partial<ViewSource>, number]>([
    ['page', { aggregate: () => Promise.reject(new Error('down')) }, 30],
    ['total', answers([{ sum_amount: 5_000, amount_sum: 5_000 }]), 5_000],
  ])('says what a sum is over: the %s', async (scope, source, value) => {
    const { summary } = await panelOf(
      recordConfig({
        summaries: [{ field: 'amount', function: AggregationFunction.SUM }],
      }),
      source,
    );
    expect(summary.summaries).toEqual({
      amount: { function: AggregationFunction.SUM, value, scope },
    });
  });

  it('counts the lanes it does not list', async () => {
    const { summary } = await panelOf(
      recordConfig({ layout: 'kanban', kanban: { lane: 'status' } }),
      {},
    );
    expect(summary.lanes).toHaveLength(6);
    // The eight declared, and the one of every other value.
    expect(summary.laneCount).toBe(9);
  });
});

describe('a kanban panel over a withheld field', () => {
  it('counts neither its records nor its lanes', async () => {
    const { summary } = await panelOf(
      recordConfig({ layout: 'kanban', kanban: { lane: 'secretTier' } }),
      {},
    );
    expect(summary).toMatchObject({ total: null, exact: false, lanes: [] });
    expect(summary).toHaveProperty('lanesWithheld');
    expect(summary).not.toHaveProperty('laneCount');
  });
});

describe('an analysis panel', () => {
  it('says that a trend was cut before its latest period', async () => {
    const { summary } = await panelOf(
      byMonth('createdAt', { ...trend, limit: 1 }),
      answers(MONTHS),
    );
    expect(summary).toMatchObject({
      chartType: 'metric',
      headline: null,
      cut: { limit: 1 },
      truncated: true,
    });
  });

  it('says that a pie is cut, and which slice is its folded rest', async () => {
    const { summary } = await panelOf(
      analysisConfig({ ...pie, limit: 10 }),
      answers(byWarehouse(11)),
    );
    expect(summary).toMatchObject({
      chartType: 'pie',
      truncated: true,
      sliceCount: 8,
    });
    expect((summary.topSlices as readonly ToolJsonObject[])[7]).toMatchObject({
      category: null,
      other: true,
    });
  });

  it('says that it may be cut where no more could be asked for', async () => {
    const { summary } = await panelOf(
      analysisConfig(),
      answers(byWarehouse(100)),
    );
    expect(summary).toMatchObject({
      rowCount: 100,
      truncated: false,
      atLimit: 100,
    });
  });

  it('says that its groups were narrowed, and which metric is estimated', async () => {
    const { summary } = await panelOf(
      analysisConfig({
        metrics: [
          { alias: 'orders', type: AggregationMetricType.COUNT },
          {
            alias: 'p95',
            type: AggregationMetricType.PERCENTILE,
            expression: {
              type: AggregationExpressionType.FIELD,
              field: 'amount',
            },
            percentile: 95,
          },
        ],
        having: {
          type: HavingExpressionType.CONDITION,
          metric: 'orders',
          operator: ComparisonOperator.GT,
          value: 1,
        },
      } as Partial<AnalysisViewConfig>),
      answers([{ warehouse: 'CN', orders: 2, p95: 20 }]),
    );
    expect(summary).toMatchObject({ narrowed: true, approximate: ['p95'] });
  });

  it('says nothing of what does not hold', async () => {
    const { summary } = await panelOf(
      byMonth('createdAt'),
      answers(MONTHS.slice(0, 1)),
    );
    expect(summary).toMatchObject({ truncated: false, atLimit: null });
    for (const mark of ['narrowed', 'approximate', 'unfinished'])
      expect(summary).not.toHaveProperty(mark);
  });

  it('names the month under way, as its column does', async () => {
    const { summary, detail } = await panelOf(
      byMonth('createdAt'),
      answers(MONTHS),
    );
    expect(summary.unfinished).toEqual({ month: SEPTEMBER });
    expect((detail.result as ToolJsonObject).columns).toMatchObject([
      { alias: 'month', unfinished: SEPTEMBER },
      { alias: 'orders' },
    ]);
  });

  it('names no month of a withheld date', async () => {
    const seen = await panelOf(byMonth('born'), answers(MONTHS));
    expect(seen.summary).toMatchObject({ rowCount: 2, truncated: false });
    expect(JSON.stringify(seen)).not.toContain('2026-0');
  });

  it.each(['none', 'shown'] as const)(
    'says which period a card is, and which is under way: the board’s dates %s',
    async dates => {
      const { summary } = await panelOf(
        byMonth('createdAt', trend),
        answers(MONTHS),
        dates,
      );
      expect(summary).toMatchObject({
        headline: 300,
        period: { at: AUGUST, skipped: SEPTEMBER },
        unfinished: { month: SEPTEMBER },
      });
    },
  );

  it('says neither where the board withholds its dates', async () => {
    const { summary } = await panelOf(
      byMonth('createdAt', trend),
      answers(MONTHS),
      'withheld',
    );
    expect(summary).toMatchObject({ headline: 300, period: null });
    expect(JSON.stringify(summary)).not.toContain('2026-0');
  });
});

describe('an answer cut to the byte limit', () => {
  // The first cuts as the tool does, the second as every answer is at last.
  it.each([2_000, 1_000])(
    'still says how many groups there are, in %i bytes',
    async bytes => {
      const engine = new ViewEngine({
        resources: [
          {
            definition: definition(analysisConfig()),
            source: testSource(answers(byWarehouse(40))),
          },
        ],
        store: new MemoryViewStore(),
      });
      const runtime = await engine.open('system:orders:asked');
      await expect
        .poll(() => runtime.getSnapshot())
        .toMatchObject({ query: { status: 'success' } });
      const out = await inspected(
        engine,
        runtime,
        { include: ['data'], rowLimit: 40 },
        bytes,
      );
      const result = out.result as ToolJsonObject;
      expect(result.rows).not.toHaveLength(40);
      expect(result).toMatchObject({ rowCount: 40, truncated: true });
    },
  );
});
