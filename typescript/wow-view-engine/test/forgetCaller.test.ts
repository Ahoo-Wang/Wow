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
  isViewCommandError,
  isViewWriteError,
  type DataViewDefinition,
  type ViewInstance,
  type ViewPermissions,
  type ViewPreferences,
  type ViewRuntime,
  type ViewStore,
} from '../src/index.js';
import { memorySource } from '../src/testing/index.js';
import {
  dashboardConfig,
  deferred,
  mine,
  nextTask,
  ordersDefinition,
  overviewDefinition,
  recordConfig,
  testSource,
} from './fixtures.js';
import {
  ordersDescriptor,
  read as descriptorRead,
} from './fixtures/descriptor.js';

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
      typeof (stores.alice as ViewStore)[member] === 'function'
        ? (...args: unknown[]) =>
            (
              (stores[held.caller] as ViewStore)[member] as (
                ...given: unknown[]
              ) => unknown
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

  it('drops the summaries read, and those of a list still on its way', async () => {
    const { engine, stores, as } = twoCallers();
    await engine.list('orders');
    const late = deferred<Awaited<ReturnType<MemoryViewStore['list']>>>();
    const aliceList = await stores.alice.list('orders');
    vi.spyOn(stores.alice, 'list').mockReturnValue(late.promise);
    const listing = engine.list('orders');
    as('bob');
    engine.forgetCaller();
    late.resolve(aliceList);
    await listing;
    // With no list of Bob's own between, his rename reads the store.
    const read = vi.spyOn(stores.bob, 'get');
    await engine.rename('orders-1', 'Bob renames');
    expect(read).toHaveBeenCalledWith('orders-1', expect.anything());
    expect((await stores.bob.get('orders-1')).title).toBe('Bob renames');
  });

  it('takes the outcome off a view still open', async () => {
    const { engine, stores } = twoCallers();
    vi.spyOn(stores.alice, 'rename').mockRejectedValue(
      new ViewStoreError('UNAVAILABLE', 'gone'),
    );
    const view = await engine.open('orders-1');
    await expect(engine.rename('orders-1', 'A')).rejects.toThrow();
    expect(view.getSnapshot().write).not.toBeNull();
    engine.forgetCaller();
    expect(view.getSnapshot().write).toBeNull();
  });

  it('has the next caller’s commands wait for none of the last one’s writes', async () => {
    const { engine, stores, as } = twoCallers();
    const never = vi
      .spyOn(stores.alice, 'setPreferences')
      .mockReturnValue(new Promise(() => {}));
    void engine.rememberTab('orders', 'board', 'one');
    await vi.waitFor(() => expect(never).toHaveBeenCalled());
    as('bob');
    engine.forgetCaller();
    await engine.reorder('orders', ['system:orders:all']);
    expect((await stores.bob.getPreferences('orders')).order).toEqual([
      'system:orders:all',
    ]);
    await engine.rememberTab('orders', 'board', 'two');
    expect((await stores.bob.getPreferences('orders')).lastTabs).toEqual({
      board: 'two',
    });
  });

  it('never rejects for a tab whose write fails after the change', async () => {
    const { engine, stores, as } = twoCallers();
    const late = deferred<never>();
    const write = vi
      .spyOn(stores.alice, 'setPreferences')
      .mockReturnValue(late.promise);
    const remembering = engine.rememberTab('orders', 'board', 'one');
    await vi.waitFor(() => expect(write).toHaveBeenCalled());
    as('bob');
    engine.forgetCaller();
    late.reject(new ViewStoreError('UNAVAILABLE', 'gone'));
    await expect(remembering).resolves.toBeUndefined();
  });

  it('writes no tab the last caller switched to and had not written yet', async () => {
    const { engine, stores, as } = twoCallers();
    const go = deferred<void>();
    const set = stores.alice.setPreferences.bind(stores.alice);
    const write = vi
      .spyOn(stores.alice, 'setPreferences')
      .mockImplementation(async (...args) => {
        await go.promise;
        return set(...args);
      });
    const first = engine.rememberTab('orders', 'board', 'one');
    await vi.waitFor(() => expect(write).toHaveBeenCalled());
    const second = engine.rememberTab('orders', 'board', 'two');
    as('bob');
    engine.forgetCaller();
    const read = vi.spyOn(stores.bob, 'getPreferences');
    go.resolve();
    await Promise.all([first, second]);
    expect(read).not.toHaveBeenCalled();
  });
});

