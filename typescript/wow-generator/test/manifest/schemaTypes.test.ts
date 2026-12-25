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
import { join } from 'node:path';
import { afterAll, describe, expect, it } from 'vitest';
import { parseContent } from '../../src/input/parsers';
import { analyzeManifest } from '../../src/manifest/analyze';
import type { JsonSchema, ManifestDocument } from '../../src/manifest/document';
import { mergeEqualTypes } from '../../src/manifest/equalTypes';
import { plainNumber } from '../../src/manifest/exactNumberLiterals';
import { SchemaTypes, wordsOf } from '../../src/manifest/schemaTypes';
import {
  BUNDLER_OPTIONS,
  generateCold,
  PACKAGE_ROOT,
  removeDirectories,
  typeCheck,
} from '../support/generation';
import { manifest, schema } from '../support/manifestProbes';

const ref = (key: string) => ({ $ref: `#/$defs/${key}` });

/** The state fields of the state `a.State` among `defs`. */
const fieldsOf = (defs: Record<string, JsonSchema>) =>
  new SchemaTypes(defs).fields(ref('a.State'), 'state');

describe("an aggregate's state fields, as the Kotlin StateFields.of walks them", () => {
  it("names the paths within the eShop order's items, as EshopOrderingContract.Order does", () => {
    const ordering = JSON.parse(
      readFileSync(
        join(PACKAGE_ROOT, 'test', 'manifests', 'eshop-ordering.json'),
        'utf8',
      ),
    ) as ManifestDocument;
    const order = analyzeManifest(ordering).model.contexts[0].aggregates[0];
    // STATE__ITEMS__PRODUCT_ID, STATE__ITEMS__QUANTITY, STATE__ITEMS__UNIT_PRICE.
    expect(order.stateFields).toEqual(
      expect.arrayContaining([
        'state.items',
        'state.items.productId',
        'state.items.quantity',
        'state.items.unitPrice',
      ]),
    );
  });

  it('reads a nullable alternative, of anyOf or oneOf, as the value it holds', () => {
    expect(
      fieldsOf({
        'a.State': {
          type: 'object',
          properties: {
            address: { anyOf: [{ type: 'null' }, ref('a.Address')] },
            billing: { oneOf: [ref('a.Address'), { type: 'null' }] },
          },
        },
        'a.Address': {
          type: 'object',
          properties: { city: { type: 'string' } },
        },
      }),
    ).toEqual([
      'state.address',
      'state.address.city',
      'state.billing',
      'state.billing.city',
    ]);
  });

  it('names the elements of an array of arrays, and of a nullable array, after the array', () => {
    const line = {
      type: 'object',
      properties: { sku: { type: 'string' } },
    };
    expect(
      fieldsOf({
        'a.State': {
          type: 'object',
          properties: {
            grid: { type: 'array', items: { type: 'array', items: line } },
            lines: {
              anyOf: [{ type: 'array', items: line }, { type: 'null' }],
            },
          },
        },
      }),
    ).toEqual([
      'state.grid',
      'state.grid.sku',
      'state.lines',
      'state.lines.sku',
    ]);
  });

  it('stops at a definition already on the path, a polymorphic value and a map', () => {
    expect(
      fieldsOf({
        'a.State': {
          type: 'object',
          properties: {
            children: { type: 'array', items: ref('a.State') },
            payment: {
              anyOf: [ref('a.Card'), ref('a.Cash'), { type: 'null' }],
            },
            labels: {
              type: 'object',
              additionalProperties: { type: 'string' },
            },
          },
        },
        'a.Card': { type: 'object', properties: { last4: {} } },
        'a.Cash': { type: 'object', properties: { amount: {} } },
      }),
    ).toEqual(['state.children', 'state.payment', 'state.labels']);
  });

  it('takes a property it cannot read into as a leaf: a schema of true, another document, a missing definition', () => {
    expect(
      fieldsOf({
        'a.State': {
          type: 'object',
          properties: {
            any: true,
            remote: { $ref: 'other.json#/Address' },
            gone: ref('a.Missing'),
          },
        },
      }),
    ).toEqual(['state.any', 'state.remote', 'state.gone']);
  });

  it('walks inline and $ref allOf parts, filters write-only properties across parts, and guards cycles (#9013)', () => {
    expect(
      fieldsOf({
        'a.State': {
          type: 'object',
          properties: {
            holder: ref('a.Holder'),
            composed: ref('a.Composed'),
            cyclic: ref('a.CycleA'),
          },
        },
        'a.Holder': {
          type: 'object',
          properties: { label: { type: 'string' } },
          allOf: [
            {
              type: 'object',
              properties: {
                hidden: { type: 'string', writeOnly: true },
                shown: { type: 'string' },
                nested: {
                  type: 'object',
                  allOf: [
                    {
                      type: 'object',
                      properties: { leaf: { type: 'number' } },
                    },
                  ],
                },
              },
            },
          ],
        },
        'a.Composed': {
          type: 'object',
          properties: {
            own: { type: 'string' },
            maskedByBase: { type: 'string' },
          },
          allOf: [
            ref('a.Base'),
            { properties: { maskedBySibling: { type: 'string' } } },
          ],
        },
        'a.Base': {
          type: 'object',
          properties: {
            fromBase: { type: 'string' },
            maskedByBase: { type: 'string', writeOnly: true },
            maskedBySibling: { type: 'string', writeOnly: true },
          },
          allOf: [
            {
              type: 'object',
              properties: { fromBaseAllOf: { type: 'boolean' } },
            },
          ],
        },
        'a.CycleA': {
          type: 'object',
          properties: { a: { type: 'string' } },
          allOf: [ref('a.CycleB')],
        },
        'a.CycleB': {
          type: 'object',
          properties: { b: { type: 'string' } },
          allOf: [ref('a.CycleA')],
        },
      }),
    ).toEqual([
      'state.holder',
      'state.holder.label',
      'state.holder.shown',
      'state.holder.nested',
      'state.holder.nested.leaf',
      'state.composed',
      'state.composed.own',
      'state.composed.fromBase',
      'state.composed.fromBaseAllOf',
      'state.cyclic',
      'state.cyclic.a',
      'state.cyclic.b',
    ]);
  });

  it('walks an allOf-only root state schema and nullable/array $ref wrappers (#9013)', () => {
    expect(
      fieldsOf({
        'a.State': {
          allOf: [
            {
              type: 'object',
              properties: {
                tag: { type: 'string' },
                items: ref('a.ItemList'),
                opt: ref('a.NullablePart'),
              },
            },
          ],
        },
        'a.ItemList': {
          type: 'array',
          items: {
            type: 'object',
            allOf: [{ properties: { sku: { type: 'string' } } }],
          },
        },
        'a.NullablePart': {
          anyOf: [
            {
              type: 'object',
              allOf: [{ properties: { code: { type: 'string' } } }],
            },
            { type: 'null' },
          ],
        },
      }),
    ).toEqual([
      'state.tag',
      'state.items',
      'state.items.sku',
      'state.opt',
      'state.opt.code',
    ]);
  });

  it('throws GeneratorError when two distinct state paths collide on one query field constant, while allowing a repeated path in allOf', () => {
    expect(() =>
      fieldsOf({
        'a.State': {
          type: 'object',
          properties: {
            orderId: { type: 'string' },
            order_id: { type: 'string' },
          },
        },
      }),
    ).toThrow(/state\.orderId.*state\.order_id.*STATE__ORDER_ID/);

    expect(
      fieldsOf({
        'a.State': {
          allOf: [
            { type: 'object', properties: { orderId: { type: 'string' } } },
            { type: 'object', properties: { orderId: { type: 'string' } } },
          ],
        },
      }),
    ).toEqual(['state.orderId']);
  });
});

