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
} from '@ahoo-wang/wow-view-engine';
import type { DashboardDefinition } from '@ahoo-wang/wow-view-engine';
import type { DashboardRuntime } from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import { IN_APP_ONLY, contentUrlProblem } from '../../src/view/contentUrls.js';
import { handleDraftEdit } from '../../src/view/controlDashboardDraft.js';
import { lookupFromDashboardFilter } from '../../src/view/lookupDashboard.js';
import type { DashboardSurfaceBinding } from '../../src/view/types.js';
import { ordersDefinition } from '../fixtures.js';

function callCtx(aborted = false): ToolCallContext {
  const controller = new AbortController();
  if (aborted) controller.abort();
  return { signal: controller.signal };
}

describe('dashboard_control, controlDashboardDraft, and lookupDashboard coverage', () => {
  it('covers controlDashboard edge branches (non-string action, unresolved surface, null filterValue, non-held validation failure, unset timeUnit, missing openPanelInWorkbench)', async () => {
    const def = ordersDefinition();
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

    const engine = new ViewEngine({
      resources: [
        { definition: def, source: memorySource([]) },
        { definition: boardDef },
      ],
      store: new MemoryViewStore(),
    });

    const registry = createViewToolRegistry();
    const tools = createViewEngineTools({
      registry,
      allowDashboardDraftEdit: true,
    });
    const dashCtrl = tools.find(t => t.name === 'dashboard_control')!;

    // No dashboard registered -> resolveSurfaceOrError fails
    const noSurface = (await dashCtrl.execute(
      { action: 'refresh' },
      callCtx(),
    )) as ToolJsonObject;
    expect(noSurface.ok).toBe(false);
    expect(noSurface.code).toBe('not_found');

    const dash = (await engine.open(
      'system:ops-board:main',
    )) as DashboardRuntime;
    dash.setBuilding(true);
    const regionFilterName = dash.addFilter({ label: 'Region', type: 'text' })!;
    dash.setBuilding(false);
    const unreg = registry.registerSurface({
      kind: 'dashboard',
      targetId: 'dash-ctrl',
      surfaceRole: 'workbench',
      runtime: dash,
      engine,
    });

    // Non-string action -> unsupported
    const nonString = (await dashCtrl.execute(
      { action: 42 as unknown as string },
      callCtx(),
    )) as ToolJsonObject;
    expect(nonString.ok).toBe(false);
    expect(nonString.code).toBe('invalid_arguments');

    // set_filter with omitted filterValue -> passes null
    const clearOne = (await dashCtrl.execute(
      { action: 'set_filter', filterName: regionFilterName },
      callCtx(),
    )) as ToolJsonObject;
    expect(clearOne.ok).toBe(true);
    expect(clearOne.value).toBeNull();

    // set_filter with non-held validation issue (unknown filter name) -> validation_failed
    const invalidFilter = (await dashCtrl.execute(
      {
        action: 'set_filter',
        filterName: 'unknown_filter',
        filterValue: 'east',
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(invalidFilter.ok).toBe(false);
    expect(invalidFilter.code).toBe('validation_failed');
    expect(Array.isArray(invalidFilter.issues)).toBe(true);

    // set_time_grouping on a dashboard without timeGrouping returns unsupported
    const unitRes = (await dashCtrl.execute(
      { action: 'set_time_grouping', timeUnit: 'month' },
      callCtx(),
    )) as ToolJsonObject;
    expect(unitRes.ok).toBe(false);
    expect(unitRes.code).toBe('unsupported');

    // open_panel without openPanelInWorkbench callback -> unsupported
    const openNoBridge = (await dashCtrl.execute(
      { action: 'open_panel', panelId: 'p1' },
      callCtx(),
    )) as ToolJsonObject;
    expect(openNoBridge.ok).toBe(false);
    expect(openNoBridge.code).toBe('unsupported');

    unreg();
    engine.dispose();
  });

  it('covers controlDashboardDraft URL checks, markdown regex branches, add/duplicate/tab/filter refusals & defaults, and unsupported edit action', async () => {
    // A relative path without a leading slash or a scheme
    expect(contentUrlProblem('docs.html', IN_APP_ONLY)).toBeNull();
    expect(contentUrlProblem('docs/guide.html?x=1:2', IN_APP_ONLY)).toBeNull();
    expect(contentUrlProblem('123:bad', IN_APP_ONLY)).not.toBeNull();
    expect(contentUrlProblem('foo_bar:baz/qux', IN_APP_ONLY)).not.toBeNull();

    const def = ordersDefinition();
    const boardDef: DashboardDefinition = {
      id: 'draft-board',
      kind: 'dashboard',
      title: 'Draft Board',
      views: [
        {
          id: 'main',
          title: 'Main',
          config: emptyDashboardConfig(),
        },
      ],
    };

    const engine = new ViewEngine({
      resources: [
        { definition: def, source: memorySource([]) },
        { definition: boardDef },
      ],
      store: new MemoryViewStore(),
    });
    const dash = (await engine.open(
      'system:draft-board:main',
    )) as DashboardRuntime;
    const registry = createViewToolRegistry();
    const binding: DashboardSurfaceBinding = {
      kind: 'dashboard',
      targetId: 'draft-dash',
      surfaceRole: 'workbench',
      runtime: dash,
      engine,
      editable: true,
    };
    const unreg = registry.registerSurface(binding);
    const tools = createViewEngineTools({
      registry,
      allowDashboardDraftEdit: true,
    });
    const dashCtrl = tools.find(t => t.name === 'dashboard_control')!;

    // Markdown single-quoted and unquoted HTML href attributes -> not links
    const singleQuotedHtml = (await dashCtrl.execute(
      {
        action: 'add_panel',
        panelSpec: {
          kind: 'markdown',
          content: "<a href='javascript:alert(1)'>bad</a>",
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    // Raw HTML is never drawn as an element: its href is no link.
    expect(singleQuotedHtml.ok).toBe(true);

    const unquotedHtml = (await dashCtrl.execute(
      {
        action: 'add_panel',
        panelSpec: {
          kind: 'markdown',
          content: '<a href=javascript:alert(1)>bad</a>',
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(unquotedHtml.ok).toBe(true);

    // manage_tab add with non-string title -> runtime.addTab('', 'Overview') returns null -> refused
    const emptyTitleTab = (await dashCtrl.execute(
      {
        action: 'manage_tab',
        tabSpec: { op: 'add' },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(emptyTitleTab.ok).toBe(false);
    expect(emptyTitleTab.code).toBe('refused');

    // manage_tab add with valid title -> succeeds
    const addedTab = (await dashCtrl.execute(
      {
        action: 'manage_tab',
        tabSpec: { op: 'add', title: 'Details' },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(addedTab.ok).toBe(true);
    const tabId = addedTab.tabId as string;

    // add_panel with explicit tabId placement
    const addedInTab = (await dashCtrl.execute(
      {
        action: 'add_panel',
        tabId,
        panelSpec: {
          kind: 'markdown',
          content: 'Hello safe [link](docs.html)',
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(addedInTab.ok).toBe(true);

    // add_panel refusal when runtime.addPanel returns null
    const addPanelSpy = vi.spyOn(dash, 'addPanel').mockReturnValueOnce(null);
    const addRefused = (await dashCtrl.execute(
      {
        action: 'add_panel',
        panelSpec: { kind: 'markdown', content: 'ok' },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(addRefused.ok).toBe(false);
    expect(addRefused.code).toBe('refused');
    addPanelSpy.mockRestore();

    // duplicate_panel refusal for unknown panelId
    const dupRefused = (await dashCtrl.execute(
      { action: 'duplicate_panel', panelId: 'missing-panel' },
      callCtx(),
    )) as ToolJsonObject;
    expect(dupRefused.ok).toBe(false);
    expect(dupRefused.code).toBe('refused');

    // manage_tab non-matching op / missing fields now return invalid_arguments
    expect(
      (
        (await dashCtrl.execute(
          { action: 'manage_tab', tabSpec: { op: 'rename', tabId } },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('invalid_arguments');
    expect(
      (
        (await dashCtrl.execute(
          { action: 'manage_tab', tabSpec: { op: 'move', tabId } },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('invalid_arguments');
    expect(
      (
        (await dashCtrl.execute(
          { action: 'manage_tab', tabSpec: { op: 'other', tabId } },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('invalid_arguments');

    // manage_filter add with name-only (no label, no type) & no label/no name ('Filter' default)
    const fFromName = (await dashCtrl.execute(
      { action: 'manage_filter', filterSpec: { op: 'add', name: 'region' } },
      callCtx(),
    )) as ToolJsonObject;
    expect(fFromName.ok).toBe(true);
    const fName = fFromName.filterName as string;

    const fDefault = (await dashCtrl.execute(
      { action: 'manage_filter', filterSpec: { op: 'add' } },
      callCtx(),
    )) as ToolJsonObject;
    expect(fDefault.ok).toBe(true);

    // manage_filter add refusal when runtime.addFilter returns null
    const addFilterSpy = vi.spyOn(dash, 'addFilter').mockReturnValueOnce(null);
    const filterRefused = (await dashCtrl.execute(
      { action: 'manage_filter', filterSpec: { op: 'add', label: 'X' } },
      callCtx(),
    )) as ToolJsonObject;
    expect(filterRefused.ok).toBe(false);
    expect(filterRefused.code).toBe('refused');
    addFilterSpy.mockRestore();

    // manage_filter missing required fields / unknown op now return invalid_arguments
    for (const op of [
      'update',
      'rename',
      'retype',
      'bind',
      'unbind',
      'other',
    ]) {
      expect(
        (
          (await dashCtrl.execute(
            { action: 'manage_filter', filterSpec: { op, name: fName } },
            callCtx(),
          )) as ToolJsonObject
        ).code,
      ).toBe('invalid_arguments');
    }

    // handleDraftEdit direct fallback for unsupported edit action
    const unsupportedEdit = handleDraftEdit(
      binding,
      'totally_unknown',
      {},
      IN_APP_ONLY,
    );
    expect(unsupportedEdit.ok).toBe(false);
    expect(unsupportedEdit.code).toBe('invalid_arguments');

    unreg();
    engine.dispose();
  });

  it('covers lookupDashboard static option match by value, engine.optionSource fallback with cursor/no-nextCursor, and thrown optionSource catch', async () => {
    const def = ordersDefinition();
    const boardDef: DashboardDefinition = {
      id: 'lookup-board',
      kind: 'dashboard',
      title: 'Lookup Board',
      views: [
        {
          id: 'main',
          title: 'Main',
          config: emptyDashboardConfig(),
        },
      ],
    };

    const searchSpy = vi.fn(
      async (req: { query: string; cursor?: string }) => ({
        items: [
          {
            value: 'c1',
            label: `Found:${req.query}:${req.cursor ?? ''}`,
            // Untyped runtime extras must not be forwarded by dashboard remote_options (#10472)
            ...({ group: 'VIP', disabled: true } as Record<string, unknown>),
          },
        ],
        nextCursor: null as string | null,
      }),
    );

    const engine = new ViewEngine({
      resources: [
        { definition: def, source: memorySource([]) },
        { definition: boardDef },
      ],
      optionSource: name => {
        if (name === 'customers') {
          return {
            search: searchSpy,
            resolve: async () => [],
          };
        }
        return {
          search: async () => ({ items: [], nextCursor: null }),
          resolve: async () => [],
        };
      },
      store: new MemoryViewStore(),
    });
    const dash = (await engine.open(
      'system:lookup-board:main',
    )) as DashboardRuntime;
    dash.setBuilding(true);
    const regionName = dash.addFilter({ label: 'Region', type: 'text' })!;
    dash.setFilterOptions(regionName, [
      { value: 'us-west-2', label: 'Oregon' },
      { value: 'eu-central-1', label: 'Frankfurt' },
    ]);
    const custName = dash.addFilter({ label: 'Customer', type: 'id' })!;
    const brokenName = dash.addFilter({ label: 'Broken', type: 'id' })!;
    dash.setBuilding(false);

    // Attach remote references on the dashboard filter field definitions for lookup testing
    const origFields = dash.fields;
    vi.spyOn(dash, 'fields', 'get').mockReturnValue(
      origFields.map(f => {
        if (f.name === custName) return { ...f, remote: 'customers' };
        if (f.name === brokenName)
          return { ...f, remote: 'unregistered_source' };
        return f;
      }),
    );

    const signal = new AbortController().signal;

    // 1. Static option match by option.value (not label)
    const byVal = await lookupFromDashboardFilter(
      dash,
      engine,
      regionName,
      'west-2',
      undefined,
      10,
      signal,
    );
    expect(byVal.ok).toBe(true);
    expect(byVal.items).toEqual([{ value: 'us-west-2', label: 'Oregon' }]);

    // 2. runtime.optionSource returns null -> falls back to engine.optionSource with cursor & without cursor
    const optSrcSpy = vi.spyOn(dash, 'optionSource').mockReturnValue(null);
    const remoteRes = await lookupFromDashboardFilter(
      dash,
      engine,
      custName,
      'ac',
      'cur-2',
      10,
      signal,
    );
    expect(remoteRes.ok).toBe(true);
    expect(remoteRes.mode).toBe('remote_options');
    expect(remoteRes.items).toEqual([{ value: 'c1', label: 'Found:ac:cur-2' }]);
    expect(remoteRes.nextCursor).toBeNull();
    expect(searchSpy).toHaveBeenCalledWith(
      { query: 'ac', cursor: 'cur-2' },
      { signal },
    );
    const remoteNoCursor = await lookupFromDashboardFilter(
      dash,
      engine,
      custName,
      'ac',
      undefined,
      10,
      signal,
    );
    expect(remoteNoCursor.ok).toBe(true);
    expect(searchSpy).toHaveBeenCalledWith({ query: 'ac' }, { signal });
    optSrcSpy.mockRestore();

    // 3. runtime.optionSource returns null AND engine.optionSource throws -> caught, falls through to unsupported
    const optSrcSpy2 = vi.spyOn(dash, 'optionSource').mockReturnValueOnce(null);
    const engineOptSpy = vi
      .spyOn(engine, 'optionSource')
      .mockImplementationOnce(() => {
        throw new Error('no such option source');
      });
    const brokenRes = await lookupFromDashboardFilter(
      dash,
      engine,
      brokenName,
      'q',
      undefined,
      10,
      signal,
    );
    expect(brokenRes.ok).toBe(false);
    expect(brokenRes.code).toBe('unsupported');
    optSrcSpy2.mockRestore();
    engineOptSpy.mockRestore();

    engine.dispose();
  });

  async function openStrictBoard() {
    const def = ordersDefinition();
    const boardDef: DashboardDefinition = {
      id: 'strict-board',
      kind: 'dashboard',
      title: 'Strict Board',
      views: [{ id: 'main', title: 'Main', config: emptyDashboardConfig() }],
    };
    const engine = new ViewEngine({
      resources: [
        { definition: def, source: memorySource([]) },
        { definition: boardDef },
      ],
      store: new MemoryViewStore(),
    });
    const dash = (await engine.open(
      'system:strict-board:main',
    )) as DashboardRuntime;
    const registry = createViewToolRegistry();
    const unreg = registry.registerSurface({
      kind: 'dashboard',
      targetId: 'strict-dash',
      surfaceRole: 'workbench',
      runtime: dash,
      engine,
      editable: true,
    });
    const tools = createViewEngineTools({
      registry,
      allowDashboardDraftEdit: true,
    });
    const dashCtrl = tools.find(t => t.name === 'dashboard_control')!;
    const secondTab = (await dashCtrl.execute(
      { action: 'manage_tab', tabSpec: { op: 'add', title: 'Second' } },
      callCtx(),
    )) as ToolJsonObject;
    expect(secondTab.ok).toBe(true);
    return {
      engine,
      dash,
      dashCtrl,
      firstTabId: dash.getSnapshot().draft.tabs[0].id,
      secondTabId: secondTab.tabId as string,
      cleanup: () => {
        unreg();
        engine.dispose();
      },
    };
  }

  it('add_panel reads panelSpec.tabId, refuses conflicting tabIds, and refuses layout/presentation/click before adding', async () => {
    const { dash, dashCtrl, firstTabId, secondTabId, cleanup } =
      await openStrictBoard();
    try {
      // 1. panelSpec.tabId used when top-level tabId is absent
      const viewInSecondTab = (await dashCtrl.execute(
        {
          action: 'add_panel',
          panelSpec: {
            kind: 'view',
            instanceId: 'system:orders:all',
            tabId: secondTabId,
          },
        },
        callCtx(),
      )) as ToolJsonObject;
      expect(viewInSecondTab.ok).toBe(true);
      const viewPanelId = viewInSecondTab.panelId as string;
      expect(
        dash.getSnapshot().draft.panels.find(p => p.id === viewPanelId)?.tab,
      ).toBe(secondTabId);

      // 2. Matching top-level tabId and panelSpec.tabId succeeds
      const matchingTab = (await dashCtrl.execute(
        {
          action: 'add_panel',
          tabId: secondTabId,
          panelSpec: {
            kind: 'heading',
            content: 'Matched',
            tabId: secondTabId,
          },
        },
        callCtx(),
      )) as ToolJsonObject;
      expect(matchingTab.ok).toBe(true);

      const countBefore = dash.getSnapshot().draft.panels.length;

      // 3. Unknown panelSpec.tabId -> not_found, no panel added
      const unknownSpecTab = (await dashCtrl.execute(
        {
          action: 'add_panel',
          panelSpec: { kind: 'heading', content: 'Hi', tabId: 'ghost-tab' },
        },
        callCtx(),
      )) as ToolJsonObject;
      expect(unknownSpecTab).toMatchObject({ ok: false, code: 'not_found' });
      expect(dash.getSnapshot().draft.panels.length).toBe(countBefore);

      // 4. Differing tabId and panelSpec.tabId -> invalid_arguments, no panel added
      const conflictingTabs = (await dashCtrl.execute(
        {
          action: 'add_panel',
          tabId: firstTabId,
          panelSpec: { kind: 'heading', content: 'Hi', tabId: secondTabId },
        },
        callCtx(),
      )) as ToolJsonObject;
      expect(conflictingTabs).toMatchObject({
        ok: false,
        code: 'invalid_arguments',
      });
      expect(dash.getSnapshot().draft.panels.length).toBe(countBefore);

      // 5. layout, presentation, click refused before adding with update_panel hint
      const rejectedExtras: ToolJsonObject[] = [
        { layout: { x: 0, y: 0, w: 12, h: 6 } },
        { presentation: { chrome: 'plain' } },
        { click: { kind: 'url', url: '/orders' } },
      ];
      for (const extra of rejectedExtras) {
        const refusedAdd = (await dashCtrl.execute(
          {
            action: 'add_panel',
            panelSpec: {
              kind: 'view',
              instanceId: 'system:orders:all',
              ...extra,
            },
          },
          callCtx(),
        )) as ToolJsonObject;
        expect(refusedAdd).toMatchObject({
          ok: false,
          code: 'invalid_arguments',
          hint: expect.stringContaining('update_panel'),
        });
        expect(dash.getSnapshot().draft.panels.length).toBe(countBefore);
      }
    } finally {
      cleanup();
    }
  });

  it('manage_filter bind refuses missing or incompatible panelField and accepts a valid bind wiring no other panel', async () => {
    const { dashCtrl, cleanup } = await openStrictBoard();
    try {
      const added = (await dashCtrl.execute(
        {
          action: 'add_panel',
          panelSpec: { kind: 'view', instanceId: 'system:orders:all' },
        },
        callCtx(),
      )) as ToolJsonObject;
      expect(added.ok).toBe(true);
      const viewPanelId = added.panelId as string;

      const textFilter = (await dashCtrl.execute(
        {
          action: 'manage_filter',
          filterSpec: { op: 'add', label: 'Status', type: 'text' },
        },
        callCtx(),
      )) as ToolJsonObject;
      expect(textFilter.ok).toBe(true);
      const filterName = textFilter.filterName as string;

      // 1. Missing / misspelled field -> refused, naming the field
      const missingFieldBind = (await dashCtrl.execute(
        {
          action: 'manage_filter',
          filterSpec: {
            op: 'bind',
            name: filterName,
            panelId: viewPanelId,
            panelField: 'nonexistent_field',
          },
        },
        callCtx(),
      )) as ToolJsonObject;
      expect(missingFieldBind).toMatchObject({
        ok: false,
        code: 'refused',
        message: expect.stringContaining('nonexistent_field'),
      });

      // 2. Field of an incompatible type (number field for text filter) -> refused, naming the field
      const wrongTypeBind = (await dashCtrl.execute(
        {
          action: 'manage_filter',
          filterSpec: {
            op: 'bind',
            name: filterName,
            panelId: viewPanelId,
            panelField: 'amount',
          },
        },
        callCtx(),
      )) as ToolJsonObject;
      expect(wrongTypeBind).toMatchObject({
        ok: false,
        code: 'refused',
        message: expect.stringContaining('amount'),
      });

      // 3. Valid bind that wires no other panel -> ok: true, connectedPanels: []
      const validBind = (await dashCtrl.execute(
        {
          action: 'manage_filter',
          filterSpec: {
            op: 'bind',
            name: filterName,
            panelId: viewPanelId,
            panelField: 'status',
          },
        },
        callCtx(),
      )) as ToolJsonObject;
      expect(validBind).toMatchObject({
        ok: true,
        action: 'manage_filter',
        op: 'bind',
        filterName,
        connectedPanels: [],
      });
    } finally {
      cleanup();
    }
  });

  it('update_panel refuses presentation/click/instanceId on content panels and owned on any panel before mutating, keeping URL check first', async () => {
    const { dash, dashCtrl, cleanup } = await openStrictBoard();
    try {
      const viewAdded = (await dashCtrl.execute(
        {
          action: 'add_panel',
          panelSpec: {
            kind: 'view',
            title: 'Original View',
            instanceId: 'system:orders:all',
          },
        },
        callCtx(),
      )) as ToolJsonObject;
      const viewPanelId = viewAdded.panelId as string;

      const headingAdded = (await dashCtrl.execute(
        {
          action: 'add_panel',
          panelSpec: {
            kind: 'heading',
            title: 'Original Heading',
            content: 'Hi',
          },
        },
        callCtx(),
      )) as ToolJsonObject;
      const headingId = headingAdded.panelId as string;

      const badPatches: ToolJsonObject[] = [
        { title: 'Should Not Apply', presentation: { chrome: 'plain' } },
        { title: 'Should Not Apply', click: { kind: 'url', url: '/orders' } },
        { title: 'Should Not Apply', instanceId: 'system:orders:all' },
        {
          title: 'Should Not Apply',
          owned: { definitionId: 'orders', config: {} },
        },
      ];
      for (const badPatch of badPatches) {
        const res = (await dashCtrl.execute(
          {
            action: 'update_panel',
            panelId: headingId,
            panelSpec: badPatch,
          },
          callCtx(),
        )) as ToolJsonObject;
        expect(res.ok).toBe(false);
        expect(res.code).toBe('unsupported');
        expect(
          dash.getSnapshot().draft.panels.find(p => p.id === headingId)?.title,
        ).toBe('Original Heading');
      }

      // URL check stays in front of view-only rejection on content panels
      const badClickUrlOnContent = (await dashCtrl.execute(
        {
          action: 'update_panel',
          panelId: headingId,
          panelSpec: { click: { kind: 'url', url: 'javascript:alert(1)' } },
        },
        callCtx(),
      )) as ToolJsonObject;
      expect(badClickUrlOnContent).toMatchObject({
        ok: false,
        code: 'invalid_arguments',
        message: expect.stringContaining('refused'),
      });

      // owned refused on view panel too before mutating title
      const ownedOnView = (await dashCtrl.execute(
        {
          action: 'update_panel',
          panelId: viewPanelId,
          panelSpec: {
            title: 'Should Not Rename View',
            owned: { definitionId: 'orders', config: {} },
          },
        },
        callCtx(),
      )) as ToolJsonObject;
      expect(ownedOnView).toMatchObject({ ok: false, code: 'unsupported' });
      expect(
        dash.getSnapshot().draft.panels.find(p => p.id === viewPanelId)?.title,
      ).toBe('Original View');
    } finally {
      cleanup();
    }
  });

  it('show_tab and refresh_panel answer not_found for unknown ids while keeping tabId: null valid', async () => {
    const { dashCtrl, secondTabId, cleanup } = await openStrictBoard();
    try {
      const added = (await dashCtrl.execute(
        {
          action: 'add_panel',
          panelSpec: { kind: 'view', instanceId: 'system:orders:all' },
        },
        callCtx(),
      )) as ToolJsonObject;
      const viewPanelId = added.panelId as string;

      expect(
        await dashCtrl.execute(
          { action: 'show_tab', tabId: 'missing-tab' },
          callCtx(),
        ),
      ).toMatchObject({ ok: false, code: 'not_found' });

      expect(
        await dashCtrl.execute({ action: 'show_tab', tabId: null }, callCtx()),
      ).toMatchObject({ ok: true, action: 'show_tab' });

      expect(
        await dashCtrl.execute(
          { action: 'show_tab', tabId: secondTabId },
          callCtx(),
        ),
      ).toMatchObject({
        ok: true,
        action: 'show_tab',
        activeTabId: secondTabId,
      });

      expect(
        await dashCtrl.execute(
          { action: 'refresh_panel', panelId: 'missing-panel' },
          callCtx(),
        ),
      ).toMatchObject({ ok: false, code: 'not_found' });

      expect(
        await dashCtrl.execute(
          { action: 'refresh_panel', panelId: viewPanelId },
          callCtx(),
        ),
      ).toMatchObject({
        ok: true,
        action: 'refresh_panel',
        panelId: viewPanelId,
      });
    } finally {
      cleanup();
    }
  });

  it('reports board draft issues on edit and inspect, stops panels, and distinguishes loading vs deleted panel views (#10702)', async () => {
    const def = ordersDefinition();
    const boardDef: DashboardDefinition = {
      id: 'ops-board',
      kind: 'dashboard',
      title: 'Ops Board',
      views: [
        {
          id: 'main',
          title: 'Main',
          config: {
            ...emptyDashboardConfig(),
            panels: [
              {
                id: 'p-orders',
                kind: 'view',
                title: 'Orders',
                instanceId: 'system:orders:all',
                bindings: [],
                layout: { x: 0, y: 0, w: 12, h: 4 },
              },
            ],
          },
        },
      ],
    };

    const store = new MemoryViewStore();
    let releaseMissing!: () => void;
    const missingHeld = new Promise<void>(resolve => {
      releaseMissing = resolve;
    });
    const realGet = store.get.bind(store);
    vi.spyOn(store, 'get').mockImplementation(async (id, options) => {
      if (id === 'deleted-view') await missingHeld;
      return realGet(id, options);
    });

    const engine = new ViewEngine({
      resources: [
        { definition: def, source: memorySource([]) },
        { definition: boardDef },
      ],
      store,
    });
    const registry = createViewToolRegistry();
    const tools = createViewEngineTools({
      registry,
      allowDashboardDraftEdit: true,
    });
    const dashCtrl = tools.find(t => t.name === 'dashboard_control')!;
    const inspect = tools.find(t => t.name === 'view_inspect')!;

    const dash = (await engine.open(
      'system:ops-board:main',
    )) as DashboardRuntime;
    await vi.waitFor(() =>
      expect(dash.panelRuntime('p-orders')?.getSnapshot().query.status).toBe(
        'success',
      ),
    );
    const unreg = registry.registerSurface({
      kind: 'dashboard',
      targetId: 'dash-issues',
      surfaceRole: 'workbench',
      runtime: dash,
      engine,
    });

    try {
      // 1. Adding a required filter without default reports error in edit answer & view_inspect, and stops panels.
      const addedFilter = (await dashCtrl.execute(
        {
          action: 'manage_filter',
          filterSpec: {
            op: 'add',
            label: 'Region',
            type: 'text',
            required: true,
          },
        },
        callCtx(),
      )) as ToolJsonObject;
      expect(addedFilter.ok).toBe(true);
      expect(addedFilter.issues).toContainEqual(
        expect.objectContaining({
          severity: 'error',
          code: 'dashboard.field.required-no-default',
        }),
      );

      const badBoard = (await inspect.execute(
        { targetId: 'dash-issues' },
        callCtx(),
      )) as ToolJsonObject;
      expect(badBoard.issues).toContainEqual(
        expect.objectContaining({
          severity: 'error',
          code: 'dashboard.field.required-no-default',
        }),
      );
      const badPanels = badBoard.panels as readonly ToolJsonObject[];
      expect(badPanels.some(p => p.status === 'ready')).toBe(false);
      expect(badPanels[0].status).toBe('error');

      const badPanelDetail = (await inspect.execute(
        { targetId: 'dash-issues', panelId: 'p-orders' },
        callCtx(),
      )) as ToolJsonObject;
      expect(badPanelDetail.panelDetail).toMatchObject({
        ok: false,
        code: 'unsupported',
        issues: expect.arrayContaining([
          expect.objectContaining({
            code: 'dashboard.field.required-no-default',
          }),
        ]),
      });

      // Giving the required filter a default clears issues on both edit answer and view_inspect.
      const fixedFilter = (await dashCtrl.execute(
        {
          action: 'manage_filter',
          filterSpec: {
            op: 'update',
            name: addedFilter.filterName as string,
            defaultValue: ['CN'],
          },
        },
        callCtx(),
      )) as ToolJsonObject;
      expect(fixedFilter.ok).toBe(true);
      expect(fixedFilter.issues).toBeUndefined();

      await vi.waitFor(() =>
        expect(dash.panelRuntime('p-orders')?.getSnapshot().query.status).toBe(
          'success',
        ),
      );
      const soundBoard = (await inspect.execute(
        { targetId: 'dash-issues' },
        callCtx(),
      )) as ToolJsonObject;
      expect(soundBoard.issues).toBeUndefined();
      const soundPanels = soundBoard.panels as readonly ToolJsonObject[];
      expect(soundPanels[0].status).toBe('ready');

      // 2. Adding a panel whose saved view is being read shows loading with no issues;
      //    once deleted/missing resolves, it shows error with dashboard.panel.unavailable.
      const addedDeleted = (await dashCtrl.execute(
        {
          action: 'add_panel',
          panelSpec: { kind: 'view', instanceId: 'deleted-view' },
        },
        callCtx(),
      )) as ToolJsonObject;
      expect(addedDeleted.ok).toBe(true);
      const deletedPanelId = addedDeleted.panelId as string;

      const loadingBoard = (await inspect.execute(
        { targetId: 'dash-issues' },
        callCtx(),
      )) as ToolJsonObject;
      const loadingPanel = (
        loadingBoard.panels as readonly ToolJsonObject[]
      ).find(p => p.id === deletedPanelId)!;
      expect(loadingPanel.status).toBe('loading');
      expect(loadingPanel.issues).toBeUndefined();

      releaseMissing();
      await vi.waitFor(() => expect(dash.getSnapshot().resolving).toBe(false));

      const missingBoard = (await inspect.execute(
        { targetId: 'dash-issues' },
        callCtx(),
      )) as ToolJsonObject;
      const missingPanel = (
        missingBoard.panels as readonly ToolJsonObject[]
      ).find(p => p.id === deletedPanelId)!;
      expect(missingPanel.status).toBe('error');
      expect(missingPanel.issues).toContainEqual(
        expect.objectContaining({
          severity: 'warning',
          code: 'dashboard.panel.unavailable',
        }),
      );

      const missingDetail = (await inspect.execute(
        { targetId: 'dash-issues', panelId: deletedPanelId },
        callCtx(),
      )) as ToolJsonObject;
      expect(missingDetail.panelDetail).toMatchObject({
        ok: false,
        code: 'unsupported',
        issues: expect.arrayContaining([
          expect.objectContaining({
            severity: 'warning',
            code: 'dashboard.panel.unavailable',
          }),
        ]),
      });
    } finally {
      unreg();
    }
  });
});
