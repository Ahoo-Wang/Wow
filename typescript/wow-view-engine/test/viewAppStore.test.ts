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

import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  ephemeralViewStore,
  ViewStoreError,
  type CapabilityAwareViewStore,
  type ViewStore,
  type ViewStoreCapabilitiesSnapshot,
} from '../src/index.js';
import {
  createWowViewApp,
  type WowViewApp,
  type WowViewAppOptions,
  type WowViewAppStoreOption,
} from '../src/ui/index.js';
import { ordersDefinition, recordConfig } from './fixtures.js';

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
  capabilities?: () => Promise<ViewStoreCapabilitiesSnapshot>,
  more: Partial<ViewStore> = {},
) {
  const backing = ephemeralViewStore();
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
    const { remote } = await server();
    const { map, options } = browser();
    const { app } = appOver({ kind: 'auto', remote, ...options }, probe);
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

  it('is the browser’s, and nothing is asked, where no remote is given', async () => {
    const { app, fetch } = appOver('auto');
    expect(await app.ready()).toEqual({
      storeTier: 'local',
      capabilities: null,
      datasets: [],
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
