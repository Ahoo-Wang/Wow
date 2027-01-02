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
 * An answer stays on hand while the next question runs, and after one that
 * failed. What of it is masked is judged by the question it ran as, whatever
 * the view asks by now.
 */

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
  type AnalysisViewConfig,
  type DashboardViewConfig,
  type DataViewConfig,
  type DataViewDefinition,
  type RecordData,
  type ViewSource,
} from '@ahoo-wang/wow-view-engine';
import { describe, expect, it, vi } from 'vitest';
import type { ToolJsonObject } from '../../src/core/contract.js';
import {
  createViewEngineTools,
  createViewToolRegistry,
  type ExportCsvHandler,
} from '../../src/view/index.js';
import { REDACTED_VALUE } from '../../src/view/redact.js';
import {
  analysisConfig,
  dashboardConfig,
  deferred,
  ordersDefinition,
  recordConfig,
  testEnvironment,
  testSource,
} from '../fixtures.js';
import {
  describedField,
  ordersDescriptor,
  read,
} from '../fixtures/descriptor.js';

const pii = { level: 'pii', comparable: true } as const;
const options = (label: string) => [{ value: 'A', label }];

/** Orders whose `buyer`, `born`, `tax` and, by its name, `secretTier` are withheld. */
function definition(
  config: DataViewConfig,
  unit: object = {},
): DataViewDefinition {
  const base = ordersDefinition();
  const terms = (field: string) => ({
    field,
    groups: [AggregationGroupType.TERMS],
    functions: [],
  });
  const summed = (field: string) => ({
    field,
    groups: [],
    functions: [AggregationFunction.SUM],
  });
  return {
    ...base,
    fields: [
      ...base.fields
        .filter(({ name }) => name !== 'status')
        .map(field =>
          field.name === 'amount'
            ? {
                ...field,
                numeric: { type: 'money', scale: 2, currencyField: 'unit' },
              }
            : field,
        ),
      { name: 'unit', label: 'Unit', kind: 'string', ...unit },
      {
        name: 'status',
        label: 'Status',
        kind: 'enum',
        options: options('Paid'),
      },
      {
        name: 'buyer',
        label: 'Buyer',
        kind: 'enum',
        options: options('Ada'),
        sensitivity: pii,
      },
      { name: 'born', label: 'Born', kind: 'datetime', sensitivity: pii },
      {
        name: 'secretTier',
        label: 'Tier',
        kind: 'enum',
        options: options('Gold'),
      },
    ],
    record: { rowKey: 'id', paging: 'paged', layouts: ['table', 'kanban'] },
    analysis: {
      count: true,
      fields: [
        ...['warehouse', 'status', 'buyer'].map(terms),
        { ...terms('unit'), any: true, distinctCount: true },
        {
          field: 'born',
          groups: [AggregationGroupType.DATE_HISTOGRAM],
          functions: [],
          dateUnits: [AggregationDateUnit.MONTH],
        },
        summed('amount'),
      ],
    },
    views: [{ id: 'asked', title: 'Asked', config }],
  } as DataViewDefinition;
}

/** Whether the next question is still out, or was refused. */
const LEFT = [
  ['loading', () => new Promise<never>(() => {})],
  ['error', () => Promise.reject(new Error('down'))],
] as const;

