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
 * The query clients: single and paged queries, streams, the events model,
 * descriptors and datasets.
 */

import type { Fetcher } from '@ahoo-wang/fetcher';
import { afterEach, describe, expect, expectTypeOf, it, vi } from 'vitest';
import { aggregation, filter, type FieldSortDescriptor } from '../src/dsl.js';
import {
  type AggregateType,
  CommandClient,
  CommandRejectedError,
  CommandResultStatus,
  DatasetClient,
  EventQueryClient,
  FrameworkErrorCodes,
  type RequestOptions,
  SnapshotQueryClient,
  StateClient,
  textNumbersOr,
  textNumbersBy,
  WowProblemError,
} from '../src/index.js';
import { commandResultOf } from '../src/testing.js';
import {
  BASE_URL,
  jsonResponse,
  readAll,
  sseResponse,
  stubFetch,
} from './fixtures/fetchStub';
import { client, PRODUCT, problemResponse } from './fixtures/clients';

const productQueries = (textNumbers?: AggregateType['textNumbers']) =>
  new SnapshotQueryClient<{ name: string }, 'state.name'>(
    { ...PRODUCT, ...(textNumbers === undefined ? {} : { textNumbers }) },
    client(),
  );
const ALL = { filter: filter.matchAll() };

/** Every query whose answer is read whole, not streamed, by its name. */
const WHOLE_READS: readonly (readonly [
  name: string,
  read: (options?: RequestOptions) => Promise<unknown>,
])[] = [
  ['list', options => productQueries().list(ALL, options)],
  ['paged', options => productQueries().paged(ALL, options)],
  ['cursor', options => productQueries().cursor(ALL, options)],
  ['single', options => productQueries().single(ALL, options)],
  ['count', options => productQueries().count(ALL, options)],
  [
    'aggregate',
    options =>
      productQueries().aggregate(
        { metrics: [aggregation.count('n')] },
        options,
      ),
  ],
  ['describe', options => productQueries().describe(undefined, options)],
  ['dataset list', options => new DatasetClient(client()).list(options)],
  [
    'tagged dataset list',
    options => new DatasetClient(client()).listTagged(undefined, options),
  ],
  // Its text is read by the package's own parser, not `Response.json()`.
  [
    'list of exact numbers',
    options => productQueries({ state: { price: true } }).list(ALL, options),
  ],
];

/** An answer whose head arrives and whose body fails with `broken()` after its first bytes. */
function cutAnswer(broken: () => unknown): Response {
  let begun = false;
  return new Response(
    new ReadableStream<Uint8Array>({
      pull(controller) {
        if (begun) return controller.error(broken());
        begun = true;
        controller.enqueue(new TextEncoder().encode('{"list":['));
      },
    }),
    { headers: { 'Content-Type': 'application/json' } },
  );
}

afterEach(() => {
  vi.unstubAllGlobals();
});

