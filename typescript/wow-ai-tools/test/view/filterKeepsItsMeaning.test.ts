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

/** A filter the model writes compiles to the same meaning or is refused. */

import { describe, expect, it, vi } from 'vitest';
import {
  AggregationGroupType,
  AggregationMetricType,
  FilterOperator,
} from '@ahoo-wang/wow-client/dsl';
import type { ToolJsonObject } from '../../src/core/contract.js';
import {
  MemoryViewStore,
  ViewEngine,
  type AnalysisViewConfig,
  type FieldDefinition,
  type FilterTree,
} from '@ahoo-wang/wow-view-engine';
import { mapFilterAcross } from '@ahoo-wang/wow-view-engine/spi';
import { createViewExploreTool } from '../../src/view/exploreView.js';
import { waitForRuntimeQueryOutcome } from '../../src/view/wait.js';
import type { RecordViewRuntime } from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import { normalizeFilterInput } from '../../src/view/normalizeFilter.js';
import { filterShapeRefusal } from '../../src/view/filterInputShape.js';
import { analysisConfig, ordersDefinition, recordConfig } from '../fixtures.js';

async function setup(more: readonly Record<string, unknown>[] = []) {
  const engine = new ViewEngine({
    resources: [
      {
        definition: ordersDefinition(),
        source: memorySource([
          { id: 'o1', status: 'CANCELLED', amount: 1 },
          { id: 'o2', status: 'PAID', amount: 2 },
          { id: 'o3', status: 'NEW', amount: 3 },
          ...more,
        ]),
      },
    ],
    store: new MemoryViewStore(),
  });
  const runtime = (await engine.open('system:orders:all')) as RecordViewRuntime;
  runtime.apply();
  await vi.waitFor(() =>
    expect(runtime.getSnapshot().result?.data.kind).toBe('record'),
  );
  const registry = createViewToolRegistry();
  registry.registerSurface({
    kind: 'record',
    targetId: 'rec',
    surfaceRole: 'workbench',
    engine,
    runtime,
  });
  const query = createViewEngineTools({ registry }).find(
    tool => tool.name === 'view_query',
  )!;
  const run = async (filter: ToolJsonObject) =>
    (await query.execute(
      { targetId: 'rec', filter },
      { signal: new AbortController().signal },
    )) as ToolJsonObject;
  return { runtime, run };
}

const CANCELLED = { field: 'status', operator: 'eq', value: 'CANCELLED' };
const PAID_OP = { op: 'eq', field: 'status', value: 'PAID' };

describe('#9912 a filter group keeps its operator', () => {
  it.each([
    ['children', { op: 'nor', children: [CANCELLED] }],
    [
      'operands',
      {
        op: 'nor',
        operands: [{ op: 'eq', field: 'status', value: 'CANCELLED' }],
      },
    ],
    ['conditions', { op: 'nor', conditions: [CANCELLED] }],
    ['an upper-case operator', { op: 'NOR', children: [CANCELLED] }],
  ])('keeps a top-level nor given as %s', async (_n, filter) => {
    const { runtime, run } = await setup();
    const out = await run(filter as ToolJsonObject);
    expect(out.ok).toBe(true);
    expect(runtime.getSnapshot().draft.filter.op).toBe('nor');
    await vi.waitFor(() => {
      const data = runtime.getSnapshot().result?.data;
      const ids =
        data?.kind === 'record' ? data.view.rows.map(row => row.key) : [];
      expect(ids).toEqual(['o2', 'o3']);
    });
  });

  it('keeps or', async () => {
    const { runtime, run } = await setup();
    await run({ op: 'or', children: [CANCELLED] });
    expect(runtime.getSnapshot().draft.filter.op).toBe('or');
  });

  it.each([['xor'], ['not'], [7]])(
    'refuses a group operator %j, and leaves the filter as it was',
    async op => {
      const { runtime, run } = await setup();
      const before = runtime.getSnapshot().draft.filter;
      const out = await run({ op, children: [CANCELLED] } as ToolJsonObject);
      expect(out.code).toBe('invalid_arguments');
      expect(runtime.getSnapshot().draft.filter).toEqual(before);
    },
  );
});

