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
 * The store of an app: which one it is, decided once and before anything is
 * read or written through it. A store that was given is never replaced, the
 * browser stands in only for a server that says it has none, and what the
 * reader may do is judged by each view's audience.
 */

import { act, renderHook, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  probeRemoteViewStoreCapabilities,
  ViewStoreError,
  type CapabilityAwareViewStore,
  type ReadOptions,
  type ViewStore,
  type ViewStoreCapabilitiesSnapshot,
} from '../src/index.js';
import {
  createWowViewApp,
  type WowViewApp,
  type WowViewAppOptions,
  type WowViewAppStoreOption,
} from '../src/ui/index.js';
import { useViewList } from '../src/react/index.js';
import {
  deferred,
  nextTask,
  ordersDefinition,
  recordConfig,
} from './fixtures.js';

const apps: WowViewApp[] = [];
afterEach(() => {
  for (const app of apps.splice(0)) app.dispose();
});

const answer = (status: number, body: unknown = {}) =>
  new Response(JSON.stringify(body), { status });

/** An app over `store`, whose fetcher answers the probe with `probe`. */
function appOver(
  store: WowViewAppStoreOption,
  probe: () => Promise<Response> = () => Promise.resolve(answer(404)),
) {
  const fetch = vi.fn(probe);
  const app = createWowViewApp({
    fetcher: { fetch } as unknown as WowViewAppOptions['fetcher'],
    store,
    resources: [
      {
        definition: ordersDefinition(),
        source: { aggregate: vi.fn(), list: vi.fn() } as never,
      },
    ],
  });
  apps.push(app);
  return { app, fetch };
}

/** The browser's storage, and what was written to it. */
function browser() {
  const map = new Map<string, string>();
  return {
    map,
    options: {
      storage: () => ({
        getItem: (key: string) => map.get(key) ?? null,
        setItem: (key: string, value: string) => void map.set(key, value),
      }),
      events: null,
    },
  };
}

const all = { create: true, save: true, rename: true, delete: true };
const none = { create: false, save: false, rename: false, delete: false };
const CAPABILITIES: ViewStoreCapabilitiesSnapshot = {
  available: true,
  audiences: { personal: all, shared: none, system: { edit: false } },
  changeAudience: true,
  preferences: { reorder: true, setDefault: true },
  datasetWording: { edit: false },
  limits: { maxPageSize: 50, maxViewConfigBytes: 65_536 },
};

const view = (title: string, scope: 'personal' | 'shared') => ({
  definitionId: 'orders',
  title,
  scope,
  config: recordConfig(),
});

/** A server's store that holds a personal and a shared view. */
async function server(
  capabilities?: CapabilityAwareViewStore['capabilities'],
  more: Partial<ViewStore> = {},
) {
  const backing = new MemoryViewStore();
  const personal = await backing.create(view('Mine', 'personal'), {
    requestId: 'seed-1',
  });
  const shared = await backing.create(view('Ours', 'shared'), {
    requestId: 'seed-2',
  });
  const remote: CapabilityAwareViewStore = {
    list: (id, options) => backing.list(id, options),
    get: (id, options) => backing.get(id, options),
    create: (input, options) => backing.create(input, options),
    save: (id, config, revision, options) =>
      backing.save(id, config, revision, options),
    rename: (id, title, revision, options) =>
      backing.rename(id, title, revision, options),
    changeAudience: (id, audience, revision, options) =>
      backing.changeAudience(id, audience, revision, options),
    delete: (id, revision, options) => backing.delete(id, revision, options),
    getPreferences: (id, options) => backing.getPreferences(id, options),
    setPreferences: (id, preferences, options) =>
      backing.setPreferences(id, preferences, options),
    ...(capabilities ? { capabilities } : {}),
    ...more,
  };
  const titles = async () =>
    (await backing.list('orders')).items.map(item => item.title).sort();
  return { remote, personal, shared, titles };
}

const says = (snapshot: Partial<ViewStoreCapabilitiesSnapshot> = {}) =>
  vi.fn(async () => ({ ...CAPABILITIES, ...snapshot }));

