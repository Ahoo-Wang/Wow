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
 * `WowViewStore.setPreferences` answers what its write did, whatever the
 * read after it does (#7301): the service is the fake, and the read back of
 * the preferences (their snapshot query) is answered 503 once the write has
 * been answered, so the read is refused at the step the store takes it.
 */

import { readFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { describe, expect, it, vi } from 'vitest';
import { WowRequestError } from '@ahoo-wang/wow-client';
import {
  emptyPreferences,
  type WriteOptions,
} from '@ahoo-wang/wow-view-engine';
import { WowViewStore } from '../src/index.js';
import { problem } from './support/fakeViewStore.js';
import {
  actingAs,
  installFake,
  SHARED_WRITER,
  type Caller,
} from './support.js';

const ALICE: Caller = {
  user: 'alice',
  tenant: 't1',
  roles: [SHARED_WRITER],
  app: 'console',
};

// The view store service's ViewConfigs.kt and ViewPreferences.kt, and the fake
// that stands for the service here.
const HERE = dirname(fileURLToPath(import.meta.url));
const VIEW_CONFIGS = resolve(
  HERE,
  '../../../platform/view-store/view-store-domain/src/main/kotlin/me/ahoo/wow/viewstore/domain/view/ViewConfigs.kt',
);
const VIEW_PREFERENCES = resolve(
  HERE,
  '../../../platform/view-store/view-store-domain/src/main/kotlin/me/ahoo/wow/viewstore/domain/preferences/ViewPreferences.kt',
);
const FAKE_VIEW_STORE = resolve(HERE, './support/fakeViewStore.ts');

const PREFERENCES_QUERY = '/view-store/view_preferences/snapshot/query';
const SET_PREFERENCES = '/set-view-preferences';

function storeOf(): WowViewStore {
  return new WowViewStore({ fetcher: actingAs(ALICE) });
}

function write(): WriteOptions {
  return { requestId: `r-${crypto.randomUUID()}` };
}

/**
 * The number a Kotlin `const val NAME = …` or a TypeScript `const NAME = …;`
 * of the file at `path` holds, evaluated as the product it is written as.
 */
function numericConstant(path: string, name: string): number {
  const found = new RegExp(`const (?:val )?${name} = ([\\d_ *]+)[;\\n]`).exec(
    readFileSync(path, 'utf8'),
  );
  if (!found) throw new Error(`${path} declares no ${name}`);
  return found[1]
    .split('*')
    .map(factor => Number(factor.trim().replace(/_/g, '')))
    .reduce((product, factor) => product * factor, 1);
}

/**
 * The fake service, with the preferences' read refused (503) from the first
 * write of them on, and that write's result rewritten by `answer` when
 * given. Answers the paths the store asked for, in order.
 */
function readBackRefused(
  answer?: (response: Response) => Response | Promise<Response>,
) {
  const fake = installFake();
  const real = fake.fetch;
  const paths: string[] = [];
  let written = false;
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const path = new URL(String(input)).pathname;
      paths.push(path);
      if (written && path === PREFERENCES_QUERY)
        return problem(503, undefined, 'The snapshots cannot be read now.');
      const response = await real(input, init);
      if (!path.endsWith(SET_PREFERENCES)) return response;
      written = true;
      return answer ? answer(response) : response;
    }),
  );
  return { paths };
}

/**
 * The fake service, its reads of the preferences saying `freshness` in
 * `Wow-Freshness`; no such header when null. `reads` counts them.
 */
function readsAnswered(freshness: string | null) {
  const fake = installFake();
  const real = fake.fetch;
  let count = 0;
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const response = await real(input, init);
      if (new URL(String(input)).pathname !== PREFERENCES_QUERY)
        return response;
      count++;
      const headers = new Headers(response.headers);
      headers.delete('Wow-Freshness');
      if (freshness !== null) headers.set('Wow-Freshness', freshness);
      return new Response(await response.text(), {
        status: response.status,
        headers,
      });
    }),
  );
  return { reads: () => count };
}

