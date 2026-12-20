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

import { afterEach, describe, expect, expectTypeOf, it, vi } from 'vitest';
import { Fetcher } from '@ahoo-wang/fetcher';
import {
  ViewStoreError,
  type ViewConfig,
  type ViewPermissions,
  type ViewScope,
} from '@ahoo-wang/wow-view-engine';
import {
  toViewPermissions,
  UNAVAILABLE_VIEW_STORE_CAPABILITIES,
  WowViewStore,
  type ViewStoreCapabilities,
} from '../src/index.js';
import {
  actingAs,
  BASE_URL,
  installFake,
  installGateway,
  SHARED_WRITER,
  SYSTEM_WRITER,
  WRITER_ROLES,
} from './support.js';
import { SYSTEM_TENANT_ID } from '../src/paths.js';

afterEach(() => {
  vi.unstubAllGlobals();
});

const SAMPLE_CONFIG = {
  kind: 'record',
  filter: { op: 'and', children: [] },
  sort: [],
  table: { columns: [{ field: 'id' }] },
  card: { title: 'id', fields: [] },
} as unknown as ViewConfig;

describe('WowViewStore.capabilities', () => {
  it('probes GET /view-store/capabilities across anonymous, member, shared-writer, and platform admin callers', async () => {
    installFake();

    const anonCaps = await new WowViewStore({
      fetcher: actingAs({}),
    }).capabilities();
    expectTypeOf(anonCaps).toEqualTypeOf<ViewStoreCapabilities>();
    expect(anonCaps).toEqual({
      available: true,
      audiences: {
        personal: { create: false, save: false, rename: false, delete: false },
        shared: { create: false, save: false, rename: false, delete: false },
        system: { edit: false },
      },
      changeAudience: false,
      preferences: { reorder: false, setDefault: false },
      datasetWording: { edit: false },
      limits: { maxPageSize: 100, maxViewConfigBytes: 240 * 1024 },
    });

    const memberCaps = await new WowViewStore({
      fetcher: actingAs({ user: 'alice', app: 'orders-console' }),
    }).capabilities();
    expect(memberCaps).toEqual({
      available: true,
      audiences: {
        personal: { create: true, save: true, rename: true, delete: true },
        shared: { create: false, save: false, rename: false, delete: false },
        system: { edit: false },
      },
      changeAudience: false,
      preferences: { reorder: true, setDefault: true },
      datasetWording: { edit: false },
      limits: { maxPageSize: 100, maxViewConfigBytes: 240 * 1024 },
    });

    const sharedCaps = await new WowViewStore({
      fetcher: actingAs({
        user: 'carol',
        app: 'orders-console',
        roles: [SHARED_WRITER],
      }),
    }).capabilities();
    expect(sharedCaps.audiences.shared).toEqual({
      create: true,
      save: true,
      rename: true,
      delete: true,
    });
    expect(sharedCaps.audiences.system).toEqual({ edit: false });
    expect(sharedCaps.changeAudience).toBe(true);
    expect(sharedCaps.datasetWording).toEqual({ edit: true });

    const systemOnlyCaps = await new WowViewStore({
      fetcher: actingAs({
        user: 'sys',
        tenant: SYSTEM_TENANT_ID,
        app: 'orders-console',
        roles: [SYSTEM_WRITER],
      }),
    }).capabilities();
    expect(systemOnlyCaps.audiences.shared.create).toBe(false);
    expect(systemOnlyCaps.audiences.system).toEqual({ edit: true });
    expect(systemOnlyCaps.changeAudience).toBe(false);

    const adminCaps = await new WowViewStore({
      fetcher: actingAs({
        user: 'admin',
        tenant: SYSTEM_TENANT_ID,
        app: 'orders-console',
        roles: [...WRITER_ROLES],
      }),
    }).capabilities();
    expect(adminCaps.audiences.personal.create).toBe(true);
    expect(adminCaps.audiences.shared.create).toBe(true);
    expect(adminCaps.audiences.system.edit).toBe(true);
    expect(adminCaps.changeAudience).toBe(true);
    expect(adminCaps.datasetWording.edit).toBe(true);
  });

  it('respects basePath when mounted behind a gateway prefix', async () => {
    const gateway = installGateway('/api/bff');
    const store = new WowViewStore({
      fetcher: actingAs({ user: 'alice', app: 'orders-console' }),
      basePath: '/api/bff',
    });
    const caps = await store.capabilities();
    expect(caps.available).toBe(true);
    expect(caps.audiences.personal.create).toBe(true);
    expect(gateway.paths).toContain('/api/bff/view-store/capabilities');
  });

  it('falls back to UNAVAILABLE_VIEW_STORE_CAPABILITIES on 404 and 501 without throwing', async () => {
    for (const status of [404, 501] as const) {
      vi.stubGlobal(
        'fetch',
        vi.fn(async () => new Response(null, { status })),
      );
      const store = new WowViewStore({
        fetcher: new Fetcher({ baseURL: BASE_URL }),
      });
      const caps = await store.capabilities();
      expect(caps).toEqual(UNAVAILABLE_VIEW_STORE_CAPABILITIES);
      expect(caps.available).toBe(false);
      expect(caps.audiences.personal.create).toBe(false);
      expect(caps.audiences.shared.create).toBe(false);
      expect(caps.audiences.system.edit).toBe(false);
      expect(caps.changeAudience).toBe(false);
      expect(caps.preferences).toEqual({ reorder: false, setDefault: false });
      expect(caps.datasetWording).toEqual({ edit: false });
      expect(caps.limits).toEqual({ maxPageSize: null, maxViewConfigBytes: 0 });
    }
  });

  it('falls back to UNAVAILABLE_VIEW_STORE_CAPABILITIES on 404/501 even when problem+json is returned', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn(
        async () =>
          new Response(
            JSON.stringify({
              type: 'about:blank',
              title: 'Not Found',
              status: 404,
              detail: 'No route GET /view-store/capabilities.',
            }),
            {
              status: 404,
              headers: { 'Content-Type': 'application/problem+json' },
            },
          ),
      ),
    );
    const store = new WowViewStore({
      fetcher: new Fetcher({ baseURL: BASE_URL }),
    });
    expect(await store.capabilities()).toEqual(
      UNAVAILABLE_VIEW_STORE_CAPABILITIES,
    );

    // Also covers a fetcher that returns non-ok Response directly (without throwing).
    const passthroughFetcher = new Fetcher({ baseURL: BASE_URL });
    vi.spyOn(passthroughFetcher, 'fetch')
      .mockResolvedValueOnce(new Response(null, { status: 404 }))
      .mockResolvedValueOnce(new Response(null, { status: 500 }));
    const passthroughStore = new WowViewStore({ fetcher: passthroughFetcher });
    expect(await passthroughStore.capabilities()).toEqual(
      UNAVAILABLE_VIEW_STORE_CAPABILITIES,
    );
    await expect(passthroughStore.capabilities()).rejects.toSatisfy(
      (err: unknown) =>
        err instanceof ViewStoreError && err.code === 'UNAVAILABLE',
    );
  });

  it('forwards AbortSignal and rejects non-object, non-boolean, or negative-limit payloads', async () => {
    installFake();
    const controller = new AbortController();
    const fetchSpy = vi.spyOn(globalThis, 'fetch');
    await new WowViewStore({
      fetcher: actingAs({ user: 'alice', app: 'orders-console' }),
    }).capabilities({ signal: controller.signal });
    expect(fetchSpy).toHaveBeenCalledTimes(1);

    for (const badBody of [
      'null',
      '[]',
      JSON.stringify({
        available: 'yes',
        audiences: {
          personal: { create: true, save: true, rename: true, delete: true },
          shared: { create: false, save: false, rename: false, delete: false },
          system: { edit: false },
        },
        changeAudience: false,
        preferences: { reorder: true, setDefault: true },
        datasetWording: { edit: false },
        limits: { maxPageSize: 100, maxViewConfigBytes: 1024 },
      }),
      JSON.stringify({
        available: true,
        audiences: {
          personal: { create: true, save: true, rename: true, delete: true },
          shared: { create: false, save: false, rename: false, delete: false },
          system: { edit: false },
        },
        changeAudience: false,
        preferences: { reorder: true, setDefault: true },
        datasetWording: { edit: false },
        limits: { maxPageSize: 100, maxViewConfigBytes: -1 },
      }),
    ]) {
      vi.stubGlobal(
        'fetch',
        vi.fn(
          async () =>
            new Response(badBody, {
              status: 200,
              headers: { 'Content-Type': 'application/json' },
            }),
        ),
      );
      const store = new WowViewStore({
        fetcher: new Fetcher({ baseURL: BASE_URL }),
      });
      await expect(store.capabilities()).rejects.toSatisfy(
        (err: unknown) =>
          err instanceof ViewStoreError && err.code === 'UNAVAILABLE',
      );
    }
  });

  it('throws ViewStoreError on 401, 403, 500, malformed JSON, invalid shape, or network errors', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn(
        async () =>
          new Response(
            JSON.stringify({
              type: 'urn:wow:error:wow.auth.unauthenticated',
              title: 'Authentication required',
              status: 401,
              code: 'wow.auth.unauthenticated',
            }),
            {
              status: 401,
              headers: { 'Content-Type': 'application/problem+json' },
            },
          ),
      ),
    );
    const store = new WowViewStore({
      fetcher: new Fetcher({ baseURL: BASE_URL }),
    });
    await expect(store.capabilities()).rejects.toMatchObject({
      code: 'FORBIDDEN',
    });

    vi.stubGlobal(
      'fetch',
      vi.fn(async () => new Response('not-json', { status: 200 })),
    );
    await expect(store.capabilities()).rejects.toSatisfy(
      (err: unknown) =>
        err instanceof ViewStoreError && err.code === 'UNAVAILABLE',
    );

    vi.stubGlobal(
      'fetch',
      vi.fn(
        async () =>
          new Response(JSON.stringify({ available: 'yes' }), {
            status: 200,
            headers: { 'Content-Type': 'application/json' },
          }),
      ),
    );
    await expect(store.capabilities()).rejects.toSatisfy(
      (err: unknown) =>
        err instanceof ViewStoreError && err.code === 'UNAVAILABLE',
    );

    vi.stubGlobal(
      'fetch',
      vi.fn(async () => new Response(null, { status: 503 })),
    );
    await expect(store.capabilities()).rejects.toMatchObject({
      code: 'UNAVAILABLE',
    });

    vi.stubGlobal(
      'fetch',
      vi.fn(async () => {
        throw new TypeError('Failed to fetch');
      }),
    );
    await expect(store.capabilities()).rejects.toMatchObject({
      code: 'UNAVAILABLE',
    });
  });

  it('handles unbounded null maxPageSize from server', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn(
        async () =>
          new Response(
            JSON.stringify({
              available: true,
              audiences: {
                personal: {
                  create: true,
                  save: true,
                  rename: true,
                  delete: true,
                },
                shared: {
                  create: false,
                  save: false,
                  rename: false,
                  delete: false,
                },
                system: { edit: false },
              },
              changeAudience: false,
              preferences: { reorder: true, setDefault: true },
              datasetWording: { edit: false },
              limits: { maxPageSize: null, maxViewConfigBytes: 128000 },
            }),
            {
              status: 200,
              headers: { 'Content-Type': 'application/json' },
            },
          ),
      ),
    );
    const store = new WowViewStore({
      fetcher: new Fetcher({ baseURL: BASE_URL }),
    });
    const caps = await store.capabilities();
    expect(caps.limits).toEqual({
      maxPageSize: null,
      maxViewConfigBytes: 128000,
    });
  });
});