const given = (remote: CapabilityAwareViewStore) => remote;
const auto = (remote: CapabilityAwareViewStore) =>
  ({ kind: 'auto', remote }) as const;
const BOTH = [
  ['given', given],
  ['chosen by auto', auto],
] as const;

describe.each(BOTH)('the permissions of a server’s store, %s', (_how, as) => {
  it('are each view’s audience’s, and none for a view it has not answered', async () => {
    const { remote, personal, shared } = await server(says());
    const { app } = appOver(as(remote));
    // Nothing is offered before the server has said what the reader may do.
    expect(app.engine.permissions('orders')).toMatchObject({
      createPersonal: false,
      createShared: false,
    });
    await app.engine.list('orders');
    const may = app.engine.permissions('orders');
    expect(may).toMatchObject({ createPersonal: true, createShared: false });
    expect(may.instance(personal.id)).toMatchObject({
      save: true,
      rename: true,
      delete: true,
    });
    expect(may.instance(shared.id)).toMatchObject({
      save: false,
      rename: false,
      delete: false,
    });
    expect(may.instance('never-seen').save).toBe(false);
  });

  it('hold beside what the host answers for the store itself', async () => {
    const { remote, personal } = await server(says(), {
      permissions: () => ({
        createPersonal: false,
        createShared: true,
        reorder: true,
        setDefault: true,
        instance: () => ({ save: true, rename: false, delete: true }),
      }),
    });
    const { app } = appOver(as(remote));
    await app.ready();
    await app.engine.list('orders');
    const may = app.engine.permissions('orders');
    expect(may).toMatchObject({ createPersonal: false, createShared: false });
    expect(may.instance(personal.id)).toMatchObject({
      save: true,
      rename: false,
    });
  });

  it('say a view can be moved only where the store can move one', async () => {
    const still = await server(says(), { changeAudience: undefined });
    const { app } = appOver(as(still.remote));
    await app.ready();
    await app.engine.list('orders');
    expect(app.engine.store.changeAudience).toBeUndefined();
    expect(
      app.engine.permissions('orders').instance(still.personal.id)
        .changeAudience,
    ).not.toBe(true);
    await expect(
      app.engine.changeAudience(still.personal.id, 'shared'),
    ).rejects.toMatchObject({
      issue: { code: 'view.changeAudience.unsupported' },
    });

    const moving = await server(says());
    const other = appOver(as(moving.remote)).app;
    await other.ready();
    expect(other.engine.store.changeAudience).toBeTypeOf('function');
  });

  it('are asked of a store no one called ready() for', async () => {
    const capabilities = says();
    const { remote } = await server(capabilities);
    const { app } = appOver(as(remote));
    const { items } = await app.engine.list('orders');
    expect(items.map(item => item.title)).toEqual(
      expect.arrayContaining(['Mine', 'Ours']),
    );
    expect(capabilities).toHaveBeenCalledTimes(1);
    expect(await app.ready()).toMatchObject({ storeTier: 'remote' });
    expect(capabilities).toHaveBeenCalledTimes(1);
  });
});