describe('WowViewStore.setPreferences, when the read after its write fails', () => {
  it('answers a conflict as CONFLICT, without the preferences it could not read', async () => {
    const { paths } = readBackRefused();
    // Answered with its version, so nothing is read back: they are at 1.
    await storeOf().setPreferences(
      'orders',
      { order: ['a'], defaultInstanceId: null, revision: '0' },
      write(),
    );

    const failure = await storeOf()
      .setPreferences(
        'orders',
        { order: ['b'], defaultInstanceId: null, revision: '0' },
        write(),
      )
      .catch((error: unknown) => error);

    expect(failure).toMatchObject({ code: 'CONFLICT', preferences: undefined });
    // The read was tried, and refused: the engine reads them itself.
    expect(paths[paths.length - 1]).toBe(PREFERENCES_QUERY);
  });

  it('answers a write that landed without its version at the version it expected moved on', async () => {
    const { paths } = readBackRefused(async response => {
      const body = (await response.json()) as Record<string, unknown>;
      return new Response(JSON.stringify({ ...body, version: null }), {
        headers: { 'Content-Type': 'application/json' },
      });
    });

    const answered = await storeOf().setPreferences(
      'orders',
      { order: ['a'], defaultInstanceId: null, revision: '0' },
      write(),
    );

    expect(answered).toMatchObject({ order: ['a'], revision: '1' });
    expect(paths[paths.length - 1]).toBe(PREFERENCES_QUERY);
  });

  it('refuses a bad requestId as INVALID and undecided without sending a request (#11178)', async () => {
    const fake = installFake();
    const error = await storeOf()
      .setPreferences(
        'orders',
        { order: ['a'], defaultInstanceId: null, revision: '0' },
        { requestId: ' r-1' },
      )
      .catch((thrown: unknown) => thrown);

    expect(fake.requests).toEqual([]);
    expect(error).toMatchObject({
      name: 'ViewStoreError',
      code: 'INVALID',
      undecided: true,
    });
    expect((error as { cause: unknown }).cause).toBeInstanceOf(WowRequestError);
    expect((error as { reachable?: boolean }).reachable).toBeUndefined();
  });
});

