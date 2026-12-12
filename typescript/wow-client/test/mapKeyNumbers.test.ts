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
import {
  type AggregateType,
  DatasetClient,
  SnapshotQueryClient,
  textNumbersBy,
  textNumbersOr,
  type TextNumbers,
} from '../src/index.js';
import {
  aggregation,
  type AggregationQuery,
  filter,
  type FilterExpression,
  QueryModels,
  QueryValueKind,
  QueryValueTypes,
  type QueryModelDescriptor,
} from '../src/dsl.js';
import { numberMarkAt, parseJson, pastSafeIntegers } from '../src/exactJson.js';
import { stubFetch, testFetcher } from './fixtures/fetchStub.js';

// A `'*'` mark is every value of a map as well as every item of an array: the
// parser takes it for any member name an object's own marks do not name
// (`child`). A path names a map's key as a member, and crosses an array's
// items without naming them, so a path through a map key a `'*'` covers is
// marked as a row under it is read (#9030): a filter's operand on it goes as
// the number it spells, which the server compares an integer field with
// (`400 wow.query.value-mismatch` for a string), and a group's key or a
// metric's value on it is read exactly.

const KEY = '9007199254740993';
const NEXT = '9007199254740992';

afterEach(() => vi.unstubAllGlobals());

/** A recursive value: a number read exactly, or an array or a map of such values. */
const VALUE: TextNumbers = textNumbersOr({ '*': () => VALUE });

/** A tree whose `amount` is exact, and whose `children` are a list or a map of trees. */
const TREE: TextNumbers = { amount: true, children: { '*': () => TREE } };

describe('the marks of a path through a map key (#9030)', () => {
  it.each([
    [
      'a map of exact numbers',
      { attributes: { '*': true } },
      'attributes.weight',
      true,
    ],
    [
      'a map of numbers read past 2^53',
      { attributes: { '*': pastSafeIntegers() } },
      'attributes.weight',
      pastSafeIntegers(),
    ],
    ['a map in a map', { a: { '*': { b: { '*': true } } } }, 'a.x.b.y', true],
    ['a map of objects', { m: { '*': { amount: true } } }, 'm.k.amount', true],
    ['a map of arrays of numbers', { m: { '*': { '*': true } } }, 'm.k', true],
    [
      'a map of arrays of objects',
      { m: { '*': { '*': { amount: true } } } },
      'm.k.amount',
      true,
    ],
    [
      'an array of maps',
      { lines: { '*': { attrs: { '*': true } } } },
      'lines.attrs.weight',
      true,
    ],
    [
      'a map of a number or its object',
      { v: textNumbersOr({ '*': true }) },
      'v.k',
      true,
    ],
    [
      'a map in an object a member chooses',
      { e: textNumbersBy('kind', { a: { m: { '*': true } }, b: {} }) },
      'e.m.k',
      true,
    ],
    ['a map of recursive trees', { t: TREE }, 't.children.x.amount', true],
    ['a list of recursive trees', { t: TREE }, 't.children.amount', true],
    ['a recursive value', { v: VALUE }, 'v', true],
    ['a recursive value, a key deep', { v: VALUE }, 'v.x.y.z', true],
  ] as const)('marks %s', (_, marks, path, expected) => {
    expect(numberMarkAt(marks as TextNumbers, path)).toEqual(expected);
  });

  it.each([
    // An own member is read by its own marks, never the `'*'` beside it:
    // a dataset's key its pattern excludes.
    [
      'a key its object names',
      { attributes: { '*': true, color: {} } },
      'attributes.color',
    ],
    // A path is read segment by segment, as the server reads it: a key
    // holding a dot is no path.
    ['a key holding a dot', { attributes: { '*': true } }, 'attributes.a.b'],
    [
      'an unmarked member of a map’s objects',
      { m: { '*': { amount: true } } },
      'm.k.note',
    ],
    // A map key that names an object is not a number.
    ['a map key naming an object', { m: { '*': { amount: true } } }, 'm.k'],
    ['a tree’s unmarked member', { t: TREE }, 't.children.x.name'],
  ] as const)('leaves %s unmarked', (_, marks, path) => {
    expect(numberMarkAt(marks as TextNumbers, path)).toBeUndefined();
  });

  it('marks what the parser reads exactly, on every path the rows above name', () => {
    const marks: TextNumbers = {
      attributes: { '*': true, color: {} },
      m: { '*': { amount: true } },
      lines: { '*': { attrs: { '*': true }, amount: true } },
    };
    const row = parseJson(
      `{"attributes":{"weight":${KEY},"color":${KEY},"*":${KEY}},` +
        `"m":{"k":{"amount":${KEY}}},` +
        `"lines":[{"attrs":{"weight":${KEY}},"amount":${KEY}}]}`,
      marks,
    ) as {
      attributes: Record<string, unknown>;
      m: { k: { amount: unknown } };
      lines: [{ attrs: { weight: unknown }; amount: unknown }];
    };
    const read: readonly [string, unknown][] = [
      ['attributes.weight', row.attributes.weight],
      ['attributes.color', row.attributes.color],
      ['attributes.*', row.attributes['*']],
      ['m.k.amount', row.m.k.amount],
      ['lines.attrs.weight', row.lines[0].attrs.weight],
      ['lines.amount', row.lines[0].amount],
    ];
    for (const [path, value] of read)
      expect(numberMarkAt(marks, path) === true, path).toBe(
        typeof value === 'string',
      );
  });

  it('keeps an array of objects as it was', () => {
    const marks: TextNumbers = { lines: { '*': { amount: true } } };
    expect(numberMarkAt(marks, 'lines.amount')).toBe(true);
    expect(numberMarkAt(marks, 'lines')).toBeUndefined();
    expect(numberMarkAt(marks, 'lines.sku')).toBeUndefined();
  });
});

