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
 * The plumbing every other hook sits on: one engine created and disposed,
 * one open view subscribed to, and the two small modules that stand between
 * the hooks and the host — page visibility and a thrown command as an Issue.
 */

import { FilterOperator } from '@ahoo-wang/wow-client/dsl';
import { act, cleanup, renderHook, waitFor } from '@testing-library/react';
import { StrictMode } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewCommandError,
  ViewStoreError,
  ViewWriteError,
  issue,
  type FilterTree,
  type RecordViewRuntime,
  type ViewInstance,
  type ViewStore,
} from '../src/index.js';
import {
  browserRuntimeEnvironment,
  documentVisibility,
} from '../src/react/index.js';
import { toIssue } from '../src/runtime/failure/issues.js';
import { useCreateViewEngine } from '../src/react/useCreateViewEngine.js';
import { retryableOpen, useOpenView } from '../src/react/useOpenView.js';
import { useViewRuntime } from '../src/react/useViewRuntime.js';
import {
  deferred,
  mine,
  nextTask,
  ordersDefinition,
  recordConfig,
  requireRecordConfig,
  testSource,
  testEnvironment,
  resourcesOf,
} from './fixtures.js';
import { DESCRIPTOR_MAX_AGE_MS } from '../src/capabilities/index.js';
import {
  describedField,
  ordersDescriptor,
  read,
} from './fixtures/descriptor.js';
import { engineWith } from './fixtures/hooks.js';

afterEach(cleanup);

describe('useCreateViewEngine', () => {
  it('builds one engine and disposes it on unmount', () => {
    const store = new MemoryViewStore();
    const { result, rerender, unmount } = renderHook(() =>
      useCreateViewEngine({
        resources: resourcesOf([ordersDefinition()], () => testSource()),
        store,
      }),
    );
    const engine = result.current;

    rerender();
    expect(result.current).toBe(engine);

    const runtime = engine.create('orders', {
      title: 'New',
      audience: 'personal',
      config: recordConfig(),
    });
    unmount();

    expect(engine.openRuntimes()).toEqual([]);
    // Disposal ends the open views, not the engine: a remount can reuse it,
    // which is what React's development double-invoke does.
    runtime.edit({ pageSize: 10 });
    expect(runtime.getSnapshot().draft.pageSize).toBe(20);
    expect(() =>
      engine.create('orders', {
        title: 'Again',
        audience: 'personal',
        config: recordConfig(),
      }),
    ).not.toThrow();
  });

  /**
   * #5562: StrictMode runs an effect's clean-up and set-up again over the
   * same engine. Coming back to the page checks a stale descriptor again
   * for as long as a view watches it — the views opened after the second
   * set-up included — and nothing listens once none is open.
   */
  describe('coming back to the page over an engine StrictMode set up twice', () => {
    const unsortable = () => ({
      ...ordersDescriptor(),
      version: 'sha256:orders-2',
      fields: ordersDescriptor().fields.map(field =>
        field.path === 'amount'
          ? describedField('amount', { sort: { paged: false, cursor: false } })
          : field,
      ),
    });

    function strictEngine() {
      const clock = testEnvironment();
      const subscribe = vi.spyOn(clock.environment.visibility, 'subscribe');
      const describe = vi.fn(() => Promise.resolve(read(ordersDescriptor())));
      const source = testSource({ describe });
      const view = renderHook(
        () =>
          useCreateViewEngine({
            store: new MemoryViewStore(),
            resources: resourcesOf([ordersDefinition()], () => source),
            environment: clock.environment,
          }),
        { wrapper: StrictMode },
      );
      return { clock, subscribe, describe, view };
    }

    const sortable = (runtime: {
      fields: readonly { name: string; sortable?: boolean }[];
    }) => runtime.fields.find(field => field.name === 'amount')?.sortable;

    it('checks a stale descriptor again and narrows the open view', async () => {
      const { clock, describe, view } = strictEngine();
      const runtime = await view.result.current.open('system:orders:all');
      await act(nextTask);
      expect(describe).toHaveBeenCalledTimes(1);
      expect(sortable(runtime)).toBe(true);

      describe.mockResolvedValue(read(unsortable()));
      clock.advance(DESCRIPTOR_MAX_AGE_MS);
      clock.setVisible(false);
      clock.setVisible(true);
      await act(nextTask);

      expect(describe).toHaveBeenCalledTimes(2);
      expect(sortable(runtime)).toBe(false);
      view.unmount();
    });

    it('stops listening once the engine is let go', async () => {
      const { subscribe, view } = strictEngine();
      await view.result.current.open('system:orders:all');
      await act(nextTask);
      const stops = subscribe.mock.results.map(
        result => result.value as () => boolean,
      );
      expect(stops.length).toBeGreaterThan(0);

      view.unmount();

      // Each subscription is let go; a second call finds nothing left.
      expect(stops.map(stop => stop())).toEqual(stops.map(() => false));
    });
  });

  it('keeps page-visibility awareness when options carry an explicit undefined', () => {
    const store = new MemoryViewStore();
    const hidden = vi
      .spyOn(document, 'visibilityState', 'get')
      .mockReturnValue('hidden');
    const { result } = renderHook(() =>
      useCreateViewEngine({
        resources: resourcesOf([], () => testSource()),
        store,
        environment: undefined,
      }),
    );

    expect(result.current.environment.visibility.isVisible()).toBe(false);
    hidden.mockRestore();
  });

  it('takes the environment a caller injects', () => {
    const store = new MemoryViewStore();
    const environment = browserRuntimeEnvironment({
      timeZone: 'Asia/Shanghai',
    });
    const { result } = renderHook(() =>
      useCreateViewEngine({
        resources: resourcesOf([], () => testSource()),
        store,
        environment,
      }),
    );
    expect(result.current.environment.timeZone).toBe('Asia/Shanghai');
  });
});

