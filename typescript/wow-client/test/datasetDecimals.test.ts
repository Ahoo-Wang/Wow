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

import { afterEach, describe, expect, it, vi } from 'vitest';
import { DatasetClient } from '../src/index.js';
import {
  aggregation,
  filter,
  QueryModels,
  QueryValueKind,
  QueryValueTypes,
  type QueryModelDescriptor,
} from '../src/dsl.js';
import {
  readAll,
  sseResponse,
  stubFetch,
  testFetcher,
  type SentRequest,
} from './fixtures/fetchStub.js';

/**
 * A dataset's decimals, read as its descriptor declares them (#9023).
 * ClickHouse writes a `Decimal` with every digit and the server keeps them;
 * a `decimal` field's value is read as its exact text only where a double
 * does not hold it, and as the `number` it always was otherwise. ClickHouse
 * writes a `Float32` or `Float64` as its shortest text, which a double
 * always holds, so a float stays a number though the descriptor declares it
 * `decimal` too. A kept text is written in plain digits.
 */

const client = () => ({ fetcher: testFetcher() });

const ORDERS = {
  model: QueryModels.DATASET,
  version: 'sha256:1',
  fields: [
    { path: 'id', types: [QueryValueTypes.STRING] },
    { path: 'amount', types: [QueryValueTypes.DECIMAL] },
    { path: 'member', types: [QueryValueTypes.INTEGER] },
    {
      path: 'code',
      types: [QueryValueTypes.DECIMAL, QueryValueTypes.STRING],
      kind: 'union',
    },
  ].map(field => ({
    kind: QueryValueKind.SCALAR,
    nullable: true,
    project: true,
    aliases: [],
    ...field,
  })),
  elements: [],
  dynamic: [],
} as unknown as QueryModelDescriptor;

const json = (text: string) =>
  new Response(text, { headers: { 'Content-Type': 'application/json' } });

function service(answer: (request: SentRequest) => Response) {
  return stubFetch(request =>
    request.method === 'GET' ? json(JSON.stringify(ORDERS)) : answer(request),
  );
}

const listOf = (values: readonly string[], field = 'amount') =>
  json(
    `{"list":[${values.map(value => `{"${field}":${value}}`).join(',')}],"limited":false}`,
  );

const matchAll = { filter: filter.matchAll() };

afterEach(() => vi.unstubAllGlobals());

