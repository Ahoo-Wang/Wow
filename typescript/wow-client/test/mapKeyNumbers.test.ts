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
  DatasetClient,
  QueryModelClient,
  parseJson,
  stringifyJson,
  textNumbersBy,
  textNumbersMap,
  textNumbersOr,
  type TextNumbers,
} from '../src/index.js';
import {
  aggregation,
  filter,
  QueryModels,
  QueryValueKind,
  QueryValueTypes,
  type QueryModelDescriptor,
} from '../src/dsl.js';
import {
  marksNothing,
  pastDoubles,
  pastSafeIntegers,
} from '../src/exactJson.js';
import { marksNumberAt, numberMarkAt } from '../src/numberPaths.js';
import { stubFetch, testFetcher } from './fixtures/fetchStub.js';

const BIG = '9007199254740993';
const BIG2 = '9007199254740994';
const DECIMAL = '10.1234567890123456789';

const json = (text: string) =>
  new Response(text, { headers: { 'Content-Type': 'application/json' } });

afterEach(() => vi.unstubAllGlobals());

describe('textNumbersMap in parseJson, stringifyJson and marksNothing (#9030)', () => {
  it('reads and writes dynamic object keys while leaving declared siblings unmarked', () => {
    const marks: TextNumbers = {
      attributes: textNumbersMap(true, { color: {}, count: {}, id: true }),
    };
    const parsed = parseJson(
      `{"attributes":{"color":"123","count":5,"id":${BIG},"weight":${BIG},"small":7}}`,
      marks,
    );
    expect(parsed).toEqual({
      attributes: {
        color: '123',
        count: 5,
        id: BIG,
        weight: BIG,
        small: '7',
      },
    });
    expect(
      stringifyJson(
        {
          attributes: {
            color: '123',
            count: 5,
            id: BIG,
            weight: BIG,
          },
        },
        marks,
      ),
    ).toBe(
      `{"attributes":{"color":"123","count":5,"id":${BIG},"weight":${BIG}}}`,
    );
  });

  it('keeps array items ("*") and map values (textNumbersMap) apart on the same value', () => {
    // Union of Map<String, Long> and List<{ amount: Long }>
    const marks: TextNumbers = {
      v: textNumbersMap(true, { '*': { amount: true }, color: {} }),
    };
    expect(parseJson(`{"v":{"weight":${BIG},"color":5}}`, marks)).toEqual({
      v: { weight: BIG, color: 5 },
    });
    expect(parseJson(`{"v":[{"amount":${BIG},"other":5}]}`, marks)).toEqual({
      v: [{ amount: BIG, other: 5 }],
    });
    expect(stringifyJson({ v: { weight: BIG, color: '123' } }, marks)).toBe(
      `{"v":{"weight":${BIG},"color":"123"}}`,
    );
    expect(stringifyJson({ v: [{ amount: BIG, other: '123' }] }, marks)).toBe(
      `{"v":[{"amount":${BIG},"other":"123"}]}`,
    );
  });

  it('never applies a map mark to an array value', () => {
    const marks: TextNumbers = { attributes: textNumbersMap(true) };
    expect(parseJson(`{"attributes":[${BIG}]}`, marks)).toEqual({
      attributes: [9007199254740992],
    });
  });

  it('reports marksNothing accurately for textNumbersMap', () => {
    expect(marksNothing(textNumbersMap(true))).toBe(false);
    expect(marksNothing(textNumbersMap({ amount: true }))).toBe(false);
    expect(marksNothing(textNumbersMap({}))).toBe(true);
    expect(marksNothing(textNumbersMap({}, { id: true }))).toBe(false);
    expect(marksNothing(textNumbersMap({}, { color: {} }))).toBe(true);
  });

  it('resolves textNumbersMap inside a textNumbersBy case', () => {
    const marks: TextNumbers = {
      e: textNumbersBy('kind', {
        mapped: textNumbersMap(true, { kind: {}, label: {} }),
        plain: {},
      }),
    };
    expect(
      parseJson(`{"e":{"weight":${BIG},"label":5,"kind":"mapped"}}`, marks),
    ).toEqual({ e: { weight: BIG, label: 5, kind: 'mapped' } });
  });
});

