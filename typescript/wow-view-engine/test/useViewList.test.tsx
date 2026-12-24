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
 * The view summaries a sidebar draws: whose views they are, the order the
 * user put them in, the default among them, and what a list narrowed to one
 * kind still shows.
 */

import { act, cleanup, renderHook, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  ViewStoreError,
  type ViewInstance,
  type ViewListPage,
  type ViewPreferences,
  type ViewStore,
} from '../src/index.js';
import { useViewList } from '../src/react/index.js';
import { analysisConfig, mine } from './fixtures.js';
import { engineWith } from './fixtures/hooks.js';

afterEach(cleanup);

describe('useViewList', () => {
  it('orders by preference and resolves the default', async () => {
    const { engine, store } = engineWith();
    await store.setPreferences(
      'orders',
      {
        order: ['orders-1', 'system:orders:all'],
        defaultInstanceId: 'orders-1',
        revision: '0',
      },
      { requestId: 'seed' },
    );

    const { result } = renderHook(() => useViewList(engine, 'orders'));
    expect(result.current.status).toBe('loading');

    await waitFor(() => expect(result.current.status).not.toBe('loading'));
    expect(result.current.items.map(item => item.id)).toEqual([
      'orders-1',
      'system:orders:all',
    ]);
    expect(result.current.defaultInstanceId).toBe('orders-1');
    expect(result.current.permissions.createPersonal).toBe(true);
  });

  it('names no default until preferences have settled', async () => {
    const { engine, store } = engineWith();
    let release: (value: ViewPreferences) => void = () => {};
    vi.spyOn(store, 'getPreferences').mockReturnValueOnce(
      new Promise<ViewPreferences>(resolve => {
        release = resolve;
      }),
    );

    const { result } = renderHook(() => useViewList(engine, 'orders'));
    await waitFor(() => expect(result.current.items).toHaveLength(2));

    // The list is in, the preferences are not: answering now would open one
    // view and swap it for another a moment later.
    expect(result.current.defaultInstanceId).toBeNull();
    // And says so: null here is no answer yet, not an answer of none.
    expect(result.current.preferences.value).toBeNull();
    expect(result.current.preferences.status).toBe('loading');

    act(() =>
      release({ order: [], defaultInstanceId: 'orders-1', revision: '1' }),
    );
    await waitFor(() =>
      expect(result.current.defaultInstanceId).toBe('orders-1'),
    );
    expect(result.current.preferences.status).not.toBe('loading');
  });

  it('calls off its reads of the list and the preferences when it is unmounted', async () => {
    const { engine, store } = engineWith();
    const list = vi
      .spyOn<ViewStore, 'list'>(store, 'list')
      .mockReturnValueOnce(new Promise<ViewListPage>(() => {}));
    const preferences = vi
      .spyOn<ViewStore, 'getPreferences'>(store, 'getPreferences')
      .mockReturnValueOnce(new Promise<ViewPreferences>(() => {}));

    const { unmount } = renderHook(() => useViewList(engine, 'orders'));
    await waitFor(() => expect(preferences).toHaveBeenCalled());
    const signals = [
      list.mock.calls[0]?.[1]?.signal,
      preferences.mock.calls[0]?.[1]?.signal,
    ];
    expect(signals.map(signal => signal?.aborted)).toEqual([false, false]);

    unmount();

    expect(signals.map(signal => signal?.aborted)).toEqual([true, true]);
  });

  it('falls back to server order once preferences have failed', async () => {
    const { engine, store } = engineWith();
    vi.spyOn(store, 'getPreferences').mockRejectedValueOnce(
      new ViewStoreError('UNAVAILABLE', 'offline'),
    );

    const { result } = renderHook(() => useViewList(engine, 'orders'));

    await waitFor(() =>
      expect(result.current.defaultInstanceId).toBe('system:orders:all'),
    );
    // A failure is an answer too: nothing the reader set can come later.
    expect(result.current.preferences.status).not.toBe('loading');
  });

  it('keeps a failed list and failed preferences apart', async () => {
    const { engine, store } = engineWith();
    vi.spyOn(store, 'list').mockRejectedValueOnce(
      new ViewStoreError('UNAVAILABLE', 'offline'),
    );
    vi.spyOn(store, 'getPreferences').mockRejectedValueOnce(
      new ViewStoreError('FORBIDDEN', 'nope'),
    );

    const { result } = renderHook(() => useViewList(engine, 'orders'));

    await waitFor(() => expect(result.current.error).not.toBeNull());
    expect(result.current.error?.code).toBe('view.list.failed.unavailable');
    expect(result.current.preferences.error?.code).toBe(
      'view.preferences.load-failed.forbidden',
    );
    // The declared view is listed whatever the store said, and with no
    // preferences it is the default in server order: every definition keeps
    // one view that opens.
    expect(result.current.items.map(item => item.id)).toEqual([
      'system:orders:all',
    ]);
    expect(result.current.defaultInstanceId).toBe('system:orders:all');
  });

  /**
   * A reload that fails keeps what was on screen. Blanking the list moved
   * the default, the workbench closed the runtime that was riding on it,
   * and an unsaved draft went without a question (F-05).
   */
  it('keeps the previous list when a reload fails', async () => {
    const { engine, store } = engineWith();
    const { result } = renderHook(() => useViewList(engine, 'orders'));
    await waitFor(() => expect(result.current.status).not.toBe('loading'));
    expect(result.current.items.map(item => item.id)).toContain('orders-1');

    vi.spyOn(store, 'list').mockRejectedValueOnce(
      new ViewStoreError('UNAVAILABLE', 'offline'),
    );
    act(() => result.current.refresh());
    await waitFor(() => expect(result.current.error).not.toBeNull());

    // The saved view is still listed, from the answer before the failure;
    // the failure is said beside it.
    expect(result.current.items.map(item => item.id)).toEqual([
      'system:orders:all',
      'orders-1',
    ]);
    expect(result.current.defaultInstanceId).not.toBeNull();
  });

  /**
   * One data definition holds record and analysis instances together, and a
   * workbench draws one of them. The narrowing has to happen before the
   * default is resolved: a stored default of the other kind used to be
   * handed to a workbench that then rendered a header over nothing.
   */
  describe('narrowed to one kind', () => {
    const chart: ViewInstance = {
      id: 'orders-chart',
      definitionId: 'orders',
      title: 'By warehouse',
      scope: 'personal',
      revision: '1',
      config: analysisConfig(),
    };

    async function listOf(kind: 'record' | 'analysis' | undefined) {
      const { engine, store } = engineWith({ instances: [mine, chart] });
      await store.setPreferences(
        'orders',
        {
          order: ['orders-chart', 'orders-1'],
          // Stored by the analysis workbench; the record one must not take it.
          defaultInstanceId: 'orders-chart',
          revision: '0',
        },
        { requestId: 'seed' },
      );
      const rendered = renderHook(() =>
        useViewList(engine, 'orders', kind ? { viewKinds: [kind] } : undefined),
      );
      await waitFor(() =>
        expect(rendered.result.current.status).not.toBe('loading'),
      );
      return rendered.result;
    }

    it('lists every kind when no kind is asked for', async () => {
      const result = await listOf(undefined);

      expect(result.current.items.map(item => item.id)).toEqual([
        'orders-chart',
        'orders-1',
        'system:orders:all',
      ]);
      expect(result.current.defaultInstanceId).toBe('orders-chart');
    });

    it('lists only that kind and defaults among it', async () => {
      const result = await listOf('record');

      // The analysis view is neither offered nor opened by default: the
      // stored default names it, and it is not one of these, so the first
      // of the ordered record views answers instead.
      expect(result.current.items.map(item => item.id)).toEqual([
        'orders-1',
        'system:orders:all',
      ]);
      expect(result.current.defaultInstanceId).toBe('orders-1');
    });

    it('keeps the stored default when it is of the kind asked for', async () => {
      const result = await listOf('analysis');

      expect(result.current.items.map(item => item.id)).toEqual([
        'orders-chart',
      ]);
      expect(result.current.defaultInstanceId).toBe('orders-chart');
    });
  });

  /**
   * Nobody calls `reload` in these three: the host writes through the engine
   * and the list hears it (D15). The contract that used to be a sentence in
   * design/react.md — "pass `without` when you delete around the manager" —
   * is these tests now.
   */
  describe('what the engine says has changed', () => {
    it('loses the row a host deleted straight through the engine', async () => {
      const { engine } = engineWith();
      const { result } = renderHook(() => useViewList(engine, 'orders'));
      await waitFor(() => expect(result.current.status).not.toBe('loading'));
      expect(result.current.items).toHaveLength(2);

      await act(() => engine.delete('orders-1'));

      await waitFor(() =>
        expect(result.current.items.map(item => item.id)).toEqual([
          'system:orders:all',
        ]),
      );
    });

    it('drops it before the store has answered, default and all', async () => {
      const { engine, store } = engineWith();
      await store.setPreferences(
        'orders',
        {
          order: ['orders-1', 'system:orders:all'],
          defaultInstanceId: 'orders-1',
          revision: '0',
        },
        { requestId: 'seed' },
      );
      const { result } = renderHook(() => useViewList(engine, 'orders'));
      await waitFor(() => expect(result.current.status).not.toBe('loading'));
      expect(result.current.defaultInstanceId).toBe('orders-1');

      let release: (value: ViewListPage) => void = () => {};
      vi.spyOn(store, 'list').mockReturnValueOnce(
        new Promise<ViewListPage>(resolve => {
          release = resolve;
        }),
      );

      await act(() => engine.delete('orders-1'));

      // The reload is still out, and the row is already gone: a workbench
      // riding on the default must not reopen what was just disposed.
      expect(result.current.status).toBe('loading');
      expect(result.current.items.map(item => item.id)).toEqual([
        'system:orders:all',
      ]);
      expect(result.current.defaultInstanceId).toBe('system:orders:all');

      act(() => release({ items: [], nextCursor: null }));
      await waitFor(() => expect(result.current.status).not.toBe('loading'));
    });

    it('keeps a deleted view out of the list and default when the reload listing fails', async () => {
      const { engine, store } = engineWith();
      await store.setPreferences(
        'orders',
        {
          order: ['orders-1', 'system:orders:all'],
          defaultInstanceId: 'orders-1',
          revision: '0',
        },
        { requestId: 'seed' },
      );
      const { result } = renderHook(() => useViewList(engine, 'orders'));
      await waitFor(() => expect(result.current.status).not.toBe('loading'));
      expect(result.current.defaultInstanceId).toBe('orders-1');

      vi.spyOn(store, 'list').mockRejectedValueOnce(new Error('store down'));

      await act(() => engine.delete('orders-1'));
      await waitFor(() => expect(result.current.status).toBe('error'));

      expect(result.current.items.map(item => item.id)).toEqual([
        'system:orders:all',
      ]);
      expect(result.current.defaultInstanceId).toBe('system:orders:all');
    });

    it('keeps a deleted view out of the list and default when engine.list rejects', async () => {
      const { engine, store } = engineWith();
      await store.setPreferences(
        'orders',
        {
          order: ['orders-1', 'system:orders:all'],
          defaultInstanceId: 'orders-1',
          revision: '0',
        },
        { requestId: 'seed' },
      );
      const { result } = renderHook(() => useViewList(engine, 'orders'));
      await waitFor(() => expect(result.current.status).not.toBe('loading'));
      expect(result.current.defaultInstanceId).toBe('orders-1');

      vi.spyOn(engine, 'list').mockRejectedValueOnce(new Error('list refused'));

      await act(() => engine.delete('orders-1'));
      await waitFor(() => expect(result.current.status).toBe('error'));

      expect(result.current.items.map(item => item.id)).toEqual([
        'system:orders:all',
      ]);
      expect(result.current.defaultInstanceId).toBe('system:orders:all');
    });

    it('reads the list again when a view is renamed', async () => {
      const { engine } = engineWith();
      const { result } = renderHook(() => useViewList(engine, 'orders'));
      await waitFor(() => expect(result.current.status).not.toBe('loading'));

      await act(() => engine.rename('orders-1', 'Renamed'));

      await waitFor(() =>
        expect(
          result.current.items.find(item => item.id === 'orders-1')?.title,
        ).toBe('Renamed'),
      );
    });

    it('stops listening once it is unmounted', async () => {
      const { engine, store } = engineWith();
      const { result, unmount } = renderHook(() =>
        useViewList(engine, 'orders'),
      );
      await waitFor(() => expect(result.current.status).not.toBe('loading'));
      const list = vi.spyOn(store, 'list');

      unmount();
      await engine.delete('orders-1');

      expect(list).not.toHaveBeenCalled();
    });
  });

  it('reloads on demand', async () => {
    const { engine, store } = engineWith();
    const list = vi.spyOn(store, 'list');
    const { result } = renderHook(() => useViewList(engine, 'orders'));
    await waitFor(() => expect(result.current.status).not.toBe('loading'));

    act(() => result.current.refresh());

    await waitFor(() => {
      expect(list).toHaveBeenCalledTimes(2);
      expect(result.current.items).toHaveLength(2);
    });
  });

  it('clears the previous engine list and default when engine changes under the same definitionId (#9920)', async () => {
    const first = engineWith();
    await first.store.setPreferences(
      'orders',
      {
        order: ['orders-1', 'system:orders:all'],
        defaultInstanceId: 'orders-1',
        revision: '0',
      },
      { requestId: 'seed-1' },
    );

    const second = engineWith();
    let releaseList!: (page: ViewListPage) => void;
    let releasePrefs!: (prefs: ViewPreferences) => void;
    vi.spyOn(second.store, 'list').mockReturnValueOnce(
      new Promise<ViewListPage>(resolve => {
        releaseList = resolve;
      }),
    );
    vi.spyOn(second.store, 'getPreferences').mockReturnValueOnce(
      new Promise<ViewPreferences>(resolve => {
        releasePrefs = resolve;
      }),
    );

    const { result, rerender } = renderHook(
      ({ engine }) => useViewList(engine, 'orders'),
      { initialProps: { engine: first.engine } },
    );
    await waitFor(() => expect(result.current.status).toBe('success'));
    expect(result.current.defaultInstanceId).toBe('orders-1');
    expect(result.current.items.map(item => item.id)).toEqual([
      'orders-1',
      'system:orders:all',
    ]);

    rerender({ engine: second.engine });

    expect(result.current.status).toBe('loading');
    expect(result.current.items).toEqual([]);
    expect(result.current.defaultInstanceId).toBeNull();
    expect(result.current.preferences.status).toBe('loading');
    expect(result.current.preferences.value).toBeNull();

    act(() => {
      releaseList({ items: [], nextCursor: null });
      releasePrefs({ order: [], defaultInstanceId: null, revision: '0' });
    });
    await waitFor(() => expect(result.current.status).toBe('success'));
    expect(result.current.defaultInstanceId).toBe('system:orders:all');
  });
});
