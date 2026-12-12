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

/** {@link VALUE}, written by hand: its lazy mark builds new marks at each call. */
const FRESH = (): TextNumbers => textNumbersOr({ '*': FRESH });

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
    // A sealed type's subtypes, one an object, one an array, in one mark:
    // the array's items beside the object's named members.
    [
      'an array’s items beside an object’s members',
      { points: { r: true, '*': { x: true } } },
      'points.x',
      true,
    ],
    [
      'an array of numbers beside an object’s members',
      { values: { a: true, '*': true } },
      'values',
      true,
    ],
    ['a list of recursive trees', { t: TREE }, 't.children.amount', true],
    ['a recursive value', { v: VALUE }, 'v', true],
    ['a recursive value, a key deep', { v: VALUE }, 'v.x.y.z', true],
    ['a lazy mark built anew at each call', { v: FRESH }, 'v.x.y.z', true],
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
    // A case is an object's marks: its `'*'` is a map's, whose value under
    // `amount` is an object, not an array whose items hold one.
    [
      'a member of a map’s objects in a case',
      { e: textNumbersBy('kind', { a: { '*': { amount: true } } }) },
      'e.amount',
    ],
    // A discriminant is a string wherever a case applies.
    [
      'the discriminant of an object a member chooses',
      { e: textNumbersBy('kind', { a: { '*': true } }) },
      'e.kind',
    ],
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

  it('reads a long path through a recursive mark in a bounded number of steps', () => {
    // A map of arrays of itself reaches its own marks by two readings at
    // every key: each is read once, or the readings double at each key.
    const NESTED: TextNumbers = textNumbersOr({ '*': { '*': () => NESTED } });
    expect(numberMarkAt({ v: NESTED }, `v${'.k'.repeat(64)}`)).toBe(true);
  });

  it('keeps an array of objects as it was', () => {
    const marks: TextNumbers = { lines: { '*': { amount: true } } };
    expect(numberMarkAt(marks, 'lines.amount')).toBe(true);
    expect(numberMarkAt(marks, 'lines')).toBeUndefined();
    expect(numberMarkAt(marks, 'lines.sku')).toBeUndefined();
  });
});

/** The symbol a {@link textNumbersOr} or {@link textNumbersBy} keys its marks by. */
function keyOf(marks: object, description: string): symbol | undefined {
  return Object.getOwnPropertySymbols(marks).find(
    each => each.description === description,
  );
}

type Members = Readonly<Record<string, TextNumbers>>;

/** The marks of an object or array: a lazy mark followed, the object side of a `textNumbersOr`. */
function compound(marks: TextNumbers | undefined): Members | undefined {
  while (typeof marks === 'function') marks = marks();
  if (marks === undefined || marks === true) return undefined;
  const or = keyOf(marks, 'wow.textNumbersOr');
  return or === undefined
    ? (marks as Members)
    : compound((marks as unknown as Record<symbol, TextNumbers>)[or]);
}

const own = (members: Members | undefined, name: string) =>
  members !== undefined && Object.prototype.hasOwnProperty.call(members, name);

/** Whether marks are an object's for certain: a member's value chooses them. */
const objects = (members: Members | undefined) =>
  members !== undefined && keyOf(members, 'wow.textNumbersBy') !== undefined;

/**
 * Every JSON document of one value, `N` for its number, that holds a value
 * at `path`, shaped as `marks` allow: an object at each member, the case a
 * discriminant chooses for each case of a `textNumbersBy` (an object), and
 * an array or an array of arrays of the items before a member the marks do
 * not name (an array's items are never named) and at the end. The marks
 * choose only the shapes: the parser reads them.
 */
function documents(
  marks: TextNumbers | undefined,
  path: readonly string[],
  arrays = 0,
): string[] {
  const members = compound(marks);
  const items = (name?: string): string[] =>
    arrays < 2 &&
    !objects(members) &&
    (name === undefined || !own(members, name))
      ? documents(
          own(members, '*') ? members!['*'] : undefined,
          path,
          arrays + 1,
        ).map(each => `[${each}]`)
      : [];
  if (path.length === 0) return ['N', ...items()];
  const [name, ...rest] = path as [string, ...string[]];
  const object = (each: TextNumbers | undefined, beside: string) => {
    const at = compound(each);
    const next = own(at, name)
      ? at![name]
      : own(at, '*')
        ? at!['*']
        : undefined;
    return documents(next, rest).map(
      document => `{${beside}${JSON.stringify(name)}:${document}}`,
    );
  };
  const by = members && keyOf(members, 'wow.textNumbersBy');
  if (by !== undefined) {
    const { discriminant, cases } = (
      members as unknown as Record<
        symbol,
        { discriminant: string; cases: Members }
      >
    )[by]!;
    return Object.entries(cases).flatMap(([name, each]) =>
      object(each, `${JSON.stringify(discriminant)}:${JSON.stringify(name)},`),
    );
  }
  return [...object(members, ''), ...items(name)];
}