describe('exact-number enum and const literal types', () => {
  it('emits string literals for exact-number formats (int64, bigint, decimal) and keeps null on nullable enums', () => {
    const types = new SchemaTypes({});
    expect(
      types.type(
        { type: 'integer', format: 'int64', enum: [1, 2] },
        'a.Int64Enum',
      ),
    ).toBe("'1' | '2'");
    expect(
      types.type(
        { type: 'integer', format: 'int64', const: 42 },
        'a.Int64Const',
      ),
    ).toBe("'42'");
    expect(
      types.type(
        { type: ['integer', 'null'], format: 'int64', enum: [1, 2, null] },
        'a.NullableInt64Enum',
      ),
    ).toBe("'1' | '2' | null");
    expect(
      types.type(
        {
          anyOf: [
            { type: 'integer', format: 'bigint', enum: [10, 20] },
            { type: 'null' },
          ],
        },
        'a.NullableBigIntEnum',
      ),
    ).toBe("('10' | '20') | null");
    // Missing `type` beside format: 'int64' agrees with textNumbers.ts and stays numeric literals.
    expect(
      types.type({ format: 'int64', enum: [1, 2] }, 'a.UntypedInt64Enum'),
    ).toBe('1 | 2');
    expect(
      types.type({ format: 'int64', const: 42 }, 'a.UntypedInt64Const'),
    ).toBe('42');
    // Non-exact int32 stays number literals (control).
    expect(
      types.type(
        { type: 'integer', format: 'int32', enum: [1, 2] },
        'a.Int32Enum',
      ),
    ).toBe('1 | 2');
  });

  it('preserves exact JSON source text for int64/bigint, widens decimal to string, and keeps unequal large ints distinct in equalTypes', () => {
    const parsed = parseContent<Record<string, JsonSchema>>(`{
      "int64Enum": { "type": "integer", "format": "int64", "enum": [1, 9007199254740993] },
      "int64Const": { "type": "integer", "format": "int64", "const": 9007199254740993 },
      "decimalEnum": { "type": "number", "format": "decimal", "enum": [1.10, 1.0, 0.0000001] },
      "nullableDecimalEnum": { "type": ["number", "null"], "format": "decimal", "enum": [1.10, null] },
      "decimalConst": { "type": "number", "format": "decimal", "const": 1E-7 },
      "bigintEnum": { "type": "integer", "format": "bigint", "enum": [1000000000000000000000000, 1e+24, 123456789012345678901234567890] },
      "bigintNegExpConst": { "type": "integer", "format": "bigint", "const": -1.5E+2 },
      "hugeExpConst": { "type": "integer", "format": "bigint", "const": 1e+500 }
    }`);
    const types = new SchemaTypes({});
    expect(types.type(parsed.int64Enum!, 'a.Int64Enum')).toBe(
      "'1' | '9007199254740993'",
    );
    expect(types.type(parsed.int64Const!, 'a.Int64Const')).toBe(
      "'9007199254740993'",
    );
    expect(types.type(parsed.decimalEnum!, 'a.DecimalEnum')).toBe('string');
    expect(
      types.type(parsed.nullableDecimalEnum!, 'a.NullableDecimalEnum'),
    ).toBe('string | null');
    expect(types.type(parsed.decimalConst!, 'a.DecimalConst')).toBe('string');
    expect(types.type(parsed.bigintEnum!, 'a.BigIntEnum')).toBe(
      "'1000000000000000000000000' | '123456789012345678901234567890'",
    );
    expect(types.type(parsed.bigintNegExpConst!, 'a.BigIntNegExpConst')).toBe(
      "'-150'",
    );
    expect(types.type(parsed.hugeExpConst!, 'a.HugeExpConst')).toBe("'1e+500'");
    expect(plainNumber('1E-7')).toBe('0.0000001');

    // equalTypes must not merge two defs whose int64 literals round to the same JS double.
    const doc = parseContent<ManifestDocument>(`{
      "format": 1,
      "contexts": [{
        "name": "shop",
        "aggregates": [
          { "name": "cart", "state": { "schema": "#/$defs/shop.cart.State" }, "commands": [], "events": [] },
          { "name": "order", "state": { "schema": "#/$defs/shop.order.State" }, "commands": [], "events": [] }
        ]
      }],
      "$defs": {
        "shop.cart.State": { "type": "object", "properties": { "code": { "$ref": "#/$defs/shop.cart.Code" } } },
        "shop.order.State": { "type": "object", "properties": { "code": { "$ref": "#/$defs/shop.order.Code" } } },
        "shop.cart.Code": { "type": "integer", "format": "int64", "enum": [9007199254740993] },
        "shop.order.Code": { "type": "integer", "format": "int64", "enum": [9007199254740992] },
        "shop.cart.Same": { "type": "integer", "format": "int64", "const": 9007199254740993 },
        "shop.order.Same": { "type": "integer", "format": "int64", "const": 9007199254740993, "description": "shared" }
      }
    }`);
    const merged = mergeEqualTypes(doc, new Map());
    const mergedTypes = new SchemaTypes(merged.$defs ?? {});
    expect(mergedTypes.type(merged.$defs!['shop.cart.Code']!, 'c')).toBe(
      "'9007199254740993'",
    );
    expect(mergedTypes.type(merged.$defs!['shop.order.Code']!, 'o')).toBe(
      "'9007199254740992'",
    );
    expect(mergedTypes.type(merged.$defs!['shop.cart.Same']!, 's')).toBe(
      "'9007199254740993'",
    );
    expect(
      (
        merged.$defs!['shop.order.State']!.properties as Record<
          string,
          JsonSchema
        >
      ).code!.$ref,
    ).toBe('#/$defs/shop.order.Code');
  });

  it('falls back to string when exact number source text is unavailable (YAML or lossy doubles)', () => {
    const yamlDoc = parseContent<Record<string, JsonSchema>>(
      [
        'int64Yaml:',
        '  type:',
        '    - integer',
        '    - "null"',
        '  format: int64',
        '  enum:',
        '    - 1',
        '    - 9007199254740993',
        '    - null',
        'decimalYaml:',
        '  type: number',
        '  format: decimal',
        '  enum:',
        '    - 1.10',
        '    - 1.0',
        'decimalConstYaml:',
        '  type: number',
        '  format: decimal',
        '  const: 1.50',
      ].join('\n'),
    );
    const types = new SchemaTypes({});
    expect(types.type(yamlDoc.int64Yaml!, 'a.Int64Yaml')).toBe('string | null');
    expect(types.type(yamlDoc.decimalYaml!, 'a.DecimalYaml')).toBe('string');
    expect(types.type(yamlDoc.decimalConstYaml!, 'a.DecimalConstYaml')).toBe(
      'string',
    );
  });
});

