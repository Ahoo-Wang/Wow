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

/*
 * The definitions a Manifest writes, read as the closed dialect they are
 * written in (`SchemaDialect` of `:manifest`). The schemas are the committed
 * ones, copied with what they refer to into `manifest-definitions.json`, each
 * beside the file it stands in: the services' baselines and the golden
 * fragments of the Kotlin modules, so a shape judged here is one the writer
 * writes.
 */

import type { Manifest } from '@ahoo-wang/wow-client';
import { describe, expect, it } from 'vitest';
import { createWowClientTools } from '../../src/client.js';
import { resolveManifestSchema } from '../../src/client/manifestSchema.js';
import { testFetcher } from '../fixtures/fetchStub.js';
import committed from '../fixtures/manifest-definitions.json';
import { TEST_MANIFEST } from './fixtures.js';

type Definitions = Manifest['$defs'];
type Json = Record<string, unknown>;

/** `@JsonUnwrapped`, sealed types and a subtype that names its own. */
const SHAPES: Definitions = committed.shapes.$defs;
/** A command over a sealed type written inline. */
const GROWN: Definitions = committed.grown.$defs;
/** Computed properties, inline, in a list, in a map and in a subtype. */
const COMPUTED: Definitions = committed.computed.$defs;

const COMMAND = 'crm.customer.CreateCustomer';

/** The tools over a service whose command takes the definition `key` of `defs`. */
function toolsTaking(defs: Definitions, key: string) {
  const manifest = structuredClone(TEST_MANIFEST) as Json & Manifest;
  const command = manifest.contexts[0].aggregates[0].commands[0];
  const route = manifest.contexts[0].routes![2];
  Object.assign(command, { schema: `#/$defs/${key}` });
  Object.assign(route, {
    request: { $ref: `#/$defs/${key}` },
    response: { $ref: `#/$defs/${key}` },
  });
  Object.assign(manifest, { $defs: defs });
  const tools = createWowClientTools({
    services: { crm: { fetcher: testFetcher(), manifest } },
    profile: 'full',
    includeCatalogTool: true,
    commandPolicy: { enabled: true, allowedCommands: [COMMAND] },
  });
  const named = (name: string) => tools.find(tool => tool.name === name)!;
  return {
    command: named('wow_command_execute'),
    catalog: named('catalog_discover'),
  };
}

/** Why the command tool refuses `body` as the definition `key`; `undefined` when it sends it. */
async function refusal(
  defs: Definitions,
  key: string,
  body: Json,
): Promise<string | undefined> {
  const { command } = toolsTaking(defs, key);
  const checked = await command.precheck!({ command: COMMAND, body } as never);
  if (typeof checked === 'boolean') throw new Error('expected a decision');
  return checked.allowed ? undefined : checked.reason;
}

const signal = new AbortController().signal;

/** The definition `key` as `catalog_discover` shows it to who sends it. */
async function shown(defs: Definitions, key: string): Promise<Json> {
  const answer = (await toolsTaking(defs, key).catalog.execute(
    { action: 'command_schema', command: COMMAND },
    { signal },
  )) as { schema: Json; outputTruncated: boolean };
  expect(answer.outputTruncated).toBe(false);
  return answer.schema;
}

/** The definition `key` as `catalog_discover` shows it of a service route. */
async function shownOfRoute(
  defs: Definitions,
  key: string,
): Promise<{ requestSchema: Json; responseSchema: Json }> {
  const answer = (await toolsTaking(defs, key).catalog.execute(
    { action: 'list_routes' },
    { signal },
  )) as {
    routes: { name: string; requestSchema: Json; responseSchema: Json }[];
  };
  return answer.routes.find(route => route.name === 'syncWebhook')!;
}

const at = (schema: unknown, ...path: (string | number)[]): unknown =>
  path.reduce<unknown>(
    (held, key) => (held as Record<string | number, unknown>)[key],
    schema,
  );