describe('#9913 a strict date bound keeps its meaning', () => {
  const FIELDS: readonly FieldDefinition[] = [
    { name: 'createdAt', label: 'Created', kind: 'datetime' },
  ];
  const leaf = (op: string, value: unknown) =>
    normalizeFilterInput({ op, field: 'createdAt', value }, FIELDS);

  it.each([
    ['lt', '2026-09-30', 'lte', '2026-09-29'],
    ['gt', '2026-09-01', 'gte', '2026-09-02'],
    ['lt', '2026-03-01', 'lte', '2026-02-28'],
    ['gt', '2026-12-31', 'gte', '2027-01-01'],
    ['lte', '2026-09-30', 'lte', '2026-09-30'],
    ['gte', '2026-09-01', 'gte', '2026-09-01'],
    ['lt', '2026-09-30T10:00:00.000Z', 'lte', '2026-09-30T10:00:00.000Z'],
    ['gt', { type: 'absolute', from: '2026-12-31' }, 'gte', '2027-01-01'],
    ['lt', { type: 'absolute', from: '2026-03-01' }, 'lte', '2026-02-28'],
    [
      'lt',
      { type: 'absolute', from: '2026-09-17', to: '2026-09-17' },
      'lte',
      '2026-09-16',
    ],
    ['gte', { type: 'absolute', from: '2026-09-17' }, 'gte', '2026-09-17'],
    ['lte', { type: 'absolute', from: '2026-09-17' }, 'lte', '2026-09-17'],
    [
      'gt',
      { type: 'absolute', from: '2026-09-17T10:00:00Z' },
      'gte',
      '2026-09-17T10:00:00Z',
    ],
  ])('%s %j is %s %s', (op, value, operator, from) => {
    expect(leaf(op, value)).toMatchObject({
      children: [
        {
          field: 'createdAt',
          operator,
          value: { type: 'absolute', from },
        },
      ],
    });
  });

  it.each([
    [
      { type: 'absolute', from: '2026-09-17', timeZone: 'Asia/Shanghai' },
      { type: 'absolute', from: '2026-09-18', timeZone: 'Asia/Shanghai' },
    ],
    [
      { type: 'absolute', from: '2026-09-17', to: '2026-09-17' },
      { type: 'absolute', from: '2026-09-18' },
    ],
  ])('moves the one day %j names, and nothing else of it', (value, moved) => {
    expect(leaf('gt', value)).toEqual({
      op: 'and',
      children: [{ field: 'createdAt', operator: 'gte', value: moved }],
    });
  });

  it.each([['2026-02-31'], [{ type: 'absolute', from: '2026-02-31' }]])(
    'moves no day that is not in the calendar: %j',
    value => {
      expect(JSON.stringify(leaf('gt', value))).toContain('2026-02-31');
    },
  );

  it('refuses a strict bound it cannot keep (a preset)', () => {
    const out = leaf('lt', { type: 'preset', preset: 'lastMonth' });
    expect(JSON.stringify(out)).not.toContain('"operator":"lte"');
  });
});