describe('a parameterized type', () => {
  const tree = 'a.Node(java.lang.String?)';
  const defs: Record<string, JsonSchema> = {
    [tree]: {
      type: 'object',
      properties: { children: { type: 'array', items: ref(tree) } },
    },
    'a.Page(a.b.Item,java.util.List(a.Outer$Inner))': {
      type: 'object',
      properties: {},
    },
  };

  it('is written in place unless it refers to itself', () => {
    const types = new SchemaTypes(defs);
    expect(types.inlined(tree)).toBe(false);
    expect(
      types.inlined('a.Page(a.b.Item,java.util.List(a.Outer$Inner))'),
    ).toBe(true);
    expect(types.inlined('a.Node')).toBe(false);
  });

  it('never inlines mutually recursive parameterized defs in namedReferences or refType', () => {
    const even = 'a.Even(java.lang.String)';
    const odd = 'a.Odd(java.lang.String)';
    const wrapper = 'a.Wrapper(java.lang.String)';
    const mutual = new SchemaTypes({
      [even]: {
        type: 'object',
        properties: { next: { $ref: `#/$defs/${odd}` } },
      },
      [odd]: {
        type: 'object',
        properties: { prev: { $ref: `#/$defs/${even}` } },
      },
      [wrapper]: {
        type: 'object',
        properties: { head: { $ref: `#/$defs/${even}` } },
      },
    });
    expect(mutual.inlined(even)).toBe(false);
    expect(mutual.inlined(odd)).toBe(false);
    expect(mutual.inlined(wrapper)).toBe(true);
    mutual.name([even, odd], new Set());
    expect([...mutual.namedReferences({ $ref: `#/$defs/${wrapper}` })]).toEqual(
      [even],
    );
    expect(mutual.refType(wrapper, 'root')).toBe('{ head?: EvenOfString }');
  });

  it('is named by its class, Of and its arguments, several joined by And and nested ones in their place', () => {
    const map = 'java.util.Map(java.lang.String,java.util.List(a.Item?))';
    const types = new SchemaTypes(defs);
    types.name([...Object.keys(defs), map], new Set());
    expect(types.names.get(tree)).toBe('NodeOfString');
    expect(
      types.names.get('a.Page(a.b.Item,java.util.List(a.Outer$Inner))'),
    ).toBe('PageOfItemAndListOfOuterInner');
    expect(types.names.get(map)).toBe('MapOfStringAndListOfItem');
  });

  it("qualifies a class of Wow's own by wow, whose packages say nothing of it to a reader", () => {
    const keys = [
      'shop.result.Hop',
      'wow.result.CommandResult',
      'wow.result.Hop',
      'wow.schedule.Hop',
    ];
    const types = new SchemaTypes(
      Object.fromEntries(keys.map(key => [key, { type: 'object' }])),
    );
    types.name(keys, new Set(['CommandResult']));
    expect(Object.fromEntries(types.names)).toEqual({
      'shop.result.Hop': 'ResultHop',
      'wow.result.CommandResult': 'WowCommandResult',
      'wow.result.Hop': 'WowResultHop',
      'wow.schedule.Hop': 'WowScheduleHop',
    });
  });

  it("qualifies a clash by its class's package, as other names are, and numbers it once that is used up", () => {
    const types = new SchemaTypes({});
    types.name(
      [
        'a.Node(java.lang.String)',
        'b.Node(java.lang.String)',
        'c.NodeOfString',
        'Node(x.String)',
        'Node(y.String)',
      ],
      new Set(),
    );
    expect(Object.fromEntries(types.names)).toEqual({
      // Its arguments' packages qualify nothing.
      'Node(x.String)': 'NodeOfString',
      'Node(y.String)': 'NodeOfString2',
      'a.Node(java.lang.String)': 'ANodeOfString',
      'b.Node(java.lang.String)': 'BNodeOfString',
      'c.NodeOfString': 'CNodeOfString',
    });
  });
});