/** The values a document holds at `path`: an array's items crossed, at its end too. */
function valuesAt(value: unknown, path: readonly string[]): unknown[] {
  if (Array.isArray(value)) return value.flatMap(each => valuesAt(each, path));
  if (path.length === 0) return [value];
  if (typeof value !== 'object' || value === null) return [];
  const [name, ...rest] = path as [string, ...string[]];
  return Object.prototype.hasOwnProperty.call(value, name)
    ? valuesAt((value as Record<string, unknown>)[name], rest)
    : [];
}

/** How `marks` read a number at `path`, by the lookup. */
function looked(marks: TextNumbers, path: string): string {
  const mark = numberMarkAt(marks, path);
  return mark === undefined ? 'number' : mark === true ? 'text' : 'past-safe';
}

/**
 * How the parser reads a number at `path` in some document `marks` allow:
 * as text where a safe one is, as text past 2^53 where only such a one is.
 */
function parsed(marks: TextNumbers, path: string): string {
  const read = (number: string) =>
    documents(marks, path.split('.')).some(document =>
      valuesAt(
        parseJson(document.replace(/N/g, number), marks),
        path.split('.'),
      ).some(value => typeof value === 'string'),
    );
  return read('42') ? 'text' : read(KEY) ? 'past-safe' : 'number';
}

/** The member names of `marks`, a few levels down, and `k`, a key they name nowhere. */
function names(marks: TextNumbers | undefined, depth = 3): Set<string> {
  const found = new Set(['k']);
  const members = compound(marks);
  if (members === undefined || depth === 0) return found;
  const by = keyOf(members, 'wow.textNumbersBy');
  const each = by
    ? Object.values(
        (members as unknown as Record<symbol, { cases: Members }>)[by]!.cases,
      )
    : [members];
  for (const object of each)
    for (const [name, child] of Object.entries(compound(object) ?? {})) {
      found.add(name);
      for (const deeper of names(child, depth - 1)) found.add(deeper);
    }
  return found;
}

describe('the lookup and the parser agree (#9030)', () => {
  const shapes: readonly (readonly [string, TextNumbers])[] = [
    ['a map of exact numbers', { attributes: { '*': true } }],
    ['a map of numbers past 2^53', { attributes: { '*': pastSafeIntegers() } }],
    [
      'a key its object names beside the map',
      { attributes: { '*': true, color: {} } },
    ],
    ['a map in a map', { a: { '*': { b: { '*': true } } } }],
    ['a map or array of objects', { m: { '*': { amount: true } } }],
    ['a map or array of maps or arrays', { m: { '*': { '*': true } } }],
    [
      'an array of maps beside a number',
      { lines: { '*': { attrs: { '*': true }, amount: true } } },
    ],
    ['a number or its map', { v: textNumbersOr({ '*': true }) }],
    ['a number or its objects', { v: textNumbersOr({ '*': { a: true } }) }],
    [
      'an object a member chooses',
      { e: textNumbersBy('kind', { a: { m: { '*': true } }, b: { n: true } }) },
    ],
    ['a recursive tree', { t: TREE }],
    ['a recursive value', { v: VALUE }],
    [
      'a property beside a map, as the generator marks it',
      { attributes: { color: {}, count: {}, '*': true } },
    ],
    [
      'an element array of maps with an excluded key',
      {
        lines: {
          '*': { name: {}, '*': pastSafeIntegers({ '*': pastSafeIntegers() }) },
        },
      },
    ],
    [
      'an object beside an array’s items',
      { m: { id: true, '*': { amount: true } } },
    ],
    [
      'a sealed type whose subtypes hold an object and an array',
      {
        shape: {
          points: { r: true, '*': { x: true } },
          values: { a: true, '*': true },
        },
      },
    ],
    ['a map in a case', { k: textNumbersBy('d', { x: { '*': true } }) }],
    [
      'a map of objects in a case',
      { k: textNumbersBy('d', { x: { '*': { amount: true } } }) },
    ],
    [
      'a dataset integer and its items',
      { member: pastSafeIntegers({ '*': pastSafeIntegers() }) },
    ],
  ];

  it.each(shapes)(
    'marks a path exactly when the parser reads its number as text: %s',
    (_, marks) => {
      const vocabulary = [...names(marks)];
      // Every path of one to four of the names.
      let paths = vocabulary;
      const all = [...paths];
      for (let length = 2; length <= 4; length++) {
        paths = paths.flatMap(path =>
          vocabulary.map(name => `${path}.${name}`),
        );
        all.push(...paths);
      }
      for (const path of all)
        expect(looked(marks, path), path).toBe(parsed(marks, path));
    },
  );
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

  it('excludes a key of an element’s maps through the element too, by its own declaration', async () => {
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
      // A line's map: `lines.name` would be read as the map `lines` under
      // the key `name`, but for the element's own mark of it.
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
