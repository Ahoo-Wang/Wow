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
 * How the exact numbers of a Manifest's schemas are derived, for the shapes
 * a generated client's probe (test/probes/exactNumbers.test.ts) does not
 * reach: what a reader needs, not how it is held.
 */

import { readFileSync } from 'node:fs';
import * as path from 'node:path';
import {
  parseJson,
  stringifyJson,
  type TextNumbers as ClientNumbers,
  textNumbersBy,
  textNumbersMap,
  textNumbersOr,
} from '@ahoo-wang/wow-client';
import { describe, expect, it } from 'vitest';
import { GeneratorError } from '../../src/api/errors';
import {
  TextNumbers,
  type TextNumbersModel,
} from '../../src/manifest/textNumbers';

const ref = (key: string) => ({ $ref: `#/$defs/${key}` });
const long = { type: 'integer', format: 'int64' };
const decimal = { type: 'number', format: 'decimal' };
const double = { type: 'number', format: 'double' };
const object = (properties: Record<string, unknown>) => ({
  type: 'object',
  properties,
});

function numbers(defs: Record<string, unknown>) {
  return new TextNumbers(defs as never, key => ({
    name: `${key.toLowerCase()}Numbers`,
    file: 'shop/textNumbers.ts',
  }));
}

describe('the exact numbers of a schema', () => {
  it('marks nothing where no number is exact, recursion included', () => {
    const derived = numbers({
      Node: object({ count: { type: 'integer' }, next: ref('Node') }),
    });
    expect(derived.marks(ref('Node'), 'Node')).toBeUndefined();
    expect(derived.marks('not a schema', 'x')).toBeUndefined();
    expect(derived.marks(ref('Gone'), 'x')).toBeUndefined();
    expect(derived.declarations()).toEqual([]);
  });

  it('declares each recursive type once, in the order of their names, mutual recursion included', () => {
    const derived = numbers({
      B: object({ amount: long, a: ref('A') }),
      A: object({
        amount: long,
        b: ref('B'),
        self: { type: 'array', items: ref('A') },
      }),
    });
    expect(derived.marks(ref('A'), 'A')).toEqual({
      members: {
        amount: true,
        b: {
          members: {
            amount: true,
            a: { lazy: { name: 'aNumbers', file: 'shop/textNumbers.ts' } },
          },
        },
        self: {
          members: {
            '*': { lazy: { name: 'aNumbers', file: 'shop/textNumbers.ts' } },
          },
        },
      },
    });
    expect(derived.declarations().map(declared => declared.name)).toEqual([
      'aNumbers',
    ]);
  });

  it('keeps every part of an allOf, and members said beside the cases in every case', () => {
    const derived = numbers({
      Tagged: {
        allOf: [
          {
            oneOf: [
              object({ kind: { enum: ['a'] }, amount: decimal }),
              object({ kind: { enum: ['b'] }, amount: { type: 'integer' } }),
            ],
          },
          object({ revision: long }),
        ],
      },
    });
    expect(derived.marks(ref('Tagged'), 'Tagged')).toEqual({
      by: 'kind',
      cases: {
        a: { members: { amount: true, revision: true } },
        b: { members: { revision: true } },
      },
    });
  });

  it('reads a number beside discriminated objects by its kind', () => {
    const derived = numbers({
      Price: {
        anyOf: [
          decimal,
          object({ kind: { const: 'fixed' }, amount: decimal }),
          object({ kind: { const: 'rate' }, amount: double }),
        ],
      },
    });
    expect(derived.marks(ref('Price'), 'Price')).toEqual({
      or: { by: 'kind', cases: { fixed: { members: { amount: true } } } },
    });
  });

  it('uses x-wow-type-id.property directly ahead of earlier single-value enum properties (#10484)', () => {
    const derived = numbers({
      Order: {
        'x-wow-type-id': { property: 'kind' },
        anyOf: [
          object({
            aTag: { enum: ['alpha'] },
            kind: { const: 'fixed' },
            amount: decimal,
          }),
          object({
            aTag: { enum: ['beta'] },
            kind: { const: 'rate' },
            amount: double,
          }),
        ],
      },
    });
    expect(derived.marks(ref('Order'), 'Order')).toEqual({
      by: 'kind',
      cases: { fixed: { members: { amount: true } } },
    });
  });

  it('refuses alternatives that disagree at their root, or whose discriminants repeat', () => {
    expect(() =>
      numbers({ Either: { anyOf: [long, { type: 'integer' }] } }).marks(
        ref('Either'),
        'Either',
      ),
    ).toThrow(
      new GeneratorError(
        'specification',
        'The alternatives of Either disagree at their root: one is `int64`, read as its exact text, another `integer`, read as a number, and no member with a constant value tells them apart. Give the alternatives a discriminator (@JsonTypeInfo with @JsonSubTypes), or the same number format.',
      ),
    );
    expect(() =>
      numbers({
        Same: {
          anyOf: [
            object({
              kind: { const: 'x' },
              n: { items: decimal, type: 'array' },
            }),
            object({
              kind: { const: 'x' },
              n: { items: double, type: 'array' },
            }),
          ],
        },
      }).marks(ref('Same'), 'Same'),
    ).toThrow('disagree at n.*: one is `decimal`');
  });

  it('reads what is written beside a reference as said of its value too', () => {
    expect(
      numbers({
        Node: object({ size: { type: 'integer' } }),
        Holder: object({ node: { ...ref('Node'), properties: { fee: long } } }),
      }).marks(ref('Holder'), 'Holder'),
    ).toEqual({ members: { node: { members: { fee: true } } } });
  });

  it("marks a tuple's places with its items' one mark, and refuses places that read a number differently", () => {
    const tuple = (...prefixItems: unknown[]) => ({
      Pair: { type: 'array', prefixItems },
    });
    expect(
      numbers(tuple({ const: 'id' }, object({ amount: long }))).marks(
        ref('Pair'),
        'Pair',
      ),
    ).toEqual({ members: { '*': { members: { amount: true } } } });
    expect(() =>
      numbers(tuple(long, { type: 'integer' })).marks(ref('Pair'), 'Pair'),
    ).toThrow(
      new GeneratorError(
        'specification',
        "The items of Pair disagree at their root: one is `int64`, read as its exact text, another `integer`, read as a number. An array's items share one mark, so its places (prefixItems) must read a number alike.",
      ),
    );
  });

  it('refuses an array beside discriminated objects when its items hold exact numbers, naming it', () => {
    const union = (items: unknown) => ({
      anyOf: [
        { type: 'array', items },
        object({ kind: { const: 'a' }, amount: decimal }),
        object({ kind: { const: 'b' }, amount: double }),
      ],
    });
    expect(() =>
      numbers({ Mixed: union(decimal) }).marks(ref('Mixed'), 'Mixed'),
    ).toThrow(
      new GeneratorError(
        'specification',
        'The alternatives of Mixed are told apart by their `kind`, but alternative 1 has none and holds exact numbers no reader could choose by it. Give it a `kind` too, or take it out of the union.',
      ),
    );
    // Items of plain numbers lose nothing: the union is marked by its cases.
    expect(
      numbers({ Plain: union(double) }).marks(ref('Plain'), 'Plain'),
    ).toEqual({ by: 'kind', cases: { a: { members: { amount: true } } } });
  });

  it('refuses a recursive array or map beside discriminated objects once the type it reaches is read', () => {
    const tagged = [
      object({ kind: { const: 'leaf' }, amount: decimal }),
      object({ kind: { const: 'plain' }, amount: double }),
    ];
    const refusal =
      'The alternatives of Node are told apart by their `kind`, but alternative 1 has none and holds exact numbers no reader could choose by it. Give it a `kind` too, or take it out of the union.';
    // Its items are Node, still being read when the union is.
    expect(() =>
      numbers({
        Node: { anyOf: [{ type: 'array', items: ref('Node') }, ...tagged] },
      }).marks(ref('Node'), 'Node'),
    ).toThrow(new GeneratorError('specification', refusal));
    expect(() =>
      numbers({
        Node: {
          anyOf: [
            { type: 'object', additionalProperties: ref('Node') },
            ...tagged,
          ],
        },
      }).marks(ref('Node'), 'Node'),
    ).toThrow(new GeneratorError('specification', refusal));
  });

  it('generates a recursive union of plain numbers', () => {
    const derived = numbers({
      Node: {
        anyOf: [
          { type: 'array', items: ref('Node') },
          object({ kind: { const: 'a' }, amount: double }),
          object({ kind: { const: 'b' }, amount: { type: 'integer' } }),
        ],
      },
    });
    expect(derived.marks(ref('Node'), 'Node')).toBeUndefined();
    expect(derived.declarations()).toEqual([]);
  });

  it('keeps what an allOf says beside a recursive type it is still reading', () => {
    const derived = numbers({
      Node: object({
        amount: long,
        next: { allOf: [ref('Node'), object({ fee: decimal })] },
        plain: { allOf: [ref('Node'), object({ note: { type: 'string' } })] },
      }),
    });
    const lazy = (name: string) => ({
      lazy: { name, file: 'shop/textNumbers.ts' },
    });
    expect(derived.marks(ref('Node'), 'Node')).toEqual({
      members: {
        amount: true,
        next: lazy('nodeNumbers2'),
        plain: lazy('nodeNumbers'),
      },
    });
    // Node with its fee recurs as Node does: a constant of its own.
    expect(
      derived
        .declarations()
        .map(({ key, beside, name, marks }) => [key, beside, name, marks]),
    ).toEqual([
      [
        'Node',
        undefined,
        'nodeNumbers',
        {
          members: {
            amount: true,
            next: lazy('nodeNumbers2'),
            plain: lazy('nodeNumbers'),
          },
        },
      ],
      [
        'Node',
        true,
        'nodeNumbers2',
        {
          members: {
            amount: true,
            next: lazy('nodeNumbers2'),
            plain: lazy('nodeNumbers'),
            fee: true,
          },
        },
      ],
    ]);
  });

  it('refuses a union of a discriminated object and another object it cannot tell apart', () => {
    const tagged = {
      oneOf: [
        object({ kind: { const: 'a' }, n: decimal }),
        object({ kind: { const: 'b' }, n: double }),
      ],
    };
    expect(() =>
      numbers({ Mixed: { anyOf: [tagged, object({ m: long })] } }).marks(
        ref('Mixed'),
        'Mixed',
      ),
    ).toThrow('one is an object told apart by a member, another is not');
  });

  it('merges a recursive type with what it already knows of it, and refuses one it is still reading', () => {
    const known = numbers({
      Leaf: object({ amount: long }),
      Holder: object({
        either: { anyOf: [ref('Leaf'), object({ amount: long })] },
      }),
    });
    expect(known.marks(ref('Leaf'), 'Leaf')).toEqual({
      members: { amount: true },
    });
    expect(known.marks(ref('Holder'), 'Holder')).toEqual({
      members: { either: { members: { amount: true } } },
    });
    expect(() =>
      numbers({
        Tree: object({
          next: {
            anyOf: [ref('Tree'), object({ amount: { type: 'integer' } })],
          },
          amount: long,
        }),
      }).marks(ref('Tree'), 'Tree'),
    ).toThrow('one is `Tree`, a recursive type not yet read');
  });

  it('refuses disagreeing bare alternatives beside discriminated cases as a specification error (#7905)', () => {
    const derived = numbers({
      Mixed: {
        anyOf: [
          object({ kind: { const: 'a' } }),
          object({ kind: { const: 'b' } }),
          long,
          { type: 'integer' },
        ],
      },
    });
    let thrown: unknown;
    try {
      derived.marks(ref('Mixed'), 'Mixed');
    } catch (caught) {
      thrown = caught;
    }
    expect(thrown).toBeInstanceOf(GeneratorError);
    expect((thrown as GeneratorError).kind).toBe('specification');
    expect((thrown as GeneratorError).message).toContain('Mixed');
    expect((thrown as GeneratorError).message).toContain('`kind`');
    expect((thrown as GeneratorError).message).toContain('`int64`');
    expect((thrown as GeneratorError).message).toContain('`integer`');
  });

  it('refuses an unread recursive reference beside discriminated cases as a specification error (#7905)', () => {
    const derived = numbers({
      Node: object({
        child: {
          anyOf: [
            object({ kind: { const: 'a' } }),
            object({ kind: { const: 'b' } }),
            ref('Node'),
            long,
          ],
        },
        amount: long,
      }),
    });
    let thrown: unknown;
    try {
      derived.marks(ref('Node'), 'Node');
    } catch (caught) {
      thrown = caught;
    }
    expect(thrown).toBeInstanceOf(GeneratorError);
    expect((thrown as GeneratorError).kind).toBe('specification');
    expect((thrown as GeneratorError).message).toContain(
      'one is `Node`, a recursive type not yet read',
    );
  });
});