describe('the type of a schema', () => {
  const types = new SchemaTypes({ 'a.Id': { type: 'string' } });
  types.name(['a.Id'], new Set());

  it('is a tuple of its prefixItems, then its items: any where it has none, none where they are false', () => {
    const pair = {
      type: 'array',
      prefixItems: [{ const: 'id' }, { type: 'integer' }],
    };
    expect(types.type(pair, 'x')).toBe("['id', number, ...unknown[]]");
    expect(types.type({ ...pair, items: false }, 'x')).toBe("['id', number]");
    expect(
      types.type({ ...pair, items: { type: ['string', 'null'] } }, 'x'),
    ).toBe("['id', number, ...(string | null)[]]");
  });

  it('is the exact text of a UInt, a ULong and a Number, and a number of a UByte and a UShort', () => {
    // The schemas the Manifest's generator writes of each (#7679); a ULong's maximum, 2^64 - 1, as
    // JSON.parse reads it.
    const unsigned = (format: string, wowClass: string, maximum: number) => ({
      type: 'integer',
      format,
      'x-wow-class': wowClass,
      minimum: 0,
      maximum,
    });
    expect(types.type(unsigned('int64', 'kotlin.UInt', 4294967295), 'x')).toBe(
      'string',
    );
    expect(types.type(unsigned('bigint', 'kotlin.ULong', 2 ** 64), 'x')).toBe(
      'string',
    );
    expect(
      types.type(
        {
          type: 'number',
          format: 'decimal',
          'x-wow-class': 'java.lang.Number',
        },
        'x',
      ),
    ).toBe('string');
    expect(types.type(unsigned('int32', 'kotlin.UByte', 255), 'x')).toBe(
      'number',
    );
    expect(types.type(unsigned('int32', 'kotlin.UShort', 65535), 'x')).toBe(
      'number',
    );
    expect(
      types.type(
        {
          ...unsigned('int64', 'kotlin.UInt', 4294967295),
          type: ['integer', 'null'],
        },
        'x',
      ),
    ).toBe('string | null');
  });

  it('is its reference, the keywords beside it and its compositions at once', () => {
    const kind = { properties: { kind: { const: 'k' } }, required: ['kind'] };
    expect(types.type({ ...ref('a.Id'), ...kind }, 'x')).toBe(
      "Id & { kind: 'k' }",
    );
    expect(
      types.type(
        { ...kind, allOf: [{ properties: { n: { type: 'integer' } } }] },
        'x',
      ),
    ).toBe("{ kind: 'k' } & { n?: number }");
    // `type: object` alone says nothing beside a reference or a composition.
    expect(types.type({ ...ref('a.Id'), type: 'object' }, 'x')).toBe('Id');
    expect(
      types.type(
        { type: 'object', anyOf: [ref('a.Id'), { type: 'null' }] },
        'x',
      ),
    ).toBe('Id | null');
    // A reference to nothing $defs holds leaves what is beside it.
    expect(types.type({ ...ref('a.Gone'), ...kind }, 'x')).toBe(
      "{ kind: 'k' }",
    );
    expect(types.type({ ...ref('a.Gone') }, 'x')).toBe('unknown');
  });

  it('carries title and description from the non-null branch of a nullable inline enum (#8185)', () => {
    const inlineEnum: JsonSchema = {
      type: 'string',
      enum: ['LAST_DAY_OF_MONTH', 'SKIP_PERIOD'],
      title: 'Short month handling',
      description:
        'LAST_DAY_OF_MONTH (last day): run on the last day of the month.\nSKIP_PERIOD (skip): do not run this month.',
    };
    const nullableSchema: JsonSchema = {
      anyOf: [{ type: 'null' }, inlineEnum],
    };
    expect(wordsOf(nullableSchema)).toEqual({
      title: 'Short month handling',
      description:
        'LAST_DAY_OF_MONTH (last day): run on the last day of the month.\nSKIP_PERIOD (skip): do not run this month.',
    });
    // Outer title or description wins item by item over the non-null branch.
    expect(
      wordsOf({
        title: 'Custom title',
        oneOf: [inlineEnum, { type: 'null' }],
      }),
    ).toEqual({
      title: 'Custom title',
      description:
        'LAST_DAY_OF_MONTH (last day): run on the last day of the month.\nSKIP_PERIOD (skip): do not run this month.',
    });
    // Non-nullable unions do not borrow words from a branch.
    expect(wordsOf({ anyOf: [inlineEnum] })).toEqual({});
    expect(wordsOf({ anyOf: [inlineEnum, { type: 'string' }] })).toEqual({});

    const properties = new SchemaTypes({}).properties(
      {
        type: 'object',
        properties: { shortMonthHandling: nullableSchema },
      },
      'Schedule',
    );
    expect(properties).toEqual([
      {
        name: 'shortMonthHandling',
        type: "null | ('LAST_DAY_OF_MONTH' | 'SKIP_PERIOD')",
        optional: true,
        title: 'Short month handling',
        description:
          'LAST_DAY_OF_MONTH (last day): run on the last day of the month.\nSKIP_PERIOD (skip): do not run this month.',
      },
    ]);
  });

  it('falls back to the referenced schema words for bare and nullable $ref properties (#8706)', () => {
    const defs: Record<string, JsonSchema> = {
      'crm.BasicInfo': {
        type: 'object',
        title: 'Basic info',
        description: 'Customer basic details',
        properties: { name: { type: 'string' } },
      },
      'crm.Status': {
        type: 'string',
        enum: ['ACTIVE', 'ARCHIVED'],
        title: 'Customer status',
      },
      'crm.Alias': { $ref: '#/$defs/crm.BasicInfo' },
      'crm.CycleA': { $ref: '#/$defs/crm.CycleB' },
      'crm.CycleB': { $ref: '#/$defs/crm.CycleA' },
    };
    const schemaTypes = new SchemaTypes(defs);
    schemaTypes.name(Object.keys(defs), new Set());

    // Bare $ref inherits title and description from $defs.
    expect(schemaTypes.wordsOf(ref('crm.BasicInfo'))).toEqual({
      title: 'Basic info',
      description: 'Customer basic details',
    });
    // Nullable anyOf / oneOf of $ref + null inherits from the referenced schema.
    expect(
      schemaTypes.wordsOf({ anyOf: [ref('crm.Status'), { type: 'null' }] }),
    ).toEqual({ title: 'Customer status' });
    expect(
      schemaTypes.wordsOf({ oneOf: [{ type: 'null' }, ref('crm.BasicInfo')] }),
    ).toEqual({
      title: 'Basic info',
      description: 'Customer basic details',
    });
    // Property's own title or description wins item by item over the $ref target.
    expect(
      schemaTypes.wordsOf({
        ...ref('crm.BasicInfo'),
        title: 'Primary info',
      }),
    ).toEqual({
      title: 'Primary info',
      description: 'Customer basic details',
    });
    expect(
      schemaTypes.wordsOf({
        anyOf: [ref('crm.BasicInfo'), { type: 'null' }],
        title: 'Secondary info',
        description: 'Optional override',
      }),
    ).toEqual({
      title: 'Secondary info',
      description: 'Optional override',
    });
    // Chained $ref resolves transitively; cycles, missing defs, foreign refs and multi-branch unions terminate safely.
    expect(schemaTypes.wordsOf(ref('crm.Alias'))).toEqual({
      title: 'Basic info',
      description: 'Customer basic details',
    });
    expect(schemaTypes.wordsOf(ref('crm.CycleA'))).toEqual({});
    expect(schemaTypes.wordsOf(ref('crm.Missing'))).toEqual({});
    expect(schemaTypes.wordsOf({ $ref: 'https://example.com/other' })).toEqual(
      {},
    );
    expect(
      schemaTypes.wordsOf({
        anyOf: [ref('crm.BasicInfo'), ref('crm.Status'), { type: 'null' }],
      }),
    ).toEqual({});
  });

  it('emits JSDoc on members of inline objects, nested objects, and inline array items (#8706)', () => {
    const defs: Record<string, JsonSchema> = {
      'crm.Status': {
        type: 'string',
        enum: ['ACTIVE', 'INACTIVE'],
        title: 'Status',
      },
    };
    const schemaTypes = new SchemaTypes(defs);
    schemaTypes.name(['crm.Status'], new Set());

    const timeline: JsonSchema = {
      type: 'object',
      required: ['lastEnabledAt'],
      properties: {
        lastEnabledAt: {
          type: 'integer',
          readOnly: true,
          title: 'Last enabled at',
        },
        lastFollowedAt: {
          type: 'integer',
          title: 'Last followed up at',
          description: 'Epoch milliseconds\nUpdated on follow-up */ safely',
        },
        status: ref('crm.Status'),
      },
      additionalProperties: { type: 'string' },
    };
    expect(schemaTypes.type(timeline, 'Customer.timeline')).toBe(
      [
        '{',
        '  /** Last enabled at */',
        '  readonly lastEnabledAt: number;',
        '  /**',
        '   * Last followed up at',
        '   * Epoch milliseconds',
        '   * Updated on follow-up *\\/ safely',
        '   */',
        '  lastFollowedAt?: number;',
        '  /** Status */',
        '  status?: Status;',
        '  [key: string]: unknown;',
        '}',
      ].join('\n'),
    );

    // Inline object as array items (including nullable element with apostrophe in title).
    const nullableItemArray: JsonSchema = {
      type: 'array',
      items: {
        anyOf: [
          {
            type: 'object',
            required: ['note'],
            properties: {
              note: { type: 'string', title: "Customer's note" },
            },
          },
          { type: 'null' },
        ],
      },
    };
    expect(schemaTypes.type(nullableItemArray, 'Customer.notes')).toBe(
      ['({', "  /** Customer's note */", '  note: string;', '} | null)[]'].join(
        '\n',
      ),
    );

    // Outer inline object with no docs of its own still formats multi-line when a nested inline object has docs.
    const nested: JsonSchema = {
      type: 'object',
      properties: {
        inner: {
          type: 'object',
          properties: {
            code: { type: 'string', title: 'Code' },
          },
        },
      },
    };
    expect(schemaTypes.type(nested, 'Customer.nested')).toBe(
      [
        '{',
        '  inner?: {',
        '    /** Code */',
        '    code?: string;',
        '  };',
        '}',
      ].join('\n'),
    );

    // Inline object without any member docs stays single-line.
    expect(
      schemaTypes.type(
        {
          type: 'object',
          properties: { a: { type: 'string' }, b: { type: 'number' } },
        },
        'Plain',
      ),
    ).toBe('{ a?: string; b?: number }');
  });
});

