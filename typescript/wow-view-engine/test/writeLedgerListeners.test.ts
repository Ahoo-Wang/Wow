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
 * The ledger's own subscription (#8104), which the UI draws a held write
 * through: what a listener does never decides what a write came to.
 */

import { describe, expect, it, vi } from 'vitest';
import { ViewStoreError } from '../src/model/index.js';
import { isViewWriteError, type ViewChange } from '../src/runtime/index.js';
import { ledgerOf } from '../src/runtime/ledgerFeed.js';
import { engineWith } from './fixtures/hooks.js';

describe('the write ledger’s listeners (#8104)', () => {
  it('land a retry the store confirmed though a listener throws, and raise the throw on its own', async () => {
    const { engine, store } = engineWith();
    vi.spyOn(store, 'rename').mockRejectedValueOnce(
      new ViewStoreError('UNAVAILABLE', 'Answer lost'),
    );
    await engine.rename('orders-1', 'Renamed').catch(() => null);
    const [id] = [...engine.pendingWrites().keys()];
    const failure = new Error('Maximum update depth exceeded');
    ledgerOf(engine)!.subscribe(() => {
      throw failure;
    });
    const raised: (() => void)[] = [];
    vi.spyOn(globalThis, 'queueMicrotask').mockImplementation(task => {
      raised.push(task);
    });

    const landed = await engine.retryWrite({ id: id! });

    expect(landed).toMatchObject({ title: 'Renamed' });
    expect(engine.pendingWrites().size).toBe(0);
    expect(raised).toHaveLength(1);
    expect(raised[0]).toThrow(failure);
  });
});

describe('confirmed write landing when a view listener throws (#8208)', () => {
  it('completes a confirmed save across two open holders, announces the change, settles the write, and raises the throw in a microtask', async () => {
    const { engine } = engineWith();
    const r1 = await engine.open('orders-1');
    const r2 = await engine.open('orders-1');
    const changes: ViewChange[] = [];
    engine.subscribe(change => changes.push(change));

    const failure = new Error('view listener failed');
    const before = r1.getSnapshot().saved?.revision;
    let thrown = false;
    let secondListenerCalled = false;
    r1.subscribe(() => {
      if (!thrown && r1.getSnapshot().saved?.revision !== before) {
        thrown = true;
        throw failure;
      }
    });
    r1.subscribe(() => {
      if (r1.getSnapshot().saved?.revision !== before)
        secondListenerCalled = true;
    });

    const raised: (() => void)[] = [];
    vi.spyOn(globalThis, 'queueMicrotask').mockImplementation(task => {
      raised.push(task);
    });

    const saved = await engine.save(r1);

    expect(saved.revision).not.toBe('r1');
    expect(r1.getSnapshot().saved?.revision).toBe(saved.revision);
    expect(r2.getSnapshot().saved?.revision).toBe(saved.revision);
    expect(secondListenerCalled).toBe(true);
    expect(changes).toEqual([
      { definitionId: 'orders', kind: 'save', id: 'orders-1' },
    ]);
    expect(engine.pendingWrites().size).toBe(0);
    expect(r1.getSnapshot().write).toBeNull();
    expect(raised).toHaveLength(1);
    expect(raised[0]).toThrow(failure);
  });

  it('completes a confirmed rename across two open holders when the first holder’s listener throws', async () => {
    const { engine } = engineWith();
    const r1 = await engine.open('orders-1');
    const r2 = await engine.open('orders-1');
    const changes: ViewChange[] = [];
    engine.subscribe(change => changes.push(change));

    const failure = new Error('rename listener failed');
    r1.subscribe(() => {
      throw failure;
    });

    const raised: (() => void)[] = [];
    vi.spyOn(globalThis, 'queueMicrotask').mockImplementation(task => {
      raised.push(task);
    });

    const renamed = await engine.rename('orders-1', 'Renamed');

    expect(renamed.title).toBe('Renamed');
    expect(r1.getSnapshot().saved?.revision).toBe(renamed.revision);
    expect(r2.getSnapshot().saved?.revision).toBe(renamed.revision);
    expect(r2.getSnapshot().title).toBe('Renamed');
    expect(changes).toEqual([
      { definitionId: 'orders', kind: 'rename', id: 'orders-1' },
    ]);
    expect(engine.pendingWrites().size).toBe(0);
    expect(raised).toHaveLength(1);
    expect(raised[0]).toThrow(failure);
  });

  it('still raises ViewWriteError when a failed save’s runtime listener throws', async () => {
    const { engine, store } = engineWith();
    const r1 = await engine.open('orders-1');
    vi.spyOn(store, 'save').mockRejectedValueOnce(
      new ViewStoreError('UNAVAILABLE', 'Answer lost'),
    );

    const failure = new Error('listener threw on failure');
    r1.subscribe(() => {
      if (r1.getSnapshot().write !== null) throw failure;
    });

    const raised: (() => void)[] = [];
    vi.spyOn(globalThis, 'queueMicrotask').mockImplementation(task => {
      raised.push(task);
    });

    const caught = await engine.save(r1).catch((err: unknown) => err);
    expect(isViewWriteError(caught)).toBe(true);
    if (isViewWriteError(caught)) {
      expect(caught.state.kind).toBe('unknown');
    }
    expect(engine.pendingWrites().size).toBe(1);
    expect(raised).toHaveLength(1);
    expect(raised[0]).toThrow(failure);
  });
});
