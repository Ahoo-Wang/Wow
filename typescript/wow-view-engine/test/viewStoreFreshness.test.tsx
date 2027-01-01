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

import {
  cleanup,
  render,
  renderHook,
  screen,
  waitFor,
} from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  type ReadFreshness,
  type ViewInstance,
  type ViewStore,
} from '../src/index.js';
import { useOpenView } from '../src/react/index.js';
import { DataWorkbench } from '../src/ui/index.js';
import { mine, ordersDefinition, resourcesOf, testSource } from './fixtures.js';

afterEach(cleanup);

function storeWithFreshness(
  instances: ViewInstance[],
  freshness: {
    list?: ReadFreshness | ReadFreshness[];
    get?: ReadFreshness;
  },
  pageSize = 100,
): ViewStore {
  const inner = new MemoryViewStore({ instances, pageSize });
  let listCall = 0;
  return {
    list: async (definitionId, options) => {
      const page = await inner.list(definitionId, {
        cursor: options?.cursor,
        signal: options?.signal,
      });
      const level = Array.isArray(freshness.list)
        ? freshness.list[Math.min(listCall++, freshness.list.length - 1)]
        : freshness.list;
      if (level !== undefined) options?.onFreshness?.(level);
      return page;
    },
    get: async (id, options) => {
      const view = await inner.get(id, { signal: options?.signal });
      if (freshness.get !== undefined) options?.onFreshness?.(freshness.get);
      return view;
    },
    create: (input, options) => inner.create(input, options),
    save: (id, config, revision, options) =>
      inner.save(id, config, revision, options),
    rename: (id, title, revision, options) =>
      inner.rename(id, title, revision, options),
    delete: (id, revision, options) => inner.delete(id, revision, options),
    getPreferences: (definitionId, options) =>
      inner.getPreferences(definitionId, options),
    setPreferences: (definitionId, preferences, options) =>
      inner.setPreferences(definitionId, preferences, options),
    permissions: inner.permissions?.bind(inner),
  };
}