describe('map values and declared properties beside a map (#9030)', () => {
  const string = { type: 'string' };
  const int32 = { type: 'integer', format: 'int32' };
  const mapOf = (value: unknown) => ({
    type: 'object',
    additionalProperties: value,
  });

  it('marks a plain map with map rather than array "*"', () => {
    expect(numbers({ M: mapOf(long) }).marks(ref('M'), 'M')).toEqual({
      map: true,
    });
    expect(
      numbers({
        Line: object({ amount: long, sku: string }),
        M: mapOf(ref('Line')),
      }).marks(ref('M'), 'M'),
    ).toEqual({ map: { members: { amount: true } } });
    expect(numbers({ M: mapOf(mapOf(long)) }).marks(ref('M'), 'M')).toEqual({
      map: { map: true },
    });
    expect(
      numbers({ M: mapOf({ type: 'array', items: long }) }).marks(
        ref('M'),
        'M',
      ),
    ).toEqual({ map: { members: { '*': true } } });
  });

  it('marks declared non-exact properties as {} beside a map (R1-A, R3-F-A, R4-1, R5-1)', () => {
    const line = {
      type: 'object',
      properties: {
        color: string,
        count: int32,
        id: long,
        product: object({ name: string, qty: int32 }),
      },
      additionalProperties: long,
    };
    const expectedLine = {
      map: true,
      members: {
        id: true,
        color: { members: {} },
        count: { members: {} },
        product: { members: {} },
      },
    };
    expect(numbers({ Line: line }).marks(ref('Line'), 'Line')).toEqual(
      expectedLine,
    );
    expect(
      numbers({
        Line: line,
        Holder: object({
          lines: { type: 'array', items: ref('Line') },
          ll: {
            type: 'array',
            items: { type: 'array', items: ref('Line') },
          },
        }),
      }).marks(ref('Holder'), 'Holder'),
    ).toEqual({
      members: {
        lines: { members: { '*': expectedLine } },
        ll: { members: { '*': { members: { '*': expectedLine } } } },
      },
    });
  });

  it('carries declared properties beside a $ref and through allOf any-getter shapes (F2b)', () => {
    const item = object({ label: string, qty: int32 });
    expect(
      numbers({
        Item: item,
        RefBeside: { ...ref('Item'), additionalProperties: long },
        AllOfBeside: { allOf: [ref('Item'), mapOf(long)] },
      }).marks(ref('RefBeside'), 'RefBeside'),
    ).toEqual({
      map: true,
      members: { label: { members: {} }, qty: { members: {} } },
    });
    expect(
      numbers({
        Item: item,
        AllOfBeside: { allOf: [ref('Item'), mapOf(long)] },
      }).marks(ref('AllOfBeside'), 'AllOfBeside'),
    ).toEqual({
      map: true,
      members: { label: { members: {} }, qty: { members: {} } },
    });
  });

  it('carries declared properties and map into discriminated cases, inline or via allOf (F2a, G1, G2)', () => {
    const cases = [
      object({ kind: { const: 'a' }, amount: long, title: string }),
      object({ kind: { const: 'b' }, amount: int32, code: string }),
    ];
    const inline = {
      type: 'object',
      properties: { label: string },
      additionalProperties: long,
      oneOf: cases,
    };
    const viaAllOf = {
      allOf: [
        { oneOf: cases },
        {
          type: 'object',
          properties: { label: string },
          additionalProperties: long,
        },
      ],
    };
    const expected = {
      by: 'kind',
      cases: {
        a: {
          map: true,
          members: {
            amount: true,
            kind: { members: {} },
            label: { members: {} },
            title: { members: {} },
          },
        },
        b: {
          map: true,
          members: {
            amount: { members: {} },
            code: { members: {} },
            kind: { members: {} },
            label: { members: {} },
          },
        },
      },
    };
    expect(numbers({ Inline: inline }).marks(ref('Inline'), 'Inline')).toEqual(
      expected,
    );
    expect(
      numbers({ ViaAllOf: viaAllOf }).marks(ref('ViaAllOf'), 'ViaAllOf'),
    ).toEqual(expected);
  });

  it('drops declared properties only where another union alternative has a map without them (F3, G3, F4)', () => {
    // F3: declared property + map | plain map -> drop color
    expect(
      numbers({
        U: {
          anyOf: [
            {
              type: 'object',
              properties: { color: string },
              additionalProperties: long,
            },
            mapOf(long),
          ],
        },
      }).marks(ref('U'), 'U'),
    ).toEqual({ map: true });

    // G3: two maps with shared + distinct declared properties -> keep only shared
    expect(
      numbers({
        U: {
          oneOf: [
            {
              type: 'object',
              properties: { shared: string, onlyA: string },
              additionalProperties: long,
            },
            {
              type: 'object',
              properties: { shared: string, onlyB: int32 },
              additionalProperties: long,
            },
          ],
        },
      }).marks(ref('U'), 'U'),
    ).toEqual({ map: true, members: { shared: { members: {} } } });

    // F4: int64[] | { name: string } + int64 map -> keep items '*', map, and name: {}
    expect(
      numbers({
        U: {
          oneOf: [
            { type: 'array', items: long },
            {
              type: 'object',
              properties: { name: string },
              additionalProperties: long,
            },
          ],
        },
      }).marks(ref('U'), 'U'),
    ).toEqual({
      map: true,
      members: { '*': true, name: { members: {} } },
    });
  });

  it('keeps array items apart from declared properties when no map exists (G9, R2-F1)', () => {
    // G9: one-schema object|array with properties and items, no map
    expect(
      numbers({
        U: {
          type: ['object', 'array'],
          properties: { label: string },
          items: long,
        },
      }).marks(ref('U'), 'U'),
    ).toEqual({ members: { '*': true } });

    // R2-F1: sealed union of object and array subtypes
    expect(
      numbers({
        Shape: {
          oneOf: [
            object({
              type: { const: 'circle' },
              points: object({ r: long }),
              values: object({ a: long }),
            }),
            object({
              type: { const: 'poly' },
              points: { type: 'array', items: object({ x: long }) },
              values: { type: 'array', items: long },
            }),
          ],
        },
      }).marks(ref('Shape'), 'Shape'),
    ).toEqual({
      members: {
        points: { members: { r: true, '*': { members: { x: true } } } },
        values: { members: { a: true, '*': true } },
      },
    });
  });

  it('keeps declared properties on recursive maps and recursive refs beside a map (G5, G7)', () => {
    const lazy = (name: string) => ({
      lazy: { name, file: 'shop/textNumbers.ts' },
    });
    // Self-recursive map with declared properties + variant adding a declared property
    const mapNode = numbers({
      MapNode: {
        type: 'object',
        properties: {
          name: string,
          value: long,
          extra: { allOf: [ref('MapNode'), object({ note: string })] },
        },
        additionalProperties: ref('MapNode'),
      },
    });
    expect(mapNode.marks(ref('MapNode'), 'MapNode')).toEqual({
      map: lazy('mapnodeNumbers'),
      members: {
        value: true,
        extra: lazy('mapnodeNumbers2'),
        name: { members: {} },
      },
    });
    expect(
      mapNode.declarations().map(({ name, marks }) => [name, marks]),
    ).toEqual([
      [
        'mapnodeNumbers',
        {
          map: lazy('mapnodeNumbers'),
          members: {
            value: true,
            extra: lazy('mapnodeNumbers2'),
            name: { members: {} },
          },
        },
      ],
      [
        'mapnodeNumbers2',
        {
          map: lazy('mapnodeNumbers'),
          members: {
            value: true,
            extra: lazy('mapnodeNumbers2'),
            name: { members: {} },
            note: { members: {} },
          },
        },
      ],
    ]);

    // G5 & G7: recursive any-getter and recursive $ref beside additionalProperties
    const recAny = numbers({
      Item: object({
        sku: string,
        children: {
          type: 'array',
          items: { allOf: [ref('Item'), mapOf(long)] },
        },
        next: { ...ref('Item'), additionalProperties: long },
      }),
    });
    expect(recAny.marks(ref('Item'), 'Item')).toEqual({
      members: {
        children: { members: { '*': lazy('itemNumbers2') } },
        next: lazy('itemNumbers2'),
      },
    });
    expect(
      recAny.declarations().map(({ name, marks }) => [name, marks]),
    ).toEqual([
      [
        'itemNumbers2',
        {
          map: true,
          members: {
            children: { members: { '*': lazy('itemNumbers2') } },
            next: lazy('itemNumbers2'),
            sku: { members: {} },
          },
        },
      ],
    ]);
  });
});

