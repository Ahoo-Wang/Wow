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
 * Exact numbers through a generated client, held to the wire (#5448, #5529,
 * #5530): a Long past 2^53 and a decimal with more digits than a double
 * keeps are read and written exactly, at depth 1, through recursion, in each
 * branch of a union, in a command body and a service route, and the
 * generated types say `string` where the client answers one.
 */

import { afterAll, describe, expect, it } from 'vitest';
import {
  BUNDLER_OPTIONS,
  COMMAND_RESULT_JSON,
  removeDirectories,
  runGenerated,
  typeCheck,
} from '../support/generation';
import { generateCompiling, generateFailing } from '../support/probes';

const directories: string[] = [];
afterAll(() => removeDirectories(directories));

const LONG = '9007199254740993';
const DECIMAL = '12345678901234567890.25';

const ref = (key: string) => ({ $ref: `#/$defs/${key}` });
const long = { type: 'integer', format: 'int64' };
const decimal = { type: 'number', format: 'decimal' };
const object = (
  properties: Record<string, unknown>,
  required = Object.keys(properties),
) => ({ type: 'object', required, properties });
/** A subtype as Jackson's `@JsonTypeInfo` writes it into the Manifest: its discriminator in an `allOf` part. */
const subtype = (kind: string, properties: Record<string, unknown>) => ({
  allOf: [
    { type: 'object', properties: { kind: { const: kind } } },
    object(properties),
  ],
});

const MANIFEST = {
  format: 1,
  contexts: [
    {
      name: 'shop',
      aggregates: [
        {
          name: 'tree',
          state: { schema: '#/$defs/shop.Tree' },
          commands: [
            {
              name: 'Graft',
              schema: '#/$defs/shop.Graft',
              routes: [{ method: 'POST', path: '/shop/tree/{id}/graft' }],
            },
          ],
        },
        { name: 'price', state: { schema: '#/$defs/shop.Prices' } },
      ],
      routes: [
        {
          name: 'money',
          route: { method: 'POST', path: '/shop/money' },
          request: ref('shop.Money'),
          response: ref('shop.Money'),
        },
      ],
    },
  ],
  $defs: {
    'shop.Tree': object(
      {
        amount: long,
        children: { type: 'array', items: ref('shop.Tree') },
        // The tree again, with an exact number beside it.
        graft: { allOf: [ref('shop.Tree'), object({ fee: decimal })] },
      },
      ['amount', 'children'],
    ),
    'shop.Graft': object({ branch: ref('shop.Tree') }),
    'shop.Prices': object({
      either: {
        anyOf: [{ type: 'null' }, decimal, object({ amount: decimal })],
      },
      tagged: {
        oneOf: [
          object({ kind: { const: 'decimal' }, amount: decimal }),
          object({
            kind: { const: 'count' },
            amount: { type: 'integer', format: 'int32' },
          }),
        ],
      },
      shape: ref('shop.Shape'),
    }),
    'shop.Shape': {
      anyOf: [
        subtype('circle', { radius: decimal }),
        subtype('square', { side: { type: 'number', format: 'double' } }),
        subtype('stack', { count: long, top: ref('shop.Shape') }),
      ],
    },
    'shop.Money': object({
      amount: long,
      lines: { type: 'array', items: object({ price: decimal }) },
    }),
  },
};

describe('exact numbers through a generated client', () => {
  it('reads and writes them exactly through recursion, unions, a command body and a service route', async () => {
    const generation = await generateCompiling(
      MANIFEST,
      `import { ShopClient, type Tree, type Prices, type Money } from './out/index.js';
       declare const shop: ShopClient;
       const tree: Tree = await shop.tree.state.get('t1').then(snapshot => snapshot.state);
       const deep: string = tree.children[0]!.children[0]!.amount;
       const fee: string | undefined = tree.graft?.fee;
       const prices: Prices = await shop.price.state.get('p1').then(snapshot => snapshot.state);
       const count: number = prices.tagged.kind === 'count' ? prices.tagged.amount + 1 : 0;
       const exact: string = prices.tagged.kind === 'decimal' ? prices.tagged.amount : '';
       const money: Money = await shop.routes.money({ amount: '1', lines: [] });
       const amount: string = money.amount;
       void [deep, fee, count, exact, amount];`,
    );
    directories.push(generation.dir);
    expect(generation.read('shop/textNumbers.ts')).toContain(
      "export const treeNumbers: TextNumbers = { amount: true, children: { '*': () => treeNumbers }, graft: () => treeNumbers2 };",
    );
    // The tree with its fee recurs as the tree does: a constant of its own.
    expect(generation.read('shop/textNumbers.ts')).toContain(
      "/** The exact numbers of `shop.Tree` with what an `allOf` says beside it, a recursive type: its own marks, and others', read them lazily. */\nexport const treeNumbers2: TextNumbers = { amount: true, children: { '*': () => treeNumbers }, graft: () => treeNumbers2, fee: true };",
    );
    const output = generation.output;
    expect(typeCheck(output, BUNDLER_OPTIONS)).toEqual([]);
    const printed = runGenerated(
      output,
      `const answers = {
  '/shop/tree/t1/state': '{"version":1,"state":{"amount":${LONG},"children":[{"amount":${LONG},"children":[{"amount":${LONG},"children":[]}]}],"graft":{"amount":${LONG},"children":[],"fee":${DECIMAL},"graft":{"amount":${LONG},"children":[],"fee":${DECIMAL}}}}}',
  '/shop/price/p1/state': '{"version":1,"state":{"either":${DECIMAL},"tagged":{"kind":"count","amount":3},"shape":{"kind":"stack","count":${LONG},"top":{"kind":"circle","radius":${DECIMAL}}}}}',
  '/shop/price/p2/state': '{"version":1,"state":{"either":{"amount":${DECIMAL}},"tagged":{"amount":${DECIMAL},"kind":"decimal"},"shape":{"kind":"square","side":0.1}}}',
  '/shop/money': '{"amount":${LONG},"lines":[{"price":${DECIMAL}}]}',
  '/shop/tree/t1/graft': ${JSON.stringify(COMMAND_RESULT_JSON)},
};
globalThis.fetch = async (url, init) => {
  requests.push({ url: String(url), body: init?.body ?? null });
  const path = new URL(String(url)).pathname;
  return new Response(answers[path], { headers: { 'Content-Type': 'application/json' } });
};
const fetcher = new Fetcher({ baseURL: 'http://shop', headers: {} });
const { ShopClient } = await import('./shop/index.js');
const shop = new ShopClient({ fetcher });
const tree = (await shop.tree.state.get('t1')).state;
const first = (await shop.price.state.get('p1')).state;
const second = (await shop.price.state.get('p2')).state;
const money = await shop.routes.money({ amount: '${LONG}', lines: [{ price: '${DECIMAL}' }] });
await shop.tree.commands.graft('t1', { branch: { amount: '${LONG}', children: [{ amount: '${LONG}', children: [] }] } });
console.log(JSON.stringify({ tree, first, second, money, sent: requests.filter(r => r.body).map(r => r.body) }));`,
    );
    const { tree, first, second, money, sent } = JSON.parse(printed);
    expect(tree).toEqual({
      amount: LONG,
      children: [{ amount: LONG, children: [{ amount: LONG, children: [] }] }],
      graft: {
        amount: LONG,
        children: [],
        fee: DECIMAL,
        graft: { amount: LONG, children: [], fee: DECIMAL },
      },
    });
    expect(first).toEqual({
      either: DECIMAL,
      // The count branch is a number: amount + 1 is 4.
      tagged: { kind: 'count', amount: 3 },
      shape: {
        kind: 'stack',
        count: LONG,
        top: { kind: 'circle', radius: DECIMAL },
      },
    });
    expect(second).toEqual({
      either: { amount: DECIMAL },
      tagged: { amount: DECIMAL, kind: 'decimal' },
      shape: { kind: 'square', side: 0.1 },
    });
    expect(money).toEqual({ amount: LONG, lines: [{ price: DECIMAL }] });
    expect(sent).toEqual([
      `{"amount":${LONG},"lines":[{"price":${DECIMAL}}]}`,
      `{"branch":{"amount":${LONG},"children":[{"amount":${LONG},"children":[]}]}}`,
    ]);
  }, 60000);

  it('refuses a union whose alternatives read a number differently with nothing to tell them apart', async () => {
    const error = await generateFailing({
      format: 1,
      contexts: [
        {
          name: 'shop',
          aggregates: [
            { name: 'price', state: { schema: '#/$defs/shop.Price' } },
          ],
        },
      ],
      $defs: {
        'shop.Price': object({
          quote: {
            anyOf: [
              object({ amount: decimal, currency: { type: 'string' } }),
              object({ amount: { type: 'integer', format: 'int32' } }),
            ],
          },
        }),
      },
    });
    expect(error).toContain(
      'The alternatives of shop.Price.quote disagree at amount: one is `decimal`, read as its exact text, another `int32`, read as a number, and no member with a constant value tells them apart. Give the alternatives a discriminator (@JsonTypeInfo with @JsonSubTypes), or the same number format.',
    );
  });

  it('sends and reads a string under the name of another alternative exact number through command and route clients (#10583)', async () => {
    const string = { type: 'string' };
    const lineUnion = {
      oneOf: [
        object({ kind: { const: 'card' }, no: long }),
        object({ kind: { const: 'named' }, no: string }),
      ],
    };
    const generation = await generateCompiling(
      {
        format: 1,
        contexts: [
          {
            name: 'shop',
            aggregates: [
              {
                name: 'pay',
                state: { schema: '#/$defs/shop.PayState' },
                commands: [
                  {
                    name: 'Record',
                    schema: '#/$defs/shop.Record',
                    routes: [{ method: 'POST', path: '/shop/pay/{id}/record' }],
                  },
                ],
              },
            ],
            routes: [
              {
                name: 'echo',
                route: { method: 'POST', path: '/shop/echo' },
                request: ref('shop.Record'),
                response: ref('shop.Record'),
              },
            ],
          },
        ],
        $defs: {
          'shop.PayState': object({
            lines: { type: 'array', items: lineUnion },
          }),
          'shop.Record': object({ lines: { type: 'array', items: lineUnion } }),
        },
      },
      `import { ShopClient } from './out/index.js';
       declare const shop: ShopClient;
       await shop.pay.commands.record('p1', {
         lines: [
           { kind: 'card', no: '9007199254740993' },
           { kind: 'named', no: 'A-17' },
         ],
       });
       await shop.routes.echo({
         lines: [
           { kind: 'card', no: '9007199254740993' },
           { kind: 'named', no: '0017' },
         ],
       });`,
    );
    directories.push(generation.dir);
    expect(generation.read('shop/pay/aggregate.ts')).toContain(
      "textNumbersBy('kind', { card: { no: true } })",
    );
    const wire = `{"lines":[{"kind":"card","no":${LONG}},{"kind":"named","no":"${LONG}"},{"kind":"named","no":"0017"},{"kind":"named","no":"A-17"}]}`;
    const printed = runGenerated(
      generation.output,
      `globalThis.fetch = async (url, init) => {
  requests.push({ url: String(url), body: init?.body ?? null });
  const path = new URL(String(url)).pathname;
  const body = path === '/shop/echo' ? ${JSON.stringify(wire)} : ${JSON.stringify(COMMAND_RESULT_JSON)};
  return new Response(body, { headers: { 'Content-Type': 'application/json' } });
};
const fetcher = new Fetcher({ baseURL: 'http://shop', headers: {} });
const { ShopClient } = await import('./shop/index.js');
const shop = new ShopClient({ fetcher });
const payload = {
  lines: [
    { kind: 'card', no: '${LONG}' },
    { kind: 'named', no: '${LONG}' },
    { kind: 'named', no: '0017' },
    { kind: 'named', no: 'A-17' },
  ],
};
await shop.pay.commands.record('p1', payload);
const echoed = await shop.routes.echo(payload);
console.log(JSON.stringify({ echoed, sent: requests.map(r => r.body) }));`,
    );
    const { echoed, sent } = JSON.parse(printed);
    expect(sent).toEqual([wire, wire]);
    expect(echoed).toEqual({
      lines: [
        { kind: 'card', no: LONG },
        { kind: 'named', no: LONG },
        { kind: 'named', no: '0017' },
        { kind: 'named', no: 'A-17' },
      ],
    });
  }, 60000);

  it('refuses a union whose alternatives disagree between an exact number and a string with nothing to tell them apart (#10583)', async () => {
    const error = await generateFailing({
      format: 1,
      contexts: [
        {
          name: 'shop',
          aggregates: [{ name: 'pay', state: { schema: '#/$defs/shop.Pay' } }],
        },
      ],
      $defs: {
        'shop.Pay': object({
          ref: {
            oneOf: [object({ no: long }), object({ no: { type: 'string' } })],
          },
        }),
      },
    });
    expect(error).toContain(
      'The alternatives of shop.Pay.ref disagree at no: one is `int64`, read as its exact text, another a string',
    );
  });
});

describe('an exact number whose property is named __proto__', () => {
  it('keeps its mark as a member of its own, on the aggregate and in the literal written', async () => {
    const generation = await generateCompiling({
      format: 1,
      contexts: [
        {
          name: 'probe',
          aggregates: [{ name: 'thing', state: { schema: '#/$defs/a.State' } }],
        },
      ],
      $defs: {
        'a.State': {
          type: 'object',
          required: ['__proto__'],
          // A computed key: a plain `__proto__:` would set the prototype.
          properties: {
            ['__proto__']: decimal,
            lines: {
              type: 'array',
              items: { type: 'object', properties: { ['__proto__']: long } },
            },
          },
        },
      },
    });
    directories.push(generation.dir);
    // The generated type says string: the client reads it as its text.
    expect(generation.read('probe/types.ts')).toContain('__proto__: string;');
    expect(generation.read('probe/thing/aggregate.ts')).toContain(
      "['__proto__']: true",
    );
    const printed = runGenerated(
      generation.output,
      `const { ThingAggregate } = await import('./probe/thing/aggregate.js');
const state = ThingAggregate.textNumbers.state;
console.log(JSON.stringify([Object.getOwnPropertyNames(state), Object.getOwnPropertyNames(state.lines['*'])]));`,
    );
    expect(JSON.parse(printed)).toEqual([
      ['__proto__', 'lines'],
      ['__proto__'],
    ]);
  });
});

describe('exact numbers under dynamic map keys through a generated client (#9030)', () => {
  it('emits textNumbersMap with declared siblings so filters, groups, and metrics stay exact on map keys without breaking declared strings', async () => {
    const string = { type: 'string' };
    const int32 = { type: 'integer', format: 'int32' };
    const line = {
      type: 'object',
      properties: {
        sku: string,
        count: int32,
        product: object({ name: string, qty: int32 }),
      },
      additionalProperties: long,
    };
    const generation = await generateCompiling(
      {
        format: 1,
        contexts: [
          {
            name: 'shop',
            aggregates: [
              {
                name: 'item',
                state: { schema: '#/$defs/shop.Item' },
                queries: [
                  {
                    model: 'snapshot',
                    routes: [
                      { method: 'POST', path: '/shop/item/snapshot/query' },
                    ],
                  },
                ],
              },
            ],
          },
        ],
        $defs: {
          'shop.Line': line,
          'shop.Item': object({
            attributes: { type: 'object', additionalProperties: long },
            details: {
              type: 'object',
              properties: { color: string, count: int32 },
              additionalProperties: long,
            },
            lines: { type: 'array', items: ref('shop.Line') },
            nested: {
              type: 'array',
              items: { type: 'array', items: ref('shop.Line') },
            },
            buckets: {
              type: 'object',
              additionalProperties: { type: 'array', items: long },
            },
          }),
        },
      },
      `import { ShopClient } from './out/index.js';
       declare const shop: ShopClient;
       void shop.item.snapshots;`,
    );
    directories.push(generation.dir);
    const aggregateCode = generation.read('shop/item/aggregate.ts');
    expect(aggregateCode).toContain('textNumbersMap');
    expect(aggregateCode).toContain('attributes: textNumbersMap(true)');
    expect(aggregateCode).toContain(
      'details: textNumbersMap(true, { color: {}, count: {} })',
    );
    expect(aggregateCode).toContain("buckets: textNumbersMap({ '*': true })");

    const printed = runGenerated(
      generation.output,
      `const { aggregation, filter } = await import('@ahoo-wang/wow-client/dsl');
globalThis.fetch = async (url, init) => {
  requests.push({ url: String(url), body: init?.body ?? null });
  return new Response(
    '{"rows":[{"w":${LONG},"mx":${LONG},"cnt":5}]}',
    { headers: { 'Content-Type': 'application/json' } },
  );
};
const fetcher = new Fetcher({ baseURL: 'http://shop', headers: {} });
const { ShopClient } = await import('./shop/index.js');
const shop = new ShopClient({ fetcher });
const result = await shop.item.snapshots.aggregate({
  filter: filter.and([
    filter.eq('state.attributes.weight', '${LONG}'),
    filter.eq('state.details.weight', '${LONG}'),
    filter.eq('state.details.color', '123'),
    filter.eq('state.lines.weight', '${LONG}'),
    filter.eq('state.lines.product.name', '456'),
    filter.eq('state.nested.product.name', '789'),
    filter.eq('state.buckets.east', '${LONG}'),
  ]),
  groupBy: [
    aggregation.terms('state.attributes.weight', 'w'),
    aggregation.terms('state.details.count', 'cnt'),
  ],
  metrics: [aggregation.max(aggregation.field('state.attributes.weight'), 'mx')],
});
console.log(JSON.stringify({ rows: result.rows, wire: requests[0].body }));`,
    );
    const { rows, wire } = JSON.parse(printed);
    expect(wire).toContain(`"field":"state.attributes.weight","value":${LONG}`);
    expect(wire).toContain(`"field":"state.details.weight","value":${LONG}`);
    expect(wire).toContain('"field":"state.details.color","value":"123"');
    expect(wire).toContain(`"field":"state.lines.weight","value":${LONG}`);
    expect(wire).toContain('"field":"state.lines.product.name","value":"456"');
    expect(wire).toContain('"field":"state.nested.product.name","value":"789"');
    expect(wire).toContain(`"field":"state.buckets.east","value":${LONG}`);
    expect(rows).toEqual([{ w: LONG, mx: LONG, cnt: 5 }]);
  }, 60000);
});
