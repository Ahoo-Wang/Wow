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

/** A dataset whose `attributes.{key}` are integers, any key. */
const MAPPED = {
  model: QueryModels.DATASET,
  version: 'sha256:1',
  fields: [],
  elements: [],
  dynamic: [
    {
      pattern: 'attributes.{key}',
      types: [QueryValueTypes.INTEGER],
      kind: QueryValueKind.SCALAR,
      nullable: true,
    },
  ],
} as unknown as QueryModelDescriptor;

describe("a dataset's map key its pattern declares an integer (#9030)", () => {
  /** The dataset's client, its descriptor and `answer` served. */
  function rows(answer: string, described: object = MAPPED) {
    const fetched = stubFetch(request =>
      request.method === 'GET' ? json(JSON.stringify(described)) : json(answer),
    );
    return {
      ...fetched,
      orders: new DatasetClient({ fetcher: testFetcher() }).dataset(
        'shop',
        'orders',
      ),
    };
  }

  it('writes a filter operand on a key as the number it spells, and one on a key no pattern covers as a string', async () => {
    const { requests, orders } = rows('{"list":[],"limited":false}');
    await orders.list({
      filter: filter.and([
        filter.eq('attributes.weight', KEY),
        // No pattern covers a key of another map.
        filter.eq('labels.weight', KEY),
      ]),
    });
    const body = requests.find(request => request.method === 'POST')!.text!;
    expect(body).toContain(`"field":"attributes.weight","value":${KEY}`);
    expect(body).toContain(`"field":"labels.weight","value":"${KEY}"`);
  });

  it('reads a key the pattern excludes by its own declaration, and any other by the pattern', async () => {
    // The excluded key is a field of its own (`{}`): the map's marks name it,
    // so they are no map of numbers, but each value's marks (an integer, or
    // an array of them) are, and read the other keys.
    const { requests, orders } = rows('{"list":[],"limited":false}', {
      ...MAPPED,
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
      dynamic: [{ ...MAPPED.dynamic[0], excludedKeys: ['color'] }],
    });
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