describe('Manifest $defs walks by JSON Schema keyword position (#8727)', () => {
  const dirs: string[] = [];
  afterAll(() => removeDirectories(dirs));

  it.each([
    'const',
    'enum',
    'default',
    'examples',
    'example',
    'dependentRequired',
    'x-wow-custom',
    '$ref',
  ])(
    'walks a property named %s inside properties as a subschema and collects its $ref',
    propertyName => {
      const commandKey = 'a.Command';
      const command: JsonSchema = {
        type: 'object',
        properties: {
          [propertyName]: ref('b.Target'),
        },
        required: [propertyName],
      };
      const types = new SchemaTypes({
        [commandKey]: command,
        'b.Target': {
          type: 'object',
          properties: { name: { type: 'string' } },
        },
      });
      expect(types.references(command)).toEqual(new Set(['b.Target']));
      expect(types.closure([commandKey]).sort()).toEqual([
        commandKey,
        'b.Target',
      ]);
    },
  );

  it.each([
    'patternProperties',
    'dependentSchemas',
    'dependencies',
    '$defs',
    'definitions',
  ])(
    'walks entries of named schema map %s even when keyed like value keywords',
    mapKeyword => {
      const root: JsonSchema = {
        type: 'object',
        [mapKeyword]: {
          const: ref('b.FromConst'),
          enum: ref('b.FromEnum'),
          default: ref('b.FromDefault'),
        },
      };
      const types = new SchemaTypes({});
      expect(types.references(root)).toEqual(
        new Set(['b.FromConst', 'b.FromEnum', 'b.FromDefault']),
      );
    },
  );

  it.each([
    ['const', { $ref: '#/$defs/b.Ghost' }],
    ['enum', [{ $ref: '#/$defs/b.Ghost' }]],
    ['default', { $ref: '#/$defs/b.Ghost' }],
    ['examples', [{ $ref: '#/$defs/b.Ghost' }]],
    ['example', { $ref: '#/$defs/b.Ghost' }],
    ['dependentRequired', { a: ['$ref'], b: { $ref: '#/$defs/b.Ghost' } }],
    ['x-wow-meta', { $ref: '#/$defs/b.Ghost' }],
  ] as const)(
    'ignores $ref inside value keyword %s',
    (keyword, literalValue) => {
      const command: JsonSchema = {
        type: 'object',
        properties: { label: { type: 'string' } },
        [keyword]: literalValue,
      };
      const types = new SchemaTypes({
        'a.Command': command,
        'b.Ghost': { type: 'object', properties: { x: { type: 'string' } } },
      });
      expect(types.references(command)).toEqual(new Set());
      expect(types.closure(['a.Command'])).toEqual(['a.Command']);
    },
  );

  it('detects read-only properties inside properties named const/enum and via their $refs', () => {
    const types = new SchemaTypes({
      'a.InlineConst': {
        type: 'object',
        properties: {
          const: {
            type: 'object',
            properties: { computed: { type: 'string', readOnly: true } },
          },
        },
      },
      'a.InlineEnum': {
        type: 'object',
        properties: {
          enum: {
            type: 'object',
            properties: { computed: { type: 'string', readOnly: true } },
          },
        },
      },
      'a.ByRef': {
        type: 'object',
        properties: {
          const: ref('b.Kind'),
          enum: ref('b.Mode'),
        },
        required: ['const', 'enum'],
      },
      'b.Kind': {
        type: 'object',
        properties: {
          name: { type: 'string' },
          computed: { type: 'string', readOnly: true },
        },
        required: ['name', 'computed'],
      },
      'b.Mode': {
        type: 'object',
        properties: { label: { type: 'string' } },
      },
    });
    expect(
      types
        .inputsOf([
          'a.InlineConst',
          'a.InlineEnum',
          'a.ByRef',
          'b.Kind',
          'b.Mode',
        ])
        .sort(),
    ).toEqual(['a.ByRef', 'a.InlineConst', 'a.InlineEnum', 'b.Kind']);
  });

  it.each([
    ['const', { properties: { fake: { type: 'string', readOnly: true } } }],
    ['enum', [{ properties: { fake: { type: 'string', readOnly: true } } }]],
    ['default', { properties: { fake: { type: 'string', readOnly: true } } }],
    [
      'examples',
      [{ properties: { fake: { type: 'string', readOnly: true } } }],
    ],
    ['example', { properties: { fake: { type: 'string', readOnly: true } } }],
    [
      'dependentRequired',
      { properties: { fake: { type: 'string', readOnly: true } } },
    ],
    [
      'x-wow-sample',
      { properties: { fake: { type: 'string', readOnly: true } } },
    ],
  ] as const)(
    'does not treat readOnly inside value keyword %s as a read-only subschema',
    (keyword, literalValue) => {
      const types = new SchemaTypes({
        'a.Command': {
          type: 'object',
          properties: { label: { type: 'string' } },
          [keyword]: literalValue,
        },
      });
      expect(types.inputsOf(['a.Command'])).toEqual([]);
    },
  );

  it('generates referenced types and Input types end-to-end for const/enum properties without scanning value keywords', async () => {
    const doc = manifest(
      {
        commands: [
          {
            name: 'ByRef',
            schema: schema('a.ByRef'),
            routes: [{ method: 'POST', path: '/probe/thing/by-ref' }],
          },
          {
            name: 'WithLiteral',
            schema: schema('a.WithLiteral'),
            routes: [{ method: 'POST', path: '/probe/thing/with-literal' }],
          },
        ],
      },
      {
        'a.ByRef': {
          type: 'object',
          properties: {
            const: ref('b.Kind'),
            enum: ref('b.Mode'),
          },
          required: ['const', 'enum'],
        },
        'a.WithLiteral': {
          type: 'object',
          properties: {
            label: { type: 'string' },
          },
          default: {
            $ref: '#/$defs/b.Ghost',
            properties: { fake: { type: 'string', readOnly: true } },
          },
        },
        'b.Kind': {
          type: 'object',
          properties: {
            name: { type: 'string' },
            computed: { type: 'string', readOnly: true },
          },
          required: ['name', 'computed'],
        },
        'b.Mode': {
          type: 'object',
          properties: { code: { type: 'string' } },
          required: ['code'],
        },
        'b.Ghost': {
          type: 'object',
          properties: { secret: { type: 'string' } },
        },
      },
    );
    const { exitCode, output, logger, errors } = await generateCold(doc, dirs);
    expect(exitCode).toBe(0);
    expect(errors).toEqual([]);
    expect(logger.warnings).toEqual([]);
    expect(typeCheck(output, BUNDLER_OPTIONS)).toEqual([]);

    const typesTs = readFileSync(join(output, 'probe', 'types.ts'), 'utf8');
    expect(typesTs).toContain('export interface ByRef {');
    expect(typesTs).toContain('const: Kind;');
    expect(typesTs).toContain('enum: Mode;');
    expect(typesTs).toContain('export interface ByRefInput {');
    expect(typesTs).toContain('const: KindInput;');
    expect(typesTs).toContain('export interface Kind {');
    expect(typesTs).toContain('export interface KindInput {');
    expect(typesTs).toContain('export interface Mode {');
    expect(typesTs).not.toContain('Ghost');
    expect(typesTs).not.toContain('WithLiteralInput');
  });
});

