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
  defaultRecordConfig,
  emptyPreferences,
  localViewStore,
  MemoryViewStore,
  probeRemoteViewStoreCapabilities,
  systemInstanceId,
  viewPermissionsFromCapabilities,
  type ViewInstance,
  type ViewStoreCapabilitiesSnapshot,
} from '../src/index.js';
import { permissionsForRolePreset } from '../src/runtime/viewStoreCapabilities.js';
import { dashboardConfig, ordersDefinition } from './fixtures.js';

function fakeStorage() {
  const map = new Map<string, string>();
  return {
    map,
    storage: () => ({
      getItem: (key: string) => map.get(key) ?? null,
      setItem: (key: string, value: string) => {
        map.set(key, value);
      },
    }),
  };
}

function sampleInstance(id: string, title: string): ViewInstance {
  const def = ordersDefinition();
  return {
    id,
    definitionId: def.id,
    title,
    scope: 'personal',
    revision: '1',
    config: defaultRecordConfig(def),
  };
}

describe('MemoryViewStore (Tier 0)', () => {
  it('stores views purely in memory with optional initial instances', async () => {
    const instances = [sampleInstance('v-seed', 'Seed View')];
    const store = new MemoryViewStore({ instances });
    const listed = await store.list(ordersDefinition().id);
    expect(listed.items.map(item => item.id)).toEqual(['v-seed']);

    const created = await store.create(
      {
        definitionId: ordersDefinition().id,
        title: 'Ad hoc',
        scope: 'personal',
        config: defaultRecordConfig(ordersDefinition()),
      },
      { requestId: 'req-1' },
    );
    expect(created.title).toBe('Ad hoc');
    expect((await store.get(created.id)).title).toBe('Ad hoc');
  });
});

