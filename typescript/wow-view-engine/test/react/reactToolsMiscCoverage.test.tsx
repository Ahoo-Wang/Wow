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

import { FilterOperator } from '@ahoo-wang/wow-client/dsl';
import { isSurfaceDirty } from '../../src/tools/unsavedWork.js';
import { act, cleanup, render, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  actions,
  emptyDashboardConfig,
  type DashboardViewConfig,
  type ViewInstance,
  type ViewNavigation,
  type ViewRouter,
} from '../../src/index.js';
import {
  DashboardWorkbench,
  DataWorkbench,
  DatasetWorkbench,
  EmbeddedDashboard,
  EmbeddedView,
  ViewHost,
  zhCN,
} from '../../src/ui/index.js';
import { RecordParts } from '../../src/ui/workbench/RecordParts.js';
import { useWorkbench } from '../../src/react/index.js';
import { memorySource } from '../../src/testing/index.js';
import {
  createViewToolRegistry,
  type AnalysisSurfaceBinding,
  type DashboardSurfaceBinding,
  type RecordSurfaceBinding,
} from '../../src/tools/index.js';
import {
  analysisConfig,
  dashboardConfig,
  ordersDefinition,
  overviewDefinition,
  recordConfig,
} from '../fixtures.js';

afterEach(cleanup);

function makeEngineWithBoardsAndOrders() {
  const savedPanelView: ViewInstance = {
    id: 'saved-orders',
    definitionId: 'orders',
    title: 'Saved Orders',
    scope: 'shared',
    revision: '1',
    config: recordConfig(),
  };

  const boardOneConfig: DashboardViewConfig = dashboardConfig({
    panels: [
      {
        id: 'p-saved',
        kind: 'view',
        instanceId: 'saved-orders',
        bindings: [],
        layout: { x: 0, y: 0, w: 12, h: 4 },
      },
      {
        id: 'p-owned',
        kind: 'view',
        owned: {
          definitionId: 'orders',
          config: analysisConfig(),
        },
        title: 'Inline Orders',
        bindings: [],
        layout: { x: 12, y: 0, w: 12, h: 4 },
      },
    ],
  });

  const board1: ViewInstance = {
    id: 'board-1',
    definitionId: 'overview',
    title: 'Board One',
    scope: 'personal',
    revision: '1',
    config: boardOneConfig,
  };
  const board2: ViewInstance = {
    id: 'board-2',
    definitionId: 'overview',
    title: 'Board Two',
    scope: 'personal',
    revision: '1',
    config: emptyDashboardConfig(),
  };

  const store = new MemoryViewStore({
    instances: [savedPanelView, board1, board2],
  });
  const engine = new ViewEngine({
    resources: [
      {
        definition: ordersDefinition({
          views: [
            { id: 'all', title: 'All orders', config: recordConfig() },
            { id: 'by-wh', title: 'By WH', config: analysisConfig() },
          ],
        }),
        source: memorySource([
          { id: 'o1', warehouse: 'CN', status: 'NEW', amount: 100 },
          { id: 'o2', warehouse: 'US', status: 'PAID', amount: 200 },
        ]),
      },
      {
        definition: overviewDefinition(),
      },
    ],
    store,
  });

  return { engine, store };
}