describe.each(BOTH)('what a server’s store allows, %s', (_how, as) => {
  it('is drawn as it is known at each answer of the list, a failed one too', async () => {
    const capabilities = says();
    capabilities.mockRejectedValueOnce(new ViewStoreError('FORBIDDEN', 'no'));
    const { remote } = await server(capabilities);
    let isDown = true;
    const list: ViewStore['list'] = (id, options) =>
      isDown
        ? Promise.reject(new ViewStoreError('UNAVAILABLE', 'down'))
        : remote.list(id, options);
    const { app } = appOver(as({ ...remote, list }));
    const { result } = renderHook(() => useViewList(app.engine, 'orders'));
    await waitFor(() => expect(result.current.error).not.toBeNull());
    expect(result.current.permissions.createPersonal).toBe(false);

    // The server says what it allows; the list itself is still down.
    act(() => result.current.refresh());
    await waitFor(() =>
      expect(result.current.permissions.createPersonal).toBe(true),
    );
    isDown = false;
    act(() => result.current.refresh());
    await waitFor(() => expect(result.current.error).toBeNull());
    expect(result.current.permissions).toMatchObject({
      createPersonal: true,
      createShared: false,
    });
  });

  it('is what both the host and the server allow for everyone’s views', async () => {
    const permissions: NonNullable<ViewStore['permissions']> = () => ({
      createPersonal: true,
      createShared: true,
      reorder: true,
      setDefault: true,
      editSystem: false,
      editDatasetWording: true,
      instance: () => ({ save: true, rename: true, delete: true }),
    });
    // A store that moves no view keeps every other answer.
    const { remote } = await server(
      says({
        audiences: { ...CAPABILITIES.audiences, system: { edit: true } },
        datasetWording: { edit: true },
      }),
      { permissions, changeAudience: undefined },
    );
    const { app } = appOver(as(remote));
    await app.ready();
    expect(app.engine.permissions('orders')).toMatchObject({
      editSystem: false,
      editDatasetWording: true,
    });
  });

  it('follows a view just made, one deleted, and a move a late list does not know', async () => {
    let late: (() => void) | undefined;
    const { remote, personal, shared } = await server(says());
    const list: ViewStore['list'] = async (id, options) => {
      const page = await remote.list(id, options);
      if (late !== undefined) await new Promise<void>(done => (late = done));
      return page;
    };
    const { app } = appOver(as({ ...remote, list }));
    const { engine } = app;
    const { store } = engine;
    const may = (id: string) => engine.permissions('orders').instance(id).save;
    const made = await store.create(view('New', 'personal'), {
      requestId: 'r1',
    });
    expect(may(made.id)).toBe(true);
    await store.delete(made.id, made.revision, { requestId: 'r2' });
    expect(may(made.id)).toBe(false);

    await store.list('orders');
    expect([may(personal.id), may(shared.id)]).toEqual([true, false]);
    late = () => {};
    const listing = store.list('orders');
    await new Promise(done => setTimeout(done));
    await store.changeAudience!(personal.id, 'shared', personal.revision, {
      requestId: 'r3',
    });
    expect(may(personal.id)).toBe(false);
    late();
    await listing;
    expect(may(personal.id)).toBe(false);
    late = undefined;

    // Moved by someone else: the conflict says where it is now.
    const moved = await remote.changeAudience!(
      shared.id,
      'personal',
      shared.revision,
      { requestId: 'r4' },
    );
    await expect(
      store.rename(shared.id, 'X', shared.revision, { requestId: 'r5' }),
    ).rejects.toMatchObject({ code: 'CONFLICT' });
    expect(moved.scope).toBe('personal');
    expect(may(shared.id)).toBe(true);
  });

  it('is asked for before a view is moved', async () => {
    const { remote, personal } = await server(
      says({ audiences: { ...CAPABILITIES.audiences, shared: all } }),
    );
    const { app } = appOver(as(remote));
    const moved = await app.engine.changeAudience(personal.id, 'shared');
    expect(moved.scope).toBe('shared');
  });
});

describe('a server that never says what it allows', () => {
  afterEach(() => {
    vi.useRealTimers();
  });

  it.each([
    ['for long enough', () => vi.advanceTimersByTimeAsync(15_000)],
    ['before the app is disposed', null],
  ])('is not waited for without end: %s', async (_when, wait) => {
    vi.useFakeTimers();
    const capabilities = vi.fn(() => new Promise<never>(() => {}));
    const { remote } = await server(capabilities);
    const { app: chosen } = appOver(auto(remote));
    const { app: kept } = appOver(remote);
    const settled = Promise.allSettled([
      chosen.ready(),
      chosen.engine.store.list('orders'),
      kept.ready(),
      kept.engine.store.list('orders'),
    ]);
    if (wait) await wait();
    else [chosen, kept].forEach(app => app.dispose());
    const outcomes = await settled;
    expect(outcomes.map(outcome => outcome.status)).toEqual([
      'rejected',
      'rejected',
      'rejected',
      // A given store is read all the same.
      'fulfilled',
    ]);
    expect((outcomes[0] as PromiseRejectedResult).reason).toMatchObject({
      name: 'ViewStoreError',
      code: 'UNAVAILABLE',
    });
    expect(capabilities).toHaveBeenCalledTimes(2);
    // Nothing is kept of it: the next call asks again.
    chosen.ready().catch(() => {});
    await vi.advanceTimersByTimeAsync(0);
    if (wait) expect(capabilities).toHaveBeenCalledTimes(3);
  });
});

