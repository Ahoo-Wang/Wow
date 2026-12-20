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
 * `forgetCaller`: a host that keeps one engine while who is asking changes
 * shows the next caller nothing the last one read or wrote, what was still
 * on its way included.
 */

import { describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  ViewStoreError,
  isViewWriteError,
  type ViewPreferences,
  type ViewStore,
} from '../src/index.js';
import { memorySource } from '../src/testing/index.js';
import { deferred, mine, ordersDefinition } from './fixtures.js';

/** Alice's store and Bob's, behind one port: whoever is asking now. */
function twoCallers() {
  const of = (title: string, revision: string, order: string[]) =>
    new MemoryViewStore({
      instances: [{ ...mine, title }],
      preferences: {
        orders: { order, defaultInstanceId: null, revision },
      },
    });
  const stores = {
    alice: of('Alice’s', '7', ['orders-1']),
    bob: of('Bob’s', '3', []),
  };
  const held: { caller: keyof typeof stores } = { caller: 'alice' };
  const store = new Proxy({} as ViewStore, {
    // Asked of whoever calls when it is called, not when it was looked up.
    get: (_, member: keyof ViewStore) =>
      typeof stores.alice[member] === 'function'
        ? (...args: unknown[]) =>
            (
              stores[held.caller][member] as (...given: unknown[]) => unknown
            ).apply(stores[held.caller], args)
        : undefined,
  });
  const names = vi.fn(async (ids: readonly (string | number)[]) =>
    ids.map(value => ({ value, label: `${held.caller}:${value}` })),
  );
  const engine = new ViewEngine({
    resources: [{ definition: ordersDefinition(), source: memorySource([]) }],
    store,
    optionSource: () => ({ search: async () => [], resolve: names }) as never,
  });
  return {
    engine,
    stores,
    names,
    as: (caller: keyof typeof stores) => (held.caller = caller),
  };
}

describe('ViewEngine.forgetCaller', () => {
  it('writes the next caller’s preferences from their own, not from the last one’s', async () => {
    const { engine, stores, as } = twoCallers();
    await engine.preferences('orders');
    const write = vi.spyOn(stores.bob, 'setPreferences');
    as('bob');
    engine.forgetCaller();
    await engine.reorder('orders', ['system:orders:all']);
    expect(write.mock.calls[0][1].revision).toBe('3');
  });

  it('keeps no read that was on its way for the last caller', async () => {
    const { engine, stores, as } = twoCallers();
    const late = deferred<ViewPreferences>();
    vi.spyOn(stores.alice, 'getPreferences').mockReturnValue(late.promise);
    const reading = engine.preferences('orders');
    as('bob');
    engine.forgetCaller();
    await engine.preferences('orders');
    late.resolve({
      order: ['alice-only'],
      defaultInstanceId: null,
      revision: '9',
    });
    expect((await reading).order).toEqual(['alice-only']);
    const write = vi.spyOn(stores.bob, 'setPreferences');
    await engine.reorder('orders', ['system:orders:all']);
    expect(write.mock.calls[0][1].revision).toBe('3');
  });

  it('holds no write of the last caller, one still on its way included', async () => {
    const { engine, stores, as } = twoCallers();
    vi.spyOn(stores.alice, 'rename').mockRejectedValue(
      new ViewStoreError('UNAVAILABLE', 'gone'),
    );
    await engine.list('orders');
    await expect(engine.rename('orders-1', 'A')).rejects.toSatisfy(
      isViewWriteError,
    );
    expect(engine.pendingWrites().size).toBe(1);

    engine.forgetCaller();
    expect(engine.pendingWrites().size).toBe(0);

    const late = deferred<never>();
    vi.spyOn(stores.alice, 'rename').mockReturnValue(late.promise);
    await engine.list('orders');
    const writing = engine.rename('orders-1', 'B');
    const told = expect(writing).rejects.toSatisfy(isViewWriteError);
    await vi.waitFor(() =>
      expect(stores.alice.rename).toHaveBeenCalledTimes(2),
    );
    as('bob');
    engine.forgetCaller();
    late.reject(new ViewStoreError('UNAVAILABLE', 'gone'));
    await told;
    expect(engine.pendingWrites().size).toBe(0);
    // Nothing of the last caller's stands in the way of the next one's.
    await engine.list('orders');
    await engine.rename('orders-1', 'Bob renames');
    expect((await stores.bob.get('orders-1'))?.title).toBe('Bob renames');
  });

  it('puts a write that lands late in no cache of the next caller’s', async () => {
    const { engine, stores, as } = twoCallers();
    await engine.list('orders');
    const rename = stores.alice.rename.bind(stores.alice);
    const go = deferred<void>();
    vi.spyOn(stores.alice, 'rename').mockImplementation(async (...args) => {
      await go.promise;
      return rename(...args);
    });
    const told = vi.fn();
    engine.subscribe(told);
    const writing = engine.rename('orders-1', 'Alice renames');
    await vi.waitFor(() => expect(stores.alice.rename).toHaveBeenCalled());
    as('bob');
    engine.forgetCaller();
    go.resolve();
    expect((await writing).title).toBe('Alice renames');
    expect(told).not.toHaveBeenCalled();
  });

  it('asks the next caller’s names again, and drops those on their way', async () => {
    const { engine, names, as } = twoCallers();
    const labels = (
      engine as unknown as {
        labels: {
          want(remote: string, ids: string[]): Promise<void>;
          text(remote: string, id: string): string;
        };
      }
    ).labels;
    await labels.want('customers', ['c1']);
    expect(labels.text('customers', 'c1')).toBe('alice:c1');
    const late = deferred<{ value: string; label: string }[]>();
    names.mockReturnValueOnce(late.promise as never);
    const asking = labels.want('customers', ['c2']).catch(() => undefined);

    as('bob');
    engine.forgetCaller();
    expect(labels.text('customers', 'c1')).toBe('c1');
    late.resolve([{ value: 'c2', label: 'alice:c2' }]);
    await asking;
    expect(labels.text('customers', 'c2')).toBe('c2');
    await labels.want('customers', ['c1', 'c2']);
    expect(labels.text('customers', 'c2')).toBe('bob:c2');
  });
});