/** The table `@ahoo-wang/wow-ai-tools` holds to as well, which reads a value along its schema. */
const SHARED = JSON.parse(
  readFileSync(
    path.join(
      import.meta.dirname,
      '../../../wow-client/fixtures/exact-number-cases.json',
    ),
    'utf8',
  ),
) as {
  schema: unknown;
  $defs: Record<string, unknown>;
  cases: { name: string; value: unknown; parsed?: unknown; json: string }[];
};

describe('the cases shared with the tools', () => {
  const derived = numbers(SHARED.$defs);
  const model = derived.marks(SHARED.schema, 'the cases');
  const declared = new Map(
    derived.declarations().map(({ name, marks }) => [name, marks]),
  );

  /** `marks` as the generated client holds them. */
  function written(marks: TextNumbersModel): ClientNumbers {
    const each = (named: Readonly<Record<string, TextNumbersModel>> = {}) =>
      Object.fromEntries(
        Object.entries(named).map(([name, own]) => [name, written(own)]),
      );
    if (marks === true) return true;
    if ('lazy' in marks) return () => written(declared.get(marks.lazy.name)!);
    if ('or' in marks) return textNumbersOr(written(marks.or));
    if ('by' in marks) return textNumbersBy(marks.by, each(marks.cases));
    return 'map' in marks
      ? textNumbersMap(written(marks.map), each(marks.members))
      : each(marks.members);
  }

  it.each(SHARED.cases)('marks $name', ({ value, parsed, json }) => {
    const marks = written(model!);
    expect(stringifyJson(value, marks)).toBe(json);
    expect(parseJson(json, marks)).toEqual(parsed ?? value);
  });
});

