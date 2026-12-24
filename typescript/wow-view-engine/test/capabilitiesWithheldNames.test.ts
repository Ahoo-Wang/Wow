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

import type { QueryModelDescriptor } from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it } from 'vitest';
import {
  builtinFieldKindRegistry,
  type DataViewDefinition,
} from '../src/index.js';
import { narrowDefinition } from '../src/capabilities/index.js';
import { ordersDefinition } from './fixtures.js';
import { describedField, ordersDescriptor } from './fixtures/descriptor.js';

const narrow = (
  definition: DataViewDefinition,
  descriptor: QueryModelDescriptor,
) => narrowDefinition(definition, descriptor, builtinFieldKindRegistry);

describe('the names a definition does not withhold a withheld field by', () => {
  const pii = { sensitivity: { level: 'pii', comparable: true } } as const;

  it('are each of its names where the source alone marks it, whatever the field it lies in', () => {
    const base = ordersDescriptor();
    const { definition } = narrow(
      ordersDefinition({
        fields: [
          ...ordersDefinition().fields,
          { name: 'buyer', label: 'Buyer', kind: 'string' },
          {
            name: 'lines',
            label: 'Lines',
            kind: 'array',
            elements: [{ name: 'serial', label: 'Serial', kind: 'string' }],
          },
          // Named at the root, where the source has it in the list.
          { name: 'lines.phone', label: 'Phone', kind: 'string' },
        ],
      }),
      {
        ...base,
        fields: [
          ...base.fields,
          describedField('customer', { ...pii, aliases: ['buyer'] }),
          describedField('lines'),
          describedField('lines.serial', { ...pii, scope: 'lines' }),
          describedField('lines.phone', { ...pii, scope: 'lines' }),
          describedField('place.hall'),
          describedField('place.phone', { ...pii, aliases: ['place.tel'] }),
        ],
      },
    );
    expect(definition.narrowing?.withheld).toEqual([
      'buyer',
      'lines.phone',
      'place.phone',
      'place.tel',
    ]);
    expect(
      narrow(ordersDefinition(), base).definition.narrowing,
    ).not.toHaveProperty('withheld');
  });

  const masked = { scoped: true, maskedColumns: ['phone'] };
  const joined = {
    scoped: true,
    joinMasks: [{ source: 'crm.c', columns: ['phone'] }],
  };

  it.each<
    [
      string,
      {
        readonly field?: typeof pii;
        readonly source?: typeof pii;
        readonly declared?: DataViewDefinition['access'];
        readonly live?: DataViewDefinition['access'];
      },
    ]
  >([
    ['a field of the definition', { field: pii }],
    ['a field of both', { field: pii, source: pii }],
    ["the definition's masked columns", { declared: masked }],
    ["the source's masked columns", { live: masked }],
    ["the definition's join masks", { declared: joined }],
    ["the source's join masks", { live: joined }],
  ])(
    'are its aliases where it is withheld by %s',
    (_by, { field: marks, source, declared, live }) => {
      const base = ordersDescriptor();
      const { definition } = narrow(
        ordersDefinition({
          fields: [
            ...ordersDefinition().fields,
            { name: 'phone', label: 'Phone', kind: 'string', ...marks },
            { name: 'place', label: 'Place', kind: 'string' },
          ],
          ...(declared ? { access: declared } : {}),
        }),
        {
          ...base,
          fields: [
            ...base.fields,
            describedField('phone', { ...source, aliases: ['place.tel'] }),
            describedField('place', { aliases: ['site'] }),
          ],
          ...(live ? { access: live } : {}),
        },
      );
      expect(definition.narrowing?.withheld).toEqual(['place.tel']);
    },
  );
});
