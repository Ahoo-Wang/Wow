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

/**
 * A type whose `attributes` hold a declared `color` string and `count` int32
 * beside int64 values under any other key (an any-getter's map), as the
 * generator marks them: each property by its own marks, `{}` for none.
 */
const TAGGED: AggregateType = {
  context: 'shop',
  name: 'tagged',
  textNumbers: {
    state: { attributes: { color: {}, count: {}, '*': true } },
  },
};

describe("a property beside a map's exact values (#9030)", () => {
  it('reads a list of such objects by each item’s marks, never as a map whose values are arrays', async () => {
    const { requests } = stubFetch(() => json('{"list":[],"limited":false}'));
    await new SnapshotQueryClient<unknown, string>(
      {
        context: 'shop',
        name: 'tagged',
        textNumbers: {
          state: {
            lines: { '*': { color: {}, count: {}, product: {}, '*': true } },
          },
        },
      },
      { fetcher: testFetcher() },
    ).list({
      filter: filter.and([
        filter.eq('state.lines.color', '123'),
        filter.eq('state.lines.count', '5'),
        filter.eq('state.lines.weight', KEY),
        // A member of a declared object beside the map, not a key of it.
        filter.eq('state.lines.product.name', '123'),
      ]),
    });
    const body = requests[0]!.text!;
    expect(body).toContain('"field":"state.lines.product.name","value":"123"');
    expect(body).toContain('"field":"state.lines.color","value":"123"');
    expect(body).toContain('"field":"state.lines.count","value":"5"');
    expect(body).toContain(`"field":"state.lines.weight","value":${KEY}`);
  });

  it('reads, filters and groups a declared property by its own marks, a key of the map by the map’s', async () => {
    const { requests } = stubFetch(request =>
      request.text?.includes('"groupBy"')
        ? json(`{"rows":[{"count":5,"weight":${KEY}}]}`)
        : json(
            `{"list":[{"state":{"attributes":{"color":"123","count":5,"weight":${KEY}}}}],"limited":false}`,
          ),
    );
    const client = new SnapshotQueryClient<unknown, string>(TAGGED, {
      fetcher: testFetcher(),
    });
    const { list } = await client.list({
      filter: filter.and([
        filter.eq('state.attributes.color', '123'),
        filter.eq('state.attributes.count', '5'),
        filter.eq('state.attributes.weight', KEY),
      ]),
    });
    expect(list).toEqual([
      { state: { attributes: { color: '123', count: 5, weight: KEY } } },
    ]);
    const body = requests[0]!.text!;
    expect(body).toContain('"field":"state.attributes.color","value":"123"');
    expect(body).toContain('"field":"state.attributes.count","value":"5"');
    expect(body).toContain(`"field":"state.attributes.weight","value":${KEY}`);
    const { rows } = await client.aggregate(
      aggregation.query({
        groupBy: [
          aggregation.terms('state.attributes.count', 'count'),
          aggregation.terms('state.attributes.weight', 'weight'),
        ],
        metrics: [aggregation.count('n')],
      }),
    );
    expect(rows).toEqual([{ count: 5, weight: KEY }]);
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

  it('writes a filter operand on a key as the number it spells, and one on an excluded key or a key no pattern covers as a string', async () => {
    const { requests, orders } = rows('{"list":[],"limited":false}');
    await orders.list({
      filter: filter.and([
        filter.eq('attributes.weight', KEY),
        filter.eq('attributes.color', KEY),
        // No pattern covers a key of another map.
        filter.eq('labels.weight', KEY),
      ]),
    });
    const body = requests.find(request => request.method === 'POST')!.text!;
    expect(body).toContain(`"field":"attributes.weight","value":${KEY}`);
    expect(body).toContain(`"field":"attributes.color","value":"${KEY}"`);
    expect(body).toContain(`"field":"labels.weight","value":"${KEY}"`);
  });

  it('reads a key of an element’s maps by its own declaration where its pattern excludes it', async () => {
    const dynamic = (
      pattern: string,
      type: string,
      excludedKeys?: string[],
    ) => ({
      pattern,
      types: [type],
      kind: QueryValueKind.SCALAR,
      nullable: true,
      ...(excludedKeys ? { excludedKeys } : {}),
    });
    const { requests, orders } = rows('{"list":[],"limited":false}', {
      ...MAPPED,
      fields: [
        { ...MAPPED.fields[0], path: 'lines.name' },
        {
          ...MAPPED.fields[0],
          path: 'lines.qty',
          types: [QueryValueTypes.INTEGER],
        },
      ],
      elements: [{ path: 'lines', filter: true, aggregate: true }],
      // A line's map: `lines.name` is no key of `lines` read as a map, whose
      // value marks a property `{}` and so is no array of numbers.
      dynamic: [
        dynamic('lines.{key}', QueryValueTypes.INTEGER, ['name', 'qty']),
        dynamic('m.{key}.n.{key}', QueryValueTypes.INTEGER, ['x']),
      ],
    });
    await orders.list({
      filter: filter.and([
        filter.elementMatch(
          'lines',
          filter.and([
            filter.eq('name', '123'),
            filter.eq('qty', KEY),
            filter.eq('weight', KEY),
          ]),
        ),
        filter.eq('m.a.n.k', KEY),
      ]),
    });
    const body = requests.find(request => request.method === 'POST')!.text!;
    expect(body).toContain('"field":"name","value":"123"');
    expect(body).toContain(`"field":"qty","value":${KEY}`);
    expect(body).toContain(`"field":"weight","value":${KEY}`);
    expect(body).toContain(`"field":"m.a.n.k","value":${KEY}`);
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
