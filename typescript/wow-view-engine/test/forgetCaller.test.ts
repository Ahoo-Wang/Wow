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

import type { ToolJsonObject } from '@ahoo-wang/wow-client/dsl';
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
  type ViewStore,
} from '../src/index.js';
import { memorySource } from '../src/testing/index.js';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../src/tools/index.js';
import { executeManageAction } from '../src/tools/manageViewExec.js';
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

/** The members of the store a command writes through. */
const WRITES = [
  'create',
  'save',
  'rename',
  'changeAudience',
  'delete',
  'setPreferences',
] as const;

/**
 * A command that has read and not yet written when the caller changes: it
 * was asked for by the last one, so it is not sent as the next one's.
 */
describe('a command that has sent nothing when the caller changes', () => {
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

  it('copies no view the assistant opened for the last caller', async () => {
    const store = new MemoryViewStore({
      instances: [shared('view')],
      permissions: ADMIN,
    });
    const engine = new ViewEngine({
      resources: [{ definition: ordersDefinition(), source: testSource() }],
      store,
    });
    const go = deferred<void>();
    const get = store.get.bind(store);
    const read = vi.spyOn(store, 'get').mockImplementation(async (...args) => {
      await go.promise;
      return get(...args);
    });
    const create = vi.spyOn(store, 'create');
    const told = expect(
      executeManageAction(
        'duplicate',
        { action: 'duplicate', instanceId: 'view' },
        undefined,
        engine,
        new AbortController().signal,
      ),
    ).rejects.toMatchObject({ issue: { code: 'view.write.caller-changed' } });
    await vi.waitFor(() => expect(read).toHaveBeenCalled());
    engine.forgetCaller();
    go.resolve();
    await told;
    expect(create).not.toHaveBeenCalled();
    expect(engine.openRuntimes()).toEqual([]);
  });
});

describe('a view_manage call the last caller confirmed', () => {
  const CALLS: ToolJsonObject[] = [
    { action: 'rename', instanceId: 'view', title: 'Alice’s' },
    { action: 'delete', instanceId: 'view' },
    { action: 'set_default', definitionId: 'orders', instanceId: 'view' },
    { action: 'publish_as_system', instanceId: 'view' },
    { action: 'change_audience', instanceId: 'view', audience: 'personal' },
    { action: 'duplicate', instanceId: 'view', audience: 'personal' },
  ];

  it.each(
    CALLS.flatMap(args =>
      [false, true].map(reading => ({ args, reading, action: args.action })),
    ),
  )(
    'is not run for the next: $action, changed while it reads: $reading',
    async ({ args, reading }) => {
      const store = new MemoryViewStore({
        instances: [shared('view')],
        permissions: ADMIN,
      });
      const engine = new ViewEngine({
        resources: [{ definition: ordersDefinition(), source: testSource() }],
        store,
      });
      const registry = createViewToolRegistry();
      registry.setHostContext({ engine });
      const manage = createViewEngineTools({
        registry,
        profile: 'full',
        viewManagePolicy: {
          enabled: true,
          allowSavePersonal: true,
          allowSaveShared: true,
          allowPublishSystem: true,
          allowDelete: true,
        },
      }).find(tool => tool.name === 'view_manage')!;
      const ctx = { signal: new AbortController().signal, callId: 'c' };
      await manage.confirmation!(args, ctx);

      const go = deferred<void>();
      const get = store.get.bind(store);
      const read = vi.spyOn(store, 'get').mockImplementation(async (...of) => {
        if (reading) await go.promise;
        return get(...of);
      });
      const writes = WRITES.map(member => vi.spyOn(store, member));
      if (!reading) engine.forgetCaller();
      const running = manage.execute(args, { ...ctx, confirmedAt: Date.now() });
      if (reading) {
        await vi.waitFor(() => expect(read).toHaveBeenCalled());
        engine.forgetCaller();
        go.resolve();
      }
      expect(await running).toMatchObject({
        ok: false,
        code: 'stale_confirmation',
      });
      for (const write of writes) expect(write).not.toHaveBeenCalled();
    },
  );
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
});
