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
  AggregationGroupType,
  AggregationMetricType,
} from '@ahoo-wang/wow-client/dsl';
import { FilterOperators } from '../../src/view/wire.js';
import {
  defaultAnalysisConfig,
  emptyDashboardConfig,
  type CrossFilterOutcome,
  type DashboardRuntime,
} from '@ahoo-wang/wow-view-engine';
import type { ToolJsonObject } from '../../src/core/contract.js';
import {
  createViewEngineTools,
  createViewToolRegistry,
  projectForAssistant,
} from '../../src/view/index.js';
import { maskCrossFilterOutcome } from '../../src/view/withheldBoard.js';
import { createWithheldEngine, toolCtx } from './withheldFixture.js';

async function openWiredBoard() {
  const ctx = createWithheldEngine();
  const { engine, ordersDef, billingDef } = ctx;
  const savedBoard = await ctx.store.create(
    {
      definitionId: 'exec-board',
      title: 'Exec Board',
      scope: 'personal',
      config: {
        ...emptyDashboardConfig(),
        fields: [
          { name: 'customerCode', label: 'Secret', kind: 'string' },
          { name: 'regionFilter', label: 'Region', kind: 'string' },
        ],
        panels: [
          {
            id: 'p-secret',
            kind: 'view',
            instanceId: `system:${ordersDef.id}:all`,
            title: 'Orders Panel',
            layout: { x: 0, y: 0, w: 6, h: 4 },
            bindings: [
              { dashboardField: 'customerCode', panelField: 'ssn' },
              { dashboardField: 'regionFilter', panelField: 'region' },
            ],
          },
          {
            id: 'p-billing',
            kind: 'view',
            instanceId: `system:${billingDef.id}:all`,
            title: 'Billing Panel',
            layout: { x: 6, y: 0, w: 6, h: 4 },
            bindings: [
              { dashboardField: 'customerCode', panelField: 'ssn' },
              { dashboardField: 'regionFilter', panelField: 'region' },
            ],
          },
        ],
      },
    },
    { requestId: 'req-board' },
  );
  const runtime = (await engine.open(savedBoard.id)) as DashboardRuntime;
  await runtime.ready();
  runtime.setFilterValue('customerCode', ['ssn-vip']);
  runtime.setFilterValue('regionFilter', ['north']);
  return { ...ctx, runtime };
}