describe('an app that was disposed', () => {
  it('asks its server nothing more, and answers a late call', async () => {
    const capabilities = says();
    const { remote } = await server(capabilities);
    const { app } = appOver(auto(remote));
    app.dispose();
    await expect(app.engine.store.list('orders')).rejects.toMatchObject({
      code: 'UNAVAILABLE',
    });
    expect(capabilities).not.toHaveBeenCalled();
  });
});

describe('a store that was given', () => {
  it('is never replaced: one its server has not fails ready() and every call alike', async () => {
    const capabilities = says({ available: false });
    const { remote, personal, titles } = await server(capabilities);
    const { app } = appOver(remote);
    const unavailable = { name: 'ViewStoreError', code: 'UNAVAILABLE' };
    await expect(app.ready()).rejects.toMatchObject(unavailable);
    const { store } = app.engine;
    const write = { requestId: 'r1' };
    await expect(store.list('orders')).rejects.toMatchObject(unavailable);
    await expect(
      store.create(view('New', 'personal'), write),
    ).rejects.toMatchObject(unavailable);
    await expect(
      store.save(personal.id, personal.config, personal.revision, write),
    ).rejects.toMatchObject(unavailable);
    expect(app.engine.permissions('orders').createPersonal).toBe(false);
    expect(await titles()).toEqual(['Mine', 'Ours']);

    // The server is there again: the next asking finds it.
    capabilities.mockImplementation(async () => CAPABILITIES);
    expect((await store.list('orders')).items).toHaveLength(2);
    expect(await app.ready()).toMatchObject({ storeTier: 'remote' });
  });

  it('is read all the same while the server cannot be asked what it allows', async () => {
    const { remote } = await server(
      vi.fn(() => Promise.reject(new ViewStoreError('UNAVAILABLE', 'busy'))),
    );
    const { app } = appOver(remote);
    await expect(app.ready()).rejects.toMatchObject({ message: 'busy' });
    expect((await app.engine.store.list('orders')).items).toHaveLength(2);
    // Nobody knows whether a write may be made.
    expect(app.engine.permissions('orders')).toMatchObject({
      createPersonal: false,
      createShared: false,
    });
  });

  it('that says nothing of capabilities is used as it is', async () => {
    const { remote } = await server();
    const { app } = appOver(remote);
    expect(await app.ready()).toMatchObject({
      storeTier: 'remote',
      capabilities: null,
    });
    expect(app.engine.permissions('orders').createShared).toBe(true);
  });
});