describe("a dataset's decimals, read as its descriptor declares them (#9023)", () => {
  it('reads a Decimal(38,4) of 20 significant digits as its text, and sends it back as the number it spells', async () => {
    const { requests } = service(request =>
      (request.body as { kind: string }).kind === 'list'
        ? listOf(['1234567890123456.7890', '-1234567890123456.7890'])
        : json('{"count":1,"exact":true}'),
    );
    const orders = new DatasetClient(client()).dataset('shop', 'orders');
    const [read, negative] = (await orders.list(matchAll)).list as {
      amount: string;
    }[];
    expect(read).toEqual({ amount: '1234567890123456.7890' });
    expect(negative).toEqual({ amount: '-1234567890123456.7890' });
    await orders.count({
      filter: filter.and([
        filter.eq('amount', read!.amount),
        filter.isIn('amount', [read!.amount, 1.5]),
        filter.between('amount', negative!.amount, read!.amount),
      ]),
    });
    const sent = requests[2]!.text!;
    expect(sent).toContain('"value":1234567890123456.7890');
    expect(sent).toContain('"values":[1234567890123456.7890,1.5]');
    expect(sent).toContain(
      '"lowerBound":-1234567890123456.7890,"upperBound":1234567890123456.7890',
    );
  });

  it('keeps every value a double holds the number it was: a float as the server writes it, a decimal of few digits', async () => {
    const texts = [
      '1E-7',
      '1E+21',
      '0.1',
      '10000000000000000',
      '0.30000000000000004',
      '1.7976931348623157E+308',
      '5E-324',
      '0.33333334',
      '3.4028235E+38',
      '1.5000',
      '-0.000025',
      '9007199254740994',
    ];
    service(() => listOf(texts));
    const orders = new DatasetClient(client()).dataset('shop', 'orders');
    const read = (await orders.list(matchAll)).list.map(
      row => (row as { amount: unknown }).amount,
    );
    expect(read).toEqual(texts.map(Number));
    for (const value of read) expect(typeof value).toBe('number');
  });

  it('reads a value a double does not hold as its text, in plain digits with its scale', async () => {
    service(() =>
      listOf([
        '9007199254740993',
        '123456789012345678.9012',
        '1.23456789012345678901E-7',
        '-1.00000000000000000001E+3',
      ]),
    );
    const orders = new DatasetClient(client()).dataset('shop', 'orders');
    expect((await orders.list(matchAll)).list).toEqual([
      { amount: '9007199254740993' },
      { amount: '123456789012345678.9012' },
      { amount: '0.000000123456789012345678901' },
      { amount: '-1000.00000000000000001' },
    ]);
  });

  it('reads them so where the descriptor declares decimals alone', async () => {
    stubFetch(request =>
      request.method === 'GET'
        ? json(
            JSON.stringify({
              ...ORDERS,
              fields: ORDERS.fields.filter(field => field.path === 'amount'),
            }),
          )
        : listOf(['123456789012345678.9012', '0.1']),
    );
    const orders = new DatasetClient(client()).dataset('shop', 'orders');
    expect((await orders.list(matchAll)).list).toEqual([
      { amount: '123456789012345678.9012' },
      { amount: 0.1 },
    ]);
  });

  it('reads a decimal under a map key its pattern declares, not a key it excludes or a pattern of strings', async () => {
    stubFetch(request =>
      request.method === 'GET'
        ? json(
            JSON.stringify({
              ...ORDERS,
              fields: [],
              dynamic: [
                {
                  pattern: 'rates.{key}',
                  types: [QueryValueTypes.DECIMAL],
                  kind: QueryValueKind.SCALAR,
                  excludedKeys: [['note']],
                },
                {
                  pattern: 'tags.{key}',
                  types: [QueryValueTypes.STRING],
                  kind: QueryValueKind.SCALAR,
                },
              ],
            }),
          )
        : json(
            '{"list":[{"rates":{"fx":123456789012345678.9012,"note":123456789012345678.9012},' +
              '"tags":{"x":123456789012345678.9012}}],"limited":false}',
          ),
    );
    const orders = new DatasetClient(client()).dataset('shop', 'orders');
    expect((await orders.list(matchAll)).list).toEqual([
      {
        rates: { fx: '123456789012345678.9012', note: 123456789012345680 },
        tags: { x: 123456789012345680 },
      },
    ]);
  });

  it('reads a decimal by its alias, inside an array, and in a field that may hold an integer or a decimal', async () => {
    const { requests } = stubFetch(request =>
      request.method === 'GET'
        ? json(
            JSON.stringify({
              ...ORDERS,
              fields: [
                {
                  ...ORDERS.fields[1],
                  path: 'total',
                  aliases: ['grandTotal'],
                },
                { ...ORDERS.fields[1], path: 'rates', kind: 'array' },
                {
                  ...ORDERS.fields[1],
                  path: 'either',
                  types: [QueryValueTypes.INTEGER, QueryValueTypes.DECIMAL],
                },
              ],
            }),
          )
        : (request.body as { kind: string }).kind === 'list'
          ? json(
              '{"list":[{"total":123456789012345678.9012,' +
                '"rates":[123456789012345678.9012,0.1],' +
                '"either":9007199254740994},' +
                '{"either":123456789012345678.9012},{"either":0.5}],"limited":false}',
            )
          : json('{"count":1,"exact":true}'),
    );
    const orders = new DatasetClient(client()).dataset('shop', 'orders');
    expect((await orders.list(matchAll)).list).toEqual([
      {
        total: '123456789012345678.9012',
        rates: ['123456789012345678.9012', 0.1],
        // A safe integer's reading: past 2^53 is its digits, though a double holds it.
        either: '9007199254740994',
      },
      { either: '123456789012345678.9012' },
      { either: 0.5 },
    ]);
    await orders.count({
      filter: filter.eq('grandTotal', '123456789012345678.9012'),
    });
    expect(requests[2]!.text).toContain('"value":123456789012345678.9012');
  });

  it('reads a cursor, a single row and a stream so', async () => {
    service(request => {
      const kind = (request.body as { kind: string }).kind;
      if (kind === 'cursor')
        return json(
          '{"list":[{"amount":123456789012345678.9012},{"amount":0.1}],"nextCursor":null}',
        );
      if (kind === 'single') return json('{"amount":123456789012345678.9012}');
      return sseResponse(
        'event:row\ndata:{"amount":123456789012345678.9012}\n\n' +
          'event:row\ndata:{"amount":0.1}\n\n' +
          'event:end\ndata:{"reason":"complete"}\n\n',
      );
    });
    const orders = new DatasetClient(client()).dataset('shop', 'orders');
    expect((await orders.cursor(matchAll)).list).toEqual([
      { amount: '123456789012345678.9012' },
      { amount: 0.1 },
    ]);
    expect(await orders.single(matchAll)).toEqual({
      amount: '123456789012345678.9012',
    });
    expect(await readAll(await orders.stream(matchAll))).toEqual([
      { amount: '123456789012345678.9012' },
      { amount: 0.1 },
    ]);
  });

  it('says it reads a decimal field exactly, once described', async () => {
    service(() => listOf([]));
    const orders = new DatasetClient(client()).dataset('shop', 'orders');
    expect(orders.readsNumberExactly('amount')).toBe(false);
    await orders.describe();
    expect(orders.readsNumberExactly('amount')).toBe(true);
    expect(orders.readsNumberExactly('code')).toBe(false);
  });

  it('leaves a field that may also hold a string, and an integer field, as before', async () => {
    service(() =>
      json(
        '{"list":[{"code":123456789012345678.9012,"member":9007199254740994}],"limited":false}',
      ),
    );
    const orders = new DatasetClient(client()).dataset('shop', 'orders');
    expect((await orders.list(matchAll)).list).toEqual([
      // A number past 2^53 that is no safe integer is its digits (#8975).
      { code: 123456789012345680, member: '9007199254740994' },
    ]);
  });

  it('reads every number as JSON does where the caller gives `{}`', async () => {
    service(() => listOf(['123456789012345678.9012']));
    const orders = new DatasetClient(client()).dataset('shop', 'orders', {});
    expect((await orders.list(matchAll)).list).toEqual([
      { amount: 123456789012345680 },
    ]);
  });

  it("reads a group key, a stored value and a MIN, MAX or SUM as the field's own values", async () => {
    service(() =>
      json(
        '{"rows":[{"k":123456789012345678.9012,"first":123456789012345678.9012,' +
          '"sum":123456789012345678.9012,"min":9007199254740993,"max":1.5,"n":2},' +
          '{"k":0.1,"first":0.1,"sum":0.1,"min":0.1,"max":0.1,"n":1}]}',
      ),
    );
    const orders = new DatasetClient(client()).dataset('shop', 'orders');
    const result = await orders.aggregate({
      filter: filter.matchAll(),
      groupBy: [aggregation.terms('amount', 'k')],
      metrics: [
        aggregation.first('amount', 'first'),
        aggregation.sum(aggregation.field('amount'), 'sum'),
        aggregation.min(aggregation.field('amount'), 'min'),
        aggregation.max(aggregation.field('amount'), 'max'),
        aggregation.count('n'),
      ],
    });
    expect(result.rows).toEqual([
      {
        k: '123456789012345678.9012',
        first: '123456789012345678.9012',
        sum: '123456789012345678.9012',
        min: '9007199254740993',
        max: 1.5,
        n: 2,
      },
      { k: 0.1, first: 0.1, sum: 0.1, min: 0.1, max: 0.1, n: 1 },
    ]);
  });
});