/** A type whose `attributes` are a map of int64, as the generator marks a `Record<string, int64>`. */
const ITEM: AggregateType = {
  context: 'shop',
  name: 'item',
  textNumbers: { state: { attributes: { '*': true } } },
};

const json = (text: string) =>
  new Response(text, { headers: { 'Content-Type': 'application/json' } });

/** The body text one `list` of `expression` sends. */
async function sent(
  expression: FilterExpression<`state.${string}`>,
): Promise<string> {
  const { requests } = stubFetch(() => json('{"list":[],"limited":false}'));
  await new SnapshotQueryClient(ITEM, { fetcher: testFetcher() }).list({
    filter: expression,
  });
  return requests[0]!.text!;
}

/** The rows one aggregation of {@link ITEM} reads from `body`. */
async function aggregated(
  query: AggregationQuery<string, string>,
  body: string,
): Promise<readonly Record<string, unknown>[]> {
  stubFetch(() => json(body));
  return (
    await new SnapshotQueryClient<unknown, string>(ITEM, {
      fetcher: testFetcher(),
    }).aggregate(query)
  ).rows;
}

describe('a query on a map key read exactly (#9030)', () => {
  const field = 'state.attributes.weight';

  it('writes a filter operand as the number it spells, in every operator that takes one', async () => {
    for (const op of ['eq', 'ne', 'gt', 'gte', 'lt', 'lte'] as const)
      expect(await sent(filter[op](field, KEY)), op).toContain(
        `"value":${KEY}`,
      );
    expect(await sent(filter.isIn(field, [KEY, '7']))).toContain(
      `"values":[${KEY},7]`,
    );
    expect(await sent(filter.notIn(field, [KEY]))).toContain(
      `"values":[${KEY}]`,
    );
    expect(await sent(filter.between(field, KEY, KEY))).toContain(
      `"lowerBound":${KEY},"upperBound":${KEY}`,
    );
  });

  it('reads two terms keys past 2^53 that differ by one as two', async () => {
    const rows = await aggregated(
      aggregation.query({
        groupBy: [aggregation.terms(field, 'weight')],
        metrics: [aggregation.count('n')],
      }),
      `{"rows":[{"weight":${KEY},"n":1},{"weight":${NEXT},"n":1}]}`,
    );
    expect(rows.map(row => row.weight)).toEqual([KEY, NEXT]);
  });

  it("reads a stored metric's value as its text, and a MAX past 2^53 as its digits", async () => {
    const rows = await aggregated(
      aggregation.query({
        metrics: [
          aggregation.any(field, 'any'),
          aggregation.max(aggregation.field(field), 'max'),
          aggregation.max(aggregation.field(field), 'safe'),
        ],
      }),
      `{"rows":[{"any":${KEY},"max":${KEY},"safe":42}]}`,
    );
    expect(rows).toEqual([{ any: KEY, max: KEY, safe: 42 }]);
  });
});

/** A dataset whose `attributes.{key}` are integers, but for `color`, its own field: a string. */
const MAPPED = {
  model: QueryModels.DATASET,
  version: 'sha256:1',
  fields: [
    {
      path: 'attributes.color',
      types: [QueryValueTypes.STRING],
      kind: QueryValueKind.SCALAR,
      nullable: true,
      project: true,
      aliases: [],
    },
  ],
  elements: [],
  dynamic: [
    {
      pattern: 'attributes.{key}',
      types: [QueryValueTypes.INTEGER],
      kind: QueryValueKind.SCALAR,
      nullable: true,
      excludedKeys: ['color'],
    },
  ],
} as unknown as QueryModelDescriptor;

describe("a dataset's map key its pattern declares an integer (#9030)", () => {
  /** The dataset's client, its descriptor and `answer` served. */
  function rows(answer: string) {
    const fetched = stubFetch(request =>
      request.method === 'GET' ? json(JSON.stringify(MAPPED)) : json(answer),
    );
    return {
      ...fetched,
      orders: new DatasetClient({ fetcher: testFetcher() }).dataset(
        'shop',
        'orders',
      ),
    };
  }

  it('writes a filter operand on a key as the number it spells, and one on an excluded key as a string', async () => {
    const { requests, orders } = rows('{"list":[],"limited":false}');
    await orders.list({
      filter: filter.and([
        filter.eq('attributes.weight', KEY),
        filter.eq('attributes.color', KEY),
      ]),
    });
    const body = requests.find(request => request.method === 'POST')!.text!;
    expect(body).toContain(`"field":"attributes.weight","value":${KEY}`);
    expect(body).toContain(`"field":"attributes.color","value":"${KEY}"`);
  });

  it('reads a terms key past 2^53 as its digits, and a safe one as a number', async () => {
    const { orders } = rows(
      `{"rows":[{"weight":${KEY},"n":1},{"weight":${NEXT},"n":1},{"weight":42,"n":1}]}`,
    );
    const answer = await orders.aggregate(
      aggregation.query({
        groupBy: [aggregation.terms('attributes.weight', 'weight')],
        metrics: [aggregation.count('n')],
      }),
    );
    expect(answer.rows.map(row => row.weight)).toEqual([KEY, NEXT, 42]);
  });
});