describe('exact numbers against strings across union alternatives (#10583)', () => {
  const string = { type: 'string' };
  const bigint = { type: 'integer', format: 'bigint' };
  const int32 = { type: 'integer', format: 'int32' };
  const mapOf = (value: unknown) => ({
    type: 'object',
    additionalProperties: value,
  });
  const subtype = (kind: string, properties: Record<string, unknown>) => ({
    allOf: [object({ kind: { const: kind } }), object(properties)],
  });

  it.each<[string, unknown, TextNumbersModel]>([
    [
      'int64 against string',
      {
        oneOf: [
          object({ kind: { const: 'card' }, no: long }),
          object({ kind: { const: 'named' }, no: string }),
        ],
      },
      { by: 'kind', cases: { card: { members: { no: true } } } },
    ],
    [
      'bigint against string',
      {
        anyOf: [
          object({ kind: { const: 'big' }, no: bigint }),
          object({ kind: { const: 'named' }, no: string }),
        ],
      },
      { by: 'kind', cases: { big: { members: { no: true } } } },
    ],
    [
      'decimal against nullable string type array',
      {
        oneOf: [
          object({ kind: { const: 'price' }, no: decimal }),
          object({
            kind: { const: 'named' },
            no: { type: ['string', 'null'] },
          }),
        ],
      },
      { by: 'kind', cases: { price: { members: { no: true } } } },
    ],
    [
      'int64 against nullable string anyOf',
      {
        oneOf: [
          object({ kind: { const: 'card' }, no: long }),
          object({
            kind: { const: 'named' },
            no: { anyOf: [{ type: 'null' }, string] },
          }),
        ],
      },
      { by: 'kind', cases: { card: { members: { no: true } } } },
    ],
    [
      'int64 against string const without type',
      {
        oneOf: [
          object({ kind: { const: 'card' }, no: long }),
          object({ kind: { const: 'auto' }, no: { const: 'auto' } }),
        ],
      },
      { by: 'kind', cases: { card: { members: { no: true } } } },
    ],
    [
      'int64 against string enum without type',
      {
        oneOf: [
          object({ kind: { const: 'card' }, no: long }),
          object({
            kind: { const: 'named' },
            no: { enum: ['auto', 'manual'] },
          }),
        ],
      },
      { by: 'kind', cases: { card: { members: { no: true } } } },
    ],
    [
      'allOf subtypes with int64 against string',
      {
        anyOf: [
          subtype('card', { no: long }),
          subtype('named', { no: string }),
        ],
      },
      { by: 'kind', cases: { card: { members: { no: true } } } },
    ],
    [
      'nested array items int64[] against string[]',
      {
        oneOf: [
          object({
            kind: { const: 'cards' },
            nos: { type: 'array', items: long },
          }),
          object({
            kind: { const: 'names' },
            nos: { type: 'array', items: string },
          }),
        ],
      },
      {
        by: 'kind',
        cases: { cards: { members: { nos: { members: { '*': true } } } } },
      },
    ],
    [
      'map values int64 against string',
      {
        oneOf: [
          {
            type: 'object',
            properties: { kind: { const: 'counts' } },
            additionalProperties: long,
          },
          {
            type: 'object',
            properties: { kind: { const: 'labels' } },
            additionalProperties: string,
          },
        ],
      },
      {
        by: 'kind',
        cases: {
          counts: { map: true, members: { kind: { members: {} } } },
        },
      },
    ],
    [
      'three-way union with string before plain number before exact number',
      {
        oneOf: [
          object({ kind: { const: 'named' }, no: string }),
          object({ kind: { const: 'small' }, no: int32 }),
          object({ kind: { const: 'card' }, no: long }),
        ],
      },
      { by: 'kind', cases: { card: { members: { no: true } } } },
    ],
    [
      'discriminated objects beside a bare string alternative',
      {
        anyOf: [
          string,
          object({ kind: { const: 'card' }, no: long }),
          object({ kind: { const: 'named' }, no: string }),
        ],
      },
      { by: 'kind', cases: { card: { members: { no: true } } } },
    ],
    [
      'discriminated objects beside a bare decimal alternative',
      {
        anyOf: [
          decimal,
          object({ kind: { const: 'card' }, no: long }),
          object({ kind: { const: 'named' }, no: string }),
        ],
      },
      { or: { by: 'kind', cases: { card: { members: { no: true } } } } },
    ],
  ])('discriminates %s by its constant member', (_name, schema, expected) => {
    expect(numbers({ U: schema }).marks(ref('U'), 'U')).toEqual(expected);
  });

  it('keeps non-disagreeing string combinations unmarked or unsplit', () => {
    expect(
      numbers({ Plain: { anyOf: [int32, string] } }).marks(
        ref('Plain'),
        'Plain',
      ),
    ).toBeUndefined();
    expect(
      numbers({
        PlainTypeArray: { type: ['string', 'integer'], format: 'int32' },
      }).marks(ref('PlainTypeArray'), 'PlainTypeArray'),
    ).toBeUndefined();
    // An object with an exact member beside a bare string at root: disjoint JSON kinds.
    expect(
      numbers({
        Disjoint: { anyOf: [string, object({ no: long })] },
      }).marks(ref('Disjoint'), 'Disjoint'),
    ).toEqual({ members: { no: true } });
  });

  it('discriminates a recursive union whose branches disagree between an exact number and a string', () => {
    const derived = numbers({
      Node: {
        oneOf: [
          object({ kind: { const: 'num' }, v: long, next: ref('Node') }),
          object({ kind: { const: 'str' }, v: string, next: ref('Node') }),
        ],
      },
    });
    const lazy = { lazy: { name: 'nodeNumbers', file: 'shop/textNumbers.ts' } };
    expect(derived.marks(ref('Node'), 'Node')).toEqual({
      by: 'kind',
      cases: {
        num: { members: { v: true, next: lazy } },
        str: { members: { next: lazy } },
      },
    });
    expect(derived.declarations().map(declared => declared.name)).toEqual([
      'nodeNumbers',
    ]);
  });

  it.each<[string, unknown, string]>([
    [
      'undiscriminated union at root',
      { anyOf: [long, string] },
      'The alternatives of U disagree at their root: one is `int64`, read as its exact text, another a string',
    ],
    [
      'undiscriminated union at a member',
      { oneOf: [object({ no: long }), object({ no: string })] },
      'The alternatives of U disagree at no: one is `int64`, read as its exact text, another a string',
    ],
    [
      'undiscriminated union at nested array items',
      {
        oneOf: [
          object({ xs: { type: 'array', items: decimal } }),
          object({ xs: { type: 'array', items: string } }),
        ],
      },
      'The alternatives of U disagree at xs.*: one is `decimal`, read as its exact text, another a string',
    ],
    [
      'undiscriminated union at map values',
      { oneOf: [mapOf(bigint), mapOf(string)] },
      'The alternatives of U disagree at *: one is `bigint`, read as its exact text, another a string',
    ],
    [
      'bare exact number beside bare string beside discriminated objects',
      {
        anyOf: [
          decimal,
          string,
          object({ kind: { const: 'card' }, no: long }),
          object({ kind: { const: 'named' }, no: string }),
        ],
      },
      'The alternatives of U without `kind` disagree at their root: one is `decimal`, read as its exact text, another a string',
    ],
    [
      'tuple prefixItems with string const and exact number at root',
      { type: 'array', prefixItems: [{ const: 'card' }, long] },
      'The items of U disagree at their root: one is `int64`, read as its exact text, another a string',
    ],
    [
      'tuple prefixItems with object members disagreeing between exact number and string',
      {
        type: 'array',
        prefixItems: [object({ no: long }), object({ no: string })],
      },
      'The items of U disagree at no: one is `int64`, read as its exact text, another a string',
    ],
    [
      'single schema admitting both an exact number and a string',
      { type: ['string', 'integer'], format: 'int64' },
      'U is both `int64`, read as its exact text, and a string',
    ],
  ])(
    'refuses %s as a specification error',
    (_name, schema, expectedMessage) => {
      let thrown: unknown;
      try {
        numbers({ U: schema }).marks(ref('U'), 'U');
      } catch (caught) {
        thrown = caught;
      }
      expect(thrown).toBeInstanceOf(GeneratorError);
      expect((thrown as GeneratorError).kind).toBe('specification');
      expect((thrown as GeneratorError).message).toContain(expectedMessage);
    },
  );
});
