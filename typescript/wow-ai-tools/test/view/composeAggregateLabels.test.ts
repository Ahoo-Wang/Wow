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

import { afterEach, describe, expect, it, vi } from 'vitest';
import { Fetcher } from '@ahoo-wang/fetcher';
import type { Manifest } from '@ahoo-wang/wow-client';
import {
  AggregationDateUnit,
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupScope,
  AggregationGroupType,
  AggregationMetricType,
  DeletionState,
  FilterOperator,
  PagingMode,
  QueryModels,
  QuerySemanticTypes,
  QueryValueKind,
  QueryValueTypes,
  TimeUnit,
  type QueryModelDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import type {
  ToolCallContext,
  ToolJsonObject,
} from '../../src/core/contract.js';
import { createWowClientTools } from '../../src/client.js';
import {
  MemoryViewStore,
  ViewEngine,
  text,
  type DataViewDefinition,
  type OptionSource,
} from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import {
  composeWowTools,
  createViewToolRegistry,
  type WowToolObservation,
} from '../../src/view/index.js';
import { analysisConfig, ordersDefinition, recordConfig } from '../fixtures.js';
import {
  describedField,
  ordersDescriptor,
  read,
} from '../fixtures/descriptor.js';

function callCtx(signal?: AbortSignal): ToolCallContext {
  return { signal: signal ?? new AbortController().signal };
}

function makeOrderAggregateDescriptor(): QueryModelDescriptor {
  return {
    model: QueryModels.SNAPSHOT,
    version: 'sha256:shop-orders-v1',
    timeZone: 'UTC',
    record: {
      identity: 'id',
      paging: [PagingMode.LIST, PagingMode.PAGED],
      defaultScope: DeletionState.ACTIVE,
      rootOperators: [FilterOperator.DELETION, FilterOperator.MATCH_ALL],
      search: { modes: [], fields: [] },
    },
    limits: {
      maxListSize: 50,
      defaultListSize: 20,
      maxPageSize: 50,
      maxPageWindow: 1000,
      maxFilterNodes: 20,
      maxFilterValues: 50,
      maxSortFields: 4,
      aggregation: {
        maxGroups: 5,
        maxMetrics: 8,
        maxElements: 2,
        maxLimit: 100,
        maxExpressionDepth: 4,
        maxExpressionNodes: 16,
      },
    },
    analysis: {
      metrics: [
        AggregationMetricType.COUNT,
        AggregationMetricType.NUMERIC,
        AggregationMetricType.DISTINCT_COUNT,
      ],
      approximate: [],
      expressions: true,
      having: {
        metrics: [AggregationMetricType.COUNT, AggregationMetricType.NUMERIC],
      },
      sort: { groups: true, metrics: true },
      dense: true,
      dateUnits: [AggregationDateUnit.DAY, AggregationDateUnit.MONTH],
      dateParts: [],
      dateDiffUnits: [],
      windows: [],
      rootGroups: true,
    },
    fields: [
      {
        path: 'sales_owner_id',
        types: [QueryValueTypes.STRING],
        kind: QueryValueKind.SCALAR,
        nullable: false,
        project: true,
        filter: { operators: [FilterOperator.EQ, FilterOperator.IN] },
        sort: { paged: true, cursor: false },
        aggregate: {
          groups: [AggregationGroupType.TERMS],
          missingKey: false,
          functions: [],
          distinctCount: true,
          percentile: false,
          any: true,
          firstLast: false,
          expressionInput: false,
          inMetricFilter: true,
        },
        aliases: [],
      },
      {
        path: 'status',
        types: [QueryValueTypes.STRING],
        kind: QueryValueKind.SCALAR,
        nullable: false,
        enum: [{ value: 'NEW' }, { value: 'PAID' }],
        project: true,
        filter: { operators: [FilterOperator.EQ, FilterOperator.IN] },
        sort: { paged: true, cursor: false },
        aggregate: {
          groups: [AggregationGroupType.TERMS],
          missingKey: false,
          functions: [],
          distinctCount: true,
          percentile: false,
          any: true,
          firstLast: false,
          expressionInput: false,
          inMetricFilter: true,
        },
        aliases: [],
      },
      {
        path: 'vip_owner_id',
        types: [QueryValueTypes.STRING],
        kind: QueryValueKind.SCALAR,
        nullable: false,
        project: true,
        filter: { operators: [FilterOperator.EQ] },
        sort: { paged: false, cursor: false },
        aggregate: {
          groups: [AggregationGroupType.TERMS],
          missingKey: false,
          functions: [],
          distinctCount: false,
          percentile: false,
          any: false,
          firstLast: false,
          expressionInput: false,
          inMetricFilter: false,
        },
        aliases: [],
      },
      {
        path: 'amount',
        types: [QueryValueTypes.DECIMAL],
        kind: QueryValueKind.SCALAR,
        nullable: false,
        project: true,
        filter: { operators: [FilterOperator.GTE] },
        sort: { paged: true, cursor: false },
        aggregate: {
          groups: [],
          missingKey: false,
          functions: [AggregationFunction.SUM],
          distinctCount: false,
          percentile: false,
          any: false,
          firstLast: false,
          expressionInput: true,
          inMetricFilter: true,
        },
        aliases: [],
      },
      {
        path: 'createdAt',
        types: [QueryValueTypes.INTEGER],
        kind: QueryValueKind.SCALAR,
        nullable: false,
        semantic: {
          type: QuerySemanticTypes.TEMPORAL_EPOCH,
          timeUnit: TimeUnit.MILLISECONDS,
        },
        project: true,
        filter: { operators: [FilterOperator.GTE] },
        sort: { paged: true, cursor: true },
        aggregate: {
          groups: [AggregationGroupType.DATE_HISTOGRAM],
          missingKey: false,
          functions: [],
          distinctCount: false,
          percentile: false,
          any: false,
          firstLast: false,
          expressionInput: false,
          inMetricFilter: true,
        },
        aliases: [],
      },
      {
        path: 'items.category',
        scope: 'items',
        types: [QueryValueTypes.STRING],
        kind: QueryValueKind.SCALAR,
        nullable: false,
        project: true,
        filter: { operators: [FilterOperator.EQ] },
        sort: { paged: false, cursor: false },
        aggregate: {
          groups: [AggregationGroupType.TERMS],
          missingKey: false,
          functions: [],
          distinctCount: false,
          percentile: false,
          any: false,
          firstLast: false,
          expressionInput: false,
          inMetricFilter: true,
        },
        aliases: [],
      },
    ],
    elements: [{ path: 'items', filter: true, aggregate: true }],
    dynamic: [],
    constraints: [],
  };
}

const AGGREGATE_MANIFEST: Manifest = {
  format: 1,
  service: { name: 'shop-service', version: '10.0.0' },
  contexts: [
    {
      name: 'shop',
      aggregates: [
        {
          name: 'order',
          description: 'Customer order aggregate',
          state: { schema: '#/$defs/OrderState' },
          snapshot: { enabled: true },
          commands: [],
          events: [],
          queries: [
            {
              model: QueryModels.SNAPSHOT,
              routes: [{ method: 'POST', path: '/shop/order/snapshot/query' }],
            },
          ],
        },
      ],
      errors: [],
      published: [],
      subscriptions: [],
    },
  ],
  errors: [],
  $defs: {},
};

function makeOrdersLabelDef(
  overrides: Partial<DataViewDefinition> = {},
): DataViewDefinition {
  return ordersDefinition({
    id: 'shop.order',
    source: 'shop.order',
    fields: [
      { name: 'id', label: 'ID', kind: 'string', sortable: true },
      {
        name: 'sales_owner_id',
        label: 'Sales Owner',
        kind: 'reference',
        remote: 'users',
      },
      {
        name: 'status',
        label: 'Status',
        kind: 'enum',
        options: [
          { value: 'NEW', label: text('status.new') },
          { value: 'PAID', label: 'Paid' },
        ],
      },
      {
        name: 'vip_owner_id',
        label: 'VIP Owner',
        kind: 'reference',
        remote: 'users',
        sensitivity: { level: 'pii', comparable: false },
      },
      { name: 'amount', label: 'Amount', kind: 'number', sortable: true },
      { name: 'createdAt', label: 'Created At', kind: 'datetime' },
      {
        name: 'items',
        label: 'Items',
        kind: 'array',
        elements: [
          {
            name: 'category',
            label: 'Category',
            kind: 'enum',
            options: [{ value: 'HW', label: 'Hardware' }],
          },
        ],
      },
    ],
    analysis: {
      count: true,
      fields: [
        {
          field: 'sales_owner_id',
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
        {
          field: 'createdAt',
          groups: [AggregationGroupType.DATE_HISTOGRAM],
          dateUnits: [AggregationDateUnit.DAY],
          functions: [],
        },
      ],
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
      ],
    },
    views: [
      {
        id: 'all',
        title: 'All orders',
        config: recordConfig({
          table: {
            columns: [
              { field: 'id' },
              { field: 'status' },
              { field: 'amount' },
            ],
          },
          sort: [],
        }),
      },
      {
        id: 'by-owner',
        title: 'By Owner',
        config: analysisConfig({
          groups: [
            {
              type: AggregationGroupType.TERMS,
              field: 'sales_owner_id',
              alias: 'owner',
            },
          ],
          metrics: [{ type: AggregationMetricType.COUNT, alias: 'cnt' }],
        }),
      },
    ],
    ...overrides,
  });
}

function mockAggregateFetch(rowsProvider: () => readonly ToolJsonObject[]) {
  const descriptor = makeOrderAggregateDescriptor();
  return vi
    .spyOn(globalThis, 'fetch')
    .mockImplementation(async (input, init) => {
      const url = typeof input === 'string' ? input : (input as Request).url;
      const method = (
        init?.method ??
        (typeof input === 'string'
          ? 'GET'
          : ((input as Request).method ?? 'GET'))
      ).toUpperCase();
      if (method === 'GET' && url.endsWith('/query')) {
        return new Response(JSON.stringify(descriptor), {
          status: 200,
          headers: { 'content-type': 'application/json' },
        });
      }
      if (method === 'POST' && url.endsWith('/query')) {
        return new Response(JSON.stringify({ rows: rowsProvider() }), {
          status: 200,
          headers: {
            'content-type': 'application/json',
            'Wow-Freshness': 'current',
          },
        });
      }
      return new Response(null, { status: 404 });
    });
}

describe('composeWowTools wow_aggregate resolveLabels (5a)', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('does not add resolveLabels when wowClient is composed alone and never mutates underlying wow-client schema', () => {
    const clientOnly = composeWowTools({
      wowClient: {
        services: {
          shop: {
            fetcher: new Fetcher({ baseURL: 'http://localhost' }),
            manifest: AGGREGATE_MANIFEST,
            allowManifestFetch: false,
          },
        },
        defaultService: 'shop',
      },
    });
    const soloAgg = clientOnly.find(t => t.name === 'wow_aggregate')!;
    expect(
      'resolveLabels' in (soloAgg.parameters.properties as ToolJsonObject),
    ).toBe(false);

    const registry = createViewToolRegistry();
    const composed = composeWowTools({
      viewEngine: { registry, profile: 'readonly' },
      wowClient: {
        services: {
          shop: {
            fetcher: new Fetcher({ baseURL: 'http://localhost' }),
            manifest: AGGREGATE_MANIFEST,
            allowManifestFetch: false,
          },
        },
        defaultService: 'shop',
      },
    });
    const composedAgg = composed.find(t => t.name === 'wow_aggregate')!;
    expect(
      'resolveLabels' in (composedAgg.parameters.properties as ToolJsonObject),
    ).toBe(true);

    const standalone = createWowClientTools({
      services: {
        shop: {
          fetcher: new Fetcher({ baseURL: 'http://localhost' }),
          manifest: AGGREGATE_MANIFEST,
          allowManifestFetch: false,
        },
      },
      defaultService: 'shop',
    }).find(t => t.name === 'wow_aggregate')!;
    expect(
      'resolveLabels' in (standalone.parameters.properties as ToolJsonObject),
    ).toBe(false);
  });

  it('resolves static, localized, remote, and element group labels when resolveLabels: true, leaves default/false untouched, and reports observations', async () => {
    let rowsToReturn: readonly ToolJsonObject[] = [
      { owner: 'AZV', st: 'NEW', vip: '1ZD', day: '2026-09-17', total: 500 },
      { owner: '1ZD', st: 'PAID', vip: 'AZV', day: '2026-09-18', total: 300 },
    ];
    mockAggregateFetch(() => rowsToReturn);

    const resolveSpy = vi.fn(async (ids: (string | number)[]) => {
      const names: Record<string, string> = { AZV: '张三', '1ZD': '李四' };
      return ids
        .filter(id => names[String(id)] !== undefined)
        .map(id => ({ value: id, label: names[String(id)] }));
    });
    const usersSource: OptionSource = {
      search: vi.fn(async () => ({ items: [], nextCursor: null })),
      resolve: resolveSpy,
    };
    const def = makeOrdersLabelDef();
    const engine = new ViewEngine({
      resources: [{ definition: def, source: memorySource([]) }],
      store: new MemoryViewStore(),
      optionSource: key => {
        if (key === 'users') return usersSource;
        throw new Error(`unknown remote ${key}`);
      },
      text: key => (key === 'status.new' ? '新建' : undefined),
    });
    const openRuntime = await engine.open('system:shop.order:by-owner');
    const registry = createViewToolRegistry();
    registry.setHostContext({ engine });

    const observed: WowToolObservation[] = [];
    const tools = composeWowTools({
      viewEngine: { registry, profile: 'analyst' },
      wowClient: {
        services: {
          shop: {
            fetcher: new Fetcher({ baseURL: 'http://localhost' }),
            manifest: AGGREGATE_MANIFEST,
            allowManifestFetch: false,
          },
        },
        defaultService: 'shop',
      },
      observer: ev => observed.push(ev),
    });
    const aggTool = tools.find(t => t.name === 'wow_aggregate')!;
    const target = { kind: 'snapshot', context: 'shop', name: 'order' };
    const baseQuery: ToolJsonObject = {
      target,
      groupBy: [
        {
          type: AggregationGroupType.TERMS,
          field: 'sales_owner_id',
          alias: 'owner',
        },
        { type: AggregationGroupType.TERMS, field: 'status', alias: 'st' },
        {
          type: AggregationGroupType.TERMS,
          field: 'vip_owner_id',
          alias: 'vip',
        },
        {
          type: AggregationGroupType.DATE_HISTOGRAM,
          field: 'createdAt',
          unit: AggregationDateUnit.DAY,
          alias: 'day',
        },
      ],
      metrics: [
        {
          type: AggregationMetricType.NUMERIC,
          function: AggregationFunction.SUM,
          expression: {
            type: AggregationExpressionType.FIELD,
            field: 'amount',
          },
          alias: 'total',
        },
      ],
    };

    const defaultOut = (await aggTool.execute(
      baseQuery,
      callCtx(),
    )) as ToolJsonObject;
    expect(defaultOut.ok).toBe(true);
    expect(defaultOut.resolvedLabels).toBeUndefined();
    expect(resolveSpy).not.toHaveBeenCalled();

    const falseOut = (await aggTool.execute(
      { ...baseQuery, resolveLabels: false },
      callCtx(),
    )) as ToolJsonObject;
    expect(falseOut.ok).toBe(true);
    expect(falseOut.resolvedLabels).toBeUndefined();
    expect(resolveSpy).not.toHaveBeenCalled();

    const resolvedOut = (await aggTool.execute(
      { ...baseQuery, resolveLabels: true },
      callCtx(),
    )) as ToolJsonObject;
    expect(resolvedOut.ok).toBe(true);
    // None for `vip`, whose field the definition withholds, though it is the
    // same people's.
    expect(resolvedOut.resolvedLabels).toEqual({
      owner: { AZV: '张三', '1ZD': '李四' },
      st: { NEW: '新建', PAID: 'Paid' },
    });
    expect(resolvedOut.warnings).toBeUndefined();
    expect(resolveSpy).toHaveBeenCalledTimes(1);

    rowsToReturn = [{ cat: 'HW', owner: 'AZV', cnt: 2 }];
    const elemOut = (await aggTool.execute(
      {
        target,
        elements: [{ path: 'items' }],
        groupBy: [
          {
            type: AggregationGroupType.TERMS,
            field: 'sales_owner_id',
            scope: AggregationGroupScope.ROOT,
            alias: 'owner',
          },
          { type: AggregationGroupType.TERMS, field: 'category', alias: 'cat' },
        ],
        metrics: [{ type: AggregationMetricType.COUNT, alias: 'cnt' }],
        resolveLabels: true,
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(elemOut).toMatchObject({
      ok: true,
      resolvedLabels: {
        cat: { HW: 'Hardware' },
        owner: { AZV: '张三' },
      },
    });

    rowsToReturn = [{ cnt: 10 }];
    const ungroupedOut = (await aggTool.execute(
      {
        target,
        metrics: [{ type: AggregationMetricType.COUNT, alias: 'cnt' }],
        resolveLabels: true,
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(ungroupedOut.ok).toBe(true);
    expect(ungroupedOut.resolvedLabels).toBeUndefined();

    rowsToReturn = [];
    const emptyOut = (await aggTool.execute(
      { ...baseQuery, resolveLabels: true },
      callCtx(),
    )) as ToolJsonObject;
    expect(emptyOut.ok).toBe(true);
    expect(emptyOut.resolvedLabels).toBeUndefined();

    const invalidOut = (await aggTool.execute(
      { target, metrics: [], resolveLabels: true },
      callCtx(),
    )) as ToolJsonObject;
    expect(invalidOut.ok).toBe(false);

    expect(observed).toHaveLength(7);
    expect(observed[6]).toMatchObject({
      toolName: 'wow_aggregate',
      risk: 'safe',
      approval: null,
      ok: false,
      errorCode: 'invalid_arguments',
    });

    engine.close(openRuntime);
    engine.dispose();
  });

  it('names a group by the definition in force: under what its source renames it to, and not where the source marks it', async () => {
    mockAggregateFetch(() => [{ owner: 'AZV', st: 'PAID', cat: 'HW', cnt: 2 }]);
    const engine = new ViewEngine({
      resources: [
        {
          definition: makeOrdersLabelDef(),
          source: {
            ...memorySource([]),
            describe: () =>
              Promise.resolve(
                read(
                  ordersDescriptor({
                    fields: [
                      { ...describedField('phase'), aliases: ['status'] },
                      describedField('sales_owner_id', {
                        sensitivity: { level: 'pii', comparable: true },
                      }),
                      { ...describedField('lines'), aliases: ['items'] },
                      describedField('lines.category', { scope: 'lines' }),
                    ],
                  }),
                ),
              ),
          },
        },
      ],
      store: new MemoryViewStore(),
      optionSource: () => ({
        search: async () => ({ items: [], nextCursor: null }),
        resolve: async ids => ids.map(value => ({ value, label: 'Ada' })),
      }),
    });
    const registry = createViewToolRegistry();
    registry.setHostContext({ engine });
    const aggregate = composeWowTools({
      viewEngine: { registry, profile: 'analyst' },
      wowClient: {
        services: {
          shop: {
            fetcher: new Fetcher({ baseURL: 'http://localhost' }),
            manifest: AGGREGATE_MANIFEST,
            allowManifestFetch: false,
          },
        },
        defaultService: 'shop',
      },
    }).find(tool => tool.name === 'wow_aggregate')!;
    const root = AggregationGroupScope.ROOT;
    const type = AggregationGroupType.TERMS;
    expect(
      await aggregate.execute(
        {
          target: { kind: 'snapshot', context: 'shop', name: 'order' },
          elements: [{ path: 'items' }],
          groupBy: [
            { type, field: 'sales_owner_id', scope: root, alias: 'owner' },
            { type, field: 'status', scope: root, alias: 'st' },
            { type, field: 'category', alias: 'cat' },
          ],
          metrics: [{ type: AggregationMetricType.COUNT, alias: 'cnt' }],
          resolveLabels: true,
        },
        callCtx(),
      ),
    ).toHaveProperty('resolvedLabels', {
      st: { PAID: 'Paid' },
      cat: { HW: 'Hardware' },
    });
    engine.dispose();
  });

  it('matches definitions via visualSuggestion.definitionId, resolveDefinitionId (with suggestChart: false), and definition.source, and warns gracefully when missing or failing', async () => {
    let rowsToReturn: readonly ToolJsonObject[] = [
      { owner: 'AZV', st: 'PAID', cnt: 3 },
    ];
    mockAggregateFetch(() => rowsToReturn);

    const target = { kind: 'snapshot', context: 'shop', name: 'order' };
    const query = {
      target,
      groupBy: [
        {
          type: AggregationGroupType.TERMS,
          field: 'sales_owner_id',
          alias: 'owner',
        },
        { type: AggregationGroupType.TERMS, field: 'status', alias: 'st' },
      ],
      metrics: [{ type: AggregationMetricType.COUNT, alias: 'cnt' }],
      resolveLabels: true,
    };

    const emptyRegistry = createViewToolRegistry();
    const noEngineAgg = composeWowTools({
      viewEngine: { registry: emptyRegistry, profile: 'readonly' },
      wowClient: {
        services: {
          shop: {
            fetcher: new Fetcher({ baseURL: 'http://localhost' }),
            manifest: AGGREGATE_MANIFEST,
            allowManifestFetch: false,
          },
        },
        defaultService: 'shop',
      },
    }).find(t => t.name === 'wow_aggregate')!;
    const noEngineOut = (await noEngineAgg.execute(
      query,
      callCtx(),
    )) as ToolJsonObject;
    expect(noEngineOut.ok).toBe(true);
    expect(noEngineOut.warnings).toEqual([
      expect.stringContaining('no ViewEngine is registered'),
    ]);

    const customDef = makeOrdersLabelDef({
      id: 'custom_orders_view',
      source: 'unrelated_source',
    });
    const failingUsersSource: OptionSource = {
      search: vi.fn(async () => ({ items: [], nextCursor: null })),
      resolve: vi.fn(async () => {
        throw new Error('directory offline');
      }),
    };
    const engineCustom = new ViewEngine({
      resources: [{ definition: customDef, source: memorySource([]) }],
      store: new MemoryViewStore(),
      optionSource: () => failingUsersSource,
    });
    const customRegistry = createViewToolRegistry();
    customRegistry.setHostContext({ engine: engineCustom });

    const customAgg = composeWowTools({
      viewEngine: { registry: customRegistry, profile: 'readonly' },
      wowClient: {
        services: {
          shop: {
            fetcher: new Fetcher({ baseURL: 'http://localhost' }),
            manifest: AGGREGATE_MANIFEST,
            allowManifestFetch: false,
          },
        },
        defaultService: 'shop',
        resolveDefinitionId: () => 'custom_orders_view',
      },
    }).find(t => t.name === 'wow_aggregate')!;

    const viaSuggested = (await customAgg.execute(
      query,
      callCtx(),
    )) as ToolJsonObject;
    expect(viaSuggested.ok).toBe(true);
    expect(viaSuggested.resolvedLabels).toEqual({ st: { PAID: 'Paid' } });
    expect(viaSuggested.warnings).toEqual([
      expect.stringContaining('directory offline'),
    ]);

    const viaResolver = (await customAgg.execute(
      { ...query, suggestChart: false },
      callCtx(),
    )) as ToolJsonObject;
    expect(viaResolver.ok).toBe(true);
    expect(viaResolver.visualSuggestion).toBeUndefined();
    expect(viaResolver.resolvedLabels).toEqual({ st: { PAID: 'Paid' } });

    const sourceOnlyDef = makeOrdersLabelDef({
      id: 'alias_view_id',
      source: 'shop.order',
    });
    const engineBySource = new ViewEngine({
      resources: [{ definition: sourceOnlyDef, source: memorySource([]) }],
      store: new MemoryViewStore(),
      optionSource: () => ({
        search: vi.fn(async () => ({ items: [], nextCursor: null })),
        resolve: vi.fn(async () => [{ value: 'AZV', label: 'Source User' }]),
      }),
    });
    const sourceRegistry = createViewToolRegistry();
    sourceRegistry.setHostContext({ engine: engineBySource });
    const sourceAgg = composeWowTools({
      viewEngine: { registry: sourceRegistry, profile: 'readonly' },
      wowClient: {
        services: {
          shop: {
            fetcher: new Fetcher({ baseURL: 'http://localhost' }),
            manifest: AGGREGATE_MANIFEST,
            allowManifestFetch: false,
          },
        },
        defaultService: 'shop',
      },
    }).find(t => t.name === 'wow_aggregate')!;
    const viaSource = (await sourceAgg.execute(
      { ...query, suggestChart: false },
      callCtx(),
    )) as ToolJsonObject;
    expect(viaSource.ok).toBe(true);
    expect(viaSource.resolvedLabels).toEqual({
      owner: { AZV: 'Source User' },
      st: { PAID: 'Paid' },
    });

    const engineNoMatch = new ViewEngine({
      resources: [
        {
          definition: {
            id: 'shop.order',
            title: 'Orders Board',
            kind: 'dashboard',
          },
        },
      ],
      store: new MemoryViewStore(),
    });
    const noMatchRegistry = createViewToolRegistry();
    noMatchRegistry.setHostContext({ engine: engineNoMatch });
    const noMatchAgg = composeWowTools({
      viewEngine: { registry: noMatchRegistry, profile: 'readonly' },
      wowClient: {
        services: {
          shop: {
            fetcher: new Fetcher({ baseURL: 'http://localhost' }),
            manifest: AGGREGATE_MANIFEST,
            allowManifestFetch: false,
          },
        },
        defaultService: 'shop',
      },
    }).find(t => t.name === 'wow_aggregate')!;
    rowsToReturn = [{ owner: 'AZV', st: 'PAID', cnt: 3 }];
    const noMatchOut = (await noMatchAgg.execute(
      { ...query, sort: [{ field: 'cnt', direction: 'desc' }], limit: 1 },
      callCtx(),
    )) as ToolJsonObject;
    expect(noMatchOut.ok).toBe(true);
    expect(noMatchOut.warnings).toEqual([
      expect.stringContaining('Result reached limit'),
      expect.stringContaining('no matching DataViewDefinition'),
    ]);

    engineCustom.dispose();
    engineBySource.dispose();
    engineNoMatch.dispose();
  });

  it.each<{ by: 'id' | 'source'; name: string; found: boolean }>([
    { by: 'source', name: 'shop.order', found: true },
    { by: 'source', name: 'snapshot:shop.order', found: true },
    { by: 'id', name: 'shop.order', found: true },
    { by: 'id', name: 'snapshot:shop.order', found: true },
    // Another context may have an aggregate of the same name.
    { by: 'source', name: 'order', found: false },
    { by: 'source', name: 'snapshot:order', found: false },
    { by: 'source', name: 'crm.order', found: false },
    { by: 'id', name: 'order', found: false },
    { by: 'id', name: 'snapshot:order', found: false },
  ])(
    'finds the definition of shop.order by the $by $name: $found',
    async ({ by, name, found }) => {
      mockAggregateFetch(() => [{ st: 'PAID', cnt: 3 }]);
      const engine = new ViewEngine({
        resources: [
          {
            definition: makeOrdersLabelDef({
              id: 'a_view',
              source: 'a_source',
              [by]: name,
            }),
            source: memorySource([]),
          },
        ],
        store: new MemoryViewStore(),
      });
      const registry = createViewToolRegistry();
      registry.setHostContext({ engine });
      const aggregate = composeWowTools({
        viewEngine: { registry, profile: 'readonly' },
        wowClient: {
          services: {
            shop: {
              fetcher: new Fetcher({ baseURL: 'http://localhost' }),
              manifest: AGGREGATE_MANIFEST,
              allowManifestFetch: false,
            },
          },
          defaultService: 'shop',
        },
      }).find(tool => tool.name === 'wow_aggregate')!;
      const out = (await aggregate.execute(
        {
          target: { kind: 'snapshot', context: 'shop', name: 'order' },
          groupBy: [
            { type: AggregationGroupType.TERMS, field: 'status', alias: 'st' },
          ],
          metrics: [{ type: AggregationMetricType.COUNT, alias: 'cnt' }],
          resolveLabels: true,
        },
        callCtx(),
      )) as ToolJsonObject;
      // The rows come back either way: only their names are missing.
      expect(out).toMatchObject({ ok: true, rows: [{ st: 'PAID', cnt: 3 }] });
      expect(out.resolvedLabels).toEqual(
        found ? { st: { PAID: 'Paid' } } : undefined,
      );
      expect(JSON.stringify(out.warnings ?? [])).toEqual(
        found
          ? expect.not.stringContaining('no matching DataViewDefinition')
          : expect.stringContaining('no matching DataViewDefinition'),
      );
      engine.dispose();
    },
  );

  it('bounds resolvedLabels within maxOutputBytes and preserves truncation flags', async () => {
    const manyRows: ToolJsonObject[] = Array.from({ length: 30 }, (_, i) => ({
      owner: `USER_${i}`,
      cnt: i + 1,
    }));
    mockAggregateFetch(() => manyRows);

    const def = makeOrdersLabelDef();
    const engine = new ViewEngine({
      resources: [{ definition: def, source: memorySource([]) }],
      store: new MemoryViewStore(),
      optionSource: () => ({
        search: vi.fn(async () => ({ items: [], nextCursor: null })),
        resolve: vi.fn(async (ids: (string | number)[]) =>
          ids.map(id => ({
            value: id,
            label: `VeryLongDisplayName_${String(id)}_${'ABCDEFGH'.repeat(12)}`,
          })),
        ),
      }),
    });
    const registry = createViewToolRegistry();
    registry.setHostContext({ engine });

    // Budget trims/drops resolvedLabels while preserving all 30 rows
    const tightAgg = composeWowTools({
      viewEngine: { registry, profile: 'readonly', maxOutputBytes: 1200 },
      wowClient: {
        services: {
          shop: {
            fetcher: new Fetcher({ baseURL: 'http://localhost' }),
            manifest: AGGREGATE_MANIFEST,
            allowManifestFetch: false,
          },
        },
        defaultService: 'shop',
        maxOutputBytes: 1200,
      },
    }).find(t => t.name === 'wow_aggregate')!;

    const bounded = (await tightAgg.execute(
      {
        target: { kind: 'snapshot', context: 'shop', name: 'order' },
        groupBy: [
          {
            type: AggregationGroupType.TERMS,
            field: 'sales_owner_id',
            alias: 'owner',
          },
        ],
        metrics: [{ type: AggregationMetricType.COUNT, alias: 'cnt' }],
        suggestChart: false,
        resolveLabels: true,
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(bounded.ok).toBe(true);
    expect(bounded.outputTruncated).toBe(true);
    expect(bounded.resolvedLabels).toBeUndefined();
    expect((bounded.rows as readonly unknown[]).length).toBe(30);

    // Budget smaller than rows forces row shrinking too -> truncated: true
    const veryTightAgg = composeWowTools({
      viewEngine: { registry, profile: 'readonly', maxOutputBytes: 512 },
      wowClient: {
        services: {
          shop: {
            fetcher: new Fetcher({ baseURL: 'http://localhost' }),
            manifest: AGGREGATE_MANIFEST,
            allowManifestFetch: false,
          },
        },
        defaultService: 'shop',
      },
    }).find(t => t.name === 'wow_aggregate')!;
    const shrunkRows = (await veryTightAgg.execute(
      {
        target: { kind: 'snapshot', context: 'shop', name: 'order' },
        groupBy: [
          {
            type: AggregationGroupType.TERMS,
            field: 'sales_owner_id',
            alias: 'owner',
          },
        ],
        metrics: [{ type: AggregationMetricType.COUNT, alias: 'cnt' }],
        suggestChart: false,
        resolveLabels: true,
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(shrunkRows.ok).toBe(true);
    expect(shrunkRows.outputTruncated).toBe(true);
    expect(shrunkRows.truncated).toBe(true);
    expect((shrunkRows.rows as readonly unknown[]).length).toBeLessThan(30);

    // Preserves outputTruncated: true when underlying wow_aggregate already truncated rows
    const staticRows = Array.from({ length: 40 }, (_, i) => ({
      st: i % 2 === 0 ? 'PAID' : 'NEW',
      cnt: i + 1,
    }));
    vi.restoreAllMocks();
    mockAggregateFetch(() => staticRows);
    const preTruncatedAgg = composeWowTools({
      viewEngine: { registry, profile: 'readonly', maxOutputBytes: 4096 },
      wowClient: {
        services: {
          shop: {
            fetcher: new Fetcher({ baseURL: 'http://localhost' }),
            manifest: AGGREGATE_MANIFEST,
            allowManifestFetch: false,
          },
        },
        defaultService: 'shop',
        maxOutputBytes: 700,
      },
    }).find(t => t.name === 'wow_aggregate')!;
    const preTruncOut = (await preTruncatedAgg.execute(
      {
        target: { kind: 'snapshot', context: 'shop', name: 'order' },
        groupBy: [
          { type: AggregationGroupType.TERMS, field: 'status', alias: 'st' },
        ],
        metrics: [{ type: AggregationMetricType.COUNT, alias: 'cnt' }],
        suggestChart: false,
        resolveLabels: true,
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(preTruncOut.ok).toBe(true);
    expect(preTruncOut.outputTruncated).toBe(true);

    engine.dispose();
  });

  it('resolves group labels across 2-level nested elements[] cumulative scope (TB-3)', async () => {
    const nestedDef: DataViewDefinition = {
      ...ordersDefinition({ id: 'shop.order', source: 'shop.order' }),
      fields: [
        { name: 'id', label: 'ID', kind: 'string', sortable: true },
        {
          name: 'orders',
          label: 'Orders',
          kind: 'elementMatch',
          elements: [
            {
              name: 'items',
              label: 'Items',
              kind: 'elementMatch',
              elements: [
                {
                  name: 'tier',
                  label: 'Tier',
                  kind: 'enum',
                  options: [
                    { value: 'GOLD', label: 'Gold Tier' },
                    { value: 'SILVER', label: 'Silver Tier' },
                  ],
                },
              ],
            },
          ],
        },
      ],
    };
    const engine = new ViewEngine({
      resources: [{ definition: nestedDef, source: memorySource([]) }],
      store: new MemoryViewStore(),
    });
    const registry = createViewToolRegistry();
    registry.setHostContext({ engine });

    vi.restoreAllMocks();
    mockAggregateFetch(() => [{ t: 'GOLD', cnt: 3 }]);

    const composed = composeWowTools({
      viewEngine: { registry, profile: 'readonly' },
      wowClient: {
        services: {
          shop: {
            fetcher: new Fetcher({ baseURL: 'http://localhost' }),
            manifest: AGGREGATE_MANIFEST,
            allowManifestFetch: false,
          },
        },
        defaultService: 'shop',
      },
    });
    const aggTool = composed.find(t => t.name === 'wow_aggregate')!;
    const out = (await aggTool.execute(
      {
        target: { kind: 'snapshot', context: 'shop', name: 'order' },
        elements: [{ path: 'orders' }, { path: 'items' }],
        groupBy: [
          { type: AggregationGroupType.TERMS, field: 'tier', alias: 't' },
        ],
        metrics: [{ type: AggregationMetricType.COUNT, alias: 'cnt' }],
        suggestChart: false,
        resolveLabels: true,
      },
      callCtx(),
    )) as ToolJsonObject;

    expect(out.ok).toBe(true);
    expect(out.resolvedLabels).toEqual({ t: { GOLD: 'Gold Tier' } });

    engine.dispose();
  });
});
