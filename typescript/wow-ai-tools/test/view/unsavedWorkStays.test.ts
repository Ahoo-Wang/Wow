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

/**
 * No tool discards the user's unsaved work on the model's word: a draft
 * that differs from its saved view, a form field the user edited. The tool
 * refuses and the model asks the user to save or discard in the interface.
 */

import { describe, expect, it, vi } from 'vitest';
import {
  AggregationGroupType,
  AggregationMetricType,
} from '@ahoo-wang/wow-client/dsl';
import type {
  ToolCallContext,
  ToolJsonObject,
  WowTool,
} from '../../src/core/contract.js';
import {
  emptyDashboardConfig,
  MemoryViewStore,
  ViewEngine,
  type AnalysisViewConfig,
  type DataViewDefinition,
} from '@ahoo-wang/wow-view-engine';
import type { RecordViewRuntime } from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import {
  createViewEngineTools,
  createViewToolRegistry,
  type FormToolHandle,
  type ViewToolRegistry,
  type WorkbenchSwitchResult,
} from '../../src/view/index.js';
import { createViewExploreTool } from '../../src/view/exploreView.js';
import { UNSAVED_WORK_HINT } from '../../src/view/unsavedWork.js';
import { waitForRuntimeQueryOutcome } from '../../src/view/wait.js';
import { analysisConfig, ordersDefinition, recordConfig } from '../fixtures.js';

function bindingOf(registry: ViewToolRegistry, targetId: string) {
  const resolved = registry.resolveSurface(targetId);
  if (resolved.status !== 'ok') throw new Error(`no surface ${targetId}`);
  return resolved.entry.binding;
}

function ctx(): ToolCallContext {
  return { signal: new AbortController().signal };
}

async function recordSurface() {
  const engine = new ViewEngine({
    resources: [
      {
        definition: ordersDefinition(),
        source: memorySource([
          { id: 'o1', status: 'NEW', amount: 10 },
          { id: 'o2', status: 'PAID', amount: 20 },
        ]),
      },
    ],
    store: new MemoryViewStore(),
  });
  const runtime = (await engine.open('system:orders:all')) as RecordViewRuntime;
  // A switch that refuses while the draft is dirty.
  const switchView = vi.fn(
    (instanceId: string): Promise<WorkbenchSwitchResult> => {
      if (runtime.getSnapshot().dirty) {
        return Promise.resolve({
          ok: false,
          blockedBy: 'dirty',
          message: 'Current view has unsaved changes.',
        });
      }
      return Promise.resolve({ ok: true, instanceId, title: instanceId });
    },
  );
  const registry: ViewToolRegistry = createViewToolRegistry();
  registry.registerSurface({
    kind: 'record',
    targetId: 'orders',
    surfaceRole: 'workbench',
    engine,
    runtime,
    switchView,
  });
  const tools = createViewEngineTools({ registry, profile: 'full' });
  const tool = (name: string): WowTool => tools.find(t => t.name === name)!;
  const run = async (name: string, args: ToolJsonObject) =>
    (await tool(name).execute(args, ctx())) as ToolJsonObject;
  // The user's unsaved edit: a page size chosen in the view.
  const edit = () => {
    runtime.edit({ pageSize: 7 });
    expect(runtime.getSnapshot().dirty).toBe(true);
  };
  return { engine, runtime, registry, switchView, tool, run, edit };
}

describe('view_query keeps the user’s unsaved draft', () => {
  it.each([
    ['reset', { reset: true }],
    ['reset with a refresh', { reset: true, refresh: true }],
  ])('refuses a %s while the draft has unsaved changes', async (_n, args) => {
    const { runtime, run, edit } = await recordSurface();
    edit();
    const out = await run('view_query', { targetId: 'orders', ...args });
    expect(out.ok).toBe(false);
    expect(out.code).toBe('blocked_dirty');
    expect(out.hint).toBe(UNSAVED_WORK_HINT);
    expect(runtime.getSnapshot().dirty).toBe(true);
    expect(runtime.getSnapshot().draft.pageSize).toBe(7);
  });

  it('still resets a draft that has nothing unsaved', async () => {
    const { run } = await recordSurface();
    const out = await run('view_query', { targetId: 'orders', reset: true });
    expect(out.ok).toBe(true);
  });

  it('switches no view over unsaved changes with forceDiscardDirty: true, which is no argument', async () => {
    const { runtime, run, edit, switchView } = await recordSurface();
    edit();
    const out = await run('view_query', {
      targetId: 'orders',
      presetId: 'system:orders:by-status',
      forceDiscardDirty: true,
    });
    expect(out.code).toBe('invalid_arguments');
    expect(switchView).not.toHaveBeenCalled();
    expect(runtime.getSnapshot().draft.pageSize).toBe(7);
  });

  it('switches no view over unsaved changes', async () => {
    const { runtime, run, edit, switchView } = await recordSurface();
    edit();
    const out = await run('view_query', {
      targetId: 'orders',
      presetId: 'system:orders:by-status',
    });
    expect(out.code).toBe('blocked_dirty');
    expect(out.hint).toBe(UNSAVED_WORK_HINT);
    expect(switchView).toHaveBeenCalledWith('system:orders:by-status');
    expect(runtime.getSnapshot().draft.pageSize).toBe(7);
  });

  it('offers no argument that discards unsaved changes', async () => {
    const { tool } = await recordSurface();
    expect(JSON.stringify(tool('view_query').parameters)).not.toMatch(
      /discard unsaved|forceDiscard/i,
    );
  });
});