describe('DashboardWorkbench tool registration bindings', () => {
  it('covers listViews, switchView (not_found/dirty/forceDiscardDirty/success), openPanelInWorkbench (missing/saved/unsaved), and messages', async () => {
    const { engine } = makeEngineWithBoardsAndOrders();
    const registry = createViewToolRegistry();
    const onNavigate = vi.fn<(to: ViewNavigation) => void>();

    render(
      <ViewHost engine={engine} toolRegistry={registry}>
        <DashboardWorkbench
          definitionId="overview"
          instanceId="board-1"
          messages={zhCN}
          onNavigate={onNavigate}
        />
      </ViewHost>,
    );

    const getBinding = (): DashboardSurfaceBinding => {
      const entry = registry
        .getSnapshot()
        .surfaces.find(s => s.binding.kind === 'dashboard');
      if (!entry || entry.binding.kind !== 'dashboard') {
        throw new Error('expected dashboard binding');
      }
      return entry.binding;
    };

    await waitFor(() => {
      const b = getBinding();
      expect(b.runtime.panelRuntime('p-saved')).not.toBeNull();
      expect(b.runtime.panelRuntime('p-owned')).not.toBeNull();
    });

    const binding = getBinding();
    expect(binding.textWords).toBe(zhCN);
    expect(binding.listViews?.().map(v => v.id)).toEqual(
      expect.arrayContaining(['board-1', 'board-2']),
    );

    // openPanelInWorkbench: unknown panel -> false
    expect(binding.openPanelInWorkbench?.('does-not-exist')).toBe(false);

    // openPanelInWorkbench: saved panel -> navigates with kind: 'view'
    expect(binding.openPanelInWorkbench?.('p-saved')).toBe(true);
    expect(onNavigate).toHaveBeenLastCalledWith(
      expect.objectContaining({
        kind: 'view',
        definitionId: 'orders',
        instanceId: 'saved-orders',
        filter: null,
      }),
    );

    // openPanelInWorkbench: owned/unsaved panel -> navigates with kind: 'unsaved'
    expect(binding.openPanelInWorkbench?.('p-owned')).toBe(true);
    expect(onNavigate).toHaveBeenLastCalledWith(
      expect.objectContaining({
        kind: 'unsaved',
        definitionId: 'orders',
      }),
    );

    // switchView: target not found
    const notFound = await binding.switchView?.('no-such-board');
    expect(notFound).toEqual({
      ok: false,
      blockedBy: 'not_found',
      message: 'Dashboard "no-such-board" was not found in "overview".',
    });

    // Make board dirty by editing a dashboard setting
    act(() => {
      binding.runtime.edit({ refresh: { interval: 60 } });
    });
    expect(binding.runtime.getSnapshot().dirty).toBe(true);

    // switchView while dirty without forceDiscardDirty -> blocked
    const blocked = await binding.switchView?.('board-2');
    expect(blocked).toEqual({
      ok: false,
      blockedBy: 'dirty',
      message: 'Current dashboard has unsaved changes.',
    });

    // switchView while dirty with forceDiscardDirty: true -> reverts and switches
    let switchedDirty!: Awaited<
      ReturnType<NonNullable<DashboardSurfaceBinding['switchView']>>
    >;
    await act(async () => {
      switchedDirty = (await binding.switchView?.('board-2', {
        forceDiscardDirty: true,
      }))!;
    });
    expect(switchedDirty).toEqual({
      ok: true,
      instanceId: 'board-2',
      title: 'Board Two',
    });

    // Wait for board-2 to open, then clean switch back to board-1
    await waitFor(() => {
      expect(getBinding().runtime.getSnapshot().saved?.id).toBe('board-2');
    });
    let switchedClean!: Awaited<
      ReturnType<NonNullable<DashboardSurfaceBinding['switchView']>>
    >;
    await act(async () => {
      switchedClean = (await getBinding().switchView?.('board-1'))!;
    });
    expect(switchedClean).toEqual({
      ok: true,
      instanceId: 'board-1',
      title: 'Board One',
    });

    engine.dispose();
  });
});

