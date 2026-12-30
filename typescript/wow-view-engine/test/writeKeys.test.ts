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

import { describe, expect, it, vi } from 'vitest';
import { MemoryViewStore, ViewEngine, ViewStoreError } from '../src/index.js';
import type { ManagedViewRuntime } from '../src/runtime/viewRuntimeTypes.js';
import type { WritePayload } from '../src/runtime/write.js';
import { follows, meet, writeKeys } from '../src/runtime/writeEffects.js';
import {
  mine,
  ordersDefinition,
  recordConfig,
  resourcesOf,
  savedInstance,
  testSource,
} from './fixtures.js';

/**
 * What two writes contend for (RT-03): the view one goes out through, and
 * what it names, whichever way it came. `writeLedger.test.ts` holds what the
 * ledger does with it.
 */

const runtime = (id: string, revision?: string) =>
  ({
    id,
    getSnapshot: () => ({
      saved: revision === undefined ? null : savedInstance({ revision }),
    }),
  }) as unknown as ManagedViewRuntime;

const save: WritePayload = {
  action: 'save',
  id: 'orders-1',
  revision: '1',
  config: recordConfig(),
};
const rename: WritePayload = {
  action: 'rename',
  id: 'orders-1',
  revision: '1',
  title: 'Renamed',
};
const remove: WritePayload = {
  action: 'delete',
  id: 'orders-1',
  definitionId: 'orders',
  revision: '1',
};
const create = (title: string): WritePayload => ({
  action: 'create',
  intent: 'save-as',
  input: {
    definitionId: 'orders',
    title,
    scope: 'personal',
    config: recordConfig(),
  },
});
const preferences: WritePayload = {
  action: 'preferences',
  definitionId: 'orders',
  next: { order: [], defaultInstanceId: null, revision: '1' },
};
const share: WritePayload = {
  action: 'changeAudience',
  id: 'orders-1',
  revision: '1',
  audience: 'shared',
};

const contend = (
  [a, through]: [WritePayload, ManagedViewRuntime?],
  [b, other]: [WritePayload, ManagedViewRuntime?],
) => meet(writeKeys(a, through), writeKeys(b, other));

describe('what two writes contend for', () => {
  it.each([
    ['a rename from the list', rename],
    ['a move to all from the list', share],
    ['a delete from the list', remove],
  ])('is the saved view: %s against the save of its open view', (_, other) => {
    expect(contend([save, runtime('open-1')], [other])).toBe(true);
    expect(contend([other], [save, runtime('open-1')])).toBe(true);
  });

  it('is the saved view, however many times it is open', () => {
    expect(contend([save, runtime('open-1')], [save, runtime('open-2')])).toBe(
      true,
    );
    expect(
      contend(
        [save, runtime('open-1')],
        [{ ...save, id: 'orders-2' }, runtime('open-2')],
      ),
    ).toBe(false);
  });

  it('is the open view, whatever its writes name', () => {
    const open = runtime('open-1');
    expect(contend([save, open], [create('Copy'), open])).toBe(true);
    expect(contend([save, open], [preferences, open])).toBe(true);
  });

  it('is the title of a view created through none, in its own definition', () => {
    expect(contend([create('Copy')], [create('Copy')])).toBe(true);
    expect(contend([create('Copy')], [create('Another')])).toBe(false);
    // Two open views may each be saved as a view of the same title.
    expect(
      contend(
        [create('Copy'), runtime('open-1')],
        [create('Copy'), runtime('open-2')],
      ),
    ).toBe(false);
  });

  it('is the preferences of one definition, and no view of it', () => {
    expect(contend([preferences], [preferences])).toBe(true);
    expect(
      contend([preferences], [{ ...preferences, definitionId: 'returns' }]),
    ).toBe(false);
    expect(contend([preferences], [save])).toBe(false);
  });

  it('is never one thing because two ids of different kinds agree', () => {
    const named: WritePayload = { ...save, id: 'orders' };
    expect(contend([named], [preferences])).toBe(false);
    expect(contend([named], [save, runtime('orders')])).toBe(false);
  });

  it('is nothing where one of them has nothing', () => {
    expect(meet([], ['a'])).toBe(false);
    expect(meet(['a', 'b'], ['b'])).toBe(true);
  });
});

describe('whether an open view follows a write that landed', () => {
  const landed = savedInstance({ revision: '2' });

  it.each([
    ['the revision it was written from', '1', true],
    ['the one it landed as', '2', true],
    ['another, whichever is newer', '9', false],
  ])('at %s', (_, revision, expected) => {
    expect(follows(runtime('open-1', revision), '1', landed)).toBe(expected);
  });

  it('not one saved as nothing yet', () => {
    expect(follows(runtime('open-1'), '1', landed)).toBe(false);
  });
});

/**
 * One view open twice is one in the store: while nobody knows whether the
 * save of the one landed, the other's would be written over it, or refused as
 * a conflict with it.
 */
describe('a view open twice, the save of one unanswered', () => {
  it('holds the other’s save until it is settled, and keeps its edit', async () => {
    const store = new MemoryViewStore({ instances: [mine] });
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () => testSource()),
      store,
    });
    const first = await engine.open('orders-1');
    const second = await engine.open('orders-1');
    second.edit({ pageSize: 40 });
    const sent = vi
      .spyOn(store, 'save')
      .mockRejectedValueOnce(new ViewStoreError('UNAVAILABLE', 'timeout'));
    await expect(engine.save(second)).rejects.toMatchObject({
      state: { kind: 'unknown' },
    });

    first.edit({ pageSize: 30 });
    await expect(engine.save(first)).rejects.toMatchObject({
      issue: { code: 'view.write.unknown-pending' },
    });
    expect(sent).toHaveBeenCalledTimes(1);

    // Once it is settled, the other stands on what it left.
    await engine.retryWrite(second);
    expect(first.getSnapshot()).toMatchObject({
      saved: { revision: '2' },
      dirty: true,
    });
    await expect(engine.save(first)).resolves.toMatchObject({ revision: '3' });
  });
});
