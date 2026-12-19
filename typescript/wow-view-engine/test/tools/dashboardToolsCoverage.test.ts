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
} from '@ahoo-wang/wow-client/dsl';
import {
  MemoryViewStore,
  ViewEngine,
  emptyDashboardConfig,
} from '../../src/index.js';
import type { DashboardDefinition } from '../../src/model/index.js';
import type { DashboardRuntime } from '../../src/runtime/index.js';
import { memorySource } from '../../src/testing/index.js';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/tools/index.js';
import { IN_APP_ONLY, contentUrlProblem } from '../../src/tools/contentUrls.js';
import { handleDraftEdit } from '../../src/tools/controlDashboardDraft.js';
import { lookupFromDashboardFilter } from '../../src/tools/lookupDashboard.js';
import type { DashboardSurfaceBinding } from '../../src/tools/types.js';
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

    // Markdown single-quoted and unquoted HTML href attributes -> rejected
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
    expect(singleQuotedHtml.ok).toBe(false);
    expect(singleQuotedHtml.code).toBe('invalid_arguments');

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
    expect(unquotedHtml.ok).toBe(false);
    expect(unquotedHtml.code).toBe('invalid_arguments');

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
          { value: 'c1', label: `Found:${req.query}:${req.cursor ?? ''}` },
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
});
