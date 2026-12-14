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

import {
  FilterOperator,
  QueryValueKind,
  QueryValueTypes,
  type DynamicFieldDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  type DataViewDefinition,
  type FieldDefinition,
} from '../src/index.js';
import { numberFieldKind } from '../src/filter/kinds/number.js';
import { FilterOperators } from '../src/model/index.js';
import { ExactNumberFields } from '../src/runtime/exactNumbers.js';
import { recordSource } from '../src/runtime/source.js';
import {
  ordersDefinition,
  overviewDefinition,
  resourcesOf,
  testEnvironment,
  testSource,
} from './fixtures.js';
import {
  describedField,
  ordersDescriptor,
  read,
} from './fixtures/descriptor.js';

/**
 * Which `number` fields a source reads exactly, as the engine writes them
 * on the definition a view runs on (#9015): the source says which, and the
 * descriptor whether their values are whole numbers.
 */

const READ_EXACTLY = new Set(['amount', 'quantity', 'lines.price']);
const readsNumberExactly = (path: string) => READ_EXACTLY.has(path);

function definition(fields: FieldDefinition[]): DataViewDefinition {
  return ordersDefinition({ fields });
}

const FIELDS: FieldDefinition[] = [
  { name: 'id', label: 'Order', kind: 'string' },
  { name: 'amount', label: 'Amount', kind: 'number' },
  { name: 'quantity', label: 'Quantity', kind: 'number' },
  { name: 'weight', label: 'Weight', kind: 'number' },
  {
    name: 'lines',
    label: 'Lines',
    kind: 'elementMatch',
    elements: [{ name: 'price', label: 'Price', kind: 'number' }],
  },
];

const DESCRIPTOR = ordersDescriptor({
  fields: [
    describedField('id'),
    describedField('amount', { types: [QueryValueTypes.DECIMAL] }),
    describedField('quantity', { types: [QueryValueTypes.INTEGER] }),
    describedField('weight', { types: [QueryValueTypes.DECIMAL] }),
    // An element's field is listed under its array's scope, as Wow lists it.
    describedField('lines.price', {
      types: [QueryValueTypes.INTEGER],
      scope: 'lines',
    }),
  ],
});

const flags = (fields: readonly FieldDefinition[]) =>
  fields.flatMap(field => [
    [field.name, field.exactNumbers],
    ...(field.elements ?? []).map(element => [
      `${field.name}.${element.name}`,
      element.exactNumbers,
    ]),
  ]);

describe('the number fields a source reads exactly', () => {
  it('are flagged integer or decimal as the descriptor declares them', () => {
    const exact = new ExactNumberFields();
    const given = definition(FIELDS);
    const flagged = exact.of(
      given,
      recordSource(testSource({ readsNumberExactly })),
      DESCRIPTOR,
    );
    expect(flags(flagged.fields)).toEqual([
      ['id', undefined],
      ['amount', 'decimal'],
      ['quantity', 'integer'],
      ['weight', undefined],
      ['lines', undefined],
      ['lines.price', 'integer'],
    ]);
    // The same definition while nothing moves.
    expect(
      exact.of(
        given,
        recordSource(testSource({ readsNumberExactly })),
        DESCRIPTOR,
      ),
    ).toBe(flagged);
  });

  it('are read by the descriptor under an alias the definition names them by', () => {
    const flagged = new ExactNumberFields().of(
      definition([{ name: 'qty', label: 'Quantity', kind: 'number' }]),
      recordSource(testSource({ readsNumberExactly: path => path === 'qty' })),
      ordersDescriptor({
        fields: [
          describedField('quantity', {
            types: [QueryValueTypes.INTEGER],
            aliases: ['qty'],
          }),
        ],
      }),
    );
    expect(flagged.fields[0]!.exactNumbers).toBe('integer');
  });

  it('are decimal where no descriptor says their values are whole numbers', () => {
    const flagged = new ExactNumberFields().of(
      definition(FIELDS),
      recordSource(testSource({ readsNumberExactly })),
      undefined,
    );
    expect(flagged.fields[2]!.exactNumbers).toBe('decimal');
  });

  it('keep what a definition declares where the descriptor does not describe them', () => {
    const given = definition([
      {
        name: 'amount',
        label: 'Amount',
        kind: 'number',
        exactNumbers: 'integer',
      },
      {
        name: 'serial',
        label: 'Serial',
        kind: 'number',
        exactNumbers: 'integer',
      },
    ]);
    const flagged = new ExactNumberFields().of(
      given,
      recordSource(
        testSource({
          readsNumberExactly: path => path === 'amount' || path === 'serial',
        }),
      ),
      DESCRIPTOR,
    );
    // The descriptor says `amount` holds decimals; it says nothing of `serial`.
    expect(flags(flagged.fields)).toEqual([
      ['amount', 'decimal'],
      ['serial', 'integer'],
    ]);
  });

  it('lose a flag a definition gave a field the source does not read so', () => {
    const given = definition([
      {
        name: 'weight',
        label: 'Weight',
        kind: 'number',
        exactNumbers: 'integer',
      },
    ]);
    const flagged = new ExactNumberFields().of(
      given,
      recordSource(testSource({ readsNumberExactly })),
      DESCRIPTOR,
    );
    expect(flagged.fields[0]).not.toHaveProperty('exactNumbers');
  });

  it('are as the definition says over a source that does not say', () => {
    const given = definition([
      {
        name: 'weight',
        label: 'Weight',
        kind: 'number',
        exactNumbers: 'integer',
      },
    ]);
    const exact = new ExactNumberFields();
    expect(exact.of(given, recordSource(testSource()), DESCRIPTOR)).toBe(given);
    expect(exact.of(given, null, DESCRIPTOR)).toBe(given);
    // Nothing to flag: the definition itself.
    const none = definition([FIELDS[0]!]);
    expect(
      exact.of(
        none,
        recordSource(testSource({ readsNumberExactly })),
        DESCRIPTOR,
      ),
    ).toBe(none);
  });

  it('are flagged on the definition a view opens with', async () => {
    const source = testSource({
      readsNumberExactly: path => path === 'amount',
      describe: () =>
        Promise.resolve(
          read(
            ordersDescriptor({
              fields: ['id', 'warehouse', 'status']
                .map(path => describedField(path))
                .concat([
                  describedField('amount', {
                    types: [QueryValueTypes.INTEGER],
                  }),
                ]),
            }),
          ),
        ),
    });
    const engine = new ViewEngine({
      resources: resourcesOf(
        [ordersDefinition(), overviewDefinition()],
        () => source,
      ),
      store: new MemoryViewStore({ instances: [] }),
      environment: testEnvironment().environment,
    });

    const runtime = await engine.open('system:orders:all');

    const opened = runtime.definition as DataViewDefinition;
    expect(opened.fields.find(field => field.name === 'amount')).toMatchObject({
      exactNumbers: 'integer',
    });
  });
});