describe('WowViewStore.getPreferences, via list query', () => {
  it('returns empty preferences on a 200 empty list without triggering a 404', async () => {
    const fake = installFake();
    const real = fake.fetch;
    const statuses: number[] = [];
    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
        const response = await real(input, init);
        statuses.push(response.status);
        return response;
      }),
    );

    const preferences = await storeOf().getPreferences('orders');

    expect(preferences).toEqual(emptyPreferences());
    expect(statuses).toEqual([200]);
    expect(fake.requests).toHaveLength(1);
    expect(fake.requests[0].path).toBe(PREFERENCES_QUERY);
    expect(fake.requests[0].body).toMatchObject({
      kind: 'list',
      limit: 1,
    });
  });

  it('returns saved preferences from the list query response', async () => {
    const fake = installFake();
    const store = storeOf();
    const saved = await store.setPreferences(
      'orders',
      { order: ['v1', 'v2'], defaultInstanceId: 'v1', revision: '0' },
      write(),
    );
    const beforeRead = fake.requests.length;

    const loaded = await store.getPreferences('orders');

    expect(loaded).toEqual(saved);
    const readRequest = fake.requests[beforeRead];
    expect(readRequest.path).toBe(PREFERENCES_QUERY);
    expect(readRequest.body).toMatchObject({
      kind: 'list',
      limit: 1,
    });
  });

  it('forwards AbortSignal and propagates query failures', async () => {
    const fake = installFake();
    const controller = new AbortController();
    controller.abort(new DOMException('Cancelled', 'AbortError'));

    await expect(
      storeOf().getPreferences('orders', { signal: controller.signal }),
    ).rejects.toMatchObject({ code: 'UNAVAILABLE' });

    fake.failNext(/\/view_preferences\/snapshot\/query$/, () =>
      problem(503, undefined, 'The snapshots cannot be read now.'),
    );
    await expect(storeOf().getPreferences('orders')).rejects.toMatchObject({
      code: 'UNAVAILABLE',
    });
  });

  it.each(['rebuilding', 'behind'] as const)(
    'refuses an empty answer with UNAVAILABLE when snapshots are %s instead of returning revision 0',
    async freshness => {
      const fake = installFake();
      const real = fake.fetch;
      vi.stubGlobal(
        'fetch',
        vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
          const response = await real(input, init);
          const headers = new Headers(response.headers);
          headers.set('Wow-Freshness', freshness);
          return new Response(await response.text(), {
            status: response.status,
            headers,
          });
        }),
      );

      await expect(storeOf().getPreferences('orders')).rejects.toMatchObject({
        name: 'ViewStoreError',
        code: 'UNAVAILABLE',
        reachable: true,
      });
    },
  );

  it.each(['rebuilding', 'behind', 'unknown', 'current'] as const)(
    'returns saved preferences and reports how fresh they are when snapshots are %s',
    async freshness => {
      const { reads } = readsAnswered(freshness);
      const store = storeOf();
      const saved = await store.setPreferences(
        'orders',
        { order: ['v1'], defaultInstanceId: 'v1', revision: '0' },
        write(),
      );
      const seen: string[] = [];

      const loaded = await store.getPreferences('orders', {
        onFreshness: reported => seen.push(reported),
      });

      expect(loaded).toEqual(saved);
      expect(seen).toEqual([freshness]);
      expect(reads()).toBe(1);
    },
  );

  it.each([
    ['current', 'current'],
    ['unknown', 'unknown'],
    // An older service, or a proxy that drops the header.
    [null, 'unknown'],
  ] as const)(
    'returns empty preferences when the service says %s, reporting %s',
    async (header, reported) => {
      readsAnswered(header);
      const seen: string[] = [];

      const preferences = await storeOf().getPreferences('orders', {
        onFreshness: freshness => seen.push(freshness),
      });

      expect(preferences).toEqual(emptyPreferences());
      expect(seen).toEqual([reported]);
    },
  );

  it('reports no freshness of an answer it refuses', async () => {
    readsAnswered('behind');
    const onFreshness = vi.fn();
    await expect(
      storeOf().getPreferences('orders', { onFreshness }),
    ).rejects.toMatchObject({ code: 'UNAVAILABLE' });
    expect(onFreshness).not.toHaveBeenCalled();
  });

  it('answers a conflict as CONFLICT, without preferences, when the read after it finds none while behind', async () => {
    const fake = installFake();
    const real = fake.fetch;
    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL, init?: RequestInit) =>
        new URL(String(input)).pathname === PREFERENCES_QUERY
          ? new Response(JSON.stringify({ list: [], limited: false }), {
              headers: {
                'Content-Type': 'application/json',
                'Wow-Freshness': 'behind',
              },
            })
          : real(input, init),
      ),
    );
    await storeOf().setPreferences(
      'orders',
      { order: ['a'], defaultInstanceId: null, revision: '0' },
      write(),
    );

    const failure = await storeOf()
      .setPreferences(
        'orders',
        { order: ['b'], defaultInstanceId: null, revision: '0' },
        write(),
      )
      .catch((error: unknown) => error);

    expect(failure).toMatchObject({ code: 'CONFLICT', preferences: undefined });
  });

  it('normalizes empty lastTabs on setPreferences and on historical snapshots returned by getPreferences', async () => {
    const fake = installFake();
    const store = storeOf();
    const written = await store.setPreferences(
      'orders',
      { order: ['v1'], defaultInstanceId: null, lastTabs: {}, revision: '0' },
      write(),
    );
    expect(written.lastTabs).toBeUndefined();
    expect(await store.getPreferences('orders')).toEqual(written);

    // Historical snapshot holding an empty lastTabs object still reads as undefined.
    fake.failNext(
      /\/view_preferences\/snapshot\/query$/,
      () =>
        new Response(
          JSON.stringify({
            list: [
              {
                version: 1,
                state: {
                  definitionId: 'orders',
                  appId: 'console',
                  order: ['v1'],
                  defaultInstanceId: null,
                  autoRun: null,
                  lastTabs: {},
                },
              },
            ],
            limited: false,
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
    );
    const loaded = await store.getPreferences('orders');
    expect(loaded.lastTabs).toBeUndefined();
    expect(loaded).toEqual(written);
  });
});

describe("the fake service's limits on preferences", () => {
  it.each([
    ['MAX_ID_LENGTH', VIEW_CONFIGS],
    ['MAX_PREFERENCE_ENTRIES', VIEW_PREFERENCES],
    ['MAX_PREFERENCES_BYTES', VIEW_PREFERENCES],
  ])("hold %s at the service's own", (name, service) => {
    expect(numericConstant(FAKE_VIEW_STORE, name)).toBe(
      numericConstant(service, name),
    );
  });
});