describe('numberMarkAt and marksNumberAt on map keys (#9030)', () => {
  it('marks a pure map of numbers, objects, maps, and arrays', () => {
    // Map<String, Long>
    const plain: TextNumbers = { attributes: textNumbersMap(true) };
    expect(numberMarkAt(plain, 'attributes.weight')).toBe(true);
    expect(numberMarkAt(plain, 'attributes')).toBeUndefined();
    expect(numberMarkAt(plain, 'attributes.weight.deep')).toBeUndefined();

    // Map<String, Line{ amount: Long, sku: string }>
    const ofObjects: TextNumbers = {
      m: textNumbersMap({ amount: true }),
    };
    expect(numberMarkAt(ofObjects, 'm.k.amount')).toBe(true);
    // R5-3: map key colliding with a property name of the value type
    expect(numberMarkAt(ofObjects, 'm.amount.amount')).toBe(true);
    expect(numberMarkAt(ofObjects, 'm.k.sku')).toBeUndefined();
    expect(numberMarkAt(ofObjects, 'm.amount')).toBeUndefined();

    // Map<String, Map<String, Long>>
    const nested: TextNumbers = {
      a: textNumbersMap(textNumbersMap(true)),
    };
    expect(numberMarkAt(nested, 'a.k.j')).toBe(true);
    expect(numberMarkAt(nested, 'a.k')).toBeUndefined();
    expect(numberMarkAt(nested, 'a')).toBeUndefined();

    // Map<String, List<Long>>
    const ofArrays: TextNumbers = { m: textNumbersMap({ '*': true }) };
    expect(numberMarkAt(ofArrays, 'm.k')).toBe(true);
    expect(numberMarkAt(ofArrays, 'm')).toBeUndefined();
  });

  it('leaves declared properties beside a map unmarked at every nesting depth (R1-A, R3-F-A, R4-1, R5-1)', () => {
    const line: TextNumbers = textNumbersMap(true, {
      color: {},
      count: {},
      product: {},
      id: true,
    });
    // R1-A: direct object with declared properties beside an int64 map
    const direct: TextNumbers = { attributes: line };
    expect(numberMarkAt(direct, 'attributes.weight')).toBe(true);
    expect(numberMarkAt(direct, 'attributes.id')).toBe(true);
    expect(numberMarkAt(direct, 'attributes.color')).toBeUndefined();
    expect(numberMarkAt(direct, 'attributes.count')).toBeUndefined();
    expect(numberMarkAt(direct, 'attributes.product.name')).toBeUndefined();
    // Prototype keys still resolve through the map, not Object.prototype.
    expect(numberMarkAt(direct, 'attributes.toString')).toBe(true);

    // R3-F-A & R4-1: List<Line>
    const list: TextNumbers = { lines: { '*': line } };
    expect(numberMarkAt(list, 'lines.weight')).toBe(true);
    expect(numberMarkAt(list, 'lines.id')).toBe(true);
    expect(numberMarkAt(list, 'lines.color')).toBeUndefined();
    expect(numberMarkAt(list, 'lines.count')).toBeUndefined();
    expect(numberMarkAt(list, 'lines.product.name')).toBeUndefined();
    expect(numberMarkAt(list, 'lines.product.qty')).toBeUndefined();
    expect(numberMarkAt(list, 'lines')).toBeUndefined();

    // R5-1: List<List<Line>>
    const listOfLists: TextNumbers = { ll: { '*': { '*': line } } };
    expect(numberMarkAt(listOfLists, 'll.weight')).toBe(true);
    expect(numberMarkAt(listOfLists, 'll.color')).toBeUndefined();
    expect(numberMarkAt(listOfLists, 'll.product.name')).toBeUndefined();
    expect(numberMarkAt(listOfLists, 'll.product.qty')).toBeUndefined();

    // Map<String, List<Line>> and List<Map<String, Line>>
    const mapOfLists: TextNumbers = { m: textNumbersMap({ '*': line }) };
    expect(numberMarkAt(mapOfLists, 'm.k.weight')).toBe(true);
    expect(numberMarkAt(mapOfLists, 'm.product.weight')).toBe(true);
    expect(numberMarkAt(mapOfLists, 'm.k.product.name')).toBeUndefined();
    const listOfMaps: TextNumbers = { l: { '*': textNumbersMap(line) } };
    expect(numberMarkAt(listOfMaps, 'l.k.weight')).toBe(true);
    expect(numberMarkAt(listOfMaps, 'l.k.product.name')).toBeUndefined();
  });

  it('handles sealed unions of object, array, and map subtypes (R2-F1, U1, R5-2, R5-3)', () => {
    // R2-F1: Circle{ points: { r: int64 }, values: { a: int64 } } | Poly{ points: { x: int64 }[], values: int64[] }
    const shape: TextNumbers = {
      shape: {
        points: { r: true, '*': { x: true } },
        values: { a: true, '*': true },
        tags: textNumbersMap(true, { '*': true }),
      },
    };
    expect(numberMarkAt(shape, 'shape.points.r')).toBe(true);
    expect(numberMarkAt(shape, 'shape.points.x')).toBe(true);
    expect(numberMarkAt(shape, 'shape.values.a')).toBe(true);
    expect(numberMarkAt(shape, 'shape.values')).toBe(true);
    expect(numberMarkAt(shape, 'shape.tags')).toBe(true);
    expect(numberMarkAt(shape, 'shape.tags.berlin')).toBe(true);

    // U1: own member beside array items that also have that member
    const u1: TextNumbers = {
      v: { amount: { x: true }, '*': { amount: true } },
    };
    expect(numberMarkAt(u1, 'v.amount')).toBe(true);
    expect(numberMarkAt(u1, 'v.amount.x')).toBe(true);

    // R5-2: list of number | object items
    const r52: TextNumbers = {
      prices: { '*': textNumbersOr({ amount: true }) },
    };
    expect(numberMarkAt(r52, 'prices')).toBe(true);
    expect(numberMarkAt(r52, 'prices.amount')).toBe(true);
    expect(numberMarkAt(r52, 'prices.currency')).toBeUndefined();

    // R5-3: Map<String, Line> where Line has tags: List<Long> and sku: string
    const r53: TextNumbers = { x: textNumbersMap({ tags: { '*': true } }) };
    expect(numberMarkAt(r53, 'x.k.tags')).toBe(true);
    expect(numberMarkAt(r53, 'x.tags.sku')).toBeUndefined();
  });

  it('leaves a textNumbersBy discriminant unmarked even when a case carries a map', () => {
    const marks: TextNumbers = {
      e: textNumbersBy('kind', {
        a: textNumbersMap(true, { label: {} }),
        b: { n: true },
      }),
    };
    expect(numberMarkAt(marks, 'e.kind')).toBeUndefined();
    expect(numberMarkAt(marks, 'e.label')).toBeUndefined();
    expect(numberMarkAt(marks, 'e.weight')).toBe(true);
    expect(numberMarkAt(marks, 'e.n')).toBe(true);
    expect(numberMarkAt(marks, 'e')).toBeUndefined();
  });

  it('terminates quickly on recursive maps, deep paths, and deduped unions', () => {
    const mapNode: TextNumbers = textNumbersMap(() => mapNode, {
      value: true,
      name: {},
    });
    expect(numberMarkAt({ x: mapNode }, 'x.value')).toBe(true);
    expect(numberMarkAt({ x: mapNode }, 'x.name')).toBeUndefined();
    expect(numberMarkAt({ x: mapNode }, 'x.a.b.c.value')).toBe(true);
    expect(numberMarkAt({ x: mapNode }, 'x.a.b.c.name')).toBeUndefined();
    expect(numberMarkAt({ x: mapNode }, 'x.name.value')).toBeUndefined();
    expect(numberMarkAt({ x: mapNode }, 'x')).toBeUndefined();

    // Recursive value: number | map of values | array of values
    const value: TextNumbers = textNumbersOr(
      textNumbersMap(() => value, { '*': () => value }),
    );
    const deep = `v.${Array.from({ length: 64 }, (_, i) => `k${i}`).join('.')}`;
    expect(numberMarkAt({ v: value }, 'v')).toBe(true);
    expect(numberMarkAt({ v: value }, deep)).toBe(true);

    // 64-segment path across a branching BY union that shares one recursive map
    const shared: TextNumbers = textNumbersMap(() => shared, {
      amount: true,
    });
    const cases: Record<string, TextNumbers> = {};
    for (let i = 0; i < 50; i++) cases[`c${i}`] = shared;
    const branched: TextNumbers = { e: textNumbersBy('kind', cases) };
    const deepAmount = `e.${Array.from({ length: 64 }, (_, i) => `k${i}`).join('.')}.amount`;
    expect(numberMarkAt(branched, deepAmount)).toBe(true);
  });

  it('keeps legacy "*" marks from old generated clients from marking declared siblings', () => {
    const legacy: TextNumbers = { attributes: { '*': true } };
    expect(marksNumberAt(legacy, 'attributes.color')).toBe(false);
    expect(marksNumberAt(legacy, 'attributes.weight')).toBe(false);
    expect(marksNumberAt(legacy, 'attributes')).toBe(true);
  });

  it('combines pastSafe and pastDouble with textNumbersMap', () => {
    const marks: TextNumbers = {
      a: textNumbersMap(pastSafeIntegers({ '*': pastSafeIntegers() }), {
        color: {},
      }),
      b: textNumbersMap(pastDoubles({ '*': pastDoubles() })),
    };
    expect(marksNumberAt(marks, 'a.weight')).toBe(true);
    expect(marksNumberAt(marks, 'a.color')).toBe(false);
    expect(marksNumberAt(marks, 'b.ratio')).toBe(true);
    expect(
      numberMarkAt({ x: textNumbersOr({ '*': pastSafeIntegers() }) }, 'x'),
    ).toBe(true);
  });
});

