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
  AggregationDatePart,
  AggregationDateUnit,
  AggregationGroupType,
} from '@ahoo-wang/wow-client/dsl';
import type {
  ToolCallContext,
  ToolJsonObject,
} from '../../src/core/contract.js';
import {
  MemoryViewStore,
  ViewEngine,
  emptyDashboardConfig,
} from '@ahoo-wang/wow-view-engine';
import type {
  AnalysisViewConfig,
  DashboardDefinition,
  DataViewDefinition,
} from '@ahoo-wang/wow-view-engine';
import type {
  AnalysisViewRuntime,
  DashboardRuntime,
  RecordViewRuntime,
} from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import { waitForRuntimeQueryOutcome } from '../../src/view/wait.js';
import { analysisConfig, ordersDefinition, recordConfig } from '../fixtures.js';

function callCtx(aborted = false): ToolCallContext {
  const controller = new AbortController();
  if (aborted) controller.abort();
  return { signal: controller.signal };
}

function makeRichOrdersDef(
  overrides: Partial<DataViewDefinition> = {},
): DataViewDefinition {
  return ordersDefinition({
    fields: [
      ...ordersDefinition().fields,
      {
        name: 'customerId',
        label: 'Customer',
        kind: 'reference',
        remote: 'customers',
        reference: { contextName: 'crm', aggregateName: 'customer' },
      },
      { name: 'createdAt', label: 'Created At', kind: 'datetime' },
      { name: 'flag', label: 'Flag', kind: 'boolean' },
      { name: 'meta', label: 'Meta', kind: 'string' },
      {
        name: 'items',
        label: 'Items',
        kind: 'array',
        operators: [],
        elements: [
          { name: 'sku', label: 'SKU', kind: 'string' },
          {
            name: 'subItems',
            label: 'SubItems',
            kind: 'array',
            elements: [{ name: 'tag', label: 'Tag', kind: 'string' }],
          },
        ],
      },
    ],
    analysis: {
      count: true,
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
          field: 'customerId',
          groups: [AggregationGroupType.TERMS],
          functions: [],
        },
        {
          field: 'createdAt',
          groups: [
            AggregationGroupType.DATE_HISTOGRAM,
            AggregationGroupType.DATE_PART,
          ],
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
      {
        id: 'all',
        title: 'All orders',
        config: recordConfig({
          table: {
            columns: [
              { field: 'id' },
              { field: 'warehouse' },
              { field: 'flag' },
              { field: 'meta' },
              { field: 'amount' },
            ],
          },
        }),
      },
      { id: 'by-wh', title: 'By WH', config: analysisConfig() },
    ],
    ...overrides,
  });
}