const ADMIN = (): ViewPermissions => ({
  createPersonal: true,
  createShared: true,
  reorder: true,
  setDefault: true,
  editSystem: true,
  instance: () => ({
    save: true,
    rename: true,
    delete: true,
    changeAudience: true,
  }),
});

const shared = (
  id: string,
  over: Partial<ViewInstance> = {},
): ViewInstance => ({
  id,
  definitionId: 'orders',
  title: id,
  scope: 'shared',
  revision: '1',
  config: recordConfig(),
  ...over,
});

/** A shared board over one system view. */
const BOARD = shared('board', {
  definitionId: 'overview',
  config: dashboardConfig({
    panels: [
      {
        id: 'p',
        kind: 'view',
        instanceId: 'sys',
        bindings: [],
        layout: { x: 0, y: 0, w: 12, h: 4 },
      },
    ] as never,
  }),
});

/** The members of the store a command writes through. */
const WRITES = [
  'create',
  'save',
  'rename',
  'changeAudience',
  'delete',
  'setPreferences',
] as const;

const NOTHING = (): ViewPermissions => ({
  createPersonal: false,
  createShared: false,
  reorder: false,
  setDefault: false,
  editSystem: false,
  instance: () => ({
    save: false,
    rename: false,
    delete: false,
    changeAudience: false,
  }),
});

/**
 * A command that has read and not yet written when the caller changes: it
 * was asked for by the last one, so it is not sent as the next one's.
 */