describe('#9914 a drill or an ad-hoc question carries the view’s filter and scope', () => {
  const byWh: AnalysisViewConfig = {
    ...analysisConfig(),
    groups: [
      { field: 'warehouse', type: AggregationGroupType.TERMS, alias: 'wh' },
    ],
    metrics: [{ type: AggregationMetricType.COUNT, alias: 'cnt' }],
    filter: {
      op: FilterOperator.AND,
      children: [{ field: 'amount', operator: FilterOperator.GTE, value: 50 }],
    },
  };
  const ROWS = [
    { id: '1', warehouse: 'CN', status: 'PAID', amount: 100 },
    { id: '2', warehouse: 'CN', status: 'NEW', amount: 200 },
    { id: '3', warehouse: 'US', status: 'PAID', amount: 300 },
  ];

  const PAID_SCOPE = {
    op: FilterOperator.AND,
    children: [{ field: 'status', operator: FilterOperator.EQ, value: 'PAID' }],
  };

  async function drillSetup(
    targetFields?: readonly FieldDefinition[],
    scope: FilterTree = PAID_SCOPE,
    filter: AnalysisViewConfig['filter'] = byWh.filter,
    maxFilterNodes?: number,
  ) {
    const base = ordersDefinition();
    const engine = new ViewEngine({
      ...(maxFilterNodes ? { limits: { maxFilterNodes } } : {}),
      resources: [
        {
          definition: ordersDefinition({
            views: [
              {
                id: 'byWh',
                title: 'By warehouse',
                config: { ...byWh, filter },
              },
            ],
          }),
          source: memorySource(ROWS),
        },
        {
          definition: {
            ...base,
            id: 'shipments',
            title: 'Shipments',
            fields: [...(targetFields ?? base.fields)],
            views: [{ id: 'all', title: 'All', config: recordConfig() }],
          },
          source: memorySource([]),
        },
      ],
      store: new MemoryViewStore(),
    });
    const analysis = await engine.open('system:orders:byWh');
    if (analysis.kind !== 'analysis') throw new Error('expected analysis');
    expect(analysis.setScopeFilter(scope)).toEqual([]);
    await waitForRuntimeQueryOutcome(analysis, () => analysis.apply(), {
      signal: new AbortController().signal,
    });
    const navigate = vi.fn();
    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'analysis',
      targetId: 'ana',
      surfaceRole: 'workbench',
      engine,
      runtime: analysis,
      explore: { canBack: false, canReturnToDashboard: false, navigate },
    });
    const explore = createViewExploreTool({ registry });
    const run = async (args: ToolJsonObject) =>
      (await explore.execute(
        { targetId: 'ana', ...args },
        { signal: new AbortController().signal },
      )) as ToolJsonObject;
    const viewQuery = createViewEngineTools({ registry }).find(
      tool => tool.name === 'view_query',
    )!;
    const query = async (args: ToolJsonObject) =>
      (await viewQuery.execute(
        { targetId: 'ana', ...args },
        { signal: new AbortController().signal },
      )) as ToolJsonObject;
    return { navigate, run, query, registry, engine };
  }

  it('cross_dataset_drill carries the view’s filter and the host’s scope', async () => {
    const { navigate, run } = await drillSetup();
    const out = await run({
      action: 'cross_dataset_drill',
      targetDefinitionId: 'shipments',
      row: { wh: 'CN' },
    });
    expect(out.ok).toBe(true);
    const target = navigate.mock.calls[0][0];
    expect(JSON.stringify(target.config.filter)).toContain('"amount"');
    expect(JSON.stringify(target.config.filter)).toContain('"warehouse"');
    expect(target.scopeFilter).toEqual({
      op: 'and',
      children: [{ field: 'status', operator: 'eq', value: 'PAID' }],
    });
  });

  it.each([
    [
      'another field: one group, in simple mode',
      { field: 'amount', operator: FilterOperator.GTE, value: 50 },
      (group: unknown) => [group],
      'simple',
    ],
    [
      'the field of the group: beside it, in advanced mode',
      { field: 'warehouse', operator: FilterOperator.NE, value: 'US' },
      (group: unknown) => [{ op: FilterOperator.AND, children: [group] }],
      'advanced',
    ],
  ])(
    'cross_dataset_drill joins the group to a filter on %s (#10512)',
    async (_where, own, beside, filterMode) => {
      const { navigate, run } = await drillSetup(undefined, PAID_SCOPE, {
        op: FilterOperator.AND,
        children: [own],
      });
      expect((await run(DRILL as ToolJsonObject)).ok).toBe(true);
      const { config } = navigate.mock.calls[0][0];
      const group = {
        field: 'warehouse',
        operator: FilterOperator.EQ,
        value: 'CN',
      };
      expect(config.filter).toEqual({
        op: FilterOperator.AND,
        children: [own, ...beside(group)],
      });
      expect(config.filterMode).toBe(filterMode);
    },
  );

  it('refuses a drill whose scope has no field in the target, and names a filter part left behind', async () => {
    const base = ordersDefinition().fields;
    const noStatus = base.filter(field => field.name !== 'status');
    const refused = await drillSetup(noStatus);
    const out = await refused.run({
      action: 'cross_dataset_drill',
      targetDefinitionId: 'shipments',
      row: { wh: 'CN' },
    });
    expect(out.code).toBe('forbidden');
    expect(refused.navigate).not.toHaveBeenCalled();

    const noAmount = base.filter(field => field.name !== 'amount');
    const warned = await drillSetup(noAmount);
    const ok = await warned.run({
      action: 'cross_dataset_drill',
      targetDefinitionId: 'shipments',
      row: { wh: 'CN' },
    });
    expect(ok.ok).toBe(true);
    expect(JSON.stringify(ok.warnings)).toContain('left behind');
  });

  it('warns that OR/NOR sibling conditions were left behind with an unmapped field (#10668)', async () => {
    const base = ordersDefinition().fields;
    const noAmount = base.filter(field => field.name !== 'amount');
    const { run } = await drillSetup(noAmount, PAID_SCOPE, {
      op: FilterOperator.OR,
      children: [
        { field: 'status', operator: FilterOperator.EQ, value: 'PAID' },
        { field: 'amount', operator: FilterOperator.GTE, value: 50 },
      ],
    });
    const out = await run({
      action: 'cross_dataset_drill',
      targetDefinitionId: 'shipments',
      row: { wh: 'CN' },
    });
    expect(out.ok).toBe(true);
    const warnings = JSON.stringify(out.warnings);
    expect(warnings).toContain('amount');
    expect(warnings).toMatch(/any of.*none of/i);
  });

  it('warns of expanded list filters left behind on cross_dataset_drill, and omits unfiltered elements (#10668)', async () => {
    const base = ordersDefinition();
    const withElements = ordersDefinition({
      fields: [
        ...base.fields,
        {
          name: 'items',
          label: 'Items',
          kind: 'elementMatch',
          elements: [
            { name: 'category', label: 'Category', kind: 'string' },
            {
              name: 'tags',
              label: 'Tags',
              kind: 'elementMatch',
              elements: [{ name: 'name', label: 'Name', kind: 'string' }],
            },
          ],
        },
      ],
      analysis: {
        ...base.analysis!,
        rootGroups: true,
        elements: [
          {
            path: 'items',
            aggregations: [
              {
                field: 'category',
                groups: [AggregationGroupType.TERMS],
                functions: [],
              },
            ],
          },
          {
            path: 'tags',
            aggregations: [
              {
                field: 'name',
                groups: [AggregationGroupType.TERMS],
                functions: [],
              },
            ],
          },
        ],
      },
      views: [
        {
          id: 'byWhElements',
          title: 'By warehouse',
          config: analysisConfig({
            elements: [
              {
                path: 'items',
                filter: {
                  op: FilterOperator.AND,
                  children: [
                    {
                      field: 'items.category',
                      operator: FilterOperator.EQ,
                      value: 'books',
                    },
                  ],
                },
              },
              { path: 'tags' },
            ],
            groups: [
              {
                alias: 'wh',
                field: 'warehouse',
                type: AggregationGroupType.TERMS,
              },
            ],
            metrics: [{ alias: 'orders', type: AggregationMetricType.COUNT }],
          }),
        },
      ],
    });
    const engine = new ViewEngine({
      resources: [
        {
          definition: withElements,
          source: memorySource([
            {
              id: '1',
              warehouse: 'CN',
              status: 'PAID',
              amount: 100,
              items: [{ category: 'books', tags: [{ name: 'vip' }] }],
            },
          ]),
        },
        {
          definition: {
            ...base,
            id: 'shipments',
            title: 'Shipments',
            views: [{ id: 'all', title: 'All', config: recordConfig() }],
          },
          source: memorySource([]),
        },
      ],
      store: new MemoryViewStore(),
    });
    const analysis = await engine.open('system:orders:byWhElements');
    if (analysis.kind !== 'analysis') throw new Error('expected analysis');
    await waitForRuntimeQueryOutcome(analysis, () => analysis.apply(), {
      signal: new AbortController().signal,
    });
    const navigate = vi.fn();
    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'analysis',
      targetId: 'ana',
      surfaceRole: 'workbench',
      engine,
      runtime: analysis,
      explore: { canBack: false, canReturnToDashboard: false, navigate },
    });
    const explore = createViewExploreTool({ registry });
    const out = (await explore.execute(
      {
        targetId: 'ana',
        action: 'cross_dataset_drill',
        targetDefinitionId: 'shipments',
        row: { wh: 'CN' },
      },
      { signal: new AbortController().signal },
    )) as ToolJsonObject;
    expect(out.ok).toBe(true);
    const warnings = JSON.stringify(out.warnings);
    expect(warnings).toContain('items');
    expect(warnings).not.toContain('tags');
  });

  const statusAsEnum = (values: readonly string[]) =>
    ordersDefinition().fields.map(field =>
      field.name === 'status'
        ? {
            ...field,
            kind: 'enum',
            options: values.map(value => ({ value, label: value })),
          }
        : field,
    );
  const CONTAINS_SCOPE = {
    op: FilterOperator.AND,
    children: [
      { field: 'status', operator: FilterOperator.CONTAINS, value: 'PAI' },
    ],
  };
  const HEADLESS = {
    action: 'open_ad_hoc',
    targetDefinitionId: 'shipments',
    adHoc: {
      kind: 'record',
      config: { kind: 'record' },
      showInWorkbench: false,
    },
  };
  const SHOWN = {
    ...HEADLESS,
    adHoc: { ...HEADLESS.adHoc, showInWorkbench: true },
  };
  const DRILL = {
    action: 'cross_dataset_drill',
    targetDefinitionId: 'shipments',
    row: { wh: 'CN' },
  };

  it.each([
    ['an operator the target refuses', CONTAINS_SCOPE, ['PAID'], DRILL],
    ['a value the target refuses', PAID_SCOPE, ['NEW'], DRILL],
    ['an operator the target refuses', CONTAINS_SCOPE, ['PAID'], HEADLESS],
    ['a value the target refuses', PAID_SCOPE, ['NEW'], HEADLESS],
    ['an operator the target refuses', CONTAINS_SCOPE, ['PAID'], SHOWN],
  ])(
    'refuses to carry a scope with %s (%#)',
    async (_n, scope, options, args) => {
      const { navigate, run } = await drillSetup(statusAsEnum(options), scope);
      const out = await run(args as ToolJsonObject);
      expect(out.code).toBe('forbidden');
      expect(navigate).not.toHaveBeenCalled();
    },
  );

  it('leaves behind a filter part the target refuses, and says so', async () => {
    const { navigate, run } = await drillSetup(
      statusAsEnum(['PAID']),
      PAID_SCOPE,
      {
        op: FilterOperator.AND,
        children: [
          { field: 'amount', operator: FilterOperator.GTE, value: 50 },
          { field: 'status', operator: FilterOperator.CONTAINS, value: 'PA' },
        ],
      },
    );
    const out = await run(DRILL as ToolJsonObject);
    expect(out.ok).toBe(true);
    expect(JSON.stringify(out.warnings)).toContain('left behind');
    const target = navigate.mock.calls[0][0];
    expect(JSON.stringify(target.config.filter)).toContain('"amount"');
    expect(JSON.stringify(target.config.filter)).not.toContain('"contains"');
    expect(target.scopeFilter).toEqual(PAID_SCOPE);
  });

  it('refuses an ad-hoc question on the same dataset that its scope would not narrow', async () => {
    const { run } = await drillSetup(undefined, PAID_SCOPE, byWh.filter, 4);
    const leaf = (field: string, value: unknown) => ({
      field,
      operator: FilterOperator.EQ,
      value,
    });
    const out = await run({
      ...HEADLESS,
      targetDefinitionId: 'orders',
      adHoc: {
        ...HEADLESS.adHoc,
        config: {
          kind: 'record',
          filter: {
            op: 'and',
            children: [
              leaf('status', 'NEW'),
              leaf('warehouse', 'CN'),
              leaf('id', '1'),
            ],
          },
        },
      },
    } as ToolJsonObject);
    expect(out.code).toBe('forbidden');
  });

  const TWO_WAYS = {
    op: 'and',
    children: [{ op: 'nor', children: [CANCELLED], operands: [PAID_OP] }],
  };

  it('refuses a drill whose scope the target would not admit with the drilled config', async () => {
    const { navigate, run } = await drillSetup(
      undefined,
      PAID_SCOPE,
      byWh.filter,
      4,
    );
    const out = await run(DRILL as ToolJsonObject);
    expect(out.code).toBe('forbidden');
    expect(navigate).not.toHaveBeenCalled();
  });

  it('refuses an ad-hoc question naming a surface that is not there while a scope is held', async () => {
    const { run, registry, engine } = await drillSetup();
    registry.setHostContext({ engine });
    const out = await run({
      ...HEADLESS,
      targetId: 'nope',
      targetDefinitionId: 'orders',
    } as ToolJsonObject);
    expect(out.code).toBe('not_found');
  });

  it('refuses an ad-hoc question carrying a blank condition', async () => {
    const { run } = await drillSetup();
    const out = await run({
      ...HEADLESS,
      targetDefinitionId: 'orders',
      adHoc: {
        ...HEADLESS.adHoc,
        config: {
          kind: 'record',
          filter: {
            op: 'and',
            children: [{ field: 'status', operator: 'eq' }],
          },
        },
      },
    } as ToolJsonObject);
    expect(out.code).toBe('invalid_arguments');
  });

  it('refuses an analysis filter it cannot read, and changes nothing', async () => {
    const { query } = await drillSetup();
    const out = await query({ filter: { op: 'xor', children: [CANCELLED] } });
    expect(out.code).toBe('invalid_arguments');
  });

  it('refuses an element-match predicate given two ways', () => {
    expect(
      filterShapeRefusal({
        op: 'element-match',
        field: 'items',
        predicate: TWO_WAYS,
      }),
    ).toContain('one way');
  });

  it('refuses an ad-hoc filter given two ways at any depth', async () => {
    const { run } = await drillSetup();
    const out = await run({
      ...HEADLESS,
      targetDefinitionId: 'orders',
      adHoc: {
        ...HEADLESS.adHoc,
        config: { kind: 'record', filter: TWO_WAYS },
      },
    } as ToolJsonObject);
    expect(out.code).toBe('invalid_arguments');
  });

  it('refuses a metric filter given two ways', async () => {
    const { query } = await drillSetup();
    const out = await query({
      analysis: {
        metrics: [
          { type: AggregationMetricType.COUNT, alias: 'cnt', filter: TWO_WAYS },
        ],
      },
    } as ToolJsonObject);
    expect(out.code).toBe('invalid_arguments');
  });

  it('answers a headless ad-hoc question within the view’s scope', async () => {
    const { run } = await drillSetup();
    const out = await run({
      action: 'open_ad_hoc',
      targetDefinitionId: 'orders',
      adHoc: {
        kind: 'record',
        config: { kind: 'record' },
        showInWorkbench: false,
      },
    });
    expect(out.ok).toBe(true);
    expect(out.rowCount).toBe(2);
  });
});