describe('useViewRuntime', () => {
  it('returns null without a runtime and tracks one when given', async () => {
    const { engine } = engineWith();
    const runtime = engine.create('orders', {
      title: 'New',
      audience: 'personal',
      config: recordConfig(),
    });

    const { result, rerender } = renderHook(
      ({ target }: { target: RecordViewRuntime | null }) =>
        useViewRuntime(target),
      { initialProps: { target: null as RecordViewRuntime | null } },
    );
    expect(result.current).toBeNull();

    rerender({ target: runtime });
    await waitFor(() => expect(result.current?.query.status).toBe('success'));

    act(() => runtime.edit({ pageSize: 33 }));
    expect(result.current?.draft.pageSize).toBe(33);
  });
});

describe('useOpenView', () => {
  it('opens, swaps and disposes as the id changes', async () => {
    const { engine, store } = engineWith();
    await store.create(
      {
        definitionId: 'orders',
        title: 'Second',
        scope: 'personal',
        config: recordConfig(),
      },
      { requestId: 'seed' },
    );

    const { result, rerender } = renderHook(
      ({ id }: { id: string | null }) => useOpenView(engine, id),
      { initialProps: { id: 'orders-1' as string | null } },
    );
    expect(result.current.status).toBe('loading');
    await waitFor(() => expect(result.current.runtime).not.toBeNull());
    const first = result.current.runtime;

    rerender({ id: 'orders-2' });
    expect(result.current.status).toBe('loading');
    await waitFor(() => expect(result.current.runtime?.id).not.toBe(first?.id));

    // The one it replaced is disposed, so it stops answering commands.
    first?.edit({ pageSize: 11 });
    expect(requireRecordConfig(first!.getSnapshot().draft).pageSize).toBe(20);
  });

  it('reports a failure to open as an issue', async () => {
    const { engine } = engineWith();
    const { result } = renderHook(() => useOpenView(engine, 'missing'));

    await waitFor(() =>
      expect(result.current.error).toMatchObject({
        code: 'view.open.failed.not-found',
      }),
    );
    expect(result.current.runtime).toBeNull();
  });

  it('asks the engine about an empty id rather than idling', async () => {
    const { engine } = engineWith();
    const { result } = renderHook(() => useOpenView(engine, ''));

    await waitFor(() => expect(result.current.error).not.toBeNull());
    expect(result.current.status).not.toBe('loading');
  });

  it('stays idle without an id', () => {
    const { engine } = engineWith();
    const { result } = renderHook(() => useOpenView(engine, null));

    expect(result.current).toEqual({
      runtime: null,
      status: 'idle',
      error: null,
      scopeFilterIssues: [],
      retry: expect.any(Function),
    });
  });

  /**
   * A refused narrowing leaves the wider condition in force, so the result on
   * screen answers a question the host has already withdrawn. The issues were
   * dropped on the floor, which made that silent.
   */
  it('hands back the issues a refused narrowing produced', async () => {
    const { engine } = engineWith();
    const refused: FilterTree = {
      op: 'and',
      children: [
        { field: 'nope', operator: `${FilterOperator.EQ}`, value: 'x' },
      ],
    };
    const { result, rerender } = renderHook(
      ({ scope }: { scope: FilterTree | null }) =>
        useOpenView(engine, 'orders-1', { scopeFilter: scope }),
      { initialProps: { scope: null as FilterTree | null } },
    );
    await waitFor(() => expect(result.current.runtime).not.toBeNull());
    expect(result.current.scopeFilterIssues).toEqual([]);

    rerender({ scope: refused });

    await waitFor(() =>
      expect(
        result.current.scopeFilterIssues.some(
          found => found.severity === 'error',
        ),
      ).toBe(true),
    );
  });

  /**
   * The same on the first open (D17-5). The condition goes in at
   * construction, where nobody holds a return value, so the refusal is read
   * off the runtime — and the view asks nothing, without being taken for one
   * to be fixed for something that was never its own.
   */
  it('hands back the issues a narrowing refused on open produced', async () => {
    const source = testSource();
    const { engine } = engineWith({ source });
    const refused: FilterTree = {
      op: 'and',
      children: [
        { field: 'nope', operator: `${FilterOperator.EQ}`, value: 'x' },
      ],
    };

    const { result } = renderHook(() =>
      useOpenView(engine, 'orders-1', { scopeFilter: refused }),
    );

    await waitFor(() =>
      expect(result.current.scopeFilterIssues.map(found => found.code)).toEqual(
        ['filter.field.unknown'],
      ),
    );
    const held = result.current.runtime!.getSnapshot();
    expect(held.issues).toEqual([]);
    expect(held.query.error?.code).toBe('runtime.scope.refused');
    expect(source.paged).not.toHaveBeenCalled();
  });

  /**
   * `setScopeFilter` reports every finding of the merged condition, so a
   * view whose saved config already carried a warning answered an accepted
   * narrowing with that warning, and the hook called it a refusal.
   */
  it('does not call an accepted narrowing refused over a warning', async () => {
    const source = testSource();
    const { engine } = engineWith({
      source,
      instances: [
        {
          ...mine,
          config: recordConfig({
            filterMode: 'simple',
            filter: {
              op: 'or',
              children: [
                {
                  field: 'warehouse',
                  operator: `${FilterOperator.EQ}`,
                  value: 'CN',
                },
              ],
            },
          }),
        },
      ],
    });
    const narrowed: FilterTree = {
      op: 'and',
      children: [
        { field: 'warehouse', operator: `${FilterOperator.EQ}`, value: 'US' },
      ],
    };
    const { result, rerender } = renderHook(
      ({ scope }: { scope: FilterTree | null }) =>
        useOpenView(engine, 'orders-1', { scopeFilter: scope }),
      { initialProps: { scope: null as FilterTree | null } },
    );
    await waitFor(() => expect(result.current.runtime).not.toBeNull());

    rerender({ scope: narrowed });

    // The narrowing went through: the query carries it.
    await waitFor(() =>
      expect(
        vi
          .mocked(source.paged)
          .mock.calls.some(([query]) =>
            JSON.stringify(query.filter).includes('US'),
          ),
      ).toBe(true),
    );
    expect(result.current.scopeFilterIssues).toEqual([]);
    // The warning is still the runtime's to show.
    expect(
      result.current.runtime?.getSnapshot().issues.map(found => found.code),
    ).toContain('config.filterMode.not-simple');
  });

  it('opens the id again when its runtime is disposed under it', async () => {
    const { engine } = engineWith();
    const { result } = renderHook(() => useOpenView(engine, 'orders-1'));
    await waitFor(() => expect(result.current.runtime).not.toBeNull());
    const first = result.current.runtime!;

    // Let go behind the hook's back, as the engine does with the runtime of
    // an instance that was deleted. Disposal is the runtime's last
    // notification, so the hook hears of it without a render from anyone.
    act(() => engine.close(first));

    // Not the dead one, and not handed out as if it were alive.
    expect(result.current.runtime).toBeNull();
    expect(result.current.status).toBe('loading');
    await waitFor(() => expect(result.current.runtime).not.toBeNull());
    expect(result.current.runtime).not.toBe(first);
    expect(result.current.runtime?.disposed).toBe(false);
  });

  it('reports a deleted view as gone rather than keeping its dead runtime', async () => {
    const { engine } = engineWith();
    const { result } = renderHook(() => useOpenView(engine, 'orders-1'));
    await waitFor(() => expect(result.current.runtime).not.toBeNull());

    await act(() => engine.delete('orders-1'));

    await waitFor(() =>
      expect(result.current.error).toMatchObject({
        code: 'view.open.failed.not-found',
      }),
    );
    expect(result.current.runtime).toBeNull();
    expect(result.current.status).not.toBe('loading');
  });

  it('opens the id again when asked, after a failure that may pass', async () => {
    const { engine, store } = engineWith();
    const get = vi
      .spyOn(store, 'get')
      .mockRejectedValueOnce(new ViewStoreError('UNAVAILABLE', 'offline'));
    const { result } = renderHook(() => useOpenView(engine, 'orders-1'));
    await waitFor(() =>
      expect(result.current.error).toMatchObject({
        code: 'view.open.failed.unavailable',
      }),
    );
    expect(retryableOpen(result.current.error)).toBe(true);

    act(() => result.current.retry());

    // Opening again, said as an opening rather than as the old failure.
    expect(result.current.error).toBeNull();
    expect(result.current.status).toBe('loading');
    await waitFor(() => expect(result.current.runtime).not.toBeNull());
    expect(get).toHaveBeenCalledTimes(2);
  });

  it('offers to try again only where asking again may change the answer', () => {
    const failed = (code: string) => issue(code, []);
    expect(retryableOpen(null)).toBe(false);
    expect(retryableOpen(failed('view.open.failed'))).toBe(true);
    expect(retryableOpen(failed('view.open.failed.unavailable'))).toBe(true);
    expect(retryableOpen(failed('view.open.failed.unavailable.server'))).toBe(
      true,
    );
    expect(retryableOpen(failed('view.definition.not-found'))).toBe(true);
    expect(retryableOpen(failed('view.open.failed.not-found'))).toBe(false);
    expect(retryableOpen(failed('view.open.failed.forbidden'))).toBe(false);
    expect(retryableOpen(failed('view.open.failed.unsupported'))).toBe(false);
    expect(retryableOpen(failed('view.open.wrong-kind'))).toBe(false);
  });

  it('calls off an open still reading when it is unmounted, and leaves no view behind', async () => {
    const source = testSource();
    const { engine, store } = engineWith({ source });
    const held = deferred<ViewInstance>();
    const get = vi
      .spyOn<ViewStore, 'get'>(store, 'get')
      .mockReturnValueOnce(held.promise);
    const open = vi.spyOn(engine, 'open');
    const { unmount } = renderHook(() => useOpenView(engine, 'orders-1'));
    const signal = get.mock.calls[0]?.[1]?.signal;
    expect(signal?.aborted).toBe(false);

    unmount();
    expect(signal?.aborted).toBe(true);
    held.resolve(mine);

    // The open hears the abort: nobody holds a runtime, so none is made.
    await expect(open.mock.results[0].value).rejects.toMatchObject({
      name: 'AbortError',
    });
    expect(engine.openRuntimes()).toEqual([]);
    expect(source.paged).not.toHaveBeenCalled();
  });
});

