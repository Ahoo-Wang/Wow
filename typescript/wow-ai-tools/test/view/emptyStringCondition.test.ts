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

import { describe, expect, it } from 'vitest';
import { FilterOperator } from '@ahoo-wang/wow-client/dsl';
import {
  builtinFieldKindRegistry,
  type FieldDefinition,
  type FilterTree,
} from '@ahoo-wang/wow-view-engine';
import { describeFilter } from '@ahoo-wang/wow-view-engine/spi';
import {
  normalizeFilterInput,
  normalizeQueryCondition,
} from '../../src/view/normalizeFilter.js';

const FIELDS: readonly FieldDefinition[] = [
  { name: 'warehouse', label: 'Warehouse', kind: 'string' },
  {
    name: 'status',
    label: 'Status',
    kind: 'enum',
    options: [{ value: 'PAID', label: 'Paid' }],
  },
  {
    name: 'customer',
    label: 'Customer',
    kind: 'reference',
    remote: 'customers',
  },
  { name: 'tags', label: 'Tags', kind: 'array' },
];

describe('#10560 assistant conditions on the empty string', () => {
  it('describes normalized is-empty-string and is-not-empty-string identically to conditions made by hand', () => {
    for (const [op, expectedText] of [
      [FilterOperator.IS_EMPTY_STRING, 'Warehouse is blank'],
      [FilterOperator.IS_NOT_EMPTY_STRING, 'Warehouse is not blank'],
    ] as const) {
      const byHand = describeFilter(
        FIELDS,
        {
          op: 'and',
          children: [{ field: 'warehouse', operator: op, value: '' }],
        },
        builtinFieldKindRegistry,
      );
      const fromExpression = normalizeFilterInput(
        { op, field: 'warehouse' },
        FIELDS,
      ) as FilterTree;
      const fromLeaf = normalizeFilterInput(
        { op: 'and', children: [{ field: 'warehouse', operator: op }] },
        FIELDS,
      ) as FilterTree;
      const fromQuery = {
        op: 'and',
        children: normalizeQueryCondition(
          { field: 'warehouse', operator: op },
          FIELDS,
        )!,
      } satisfies FilterTree;

      for (const tree of [fromExpression, fromLeaf, fromQuery]) {
        const described = describeFilter(
          FIELDS,
          tree,
          builtinFieldKindRegistry,
        );
        expect(described).toEqual(byHand);
        expect(described[0]?.text).toBe(expectedText);
        expect(described[0]?.value).toEqual({ kind: 'none' });
      }
    }
  });

  it('describes normalized empty-string conditions on enum, reference and array with blank text', () => {
    const cases = [
      {
        raw: { op: FilterOperator.EQ, field: 'status', value: '' },
        text: 'Status is any of (blank)',
      },
      {
        raw: { op: FilterOperator.EQ, field: 'customer', value: '' },
        text: 'Customer is any of (blank)',
      },
      {
        raw: { op: FilterOperator.IN, field: 'tags', values: [''] },
        text: 'Tags has any of (blank)',
      },
    ];
    for (const entry of cases) {
      const tree = normalizeFilterInput(entry.raw, FIELDS) as FilterTree;
      const described = describeFilter(FIELDS, tree, builtinFieldKindRegistry);
      expect(described[0]?.text).toBe(entry.text);
    }
  });
});
