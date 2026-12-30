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

import { FilterOperator } from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it } from 'vitest';
import {
  builtinFieldKindRegistry,
  isBlankFilter,
  type FieldDefinition,
  type FilterTree,
} from '../src/index.js';
import { andTree as tree, filterFields } from './fixtures/filter.js';

/**
 * GT-VE-03: what a host's own field kind, whose value is a tree, asks to say
 * whether it is blank — by the root entry, as the engine's own kinds do.
 */
const fields: FieldDefinition[] = [
  ...filterFields,
  {
    name: 'items',
    label: 'Items',
    kind: 'elementMatch',
    elements: [{ name: 'sku', label: 'SKU', kind: 'string' }],
  },
];
const blank = (filter: FilterTree) =>
  isBlankFilter(fields, filter, builtinFieldKindRegistry);
const items = (sku: string) =>
  tree({
    field: 'items',
    operator: FilterOperator.ELEMENT_MATCH,
    value: {
      op: 'and',
      children: [
        { field: 'items.sku', operator: FilterOperator.EQ, value: sku },
      ],
    },
  });

describe('isBlankFilter', () => {
  it('is true of a tree with no condition, or none filled in yet', () => {
    expect(blank(tree())).toBe(true);
    expect(blank(tree(tree(), { op: 'or', children: [] }))).toBe(true);
    expect(
      blank(tree({ field: 'id', operator: FilterOperator.EQ, value: '' })),
    ).toBe(true);
    expect(blank(items(''))).toBe(true);
  });

  it('is false once one condition says something, at any depth', () => {
    expect(
      blank(
        tree(
          { field: 'id', operator: FilterOperator.EQ, value: '' },
          tree({ field: 'amount', operator: FilterOperator.GT, value: 0 }),
        ),
      ),
    ).toBe(false);
    expect(blank(items('A-1'))).toBe(false);
  });

  it('is false of a condition that is wrong rather than unfilled', () => {
    expect(
      blank(tree({ field: 'gone', operator: FilterOperator.EQ, value: '' })),
    ).toBe(false);
    expect(
      blank(
        tree({ field: 'paid', operator: FilterOperator.CONTAINS, value: '' }),
      ),
    ).toBe(false);
    expect(
      isBlankFilter(
        [{ name: 'odd', label: 'Odd', kind: 'nobody-registered' }],
        tree({ field: 'odd', operator: FilterOperator.EQ, value: '' }),
        builtinFieldKindRegistry,
      ),
    ).toBe(false);
  });
});
