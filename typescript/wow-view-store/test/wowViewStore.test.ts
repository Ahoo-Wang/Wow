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
 * The V10 `WowViewStore` over the in-memory stand-in for the V10 service:
 * the requests it sends and the edges the conformance suite does not reach
 * — a view another tab moved, a write whose read back fails, a service that
 * answers nothing, or nothing it knows. The real service holds the same
 * behaviour in `typescript/integration-test/test/view-store/`.
 */

import { describe, expect, it, vi } from 'vitest';
import { Fetcher } from '@ahoo-wang/fetcher';
import {
  DevelopmentCallerHeaders,
  Stage,
  WowHeaders,
  WowRequestError,
} from '@ahoo-wang/wow-client';
import { developmentCaller } from '@ahoo-wang/wow-client/testing';
import {
  emptyDashboardConfig,
  isViewWriteError,
  type ReadFreshness,
  type ViewConfig,
  ViewEngine,
  type ViewPermissions,
  type ViewResource,
  type WriteOptions,
} from '@ahoo-wang/wow-view-engine';
import {
  WowViewStore,
  WowViewStoreErrorCodes,
  type WowViewStoreOptions,
} from '../src/index.js';
import { SYSTEM_TENANT_ID } from '../src/paths.js';
import { Remembered } from '../src/remembered.js';
import { SHARED_SCOPE, SYSTEM_SCOPE } from '../src/wire.js';
import { clientOptions } from '../src/wowViewStore.js';
import { listAll } from './conformance/wowViewStoreService.js';
import { problem } from './support/fakeViewStore.js';
import {
  actingAs,
  BASE_URL,
  installFake,
  installGateway,
  refusedAt,
  WRITER_ROLES,
  type Caller,
} from './support.js';

// Both writer roles: the system writer counts in `(platform)` alone.
const ALICE: Caller = {
  user: 'alice',
  tenant: SYSTEM_TENANT_ID,
  roles: WRITER_ROLES,
  app: 'console',
};

const config = {
  kind: 'record',
  pageSize: 20,
} as unknown as ViewConfig;

function storeOf(caller: Caller = ALICE): WowViewStore {
  return new WowViewStore({ fetcher: actingAs(caller) });
}

function write(requestId = `r-${crypto.randomUUID()}`): WriteOptions {
  return { requestId };
}

async function failedWrite(write: Promise<unknown>) {
  const error = await write.catch((thrown: unknown) => thrown);
  if (!isViewWriteError(error)) throw new Error(`no failed write: ${error}`);
  return error;
}

/** A board not saved yet, and the request ids of the creates sent for it. */
function boardUnsaved(fake: ReturnType<typeof installFake>) {
  const definition = { id: 'boards', title: 'Boards', kind: 'dashboard' };
  const engine = new ViewEngine({
    resources: [{ definition } as ViewResource],
    store: storeOf(),
  });
  const board = engine.create('boards', {
    title: 'Mine',
    audience: 'personal',
    config: emptyDashboardConfig(),
  });
  const creates = () =>
    fake.requests
      .filter(({ path }) => path.endsWith('/create-view'))
      .map(({ headers }) => headers.get(WowHeaders.REQUEST_ID));
  return { engine, board, creates };
}

function personal(store: WowViewStore, title = 'Mine') {
  return store.create(
    { definitionId: 'orders', title, scope: 'personal', config },
    write(),
  );
}

