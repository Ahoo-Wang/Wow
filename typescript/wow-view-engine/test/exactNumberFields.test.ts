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

import { QueryValueTypes } from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  type DataViewDefinition,
  type FieldDefinition,
} from '../src/index.js';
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
    describedField('lines.price', { types: [QueryValueTypes.INTEGER] }),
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