describe('view_explore coverage (exploreView, exploreDrill, exploreExport)', () => {
  it('handles navigation via explore.navigate (view & dashboard with/without tabId), switchView (ok, dirty, refused), router without surface, and error guards', async () => {
    const def = makeRichOrdersDef();
    const engine = new ViewEngine({
      resources: [
        {
          definition: def,
          source: memorySource([
            {
              id: 'o1',
              warehouse: 'WH-A',
              status: 'NEW',
              amount: 10,
              flag: true,
              meta: { k: 1 },
            },
          ]),
        },
      ],
      store: new MemoryViewStore(),
    });
    const registry = createViewToolRegistry();
    const tools = createViewEngineTools({ registry });
    const explore = tools.find(t => t.name === 'view_explore')!;

    // non-string action -> invalid_arguments with valid actions hint; valid action with no surface -> not_found
    const nonStringAction = (await explore.execute(
      { action: 123 as unknown as string },
      callCtx(),
    )) as ToolJsonObject;
    expect(nonStringAction.ok).toBe(false);
    expect(nonStringAction.code).toBe('invalid_arguments');
    expect(String(nonStringAction.hint)).toContain('drill_records');
    const noSurfaceBack = (await explore.execute(
      { action: 'back' },
      callCtx(),
    )) as ToolJsonObject;
    expect(noSurfaceBack.ok).toBe(false);
    expect(noSurfaceBack.code).toBe('not_found');

    // open_ad_hoc with no surface and no host engine -> not_found
    const noEngine = (await explore.execute(
      {
        action: 'open_ad_hoc',
        targetDefinitionId: 'orders',
        adHoc: {
          kind: 'record',
          config: recordConfig() as unknown as ToolJsonObject,
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(noEngine.ok).toBe(false);
    expect(noEngine.code).toBe('not_found');

    // open_ad_hoc with host engine, no active surface, no targetDefinitionId -> invalid_arguments
    registry.setHostContext({ engine });
    const noDefId = (await explore.execute(
      {
        action: 'open_ad_hoc',
        adHoc: {
          kind: 'record',
          config: recordConfig() as unknown as ToolJsonObject,
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(noDefId.ok).toBe(false);
    expect(noDefId.code).toBe('invalid_arguments');

    // navigate with no surface and host router
    const go = vi.fn();
    registry.setHostContext({
      engine,
      router: {
        location: { pathname: '/', search: '', state: null },
        go,
        href: path => path,
      },
    });
    const routerNav = (await explore.execute(
      { action: 'navigate', navigation: { path: '/orders/all' } },
      callCtx(),
    )) as ToolJsonObject;
    expect(routerNav.ok).toBe(true);
    expect(go).toHaveBeenCalledWith('/orders/all');

    // navigate with no surface and no router -> unsupported
    registry.setHostContext({ engine });
    const unsupportedNav = (await explore.execute(
      { action: 'navigate', navigation: { instanceId: 'v1' } },
      callCtx(),
    )) as ToolJsonObject;
    expect(unsupportedNav.ok).toBe(false);
    expect(unsupportedNav.code).toBe('unsupported');

    // Register surface with explore.navigate (no follow)
    const runtime = (await engine.open(
      'system:orders:all',
    )) as RecordViewRuntime;
    const navigate = vi.fn();
    const unregNav = registry.registerSurface({
      kind: 'record',
      targetId: 'rec-nav',
      surfaceRole: 'workbench',
      runtime,
      engine,
      explore: { canBack: false, canReturnToDashboard: false, navigate },
    });

    // navigate to view (instanceId + definitionId)
    const navView = (await explore.execute(
      {
        action: 'open_view',
        navigation: { definitionId: 'orders', instanceId: 'system:orders:all' },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(navView.ok).toBe(true);
    expect(navView.instanceId).toBe('system:orders:all');
    expect(navigate).toHaveBeenCalledWith(
      expect.objectContaining({
        kind: 'view',
        definitionId: 'orders',
        instanceId: 'system:orders:all',
      }),
    );

    // navigate to dashboard with tabId
    const navDashTab = (await explore.execute(
      {
        action: 'navigate',
        navigation: {
          definitionId: 'sales-board',
          dashboardId: 'b1',
          tabId: 'tab-2',
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(navDashTab.ok).toBe(true);
    expect(navDashTab.dashboardId).toBe('b1');
    expect(navigate).toHaveBeenCalledWith(
      expect.objectContaining({
        kind: 'dashboard',
        definitionId: 'sales-board',
        instanceId: 'b1',
        tab: 'tab-2',
      }),
    );

    // navigate to dashboard without tabId
    navigate.mockClear();
    const navDashNoTab = (await explore.execute(
      {
        action: 'navigate',
        navigation: {
          definitionId: 'sales-board',
          dashboardId: 'b2',
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(navDashNoTab.ok).toBe(true);
    expect(navigate).toHaveBeenCalledWith({
      kind: 'dashboard',
      definitionId: 'sales-board',
      instanceId: 'b2',
      filters: { values: {} },
    });

    // open_ad_hoc with showInWorkbench=true and explore.navigate (no follow)
    navigate.mockClear();
    const adHocNav = (await explore.execute(
      {
        action: 'open_ad_hoc',
        adHoc: {
          title: 'AdHoc Table',
          kind: 'record',
          config: recordConfig() as unknown as ToolJsonObject,
          showInWorkbench: true,
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(adHocNav.ok).toBe(true);
    expect(adHocNav.displayedInWorkbench).toBe(true);
    expect(navigate).toHaveBeenCalledWith(
      expect.objectContaining({
        kind: 'unsaved',
        definitionId: 'orders',
        title: 'AdHoc Table',
      }),
    );

    unregNav();

    // Register surface with switchView (ok, dirty, unknown_write, and refused)
    const switchView = vi
      .fn()
      .mockResolvedValueOnce({
        ok: true,
        instanceId: 'v-next',
        title: 'Next View',
      })
      .mockResolvedValueOnce({
        ok: false,
        blockedBy: 'dirty',
        message: 'Unsaved edits present.',
      })
      .mockResolvedValueOnce({
        ok: false,
        blockedBy: 'unknown_write',
        message: 'Current view has a write with an unknown outcome.',
      })
      .mockResolvedValueOnce({
        ok: false,
        message: 'Cannot switch now.',
      });

    const unregSwitch = registry.registerSurface({
      kind: 'record',
      targetId: 'rec-switch',
      surfaceRole: 'workbench',
      runtime,
      engine,
      switchView,
    });

    const swOk = (await explore.execute(
      { action: 'open_view', navigation: { instanceId: 'v-next' } },
      callCtx(),
    )) as ToolJsonObject;
    expect(swOk.ok).toBe(true);
    expect(swOk.title).toBe('Next View');

    const swDirty = (await explore.execute(
      { action: 'open_view', navigation: { instanceId: 'v-next' } },
      callCtx(),
    )) as ToolJsonObject;
    expect(swDirty.ok).toBe(false);
    expect(swDirty.code).toBe('blocked_dirty');
    expect(swDirty.blockedBy).toBe('dirty');

    const swUnknown = (await explore.execute(
      { action: 'open_view', navigation: { instanceId: 'v-next' } },
      callCtx(),
    )) as ToolJsonObject;
    expect(swUnknown.ok).toBe(false);
    expect(swUnknown.code).toBe('refused');
    expect(swUnknown.blockedBy).toBe('unknown_write');
    expect(String(swUnknown.hint)).toContain('unknown outcome');
    expect(String(swUnknown.hint)).toContain('retry');
    expect(String(swUnknown.hint)).toContain('abandon');
    expect(String(swUnknown.hint)).not.toContain('conflict is pending');
    expect(String(swUnknown.hint)).not.toContain('verify instanceId');

    const swRefused = (await explore.execute(
      { action: 'open_view', navigation: { instanceId: 'v-next' } },
      callCtx(),
    )) as ToolJsonObject;
    expect(swRefused.ok).toBe(false);
    expect(swRefused.code).toBe('refused');

    unregSwitch();
    engine.dispose();
  });

  it('covers dashboard panel analysis resolution, CSV cell formatting & empty result guards, ad-hoc validation failure & error query', async () => {
    const def = makeRichOrdersDef();
    const boardDef: DashboardDefinition = {
      id: 'ops-board',
      kind: 'dashboard',
      title: 'Ops Board',
      views: [
        {
          id: 'main',
          title: 'Main',
          config: emptyDashboardConfig(),
        },
      ],
    };

    const failDef = makeRichOrdersDef({
      id: 'failing-orders',
      source: 'failing-orders',
    });

    const engine = new ViewEngine({
      resources: [
        {
          definition: def,
          source: memorySource([
            {
              id: 'o1',
              warehouse: null,
              status: 'NEW',
              amount: 100,
              flag: true,
              meta: { nested: [1, 2] },
            },
            {
              id: 'o2',
              warehouse: 'WH-B',
              status: 'PAID',
              amount: 200,
              flag: false,
              meta: undefined,
            },
          ]),
        },
        {
          definition: failDef,
          source: {
            ...memorySource([]),
            paged: () => Promise.reject(new Error('backend boom')),
            cursor: () => Promise.reject(new Error('backend boom')),
            aggregate: () => Promise.reject(new Error('backend boom')),
          },
        },
        { definition: boardDef },
      ],
      store: new MemoryViewStore(),
    });

    const registry = createViewToolRegistry();
    registry.setHostContext({ engine });
    const tools = createViewEngineTools({ registry });
    const explore = tools.find(t => t.name === 'view_explore')!;

    // Record runtime with NO query result yet -> export_csv returns not_found
    const emptyRec = (await engine.open(
      'system:orders:all',
    )) as RecordViewRuntime;
    const unregEmptyRec = registry.registerSurface({
      kind: 'record',
      targetId: 'empty-rec',
      surfaceRole: 'workbench',
      runtime: emptyRec,
      engine,
    });
    const noRecCsv = (await explore.execute(
      { action: 'export_csv' },
      callCtx(),
    )) as ToolJsonObject;
    expect(noRecCsv.ok).toBe(false);
    expect(noRecCsv.code).toBe('not_found');

    // Run record query to exercise formatCellValue (null, undefined, boolean, object, number, string)
    await emptyRec.apply();
    const recCsv = (await explore.execute(
      { action: 'export_csv', export: { previewLines: 10 } },
      callCtx(),
    )) as ToolJsonObject;
    expect(recCsv.ok).toBe(true);
    const preview = recCsv.preview as string[];
    expect(preview.some(line => line.includes('Yes'))).toBe(true);
    expect(preview.some(line => line.includes('nested'))).toBe(true);
    unregEmptyRec();
    engine.close(emptyRec);

    // Analysis runtime with NO query result yet -> export_csv returns not_found
    const emptyAna = (await engine.open(
      'system:orders:by-wh',
    )) as AnalysisViewRuntime;
    const unregEmptyAna = registry.registerSurface({
      kind: 'analysis',
      targetId: 'empty-ana',
      surfaceRole: 'workbench',
      runtime: emptyAna,
      engine,
    });
    const noAnaCsv = (await explore.execute(
      { action: 'export_csv' },
      callCtx(),
    )) as ToolJsonObject;
    expect(noAnaCsv.ok).toBe(false);
    expect(noAnaCsv.code).toBe('not_found');

    // Run analysis query and export with custom filename
    await waitForRuntimeQueryOutcome(emptyAna, () => emptyAna.apply(), {
      signal: callCtx().signal,
    });
    const anaCsv = (await explore.execute(
      { action: 'export_csv', export: { filename: 'custom-wh.csv' } },
      callCtx(),
    )) as ToolJsonObject;
    expect(anaCsv.ok).toBe(true);
    expect(anaCsv.filename).toBe('custom-wh.csv');
    unregEmptyAna();
    engine.close(emptyAna);

    // Dashboard surface: resolveAnalysisRuntime with analysis panelId, record panelId, and no panelId
    const dash = (await engine.open(
      'system:ops-board:main',
    )) as DashboardRuntime;
    dash.setBuilding(true);
    const pAnalysisId = dash.addPanel({
      kind: 'view',
      instanceId: 'system:orders:by-wh',
      title: 'By WH',
    })!;
    const pRecordId = dash.addPanel({
      kind: 'view',
      instanceId: 'system:orders:all',
      title: 'All Orders',
    })!;
    dash.setBuilding(false);

    const panelFollow = vi.fn();
    const unregDash = registry.registerSurface({
      kind: 'dashboard',
      targetId: 'ops-dash',
      surfaceRole: 'workbench',
      runtime: dash,
      engine,
      explore: {
        canBack: false,
        canReturnToDashboard: false,
        follow: panelFollow,
      },
    });

    await vi.waitFor(() => {
      const a = dash.panelRuntime(pAnalysisId);
      const r = dash.panelRuntime(pRecordId);
      expect(a?.kind).toBe('analysis');
      expect(r?.kind).toBe('record');
    });
    const analysisPanel = dash.panelRuntime(pAnalysisId) as AnalysisViewRuntime;
    await waitForRuntimeQueryOutcome(
      analysisPanel,
      () => analysisPanel.apply(),
      { signal: callCtx().signal },
    );
    const recordPanel = dash.panelRuntime(pRecordId) as RecordViewRuntime;
    await waitForRuntimeQueryOutcome(recordPanel, () => recordPanel.apply(), {
      signal: callCtx().signal,
    });

    // Dashboard export_csv on analysis panel
    const dashAnaCsv = (await explore.execute(
      { action: 'export_csv', panelId: pAnalysisId },
      callCtx(),
    )) as ToolJsonObject;
    expect(dashAnaCsv.ok).toBe(true);
    expect(dashAnaCsv.kind).toBe('analysis');

    // Dashboard export_csv on missing panel -> unsupported
    const dashMissingCsv = (await explore.execute(
      { action: 'export_csv', panelId: 'does-not-exist' },
      callCtx(),
    )) as ToolJsonObject;
    expect(dashMissingCsv.ok).toBe(false);
    expect(dashMissingCsv.code).toBe('unsupported');

    // Drill on dashboard analysis panel -> resolves child analysis runtime
    const dashFocus = (await explore.execute(
      {
        action: 'focus_group',
        panelId: pAnalysisId,
        row: { warehouse: 'WH-B' },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(dashFocus.ok).toBe(true);
    expect(panelFollow).toHaveBeenCalledTimes(1);

    // Drill on dashboard record panel -> child is not analysis -> kind_mismatch
    const dashRecDrill = (await explore.execute(
      {
        action: 'focus_group',
        panelId: pRecordId,
        row: { warehouse: 'WH-B' },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(dashRecDrill.ok).toBe(false);
    expect(dashRecDrill.code).toBe('kind_mismatch');

    // Drill on dashboard without panelId -> kind_mismatch
    const dashNoPanelDrill = (await explore.execute(
      { action: 'focus_group', row: { warehouse: 'WH-B' } },
      callCtx(),
    )) as ToolJsonObject;
    expect(dashNoPanelDrill.ok).toBe(false);
    expect(dashNoPanelDrill.code).toBe('kind_mismatch');

    unregDash();

    // open_ad_hoc validation_failed (invalid field in config)
    const badAdHoc = (await explore.execute(
      {
        action: 'open_ad_hoc',
        targetDefinitionId: 'orders',
        adHoc: {
          kind: 'record',
          config: {
            ...recordConfig(),
            table: { columns: [{ field: 'nonexistent_field_xyz' }] },
          } as unknown as ToolJsonObject,
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(badAdHoc.ok).toBe(false);
    expect(badAdHoc.code).toBe('validation_failed');
    expect(Array.isArray(badAdHoc.issues)).toBe(true);

    // open_ad_hoc headless when query fails -> settled.result is null -> rowCount: 0
    const failedAdHoc = (await explore.execute(
      {
        action: 'open_ad_hoc',
        targetDefinitionId: 'failing-orders',
        adHoc: {
          kind: 'record',
          config: recordConfig() as unknown as ToolJsonObject,
          showInWorkbench: false,
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(failedAdHoc.ok).toBe(true);
    expect(failedAdHoc.rowCount).toBe(0);
    expect(failedAdHoc.queryStatus).toBe('error');

    engine.dispose();
  });

  it('covers exploreDrill branches: labelOf resolved/unresolved, drillSpan throughRow, un-invertible bucket, drillGap, null drillRecordConditions, missing analysis capability, and unsupported action', async () => {
    const def = makeRichOrdersDef();
    const noCapDef = ordersDefinition({
      id: 'no-cap',
      source: 'no-cap',
      analysis: undefined,
      views: [{ id: 'all', title: 'All', config: recordConfig() }],
    });

    const engine = new ViewEngine({
      resources: [
        {
          definition: def,
          source: memorySource([
            {
              id: 'o1',
              warehouse: 'WH-A',
              status: 'NEW',
              amount: 100,
              customerId: 'c-resolved',
              createdAt: '2026-01-01T00:00:00Z',
            },
            {
              id: 'o2',
              warehouse: 'WH-B',
              status: 'PAID',
              amount: 200,
              customerId: 'c-missing',
              createdAt: '2026-01-03T00:00:00Z',
            },
          ]),
        },
        {
          definition: noCapDef,
          source: memorySource([]),
        },
      ],
      optionSource: name => {
        if (name === 'customers') {
          return {
            search: async () => ({
              items: [{ value: 'c-resolved', label: 'Acme Corp' }],
              nextCursor: null,
            }),
            resolve: async ids =>
              ids
                .filter(id => id === 'c-resolved')
                .map(id => ({ value: id, label: 'Acme Corp' })),
          };
        }
        return {
          search: async () => ({ items: [], nextCursor: null }),
          resolve: async () => [],
        };
      },
      store: new MemoryViewStore(),
    });

    const registry = createViewToolRegistry();
    const tools = createViewEngineTools({ registry });
    const explore = tools.find(t => t.name === 'view_explore')!;

    // 1. Remote reference field group -> exercises drillContext.labelOf (both resolved & unresolved)
    const refConfig: AnalysisViewConfig = {
      ...analysisConfig(),
      groups: [
        {
          field: 'customerId',
          type: AggregationGroupType.TERMS,
          alias: 'customerId',
        },
      ],
    };
    const refRt = engine.create('orders', {
      title: 'By Customer',
      audience: 'personal',
      config: refConfig,
    }) as AnalysisViewRuntime;
    await refRt.apply();
    await vi.waitFor(() => {
      expect(refRt.labels.label('customers', 'c-resolved').status).toBe(
        'resolved',
      );
    });
    const drillFn = vi.fn();
    const unregRef = registry.registerSurface({
      kind: 'analysis',
      targetId: 'ana-ref',
      surfaceRole: 'workbench',
      runtime: refRt,
      engine,
      explore: {
        canBack: false,
        canReturnToDashboard: false,
        drill: drillFn,
        follow: vi.fn(),
      },
    });

    const resolvedLabelDrill = (await explore.execute(
      { action: 'drill_records', row: { customerId: 'c-resolved' } },
      callCtx(),
    )) as ToolJsonObject;
    expect(resolvedLabelDrill.ok).toBe(true);

    const unresolvedLabelDrill = (await explore.execute(
      { action: 'drill_records', row: { customerId: 'c-unknown' } },
      callCtx(),
    )) as ToolJsonObject;
    expect(unresolvedLabelDrill.ok).toBe(true);

    // Unsupported action falling through handleAnalysisDrillAction
    const unknownAction = (await explore.execute(
      { action: 'not_a_real_action', row: { customerId: 'c-resolved' } },
      callCtx(),
    )) as ToolJsonObject;
    expect(unknownAction.ok).toBe(false);
    expect(unknownAction.code).toBe('invalid_arguments');

    // cross_dataset_drill without explore.navigate bridge returns structured unsupported error
    const crossNoNav = (await explore.execute(
      {
        action: 'cross_dataset_drill',
        row: { customerId: 'c-resolved' },
        targetDefinitionId: 'orders',
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(crossNoNav.ok).toBe(false);
    expect(crossNoNav.code).toBe('unsupported');
    expect(String(crossNoNav.message)).toContain('navigate bridge');

    unregRef();
    engine.close(refRt);

    // 2. Date histogram with throughRow -> drillSpan
    const dateConfig: AnalysisViewConfig = {
      ...analysisConfig(),
      groups: [
        {
          field: 'createdAt',
          type: AggregationGroupType.DATE_HISTOGRAM,
          unit: AggregationDateUnit.DAY,
          alias: 'day',
        },
      ],
    };
    const dateRt = engine.create('orders', {
      title: 'By Day',
      audience: 'personal',
      config: dateConfig,
    }) as AnalysisViewRuntime;
    const unregDate = registry.registerSurface({
      kind: 'analysis',
      targetId: 'ana-date',
      surfaceRole: 'workbench',
      runtime: dateRt,
      engine,
      explore: {
        canBack: false,
        canReturnToDashboard: false,
        drill: vi.fn(),
        follow: vi.fn(),
      },
    });
    const spanDrill = (await explore.execute(
      {
        action: 'focus_group',
        row: { day: '2026-01-01T00:00:00Z' },
        throughRow: { day: '2026-01-03T00:00:00Z' },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(spanDrill.ok).toBe(true);
    unregDate();
    engine.close(dateRt);

    // 3. DATE_PART group -> drillGroups returns null -> unsupported
    const datePartConfig: AnalysisViewConfig = {
      ...analysisConfig(),
      groups: [
        {
          field: 'createdAt',
          type: AggregationGroupType.DATE_PART,
          part: AggregationDatePart.DAY_OF_WEEK,
          alias: 'dow',
        },
      ],
    };
    const dpRt = engine.create('orders', {
      title: 'By DayOfWeek',
      audience: 'personal',
      config: datePartConfig,
    }) as AnalysisViewRuntime;
    const unregDp = registry.registerSurface({
      kind: 'analysis',
      targetId: 'ana-dp',
      surfaceRole: 'workbench',
      runtime: dpRt,
      engine,
      explore: {
        canBack: false,
        canReturnToDashboard: false,
        drill: vi.fn(),
        follow: vi.fn(),
      },
    });
    const dpRes = (await explore.execute(
      { action: 'drill_records', row: { dow: 1 } },
      callCtx(),
    )) as ToolJsonObject;
    expect(dpRes.ok).toBe(false);
    expect(dpRes.code).toBe('unsupported');
    unregDp();
    engine.close(dpRt);

    // 4. Nested elements (length > 1) -> drillGap returns 'nested-elements'
    const nestedElemConfig: AnalysisViewConfig = {
      ...analysisConfig(),
      elements: [{ path: 'items' }, { path: 'subItems' }],
      groups: [
        {
          field: 'items.subItems.tag',
          type: AggregationGroupType.TERMS,
          alias: 'tag',
        },
      ],
    };
    const nestedRt = engine.create('orders', {
      title: 'Nested Elements',
      audience: 'personal',
      config: nestedElemConfig,
    }) as AnalysisViewRuntime;
    const unregNested = registry.registerSurface({
      kind: 'analysis',
      targetId: 'ana-nested',
      surfaceRole: 'workbench',
      runtime: nestedRt,
      engine,
      explore: {
        canBack: false,
        canReturnToDashboard: false,
        drill: vi.fn(),
        follow: vi.fn(),
      },
    });
    const gapRes = (await explore.execute(
      { action: 'drill_records', row: { tag: 'promo' } },
      callCtx(),
    )) as ToolJsonObject;
    expect(gapRes.ok).toBe(false);
    expect(gapRes.code).toBe('unsupported');
    expect(gapRes.gap).toBe('nested-elements');
    unregNested();
    engine.close(nestedRt);

    // 5. Single element whose holder disallows ELEMENT_MATCH -> drillRecordConditions returns null
    const singleElemConfig: AnalysisViewConfig = {
      ...analysisConfig(),
      elements: [{ path: 'items' }],
      groups: [
        {
          field: 'items.sku',
          type: AggregationGroupType.TERMS,
          alias: 'sku',
        },
      ],
    };
    const singleElemRt = engine.create('orders', {
      title: 'Single Element',
      audience: 'personal',
      config: singleElemConfig,
    }) as AnalysisViewRuntime;
    const unregSingleElem = registry.registerSurface({
      kind: 'analysis',
      targetId: 'ana-single-elem',
      surfaceRole: 'workbench',
      runtime: singleElemRt,
      engine,
      explore: {
        canBack: false,
        canReturnToDashboard: false,
        drill: vi.fn(),
        follow: vi.fn(),
      },
    });
    const noCondRes = (await explore.execute(
      { action: 'drill_records', row: { sku: 'SKU-1' } },
      callCtx(),
    )) as ToolJsonObject;
    expect(noCondRes.ok).toBe(false);
    expect(noCondRes.code).toBe('unsupported');
    unregSingleElem();
    engine.close(singleElemRt);

    // 6. split_by when def.analysis is undefined
    const noCapRt = engine.create('orders', {
      title: 'No Cap',
      audience: 'personal',
      config: analysisConfig(),
    }) as AnalysisViewRuntime;
    const defSpy = vi
      .spyOn(noCapRt, 'definition', 'get')
      .mockReturnValue(noCapDef);
    const unregNoCap = registry.registerSurface({
      kind: 'analysis',
      targetId: 'ana-nocap',
      surfaceRole: 'workbench',
      runtime: noCapRt,
      engine,
      explore: {
        canBack: false,
        canReturnToDashboard: false,
        follow: vi.fn(),
      },
    });
    const noCapRes = (await explore.execute(
      {
        action: 'split_by',
        row: { warehouse: 'WH-A' },
        splitField: 'status',
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(noCapRes.ok).toBe(false);
    expect(noCapRes.code).toBe('unsupported');
    defSpy.mockRestore();
    unregNoCap();
    engine.close(noCapRt);

    engine.dispose();
  });

  it('hands on page scopeFilter when navigating within the same definition and warns when crossing definitions (#10681)', async () => {
    const def = ordersDefinition();
    const engine = new ViewEngine({
      resources: [{ definition: def, source: memorySource([]) }],
      store: new MemoryViewStore(),
    });
    const runtime = (await engine.open(
      'system:orders:all',
    )) as RecordViewRuntime;
    const scope = {
      op: 'and' as const,
      children: [{ field: 'warehouse', operator: 'eq' as const, value: 'CN' }],
    };
    runtime.setScopeFilter(scope);

    const navigate = vi.fn();
    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'record',
      targetId: 'rec-scoped',
      surfaceRole: 'embed',
      runtime,
      engine,
      explore: { canBack: false, canReturnToDashboard: false, navigate },
    });
    const explore = createViewEngineTools({ registry }).find(
      t => t.name === 'view_explore',
    )!;

    // Same definition keeps scopeFilter without warning
    const sameDef = (await explore.execute(
      {
        action: 'open_view',
        navigation: { definitionId: 'orders', instanceId: 'system:orders:all' },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(sameDef.ok).toBe(true);
    expect(sameDef.warnings).toBeUndefined();
    expect(navigate).toHaveBeenCalledWith(
      expect.objectContaining({
        kind: 'view',
        definitionId: 'orders',
        instanceId: 'system:orders:all',
        scopeFilter: scope,
      }),
    );

    // Different definition leaves scopeFilter null and warns
    navigate.mockClear();
    const otherDef = (await explore.execute(
      {
        action: 'navigate',
        navigation: {
          definitionId: 'customers',
          instanceId: 'system:customers:all',
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(otherDef.ok).toBe(true);
    expect(navigate).toHaveBeenCalledWith(
      expect.objectContaining({
        kind: 'view',
        definitionId: 'customers',
        instanceId: 'system:customers:all',
        scopeFilter: null,
      }),
    );
    expect(otherDef.warnings).toEqual([expect.stringMatching(/scope/i)]);

    // Different definition with no scopeFilter emits no warning
    runtime.setScopeFilter(null);
    navigate.mockClear();
    const noScopeOther = (await explore.execute(
      {
        action: 'navigate',
        navigation: {
          definitionId: 'customers',
          instanceId: 'system:customers:all',
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(noScopeOther.ok).toBe(true);
    expect(noScopeOther.warnings).toBeUndefined();

    engine.dispose();
  });
});