describe('the store `auto` chooses', () => {
  it('is the one a view written before the choice lands in', async () => {
    let decide!: (snapshot: ViewStoreCapabilitiesSnapshot) => void;
    const { remote, titles } = await server(
      () => new Promise(resolve => (decide = resolve)),
    );
    const { map, options } = browser();
    const { app } = appOver({ kind: 'auto', remote, ...options });
    const created = app.engine.store.create(view('Early', 'personal'), {
      requestId: 'r1',
    });
    const listed = app.engine.store.list('orders');
    decide(CAPABILITIES);
    const made = await created;
    expect(made.title).toBe('Early');
    expect((await listed).items.length).toBeGreaterThanOrEqual(2);
    expect(await titles()).toEqual(['Early', 'Mine', 'Ours']);
    expect((await app.engine.store.get(made.id)).title).toBe('Early');
    expect(map.size).toBe(0);
    expect(app.engine.store.local).toBeFalsy();
  });

  it.each([
    ['404', () => Promise.resolve(answer(404)), 'local'],
    ['501', () => Promise.resolve(answer(501)), 'local'],
    [
      'available: false',
      () => Promise.resolve(answer(200, { available: false })),
      'local',
    ],
    ['500', () => Promise.resolve(answer(500)), null],
    ['503', () => Promise.resolve(answer(503)), null],
    ['401', () => Promise.resolve(answer(401)), null],
    ['403', () => Promise.resolve(answer(403)), null],
    ['no capabilities', () => Promise.resolve(answer(200, { ok: 1 })), null],
    ['no answer', () => Promise.reject(new TypeError('timeout')), null],
  ] as const)('for a probe answered with %s', async (_probe, probe, tier) => {
    const { remote } = await server(opts =>
      probeRemoteViewStoreCapabilities({ fetch: probe }, undefined, opts),
    );
    const { map, options } = browser();
    const { app } = appOver({ kind: 'auto', remote, ...options });
    const { store } = app.engine;
    const write = () =>
      store.create(view('New', 'personal'), { requestId: 'r1' });
    if (tier) {
      expect((await app.ready()).storeTier).toBe(tier);
      await write();
      expect(map.size).toBeGreaterThan(0);
      expect(store.local).toBe(true);
      return;
    }
    await expect(app.ready()).rejects.toThrow();
    await expect(store.list('orders')).rejects.toThrow();
    await expect(write()).rejects.toThrow();
    expect(map.size).toBe(0);
  });

  it('is no browser where the store’s own answer is no capabilities', async () => {
    const { remote } = await server(
      vi.fn(async () => ({}) as ViewStoreCapabilitiesSnapshot),
    );
    const { map, options } = browser();
    const { app } = appOver({ kind: 'auto', remote, ...options });
    await expect(app.ready()).rejects.toMatchObject({ code: 'UNAVAILABLE' });
    await expect(
      app.engine.store.create(view('New', 'personal'), { requestId: 'r1' }),
    ).rejects.toMatchObject({ code: 'UNAVAILABLE' });
    expect(map.size).toBe(0);
  });

  it('is the browser’s, and nothing is asked, for local', async () => {
    const { app, fetch } = appOver('local');
    expect(await app.ready()).toEqual({
      storeTier: 'local',
      capabilities: null,
      datasets: [],
      duplicates: [],
      missing: [],
    });
    expect(fetch).not.toHaveBeenCalled();
  });
});

describe('ready()', () => {
  it('asks again after it failed', async () => {
    const capabilities = vi
      .fn(async () => CAPABILITIES)
      .mockRejectedValueOnce(new Error('gateway down'));
    const { remote } = await server(capabilities);
    const { app } = appOver(auto(remote));
    await expect(app.ready()).rejects.toThrow('gateway down');
    expect((await app.ready()).storeTier).toBe('remote');
    // And keeps what it found.
    await app.ready();
    expect(capabilities).toHaveBeenCalledTimes(2);
  });

  it('is left by the caller whose signal aborts, and by no other', async () => {
    let decide!: (snapshot: ViewStoreCapabilitiesSnapshot) => void;
    const { remote } = await server(
      () => new Promise(resolve => (decide = resolve)),
    );
    const { app } = appOver(auto(remote));
    const leaving = new AbortController();
    const left = app.ready({ signal: leaving.signal });
    const stayed = app.ready();
    leaving.abort(new Error('gone'));
    await expect(left).rejects.toThrow('gone');
    decide(CAPABILITIES);
    expect((await stayed).storeTier).toBe('remote');
  });
});

