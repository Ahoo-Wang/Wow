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
  type FieldDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it } from 'vitest';
import {
  builtinFieldKindRegistry,
  defineView,
  validateDefinition,
  type DataViewDefinition,
} from '../src/index.js';
import { describedField, ordersDescriptor } from './fixtures/descriptor.js';

/**
 * The kind `defineView` gives a field, read off the types the descriptor
 * declares for its path as narrowing reads it (`describedField`): a field's
 * own, or every type the dynamic patterns a map's key falls under hold
 * (#9129).
 */

function pattern(
  path: string,
  types: string[],
  excludedKeys: string[][] = [],
): DynamicFieldDescriptor {
  return {
    pattern: path,
    types,
    kind: QueryValueKind.SCALAR as never,
    nullable: true,
    filter: { operators: [FilterOperator.EQ] },
    sort: { paged: true, cursor: true },
    excludedKeys,
  } as DynamicFieldDescriptor;
}

function define(
  dynamic: DynamicFieldDescriptor[],
  fields: FieldDescriptor[] = [],
): DataViewDefinition {
  return defineView(
    ordersDescriptor({ fields: [describedField('id'), ...fields], dynamic }),
    {
      id: 'orders',
      source: 'orders',
      title: 'Orders',
      fields: { id: 'Order', 'attributes.weight': 'Weight' },
    },
  );
}

const weight = (definition: DataViewDefinition) =>
  definition.fields.find(field => field.name === 'attributes.weight');
const codes = (definition: DataViewDefinition) =>
  validateDefinition(definition, builtinFieldKindRegistry).map(
    found => found.code,
  );

describe('a map key defineView builds', () => {
  it('takes its kind from the types of the pattern it falls under', () => {
    expect(
      weight(define([pattern('attributes.{key}', [QueryValueTypes.INTEGER])])),
    ).toMatchObject({ kind: 'number' });
    expect(
      weight(define([pattern('attributes.{key}', [QueryValueTypes.BOOLEAN])])),
    ).toMatchObject({ kind: 'boolean' });
  });

  it('has no kind where two patterns over it hold different types', () => {
    const definition = define([
      pattern('attributes.{key}', [QueryValueTypes.INTEGER]),
      pattern('{key}.weight', [QueryValueTypes.STRING]),
    ]);
    expect(weight(definition)).toBeUndefined();
    expect(codes(definition)).toContain('definition.field.kind-unknown');
  });

  it('is undescribed where the pattern excludes its key', () => {
    const definition = define([
      pattern('attributes.{key}', [QueryValueTypes.INTEGER], [['weight']]),
    ]);
    expect(weight(definition)).toBeUndefined();
    expect(codes(definition)).toContain('definition.field.undescribed');
  });

  it('isolates excludedKeys per slot in two-slot patterns (#9162)', () => {
    const dynamic = [
      pattern(
        'state.a.{key}.b.{key}',
        [QueryValueTypes.INTEGER],
        [['x'], ['y']],
      ),
    ];
    const definition = defineView(
      ordersDescriptor({ fields: [describedField('id')], dynamic }),
      {
        id: 'orders',
        source: 'orders',
        title: 'Orders',
        fields: {
          id: 'Order',
          'state.a.y.b.x': 'Second slot uses first slot excluded key',
          'state.a.x.b.z': 'First slot excluded',
          'state.a.z.b.y': 'Second slot excluded',
        },
      },
    );
    expect(
      definition.fields.find(f => f.name === 'state.a.y.b.x'),
    ).toMatchObject({ kind: 'number' });
    expect(
      definition.fields.find(f => f.name === 'state.a.x.b.z'),
    ).toBeUndefined();
    expect(
      definition.fields.find(f => f.name === 'state.a.z.b.y'),
    ).toBeUndefined();
  });
});

describe('a field whose descriptor entry names no types', () => {
  it('is found of no kind, as on a descriptor that says nothing of it', () => {
    const untyped = {
      ...describedField('attributes.weight'),
    } as Partial<FieldDescriptor>;
    delete untyped.types;
    const definition = define([], [untyped as FieldDescriptor]);
    expect(weight(definition)).toBeUndefined();
    expect(codes(definition)).toContain('definition.field.kind-unknown');
  });
});