describe('a value spelled like a reference is that value (#7798)', () => {
  // `sample.CreateCart` of `PeerContractsTest`: no committed file writes one.
  const defs: Definitions = {
    'sample.CreateCart': {
      type: 'object',
      properties: {
        kind: { type: 'string', const: '#/$defs/sample.CartState' },
        note: { type: 'string', examples: ['#/$defs/sample.Unreferenced'] },
        fallback: {
          type: 'object',
          default: { $ref: '#/$defs/sample.CartState' },
        },
        default: { $ref: '#/$defs/sample.Item' },
      },
    },
    'sample.CartState': { type: 'object' },
    'sample.Unreferenced': { type: 'object' },
    'sample.Item': { type: 'object', required: ['sku'] },
  };

  it('is shown as written, and only a reference is written out', async () => {
    expect(await shown(defs, 'sample.CreateCart')).toEqual({
      ...defs['sample.CreateCart'],
      properties: {
        ...(defs['sample.CreateCart'].properties as Json),
        default: { type: 'object', required: ['sku'] },
      },
    });
  });

  it('is a constant a body gives', async () => {
    const taken = (kind: string) =>
      refusal(defs, 'sample.CreateCart', { kind });
    expect(await taken('#/$defs/sample.CartState')).toBeUndefined();
    expect(await taken('cart')).toBe(
      'Field "kind" must be "#/$defs/sample.CartState".',
    );
  });
});

describe('a keyword beside a $ref holds together with the definition (#6286)', () => {
  // `{ $ref: Node-1, type, properties: { type }, required: ['type'] }`.
  const NODE = 'shapes.board.Node-2';

  it('shows the fields of the definition and the ones beside it', async () => {
    const command = await shown(SHAPES, NODE);
    expect(at(command, 'required')).toEqual(['type']);
    expect(at(command, 'properties', 'type')).toEqual({ const: 'node' });
    expect(at(command, 'allOf', 0, 'required')).toEqual(['children', 'size']);
    expect(Object.keys(at(command, 'allOf', 0, 'properties') as Json)).toEqual([
      'children',
      'size',
    ]);
  });

  it('asks a body for both', async () => {
    expect(await refusal(SHAPES, NODE, { type: 'node' })).toBe(
      'Missing required property "children". Missing required property "size".',
    );
    expect(await refusal(SHAPES, NODE, { children: [], size: 1 })).toBe(
      'Missing required property "type".',
    );
    expect(
      await refusal(SHAPES, NODE, { type: 'node', children: [], size: 1 }),
    ).toBeUndefined();
  });

  it('judges a recursive value to its leaves', async () => {
    const node = (...children: Json[]) => ({ type: 'node', size: 1, children });
    const leaf = { type: 'leaf', size: '9007199254740995' };
    expect(
      await refusal(SHAPES, NODE, node(node(leaf), node())),
    ).toBeUndefined();
    expect(
      await refusal(SHAPES, NODE, node(node(node({ type: 'leaf' })))),
    ).toBe(
      'Missing required property "children[0].children[0].children[0].size".',
    );
  });
});

describe('a deep definition is read whole', () => {
  it.each([
    ['wow.schedule.EnableJob', committed.inventory.$defs],
    ['ops.topology.SyncTopology', committed.ops.$defs],
    ['analytics-catalog.dataset.DraftDataset', committed.catalog.$defs],
  ])('shows %s without a hole', async (key, defs) => {
    expect(JSON.stringify(await shown(defs, key))).not.toMatch(
      /[[:,]null[\],}]/,
    );
  });

  it('judges a body below the eighth level', async () => {
    const topology = (route: Json) => ({
      digest: 'd',
      service: 'shop',
      syncedAt: 1,
      context: {
        name: 'shop',
        aggregates: [
          { name: 'cart', commands: [{ name: 'AddItem', routes: [route] }] },
        ],
      },
    });
    const sync = (route: Json) =>
      refusal(
        committed.ops.$defs,
        'ops.topology.SyncTopology',
        topology(route),
      );
    expect(await sync({ method: 'POST', path: '/' })).toBeUndefined();
    expect(await sync({ method: 'POST' })).toBe(
      'Missing required property "context.aggregates[0].commands[0].routes[0].path".',
    );
  });
});