describe('DataWorkbench and RecordParts tool registration bindings', () => {
  it('covers record and analysis bindings, switchView, explore (drill/follow/back/toDashboard/navigate), declaredActions, and detail bridge', async () => {
    const { engine } = makeEngineWithBoardsAndOrders();
    const registry = createViewToolRegistry();
    const onNavigate = vi.fn<(to: ViewNavigation) => void>();
    const declared = actions([
      {
        id: 'flag',
        label: 'Flag',
        run: () => Promise.resolve(),
      },
    ]);

    const { unmount } = render(
      <ViewHost engine={engine} toolRegistry={registry}>
        <DataWorkbench
          definitionId="orders"
          instanceId="system:orders:all"
          messages={zhCN}
          onNavigate={onNavigate}
          record={{ actions: declared }}
        />
      </ViewHost>,
    );

    const getRecordBinding = (): RecordSurfaceBinding => {
      const entry = registry
        .getSnapshot()
        .surfaces.find(s => s.binding.kind === 'record');
      if (!entry || entry.binding.kind !== 'record') {
        throw new Error('expected record binding');
      }
      return entry.binding;
    };

    const getAnalysisBinding = (): AnalysisSurfaceBinding => {
      const entry = registry
        .getSnapshot()
        .surfaces.find(s => s.binding.kind === 'analysis');
      if (!entry || entry.binding.kind !== 'analysis') {
        throw new Error('expected analysis binding');
      }
      return entry.binding;
    };

    await waitFor(() => {
      const b = getRecordBinding();
      expect(b.runtime.getSnapshot().query.status).toBe('success');
    });

    const recBinding = getRecordBinding();
    expect(recBinding.textWords).toBe(zhCN);
    expect(recBinding.declaredActions).toBe(declared);
    expect(recBinding.listViews?.().map(v => v.id)).toEqual(
      expect.arrayContaining(['system:orders:all', 'system:orders:by-wh']),
    );

    // Detail bridge: open existing row from table.rows, read getters, open unknown row fallback, close
    act(() => {
      recBinding.detail?.open('o1');
    });
    await waitFor(() => {
      expect(recBinding.detail?.openKey).toBe('o1');
      expect(recBinding.detail?.status).toBe('success');
      expect(recBinding.detail?.record?.id).toBe('o1');
    });

    act(() => {
      recBinding.detail?.open('o-not-in-page');
    });
    await waitFor(() => {
      expect(recBinding.detail?.openKey).toBe('o-not-in-page');
    });

    act(() => {
      recBinding.detail?.close();
    });
    await waitFor(() => {
      expect(recBinding.detail?.openKey).toBeNull();
    });

    // Explore callbacks: navigate, follow (without and with conditions), back, toDashboard
    recBinding.explore?.navigate?.({
      kind: 'view',
      definitionId: 'orders',
      instanceId: 'system:orders:by-wh',
      scopeFilter: null,
      filter: null,
    });
    expect(onNavigate).toHaveBeenCalledTimes(1);

    act(() => {
      recBinding.explore?.follow?.(recordConfig(), 'Follow default');
    });
    await waitFor(() => {
      expect(getRecordBinding().explore?.canBack).toBe(true);
    });
    act(() => {
      getRecordBinding().explore?.back?.();
    });
    await waitFor(() => {
      expect(getRecordBinding().explore?.canBack).toBe(false);
    });

    act(() => {
      getRecordBinding().explore?.follow?.(
        recordConfig(),
        'Follow CN',
        [
          {
            field: 'warehouse',
            operator: FilterOperator.EQ,
            value: 'CN',
          },
        ],
        'Warehouse CN',
      );
    });
    await waitFor(() => {
      expect(getRecordBinding().explore?.canBack).toBe(true);
    });
    act(() => {
      getRecordBinding().explore?.back?.();
    });
    await waitFor(() => {
      expect(getRecordBinding().explore?.canBack).toBe(false);
    });

    // The binding reports the workbench's own leave rule.
    expect(getRecordBinding().unsavedWork?.()).toBe(false);
    act(() => {
      getRecordBinding().runtime.edit({
        filter: {
          op: FilterOperator.AND,
          children: [
            { field: 'status', operator: FilterOperator.EQ, value: 'PAID' },
          ],
        },
      });
    });
    await waitFor(() => {
      expect(getRecordBinding().unsavedWork?.()).toBe(true);
    });
    act(() => {
      getRecordBinding().runtime.revert();
    });
    await waitFor(() => {
      expect(getRecordBinding().unsavedWork?.()).toBe(false);
    });

    // switchView: not_found, dirty blocked, dirty forced
    expect(await getRecordBinding().switchView?.('missing-view')).toEqual({
      ok: false,
      blockedBy: 'not_found',
      message: 'View "missing-view" was not found in "orders".',
    });

    act(() => {
      getRecordBinding().runtime.edit({ pageSize: 15 });
    });
    expect(getRecordBinding().runtime.getSnapshot().dirty).toBe(true);

    expect(
      await getRecordBinding().switchView?.('system:orders:by-wh'),
    ).toEqual({
      ok: false,
      blockedBy: 'dirty',
      message: 'Current view has unsaved changes.',
    });

    // Force-discard switch to analysis view
    let switchedToAnalysis!: Awaited<
      ReturnType<NonNullable<RecordSurfaceBinding['switchView']>>
    >;
    await act(async () => {
      switchedToAnalysis = (await getRecordBinding().switchView?.(
        'system:orders:by-wh',
        { forceDiscardDirty: true },
      ))!;
    });
    expect(switchedToAnalysis).toEqual({
      ok: true,
      instanceId: 'system:orders:by-wh',
      title: 'By WH',
    });

    // Analysis binding registered; test explore.drill & clean switchView & toDashboard
    await waitFor(() => {
      expect(getAnalysisBinding().kind).toBe('analysis');
    });
    const analysisBinding = getAnalysisBinding();
    expect(analysisBinding.explore?.drill).toBeDefined();
    act(() => {
      analysisBinding.explore?.drill?.(
        [{ field: 'warehouse', operator: FilterOperator.EQ, value: 'CN' }],
        'Drill CN',
        'CN',
      );
    });
    await waitFor(() => {
      expect(getRecordBinding().explore?.canBack).toBe(true);
    });
    act(() => {
      getRecordBinding().explore?.toDashboard?.();
      getRecordBinding().explore?.back?.();
    });
    await waitFor(() => {
      expect(getAnalysisBinding().kind).toBe('analysis');
    });

    // Clean switch back to record view
    let switchedBack!: Awaited<
      ReturnType<NonNullable<AnalysisSurfaceBinding['switchView']>>
    >;
    await act(async () => {
      switchedBack =
        (await getAnalysisBinding().switchView?.('system:orders:all'))!;
    });
    expect(switchedBack).toEqual({
      ok: true,
      instanceId: 'system:orders:all',
      title: 'All orders',
    });

    // Wait for record binding, save reference, unmount to clear detailBridgeRef, verify null fallbacks
    await waitFor(() => {
      expect(getRecordBinding().kind).toBe('record');
    });
    const capturedRecordBinding = getRecordBinding();
    unmount();

    expect(capturedRecordBinding.detail?.openKey).toBeNull();
    expect(capturedRecordBinding.detail?.status).toBe('idle');
    expect(capturedRecordBinding.detail?.record).toBeNull();
    expect(() => capturedRecordBinding.detail?.open('o1')).not.toThrow();
    expect(() => capturedRecordBinding.detail?.close()).not.toThrow();

    engine.dispose();
  });

  it('renders RecordParts cleanly when detailBridgeRef is omitted', async () => {
    const { engine } = makeEngineWithBoardsAndOrders();
    const registry = createViewToolRegistry();

    function StandaloneRecordParts() {
      const wb = useWorkbench(engine, 'orders', {
        instanceId: 'system:orders:all',
        viewKinds: ['record'],
      });
      if (!wb.runtime || wb.runtime.kind !== 'record') return null;
      return (
        <RecordParts workbench={wb} runtime={wb.runtime}>
          {() => <div data-testid="standalone-parts">ready</div>}
        </RecordParts>
      );
    }

    const { findByTestId } = render(
      <ViewHost engine={engine} toolRegistry={registry}>
        <StandaloneRecordParts />
      </ViewHost>,
    );
    expect(await findByTestId('standalone-parts')).toBeTruthy();
    engine.dispose();
  });

  it('ignores non-record/non-analysis runtime in DataWorkbench tool registration', async () => {
    const { engine } = makeEngineWithBoardsAndOrders();
    const registry = createViewToolRegistry();

    render(
      <ViewHost engine={engine} toolRegistry={registry}>
        <DataWorkbench definitionId="overview" instanceId="board-1" />
      </ViewHost>,
    );

    // Wait briefly for the dashboard runtime to load; DataWorkbench must not register a record/analysis surface
    await waitFor(() => {
      expect(registry.getSnapshot().surfaces).toHaveLength(0);
    });
    engine.dispose();
  });
});