describe('the V10 WowViewStore', () => {
  it('sends the request id, the expected version and the scope it acts in', async () => {
    const fake = installFake();
    const store = storeOf();
    const made = await store.create(
      { definitionId: 'orders', title: 'Ours', scope: 'shared', config },
      write('create-1'),
    );
    await store.rename(made.id, 'Ours, renamed', made.revision, write('r-2'));

    const [create, rename] = fake.requests.filter(
      request => request.method === 'POST',
    );
    expect(create).toMatchObject({
      path: '/view-store/view/create-view',
      body: { definitionId: 'orders', title: 'Ours', config },
    });
    expect(create.headers.get(WowHeaders.REQUEST_ID)).toBe('create-1');
    expect(create.headers.get(WowHeaders.SCOPE)).toBe('owner="(shared)"');
    expect(rename).toMatchObject({
      path: `/view-store/view/${made.id}/rename-view`,
      body: { title: 'Ours, renamed' },
    });
    expect(rename.headers.get('If-Match')).toBe('"1"');
    expect(rename.headers.get(WowHeaders.SCOPE)).toBe('owner="(shared)"');
  });

  it('waits for the saga that moves a view to its new owner', async () => {
    const fake = installFake();
    const store = storeOf();
    const made = await personal(store);
    const shared = await store.changeAudience(
      made.id,
      'shared',
      made.revision,
      write(),
    );
    expect(shared).toMatchObject({ scope: 'shared', revision: '3' });
    const share = fake.requests.find(request =>
      request.path.endsWith('/share-view'),
    )!;
    expect(share.headers.get(WowHeaders.WAIT)).toBe(
      'handled(view-store/ViewAudienceSaga.onAudienceChanged) > snapshot(view-store)',
    );
    expect(share.headers.has(WowHeaders.SCOPE)).toBe(false);
  });

  // The entry exports neither scope (#7022 row 15): they are the store's
  // own, as the owner ids are.
  it('acts as the reserved owners by their scopes', () => {
    expect(SHARED_SCOPE).toEqual({ ownerId: '(shared)' });
    expect(SYSTEM_SCOPE).toEqual({
      tenantId: '(platform)',
      ownerId: '(system)',
    });
    expect(WowViewStoreErrorCodes.INVALID).toBe('view-store.invalid');
  });

  // #7022 row 14: the options are wow-client's, as every Wow client's are,
  // so a gateway's prefix goes into basePath rather than into the fetcher.
  it('sends every request under the base path its options give', async () => {
    const gateway = installGateway('/views-api');
    const behind = (): WowViewStore =>
      new WowViewStore({ fetcher: actingAs(ALICE), basePath: '/views-api' });
    const store = behind();
    const made = await personal(store);
    const renamed = await store.rename(
      made.id,
      'Renamed',
      made.revision,
      write(),
    );
    expect(renamed.title).toBe('Renamed');
    expect((await store.list('orders')).items.map(item => item.id)).toEqual([
      made.id,
    ]);
    // A store that has not seen the view finds it by the read by id.
    expect((await behind().get(made.id)).title).toBe('Renamed');
    const preferences = await store.getPreferences('orders');
    await store.setPreferences(
      'orders',
      { ...preferences, defaultInstanceId: made.id },
      write(),
    );
    expect(gateway.paths.length).toBeGreaterThan(5);
    for (const path of gateway.paths)
      expect(path).toMatch(/^\/views-api\/view-store\//);
  });

  it('hands the generated clients the fetcher, base path and default wait, and none of its own options', () => {
    const fetcher = actingAs(ALICE);
    const options: WowViewStoreOptions = {
      fetcher,
      basePath: '/views-api',
      defaultWaitMs: 90_000,
      spaceHeader: 'CoSec-Space-Id',
      pageSize: 10,
      permissions: (): ViewPermissions => ({
        createPersonal: true,
        createShared: true,
        reorder: true,
        setDefault: true,
        instance: () => ({ save: true, rename: true, delete: true }),
      }),
    };
    expect(clientOptions(options)).toEqual({
      fetcher,
      basePath: '/views-api',
      defaultWaitMs: 90_000,
      spaceHeader: 'CoSec-Space-Id',
    });
    expect(clientOptions({ fetcher })).toEqual({ fetcher });
  });

  it('keeps the permissions a host gives, and none it does not', () => {
    const permissions = (): ViewPermissions => ({
      createPersonal: true,
      createShared: false,
      reorder: true,
      setDefault: true,
      instance: () => ({ save: true, rename: true, delete: true }),
    });
    expect(
      new WowViewStore({ fetcher: actingAs(ALICE), permissions }).permissions,
    ).toBe(permissions);
    expect(storeOf().permissions).toBeUndefined();
  });

  describe('the list', () => {
    it('reads a definition with more views than a page across pages, system, shared, then personal, each oldest first', async () => {
      let clock = 0;
      const fake = installFake({ now: () => ++clock });
      const store = storeOf();
      const made = { system: [], shared: [], personal: [] } as Record<
        'system' | 'shared' | 'personal',
        string[]
      >;
      // Interleaved, so neither audience is listed by when it was written.
      for (let i = 0; i < 102; i++)
        for (const scope of ['personal', 'shared'] as const)
          made[scope].push(
            (
              await store.create(
                {
                  definitionId: 'orders',
                  title: `${scope} ${i}`,
                  scope,
                  config,
                },
                write(),
              )
            ).id,
          );
      for (let i = 0; i < 2; i++)
        made.system.push(
          (
            await store.create(
              {
                definitionId: 'orders',
                title: `system ${i}`,
                scope: 'system',
                config,
              },
              write(),
            )
          ).id,
        );
      fake.requests.length = 0;

      const pages: string[][] = [];
      const scopes: string[][] = [];
      let cursor: string | null = null;
      do {
        const page = await store.list('orders', { cursor });
        pages.push(page.items.map(({ id }) => id));
        scopes.push([...new Set(page.items.map(({ scope }) => scope))]);
        cursor = page.nextCursor;
      } while (cursor !== null);

      // A page reads on into the next audience while it has room.
      expect(pages.map(page => page.length)).toEqual([100, 100, 6]);
      expect(scopes).toEqual([
        ['system', 'shared'],
        ['shared', 'personal'],
        ['personal'],
      ]);
      expect(pages.flat()).toEqual([
        ...made.system,
        ...made.shared,
        ...made.personal,
      ]);
      // Each audience is read by the snapshot model's cursor, asking for
      // what the page has room for.
      const queries = fake.requests.filter(request =>
        request.path.endsWith('/snapshot/query'),
      );
      expect(queries.map(({ body }) => body)).toMatchObject(
        [98, 100, 96, 100].map(size => ({ kind: 'cursor', size })),
      );
      expect(
        queries.map(request => request.headers.get(WowHeaders.SCOPE)),
      ).toEqual(['owner="(shared)"', 'owner="(shared)"', null, null]);
    });

    it.each(['behind', 'rebuilding'])(
      'lists the shared and personal views of a definition without a system view while the snapshots are %s',
      async freshness => {
        const fake = installFake();
        const store = storeOf();
        const ours = await store.create(
          { definitionId: 'orders', title: 'Ours', scope: 'shared', config },
          write(),
        );
        const mine = await personal(store);
        const systemViews: unknown[] = [];
        vi.stubGlobal(
          'fetch',
          vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
            const response = await fake.fetch(input, init);
            const { pathname } = new URL(String(input));
            if (pathname === '/view-store/system-views')
              systemViews.push([
                response.status,
                await response.clone().json(),
              ]);
            const headers = new Headers(response.headers);
            headers.set(WowHeaders.FRESHNESS, freshness);
            return new Response(await response.text(), {
              status: response.status,
              headers,
            });
          }),
        );

        const listed = await store.list('orders');
        expect(systemViews).toEqual([[200, { views: [] }]]);
        expect(listed.items.map(({ id, scope }) => [id, scope])).toEqual([
          [ours.id, 'shared'],
          [mine.id, 'personal'],
        ]);
        expect(listed.nextCursor).toBeNull();
      },
    );

    it.each(['current', 'rebuilding', 'behind', 'unknown'] as const)(
      'propagates Wow-Freshness (%s) on list and get',
      async freshness => {
        const fake = installFake();
        const store = storeOf();
        const ours = await store.create(
          { definitionId: 'orders', title: 'Ours', scope: 'shared', config },
          write(),
        );
        vi.stubGlobal(
          'fetch',
          vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
            const response = await fake.fetch(input, init);
            const headers = new Headers(response.headers);
            headers.set(WowHeaders.FRESHNESS, freshness);
            return new Response(await response.text(), {
              status: response.status,
              headers,
            });
          }),
        );

        const listSeen: string[] = [];
        await store.list('orders', {
          onFreshness: reported => listSeen.push(reported),
        });
        expect(listSeen).toEqual([freshness]);

        const getSeen: string[] = [];
        await store.get(ours.id, {
          onFreshness: reported => getSeen.push(reported),
        });
        expect(getSeen).toEqual([freshness]);
      },
    );

    it('merges worst freshness across list reads (behind > rebuilding > unknown > current) and defaults absent header to unknown', async () => {
      const fake = installFake();
      const store = storeOf();
      await store.create(
        { definitionId: 'orders', title: 'Ours', scope: 'shared', config },
        write(),
      );
      await personal(store);

      const perPath: Record<string, string | null> = {
        '/view-store/system-views': 'rebuilding',
        shared: 'behind',
        personal: 'current',
      };
      vi.stubGlobal(
        'fetch',
        vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
          const response = await fake.fetch(input, init);
          const { pathname } = new URL(String(input));
          const reqHeaders = new Headers(init?.headers);
          const key =
            pathname === '/view-store/system-views'
              ? pathname
              : reqHeaders.get(WowHeaders.SCOPE)
                ? 'shared'
                : 'personal';
          const headers = new Headers(response.headers);
          const value = perPath[key];
          if (value === null) headers.delete(WowHeaders.FRESHNESS);
          else headers.set(WowHeaders.FRESHNESS, value);
          return new Response(await response.text(), {
            status: response.status,
            headers,
          });
        }),
      );

      const merged: string[] = [];
      await store.list('orders', { onFreshness: f => merged.push(f) });
      expect(merged).toEqual(['behind']);

      // Absent header on all routes surfaces as unknown.
      perPath['/view-store/system-views'] = null;
      perPath.shared = null;
      perPath.personal = null;
      const absent: string[] = [];
      await store.list('orders', { onFreshness: f => absent.push(f) });
      expect(absent).toEqual(['unknown']);
    });

    it('refuses a malformed cursor as INVALID, before asking the service', async () => {
      const fake = installFake();
      const store = storeOf();
      for (const cursor of [
        'not a cursor',
        btoa(JSON.stringify({ audience: 'elsewhere', cursor: null })),
        btoa('{"audience":'),
      ])
        await expect(store.list('orders', { cursor })).rejects.toMatchObject({
          code: 'INVALID',
        });
      expect(fake.requests).toEqual([]);
    });

    it('aborts with UNAVAILABLE if a snapshot list cursor does not advance (#9889)', async () => {
      const fake = installFake();
      const real = fake.fetch;
      vi.stubGlobal(
        'fetch',
        vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
          if (String(input).endsWith('/snapshot/query')) {
            return new Response(
              JSON.stringify({ list: [], nextCursor: 'same-cursor' }),
              { headers: { 'Content-Type': 'application/json' } },
            );
          }
          return real(input, init);
        }),
      );
      await expect(storeOf().list('orders')).rejects.toMatchObject({
        name: 'ViewStoreError',
        code: 'UNAVAILABLE',
      });
    });
  });

  describe('a view by id', () => {
    it('is one read wherever it is, sent as the caller', async () => {
      const fake = installFake({
        systemViews: [
          {
            id: 'configured-1',
            definitionId: 'orders',
            title: 'Configured',
            config: { kind: 'record' },
          },
        ],
      });
      const store = storeOf();
      const mine = await personal(store);
      const ours = await store.create(
        { definitionId: 'orders', title: 'Ours', scope: 'shared', config },
        write(),
      );
      const everyone = await store.create(
        { definitionId: 'orders', title: 'Everyone', scope: 'system', config },
        write(),
      );
      for (const [view, scope] of [
        [mine, 'personal'],
        [ours, 'shared'],
        [everyone, 'system'],
      ] as const) {
        fake.requests.length = 0;
        expect(await storeOf().get(view.id)).toEqual({ ...view, scope });
        expect(fake.requests).toHaveLength(1);
        expect(fake.requests[0]).toMatchObject({
          method: 'GET',
          path: `/view-store/views/${view.id}`,
        });
        expect(fake.requests[0]!.headers.has(WowHeaders.SCOPE)).toBe(false);
      }
      const configured = await storeOf().get('configured-1');
      expect(configured).toMatchObject({
        scope: 'system',
        title: 'Configured',
      });
      expect(configured).not.toHaveProperty('stored');
    });

    it('is NOT_FOUND for none, and for a view the host declares in code without asking', async () => {
      const fake = installFake();
      await expect(storeOf().get('missing')).rejects.toMatchObject({
        code: 'NOT_FOUND',
        detail: { code: WowViewStoreErrorCodes.NOT_FOUND },
      });
      fake.requests.length = 0;
      await expect(storeOf().get('system:orders.all')).rejects.toMatchObject({
        code: 'NOT_FOUND',
      });
      expect(fake.requests).toEqual([]);
    });

    it('is NOT_FOUND for an id a path cannot carry, a link’s `..` or nothing at all, which it never sends (#6889)', async () => {
      const fake = installFake();
      // `GET /view-store/views/..` is `/view-store/` once the URL is
      // resolved, and `…/views/` names no route: a 404 without a code, which
      // reads as a service without a view store.
      for (const id of ['..', '.', ''])
        await expect(storeOf().get(id)).rejects.toMatchObject({
          code: 'NOT_FOUND',
        });
      expect(fake.requests).toEqual([]);
    });

    it('is written from where the read found it', async () => {
      const fake = installFake();
      const made = await storeOf().create(
        { definitionId: 'orders', title: 'Ours', scope: 'shared', config },
        write(),
      );
      fake.requests.length = 0;
      await storeOf().rename(made.id, 'Renamed', made.revision, write());
      const [read, rename] = fake.requests;
      expect(read).toMatchObject({ path: `/view-store/views/${made.id}` });
      expect(rename!.headers.get(WowHeaders.SCOPE)).toBe('owner="(shared)"');
    });

    it('is no shared view of the platform to a caller naming the system views, as the service answers (#7511)', async () => {
      const fake = installFake();
      const made = await storeOf().create(
        { definitionId: 'orders', title: 'Ours', scope: 'shared', config },
        write(),
      );
      const read = await fake.fetch(`${BASE_URL}view-store/views/${made.id}`, {
        headers: {
          [DevelopmentCallerHeaders.USER]: 'bob',
          [DevelopmentCallerHeaders.TENANT]: 'acme',
          [DevelopmentCallerHeaders.APP]: 'console',
          [WowHeaders.SCOPE]: `tenant="${SYSTEM_TENANT_ID}", owner="(system)"`,
        },
      });
      expect(read.status).toBe(404);
      expect(await read.json()).toMatchObject({
        code: WowViewStoreErrorCodes.NOT_FOUND,
      });
    });

    it('is no shared view to a development caller acting as a reserved owner, and a stored system view in its system form', async () => {
      const fake = installFake();
      const shared = await storeOf().create(
        { definitionId: 'orders', title: 'Ours', scope: 'shared', config },
        write(),
      );
      const asOwner = (owner: string) => ({
        [DevelopmentCallerHeaders.USER]: 'bob',
        [DevelopmentCallerHeaders.TENANT]: SYSTEM_TENANT_ID,
        [DevelopmentCallerHeaders.OWNER]: owner,
        [DevelopmentCallerHeaders.APP]: 'console',
      });
      for (const owner of ['(system)', '(x)']) {
        const read = await fake.fetch(
          `${BASE_URL}view-store/views/${shared.id}`,
          { headers: asOwner(owner) },
        );
        expect(read.status).toBe(404);
      }
      const stored = await storeOf().create(
        { definitionId: 'orders', title: 'Everyone', scope: 'system', config },
        write(),
      );
      const read = await fake.fetch(
        `${BASE_URL}view-store/views/${stored.id}`,
        {
          headers: {
            ...asOwner('bob'),
            [WowHeaders.SCOPE]: `tenant="${SYSTEM_TENANT_ID}", owner="(system)"`,
          },
        },
      );
      expect(await read.json()).toMatchObject({
        id: stored.id,
        scope: 'system',
        source: 'stored',
      });
    });
  });

  describe('a view another tab moved', () => {
    it('is written where it went', async () => {
      installFake();
      const mine = storeOf();
      const other = storeOf();
      const made = await personal(mine);
      await listAll(mine, 'orders');
      const shared = await other.changeAudience(
        made.id,
        'shared',
        made.revision,
        write(),
      );

      const renamed = await mine.rename(
        made.id,
        'Renamed',
        shared.revision,
        write(),
      );
      expect(renamed).toMatchObject({ scope: 'shared', title: 'Renamed' });
    });

    it('conflicts when it moves to where it already went, at a stale revision', async () => {
      installFake();
      const mine = storeOf();
      const made = await personal(mine);
      await storeOf().changeAudience(made.id, 'shared', made.revision, write());
      await expect(
        mine.changeAudience(made.id, 'shared', made.revision, write()),
      ).rejects.toMatchObject({
        code: 'CONFLICT',
        instance: { id: made.id, scope: 'shared' },
      });
    });

    it('still fails as CONFLICT without instance when the follow-up read after a version conflict fails', async () => {
      const fake = installFake();
      const mine = storeOf();
      const made = await personal(mine);
      await storeOf().rename(made.id, 'Other', made.revision, write());
      const real = fake.fetch;
      vi.stubGlobal(
        'fetch',
        vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
          const method = (init?.method ?? 'GET').toUpperCase();
          if (method === 'GET') {
            return problem(503, undefined, 'The view cannot be read now.');
          }
          return real(input, init);
        }),
      );

      const failure = await mine
        .rename(made.id, 'Mine', made.revision, write())
        .catch((error: unknown) => error);
      expect(failure).toMatchObject({
        name: 'ViewStoreError',
        code: 'CONFLICT',
        instance: undefined,
      });
    });
  });

  describe('the answer of a landed write', () => {
    it('is the view as it is when the read back of its version fails', async () => {
      const fake = installFake();
      const store = storeOf();
      const made = await personal(store);
      fake.failNext(/\/state$/, () =>
        problem(503, 'wow.storage.unavailable', 'Later.'),
      );
      const saved = await store.save(
        made.id,
        { ...config, pageSize: 5 } as ViewConfig,
        made.revision,
        write(),
      );
      expect(saved).toMatchObject({ revision: '2', config: { pageSize: 5 } });
    });

    it('is the view as it is when the result names no version', async () => {
      const fake = installFake();
      const store = storeOf();
      const made = await personal(store);
      const real = fake.fetch;
      // The rename lands, answered without a version.
      vi.stubGlobal(
        'fetch',
        vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
          const response = await real(input, init);
          if (!String(input).endsWith('/rename-view')) return response;
          const body = (await response.json()) as Record<string, unknown>;
          return new Response(JSON.stringify({ ...body, version: null }), {
            headers: { 'Content-Type': 'application/json' },
          });
        }),
      );
      const renamed = await store.rename(
        made.id,
        'Renamed',
        made.revision,
        write(),
      );
      expect(renamed).toMatchObject({ title: 'Renamed', revision: '2' });
    });

    it.each([
      [400, { code: 'Request.Invalid' }],
      [401, { code: 'wow.auth.unauthenticated' }],
      [403, { code: 'BLOCKED' }],
      [404, { code: 'view-store.not-found', retry: 'none' }],
      [429, { code: 'wow.request.rate-limited', retry: 'new-request' }],
    ])(
      'is unknown, never a refusal, when both reads back are answered %i %j (#10541)',
      async (status, members) => {
        const fake = installFake();
        const { engine, board, creates } = boardUnsaved(fake);
        const answer = () => Response.json(members, { status });
        fake.failNext(/\/state$/, answer);
        fake.failNext(/\/view-store\/views\//, answer);
        const unread = await failedWrite(engine.save(board));
        expect(fake.requests).toHaveLength(3);
        expect(unread.state).toMatchObject({
          kind: 'unknown',
          issue: { code: 'view.write.unavailable.server' },
        });

        // It landed: a refusal of the retry at admission does not end it.
        const refusal = refusedAt(Stage.ACCEPTED, 'wow.auth.forbidden');
        fake.failNext(/create-view$/, () =>
          Response.json(refusal, { status: 403 }),
        );
        const refused = await failedWrite(engine.retryWrite(unread.handle));
        expect(refused.state.kind).toBe('unknown');

        // Answered as the duplicate it is: one view, under one request id.
        await engine.retryWrite(unread.handle);
        expect(creates()).toHaveLength(3);
        expect(new Set(creates()).size).toBe(1);
        expect((await storeOf().list('boards')).items).toHaveLength(1);
      },
    );

    it('stays unknown when reading back a landed write hits a WowRequestError (#11178)', async () => {
      const fake = installFake();
      const { engine, board, creates } = boardUnsaved(fake);
      const real = fake.fetch;
      let poisoned = false;
      vi.stubGlobal(
        'fetch',
        vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
          const response = await real(input, init);
          if (poisoned || !String(input).endsWith('/create-view'))
            return response;
          poisoned = true;
          const body = (await response.json()) as {
            ref: { id: string; [key: string]: unknown };
            [key: string]: unknown;
          };
          return new Response(
            JSON.stringify({ ...body, ref: { ...body.ref, id: '\ud800' } }),
            { headers: { 'Content-Type': 'application/json' } },
          );
        }),
      );

      const unread = await failedWrite(engine.save(board));
      expect(unread.state.kind).toBe('unknown');
      expect(unread.state).not.toHaveProperty('issue');

      await engine.retryWrite(unread.handle);
      expect(creates()).toHaveLength(2);
      expect(new Set(creates()).size).toBe(1);
      expect((await storeOf().list('boards')).items).toHaveLength(1);

      // Direct store call verifies the exact ViewStoreError fields from readLanded.
      poisoned = false;
      const direct = await storeOf()
        .create(
          { definitionId: 'orders', title: 'Mine', scope: 'personal', config },
          write(),
        )
        .catch((thrown: unknown) => thrown);
      expect(direct).toMatchObject({
        name: 'ViewStoreError',
        code: 'UNAVAILABLE',
      });
      const cause = (direct as { cause: unknown }).cause;
      expect(cause).toBeInstanceOf(WowRequestError);
      expect((direct as { message: string }).message).toBe(
        (cause as WowRequestError).message,
      );
      expect((direct as { undecided?: boolean }).undecided).toBeUndefined();
      expect((direct as { reachable?: boolean }).reachable).toBeUndefined();
    });
  });

  describe('pre-send request refusals (#11178)', () => {
    it.each<[string, () => Promise<unknown>]>([
      [
        'a bad requestId',
        () =>
          storeOf().create(
            {
              definitionId: 'orders',
              title: 'Mine',
              scope: 'personal',
              config,
            },
            write(' r-1'),
          ),
      ],
      ['a lone-surrogate view id', () => storeOf().get('\ud800')],
      [
        'a non-serializable bigint in config',
        () =>
          storeOf().create(
            {
              definitionId: 'orders',
              title: 'Mine',
              scope: 'personal',
              config: {
                kind: 'record',
                pageSize: 1n,
              } as unknown as ViewConfig,
            },
            write(),
          ),
      ],
      [
        'a bad spaceHeader',
        () =>
          new WowViewStore({
            fetcher: actingAs(ALICE),
            spaceHeader: 'bad header',
          }).list('orders'),
      ],
    ])(
      'maps %s to INVALID and undecided without sending a request',
      async (_label, run) => {
        const fake = installFake();
        const error = await run().catch((thrown: unknown) => thrown);
        expect(fake.requests).toEqual([]);
        expect(error).toMatchObject({
          name: 'ViewStoreError',
          code: 'INVALID',
          undecided: true,
        });
        const cause = (error as { cause: unknown }).cause;
        expect(cause).toBeInstanceOf(WowRequestError);
        expect((error as { message: string }).message).toBe(
          (cause as WowRequestError).message,
        );
        expect((error as { reachable?: boolean }).reachable).toBeUndefined();
      },
    );

    it('rejects a save with view.write.invalid when newRequestId produces a bad id, letting the next save succeed', async () => {
      const fake = installFake();
      const definition = { id: 'boards', title: 'Boards', kind: 'dashboard' };
      const ids = [' r-1', 'r-2'];
      const engine = new ViewEngine({
        resources: [{ definition } as ViewResource],
        store: storeOf(),
        newRequestId: () => ids.shift()!,
      });
      const board = engine.create('boards', {
        title: 'Mine',
        audience: 'personal',
        config: emptyDashboardConfig(),
      });

      const rejected = await failedWrite(engine.save(board));
      expect(rejected.state).toMatchObject({
        kind: 'rejected',
        issue: { code: 'view.write.invalid' },
      });
      expect(fake.requests).toEqual([]);

      await engine.save(board);
      const creates = fake.requests.filter(({ path }) =>
        path.endsWith('/create-view'),
      );
      expect(creates).toHaveLength(1);
      expect(creates[0].headers.get(WowHeaders.REQUEST_ID)).toBe('r-2');
      expect((await storeOf().list('boards')).items).toHaveLength(1);
    });
  });

  describe('stored system views', () => {
    it('conflict at a revision the store never saw', async () => {
      installFake();
      const store = storeOf();
      const made = await store.create(
        { definitionId: 'orders', title: 'Sys', scope: 'system', config },
        write(),
      );
      await expect(
        storeOf().rename(made.id, 'Other', 'not-its-hash', write()),
      ).rejects.toMatchObject({ code: 'CONFLICT', instance: made });
    });

    it('conflict when a saved view of the same id shadows one since read', async () => {
      installFake({
        systemViews: [
          {
            id: 'shadowed',
            definitionId: 'orders',
            title: 'Shadowed',
            config: { kind: 'record' },
          },
        ],
      });
      const store = storeOf();
      await listAll(store, 'orders');
      await actingAs(ALICE).fetch('/view-store/view/shadowed/create-view', {
        method: 'POST',
        body: { definitionId: 'orders', title: 'Mine', config },
      });
      await expect(
        store.rename('shadowed', 'Other', 'not-its-hash', write()),
      ).rejects.toMatchObject({
        code: 'CONFLICT',
        instance: { id: 'shadowed', scope: 'personal' },
      });
    });

    it('are refused at a revision that is not one of this store as INVALID: malformed, not stale', async () => {
      installFake();
      const store = storeOf();
      const made = await personal(store);
      await expect(
        store.rename(made.id, 'Other', 'stale', write()),
      ).rejects.toMatchObject({ code: 'INVALID' });
    });
  });

  describe('preferences', () => {
    it('conflict at a stale revision, carrying the ones stored', async () => {
      installFake();
      const store = storeOf();
      const stored = await store.setPreferences(
        'orders',
        { order: ['a'], defaultInstanceId: null, revision: '0' },
        write(),
      );
      await expect(
        storeOf().setPreferences(
          'orders',
          { order: ['b'], defaultInstanceId: null, revision: '0' },
          write(),
        ),
      ).rejects.toMatchObject({ code: 'CONFLICT', preferences: stored });
    });

    it('are read back when the result names no version', async () => {
      const fake = installFake();
      const real = fake.fetch;
      vi.stubGlobal(
        'fetch',
        vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
          const response = await real(input, init);
          if (!String(input).endsWith('/set-view-preferences')) return response;
          const body = (await response.json()) as Record<string, unknown>;
          return new Response(JSON.stringify({ ...body, version: null }), {
            headers: { 'Content-Type': 'application/json' },
          });
        }),
      );
      expect(
        await storeOf().setPreferences(
          'orders',
          { order: ['a'], defaultInstanceId: null, revision: '0' },
          write(),
        ),
      ).toMatchObject({ order: ['a'], revision: '1' });
    });

    it('pass a refusal other than a conflict on', async () => {
      installFake();
      await expect(
        storeOf({ ...ALICE, app: undefined }).setPreferences(
          'orders',
          { order: [], defaultInstanceId: null, revision: '0' },
          write(),
        ),
      ).rejects.toMatchObject({
        code: 'INVALID',
        detail: { code: WowViewStoreErrorCodes.APP_REQUIRED },
      });
    });
  });

  describe('a service', () => {
    it('without a view store is UNSUPPORTED, not a missing view', async () => {
      installFake();
      const store = new WowViewStore({
        fetcher: new Fetcher({ baseURL: `${BASE_URL}elsewhere/` }),
      });
      for (const refused of [
        () => store.list('orders'),
        () => store.get('v1'),
        () => store.getPreferences('orders'),
        () =>
          store.create(
            {
              definitionId: 'orders',
              title: 'Mine',
              scope: 'personal',
              config,
            },
            write(),
          ),
      ])
        await expect(refused()).rejects.toMatchObject({ code: 'UNSUPPORTED' });
    });

    it('that cannot be reached is UNAVAILABLE, and not reachable', async () => {
      installFake();
      const store = storeOf();
      const made = await personal(store);
      vi.stubGlobal(
        'fetch',
        vi.fn(async () => {
          throw new TypeError('Failed to fetch');
        }),
      );
      const listRefused = await store
        .list('orders')
        .catch((error: unknown) => error);
      expect(listRefused).toMatchObject({
        code: 'UNAVAILABLE',
        message: expect.stringContaining('could not be reached'),
      });
      expect(listRefused).not.toHaveProperty('reachable');

      const saveRefused = await store
        .save(made.id, config, made.revision, write())
        .catch((error: unknown) => error);
      expect(saveRefused).toMatchObject({
        code: 'UNAVAILABLE',
        detail: { code: 'wow.command.unknown' },
      });
      expect(saveRefused).not.toHaveProperty('reachable');
    });

    it('that fails on its side is UNAVAILABLE and reachable', async () => {
      const fake = installFake();
      fake.failNext(/snapshot\/query$/, () =>
        problem(503, 'wow.storage.unavailable', 'The store is down.'),
      );
      await expect(storeOf().list('orders')).rejects.toMatchObject({
        code: 'UNAVAILABLE',
        reachable: true,
        detail: { code: 'wow.storage.unavailable' },
      });
    });

    it('that answers what is not JSON is UNAVAILABLE and reachable', async () => {
      const fake = installFake();
      fake.failNext(
        /system-views$/,
        () => new Response('<html>Sign in</html>'),
      );
      await expect(storeOf().list('orders')).rejects.toMatchObject({
        code: 'UNAVAILABLE',
        reachable: true,
      });
    });
  });
});

