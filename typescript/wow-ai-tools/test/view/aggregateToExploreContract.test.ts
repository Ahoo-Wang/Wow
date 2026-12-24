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
import {
  AggregationDatePart,
  AggregationDateUnit,
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupScope,
  AggregationGroupType,
  AggregationMetricType,
  ComparisonOperator,
  DeletionState,
  FilterOperator,
  HavingExpressionType,
  PagingMode,
  QueryFieldRoles,
  QueryModels,
  QuerySemanticTypes,
  QueryValueKind,
  QueryValueTypes,
  SortDirection,
  TimeUnit,
} from '@ahoo-wang/wow-client/dsl';
import type {
  AggregationQuery,
  QueryModelDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import type {
  ToolCallContext,
  ToolJsonObject,
} from '../../src/core/contract.js';
import { createWowClientTools } from '../../src/client.js';
import { Fetcher } from '@ahoo-wang/fetcher';
import {
  defaultRuntimeEnvironment,
  MemoryViewStore,
  ViewEngine,
} from '@ahoo-wang/wow-view-engine';
import type { DataViewDefinition } from '@ahoo-wang/wow-view-engine';
import type { AnalysisViewRuntime } from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import { analysisConfig, ordersDefinition, recordConfig } from '../fixtures.js';

function callCtx(): ToolCallContext {
  return { signal: new AbortController().signal };
}

function makeContractOrdersDef(): DataViewDefinition {
  return ordersDefinition({
    fields: [
      { name: 'id', label: 'ID', kind: 'string', sortable: true },
      { name: 'warehouse', label: 'Warehouse', kind: 'string' },
      {
        name: 'status',
        label: 'Status',
        kind: 'enum',
        options: [
          { value: 'NEW', label: 'New' },
          { value: 'PAID', label: 'Paid' },
          { value: 'CANCELLED', label: 'Cancelled' },
        ],
      },
      { name: 'amount', label: 'Amount', kind: 'number', sortable: true },
      { name: 'createdAt', label: 'Created At', kind: 'datetime' },
      {
        name: 'orderDate',
        label: 'Order Date',
        kind: 'date',
        temporal: { type: 'date' },
      },
      { name: 'deleted', label: 'Deleted', kind: 'deletion' },
    ],
    analysis: {
      count: true,
      having: true,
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
          functions: [AggregationFunction.SUM, AggregationFunction.AVG],
        },
        {
          field: 'createdAt',
          groups: [AggregationGroupType.DATE_HISTOGRAM],
          dateUnits: [AggregationDateUnit.DAY, AggregationDateUnit.MONTH],
          functions: [],
        },
      ],
    },
    views: [
      { id: 'all', title: 'All orders', config: recordConfig() },
      { id: 'by-wh', title: 'By WH', config: analysisConfig() },
    ],
  });
}

const SAMPLE_ORDERS = [
  {
    id: 'o1',
    warehouse: 'CN',
    status: 'PAID',
    amount: 120,
    createdAt: Date.UTC(2026, 8, 17, 12, 0, 0),
    orderDate: '2026-09-17',
  },
  {
    id: 'o2',
    warehouse: 'US',
    status: 'NEW',
    amount: 80,
    createdAt: Date.UTC(2026, 8, 20, 12, 0, 0),
    orderDate: '2026-09-20',
  },
];

const SHOP_MANIFEST = {
  format: 1 as const,
  service: { name: 'shop', version: '1.0.0' },
  errors: [],
  contexts: [
    {
      name: 'shop',
      subscriptions: [],
      published: [],
      errors: [],
      aggregates: [
        {
          name: 'orders',
          state: { schema: '#/$defs/OrderState' },
          snapshot: { enabled: true },
          events: [],
          queries: [
            {
              model: QueryModels.SNAPSHOT,
              routes: [{ method: 'POST', path: '/shop/orders/snapshot/query' }],
            },
          ],
          commands: [],
        },
      ],
      commands: [],
      routes: [],
    },
  ],
  $defs: {},
};

