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
 * A listed view carries the config it holds where the engine has it at
 * hand: a view the definition declares, and one this engine wrote, at the
 * revision it wrote. A view only a store's list named carries none, and
 * `instance` answers a summary without one.
 */

import { describe, expect, it } from 'vitest';
import { MemoryViewStore, ViewEngine } from '../src/index.js';
import { memorySource } from '../src/testing/index.js';
import { ordersDefinition, recordConfig } from './fixtures.js';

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

describe('a listed view’s config', () => {
  it('is carried by a view the definition declares', async () => {
    const engine = engineOver(new MemoryViewStore());
    const { items } = await engine.list('orders');
    const declared = items.find(item => item.id === 'system:orders:all');
    expect(declared?.config?.kind).toBe('record');
  });

  it('is carried by a view this engine wrote, across later lists', async () => {
    const engine = engineOver(new MemoryViewStore());
    const base = await engine.open('system:orders:all');
    const view = await engine.saveAs(base, { title: 'Mine', scope: 'shared' });
    const { items } = await engine.list('orders');
    const mine = items.find(item => item.id === view.id);
    expect(mine?.config).toEqual(view.config);
    expect(await engine.instance(view.id)).not.toHaveProperty('config');
  });

  it('is not carried by a view only the store listed', async () => {
    const store = new MemoryViewStore({
      instances: [
        {
          id: 'theirs',
          definitionId: 'orders',
          title: 'Theirs',
          scope: 'shared',
          revision: '1',
          config: recordConfig(),
        },
      ],
    });
    const { items } = await engineOver(store).list('orders');
    expect(items.find(item => item.id === 'theirs')).not.toHaveProperty(
      'config',
    );
  });
});
