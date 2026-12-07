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
 * `usePendingWrites` (#8104) for an engine a host hands the UI in another
 * shape than it was built: what a render draws is never less than what the
 * handlers beside it read from `engine.pendingWrites()`.
 */

import { act, renderHook } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import { ViewStoreError } from '../src/model/index.js';
import { usePendingWrites } from '../src/react/pendingWrites.js';
import type { ViewEngine } from '../src/runtime/index.js';
import { engineWith } from './fixtures/hooks.js';

/** An engine holding one rename the store got no answer to. */
async function holding() {
  const { engine, store } = engineWith();
  vi.spyOn(store, 'rename').mockRejectedValueOnce(
    new ViewStoreError('UNAVAILABLE', 'Answer lost'),
  );
  await engine.rename('orders-1', 'Renamed').catch(() => null);
  const [id] = [...engine.pendingWrites().keys()];
  return { engine, id: id! };
}

describe('usePendingWrites for an engine in another shape (#8104)', () => {
  it('draws the live ledger of an engine wrapped in a Proxy, and draws it again as it moves', async () => {
    const { engine, id } = await holding();
    const wrapped = new Proxy(engine, {});

    const { result } = renderHook(() => usePendingWrites(wrapped));

    expect(result.current.get(id)?.kind).toBe('unknown');
    // Settled through the engine itself, with nothing rendered here.
    act(() => engine.abandonWrite({ id }));
    expect(result.current.size).toBe(0);
  });

  it('draws what the handlers read of an engine whose ledger it cannot find, the same map until it moves', async () => {
    const { engine, id } = await holding();
    // Another copy of the package: an engine whose map no ledger here holds.
    const foreign = {
      pendingWrites: () => new Map(engine.pendingWrites()),
    } as unknown as ViewEngine;

    const { result, rerender } = renderHook(() => usePendingWrites(foreign));
    const drawn = result.current;
    expect(drawn.get(id)?.kind).toBe('unknown');
    rerender();
    expect(result.current).toBe(drawn);

    engine.abandonWrite({ id });
    rerender();
    expect(result.current.size).toBe(0);
  });
});