/** The view of `config`, answered by `first`, and the tools over it. */
async function answered(
  config: DataViewConfig,
  first: Partial<ViewSource>,
  unit?: object,
) {
  let now = testSource(first);
  const engine = new ViewEngine({
    environment: testEnvironment().environment,
    resources: [
      {
        definition: definition(config, unit),
        source: testSource({
          paged: ((...asked) => now.paged(...asked)) as ViewSource['paged'],
          aggregate: ((...asked) =>
            now.aggregate(...asked)) as ViewSource['aggregate'],
        }),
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
                fields: [
                  { name: 'when', label: 'When', kind: 'datetime' },
                ] as DashboardViewConfig['fields'],
                panels: [
                  {
                    id: 'p0',
                    kind: 'view',
                    instanceId: 'system:orders:asked',
                    bindings: [{ dashboardField: 'when', panelField: 'born' }],
                    click: { kind: 'filter', filter: 'when' },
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
  const board = await engine.open('system:board:main');
  if (board.kind !== 'dashboard') throw new Error('expected dashboard');
  await board.ready();
  const alone = await engine.open('system:orders:asked');
  const runtimes = [alone, board.panelRuntime('p0')!] as const;
  const all = (status: string) =>
    Promise.all(
      runtimes.map(runtime =>
        expect.poll(() => runtime.getSnapshot().query.status).toBe(status),
      ),
    );
  await all('success');
  const registry = createViewToolRegistry();
  for (const runtime of [alone, board])
    registry.registerSurface({
      kind: runtime.kind,
      targetId: runtime.kind === 'dashboard' ? 'board' : 'view',
      surfaceRole: 'workbench',
      engine,
      runtime,
    } as Parameters<typeof registry.registerSurface>[0]);
  const onExportCsv = vi.fn<ExportCsvHandler>();
  const tools = createViewEngineTools({
    registry,
    profile: 'full',
    actionPolicy: { enabled: true, allowedActions: ['note'] },
    onExportCsv,
  });
  const tool = (name: string) => tools.find(each => each.name === name)!;
  const signal = new AbortController().signal;
  const call = async (name: string, args: ToolJsonObject = {}) =>
    (await tool(name).execute(args, { signal })) as ToolJsonObject;
  return {
    alone,
    call,
    tool,
    /** What the tools say of the answer, in the view and on the board. */
    told: async () => {
      const view = await call('view_inspect', {
        targetId: 'view',
        resolveLabels: true,
        rowLimit: 50,
      });
      const board = await call('view_inspect', {
        targetId: 'board',
        panelId: 'p0',
      });
      const detail = board.panelDetail as ToolJsonObject;
      return {
        result: view.result,
        insights: view.insights,
        labels: view.resolvedLabels,
        panelResult: detail.result,
        panelInsights: detail.insights,
        preview: (
          await call('view_explore', {
            targetId: 'view',
            action: 'export_csv',
          })
        ).preview,
      };
    },
    /** Asks `patch` next, of a source that does as `next` does. */
    ask: async (
      patch: Partial<DataViewConfig>,
      status: string,
      next: () => Promise<never>,
    ) => {
      now = testSource({ paged: next, aggregate: next });
      for (const runtime of runtimes) {
        runtime.edit(patch as never);
        runtime.apply();
      }
      await all(status);
    },
  };
}

const rowsOf = (...rows: RecordData[]): Partial<ViewSource> => ({
  aggregate: () => Promise.resolve({ rows }) as never,
});

const terms = (field: string, alias = 'g'): Partial<AnalysisViewConfig> => ({
  groups: [{ alias, field, type: AggregationGroupType.TERMS }],
  chart: {
    type: 'bar',
    cartesian: { x: alias, series: [{ metric: 'orders' }] },
  },
});

const byBorn = {
  groups: [
    {
      alias: 'g',
      field: 'born',
      type: AggregationGroupType.DATE_HISTOGRAM,
      unit: AggregationDateUnit.MONTH,
    },
  ],
  layout: 'chart',
  chart: { type: 'metric', metric: { metric: 'orders', trend: { x: 'g' } } },
};
const MONTHS = rowsOf(
  { g: '2026-08-01T00:00:00.000Z', orders: 300 },
  { g: '2026-09-01T00:00:00.000Z', orders: 90 },
);

const asked = (config: object) =>
  analysisConfig(config as Partial<AnalysisViewConfig>);

describe('an analysis answer is masked by the question it ran as', () => {
  it.each<[string, Partial<AnalysisViewConfig>]>([
    ['without its group', terms('warehouse', 'w')],
    ['with another group of the same alias', terms('warehouse')],
  ])('where the next question is one %s', async (_name, next) => {
    const { ask, told } = await answered(asked(byBorn), MONTHS);
    const before = await told();
    expect(before.result).toMatchObject({
      rows: [{ g: REDACTED_VALUE }, { g: REDACTED_VALUE }],
    });
    for (const [status, source] of LEFT) {
      await ask(next, status, source);
      const now = await told();
      expect(now).toEqual(before);
      expect(JSON.stringify(now)).not.toMatch(/2026/);
    }
  });

  it('and has its keys named by no other field', async () => {
    const { ask, told } = await answered(
      asked(terms('buyer')),
      rowsOf({ g: 'A', orders: 2 }),
    );
    for (const [status, source] of LEFT) {
      await ask(terms('status'), status, source);
      expect((await told()).labels).toBeUndefined();
    }
  });

  const total = {
    alias: 'total',
    type: AggregationMetricType.NUMERIC,
    function: AggregationFunction.SUM,
    expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
  };
  const sums = {
    ...terms('warehouse'),
    metrics: [total],
    chart: {
      type: 'bar',
      cartesian: { x: 'g', series: [{ metric: 'total' }] },
    },
  };
  const SUMMED = {
    g: 'CN',
    total: 1,
    total__currency: 'CNY',
    total__currencies: 1,
    total__currencyMissing: 0,
  };

  it('and keeps the currency of its amounts in a file', async () => {
    const { ask, told } = await answered(asked(sums), rowsOf(SUMMED));
    const { preview } = await told();
    expect(JSON.stringify(preview)).toMatch(/CN¥|CNY/);
    for (const [status, source] of LEFT) {
      await ask(
        { ...terms('warehouse', 'w'), metrics: analysisConfig().metrics },
        status,
        source,
      );
      expect((await told()).preview).toEqual(preview);
    }
  });

  it('and names no withheld currency, nor what a metric is held to', async () => {
    const ofBuyer = {
      alias: 'hers',
      type: AggregationMetricType.COUNT,
      filter: {
        op: 'and',
        children: [
          { field: 'buyer', operator: FilterOperator.IN, value: ['A'] },
        ],
      },
    };
    const { ask, told } = await answered(
      asked({ ...sums, metrics: [total, ofBuyer] }),
      rowsOf({ ...SUMMED, hers: 1 }),
      { sensitivity: pii },
    );
    const { preview } = await told();
    expect(JSON.stringify(preview)).not.toMatch(/CN¥|CNY|Ada/);
    for (const [status, source] of LEFT) {
      await ask(
        { ...terms('warehouse', 'w'), metrics: analysisConfig().metrics },
        status,
        source,
      );
      expect((await told()).preview).toEqual(preview);
    }
  });

  it('and under the names its source gives the fields since', async () => {
    const { environment, advance } = testEnvironment();
    const described = deferred<ReturnType<typeof read>>();
    const engine = new ViewEngine({
      environment,
      resources: [
        {
          definition: definition(asked(terms('buyer'))),
          source: testSource({
            ...rowsOf({ g: 'A', orders: 2 }),
            describe: () => described.promise,
          }),
        },
      ],
      store: new MemoryViewStore(),
    });
    const opening = engine.open('system:orders:asked');
    // The view does not wait for its source's words past their deadline.
    await vi.waitFor(async () => {
      advance(10_000);
      expect(engine.openRuntimes()).toHaveLength(1);
    });
    const runtime = await opening;
    if (runtime.kind !== 'analysis') throw new Error('expected analysis');
    await expect.poll(() => runtime.getSnapshot().query.status).toBe('success');
    const orders = ordersDescriptor();
    described.resolve(
      read({
        ...orders,
        fields: [
          ...orders.fields,
          { ...describedField('customer'), aliases: ['buyer'] },
        ],
      }),
    );
    await expect
      .poll(() => runtime.definition.narrowing?.renamed)
      .toEqual({ buyer: 'customer' });
    expect(runtime.getSnapshot().result?.config.groups).toMatchObject([
      { field: 'buyer' },
    ]);
    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'analysis',
      targetId: 'view',
      surfaceRole: 'workbench',
      engine,
      runtime,
    });
    const out = (await createViewEngineTools({ registry })
      .find(({ name }) => name === 'view_inspect')!
      .execute(
        { include: ['data'] },
        { signal: new AbortController().signal },
      )) as ToolJsonObject;
    expect(out.result).toMatchObject({ rows: [{ g: REDACTED_VALUE }] });
  });

  it('and takes no press of a tool on its withheld group', async () => {
    const { ask, call } = await answered(asked(byBorn), MONTHS);
    for (const [status, source] of LEFT) {
      await ask(terms('warehouse', 'w'), status, source);
      expect(
        await call('dashboard_control', {
          targetId: 'board',
          action: 'cross_filter',
          panelId: 'p0',
          row: { g: '2026-08-01T00:00:00.000Z' },
        }),
      ).toMatchObject({ ok: false, code: 'forbidden' });
    }
  });
});

describe('a kanban over a withheld lane field stays closed', () => {
  const kanban = (lane: string) =>
    ({ layout: 'kanban', kanban: { lane } }) as const;

  it.each([
    ['another lane field', kanban('status')],
    ['a table', { layout: 'table' } as const],
  ])('until the next question answers: %s', async (_name, next) => {
    const { alone, ask, call, tool } = await answered(
      recordConfig(kanban('secretTier')),
      {},
    );
    for (const [status, source] of LEFT) {
      await ask(next, status, source);
      const view = await call('view_inspect', { targetId: 'view' });
      const board = await call('view_inspect', {
        targetId: 'board',
        panelId: 'p0',
      });
      for (const seen of [view, board.panelDetail])
        expect(seen).toMatchObject({
          query: {
            paging: null,
            kanban: { laneField: 'secretTier', lanes: [] },
          },
          rows: { items: [] },
        });
      expect(JSON.stringify([view, board])).not.toContain('o-1');

      for (const record of [
        { selection: { mode: 'replace', keys: ['o-1'] } },
        { detail: { action: 'open', rowKey: 'o-1' } },
        { kanban: { loadMoreLaneId: 'A' } },
      ] as readonly ToolJsonObject[])
        expect(
          await call('view_query', { targetId: 'view', record }),
        ).toMatchObject({
          code: 'forbidden',
          hint: expect.stringContaining('view_query(refresh: true)'),
        });
      expect(await call('view_query', { targetId: 'view' })).toMatchObject({
        rowCount: status === 'error' ? null : 0,
      });
      expect(
        await call('view_explore', { targetId: 'view', action: 'export_csv' }),
      ).toMatchObject({ code: 'forbidden' });
      for (const [name, args] of [
        ['view_export', {}],
        ['view_run_action', { actionId: 'note', rowKeys: ['o-1'] }],
      ] as const)
        expect(
          await tool(name).precheck!({ targetId: 'view', ...args }),
        ).toMatchObject({
          allowed: false,
          reason: expect.stringContaining('sensitive lane'),
        });
    }
    expect(alone.getSnapshot().result).not.toBeNull();
  });

  it('and is open once it does', async () => {
    const { ask, call } = await answered(
      recordConfig(kanban('secretTier')),
      {},
    );
    await ask({ layout: 'table' }, 'success', testSource().paged as never);
    const out = await call('view_inspect', { targetId: 'view' });
    expect(out.query).not.toHaveProperty('kanban');
    expect(out.rows).toMatchObject({ returnedCount: 2 });
  });
});