/**
 * A map's values, declared once for every key through a dynamic pattern
 * (#9129). A definition names a key as a field of the record
 * (`attributes.weight`), and the descriptor is read for it as the server
 * declares it: by the pattern it falls under, unless the pattern excludes
 * the key.
 */
describe('the number fields under a map key a source reads exactly', () => {
  const KEY = 'attributes.weight';

  function pattern(
    types: string[],
    overrides: Partial<DynamicFieldDescriptor> = {},
  ): DynamicFieldDescriptor {
    return {
      pattern: 'attributes.{key}',
      types,
      kind: QueryValueKind.SCALAR as never,
      nullable: true,
      filter: { operators: [FilterOperator.EQ, FilterOperator.IN] },
      sort: { paged: true, cursor: true },
      excludedKeys: [],
      ...overrides,
    } as DynamicFieldDescriptor;
  }

  function flagOf(
    dynamic: DynamicFieldDescriptor[],
    field: Partial<FieldDefinition> = {},
  ) {
    const flagged = new ExactNumberFields().of(
      definition([{ name: KEY, label: 'Weight', kind: 'number', ...field }]),
      recordSource(testSource({ readsNumberExactly: path => path === KEY })),
      ordersDescriptor({ fields: [describedField('id')], dynamic }),
    );
    return flagged.fields[0]!.exactNumbers;
  }

  it('are integer where the pattern they fall under holds integers alone', () => {
    expect(flagOf([pattern([QueryValueTypes.INTEGER])])).toBe('integer');
  });

  it('are decimal where the pattern holds anything else', () => {
    expect(
      flagOf([pattern([QueryValueTypes.INTEGER, QueryValueTypes.DECIMAL])], {
        exactNumbers: 'integer',
      }),
    ).toBe('decimal');
    // Two patterns over one key: the key holds what either says it may.
    expect(
      flagOf(
        [
          pattern([QueryValueTypes.INTEGER]),
          pattern([QueryValueTypes.DECIMAL], { pattern: '{key}.weight' }),
        ],
        { exactNumbers: 'integer' },
      ),
    ).toBe('decimal');
    // In either order: neither pattern's types stand for the key alone.
    expect(
      flagOf(
        [
          pattern([QueryValueTypes.DECIMAL], { pattern: '{key}.weight' }),
          pattern([QueryValueTypes.INTEGER]),
        ],
        { exactNumbers: 'integer' },
      ),
    ).toBe('decimal');
  });

  it('are undescribed where the pattern excludes their key', () => {
    const excluding = pattern([QueryValueTypes.DECIMAL], {
      excludedKeys: [['weight']],
    });
    expect(flagOf([excluding], { exactNumbers: 'integer' })).toBe('integer');
    expect(flagOf([excluding])).toBe('decimal');
  });

  it('isolates excludedKeys per slot in two-slot patterns (#9162)', () => {
    const twoSlot = pattern([QueryValueTypes.INTEGER], {
      pattern: 'state.a.{key}.b.{key}',
      excludedKeys: [['x'], []],
    });
    const flagged = new ExactNumberFields().of(
      definition([
        { name: 'state.a.y.b.x', label: 'Allowed', kind: 'number' },
        { name: 'state.a.x.b.y', label: 'Excluded', kind: 'number' },
      ]),
      recordSource(
        testSource({
          readsNumberExactly: path =>
            path === 'state.a.y.b.x' || path === 'state.a.x.b.y',
        }),
      ),
      ordersDescriptor({ fields: [describedField('id')], dynamic: [twoSlot] }),
    );
    expect(flagged.fields[0]!.exactNumbers).toBe('integer');
    expect(flagged.fields[1]!.exactNumbers).toBe('decimal');
  });

  it('are undescribed under a pattern that names no types', () => {
    const untyped: Partial<DynamicFieldDescriptor> = pattern([]);
    delete untyped.types;
    expect(
      flagOf([untyped as DynamicFieldDescriptor], { exactNumbers: 'integer' }),
    ).toBe('integer');
  });

  it('are flagged on the definition a view opens with', async () => {
    const source = testSource({
      readsNumberExactly: path => path === KEY,
      describe: () =>
        Promise.resolve(
          read(
            ordersDescriptor({
              fields: ['id', 'warehouse', 'status', 'amount'].map(path =>
                describedField(path),
              ),
              dynamic: [pattern([QueryValueTypes.INTEGER])],
            }),
          ),
        ),
    });
    const orders = ordersDefinition();
    const engine = new ViewEngine({
      resources: resourcesOf(
        [
          {
            ...orders,
            fields: [
              ...orders.fields,
              { name: KEY, label: 'Weight', kind: 'number' },
            ],
          },
          overviewDefinition(),
        ],
        () => source,
      ),
      store: new MemoryViewStore({ instances: [] }),
      environment: testEnvironment().environment,
    });

    const runtime = await engine.open('system:orders:all');

    const weight = (runtime.definition as DataViewDefinition).fields.find(
      field => field.name === KEY,
    );
    expect(weight).toMatchObject({ exactNumbers: 'integer' });
    // Its conditions keep the digits typed into them (the digits box).
    expect(numberFieldKind.editor(FilterOperators.EQ, weight!)).toMatchObject({
      exactNumbers: 'integer',
    });
  });
});

