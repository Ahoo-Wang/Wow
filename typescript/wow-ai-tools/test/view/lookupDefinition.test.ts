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
import type {
  ToolCallContext,
  ToolJsonObject,
} from '../../src/core/contract.js';
import {
  MemoryViewStore,
  ViewEngine,
  emptyDashboardConfig,
  text,
  type DashboardDefinition,
  type DashboardRuntime,
  type DataViewDefinition,
} from '@ahoo-wang/wow-view-engine';
import type { OptionSource } from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import { createFieldLookupValuesTool } from '../../src/view/lookupValues.js';
import { ordersDefinition } from '../fixtures.js';

function callCtx(extra: Partial<ToolCallContext> = {}): ToolCallContext {
  return {
    signal: new AbortController().signal,
    ...extra,
  };
}

function makeCrmPerformanceDef(): DataViewDefinition {
  return ordersDefinition({
    id: 'crm.customer_order_performance',
    title: 'Customer Order Performance',
    access: {
      scoped: true,
      maskedColumns: ['taxCode'],
      joinMasks: [{ source: 'crm.account', columns: ['creditLimit'] }],
    },
    fields: [
      ...ordersDefinition().fields,
      {
        name: 'sales_owner_id',
        label: 'Sales Owner',
        kind: 'reference',
        remote: 'members',
      },
      {
        name: 'searchOnlyOwnerId',
        label: 'Search Only Owner',
        kind: 'reference',
        remote: 'search-only-members',
      },
      {
        name: 'unwiredOwnerId',
        label: 'Unwired Owner',
        kind: 'reference',
        remote: 'missing-remote',
      },
      {
        name: 'tier',
        label: 'Customer Tier',
        kind: 'enum',
        options: [
          { value: 'VIP', label: text('tier.vip') },
          { value: 'STD', label: 'Standard Account' },
        ],
      },
      {
        name: 'ssn',
        label: 'SSN',
        kind: 'string',
        sensitivity: { level: 'pii', comparable: false },
      },
      {
        name: 'taxCode',
        label: 'Tax Code',
        kind: 'string',
        options: [{ value: 'T1', label: 'Tier 1' }],
      },
      {
        name: 'creditLimit',
        label: 'Credit Limit',
        kind: 'string',
        options: [{ value: 'HIGH', label: 'High' }],
      },
    ],
  });
}

function makeMemberOptionSource(): OptionSource {
  // Include extra runtime properties to verify remote_options strips them (#10472).
  const members = [
    { value: 'm1', label: 'Alice Chen', group: 'East', disabled: false },
    { value: 'm2', label: 'Bob Li', group: 'West', disabled: false },
    { value: 'm3', label: 'Carol Wu', group: 'North', disabled: true },
  ] as unknown as Array<{ value: string; label: string }>;
  return {
    search: ({ query }) =>
      Promise.resolve({
        items: members.filter(m =>
          m.label.toLowerCase().includes(query.toLowerCase()),
        ),
        nextCursor: null,
      }),
    resolve: ids =>
      Promise.resolve(
        ids.flatMap(id => {
          const hit = members.find(m => m.value === id);
          return hit ? [{ value: hit.value, label: hit.label }] : [];
        }),
      ),
  };
}

function makeDashboardDef(
  id: string,
  panels: ReturnType<typeof emptyDashboardConfig>['panels'] = [],
): DashboardDefinition {
  const base = emptyDashboardConfig();
  return {
    id,
    title: 'Sales Dashboard',
    kind: 'dashboard',
    views: [{ id: 'main', title: 'Main', config: { ...base, panels } }],
  };
}

