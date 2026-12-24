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

import { cleanup, renderHook, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { MemoryViewStore, ViewEngine } from '../src/index.js';
import { useCatalogue } from '../src/ui/dashboard/ViewPicker.js';
import {
  ordersDefinition,
  recordConfig,
  resourcesOf,
  testSource,
} from './fixtures.js';

afterEach(cleanup);

function storeWhoseListRejectsWhenCalledOff(inner: MemoryViewStore) {
  const store = Object.create(inner) as MemoryViewStore;
  store.list = (
    _definitionId: string,
    options: { signal?: AbortSignal } = {},
  ) =>
    new Promise((_resolve, reject) => {
      const signal = options.signal;
      const calledOff = () =>
        reject(new Error('The view store could not be reached: called off.'));
      if (signal?.aborted) {
        calledOff();
        return;
      }
      signal?.addEventListener('abort', calledOff, { once: true });
    });
  return store;
}

describe('ViewPicker useCatalogue rejection handling (#7924)', () => {
  it('handles its own abort when unmounted while lists are in flight', async () => {
    const source = testSource();
    const store = storeWhoseListRejectsWhenCalledOff(
      new MemoryViewStore({ instances: [] }),
    );
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () => source),
      store,
    });

    const unhandled: unknown[] = [];
    const listener = (reason: unknown) => unhandled.push(reason);
    process.on('unhandledRejection', listener);

    try {
      const { unmount } = renderHook(() => useCatalogue(engine, false));
      unmount();
      await new Promise(resolve => setTimeout(resolve, 10));
      expect(unhandled).toEqual([]);
    } finally {
      process.off('unhandledRejection', listener);
    }
  });

  it('surfaces an unexpected list rejection as a failed issue while mounted', async () => {
    const source = testSource();
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () => source),
      store: new MemoryViewStore({ instances: [] }),
    });
    vi.spyOn(engine, 'list').mockRejectedValueOnce(new Error('list exploded'));

    const { result } = renderHook(() => useCatalogue(engine, false));
    await waitFor(() => expect(result.current.loading).toBe(false));
    expect(result.current.views).toEqual([]);
    expect(result.current.failed.map(issue => issue.code)).toEqual([
      'view.list.failed',
    ]);
  });

  it('keeps views from sound definitions when another definition rejects (#9943)', async () => {
    const source = testSource();
    const invoices = {
      ...ordersDefinition(),
      id: 'invoices',
      title: 'Invoices',
    };
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition(), invoices], () => source),
      store: new MemoryViewStore({
        instances: [
          {
            id: 'orders-1',
            definitionId: 'orders',
            title: 'Open orders',
            scope: 'shared',
            revision: '1',
            config: recordConfig(),
          },
        ],
      }),
    });
    const realList = engine.list.bind(engine);
    vi.spyOn(engine, 'list').mockImplementation((defId, options) =>
      defId === 'invoices'
        ? Promise.reject(new Error('source missing'))
        : realList(defId, options),
    );

    const { result } = renderHook(() => useCatalogue(engine, false));
    await waitFor(() => expect(result.current.loading).toBe(false));
    expect(result.current.views.map(view => view.id)).toEqual([
      'system:orders:all',
      'orders-1',
    ]);
    expect(result.current.failed.map(issue => issue.code)).toEqual([
      'view.list.failed',
    ]);
    expect(result.current.failed[0].path).toEqual(['invoices']);
  });
});