describe('localViewStore (Tier 1)', () => {
  it('persists views under namespace, seeds only when empty, and supports exportBundle/importBundle', async () => {
    const backing = fakeStorage();
    const instances = [sampleInstance('v-1', 'Default Orders')];
    const storeA = localViewStore('retail-app', {
      instances,
      storage: backing.storage,
      events: null,
    });

    const initial = await storeA.list(ordersDefinition().id);
    expect(initial.items.map(i => i.id)).toEqual(['v-1']);

    const saved = await storeA.create(
      {
        definitionId: ordersDefinition().id,
        title: 'High Value',
        scope: 'shared',
        config: defaultRecordConfig(ordersDefinition()),
      },
      { requestId: 'req-create' },
    );
    expect(backing.map.size).toBe(1);

    // A second store on the same namespace reads persisted state instead of re-seeding
    const storeB = localViewStore('retail-app', {
      instances: [sampleInstance('v-other', 'Should Not Overwrite')],
      storage: backing.storage,
      events: null,
    });
    const reloaded = await storeB.list(ordersDefinition().id);
    expect(reloaded.items.map(i => i.id)).toContain(saved.id);
    expect(reloaded.items.map(i => i.id)).not.toContain('v-other');

    // Portable exportBundle -> importBundle into another namespace
    const json = storeB.exportBundle();
    const parsed = JSON.parse(json) as {
      format: string;
      namespace: string;
      instances: ViewInstance[];
    };
    expect(parsed.format).toBe('wow-view-bundle/1');
    expect(parsed.namespace).toBe('retail-app');
    expect(parsed.instances.length).toBeGreaterThanOrEqual(2);

    const backing2 = fakeStorage();
    const storeC = localViewStore('retail-app-copy', {
      storage: backing2.storage,
      events: null,
    });
    const mergeResult = storeC.importBundle(json, { mode: 'merge' });
    expect(mergeResult.imported).toBe(parsed.instances.length);
    const copied = await storeC.list(ordersDefinition().id);
    expect(copied.items.map(i => i.title)).toContain('High Value');

    // Re-importing same bundle in merge mode skips existing ids
    const secondMerge = storeC.importBundle(json, { mode: 'merge' });
    expect(secondMerge.skipped).toBe(parsed.instances.length);

    // Replace mode replaces cleanly
    const replaceResult = storeC.importBundle(json, { mode: 'replace' });
    expect(replaceResult.replaced).toBe(true);
    expect(replaceResult.imported).toBe(parsed.instances.length);
  });

  it('merges the views of two browsers with none skipped', async () => {
    const def = ordersDefinition();
    const browsers = ['Mine', 'Theirs'].map(title => ({
      title,
      store: localViewStore('retail-app', {
        storage: fakeStorage().storage,
        events: null,
      }),
    }));
    // Each saves a view, and a board that shows it.
    for (const { title, store } of browsers) {
      const shown = await store.create(
        {
          definitionId: def.id,
          title,
          scope: 'personal',
          config: defaultRecordConfig(def),
        },
        { requestId: `save-${title}` },
      );
      await store.create(
        {
          definitionId: 'overview',
          title: `Board of ${title}`,
          scope: 'personal',
          config: dashboardConfig({
            panels: [
              {
                id: 'panel',
                kind: 'view',
                instanceId: shown.id,
                bindings: [],
                layout: { x: 0, y: 0, w: 6, h: 4 },
              },
            ],
          }),
        },
        { requestId: `board-${title}` },
      );
    }
    const [mine, theirs] = browsers.map(({ store }) => store);

    expect(mine.importBundle(theirs.exportBundle())).toEqual({
      imported: 2,
      skipped: 0,
      replaced: false,
    });
    // An imported board shows the view it came with, not one held here.
    const boards = (await mine.list('overview')).items;
    const shows = boards.map(async ({ id, title }) => {
      const { config } = await mine.get(id);
      if (config.kind !== 'dashboard') throw new Error(config.kind);
      const [panel] = config.panels;
      if (panel.kind !== 'view' || !('instanceId' in panel))
        throw new Error(panel.kind);
      return [title, (await mine.get(panel.instanceId!)).title];
    });
    expect(await Promise.all(shows)).toEqual([
      ['Board of Mine', 'Mine'],
      ['Board of Theirs', 'Theirs'],
    ]);
    expect((await mine.list(def.id)).items.map(item => item.title)).toEqual([
      'Mine',
      'Theirs',
    ]);
  });

  it('rejects malformed bundles', async () => {
    const backing = fakeStorage();
    const portable = localViewStore('portable-ns', {
      storage: backing.storage,
      events: null,
    });
    expect(() => portable.importBundle('not-json')).toThrow();
    expect(() =>
      portable.importBundle(JSON.stringify({ format: 'wrong/99' })),
    ).toThrow(/bundle/i);

    const def = ordersDefinition();
    const validInstance = {
      id: 'v-1',
      definitionId: def.id,
      title: 'Valid',
      scope: 'personal',
      revision: '0',
      config: defaultRecordConfig(def),
    };
    const bundleOf = (
      instances: unknown[],
      preferences: Record<string, unknown> = {},
    ) =>
      JSON.stringify({
        format: 'wow-view-bundle/1',
        namespace: 'portable-ns',
        exportedAt: new Date().toISOString(),
        instances,
        preferences,
      });

    // Item 1 (#9930): non-count revision, unknown config kind, blank title,
    // invalid scope, reserved system: id on personal view, bad preferences revision.
    expect(() =>
      portable.importBundle(
        bundleOf([{ ...validInstance, revision: 'not-a-count' }]),
      ),
    ).toThrow();
    expect(() =>
      portable.importBundle(
        bundleOf([{ ...validInstance, config: { kind: 'bogus' } }]),
      ),
    ).toThrow();
    expect(() =>
      portable.importBundle(bundleOf([{ ...validInstance, title: '   ' }])),
    ).toThrow();
    expect(() =>
      portable.importBundle(bundleOf([{ ...validInstance, scope: 'other' }])),
    ).toThrow();
    expect(() =>
      portable.importBundle(
        bundleOf([{ ...validInstance, id: 'system:orders:all' }]),
      ),
    ).toThrow();
    expect(() =>
      portable.importBundle(
        bundleOf([validInstance], {
          [def.id]: {
            order: [],
            defaultInstanceId: null,
            revision: 'bad-rev',
          },
        }),
      ),
    ).toThrow();
    expect(() =>
      portable.importBundle(
        bundleOf([
          { ...validInstance, scope: 'system', id: '..', revision: 'sys-1' },
        ]),
      ),
    ).toThrow();
    expect(() =>
      portable.importBundle(
        JSON.stringify({
          format: 'wow-view-bundle/1',
          namespace: 'portable-ns',
          exportedAt: new Date().toISOString(),
          instances: [validInstance],
          preferences: [],
        }),
      ),
    ).toThrow(/preferences must be an object/i);
    expect(() =>
      portable.importBundle(
        bundleOf([validInstance], {
          [def.id]: {
            order: [123],
            defaultInstanceId: null,
            revision: '0',
          },
        }),
      ),
    ).toThrow(/preferences are malformed/i);
    expect(() =>
      portable.importBundle(
        bundleOf([validInstance], {
          [def.id]: {
            order: [],
            defaultInstanceId: null,
            revision: '0',
            autoRun: 'yes',
          },
        }),
      ),
    ).toThrow(/preferences are malformed/i);
    expect(() =>
      portable.importBundle(
        bundleOf([validInstance], {
          [def.id]: {
            order: [],
            defaultInstanceId: null,
            revision: '0',
            lastTabs: { a: 1 },
          },
        }),
      ),
    ).toThrow(/preferences are malformed/i);
    expect(() =>
      portable.importBundle(
        bundleOf([validInstance], {
          '   ': {
            order: [],
            defaultInstanceId: null,
            revision: '0',
          },
        }),
      ),
    ).toThrow();
    // Valid system view with an opaque revision imports cleanly into an isolated store.
    const sysBacking = fakeStorage();
    const sysStore = localViewStore('sys-import', {
      storage: sysBacking.storage,
      events: null,
    });
    expect(
      sysStore.importBundle(
        bundleOf(
          [
            {
              ...validInstance,
              id: systemInstanceId(def.id, 'all'),
              scope: 'system',
              revision: 'sys-hash-1',
            },
          ],
          {
            [def.id]: {
              order: [],
              defaultInstanceId: null,
              revision: '0',
              autoRun: true,
              lastTabs: { board1: 'tab1' },
            },
          },
        ),
      ),
    ).toEqual({ imported: 1, skipped: 0, replaced: false });
    sysStore.dispose();
    // Legacy exported bundles with duplicate/blank order entries, blank defaultInstanceId,
    // or empty/blank lastTabs import cleanly without failing the whole views bundle.
    const legacyBacking = fakeStorage();
    const legacyStore = localViewStore('legacy-import', {
      storage: legacyBacking.storage,
      events: null,
    });
    expect(
      legacyStore.importBundle(
        bundleOf([validInstance], {
          [def.id]: {
            order: ['v1', ' ', 'v2', 'v1'],
            defaultInstanceId: ' ',
            revision: '1',
            lastTabs: { ' ': 'tab1', b1: ' ' },
          },
        }),
      ),
    ).toEqual({ imported: 1, skipped: 0, replaced: false });
    expect(await legacyStore.getPreferences(def.id)).toEqual({
      order: ['v1', 'v2'],
      defaultInstanceId: null,
      revision: '1',
    });
    legacyStore.dispose();
    // Nothing malformed was written to storage.
    expect(backing.map.get('wow.views:portable-ns')).toBeUndefined();
  });

  it('delegates CRUD/preferences operations and rejects malformed namespaces or bundles', async () => {
    expect(() => localViewStore('   ')).toThrow(/namespace/i);
    const backing = fakeStorage();
    const def = ordersDefinition();
    const store = localViewStore('ops-crud', {
      storage: backing.storage,
      events: null,
    });
    const created = await store.create(
      {
        definitionId: def.id,
        title: 'First',
        scope: 'personal',
        config: defaultRecordConfig(def),
      },
      { requestId: 'r1' },
    );
    expect((await store.get(created.id)).title).toBe('First');
    const saved = await store.save(
      created.id,
      defaultRecordConfig(def),
      created.revision,
      { requestId: 'r2' },
    );
    const renamed = await store.rename(saved.id, 'Second', saved.revision, {
      requestId: 'r3',
    });
    expect(renamed.title).toBe('Second');
    const shared = await store.changeAudience!(
      renamed.id,
      'shared',
      renamed.revision,
      { requestId: 'r4' },
    );
    expect(shared.scope).toBe('shared');
    const prefs = await store.getPreferences(def.id);
    expect(prefs.order).toEqual([]);
    const nextPrefs = await store.setPreferences(
      def.id,
      { ...emptyPreferences(), order: [shared.id], revision: prefs.revision },
      { requestId: 'r5' },
    );
    expect(nextPrefs.order).toEqual([shared.id]);
    await store.delete(shared.id, shared.revision, { requestId: 'r6' });
    expect((await store.list(def.id)).items).toHaveLength(0);

    expect(() => store.importBundle('[]')).toThrow(/expected a JSON object/);
    expect(() =>
      store.importBundle(
        JSON.stringify({ format: 'wow-view-bundle/1', instances: 'bad' }),
      ),
    ).toThrow(/instances must be an array/);
    expect(() =>
      store.importBundle(
        JSON.stringify({ format: 'wow-view-bundle/1', instances: [{}] }),
      ),
    ).toThrow(/malformed/);
    store.dispose();
  });

  it('maps ViewStoreCapabilitiesSnapshot and ViewRolePreset to ViewPermissions and probes remote capabilities', async () => {
    const full: ViewStoreCapabilitiesSnapshot = {
      available: true,
      audiences: {
        personal: { create: true, save: true, rename: true, delete: false },
        shared: { create: true, save: false, rename: false, delete: false },
        system: { edit: true },
      },
      changeAudience: true,
      preferences: { reorder: true, setDefault: false },
      datasetWording: { edit: true },
      limits: { maxPageSize: 100, maxViewConfigBytes: 65536 },
    };

    const unavailable = viewPermissionsFromCapabilities({
      ...full,
      available: false,
    });
    expect(unavailable.createPersonal).toBe(false);
    expect(unavailable.instance('v1').save).toBe(false);

    const scopes = new Map<string, 'personal' | 'shared' | 'system'>([
      ['p1', 'personal'],
      ['s1', 'shared'],
      ['sys1', 'system'],
    ]);
    const perms = viewPermissionsFromCapabilities(full, id => scopes.get(id));
    expect(perms.createPersonal).toBe(true);
    expect(perms.setDefault).toBe(false);
    expect(perms.editSystem).toBe(true);
    expect(perms.editDatasetWording).toBe(true);
    expect(perms.instance(systemInstanceId('orders', 'all')).save).toBe(false);
    expect(perms.instance('p1')).toEqual({
      save: true,
      rename: true,
      delete: false,
      changeAudience: true,
    });
    expect(perms.instance('s1')).toEqual({
      save: false,
      rename: false,
      delete: false,
      changeAudience: true,
    });
    expect(perms.instance('sys1')).toEqual({
      save: true,
      rename: true,
      delete: true,
      changeAudience: false,
    });
    expect(perms.instance('unknown')).toEqual({
      save: true,
      rename: true,
      delete: true,
      changeAudience: true,
    });

    const viewer = permissionsForRolePreset('viewer');
    expect(viewer.createPersonal).toBe(false);
    const analyst = permissionsForRolePreset('analyst');
    expect(analyst.createShared).toBe(true);
    expect(analyst.editSystem).toBe(false);
    expect(analyst.instance('v1').save).toBe(true);
    expect(analyst.instance(systemInstanceId('orders', 'all')).save).toBe(
      false,
    );
    const admin = permissionsForRolePreset('admin');
    expect(admin.editSystem).toBe(true);
    expect(admin.editDatasetWording).toBe(true);
    expect(admin.instance('v1').save).toBe(true);
    expect(admin.instance(systemInstanceId('orders', 'all')).save).toBe(false);

    const okFetcher = {
      fetch: vi.fn(async () => ({
        ok: true,
        status: 200,
        json: async () => full,
      })),
    };
    expect(await probeRemoteViewStoreCapabilities(okFetcher, '/api/')).toEqual(
      full,
    );
    expect(okFetcher.fetch).toHaveBeenCalledWith(
      '/api/view-store/capabilities',
      expect.objectContaining({ method: 'GET' }),
    );

    const notImpl = {
      fetch: vi.fn(async () => ({
        ok: false,
        status: 501,
        json: async () => ({}),
      })),
    };
    expect(
      (await probeRemoteViewStoreCapabilities(notImpl, undefined)).available,
    ).toBe(false);

    const serverErr = {
      fetch: vi.fn(async () => ({
        ok: false,
        status: 500,
        json: async () => ({}),
      })),
    };
    await expect(
      probeRemoteViewStoreCapabilities(serverErr, undefined),
    ).rejects.toMatchObject({ name: 'ViewStoreError', code: 'UNAVAILABLE' });
    const refused = {
      fetch: vi.fn(async () => ({
        ok: false,
        status: 403,
        json: async () => ({}),
      })),
    };
    await expect(
      probeRemoteViewStoreCapabilities(refused, undefined),
    ).rejects.toMatchObject({ code: 'FORBIDDEN' });

    const malformed = {
      fetch: vi.fn(async () => ({
        ok: true,
        status: 200,
        json: async () => ({ unexpected: true }),
      })),
    };
    await expect(
      probeRemoteViewStoreCapabilities(malformed, undefined),
    ).rejects.toMatchObject({ name: 'ViewStoreError', code: 'UNAVAILABLE' });

    const throwing404 = {
      fetch: vi.fn(async () => {
        throw Object.assign(new Error('Not Found'), {
          exchange: { response: new Response('', { status: 404 }) },
        });
      }),
    };
    expect(
      (await probeRemoteViewStoreCapabilities(throwing404, undefined))
        .available,
    ).toBe(false);
  });

  it('omits exchange objects and bearer credentials from thrown capabilities error causes', async () => {
    const secret = 'Bearer top-secret-token-value';
    const exchangeError = Object.assign(new Error('HTTP 401 Unauthorized'), {
      exchange: {
        request: {
          url: '/view-store/capabilities',
          headers: { Authorization: secret },
        },
        response: new Response(JSON.stringify({ detail: 'Unauthorized' }), {
          status: 401,
          headers: { 'content-type': 'application/problem+json' },
        }),
      },
    });
    const fetcher = {
      fetch: vi.fn(async () => {
        throw exchangeError;
      }),
    };
    const caught = await probeRemoteViewStoreCapabilities(
      fetcher,
      undefined,
    ).catch((err: unknown) => err);
    expect(caught).toMatchObject({ name: 'ViewStoreError', code: 'FORBIDDEN' });
    const cause = (caught as Error & { cause?: unknown }).cause;
    expect(cause).not.toBe(exchangeError);
    expect(
      JSON.stringify({ message: (caught as Error).message, cause }),
    ).not.toContain(secret);
    expect(
      typeof cause === 'object' && cause !== null && 'exchange' in cause,
    ).toBe(false);
  });

  it('leaves out a cause that holds the request at any depth, and keeps one that holds none', async () => {
    const causeOf = async (failure: unknown, onRead = false) => {
      const fail = () => Promise.reject(failure);
      const caught = await probeRemoteViewStoreCapabilities(
        {
          fetch: onRead
            ? async () => ({ ok: true, status: 200, json: fail })
            : fail,
        },
        undefined,
      ).catch((error: unknown) => error);
      expect(caught).toMatchObject({ code: 'UNAVAILABLE' });
      return (caught as Error & { cause?: unknown }).cause;
    };
    const request = { headers: { Authorization: 'Bearer top-secret' } };
    const sent = Object.assign(new Error('sent'), { request });
    const wrapped = Object.assign(new Error('retried'), {
      cause: Object.assign(new TypeError('failed'), { cause: sent }),
    });
    expect(await causeOf(wrapped)).toBeUndefined();
    expect(await causeOf(Object.assign(new Error('x'), request))).toBe(
      undefined,
    );
    expect(await causeOf(wrapped, true)).toBeUndefined();
    // AggregateError.errors and transport metadata keys (config, options, attributes, response)
    const AggregateCtor = (
      globalThis as unknown as {
        AggregateError: new (errors: unknown[], message: string) => Error;
      }
    ).AggregateError;
    const agg = new AggregateCtor([sent], 'all endpoints failed');
    const nestedAgg = Object.assign(new Error('outer'), { cause: agg });
    expect(await causeOf(agg)).toBeUndefined();
    expect(await causeOf(nestedAgg)).toBeUndefined();
    expect(
      await causeOf(Object.assign(new Error('axios'), { config: request })),
    ).toBeUndefined();
    expect(
      await causeOf(Object.assign(new Error('ky'), { options: request })),
    ).toBeUndefined();
    expect(
      await causeOf(
        Object.assign(new Error('attr'), {
          attributes: new Map([['authorization', 'Bearer top-secret']]),
        }),
      ),
    ).toBeUndefined();
    expect(
      await causeOf(
        Object.assign(new Error('resp'), { response: { config: request } }),
      ),
    ).toBeUndefined();

    const offline = new TypeError('Failed to fetch');
    expect(await causeOf(offline)).toBe(offline);
    const garbled = new SyntaxError('Unexpected token');
    expect(await causeOf(garbled, true)).toBe(garbled);
    // One that is its own cause is read once.
    const circular = new Error('again') as Error & { cause?: unknown };
    circular.cause = circular;
    expect(await causeOf(circular)).toBe(circular);
  });
});