async function exploreSetup() {
  const byWh: AnalysisViewConfig = {
    ...analysisConfig(),
    groups: [
      { field: 'warehouse', type: AggregationGroupType.TERMS, alias: 'wh' },
    ],
    metrics: [{ type: AggregationMetricType.COUNT, alias: 'cnt' }],
  };
  const shipments: DataViewDefinition = {
    ...ordersDefinition(),
    id: 'shipments',
    title: 'Shipments',
    views: [{ id: 'all', title: 'All Shipments', config: recordConfig() }],
  };
  const engine = new ViewEngine({
    resources: [
      {
        definition: ordersDefinition({
          views: [
            { id: 'all', title: 'All', config: recordConfig() },
            { id: 'byWh', title: 'By Warehouse', config: byWh },
          ],
        }),
        source: memorySource([
          { id: '1', warehouse: 'CN', status: 'PAID', amount: 100 },
        ]),
      },
      { definition: shipments, source: memorySource([]) },
    ],
    store: new MemoryViewStore(),
  });
  const analysis = await engine.open('system:orders:byWh');
  if (analysis.kind !== 'analysis') throw new Error('expected analysis');
  await waitForRuntimeQueryOutcome(analysis, () => analysis.apply(), {
    signal: new AbortController().signal,
  });
  const records = (await engine.open('system:orders:all')) as RecordViewRuntime;
  const go = vi.fn();
  const navigate = vi.fn();
  const registry = createViewToolRegistry();
  registry.setHostContext({
    engine,
    router: {
      location: { pathname: '/', search: '', state: null },
      go,
      href: path => path,
    },
  });
  registry.registerSurface({
    kind: 'analysis',
    targetId: 'ana',
    surfaceRole: 'workbench',
    engine,
    runtime: analysis,
    explore: { canBack: false, canReturnToDashboard: false, navigate },
  });
  registry.registerSurface({
    kind: 'record',
    targetId: 'rec',
    surfaceRole: 'modal',
    engine,
    runtime: records,
  });
  const explore = createViewExploreTool({ registry });
  const run = async (args: ToolJsonObject) =>
    (await explore.execute(args, ctx())) as ToolJsonObject;
  return { registry, records, go, navigate, run };
}

const LEAVING: readonly [string, ToolJsonObject, 'go' | 'navigate'][] = [
  ['a path', { action: 'navigate', navigation: { path: '/orders' } }, 'go'],
  [
    'another view',
    {
      action: 'open_view',
      navigation: {
        definitionId: 'shipments',
        instanceId: 'system:shipments:all',
      },
    },
    'navigate',
  ],
  [
    'a dashboard',
    {
      action: 'navigate',
      navigation: { definitionId: 'board', dashboardId: 'main' },
    },
    'navigate',
  ],
  [
    'an ad-hoc view of another dataset',
    {
      action: 'open_ad_hoc',
      targetDefinitionId: 'shipments',
      adHoc: {
        kind: 'record',
        config: recordConfig() as unknown as ToolJsonObject,
      },
    },
    'navigate',
  ],
  [
    'records drilled into another dataset',
    {
      action: 'cross_dataset_drill',
      targetDefinitionId: 'shipments',
      row: { wh: 'CN' },
    },
    'navigate',
  ],
];

