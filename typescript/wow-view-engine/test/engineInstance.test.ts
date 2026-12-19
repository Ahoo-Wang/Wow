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
 * `ViewEngine.instance(id)`: a saved view as a write by id reads it — an
 * open view's baseline, else the last list, else the store — and a
 * code-declared one as its definition declares it; a read that fails is an
 * error, never an empty answer.
 */
import { describe, expect, it, vi } from 'vitest';
import { MemoryViewStore, ViewEngine, ViewStoreError } from '../src/index.js';
import { memorySource } from '../src/testing/index.js';
import { ordersDefinition } from './fixtures.js';

function engineOver(store: MemoryViewStore) {
  return new ViewEngine({
    resources: [
      {
        definition: ordersDefinition(),
        source: memorySource([{ id: 'o1', status: 'NEW', amount: 1 }]),
      },
    ],
    store,
  });
}

async function saved(engine: ViewEngine, title: string) {
  const base = await engine.open('system:orders:all');
  return engine.saveAs(base, { title, scope: 'shared' });
}

describe('ViewEngine.instance reads one saved view the way a write to it does', () => {
  it('answers an open view from its baseline before the store', async () => {
    const store = new MemoryViewStore();
    const engine = engineOver(store);
    const view = await saved(engine, 'Team view');
    await engine.open(view.id);
    const get = vi.spyOn(store, 'get');
    expect(await engine.instance(view.id)).toEqual({
      id: view.id,
      definitionId: 'orders',
      title: 'Team view',
      scope: 'shared',
      kind: 'record',
      revision: view.revision,
    });
    expect(get).not.toHaveBeenCalled();
  });

  it('answers an open view from its baseline even where the last list read the store newer', async () => {
    const store = new MemoryViewStore();
    const engine = engineOver(store);
    const view = await saved(engine, 'Before');
    await engine.open(view.id);
    await store.rename(view.id, 'After', view.revision, { requestId: 'r' });
    await engine.list('orders');
    expect(await engine.instance(view.id)).toMatchObject({
      title: 'Before',
      revision: view.revision,
    });
  });

  it('answers a view the last list read without asking the store', async () => {
    const store = new MemoryViewStore();
    const engine = engineOver(store);
    const view = await saved(engine, 'Listed view');
    await engine.list('orders');
    const get = vi.spyOn(store, 'get');
    expect((await engine.instance(view.id)).title).toBe('Listed view');
    expect(get).not.toHaveBeenCalled();
  });

  it('asks the store for a view neither open nor listed, with the signal it is given', async () => {
    const store = new MemoryViewStore();
    const view = await saved(engineOver(store), 'Stored view');
    const engine = engineOver(store);
    const get = vi.spyOn(store, 'get');
    const signal = new AbortController().signal;
    const found = await engine.instance(view.id, { signal });
    expect(found).toMatchObject({ id: view.id, title: 'Stored view' });
    expect(found).not.toHaveProperty('config');
    expect(get).toHaveBeenCalledWith(view.id, { signal });
  });

  it('answers a code-declared view as its definition declares it', async () => {
    const engine = engineOver(new MemoryViewStore());
    expect(await engine.instance('system:orders:all')).toMatchObject({
      id: 'system:orders:all',
      definitionId: 'orders',
      title: 'All orders',
      scope: 'system',
    });
  });

  it.each([
    ['an id no store holds', 'no-such-view'],
    ['a system id no definition declares', 'system:orders:nope'],
    ['a system id of no registered definition', 'system:gone:all'],
  ])('refuses %s as NOT_FOUND', async (_name, id) => {
    const engine = engineOver(new MemoryViewStore());
    await expect(engine.instance(id)).rejects.toMatchObject({
      name: 'ViewStoreError',
      code: 'NOT_FOUND',
    });
  });

  it('rejects with the store error of a read that fails', async () => {
    const store = new MemoryViewStore();
    const engine = engineOver(store);
    vi.spyOn(store, 'get').mockRejectedValueOnce(
      new ViewStoreError('UNAVAILABLE', 'down'),
    );
    await expect(engine.instance('any-id')).rejects.toMatchObject({
      code: 'UNAVAILABLE',
    });
  });
});