describe('a command that has sent nothing when the caller changes', () => {
  it.each<{
    name: string;
    /** The read the command is held at, and which call of it. */
    reads: 'get' | 'getPreferences';
    of?: string;
    run(engine: ViewEngine): Promise<unknown>;
  }>([
    {
      name: 'reorder',
      reads: 'getPreferences',
      run: engine => engine.reorder('orders', ['view']),
    },
    {
      name: 'setDefault',
      reads: 'getPreferences',
      run: engine => engine.setDefault('orders', 'view'),
    },
    {
      name: 'setAutoRun',
      reads: 'getPreferences',
      run: engine => engine.setAutoRun('orders', true),
    },
    {
      name: 'rename',
      reads: 'get',
      of: 'view',
      run: engine => engine.rename('view', 'Alice’s'),
    },
    {
      name: 'changeAudience',
      reads: 'get',
      of: 'view',
      run: engine => engine.changeAudience('view', 'personal'),
    },
    {
      name: 'delete',
      reads: 'get',
      of: 'view',
      run: engine => engine.delete('view'),
    },
    {
      name: 'publishAsSystem',
      reads: 'get',
      of: 'view',
      run: engine => engine.publishAsSystem('view'),
    },
    {
      name: 'publishAsSystem, while a board’s panels are read',
      reads: 'get',
      of: 'sys',
      run: engine => engine.publishAsSystem('board'),
    },
    {
      name: 'addToDashboard',
      reads: 'get',
      of: 'view',
      run: engine => engine.addToDashboard('board', 'view'),
    },
  ])('refuses $name, and writes nothing', async ({ reads, of, run }) => {
    const store = new MemoryViewStore({
      instances: [
        shared('view'),
        shared('sys', { scope: 'system', stored: true }),
        BOARD,
      ],
      permissions: ADMIN,
    });
    const engine = new ViewEngine({
      resources: [
        { definition: ordersDefinition(), source: memorySource([]) },
        { definition: overviewDefinition() },
      ],
      store,
    });
    const go = deferred<void>();
    const real = store[reads].bind(store) as (id: string) => Promise<never>;
    const read = vi.spyOn(store, reads).mockImplementation(async id => {
      if (of === undefined || id === of) await go.promise;
      return real(id);
    });
    const writes = WRITES.map(member => vi.spyOn(store, member));

    const told = run(engine).then(
      () => null,
      (error: unknown) => error,
    );
    await vi.waitFor(() =>
      expect(
        read.mock.calls.some(([id]) => of === undefined || id === of),
      ).toBe(true),
    );
    engine.forgetCaller();
    go.resolve();

    const refused = await told;
    expect(isViewCommandError(refused) && refused.issue.code).toBe(
      'view.write.caller-changed',
    );
    for (const write of writes) expect(write).not.toHaveBeenCalled();
    expect(engine.pendingWrites().size).toBe(0);
  });

  it('refuses a save whose query lands after the change', async () => {
    const store = new MemoryViewStore({
      instances: [shared('view')],
      permissions: ADMIN,
    });
    const source = testSource();
    const engine = new ViewEngine({
      resources: [{ definition: ordersDefinition(), source }],
      store,
    });
    const view = await engine.open('view');
    await vi.waitFor(() =>
      expect(view.getSnapshot().query.status).toBe('success'),
    );
    const save = vi.spyOn(store, 'save');
    view.refresh();
    const saving = engine.save(view);
    const told = expect(saving).rejects.toMatchObject({
      issue: { code: 'view.write.caller-changed' },
    });
    engine.forgetCaller();
    await told;
    expect(save).not.toHaveBeenCalled();
  });

  it('refuses a save-as whose query lands after the change', async () => {
    const store = new MemoryViewStore({
      instances: [shared('view')],
      permissions: ADMIN,
    });
    const engine = new ViewEngine({
      resources: [{ definition: ordersDefinition(), source: testSource() }],
      store,
    });
    const view = await engine.open('view');
    const create = vi.spyOn(store, 'create');
    view.refresh();
    const told = expect(
      engine.saveAs(view, { title: 'Copy', scope: 'personal' }),
    ).rejects.toMatchObject({ issue: { code: 'view.write.caller-changed' } });
    engine.forgetCaller();
    await told;
    expect(create).not.toHaveBeenCalled();
  });

  it.each<
    [string, (engine: ViewEngine, view: ViewRuntime) => Promise<unknown>]
  >([
    ['save', (engine, view) => engine.save(view)],
    [
      'save-as',
      (engine, view) =>
        engine.saveAs(view, { title: 'Copy', scope: 'personal' }),
    ],
  ])(
    'refuses a %s whose view was closed at the change, and asks nothing again',
    async (_name, run) => {
      const store = new MemoryViewStore({
        instances: [shared('view')],
        permissions: ADMIN,
      });
      const source = testSource();
      const engine = new ViewEngine({
        resources: [{ definition: ordersDefinition(), source }],
        store,
      });
      const view = await engine.open('view');
      await vi.waitFor(() =>
        expect(view.getSnapshot().query.status).toBe('success'),
      );
      const late = deferred<never>();
      vi.mocked(source.paged).mockReturnValueOnce(late.promise);
      view.edit({ pageSize: 40 });
      const told = expect(run(engine, view)).rejects.toMatchObject({
        issue: { code: 'view.write.caller-changed' },
      });
      // What a host does where another user signs in: its surfaces go too.
      engine.forgetCaller();
      const asked = vi.mocked(source.paged).mock.calls.length;
      engine.close(view);
      await told;
      expect(source.paged).toHaveBeenCalledTimes(asked);
    },
  );

  it('runs no draft again for a save whose caller changed', async () => {
    const store = new MemoryViewStore({
      instances: [shared('view')],
      permissions: ADMIN,
    });
    const source = testSource();
    const engine = new ViewEngine({
      resources: [{ definition: ordersDefinition(), source }],
      store,
    });
    const view = await engine.open('view');
    await vi.waitFor(() =>
      expect(view.getSnapshot().query.status).toBe('success'),
    );
    vi.mocked(source.paged).mockReturnValueOnce(deferred<never>().promise);
    view.edit({ pageSize: 40 });
    const told = expect(engine.save(view)).rejects.toMatchObject({
      issue: { code: 'view.write.caller-changed' },
    });
    // Typed while the query was out, so the save would run it as well.
    view.edit({ pageSize: 50 });
    const asked = vi.mocked(source.paged).mock.calls.length;
    engine.forgetCaller();
    await told;
    await nextTask();
    expect(source.paged).toHaveBeenCalledTimes(asked);
  });
});

