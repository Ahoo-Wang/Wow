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
import { builtinFieldKindRegistry } from '../../src/filter/index.js';
import {
  FilterOperators,
  type FieldDefinition,
  type FilterTree,
} from '../../src/model/index.js';
import { describeFilter } from '../../src/spi.js';

const CONFIDENTIAL = { level: 'confidential', comparable: true } as const;

const FIELDS: readonly FieldDefinition[] = [
  { name: 'region', label: 'Region', kind: 'string' },
  {
    name: 'ssn',
    label: 'SSN',
    kind: 'string',
    sensitivity: CONFIDENTIAL,
  },
  {
    name: 'salary',
    label: 'Salary',
    kind: 'number',
    sensitivity: CONFIDENTIAL,
  },
  {
    name: 'items',
    label: 'Items',
    kind: 'elementMatch',
    elements: [
      { name: 'sku', label: 'SKU', kind: 'string' },
      {
        name: 'cost',
        label: 'Cost',
        kind: 'number',
        sensitivity: CONFIDENTIAL,
      },
    ],
  },
  {
    name: 'secrets',
    label: 'Secrets',
    kind: 'elementMatch',
    sensitivity: CONFIDENTIAL,
    elements: [{ name: 'note', label: 'Note', kind: 'string' }],
  },
];

describe('describeFilter maskLeaf option', () => {
  const kinds = builtinFieldKindRegistry;

  it('masks leaf values on matching fields without affecting non-matching fields', () => {
    const tree: FilterTree = {
      op: FilterOperators.AND,
      children: [
        { field: 'region', operator: FilterOperators.EQ, value: 'north' },
        { field: 'ssn', operator: FilterOperators.EQ, value: '123-45-6789' },
      ],
    };
    const items = describeFilter(FIELDS, tree, kinds, {
      maskLeaf: field => field.sensitivity?.level === 'confidential',
    });
    expect(items).toHaveLength(2);
    expect(items[0].text).toContain('north');
    expect(items[1].text).toBe('SSN is [REDACTED]');
    expect(items[1].value).toEqual({ kind: 'text', value: '[REDACTED]' });
    expect(items[1].text).not.toContain('123-45-6789');
  });

  it('prevents numeric segment joining on masked bounds and supports custom redactedText', () => {
    const tree: FilterTree = {
      op: FilterOperators.AND,
      children: [
        { field: 'salary', operator: FilterOperators.GTE, value: 100_000 },
        { field: 'salary', operator: FilterOperators.LT, value: 250_000 },
      ],
    };
    const items = describeFilter(FIELDS, tree, kinds, {
      maskLeaf: field => field.name === 'salary',
      redactedText: '[HIDDEN]',
    });
    expect(items).toHaveLength(2);
    expect(items[0].text).toBe('Salary at least [HIDDEN]');
    expect(items[1].text).toBe('Salary less than [HIDDEN]');
    expect(items.every(item => item.value?.kind === 'text')).toBe(true);
  });

  it('keeps presence operators value-free even when masked', () => {
    const tree: FilterTree = {
      op: FilterOperators.AND,
      children: [
        {
          field: 'ssn',
          operator: FilterOperators.IS_NULL,
          value: 'stale-secret',
        },
      ],
    };
    const items = describeFilter(FIELDS, tree, kinds, {
      maskLeaf: field => field.name === 'ssn',
    });
    expect(items).toHaveLength(1);
    expect(items[0].value).toEqual({ kind: 'none' });
    expect(items[0].text).not.toContain('stale-secret');
    expect(items[0].text).not.toContain('[REDACTED]');
  });

  it('propagates maskLeaf into nested ELEM_MATCH predicates and masks withheld array fields whole', () => {
    const tree: FilterTree = {
      op: FilterOperators.AND,
      children: [
        {
          field: 'items',
          operator: FilterOperators.ELEMENT_MATCH,
          value: {
            op: FilterOperators.AND,
            children: [
              { field: 'items.sku', operator: FilterOperators.EQ, value: 'A1' },
              {
                field: 'items.cost',
                operator: FilterOperators.GT,
                value: 999,
              },
            ],
          },
        },
        {
          field: 'secrets',
          operator: FilterOperators.ELEMENT_MATCH,
          value: {
            op: FilterOperators.AND,
            children: [
              {
                field: 'secrets.note',
                operator: FilterOperators.CONTAINS,
                value: 'classified',
              },
            ],
          },
        },
      ],
    };
    const items = describeFilter(FIELDS, tree, kinds, {
      maskLeaf: field => field.sensitivity?.level === 'confidential',
    });
    expect(items).toHaveLength(2);
    expect(items[0].text).toContain('A1');
    expect(items[0].text).toContain('[REDACTED]');
    expect(items[0].text).not.toContain('999');
    expect(items[1].text).toContain('[REDACTED]');
    expect(items[1].text).not.toContain('classified');
    expect(items[1].items).toBeUndefined();
  });

  it('restores options state cleanly if maskLeaf throws', () => {
    const tree: FilterTree = {
      op: FilterOperators.AND,
      children: [
        { field: 'ssn', operator: FilterOperators.EQ, value: 'secret-val' },
      ],
    };
    expect(() =>
      describeFilter(FIELDS, tree, kinds, {
        maskLeaf: () => {
          throw new Error('boom');
        },
      }),
    ).toThrow('boom');
    const unmasked = describeFilter(FIELDS, tree, kinds);
    expect(unmasked[0].text).toContain('secret-val');
  });
});