describe('ViewHost, DatasetWorkbench, EmbeddedDashboard, EmbeddedView, and RecordDetail layer bindings', () => {
  it('propagates router and messages to ViewHost toolRegistry without engine, and syncs DatasetWorkbench entries with/without title, tags, description', async () => {
    const registry = createViewToolRegistry();
    const mockRouter: ViewRouter = {
      location: { pathname: '/', search: '', state: null },
      go: vi.fn(),
    };
    const { engine } = makeEngineWithBoardsAndOrders();

    // ViewHost without engine, with router + messages
    const { unmount: unmountHost } = render(
      <ViewHost router={mockRouter} messages={zhCN} toolRegistry={registry}>
        <div>child</div>
      </ViewHost>,
    );
    expect(registry.getHostContext().engine).toBeUndefined();
    expect(registry.getHostContext().router).toBe(mockRouter);
    expect(registry.getHostContext().textWords).toBe(zhCN);
    unmountHost();

    // DatasetWorkbench with mixed entries (with description vs without title/tags/description)
    const dsRegistry = createViewToolRegistry();
    render(
      <ViewHost engine={engine} toolRegistry={dsRegistry}>
        <DatasetWorkbench
          datasets={{
            datasets: [
              {
                id: 'orders',
                entry: {
                  context: 'sales',
                  dataset: 'orders',
                  title: 'Orders',
                  tags: ['core'],
                  description: 'All customer orders',
                },
                catalog: 0,
              },
              {
                id: 'bare-ds',
                entry: {
                  context: 'sales',
                  dataset: 'bare',
                },
                catalog: 0,
              },
            ],
            duplicates: [],
            status: 'success',
            error: null,
            refresh: () => {},
          }}
          datasetId="orders"
        />
      </ViewHost>,
    );

    const listed = await dsRegistry.getHostContext().listDatasets?.();
    expect(listed).toEqual([
      {
        id: 'orders',
        title: 'Orders',
        tags: ['core'],
        description: 'All customer orders',
      },
      {
        id: 'bare-ds',
        title: 'bare-ds',
      },
    ]);

    engine.dispose();
  });

  it('registers EmbeddedDashboard with messages, EmbeddedView record with messages+onNavigate, and modal EmbeddedView inside RecordDetail layer', async () => {
    const { engine } = makeEngineWithBoardsAndOrders();
    const registry = createViewToolRegistry();
    const onNavigate = vi.fn<(to: ViewNavigation) => void>();

    render(
      <ViewHost engine={engine} toolRegistry={registry}>
        <EmbeddedDashboard instanceId="board-1" messages={zhCN} />
        <EmbeddedView
          instanceId="system:orders:all"
          messages={zhCN}
          onNavigate={onNavigate}
        />
        <DataWorkbench
          definitionId="orders"
          instanceId="system:orders:all"
          record={{
            detail: {
              sections: () => [
                {
                  id: 'nested-embed',
                  title: 'Related',
                  render: () => <EmbeddedView instanceId="system:orders:all" />,
                },
              ],
            },
          }}
        />
      </ViewHost>,
    );

    // EmbeddedDashboard carries textWords, EmbeddedView record carries textWords & explore.navigate
    await waitFor(() => {
      const surfaces = registry.getSnapshot().surfaces;
      const dash = surfaces.find(
        s =>
          s.binding.kind === 'dashboard' && s.binding.surfaceRole === 'embed',
      );
      const embedRec = surfaces.find(
        s => s.binding.kind === 'record' && s.binding.surfaceRole === 'embed',
      );
      expect(dash?.binding.textWords).toBe(zhCN);
      expect(embedRec?.binding.textWords).toBe(zhCN);
      expect(
        embedRec?.binding.kind === 'record' &&
          embedRec.binding.explore?.navigate,
      ).toBe(onNavigate);
    });

    // Open record detail on the DataWorkbench so the nested EmbeddedView renders inside DetailLayerContext -> surfaceRole: 'modal'
    const wbRec = registry
      .getSnapshot()
      .surfaces.find(
        s =>
          s.binding.kind === 'record' && s.binding.surfaceRole === 'workbench',
      );
    expect(wbRec?.binding.kind).toBe('record');
    act(() => {
      if (wbRec?.binding.kind === 'record') {
        wbRec.binding.detail?.open('o1');
      }
    });

    await waitFor(() => {
      const modalSurface = registry
        .getSnapshot()
        .surfaces.find(
          s => s.binding.kind === 'record' && s.binding.surfaceRole === 'modal',
        );
      expect(modalSurface).toBeDefined();
    });
    // An embedded view has no save: even edited, it holds no work to lose.
    const nested = registry
      .getSnapshot()
      .surfaces.find(
        s => s.binding.kind === 'record' && s.binding.surfaceRole === 'modal',
      )!;
    const nestedBinding = nested.binding;
    if (nestedBinding.kind !== 'record') throw new Error('expected record');
    act(() => {
      nestedBinding.runtime.edit({ pageSize: 3 });
    });
    expect(nested.binding.unsavedWork?.()).toBe(false);
    expect(isSurfaceDirty(nested)).toBe(false);

    engine.dispose();
  });
});