/**
 * What the next caller may do is unread at first, so nothing is granted
 * (`createWowViewApp`): a command of the last one is refused as theirs, and
 * never judged by the permissions of whoever is asking by then.
 */
describe('a command whose permissions go with its caller', () => {
  function revoking() {
    let granted = true;
    const store = Object.assign(
      new MemoryViewStore({
        instances: [
          shared('view'),
          shared('sys', { scope: 'system', stored: true }),
          BOARD,
        ],
        permissions: () => (granted ? ADMIN() : NOTHING()),
      }),
      { forgetCaller: () => void (granted = false) },
    );
    const engine = new ViewEngine({
      resources: [
        { definition: ordersDefinition(), source: testSource() },
        { definition: overviewDefinition() },
      ],
      store,
    });
    const writes = WRITES.map(member => vi.spyOn(store, member));
    return {
      engine,
      store,
      expectNothingSent: () => {
        for (const write of writes) expect(write).not.toHaveBeenCalled();
        expect(engine.pendingWrites().size).toBe(0);
      },
    };
  }

  const CALLER_CHANGED = { issue: { code: 'view.write.caller-changed' } };

  interface Held {
    name: string;
    /** The instance whose read the command is held at, and which read of it. */
    of: string;
    nth: number;
    run(engine: ViewEngine): Promise<unknown>;
  }

  const HELD: readonly Held[] = [
    {
      name: 'rename',
      of: 'view',
      nth: 1,
      run: engine => engine.rename('view', 'Alice’s'),
    },
    {
      name: 'delete',
      of: 'view',
      nth: 1,
      run: engine => engine.delete('view'),
    },
    {
      name: 'changeAudience',
      of: 'view',
      nth: 1,
      run: engine => engine.changeAudience('view', 'personal'),
    },
    {
      name: 'changeAudience to the audience it has, as it reads the answer',
      of: 'view',
      nth: 2,
      run: engine => engine.changeAudience('view', 'shared'),
    },
    {
      name: 'publishAsSystem',
      of: 'view',
      nth: 1,
      run: engine => engine.publishAsSystem('view'),
    },
    {
      name: 'addToDashboard, as it looks the board up',
      of: 'board',
      nth: 1,
      run: engine => engine.addToDashboard('board', 'view'),
    },
    {
      name: 'addToDashboard, as it reads the board',
      of: 'board',
      nth: 2,
      run: engine => engine.addToDashboard('board', 'view'),
    },
    {
      name: 'addToDashboard, as it reads the view',
      of: 'view',
      nth: 1,
      run: engine => engine.addToDashboard('board', 'view'),
    },
  ];

  /** The store's `nth` read of `of` waits on `go`, and fails if that does. */
  function holding(store: MemoryViewStore, { of, nth }: Held) {
    const go = deferred<void>();
    const get = store.get.bind(store);
    let reads = 0;
    const read = vi.spyOn(store, 'get').mockImplementation(async id => {
      if (id === of) {
        reads += 1;
        if (reads === nth) await go.promise;
      }
      return get(id);
    });
    const reached = () => vi.waitFor(() => expect(reads).toBe(nth));
    return { go, read, reached };
  }

  it.each(HELD)('refuses $name', async held => {
    const { engine, store, expectNothingSent } = revoking();
    const { go, read, reached } = holding(store, held);

    const told = expect(held.run(engine)).rejects.toMatchObject(CALLER_CHANGED);
    await reached();
    const before = read.mock.calls.length;
    engine.forgetCaller();
    go.resolve();
    await told;

    // Nor is anything more read in the next one's name.
    expect(read).toHaveBeenCalledTimes(before);
    expectNothingSent();
  });

  // As `viewAppStore` does: the last caller's reads end with an abort.
  it.each(HELD)('refuses $name, its read called off', async held => {
    const { engine, store, expectNothingSent } = revoking();
    const { go, read, reached } = holding(store, held);
    const forget = store.forgetCaller;
    store.forgetCaller = () => {
      forget();
      go.reject(new DOMException('The caller changed.', 'AbortError'));
    };

    const told = expect(held.run(engine)).rejects.toMatchObject(CALLER_CHANGED);
    await reached();
    const before = read.mock.calls.length;
    engine.forgetCaller();
    await told;

    expect(read).toHaveBeenCalledTimes(before);
    expectNothingSent();
  });

  it.each(HELD)(
    'says why the store could not be read for $name, to whom still asks',
    async held => {
      const { engine, store, expectNothingSent } = revoking();
      const { go, reached } = holding(store, held);
      const gone = new ViewStoreError('UNAVAILABLE', 'gone');

      const told = expect(held.run(engine)).rejects.toBe(gone);
      await reached();
      go.reject(gone);
      await told;

      expectNothingSent();
    },
  );

  it.each<{
    name: string;
    view(engine: ViewEngine): Promise<ViewRuntime> | ViewRuntime;
    run(engine: ViewEngine, view: ViewRuntime): Promise<unknown>;
  }>([
    {
      name: 'save',
      view: async engine => (await engine.open('view')) as ViewRuntime,
      run: (engine, view) => engine.save(view),
    },
    {
      name: 'a first save',
      view: engine =>
        engine.create('orders', {
          title: 'New',
          audience: 'personal',
          config: recordConfig(),
        }) as ViewRuntime,
      run: (engine, view) => engine.save(view),
    },
    {
      name: 'saveAs',
      view: async engine => (await engine.open('view')) as ViewRuntime,
      run: (engine, view) =>
        engine.saveAs(view, { title: 'Copy', scope: 'personal' }),
    },
  ])('refuses $name, a query of it out or none', async ({ view, run }) => {
    for (const out of [true, false]) {
      const { engine, expectNothingSent } = revoking();
      const open = await view(engine);
      await vi.waitFor(() =>
        expect(open.getSnapshot().query.status).toBe('success'),
      );
      if (out) open.refresh();
      const told = expect(run(engine, open)).rejects.toMatchObject(
        CALLER_CHANGED,
      );
      engine.forgetCaller();
      await told;
      expectNothingSent();
    }
  });
});

