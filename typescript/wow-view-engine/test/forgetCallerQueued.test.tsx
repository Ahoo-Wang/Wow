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

/** A command queued behind another is sent for the caller who pressed it, or not at all. */

import { act, renderHook, waitFor } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import { MemoryViewStore, ViewEngine } from '../src/index.js';
import {
  useSaveCommands,
  useViewList,
  useViewManager,
} from '../src/react/index.js';
import { deferred, mine, ordersDefinition, testSource } from './fixtures.js';

/** A store whose first rename waits to be let go. */
function setup() {
  const store = new MemoryViewStore({
    instances: [mine, { ...mine, id: 'orders-2', title: 'Second' }],
  });
  const engine = new ViewEngine({
    resources: [{ definition: ordersDefinition(), source: testSource() }],
    store,
  });
  const go = deferred<void>();
  const rename = store.rename.bind(store);
  const renames = vi
    .spyOn(store, 'rename')
    .mockImplementationOnce(async (...args) => {
      await go.promise;
      return rename(...args);
    });
  return { engine, store, go, renames };
}

describe('a command queued when the caller changes', () => {
  it('is not sent from the view manager, unmounted or not', async () => {
    const { engine, go, renames } = setup();
    const { result, unmount } = renderHook(() => {
      const list = useViewList(engine, 'orders');
      return { list, manager: useViewManager(engine, 'orders', { list }) };
    });
    await waitFor(() => expect(result.current.list.status).toBe('success'));
    let second: Promise<unknown> = Promise.resolve();
    act(() => {
      void result.current.manager.rename('orders-1', 'One');
      second = result.current.manager.rename('orders-2', 'Two');
    });
    await waitFor(() => expect(renames).toHaveBeenCalledTimes(1));
    engine.forgetCaller();
    unmount();
    go.resolve();
    await second;
    expect(renames).toHaveBeenCalledTimes(1);
  });

  it('is not sent from the open view', async () => {
    const { engine, store, go, renames } = setup();
    const view = await engine.open('orders-1');
    const { result } = renderHook(() => useSaveCommands(engine, view));
    const create = vi.spyOn(store, 'create');
    let second: Promise<unknown> = Promise.resolve();
    act(() => {
      void result.current.rename('One');
      second = result.current.saveAs({ title: 'Copy', scope: 'personal' });
    });
    await waitFor(() => expect(renames).toHaveBeenCalledTimes(1));
    engine.forgetCaller();
    go.resolve();
    await act(async () => {
      expect(await second).toBeNull();
    });
    expect(create).not.toHaveBeenCalled();
    expect(result.current.state.error?.code).toBe('view.write.caller-changed');
  });
});