/**
 * An element's field is the descriptor's field of that path in its array's
 * scope, as capability narrowing reads it: an entry of the same path at the
 * record level, or in another scope, does not describe it.
 */
describe('the number fields of an element a source reads exactly', () => {
  it("are read by the descriptor in their array's scope alone", () => {
    const read = (scope: string | undefined) =>
      new ExactNumberFields().of(
        definition([FIELDS[4]!]),
        recordSource(testSource({ readsNumberExactly })),
        ordersDescriptor({
          fields: [
            describedField('lines.price', {
              types: [QueryValueTypes.INTEGER],
              ...(scope === undefined ? {} : { scope }),
            }),
          ],
        }),
      ).fields[0]!.elements![0]!.exactNumbers;
    expect(read('lines')).toBe('integer');
    expect(read(undefined)).toBe('decimal');
    expect(read('orders')).toBe('decimal');
  });

  it("are read by an alias in their array's scope alone", () => {
    const read = (scope: string) =>
      new ExactNumberFields().of(
        definition([
          {
            name: 'lines',
            label: 'Lines',
            kind: 'elementMatch',
            elements: [{ name: 'cost', label: 'Cost', kind: 'number' }],
          },
        ]),
        recordSource(
          testSource({ readsNumberExactly: path => path === 'lines.cost' }),
        ),
        ordersDescriptor({
          fields: [
            describedField('lines.price', {
              types: [QueryValueTypes.INTEGER],
              aliases: ['lines.cost'],
              scope,
            }),
          ],
        }),
      ).fields[0]!.elements![0]!.exactNumbers;
    expect(read('lines')).toBe('integer');
    expect(read('orders')).toBe('decimal');
  });

  it('are not described by a dynamic pattern, which describes record-level keys alone', () => {
    const flagged = new ExactNumberFields().of(
      definition([FIELDS[4]!]),
      recordSource(testSource({ readsNumberExactly })),
      ordersDescriptor({
        fields: [],
        dynamic: [
          {
            pattern: 'lines.{key}',
            types: [QueryValueTypes.INTEGER],
            kind: QueryValueKind.SCALAR as never,
            nullable: true,
            filter: { operators: [FilterOperator.EQ] },
            sort: { paged: true, cursor: true },
            excludedKeys: [],
          } as DynamicFieldDescriptor,
        ],
      }),
    );
    expect(flagged.fields[0]!.elements![0]!.exactNumbers).toBe('decimal');
  });
});
