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

import { readFileSync } from 'node:fs';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  DatasetClient,
  FrameworkErrorCodes,
  QueryModelClient,
} from '../src/index.js';
import {
  aggregation,
  filter,
  QueryModels,
  QueryValueKind,
  QueryValueTypes,
  type QueryModelDescriptor,
} from '../src/dsl.js';
import { problemResponse } from './fixtures/clients.js';
import {
  BASE_URL,
  hangUntilAborted,
  readAll,
  sseResponse,
  stubFetch,
  testFetcher,
  type SentRequest,
} from './fixtures/fetchStub.js';

// A dataset is registered at run time, so no Manifest marks its rows' exact
// numbers: its descriptor does (#8975). A value of an integer field that
// `Number.isSafeInteger` refuses is read as its digits, never through a
// double; a safe one stays the number it was.

const PATH = '/wow/dataset/shop/orders/query';
const client = () => ({ fetcher: testFetcher() });

interface Field {
  path: string;
  types: string[];
  kind?: string;
  scope?: string;
  aliases?: string[];
}

function descriptor(
  fields: Field[],
  extra: Partial<QueryModelDescriptor> = {},
): QueryModelDescriptor {
  return {
    model: QueryModels.DATASET,
    version: 'sha256:1',
    fields: fields.map(field => ({
      kind: QueryValueKind.SCALAR,
      nullable: true,
      project: true,
      aliases: [],
      ...field,
    })),
    elements: [],
    dynamic: [],
    ...extra,
  } as unknown as QueryModelDescriptor;
}

const ORDERS = descriptor([
  { path: 'id', types: [QueryValueTypes.STRING] },
  { path: 'member', types: [QueryValueTypes.INTEGER] },
  { path: 'paid', types: [QueryValueTypes.BOOLEAN] },
  { path: 'price', types: [QueryValueTypes.DECIMAL] },
]);

/** The rows as ClickHouse writes them: 64-bit integers as plain JSON numbers. */
const ROWS = `[
  {"id":"o-1","member":9007199254740993,"paid":true,"price":1.5},
  {"id":"o-2","member":9007199254740992,"paid":false,"price":2},
  {"id":"o-3","member":42,"paid":true,"price":null}
]`;

const EXACT = [
  { id: 'o-1', member: '9007199254740993', paid: true, price: 1.5 },
  { id: 'o-2', member: '9007199254740992', paid: false, price: 2 },
  { id: 'o-3', member: 42, paid: true, price: null },
];

const json = (text: string, headers: Record<string, string> = {}) =>
  new Response(text, {
    headers: { 'Content-Type': 'application/json', ...headers },
  });

/** The service: `described` for a descriptor read, `answer` for a query. */
function service(
  answer: (request: SentRequest) => Response,
  described: () => Response = () =>
    json(JSON.stringify(ORDERS), { ETag: '"sha256:1"' }),
) {
  return stubFetch(request =>
    request.method === 'GET' ? described() : answer(request),
  );
}

const sent = (requests: SentRequest[]) =>
  requests.map(request => [
    request.method,
    request.url.replace(BASE_URL, ''),
    (request.body as { kind?: string } | undefined)?.kind,
  ]);

const matchAll = { filter: filter.matchAll() };

afterEach(() => vi.unstubAllGlobals());