describe('forgetCaller()', () => {
  it('clears remembered scopes and forwards to the remote store for both given and auto apps', async () => {
    for (const mode of ['given', 'auto'] as const) {
      const { remote, personal } = await server(says());
      const forgetCaller = vi.fn();
      const wrapped = Object.assign(remote, { forgetCaller });
      const { app } = appOver(mode === 'given' ? wrapped : auto(wrapped));

      await app.ready();
      await app.engine.store.list('orders');
      expect(app.engine.permissions('orders').instance(personal.id).save).toBe(
        true,
      );

      app.engine.forgetCaller();

      expect(forgetCaller).toHaveBeenCalledTimes(1);
      // Remembered scope was cleared, so unknown views fall back to read-only until listed again.
      expect(app.engine.permissions('orders').instance(personal.id).save).toBe(
        false,
      );
    }
  });

  it('clears decided capabilities, permissions, absent, and ready() memoization on forgetCaller() (G2-S2a-03)', async () => {
    for (const mode of ['given', 'auto'] as const) {
      const capabilities = vi.fn(says());
      const { remote } = await server(capabilities);
      const { app } = appOver(mode === 'given' ? remote : auto(remote));

      await app.ready();
      expect(app.engine.permissions('orders').createPersonal).toBe(true);
      expect(capabilities).toHaveBeenCalledTimes(1);

      app.engine.forgetCaller();

      // Permissions reset to undecided until re-probed for the next caller.
      expect(app.engine.permissions('orders').createPersonal).toBe(false);

      // Next ready() re-probes capabilities rather than returning memoized result.
      await app.ready();
      expect(capabilities).toHaveBeenCalledTimes(2);
    }
  });

  describe.each(BOTH)('over a server’s store, %s', (_how, as) => {
    /** A server that keeps the first caller waiting for what it allows. */
    async function slowServer() {
      const held = deferred<ViewStoreCapabilitiesSnapshot>();
      const signals: (AbortSignal | undefined)[] = [];
      const capabilities = vi.fn(async (options?: ReadOptions) => {
        signals.push(options?.signal);
        return signals.length === 1 ? held.promise : CAPABILITIES;
      });
      const forgetCaller = vi.fn();
      const made = await server(capabilities, { forgetCaller });
      return { ...made, held, signals, capabilities, forgetCaller };
    }

    it('never sends the write a former caller was waiting to make', async () => {
      const { remote, titles, held, capabilities } = await slowServer();
      const { app } = appOver(as(remote));
      const theirs = app.engine.store.create(view('Theirs', 'personal'), {
        requestId: 'r1',
      });
      const refused = expect(theirs).rejects.toMatchObject({
        name: 'AbortError',
      });

      app.engine.forgetCaller();
      const next = app.engine.store.create(view('Next', 'personal'), {
        requestId: 'r2',
      });
      // What the server let the former one do comes after all, to nobody.
      held.resolve(CAPABILITIES);

      await refused;
      await next;
      expect(await titles()).toEqual(['Mine', 'Next', 'Ours']);
      expect(capabilities).toHaveBeenCalledTimes(2);
    });

    it('never sends a write whose permission came just before the change', async () => {
      const { remote, titles, held } = await slowServer();
      const { app } = appOver(as(remote));
      const theirs = app.engine.store.create(view('Theirs', 'personal'), {
        requestId: 'r1',
      });
      const refused = expect(theirs).rejects.toMatchObject({
        name: 'AbortError',
      });

      held.resolve(CAPABILITIES);
      app.engine.forgetCaller();

      await refused;
      expect(await titles()).toEqual(['Mine', 'Ours']);
    });

    it('calls the question on its way off, and tells the store once', async () => {
      const { remote, signals, forgetCaller } = await slowServer();
      const { app } = appOver(as(remote));
      const asked = expect(app.ready()).rejects.toMatchObject({
        name: 'AbortError',
      });
      await nextTask();
      expect(signals).toHaveLength(1);

      app.engine.forgetCaller();

      await asked;
      expect(signals[0]?.aborted).toBe(true);
      expect(forgetCaller).toHaveBeenCalledTimes(1);
      // The next caller's own question is another.
      expect((await app.ready()).storeTier).toBe('remote');
      expect(signals[1]?.aborted).toBe(false);
    });

    it('tells the store before anything was asked of it', async () => {
      const { remote, capabilities, forgetCaller } = await slowServer();
      const { app } = appOver(as(remote));

      app.engine.forgetCaller();

      expect(forgetCaller).toHaveBeenCalledTimes(1);
      expect(capabilities).not.toHaveBeenCalled();
    });

    it('goes on for an engine disposed and used again', async () => {
      const capabilities = says();
      const { remote } = await server(capabilities);
      const { app } = appOver(as(remote));
      await app.ready();

      app.engine.dispose();
      app.engine.forgetCaller();

      expect((await app.ready()).storeTier).toBe('remote');
      expect(capabilities).toHaveBeenCalledTimes(2);
    });
  });

  it('asks a given store again that had none for the last caller', async () => {
    const capabilities = says().mockResolvedValueOnce({
      ...CAPABILITIES,
      available: false,
    });
    const { remote } = await server(capabilities);
    const { app } = appOver(remote);
    await expect(app.engine.store.list('orders')).rejects.toMatchObject({
      code: 'UNAVAILABLE',
    });

    app.engine.forgetCaller();

    expect((await app.engine.store.list('orders')).items).toHaveLength(2);
  });

  it('chooses again by auto: the browser for one caller, the server for the next', async () => {
    const capabilities = says().mockResolvedValueOnce({
      ...CAPABILITIES,
      available: false,
    });
    const { remote } = await server(capabilities);
    const { app } = appOver({ kind: 'auto', remote, ...browser().options });
    expect((await app.ready()).storeTier).toBe('local');
    expect(app.engine.store.local).toBe(true);

    app.engine.forgetCaller();

    // Which one it is for them is not known until it is asked.
    expect(app.engine.store.local).toBeUndefined();
    expect((await app.ready()).storeTier).toBe('remote');
    expect(app.engine.store.local).toBeUndefined();
  });

  it('keeps one browser store for the app, however many callers come', async () => {
    const { remote } = await server(says({ available: false }));
    const { options } = browser();
    const events = { addEventListener: vi.fn(), removeEventListener: vi.fn() };
    const { app } = appOver({ kind: 'auto', remote, ...options, events });
    await app.engine.store.create(view('Kept', 'personal'), {
      requestId: 'r1',
    });

    app.engine.forgetCaller();

    // Told apart by `callerKey`, as every browser store is.
    const { items } = await app.engine.store.list('orders');
    expect(items.map(item => item.title)).toEqual(['Kept']);
    expect(events.addEventListener).toHaveBeenCalledTimes(1);
    app.dispose();
    expect(events.removeEventListener).toHaveBeenCalledTimes(1);
  });

  it('keeps nothing in memory for the next caller', async () => {
    const { remote } = await server(says({ available: false }));
    const { app } = appOver({ kind: 'auto', remote, fallback: 'ephemeral' });
    await app.engine.store.create(view('Theirs', 'personal'), {
      requestId: 'r1',
    });
    expect((await app.engine.store.list('orders')).items).toHaveLength(1);

    app.engine.forgetCaller();

    expect((await app.engine.store.list('orders')).items).toEqual([]);
    expect((await app.ready()).storeTier).toBe('ephemeral');
  });
});