describe('view_explore leaves no unsaved work behind', () => {
  it.each(LEAVING)(
    'refuses to open %s while a view on the page has unsaved changes',
    async (_n, args, via) => {
      const s = await exploreSetup();
      s.records.edit({ pageSize: 7 });
      const out = await s.run({ targetId: 'ana', ...args });
      expect(out.code).toBe('blocked_dirty');
      expect(out.hint).toBe(UNSAVED_WORK_HINT);
      expect(out.dirtyTargetIds).toEqual(['rec']);
      expect(s[via]).not.toHaveBeenCalled();
      expect(s.records.getSnapshot().draft.pageSize).toBe(7);
    },
  );

  it.each(LEAVING)(
    'refuses to open %s while a form on the page has a field the user edited',
    async (_n, args, via) => {
      const s = await exploreSetup();
      s.registry.registerForm(dirtyForm());
      const out = await s.run({ targetId: 'ana', ...args });
      expect(out.code).toBe('blocked_dirty');
      expect(out.dirtyFormIds).toEqual(['refund']);
      expect(s[via]).not.toHaveBeenCalled();
    },
  );

  it.each(LEAVING)(
    'opens %s when nothing on the page is unsaved',
    async (_n, args, via) => {
      const s = await exploreSetup();
      const out = await s.run({ targetId: 'ana', ...args });
      expect(out.ok).toBe(true);
      expect(s[via]).toHaveBeenCalledTimes(1);
    },
  );

  it('asks the user, naming no argument, when the workbench refuses a switch over unsaved changes', async () => {
    const { registry, edit } = await recordSurface();
    edit();
    const explore = createViewExploreTool({ registry });
    const out = (await explore.execute(
      {
        targetId: 'orders',
        action: 'open_view',
        navigation: { instanceId: 'system:orders:by-status' },
      },
      ctx(),
    )) as ToolJsonObject;
    expect(out.code).toBe('blocked_dirty');
    expect(out.hint).toBe(UNSAVED_WORK_HINT);
  });
});

function dirtyForm(): FormToolHandle {
  return {
    formId: 'refund',
    isOpen: () => true,
    snapshot: () => ({
      formId: 'refund',
      sessionId: 's1',
      title: 'Refund',
      mode: 'action',
      risk: 'confirm',
      readOnly: false,
      submitting: false,
      dirty: true,
      dirtyFields: ['amount'],
      valid: true,
      submitBlockedReason: null,
      fields: [],
      values: { amount: 120 },
      fieldErrors: {},
      formErrors: [],
    }),
    validate: () => Promise.resolve([]),
    prefill: () => {
      throw new Error('not prefilled here');
    },
  };
}

async function dashboardSurface() {
  const engine = new ViewEngine({
    resources: [
      {
        definition: {
          id: 'board',
          title: 'Board',
          kind: 'dashboard',
          views: [
            { id: 'main', title: 'Main', config: emptyDashboardConfig() },
          ],
        },
      },
    ],
    store: new MemoryViewStore(),
  });
  const runtime = await engine.open('system:board:main');
  if (runtime.kind !== 'dashboard') throw new Error('expected dashboard');
  const registry = createViewToolRegistry();
  registry.registerSurface({
    kind: 'dashboard',
    targetId: 'board',
    surfaceRole: 'workbench',
    engine,
    runtime,
    editable: true,
  });
  const control = createViewEngineTools({
    registry,
    profile: 'full',
    allowDashboardDraftEdit: true,
  }).find(t => t.name === 'dashboard_control')!;
  const run = async (args: ToolJsonObject) =>
    (await control.execute(
      { targetId: 'board', ...args },
      ctx(),
    )) as ToolJsonObject;
  return { runtime, run, registry };
}

describe('dashboard_control keeps the user’s unsaved dashboard', () => {
  it('refuses a revert while the dashboard has unsaved changes', async () => {
    const { runtime, run } = await dashboardSurface();
    runtime.setBuilding(true);
    const added = await run({
      action: 'manage_tab',
      tabSpec: { op: 'add', title: 'Details' },
    });
    expect(added.ok).toBe(true);
    expect(runtime.getSnapshot().dirty).toBe(true);
    const before = JSON.stringify(runtime.getSnapshot().draft);

    const out = await run({ action: 'revert' });
    expect(out.code).toBe('blocked_dirty');
    expect(out.hint).toBe(UNSAVED_WORK_HINT);
    expect(runtime.getSnapshot().dirty).toBe(true);
    expect(JSON.stringify(runtime.getSnapshot().draft)).toBe(before);
  });

  it('still answers a revert of a dashboard with nothing unsaved', async () => {
    const { run } = await dashboardSurface();
    const out = await run({ action: 'revert' });
    expect(out.ok).toBe(true);
    expect(out.dirty).toBe(false);
  });

  it('still allows draft revert/reset on a clean view when unsavedWork is true (e.g. an unknown write), while navigate still refuses', async () => {
    const dash = await dashboardSurface();
    dash.registry.updateSurface({
      ...bindingOf(dash.registry, 'board'),
      unsavedWork: () => true,
    } as never);
    const reverted = await dash.run({ action: 'revert' });
    expect(reverted.ok).toBe(true);

    const rec = await recordSurface();
    const go = vi.fn();
    rec.registry.setHostContext({
      router: {
        location: { pathname: '/', search: '', state: null },
        go,
        href: path => path,
      },
    });
    rec.registry.updateSurface({
      ...bindingOf(rec.registry, 'orders'),
      unsavedWork: () => true,
    } as never);
    const reset = await rec.run('view_query', {
      targetId: 'orders',
      reset: true,
    });
    expect(reset.ok).toBe(true);
    const nav = await rec.run('view_explore', {
      targetId: 'orders',
      action: 'navigate',
      navigation: { path: '/other' },
    });
    expect(nav.code).toBe('blocked_dirty');
    expect(go).not.toHaveBeenCalled();
  });
});

