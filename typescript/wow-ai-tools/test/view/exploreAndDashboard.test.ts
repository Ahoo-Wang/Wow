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
  AggregationGroupType,
  FilterOperator,
  WindowFunction,
} from '@ahoo-wang/wow-client/dsl';
import type {
  ToolCallContext,
  ToolJsonObject,
} from '../../src/core/contract.js';
import {
  MemoryViewStore,
  ViewEngine,
  emptyDashboardConfig,
  type AnalysisViewConfig,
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

describe('view_explore', () => {
  it('supports drill_records, focus_group, split_by, cross_dataset_drill, open_ad_hoc, navigate/back/to_dashboard, and formula-neutralized CSV export', async () => {
    const ordersDef = ordersDefinition({
      fields: [
        ...ordersDefinition().fields,
        {
          name: 'customerId',
          label: 'Customer',
          kind: 'reference',
          reference: { contextName: 'crm', aggregateName: 'customer' },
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
                { field: 'status' },
                { field: 'amount' },
              ],
            },
          }),
        },
        { id: 'by-wh', title: 'By WH', config: analysisConfig() },
      ],
    });

    const shipmentsDef = ordersDefinition({
      id: 'shipments',
      title: 'Shipments',
      source: 'shipments',
      fields: [
        { name: 'id', label: 'Shipment', kind: 'string' },
        { name: 'warehouse', label: 'Warehouse', kind: 'string' },
        {
          name: 'buyerId',
          label: 'Buyer',
          kind: 'reference',
          reference: { contextName: 'crm', aggregateName: 'customer' },
        },
      ],
      views: [{ id: 'all', title: 'All shipments', config: recordConfig() }],
    });

    const engine = new ViewEngine({
      resources: [
        {
          definition: ordersDef,
          source: memorySource([
            {
              id: 'o1',
              warehouse: '=HYPERLINK("bad")',
              status: 'NEW',
              amount: 100,
              customerId: 'c1',
            },
            {
              id: 'o2',
              warehouse: 'CN',
              status: 'PAID',
              amount: 200,
              customerId: 'c2',
            },
          ]),
        },
        {
          definition: shipmentsDef,
          source: memorySource([{ id: 's1', warehouse: 'CN', buyerId: 'c1' }]),
        },
      ],
      store: new MemoryViewStore(),
    });

    const anaRt = await engine.open('system:orders:by-wh');
    if (anaRt.kind !== 'analysis') throw new Error('expected analysis');
    const drillSpy = vi.fn();
    const followSpy = vi.fn();
    const backSpy = vi.fn();
    const toDashSpy = vi.fn();
    const navigateSpy = vi.fn();
    const routerGoSpy = vi.fn();

    const registry = createViewToolRegistry();
    registry.setHostContext({
      engine,
      router: {
        location: { pathname: '/orders', search: '', state: null },
        go: routerGoSpy,
        href: path => path,
      },
    });
    registry.registerSurface({
      kind: 'analysis',
      targetId: 'ana-explore',
      surfaceRole: 'workbench',
      engine,
      runtime: anaRt,
      explore: {
        canBack: true,
        canReturnToDashboard: true,
        drill: drillSpy,
        follow: followSpy,
        back: backSpy,
        toDashboard: toDashSpy,
        navigate: navigateSpy,
      },
    });

    const tools = createViewEngineTools({ registry, profile: 'analyst' });
    const explore = tools.find(t => t.name === 'view_explore')!;
    const query = tools.find(t => t.name === 'view_query')!;
    await query.execute({ targetId: 'ana-explore', refresh: true }, callCtx());

    // drill_records (and removed drill_to_records / to_board aliases are refused)
    const drilled = (await explore.execute(
      { action: 'drill_records', row: { warehouse: 'CN' } },
      callCtx(),
    )) as ToolJsonObject;
    expect(drilled.ok).toBe(true);
    expect(drillSpy).toHaveBeenCalledTimes(1);
    expect(
      await explore.execute(
        { action: 'drill_to_records', row: { warehouse: 'CN' } },
        callCtx(),
      ),
    ).toMatchObject({ ok: false, code: 'invalid_arguments' });
    expect(
      await explore.execute({ action: 'to_board' }, callCtx()),
    ).toMatchObject({ ok: false, code: 'invalid_arguments' });

    // focus_group
    const focused = (await explore.execute(
      { action: 'focus_group', row: { warehouse: 'CN' } },
      callCtx(),
    )) as ToolJsonObject;
    expect(focused.ok).toBe(true);
    expect(followSpy).toHaveBeenCalledTimes(1);

    // split_by
    const split = (await explore.execute(
      { action: 'split_by', row: { warehouse: 'CN' }, splitField: 'status' },
      callCtx(),
    )) as ToolJsonObject;
    expect(split.ok).toBe(true);
    expect(followSpy).toHaveBeenCalledTimes(2);

    // cross_dataset_drill (matches warehouse across datasets via crossDatasetDrillConditions)
    const cross = (await explore.execute(
      {
        action: 'cross_dataset_drill',
        row: { warehouse: 'CN' },
        targetDefinitionId: 'shipments',
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(cross.ok).toBe(true);
    expect((cross.matched as unknown[]).length).toBeGreaterThanOrEqual(1);
    expect(navigateSpy).toHaveBeenCalledTimes(1);

    // open_ad_hoc (in workbench AND headless)
    const adHocWb = (await explore.execute(
      {
        action: 'open_ad_hoc',
        targetDefinitionId: 'orders',
        adHoc: {
          title: 'Ad-hoc WH',
          kind: 'analysis',
          config: analysisConfig() as unknown as ToolJsonObject,
          showInWorkbench: true,
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(adHocWb.ok).toBe(true);
    expect(adHocWb.displayedInWorkbench).toBe(true);

    const adHocHeadless = (await explore.execute(
      {
        action: 'open_ad_hoc',
        targetDefinitionId: 'orders',
        adHoc: {
          title: 'Headless WH',
          kind: 'analysis',
          config: analysisConfig() as unknown as ToolJsonObject,
          showInWorkbench: false,
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(adHocHeadless.ok).toBe(true);
    expect(adHocHeadless.displayedInWorkbench).toBe(false);

    // navigate path, back, to_dashboard
    expect(
      (
        (await explore.execute(
          { action: 'navigate', navigation: { path: '/shipments' } },
          callCtx(),
        )) as ToolJsonObject
      ).ok,
    ).toBe(true);
    expect(routerGoSpy).toHaveBeenCalledWith('/shipments');

    expect(
      ((await explore.execute({ action: 'back' }, callCtx())) as ToolJsonObject)
        .ok,
    ).toBe(true);
    expect(backSpy).toHaveBeenCalledTimes(1);
    expect(
      (
        (await explore.execute(
          { action: 'to_dashboard' },
          callCtx(),
        )) as ToolJsonObject
      ).ok,
    ).toBe(true);
    expect(toDashSpy).toHaveBeenCalledTimes(1);

    // export_csv on analysis & record (formula neutralization!)
    const csvAna = (await explore.execute(
      { action: 'export_csv', export: { previewLines: 5 } },
      callCtx(),
    )) as ToolJsonObject;
    expect(csvAna.ok).toBe(true);
    expect(csvAna.kind).toBe('analysis');

    const recRt = await engine.open('system:orders:all');
    if (recRt.kind !== 'record') throw new Error('expected record');
    registry.registerSurface({
      kind: 'record',
      targetId: 'rec-csv',
      surfaceRole: 'modal',
      engine,
      runtime: recRt,
    });
    await query.execute({ targetId: 'rec-csv', refresh: true }, callCtx());
    const csvRec = (await explore.execute(
      {
        targetId: 'rec-csv',
        action: 'export_csv',
        export: { scope: 'all', previewLines: 5 },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(csvRec.ok).toBe(true);
    expect(
      (csvRec.preview as string[]).some(line => line.includes("'=HYPERLINK")),
    ).toBe(true);

    engine.dispose();
  });

  /**
   * A group the view's own filter cannot ask for: said, not opened as a view
   * that is refused (#10512).
   */
  describe('a group whose field takes no condition for it', () => {
    const grouped = (field: string, elements?: { path: string }[]) =>
      analysisConfig({
        ...(elements ? { elements } : {}),
        groups: [{ alias: 'g', field, type: AggregationGroupType.TERMS }],
        chart: {
          type: 'bar',
          cartesian: { x: 'g', series: [{ metric: 'orders' }] },
        },
      });
    async function answersOver(
      config: AnalysisViewConfig,
      calls: readonly ToolJsonObject[],
    ) {
      const byValue = { groups: [AggregationGroupType.TERMS], functions: [] };
      const engine = new ViewEngine({
        resources: [
          {
            definition: ordersDefinition({
              fields: [
                { name: 'id', label: 'Order', kind: 'string', sortable: true },
                {
                  name: 'warehouse',
                  label: 'Warehouse',
                  kind: 'string',
                  operators: [FilterOperator.CONTAINS],
                },
                { name: 'status', label: 'Status', kind: 'string' },
                {
                  name: 'items',
                  label: 'Items',
                  kind: 'elementMatch',
                  elements: [
                    { name: 'sku', label: 'SKU', kind: 'string' },
                    { name: 'lot', label: 'Lot', kind: 'string' },
                  ],
                },
              ],
              analysis: {
                count: true,
                rootGroups: true,
                fields: [
                  { field: 'warehouse', ...byValue },
                  { field: 'status', ...byValue },
                ],
                elements: [
                  {
                    path: 'items',
                    aggregations: [
                      { field: 'sku', ...byValue },
                      { field: 'lot', ...byValue },
                    ],
                  },
                ],
              },
              views: [{ id: 'asked', title: 'Asked', config }],
            }),
            source: memorySource([]),
          },
        ],
        store: new MemoryViewStore(),
      });
      const runtime = await engine.open('system:orders:asked');
      if (runtime.kind !== 'analysis') throw new Error('expected analysis');
      const opened = vi.fn();
      const registry = createViewToolRegistry();
      registry.setHostContext({ engine });
      registry.registerSurface({
        kind: 'analysis',
        targetId: 'asked',
        surfaceRole: 'workbench',
        engine,
        runtime,
        explore: {
          canBack: false,
          canReturnToDashboard: false,
          drill: opened,
          follow: opened,
        },
      });
      const explore = createViewEngineTools({
        registry,
        profile: 'analyst',
      }).find(tool => tool.name === 'view_explore')!;
      const answers: unknown[] = [];
      for (const call of calls) {
        const said = (await explore.execute(call, callCtx())) as {
          ok: boolean;
          code?: string;
        };
        answers.push(said.ok ? 'ok' : said.code);
      }
      engine.dispose();
      return { answers, opened: opened.mock.calls.length };
    }

    it('answers unsupported to all three, and opens nothing', async () => {
      const row = { g: 'CN' };
      expect(
        await answersOver(grouped('warehouse'), [
          { action: 'drill_records', row },
          { action: 'focus_group', row },
          { action: 'split_by', row, splitField: 'status' },
        ]),
      ).toEqual({
        answers: ['unsupported', 'unsupported', 'unsupported'],
        opened: 0,
      });
    });

    it.each([
      ['a field of the record, which its filter holds', 'status', 'ok', 2],
      [
        'a field of the element, which it does not',
        'items.sku',
        'unsupported',
        0,
      ],
    ])(
      'over expanded elements, focuses and splits a group by %s',
      async (_what, field, answer, opened) => {
        const row = { g: 'A' };
        expect(
          await answersOver(grouped(field, [{ path: 'items' }]), [
            { action: 'focus_group', row },
            { action: 'split_by', row, splitField: 'items.lot' },
          ]),
        ).toEqual({ answers: [answer, answer], opened });
      },
    );
  });

  it('drops per-group top N when splitting a group (#10771)', async () => {
    const base = ordersDefinition();
    const ordersDef = ordersDefinition({
      fields: [
        ...base.fields,
        { name: 'channel', label: 'Channel', kind: 'string' },
      ],
      analysis: {
        ...base.analysis!,
        having: true,
        windows: [WindowFunction.RANK],
        fields: [
          ...base.analysis!.fields,
          {
            field: 'status',
            groups: [AggregationGroupType.TERMS],
            functions: [],
          },
          {
            field: 'channel',
            groups: [AggregationGroupType.TERMS],
            functions: [],
          },
        ],
      },
      views: [
        {
          id: 'top-per-wh',
          title: 'Top status per WH',
          config: analysisConfig({
            groups: [
              {
                alias: 'warehouse',
                field: 'warehouse',
                type: AggregationGroupType.TERMS,
              },
              {
                alias: 'status',
                field: 'status',
                type: AggregationGroupType.TERMS,
              },
            ],
            top: { within: 'warehouse', metric: 'orders', count: 3 },
            chart: {
              type: 'bar',
              cartesian: {
                x: 'warehouse',
                splitBy: 'status',
                series: [{ metric: 'orders' }],
              },
            },
          }),
        },
      ],
    });
    const engine = new ViewEngine({
      resources: [
        {
          definition: ordersDef,
          source: memorySource([
            {
              id: 'o1',
              warehouse: 'CN',
              status: 'PAID',
              channel: 'WEB',
              amount: 100,
              createdAt: 1_700_000_000_000,
            },
          ]),
        },
      ],
      store: new MemoryViewStore(),
    });
    const rt = await engine.open('system:orders:top-per-wh');
    if (rt.kind !== 'analysis') throw new Error('expected analysis');
    const followSpy = vi.fn();
    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'analysis',
      targetId: 'ana-top',
      surfaceRole: 'workbench',
      engine,
      runtime: rt,
      explore: {
        canBack: false,
        canReturnToDashboard: false,
        follow: followSpy,
      },
    });
    const tools = createViewEngineTools({ registry, profile: 'analyst' });
    const query = tools.find(t => t.name === 'view_query')!;
    const explore = tools.find(t => t.name === 'view_explore')!;

    await query.execute({ targetId: 'ana-top', refresh: true }, callCtx());
    const split = (await explore.execute(
      {
        action: 'split_by',
        row: { warehouse: 'CN', status: 'PAID' },
        splitField: 'channel',
      },
      callCtx(),
    )) as ToolJsonObject;

    expect(split.ok).toBe(true);
    expect(followSpy).toHaveBeenCalledTimes(1);
    const followed = followSpy.mock.calls[0]?.[0] as AnalysisViewConfig;
    expect(followed.top).toBeUndefined();
    expect('top' in followed).toBe(false);
    const opened = engine.create('orders', {
      title: 'Split',
      audience: 'personal',
      config: followed,
    });
    expect(opened.getSnapshot().issues).toEqual([]);
    engine.dispose();
  });
});

describe('dashboard_control', () => {
  it('controls reading state, enforces HeldFilters & fixed immutability, blocks draft edits on EmbeddedDashboard, and supports draft authoring + undo/redo/revert', async () => {
    const ordersDef = ordersDefinition();
    const boardDef = {
      id: 'exec-dash',
      title: 'Exec Dashboard',
      kind: 'dashboard' as const,
      views: [
        {
          id: 'main',
          title: 'Main',
          config: {
            ...emptyDashboardConfig(),
            timeGrouping: {
              units: [AggregationDateUnit.DAY, AggregationDateUnit.MONTH],
              default: AggregationDateUnit.DAY,
            },
          },
        },
      ],
    };
    const engine = new ViewEngine({
      resources: [
        {
          definition: ordersDef,
          source: memorySource([
            { id: 'o1', warehouse: 'CN', status: 'NEW', amount: 50 },
          ]),
        },
        { definition: boardDef },
      ],
      store: new MemoryViewStore(),
    });

    const boardRt = await engine.open('system:exec-dash:main');
    if (boardRt.kind !== 'dashboard') throw new Error('expected dashboard');
    boardRt.setBuilding(true);
    const regionFilter = boardRt.addFilter({ label: 'Region', type: 'text' })!;
    const lockedFilter = boardRt.addFilter({ label: 'Tenant', type: 'text' })!;
    const p1 = boardRt.addPanel({
      kind: 'view',
      instanceId: 'system:orders:all',
      title: 'Orders Panel',
    })!;
    boardRt.holdFilters({ values: { [lockedFilter]: 'tenant-a' }, unit: null });
    boardRt.setBuilding(false);

    const openPanelSpy = vi.fn(() => true);
    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'dashboard',
      targetId: 'wb-dash',
      surfaceRole: 'workbench',
      editable: true,
      engine,
      runtime: boardRt,
      openPanelInWorkbench: openPanelSpy,
    });
    registry.registerSurface({
      kind: 'dashboard',
      targetId: 'embed-dash',
      surfaceRole: 'embed',
      editable: false,
      engine,
      runtime: boardRt,
    });

    const tools = createViewEngineTools({
      registry,
      profile: 'analyst',
      allowDashboardDraftEdit: true,
    });
    const control = tools.find(t => t.name === 'dashboard_control')!;

    // Set filter value + clear filters
    expect(
      (
        (await control.execute(
          {
            targetId: 'wb-dash',
            action: 'set_filter',
            filterName: regionFilter,
            value: 'CN',
          },
          callCtx(),
        )) as ToolJsonObject
      ).ok,
    ).toBe(true);

    // Held filter is refused!
    const heldRes = (await control.execute(
      {
        targetId: 'wb-dash',
        action: 'set_filter',
        filterName: lockedFilter,
        value: 'tenant-b',
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(heldRes.ok).toBe(false);
    expect(heldRes.code).toBe('forbidden');

    // Time grouping is locked by host when holdFilters holds unit; unlocking allows changing it
    const heldUnitRes = (await control.execute(
      {
        targetId: 'wb-dash',
        action: 'set_time_grouping',
        timeUnit: AggregationDateUnit.MONTH,
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(heldUnitRes.ok).toBe(false);
    expect(heldUnitRes.code).toBe('forbidden');

    boardRt.holdFilters({ values: { [lockedFilter]: 'tenant-a' } });
    expect(
      (
        (await control.execute(
          {
            targetId: 'wb-dash',
            action: 'set_time_grouping',
            timeUnit: AggregationDateUnit.MONTH,
          },
          callCtx(),
        )) as ToolJsonObject
      ).ok,
    ).toBe(true);
    expect(
      (
        (await control.execute(
          { targetId: 'wb-dash', action: 'clear_filters' },
          callCtx(),
        )) as ToolJsonObject
      ).ok,
    ).toBe(true);
    expect(
      (
        (await control.execute(
          { targetId: 'wb-dash', action: 'refresh' },
          callCtx(),
        )) as ToolJsonObject
      ).ok,
    ).toBe(true);
    expect(
      (
        (await control.execute(
          { targetId: 'wb-dash', action: 'refresh_panel', panelId: p1 },
          callCtx(),
        )) as ToolJsonObject
      ).ok,
    ).toBe(true);
    // The board holds unsaved panels: opening one elsewhere leaves them.
    expect(
      (
        (await control.execute(
          { targetId: 'wb-dash', action: 'open_panel', panelId: p1 },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('blocked_dirty');
    expect(openPanelSpy).not.toHaveBeenCalled();

    // Embedded dashboard rejects draft editing even when analyst profile allows draft edits
    const embedEdit = (await control.execute(
      { targetId: 'embed-dash', action: 'enter_edit' },
      callCtx(),
    )) as ToolJsonObject;
    expect(embedEdit.ok).toBe(false);
    expect(embedEdit.code).toBe('forbidden');

    // Draft authoring on workbench dashboard: set_width, add/update/duplicate/remove panel, manage_tab, manage_filter, undo, redo, revert
    expect(
      (
        (await control.execute(
          { targetId: 'wb-dash', action: 'set_width', width: 'fixed' },
          callCtx(),
        )) as ToolJsonObject
      ).ok,
    ).toBe(true);
    const added = (await control.execute(
      {
        targetId: 'wb-dash',
        action: 'add_panel',
        panelSpec: {
          kind: 'markdown',
          content: 'Hello',
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(added.ok).toBe(true);
    const addedId = added.panelId as string;

    expect(
      (
        (await control.execute(
          {
            targetId: 'wb-dash',
            action: 'update_panel',
            panelId: addedId,
            panelSpec: { title: 'Notes', content: 'Updated' },
          },
          callCtx(),
        )) as ToolJsonObject
      ).ok,
    ).toBe(true);
    const dup = (await control.execute(
      { targetId: 'wb-dash', action: 'duplicate_panel', panelId: addedId },
      callCtx(),
    )) as ToolJsonObject;
    expect(dup.ok).toBe(true);
    expect(
      (
        (await control.execute(
          { targetId: 'wb-dash', action: 'remove_panel', panelId: addedId },
          callCtx(),
        )) as ToolJsonObject
      ).ok,
    ).toBe(true);

    // Tabs + show_tab
    const addedTab = (await control.execute(
      {
        targetId: 'wb-dash',
        action: 'manage_tab',
        tabSpec: { op: 'add', title: 'Details' },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(addedTab.ok).toBe(true);
    const newTabId = addedTab.tabId as string;
    expect(
      (
        (await control.execute(
          { targetId: 'wb-dash', action: 'show_tab', tabId: newTabId },
          callCtx(),
        )) as ToolJsonObject
      ).ok,
    ).toBe(true);
    expect(
      (
        (await control.execute(
          {
            targetId: 'wb-dash',
            action: 'manage_tab',
            tabSpec: { op: 'rename', tabId: newTabId, title: 'Deep Dive' },
          },
          callCtx(),
        )) as ToolJsonObject
      ).ok,
    ).toBe(true);

    // Manage filter
    const addedFilter = (await control.execute(
      {
        targetId: 'wb-dash',
        action: 'manage_filter',
        filterSpec: { op: 'add', label: 'Status', type: 'text' },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(addedFilter.ok).toBe(true);
    expect(
      (
        (await control.execute(
          { targetId: 'wb-dash', action: 'undo' },
          callCtx(),
        )) as ToolJsonObject
      ).undone,
    ).toBe(true);
    expect(
      (
        (await control.execute(
          { targetId: 'wb-dash', action: 'redo' },
          callCtx(),
        )) as ToolJsonObject
      ).redone,
    ).toBe(true);
    expect(
      (
        (await control.execute(
          { targetId: 'wb-dash', action: 'revert' },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('blocked_dirty');

    engine.dispose();
  });
});