describe("a dataset's integers, read as its descriptor declares them (#8975)", () => {
  it('keeps a safe integer a number and reads one Number.isSafeInteger refuses as its digits, in one column', async () => {
    const values = [
      '42',
      '9007199254740991',
      '9007199254740992',
      '9007199254740993',
      '-42',
      '-9007199254740991',
      '-9007199254740992',
      '-9007199254740993',
    ];
    service(() =>
      json(
        `{"list":[${values.map(value => `{"member":${value}}`).join(',')}],"limited":false}`,
      ),
    );
    const orders = new DatasetClient(client()).dataset('shop', 'orders');
    expect((await orders.list(matchAll)).list).toEqual([
      // 2^53 − 1, the largest safe integer, and below: numbers.
      { member: 42 },
      { member: 9007199254740991 },
      // 2^53, the first integer `Number.isSafeInteger` refuses, and past it.
      { member: '9007199254740992' },
      { member: '9007199254740993' },
      { member: -42 },
      { member: -9007199254740991 },
      { member: '-9007199254740992' },
      { member: '-9007199254740993' },
    ]);
  });

  it('reads them as their digits, describing the dataset before its first read', async () => {
    const { requests } = service(() =>
      json(`{"list":${ROWS},"limited":false}`),
    );
    const orders = new DatasetClient(client()).dataset('shop', 'orders');
    expect(await orders.list(matchAll)).toEqual({
      list: EXACT,
      limited: false,
    });
    expect(await orders.list(matchAll)).toEqual({
      list: EXACT,
      limited: false,
    });
    expect(sent(requests)).toEqual([
      ['GET', PATH, undefined],
      ['POST', PATH, 'list'],
      ['POST', PATH, 'list'],
    ]);
  });

  it('takes them from a describe the caller made, with no read of its own (the view engine describes first)', async () => {
    const { requests } = service(() =>
      json(`{"list":${ROWS},"total":3,"exact":true}`),
    );
    const orders = new DatasetClient(client()).dataset('shop', 'orders');
    await orders.describe();
    expect((await orders.paged(matchAll)).list).toEqual(EXACT);
    expect(sent(requests)).toEqual([
      ['GET', PATH, undefined],
      ['POST', PATH, 'paged'],
    ]);
  });

  it('says which fields it reads exactly: none before a descriptor, its integers and decimals after (#9015)', async () => {
    service(() => json(`{"list":${ROWS},"total":3,"exact":true}`));
    const orders = new DatasetClient(client()).dataset('shop', 'orders');
    expect(orders.readsNumberExactly('member')).toBe(false);
    await orders.describe();
    expect(orders.readsNumberExactly('member')).toBe(true);
    // A decimal is read exactly where a double does not hold it (#9023).
    expect(orders.readsNumberExactly('price')).toBe(true);
    expect(orders.readsNumberExactly('id')).toBe(false);
    const given = new DatasetClient(client()).dataset('shop', 'orders', {
      price: true,
    });
    expect(given.readsNumberExactly('price')).toBe(true);
    expect(given.readsNumberExactly('member')).toBe(false);
  });

  it('reads every kind of answer with them: a cursor, a single row, a stream', async () => {
    service(request => {
      const kind = (request.body as { kind: string }).kind;
      if (kind === 'cursor') return json(`{"list":${ROWS},"nextCursor":null}`);
      if (kind === 'single')
        return json(
          '{"id":"o-1","member":9007199254740993,"paid":true,"price":1.5}',
        );
      return sseResponse(
        `data:{"id":"o-1","member":9007199254740993}\n\n` +
          `data:{"id":"o-2","member":9007199254740992}\n\n` +
          'event:end\ndata:{"reason":"complete"}\n\n',
      );
    });
    const orders = new DatasetClient(client()).dataset('shop', 'orders');
    expect((await orders.cursor(matchAll)).list).toEqual(EXACT);
    expect(await orders.single(matchAll)).toEqual(EXACT[0]);
    expect(await readAll(await orders.stream(matchAll))).toEqual([
      { id: 'o-1', member: '9007199254740993' },
      { id: 'o-2', member: '9007199254740992' },
    ]);
  });

  it('sends a value read from a row back as the number it spells', async () => {
    const { requests } = service(() => json('{"count":1,"exact":true}'));
    const orders = new DatasetClient(client()).dataset('shop', 'orders');
    await orders.count({ filter: filter.eq('member', '9007199254740993') });
    expect(requests[1]!.text).toContain('"value":9007199254740993');
  });

  it("sends a filter's value saved as a number as it was saved", async () => {
    const { requests } = service(() => json('{"count":1,"exact":true}'));
    const orders = new DatasetClient(client()).dataset('shop', 'orders');
    await orders.count({
      filter: filter.and([
        filter.eq('member', 42),
        filter.gt('member', 9007199254740992),
      ]),
    });
    expect(requests[1]!.body).toMatchObject({
      filter: {
        operands: [
          { field: 'member', value: 42 },
          { field: 'member', value: 9007199254740992 },
        ],
      },
    });
  });

  it("reads an aggregation's group key and stored value of such a field as its digits, a computed one as a number", async () => {
    const { requests } = service(() =>
      json(
        '{"rows":[{"m":9007199254740993,"any":9007199254740993,"n":2},' +
          '{"m":9007199254740992,"any":9007199254740992,"n":1},' +
          '{"m":42,"any":42,"n":5}]}',
      ),
    );
    const orders = new DatasetClient(client()).dataset('shop', 'orders');
    const result = await orders.aggregate({
      filter: filter.gt('member', '9007199254740992'),
      groupBy: [aggregation.terms('member', 'm')],
      metrics: [aggregation.any('member', 'any'), aggregation.count('n')],
    });
    expect(result.rows).toEqual([
      { m: '9007199254740993', any: '9007199254740993', n: 2 },
      { m: '9007199254740992', any: '9007199254740992', n: 1 },
      { m: 42, any: 42, n: 5 },
    ]);
    expect(requests[1]!.text).toContain('"value":9007199254740992');
  });

  it('marks an integer inside an element, under a map key and in an array of them', async () => {
    const nested = descriptor(
      [
        { path: 'lines', types: [QueryValueTypes.OBJECT], kind: 'array' },
        {
          path: 'lines.sku',
          types: [QueryValueTypes.INTEGER],
          scope: 'lines',
        },
        { path: 'codes', types: [QueryValueTypes.INTEGER], kind: 'array' },
        { path: 'totals.net', types: [QueryValueTypes.INTEGER] },
        { path: 'totals.gross', types: [QueryValueTypes.INTEGER] },
        // An integer, or an object holding one.
        {
          path: 'price',
          types: [QueryValueTypes.INTEGER, QueryValueTypes.OBJECT],
          kind: 'union',
        },
        { path: 'price.cents', types: [QueryValueTypes.INTEGER] },
      ],
      {
        elements: [{ path: 'lines', filter: true, aggregate: true }],
        dynamic: [
          {
            pattern: 'attributes.{key}',
            types: [QueryValueTypes.INTEGER],
            kind: QueryValueKind.SCALAR,
            nullable: true,
          },
          {
            pattern: 'labels.{key}',
            types: [QueryValueTypes.DECIMAL],
            kind: QueryValueKind.SCALAR,
            nullable: true,
          },
        ],
      } as unknown as Partial<QueryModelDescriptor>,
    );
    service(
      () =>
        json(
          '{"list":[{"lines":[{"sku":9007199254740993}],' +
            '"codes":[9007199254740993],' +
            '"totals":{"net":9007199254740993,"gross":9007199254740993},' +
            '"price":9007199254740993,' +
            '"attributes":{"weight":9007199254740993},' +
            '"labels":{"ratio":9007199254740993}},' +
            '{"price":{"cents":9007199254740993}}],"limited":false}',
        ),
      () => json(JSON.stringify(nested)),
    );
    const rows = new DatasetClient(client()).dataset('shop', 'orders');
    expect((await rows.list(matchAll)).list).toEqual([
      {
        lines: [{ sku: '9007199254740993' }],
        codes: ['9007199254740993'],
        totals: { net: '9007199254740993', gross: '9007199254740993' },
        price: '9007199254740993',
        attributes: { weight: '9007199254740993' },
        // A decimal pattern, past a double (#9023).
        labels: { ratio: '9007199254740993' },
      },
      { price: { cents: '9007199254740993' } },
    ]);
  });

  it('marks a field inside an element its descriptor names only by the field’s scope', async () => {
    service(
      () =>
        json('{"list":[{"lines":[{"sku":9007199254740993}]}],"limited":false}'),
      () =>
        json(
          JSON.stringify(
            descriptor([
              {
                path: 'lines.sku',
                types: [QueryValueTypes.INTEGER],
                scope: 'lines',
              },
            ]),
          ),
        ),
    );
    const rows = new DatasetClient(client()).dataset('shop', 'orders');
    expect((await rows.list(matchAll)).list).toEqual([
      { lines: [{ sku: '9007199254740993' }] },
    ]);
  });

  it('keeps a value exact where a query names its field by an alias', async () => {
    const aliased = descriptor([
      {
        path: 'member',
        types: [QueryValueTypes.INTEGER],
        aliases: ['memberId'],
      } as Field,
    ]);
    const { requests } = service(
      () => json('{"rows":[{"m":9007199254740993,"n":1}]}'),
      () => json(JSON.stringify(aliased)),
    );
    const orders = new DatasetClient(client()).dataset('shop', 'orders');
    const result = await orders.aggregate({
      filter: filter.eq('memberId', '9007199254740993'),
      groupBy: [aggregation.terms('memberId', 'm')],
      metrics: [aggregation.count('n')],
    });
    expect(result.rows).toEqual([{ m: '9007199254740993', n: 1 }]);
    expect(requests[1]!.text).toContain('"value":9007199254740993');
  });

  it('refuses a descriptor that names no fields or no types as an answer it cannot read', async () => {
    for (const unreadable of [
      { model: 'dataset' },
      { model: 'dataset', fields: [{ path: 'member' }] },
      { model: 'dataset', fields: [], dynamic: [{ pattern: 'a.{key}' }] },
      { model: 'dataset', fields: [], dynamic: [{ types: ['integer'] }] },
      { model: 'dataset', fields: [], dynamic: {} },
      { model: 'dataset', fields: [{ types: ['integer'] }] },
      {
        model: 'dataset',
        fields: [{ path: 'member', types: ['integer'], aliases: 'memberId' }],
      },
      { model: 'dataset', fields: [], elements: {} },
      { model: 'dataset', fields: [], elements: [{}] },
      { model: 'dataset', fields: [{ path: 'a', types: [], scope: 5 }] },
      {
        model: 'dataset',
        fields: [],
        dynamic: [{ pattern: 'a.{key}', types: [], excludedKeys: 'count' }],
      },
      {
        model: 'dataset',
        fields: [],
        dynamic: [{ pattern: 'a.{key}', types: [], excludedKeys: ['count'] }],
      },
      { model: 'dataset', fields: [null] },
    ]) {
      service(
        () => json(`{"list":${ROWS},"limited":false}`),
        () => json(JSON.stringify(unreadable)),
      );
      await expect(
        new DatasetClient(client()).dataset('shop', 'orders').list(matchAll),
      ).rejects.toMatchObject({
        status: 502,
        code: FrameworkErrorCodes.QUERY_FAILED,
        retry: 'none',
      });
    }
  });

  it('reads a map key its pattern excludes by its own declaration, not the pattern’s', async () => {
    const mapped = descriptor(
      [
        { path: 'attributes.ratio', types: [QueryValueTypes.DECIMAL] },
        { path: 'attributes.count', types: [QueryValueTypes.INTEGER] },
      ],
      {
        dynamic: [
          {
            pattern: 'attributes.{key}',
            types: [QueryValueTypes.INTEGER],
            kind: QueryValueKind.SCALAR,
            nullable: true,
            excludedKeys: [['count', 'ratio']],
          },
        ],
      } as unknown as Partial<QueryModelDescriptor>,
    );
    service(
      () =>
        json(
          '{"list":[{"attributes":{"ratio":9007199254740993,' +
            '"count":9007199254740993,"weight":9007199254740993}}],"limited":false}',
        ),
      () => json(JSON.stringify(mapped)),
    );
    const rows = new DatasetClient(client()).dataset('shop', 'orders');
    expect((await rows.list(matchAll)).list).toEqual([
      {
        attributes: {
          // A decimal, past a double (#9023).
          ratio: '9007199254740993',
          count: '9007199254740993',
          weight: '9007199254740993',
        },
      },
    ]);
  });

  it('leaves a field that may also hold a string as JSON reads it', async () => {
    const { requests } = service(
      request =>
        json(
          (request.body as { kind: string }).kind === 'count'
            ? '{"count":0,"exact":true}'
            : '{"list":[{"code":9007199254740993}],"limited":false}',
        ),
      () =>
        json(
          JSON.stringify(
            descriptor([
              {
                path: 'code',
                types: [QueryValueTypes.INTEGER, QueryValueTypes.STRING],
                kind: 'union',
              },
            ]),
          ),
        ),
    );
    const rows = new DatasetClient(client()).dataset('shop', 'orders');
    expect((await rows.list(matchAll)).list).toEqual([
      { code: 9007199254740992 },
    ]);
    await rows.count({ filter: filter.eq('code', '123') });
    expect(requests[2]!.text).toContain('"value":"123"');
  });

  it('reads as earlier versions did where nothing serves the descriptor, and asks once', async () => {
    // What a gateway answers a route or a method it does not pass on: as
    // text, or as JSON with no error code (Spring Cloud Gateway's, say).
    const unrouted = [
      () => new Response('Not Found', { status: 404 }),
      () => new Response('Method Not Allowed', { status: 405 }),
      () =>
        new Response(
          '{"timestamp":"2026-12-12T00:00:00Z","path":"/x","status":404,"error":"Not Found"}',
          { status: 404, headers: { 'Content-Type': 'application/json' } },
        ),
    ];
    for (const answer of unrouted) {
      const { requests } = service(
        () => json(`{"list":${ROWS},"limited":false}`),
        answer,
      );
      const orders = new DatasetClient(client()).dataset('shop', 'orders');
      // An integer past 2^53 rounds, as on `main`.
      const plain = [
        { id: 'o-1', member: 9007199254740992, paid: true, price: 1.5 },
        { id: 'o-2', member: 9007199254740992, paid: false, price: 2 },
        { id: 'o-3', member: 42, paid: true, price: null },
      ];
      expect((await orders.list(matchAll)).list).toEqual(plain);
      expect((await orders.list(matchAll)).list).toEqual(plain);
      expect(sent(requests)).toEqual([
        ['GET', PATH, undefined],
        ['POST', PATH, 'list'],
        ['POST', PATH, 'list'],
      ]);
    }
  });

  it.each([
    [404, '{"code":"NOT_FOUND","message":"no route"}', ''],
    [404, '{"status":404,"code":"NOT_FOUND"}', ''],
    [405, '{"status":405,"code":"NO_METHOD","detail":"GET?"}', ' GET?'],
  ])(
    'fails a read whose descriptor is answered %i %s, naming its route, and asks again',
    async (status, body, said) => {
      // Whose code it is does not matter here: read without marks, an integer
      // past 2^53 would be another number with nothing to tell it by, for as
      // long as this client lives after one such answer of a route reload.
      let served = false;
      const { requests } = service(
        () => json(`{"list":${ROWS},"limited":false}`),
        () =>
          served
            ? json(JSON.stringify(ORDERS), { ETag: '"sha256:1"' })
            : new Response(body, { status }),
      );
      const orders = new DatasetClient(client()).dataset('shop', 'orders');
      await expect(orders.list(matchAll)).rejects.toMatchObject({
        name: 'WowProblemError',
        status,
        code: (JSON.parse(body) as { code: string }).code,
        problem: {
          detail: `The dataset's descriptor, which its numbers are read by, was not served (GET ${PATH}).${said}`,
        },
      });
      served = true;
      expect((await orders.list(matchAll)).list).toEqual(EXACT);
      expect(requests.map(request => request.method)).toEqual([
        'GET',
        'GET',
        'POST',
      ]);
    },
  );

  it('keeps the marks of a descriptor it read when a later read of it is not served', async () => {
    let served = true;
    service(
      () => json(`{"list":${ROWS},"limited":false}`),
      () =>
        served
          ? json(JSON.stringify(ORDERS), { ETag: '"sha256:1"' })
          : new Response('Not Found', { status: 404 }),
    );
    const orders = new DatasetClient(client()).dataset('shop', 'orders');
    await orders.describe();
    // A route reload answers one revalidation 404 with no code.
    served = false;
    await expect(orders.describe('sha256:1')).rejects.toMatchObject({
      status: 404,
    });
    expect((await orders.list(matchAll)).list).toEqual(EXACT);
  });

  it('fails a read whose descriptor a Wow service refuses, a server fails or no server answers', async () => {
    const answers: (() => Response)[] = [
      () => problemResponse(404, FrameworkErrorCodes.QUERY_DATASET_NOT_FOUND),
      // A Wow problem that names its code by its type alone.
      () =>
        new Response(
          JSON.stringify({
            type: `urn:wow:error:${FrameworkErrorCodes.QUERY_DATASET_NOT_FOUND}`,
            title: 'Not Found',
            status: 404,
          }),
          {
            status: 404,
            headers: { 'Content-Type': 'application/problem+json' },
          },
        ),
      () => new Response('Forbidden', { status: 403 }),
      () => new Response('Server Error', { status: 500 }),
      () => {
        throw new TypeError('fetch failed');
      },
    ];
    for (const answer of answers) {
      const { requests } = service(
        () => json(`{"list":${ROWS},"limited":false}`),
        answer,
      );
      await expect(
        new DatasetClient(client()).dataset('shop', 'orders').list(matchAll),
      ).rejects.toBeDefined();
      expect(requests.map(request => request.method)).toEqual(['GET']);
    }
  });

  it('a query client that is not a dataset’s sends its query alone', async () => {
    const { requests } = stubFetch(() =>
      json(`{"list":${ROWS},"limited":false}`),
    );
    await new QueryModelClient('/shop/order/snapshot/query', client()).list(
      matchAll,
    );
    expect(sent(requests)).toEqual([
      ['POST', '/shop/order/snapshot/query', 'list'],
    ]);
  });

  it('a query client that is not a dataset’s reads exactly what it was made to (#9015)', () => {
    const generated = new QueryModelClient(
      '/shop/order/snapshot/query',
      client(),
      { state: { amount: true, lines: { '*': { price: true } } } },
    );
    expect(generated.readsNumberExactly('state.amount')).toBe(true);
    expect(generated.readsNumberExactly('state.lines.price')).toBe(true);
    expect(generated.readsNumberExactly('state.name')).toBe(false);
    expect(
      new QueryModelClient(
        '/shop/order/snapshot/query',
        client(),
      ).readsNumberExactly('state.amount'),
    ).toBe(false);
  });

  it('takes the marks of each new descriptor the client reads', async () => {
    const republished = descriptor([
      { path: 'member', types: [QueryValueTypes.INTEGER] },
      { path: 'points', types: [QueryValueTypes.INTEGER] },
    ]);
    let current = ORDERS;
    service(
      () =>
        json(
          '{"list":[{"member":9007199254740993,"points":9007199254740993}],"limited":false}',
        ),
      () => json(JSON.stringify(current)),
    );
    const orders = new DatasetClient(client()).dataset('shop', 'orders');
    expect((await orders.list(matchAll)).list).toEqual([
      { member: '9007199254740993', points: 9007199254740992 },
    ]);
    current = republished;
    await orders.describe('sha256:1');
    expect((await orders.list(matchAll)).list).toEqual([
      { member: '9007199254740993', points: '9007199254740993' },
    ]);
  });

  it('reads the descriptor whole when a describe answered only that it is unchanged', async () => {
    const { requests } = stubFetch(request => {
      if (request.method === 'POST')
        return json(`{"list":${ROWS},"limited":false}`);
      return request.headers.has('If-None-Match')
        ? new Response(null, { status: 304, headers: { ETag: '"sha256:1"' } })
        : json(JSON.stringify(ORDERS));
    });
    const orders = new DatasetClient(client()).dataset('shop', 'orders');
    expect(await orders.describe('sha256:1')).toMatchObject({
      notModified: true,
    });
    expect((await orders.list(matchAll)).list).toEqual(EXACT);
    expect(
      requests.map(request => [
        request.method,
        request.headers.get('If-None-Match'),
      ]),
    ).toEqual([
      ['GET', '"sha256:1"'],
      ['GET', null],
      ['POST', null],
    ]);
  });

  it('fails a read whose descriptor cannot be read, rather than read it rounded, and describes again on the next', async () => {
    let failing = true;
    const { requests } = service(
      () => json(`{"list":${ROWS},"limited":false}`),
      () =>
        failing
          ? problemResponse(503, FrameworkErrorCodes.QUERY_BUSY)
          : json(JSON.stringify(ORDERS)),
    );
    const orders = new DatasetClient(client()).dataset('shop', 'orders');
    await expect(orders.list(matchAll)).rejects.toMatchObject({
      status: 503,
      code: FrameworkErrorCodes.QUERY_BUSY,
    });
    failing = false;
    expect((await orders.list(matchAll)).list).toEqual(EXACT);
    expect(sent(requests)).toEqual([
      ['GET', PATH, undefined],
      ['GET', PATH, undefined],
      ['POST', PATH, 'list'],
    ]);
  });

  it('describes as the read: in its space, and cancelled by its signal', async () => {
    const { requests } = service(() =>
      json(`{"list":${ROWS},"limited":false}`),
    );
    await new DatasetClient(client())
      .dataset('shop', 'orders')
      .list(matchAll, { space: 's1' });
    expect(requests.map(request => request.headers.get('Wow-Space'))).toEqual([
      's1',
      's1',
    ]);

    const cancel = new AbortController();
    const hanging = stubFetch(hangUntilAborted);
    const read = new DatasetClient(client())
      .dataset('shop', 'orders')
      .list(matchAll, { signal: cancel.signal });
    await vi.waitFor(() => expect(hanging.requests).toHaveLength(1));
    cancel.abort();
    await expect(read).rejects.toBeDefined();
    expect(hanging.requests.map(request => request.method)).toEqual(['GET']);
  });

  it("reads with the caller's own marks when it passes them, and none with {}", async () => {
    const { requests } = service(() =>
      json(`{"list":${ROWS},"limited":false}`),
    );
    const datasets = new DatasetClient(client());
    expect(
      (await datasets.dataset('shop', 'orders', {}).list(matchAll)).list,
    ).toEqual([
      { id: 'o-1', member: 9007199254740992, paid: true, price: 1.5 },
      { id: 'o-2', member: 9007199254740992, paid: false, price: 2 },
      { id: 'o-3', member: 42, paid: true, price: null },
    ]);
    expect(
      (await datasets.dataset('shop', 'orders', { price: true }).list(matchAll))
        .list[0],
    ).toEqual({
      id: 'o-1',
      member: 9007199254740992,
      paid: true,
      price: '1.5',
    });
    expect(sent(requests)).toEqual([
      ['POST', PATH, 'list'],
      ['POST', PATH, 'list'],
    ]);
  });

  describe('over the descriptor a dataset’s query route writes', () => {
    // Written by `TypeScriptDatasetDescriptorTest` of `:query` from the
    // gateway's HTTP description in the route's own mapper, and held to it.
    const written = JSON.parse(
      readFileSync(
        new URL('./fixtures/dataset-descriptor.json', import.meta.url),
        'utf8',
      ),
    ) as Record<string, unknown>;
    const ROW =
      '{"list":[{"id":"o-1","tenant":"t","member":9007199254740993,' +
      '"lines":[{"sku":9007199254740993},{"sku":42}],' +
      '"attributes":{"count":9007199254740993,"weight":9007199254740993,"small":7}},' +
      '{"id":"o-2","tenant":"t","member":42,"lines":[],"attributes":{}}],"limited":false}';
    const READ = [
      {
        id: 'o-1',
        tenant: 't',
        member: '9007199254740993',
        lines: [{ sku: '9007199254740993' }, { sku: 42 }],
        attributes: {
          count: '9007199254740993',
          weight: '9007199254740993',
          small: 7,
        },
      },
      { id: 'o-2', tenant: 't', member: 42, lines: [], attributes: {} },
    ];

    async function read(served: unknown) {
      const { requests } = service(
        request =>
          json(
            (request.body as { kind: string }).kind === 'aggregate'
              ? '{"rows":[{"m":9007199254740993},{"m":42}]}'
              : ROW,
          ),
        () => json(JSON.stringify(served)),
      );
      const rows = new DatasetClient(client()).dataset('shop', 'orders');
      const list = (await rows.list(matchAll)).list;
      const aggregate = await rows.aggregate({
        filter: filter.eq('memberId', '9007199254740993'),
        groupBy: [aggregation.terms('memberId', 'm')],
        metrics: [aggregation.count('n')],
      });
      return { list, rows: aggregate.rows, body: requests[2]!.text };
    }

    it('reads each shape it holds: an aliased field, a field scoped to its element, a map key and the key it excludes', async () => {
      expect(written.model).toBe('dataset');
      const { list, rows, body } = await read(written);
      expect(list).toEqual(READ);
      expect(rows).toEqual([{ m: '9007199254740993' }, { m: 42 }]);
      expect(body).toContain('"value":9007199254740993');
    });

    it('reads it the same with each absent member written null', async () => {
      const nulled = {
        ...written,
        fields: (written.fields as Record<string, unknown>[]).map(field => ({
          ...field,
          scope: field.scope ?? null,
          aliases: (field.aliases as string[]).length ? field.aliases : null,
        })),
        dynamic: (written.dynamic as Record<string, unknown>[]).map(entry => ({
          ...entry,
          semantic: null,
        })),
      };
      expect((await read(nulled)).list).toEqual(READ);
      for (const member of ['dynamic', 'elements'] as const) {
        const without = { ...written, [member]: null };
        expect((await read(without)).list).toHaveLength(2);
      }
      const unexcluded = {
        ...written,
        dynamic: (written.dynamic as Record<string, unknown>[]).map(entry => ({
          ...entry,
          excludedKeys: null,
        })),
      };
      expect((await read(unexcluded)).list).toHaveLength(2);
    });

    it('reads it the same with members it does not know, wherever they are', async () => {
      const newer = {
        ...written,
        future: { anything: [1] },
        fields: (written.fields as Record<string, unknown>[]).map(field => ({
          ...field,
          future: 'x',
        })),
        dynamic: (written.dynamic as Record<string, unknown>[]).map(entry => ({
          ...entry,
          future: null,
          // A member a dynamic entry does not have today, of any shape.
          aliases: 5,
        })),
        elements: (written.elements as Record<string, unknown>[]).map(
          element => ({ ...element, future: true }),
        ),
      };
      expect(await read(newer)).toEqual(await read(written));
    });
  });
});
