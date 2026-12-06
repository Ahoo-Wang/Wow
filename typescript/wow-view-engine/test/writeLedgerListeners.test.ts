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
 * through, and an open view's: what a listener does never decides what a
 * write came to.
 */

import { describe, expect, it, vi } from 'vitest';
import { ViewStoreError } from '../src/model/index.js';
import { isViewWriteError } from '../src/runtime/index.js';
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

  it('land a save the store confirmed though a view’s listener throws, and hold nothing to retry', async () => {
    const { engine, store } = engineWith();
    const runtime = await engine.open('orders-1');
    runtime.edit({ pageSize: 50 });
    const failure = new Error('Maximum update depth exceeded');
    runtime.subscribe(() => {
      if (!runtime.getSnapshot().dirty) throw failure;
    });

    const saving = engine.save(runtime);

    await expect(saving).rejects.toBe(failure);
    expect(engine.pendingWrites().size).toBe(0);
    expect((await store.get('orders-1')).config).toMatchObject({
      pageSize: 50,
    });
  });

  it('settle a retry the store confirmed though a view’s listener throws as it lands', async () => {
    const { engine, store } = engineWith();
    const runtime = await engine.open('orders-1');
    runtime.edit({ pageSize: 50 });
    vi.spyOn(store, 'save').mockRejectedValueOnce(
      new ViewStoreError('UNAVAILABLE', 'Answer lost'),
    );
    const held = await engine.save(runtime).catch((error: unknown) => error);
    expect(isViewWriteError(held) && held.state.kind).toBe('unknown');
    const failure = new Error('Maximum update depth exceeded');
    runtime.subscribe(() => {
      if (!runtime.getSnapshot().dirty) throw failure;
    });

    const retrying = engine.retryWrite(runtime);

    await expect(retrying).rejects.toBe(failure);
    expect(engine.pendingWrites().size).toBe(0);
    expect(runtime.getSnapshot().write).toBeNull();
    expect((await store.get('orders-1')).config).toMatchObject({
      pageSize: 50,
    });
  });
});
