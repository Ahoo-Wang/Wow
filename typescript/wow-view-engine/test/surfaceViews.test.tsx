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
 * The views a mounted workbench offers its host (`workbench/surfaceViews.ts`):
 * their list, what that list lacks (#10460), and the switch to one of them.
 */

import {
  act,
  cleanup,
  render,
  renderHook,
  screen,
  waitFor,
} from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { FilterOperator } from '@ahoo-wang/wow-client/dsl';
import {
  MemoryViewStore,
  ViewEngine,
  ViewStoreError,
  emptyDashboardConfig,
  type RecordViewRuntime,
  type ViewInstance,
} from '../src/index.js';
import {
  useWorkbench,
  type MountedViewSurface,
  type ViewSurfaceHost,
} from '../src/react/index.js';
import {
  DashboardWorkbench,
  DataWorkbench,
  ViewHost,
} from '../src/ui/index.js';
import {
  analysisConfig,
  ordersDefinition,
  overviewDefinition,
  recordConfig,
  resourcesOf,
  testSource,
} from './fixtures.js';

afterEach(cleanup);

const SURFACES = [
  ['orders', DataWorkbench, 'View', recordConfig()],
  ['overview', DashboardWorkbench, 'Dashboard', emptyDashboardConfig()],
] as const;

describe.each(SURFACES)(
  'the views of a mounted workbench of %s',
  (definitionId, Workbench, noun, config) => {
    const saved = (id: string): ViewInstance => ({
      id,
      definitionId,
      title: `Saved ${id}`,
      scope: 'personal',
      revision: '1',
      config,
    });

    /** The surface as the host has it now, once its list has been read. */
    async function mounted({
      maxListedViews = 100,
      isDown = false,
      instanceId,
    }: {
      maxListedViews?: number;
      isDown?: boolean;
      instanceId?: string;
    } = {}) {
      const store = new MemoryViewStore({
        instances: [saved('a'), saved('b')],
      });
      const list = vi.spyOn(store, 'list');
      if (isDown) list.mockRejectedValue(new Error('down'));
      const engine = new ViewEngine({
        resources: resourcesOf(
          [
            ordersDefinition(),
            overviewDefinition({
              views: [
                { id: 'main', title: 'Main', config: emptyDashboardConfig() },
              ],
            }),
          ],
          () => testSource(),
        ),
        store,
        limits: { maxListedViews },
      });
      let current: MountedViewSurface | null = null;
      const host: ViewSurfaceHost = {
        setHostContext: () => undefined,
        registerSurface: binding => {
          current = binding;
          return () => undefined;
        },
        updateSurface: binding => {
          current = binding;
        },
      };
      render(
        <ViewHost engine={engine} surfaceHost={host}>
          <Workbench
            definitionId={definitionId}
            {...(instanceId ? { instanceId } : {})}
          />
        </ViewHost>,
      );
      const surface = () => current as MountedViewSurface | null;
      await waitFor(() => {
        expect(surface()).not.toBeNull();
        expect(surface()!.viewListState!().status).not.toBe('loading');
        if (instanceId) {
          expect(surface()!.runtime.getSnapshot().saved?.id).toBe(instanceId);
        }
      });
      return { engine, store, list, surface: () => surface()! };
    }

    it('are listed whole, and nothing is said to be missing', async () => {
      const { surface } = await mounted();
      expect(surface().listViews!().map(view => view.id)).toEqual(
        expect.arrayContaining(['a', 'b']),
      );
      expect(surface().viewListState!()).toMatchObject({
        status: 'success',
        error: null,
      });
      expect(surface().viewListState!().cut).toBeUndefined();
    });

    it('say where their list was cut', async () => {
      const { surface } = await mounted({ maxListedViews: 1 });
      expect(surface().viewListState!().cut).toBe(1);
    });

    it('say that the store could not be read', async () => {
      const { surface } = await mounted({ isDown: true });
      expect(surface().viewListState!()).toMatchObject({
        status: 'error',
        error: { code: 'view.list.failed' },
      });
    });

    it('stay listed when a later read fails, and the failure is said', async () => {
      const { engine, list, surface } = await mounted();
      list.mockRejectedValue(new Error('down'));
      await act(() => engine.rename('a', 'Renamed'));
      await waitFor(() =>
        expect(surface().viewListState!().status).toBe('error'),
      );
      expect(surface().listViews!().map(view => view.id)).toEqual(
        expect.arrayContaining(['a', 'b']),
      );
    });

    it('are switched between, but not over unsaved changes', async () => {
      const { surface } = await mounted({ instanceId: 'a' });
      const to = async (id: string) => {
        let answer: unknown;
        await act(async () => {
          answer = await surface().switchView!(id);
        });
        return answer;
      };
      const { runtime } = surface();
      expect(await to('nope')).toEqual({
        ok: false,
        blockedBy: 'not_found',
        message: `${noun} "nope" was not found in "${definitionId}".`,
      });

      act(() =>
        runtime.kind === 'dashboard'
          ? runtime.edit({ refresh: { interval: 60 } })
          : (runtime as RecordViewRuntime).edit({ pageSize: 15 }),
      );
      expect(await to('b')).toEqual({
        ok: false,
        blockedBy: 'dirty',
        message: `Current ${noun.toLowerCase()} has unsaved changes.`,
      });
      expect(surface().unsavedWork?.()).toBe(true);
      expect(runtime.getSnapshot().dirty).toBe(true);
      expect(screen.queryByRole('alertdialog')).toBeNull();

      act(() => runtime.revert());
      expect(surface().unsavedWork?.()).toBe(false);
      expect(await to('b')).toEqual({
        ok: true,
        instanceId: 'b',
        title: 'Saved b',
      });
      expect(screen.queryByRole('alertdialog')).toBeNull();
      await waitFor(() =>
        expect(surface().runtime.getSnapshot().saved?.id).toBe('b'),
      );
    });

    it('refuses a switch with unknown_write on a clean view whose rename ended unknown, without raising a dialog', async () => {
      const { engine, store, surface } = await mounted({ instanceId: 'a' });
      vi.spyOn(store, 'rename').mockRejectedValueOnce(
        new ViewStoreError('UNAVAILABLE', 'timeout'),
      );
      await act(async () => {
        await engine.rename('a', 'Renamed').catch(() => undefined);
      });
      await waitFor(() =>
        expect(surface().runtime.getSnapshot().write?.kind).toBe('unknown'),
      );
      expect(surface().runtime.getSnapshot().dirty).toBe(false);
      expect(surface().unsavedWork?.()).toBe(true);

      let answer: unknown;
      await act(async () => {
        answer = await surface().switchView!('b');
      });
      expect(answer).toEqual({
        ok: false,
        blockedBy: 'unknown_write',
        message: `Current ${noun.toLowerCase()} has a write with an unknown outcome.`,
      });
      expect(screen.queryByRole('alertdialog')).toBeNull();
      expect(surface().runtime.getSnapshot().saved?.id).toBe('a');
    });

    it('reports unknown_write ahead of dirty when both hold', async () => {
      const { engine, store, surface } = await mounted({ instanceId: 'a' });
      const { runtime } = surface();
      act(() =>
        runtime.kind === 'dashboard'
          ? runtime.edit({ refresh: { interval: 60 } })
          : (runtime as RecordViewRuntime).edit({ pageSize: 15 }),
      );
      vi.spyOn(store, 'rename').mockRejectedValueOnce(
        new ViewStoreError('UNAVAILABLE', 'timeout'),
      );
      await act(async () => {
        await engine.rename('a', 'Renamed').catch(() => undefined);
      });
      await waitFor(() =>
        expect(surface().runtime.getSnapshot().write?.kind).toBe('unknown'),
      );
      expect(runtime.getSnapshot().dirty).toBe(true);

      let answer: unknown;
      await act(async () => {
        answer = await surface().switchView!('b');
      });
      expect(answer).toEqual({
        ok: false,
        blockedBy: 'unknown_write',
        message: `Current ${noun.toLowerCase()} has a write with an unknown outcome.`,
      });
      expect(screen.queryByRole('alertdialog')).toBeNull();
      expect(surface().runtime.getSnapshot().saved?.id).toBe('a');
    });

    it('switches without a dialog when a dirty draft is reverted right before switchView', async () => {
      const { surface } = await mounted({ instanceId: 'a' });
      const { runtime } = surface();
      act(() =>
        runtime.kind === 'dashboard'
          ? runtime.edit({ refresh: { interval: 60 } })
          : (runtime as RecordViewRuntime).edit({ pageSize: 15 }),
      );
      await waitFor(() => expect(surface().unsavedWork?.()).toBe(true));

      // Revert and switch in the same turn before React re-renders the leave guard.
      let answer: unknown;
      await act(async () => {
        runtime.revert();
        answer = await surface().switchView!('b');
      });
      expect(answer).toEqual({
        ok: true,
        instanceId: 'b',
        title: 'Saved b',
      });
      expect(screen.queryByRole('alertdialog')).toBeNull();
      await waitFor(() =>
        expect(surface().runtime.getSnapshot().saved?.id).toBe('b'),
      );
    });
  },
);

describe('switchView follows the leave guard on system and drilled views (#10470)', () => {
  async function mountedData(instanceId: string) {
    const store = new MemoryViewStore();
    const engine = new ViewEngine({
      resources: resourcesOf(
        [
          ordersDefinition({
            views: [
              { id: 'all', title: 'All orders', config: recordConfig() },
              { id: 'by-wh', title: 'By WH', config: analysisConfig() },
            ],
          }),
        ],
        () => testSource(),
      ),
      store,
    });
    let current: MountedViewSurface | null = null;
    const host: ViewSurfaceHost = {
      setHostContext: () => undefined,
      registerSurface: binding => {
        current = binding;
        return () => undefined;
      },
      updateSurface: binding => {
        current = binding;
      },
    };
    render(
      <ViewHost engine={engine} surfaceHost={host}>
        <DataWorkbench definitionId="orders" instanceId={instanceId} />
      </ViewHost>,
    );
    const surface = () => current as MountedViewSurface | null;
    await waitFor(() => {
      expect(surface()).not.toBeNull();
      expect(surface()!.viewListState!().status).not.toBe('loading');
      expect(surface()!.runtime.getSnapshot().saved?.id).toBe(instanceId);
    });
    return { engine, surface: () => surface()! };
  }

  it('switches past a looked-only edit (pageSize) on a system view without refusing as dirty', async () => {
    const { engine, surface } = await mountedData('system:orders:all');
    act(() => {
      (surface().runtime as RecordViewRuntime).edit({ pageSize: 15 });
    });
    expect(surface().runtime.getSnapshot().dirty).toBe(true);
    expect(surface().unsavedWork?.()).toBe(false);

    let answer: unknown;
    await act(async () => {
      answer = await surface().switchView!('system:orders:by-wh');
    });
    expect(answer).toEqual({
      ok: true,
      instanceId: 'system:orders:by-wh',
      title: 'By WH',
    });
    expect(screen.queryByRole('alertdialog')).toBeNull();
    await waitFor(() =>
      expect(surface().runtime.getSnapshot().saved?.id).toBe(
        'system:orders:by-wh',
      ),
    );
    engine.dispose();
  });

  it('switches past an untouched drilled view, and refuses once the drilled view is edited', async () => {
    const { engine, surface } = await mountedData('system:orders:by-wh');
    const analysis = surface();
    if (analysis.kind !== 'analysis') throw new Error('expected analysis');
    act(() => {
      analysis.explore?.drill?.(
        [{ field: 'warehouse', operator: FilterOperator.EQ, value: 'CN' }],
        'Drill CN',
        'CN',
      );
    });
    await waitFor(() => {
      const s = surface();
      expect(s.kind).toBe('record');
      expect(s.kind === 'record' && s.explore?.canBack).toBe(true);
    });

    // Newly drilled view has dirty === true (unsaved), yet is untouched -> guard lets it go.
    expect(surface().runtime.getSnapshot().dirty).toBe(true);
    expect(surface().unsavedWork?.()).toBe(false);

    let answer: unknown;
    await act(async () => {
      answer = await surface().switchView!('system:orders:all');
    });
    expect(answer).toEqual({
      ok: true,
      instanceId: 'system:orders:all',
      title: 'All orders',
    });
    expect(screen.queryByRole('alertdialog')).toBeNull();
    await waitFor(() =>
      expect(surface().runtime.getSnapshot().saved?.id).toBe(
        'system:orders:all',
      ),
    );

    // Drill again and edit the drilled view -> switchView refuses as dirty without a dialog.
    await act(async () => {
      await surface().switchView!('system:orders:by-wh');
    });
    await waitFor(() => expect(surface().kind).toBe('analysis'));
    act(() => {
      const a = surface();
      if (a.kind !== 'analysis') throw new Error('expected analysis');
      a.explore?.drill?.(
        [{ field: 'warehouse', operator: FilterOperator.EQ, value: 'CN' }],
        'Drill CN',
        'CN',
      );
    });
    await waitFor(() => expect(surface().kind).toBe('record'));
    act(() => {
      (surface().runtime as RecordViewRuntime).edit({ pageSize: 5 });
    });
    expect(surface().unsavedWork?.()).toBe(true);

    await act(async () => {
      answer = await surface().switchView!('system:orders:all');
    });
    expect(answer).toEqual({
      ok: false,
      blockedBy: 'dirty',
      message: 'Current view has unsaved changes.',
    });
    expect(screen.queryByRole('alertdialog')).toBeNull();
    engine.dispose();
  });

  it('reports unknown_write from the origin underneath a dirty drilled view', async () => {
    const savedAnalysis: ViewInstance = {
      id: 'ana-1',
      definitionId: 'orders',
      title: 'My Analysis',
      scope: 'personal',
      revision: '1',
      config: analysisConfig(),
    };
    const savedRecord: ViewInstance = {
      id: 'rec-2',
      definitionId: 'orders',
      title: 'My Records',
      scope: 'personal',
      revision: '1',
      config: recordConfig(),
    };
    const store = new MemoryViewStore({
      instances: [savedAnalysis, savedRecord],
    });
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () => testSource()),
      store,
    });
    let current: MountedViewSurface | null = null;
    const host: ViewSurfaceHost = {
      setHostContext: () => undefined,
      registerSurface: binding => {
        current = binding;
        return () => undefined;
      },
      updateSurface: binding => {
        current = binding;
      },
    };
    render(
      <ViewHost engine={engine} surfaceHost={host}>
        <DataWorkbench definitionId="orders" instanceId="ana-1" />
      </ViewHost>,
    );
    const surface = () => current as MountedViewSurface;
    await waitFor(() => {
      expect(current).not.toBeNull();
      expect(current!.viewListState!().status).not.toBe('loading');
      expect(current!.runtime.getSnapshot().saved?.id).toBe('ana-1');
    });

    // Clean switch to the already-open view succeeds without dialog.
    let sameView: unknown;
    await act(async () => {
      sameView = await surface().switchView!('ana-1');
    });
    expect(sameView).toEqual({
      ok: true,
      instanceId: 'ana-1',
      title: 'My Analysis',
    });

    // Drill from ana-1 and edit the drilled view (dirty), while ana-1 underneath gets an unknown rename.
    act(() => {
      const a = surface();
      if (a.kind !== 'analysis') throw new Error('expected analysis');
      a.explore?.drill?.(
        [{ field: 'warehouse', operator: FilterOperator.EQ, value: 'CN' }],
        'Drill CN',
        'CN',
      );
    });
    await waitFor(() => expect(surface().kind).toBe('record'));
    act(() => {
      (surface().runtime as RecordViewRuntime).edit({ pageSize: 5 });
    });
    vi.spyOn(store, 'rename').mockRejectedValueOnce(
      new ViewStoreError('UNAVAILABLE', 'timeout'),
    );
    await act(async () => {
      await engine.rename('ana-1', 'Renamed').catch(() => undefined);
    });
    expect(surface().unsavedWork?.()).toBe(true);

    let answer: unknown;
    await act(async () => {
      answer = await surface().switchView!('rec-2');
    });
    expect(answer).toEqual({
      ok: false,
      blockedBy: 'unknown_write',
      message: 'An underlying view has a write with an unknown outcome.',
    });
    expect(screen.queryByRole('alertdialog')).toBeNull();

    // Abandoning the unknown write on the origin leaves the edited drilled view still blocked as dirty.
    for (const [id] of engine.pendingWrites()) {
      act(() => engine.abandonWrite({ id }));
    }
    await act(async () => {
      answer = await surface().switchView!('rec-2');
    });
    expect(answer).toEqual({
      ok: false,
      blockedBy: 'dirty',
      message: 'Current view has unsaved changes.',
    });
    expect(screen.queryByRole('alertdialog')).toBeNull();
    engine.dispose();
  });

  it('keeps scopeFilter and untouched hand-over state when switchView names the already-open handed view (directly or from a drilled view), and honors same-tick switch back', async () => {
    const viewA: ViewInstance = {
      id: 'a',
      definitionId: 'orders',
      title: 'Saved a',
      scope: 'personal',
      revision: '1',
      config: analysisConfig(),
    };
    const viewB: ViewInstance = {
      id: 'b',
      definitionId: 'orders',
      title: 'Saved b',
      scope: 'personal',
      revision: '1',
      config: recordConfig(),
    };
    const store = new MemoryViewStore({ instances: [viewA, viewB] });
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () => testSource()),
      store,
    });
    const scopeFilter = {
      op: FilterOperator.AND,
      children: [
        { field: 'warehouse', operator: FilterOperator.EQ, value: 'CN' },
      ],
    };
    const handedFilter = {
      op: FilterOperator.AND,
      children: [
        { field: 'status', operator: FilterOperator.EQ, value: 'PAID' },
      ],
    };
    let current: MountedViewSurface | null = null;
    const host: ViewSurfaceHost = {
      setHostContext: () => undefined,
      registerSurface: binding => {
        current = binding;
        return () => undefined;
      },
      updateSurface: binding => {
        current = binding;
      },
    };
    render(
      <ViewHost engine={engine} surfaceHost={host}>
        <DataWorkbench
          definitionId="orders"
          handOver={{
            kind: 'view',
            definitionId: 'orders',
            instanceId: 'a',
            scopeFilter,
            filter: handedFilter,
          }}
        />
      </ViewHost>,
    );
    const surface = () => current as MountedViewSurface;
    await waitFor(() => {
      expect(current).not.toBeNull();
      expect(current!.viewListState!().status).not.toBe('loading');
      expect(current!.runtime.getSnapshot().saved?.id).toBe('a');
      expect(current!.runtime.getSnapshot().dirty).toBe(true);
    });
    expect(surface().unsavedWork?.()).toBe(false);
    expect(surface().runtime.scopeFilter).toEqual(scopeFilter);

    // 1. Same-tick switch to 'b' then back to already-open handed 'a' stays on 'a' with scope and untouched draft intact.
    let backToA: unknown;
    await act(async () => {
      await surface().switchView!('b');
      backToA = await surface().switchView!('a');
    });
    expect(backToA).toEqual({
      ok: true,
      instanceId: 'a',
      title: 'Saved a',
    });
    await waitFor(() =>
      expect(surface().runtime.getSnapshot().saved?.id).toBe('a'),
    );
    expect(surface().runtime.scopeFilter).toEqual(scopeFilter);
    expect(surface().runtime.getSnapshot().draft).toMatchObject({
      filter: handedFilter,
    });
    expect(surface().unsavedWork?.()).toBe(false);

    // 2. Drill out of handed analysis 'a', then switchView('a') back -> keeps scopeFilter, handed filter, and untouched state.
    act(() => {
      const a = surface();
      if (a.kind !== 'analysis') throw new Error('expected analysis');
      a.explore?.drill?.(
        [{ field: 'warehouse', operator: FilterOperator.EQ, value: 'CN' }],
        'Drill CN',
        'CN',
      );
    });
    await waitFor(() => expect(surface().kind).toBe('record'));
    expect(surface().unsavedWork?.()).toBe(false);

    let drillBackToA: unknown;
    await act(async () => {
      drillBackToA = await surface().switchView!('a');
    });
    expect(drillBackToA).toEqual({
      ok: true,
      instanceId: 'a',
      title: 'Saved a',
    });
    await waitFor(() => {
      expect(surface().kind).toBe('analysis');
      expect(surface().runtime.getSnapshot().saved?.id).toBe('a');
    });
    expect(surface().runtime.scopeFilter).toEqual(scopeFilter);
    expect(surface().runtime.getSnapshot().draft).toMatchObject({
      filter: handedFilter,
    });
    expect(surface().unsavedWork?.()).toBe(false);

    // 3. Subsequent switch to 'b' still succeeds because 'a' remained untouched.
    let toB: unknown;
    await act(async () => {
      toB = await surface().switchView!('b');
    });
    expect(toB).toEqual({
      ok: true,
      instanceId: 'b',
      title: 'Saved b',
    });
    await waitFor(() =>
      expect(surface().runtime.getSnapshot().saved?.id).toBe('b'),
    );
    engine.dispose();
  });

  it('clears an answered own write on tryChoose while leaving a manager conflict pending', async () => {
    const viewA: ViewInstance = {
      id: 'a',
      definitionId: 'orders',
      title: 'Saved a',
      scope: 'personal',
      revision: '1',
      config: recordConfig(),
    };
    const viewB: ViewInstance = {
      id: 'b',
      definitionId: 'orders',
      title: 'Saved b',
      scope: 'personal',
      revision: '1',
      config: recordConfig(),
    };
    const store = new MemoryViewStore({ instances: [viewA, viewB] });
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () => testSource()),
      store,
    });
    const { result } = renderHook(() =>
      useWorkbench(engine, 'orders', {
        viewKinds: ['record', 'analysis'],
        instanceId: 'a',
        guardUnload: false,
      }),
    );
    await waitFor(() => expect(result.current.state?.saved?.id).toBe('a'));

    // 1. Own refused write via commands.saveAs is cleared when tryChoose leaves.
    vi.spyOn(store, 'create').mockRejectedValueOnce(
      new ViewStoreError('INVALID', 'too big'),
    );
    await act(async () => {
      await result.current.commands.saveAs({
        title: 'Copy',
        scope: 'personal',
      });
    });
    expect(engine.pendingWrites().size).toBe(1);

    let blocked: unknown;
    act(() => {
      blocked = result.current.tryChoose('b');
    });
    expect(blocked).toBeNull();
    expect(engine.pendingWrites().size).toBe(0);
    await waitFor(() => expect(result.current.state?.saved?.id).toBe('b'));

    // 2. Manager rename conflict stays in engine.pendingWrites() for the manager to resolve.
    await store.rename('b', 'Theirs', '1', { requestId: 'other' });
    await act(async () => {
      await result.current.manager.rename('b', 'Mine');
    });
    expect(engine.pendingWrites().size).toBe(1);

    act(() => {
      blocked = result.current.tryChoose('a');
    });
    expect(blocked).toBeNull();
    await waitFor(() => expect(result.current.state?.saved?.id).toBe('a'));
    expect(engine.pendingWrites().size).toBe(1);
    engine.dispose();
  });
});