describe('toViewPermissions and WowViewStore.permissionsFrom', () => {
  it('maps unavailable capabilities to strictly read-only ViewPermissions', () => {
    const perms = toViewPermissions(UNAVAILABLE_VIEW_STORE_CAPABILITIES);
    expectTypeOf(perms).toEqualTypeOf<ViewPermissions>();
    expect(perms.createPersonal).toBe(false);
    expect(perms.createShared).toBe(false);
    expect(perms.reorder).toBe(false);
    expect(perms.setDefault).toBe(false);
    expect(perms.editSystem).toBe(false);
    expect(perms.editDatasetWording).toBe(false);
    expect(perms.instance('v-1')).toEqual({
      save: false,
      rename: false,
      delete: false,
      changeAudience: false,
    });
  });

  it('maps capabilities 1:1 to ViewPermissions with scope-aware instance permissions', () => {
    const memberCaps: ViewStoreCapabilities = {
      available: true,
      audiences: {
        personal: { create: true, save: true, rename: true, delete: true },
        shared: { create: false, save: false, rename: false, delete: false },
        system: { edit: false },
      },
      changeAudience: false,
      preferences: { reorder: true, setDefault: true },
      datasetWording: { edit: false },
      limits: { maxPageSize: 100, maxViewConfigBytes: 245760 },
    };
    const scopes: Record<string, ViewScope> = {
      'v-personal': 'personal',
      'v-shared': 'shared',
      'v-system-stored': 'system',
    };
    const perms = toViewPermissions(memberCaps, id => scopes[id]);
    expect(perms.createPersonal).toBe(true);
    expect(perms.createShared).toBe(false);
    expect(perms.reorder).toBe(true);
    expect(perms.setDefault).toBe(true);
    expect(perms.editSystem).toBe(false);
    expect(perms.editDatasetWording).toBe(false);
    expect(perms.instance('v-personal')).toEqual({
      save: true,
      rename: true,
      delete: true,
      changeAudience: false,
    });
    expect(perms.instance('v-shared')).toEqual({
      save: false,
      rename: false,
      delete: false,
      changeAudience: false,
    });
    expect(perms.instance('v-system-stored')).toEqual({
      save: false,
      rename: false,
      delete: false,
      changeAudience: false,
    });
    expect(perms.instance('system:code')).toEqual({
      save: false,
      rename: false,
      delete: false,
      changeAudience: false,
    });
    // An id whose audience the store does not know is offered nothing.
    expect(perms.instance('v-unknown')).toEqual({
      save: false,
      rename: false,
      delete: false,
      changeAudience: false,
    });

    const systemAdminCaps: ViewStoreCapabilities = {
      ...memberCaps,
      audiences: {
        ...memberCaps.audiences,
        shared: { create: true, save: true, rename: true, delete: true },
        system: { edit: true },
      },
      changeAudience: true,
      datasetWording: { edit: true },
    };
    const adminPerms = toViewPermissions(systemAdminCaps, id => scopes[id]);
    expect(adminPerms.editSystem).toBe(true);
    expect(adminPerms.editDatasetWording).toBe(true);
    expect(adminPerms.instance('v-shared')).toEqual({
      save: true,
      rename: true,
      delete: true,
      changeAudience: true,
    });
    expect(adminPerms.instance('v-system-stored')).toEqual({
      save: true,
      rename: true,
      delete: true,
      changeAudience: false,
    });
    expect(adminPerms.instance('system:code')).toEqual({
      save: false,
      rename: false,
      delete: false,
      changeAudience: false,
    });
  });

  it('permissionsFrom uses the store’s remembered scopes after list/get', async () => {
    installFake();
    const writer = new WowViewStore({
      fetcher: actingAs({
        user: 'carol',
        app: 'orders-console',
        roles: [SHARED_WRITER],
      }),
    });
    const shared = await writer.create(
      {
        definitionId: 'orders',
        title: 'Shared',
        scope: 'shared',
        config: SAMPLE_CONFIG,
      },
      { requestId: 'req-shared-1' },
    );

    const member = new WowViewStore({
      fetcher: actingAs({ user: 'alice', app: 'orders-console' }),
    });
    const personal = await member.create(
      {
        definitionId: 'orders',
        title: 'Mine',
        scope: 'personal',
        config: SAMPLE_CONFIG,
      },
      { requestId: 'req-personal-1' },
    );
    await member.list('orders');

    const caps = await member.capabilities();
    const perms = member.permissionsFrom(caps);
    expect(perms.instance(personal.id)).toEqual({
      save: true,
      rename: true,
      delete: true,
      changeAudience: false,
    });
    expect(perms.instance(shared.id)).toEqual({
      save: false,
      rename: false,
      delete: false,
      changeAudience: false,
    });
    // The audiences it remembers answer a role resolver too (#9887).
    expect(member.scopeOf(personal.id)).toBe('personal');
    expect(member.scopeOf(shared.id)).toBe('shared');
    expect(member.scopeOf('never-seen')).toBeUndefined();
  });
});