describe('query clients', () => {
  it("reads an aggregation's terms key over an exact field as its exact text, so two groups never read as one key", async () => {
    // A snowflake id past 2^53: as numbers, 9007199254740993 reads as ...992.
    const keys = ['9007199254740993', '9007199254740992'];
    stubFetch(
      () =>
        new Response(
          `{"rows":[${keys.map((key, n) => `{"owner":${key},"sku":${key},"plain":${key},"bucket":${key},"amount":${key},"node":${key},"variant":${key},"tag":${key},"n":${n}}`).join(',')}]}`,
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
    );
    const products = new SnapshotQueryClient(
      {
        ...PRODUCT,
        textNumbers: {
          state: {
            ownerKey: true,
            // Through an array's items, and the object side of an either-or.
            lines: { '*': { sku: true } },
            price: textNumbersOr({ amount: true }),
            // A field of numbers, an array: marked by its items.
            tags: { '*': true },
            // A recursive type's lazy marks are followed.
            tree: () => ({ id: true }),
            // A case only a value names: marked where any case marks it (#7615).
            kind: textNumbersBy('type', { a: { v: true }, b: {} }),
          },
        },
      },
      client(),
    );
    const { rows } = await products.aggregate<Record<string, unknown>>(
      aggregation.query({
        groupBy: [
          aggregation.terms('state.ownerKey', 'owner'),
          aggregation.terms('state.lines.sku', 'sku'),
          aggregation.terms('state.price.amount', 'amount'),
          aggregation.terms('state.tree.id', 'node'),
          aggregation.terms('state.tags', 'tag'),
          aggregation.terms('state.kind.v', 'variant'),
          // Not marked: read as a number, as before.
          aggregation.terms('state.plain', 'plain'),
          // A histogram's key is a computed bucket, a number.
          aggregation.histogram('state.ownerKey', 'bucket', { interval: 10 }),
        ],
        metrics: [aggregation.count('n')],
      }),
    );
    expect(
      rows.map(row => [row.owner, row.sku, row.amount, row.node, row.variant]),
    ).toEqual([
      [keys[0], keys[0], keys[0], keys[0], keys[0]],
      [keys[1], keys[1], keys[1], keys[1], keys[1]],
    ]);
    expect(typeof rows[0].plain).toBe('number');
    expect(typeof rows[0].bucket).toBe('number');
    expect(rows[0].n).toBe(0);
  });

  it('answers a single query that matches nothing with undefined, and any other 404 with its problem', async () => {
    const products = new SnapshotQueryClient<{ name: string }, 'state.name'>(
      PRODUCT,
      client(),
    );
    const query = { filter: filter.eq('state.name', 'n') };
    stubFetch(() => problemResponse(404, FrameworkErrorCodes.QUERY_NOT_FOUND));
    expect(await products.single(query)).toBeUndefined();
    stubFetch(() =>
      problemResponse(404, FrameworkErrorCodes.QUERY_DATASET_NOT_FOUND),
    );
    await expect(products.single(query)).rejects.toMatchObject({
      status: 404,
      code: FrameworkErrorCodes.QUERY_DATASET_NOT_FOUND,
    });
    // A route that does not exist answers a 404 without a Wow code.
    stubFetch(() => problemResponse(404, undefined));
    await expect(products.single(query)).rejects.toMatchObject({
      status: 404,
    });
  });

  it('posts each operation with its kind', async () => {
    const { requests } = stubFetch(request => {
      const body = request.body as { kind?: string } | undefined;
      switch (body?.kind) {
        case 'list':
          return jsonResponse({ list: [], limited: true });
        case 'paged':
          return jsonResponse({ total: 0, exact: true, list: [] });
        case 'cursor':
          return jsonResponse({ list: [], nextCursor: null });
        case 'count':
          return jsonResponse({ count: 0, exact: true });
        case 'aggregate':
          return jsonResponse({ rows: [] });
        default:
          return jsonResponse({});
      }
    });
    const products = new SnapshotQueryClient<{ name: string }, 'state.name'>(
      PRODUCT,
      client(),
    );
    const query = { filter: filter.eq('state.name', 'n') };
    expect(await products.list({ ...query, limit: 5 })).toEqual({
      list: [],
      limited: true,
    });
    await products.paged({ ...query, total: 'exact' });
    await products.cursor({ ...query, size: 2 });
    await products.single(query);
    await products.count({ ...query, limit: 10 });
    expect(
      await products.aggregate({ metrics: [aggregation.count('n')] }),
    ).toEqual({ rows: [] });
    expect(requests.map(r => (r.body as { kind: string }).kind)).toEqual([
      'list',
      'paged',
      'cursor',
      'single',
      'count',
      'aggregate',
    ]);
    expect(new Set(requests.map(r => r.url))).toEqual(
      new Set([`${BASE_URL}/eshop-catalog/product/snapshot/query`]),
    );
    // A body with no Content-Type is answered 415.
    expect(new Set(requests.map(r => r.headers.get('Content-Type')))).toEqual(
      new Set(['application/json']),
    );
    expect(requests[0].body).toEqual({
      kind: 'list',
      filter: { op: 'eq', field: 'state.name', value: 'n' },
      limit: 5,
    });
  });

  it('streams rows until an error event', async () => {
    const { requests } = stubFetch(() =>
      sseResponse(
        'id:0\nevent:row\ndata:{"version":1}\n\n' +
          'event:error\ndata:{"type":"urn:wow:error:wow.query.failed","title":"t","status":500,"code":"wow.query.failed"}\n\n',
      ),
    );
    const events = new EventQueryClient(PRODUCT, client());
    const stream = await events.stream({
      filter: filter.eq('aggregateId', 'p1'),
    });
    const rows: unknown[] = [];
    const failure = await (async () => {
      for await (const row of stream) rows.push(row);
    })().catch(e => e);
    expect(rows).toEqual([{ version: 1 }]);
    expect(failure).toBeInstanceOf(WowProblemError);
    expect(failure.code).toBe('wow.query.failed');
    expect(requests[0].url).toBe(
      `${BASE_URL}/eshop-catalog/product/events/query`,
    );
    expect(requests[0].headers.get('Accept')).toBe('text/event-stream');
  });

  it('queries the events model on the unified engine (decision D235)', async () => {
    const { requests } = stubFetch(request => {
      if (request.method === 'GET') {
        return new Response(
          JSON.stringify({ model: 'events', version: 'v2' }),
          {
            status: 200,
            headers: { ETag: '"v2"', 'Content-Type': 'application/json' },
          },
        );
      }
      const body = request.body as { kind?: string } | undefined;
      switch (body?.kind) {
        case 'cursor':
          return jsonResponse({ list: [], nextCursor: null });
        case 'aggregate':
          return jsonResponse({ rows: [] });
        default:
          return jsonResponse({ count: 2, exact: true });
      }
    });
    const events = new EventQueryClient(PRODUCT, client());
    const added = filter.elementMatch(
      'events',
      filter.eq('name', 'eshop-catalog.product.ProductAdded'),
    );
    expect(await events.count({ filter: added })).toEqual({
      count: 2,
      exact: true,
    });
    await events.cursor({ filter: filter.eq('commandType', 'x'), size: 10 });
    await events.aggregate({
      elements: [aggregation.element('events')],
      groupBy: [aggregation.terms('name', 'event')],
      metrics: [aggregation.count('n')],
    });
    const described = await events.describe();
    expect(described).toMatchObject({ notModified: false, version: 'v2' });
    expect(new Set(requests.map(r => r.url))).toEqual(
      new Set([`${BASE_URL}/eshop-catalog/product/events/query`]),
    );
    expect(requests[0].body).toEqual({
      kind: 'count',
      filter: {
        op: 'element-match',
        field: 'events',
        predicate: {
          op: 'eq',
          field: 'name',
          value: 'eshop-catalog.product.ProductAdded',
        },
      },
    });
    expect(requests[2].body).toMatchObject({
      kind: 'aggregate',
      elements: [{ path: 'events' }],
    });
  });

  it('ends a stream whose error event is no problem with a 500', async () => {
    const { requests } = stubFetch(() =>
      sseResponse('event:error\ndata:{}\n\n'),
    );
    const stream = await new EventQueryClient(PRODUCT, client()).stream({
      filter: filter.eq('aggregateId', 'p1'),
    });
    await expect(readAll(stream)).rejects.toMatchObject({ status: 500 });
    expect(requests).toHaveLength(1);
  });

  it('describes a model, conditionally on the version held', async () => {
    const { requests } = stubFetch(request =>
      request.headers.get('If-None-Match') === '"v1"'
        ? new Response(null, { status: 304, headers: { ETag: '"v1"' } })
        : new Response(JSON.stringify({ model: 'snapshot' }), {
            status: 200,
            headers: { ETag: '"v1"', 'Content-Type': 'application/json' },
          }),
    );
    const products = new SnapshotQueryClient(PRODUCT, client());
    expect(await products.describe()).toEqual({
      notModified: false,
      version: 'v1',
      descriptor: { model: 'snapshot' },
    });
    expect(await products.describe('v1')).toEqual({
      notModified: true,
      version: 'v1',
    });
    expect(requests[0].method).toBe('GET');
  });

  it("keeps a field's sort as the service describes it, its index fact included", async () => {
    const sort = { paged: true, cursor: false, indexed: false };
    stubFetch(() =>
      jsonResponse({
        model: 'snapshot',
        fields: [{ path: 'state.name', sort }],
      }),
    );
    const answer = await new SnapshotQueryClient(PRODUCT, client()).describe();
    const described = answer.notModified ? undefined : answer.descriptor;
    expect(described?.fields[0].sort).toEqual(sort);
    expectTypeOf(sort).toExtend<FieldSortDescriptor>();
  });

  it('says that a dataset leaves out small groups, and says nothing where it leaves out none (#10806)', async () => {
    const answers = [{ hidesGroups: true }, {}];
    stubFetch(() =>
      jsonResponse({ model: 'dataset', fields: [], analysis: answers.shift() }),
    );
    const sales = new DatasetClient(client()).dataset(
      'eshop-ordering',
      'sales',
    );
    const read = async () => {
      const answer = await sales.describe();
      return answer.notModified || answer.descriptor.analysis.hidesGroups;
    };
    expect(await read()).toBe(true);
    expect(await read()).toBeUndefined();
    expectTypeOf(read).returns.resolves.toEqualTypeOf<boolean | undefined>();
  });

  it('answers a descriptor without an ETag', async () => {
    stubFetch(() => jsonResponse({ model: 'events' }));
    expect(await new EventQueryClient(PRODUCT, client()).describe()).toEqual({
      notModified: false,
      descriptor: { model: 'events' },
    });
  });

  it('lists and queries datasets, a dataset read after its descriptor (#8975)', async () => {
    const { requests } = stubFetch(request =>
      request.method === 'POST'
        ? jsonResponse({ list: [], limited: false })
        : request.url.endsWith('/wow/dataset')
          ? jsonResponse({ datasets: [] })
          : jsonResponse({ model: 'dataset', fields: [] }),
    );
    const datasets = new DatasetClient(client());
    expect(await datasets.list()).toEqual({ datasets: [] });
    expect(
      await datasets.dataset('eshop-ordering', 'sales').list({
        filter: filter.matchAll(),
      }),
    ).toEqual({ list: [], limited: false });
    expect(requests.map(r => [r.method, r.url])).toEqual([
      ['GET', `${BASE_URL}/wow/dataset`],
      ['GET', `${BASE_URL}/wow/dataset/eshop-ordering/sales/query`],
      ['POST', `${BASE_URL}/wow/dataset/eshop-ordering/sales/query`],
    ]);
  });

  it('rejects non-2xx responses even when the shared fetcher relaxes status checking (#8438)', async () => {
    // A fetcher that resolves non-2xx responses instead of throwing ExchangeError.
    const relaxedFetcher = {
      fetch: (url: string, init?: RequestInit) =>
        globalThis.fetch(`${BASE_URL}${url}`, init),
    } as unknown as Fetcher;
    const options = { fetcher: relaxedFetcher };

    const products = new SnapshotQueryClient<{ name: string }, 'state.name'>(
      PRODUCT,
      options,
    );
    const states = new StateClient<{ name: string }>(PRODUCT, options);
    const commands = new CommandClient(options, {
      manifest: {
        format: 1,
        contexts: [
          {
            name: 'eshop-catalog',
            aggregates: [
              {
                name: 'product',
                commands: [
                  {
                    name: 'CreateProduct',
                    routes: [
                      {
                        method: 'POST',
                        path: '/eshop-catalog/product/create-product',
                      },
                    ],
                  },
                ],
              },
            ],
          },
        ],
      },
    });

    // 404 query.not-found -> single() returns undefined instead of the problem body.
    stubFetch(() => problemResponse(404, FrameworkErrorCodes.QUERY_NOT_FOUND));
    expect(
      await products.single({ filter: filter.eq('state.name', 'missing') }),
    ).toBeUndefined();

    // 404 aggregate.not-found -> StateClient.find() returns undefined instead of the problem body.
    stubFetch(() =>
      problemResponse(404, FrameworkErrorCodes.AGGREGATE_NOT_FOUND),
    );
    expect(await states.find('p1')).toBeUndefined();

    // 304 on StateClient.read(notModified: true) still succeeds as notModified.
    stubFetch(
      () =>
        new Response(null, {
          status: 304,
          headers: { ETag: '"2-abc"' },
        }),
    );
    expect(await states.read('p1', { ifNoneMatch: '2-abc' })).toEqual({
      notModified: true,
      version: 2,
      etag: '2-abc',
    });

    // 503 with Retry-After -> rejects with WowProblemError carrying retryAfterMs.
    stubFetch(
      () =>
        new Response(
          JSON.stringify({
            type: 'urn:wow:error:wow.storage.unavailable',
            title: 'Storage unavailable',
            status: 503,
            code: 'wow.storage.unavailable',
          }),
          {
            status: 503,
            headers: {
              'Content-Type': 'application/problem+json',
              'Retry-After': '3',
            },
          },
        ),
    );
    await expect(
      products.list({ filter: filter.matchAll() }),
    ).rejects.toMatchObject({
      status: 503,
      code: 'wow.storage.unavailable',
      retryAfterMs: 3000,
    });

    // 422 rejected command -> rejects with CommandRejectedError rather than wow.command.unknown.
    const rejected = commandResultOf(
      { type: PRODUCT, tenantId: '(0)', id: 'p1' },
      {
        status: CommandResultStatus.REJECTED,
        error: { code: 'price-too-low', message: 'Too low' },
      },
    );
    stubFetch(
      () =>
        new Response(
          JSON.stringify({
            type: 'urn:wow:error:price-too-low',
            title: 'Unprocessable Content',
            status: 422,
            code: 'price-too-low',
            result: rejected,
          }),
          {
            status: 422,
            headers: { 'Content-Type': 'application/problem+json' },
          },
        ),
    );
    await expect(
      commands.wait({
        command: 'eshop-catalog.product.CreateProduct',
        body: { name: 'x' },
      }),
    ).rejects.toBeInstanceOf(CommandRejectedError);
  });

  it('rejects undecodable or wrongly shaped 2xx query answers with non-retryable wow.query.failed (#8438)', async () => {
    const products = new SnapshotQueryClient<{ name: string }, 'state.name'>(
      PRODUCT,
      client(),
    );
    const datasets = new DatasetClient(client());
    const query = { filter: filter.matchAll() };

    for (const [name, invoke] of WHOLE_READS) {
      // Literal null
      stubFetch(() => jsonResponse(null));
      await expect(invoke(), `${name}: null`).rejects.toMatchObject({
        status: 502,
        code: FrameworkErrorCodes.QUERY_FAILED,
        retry: 'none',
      });

      // Array instead of object
      stubFetch(() => jsonResponse([]));
      await expect(invoke(), `${name}: array`).rejects.toMatchObject({
        status: 502,
        code: FrameworkErrorCodes.QUERY_FAILED,
        retry: 'none',
      });

      // Invalid JSON (gateway HTML page with HTTP 200)
      stubFetch(
        () =>
          new Response('<html>Login</html>', {
            status: 200,
            headers: { 'Content-Type': 'text/html' },
          }),
      );
      await expect(invoke(), `${name}: html`).rejects.toMatchObject({
        status: 502,
        code: FrameworkErrorCodes.QUERY_FAILED,
        retry: 'none',
      });
    }

    // Gateway 200 wrapper for structured operations (never leaks payload values).
    const wrapper = { status: 'ok', data: { secret: 'TOP_SECRET_VALUE' } };
    for (const [name, invoke] of WHOLE_READS.filter(
      ([op]) => op !== 'single',
    )) {
      stubFetch(() => jsonResponse(wrapper));
      const error: unknown = await invoke().catch((e: unknown) => e);
      expect(error, `${name}: wrapper`).toBeInstanceOf(WowProblemError);
      expect(error).toMatchObject({
        status: 502,
        code: FrameworkErrorCodes.QUERY_FAILED,
        retry: 'none',
      });
      expect((error as WowProblemError).message).not.toContain(
        'TOP_SECRET_VALUE',
      );
    }

    // Wrong-type fields on each structured query result
    const wrongShapes: [string, unknown, () => Promise<unknown>][] = [
      ['list', { list: 'bad', limited: false }, () => products.list(query)],
      ['list limited', { list: [], limited: 'no' }, () => products.list(query)],
      [
        'paged total',
        { list: [], total: '10', exact: true },
        () => products.paged(query),
      ],
      [
        'paged exact',
        { list: [], total: 10, exact: 'yes' },
        () => products.paged(query),
      ],
      [
        'cursor nextCursor',
        { list: [], nextCursor: 123 },
        () => products.cursor(query),
      ],
      ['count', { count: '5', exact: true }, () => products.count(query)],
      [
        'aggregate',
        { rows: {} },
        () => products.aggregate({ metrics: [aggregation.count('n')] }),
      ],
      ['describe', { model: 42 }, () => products.describe()],
      ['dataset list', { datasets: 'bad' }, () => datasets.list()],
    ];
    for (const [label, body, invoke] of wrongShapes) {
      stubFetch(() => jsonResponse(body));
      await expect(invoke(), label).rejects.toMatchObject({
        status: 502,
        code: FrameworkErrorCodes.QUERY_FAILED,
        retry: 'none',
      });
    }
  });

  it.each(WHOLE_READS)(
    'rejects a %s whose answer is cut off with what cut it off, not as invalid JSON (#10454)',
    async (_, read) => {
      const lost = new TypeError('terminated');
      stubFetch(() => cutAnswer(() => lost));
      await expect(read()).rejects.toBe(lost);

      const aborting = new AbortController();
      const left = new DOMException('The page was left.', 'AbortError');
      stubFetch(request =>
        cutAnswer(() => {
          aborting.abort(left);
          return request.signal?.reason;
        }),
      );
      await expect(read({ signal: aborting.signal })).rejects.toBe(left);
    },
  );
});