describe('what counts as the user’s unsaved work', () => {
  it('lets the model leave a view whose own leave rule says nothing would be lost', async () => {
    const s = await exploreSetup();
    s.records.edit({ pageSize: 7 });
    s.registry.updateSurface({
      ...bindingOf(s.registry, 'rec'),
      unsavedWork: () => false,
    } as never);
    const out = await s.run({
      targetId: 'ana',
      action: 'navigate',
      navigation: { path: '/orders' },
    });
    expect(out.ok).toBe(true);
    expect(s.go).toHaveBeenCalledTimes(1);
  });

  it('counts a view its own leave rule says would lose work, though its draft matches', async () => {
    const s = await exploreSetup();
    s.registry.updateSurface({
      ...bindingOf(s.registry, 'rec'),
      unsavedWork: () => true,
    } as never);
    const out = await s.run({
      targetId: 'ana',
      action: 'navigate',
      navigation: { path: '/orders' },
    });
    expect(out.code).toBe('blocked_dirty');
    expect(s.go).not.toHaveBeenCalled();
  });

  it('never counts an embedded view, which has no save, and still resets it', async () => {
    const { runtime, run, edit, registry } = await recordSurface();
    registry.updateSurface({
      ...bindingOf(registry, 'orders'),
      surfaceRole: 'embed',
    } as never);
    edit();
    const reset = await run('view_query', { targetId: 'orders', reset: true });
    expect(reset.ok).toBe(true);
    expect(runtime.getSnapshot().dirty).toBe(false);
  });

  it('counts a form that cannot be read as holding unsaved work', async () => {
    const s = await exploreSetup();
    s.registry.registerForm({
      ...dirtyForm(),
      formId: 'broken',
      isOpen: () => {
        throw new Error('gone');
      },
    });
    const out = await s.run({
      targetId: 'ana',
      action: 'navigate',
      navigation: { path: '/orders' },
    });
    expect(out.dirtyFormIds).toEqual(['broken']);
  });

  it('counts a surface whose leave rule cannot be read', async () => {
    const s = await exploreSetup();
    s.registry.updateSurface({
      ...bindingOf(s.registry, 'rec'),
      unsavedWork: () => {
        throw new Error('gone');
      },
    } as never);
    const out = await s.run({
      targetId: 'ana',
      action: 'navigate',
      navigation: { path: '/orders' },
    });
    expect(out.code).toBe('blocked_dirty');
  });

  it('refuses to return to the dashboard while a form on the page has a field the user edited', async () => {
    const s = await exploreSetup();
    const toDashboard = vi.fn();
    s.registry.updateSurface({
      ...bindingOf(s.registry, 'ana'),
      explore: {
        canBack: false,
        canReturnToDashboard: true,
        toDashboard,
        navigate: s.navigate,
      },
    } as never);
    s.registry.registerForm(dirtyForm());
    const out = await s.run({ targetId: 'ana', action: 'to_dashboard' });
    expect(out.code).toBe('blocked_dirty');
    expect(out.dirtyFormIds).toEqual(['refund']);
    expect(toDashboard).not.toHaveBeenCalled();
  });
});

describe('dashboard_control leaves no unsaved work behind', () => {
  it('refuses to open a panel in a workbench while the dashboard has unsaved changes', async () => {
    const { runtime, run, registry } = await dashboardSurface();
    runtime.setBuilding(true);
    const panelId = runtime.addPanel({
      kind: 'view',
      instanceId: 'system:board:main',
      title: 'P',
    })!;
    runtime.setBuilding(false);
    const open = vi.fn(() => Promise.resolve(true));
    registry.updateSurface({
      ...bindingOf(registry, 'board'),
      openPanelInWorkbench: open,
    } as never);
    expect(runtime.getSnapshot().dirty).toBe(true);
    const out = await run({ action: 'open_panel', panelId });
    expect(out.code).toBe('blocked_dirty');
    expect(out.hint).toBe(UNSAVED_WORK_HINT);
    expect(open).not.toHaveBeenCalled();
  });
});