describe('field_lookup_values definitionId support and dashboard not_found hints', () => {
  it('exposes definitionId and source="definition" in the tool parameter schema', () => {
    const registry = createViewToolRegistry();
    const tools = createViewEngineTools({ registry, profile: 'readonly' });
    const lookup = tools.find(t => t.name === 'field_lookup_values')!;
    const props = lookup.parameters.properties as Record<
      string,
      Record<string, unknown>
    >;
    expect(props.definitionId?.type).toBe('string');
    expect(props.source?.enum).toContain('definition');
    expect(lookup.description).toContain('definitionId');
  });

  it('resolves IDs, paginates remote options, lists static options, and guards sensitive/masked fields by definitionId while on a dashboard', async () => {
    const perfDef = makeCrmPerformanceDef();
    const boardDef = makeDashboardDef('sales-dashboard');
    const memberSource = makeMemberOptionSource();
    const searchOnlySource = {
      search: () =>
        Promise.resolve({
          items: [{ value: 's1', label: 'Search Only Member' }],
          nextCursor: null,
        }),
    } as unknown as OptionSource;

    const engine = new ViewEngine({
      resources: [
        { definition: perfDef, source: memorySource([]) },
        { definition: boardDef },
      ],
      store: new MemoryViewStore(),
      optionSource: key => {
        if (key === 'members') return memberSource;
        if (key === 'search-only-members') return searchOnlySource;
        throw new Error(`No optionSource for ${key}`);
      },
      text: key => (key === 'tier.vip' ? 'VIP Partner' : undefined),
    });

    const dashRt = (await engine.open(
      'system:sales-dashboard:main',
    )) as DashboardRuntime;
    dashRt.setBuilding(true);
    dashRt.addFilter({ label: 'Period', type: 'date' });
    dashRt.setBuilding(false);

    vi.spyOn(dashRt.labels, 'label').mockImplementation((remote, id) => {
      if (remote === 'members' && id === 'm-cached') {
        return {
          status: 'resolved',
          option: { value: 'm-cached', label: text('tier.vip') },
        };
      }
      return { status: 'unresolved' };
    });

    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'dashboard',
      targetId: 'sales-dashboard-page',
      surfaceRole: 'workbench',
      engine,
      runtime: dashRt,
    });

    const lookup = createFieldLookupValuesTool({ registry });

    // 1. resolve_ids on a registered DataViewDefinition while mounted on /sales-dashboard (auto source)
    const resolved = (await lookup.execute(
      {
        definitionId: 'crm.customer_order_performance',
        field: 'sales_owner_id',
        mode: 'resolve_ids',
        ids: ['m1', 'm-cached', 'm-unknown'],
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(resolved.ok).toBe(true);
    expect(resolved.source).toBe('definition');
    expect(resolved.definitionId).toBe('crm.customer_order_performance');
    expect(resolved.mode).toBe('resolve_ids');
    expect(resolved.items).toEqual([
      { id: 'm1', label: 'Alice Chen' },
      { id: 'm-cached', label: 'VIP Partner' },
      { id: 'm-unknown', label: 'm-unknown' },
    ]);

    // 2. resolve_ids with explicit source="definition" on search-only remote source
    const searchOnlyResolved = (await lookup.execute(
      {
        source: 'definition',
        definitionId: 'crm.customer_order_performance',
        field: 'searchOnlyOwnerId',
        mode: 'resolve_ids',
        ids: ['s-miss'],
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(searchOnlyResolved.ok).toBe(true);
    expect(searchOnlyResolved.source).toBe('definition');
    expect(searchOnlyResolved.items).toEqual([
      { id: 's-miss', label: 's-miss' },
    ]);

    // 3. resolve_ids on static enum options with localized label + unknown fallback
    const enumResolved = (await lookup.execute(
      {
        definitionId: 'crm.customer_order_performance',
        field: 'tier',
        mode: 'resolve_ids',
        ids: ['VIP', 'UNKNOWN'],
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(enumResolved.ok).toBe(true);
    expect(enumResolved.source).toBe('definition');
    expect(enumResolved.definitionId).toBe('crm.customer_order_performance');
    expect(enumResolved.items).toEqual([
      { id: 'VIP', label: 'VIP Partner' },
      { id: 'UNKNOWN', label: 'UNKNOWN' },
    ]);

    // 4. Remote search with cursor pagination
    const page1 = (await lookup.execute(
      {
        definitionId: 'crm.customer_order_performance',
        field: 'sales_owner_id',
        query: '',
        limit: 2,
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(page1.ok).toBe(true);
    expect(page1.source).toBe('definition');
    expect(page1.definitionId).toBe('crm.customer_order_performance');
    expect(page1.mode).toBe('remote_options');
    expect((page1.items as unknown[]).length).toBe(2);
    expect(typeof page1.nextCursor).toBe('string');

    const page2 = (await lookup.execute(
      {
        definitionId: 'crm.customer_order_performance',
        field: 'sales_owner_id',
        query: '',
        cursor: String(page1.nextCursor),
        limit: 2,
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(page2.ok).toBe(true);
    expect(page2.items).toEqual([{ value: 'm3', label: 'Carol Wu' }]);
    expect(page2.nextCursor).toBeNull();

    // 5. Static options lookup via auto and remote_options modes
    const staticOpts = (await lookup.execute(
      {
        definitionId: 'crm.customer_order_performance',
        field: 'tier',
        query: 'partner',
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(staticOpts.ok).toBe(true);
    expect(staticOpts.source).toBe('definition');
    expect(staticOpts.definitionId).toBe('crm.customer_order_performance');
    expect(staticOpts.mode).toBe('static_options');
    expect(staticOpts.items).toEqual([{ value: 'VIP', label: 'VIP Partner' }]);

    // 6. Sensitive field, maskedColumns field, and joinMasks field are all forbidden
    for (const blockedField of ['ssn', 'taxCode', 'creditLimit']) {
      const blocked = (await lookup.execute(
        {
          definitionId: 'crm.customer_order_performance',
          field: blockedField,
        },
        callCtx(),
      )) as ToolJsonObject;
      expect(blocked.ok).toBe(false);
      expect(blocked.code).toBe('forbidden');
    }

    // 7. Unknown field returns not_found with closest availableFields hint
    const unknownField = (await lookup.execute(
      {
        definitionId: 'crm.customer_order_performance',
        field: 'sales_owner',
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(unknownField.ok).toBe(false);
    expect(unknownField.code).toBe('not_found');
    expect(unknownField.availableFields).toContain('sales_owner_id');
    expect(String(unknownField.hint)).toContain('sales_owner_id');

    // 8. Unsupported modes on definition lookup give actionable hints
    const refAsCandidates = (await lookup.execute(
      {
        definitionId: 'crm.customer_order_performance',
        field: 'sales_owner_id',
        mode: 'value_candidates',
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(refAsCandidates.ok).toBe(false);
    expect(refAsCandidates.code).toBe('unsupported');
    expect(String(refAsCandidates.hint)).toContain('remote_options');

    const plainField = (await lookup.execute(
      {
        definitionId: 'crm.customer_order_performance',
        field: 'amount',
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(plainField.ok).toBe(false);
    expect(plainField.code).toBe('unsupported');
    expect(String(plainField.hint)).toContain('wow_aggregate');

    const unwired = (await lookup.execute(
      {
        definitionId: 'crm.customer_order_performance',
        field: 'unwiredOwnerId',
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(unwired.ok).toBe(false);
    expect(unwired.code).toBe('unsupported');

    engine.dispose();
  });

  it('resolves ViewEngine via hostContext, fallback surface list, handles missing/dashboard definitions, and enforces maxOutputBytes', async () => {
    const emptyRegistry = createViewToolRegistry();
    const emptyLookup = createFieldLookupValuesTool({
      registry: emptyRegistry,
    });

    // Missing definitionId when source="definition" (and whitespace-only)
    const missingDefId = (await emptyLookup.execute(
      { source: 'definition', definitionId: '   ', field: 'status' },
      callCtx(),
    )) as ToolJsonObject;
    expect(missingDefId.ok).toBe(false);
    expect(missingDefId.code).toBe('invalid_arguments');

    // No ViewEngine registered anywhere
    const noEngine = (await emptyLookup.execute(
      { definitionId: 'orders', field: 'status' },
      callCtx(),
    )) as ToolJsonObject;
    expect(noEngine.ok).toBe(false);
    expect(noEngine.code).toBe('not_found');
    expect(String(noEngine.message)).toContain('ViewEngine');

    // Dashboard-only engine (0 data definitions registered)
    const dashOnlyEngine = new ViewEngine({
      resources: [{ definition: makeDashboardDef('only-board') }],
      store: new MemoryViewStore(),
    });
    const dashOnlyRegistry = createViewToolRegistry();
    dashOnlyRegistry.setHostContext({ engine: dashOnlyEngine });
    const dashOnlyLookup = createFieldLookupValuesTool({
      registry: dashOnlyRegistry,
    });

    const dashTargetNoData = (await dashOnlyLookup.execute(
      { definitionId: 'only-board', field: 'status' },
      callCtx(),
    )) as ToolJsonObject;
    expect(dashTargetNoData.ok).toBe(false);
    expect(dashTargetNoData.code).toBe('not_found');
    expect(dashTargetNoData.availableDefinitionIds).toEqual([]);
    expect(String(dashTargetNoData.hint)).toContain('dashboard_filter');

    const unknownNoData = (await dashOnlyLookup.execute(
      { definitionId: 'missing-def', field: 'status' },
      callCtx(),
    )) as ToolJsonObject;
    expect(unknownNoData.ok).toBe(false);
    expect(unknownNoData.code).toBe('not_found');
    expect(String(unknownNoData.hint)).toContain('No data view definitions');
    dashOnlyEngine.dispose();

    // Engine with > 20 data definitions + 1 dashboard definition: verifies bounding to 20 and closest ranking
    const manyResources = Array.from({ length: 24 }, (_, idx) => ({
      definition: ordersDefinition({
        id: idx === 22 ? 'crm.customer_orders' : `dataset_${idx}`,
        title: `Dataset ${idx}`,
        ...(idx === 22
          ? {
              fields: [
                ...ordersDefinition().fields,
                {
                  name: 'tier',
                  label: 'Tier',
                  kind: 'enum',
                  options: Array.from({ length: 12 }, (_, optIdx) => ({
                    value: `TIER_${optIdx}`,
                    label: `Customer Segment Level ${optIdx} Description`,
                  })),
                },
              ],
            }
          : {}),
      }),
      source: memorySource([]),
    }));
    const manyEngine = new ViewEngine({
      resources: [
        ...manyResources,
        { definition: makeDashboardDef('exec-board') },
      ],
      store: new MemoryViewStore(),
      optionSource: () => makeMemberOptionSource(),
    });
    const hostRegistry = createViewToolRegistry();
    hostRegistry.setHostContext({ engine: manyEngine });
    const hostLookup = createFieldLookupValuesTool({
      registry: hostRegistry,
      maxOutputBytes: 220,
    });

    // Works with zero mounted surfaces (hostContext.engine only) & enforces maxOutputBytes
    const hostRes = (await hostLookup.execute(
      { definitionId: 'crm.customer_orders', field: 'tier' },
      callCtx(),
    )) as ToolJsonObject;
    expect(hostRes.ok).toBe(true);
    expect(hostRes.source).toBe('definition');
    expect(hostRes.definitionId).toBe('crm.customer_orders');
    expect(hostRes.mode).toBe('static_options');
    expect(hostRes.outputTruncated).toBe(true);

    // Missing definitionId returns bounded (<= 20) availableDefinitionIds ranked closest first
    const unknownDef = (await hostLookup.execute(
      { definitionId: 'customer_order', field: 'status' },
      callCtx(),
    )) as ToolJsonObject;
    expect(unknownDef.ok).toBe(false);
    expect(unknownDef.code).toBe('not_found');
    const available = unknownDef.availableDefinitionIds as string[];
    expect(available.length).toBeLessThanOrEqual(20);
    expect(available[0]).toBe('crm.customer_orders');
    expect(String(unknownDef.hint)).toContain('crm.customer_orders');

    // Passing a dashboard definitionId returns not_found with data definitions + dashboard hint
    const dashAsDef = (await hostLookup.execute(
      { definitionId: 'exec-board', field: 'status' },
      callCtx(),
    )) as ToolJsonObject;
    expect(dashAsDef.ok).toBe(false);
    expect(dashAsDef.code).toBe('not_found');
    expect(String(dashAsDef.message)).toContain('dashboard definition');
    expect(String(dashAsDef.hint)).toContain('dashboard_filter');

    // Engine fallback when hostContext.engine is unset and two surfaces are ambiguous
    const rt1 = await manyEngine.open('system:dataset_0:all');
    const rt2 = await manyEngine.open('system:dataset_1:all');
    if (rt1.kind !== 'record' || rt2.kind !== 'record') {
      throw new Error('expected record');
    }
    const ambiguousRegistry = createViewToolRegistry();
    ambiguousRegistry.registerSurface({
      kind: 'record',
      targetId: 'wb-a',
      surfaceRole: 'workbench',
      engine: manyEngine,
      runtime: rt1,
    });
    ambiguousRegistry.registerSurface({
      kind: 'record',
      targetId: 'wb-b',
      surfaceRole: 'workbench',
      engine: manyEngine,
      runtime: rt2,
    });
    const ambiguousLookup = createFieldLookupValuesTool({
      registry: ambiguousRegistry,
    });
    const fromFallbackEngine = (await ambiguousLookup.execute(
      { definitionId: 'crm.customer_orders', field: 'tier' },
      callCtx(),
    )) as ToolJsonObject;
    expect(fromFallbackEngine.ok).toBe(true);
    expect(fromFallbackEngine.source).toBe('definition');
    expect(fromFallbackEngine.definitionId).toBe('crm.customer_orders');

    manyEngine.dispose();
  });

  it('enhances dashboard filter not_found hints with matching panelIds, matching definitionIds, and catalog_discover guidance', async () => {
    const ordersDef = ordersDefinition({
      id: 'orders',
      fields: [
        ...ordersDefinition().fields,
        {
          name: 'panel_owner_id',
          label: 'Panel Owner',
          kind: 'reference',
          remote: 'members',
        },
      ],
    });
    const perfDef = makeCrmPerformanceDef();
    const perfCopyDef = ordersDefinition({
      id: 'crm.sales_pipeline',
      fields: [
        ...ordersDefinition().fields,
        {
          name: 'sales_owner_id',
          label: 'Sales Owner',
          kind: 'reference',
          remote: 'members',
        },
      ],
    });

    const boardWithPanels = makeDashboardDef('sales-board', [
      {
        id: 'p-orders-1',
        kind: 'view',
        instanceId: 'system:orders:all',
        bindings: [],
        layout: { x: 0, y: 0, w: 12, h: 6 },
      },
      {
        id: 'p-orders-2',
        kind: 'view',
        instanceId: 'system:orders:all',
        bindings: [],
        layout: { x: 12, y: 0, w: 12, h: 6 },
      },
    ]);
    const boardNoFilters = makeDashboardDef('blank-board', [
      {
        id: 'p-only',
        kind: 'view',
        instanceId: 'system:orders:all',
        bindings: [],
        layout: { x: 0, y: 0, w: 12, h: 6 },
      },
    ]);

    const engine = new ViewEngine({
      resources: [
        { definition: ordersDef, source: memorySource([]) },
        { definition: perfDef, source: memorySource([]) },
        { definition: perfCopyDef, source: memorySource([]) },
        { definition: boardWithPanels },
        { definition: boardNoFilters },
      ],
      store: new MemoryViewStore(),
      optionSource: () => makeMemberOptionSource(),
    });

    const dashRt = (await engine.open(
      'system:sales-board:main',
    )) as DashboardRuntime;
    dashRt.setBuilding(true);
    dashRt.addFilter({ label: 'Period', type: 'date' });
    dashRt.setBuilding(false);

    const blankDashRt = (await engine.open(
      'system:blank-board:main',
    )) as DashboardRuntime;

    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'dashboard',
      targetId: 'dash-with-filters',
      surfaceRole: 'workbench',
      engine,
      runtime: dashRt,
    });
    registry.registerSurface({
      kind: 'dashboard',
      targetId: 'dash-no-filters',
      surfaceRole: 'embed',
      engine,
      runtime: blankDashRt,
    });

    const lookup = createFieldLookupValuesTool({ registry });

    // 1. Field exists on multiple loaded panels -> mentions primary panelId, definitionId, and other matching panels
    const panelMatch = (await lookup.execute(
      { targetId: 'dash-with-filters', field: 'panel_owner_id' },
      callCtx(),
    )) as ToolJsonObject;
    expect(panelMatch.ok).toBe(false);
    expect(panelMatch.code).toBe('not_found');
    expect(panelMatch.matchingPanels).toEqual([
      { panelId: 'p-orders-1', definitionId: 'orders' },
      { panelId: 'p-orders-2', definitionId: 'orders' },
    ]);
    expect(String(panelMatch.hint)).toContain('panelId: "p-orders-1"');
    expect(String(panelMatch.hint)).toContain('definitionId: "orders"');
    expect(String(panelMatch.hint)).toContain('p-orders-2');

    // 2. Field not on any panel, exists on 2 registered definitions -> suggests definitionId + also defined in
    const defMatchMulti = (await lookup.execute(
      { targetId: 'dash-with-filters', field: 'sales_owner_id' },
      callCtx(),
    )) as ToolJsonObject;
    expect(defMatchMulti.ok).toBe(false);
    expect(defMatchMulti.code).toBe('not_found');
    expect(defMatchMulti.matchingDefinitionIds).toEqual([
      'crm.customer_order_performance',
      'crm.sales_pipeline',
    ]);
    expect(String(defMatchMulti.hint)).toContain(
      'definitionId: "crm.customer_order_performance"',
    );
    expect(String(defMatchMulti.hint)).toContain('crm.sales_pipeline');

    // 3. Field exists on exactly 1 registered definition (not on any panel) -> no "also defined in"
    const defMatchSingle = (await lookup.execute(
      { targetId: 'dash-with-filters', field: 'tier' },
      callCtx(),
    )) as ToolJsonObject;
    expect(defMatchSingle.ok).toBe(false);
    expect(defMatchSingle.matchingDefinitionIds).toEqual([
      'crm.customer_order_performance',
    ]);
    expect(String(defMatchSingle.hint)).toContain(
      'definitionId: "crm.customer_order_performance"',
    );
    expect(String(defMatchSingle.hint)).not.toContain('also defined in');

    // 4. Field matches neither panel nor definition -> mentions panelId / definitionId (from catalog_discover)
    const noMatchWithFilters = (await lookup.execute(
      { targetId: 'dash-with-filters', field: 'totally_unknown_field' },
      callCtx(),
    )) as ToolJsonObject;
    expect(noMatchWithFilters.ok).toBe(false);
    expect(noMatchWithFilters.code).toBe('not_found');
    expect(String(noMatchWithFilters.hint)).toContain('dashboard filters');
    expect(String(noMatchWithFilters.hint)).toContain('definitionId');
    expect(String(noMatchWithFilters.hint)).toContain('catalog_discover');

    // 5. Dashboard with NO global filters: single panel match & no match
    const noFiltersPanelMatch = (await lookup.execute(
      { targetId: 'dash-no-filters', field: 'panel_owner_id' },
      callCtx(),
    )) as ToolJsonObject;
    expect(noFiltersPanelMatch.ok).toBe(false);
    expect(String(noFiltersPanelMatch.hint)).toContain('no global filters');
    expect(String(noFiltersPanelMatch.hint)).toContain('panelId: "p-only"');

    const noFiltersNoMatch = (await lookup.execute(
      { targetId: 'dash-no-filters', field: 'totally_unknown_field' },
      callCtx(),
    )) as ToolJsonObject;
    expect(noFiltersNoMatch.ok).toBe(false);
    expect(String(noFiltersNoMatch.hint)).toContain('no global filters');
    expect(String(noFiltersNoMatch.hint)).toContain('definitionId');

    engine.dispose();
  });
});
