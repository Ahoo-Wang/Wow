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
import { AggregationGroupType } from '@ahoo-wang/wow-client/dsl';
import type {
  ToolCallContext,
  ToolJsonObject,
} from '../../src/core/contract.js';
import {
  MemoryViewStore,
  ViewEngine,
  emptyDashboardConfig,
  type DashboardRuntime,
  type DataViewDefinition,
} from '@ahoo-wang/wow-view-engine';
import type { OptionSource } from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import {
  resolveDashboardFilterLookupModes,
  resolveFieldLookupModes,
} from '../../src/view/lookupModes.js';
import type { FormToolHandle } from '../../src/view/types.js';
import { analysisConfig, ordersDefinition, recordConfig } from '../fixtures.js';

function callCtx(): ToolCallContext {
  return { signal: new AbortController().signal };
}

function makeRichLookupDef(): DataViewDefinition {
  const base = ordersDefinition();
  return ordersDefinition({
    id: 'catalog.orders',
    title: 'Catalog Orders',
    access: {
      scoped: true,
      maskedColumns: ['taxCode'],
      joinMasks: [{ source: 'crm.account', columns: ['creditTier'] }],
    },
    fields: [
      ...base.fields.map(field =>
        field.name === 'status'
          ? {
              ...field,
              kind: 'enum' as const,
              options: [
                { value: 'NEW', label: 'New' },
                { value: 'PAID', label: 'Paid' },
              ],
            }
          : field,
      ),
      {
        name: 'state.skuId.brandName',
        label: 'Brand Name',
        kind: 'string',
      },
      {
        name: 'sales_owner_id',
        label: 'Sales Owner',
        kind: 'reference',
        remote: 'members',
      },
      {
        name: 'unwiredOwnerId',
        label: 'Unwired Owner',
        kind: 'reference',
        remote: 'missing-remote',
      },
      {
        name: 'customerPhone',
        label: 'Customer Phone',
        kind: 'string',
        options: [{ value: 'P1', label: 'Primary' }],
        sensitivity: { level: 'pii', comparable: false },
      },
      {
        name: 'taxCode',
        label: 'Tax Code',
        kind: 'enum',
        options: [{ value: 'T1', label: 'Tier 1' }],
      },
      {
        name: 'creditTier',
        label: 'Credit Tier',
        kind: 'enum',
        options: [{ value: 'A', label: 'Tier A' }],
      },
      {
        name: 'items',
        label: 'Items',
        kind: 'array',
        elements: [{ name: 'sku', label: 'SKU', kind: 'string' }],
      },
    ],
    analysis: {
      ...base.analysis!,
      rootGroups: true,
      fields: [
        ...base.analysis!.fields,
        {
          field: 'status',
          groups: [AggregationGroupType.TERMS],
          functions: [],
        },
        {
          field: 'sales_owner_id',
          groups: [AggregationGroupType.TERMS],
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
      { id: 'all', title: 'All Orders', config: recordConfig() },
      {
        id: 'by-warehouse',
        title: 'By Warehouse',
        config: analysisConfig(),
      },
      {
        id: 'by-items',
        title: 'By Items',
        config: analysisConfig({
          elements: [{ path: 'items' }],
        }),
      },
    ],
  });
}

function makeMemberSource(): OptionSource {
  return {
    search: ({ query }) =>
      Promise.resolve({
        items: [
          { value: 'm1', label: 'Alice Chen' },
          { value: 'm2', label: 'Bob Li' },
        ].filter(item =>
          item.label.toLowerCase().includes(query.toLowerCase()),
        ),
        nextCursor: null,
      }),
    resolve: ids =>
      Promise.resolve(
        ids.map(id => ({ value: id, label: `Member-${String(id)}` })),
      ),
  };
}

describe('lookupModes exposure and accurate field_lookup_values unsupported hints', () => {
  it('resolves exact lookupModes in view_inspect (record, analysis, dashboard) and catalog_discover(view_schema)', async () => {
    const def = makeRichLookupDef();
    const dashDef = {
      id: 'ops-board',
      title: 'Ops Board',
      kind: 'dashboard' as const,
      views: [
        { id: 'main', title: 'Main Board', config: emptyDashboardConfig() },
      ],
    };
    const engine = new ViewEngine({
      resources: [
        {
          definition: def,
          source: memorySource([
            {
              id: '1',
              warehouse: 'CN',
              status: 'NEW',
              amount: 100,
              sales_owner_id: 'm1',
              'state.skuId.brandName': 'Acme',
              items: [{ sku: 'SKU-1' }],
            },
          ]),
        },
        { definition: dashDef },
      ],
      store: new MemoryViewStore(),
      optionSource: key => {
        if (key === 'members') return makeMemberSource();
        throw new Error(`No optionSource for ${key}`);
      },
    });

    expect(engine.definitionIssues('catalog.orders')).toEqual([]);
    const recRt = await engine.open('system:catalog.orders:all');
    if (recRt.kind !== 'record') throw new Error('expected record');
    const anaRt = await engine.open('system:catalog.orders:by-warehouse');
    if (anaRt.kind !== 'analysis') throw new Error('expected analysis');
    const anaItemsRt = await engine.open('system:catalog.orders:by-items');
    if (anaItemsRt.kind !== 'analysis') throw new Error('expected analysis');
    const dashRt = (await engine.open(
      'system:ops-board:main',
    )) as DashboardRuntime;

    dashRt.setBuilding(true);
    const panelId = dashRt.addPanel({
      kind: 'view',
      instanceId: 'system:catalog.orders:all',
      title: 'Orders Panel',
    })!;
    for (let i = 0; i < 20 && !dashRt.panelRuntime(panelId); i += 1) {
      await new Promise(resolve => setTimeout(resolve, 5));
    }
    const remoteFilter = dashRt.addFilter({ label: 'Owner', type: 'id' })!;
    dashRt.bindPanel(remoteFilter, panelId, 'sales_owner_id');
    const candFilter = dashRt.addFilter({ label: 'Warehouse', type: 'text' })!;
    dashRt.bindPanel(candFilter, panelId, 'warehouse');
    const staticFilter = dashRt.addFilter({ label: 'Region', type: 'text' })!;
    dashRt.setFilterOptions(staticFilter, [
      { value: 'APAC', label: 'Asia Pacific' },
    ]);
    const plainFilter = dashRt.addFilter({ label: 'Amount', type: 'number' })!;
    dashRt.setBuilding(false);

    const registry = createViewToolRegistry();
    registry.setHostContext({ engine });
    registry.registerSurface({
      kind: 'record',
      targetId: 'rec-orders',
      surfaceRole: 'workbench',
      engine,
      runtime: recRt,
    });
    registry.registerSurface({
      kind: 'analysis',
      targetId: 'ana-orders',
      surfaceRole: 'embed',
      engine,
      runtime: anaRt,
    });
    registry.registerSurface({
      kind: 'analysis',
      targetId: 'ana-items',
      surfaceRole: 'embed',
      engine,
      runtime: anaItemsRt,
    });
    registry.registerSurface({
      kind: 'dashboard',
      targetId: 'dash-ops',
      surfaceRole: 'embed',
      engine,
      runtime: dashRt,
    });

    const tools = createViewEngineTools({ registry, profile: 'readonly' });
    const inspect = tools.find(t => t.name === 'view_inspect')!;
    const discover = tools.find(t => t.name === 'catalog_discover')!;
    const lookup = tools.find(t => t.name === 'field_lookup_values')!;

    // 1. Direct helper checks (default options, definition source, sensitive/masked, empty options)
    const fieldOf = (name: string) => def.fields.find(f => f.name === name)!;
    expect(resolveFieldLookupModes(fieldOf('status'), def)).toEqual([
      'auto',
      'resolve_ids',
    ]);
    expect(resolveFieldLookupModes(fieldOf('sales_owner_id'), def)).toEqual([]);
    expect(
      resolveFieldLookupModes(fieldOf('warehouse'), def, {
        engine,
        source: 'definition',
      }),
    ).toEqual([]);
    expect(
      resolveFieldLookupModes(
        { name: 'emptyEnum', label: 'Empty', kind: 'enum', options: [] },
        def,
        { runtime: recRt },
      ),
    ).toEqual([]);
    expect(
      resolveFieldLookupModes(fieldOf('customerPhone'), def, {
        runtime: recRt,
      }),
    ).toEqual([]);
    expect(
      resolveFieldLookupModes(fieldOf('taxCode'), def, { runtime: recRt }),
    ).toEqual([]);
    expect(
      resolveFieldLookupModes(fieldOf('creditTier'), def, { runtime: recRt }),
    ).toEqual([]);
    expect(
      resolveDashboardFilterLookupModes(
        {
          name: 'secretFilter',
          label: 'Secret',
          kind: 'string',
          options: [{ value: 'a', label: 'A' }],
          sensitivity: { level: 'secret', comparable: false },
        },
        dashRt,
        engine,
      ),
    ).toEqual([]);

    // 2. Record view_inspect exposes lookupModes ONLY on lookup-capable fields
    const recInspect = (await inspect.execute(
      { targetId: 'rec-orders', include: ['schema'] },
      callCtx(),
    )) as ToolJsonObject;
    const recFields = recInspect.fields as ToolJsonObject[];
    const recByName = new Map(recFields.map(f => [String(f.name), f]));

    expect(recByName.get('sales_owner_id')?.lookupModes).toEqual([
      'remote_options',
      'resolve_ids',
    ]);
    expect(recByName.get('status')?.lookupModes).toEqual([
      'auto',
      'resolve_ids',
    ]);
    expect(recByName.get('warehouse')?.lookupModes).toEqual([
      'value_candidates',
    ]);
    for (const plainName of [
      'state.skuId.brandName',
      'amount',
      'id',
      'unwiredOwnerId',
      'customerPhone',
      'taxCode',
      'creditTier',
    ]) {
      expect('lookupModes' in (recByName.get(plainName) ?? {})).toBe(false);
    }

    // Every advertised lookupMode on record view_inspect must actually succeed when passed to field_lookup_values
    for (const field of recFields) {
      const modes = field.lookupModes as readonly string[] | undefined;
      if (!modes) continue;
      for (const mode of modes) {
        const res = (await lookup.execute(
          {
            targetId: 'rec-orders',
            field: String(field.name),
            mode,
            ...(mode === 'resolve_ids' ? { ids: ['m1'] } : {}),
          },
          callCtx(),
        )) as ToolJsonObject;
        expect(res.ok).toBe(true);
      }
    }

    // 3. Analysis view_inspect exposes lookupModes on root fieldOptions and omits on plain & element fields
    const anaInspect = (await inspect.execute(
      { targetId: 'ana-orders', include: ['schema'] },
      callCtx(),
    )) as ToolJsonObject;
    const anaFieldOpts = anaInspect.fieldOptions as ToolJsonObject[];
    const anaByName = new Map(anaFieldOpts.map(f => [String(f.name), f]));
    expect(anaByName.get('warehouse')?.lookupModes).toEqual([
      'value_candidates',
    ]);
    expect(anaByName.get('status')?.lookupModes).toEqual([
      'auto',
      'resolve_ids',
    ]);
    expect(anaByName.get('sales_owner_id')?.lookupModes).toEqual([
      'remote_options',
      'resolve_ids',
    ]);
    expect('lookupModes' in (anaByName.get('amount') ?? {})).toBe(false);

    const anaItemsInspect = (await inspect.execute(
      { targetId: 'ana-items', include: ['schema'] },
      callCtx(),
    )) as ToolJsonObject;
    const anaItemsOpts = anaItemsInspect.fieldOptions as ToolJsonObject[];
    const skuOpt = anaItemsOpts.find(f => f.name === 'items.sku');
    expect(skuOpt).toBeDefined();
    expect('lookupModes' in (skuOpt ?? {})).toBe(false);

    // 4. Dashboard view_inspect exposes lookupModes on lookup-capable filters and omits on plain filters
    const dashInspect = (await inspect.execute(
      { targetId: 'dash-ops', include: ['panels'] },
      callCtx(),
    )) as ToolJsonObject;
    const dashFilters = dashInspect.filters as ToolJsonObject[];
    const dashByName = new Map(dashFilters.map(f => [String(f.name), f]));
    expect(dashByName.get(remoteFilter)?.lookupModes).toEqual([
      'remote_options',
      'resolve_ids',
    ]);
    expect(dashByName.get(candFilter)?.lookupModes).toEqual([
      'value_candidates',
    ]);
    expect(dashByName.get(staticFilter)?.lookupModes).toEqual([
      'auto',
      'resolve_ids',
    ]);
    expect('lookupModes' in (dashByName.get(plainFilter) ?? {})).toBe(false);

    // 5. catalog_discover(action="view_schema") exposes identical lookupModes
    const schemaOut = (await discover.execute(
      { action: 'view_schema', definitionId: 'catalog.orders' },
      callCtx(),
    )) as ToolJsonObject;
    const schemaFields = schemaOut.fields as ToolJsonObject[];
    const schemaByName = new Map(schemaFields.map(f => [String(f.name), f]));
    expect(schemaByName.get('sales_owner_id')?.lookupModes).toEqual([
      'remote_options',
      'resolve_ids',
    ]);
    expect(schemaByName.get('status')?.lookupModes).toEqual([
      'auto',
      'resolve_ids',
    ]);
    expect(schemaByName.get('warehouse')?.lookupModes).toEqual([
      'value_candidates',
    ]);
    for (const plainName of [
      'state.skuId.brandName',
      'amount',
      'unwiredOwnerId',
      'customerPhone',
      'taxCode',
      'creditTier',
    ]) {
      expect('lookupModes' in (schemaByName.get(plainName) ?? {})).toBe(false);
    }

    engine.dispose();
  });

  it('never suggests unsupported retry modes in field_lookup_values errors across surface, definition, dashboard_filter, and form', async () => {
    const def = makeRichLookupDef();
    const dashDef = {
      id: 'ops-board',
      title: 'Ops Board',
      kind: 'dashboard' as const,
      views: [
        { id: 'main', title: 'Main Board', config: emptyDashboardConfig() },
      ],
    };
    const engine = new ViewEngine({
      resources: [
        {
          definition: def,
          source: memorySource([
            {
              id: '1',
              warehouse: 'CN',
              status: 'NEW',
              amount: 100,
              sales_owner_id: 'm1',
              'state.skuId.brandName': 'Acme',
            },
          ]),
        },
        { definition: dashDef },
      ],
      store: new MemoryViewStore(),
      optionSource: key => {
        if (key === 'members') return makeMemberSource();
        throw new Error(`No optionSource for ${key}`);
      },
    });

    expect(engine.definitionIssues('catalog.orders')).toEqual([]);
    const recRt = await engine.open('system:catalog.orders:all');
    if (recRt.kind !== 'record') throw new Error('expected record');
    const dashRt = (await engine.open(
      'system:ops-board:main',
    )) as DashboardRuntime;
    dashRt.setBuilding(true);
    const panelId = dashRt.addPanel({
      kind: 'view',
      instanceId: 'system:catalog.orders:all',
      title: 'Orders Panel',
    })!;
    for (let i = 0; i < 20 && !dashRt.panelRuntime(panelId); i += 1) {
      await new Promise(resolve => setTimeout(resolve, 5));
    }
    const remoteFilter = dashRt.addFilter({ label: 'Owner', type: 'id' })!;
    dashRt.bindPanel(remoteFilter, panelId, 'sales_owner_id');
    const candFilter = dashRt.addFilter({ label: 'Warehouse', type: 'text' })!;
    dashRt.bindPanel(candFilter, panelId, 'warehouse');
    const plainFilter = dashRt.addFilter({ label: 'Note', type: 'text' })!;
    dashRt.setBuilding(false);

    const formHandle: FormToolHandle = {
      formId: 'plain-form',
      isOpen: () => true,
      snapshot: () => ({
        formId: 'plain-form',
        sessionId: 's1',
        title: 'Plain Form',
        mode: 'create',
        risk: 'safe',
        readOnly: false,
        submitting: false,
        dirty: false,
        dirtyFields: [],
        valid: true,
        submitBlockedReason: null,
        fields: [
          {
            path: 'brandName',
            label: 'Brand Name',
            type: 'string',
            required: false,
            visible: true,
            readOnly: false,
            disabled: false,
          },
        ],
        values: {},
        fieldErrors: {},
        formErrors: [],
      }),
      validate: () => Promise.resolve([]),
      prefill: () => ({
        applied: [],
        skipped: [],
        rejected: [],
        valid: true,
        dirtyFields: [],
        fieldErrors: {},
        formErrors: [],
      }),
    };

    const registry = createViewToolRegistry();
    registry.setHostContext({ engine });
    registry.registerSurface({
      kind: 'record',
      targetId: 'rec-orders',
      surfaceRole: 'workbench',
      engine,
      runtime: recRt,
    });
    registry.registerSurface({
      kind: 'dashboard',
      targetId: 'dash-ops',
      surfaceRole: 'embed',
      engine,
      runtime: dashRt,
    });
    registry.registerForm(formHandle);

    const lookup = createViewEngineTools({
      registry,
      profile: 'readonly',
    }).find(t => t.name === 'field_lookup_values')!;

    // 1. Surface mode="remote_options" on plain text field -> MUST NOT suggest value_candidates or auto
    const plainRemote = (await lookup.execute(
      {
        targetId: 'rec-orders',
        field: 'state.skuId.brandName',
        mode: 'remote_options',
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(plainRemote.ok).toBe(false);
    expect(plainRemote.code).toBe('unsupported');
    expect(String(plainRemote.hint)).toContain('plain/non-lookup field');
    expect(String(plainRemote.hint)).toContain(
      'instead of calling field_lookup_values',
    );
    expect(String(plainRemote.hint)).not.toContain('Retry with mode:');

    // 2. Surface mode="remote_options" on value_candidates-capable field -> DOES suggest value_candidates, and retrying succeeds
    const candRemote = (await lookup.execute(
      { targetId: 'rec-orders', field: 'warehouse', mode: 'remote_options' },
      callCtx(),
    )) as ToolJsonObject;
    expect(candRemote.ok).toBe(false);
    expect(candRemote.code).toBe('unsupported');
    expect(String(candRemote.hint)).toContain(
      'Retry with mode: "value_candidates"',
    );
    const candRetry = (await lookup.execute(
      { targetId: 'rec-orders', field: 'warehouse', mode: 'value_candidates' },
      callCtx(),
    )) as ToolJsonObject;
    expect(candRetry.ok).toBe(true);

    // 3. Surface mode="remote_options" on unwired remote field without candidates -> MUST NOT suggest value_candidates
    const unwiredSurfaceRemote = (await lookup.execute(
      {
        targetId: 'rec-orders',
        field: 'unwiredOwnerId',
        mode: 'remote_options',
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(unwiredSurfaceRemote.ok).toBe(false);
    expect(unwiredSurfaceRemote.code).toBe('unsupported');
    expect(String(unwiredSurfaceRemote.hint)).toContain(
      'instead of retrying field_lookup_values',
    );
    expect(String(unwiredSurfaceRemote.hint)).not.toContain(
      'Try mode: "value_candidates"',
    );

    // 4. Surface mode="remote_options" on unwired remote field WITH mocked valueCandidates -> DOES suggest value_candidates
    const vcSpy = vi.spyOn(recRt, 'valueCandidates').mockImplementation(name =>
      name === 'unwiredOwnerId'
        ? {
            field: 'unwiredOwnerId',
            search: () => Promise.resolve({ complete: true, values: [] }),
          }
        : null,
    );
    const unwiredWithCand = (await lookup.execute(
      {
        targetId: 'rec-orders',
        field: 'unwiredOwnerId',
        mode: 'remote_options',
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(unwiredWithCand.code).toBe('unsupported');
    expect(String(unwiredWithCand.hint)).toContain(
      'Try mode: "value_candidates"',
    );
    vcSpy.mockRestore();

    // 5. Surface mode="value_candidates" on wired remote field -> suggests remote_options/auto/resolve_ids
    const wiredAsCandSurface = (await lookup.execute(
      {
        targetId: 'rec-orders',
        field: 'sales_owner_id',
        mode: 'value_candidates',
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(wiredAsCandSurface.code).toBe('unsupported');
    expect(String(wiredAsCandSurface.hint)).toContain(
      'retry with mode: "remote_options", "auto", or "resolve_ids"',
    );

    // 6. Surface mode="value_candidates" on unwired remote field -> does NOT suggest remote_options
    const unwiredAsCandSurface = (await lookup.execute(
      {
        targetId: 'rec-orders',
        field: 'unwiredOwnerId',
        mode: 'value_candidates',
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(unwiredAsCandSurface.code).toBe('unsupported');
    expect(String(unwiredAsCandSurface.hint)).toContain(
      'no OptionSource is wired',
    );
    expect(String(unwiredAsCandSurface.hint)).not.toContain('retry with mode:');

    // 7. Surface mode="auto" & "value_candidates" on plain text field -> plain/non-lookup hint
    const plainAutoSurface = (await lookup.execute(
      { targetId: 'rec-orders', field: 'state.skuId.brandName', mode: 'auto' },
      callCtx(),
    )) as ToolJsonObject;
    expect(plainAutoSurface.code).toBe('unsupported');
    expect(String(plainAutoSurface.hint)).toContain('plain/non-lookup field');
    expect(String(plainAutoSurface.hint)).not.toContain('Retry with mode:');

    // 8. Definition lookup: remote_options on plain field, groupable field, and unwired remote
    const defPlainRemote = (await lookup.execute(
      {
        definitionId: 'catalog.orders',
        field: 'state.skuId.brandName',
        mode: 'remote_options',
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(defPlainRemote.code).toBe('unsupported');
    expect(String(defPlainRemote.hint)).toContain('plain/non-lookup field');
    expect(String(defPlainRemote.hint)).toContain('wow_aggregate');
    expect(String(defPlainRemote.hint)).not.toContain('Retry with mode:');

    const defWarehouseRemote = (await lookup.execute(
      {
        definitionId: 'catalog.orders',
        field: 'warehouse',
        mode: 'remote_options',
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(defWarehouseRemote.code).toBe('unsupported');
    expect(String(defWarehouseRemote.hint)).toContain(
      'value_candidates requires a mounted view surface',
    );
    expect(String(defWarehouseRemote.hint)).not.toContain('Retry with mode:');

    const defUnwiredRemote = (await lookup.execute(
      {
        definitionId: 'catalog.orders',
        field: 'unwiredOwnerId',
        mode: 'remote_options',
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(defUnwiredRemote.code).toBe('unsupported');
    expect(String(defUnwiredRemote.hint)).toContain('wow_aggregate');
    expect(String(defUnwiredRemote.hint)).not.toContain(
      'Try mode: "value_candidates"',
    );

    // 9. Definition lookup: value_candidates on wired remote, unwired remote, groupable field, and plain field
    const defWiredCand = (await lookup.execute(
      {
        definitionId: 'catalog.orders',
        field: 'sales_owner_id',
        mode: 'value_candidates',
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(defWiredCand.code).toBe('unsupported');
    expect(String(defWiredCand.hint)).toContain(
      'retry with mode: "remote_options", "auto", or "resolve_ids"',
    );

    const defUnwiredCand = (await lookup.execute(
      {
        definitionId: 'catalog.orders',
        field: 'unwiredOwnerId',
        mode: 'value_candidates',
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(defUnwiredCand.code).toBe('unsupported');
    expect(String(defUnwiredCand.hint)).toContain('no OptionSource is wired');
    expect(String(defUnwiredCand.hint)).not.toContain('retry with mode:');

    const defWarehouseCand = (await lookup.execute(
      {
        definitionId: 'catalog.orders',
        field: 'warehouse',
        mode: 'value_candidates',
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(defWarehouseCand.code).toBe('unsupported');
    expect(String(defWarehouseCand.hint)).toContain(
      'value_candidates requires a mounted view surface',
    );

    // 10. Dashboard filter unsupported hints: remote_options vs value_candidates vs auto
    const dashRemoteAsCand = (await lookup.execute(
      {
        targetId: 'dash-ops',
        source: 'dashboard_filter',
        field: remoteFilter,
        mode: 'value_candidates',
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(dashRemoteAsCand.code).toBe('unsupported');
    expect(String(dashRemoteAsCand.hint)).toContain(
      'retry with mode: "remote_options", "auto", or "resolve_ids"',
    );

    const dashPlainAsCand = (await lookup.execute(
      {
        targetId: 'dash-ops',
        source: 'dashboard_filter',
        field: plainFilter,
        mode: 'value_candidates',
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(dashPlainAsCand.code).toBe('unsupported');
    expect(String(dashPlainAsCand.hint)).toContain('plain/non-lookup filter');
    expect(String(dashPlainAsCand.hint)).toContain(
      'dashboard_control(action: "set_filter")',
    );
    expect(String(dashPlainAsCand.hint)).not.toContain('set_filters');
    expect(String(dashPlainAsCand.hint)).not.toContain('Retry with mode:');

    const dashCandAsRemote = (await lookup.execute(
      {
        targetId: 'dash-ops',
        source: 'dashboard_filter',
        field: candFilter,
        mode: 'remote_options',
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(dashCandAsRemote.code).toBe('unsupported');
    expect(String(dashCandAsRemote.hint)).toContain(
      'Retry with mode: "value_candidates" or "auto"',
    );
    expect(String(dashCandAsRemote.hint)).toContain(
      'dashboard_control(action: "set_filter")',
    );
    expect(String(dashCandAsRemote.hint)).not.toContain('set_filters');

    const dashPlainAsRemote = (await lookup.execute(
      {
        targetId: 'dash-ops',
        source: 'dashboard_filter',
        field: plainFilter,
        mode: 'remote_options',
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(dashPlainAsRemote.code).toBe('unsupported');
    expect(String(dashPlainAsRemote.hint)).toContain('plain/non-lookup filter');
    expect(String(dashPlainAsRemote.hint)).toContain(
      'dashboard_control(action: "set_filter")',
    );
    expect(String(dashPlainAsRemote.hint)).not.toContain('set_filters');
    expect(String(dashPlainAsRemote.hint)).not.toContain('value_candidates"');

    const dashPlainAuto = (await lookup.execute(
      {
        targetId: 'dash-ops',
        source: 'dashboard_filter',
        field: plainFilter,
        mode: 'auto',
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(dashPlainAuto.code).toBe('unsupported');
    expect(String(dashPlainAuto.hint)).toContain('plain/non-lookup filter');
    expect(String(dashPlainAuto.hint)).toContain(
      'dashboard_control(action: "set_filter")',
    );
    expect(String(dashPlainAuto.hint)).not.toContain('set_filters');

    // 11. Form unsupported hint
    const formPlain = (await lookup.execute(
      { source: 'form', formId: 'plain-form', field: 'brandName' },
      callCtx(),
    )) as ToolJsonObject;
    expect(formPlain.code).toBe('unsupported');
    expect(String(formPlain.hint)).toContain('plain/non-lookup field');
    expect(String(formPlain.hint)).toContain('form_prefill');

    engine.dispose();
  });
});
