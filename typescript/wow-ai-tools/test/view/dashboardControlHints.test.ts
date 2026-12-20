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
import { AggregationDateUnit } from '@ahoo-wang/wow-client/dsl';
import type {
  ToolCallContext,
  ToolJsonObject,
} from '../../src/core/contract.js';
import {
  MemoryViewStore,
  ViewEngine,
  emptyDashboardConfig,
  type DashboardDefinition,
  type DashboardRuntime,
} from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import { ordersDefinition } from '../fixtures.js';

function callCtx(aborted = false): ToolCallContext {
  const controller = new AbortController();
  if (aborted) controller.abort();
  return { signal: controller.signal };
}

describe('dashboard_control self-correcting error hints', () => {
  it('distinguishes read-only dashboards, host-disabled draft edits, embedded/host locks, and covers all error hints', async () => {
    const def = ordersDefinition();
    const boardDef: DashboardDefinition = {
      id: 'board',
      kind: 'dashboard',
      title: 'Board',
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
    const plainBoardDef: DashboardDefinition = {
      id: 'plain-board',
      kind: 'dashboard',
      title: 'Plain Board',
      views: [{ id: 'main', title: 'Main', config: emptyDashboardConfig() }],
    };

    const store = new MemoryViewStore();
    const sharedSaved = await store.create(
      {
        definitionId: 'board',
        title: 'Shared Exec Board',
        scope: 'shared',
        config: emptyDashboardConfig(),
      },
      { requestId: 'req-shared' },
    );
    const personalSaved = await store.create(
      {
        definitionId: 'board',
        title: 'Personal Exec Board',
        scope: 'personal',
        config: emptyDashboardConfig(),
      },
      { requestId: 'req-personal' },
    );

    const engine = new ViewEngine({
      resources: [
        { definition: def, source: memorySource([]) },
        { definition: boardDef },
        { definition: plainBoardDef },
      ],
      store,
    });

    const sysBoard = (await engine.open(
      'system:board:main',
    )) as DashboardRuntime;
    sysBoard.setBuilding(true);
    const regionFilter = sysBoard.addFilter({ label: 'Region', type: 'text' })!;
    const amountFilter = sysBoard.addFilter({
      label: 'Amount',
      type: 'number',
    })!;
    const lockedFilter = sysBoard.addFilter({ label: 'Tenant', type: 'text' })!;
    const p1 = sysBoard.addPanel({
      kind: 'markdown',
      content: 'Summary',
    })!;
    sysBoard.holdFilters({
      values: { [lockedFilter]: 'tenant-a' },
      unit: null,
    });
    sysBoard.setBuilding(false);

    const sharedBoard = (await engine.open(sharedSaved.id)) as DashboardRuntime;
    const personalBoard = (await engine.open(
      personalSaved.id,
    )) as DashboardRuntime;
    const plainBoard = (await engine.open(
      'system:plain-board:main',
    )) as DashboardRuntime;

    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'dashboard',
      targetId: 'sys-wb',
      surfaceRole: 'workbench',
      editable: false,
      engine,
      runtime: sysBoard,
      openPanelInWorkbench: () => false,
    });
    registry.registerSurface({
      kind: 'dashboard',
      targetId: 'shared-wb',
      surfaceRole: 'workbench',
      editable: false,
      engine,
      runtime: sharedBoard,
    });
    registry.registerSurface({
      kind: 'dashboard',
      targetId: 'personal-wb',
      surfaceRole: 'workbench',
      editable: false,
      engine,
      runtime: personalBoard,
    });
    registry.registerSurface({
      kind: 'dashboard',
      targetId: 'embed-ro',
      surfaceRole: 'embed',
      editable: false,
      engine,
      runtime: sysBoard,
    });
    registry.registerSurface({
      kind: 'dashboard',
      targetId: 'plain-wb',
      surfaceRole: 'workbench',
      editable: true,
      engine,
      runtime: plainBoard,
      openPanelInWorkbench: () => false,
    });

    const controlWithSaveAs = createViewEngineTools({
      registry,
      profile: 'analyst',
      allowDashboardDraftEdit: true,
      viewManagePolicy: { enabled: true },
    }).find(t => t.name === 'dashboard_control')!;

    const controlNoViewManage = createViewEngineTools({
      registry,
      profile: 'analyst',
      allowDashboardDraftEdit: true,
    }).find(t => t.name === 'dashboard_control')!;

    const controlDraftDisabled = createViewEngineTools({
      registry,
      profile: 'readonly',
      allowDashboardDraftEdit: false,
    }).find(t => t.name === 'dashboard_control')!;

    // 1. Draft edit disabled by host policy -> draft_edit_disabled, no save_as suggestion
    const disabledRes = (await controlDraftDisabled.execute(
      { targetId: 'sys-wb', action: 'enter_edit' },
      callCtx(),
    )) as ToolJsonObject;
    expect(disabledRes.ok).toBe(false);
    expect(disabledRes.code).toBe('forbidden');
    expect(disabledRes.reason).toBe('draft_edit_disabled');
    expect(disabledRes.suggestedAction).toBeUndefined();
    expect(String(disabledRes.hint)).toContain(
      'disabled by host configuration',
    );
    expect(String(disabledRes.hint)).not.toContain('save_as');
    expect(disabledRes.hints).toEqual([disabledRes.hint]);

    // 2. Embedded dashboard -> locked_by_host
    const embedRes = (await controlWithSaveAs.execute(
      { targetId: 'embed-ro', action: 'enter_edit' },
      callCtx(),
    )) as ToolJsonObject;
    expect(embedRes.code).toBe('forbidden');
    expect(embedRes.reason).toBe('locked_by_host');
    expect(embedRes.suggestedAction).toBeUndefined();
    expect(String(embedRes.hint)).toContain('embedded dashboard');
    expect(String(embedRes.hint)).toContain('locked by the host');
    expect(embedRes.hints).toEqual([embedRes.hint]);

    // 3. Read-only system dashboard with view_manage personal save_as enabled -> concrete save_as hint
    const sysRes = (await controlWithSaveAs.execute(
      { targetId: 'sys-wb', action: 'enter_edit' },
      callCtx(),
    )) as ToolJsonObject;
    expect(sysRes.code).toBe('forbidden');
    expect(sysRes.reason).toBe('read_only_dashboard');
    expect(sysRes.scope).toBe('system');
    expect(sysRes.suggestedAction).toBe('save_as');
    expect(String(sysRes.hint)).toContain('read-only system dashboard');
    expect(String(sysRes.hint)).toContain(
      'view_manage(action: "save_as", title: "<name>", audience: "personal")',
    );
    expect(sysRes.hints).toEqual([sysRes.hint]);

    // 4. Read-only shared dashboard with view_manage personal save_as enabled
    const sharedRes = (await controlWithSaveAs.execute(
      { targetId: 'shared-wb', action: 'add_panel' },
      callCtx(),
    )) as ToolJsonObject;
    expect(sharedRes.code).toBe('forbidden');
    expect(sharedRes.reason).toBe('read_only_dashboard');
    expect(sharedRes.scope).toBe('shared');
    expect(sharedRes.suggestedAction).toBe('save_as');
    expect(String(sharedRes.hint)).toContain('read-only shared dashboard');
    expect(sharedRes.hints).toEqual([sharedRes.hint]);

    // 5. Read-only personal dashboard with view_manage personal save_as enabled
    const personalRes = (await controlWithSaveAs.execute(
      { targetId: 'personal-wb', action: 'enter_edit' },
      callCtx(),
    )) as ToolJsonObject;
    expect(personalRes.code).toBe('forbidden');
    expect(personalRes.reason).toBe('read_only_dashboard');
    expect(personalRes.scope).toBe('personal');
    expect(personalRes.suggestedAction).toBe('save_as');
    expect(String(personalRes.hint)).toContain('This dashboard is read-only.');
    expect(personalRes.hints).toEqual([personalRes.hint]);

    // 6. Read-only system dashboard when view_manage save_as is NOT enabled by policy
    const noVmRes = (await controlNoViewManage.execute(
      { targetId: 'sys-wb', action: 'enter_edit' },
      callCtx(),
    )) as ToolJsonObject;
    expect(noVmRes.code).toBe('forbidden');
    expect(noVmRes.reason).toBe('read_only_dashboard');
    expect(noVmRes.suggestedAction).toBeUndefined();
    expect(String(noVmRes.hint)).toContain('disabled by host policy');
    expect(noVmRes.hints).toEqual([noVmRes.hint]);

    // 7. Read-only system dashboard when user lacks createPersonal permission
    const permSpy = vi.spyOn(engine, 'permissions').mockReturnValueOnce({
      ...engine.permissions('board'),
      createPersonal: false,
    });
    const noPermRes = (await controlWithSaveAs.execute(
      { targetId: 'sys-wb', action: 'enter_edit' },
      callCtx(),
    )) as ToolJsonObject;
    permSpy.mockRestore();
    expect(noPermRes.code).toBe('forbidden');
    expect(noPermRes.reason).toBe('read_only_dashboard');
    expect(noPermRes.suggestedAction).toBeUndefined();
    expect(String(noPermRes.hint)).toContain('lacks permission');
    expect(noPermRes.hints).toEqual([noPermRes.hint]);

    // 8. Host-locked time grouping & host-locked filter -> locked_by_host hints
    const lockedUnit = (await controlWithSaveAs.execute(
      {
        targetId: 'sys-wb',
        action: 'set_time_grouping',
        timeUnit: AggregationDateUnit.MONTH,
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(lockedUnit.code).toBe('forbidden');
    expect(lockedUnit.reason).toBe('locked_by_host');
    expect(String(lockedUnit.hint)).toContain('lockedByHost: true');
    expect(lockedUnit.hints).toEqual([lockedUnit.hint]);

    const lockedFilterRes = (await controlWithSaveAs.execute(
      {
        targetId: 'sys-wb',
        action: 'set_filter',
        filterName: lockedFilter,
        filterValue: 'tenant-b',
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(lockedFilterRes.code).toBe('forbidden');
    expect(lockedFilterRes.reason).toBe('locked_by_host');
    expect(String(lockedFilterRes.hint)).toContain('lockedByHost: true');
    expect(lockedFilterRes.hints).toEqual([lockedFilterRes.hint]);

    // 9. Remaining error branches in controlDashboard all carry actionable hints
    const missingUnitWithGroup = (await controlWithSaveAs.execute(
      { targetId: 'sys-wb', action: 'set_time_grouping' },
      callCtx(),
    )) as ToolJsonObject;
    expect(missingUnitWithGroup.code).toBe('invalid_arguments');
    expect(missingUnitWithGroup.allowedUnits).toEqual([
      AggregationDateUnit.DAY,
      AggregationDateUnit.MONTH,
    ]);
    expect(missingUnitWithGroup.hints).toEqual([missingUnitWithGroup.hint]);

    const missingUnitPlain = (await controlWithSaveAs.execute(
      { targetId: 'plain-wb', action: 'set_time_grouping' },
      callCtx(),
    )) as ToolJsonObject;
    expect(missingUnitPlain.code).toBe('invalid_arguments');
    expect(missingUnitPlain.allowedUnits).toBeUndefined();
    expect(missingUnitPlain.hints).toEqual([missingUnitPlain.hint]);

    const unsupportedGrouping = (await controlWithSaveAs.execute(
      {
        targetId: 'plain-wb',
        action: 'set_time_grouping',
        timeUnit: AggregationDateUnit.DAY,
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(unsupportedGrouping.code).toBe('unsupported');
    expect(unsupportedGrouping.hints).toEqual([unsupportedGrouping.hint]);

    sysBoard.holdFilters({ values: { [lockedFilter]: 'tenant-a' } });
    const badUnit = (await controlWithSaveAs.execute(
      {
        targetId: 'sys-wb',
        action: 'set_time_grouping',
        timeUnit: AggregationDateUnit.YEAR,
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(badUnit.code).toBe('validation_failed');
    expect(badUnit.allowedUnits).toEqual([
      AggregationDateUnit.DAY,
      AggregationDateUnit.MONTH,
    ]);
    expect(badUnit.hints).toEqual([badUnit.hint]);

    const abortedRes = (await controlWithSaveAs.execute(
      { targetId: 'sys-wb', action: 'refresh' },
      callCtx(true),
    )) as ToolJsonObject;
    expect(abortedRes.code).toBe('aborted');
    expect(abortedRes.hints).toEqual([abortedRes.hint]);

    const missingFilterWithFields = (await controlWithSaveAs.execute(
      { targetId: 'sys-wb', action: 'set_filter' },
      callCtx(),
    )) as ToolJsonObject;
    expect(missingFilterWithFields.availableFilters).toContain(regionFilter);
    expect(missingFilterWithFields.hints).toEqual([
      missingFilterWithFields.hint,
    ]);

    const missingFilterPlain = (await controlWithSaveAs.execute(
      { targetId: 'plain-wb', action: 'set_filter' },
      callCtx(),
    )) as ToolJsonObject;
    expect(missingFilterPlain.availableFilters).toBeUndefined();
    expect(missingFilterPlain.hints).toEqual([missingFilterPlain.hint]);

    const unknownFilterWithFields = (await controlWithSaveAs.execute(
      {
        targetId: 'sys-wb',
        action: 'set_filter',
        filterName: 'nope',
        filterValue: 'x',
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(unknownFilterWithFields.code).toBe('validation_failed');
    expect(unknownFilterWithFields.availableFilters).toContain(regionFilter);
    expect(unknownFilterWithFields.hints).toEqual([
      unknownFilterWithFields.hint,
    ]);

    const unknownFilterPlain = (await controlWithSaveAs.execute(
      {
        targetId: 'plain-wb',
        action: 'set_filter',
        filterName: 'nope',
        filterValue: 'x',
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(unknownFilterPlain.code).toBe('validation_failed');
    expect(unknownFilterPlain.availableFilters).toBeUndefined();
    expect(unknownFilterPlain.hints).toEqual([unknownFilterPlain.hint]);

    const badDeclaredFilterValue = (await controlWithSaveAs.execute(
      {
        targetId: 'sys-wb',
        action: 'set_filter',
        filterName: amountFilter,
        filterValue: { bad: true },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(badDeclaredFilterValue.code).toBe('validation_failed');
    expect(String(badDeclaredFilterValue.hint)).toContain(amountFilter);
    expect(badDeclaredFilterValue.hints).toEqual([badDeclaredFilterValue.hint]);

    const badCross = (await controlWithSaveAs.execute(
      { targetId: 'sys-wb', action: 'cross_filter' },
      callCtx(),
    )) as ToolJsonObject;
    expect(badCross.hints).toEqual([badCross.hint]);

    const badBrush = (await controlWithSaveAs.execute(
      { targetId: 'sys-wb', action: 'brush_span' },
      callCtx(),
    )) as ToolJsonObject;
    expect(badBrush.hints).toEqual([badBrush.hint]);

    const refreshNoIdWithPanels = (await controlWithSaveAs.execute(
      { targetId: 'sys-wb', action: 'refresh_panel' },
      callCtx(),
    )) as ToolJsonObject;
    expect(refreshNoIdWithPanels.availablePanelIds).toEqual([p1]);
    expect(refreshNoIdWithPanels.hints).toEqual([refreshNoIdWithPanels.hint]);

    const refreshNoIdPlain = (await controlWithSaveAs.execute(
      { targetId: 'plain-wb', action: 'refresh_panel' },
      callCtx(),
    )) as ToolJsonObject;
    expect(refreshNoIdPlain.availablePanelIds).toBeUndefined();
    expect(refreshNoIdPlain.hints).toEqual([refreshNoIdPlain.hint]);

    const openNoIdWithPanels = (await controlWithSaveAs.execute(
      { targetId: 'sys-wb', action: 'open_panel' },
      callCtx(),
    )) as ToolJsonObject;
    expect(openNoIdWithPanels.availablePanelIds).toEqual([p1]);
    expect(openNoIdWithPanels.hints).toEqual([openNoIdWithPanels.hint]);

    const openNoIdPlain = (await controlWithSaveAs.execute(
      { targetId: 'plain-wb', action: 'open_panel' },
      callCtx(),
    )) as ToolJsonObject;
    expect(openNoIdPlain.availablePanelIds).toBeUndefined();
    expect(openNoIdPlain.hints).toEqual([openNoIdPlain.hint]);

    const openNoBridge = (await controlWithSaveAs.execute(
      { targetId: 'shared-wb', action: 'open_panel', panelId: 'p1' },
      callCtx(),
    )) as ToolJsonObject;
    expect(openNoBridge.code).toBe('unsupported');
    expect(openNoBridge.hints).toEqual([openNoBridge.hint]);

    const openNotFoundWithPanels = (await controlWithSaveAs.execute(
      { targetId: 'sys-wb', action: 'open_panel', panelId: 'missing' },
      callCtx(),
    )) as ToolJsonObject;
    expect(openNotFoundWithPanels.code).toBe('not_found');
    expect(openNotFoundWithPanels.availablePanelIds).toEqual([p1]);
    expect(openNotFoundWithPanels.hints).toEqual([openNotFoundWithPanels.hint]);

    const openNotFoundPlain = (await controlWithSaveAs.execute(
      { targetId: 'plain-wb', action: 'open_panel', panelId: 'missing' },
      callCtx(),
    )) as ToolJsonObject;
    expect(openNotFoundPlain.code).toBe('not_found');
    expect(openNotFoundPlain.availablePanelIds).toBeUndefined();
    expect(openNotFoundPlain.hints).toEqual([openNotFoundPlain.hint]);

    const unknownEditAllowed = (await controlWithSaveAs.execute(
      { targetId: 'sys-wb', action: 'nope' },
      callCtx(),
    )) as ToolJsonObject;
    expect(unknownEditAllowed.allowedActions).toContain('enter_edit');
    expect(unknownEditAllowed.hints).toEqual([unknownEditAllowed.hint]);

    const unknownReadOnly = (await controlDraftDisabled.execute(
      { targetId: 'sys-wb', action: 'nope' },
      callCtx(),
    )) as ToolJsonObject;
    expect(unknownReadOnly.allowedActions).not.toContain('enter_edit');
    expect(unknownReadOnly.hints).toEqual([unknownReadOnly.hint]);

    engine.dispose();
  });
});