describe('visibility and issues', () => {
  it('follows the document and stops listening when asked', () => {
    const visibility = documentVisibility();
    const listener = vi.fn();
    const unsubscribe = visibility.subscribe(listener);

    document.dispatchEvent(new Event('visibilitychange'));
    expect(listener).toHaveBeenCalledTimes(1);
    expect(visibility.isVisible()).toBe(true);

    unsubscribe();
    document.dispatchEvent(new Event('visibilitychange'));
    expect(listener).toHaveBeenCalledTimes(1);
  });

  it('assumes visible where there is no document at all', () => {
    vi.stubGlobal('document', undefined);
    try {
      expect(documentVisibility().isVisible()).toBe(true);
      expect(documentVisibility().subscribe(() => {})).toBeInstanceOf(Function);
    } finally {
      vi.unstubAllGlobals();
    }
  });

  it('reports a hidden document as not visible', () => {
    const hidden = vi
      .spyOn(document, 'visibilityState', 'get')
      .mockReturnValue('hidden');

    expect(documentVisibility().isVisible()).toBe(false);
    hidden.mockRestore();
  });

  it('maps every failure onto one Issue shape', () => {
    expect(
      toIssue(new ViewCommandError(issue('view.title.empty', [])), 'x'),
    ).toMatchObject({ code: 'view.title.empty' });

    expect(
      toIssue(
        new ViewWriteError({
          kind: 'rejected',
          requestId: 'r',
          payload: {
            action: 'delete',
            id: 'a',
            definitionId: 'orders',
            revision: '1',
          },
          issue: issue('view.write.forbidden', []),
        }),
        'x',
      ),
    ).toMatchObject({ code: 'view.write.forbidden' });

    expect(
      toIssue(
        new ViewWriteError({
          kind: 'unknown',
          requestId: 'r',
          payload: {
            action: 'delete',
            id: 'a',
            definitionId: 'orders',
            revision: '1',
          },
        }),
        'view.delete.failed',
      ),
    ).toMatchObject({ code: 'view.delete.failed.unknown' });

    expect(toIssue(new ViewStoreError('CONFLICT', 'moved'), 'x')).toMatchObject(
      {
        code: 'x.conflict',
      },
    );
    expect(toIssue(new Error('boom'), 'x')).toMatchObject({
      code: 'x',
      params: { reason: 'boom' },
    });
    expect(toIssue('boom', 'x')).toMatchObject({ params: { reason: 'boom' } });
  });
});