describe('#9659 end-to-end contract: wow_aggregate -> view_explore(open_ad_hoc) with zero manual rewriting', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('passes visualSuggestion.suggestedAnalysisConfig straight into view_explore(open_ad_hoc) on the first call (no filter, date+enum+deletion AND filter, cross-field OR filter, and same-field enum OR filter)', async () => {
    const ordersDescriptor: QueryModelDescriptor = {
      model: QueryModels.SNAPSHOT,
      version: 'sha256:orders-v1',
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
          path: 'warehouse',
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
          enum: [{ value: 'NEW' }, { value: 'PAID' }, { value: 'CANCELLED' }],
          project: true,
          filter: {
            operators: [
              FilterOperator.EQ,
              FilterOperator.NE,
              FilterOperator.IN,
              FilterOperator.NOT_IN,
            ],
          },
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
          path: 'amount',
          types: [QueryValueTypes.DECIMAL],
          kind: QueryValueKind.SCALAR,
          nullable: false,
          project: true,
          filter: {
            operators: [
              FilterOperator.GT,
              FilterOperator.GTE,
              FilterOperator.LT,
              FilterOperator.LTE,
              FilterOperator.BETWEEN,
            ],
          },
          sort: { paged: true, cursor: false },
          aggregate: {
            groups: [],
            missingKey: false,
            functions: [AggregationFunction.SUM, AggregationFunction.AVG],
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
          filter: {
            operators: [
              FilterOperator.GTE,
              FilterOperator.LTE,
              FilterOperator.BETWEEN,
            ],
          },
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
          path: 'orderDate',
          types: [QueryValueTypes.STRING],
          kind: QueryValueKind.SCALAR,
          nullable: false,
          semantic: { type: QuerySemanticTypes.TEMPORAL_DATE },
          project: true,
          filter: {
            operators: [
              FilterOperator.GTE,
              FilterOperator.LTE,
              FilterOperator.BETWEEN,
            ],
          },
          sort: { paged: true, cursor: false },
          aliases: [],
        },
        {
          path: 'deleted',
          role: QueryFieldRoles.DELETED,
          types: [QueryValueTypes.BOOLEAN],
          kind: QueryValueKind.SCALAR,
          nullable: false,
          project: true,
          filter: { operators: [FilterOperator.EQ] },
          sort: { paged: false, cursor: false },
          aliases: [],
        },
      ],
      elements: [],
      dynamic: [],
      constraints: [],
    };

    const manifest = {
      format: 1 as const,
      service: { name: 'shop', version: '1.0.0' },
      errors: [],
      contexts: [
        {
          name: 'shop',
          subscriptions: [],
          published: [],
          errors: [],
          aggregates: [
            {
              name: 'orders',
              state: { schema: '#/$defs/OrderState' },
              snapshot: { enabled: true },
              events: [],
              queries: [
                {
                  model: QueryModels.SNAPSHOT,
                  routes: [
                    { method: 'POST', path: '/shop/orders/snapshot/query' },
                  ],
                },
              ],
              commands: [],
            },
          ],
          commands: [],
          routes: [],
        },
      ],
      $defs: {},
    };

    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      const url = typeof input === 'string' ? input : (input as Request).url;
      const method = (
        init?.method ??
        (typeof input === 'string'
          ? 'GET'
          : ((input as Request).method ?? 'GET'))
      ).toUpperCase();
      if (method === 'GET' && url.endsWith('/query')) {
        return new Response(JSON.stringify(ordersDescriptor), {
          status: 200,
          headers: { 'content-type': 'application/json' },
        });
      }
      if (method === 'POST' && url.endsWith('/query')) {
        return new Response(
          JSON.stringify({ rows: [{ warehouse: 'CN', totalAmount: 120 }] }),
          { status: 200, headers: { 'content-type': 'application/json' } },
        );
      }
      return new Response(null, { status: 404 });
    });

    const clientTools = createWowClientTools({
      services: {
        shop: {
          fetcher: new Fetcher({ baseURL: 'http://localhost' }),
          manifest,
        },
      },
      defaultService: 'shop',
      resolveDefinitionId: t => t.name,
    });
    const wowAggregate = clientTools.find(t => t.name === 'wow_aggregate')!;

    const ordersDef = makeContractOrdersDef();
    const engine = new ViewEngine({
      resources: [
        { definition: ordersDef, source: memorySource(SAMPLE_ORDERS) },
      ],
      store: new MemoryViewStore(),
    });
    const ordersRt = (await engine.open(
      'system:orders:by-wh',
    )) as AnalysisViewRuntime;
    const followSpy = vi.fn();

    const registry = createViewToolRegistry();
    registry.setHostContext({ engine });
    registry.registerSurface({
      kind: 'analysis',
      targetId: 'wb-orders',
      surfaceRole: 'workbench',
      engine,
      runtime: ordersRt,
      explore: {
        canBack: false,
        canReturnToDashboard: false,
        follow: followSpy,
      },
    });
    const viewExplore = createViewEngineTools({
      registry,
      profile: 'analyst',
    }).find(t => t.name === 'view_explore')!;

    const target = { kind: 'snapshot', context: 'shop', name: 'orders' };

    // Case 1: wow_aggregate WITHOUT filter -> open_ad_hoc in workbench on first call
    const agg1 = (await wowAggregate.execute(
      {
        target,
        groupBy: [
          {
            type: AggregationGroupType.TERMS,
            field: 'warehouse',
            alias: 'warehouse',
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
            alias: 'totalAmount',
          },
        ],
        sort: [{ field: 'totalAmount', direction: SortDirection.DESC }],
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(agg1.ok).toBe(true);
    const sug1 = agg1.visualSuggestion as ToolJsonObject;
    expect(sug1.definitionId).toBe('orders');

    const open1 = (await viewExplore.execute(
      {
        action: 'open_ad_hoc',
        targetDefinitionId: sug1.definitionId as string,
        adHoc: {
          kind: 'analysis',
          title: 'Revenue by Warehouse',
          showInWorkbench: true,
          config: sug1.suggestedAnalysisConfig as ToolJsonObject,
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(open1.ok).toBe(true);
    expect(open1.displayedInWorkbench).toBe(true);
    expect(followSpy).toHaveBeenCalledTimes(1);

    // Case 2: wow_aggregate WITH compound date + enum + deletion filters -> headless open_ad_hoc executes & filters real rows!
    const agg2 = (await wowAggregate.execute(
      {
        target,
        deletion: DeletionState.ACTIVE,
        filter: {
          op: FilterOperator.AND,
          operands: [
            { op: FilterOperator.EQ, field: 'status', value: 'PAID' },
            {
              op: FilterOperator.BETWEEN,
              field: 'orderDate',
              lowerBound: '2026-09-16',
              upperBound: '2026-09-18',
            },
            {
              op: FilterOperator.GTE,
              field: 'createdAt',
              value: Date.UTC(2026, 8, 17, 0, 0, 0),
            },
          ],
        },
        groupBy: [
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
            alias: 'revenue',
          },
        ],
        having: {
          type: HavingExpressionType.CONDITION,
          metric: 'revenue',
          operator: ComparisonOperator.GT,
          value: 50,
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(agg2.ok).toBe(true);
    const sug2 = agg2.visualSuggestion as ToolJsonObject;

    const open2 = (await viewExplore.execute(
      {
        action: 'open_ad_hoc',
        targetDefinitionId: sug2.definitionId as string,
        adHoc: {
          kind: 'analysis',
          title: 'Daily Paid Revenue',
          showInWorkbench: false,
          config: sug2.suggestedAnalysisConfig as ToolJsonObject,
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(open2.ok).toBe(true);
    expect(open2.displayedInWorkbench).toBe(false);
    expect(open2.queryStatus).toBe('success');
    expect(open2.rowCount).toBe(1);

    // Case 3: wow_aggregate WITH cross-field OR filter (advanced filterMode) & ungrouped metric card
    const agg3 = (await wowAggregate.execute(
      {
        target,
        filter: {
          op: FilterOperator.OR,
          operands: [
            { op: FilterOperator.EQ, field: 'status', value: 'PAID' },
            { op: FilterOperator.EQ, field: 'warehouse', value: 'US' },
          ],
        },
        metrics: [{ type: AggregationMetricType.COUNT, alias: 'totalOrders' }],
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(agg3.ok).toBe(true);
    const sug3 = agg3.visualSuggestion as ToolJsonObject;

    const open3 = (await viewExplore.execute(
      {
        action: 'open_ad_hoc',
        targetDefinitionId: sug3.definitionId as string,
        adHoc: {
          kind: 'analysis',
          title: 'Active Order Count',
          showInWorkbench: false,
          config: sug3.suggestedAnalysisConfig as ToolJsonObject,
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(open3.ok).toBe(true);
    expect(open3.rowCount).toBe(1);

    // Case 4: wow_aggregate WITH same-field enum OR filter (merged cleanly into IN) -> passes on first call!
    const agg4 = (await wowAggregate.execute(
      {
        target,
        filter: {
          op: FilterOperator.OR,
          operands: [
            { op: FilterOperator.EQ, field: 'status', value: 'PAID' },
            { op: FilterOperator.EQ, field: 'status', value: 'NEW' },
            { op: FilterOperator.EQ, field: 'status', value: 'PAID' },
          ],
        },
        metrics: [{ type: AggregationMetricType.COUNT, alias: 'totalOrders' }],
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(agg4.ok).toBe(true);
    const sug4 = agg4.visualSuggestion as ToolJsonObject;

    const open4 = (await viewExplore.execute(
      {
        action: 'open_ad_hoc',
        targetDefinitionId: sug4.definitionId as string,
        adHoc: {
          kind: 'analysis',
          title: 'Paid or New Orders',
          showInWorkbench: false,
          config: sug4.suggestedAnalysisConfig as ToolJsonObject,
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(open4.ok).toBe(true);
    expect(open4.rowCount).toBe(1);

    engine.dispose();
  });

  it('preserves descriptor timeZone (UTC) on date-histogram and date-part groups even when the ViewEngine runs in Asia/Shanghai (#10700)', async () => {
    const descriptor: QueryModelDescriptor = {
      model: QueryModels.SNAPSHOT,
      version: 'sha256:orders-tz-v1',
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
          maxLimit: 500,
          maxExpressionDepth: 3,
          maxExpressionNodes: 16,
        },
      },
      analysis: {
        metrics: [AggregationMetricType.COUNT],
        approximate: [],
        expressions: true,
        having: { metrics: [AggregationMetricType.COUNT] },
        sort: { groups: true, metrics: true },
        dense: false,
        dateUnits: [AggregationDateUnit.DAY],
        dateParts: [AggregationDatePart.HOUR_OF_DAY],
        dateDiffUnits: [],
        windows: [],
        rootGroups: false,
      },
      fields: [
        {
          path: 'createdAt',
          kind: QueryValueKind.SCALAR,
          types: [QueryValueTypes.INTEGER],
          nullable: false,
          project: true,
          aliases: [],
          semantic: {
            type: QuerySemanticTypes.TEMPORAL_EPOCH,
            timeUnit: TimeUnit.MILLISECONDS,
          },
          filter: { operators: [FilterOperator.GTE, FilterOperator.LTE] },
          sort: { paged: true, cursor: false },
          aggregate: {
            groups: [
              AggregationGroupType.DATE_HISTOGRAM,
              AggregationGroupType.DATE_PART,
            ],
            missingKey: false,
            functions: [],
            distinctCount: false,
            percentile: false,
            any: false,
            firstLast: false,
            expressionInput: false,
            inMetricFilter: true,
          },
        },
      ],
      elements: [],
      dynamic: [],
      constraints: [],
    };
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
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
        return new Response(
          JSON.stringify({ rows: [{ day: '2026-09-17', cnt: 1 }] }),
          { status: 200, headers: { 'content-type': 'application/json' } },
        );
      }
      return new Response(null, { status: 404 });
    });

    const clientTools = createWowClientTools({
      services: {
        shop: {
          fetcher: new Fetcher({ baseURL: 'http://localhost' }),
          manifest: SHOP_MANIFEST,
        },
      },
      defaultService: 'shop',
      resolveDefinitionId: t => t.name,
    });
    const wowAggregate = clientTools.find(t => t.name === 'wow_aggregate')!;

    const baseDef = makeContractOrdersDef();
    const def: DataViewDefinition = {
      ...baseDef,
      analysis: {
        ...baseDef.analysis!,
        fields: baseDef.analysis!.fields.map(f =>
          f.field === 'createdAt'
            ? {
                ...f,
                groups: [
                  AggregationGroupType.DATE_HISTOGRAM,
                  AggregationGroupType.DATE_PART,
                ],
                dateParts: [AggregationDatePart.HOUR_OF_DAY],
              }
            : f,
        ),
      },
    };
    const source = memorySource(SAMPLE_ORDERS);
    const aggregateSpy = vi.spyOn(source, 'aggregate');
    const engine = new ViewEngine({
      environment: defaultRuntimeEnvironment({ timeZone: 'Asia/Shanghai' }),
      resources: [{ definition: def, source }],
      store: new MemoryViewStore(),
    });
    const registry = createViewToolRegistry();
    registry.setHostContext({ engine });
    const viewExplore = createViewEngineTools({
      registry,
      profile: 'analyst',
    }).find(t => t.name === 'view_explore')!;

    const target = { kind: 'snapshot', context: 'shop', name: 'orders' };

    const aggDay = (await wowAggregate.execute(
      {
        target,
        groupBy: [
          {
            type: AggregationGroupType.DATE_HISTOGRAM,
            field: 'createdAt',
            unit: AggregationDateUnit.DAY,
            alias: 'day',
          },
          {
            type: AggregationGroupType.DATE_PART,
            field: 'createdAt',
            part: AggregationDatePart.HOUR_OF_DAY,
            alias: 'hour',
          },
        ],
        metrics: [{ type: AggregationMetricType.COUNT, alias: 'cnt' }],
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(aggDay.ok, JSON.stringify(aggDay)).toBe(true);
    const sugDay = aggDay.visualSuggestion as ToolJsonObject;

    const openDay = (await viewExplore.execute(
      {
        action: 'open_ad_hoc',
        targetDefinitionId: 'orders',
        adHoc: {
          kind: 'analysis',
          title: 'Orders by UTC day and hour',
          showInWorkbench: false,
          config: sugDay.suggestedAnalysisConfig as ToolJsonObject,
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(openDay.ok, JSON.stringify(openDay)).toBe(true);
    const asked = aggregateSpy.mock.calls[0]?.[0] as AggregationQuery;
    expect(asked.groupBy).toEqual([
      expect.objectContaining({ alias: 'day', timeZone: 'UTC' }),
      expect.objectContaining({ alias: 'hour', timeZone: 'UTC' }),
    ]);

    // Explicit group timeZone is preserved untouched.
    aggregateSpy.mockClear();
    const aggNy = (await wowAggregate.execute(
      {
        target,
        groupBy: [
          {
            type: AggregationGroupType.DATE_HISTOGRAM,
            field: 'createdAt',
            unit: AggregationDateUnit.DAY,
            timeZone: 'America/New_York',
            alias: 'day',
          },
        ],
        metrics: [{ type: AggregationMetricType.COUNT, alias: 'cnt' }],
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(aggNy.ok, JSON.stringify(aggNy)).toBe(true);
    const sugNy = aggNy.visualSuggestion as ToolJsonObject;
    const openNy = (await viewExplore.execute(
      {
        action: 'open_ad_hoc',
        targetDefinitionId: 'orders',
        adHoc: {
          kind: 'analysis',
          title: 'Orders by NY day',
          showInWorkbench: false,
          config: sugNy.suggestedAnalysisConfig as ToolJsonObject,
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(openNy.ok, JSON.stringify(openNy)).toBe(true);
    const askedNy = aggregateSpy.mock.calls[0]?.[0] as AggregationQuery;
    expect(askedNy.groupBy).toEqual([
      expect.objectContaining({ alias: 'day', timeZone: 'America/New_York' }),
    ]);

    engine.dispose();
  });

  it('qualifies expanded-list elements, root-scoped groups, and element-match predicates so open_ad_hoc admits them and queries the same fields (#10700)', async () => {
    const descriptor: QueryModelDescriptor = {
      model: QueryModels.SNAPSHOT,
      version: 'sha256:orders-items-v1',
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
          maxLimit: 500,
          maxExpressionDepth: 3,
          maxExpressionNodes: 16,
        },
      },
      analysis: {
        metrics: [AggregationMetricType.COUNT, AggregationMetricType.NUMERIC],
        approximate: [],
        expressions: true,
        having: {
          metrics: [AggregationMetricType.COUNT, AggregationMetricType.NUMERIC],
        },
        sort: { groups: true, metrics: true },
        dense: false,
        dateUnits: [],
        dateParts: [],
        dateDiffUnits: [],
        windows: [],
        rootGroups: true,
      },
      fields: [
        {
          path: 'warehouse',
          kind: QueryValueKind.SCALAR,
          types: [QueryValueTypes.STRING],
          nullable: false,
          project: true,
          aliases: [],
          filter: { operators: [FilterOperator.EQ] },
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
        },
        {
          path: 'state.items',
          kind: QueryValueKind.ARRAY,
          types: [QueryValueTypes.OBJECT],
          nullable: false,
          project: true,
          aliases: [],
          filter: { operators: [FilterOperator.ELEMENT_MATCH] },
          sort: { paged: false, cursor: false },
          aggregate: {
            groups: [],
            missingKey: false,
            functions: [],
            distinctCount: false,
            percentile: false,
            any: false,
            firstLast: false,
            expressionInput: false,
            inMetricFilter: false,
          },
        },
        {
          path: 'state.items.sku',
          kind: QueryValueKind.SCALAR,
          types: [QueryValueTypes.STRING],
          nullable: false,
          project: true,
          aliases: [],
          filter: { operators: [FilterOperator.EQ] },
          sort: { paged: false, cursor: false },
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
        },
        {
          path: 'state.items.qty',
          kind: QueryValueKind.SCALAR,
          types: [QueryValueTypes.INTEGER],
          nullable: false,
          project: true,
          aliases: [],
          filter: { operators: [FilterOperator.GT, FilterOperator.GTE] },
          sort: { paged: false, cursor: false },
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
        },
      ],
      elements: [{ path: 'state.items', filter: true, aggregate: true }],
      dynamic: [],
      constraints: [],
    };
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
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
        return new Response(
          JSON.stringify({
            rows: [{ warehouse: 'CN', sku: 'A1', totalQty: 5 }],
          }),
          { status: 200, headers: { 'content-type': 'application/json' } },
        );
      }
      return new Response(null, { status: 404 });
    });

    const clientTools = createWowClientTools({
      services: {
        shop: {
          fetcher: new Fetcher({ baseURL: 'http://localhost' }),
          manifest: SHOP_MANIFEST,
        },
      },
      defaultService: 'shop',
      resolveDefinitionId: t => t.name,
    });
    const wowAggregate = clientTools.find(t => t.name === 'wow_aggregate')!;

    const def: DataViewDefinition = {
      id: 'orders',
      title: 'Orders',
      kind: 'data',
      source: 'orders',
      fields: [
        { name: 'id', label: 'ID', kind: 'string', sortable: true },
        { name: 'warehouse', label: 'Warehouse', kind: 'string' },
        {
          name: 'state.items',
          label: 'Items',
          kind: 'elementMatch',
          elements: [
            { name: 'sku', label: 'SKU', kind: 'string' },
            { name: 'qty', label: 'Quantity', kind: 'number' },
          ],
        },
      ],
      record: { rowKey: 'id', paging: 'paged', layouts: ['table'] },
      analysis: {
        count: true,
        rootGroups: true,
        fields: [
          {
            field: 'warehouse',
            groups: [AggregationGroupType.TERMS],
            functions: [],
          },
        ],
        elements: [
          {
            path: 'state.items',
            aggregations: [
              {
                field: 'sku',
                groups: [AggregationGroupType.TERMS],
                functions: [],
              },
              {
                field: 'qty',
                groups: [],
                functions: [AggregationFunction.SUM],
              },
            ],
          },
        ],
      },
      views: [],
    };

    const source = memorySource([
      {
        id: 'o1',
        warehouse: 'CN',
        state: { items: [{ sku: 'A1', qty: 5 }] },
      },
    ]);
    const aggregateSpy = vi.spyOn(source, 'aggregate');
    const engine = new ViewEngine({
      resources: [{ definition: def, source }],
      store: new MemoryViewStore(),
    });
    const registry = createViewToolRegistry();
    registry.setHostContext({ engine });
    const viewExplore = createViewEngineTools({
      registry,
      profile: 'analyst',
    }).find(t => t.name === 'view_explore')!;

    const target = { kind: 'snapshot', context: 'shop', name: 'orders' };

    // 1. Expanded list with element filter, root-scoped group, element group, sum & metric filter
    const aggExpanded = (await wowAggregate.execute(
      {
        target,
        elements: [
          {
            path: 'state.items',
            filter: { op: FilterOperator.EQ, field: 'sku', value: 'A1' },
          },
        ],
        groupBy: [
          {
            type: AggregationGroupType.TERMS,
            field: 'warehouse',
            alias: 'warehouse',
            scope: AggregationGroupScope.ROOT,
          },
          {
            type: AggregationGroupType.TERMS,
            field: 'sku',
            alias: 'sku',
          },
        ],
        metrics: [
          {
            type: AggregationMetricType.NUMERIC,
            function: AggregationFunction.SUM,
            expression: {
              type: AggregationExpressionType.FIELD,
              field: 'qty',
            },
            filter: { op: FilterOperator.GTE, field: 'qty', value: 1 },
            alias: 'totalQty',
          },
        ],
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(aggExpanded.ok, JSON.stringify(aggExpanded)).toBe(true);
    const sugExpanded = aggExpanded.visualSuggestion as ToolJsonObject;

    const openExpanded = (await viewExplore.execute(
      {
        action: 'open_ad_hoc',
        targetDefinitionId: 'orders',
        adHoc: {
          kind: 'analysis',
          title: 'Top SKUs by Warehouse',
          showInWorkbench: false,
          config: sugExpanded.suggestedAnalysisConfig as ToolJsonObject,
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(openExpanded.ok, JSON.stringify(openExpanded)).toBe(true);
    const askedExpanded = aggregateSpy.mock.calls[0]?.[0] as AggregationQuery;
    expect(askedExpanded.elements).toEqual([
      {
        path: 'state.items',
        filter: { op: FilterOperator.EQ, field: 'sku', value: 'A1' },
      },
    ]);
    expect(askedExpanded.groupBy).toEqual([
      expect.objectContaining({
        field: 'warehouse',
        alias: 'warehouse',
        scope: AggregationGroupScope.ROOT,
      }),
      expect.objectContaining({
        field: 'sku',
        alias: 'sku',
      }),
    ]);
    expect(askedExpanded.metrics).toEqual([
      expect.objectContaining({
        type: AggregationMetricType.NUMERIC,
        function: AggregationFunction.SUM,
        expression: { type: AggregationExpressionType.FIELD, field: 'qty' },
        filter: { op: FilterOperator.GTE, field: 'qty', value: 1 },
        alias: 'totalQty',
      }),
    ]);

    // 2. Root filter with element-match predicate (no elements expansion)
    aggregateSpy.mockClear();
    const aggElemMatch = (await wowAggregate.execute(
      {
        target,
        filter: {
          op: FilterOperator.ELEMENT_MATCH,
          field: 'state.items',
          predicate: { op: FilterOperator.EQ, field: 'sku', value: 'A1' },
        },
        groupBy: [
          {
            type: AggregationGroupType.TERMS,
            field: 'warehouse',
            alias: 'warehouse',
          },
        ],
        metrics: [{ type: AggregationMetricType.COUNT, alias: 'cnt' }],
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(aggElemMatch.ok, JSON.stringify(aggElemMatch)).toBe(true);
    const sugElemMatch = aggElemMatch.visualSuggestion as ToolJsonObject;

    const openElemMatch = (await viewExplore.execute(
      {
        action: 'open_ad_hoc',
        targetDefinitionId: 'orders',
        adHoc: {
          kind: 'analysis',
          title: 'Orders containing A1',
          showInWorkbench: false,
          config: sugElemMatch.suggestedAnalysisConfig as ToolJsonObject,
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(openElemMatch.ok, JSON.stringify(openElemMatch)).toBe(true);
    const askedElemMatch = aggregateSpy.mock.calls[0]?.[0] as AggregationQuery;
    expect(askedElemMatch.filter).toEqual({
      op: FilterOperator.ELEMENT_MATCH,
      field: 'state.items',
      predicate: { op: FilterOperator.EQ, field: 'sku', value: 'A1' },
    });

    engine.dispose();
  });
});