describe('withheld dashboard filters, panel hand-over, and wire-losing edit refusals', () => {
  it('masks withheld dashboard filter values, refuses [REDACTED] writes, and masks panel scope', async () => {
    const { engine, runtime } = await openWiredBoard();
    const binding = {
      kind: 'dashboard' as const,
      targetId: 'board-1',
      surfaceRole: 'workbench' as const,
      engine,
      runtime,
      openPanelInWorkbench: vi.fn().mockResolvedValue(true),
    };

    // Canonical projection masks customerCode while leaving regionFilter visible
    const projected = projectForAssistant(binding);
    expect(projected.kind).toBe('dashboard');
    if (projected.kind !== 'dashboard') throw new Error('expected dashboard');
    expect(projected.filterValues.customerCode).toBe('[REDACTED]');
    expect(projected.filterValues.regionFilter).toEqual(['north']);

    const registry = createViewToolRegistry();
    registry.setHostContext({ engine });
    registry.registerSurface(binding);
    const tools = createViewEngineTools({
      registry,
      profile: 'analyst',
      allowDashboardDraftEdit: true,
    });
    const inspect = tools.find(tool => tool.name === 'view_inspect')!;
    const dashCtrl = tools.find(tool => tool.name === 'dashboard_control')!;

    // view_inspect masks withheld filter value and omits options
    const overview = (await inspect.execute(
      { targetId: 'board-1' },
      toolCtx(),
    )) as ToolJsonObject;
    expect(overview.ok).toBe(true);
    const filters = overview.filters as ToolJsonObject[];
    const secretEntry = filters.find(f => f.name === 'customerCode')!;
    const regionEntry = filters.find(f => f.name === 'regionFilter')!;
    expect(secretEntry.value).toBe('[REDACTED]');
    expect(typeof secretEntry.withheld).toBe('string');
    expect(secretEntry.options).toBeUndefined();
    expect(regionEntry.value).toEqual(['north']);

    // set_filter refuses [REDACTED] on withheld filter
    const maskedWrite = (await dashCtrl.execute(
      {
        targetId: 'board-1',
        action: 'set_filter',
        filterName: 'customerCode',
        filterValue: ['[REDACTED]'],
      },
      toolCtx(),
    )) as ToolJsonObject;
    expect(maskedWrite.ok).toBe(false);
    expect(maskedWrite.code).toBe('invalid_arguments');

    // set_filter with a real value masks the echoed value and adds a note
    const realWrite = (await dashCtrl.execute(
      {
        targetId: 'board-1',
        action: 'set_filter',
        filterName: 'customerCode',
        filterValue: ['ssn-std'],
      },
      toolCtx(),
    )) as ToolJsonObject;
    expect(realWrite.ok).toBe(true);
    expect(realWrite.value).toBe('[REDACTED]');
    expect(typeof realWrite.note).toBe('string');

    // open_panel refuses p-billing because opening it would show customerCode's value on a non-withheld field
    const openRefused = (await dashCtrl.execute(
      {
        targetId: 'board-1',
        action: 'open_panel',
        panelId: 'p-billing',
      },
      toolCtx(),
    )) as ToolJsonObject;
    expect(openRefused.ok).toBe(false);
    expect(openRefused.code).toBe('forbidden');
    expect(binding.openPanelInWorkbench).not.toHaveBeenCalled();

    // open_panel allows p-secret because ssn is still withheld in secret-orders
    const openAllowed = (await dashCtrl.execute(
      {
        targetId: 'board-1',
        action: 'open_panel',
        panelId: 'p-secret',
      },
      toolCtx(),
    )) as ToolJsonObject;
    expect(openAllowed.ok).toBe(true);
  });

  it('refuses draft edits that detach the last withheld wire while a filter holds a value, and allows after clearing', async () => {
    const { engine, runtime } = await openWiredBoard();
    const registry = createViewToolRegistry();
    registry.setHostContext({ engine });
    registry.registerSurface({
      kind: 'dashboard',
      targetId: 'board-edit',
      surfaceRole: 'workbench',
      engine,
      runtime,
    });
    const tools = createViewEngineTools({
      registry,
      profile: 'analyst',
      allowDashboardDraftEdit: true,
    });
    const dashCtrl = tools.find(tool => tool.name === 'dashboard_control')!;

    // Removing the only panel with a withheld wire while customerCode holds a value is refused
    const removeRefused = (await dashCtrl.execute(
      {
        targetId: 'board-edit',
        action: 'remove_panel',
        panelId: 'p-secret',
      },
      toolCtx(),
    )) as ToolJsonObject;
    expect(removeRefused.ok).toBe(false);
    expect(removeRefused.code).toBe('forbidden');

    // Unbinding the withheld wire while customerCode holds a value is refused
    const unbindRefused = (await dashCtrl.execute(
      {
        targetId: 'board-edit',
        action: 'manage_filter',
        filterSpec: {
          op: 'unbind',
          name: 'customerCode',
          panelId: 'p-secret',
        },
      },
      toolCtx(),
    )) as ToolJsonObject;
    expect(unbindRefused.ok).toBe(false);
    expect(unbindRefused.code).toBe('forbidden');

    // Retyping the filter while it holds a value is refused
    const retypeRefused = (await dashCtrl.execute(
      {
        targetId: 'board-edit',
        action: 'manage_filter',
        filterSpec: {
          op: 'retype',
          name: 'customerCode',
          type: 'number',
        },
      },
      toolCtx(),
    )) as ToolJsonObject;
    expect(retypeRefused.ok).toBe(false);
    expect(retypeRefused.code).toBe('forbidden');

    // Passing [REDACTED] as defaultValue is refused
    const maskedDefault = (await dashCtrl.execute(
      {
        targetId: 'board-edit',
        action: 'manage_filter',
        filterSpec: {
          op: 'update',
          name: 'customerCode',
          defaultValue: ['[REDACTED]'],
        },
      },
      toolCtx(),
    )) as ToolJsonObject;
    expect(maskedDefault.ok).toBe(false);
    expect(maskedDefault.code).toBe('invalid_arguments');

    // Removing p-billing (non-withheld panel) IS allowed because p-secret still holds the withheld wire
    const removeBilling = (await dashCtrl.execute(
      {
        targetId: 'board-edit',
        action: 'remove_panel',
        panelId: 'p-billing',
      },
      toolCtx(),
    )) as ToolJsonObject;
    expect(removeBilling.ok).toBe(true);

    // After clearing customerCode, removing p-secret is allowed
    const cleared = (await dashCtrl.execute(
      {
        targetId: 'board-edit',
        action: 'set_filter',
        filterName: 'customerCode',
        filterValue: null,
      },
      toolCtx(),
    )) as ToolJsonObject;
    expect(cleared.ok).toBe(true);

    const removeAfterClear = (await dashCtrl.execute(
      {
        targetId: 'board-edit',
        action: 'remove_panel',
        panelId: 'p-secret',
      },
      toolCtx(),
    )) as ToolJsonObject;
    expect(removeAfterClear.ok).toBe(true);
  });

  it('refuses masked cross_filter press, strips withheld filter options/default from cross_filter outcome, and blocks open_ad_hoc on held withheld board scope', async () => {
    const ctx = createWithheldEngine();
    const { engine, store, ordersDef, billingDef } = ctx;
    const savedAnalysis = await store.create(
      {
        definitionId: ordersDef.id,
        title: 'By SSN',
        scope: 'personal',
        config: {
          ...defaultAnalysisConfig(ordersDef),
          groups: [
            {
              type: AggregationGroupType.TERMS,
              field: 'ssn',
              alias: 'ssn',
            },
          ],
          metrics: [{ type: AggregationMetricType.COUNT, alias: 'cnt' }],
          sort: [],
          chart: {
            type: 'bar',
            cartesian: { x: 'ssn', series: [{ metric: 'cnt' }] },
          },
        },
      },
      { requestId: 'req-ana-ssn' },
    );
    const savedBoard = await store.create(
      {
        definitionId: 'exec-board',
        title: 'Cross Board',
        scope: 'personal',
        config: {
          ...emptyDashboardConfig(),
          fields: [
            {
              name: 'customerCode',
              label: 'Customer',
              kind: 'string',
              options: [{ value: 'ssn-vip', label: 'VIP' }],
              default: ['ssn-vip'],
            },
          ],
          panels: [
            {
              id: 'p-ana',
              kind: 'view',
              instanceId: savedAnalysis.id,
              title: 'By SSN',
              layout: { x: 0, y: 0, w: 6, h: 4 },
              bindings: [{ dashboardField: 'customerCode', panelField: 'ssn' }],
              click: { kind: 'filter', filter: 'customerCode' },
            },
            {
              id: 'p-billing',
              kind: 'view',
              instanceId: `system:${billingDef.id}:all`,
              title: 'Billing',
              layout: { x: 6, y: 0, w: 6, h: 4 },
              bindings: [{ dashboardField: 'customerCode', panelField: 'ssn' }],
            },
          ],
        },
      },
      { requestId: 'req-cross-board' },
    );
    const runtime = (await engine.open(savedBoard.id)) as DashboardRuntime;
    await runtime.ready();
    await vi.waitFor(() => {
      const panelRt = runtime.panelRuntime('p-ana');
      expect(panelRt?.getSnapshot().result?.config.kind).toBe('analysis');
    });

    const registry = createViewToolRegistry();
    registry.setHostContext({ engine });
    registry.registerSurface({
      kind: 'dashboard',
      targetId: 'board-cross',
      surfaceRole: 'workbench',
      engine,
      runtime,
    });
    const tools = createViewEngineTools({
      registry,
      profile: 'analyst',
      allowDashboardDraftEdit: true,
    });
    const dashCtrl = tools.find(tool => tool.name === 'dashboard_control')!;
    const explore = tools.find(tool => tool.name === 'view_explore')!;

    // Pressing a masked group value is refused
    const maskedPress = (await dashCtrl.execute(
      {
        targetId: 'board-cross',
        action: 'cross_filter',
        panelId: 'p-ana',
        row: { ssn: '[REDACTED]' },
      },
      toolCtx(),
    )) as ToolJsonObject;
    expect(maskedPress.ok).toBe(false);
    expect(maskedPress.code).toBe('forbidden');

    // A real group value is refused too: pressed again, a held group clears.
    const realPress = (await dashCtrl.execute(
      {
        targetId: 'board-cross',
        action: 'cross_filter',
        panelId: 'p-ana',
        row: { ssn: 'ssn-std' },
      },
      toolCtx(),
    )) as ToolJsonObject;
    expect(realPress.ok).toBe(false);
    expect(realPress.code).toBe('forbidden');
    expect(JSON.stringify(realPress)).not.toContain('ssn-std');

    // An outcome on a withheld filter loses its options and default.
    const outcome = maskCrossFilterOutcome(
      {
        kind: 'set',
        filter: {
          name: 'customerCode',
          label: 'Customer',
          kind: 'string',
          options: [{ value: 'ssn-vip', label: 'VIP' }],
          default: ['ssn-vip'],
        },
      } as unknown as CrossFilterOutcome,
      () => true,
    ) as ToolJsonObject;
    const outcomeFilter = outcome.filter as ToolJsonObject;
    expect(outcomeFilter.options).toBeUndefined();
    expect(outcomeFilter.default).toBeUndefined();

    // Holding the withheld filter blocks open_ad_hoc onto public-billing
    runtime.holdFilters({ values: { customerCode: ['ssn-vip'] } });
    const adHocBlocked = (await explore.execute(
      {
        targetId: 'board-cross',
        action: 'open_ad_hoc',
        targetDefinitionId: billingDef.id,
        adHoc: {
          kind: 'record',
          config: { kind: 'record' },
          showInWorkbench: false,
        },
      },
      toolCtx(),
    )) as ToolJsonObject;
    expect(adHocBlocked.ok).toBe(false);
    expect(JSON.stringify(adHocBlocked)).toContain('withheld');
  });

  it('refuses fixed-scope filter removal, tab removal, panel replacement, undo, and hides unresolved time filter wires', async () => {
    const ctx = createWithheldEngine();
    const { engine, store, ordersDef, billingDef } = ctx;
    const savedBoard = await store.create(
      {
        definitionId: 'exec-board',
        title: 'Fixed & Tab Board',
        scope: 'personal',
        config: {
          ...emptyDashboardConfig(),
          tabs: [
            { id: 't1', title: 'Main' },
            { id: 't2', title: 'Hidden' },
          ],
          fields: [
            { name: 'customerCode', label: 'Customer', kind: 'string' },
            { name: 'when', label: 'When', kind: 'datetime' },
          ],
          fixed: {
            op: FilterOperators.AND,
            children: [
              {
                field: 'customerCode',
                operator: FilterOperators.EQ,
                value: 'ssn-vip',
              },
            ],
          },
          panels: [
            {
              id: 'p-secret',
              kind: 'view',
              tab: 't2',
              instanceId: `system:${ordersDef.id}:all`,
              title: 'Secret Tab Panel',
              layout: { x: 0, y: 0, w: 6, h: 4 },
              bindings: [{ dashboardField: 'customerCode', panelField: 'ssn' }],
            },
            {
              id: 'p-missing',
              kind: 'view',
              tab: 't1',
              instanceId: 'missing-saved-view',
              title: 'Unresolved Panel',
              layout: { x: 6, y: 0, w: 6, h: 4 },
              bindings: [],
            },
          ],
        },
      },
      { requestId: 'req-fixed-board' },
    );
    const runtime = (await engine.open(savedBoard.id)) as DashboardRuntime;
    await runtime.ready();
    runtime.setFilterValue('when', {
      type: 'absolute',
      from: '2026-06-01',
      to: '2026-06-30',
    });

    const registry = createViewToolRegistry();
    registry.setHostContext({ engine });
    registry.registerSurface({
      kind: 'dashboard',
      targetId: 'board-fixed',
      surfaceRole: 'workbench',
      engine,
      runtime,
    });
    const tools = createViewEngineTools({
      registry,
      profile: 'analyst',
      allowDashboardDraftEdit: true,
    });
    const inspect = tools.find(tool => tool.name === 'view_inspect')!;
    const dashCtrl = tools.find(tool => tool.name === 'dashboard_control')!;

    // Implicit time filter wire on unresolved panel hides `when` value
    const overview = (await inspect.execute(
      { targetId: 'board-fixed' },
      toolCtx(),
    )) as ToolJsonObject;
    const whenFilter = (overview.filters as ToolJsonObject[]).find(
      f => f.name === 'when',
    )!;
    expect(whenFilter.value).toBe('[REDACTED]');
    expect(typeof whenFilter.withheld).toBe('string');

    // Removing tab holding p-secret is refused
    const removeTab = (await dashCtrl.execute(
      {
        targetId: 'board-fixed',
        action: 'manage_tab',
        tabSpec: { op: 'remove', tabId: 't2' },
      },
      toolCtx(),
    )) as ToolJsonObject;
    expect(removeTab.ok).toBe(false);
    expect(removeTab.code).toBe('forbidden');

    // Replacing p-secret with a non-withheld view is refused
    const replacePanel = (await dashCtrl.execute(
      {
        targetId: 'board-fixed',
        action: 'update_panel',
        panelId: 'p-secret',
        panelSpec: { instanceId: `system:${billingDef.id}:all` },
      },
      toolCtx(),
    )) as ToolJsonObject;
    expect(replacePanel.ok).toBe(false);
    expect(replacePanel.code).toBe('forbidden');

    // Removing a filter referenced by fixed scope is refused
    const removeFixedFilter = (await dashCtrl.execute(
      {
        targetId: 'board-fixed',
        action: 'manage_filter',
        filterSpec: { op: 'remove', name: 'customerCode' },
      },
      toolCtx(),
    )) as ToolJsonObject;
    expect(removeFixedFilter.ok).toBe(false);
    expect(removeFixedFilter.code).toBe('forbidden');

    // Adding a duplicate panel then attempting undo while fixed withheld wire exists is refused
    const added = (await dashCtrl.execute(
      {
        targetId: 'board-fixed',
        action: 'duplicate_panel',
        panelId: 'p-secret',
      },
      toolCtx(),
    )) as ToolJsonObject;
    expect(added.ok).toBe(true);
    const undoRefused = (await dashCtrl.execute(
      { targetId: 'board-fixed', action: 'undo' },
      toolCtx(),
    )) as ToolJsonObject;
    expect(undoRefused.ok).toBe(false);
    expect(undoRefused.code).toBe('forbidden');
  });
});