describe('the V10 WowViewStore, a write’s revision and retry, and its list', () => {
  it.each([
    [400, 'Request.Invalid'],
    [403, 'BLOCKED'],
    [404, 'NOT_FOUND'],
    [409, 'CONFLICT'],
    // Refused at admission, before the service looks the request id up.
    [400, 'wow.command.invalid'],
    [403, 'wow.auth.forbidden'],
  ])(
    'has the engine keep a lost create under its request id when its retry is answered %i %s, by a gateway or at admission (#10541, #10749)',
    async (status, code) => {
      const fake = installFake();
      const { engine, board, creates } = boardUnsaved(fake);
      // The first create lands, and its answer is lost.
      const { fetch } = globalThis;
      vi.stubGlobal('fetch', async (...asked: Parameters<typeof fetch>) => {
        const answer = await fetch(...asked);
        if (creates().length > 1) return answer;
        throw new TypeError('Failed to fetch');
      });
      const lost = await failedWrite(engine.save(board));
      expect(lost.state.kind).toBe('unknown');

      const answer = code.startsWith('wow.')
        ? refusedAt(Stage.ACCEPTED, code)
        : { code };
      fake.failNext(/create-view$/, () => Response.json(answer, { status }));
      const refused = await failedWrite(engine.retryWrite(lost.handle));
      expect(refused.state.kind).toBe('unknown');

      await engine.retryWrite(lost.handle);
      expect(creates()).toHaveLength(3);
      expect(new Set(creates()).size).toBe(1);
      expect((await storeOf().list('boards')).items).toHaveLength(1);
    },
  );

  it.each([
    [429, 'wow.command.busy'],
    [429, 'TOO_MANY_REQUESTS'],
    [503, 'wow.node.closing'],
    [503, 'wow.storage.unavailable'],
  ])(
    'has the engine take a refusal at admission for the end of a create answered %i %s, which committed nothing (#10749)',
    async (status, code) => {
      const fake = installFake();
      const { engine, board } = boardUnsaved(fake);
      const answerNext = (status: number, members: object) =>
        fake.failNext(/create-view$/, () => Response.json(members, { status }));
      answerNext(status, { code });
      const busy = await failedWrite(engine.save(board));
      expect(busy.state.kind).toBe('unknown');

      answerNext(403, refusedAt(Stage.ACCEPTED, 'wow.auth.forbidden'));
      const refused = await failedWrite(engine.retryWrite(busy.handle));
      expect(refused.state).toMatchObject({
        kind: 'rejected',
        issue: { code: 'view.write.forbidden' },
      });
    },
  );

  it.each([
    ['refusal of a retry, a 403 too', 403, 'wow.aggregate.forbidden'],
    ['failure of a retry, a 500', 500, 'wow.command.failed'],
  ])(
    'has the engine take the service’s own %s, for the end of a lost create (#10749)',
    async (_what, status, code) => {
      const fake = installFake();
      const { engine, board } = boardUnsaved(fake);
      fake.failNext(/create-view$/, () => {
        throw new TypeError('Failed to fetch');
      });
      const lost = await failedWrite(engine.save(board));
      expect(lost.state.kind).toBe('unknown');

      const settled = refusedAt(Stage.COMMITTED, code);
      fake.failNext(/create-view$/, () => Response.json(settled, { status }));
      const refused = await failedWrite(engine.retryWrite(lost.handle));
      expect(refused.state.kind).toBe('rejected');
    },
  );

  /** The reads beside a write, each with what is sent before it. */
  const BESIDE: [
    string,
    (store: WowViewStore, id: string) => Promise<unknown>,
    string[],
  ][] = [
    [
      'where the view is',
      (_store, id) => storeOf().rename(id, 'Other', '1', write()),
      [],
    ],
    [
      'where the view went, after a refusal',
      (store, id) => store.rename(id, 'Other', '1', write()),
      ['rename-view'],
    ],
    [
      'the view a move was refused for, as it is there already',
      (store, id) => store.changeAudience!(id, 'shared', '1', write()),
      ['share-view'],
    ],
  ];
  /** How a read fails, and what the reader is told of it. */
  const READS: [string, () => Response, object][] = [
    [
      'is lost',
      () => {
        throw new TypeError('Failed to fetch');
      },
      { cause: expect.any(Error) },
    ],
    [
      'is answered a sign-in page',
      () => new Response('<html>Sign in</html>'),
      { reachable: true, cause: expect.any(SyntaxError) },
    ],
    [
      'is refused for now',
      () => problem(503, 'wow.storage.unavailable', 'Later.'),
      { reachable: true, detail: { code: 'wow.storage.unavailable' } },
    ],
  ];

  it.each(
    BESIDE.flatMap(([what, act, sent]) =>
      READS.map(
        ([how, answer, told]) => [what, how, act, sent, answer, told] as const,
      ),
    ),
  )(
    'leaves no write open whose read of %s %s: it committed nothing (#10749)',
    async (_what, _how, act, sent, answer, told) => {
      const fake = installFake();
      const store = storeOf();
      const made = await store.create(
        { definitionId: 'orders', title: 'Ours', scope: 'shared', config },
        write(),
      );
      const before = fake.requests.length;
      const refusal = refusedAt(Stage.ACCEPTED, 'wow.auth.forbidden');
      for (const command of sent)
        fake.failNext(new RegExp(`${command}$`), () =>
          Response.json(refusal, { status: 403 }),
        );
      fake.failNext(/\/view-store\/views\//, answer);
      await expect(act(store, made.id)).rejects.toMatchObject({
        code: 'UNAVAILABLE',
        undecided: true,
        ...told,
      });
      expect(
        fake.requests
          .slice(before)
          .map(({ path }) => path.split('/').pop())
          .filter(name => name !== made.id),
      ).toEqual(sent);
    },
  );

  it.each(BESIDE.filter(([, , sent]) => sent.length > 0))(
    'says that the service settled a write whose read of %s is lost (#10749)',
    async (_what, act, [command]) => {
      const fake = installFake();
      const store = storeOf();
      const made = await store.create(
        { definitionId: 'orders', title: 'Ours', scope: 'shared', config },
        write(),
      );
      const refusal = refusedAt(Stage.COMMITTED, 'wow.aggregate.forbidden');
      fake.failNext(new RegExp(`${command}$`), () =>
        Response.json(refusal, { status: 403 }),
      );
      fake.failNext(/\/view-store\/views\//, () => {
        throw new TypeError('Failed to fetch');
      });
      await expect(act(store, made.id)).rejects.toMatchObject({
        code: 'UNAVAILABLE',
        undecided: false,
      });
    },
  );

  it.each<[string, () => Response, object, boolean | undefined]>([
    [
      'refused at admission',
      () =>
        Response.json(refusedAt(Stage.ACCEPTED, 'wow.auth.forbidden'), {
          status: 403,
        }),
      { code: 'FORBIDDEN' },
      undefined,
    ],
    [
      'answered by a closing node',
      () => problem(503, 'wow.node.closing', 'Closing.'),
      { code: 'UNAVAILABLE' },
      false,
    ],
    [
      'lost',
      () => {
        throw new TypeError('Failed to fetch');
      },
      { code: 'UNAVAILABLE' },
      undefined,
    ],
    [
      'rejected by a handler after commit',
      () =>
        Response.json(refusedAt(Stage.HANDLED, 'view-store.invalid'), {
          status: 400,
        }),
      { code: 'UNAVAILABLE', reachable: true },
      undefined,
    ],
    [
      'rejected by a derived command',
      () => {
        const refused = refusedAt(Stage.COMMITTED, 'wow.auth.forbidden');
        return Response.json(
          {
            ...refused,
            result: { ...refused.result, correlationId: 'command-0' },
          },
          { status: 403 },
        );
      },
      { code: 'UNAVAILABLE', reachable: true },
      undefined,
    ],
    [
      'refused at a later stage',
      () =>
        Response.json(refusedAt('settled' as Stage, 'view-store.invalid'), {
          status: 400,
        }),
      { code: 'UNAVAILABLE', reachable: true },
      undefined,
    ],
  ])(
    'keeps what settled a write when it is sent on to where the view is now, and %s there (#10749)',
    async (_what, answer, error, undecided) => {
      const fake = installFake();
      const store = storeOf();
      const made = await personal(store);
      // Another tab shares it; the write goes to the owner it had, then to where it is.
      await storeOf().changeAudience!(
        made.id,
        'shared',
        made.revision,
        write(),
      );
      const gone = refusedAt(Stage.COMMITTED, 'wow.aggregate.not-found');
      fake.failNext(/rename-view$/, () => Response.json(gone, { status: 404 }));
      fake.failNext(/rename-view$/, answer);
      const refused = await store
        .rename(made.id, 'Other', made.revision, write())
        .catch((thrown: unknown) => thrown);
      expect(refused).toMatchObject(error);
      expect((refused as { undecided?: boolean }).undecided).toBe(undecided);
    },
  );

  it('says that a share the service had settled met another’s change (#10749)', async () => {
    const fake = installFake();
    const store = storeOf();
    const made = await personal(store);
    await storeOf().changeAudience!(made.id, 'shared', made.revision, write());
    const gone = refusedAt(Stage.COMMITTED, 'wow.aggregate.not-found');
    fake.failNext(/share-view$/, () => Response.json(gone, { status: 404 }));
    fake.failNext(/share-view$/, () =>
      problem(401, 'wow.auth.unauthenticated', 'Signed out.'),
    );
    const refused = await store.changeAudience!(
      made.id,
      'shared',
      made.revision,
      write(),
    ).catch((thrown: unknown) => thrown);
    expect(refused).toMatchObject({
      code: 'CONFLICT',
      message: expect.stringContaining('has moved on from revision'),
    });
    expect(refused).not.toHaveProperty('undecided');
  });

  it('takes no share for another’s that a lost attempt may have made, until an answer settles it (#10749)', async () => {
    const fake = installFake();
    const store = storeOf();
    const made = await personal(store);
    const context = write();
    const share = () =>
      store.changeAudience!(made.id, 'shared', made.revision, context);
    // It lands, and its answer is lost; the retry is refused at admission, there and where the view is now.
    const { fetch } = globalThis;
    vi.stubGlobal('fetch', async (...asked: Parameters<typeof fetch>) => {
      const answer = await fetch(...asked);
      if (!String(asked[0]).endsWith('/share-view')) return answer;
      vi.stubGlobal('fetch', fetch);
      throw new TypeError('Failed to fetch');
    });
    await expect(share()).rejects.toMatchObject({ code: 'UNAVAILABLE' });
    for (let sent = 0; sent < 2; sent += 1)
      fake.failNext(/share-view$/, () =>
        problem(401, 'wow.auth.unauthenticated', 'Signed out.'),
      );
    // In the refusal's own words, which are what the reader can act on.
    await expect(share()).rejects.toMatchObject({
      code: 'CONFLICT',
      message: expect.stringContaining('Signed out.'),
      detail: { code: 'wow.auth.unauthenticated' },
      undecided: true,
      instance: expect.objectContaining({ id: made.id, scope: 'shared' }),
    });
    await expect(share()).resolves.toMatchObject({ scope: 'shared' });
  });

  it('leaves no write open whose read of a system view’s version is lost (#10749)', async () => {
    const fake = installFake();
    const store = storeOf();
    const made = await store.create(
      { definitionId: 'orders', title: 'Sys', scope: 'system', config },
      write(),
    );
    fake.failNext(/\/view-store\/views\//, () => {
      throw new TypeError('Failed to fetch');
    });
    await expect(
      store.rename(made.id, 'Other', 'not-its-hash', write()),
    ).rejects.toMatchObject({ code: 'UNAVAILABLE', undecided: true });
  });

  it('refuses a write of a view found nowhere in the service’s word on the write, not on the read after it (#10749)', async () => {
    installFake();
    const mine = storeOf();
    const view = await personal(mine);
    await storeOf().delete(view.id, view.revision, write());

    const refused = await mine
      .rename(view.id, 'Again', view.revision, write())
      .catch((thrown: unknown) => thrown);

    // Settled, whatever came before it: the read alone would leave a lost attempt open for good.
    expect(refused).toMatchObject({
      code: 'NOT_FOUND',
      detail: { code: 'wow.aggregate.deleted' },
    });
    expect(refused).not.toHaveProperty('undecided');
  });

  it('keeps a lost delete of a shared view unknown when a configured system view shares its id and the role is taken, then reaches the duplicate once restored (#10972)', async () => {
    installFake({
      systemViews: [
        {
          id: 'view-1',
          definitionId: 'other',
          title: 'Configured',
          config: config as unknown as Record<string, unknown>,
        },
      ],
    });
    let roles: readonly string[] = WRITER_ROLES;
    const fetcher = new Fetcher({ baseURL: BASE_URL });
    fetcher.interceptors.request.use(
      developmentCaller(() => ({
        user: 'alice',
        owner: 'alice',
        tenant: SYSTEM_TENANT_ID,
        app: 'console',
        roles,
      })),
    );
    const store = new WowViewStore({ fetcher });
    const definition = { id: 'orders', title: 'Orders', kind: 'record' };
    const engine = new ViewEngine({
      resources: [{ definition } as ViewResource],
      store,
    });
    const made = await store.create(
      { definitionId: 'orders', title: 'Shared', scope: 'shared', config },
      write(),
    );
    expect(made.id).toBe('view-1');
    await engine.list('orders');

    // The delete lands, and its answer is lost.
    const { fetch } = globalThis;
    vi.stubGlobal('fetch', async (...asked: Parameters<typeof fetch>) => {
      const answer = await fetch(...asked);
      if (asked[1]?.method !== 'DELETE') return answer;
      vi.stubGlobal('fetch', fetch);
      throw new TypeError('Failed to fetch');
    });
    const lost = await failedWrite(engine.delete(made.id));
    expect(lost.state.kind).toBe('unknown');

    // Role is taken: retry gets 403 at admission, read finds the configured
    // system view, refusal stands in its own words and keeps the write unknown.
    roles = [];
    const again = await failedWrite(engine.retryWrite(lost.handle));
    expect(again.state).toMatchObject({
      kind: 'unknown',
      requestId: lost.handle.id,
      issue: {
        params: {
          reason: expect.stringContaining('view-store.shared-writer'),
        },
      },
    });

    // Role restored: the next retry reaches the duplicate.
    roles = WRITER_ROLES;
    await engine.retryWrite(lost.handle);
    expect(engine.pendingWrites().size).toBe(0);
  });

  it('keeps a lost system-view rename unknown when the store forgot its revision, instead of reporting a conflict (#10972)', async () => {
    installFake();
    const store = storeOf();
    const definition = { id: 'orders', title: 'Orders', kind: 'record' };
    const engine = new ViewEngine({
      resources: [{ definition } as ViewResource],
      store: Object.assign(store, {
        permissions: (): ViewPermissions => ({
          createPersonal: true,
          createShared: true,
          editSystem: true,
          reorder: true,
          setDefault: true,
          instance: () => ({
            save: true,
            rename: true,
            delete: true,
            changeAudience: false,
          }),
        }),
      }),
    });
    const made = await store.create(
      { definitionId: 'orders', title: 'Before', scope: 'system', config },
      write(),
    );
    await engine.list('orders');

    // Rename lands and answer is lost.
    const { fetch } = globalThis;
    vi.stubGlobal('fetch', async (...asked: Parameters<typeof fetch>) => {
      const answer = await fetch(...asked);
      if (!String(asked[0]).endsWith('/rename-view')) return answer;
      vi.stubGlobal('fetch', fetch);
      throw new TypeError('Failed to fetch');
    });
    const lost = await failedWrite(engine.rename(made.id, 'After'));
    expect(lost.state.kind).toBe('unknown');

    // Store forgets the version of `made.revision` on its own.
    store.forgetCaller();
    const again = await failedWrite(engine.retryWrite(lost.handle));
    expect(again.state.kind).toBe('unknown');
    expect(again.state.requestId).toBe(lost.handle.id);

    // If the original content hash is observed again, a later retry reaches the duplicate.
    const other = storeOf();
    const current = await other.get(made.id);
    expect(current.title).toBe('After');
    await other.rename(made.id, 'Before', current.revision, write());
    await engine.retryWrite(lost.handle);
    expect(engine.pendingWrites().size).toBe(0);
  });

  it('keeps a lost shared-view rename unknown when claimed in another tab and role is taken, preserving sentFrom for the duplicate (#10972)', async () => {
    installFake();
    let roles: readonly string[] = WRITER_ROLES;
    const fetcher = new Fetcher({ baseURL: BASE_URL });
    fetcher.interceptors.request.use(
      developmentCaller(() => ({
        user: 'alice',
        owner: 'alice',
        tenant: SYSTEM_TENANT_ID,
        app: 'console',
        roles,
      })),
    );
    const store = new WowViewStore({ fetcher });
    const definition = { id: 'orders', title: 'Orders', kind: 'record' };
    const engine = new ViewEngine({
      resources: [{ definition } as ViewResource],
      store,
    });
    const made = await store.create(
      { definitionId: 'orders', title: 'Shared', scope: 'shared', config },
      write(),
    );
    await engine.list('orders');

    // Rename lands at (shared) and answer is lost.
    const { fetch } = globalThis;
    vi.stubGlobal('fetch', async (...asked: Parameters<typeof fetch>) => {
      const answer = await fetch(...asked);
      if (!String(asked[0]).endsWith('/rename-view')) return answer;
      vi.stubGlobal('fetch', fetch);
      throw new TypeError('Failed to fetch');
    });
    const lost = await failedWrite(engine.rename(made.id, 'Renamed'));
    expect(lost.state.kind).toBe('unknown');

    // Another tab claims the view to personal, then Alice loses SHARED_WRITER.
    const other = storeOf();
    const afterRename = await other.get(made.id);
    await other.changeAudience(
      made.id,
      'personal',
      afterRename.revision,
      write(),
    );
    roles = [];

    // Retry gets 403 at admission from (shared), relocates to personal, gets
    // 404 wow.aggregate.not-found at committed: stays unknown and keeps sentFrom = shared.
    const again = await failedWrite(engine.retryWrite(lost.handle));
    expect(again.state.kind).toBe('unknown');
    expect(again.state.requestId).toBe(lost.handle.id);

    // Role restored: retry goes to (shared) again and reaches the duplicate.
    roles = WRITER_ROLES;
    await engine.retryWrite(lost.handle);
    expect(engine.pendingWrites().size).toBe(0);
  });

  it('closes a settled system-view conflict when the stored view is replaced by a configured one of the same hash (#10972)', async () => {
    installFake({
      systemViews: [
        {
          id: 'view-1',
          definitionId: 'orders',
          title: 'Same',
          config: config as unknown as Record<string, unknown>,
        },
      ],
    });
    const store = storeOf();
    const other = storeOf();
    const made = await store.create(
      { definitionId: 'orders', title: 'Same', scope: 'system', config },
      write(),
    );
    expect(made.id).toBe('view-1');
    const updated = await other.rename(
      made.id,
      'Changed',
      made.revision,
      write(),
    );

    // After the settled 412 on send 1, delete the stored view before readAgain
    // so readAgain sees the configured view of the same hash and retries systemVersion.
    const { fetch } = globalThis;
    let deletedBeforeRead = false;
    vi.stubGlobal('fetch', async (...asked: Parameters<typeof fetch>) => {
      if (
        !deletedBeforeRead &&
        String(asked[0]).endsWith(`/view-store/views/${made.id}`)
      ) {
        deletedBeforeRead = true;
        vi.stubGlobal('fetch', fetch);
        await other.delete(made.id, updated.revision, write());
        return fetch(...asked);
      }
      return fetch(...asked);
    });

    const refused = await store
      .rename(made.id, 'Next', made.revision, write())
      .catch((thrown: unknown) => thrown);
    expect(refused).toMatchObject({
      code: 'FORBIDDEN',
      message: 'Configured system views are read-only',
      undecided: false,
    });
  });

  it('answers a retried save of a stored system view at the version it left when another writer saved in between, so the next save conflicts (#10689)', async () => {
    installFake();
    const mine = storeOf();
    const other = storeOf();
    const made = await mine.create(
      { definitionId: 'orders', title: 'Sys', scope: 'system', config },
      write(),
    );
    expect(made.stored).toBe(true);

    const mineConfig = { ...config, pageSize: 50 } as ViewConfig;
    const otherConfig = { ...config, pageSize: 80 } as ViewConfig;
    const saving = write();

    // First save lands as version 2, answer is lost.
    const { fetch } = globalThis;
    vi.stubGlobal('fetch', async (...asked: Parameters<typeof fetch>) => {
      const answer = await fetch(...asked);
      if (!String(asked[0]).endsWith('/save-view')) return answer;
      vi.stubGlobal('fetch', fetch);
      throw new TypeError('Failed to fetch');
    });
    await expect(
      mine.save(made.id, mineConfig, made.revision, saving),
    ).rejects.toMatchObject({ code: 'UNAVAILABLE' });

    // Second store loads the view and saves version 3.
    const loadedByOther = await other.get(made.id);
    const savedByOther = await other.save(
      made.id,
      otherConfig,
      loadedByOther.revision,
      write(),
    );

    // First store retries under the same requestId: gets its own config back,
    // editable (`stored: true`), with the version it left as its revision.
    const retried = await mine.save(made.id, mineConfig, made.revision, saving);
    expect(retried).toMatchObject({
      id: made.id,
      scope: 'system',
      stored: true,
      config: { pageSize: 50 },
      revision: '2',
    });

    // Next save expects version 2 and conflicts with the other store's version 3.
    await expect(
      mine.save(
        made.id,
        { ...config, pageSize: 60 } as ViewConfig,
        retried.revision,
        write(),
      ),
    ).rejects.toMatchObject({
      code: 'CONFLICT',
      instance: expect.objectContaining({
        id: made.id,
        scope: 'system',
        stored: true,
        config: otherConfig,
        revision: savedByOther.revision,
      }),
    });
  });

  it('keeps the write’s version as the revision when reading a stored system view at that version fails (#10689)', async () => {
    const fake = installFake();
    const mine = storeOf();
    const other = storeOf();
    const made = await mine.create(
      { definitionId: 'orders', title: 'Sys', scope: 'system', config },
      write(),
    );

    const mineConfig = { ...config, pageSize: 50 } as ViewConfig;
    const otherConfig = { ...config, pageSize: 80 } as ViewConfig;
    const saving = write();

    const { fetch } = globalThis;
    vi.stubGlobal('fetch', async (...asked: Parameters<typeof fetch>) => {
      const answer = await fetch(...asked);
      if (!String(asked[0]).endsWith('/save-view')) return answer;
      vi.stubGlobal('fetch', fetch);
      throw new TypeError('Failed to fetch');
    });
    await expect(
      mine.save(made.id, mineConfig, made.revision, saving),
    ).rejects.toMatchObject({ code: 'UNAVAILABLE' });

    const loadedByOther = await other.get(made.id);
    const savedByOther = await other.save(
      made.id,
      otherConfig,
      loadedByOther.revision,
      write(),
    );

    fake.failNext(/\/state$/, () =>
      problem(503, 'wow.storage.unavailable', 'Down.'),
    );
    const retried = await mine.save(made.id, mineConfig, made.revision, saving);
    expect(retried).toMatchObject({
      id: made.id,
      scope: 'system',
      stored: true,
      revision: '2',
    });

    await expect(
      mine.save(
        made.id,
        { ...config, pageSize: 60 } as ViewConfig,
        retried.revision,
        write(),
      ),
    ).rejects.toMatchObject({
      code: 'CONFLICT',
      instance: expect.objectContaining({
        id: made.id,
        config: otherConfig,
        revision: savedByOther.revision,
      }),
    });
  });

  it('keeps the write’s version as the revision when reading a shared view at that version fails, so the next save conflicts (#10689)', async () => {
    const fake = installFake();
    const mine = storeOf();
    const other = storeOf();
    const made = await mine.create(
      { definitionId: 'orders', title: 'Shared', scope: 'shared', config },
      write(),
    );

    const mineConfig = { ...config, pageSize: 50 } as ViewConfig;
    const otherConfig = { ...config, pageSize: 80 } as ViewConfig;
    const saving = write();

    const { fetch } = globalThis;
    vi.stubGlobal('fetch', async (...asked: Parameters<typeof fetch>) => {
      const answer = await fetch(...asked);
      if (!String(asked[0]).endsWith('/save-view')) return answer;
      vi.stubGlobal('fetch', fetch);
      throw new TypeError('Failed to fetch');
    });
    await expect(
      mine.save(made.id, mineConfig, made.revision, saving),
    ).rejects.toMatchObject({ code: 'UNAVAILABLE' });

    const loadedByOther = await other.get(made.id);
    const savedByOther = await other.save(
      made.id,
      otherConfig,
      loadedByOther.revision,
      write(),
    );

    fake.failNext(/\/state$/, () =>
      problem(503, 'wow.storage.unavailable', 'Down.'),
    );
    const retried = await mine.save(made.id, mineConfig, made.revision, saving);
    expect(retried).toMatchObject({
      id: made.id,
      scope: 'shared',
      revision: '2',
    });

    await expect(
      mine.save(
        made.id,
        { ...config, pageSize: 60 } as ViewConfig,
        retried.revision,
        write(),
      ),
    ).rejects.toMatchObject({
      code: 'CONFLICT',
      instance: expect.objectContaining({
        id: made.id,
        config: otherConfig,
        revision: savedByOther.revision,
      }),
    });
  });

  it('keeps a stored system view’s content hash as its revision when nobody wrote in between (#10689)', async () => {
    installFake();
    const mine = storeOf();
    const made = await mine.create(
      { definitionId: 'orders', title: 'Sys', scope: 'system', config },
      write(),
    );
    const saved = await mine.save(
      made.id,
      { ...config, pageSize: 50 } as ViewConfig,
      made.revision,
      write(),
    );
    const current = await mine.get(made.id);
    expect(saved.revision).toBe(current.revision);
    expect(saved.revision).not.toBe('2');
    expect(saved.stored).toBe(true);
  });

  it('lands a write at a stored system view’s current revision after another tab changed it and changed it back, its content hash the same at a later version (#6916)', async () => {
    installFake();
    const mine = storeOf();
    const made = await mine.create(
      { definitionId: 'orders', title: 'Everyone', scope: 'system', config },
      write(),
    );
    // Another tab renames it and renames it back: its revision, a hash of
    // its content, is the one this store read, at a later version.
    const other = storeOf();
    const renamed = await other.rename(
      made.id,
      'Renamed',
      made.revision,
      write(),
    );
    const back = await other.rename(
      made.id,
      'Everyone',
      renamed.revision,
      write(),
    );
    expect(back.revision).toBe(made.revision);

    // The view is at the revision this store holds: nothing to conflict with.
    const retitled = await mine.rename(
      made.id,
      'For all',
      made.revision,
      write(),
    );
    expect(retitled).toMatchObject({
      id: made.id,
      title: 'For all',
      scope: 'system',
    });
  });

  it('answers a retried save its first outcome after the view moved and the store learned where it went, sending the retry from where its first attempt went (#6917)', async () => {
    const fake = installFake();
    const served = fake.fetch;
    // Over the fake, as the service answers a retry: the kernel answers a
    // duplicate only to a caller that reaches the aggregate with the owner
    // its first attempt was sent to (KernelAnswers.duplicate,
    // CommandReach.retries under the view's access policy); from another
    // owner it is `wow.aggregate.not-found`. The fake answers a duplicate to
    // any owner.
    const sentFrom = new Map<string, string | null>();
    let loseNextSave = false;
    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL, init: RequestInit = {}) => {
        const path = new URL(String(input), BASE_URL).pathname;
        const headers = new Headers(init.headers);
        const requestId = headers.get(WowHeaders.REQUEST_ID);
        const scope = headers.get(WowHeaders.SCOPE);
        const saving = requestId !== null && path.endsWith('/save-view');
        if (
          saving &&
          sentFrom.has(requestId) &&
          sentFrom.get(requestId) !== scope
        )
          return problem(
            404,
            'wow.aggregate.not-found',
            `${path} does not exist.`,
          );
        const response = await served(input, init);
        if (saving && response.ok && !sentFrom.has(requestId))
          sentFrom.set(requestId, scope);
        if (saving && loseNextSave) {
          // Landed, but the answer never came back.
          loseNextSave = false;
          throw new TypeError('Failed to fetch');
        }
        return response;
      }),
    );
    const mine = storeOf();
    const made = await mine.create(
      { definitionId: 'orders', title: 'Mine', scope: 'personal', config },
      write(),
    );
    const saving = write();
    const larger = { ...config, pageSize: 50 } as ViewConfig;
    loseNextSave = true;
    await expect(
      mine.save(made.id, larger, made.revision, saving),
    ).rejects.toMatchObject({ code: 'UNAVAILABLE' });

    // Another tab shares it, and this one lists it where it went.
    await storeOf().changeAudience(made.id, 'shared', '2', write());
    await listAll(mine, 'orders');

    // The retry of a save that landed is answered, not refused as missing.
    const again = await mine.save(made.id, larger, made.revision, saving);
    expect(again).toMatchObject({ id: made.id, config: { pageSize: 50 } });
  });

  it('refuses preferences at a revision this store never issues as INVALID, before sending anything (#6918)', async () => {
    installFake();
    const store = storeOf();
    await store.setPreferences(
      'orders',
      { order: ['a'], defaultInstanceId: null, revision: '0' },
      write(),
    );
    // As an instance write at such a revision is (`versionOf`): nothing was
    // sent, so the outcome is known, and it is no unreachable service. The
    // request is malformed, not stale: INVALID, as a cursor never issued is.
    const made = await personal(store);
    for (const revision of ['not-a-version', 'NaN', '-1', '1.5', '']) {
      await expect(
        store.setPreferences(
          'orders',
          { order: ['b'], defaultInstanceId: null, revision },
          write(),
        ),
        revision,
      ).rejects.toMatchObject({ code: 'INVALID' });
      await expect(
        store.save(made.id, config, revision, write()),
        revision,
      ).rejects.toMatchObject({ code: 'INVALID' });
    }
  });

  it('bounds a page by its pageSize across the configured system views, which the service answers whole (#7041)', async () => {
    installFake({
      systemViews: ['a', 'b', 'c'].map(id => ({
        id: `configured-${id}`,
        definitionId: 'orders',
        title: id,
        config: { kind: 'record' },
      })),
    });
    const store = new WowViewStore({
      fetcher: actingAs(ALICE),
      pageSize: 2,
    });
    const first = await store.list('orders');
    expect(first.items.map(view => view.id)).toEqual([
      'configured-a',
      'configured-b',
    ]);
    const second = await store.list('orders', { cursor: first.nextCursor });
    expect(second.items.map(view => view.id)).toEqual(['configured-c']);
    expect(second.nextCursor).toBeNull();
    // A system cursor this store did not issue is refused as any is.
    for (const forged of [
      btoa(JSON.stringify({ audience: 'system', cursor: '-1' })),
      btoa(JSON.stringify({ audience: 'system', after: '' })),
      btoa(JSON.stringify({ audience: 'system', after: 1 })),
      btoa(JSON.stringify({ audience: 'shared', cursor: 1 })),
      btoa('\xff'),
    ]) {
      await expect(
        store.list('orders', { cursor: forged }),
      ).rejects.toMatchObject({ code: 'INVALID' });
    }
  });

  it('hides no system view when another is unpublished between two pages, and restarts when the cursor’s own view is gone (#10789)', async () => {
    installFake();
    const store = new WowViewStore({
      fetcher: actingAs(ALICE),
      pageSize: 2,
    });
    const created = [];
    for (const title of ['s1', 's2', 's3', 's4']) {
      created.push(
        await store.create(
          { definitionId: 'orders', title, scope: 'system', config },
          write(),
        ),
      );
    }
    const [s1, s2, s3, s4] = created;
    const ids = (page: { items: readonly { id: string }[] }) =>
      page.items.map(view => view.id);

    // Unpublishing an earlier view between pages must not shift the next page past s3.
    const first = await store.list('orders');
    expect(ids(first)).toEqual([s1!.id, s2!.id]);
    await store.delete(s1!.id, s1!.revision, write());
    const second = await store.list('orders', { cursor: first.nextCursor });
    expect(ids(second)).toEqual([s3!.id, s4!.id]);
    const third = await store.list('orders', { cursor: second.nextCursor });
    expect(ids(third)).toEqual([]);
    expect(third.nextCursor).toBeNull();

    // Unpublishing the cursor's own view restarts system views so no view is lost;
    // the engine's storedSummaries drops ids it already saw.
    const s5 = await store.create(
      { definitionId: 'orders', title: 's5', scope: 'system', config },
      write(),
    );
    const page1 = await store.list('orders');
    expect(ids(page1)).toEqual([s2!.id, s3!.id]);
    await store.delete(s3!.id, s3!.revision, write());
    const page2 = await store.list('orders', { cursor: page1.nextCursor });
    expect(ids(page2)).toEqual([s2!.id, s4!.id]);
    const page3 = await store.list('orders', { cursor: page2.nextCursor });
    expect(ids(page3)).toEqual([s5.id]);
    expect(page3.nextCursor).toBeNull();

    // Verify end-to-end with ViewEngine deduplicating a restart mid-list.
    const s6 = await store.create(
      { definitionId: 'orders', title: 's6', scope: 'system', config },
      write(),
    );
    let pagesRead = 0;
    const realList = store.list.bind(store);
    const engine = new ViewEngine({
      resources: [
        {
          definition: {
            id: 'orders',
            title: 'Orders',
            fields: [{ name: 'id', type: 'string' }],
          },
        } as unknown as ViewResource,
      ],
      store: Object.assign(Object.create(Object.getPrototypeOf(store)), store, {
        async list(
          definitionId: string,
          options?: { cursor?: string | null; signal?: AbortSignal },
        ) {
          const page = await realList(definitionId, options);
          if (++pagesRead === 1) {
            await store.delete(s4!.id, s4!.revision, write());
          }
          return page;
        },
      }),
    });
    const listed = await engine.list('orders');
    expect(listed.items.map(view => view.id)).toEqual([
      s2!.id,
      s4!.id,
      s5.id,
      s6.id,
    ]);
  });

  it('pages system views whose ids lie outside Latin-1 (#10789)', async () => {
    installFake({
      systemViews: ['系统-1', '订单-📊-2', '系统-3'].map(id => ({
        id,
        definitionId: 'orders',
        title: id,
        config: { kind: 'record' },
      })),
    });
    const store = new WowViewStore({
      fetcher: actingAs(ALICE),
      pageSize: 2,
    });
    const first = await store.list('orders');
    expect(first.items.map(view => view.id)).toEqual(['系统-1', '订单-📊-2']);
    expect(first.nextCursor).not.toBeNull();
    const second = await store.list('orders', { cursor: first.nextCursor });
    expect(second.items.map(view => view.id)).toEqual(['系统-3']);
    expect(second.nextCursor).toBeNull();
  });

  it('aborts with UNAVAILABLE if a system cursor does not advance (#10789, #9889)', async () => {
    const fake = installFake();
    const real = fake.fetch;
    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
        if (String(input).includes('/view-store/system-views')) {
          return new Response(
            JSON.stringify({
              views: ['dup', 'dup', 'dup', 'tail'].map(id => ({
                id,
                definitionId: 'orders',
                title: id,
                scope: 'system',
                source: 'configured',
                version: '1',
                config: { kind: 'record' },
              })),
            }),
            { headers: { 'Content-Type': 'application/json' } },
          );
        }
        return real(input, init);
      }),
    );
    const store = new WowViewStore({
      fetcher: actingAs(ALICE),
      pageSize: 2,
    });
    const first = await store.list('orders');
    await expect(
      store.list('orders', { cursor: first.nextCursor }),
    ).rejects.toMatchObject({
      name: 'ViewStoreError',
      code: 'UNAVAILABLE',
    });
  });

  it('lists the views of a service whose page limit is below 100 by a pageSize within it, and is refused without one (#10451)', async () => {
    installFake({ maxPageSize: 50 });
    const within = new WowViewStore({
      fetcher: actingAs(ALICE),
      pageSize: 50,
    });
    for (let index = 0; index < 51; index++)
      await within.create(
        {
          definitionId: 'orders',
          title: `View ${index}`,
          scope: 'personal',
          config,
        },
        write(),
      );
    const first = await within.list('orders');
    const second = await within.list('orders', { cursor: first.nextCursor });
    expect(first.items.length + second.items.length).toBe(51);
    expect((await within.capabilities()).limits.maxPageSize).toBe(50);

    await expect(
      new WowViewStore({ fetcher: actingAs(ALICE) }).list('orders'),
    ).rejects.toMatchObject({ code: 'INVALID' });
  });

  it('refuses a page size below one where the store is made, as such a page would never end a list (#6919)', () => {
    installFake();
    for (const pageSize of [0, -1, 1.5, Number.NaN])
      expect(
        () => new WowViewStore({ fetcher: actingAs(ALICE), pageSize }),
      ).toThrow(RangeError);
    expect(
      () => new WowViewStore({ fetcher: actingAs(ALICE), pageSize: 1 }),
    ).not.toThrow();
  });

  it('bounds remembered places and prunes a deleted view from its place cache (#8365)', async () => {
    const cache = new Remembered<string>(2);
    cache.set('a', 'personal');
    cache.set('b', 'shared');
    cache.set('c', 'system');
    expect(cache.has('a')).toBe(false);
    expect(cache.get('b')).toBe('shared');
    expect(cache.delete('b')).toBe(true);
    expect(cache.has('b')).toBe(false);
    expect(cache.delete('b')).toBe(false);

    installFake();
    const fetchMock = vi.mocked(globalThis.fetch);
    const store = new WowViewStore({ fetcher: actingAs(ALICE) });
    const made = await personal(store, 'Temp');
    await store.delete(made.id, made.revision, write());
    const before = fetchMock.mock.calls.length;
    // After delete, places no longer holds made.id, so a new write looks it up via GET /view-store/views/{id}.
    await expect(
      store.rename(made.id, 'Ghost', made.revision, write()),
    ).rejects.toMatchObject({ code: 'NOT_FOUND' });
    expect(
      fetchMock.mock.calls
        .slice(before)
        .some(([, init]) => (init?.method ?? 'GET') === 'GET'),
    ).toBe(true);
  });

  it('clears remembered places, system versions, and write routing on forgetCaller()', async () => {
    installFake();
    const fetchMock = vi.mocked(globalThis.fetch);
    const store = new WowViewStore({ fetcher: actingAs(ALICE) });
    const made = await store.create(
      { definitionId: 'orders', title: 'Shared view', scope: 'shared', config },
      write(),
    );

    const capabilities = await store.capabilities();
    const personalOnly = {
      ...capabilities,
      audiences: {
        ...capabilities.audiences,
        shared: { create: false, save: false, rename: false, delete: false },
      },
    };
    // Before forgetCaller, places remembers made.id as 'shared'.
    expect(store.permissionsFrom(personalOnly).instance(made.id)).toMatchObject(
      {
        save: false,
        rename: false,
        delete: false,
      },
    );

    store.forgetCaller();

    // After forgetCaller, places no longer holds made.id's prior 'shared' scope.
    expect(store.permissionsFrom(personalOnly).instance(made.id)).toMatchObject(
      {
        save: true,
        rename: true,
        delete: true,
      },
    );

    const before = fetchMock.mock.calls.length;
    await store.rename(made.id, 'After switch', made.revision, write());
    expect(
      fetchMock.mock.calls
        .slice(before)
        .some(([, init]) => (init?.method ?? 'GET') === 'GET'),
    ).toBe(true);
  });

  it('suppresses onFreshness when signal aborts after response arrives on list, get, and getPreferences', async () => {
    const fake = installFake();
    const real = fake.fetch;
    const store = new WowViewStore({ fetcher: actingAs(ALICE) });
    const made = await store.create(
      { definitionId: 'orders', title: 'Cancel race', scope: 'shared', config },
      write(),
    );

    const runMidFlightAbort = async (
      invoke: (
        signal: AbortSignal,
        onFreshness: (f: ReadFreshness) => void,
      ) => Promise<unknown>,
    ) => {
      const controller = new AbortController();
      const reported: ReadFreshness[] = [];
      vi.stubGlobal(
        'fetch',
        vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
          const response = await real(input, init);
          controller.abort();
          return response;
        }),
      );
      await expect(
        invoke(controller.signal, level => reported.push(level)),
      ).rejects.toMatchObject({ name: 'ViewStoreError', code: 'UNAVAILABLE' });
      expect(reported).toEqual([]);
    };

    await runMidFlightAbort((signal, onFreshness) =>
      store.list('orders', { signal, onFreshness }),
    );
    await runMidFlightAbort((signal, onFreshness) =>
      store.get(made.id, { signal, onFreshness }),
    );
    await runMidFlightAbort((signal, onFreshness) =>
      store.getPreferences('orders', { signal, onFreshness }),
    );

    // Malformed preferences snapshot rejects without delivering onFreshness.
    vi.stubGlobal(
      'fetch',
      vi.fn(
        async () =>
          new Response(
            JSON.stringify({
              list: [{ version: 1, state: {} }],
              limited: false,
            }),
            {
              headers: {
                'Content-Type': 'application/json',
                [WowHeaders.FRESHNESS]: 'current',
              },
            },
          ),
      ),
    );
    const malformedReported: ReadFreshness[] = [];
    await expect(
      store.getPreferences('orders', {
        onFreshness: level => malformedReported.push(level),
      }),
    ).rejects.toMatchObject({ name: 'ViewStoreError', code: 'UNAVAILABLE' });
    expect(malformedReported).toEqual([]);
  });
});