describe('queries over map keys through QueryModelClient and DatasetClient (#9030)', () => {
  it('writes exact filter operands and reads exact terms, any/first/last, and min/max/sum on generated map keys', async () => {
    const marks: TextNumbers = {
      state: {
        attributes: textNumbersMap(true, { color: {}, count: {} }),
        lines: { '*': textNumbersMap(true, { product: {}, sku: {} }) },
      },
    };
    const { requests } = stubFetch(() =>
      json(
        `{"rows":[{"k":${BIG},"anyVal":${BIG},"firstVal":${BIG},"lastVal":${BIG2},` +
          `"minVal":${BIG},"maxVal":${BIG2},"sumVal":${BIG2},"cnt":5}]}`,
      ),
    );
    const client = new QueryModelClient(
      '/shop/item/snapshot/query',
      { fetcher: testFetcher() },
      marks,
    );
    expect(client.readsNumberExactly('state.attributes.weight')).toBe(true);
    expect(client.readsNumberExactly('state.attributes.color')).toBe(false);
    expect(client.readsNumberExactly('state.lines.weight')).toBe(true);
    expect(client.readsNumberExactly('state.lines.product.name')).toBe(false);

    const result = await client.aggregate({
      filter: filter.and([
        filter.eq('state.attributes.weight', BIG),
        filter.isIn('state.attributes.weight', [BIG, BIG2]),
        filter.between('state.attributes.weight', BIG, BIG2),
        filter.eq('state.attributes.color', '123'),
        filter.elementMatch(
          'state.lines',
          filter.and([
            filter.eq('weight', BIG),
            filter.eq('product.name', '456'),
          ]),
        ),
      ]),
      groupBy: [
        aggregation.terms('state.attributes.weight', 'k'),
        aggregation.terms('state.attributes.count', 'cnt'),
      ],
      metrics: [
        aggregation.any('state.attributes.weight', 'anyVal'),
        aggregation.first('state.attributes.weight', 'firstVal'),
        aggregation.last('state.attributes.weight', 'lastVal'),
        aggregation.min(aggregation.field('state.attributes.weight'), 'minVal'),
        aggregation.max(aggregation.field('state.attributes.weight'), 'maxVal'),
        aggregation.sum(aggregation.field('state.attributes.weight'), 'sumVal'),
      ],
    });

    const wire = requests[0]!.text;
    expect(wire).toContain(`"field":"state.attributes.weight","value":${BIG}`);
    expect(wire).toContain(
      `"field":"state.attributes.weight","values":[${BIG},${BIG2}]`,
    );
    expect(wire).toContain(
      `"field":"state.attributes.weight","lowerBound":${BIG},"upperBound":${BIG2}`,
    );
    // Declared string sibling stays quoted.
    expect(wire).toContain('"field":"state.attributes.color","value":"123"');
    // Inside element-match: map key unquoted, declared nested object string quoted.
    expect(wire).toContain(`"field":"weight","value":${BIG}`);
    expect(wire).toContain('"field":"product.name","value":"456"');

    expect(result.rows).toEqual([
      {
        k: BIG,
        anyVal: BIG,
        firstVal: BIG,
        lastVal: BIG2,
        minVal: BIG,
        maxVal: BIG2,
        sumVal: BIG2,
        // Declared int32 sibling stays a number.
        cnt: 5,
      },
    ]);
  });

  it('handles dataset dynamic map patterns, excludedKeys, element maps, nested map elements (D7), root patterns, and two-slot patterns', async () => {
    const desc = {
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
        {
          path: 'attributes.count',
          types: [QueryValueTypes.INTEGER],
          kind: QueryValueKind.SCALAR,
          nullable: true,
          project: true,
          aliases: [],
        },
        {
          path: 'lines.name',
          types: [QueryValueTypes.STRING],
          kind: QueryValueKind.SCALAR,
          scope: 'lines',
          nullable: true,
          project: true,
          aliases: [],
        },
        {
          path: 'm.{key}.name',
          types: [QueryValueTypes.STRING],
          kind: QueryValueKind.SCALAR,
          scope: 'm.{key}',
          nullable: true,
          project: true,
          aliases: [],
        },
      ],
      elements: [
        { path: 'lines', filter: true, aggregate: true },
        { path: 'm.{key}', filter: true, aggregate: true },
      ],
      dynamic: [
        {
          pattern: 'attributes.{key}',
          types: [QueryValueTypes.INTEGER],
          kind: QueryValueKind.SCALAR,
          nullable: true,
          excludedKeys: [['color', 'count']],
        },
        {
          pattern: 'ratios.{key}',
          types: [QueryValueTypes.DECIMAL],
          kind: QueryValueKind.SCALAR,
          nullable: true,
        },
        {
          pattern: 'lines.{key}',
          types: [QueryValueTypes.INTEGER],
          kind: QueryValueKind.SCALAR,
          nullable: true,
          excludedKeys: [['name']],
        },
        {
          pattern: 'm.{key}.{key}',
          types: [QueryValueTypes.INTEGER],
          kind: QueryValueKind.SCALAR,
          nullable: true,
          excludedKeys: [[], ['name']],
        },
        {
          pattern: 'two.{key}.n.{key}',
          types: [QueryValueTypes.INTEGER],
          kind: QueryValueKind.SCALAR,
          nullable: true,
          excludedKeys: [['first'], ['second']],
        },
        // Non-exact dynamic pattern with excludedKeys does not pollute marks.
        {
          pattern: 'tags.{key}',
          types: [QueryValueTypes.STRING],
          kind: QueryValueKind.SCALAR,
          nullable: true,
          excludedKeys: [['ignored']],
        },
        // Pattern with no {key} placeholder is skipped safely.
        {
          pattern: 'plain',
          types: [QueryValueTypes.INTEGER],
          kind: QueryValueKind.SCALAR,
          nullable: true,
          excludedKeys: [['ignored']],
        },
      ],
    } as unknown as QueryModelDescriptor;

    const { requests } = stubFetch(request =>
      request.method === 'GET'
        ? json(JSON.stringify(desc))
        : json(
            `{"rows":[{"w":${BIG},"small":42,"r":${DECIMAL},"mx":${BIG2},"ln":${BIG}}]}`,
          ),
    );
    const ds = new DatasetClient({ fetcher: testFetcher() }).dataset(
      'shop',
      'items',
    );
    await ds.describe();

    expect(ds.readsNumberExactly('attributes.weight')).toBe(true);
    expect(ds.readsNumberExactly('attributes.count')).toBe(true);
    expect(ds.readsNumberExactly('attributes.color')).toBe(false);
    expect(ds.readsNumberExactly('ratios.margin')).toBe(true);
    // Element whose items are maps
    expect(ds.readsNumberExactly('lines.weight')).toBe(true);
    expect(ds.readsNumberExactly('lines.name')).toBe(false);
    expect(ds.readsNumberExactly('lines')).toBe(false);
    // D7 / R5-4: element under a map key
    expect(ds.readsNumberExactly('m.k.weight')).toBe(true);
    expect(ds.readsNumberExactly('m.k.name')).toBe(false);
    // Two-{key} pattern isolates exclusions per slot (#9162):
    // slot 0 excludes 'first' only; slot 1 excludes 'second' only.
    expect(ds.readsNumberExactly('two.a.n.k')).toBe(true);
    expect(ds.readsNumberExactly('two.first.n.k')).toBe(false);
    expect(ds.readsNumberExactly('two.a.n.first')).toBe(true);
    expect(ds.readsNumberExactly('two.second.n.k')).toBe(true);
    expect(ds.readsNumberExactly('two.a.n.second')).toBe(false);
    expect(ds.readsNumberExactly('tags.foo')).toBe(false);

    const agg = await ds.aggregate({
      filter: filter.and([
        filter.eq('attributes.weight', BIG),
        filter.eq('attributes.color', '123'),
        filter.eq('ratios.margin', DECIMAL),
        filter.eq('lines.weight', BIG),
        filter.eq('lines.name', '789'),
        filter.eq('m.k.name', '999'),
      ]),
      groupBy: [
        aggregation.terms('attributes.weight', 'w'),
        aggregation.terms('attributes.count', 'small'),
        aggregation.terms('ratios.margin', 'r'),
      ],
      metrics: [
        aggregation.max(aggregation.field('attributes.weight'), 'mx'),
        aggregation.any('lines.weight', 'ln'),
      ],
    });
    const wire = requests[1]!.text;
    expect(wire).toContain(`"field":"attributes.weight","value":${BIG}`);
    expect(wire).toContain('"field":"attributes.color","value":"123"');
    expect(wire).toContain(`"field":"ratios.margin","value":${DECIMAL}`);
    expect(wire).toContain(`"field":"lines.weight","value":${BIG}`);
    expect(wire).toContain('"field":"lines.name","value":"789"');
    expect(wire).toContain('"field":"m.k.name","value":"999"');
    expect(agg.rows).toEqual([
      { w: BIG, small: 42, r: DECIMAL, mx: BIG2, ln: BIG },
    ]);
  });

  it('reads exact numbers in a list of maps and an event body map with empty operators (#10790)', async () => {
    // On Elasticsearch a List<Map<String, Long>> (`state.rows`) is mapped `flattened`, so it is absent from
    // `elements` and has no `scope` pointing to it; `fields` lists it with `kind: 'array'`, and `dynamic` lists
    // `state.rows.{key}` (as well as `events.body.limits.{key}` and `state.grouped.{key}.qty`) with empty operators.
    const snapshotDesc = {
      model: QueryModels.SNAPSHOT,
      version: 'sha256:1',
      fields: [
        {
          path: 'state.rows',
          types: ['array'],
          kind: QueryValueKind.ARRAY,
          nullable: false,
          project: true,
          filter: { operators: [] },
        },
      ],
      elements: [],
      dynamic: [
        {
          pattern: 'state.rows.{key}',
          types: [QueryValueTypes.INTEGER],
          kind: QueryValueKind.SCALAR,
          nullable: false,
          filter: { operators: [] },
        },
        {
          pattern: 'state.grouped.{key}',
          types: ['array'],
          kind: QueryValueKind.ARRAY,
          nullable: false,
          filter: { operators: [] },
        },
        {
          pattern: 'state.grouped.{key}.qty',
          types: [QueryValueTypes.INTEGER],
          kind: QueryValueKind.SCALAR,
          nullable: false,
          filter: { operators: [] },
        },
      ],
    } as unknown as QueryModelDescriptor;

    stubFetch(request =>
      request.method === 'GET'
        ? json(JSON.stringify(snapshotDesc))
        : json(
            '{"list":[{"state":{"rows":[{"daily":' +
              BIG +
              ',"small":5}],"grouped":{"eu":[{"qty":' +
              BIG2 +
              '}]}}}],"limited":false}',
          ),
    );
    const snapshots = new QueryModelClient('shop/orders/query', {
      fetcher: testFetcher(),
    });
    const described = await snapshots.describe();
    expect(described.notModified).toBe(false);
    if (described.notModified) {
      throw new Error('expected descriptor');
    }
    const describedSnapshots = snapshots.withDescriptor(described.descriptor);
    expect(describedSnapshots.readsNumberExactly('state.rows.daily')).toBe(
      true,
    );
    expect(describedSnapshots.readsNumberExactly('state.grouped.eu.qty')).toBe(
      true,
    );
    const res = await describedSnapshots.list({ filter: filter.matchAll() });
    expect(res.list).toEqual([
      {
        state: {
          rows: [{ daily: BIG, small: 5 }],
          grouped: { eu: [{ qty: BIG2 }] },
        },
      },
    ]);

    const eventsDesc = {
      model: QueryModels.EVENT_STREAM,
      version: 'sha256:1',
      fields: [],
      elements: [{ path: 'events' }],
      dynamic: [
        {
          pattern: 'events.body.limits.{key}',
          types: [QueryValueTypes.INTEGER],
          kind: QueryValueKind.SCALAR,
          nullable: false,
          filter: { operators: [] },
        },
      ],
    } as unknown as QueryModelDescriptor;

    stubFetch(request =>
      request.method === 'GET'
        ? json(JSON.stringify(eventsDesc))
        : json(
            `{"list":[{"events":[{"name":"Priced","revision":1,"body":{"limits":{"daily":${BIG},"small":3}}}]}],"limited":false}`,
          ),
    );
    const events = new QueryModelClient('shop/orders/events/query', {
      fetcher: testFetcher(),
    });
    const describedEventResp = await events.describe();
    expect(describedEventResp.notModified).toBe(false);
    if (describedEventResp.notModified) {
      throw new Error('expected descriptor');
    }
    const describedEvents = events.withDescriptor(
      describedEventResp.descriptor,
    );
    expect(describedEvents.readsNumberExactly('events.body.limits.daily')).toBe(
      true,
    );
    const eventRes = await describedEvents.list({ filter: filter.matchAll() });
    expect(eventRes.list).toEqual([
      {
        events: [
          {
            name: 'Priced',
            revision: 1,
            body: { limits: { daily: BIG, small: 3 } },
          },
        ],
      },
    ]);
  });

  it('supports a root-level dynamic map pattern "{key}"', async () => {
    const rootMap = {
      model: QueryModels.DATASET,
      version: 'sha256:1',
      fields: [],
      elements: [],
      dynamic: [
        {
          pattern: '{key}',
          types: [QueryValueTypes.INTEGER],
          kind: QueryValueKind.SCALAR,
          nullable: true,
        },
      ],
    } as unknown as QueryModelDescriptor;
    stubFetch(request =>
      request.method === 'GET'
        ? json(JSON.stringify(rootMap))
        : json(`{"list":[{"k":${BIG},"small":5}],"limited":false}`),
    );
    const ds = new DatasetClient({ fetcher: testFetcher() }).dataset(
      'shop',
      'flat',
    );
    await ds.describe();
    expect(ds.readsNumberExactly('k')).toBe(true);
    expect((await ds.list({ filter: filter.matchAll() })).list).toEqual([
      { k: BIG, small: 5 },
    ]);
  });
});
