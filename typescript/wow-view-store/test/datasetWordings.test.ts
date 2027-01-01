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
import { WowRequestError } from '@ahoo-wang/wow-client';
import { WowDatasetWordings } from '../src/index.js';
import {
  actingAs,
  installFake,
  installGateway,
  SHARED_WRITER,
  type Caller,
} from './support.js';

const WRITER: Caller = {
  user: 'admin',
  tenant: 't1',
  roles: [SHARED_WRITER],
  app: 'console',
};
const READER: Caller = { user: 'reader', tenant: 't1', app: 'console' };

function write() {
  return { requestId: `w-${crypto.randomUUID()}` };
}

describe('the V10 WowDatasetWordings', () => {
  it('sets, lists and clears a dataset’s wording, by revision', async () => {
    const fake = installFake();
    const writer = new WowDatasetWordings({ fetcher: actingAs(WRITER) });
    const reader = new WowDatasetWordings({ fetcher: actingAs(READER) });

    expect(await reader.list()).toEqual(new Map());
    const set = await writer.set(
      'sales.orders',
      { title: 'Orders', recordNoun: 'order', fields: { a: { label: 'A' } } },
      '0',
      write(),
    );
    expect(set).toBe('1');
    const again = await writer.set('sales.orders', {}, set, write());
    expect(again).toBe('2');
    expect((await reader.list()).get('sales.orders')).toEqual({
      wording: {},
      revision: '2',
    });
    expect(
      await writer.set('sales.orders', { title: 'Orders' }, again, write()),
    ).toBe('3');
    expect(await writer.clear('sales.orders', '3', write())).toBe('4');
    expect((await reader.list()).get('sales.orders')).toEqual({
      wording: {},
      revision: '4',
    });

    const clear = fake.requests.find(request =>
      request.path.endsWith('clear-dataset-wording'),
    )!;
    expect(clear.path).toBe(
      '/view-store/dataset_wording/clear-dataset-wording',
    );
    expect(clear.body).toEqual({ dataset: 'sales.orders' });
    expect(clear.headers.get('If-Match')).toBe('"3"');
  });

  // #5546: the wording is the tenant's whole, however many datasets it
  // covers. One read of at most 1,000 left the rest unread, and each of
  // them read as never written: revision '0', and every save a CONFLICT.
  it('lists every dataset’s wording, page after page', async () => {
    const fake = installFake();
    const writer = new WowDatasetWordings({ fetcher: actingAs(WRITER) });
    for (let index = 0; index < 1001; index++)
      await writer.set(
        `sales.data${index}`,
        { title: `Dataset ${index}` },
        '0',
        write(),
      );
    const queries = fake.requests.length;

    const listed = await writer.list();

    expect(listed.size).toBe(1001);
    expect(listed.get('sales.data1000')).toEqual({
      wording: { title: 'Dataset 1000' },
      revision: '1',
    });
    const reads = fake.requests.slice(queries);
    // No page names a size: the service gives one within its own limit.
    for (const { body } of reads) {
      expect(body).toMatchObject({ kind: 'cursor' });
      expect(body).not.toHaveProperty('size');
    }
    expect(reads).toHaveLength(11);
    expect(
      await writer.set(
        'sales.data1000',
        { title: 'Changed' },
        listed.get('sales.data1000')!.revision,
        write(),
      ),
    ).toBe('2');
  });

  // #10451: a page of a fixed size is refused by a service whose limit is
  // lower, and every wording then reads as never written.
  it('lists every wording of a service whose page limit is below 100', async () => {
    installFake({ maxPageSize: 50 });
    const writer = new WowDatasetWordings({ fetcher: actingAs(WRITER) });
    expect(await writer.list()).toEqual(new Map());
    for (let index = 0; index < 101; index++)
      await writer.set(`sales.data${index}`, {}, '0', write());

    const listed = await writer.list();

    expect(listed.size).toBe(101);
    const { revision } = listed.get('sales.data100')!;
    expect(
      await writer.set('sales.data100', { title: 'Named' }, revision, write()),
    ).toBe('2');
  });

  it('stops reading pages once the caller lets the list go', async () => {
    installFake();
    const writer = new WowDatasetWordings({ fetcher: actingAs(WRITER) });
    for (let index = 0; index < 101; index++)
      await writer.set(`sales.data${index}`, {}, '0', write());
    const controller = new AbortController();
    const real = globalThis.fetch;
    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
        const answer = await real(input, init);
        controller.abort();
        return answer;
      }),
    );

    await expect(
      writer.list({ signal: controller.signal }),
    ).rejects.toBeDefined();
    expect(vi.mocked(globalThis.fetch)).toHaveBeenCalledTimes(1);
  });

  it('fails whole when a page after the first fails: no partial list stands for the whole', async () => {
    installFake();
    const writer = new WowDatasetWordings({ fetcher: actingAs(WRITER) });
    for (let index = 0; index < 101; index++)
      await writer.set(`sales.data${index}`, {}, '0', write());
    const real = globalThis.fetch;
    let reads = 0;
    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
        if (++reads === 2)
          return new Response('{"errorCode":"Unavailable"}', {
            status: 503,
            headers: { 'Content-Type': 'application/json' },
          });
        return real(input, init);
      }),
    );

    await expect(writer.list()).rejects.toMatchObject({
      name: 'ViewStoreError',
      code: 'UNAVAILABLE',
    });
    expect(reads).toBe(2);
  });

  /** Has each page of the wordings say how fresh it is, in turn; no more once `pages` ends. */
  function pagesSaying(...pages: string[]): { read: () => number } {
    const real = globalThis.fetch;
    let read = 0;
    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
        const answer = await real(input, init);
        const headers = new Headers(answer.headers);
        const freshness = pages[read++];
        if (freshness !== undefined) headers.set('Wow-Freshness', freshness);
        return new Response(await answer.text(), {
          status: answer.status,
          headers,
        });
      }),
    );
    return { read: () => read };
  }

  /** The wordings of 101 datasets, which the service answers in two pages. */
  async function twoPages(): Promise<WowDatasetWordings> {
    installFake();
    const writer = new WowDatasetWordings({ fetcher: actingAs(WRITER) });
    for (let index = 0; index < 101; index++)
      await writer.set(`sales.data${index}`, {}, '0', write());
    return writer;
  }

  // A wording the snapshots miss would read as never written, at revision '0'.
  it.each([
    [['rebuilding'], 1],
    [['behind'], 1],
    [['current', 'rebuilding'], 2],
    [['unknown', 'behind'], 2],
  ] as const)(
    'refuses the list when its pages say %j: a wording may be missing',
    async (pages, read) => {
      const writer = await twoPages();
      const answered = pagesSaying(...pages);
      const onFreshness = vi.fn();

      await expect(writer.list({ onFreshness })).rejects.toMatchObject({
        name: 'ViewStoreError',
        code: 'UNAVAILABLE',
        reachable: true,
      });

      expect(answered.read()).toBe(read);
      expect(onFreshness).not.toHaveBeenCalled();
    },
  );

  it.each([
    [['current', 'current'], 'current'],
    [['unknown', 'current'], 'unknown'],
    [[], 'unknown'],
  ] as const)(
    'lists every wording when its pages say %j, and reports %s once',
    async (pages, reported) => {
      const writer = await twoPages();
      pagesSaying(...pages);
      const seen: string[] = [];

      const listed = await writer.list({
        onFreshness: freshness => seen.push(freshness),
      });

      expect(listed.size).toBe(101);
      expect(seen).toEqual([reported]);
    },
  );

  it('answers the revision after the expected one when the result names none', async () => {
    const fake = installFake();
    const real = fake.fetch;
    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
        const response = await real(input, init);
        const body = (await response.json()) as Record<string, unknown>;
        return new Response(JSON.stringify({ ...body, version: null }), {
          headers: { 'Content-Type': 'application/json' },
        });
      }),
    );
    expect(
      await new WowDatasetWordings({ fetcher: actingAs(WRITER) }).set(
        'sales.orders',
        { title: 'Orders' },
        '0',
        write(),
      ),
    ).toBe('1');
  });

  // #7022: a revision this store never issues is malformed, not stale, as
  // a WowViewStore write's is: `Number('abc')` was sent as If-Match "NaN".
  it.each(['abc', '', '1.5', '-1', ' 2', '9007199254740993'])(
    'refuses a revision it never issued, %j, as INVALID before anything is sent',
    async revision => {
      const fake = installFake();
      const writer = new WowDatasetWordings({ fetcher: actingAs(WRITER) });
      await expect(
        writer.set('sales.orders', { title: 'Orders' }, revision, write()),
      ).rejects.toMatchObject({ name: 'ViewStoreError', code: 'INVALID' });
      await expect(
        writer.clear('sales.orders', revision, write()),
      ).rejects.toMatchObject({ name: 'ViewStoreError', code: 'INVALID' });
      expect(fake.requests).toEqual([]);
    },
  );

  // #7022 row 14: its options are wow-client's, as a WowViewStore's are.
  it('sends every request under the base path its options give', async () => {
    const gateway = installGateway('/views-api');
    const writer = new WowDatasetWordings({
      fetcher: actingAs(WRITER),
      basePath: '/views-api',
    });
    const set = await writer.set(
      'sales.orders',
      { title: 'Orders' },
      '0',
      write(),
    );
    expect(await writer.clear('sales.orders', set, write())).toBe('2');
    expect((await writer.list()).get('sales.orders')?.revision).toBe('2');
    expect(gateway.paths).toHaveLength(3);
    for (const path of gateway.paths)
      expect(path).toMatch(/^\/views-api\/view-store\/dataset_wording\//);
  });

  it('aborts with UNAVAILABLE if the cursor does not advance (#9889)', async () => {
    installFake();
    vi.stubGlobal(
      'fetch',
      vi.fn(
        async () =>
          new Response(JSON.stringify({ list: [], nextCursor: 'stuck' }), {
            headers: { 'Content-Type': 'application/json' },
          }),
      ),
    );
    const writer = new WowDatasetWordings({ fetcher: actingAs(WRITER) });
    await expect(writer.list()).rejects.toMatchObject({
      name: 'ViewStoreError',
      code: 'UNAVAILABLE',
    });
  });

  it('refuses a bad requestId as INVALID and undecided without sending a request (#11178)', async () => {
    const fake = installFake();
    const writer = new WowDatasetWordings({ fetcher: actingAs(WRITER) });
    for (const run of [
      () =>
        writer.set('sales.orders', { title: 'Orders' }, '0', {
          requestId: ' r-1',
        }),
      () => writer.clear('sales.orders', '0', { requestId: ' r-1' }),
    ]) {
      const error = await run().catch((thrown: unknown) => thrown);
      expect(error).toMatchObject({
        name: 'ViewStoreError',
        code: 'INVALID',
        undecided: true,
      });
      expect((error as { cause: unknown }).cause).toBeInstanceOf(
        WowRequestError,
      );
      expect((error as { reachable?: boolean }).reachable).toBeUndefined();
    }
    expect(fake.requests).toEqual([]);
  });
});