describe('readOnly and required resolution through $ref and sibling allOf parts', () => {
  const dirs: string[] = [];
  afterAll(() => removeDirectories(dirs));

  it('resolves readOnly through $ref, chained $ref, allOf, and single non-null anyOf/oneOf with cycle safety', () => {
    const types = new SchemaTypes({
      'a.Computed': { type: 'string', readOnly: true },
      'a.Alias': ref('a.Computed'),
      'a.Plain': { type: 'string' },
      'a.LoopA': ref('a.LoopB'),
      'a.LoopB': ref('a.LoopA'),
      'a.Holder': {
        type: 'object',
        required: [
          'direct',
          'viaRef',
          'viaChain',
          'viaAllOf',
          'viaNullable',
          'viaOneOf',
          'mixed',
          'loop',
          'plain',
        ],
        properties: {
          direct: { type: 'string', readOnly: true },
          viaRef: ref('a.Computed'),
          viaChain: ref('a.Alias'),
          viaAllOf: { allOf: [ref('a.Plain'), { readOnly: true }] },
          viaNullable: { anyOf: [ref('a.Computed'), { type: 'null' }] },
          viaOneOf: {
            oneOf: [{ type: ['null'] }, { type: 'string', readOnly: true }],
          },
          mixed: { anyOf: [ref('a.Computed'), { type: 'integer' }] },
          loop: ref('a.LoopA'),
          plain: ref('a.Plain'),
        },
      },
    });
    types.name(
      ['a.Computed', 'a.Alias', 'a.Plain', 'a.LoopA', 'a.LoopB', 'a.Holder'],
      new Set(),
    );

    expect(types.inputsOf(['a.Computed', 'a.Plain', 'a.Holder'])).toEqual([
      'a.Holder',
    ]);
    expect([...types.required(types.schemaOf('a.Holder')!, 'output')]).toEqual([
      'direct',
      'viaRef',
      'viaChain',
      'viaAllOf',
      'viaNullable',
      'viaOneOf',
      'mixed',
      'loop',
      'plain',
    ]);
    expect([...types.required(types.schemaOf('a.Holder')!, 'input')]).toEqual([
      'mixed',
      'loop',
      'plain',
    ]);

    const outputProps = types.properties(
      types.schemaOf('a.Holder')!,
      'a.Holder',
      'output',
    );
    const inputProps = types.properties(
      types.schemaOf('a.Holder')!,
      'a.Holder',
      'input',
    );
    for (const name of [
      'direct',
      'viaRef',
      'viaChain',
      'viaAllOf',
      'viaNullable',
      'viaOneOf',
    ]) {
      expect(outputProps.find(p => p.name === name)).toMatchObject({
        readonly: true,
        optional: false,
      });
      expect(inputProps.find(p => p.name === name)).toMatchObject({
        readonly: true,
        optional: true,
      });
    }
    for (const name of ['mixed', 'loop', 'plain']) {
      expect(inputProps.find(p => p.name === name)?.readonly).toBeUndefined();
      expect(inputProps.find(p => p.name === name)?.optional).toBe(false);
    }
  });

  it('resolves required across $ref and sibling allOf parts while dropping read-only names in inputs', () => {
    const defs: Record<string, JsonSchema> = {
      'a.Product': {
        type: 'object',
        properties: {
          code: { type: 'string' },
          searchCode: { type: 'string', readOnly: true },
        },
      },
      'a.BesideRef': {
        ...ref('a.Product'),
        required: ['code', 'searchCode'],
      },
      'a.AllOfRef': {
        allOf: [ref('a.Product'), { required: ['code', 'searchCode'] }],
      },
      'a.InlineAllOf': {
        allOf: [
          {
            type: 'object',
            properties: {
              code: { type: 'string' },
              searchCode: { type: 'string', readOnly: true },
            },
          },
          { required: ['code', 'searchCode'] },
        ],
      },
    };
    const types = new SchemaTypes(defs);
    types.name(Object.keys(defs), new Set());

    for (const key of ['a.BesideRef', 'a.AllOfRef', 'a.InlineAllOf']) {
      expect(
        [...types.required(defs[key], 'output')].sort(),
        `${key} output`,
      ).toEqual(['code', 'searchCode']);
      expect(
        [...types.required(defs[key], 'input')].sort(),
        `${key} input`,
      ).toEqual(['code']);
    }

    expect(types.type(defs['a.InlineAllOf'], 'a.InlineAllOf', 'output')).toBe(
      '{ code: string; readonly searchCode: string } & unknown',
    );
    expect(types.type(defs['a.InlineAllOf'], 'a.InlineAllOf', 'input')).toBe(
      '{ code: string; readonly searchCode?: string } & unknown',
    );
  });

  it('preserves EXISTING_PROPERTY discriminator requiredness while leaving defaultImpl optional in inputs', () => {
    const percent: JsonSchema = {
      allOf: [
        {
          type: 'object',
          properties: {
            kind: { type: 'string', readOnly: true },
            percent: { type: 'integer' },
          },
          required: ['kind', 'percent'],
        },
        {
          type: 'object',
          properties: { kind: { const: 'percent' } },
          required: ['kind'],
        },
      ],
    };
    const standardDefault: JsonSchema = {
      allOf: [
        {
          type: 'object',
          properties: {
            kind: { type: 'string', readOnly: true },
            days: { type: 'integer' },
          },
          required: ['kind', 'days'],
        },
        {
          type: 'object',
          properties: { kind: { const: 'standard' } },
        },
      ],
    };
    const types = new SchemaTypes({
      'a.Percent': percent,
      'a.Standard': standardDefault,
    });

    expect([...types.required(percent, 'input')].sort()).toEqual([
      'kind',
      'percent',
    ]);
    expect(types.type(percent, 'a.Percent', 'output')).toBe(
      "{ readonly kind: string; percent: number } & { kind: 'percent' }",
    );
    expect(types.type(percent, 'a.Percent', 'input')).toBe(
      "{ readonly kind?: string; percent: number } & { kind: 'percent' }",
    );

    expect([...types.required(standardDefault, 'input')]).toEqual(['days']);
    expect(types.type(standardDefault, 'a.Standard', 'input')).toBe(
      "{ readonly kind?: string; days: number } & { kind?: 'standard' }",
    );
  });

  it('generates compiling input types for $ref-resolved readOnly properties and EXISTING_PROPERTY subtypes', async () => {
    const doc = manifest(
      {
        commands: [
          {
            name: 'Submit',
            schema: schema('a.Submit'),
            routes: [{ method: 'POST', path: '/probe/thing/submit' }],
          },
        ],
      },
      {
        'a.ComputedCode': { type: 'string', readOnly: true },
        'a.Submit': {
          type: 'object',
          required: ['code', 'discount', 'shipping'],
          properties: {
            code: ref('a.ComputedCode'),
            discount: {
              anyOf: [
                {
                  allOf: [
                    {
                      type: 'object',
                      properties: {
                        kind: { type: 'string', readOnly: true },
                        percent: { type: 'integer' },
                      },
                      required: ['kind', 'percent'],
                    },
                    {
                      type: 'object',
                      properties: { kind: { const: 'percent' } },
                      required: ['kind'],
                    },
                  ],
                },
              ],
            },
            shipping: {
              anyOf: [
                {
                  allOf: [
                    {
                      type: 'object',
                      properties: {
                        kind: { type: 'string', readOnly: true },
                        days: { type: 'integer' },
                      },
                      required: ['kind', 'days'],
                    },
                    {
                      type: 'object',
                      properties: { kind: { const: 'standard' } },
                    },
                  ],
                },
              ],
            },
          },
        },
      },
    );
    const { exitCode, output, logger, errors } = await generateCold(doc, dirs);
    expect(exitCode).toBe(0);
    expect(errors).toEqual([]);
    expect(logger.warnings).toEqual([]);
    expect(typeCheck(output, BUNDLER_OPTIONS)).toEqual([]);

    const typesTs = readFileSync(join(output, 'probe', 'types.ts'), 'utf8');
    expect(typesTs).toContain('readonly code: ComputedCode;');
    expect(typesTs).toContain('export interface SubmitInput {');
    expect(typesTs).toContain('readonly code?: ComputedCode;');
    expect(typesTs).toContain(
      "{ readonly kind?: string; percent: number; } & { kind: 'percent'; }",
    );
    expect(typesTs).toContain(
      "{ readonly kind?: string; days: number; } & { kind?: 'standard'; }",
    );
  });
});