describe('a filter carried onto another dataset only ever widens', () => {
  const SOURCE: readonly FieldDefinition[] = [
    { name: 'a', label: 'a', kind: 'string' },
    { name: 'b', label: 'b', kind: 'string' },
  ];
  const TARGET: readonly FieldDefinition[] = [
    { name: 'a', label: 'a', kind: 'string' },
  ];
  const leaf = (field: string) => ({
    field,
    operator: FilterOperator.EQ,
    value: 'x',
  });
  it.each([
    ['and drops the part alone', 'and', { op: 'and', children: [leaf('a')] }],
    ['or drops whole', 'or', null],
    ['nor drops whole', 'nor', null],
  ])('%s', (_n, op, expected) => {
    const out = mapFilterAcross(
      { op: op as 'and', children: [leaf('a'), leaf('b')] },
      SOURCE,
      TARGET,
    );
    expect(out.filter).toEqual(expected);
    expect(out.unmapped).toEqual(['b']);
  });

  it('carries a reference field onto the target field of the same aggregate', () => {
    const reference = { contextName: 'sales', aggregateName: 'customer' };
    const out = mapFilterAcross(
      { op: 'and', children: [leaf('buyer')] },
      [{ name: 'buyer', label: 'Buyer', kind: 'string', reference }],
      [
        { name: 'buyer', label: 'Buyer', kind: 'number' },
        { name: 'customer', label: 'Customer', kind: 'string', reference },
      ],
    );
    expect(out.filter).toEqual({
      op: 'and',
      children: [{ ...leaf('buyer'), field: 'customer' }],
    });
  });

  it.each([['or'], ['nor']])(
    'carries a %s holding an empty and, which is no condition on either side',
    op => {
      const filter = {
        op: op as 'or',
        children: [{ op: 'and' as const, children: [] }, leaf('a')],
      };
      const out = mapFilterAcross(filter, SOURCE, TARGET);
      expect(out).toEqual({ filter, unmapped: [] });
    },
  );

  it('drops a nor whose nested and would lose a part', () => {
    const out = mapFilterAcross(
      {
        op: 'and',
        children: [
          leaf('a'),
          {
            op: 'nor',
            children: [{ op: 'and', children: [leaf('a'), leaf('b')] }],
          },
        ],
      },
      SOURCE,
      TARGET,
    );
    expect(out.filter).toEqual({ op: 'and', children: [leaf('a')] });
  });
});

