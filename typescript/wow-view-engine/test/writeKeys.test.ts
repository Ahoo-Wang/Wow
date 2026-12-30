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
import {
  isViewWriteError,
  MemoryViewStore,
  ViewEngine,
  ViewStoreError,
  type ViewInstance,
  type ViewWriteError,
} from '../src/index.js';
import type { ManagedViewRuntime } from '../src/runtime/viewRuntimeTypes.js';
import type { WritePayload } from '../src/runtime/write.js';
import { follows, meet, writeKeys } from '../src/runtime/writeEffects.js';
import {
  deferred,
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

/**
 * What a write is told may be older than what the engine met since: a
 * conflict is settled whenever its reader gets to it, and a retried create
 * answers the view as it was created. Neither takes a view, or what is
 * remembered of it, back to that (BIVIEW-R1-01, BIVIEW-R1-02).
 */
describe('an answer older than what was met since', () => {
  function setUp() {
    const store = new MemoryViewStore({ instances: [mine] });
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () => testSource()),
      store,
    });
    let others = 0;
    /** Another writer's rename, which this engine is told nothing of. */
    const renamedElsewhere = (title: string, revision: string) =>
      store.rename(mine.id, title, revision, {
        requestId: `other-${(others += 1)}`,
      });
    /** The revision the engine remembers of a view, or that it has to ask. */
    const remembered = async (id: string = mine.id) => {
      const asked = vi.spyOn(store, 'get').mockRejectedValue(new Error('ask'));
      const known = await engine.instance(id).catch(() => null);
      asked.mockRestore();
      return known?.revision ?? 'asks the store';
    };
    return { engine, store, renamedElsewhere, remembered };
  }
  const failed = async (write: Promise<unknown>): Promise<ViewWriteError> => {
    const error = await write.catch((thrown: unknown) => thrown);
    if (!isViewWriteError(error)) throw new Error('expected a failed write');
    return error;
  };

  /** A rename and a save of one open view, both refused; the save overwritten. */
  async function overtaken(listed: boolean) {
    const at = setUp();
    if (listed) await at.engine.list('orders');
    const view = await at.engine.open(mine.id);
    await at.renamedElsewhere('Theirs', '1');
    const older = await failed(at.engine.rename(mine.id, 'Renamed'));
    view.edit({ pageSize: 40 });
    const newer = await failed(at.engine.save(view));
    expect([older.state, newer.state]).toMatchObject([
      { kind: 'conflict', remote: { revision: '2' } },
      { kind: 'conflict', remote: { revision: '2' } },
    ]);
    await at.engine.resolveConflict(newer.handle, 'overwrite');
    expect(view.getSnapshot()).toMatchObject({
      saved: { revision: '3' },
      dirty: false,
    });
    return { ...at, view, older };
  }

  it.each([
    ['listed before', true],
    ['never listed', false],
  ])(
    'reloads an older conflict as the store holds it now, the view %s',
    async (_, listed) => {
      const { engine, view, older, remembered } = await overtaken(listed);

      await expect(
        engine.resolveConflict(older.handle, 'reload'),
      ).resolves.toMatchObject({ revision: '3' });

      expect(view.getSnapshot()).toMatchObject({
        saved: { revision: '3' },
        dirty: false,
      });
      expect(engine.pendingWrites().size).toBe(0);
      engine.close(view);
      expect(await remembered()).toBe('3');
      await expect(engine.rename(mine.id, 'Again')).resolves.toMatchObject({
        revision: '4',
      });
    },
  );

  it.each([
    ['listed before', true],
    ['never listed', false],
  ])(
    'abandons an older conflict without going back to it, the view %s',
    async (_, listed) => {
      const { engine, view, older, remembered } = await overtaken(listed);

      engine.abandonWrite(older.handle);

      expect(view.getSnapshot().saved?.revision).toBe('3');
      engine.close(view);
      expect(await remembered()).toBe('asks the store');
      await expect(engine.rename(mine.id, 'Again')).resolves.toMatchObject({
        revision: '4',
      });
    },
  );

  it('keeps the conflict and the view while the store cannot be read again', async () => {
    const { engine, store, view, older } = await overtaken(true);
    const down = new ViewStoreError('UNAVAILABLE', 'down');
    vi.spyOn(store, 'get').mockRejectedValueOnce(down);

    await expect(engine.resolveConflict(older.handle, 'reload')).rejects.toBe(
      down,
    );

    expect(view.getSnapshot().saved?.revision).toBe('3');
    expect(engine.pendingWrites().has(older.handle.id)).toBe(true);
    await engine.resolveConflict(older.handle, 'reload');
    expect(engine.pendingWrites().size).toBe(0);
  });

  it('leaves the view where a write that lands during that read took it', async () => {
    const { engine, store, view, older } = await overtaken(true);
    const read = await store.get(mine.id);
    const answer = deferred<ViewInstance>();
    vi.spyOn(store, 'get').mockReturnValueOnce(answer.promise);
    const reloading = engine.resolveConflict(older.handle, 'reload');
    view.edit({ pageSize: 50 });
    await engine.save(view);
    answer.resolve(read);
    await reloading;

    expect(view.getSnapshot()).toMatchObject({
      saved: { revision: '4' },
      dirty: false,
    });
    engine.close(view);
    expect(await engine.instance(mine.id)).toMatchObject({ revision: '4' });
  });

  it('remembers nothing for a caller who came during that read', async () => {
    const { engine, store, older, remembered } = await overtaken(true);
    const answer = deferred<ViewInstance>();
    vi.spyOn(store, 'get').mockReturnValueOnce(answer.promise);
    const reloading = engine.resolveConflict(older.handle, 'reload');
    for (const view of engine.openRuntimes()) engine.close(view);
    engine.forgetCaller();
    answer.resolve({ ...mine, revision: '3' });

    await expect(reloading).rejects.toMatchObject({
      issue: { code: 'view.write.not-pending' },
    });
    expect(await remembered()).toBe('asks the store');
  });

  it.each([
    ['reload', '3'],
    ['abandon', 'asks the store'],
  ])(
    'does not %s a conflict over what a later list said',
    async (choice, known) => {
      const { engine, renamedElsewhere, remembered } = setUp();
      await engine.list('orders');
      await renamedElsewhere('Theirs', '1');
      const { handle } = await failed(engine.rename(mine.id, 'Renamed'));
      await renamedElsewhere('Theirs again', '2');
      await engine.list('orders');

      if (choice === 'abandon') engine.abandonWrite(handle);
      else
        await expect(
          engine.resolveConflict(handle, 'reload'),
        ).resolves.toMatchObject({ revision: '3', title: 'Theirs again' });

      expect(await remembered()).toBe(known);
      expect(await engine.instance(mine.id)).toMatchObject({ revision: '3' });
    },
  );

  /** A first save whose answer was lost, and which a list has `shown` since. */
  async function createdUnheard(
    { engine, store }: ReturnType<typeof setUp>,
    shown = true,
  ) {
    const view = engine.create('orders', {
      title: 'New',
      audience: 'personal',
      config: recordConfig(),
    });
    const create = store.create.bind(store);
    vi.spyOn(store, 'create').mockImplementationOnce(async (...sent) => {
      await create(...sent);
      throw new ViewStoreError('UNAVAILABLE', 'timeout');
    });
    const { state } = await failed(engine.save(view));
    expect(state.kind).toBe('unknown');
    const { items } = await (shown ? engine : store).list('orders');
    const { id } = items.find(item => item.title === 'New')!;
    return { view, id };
  }

  it('takes a create answered late as it was renamed to since', async () => {
    const at = setUp();
    const { engine, remembered } = at;
    const { view, id } = await createdUnheard(at);
    await engine.rename(id, 'Renamed');
    const now = { id, revision: '2', title: 'Renamed' };

    await expect(engine.retryWrite(view)).resolves.toMatchObject(now);

    expect(await engine.instance(id)).toMatchObject(now);
    expect(view.getSnapshot()).toMatchObject({
      saved: now,
      title: 'Renamed',
      dirty: false,
      write: null,
    });
    engine.close(view);
    expect(await remembered(id)).toBe('2');
  });

  it('remembers no older revision of it while the store cannot be read', async () => {
    const at = setUp();
    const { engine, store, remembered } = at;
    const { view, id } = await createdUnheard(at);
    await engine.rename(id, 'Renamed');
    vi.spyOn(store, 'get').mockRejectedValueOnce(new Error('offline'));

    // It did land, so the view is that one; its next save is a conflict.
    await engine.retryWrite(view);

    expect(view.getSnapshot().saved).toMatchObject({ id, revision: '1' });
    engine.close(view);
    expect(await remembered(id)).toBe('asks the store');
  });

  it('writes over no config saved to it since without a conflict', async () => {
    const at = setUp();
    const { engine, store } = at;
    const { view, id } = await createdUnheard(at);
    const other = await engine.open(id);
    other.edit({ pageSize: 30 });
    await engine.save(other);

    await engine.retryWrite(view);
    view.edit({ pageSize: 40 });

    expect((await failed(engine.save(view))).state.kind).toBe('conflict');
    expect((await store.get(id)).config).toMatchObject({ pageSize: 30 });
  });

  it('takes no other writer’s config for the one it created, under whichever revision it is answered', async () => {
    const at = setUp();
    const { engine, store } = at;
    const { view, id } = await createdUnheard(at);
    const theirs = recordConfig({ pageSize: 30 });
    await store.save(id, theirs, '1', { requestId: 'other-save' });
    await engine.list('orders');
    // What a store answers that can no longer read the version the create
    // left (`ViewWrites.landed`, #10689): the view now, at that revision.
    vi.spyOn(store, 'create').mockResolvedValueOnce({
      ...(await store.get(id)),
      revision: '1',
    });

    await engine.retryWrite(view);

    expect(view.getSnapshot()).toMatchObject({
      saved: { id, revision: '1' },
      dirty: true,
    });
    expect((await failed(engine.save(view))).state).toMatchObject({
      kind: 'conflict',
      remote: { revision: '2' },
    });
    expect((await store.get(id)).config).toMatchObject({ pageSize: 30 });
  });

  it('is saved as nothing by a create whose view was deleted since', async () => {
    const at = setUp();
    const { engine, store } = at;
    const { view, id } = await createdUnheard(at);
    await engine.delete(id);

    await expect(engine.retryWrite(view)).resolves.toBeUndefined();

    expect(view.getSnapshot()).toMatchObject({
      saved: null,
      dirty: true,
      write: null,
    });
    expect(engine.pendingWrites().size).toBe(0);
    await expect(engine.instance(id)).rejects.toMatchObject({
      code: 'NOT_FOUND',
    });
    // The next save is a create of its own.
    const saved = await engine.save(view);
    expect(saved.id).not.toBe(id);
    expect(await store.get(saved.id)).toMatchObject({ title: 'New' });
    expect(view.getSnapshot()).toMatchObject({
      saved: { id: saved.id },
      dirty: false,
    });
  });

  it.each([
    ['before any list here showed it', false],
    ['after a list here showed it', true],
  ])(
    'is saved as nothing by a retried create whose view another tab deleted %s',
    async (_, shown) => {
      const at = setUp();
      const { engine, store } = at;
      const { view, id } = await createdUnheard(at, shown);
      await store.delete(id, '1', { requestId: 'other-delete' });

      await expect(engine.retryWrite(view)).resolves.toBeUndefined();

      expect(view.getSnapshot()).toMatchObject({ saved: null, write: null });
      expect(engine.pendingWrites().size).toBe(0);
    },
  );

  it('says so of a view deleted before its first save was answered', async () => {
    const { engine, store } = setUp();
    const view = engine.create('orders', {
      title: 'New',
      audience: 'personal',
      config: recordConfig(),
    });
    const create = store.create.bind(store);
    vi.spyOn(store, 'create').mockImplementationOnce(async (...sent) => {
      const made = await create(...sent);
      await engine.list('orders');
      await engine.delete(made.id);
      return made;
    });

    await expect(engine.save(view)).rejects.toMatchObject({
      issue: { code: 'view.write.not-found' },
    });

    expect(view.getSnapshot()).toMatchObject({ saved: null, write: null });
    expect(engine.pendingWrites().size).toBe(0);
    await expect(engine.save(view)).resolves.toMatchObject({ title: 'New' });
  });

  /**
   * A create answered while the engine knows it does not know the view: it
   * was listed at rev 3 just before a rename of its own landed as rev 2.
   */
  async function createdInDoubt(at: ReturnType<typeof setUp>) {
    const { engine, store, remembered } = at;
    const created = await createdUnheard(at);
    const { id } = created;
    const rename = store.rename.bind(store);
    vi.spyOn(store, 'rename').mockImplementationOnce(async (...sent) => {
      const landed = await rename(...sent);
      await rename(id, 'Theirs', '2', { requestId: 'other-rename' });
      await engine.list('orders');
      return landed;
    });
    await engine.rename(id, 'Renamed');
    expect(await remembered(id)).toBe('asks the store');
    return created;
  }

  it('reads again a create answered while what the view is now is in doubt', async () => {
    const at = setUp();
    const { engine } = at;
    const { view, id } = await createdInDoubt(at);
    const now = { id, revision: '3', title: 'Theirs' };

    await expect(engine.retryWrite(view)).resolves.toMatchObject(now);

    expect(view.getSnapshot()).toMatchObject({ saved: now, dirty: false });
    engine.close(view);
    expect(await engine.instance(id)).toMatchObject(now);
  });

  it('stays in doubt where that read fails', async () => {
    const at = setUp();
    const { engine, store, remembered } = at;
    const { view, id } = await createdInDoubt(at);
    const down = new ViewStoreError('UNAVAILABLE', 'down');
    vi.spyOn(store, 'get').mockRejectedValueOnce(down);

    await engine.retryWrite(view);

    expect(view.getSnapshot().saved).toMatchObject({ id, revision: '1' });
    engine.close(view);
    expect(await remembered(id)).toBe('asks the store');
  });

  /**
   * A view at rev 1 whose save and whose rename both conflicted with rev 2:
   * `retried` was overwritten and landed as rev 3 with its answer lost,
   * another writer made rev 4, which a list said, and the other conflict was
   * then reloaded, which took the view there, or abandoned, which left what
   * the view is now in doubt.
   */
  async function movedPast(
    retried: 'save' | 'rename',
    settled: 'reload' | 'abandon' = 'reload',
  ) {
    const at = setUp();
    const { engine, store, renamedElsewhere } = at;
    const view = await engine.open(mine.id);
    await renamedElsewhere('Theirs', '1');
    const rename = await failed(engine.rename(mine.id, 'Renamed'));
    view.edit({ pageSize: 40 });
    const save = await failed(engine.save(view));
    const [late, other] = retried === 'save' ? [save, rename] : [rename, save];

    const send = store[retried].bind(store) as (
      ...sent: unknown[]
    ) => Promise<ViewInstance>;
    vi.spyOn(store, retried).mockImplementationOnce(
      async (...sent: unknown[]) => {
        await send(...sent);
        throw new ViewStoreError('UNAVAILABLE', 'timeout');
      },
    );
    const lost = await failed(engine.resolveConflict(late.handle, 'overwrite'));
    expect(lost.state.kind).toBe('unknown');
    await renamedElsewhere('Theirs again', '3');
    await engine.list('orders');
    if (settled === 'abandon') engine.abandonWrite(other.handle);
    else await engine.resolveConflict(other.handle, 'reload');
    expect(view.getSnapshot().saved?.revision).toBe(
      settled === 'abandon' ? '1' : '4',
    );
    return { ...at, view, lost };
  }

  it.each(['save', 'rename'] as const)(
    'remembers no older revision for a %s retried while what the view is now is in doubt',
    async retried => {
      const { engine, view, lost, remembered } = await movedPast(
        retried,
        'abandon',
      );

      await expect(engine.retryWrite(lost.handle)).resolves.toMatchObject({
        revision: '3',
      });

      engine.close(view);
      expect(await remembered()).toBe('asks the store');
      // So the next command by id is made on what the store holds.
      await expect(engine.rename(mine.id, 'Mine')).resolves.toMatchObject({
        revision: '5',
      });
    },
  );

  it.each(['save', 'rename'] as const)(
    'leaves the view a %s was sent through where a reload took it since',
    async retried => {
      const { engine, view, lost } = await movedPast(retried);
      const before = view.getSnapshot();

      await expect(engine.retryWrite(lost.handle)).resolves.toMatchObject({
        revision: '3',
      });

      expect(view.getSnapshot()).toMatchObject({
        saved: { revision: '4', title: 'Theirs again' },
        title: 'Theirs again',
        dirty: before.dirty,
        write: null,
      });
      expect(view.getSnapshot().draft).toEqual(before.draft);
      expect(engine.pendingWrites().size).toBe(0);
      // It stands on what the store holds, so its next save lands.
      view.edit({ pageSize: 50 });
      await expect(engine.save(view)).resolves.toMatchObject({ revision: '5' });
    },
  );

  it('takes the view an overwrite was sent through along, a retried one too', async () => {
    const { engine, store, renamedElsewhere } = setUp();
    const view = await engine.open(mine.id);
    await renamedElsewhere('Theirs', '1');
    view.edit({ pageSize: 40 });
    const { handle } = await failed(engine.save(view));
    const save = store.save.bind(store);
    vi.spyOn(store, 'save').mockImplementationOnce(async (...sent) => {
      await save(...sent);
      throw new ViewStoreError('UNAVAILABLE', 'timeout');
    });
    await failed(engine.resolveConflict(handle, 'overwrite'));
    expect(view.getSnapshot().saved?.revision).toBe('1');

    await engine.retryWrite(view);

    expect(view.getSnapshot()).toMatchObject({
      saved: { revision: '3' },
      dirty: false,
      write: null,
    });
  });

  it('remembers no older revision for a delete refused after a list said a newer one', async () => {
    const { engine, store, renamedElsewhere, remembered } = setUp();
    await engine.list('orders');
    await renamedElsewhere('Theirs', '1');
    const remote = await store.get(mine.id);
    const answer = deferred<void>();
    vi.spyOn(store, 'delete').mockReturnValueOnce(answer.promise);
    const deleting = failed(engine.delete(mine.id));
    await vi.waitFor(() => expect(store.delete).toHaveBeenCalled());
    await renamedElsewhere('Theirs again', '2');
    await engine.list('orders');
    expect(await remembered()).toBe('3');
    answer.reject(
      new ViewStoreError('CONFLICT', 'moved', { instance: remote }),
    );

    expect((await deleting).state).toMatchObject({
      kind: 'conflict',
      remote: { revision: '2' },
    });

    expect(await remembered()).toBe('asks the store');
    // So the delete asked for again is of the view as it is now.
    await engine.delete(mine.id);
    await expect(store.get(mine.id)).rejects.toMatchObject({
      code: 'NOT_FOUND',
    });
  });

  it('reads a create nobody touched since again only where it was retried', async () => {
    const at = setUp();
    const read = vi.spyOn(at.store, 'get');
    const first = at.engine.create('orders', {
      title: 'Answered',
      audience: 'personal',
      config: recordConfig(),
    });
    await at.engine.save(first);
    expect(read).not.toHaveBeenCalled();

    const { view, id } = await createdUnheard(at);
    await at.engine.retryWrite(view);

    expect(view.getSnapshot().saved).toMatchObject({ id, revision: '1' });
    expect(read.mock.calls.map(([asked]) => asked)).toEqual([id]);
  });
});
