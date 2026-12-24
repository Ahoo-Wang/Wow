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

import { act, cleanup, render, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  emptyDashboardConfig,
  type RecordViewRuntime,
  type ViewInstance,
} from '../src/index.js';
import type {
  MountedViewSurface,
  ViewSurfaceHost,
} from '../src/react/index.js';
import {
  DashboardWorkbench,
  DataWorkbench,
  ViewHost,
} from '../src/ui/index.js';
import {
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
    }: { maxListedViews?: number; isDown?: boolean } = {}) {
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
          <Workbench definitionId={definitionId} />
        </ViewHost>,
      );
      const surface = () => current as MountedViewSurface | null;
      await waitFor(() => {
        expect(surface()).not.toBeNull();
        expect(surface()!.viewListState!().status).not.toBe('loading');
      });
      return { engine, list, surface: () => surface()! };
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

    it('are opened again by way of another, not where asked for while open', async () => {
      const { surface } = await mounted();
      const to = async (id: string) => {
        await act(() => surface().switchView!(id));
        await waitFor(() =>
          expect(surface().runtime.getSnapshot().saved?.id).toBe(id),
        );
        return surface().runtime;
      };
      const first = await to('a');
      expect(await to('a')).toBe(first);
      await to('b');
      expect(first.disposed).toBe(true);
      expect(await to('a')).not.toBe(first);
    });

    it('are switched between, but not over unsaved changes', async () => {
      const { surface } = await mounted();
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
      expect(runtime.getSnapshot().dirty).toBe(true);

      act(() => runtime.revert());
      expect(await to('b')).toEqual({
        ok: true,
        instanceId: 'b',
        title: 'Saved b',
      });
      await waitFor(() =>
        expect(surface().runtime.getSnapshot().saved?.id).toBe('b'),
      );
    });
  },
);
