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
 * written in (`SchemaDialect` of `:manifest`). `manifest-definitions.json`
 * holds what the Manifest's writer writes of commands of these shapes, and
 * the dialect's keywords: `:manifest-tools`'s
 * `TypeScriptManifestDefinitionsTest` writes it, and fails once the writer
 * writes otherwise. A test that reads a schema of its own says so.
 */

import type { Manifest } from '@ahoo-wang/wow-client';
import { describe, expect, it } from 'vitest';
import { createWowClientTools } from '../../src/client.js';
import { resolveManifestSchema } from '../../src/client/manifestSchema.js';
import { schemaIssues } from '../../src/client/schemaIssues.js';
import type { ToolJsonObject, ToolJsonValue } from '../../src/core/contract.js';
import { testFetcher } from '../fixtures/fetchStub.js';
import written from '../fixtures/manifest-definitions.json';
import { TEST_MANIFEST } from './fixtures.js';

type Definitions = Manifest['$defs'];
type Json = Record<string, unknown>;

/** The definitions the writer writes: `tools.order.<command>`, and what they refer to. */
const DEFS: Definitions = written.$defs;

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
    { action: 'routes' },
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

describe('a recursive subtype carries its discriminator directly in its single definition (#10484)', () => {
  const NODE = 'tools.ShapeTree.Node';

  it('shows the fields of the definition and its discriminator flat without allOf', async () => {
    const command = await shown(DEFS, NODE);
    expect(command.allOf).toBeUndefined();
    expect(at(command, 'required')).toEqual(['children', 'size', 'type']);
    expect(at(command, 'properties', 'type')).toEqual({ const: 'node' });
    expect(Object.keys(at(command, 'properties') as Json)).toEqual([
      'children',
      'size',
      'type',
    ]);
  });

  it('asks a body for both', async () => {
    expect(await refusal(DEFS, NODE, { type: 'node' })).toBe(
      'Missing required property "children". Missing required property "size".',
    );
    expect(await refusal(DEFS, NODE, { children: [], size: 1 })).toBe(
      'Missing required property "type".',
    );
    expect(
      await refusal(DEFS, NODE, { type: 'node', children: [], size: 1 }),
    ).toBeUndefined();
  });

  it('judges a recursive value to its leaves', async () => {
    const node = (...children: Json[]) => ({ type: 'node', size: 1, children });
    const leaf = { type: 'leaf', size: '9007199254740995' };
    expect(await refusal(DEFS, NODE, node(node(leaf), node()))).toBeUndefined();
    expect(await refusal(DEFS, NODE, node(node(node({ type: 'leaf' }))))).toBe(
      'Missing required property "children[0].children[0].children[0].size".',
    );
  });
});

describe('a deep definition is read whole', () => {
  const TOPOLOGY = 'tools.order.SyncTopology';

  it.each([TOPOLOGY, 'tools.order.EnableJob', 'tools.order.CreateOrder'])(
    'shows %s with every definition written out',
    async key => {
      const text = JSON.stringify(await shown(DEFS, key));
      expect(text).not.toContain('"$ref"');
      expect(text).not.toMatch(/[[:,]null[\],}]/);
    },
  );

  it('shows a recursive definition once, and refers to it below', async () => {
    const board = await shown(DEFS, 'tools.order.WriterShapes');
    const tree = { $ref: '#/$defs/tools.ShapeTree' };
    const node = at(board, 'properties', 'tree', 'anyOf', 1);
    expect(at(node, 'properties', 'children')).toEqual({
      type: 'array',
      items: tree,
    });
    expect(JSON.stringify(board).match(/"\$ref"/g)).toHaveLength(1);
  });

  it('judges a body below the eighth level', async () => {
    const sync = (route: Json) =>
      refusal(DEFS, TOPOLOGY, {
        digest: 'd',
        context: {
          name: 'shop',
          aggregates: [
            { name: 'cart', commands: [{ name: 'AddItem', routes: [route] }] },
          ],
        },
      });
    expect(await sync({ method: 'POST', path: '/' })).toBeUndefined();
    expect(await sync({ method: 'POST' })).toBe(
      'Missing required property "context.aggregates[0].commands[0].routes[0].path".',
    );
  });
});

const ORDER = 'tools.order.CreateOrder';
const unbranded = { id: '1', code: 'c' };
const product = { ...unbranded, brandName: 'b' };
const order = {
  product,
  lines: [product],
  byCode: { c: product },
  payment: { kind: 'card', holder: 'h', number: '4' },
  discount: { kind: 'percent', percent: 10 },
  shipping: { kind: 'express', carrier: 'c' },
};
/** Why a `CreateOrder` with `given` in it is refused. */
const create = (given: Json) => refusal(DEFS, ORDER, { ...order, ...given });