describe('a filter that cannot be read as written is refused, never cleared', () => {
  it.each([
    [
      'an upper-case operands group',
      {
        op: 'NOR',
        operands: [{ op: 'eq', field: 'status', value: 'CANCELLED' }],
      },
      'nor',
    ],
    [
      'a logic operands group',
      {
        logic: 'nor',
        operands: [{ op: 'eq', field: 'status', value: 'CANCELLED' }],
      },
      'nor',
    ],
    [
      'a nested upper-case group',
      { op: 'and', children: [{ op: 'NOR', children: [CANCELLED] }] },
      'and',
    ],
  ])('keeps %s', async (_n, filter, op) => {
    const { runtime, run } = await setup();
    const out = await run(filter as ToolJsonObject);
    expect(out.ok).toBe(true);
    expect(runtime.getSnapshot().draft.filter.op).toBe(op);
    expect(JSON.stringify(runtime.getSnapshot().draft.filter)).toContain(
      'CANCELLED',
    );
  });

  it.each([
    [
      'an unknown operand',
      {
        op: 'and',
        operands: [{ op: 'not-a-thing', field: 'status', value: 'X' }],
      },
    ],
    [
      'an unreadable condition',
      { conditions: [{ op: 'not-a-thing', field: 'status' }] },
    ],
    ['conditions that are no list', { conditions: { field: 'status' } }],
    [
      'conditions given two ways',
      { conditions: [CANCELLED], children: [CANCELLED] },
    ],
    [
      'a condition carrying nor',
      { op: 'nor', field: 'status', operator: 'eq', value: 'CANCELLED' },
    ],
    ['a condition left undefined', { conditions: [undefined] }],
    ['a condition JSON cannot spell', { conditions: [10n] }],
    [
      'a nested group given two ways',
      {
        op: 'and',
        children: [{ op: 'nor', children: [CANCELLED], operands: [PAID_OP] }],
      },
    ],
    [
      'a group given two ways inside operands',
      {
        op: 'and',
        operands: [{ op: 'nor', operands: [PAID_OP], children: [CANCELLED] }],
      },
    ],
    [
      'a conditions item given two ways',
      {
        conditions: [{ op: 'nor', children: [CANCELLED], operands: [PAID_OP] }],
      },
    ],
    [
      'a group that also names a field',
      {
        op: 'or',
        field: 'status',
        conditions: [CANCELLED, { field: 'amount', operator: 'gte', value: 3 }],
      },
    ],
    [
      'a nested group whose op and logic differ',
      {
        op: 'and',
        children: [
          {
            op: 'or',
            logic: 'and',
            children: [
              CANCELLED,
              { field: 'amount', operator: 'gte', value: 3 },
            ],
          },
        ],
      },
    ],
  ])('refuses %s, and changes nothing', async (_n, filter) => {
    const { runtime, run } = await setup();
    const before = runtime.getSnapshot().draft.filter;
    const out = await run(filter as ToolJsonObject);
    expect(out.code).toBe('invalid_arguments');
    expect(runtime.getSnapshot().draft.filter).toEqual(before);
  });

  it.each([
    [{ op: 'or' }],
    [{ op: 'AND' }],
    [{ op: 'nor', mode: 'merge' }],
    [{ mode: 'merge' }],
  ])('reads a group with no conditions %j as no condition', async filter => {
    const { runtime, run } = await setup();
    const out = await run(filter as ToolJsonObject);
    expect(out.ok).toBe(true);
    expect(JSON.stringify(runtime.getSnapshot().draft.filter)).not.toContain(
      'CANCELLED',
    );
  });

  it('reads an in written with value as its list', () => {
    expect(
      normalizeFilterInput(
        { op: 'in', field: 'status', value: ['PAID', 'NEW'] },
        ordersDefinition().fields,
      ),
    ).toMatchObject({
      children: [{ field: 'status', operator: 'in', value: ['PAID', 'NEW'] }],
    });
  });

  it('refuses a strict instant on a field of whole days, and keeps one on a field compared by instant', () => {
    const day: FieldDefinition = {
      name: 'day',
      label: 'Day',
      kind: 'date',
      temporal: { type: 'date' },
    };
    const byInstant: FieldDefinition = {
      name: 'day',
      label: 'Day',
      kind: 'date',
    };
    const read = (field: FieldDefinition, value: unknown) =>
      normalizeFilterInput({ op: 'lt', field: 'day', value }, [field]);
    const loggedAsDate: FieldDefinition = {
      name: 'day',
      label: 'Logged',
      kind: 'datetime',
      temporal: { type: 'date' },
    };
    expect(read(loggedAsDate, '2026-01-31T10:00:00Z')).toMatchObject({
      children: [
        {
          operator: 'lte',
          value: { type: 'absolute', from: '2026-01-31T10:00:00Z' },
        },
      ],
    });
    for (const value of [
      '2026-01-31T00:00:00',
      '2026-01-31T00:00:00+08:00',
      Date.UTC(2026, 0, 31),
    ]) {
      expect(JSON.stringify(read(day, value))).not.toContain('"lte"');
    }
    expect(read(day, '2026-01-31')).toMatchObject({
      children: [
        { operator: 'lte', value: { type: 'absolute', from: '2026-01-30' } },
      ],
    });
    expect(
      read(day, {
        type: 'absolute',
        from: '2026-01-31',
        timeZone: 'Asia/Shanghai',
      }),
    ).toMatchObject({
      children: [
        { operator: 'lte', value: { type: 'absolute', from: '2026-01-30' } },
      ],
    });
    expect(read(byInstant, '2026-01-31T10:00:00Z')).toMatchObject({
      children: [
        {
          operator: 'lte',
          value: { type: 'absolute', from: '2026-01-31T10:00:00Z' },
        },
      ],
    });
  });

  it('keeps a strict absolute bound on a field compared by instant', () => {
    const absolute = { type: 'absolute', from: '2026-01-31T10:00:00Z' };
    expect(
      normalizeFilterInput({ op: 'lt', field: 'createdAt', value: absolute }, [
        { name: 'createdAt', label: 'Created', kind: 'datetime' },
      ]),
    ).toMatchObject({
      children: [{ operator: 'lte', value: absolute }],
    });
  });

  it('keeps a strict relative bound on a field compared by instant', () => {
    const relative = {
      type: 'relative',
      amount: 7,
      unit: 'day',
      direction: 'past',
    };
    expect(
      normalizeFilterInput({ op: 'gt', field: 'createdAt', value: relative }, [
        { name: 'createdAt', label: 'Created', kind: 'datetime' },
      ]),
    ).toMatchObject({
      children: [{ operator: 'gte', value: relative }],
    });
  });
});