describe('view-store freshness propagation and UI notices (#11756)', () => {
  it('merges worst freshness across list pages and propagates onFreshness on engine.list and engine.open', async () => {
    const second: ViewInstance = { ...mine, id: 'orders-2', title: 'Second' };
    const store = storeWithFreshness(
      [mine, second],
      { list: ['rebuilding', 'behind'], get: 'unknown' },
      1,
    );
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () => testSource()),
      store,
    });

    const listReported: ReadFreshness[] = [];
    const listed = await engine.list('orders', {
      onFreshness: f => listReported.push(f),
    });
    expect(listed.freshness).toBe('behind');
    expect(listReported).toEqual(['behind']);

    const openReported: ReadFreshness[] = [];
    const runtime = await engine.open('orders-1', {
      onFreshness: f => openReported.push(f),
    });
    expect(openReported).toEqual(['unknown']);
    engine.close(runtime);

    // Code-declared system view reports current without touching the store.
    const sysReported: ReadFreshness[] = [];
    const sysRuntime = await engine.open('system:orders:all', {
      onFreshness: f => sysReported.push(f),
    });
    expect(sysReported).toEqual(['current']);
    engine.close(sysRuntime);
    engine.dispose();
  });

  it.each(['rebuilding', 'behind', 'unknown'] as const)(
    'surfaces freshness notices on view list, view switcher, view manager, and opened view when store is %s',
    async level => {
      const store = storeWithFreshness([mine], { list: level, get: level });
      const engine = new ViewEngine({
        resources: resourcesOf([ordersDefinition()], () => testSource()),
        store,
      });
      const user = userEvent.setup();
      render(
        <DataWorkbench
          engine={engine}
          definitionId="orders"
          instanceId="orders-1"
          defaultSidebarOpen
        />,
      );

      await screen.findAllByRole('row');

      // Sidebar list freshness banner.
      const listBanner = document.querySelector<HTMLElement>(
        '[data-slot="view-list-freshness"]',
      );
      expect(listBanner).not.toBeNull();
      expect(listBanner?.dataset.freshness).toBe(level);

      // Opened view freshness banner in status line.
      const openBanner = document.querySelector<HTMLElement>(
        '[data-slot="view-open-freshness"]',
      );
      expect(openBanner).not.toBeNull();
      expect(openBanner?.dataset.freshness).toBe(level);

      // Manage views dialog also surfaces the list freshness banner.
      await user.click(screen.getByRole('button', { name: 'Manage views' }));
      await waitFor(() => {
        const managerBanner = document.querySelector<HTMLElement>(
          '[data-slot="view-manager-freshness"]',
        );
        expect(managerBanner).not.toBeNull();
        expect(managerBanner?.dataset.freshness).toBe(level);
      });

      engine.dispose();
    },
  );

  it('shows list freshness notice even when the list is empty while rebuilding, and hides notices when current', async () => {
    const rebuildingStore = storeWithFreshness([], { list: 'rebuilding' });
    const rebuildingEngine = new ViewEngine({
      resources: resourcesOf([ordersDefinition({ views: [] })], () =>
        testSource(),
      ),
      store: rebuildingStore,
    });
    render(
      <DataWorkbench
        engine={rebuildingEngine}
        definitionId="orders"
        defaultSidebarOpen
      />,
    );
    await waitFor(() => {
      const listBanner = document.querySelector<HTMLElement>(
        '[data-slot="view-list-freshness"]',
      );
      expect(listBanner).not.toBeNull();
      expect(listBanner?.dataset.freshness).toBe('rebuilding');
    });
    rebuildingEngine.dispose();
    cleanup();

    const currentStore = storeWithFreshness([mine], {
      list: 'current',
      get: 'current',
    });
    const currentEngine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () => testSource()),
      store: currentStore,
    });
    render(
      <DataWorkbench
        engine={currentEngine}
        definitionId="orders"
        instanceId="orders-1"
        defaultSidebarOpen
      />,
    );
    await screen.findAllByRole('row');
    expect(
      document.querySelector('[data-slot="view-list-freshness"]'),
    ).toBeNull();
    expect(
      document.querySelector('[data-slot="view-open-freshness"]'),
    ).toBeNull();
    currentEngine.dispose();
  });

  it('disposes and unregisters the opened runtime when onFreshness throws', async () => {
    const querySpy = vi.fn(() =>
      Promise.resolve({ list: [], total: 0, exact: true }),
    );
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () => ({
        ...testSource(),
        paged: querySpy,
      })),
      store: storeWithFreshness([mine], { get: 'rebuilding' }),
    });

    await expect(
      engine.open('orders-1', {
        onFreshness: () => {
          throw new Error('observer failed');
        },
      }),
    ).rejects.toThrow('observer failed');

    expect(querySpy).not.toHaveBeenCalled();
    // Opening cleanly afterward works without stale open runtime interference.
    const clean = await engine.open('orders-1');
    expect(clean.disposed).toBe(false);
    engine.close(clean);
    engine.dispose();
  });

  it('suppresses late onFreshness callback on engine.list when aborted after store answers', async () => {
    const controller = new AbortController();
    const inner = new MemoryViewStore({ instances: [mine] });
    const store: ViewStore = {
      ...inner,
      list: (definitionId, options) => {
        const result = inner.list(definitionId, options);
        // Abort right after the store resolved synchronously.
        controller.abort();
        return result;
      },
      get: (id, options) => inner.get(id, options),
      create: (input, options) => inner.create(input, options),
      save: (id, config, revision, options) =>
        inner.save(id, config, revision, options),
      rename: (id, title, revision, options) =>
        inner.rename(id, title, revision, options),
      delete: (id, revision, options) => inner.delete(id, revision, options),
      getPreferences: (definitionId, options) =>
        inner.getPreferences(definitionId, options),
      setPreferences: (definitionId, preferences, options) =>
        inner.setPreferences(definitionId, preferences, options),
    };
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () => testSource()),
      store,
    });
    const reported: ReadFreshness[] = [];
    await engine.list('orders', {
      signal: controller.signal,
      onFreshness: level => reported.push(level),
    });
    expect(reported).toEqual([]);
    engine.dispose();
  });

  it('composes host opening().onFreshness observer inside useOpenView', async () => {
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () => testSource()),
      store: storeWithFreshness([mine], { get: 'behind' }),
    });
    const hostObserved: ReadFreshness[] = [];

    const { result, unmount } = renderHook(() =>
      useOpenView(engine, 'orders-1', {
        opening: () => ({
          onFreshness: level => hostObserved.push(level),
        }),
      }),
    );

    await waitFor(() => expect(result.current.status).toBe('success'));
    expect(result.current.freshness).toBe('behind');
    expect(hostObserved).toEqual(['behind']);
    unmount();
    engine.dispose();
  });

  it('aborts and disposes the runtime if onFreshness aborts the signal or calls forgetCaller', async () => {
    const querySpy = vi.fn(() =>
      Promise.resolve({ list: [], total: 0, exact: true }),
    );
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () => ({
        ...testSource(),
        paged: querySpy,
      })),
      store: storeWithFreshness([mine], { get: 'behind' }),
    });

    const controller = new AbortController();
    await expect(
      engine.open('orders-1', {
        signal: controller.signal,
        onFreshness: () => {
          controller.abort();
        },
      }),
    ).rejects.toThrow();
    expect(querySpy).not.toHaveBeenCalled();

    await expect(
      engine.open('orders-1', {
        onFreshness: () => {
          engine.forgetCaller();
        },
      }),
    ).rejects.toThrow();
    expect(querySpy).not.toHaveBeenCalled();

    // useOpenView forwards the host opening().signal so aborting it inside
    // opening().onFreshness cancels the open without starting a query.
    const hostController = new AbortController();
    const { result, unmount } = renderHook(() =>
      useOpenView(engine, 'orders-1', {
        opening: () => ({
          signal: hostController.signal,
          onFreshness: () => {
            hostController.abort();
          },
        }),
      }),
    );
    await waitFor(() => expect(result.current.status).toBe('error'));
    expect(result.current.runtime).toBeNull();
    expect(querySpy).not.toHaveBeenCalled();
    unmount();
    engine.dispose();
  });

  it('surfaces empty rebuilding notice in NoViews even when the sidebar is folded', async () => {
    const rebuildingEngine = new ViewEngine({
      resources: resourcesOf([ordersDefinition({ views: [] })], () =>
        testSource(),
      ),
      store: storeWithFreshness([], { list: 'rebuilding' }),
    });
    render(
      <DataWorkbench
        engine={rebuildingEngine}
        definitionId="orders"
        defaultSidebarOpen={false}
      />,
    );
    await waitFor(() => {
      const empty = document.querySelector<HTMLElement>(
        '[data-slot="view-none"]',
      );
      expect(empty).not.toBeNull();
      expect(empty?.dataset.freshness).toBe('rebuilding');
      expect(empty?.textContent).toMatch(/rebuilding/i);
    });
    rebuildingEngine.dispose();
  });
});