describe('a computed property is not asked of a caller (D460)', () => {
  it('takes a body without one, wherever it stands', async () => {
    expect(await create({})).toBeUndefined();
  });

  it('leaves one that is sent to the service, which does not read it', async () => {
    expect(await create({ label: 1 })).toBeUndefined();
  });

  it('still asks for the others, in a list and in a map too', async () => {
    expect(await create({ lines: [unbranded], byCode: { c: unbranded } })).toBe(
      'Missing required property "lines[0].brandName". Missing required property "byCode.c.brandName".',
    );
  });

  it('is required by what the service writes alone', async () => {
    const command = await shown(DEFS, ORDER);
    const route = await shownOfRoute(DEFS, ORDER);
    const sent = [
      'byCode',
      'discount',
      'lines',
      'payment',
      'product',
      'shipping',
    ];
    expect(command.required).toEqual(sent);
    expect(route.requestSchema.required).toEqual(sent);
    expect(route.responseSchema.required).toEqual([
      'byCode',
      'discount',
      'label',
      'lines',
      'payment',
      'product',
      'shipping',
    ]);
    expect(at(command, 'properties', 'label')).toEqual({
      type: 'string',
      readOnly: true,
    });
  });

  // No definition of the writer's requires a name beside the reference that
  // computes it: these are the test's own, over one that does.
  it('is not required beside the definition that computes it', async () => {
    const reference = {
      $ref: '#/$defs/tools.TypeScriptManifestDefinitionsTest.Product',
    };
    const required = ['searchCode', 'code'];
    for (const labelled of [
      { ...reference, required },
      { allOf: [reference, { required }] },
      { ...reference, anyOf: [{ required }] },
    ]) {
      const defs = { ...DEFS, labelled };
      expect(await refusal(defs, 'labelled', product)).toBeUndefined();
      expect(await refusal(defs, 'labelled', { id: '1', brandName: 'b' })).toBe(
        'Missing required property "code".',
      );
      const text = JSON.stringify(await shown(defs, 'labelled'));
      expect(text).toContain('"required":["code"]');
      expect(text).not.toContain('"searchCode",');
    }
  });
});

describe('a type id a subtype computes is asked of a caller', () => {
  // `EXISTING_PROPERTY`: `kind` is computed in the subtype's own part, and a
  // constant in the part beside it, by which the service reads the subtype.
  it('is asked for and judged', async () => {
    expect(await create({ discount: { percent: 10 } })).toBe(
      'Field "discount" is none of the 2 shapes it may be; of the closest: Missing required property "discount.kind".',
    );
    expect(await create({ discount: { kind: 'bogo', percent: 10 } })).toBe(
      'Field "discount" is none of the 2 shapes it may be; of the closest: Field "discount.kind" must be "percent".',
    );
    expect(await create({ discount: { kind: 'amount', percent: 10 } })).toBe(
      'Missing required property "discount.amountMinor".',
    );
    expect(
      await create({ discount: { kind: 'amount', amountMinor: '5' } }),
    ).toBeUndefined();
  });

  it('is not asked for of the subtype a value without one is read as', async () => {
    expect(await create({ shipping: { days: 2 } })).toBeUndefined();
    expect(await create({ shipping: { carrier: 'c' } })).toBe(
      'Field "shipping" is none of the 2 shapes it may be; of the closest: Missing required property "shipping.kind".',
    );
  });

  it('is shown as required where it is', async () => {
    const properties = at(await shown(DEFS, ORDER), 'properties');
    const required = (name: string, subtype: number) =>
      at(properties, name, 'anyOf', subtype, 'required');
    expect(required('discount', 0)).toEqual(['amountMinor', 'kind']);
    expect(required('discount', 1)).toEqual(['kind', 'percent']);
    expect(required('shipping', 0)).toEqual(['carrier', 'kind']);
    expect(required('shipping', 1)).toEqual(['days']);
  });
});

describe('the numbers to send as text', () => {
  it('are named in a map, in a list of a map and at a position', async () => {
    const exact = async (key: string) => {
      const answer = (await toolsTaking(DEFS, key).catalog.execute(
        { action: 'command_schema', command: COMMAND },
        { signal },
      )) as { exactNumberFields: string[] };
      return answer.exactNumberFields;
    };
    expect(await exact('tools.order.AdjustStock')).toEqual([
      'batches{}[]',
      'bySku{}',
    ]);
    expect(await exact('tools.order.WriterShapes')).toEqual([
      'payment[1].amountMinor',
      'tree.size',
    ]);
  });
});