describe('what the last caller leaves on its way', () => {
  it('waits for the next caller’s own write, whatever a refused one does', async () => {
    const { engine, stores, as } = twoCallers();
    const read = deferred<ViewPreferences>();
    const reading = vi
      .spyOn(stores.alice, 'getPreferences')
      .mockReturnValue(read.promise);
    const refused = expect(
      engine.setDefault('orders', 'orders-1'),
    ).rejects.toThrow();
    await vi.waitFor(() => expect(reading).toHaveBeenCalled());
    as('bob');
    engine.forgetCaller();
    const go = deferred<void>();
    const set = stores.bob.setPreferences.bind(stores.bob);
    const write = vi
      .spyOn(stores.bob, 'setPreferences')
      .mockImplementationOnce(async (...args) => {
        await go.promise;
        return set(...args);
      });
    const own = engine.setDefault('orders', 'orders-1');
    await vi.waitFor(() => expect(write).toHaveBeenCalled());
    read.resolve({ order: [], defaultInstanceId: null, revision: '7' });
    await refused;
    const tab = engine.rememberTab('orders', 'board', 'two');
    await nextTask();
    go.resolve();
    await Promise.all([own, tab]);
    expect((await stores.bob.getPreferences('orders')).lastTabs).toEqual({
      board: 'two',
    });
  });

  it('reads no store in the next caller’s name for a conflict that comes late', async () => {
    const { engine, stores, as } = twoCallers();
    const late = deferred<never>();
    const write = vi
      .spyOn(stores.alice, 'setPreferences')
      .mockReturnValue(late.promise);
    const told = expect(engine.reorder('orders', [])).rejects.toSatisfy(
      isViewWriteError,
    );
    await vi.waitFor(() => expect(write).toHaveBeenCalled());
    as('bob');
    engine.forgetCaller();
    const read = vi.spyOn(stores.bob, 'getPreferences');
    late.reject(new ViewStoreError('CONFLICT', 'moved'));
    await told;
    expect(read).not.toHaveBeenCalled();
  });

  it('asks each source’s description again for the next caller', async () => {
    const describeSource = vi
      .fn()
      .mockRejectedValueOnce(new Error('403'))
      .mockResolvedValue(descriptorRead(ordersDescriptor()));
    const engine = new ViewEngine({
      resources: [
        {
          definition: ordersDefinition(),
          source: Object.assign(memorySource([]), { describe: describeSource }),
        },
      ],
      store: new MemoryViewStore({ instances: [mine] }),
    });
    engine.close(await engine.open('orders-1'));
    engine.close(await engine.open('orders-1'));
    expect(describeSource).toHaveBeenCalledTimes(1);
    engine.forgetCaller();
    const view = await engine.open('orders-1');
    expect(describeSource).toHaveBeenCalledTimes(2);
    expect((view.definition as DataViewDefinition).narrowing?.version).toBe(
      'sha256:orders-1',
    );
  });

  it('blames no source for a check the change called off', async () => {
    const late = deferred<ReturnType<typeof descriptorRead>>();
    const onIssue = vi.fn();
    const engine = new ViewEngine({
      resources: [
        {
          definition: ordersDefinition(),
          source: Object.assign(memorySource([]), {
            describe: vi
              .fn()
              .mockResolvedValueOnce(descriptorRead(ordersDescriptor()))
              .mockReturnValue(late.promise),
          }),
        },
      ],
      store: new MemoryViewStore({ instances: [mine] }),
      onIssue,
    });
    const view = await engine.open('orders-1');
    onIssue.mockClear();
    const { capabilities } = engine as unknown as {
      capabilities: {
        recheck(source: string, code: string): Promise<boolean>;
      };
    };
    const checking = capabilities.recheck(
      (view.definition as DataViewDefinition).source,
      'refused',
    );
    engine.forgetCaller();
    late.resolve(
      descriptorRead({ ...ordersDescriptor(), version: 'sha256:orders-2' }),
    );
    expect(await checking).toBe(false);
    expect(onIssue).not.toHaveBeenCalled();
  });

  it('increments callerEpoch monotonically on every forgetCaller', () => {
    const { engine } = twoCallers();
    expect(engine.callerEpoch).toBe(0);
    engine.forgetCaller();
    expect(engine.callerEpoch).toBe(1);
    engine.forgetCaller();
    expect(engine.callerEpoch).toBe(2);
  });

  it('cancels in-flight runner queries and forwards forgetCaller to the store', async () => {
    const queryGate = deferred<{
      total: number;
      exact: boolean;
      list: Record<string, unknown>[];
    }>();
    let capturedSignal: AbortSignal | undefined;
    const resolveLabels = vi.fn(async (ids: readonly (string | number)[]) =>
      ids.map(value => ({ value, label: `alice:${value}` })),
    );
    const storeForget = vi.fn();
    const baseStore = new MemoryViewStore({ instances: [mine] });
    const store: ViewStore = Object.assign(baseStore, {
      forgetCaller: storeForget,
    });
    const engine = new ViewEngine({
      resources: [
        {
          definition: ordersDefinition(),
          source: {
            paged: (_query, opts) => {
              capturedSignal = opts?.signal;
              return queryGate.promise;
            },
            cursor: async () => ({ list: [], nextCursor: null }),
            aggregate: async () => ({ rows: [] }),
          },
        },
      ],
      store,
      optionSource: () =>
        ({ search: async () => [], resolve: resolveLabels }) as never,
    });

    const view = await engine.open('orders-1');
    view.refresh();
    await vi.waitFor(() => expect(capturedSignal).toBeDefined());
    expect(capturedSignal?.aborted).toBe(false);

    engine.forgetCaller();

    expect(storeForget).toHaveBeenCalledTimes(1);
    expect(capturedSignal?.aborted).toBe(true);

    queryGate.resolve({
      total: 1,
      exact: true,
      list: [{ id: 'o-1', customerId: 'c-secret' }],
    });
    await nextTask();
    expect(resolveLabels).not.toHaveBeenCalled();
    expect(view.getSnapshot().result).toBeNull();
  });

  it('drops an in-flight open() without an external signal when forgetCaller() runs (RT-02)', async () => {
    const { engine, stores } = twoCallers();
    const read = deferred<ViewInstance>();
    vi.spyOn(stores.alice, 'get').mockReturnValueOnce(read.promise);

    const opening = engine.open(mine.id);
    await nextTask();
    engine.forgetCaller();
    read.resolve(mine);

    await expect(opening).rejects.toMatchObject({ name: 'AbortError' });
    expect(engine.openRuntimes()).toEqual([]);
    // Subsequent open for the next caller succeeds.
    await expect(engine.open(mine.id)).resolves.toBeDefined();
  });

  it('refuses preference commands with view.write.caller-changed when the store aborts getPreferences on forgetCaller', async () => {
    for (const run of [
      (engine: ViewEngine) => engine.reorder('orders', ['system:orders:all']),
      (engine: ViewEngine) => engine.setDefault('orders', 'orders-1'),
      (engine: ViewEngine) => engine.setAutoRun('orders', false),
    ]) {
      const { engine, stores } = twoCallers();
      const read = deferred<ViewPreferences>();
      vi.spyOn(stores.alice, 'getPreferences').mockReturnValueOnce(
        read.promise,
      );
      const pending = expect(run(engine)).rejects.toMatchObject({
        issue: { code: 'view.write.caller-changed' },
      });
      await nextTask();
      engine.forgetCaller();
      read.reject(new DOMException('The caller changed.', 'AbortError'));
      await pending;
    }
  });

  it.each<[name: string, run: (engine: ViewEngine) => Promise<unknown>]>([
    ['reorder', engine => engine.reorder('orders', ['system:orders:all'])],
    ['setDefault', engine => engine.setDefault('orders', 'orders-1')],
    ['setAutoRun', engine => engine.setAutoRun('orders', false)],
  ])(
    'reads no preferences of the next caller’s for a %s that waited for a tab’s write',
    async (_, run) => {
      const { engine, stores, as } = twoCallers();
      const written = deferred<ViewPreferences>();
      const write = vi
        .spyOn(stores.alice, 'setPreferences')
        .mockReturnValue(written.promise);
      const remembering = engine.rememberTab('orders', 'board', 'one');
      await vi.waitFor(() => expect(write).toHaveBeenCalled());
      const pending = expect(run(engine)).rejects.toMatchObject({
        issue: { code: 'view.write.caller-changed' },
      });
      await nextTask();

      as('bob');
      engine.forgetCaller();
      const read = vi.spyOn(stores.bob, 'getPreferences');
      written.reject(new ViewStoreError('UNAVAILABLE', 'gone'));

      await pending;
      await remembering;
      expect(read).not.toHaveBeenCalled();
    },
  );
});