describe('a computed property is not asked of a caller (D460)', () => {
  const unbranded = { id: '1', code: 'c' };
  const product = { ...unbranded, brandName: 'b' };
  const order = {
    product,
    lines: [product],
    byCode: { c: product },
    payment: { kind: 'card' },
    note: { text: 'n' },
  };
  const create = (body: Json) =>
    refusal(COMPUTED, 'me.ahoo.probe.CreateOrder', body);

  it('takes a body without one, wherever it stands', async () => {
    expect(await create(order)).toBeUndefined();
    expect(
      await refusal(committed.viewStore.$defs, 'view-store.dataset_wording', {
        appId: 'ops',
        dataset: 'orders',
      }),
    ).toBeUndefined();
  });

  it('leaves one that is sent to the service, which does not read it', async () => {
    expect(await create({ ...order, label: 1 })).toBeUndefined();
  });

  it('still asks for the others, in a list and in a map too', async () => {
    expect(
      await create({ ...order, lines: [unbranded], byCode: { c: unbranded } }),
    ).toBe(
      'Missing required property "lines[0].brandName". Missing required property "byCode.c.brandName".',
    );
  });

  it('is required by what the service writes alone', async () => {
    const key = 'me.ahoo.probe.CreateOrder';
    const command = await shown(COMPUTED, key);
    const route = await shownOfRoute(COMPUTED, key);
    const sent = ['product', 'lines', 'byCode', 'payment', 'note'];
    expect(command.required).toEqual(sent);
    expect(route.requestSchema.required).toEqual(sent);
    expect(route.responseSchema.required).toEqual([...sent, 'label']);
    expect(at(command, 'properties', 'label')).toEqual({
      type: 'string',
      readOnly: true,
    });
  });
});

describe('the parts, the alternatives and the constant of a value', () => {
  it('asks for the properties an unwrapped member writes beside its owner', async () => {
    const move = (body: Json) => refusal(SHAPES, 'shapes.board.MoveHome', body);
    expect(await move({ sku: 's' })).toBe(
      'Missing required property "home_street". Missing required property "home_zip".',
    );
    expect(await move({ home_street: 'a', home_zip: 'b', sku: 1 })).toBe(
      'Field "sku" has invalid type; expected string.',
    );
    expect(
      await move({ sku: 's', home_street: 'a', home_zip: 'b' }),
    ).toBeUndefined();
  });

  it('judges a nullable definition as the definition', async () => {
    const enable = (rule: unknown) =>
      refusal(committed.inventory.$defs, 'wow.schedule.EnableJob', {
        job: 'nightly',
        rule,
      });
    expect(await enable(null)).toBeUndefined();
    expect(
      await enable({ cron: '0 0 * * *', misfire: 'catch-up' }),
    ).toBeUndefined();
    expect(await enable({ misfire: 'skip' })).toBe(
      'Field "rule.misfire" must be one of: coalesce, catch-up.',
    );
    expect(await enable('0 0 * * *')).toBe(
      'Field "rule" has invalid type; expected object.',
    );
  });

  it('tells the subtypes of a sealed type by their constant', async () => {
    const add = (payment: Json) =>
      refusal(GROWN, 'shop.AddItem', { productId: 'p', payment });
    expect(await add({ kind: 'bank', holder: 'h' })).toBeUndefined();
    expect(
      await add({ kind: 'card', holder: 'h', number: '4' }),
    ).toBeUndefined();
    expect(await add({ kind: 'card', holder: 'h' })).toBe(
      'Missing required property "payment.number".',
    );
    expect(await add({ kind: 'cash', holder: 'h' })).toBe(
      'Field "payment" is none of the 2 shapes it may be; of the closest: Field "payment.kind" must be "bank".',
    );
  });

  it('reads the positions of a type written as a pair', async () => {
    const board = (payment: unknown) =>
      refusal(SHAPES, 'shapes.board', {
        sku: 's',
        home_street: 'a',
        home_zip: 'b',
        tree: { type: 'leaf', size: 1 },
        payment,
      });
    expect(await board(['ShapePayment$Cash', { note: 'n' }])).toBeUndefined();
    expect(await board(['ShapePayment$Card', { note: 'n' }])).toBe(
      'Missing required property "payment[1].amountMinor".',
    );
  });
});

