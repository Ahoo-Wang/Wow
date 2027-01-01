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

import { describe, expect, it, vi } from 'vitest';
import {
  AggregationDateUnit,
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  FilterOperator,
  TimeUnit,
} from '@ahoo-wang/wow-client/dsl';
import type {
  ToolCallContext,
  ToolJsonObject,
} from '../../src/core/contract.js';
import { MemoryViewStore, ViewEngine } from '@ahoo-wang/wow-view-engine';
import type { DataViewDefinition } from '@ahoo-wang/wow-view-engine';
import type {
  AnalysisViewRuntime,
  RecordViewRuntime,
} from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import { analysisConfig, ordersDefinition, recordConfig } from '../fixtures.js';

function callCtx(): ToolCallContext {
  return { signal: new AbortController().signal };
}

function makeOrdersDef(
  overrides: Partial<DataViewDefinition> = {},
): DataViewDefinition {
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
      {
        name: 'epochSec',
        label: 'Epoch Sec',
        kind: 'datetime',
        temporal: { type: 'epoch', timeUnit: TimeUnit.SECONDS },
      },
      {
        name: 'items',
        label: 'Items',
        kind: 'array',
        elements: [
          { name: 'sku', label: 'SKU', kind: 'string' },
          { name: 'shippedAt', label: 'Shipped At', kind: 'datetime' },
        ],
      },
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
      elements: [
        {
          path: 'items',
          aggregations: [
            {
              field: 'sku',
              groups: [AggregationGroupType.TERMS],
              functions: [],
            },
          ],
        },
      ],
    },
    views: [
      { id: 'all', title: 'All orders', config: recordConfig() },
      { id: 'by-wh', title: 'By WH', config: analysisConfig() },
    ],
    ...overrides,
  });
}