describe('the parts, the alternatives and the constant of a value', () => {
  it('asks for the properties an unwrapped member writes beside its owner', async () => {
    const move = (body: Json) => refusal(DEFS, 'tools.order.MoveHome', body);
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
      refusal(DEFS, 'tools.order.EnableJob', { job: 'nightly', rule });
    expect(await enable(null)).toBeUndefined();
    expect(
      await enable({ cron: '0 0 * * *', misfire: 'catch-up' }),
    ).toBeUndefined();
    expect(await enable({ cron: '0 0 * * *', misfire: 'skip' })).toBe(
      'Field "rule.misfire" must be one of: coalesce, catch-up.',
    );
    expect(await enable('0 0 * * *')).toBe(
      'Field "rule" has invalid type; expected object.',
    );
  });

  it('tells the subtypes of a sealed type by their constant', async () => {
    const pay = (payment: Json) => create({ payment });
    expect(await pay({ kind: 'bank', holder: 'h' })).toBeUndefined();
    expect(await pay({ kind: 'card', holder: 'h' })).toBe(
      'Missing required property "payment.number".',
    );
    expect(await pay({ kind: 'cash', holder: 'h' })).toBe(
      'Field "payment" is none of the 2 shapes it may be; of the closest: Field "payment.kind" must be "bank".',
    );
  });

  it('reads the positions of a type written as a pair', async () => {
    const board = (payment: unknown) =>
      refusal(DEFS, 'tools.order.WriterShapes', {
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

describe("the dialect's keywords", () => {
  const defs: Definitions = { text: { type: 'string' } };
  const reference = { $ref: '#/$defs/text' };
  const KEYWORDS = Object.entries(written.keywords);

  it('are each read as holding schemas, or a value, as the dialect says', () => {
    for (const [keyword, how] of KEYWORDS) {
      const holding = (schema: unknown) =>
        how === 'list' ? [schema] : how === 'named' ? { name: schema } : schema;
      expect(
        resolveManifestSchema(
          { [keyword]: holding(reference) },
          defs,
          'output',
        ),
        keyword,
      ).toEqual({
        // A value spelled like a reference is that value.
        [keyword]: holding(how === 'value' ? reference : defs.text),
      });
    }
  });

  it('that hold schemas are each read of a body', () => {
    /** A value whose part under the keyword is no text. */
    const wrong: Record<string, ToolJsonValue> = {
      properties: { name: 1 },
      items: [1],
      additionalProperties: { name: 1 },
      prefixItems: [1],
      allOf: 1,
      anyOf: 1,
      oneOf: 1,
    };
    const holding: Record<string, unknown> = {
      one: reference,
      list: [reference],
      named: { name: reference },
    };
    // A name is always text, so its schema is told by another test, below.
    const schemas = KEYWORDS.filter(
      ([keyword, how]) => how !== 'value' && keyword !== 'propertyNames',
    );
    expect(Object.keys(wrong).sort()).toEqual(
      schemas.map(([keyword]) => keyword).sort(),
    );
    for (const [keyword, how] of schemas) {
      const schema = { properties: { at: { [keyword]: holding[how] } } };
      expect(
        schemaIssues({ at: wrong[keyword] }, schema, defs),
        keyword,
      ).toEqual([
        expect.stringContaining('has invalid type; expected string.'),
      ]);
    }
  });

  it('that say what a map is keyed by are read of each name', () => {
    const counts = {
      type: 'object',
      propertyNames: { $ref: '#/$defs/depot' },
      additionalProperties: { type: 'integer' },
    };
    const issues = (body: ToolJsonObject) =>
      schemaIssues(
        { counts: body },
        { properties: { counts } },
        { depot: { type: 'string', enum: ['A', 'B'] } },
      );
    expect(issues({ A: 1, B: 2 })).toEqual([]);
    expect(issues({ A: 1, C: 2 })).toEqual([
      'Field "counts.C{key}" must be one of: A, B.',
    ]);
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
    const { payment } = DEFS[ORDER].properties as Json;
    const paymentSchema =
      typeof (payment as Json).$ref === 'string'
        ? DEFS[((payment as Json).$ref as string).replace(/^#\/\$defs\//, '')]
        : (payment as Json);
    const twice = {
      oneOf: [...(paymentSchema as { anyOf: unknown[] }).anyOf, {}],
    };
    const paid = { type: 'object', properties: { payment: twice } };
    expect(
      await refusal({ ...DEFS, paid }, 'paid', {
        payment: { kind: 'bank', holder: 'h' },
      }),
    ).toBeUndefined();
  });

  it('calls no name unknown that an alternative or a missing definition may have', async () => {
    const closed = { type: 'object', additionalProperties: false };
    const unread: Json[] = [
      { ...closed, anyOf: [{ $ref: '#/$defs/tools.order.Leaf' }] },
      { ...closed, $ref: '#/$defs/tools.order.Gone' },
      { ...closed, allOf: [{ $ref: 'https://wow.ahoo.me/leaf.json' }] },
      { ...closed, patternProperties: { '^s': { type: 'integer' } } },
    ];
    const leaf = { type: 'leaf', size: 1 };
    for (const schema of unread) {
      expect(await refusal({ ...DEFS, schema }, 'schema', leaf)).toBe(
        undefined,
      );
    }
    expect(
      await refusal(
        { ...DEFS, schema: { ...closed, properties: { size: {} } } },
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