describe('what is not judged is left to the service', () => {
  it('takes any value where a reference names nothing', async () => {
    const customer = { name: 'Acme', tier: 'pro' };
    const create = (meta: Json) =>
      refusal(TEST_MANIFEST.$defs, 'CreateCustomer', { ...customer, meta });
    expect(await create({ missing: 42 })).toBeUndefined();
    expect(await create({ parent: { parent: { source: 1 } } })).toBe(
      'Field "meta.parent.parent.source" has invalid type; expected string.',
    );
  });

  it('refuses no value for being several of the alternatives', async () => {
    const { payment } = COMPUTED['me.ahoo.probe.CreateOrder']
      .properties as Json;
    const twice = { oneOf: [...(payment as { oneOf: unknown[] }).oneOf, {}] };
    const order = { type: 'object', properties: { payment: twice } };
    expect(
      await refusal({ ...COMPUTED, order }, 'order', {
        payment: { kind: 'card' },
      }),
    ).toBeUndefined();
  });

  it('calls no name unknown that an alternative or a missing definition may have', async () => {
    const closed = { type: 'object', additionalProperties: false };
    const unread: Json[] = [
      { ...closed, anyOf: [{ $ref: '#/$defs/shapes.board.Leaf' }] },
      { ...closed, $ref: '#/$defs/shapes.board.Gone' },
      { ...closed, allOf: [{ $ref: 'https://wow.ahoo.me/leaf.json' }] },
      { ...closed, patternProperties: { '^s': { type: 'integer' } } },
    ];
    const leaf = { type: 'leaf', size: 1 };
    for (const schema of unread) {
      expect(await refusal({ ...SHAPES, schema }, 'schema', leaf)).toBe(
        undefined,
      );
    }
    expect(
      await refusal(
        { ...SHAPES, schema: { ...closed, properties: { size: {} } } },
        'schema',
        leaf,
      ),
    ).toBe('Unknown property "type" is not allowed. Allowed properties: size.');
  });

  it('reads an exact number sent as text as the number it writes', async () => {
    const level = { type: 'integer', format: 'int64', enum: [1, 2] };
    const taken = (value: unknown) =>
      refusal({ body: { properties: { level } } }, 'body', { level: value });
    expect(await taken('2')).toBeUndefined();
    expect(await taken('3')).toBe('Field "level" must be one of: 1, 2.');
  });
});

describe('the reading is bounded', () => {
  it('writes out a bounded number of definitions that double at each step', async () => {
    const defs: Record<string, Json> = {};
    for (let step = 0; step < 40; step += 1) {
      const next = { $ref: `#/$defs/step${step + 1}` };
      defs[`step${step}`] = {
        type: 'object',
        properties: { left: next, right: next },
      };
    }
    const schema = resolveManifestSchema(
      { $ref: '#/$defs/step0' },
      defs,
      'input',
    );
    expect(JSON.stringify(schema).match(/"type"/g)).toHaveLength(256);
  });

  it('asks a value once a definition, not once a path of alternatives', async () => {
    const operands = {
      type: 'array',
      items: { $ref: '#/$defs/filter' },
    };
    const group = { type: 'object', properties: { operands } };
    const defs = {
      filter: { anyOf: [group, { ...group }, { ...group }] },
    };
    let body: Json = { operands: [1] };
    for (let level = 0; level < 60; level += 1) body = { operands: [body] };
    expect(await refusal(defs, 'filter', body)).toContain(
      'has invalid type; expected object.',
    );
  });
});