function makeOpportunitiesDef(): DataViewDefinition {
  return ordersDefinition({
    id: 'opportunities',
    title: 'Opportunities',
    source: 'opportunities',
    fields: [
      { name: 'id', label: 'ID', kind: 'string', sortable: true },
      { name: 'stage', label: 'Stage', kind: 'string' },
    ],
    analysis: {
      count: true,
      fields: [
        {
          field: 'stage',
          groups: [AggregationGroupType.TERMS],
          functions: [],
        },
      ],
    },
    views: [
      {
        id: 'all',
        title: 'All opportunities',
        config: recordConfig({
          table: { columns: [{ field: 'id' }, { field: 'stage' }] },
          card: { title: 'id', fields: ['stage'] },
        }),
      },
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
    epochSec: Math.floor(Date.UTC(2026, 8, 17, 12, 0, 0) / 1000),
    items: [{ sku: 'A1', shippedAt: Date.UTC(2026, 8, 17, 12, 0, 0) }],
  },
  {
    id: 'o2',
    warehouse: 'US',
    status: 'NEW',
    amount: 80,
    createdAt: Date.UTC(2026, 8, 20, 12, 0, 0),
    orderDate: '2026-09-20',
    epochSec: Math.floor(Date.UTC(2026, 8, 20, 12, 0, 0) / 1000),
    items: [{ sku: 'B2', shippedAt: Date.UTC(2026, 8, 21, 12, 0, 0) }],
  },
];

describe('#9658: view_explore(open_ad_hoc) foreign targetDefinitionId guard', () => {
  it('calls follow on matching definition, navigates on foreign definition when navigate exists, rejects with definition_mismatch when no navigate exists, and computes headlessly when showInWorkbench=false', async () => {
    const ordersDef = makeOrdersDef();
    const oppsDef = makeOpportunitiesDef();
    const engine = new ViewEngine({
      resources: [
        { definition: ordersDef, source: memorySource(SAMPLE_ORDERS) },
        {
          definition: oppsDef,
          source: memorySource([{ id: 'op1', stage: 'QUALIFIED' }]),
        },
      ],
      store: new MemoryViewStore(),
    });

    const oppsRt = (await engine.open(
      'system:opportunities:all',
    )) as RecordViewRuntime;
    const followSpy = vi.fn();
    const navigateSpy = vi.fn();

    const registry = createViewToolRegistry();
    registry.setHostContext({ engine });
    const unregWithNav = registry.registerSurface({
      kind: 'record',
      targetId: 'wb-opps',
      surfaceRole: 'workbench',
      engine,
      runtime: oppsRt,
      explore: {
        canBack: false,
        canReturnToDashboard: false,
        follow: followSpy,
        navigate: navigateSpy,
      },
    });

    const explore = createViewEngineTools({
      registry,
      profile: 'analyst',
    }).find(t => t.name === 'view_explore')!;

    // 1. Foreign targetDefinitionId WITH explore.navigate -> calls navigate, NEVER follow!
    const crossNav = (await explore.execute(
      {
        action: 'open_ad_hoc',
        targetDefinitionId: 'orders',
        adHoc: {
          kind: 'analysis',
          title: 'Orders by Warehouse',
          showInWorkbench: true,
          config: analysisConfig() as unknown as ToolJsonObject,
        },
      },
      callCtx(),
    )) as ToolJsonObject;

    expect(crossNav.ok).toBe(true);
    expect(crossNav.displayedInWorkbench).toBe(true);
    expect(crossNav.definitionId).toBe('orders');
    expect(followSpy).not.toHaveBeenCalled();
    expect(navigateSpy).toHaveBeenCalledTimes(1);
    expect(navigateSpy).toHaveBeenCalledWith(
      expect.objectContaining({
        kind: 'unsaved',
        definitionId: 'orders',
        title: 'Orders by Warehouse',
        scopeFilter: null,
      }),
    );

    // 2. Same targetDefinitionId WITH follow -> calls follow, not navigate!
    navigateSpy.mockClear();
    const sameFollow = (await explore.execute(
      {
        action: 'open_ad_hoc',
        targetDefinitionId: 'opportunities',
        adHoc: {
          kind: 'record',
          title: 'Opps Ad-hoc',
          config: {} as ToolJsonObject,
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(sameFollow.ok).toBe(true);
    expect(sameFollow.displayedInWorkbench).toBe(true);
    expect(followSpy).toHaveBeenCalledTimes(1);
    expect(navigateSpy).not.toHaveBeenCalled();

    unregWithNav();
    followSpy.mockClear();

    // 3. Foreign targetDefinitionId with ONLY follow (NO navigate) and showInWorkbench: true -> definition_mismatch error!
    const unregNoNav = registry.registerSurface({
      kind: 'record',
      targetId: 'wb-opps-no-nav',
      surfaceRole: 'workbench',
      engine,
      runtime: oppsRt,
      explore: {
        canBack: false,
        canReturnToDashboard: false,
        follow: followSpy,
      },
    });

    const mismatch = (await explore.execute(
      {
        action: 'open_ad_hoc',
        targetDefinitionId: 'orders',
        adHoc: {
          kind: 'analysis',
          title: 'Sales by Warehouse',
          showInWorkbench: true,
          config: analysisConfig() as unknown as ToolJsonObject,
        },
      },
      callCtx(),
    )) as ToolJsonObject;

    expect(mismatch.ok).toBe(false);
    expect(mismatch.code).toBe('definition_mismatch');
    expect(mismatch.activeDefinitionId).toBe('opportunities');
    expect(mismatch.targetDefinitionId).toBe('orders');
    expect(typeof mismatch.hint).toBe('string');
    expect(mismatch.hint).toContain('showInWorkbench: false');
    expect(followSpy).not.toHaveBeenCalled();

    // 4. Foreign targetDefinitionId with showInWorkbench: false -> computes headlessly, never calls follow!
    const headless = (await explore.execute(
      {
        action: 'open_ad_hoc',
        targetDefinitionId: 'orders',
        adHoc: {
          kind: 'analysis',
          title: 'Headless Orders',
          showInWorkbench: false,
          config: analysisConfig() as unknown as ToolJsonObject,
        },
      },
      callCtx(),
    )) as ToolJsonObject;

    expect(headless.ok).toBe(true);
    expect(headless.displayedInWorkbench).toBe(false);
    expect(headless.definitionId).toBe('orders');
    expect(headless.rowCount).toBe(2);
    expect(followSpy).not.toHaveBeenCalled();

    unregNoNav();
    engine.dispose();
  });
});

describe('#9659: partial config defaults, date normalization in open_ad_hoc & view_query, and self-correcting hints', () => {
  it('merges partial analysis and record configs onto defaults, fills chart slots, supports groupBy/table partial shapes, and validates missing capability cleanly', async () => {
    const ordersDef = makeOrdersDef();
    const noAnaDef = makeOrdersDef({
      id: 'orders-no-ana',
      source: 'orders-no-ana',
      analysis: undefined,
      views: [{ id: 'all', title: 'All', config: recordConfig() }],
    });
    const engine = new ViewEngine({
      resources: [
        { definition: ordersDef, source: memorySource(SAMPLE_ORDERS) },
        { definition: noAnaDef, source: memorySource(SAMPLE_ORDERS) },
      ],
      store: new MemoryViewStore(),
    });
    const registry = createViewToolRegistry();
    registry.setHostContext({ engine });
    const tools = createViewEngineTools({ registry, profile: 'analyst' });
    const explore = tools.find(t => t.name === 'view_explore')!;
    const query = tools.find(t => t.name === 'view_query')!;

    // Verify improved JSON Schema descriptions exist
    const exploreSchema = explore.parameters as Record<string, unknown>;
    const adHocProps = (
      exploreSchema.properties as Record<string, Record<string, unknown>>
    ).adHoc.properties as Record<string, Record<string, unknown>>;
    expect(String(adHocProps.config.description)).toContain('FilterTree');
    expect(String(adHocProps.config.description)).toContain(
      'DateTimeFilterValue',
    );
    const querySchema = query.parameters as Record<string, unknown>;
    const condValueDesc = (
      (
        (querySchema.properties as Record<string, Record<string, unknown>>)
          .filter.properties as Record<string, Record<string, unknown>>
      ).conditions.items as Record<
        string,
        Record<string, Record<string, unknown>>
      >
    ).properties.value.description as string;
    expect(condValueDesc).toContain('DateTimeFilterValue');

    // 1. Minimal partial analysis config (no filter, filterMode, refresh, sort, table.columns, chart family)
    const minimalAna = (await explore.execute(
      {
        action: 'open_ad_hoc',
        targetDefinitionId: 'orders',
        adHoc: {
          kind: 'analysis',
          showInWorkbench: false,
          config: {
            groups: [
              {
                type: AggregationGroupType.TERMS,
                field: 'warehouse',
                alias: 'wh',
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
            table: { totals: true },
            chart: { type: 'bar' },
          },
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(minimalAna.ok).toBe(true);
    expect(minimalAna.rowCount).toBe(2);

    // 2. Empty partial analysis config + groupBy alias + omitted chart
    const defaultAna = (await explore.execute(
      {
        action: 'open_ad_hoc',
        targetDefinitionId: 'orders',
        adHoc: {
          kind: 'analysis',
          showInWorkbench: false,
          config: {},
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(defaultAna.ok).toBe(true);

    const groupByAna = (await explore.execute(
      {
        action: 'open_ad_hoc',
        targetDefinitionId: 'orders',
        adHoc: {
          kind: 'analysis',
          showInWorkbench: false,
          config: {
            groupBy: [
              {
                type: AggregationGroupType.TERMS,
                field: 'status',
                alias: 'st',
              },
            ],
            metrics: [{ type: AggregationMetricType.COUNT, alias: 'cnt' }],
          },
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(groupByAna.ok).toBe(true);
    expect(groupByAna.rowCount).toBe(2);

    // 3. Malformed groups safely skips fitChartSlots and returns validation_failed
    const malformedGroups = (await explore.execute(
      {
        action: 'open_ad_hoc',
        targetDefinitionId: 'orders',
        adHoc: {
          kind: 'analysis',
          showInWorkbench: false,
          config: {
            groups: [{ field: 'warehouse' }],
            metrics: [{ type: AggregationMetricType.COUNT, alias: 'cnt' }],
          },
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(malformedGroups.ok).toBe(false);
    expect(malformedGroups.code).toBe('validation_failed');

    // A sort word the view does not know is refused, never read as ascending
    const unknownDirection = (await explore.execute(
      {
        action: 'open_ad_hoc',
        targetDefinitionId: 'orders',
        adHoc: {
          kind: 'analysis',
          showInWorkbench: false,
          config: {
            groups: [
              {
                type: AggregationGroupType.TERMS,
                field: 'warehouse',
                alias: 'wh',
              },
            ],
            metrics: [{ type: AggregationMetricType.COUNT, alias: 'cnt' }],
            sort: [{ alias: 'cnt', direction: 'descending' }],
          },
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(unknownDirection).toMatchObject({
      ok: false,
      code: 'validation_failed',
      issues: [{ code: 'analysis.sort.direction-invalid' }],
      hint: expect.stringContaining('direction "asc" or "desc"'),
    });

    // 4. Minimal partial record config (infers kind from config.kind too)
    const minimalRec = (await explore.execute(
      {
        action: 'open_ad_hoc',
        targetDefinitionId: 'orders',
        adHoc: {
          showInWorkbench: false,
          config: {
            kind: 'record',
            filter: {
              op: FilterOperator.GTE,
              field: 'createdAt',
              value: '2026-09-17',
            },
          },
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(minimalRec.ok).toBe(true);
    expect(minimalRec.rowCount).toBe(2);

    // 5. Missing analysis capability does not throw, returns validation_failed
    const noCapRes = (await explore.execute(
      {
        action: 'open_ad_hoc',
        targetDefinitionId: 'orders-no-ana',
        adHoc: {
          kind: 'analysis',
          showInWorkbench: false,
          config: {},
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(noCapRes.ok).toBe(false);
    expect(noCapRes.code).toBe('validation_failed');

    // 6. Unknown kind returns validation_failed
    const noKindRes = (await explore.execute(
      {
        action: 'open_ad_hoc',
        targetDefinitionId: 'orders',
        adHoc: {
          showInWorkbench: false,
          config: {},
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(noKindRes.ok).toBe(false);
    expect(noKindRes.code).toBe('validation_failed');

    engine.dispose();
  });

  it('coerces ISO date strings and tuples in view_query (record + analysis), normalizes element/metric filters in open_ad_hoc, and attaches self-correcting hints on invalid shapes', async () => {
    const ordersDef = makeOrdersDef();
    const engine = new ViewEngine({
      resources: [
        { definition: ordersDef, source: memorySource(SAMPLE_ORDERS) },
      ],
      store: new MemoryViewStore(),
    });
    const registry = createViewToolRegistry();
    registry.setHostContext({ engine });
    const recRt = (await engine.open('system:orders:all')) as RecordViewRuntime;
    const anaRt = (await engine.open(
      'system:orders:by-wh',
    )) as AnalysisViewRuntime;
    registry.registerSurface({
      kind: 'record',
      targetId: 'rec-dates',
      surfaceRole: 'workbench',
      engine,
      runtime: recRt,
    });
    registry.registerSurface({
      kind: 'analysis',
      targetId: 'ana-dates',
      surfaceRole: 'embed',
      engine,
      runtime: anaRt,
    });

    const tools = createViewEngineTools({ registry, profile: 'analyst' });
    const explore = tools.find(t => t.name === 'view_explore')!;
    const query = tools.find(t => t.name === 'view_query')!;

    // view_query (record) with [from, to] date tuple succeeds and reports appliedToWorkbench + filterConditionCount!
    const qRecOk = (await query.execute(
      {
        targetId: 'rec-dates',
        filter: {
          mode: 'replace',
          op: FilterOperator.AND,
          conditions: [
            {
              field: 'createdAt',
              operator: FilterOperator.BETWEEN,
              value: ['2026-09-16', '2026-09-18'],
            },
          ],
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(qRecOk.ok).toBe(true);
    expect(qRecOk.appliedToWorkbench).toBe(true);
    expect(qRecOk.filterConditionCount).toBe(1);
    expect(qRecOk.rowCount).toBe(1);

    // view_query (record) with relative 30-day date filter (plural 'days' AND Wow DSL recent-days directly in args.filter!) updates workbench filter!
    const qRecRel = (await query.execute(
      {
        targetId: 'rec-dates',
        filter: {
          mode: 'merge',
          op: FilterOperator.AND,
          conditions: [
            {
              field: 'orderDate',
              operator: FilterOperator.BETWEEN,
              value: { type: 'relative', amount: 30, unit: 'days' },
            },
          ],
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(qRecRel.ok).toBe(true);
    expect(qRecRel.appliedToWorkbench).toBe(true);
    expect(qRecRel.filterConditionCount).toBe(2);

    const qRecDsl = (await query.execute(
      {
        targetId: 'rec-dates',
        filter: {
          op: FilterOperator.RECENT_DAYS,
          field: 'createdAt',
          days: 30,
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(qRecDsl.ok).toBe(true);
    expect(qRecDsl.filterConditionCount).toBe(1);

    // view_query (record) rejects unknown logical field (e.g. leadStatus) BEFORE mutating workbench!
    const beforeBadDraft = recRt.getSnapshot().draft.filter;
    const qRecUnknown = (await query.execute(
      {
        targetId: 'rec-dates',
        filter: {
          mode: 'replace',
          op: FilterOperator.AND,
          conditions: [
            { field: 'leadStatus', operator: FilterOperator.EQ, value: 'OPEN' },
          ],
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(qRecUnknown.ok).toBe(false);
    expect(qRecUnknown.code).toBe('validation_failed');
    expect(recRt.getSnapshot().draft.filter).toEqual(beforeBadDraft);
    expect(
      (qRecUnknown.hints as Record<string, unknown>).filterableFields,
    ).toContain('createdAt');
    expect(
      (qRecUnknown.issues as { code: string; hint?: string }[])[0].hint,
    ).toContain('view_inspect');

    // view_query (record) refuses a malformed direct FilterExpression and changes nothing
    const beforeBadExpr = recRt.getSnapshot().draft.filter;
    const qRecBadExpr = (await query.execute(
      {
        targetId: 'rec-dates',
        filter: { op: 'unknown-op', field: 'createdAt' },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(qRecBadExpr.code).toBe('invalid_arguments');
    expect(recRt.getSnapshot().draft.filter).toEqual(beforeBadExpr);

    // open_ad_hoc strips stray capability metadata (e.g. aggregations) from elements[0]
    const strippedElemRes = (await explore.execute(
      {
        action: 'open_ad_hoc',
        targetDefinitionId: 'orders',
        adHoc: {
          kind: 'analysis',
          showInWorkbench: false,
          config: {
            elements: [{ path: 'items', aggregations: [{ field: 'sku' }] }],
            groups: [
              {
                type: AggregationGroupType.TERMS,
                field: 'items.sku',
                alias: 'sku',
              },
            ],
            metrics: [{ type: AggregationMetricType.COUNT, alias: 'cnt' }],
          },
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(strippedElemRes.ok).toBe(true);
    expect(strippedElemRes.rowCount).toBe(2);

    // view_query (analysis) with ISO date string succeeds!
    const qAnaOk = (await query.execute(
      {
        targetId: 'ana-dates',
        filter: {
          mode: 'replace',
          op: FilterOperator.AND,
          conditions: [
            {
              field: 'createdAt',
              operator: FilterOperator.GTE,
              value: '2026-09-19',
            },
          ],
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(qAnaOk.ok).toBe(true);
    expect(qAnaOk.rowCount).toBe(1);

    // view_query (record + analysis) with unparseable date returns filter.value.expected-date + hint!
    const qRecBad = (await query.execute(
      {
        targetId: 'rec-dates',
        filter: {
          mode: 'replace',
          op: FilterOperator.AND,
          conditions: [
            {
              field: 'createdAt',
              operator: FilterOperator.GTE,
              value: 'not-a-valid-date',
            },
          ],
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(qRecBad.ok).toBe(false);
    expect(qRecBad.code).toBe('validation_failed');
    expect(
      (qRecBad.issues as { code: string; hint?: string }[])[0].hint,
    ).toContain('DateTimeFilterValue');

    const qAnaBad = (await query.execute(
      {
        targetId: 'ana-dates',
        filter: {
          mode: 'replace',
          op: FilterOperator.AND,
          conditions: [
            {
              field: 'createdAt',
              operator: FilterOperator.GTE,
              value: 'not-a-valid-date',
            },
          ],
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(qAnaBad.ok).toBe(false);
    expect(qAnaBad.code).toBe('validation_failed');
    expect(
      (qAnaBad.issues as { code: string; hint?: string }[])[0].hint,
    ).toContain('DateTimeFilterValue');

    // open_ad_hoc with explicitly bad filter, filterMode, refresh returns self-correcting hints
    const badMeta = (await explore.execute(
      {
        action: 'open_ad_hoc',
        targetDefinitionId: 'orders',
        adHoc: {
          kind: 'analysis',
          showInWorkbench: false,
          config: {
            filter: 'invalid-filter',
            filterMode: 'bogus',
            refresh: null,
          },
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(badMeta.ok).toBe(false);
    expect(badMeta.code).toBe('validation_failed');
    const badIssues = badMeta.issues as { code: string; hint?: string }[];
    expect(
      badIssues.find(i => i.code === 'config.filter.invalid')?.hint,
    ).toContain('FilterTree');
    expect(
      badIssues.find(i => i.code === 'config.filterMode.unknown')?.hint,
    ).toContain('"simple"');
    expect(
      badIssues.find(i => i.code === 'config.refresh.missing')?.hint,
    ).toContain('"interval": null');

    // open_ad_hoc with unparseable date value returns filter.value.expected-date + hint
    const badDate = (await explore.execute(
      {
        action: 'open_ad_hoc',
        targetDefinitionId: 'orders',
        adHoc: {
          kind: 'analysis',
          showInWorkbench: false,
          config: {
            filter: {
              op: FilterOperator.AND,
              children: [
                {
                  field: 'createdAt',
                  operator: FilterOperator.GTE,
                  value: 'not-a-date',
                },
              ],
            },
          },
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(badDate.ok).toBe(false);
    expect(
      (badDate.issues as { code: string; hint?: string }[]).find(
        i => i.code === 'filter.value.expected-date',
      )?.hint,
    ).toContain('DateTimeFilterValue');

    // open_ad_hoc with elements[].filter and metrics[].filter as FilterExpressions (and element without filter)
    const elemMetricRes = (await explore.execute(
      {
        action: 'open_ad_hoc',
        targetDefinitionId: 'orders',
        adHoc: {
          kind: 'analysis',
          showInWorkbench: false,
          config: {
            elements: [
              {
                path: 'items',
                filter: {
                  op: FilterOperator.GTE,
                  field: 'items.shippedAt',
                  value: '2026-09-20',
                },
              },
            ],
            groups: [
              {
                type: AggregationGroupType.TERMS,
                field: 'items.sku',
                alias: 'sku',
              },
            ],
            metrics: [
              {
                type: AggregationMetricType.COUNT,
                alias: 'cnt',
                filter: {
                  op: FilterOperator.EQ,
                  field: 'items.sku',
                  value: 'B2',
                },
              },
            ],
          },
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(elemMetricRes.ok).toBe(true);
    expect(elemMetricRes.rowCount).toBe(1);

    // open_ad_hoc with element without filter & undeclared element path having filter
    const plainElemRes = (await explore.execute(
      {
        action: 'open_ad_hoc',
        targetDefinitionId: 'orders',
        adHoc: {
          kind: 'analysis',
          showInWorkbench: false,
          config: {
            elements: [{ path: 'items' }],
            groups: [
              {
                type: AggregationGroupType.TERMS,
                field: 'items.sku',
                alias: 'sku',
              },
            ],
            metrics: [{ type: AggregationMetricType.COUNT, alias: 'cnt' }],
          },
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(plainElemRes.ok).toBe(true);
    expect(plainElemRes.rowCount).toBe(2);

    const badElemRes = (await explore.execute(
      {
        action: 'open_ad_hoc',
        targetDefinitionId: 'orders',
        adHoc: {
          kind: 'analysis',
          showInWorkbench: false,
          config: {
            elements: [
              {
                path: 'unknownArray',
                filter: { op: FilterOperator.EQ, field: 'x', value: '1' },
              },
              'not-an-element',
            ],
            groups: [],
            metrics: [{ type: AggregationMetricType.COUNT, alias: 'cnt' }],
          },
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(badElemRes.ok).toBe(false);
    expect(badElemRes.code).toBe('validation_failed');

    engine.dispose();
  });

  it('reports paging, analysis limits, queryError, and sensitive-kanban null paging on view_explore(open_ad_hoc) and view_query (#10460)', async () => {
    const def = makeOrdersDef();
    const rows = Array.from({ length: 5 }, (_, i) => ({
      id: `o${i + 1}`,
      warehouse: `W${i + 1}`,
      status: 'PAID',
      amount: (i + 1) * 10,
      createdAt: '2026-01-01T00:00:00Z',
    }));
    const engine = new ViewEngine({
      resources: [{ definition: def, source: memorySource(rows) }],
      store: new MemoryViewStore(),
    });
    const recordRt = (await engine.open(
      'system:orders:all',
    )) as RecordViewRuntime;
    const analysisRt = engine.create('orders', {
      title: 'By Status',
      audience: 'personal',
      config: analysisConfig(),
    }) as AnalysisViewRuntime;
    const registry = createViewToolRegistry();
    registry.setHostContext({ engine });
    registry.registerSurface({
      kind: 'record',
      targetId: 'rec-main',
      surfaceRole: 'workbench',
      engine,
      runtime: recordRt,
    });
    registry.registerSurface({
      kind: 'analysis',
      targetId: 'ana-main',
      surfaceRole: 'embed',
      engine,
      runtime: analysisRt,
    });
    const tools = createViewEngineTools({ registry });
    const explore = tools.find(t => t.name === 'view_explore')!;
    const query = tools.find(t => t.name === 'view_query')!;

    // Record view with more matches than one page: both open_ad_hoc and view_query report total & hasNext
    const adHocRec = (await explore.execute(
      {
        action: 'open_ad_hoc',
        targetDefinitionId: 'orders',
        adHoc: {
          kind: 'record',
          showInWorkbench: false,
          config: recordConfig({ pageSize: 2 }) as unknown as ToolJsonObject,
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(adHocRec.ok).toBe(true);
    expect(adHocRec.rowCount).toBe(2);
    expect(adHocRec.paging).toMatchObject({
      mode: 'paged',
      total: 5,
      hasNext: true,
      size: 2,
    });

    const queriedRec = (await query.execute(
      { targetId: 'rec-main', record: { page: { size: 2 } } },
      callCtx(),
    )) as ToolJsonObject;
    expect(queriedRec.ok).toBe(true);
    expect(queriedRec.rowCount).toBe(2);
    expect(queriedRec.paging).toMatchObject({
      mode: 'paged',
      total: 5,
      hasNext: true,
      size: 2,
    });

    // Analysis view hitting its group limit: both open_ad_hoc and view_query report truncated
    // (and atLimit when limit reaches maxAnalysisRows ceiling)
    const adHocAna = (await explore.execute(
      {
        action: 'open_ad_hoc',
        targetDefinitionId: 'orders',
        adHoc: {
          kind: 'analysis',
          showInWorkbench: false,
          config: analysisConfig({
            groups: [
              {
                type: AggregationGroupType.TERMS,
                field: 'warehouse',
                alias: 'warehouse',
              },
            ],
            metrics: [{ type: AggregationMetricType.COUNT, alias: 'cnt' }],
            limit: 2,
          }) as unknown as ToolJsonObject,
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(adHocAna.ok).toBe(true);
    expect(adHocAna.rowCount).toBe(2);
    expect(adHocAna.truncated).toBe(true);
    expect(adHocAna.atLimit).toBeNull();

    const queriedAna = (await query.execute(
      {
        targetId: 'ana-main',
        analysis: {
          groups: [
            {
              type: AggregationGroupType.TERMS,
              field: 'warehouse',
              alias: 'warehouse',
            },
          ],
          metrics: [{ type: AggregationMetricType.COUNT, alias: 'cnt' }],
          limit: 2,
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(queriedAna.ok).toBe(true);
    expect(queriedAna.rowCount).toBe(2);
    expect(queriedAna.truncated).toBe(true);
    expect(queriedAna.atLimit).toBeNull();

    // At the maxAnalysisRows ceiling, both open_ad_hoc and view_query report atLimit: 2
    const ceilingEngine = new ViewEngine({
      resources: [
        {
          definition: { ...def, views: [] },
          source: memorySource(rows),
        },
      ],
      store: new MemoryViewStore(),
      limits: { maxAnalysisRows: 2 },
    });
    const ceilingAnaRt = ceilingEngine.create('orders', {
      title: 'Ceiling',
      audience: 'personal',
      config: analysisConfig({ limit: 2 }),
    }) as AnalysisViewRuntime;
    const ceilingReg = createViewToolRegistry();
    ceilingReg.setHostContext({ engine: ceilingEngine });
    ceilingReg.registerSurface({
      kind: 'analysis',
      targetId: 'ceil-ana',
      surfaceRole: 'workbench',
      engine: ceilingEngine,
      runtime: ceilingAnaRt,
    });
    const ceilingTools = createViewEngineTools({ registry: ceilingReg });
    const ceilingExplore = ceilingTools.find(t => t.name === 'view_explore')!;
    const ceilingQuery = ceilingTools.find(t => t.name === 'view_query')!;
    const ceilingAdHoc = (await ceilingExplore.execute(
      {
        action: 'open_ad_hoc',
        targetDefinitionId: 'orders',
        adHoc: {
          kind: 'analysis',
          showInWorkbench: false,
          config: analysisConfig({
            groups: [
              {
                type: AggregationGroupType.TERMS,
                field: 'warehouse',
                alias: 'warehouse',
              },
            ],
            metrics: [{ type: AggregationMetricType.COUNT, alias: 'cnt' }],
            limit: 2,
          }) as unknown as ToolJsonObject,
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(ceilingAdHoc.ok).toBe(true);
    expect(ceilingAdHoc.atLimit).toBe(2);
    const ceilingQueried = (await ceilingQuery.execute(
      {
        targetId: 'ceil-ana',
        analysis: {
          groups: [
            {
              type: AggregationGroupType.TERMS,
              field: 'warehouse',
              alias: 'warehouse',
            },
          ],
          metrics: [{ type: AggregationMetricType.COUNT, alias: 'cnt' }],
          limit: 2,
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(ceilingQueried.ok).toBe(true);
    expect(ceilingQueried.atLimit).toBe(2);
    ceilingEngine.dispose();

    // Failing source on open_ad_hoc reports queryStatus: 'error' and queryError code
    const failingEngine = new ViewEngine({
      resources: [
        {
          definition: def,
          source: {
            paged: () => Promise.reject(new Error('backend down')),
            cursor: () => Promise.reject(new Error('backend down')),
            aggregate: () => Promise.reject(new Error('backend down')),
          },
        },
      ],
      store: new MemoryViewStore(),
    });
    const failRegistry = createViewToolRegistry();
    failRegistry.setHostContext({ engine: failingEngine });
    const failExplore = createViewEngineTools({ registry: failRegistry }).find(
      t => t.name === 'view_explore',
    )!;
    const failedAdHoc = (await failExplore.execute(
      {
        action: 'open_ad_hoc',
        targetDefinitionId: 'orders',
        adHoc: {
          kind: 'record',
          showInWorkbench: false,
          config: recordConfig({ pageSize: 2 }) as unknown as ToolJsonObject,
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(failedAdHoc.ok).toBe(true);
    expect(failedAdHoc.queryStatus).toBe('error');
    expect(typeof failedAdHoc.queryError).toBe('string');
    expect(failedAdHoc.rowCount).toBe(0);
    expect(failedAdHoc.paging).toBeNull();

    // Sensitive kanban on view_query keeps paging null (sensitive by name so engine admits the kanban and tools guard it)
    const baseDef = ordersDefinition();
    const sensitiveDef = {
      ...baseDef,
      id: 'sensitive-orders',
      record: {
        rowKey: 'id',
        paging: 'paged' as const,
        layouts: ['table' as const, 'kanban' as const],
      },
      fields: [
        ...baseDef.fields,
        {
          name: 'secretTier',
          label: 'Tier',
          kind: 'enum' as const,
          options: [
            { value: 'GOLD', label: 'Gold' },
            { value: 'SILVER', label: 'Silver' },
          ],
        },
      ],
      views: [
        {
          id: 'board',
          title: 'Board',
          config: recordConfig({
            layout: 'kanban',
            kanban: { lane: 'secretTier' },
          }),
        },
      ],
    };
    const sensEngine = new ViewEngine({
      resources: [
        {
          definition: sensitiveDef,
          source: memorySource([
            {
              id: '1',
              status: 'NEW',
              warehouse: 'W1',
              amount: 10,
              createdAt: '2026-01-01T00:00:00Z',
              secretTier: 'GOLD',
            },
            {
              id: '2',
              status: 'PAID',
              warehouse: 'W1',
              amount: 20,
              createdAt: '2026-01-02T00:00:00Z',
              secretTier: 'SILVER',
            },
          ]),
        },
      ],
      store: new MemoryViewStore(),
    });
    const sensRt = (await sensEngine.open(
      'system:sensitive-orders:board',
    )) as RecordViewRuntime;
    const sensReg = createViewToolRegistry();
    sensReg.registerSurface({
      kind: 'record',
      targetId: 'sens-kb',
      surfaceRole: 'workbench',
      engine: sensEngine,
      runtime: sensRt,
    });
    const sensQuery = createViewEngineTools({ registry: sensReg }).find(
      t => t.name === 'view_query',
    )!;
    // Reading with no config change on a closed kanban is refused; switching away to table succeeds with paging
    const refusedClosed = (await sensQuery.execute(
      { targetId: 'sens-kb' },
      callCtx(),
    )) as ToolJsonObject;
    expect(refusedClosed.ok).toBe(false);
    const openedTable = (await sensQuery.execute(
      { targetId: 'sens-kb', record: { layout: 'table' } },
      callCtx(),
    )) as ToolJsonObject;
    expect(openedTable.ok).toBe(true);
    expect(openedTable.paging).toMatchObject({ total: 2 });

    // Even when leaving a sensitive kanban fails to query, paging stays null while the kanban result is still on hand
    let failTable = false;
    const failKbBase = memorySource([
      {
        id: '1',
        status: 'NEW',
        warehouse: 'W1',
        amount: 10,
        createdAt: '2026-01-01T00:00:00Z',
        secretTier: 'GOLD',
      },
    ]);
    const failKbEngine = new ViewEngine({
      resources: [
        {
          definition: sensitiveDef,
          source: {
            ...failKbBase,
            paged(req, opts) {
              if (failTable) return Promise.reject(new Error('table failed'));
              return failKbBase.paged!(req, opts);
            },
          },
        },
      ],
      store: new MemoryViewStore(),
    });
    const failKbRt = (await failKbEngine.open(
      'system:sensitive-orders:board',
    )) as RecordViewRuntime;
    failTable = true;
    const failKbReg = createViewToolRegistry();
    failKbReg.registerSurface({
      kind: 'record',
      targetId: 'sens-kb-fail',
      surfaceRole: 'workbench',
      engine: failKbEngine,
      runtime: failKbRt,
    });
    const failKbQuery = createViewEngineTools({ registry: failKbReg }).find(
      t => t.name === 'view_query',
    )!;
    const leftFailed = (await failKbQuery.execute(
      { targetId: 'sens-kb-fail', record: { layout: 'table' } },
      callCtx(),
    )) as ToolJsonObject;
    expect(leftFailed.ok).toBe(true);
    expect(leftFailed.queryStatus).toBe('error');
    expect(leftFailed.rowCount).toBeNull();
    expect(leftFailed.paging).toBeNull();

    engine.dispose();
    failingEngine.dispose();
    sensEngine.dispose();
    failKbEngine.dispose();
    sensEngine.dispose();
  });
});