describe('custom remote without capabilities and callerKey namespace isolation', () => {
  it('uses a custom remote without capabilities() directly in auto mode without probing Wow URL', async () => {
    const { remote } = await server();
    const { app, fetch } = appOver({ kind: 'auto', remote });
    const ready = await app.ready();
    expect(ready.storeTier).toBe('remote');
    expect(ready.capabilities).toBeNull();
    expect(fetch).not.toHaveBeenCalled();
    expect((await app.engine.store.list('orders')).items).toHaveLength(2);
  });

  it('uses one that is this browser’s as a local store', async () => {
    const { remote } = await server(undefined, { local: true });
    const { app } = appOver(auto(remote));
    expect(await app.ready()).toMatchObject({ storeTier: 'local' });
  });

  it.each([
    [
      ' own ',
      '["t1","ada"]',
      `wow.views:own:${encodeURIComponent('["t1","ada"]')}`,
    ],
    ['own', undefined, 'wow.views:own'],
    [undefined, 'ada', 'wow.views:wow-app:ada'],
    ['own', 'ada ', 'wow.views:own:ada%20'],
    [undefined, 'ada\n', 'wow.views:wow-app:ada%0A'],
    ['a', 'b:c', 'wow.views:a:b%3Ac'],
    ['a:b', 'c', 'wow.views:a%3Ab:c'],
  ])(
    'keeps the views of namespace %j and callerKey %j under %s',
    async (namespace, callerKey, key) => {
      const { map, options } = browser();
      const app = createWowViewApp({
        fetcher: { fetch: vi.fn() } as unknown as WowViewAppOptions['fetcher'],
        ...(callerKey === undefined ? {} : { callerKey }),
        store: {
          kind: 'local',
          ...(namespace === undefined ? {} : { namespace }),
          ...options,
        },
      });
      apps.push(app);
      await app.engine.store.create(view('Mine', 'personal'), {
        requestId: 'r1',
      });
      expect([...map.keys()]).toEqual([key]);
    },
  );

  it('refuses an empty namespace or a blank callerKey', () => {
    expect(() =>
      createWowViewApp({
        fetcher: { fetch: vi.fn() } as unknown as WowViewAppOptions['fetcher'],
        callerKey: 'ada',
        store: { kind: 'local', namespace: ' ' },
      }),
    ).toThrow('non-empty namespace');
    expect(() =>
      createWowViewApp({
        fetcher: { fetch: vi.fn() } as unknown as WowViewAppOptions['fetcher'],
        callerKey: '   ',
        store: { kind: 'local', namespace: 'own' },
      }),
    ).toThrow('non-empty callerKey');
  });

  it('isolates local and auto-fallback stores by callerKey even when explicit namespace is provided, and omits callerKey on WowViewApp', async () => {
    const sharedStorage = browser();
    const makeApp = (
      callerKey: string,
      store: WowViewAppStoreOption,
    ): WowViewApp => {
      const app = createWowViewApp({
        fetcher: {
          fetch: vi.fn(() => Promise.resolve(answer(404))),
        } as unknown as WowViewAppOptions['fetcher'],
        callerKey,
        store,
        resources: [
          {
            definition: ordersDefinition(),
            source: { aggregate: vi.fn(), list: vi.fn() } as never,
          },
        ],
      });
      apps.push(app);
      return app;
    };

    // 1. Explicit local namespace + distinct callerKeys
    const localAlice = makeApp('alice', {
      kind: 'local',
      namespace: 'shared-ns',
      ...sharedStorage.options,
    });
    const localBob = makeApp('bob', {
      kind: 'local',
      namespace: 'shared-ns',
      ...sharedStorage.options,
    });
    expect('callerKey' in localAlice).toBe(false);
    await localAlice.engine.store.create(view('Alice Local', 'personal'), {
      requestId: 'a-1',
    });
    expect(
      (await localBob.engine.store.list('orders')).items.map(i => i.title),
    ).toEqual([]);

    // 2. Auto fallback to local with explicit namespace + distinct callerKeys
    const autoStorage = browser();
    const unavailableA = (await server(says({ available: false }))).remote;
    const unavailableB = (await server(says({ available: false }))).remote;
    const autoAlice = makeApp('alice', {
      kind: 'auto',
      remote: unavailableA,
      namespace: 'auto-ns',
      fallback: 'local',
      ...autoStorage.options,
    });
    const autoBob = makeApp('bob', {
      kind: 'auto',
      remote: unavailableB,
      namespace: 'auto-ns',
      fallback: 'local',
      ...autoStorage.options,
    });
    expect((await autoAlice.ready()).storeTier).toBe('local');
    expect((await autoBob.ready()).storeTier).toBe('local');
    await autoAlice.engine.store.create(view('Alice Auto', 'personal'), {
      requestId: 'a-2',
    });
    expect(
      (await autoBob.engine.store.list('orders')).items.map(i => i.title),
    ).toEqual([]);
  });
});