describe('a condition written with no value keeps its meaning', () => {
  it('reads value before an empty values on an in, as before', async () => {
    const { runtime, run } = await setup();
    const out = await run({
      conditions: [
        { field: 'status', operator: 'in', value: ['PAID'], values: [] },
      ],
    });
    expect(out.ok).toBe(true);
    expect(JSON.stringify(runtime.getSnapshot().draft.filter)).toContain(
      'PAID',
    );
  });

  it.each([
    ['eq', 'conditions', 'o4'],
    ['ne', 'conditions', 'o1,o2,o3'],
    ['eq', 'a tree', 'o4'],
    ['ne', 'a tree', 'o1,o2,o3'],
  ])(
    'reads a condition %s null, written in %s, as a test for no value',
    async (operator, written, ids) => {
      const { runtime, run } = await setup([
        { id: 'o4', status: null, amount: 4 },
      ]);
      const leaf = { field: 'status', operator, value: null };
      const out = await run(
        written === 'conditions'
          ? { conditions: [leaf] }
          : { op: 'and', children: [leaf] },
      );
      expect(out.ok).toBe(true);
      await vi.waitFor(() => {
        const data = runtime.getSnapshot().result?.data;
        const rows =
          data?.kind === 'record' ? data.view.rows.map(row => row.key) : [];
        expect(rows.join(',')).toBe(ids);
      });
    },
  );

  it.each([
    ['an expression', { op: 'in', field: 'status', values: [] }],
    [
      'a condition',
      { conditions: [{ field: 'status', operator: 'in', value: [] }] },
    ],
    [
      'a nested leaf',
      { op: 'and', children: [{ field: 'status', operator: 'in', value: [] }] },
    ],
    [
      'a condition with no value',
      { conditions: [{ field: 'status', operator: 'eq' }] },
    ],
    [
      'a condition with an empty text',
      { conditions: [{ field: 'status', operator: 'contains', value: '' }] },
    ],
    [
      'an in with no list',
      { conditions: [{ field: 'status', operator: 'in' }] },
    ],
    [
      'a tree condition with no value',
      { op: 'and', children: [{ field: 'status', operator: 'ne' }] },
    ],
    [
      'a gt with a null value',
      { conditions: [{ field: 'amount', operator: 'gt', value: null }] },
    ],
  ])('refuses in with no values, written as %s', async (_n, filter) => {
    const { runtime, run } = await setup();
    const before = runtime.getSnapshot().draft.filter;
    const out = await run(filter as ToolJsonObject);
    expect(out.code).toBe('invalid_arguments');
    expect(runtime.getSnapshot().draft.filter).toEqual(before);
  });

  it('drops undeclared active deletion only on the root AND chain (#10249)', () => {
    const noDeletionFields: FieldDefinition[] = [
      { name: 'status', label: 'Status', kind: 'string' },
    ];
    // Root AND drops default active deletion (tree and DSL).
    expect(
      normalizeFilterInput(
        {
          op: 'and',
          children: [
            { field: 'deleted', operator: 'deletion', value: 'active' },
          ],
        },
        noDeletionFields,
      ),
    ).toEqual({ op: 'and', children: [] });
    expect(
      normalizeFilterInput(
        {
          op: 'and',
          operands: [
            { op: 'eq', field: 'status', value: 'FAILED' },
            { op: 'deletion', state: 'active' },
          ],
        },
        noDeletionFields,
      ),
    ).toEqual({
      op: 'and',
      children: [{ field: 'status', operator: 'eq', value: 'FAILED' }],
    });

    // Under NOR or OR, active deletion is NOT the implied root default and must be kept.
    expect(
      normalizeFilterInput(
        {
          op: 'nor',
          children: [
            { field: 'deleted', operator: 'deletion', value: 'active' },
          ],
        },
        noDeletionFields,
      ),
    ).toEqual({
      op: 'nor',
      children: [{ field: 'deleted', operator: 'deletion', value: 'active' }],
    });
    expect(
      normalizeFilterInput(
        {
          op: 'or',
          operands: [
            { op: 'eq', field: 'status', value: 'FAILED' },
            { op: 'deletion', state: 'active' },
          ],
        },
        noDeletionFields,
      ),
    ).toEqual({
      op: 'or',
      children: [
        { field: 'status', operator: 'eq', value: 'FAILED' },
        { field: 'deleted', operator: 'deletion', value: 'active' },
      ],
    });
  });
});
