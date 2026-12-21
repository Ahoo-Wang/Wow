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
 * A descriptor's declared metrics reach the assistant with the value of each
 * condition on a field the descriptor withholds masked.
 */

import { describe, expect, it } from 'vitest';
import type { QueryModelDescriptor } from '@ahoo-wang/wow-client/dsl';
import { summarizeDescriptor } from '../../src/client/registryPolicies.js';
import { TEST_DESCRIPTOR } from './fixtures.js';

const metric = (field: string, value: unknown) => ({
  name: `by-${field}`,
  metric: {
    type: 'count',
    alias: `by-${field}`,
    filter: {
      op: 'and',
      operands: [
        { op: 'eq', field, value },
        { op: 'in', field: 'state.status', values: ['PAID'] },
      ],
    },
  },
});

function summarized(
  overrides: Partial<QueryModelDescriptor>,
): readonly Record<string, unknown>[] {
  return summarizeDescriptor({
    ...TEST_DESCRIPTOR,
    ...overrides,
  } as QueryModelDescriptor).metrics as unknown as Record<string, unknown>[];
}

describe("a descriptor's declared metrics", () => {
  it('mask the value of a condition on a sensitive field, at either level', () => {
    const metrics = summarized({
      metrics: [
        metric('state.ssn', '123-45-6789'),
        metric('state.phone', '+1 555 0100'),
      ],
    } as Partial<QueryModelDescriptor>);
    const text = JSON.stringify(metrics);
    expect(text).not.toContain('123-45-6789');
    expect(text).not.toContain('+1 555 0100');
    expect(text).toContain('state.ssn');
    expect(text).toContain('PAID');
  });

  it('mask the value of a condition on a column the access masks, a joined one included', () => {
    const metrics = summarized({
      metrics: [metric('state.region', 'North'), metric('crm.tier', 'gold')],
      access: {
        scoped: true,
        maskedColumns: ['state.region'],
        joinMasks: [{ source: 'crm', columns: ['crm.tier'] }],
      },
    } as Partial<QueryModelDescriptor>);
    const text = JSON.stringify(metrics);
    expect(text).not.toContain('North');
    expect(text).not.toContain('gold');
  });

  const declared = (filter: object) => ({
    name: 'm',
    metric: { type: 'count', alias: 'm', filter },
  });
  it.each([
    [
      'between bounds',
      {
        op: 'between',
        field: 'state.ssn',
        lowerBound: 'L-123',
        upperBound: 'U-456',
      },
      {},
    ],
    [
      'a relative time',
      { op: 'recent-days', field: 'state.createdAt', days: 7123 },
      { access: { scoped: true, maskedColumns: ['state.createdAt'] } },
    ],
    [
      "an element's own field",
      {
        op: 'element-match',
        field: 'state.items',
        predicate: { op: 'eq', field: 'secretCost', value: 'C-789' },
      },
      {},
    ],
    [
      'a search over a withheld field',
      { op: 'search', query: 'Q-321', fields: ['state.ssn'] },
      {},
    ],
    [
      'a search over every search field, one of them withheld',
      { op: 'search', query: 'Q-654', fields: [] },
      {
        record: {
          ...TEST_DESCRIPTOR.record,
          search: { modes: ['terms'], fields: ['state.name', 'state.ssn'] },
        },
      },
    ],
    [
      'a time difference with a masked column',
      {
        op: 'expression',
        expression: {
          type: 'date-diff',
          from: 'state.createdAt',
          to: 'state.closedAt',
          unit: 'day',
        },
        comparison: 'gt',
        value: 4321,
      },
      { access: { scoped: true, maskedColumns: ['state.closedAt'] } },
    ],
    [
      'an element match inside another, under a logical group',
      {
        op: 'or',
        operands: [
          {
            op: 'element-match',
            field: 'state',
            predicate: {
              op: 'element-match',
              field: 'items',
              predicate: { op: 'eq', field: 'secretCost', value: 'C-321' },
            },
          },
        ],
      },
      {},
    ],
    [
      'a field named through an index',
      { op: 'eq', field: 'state.items.0.secretCost', value: 'C-654' },
      {},
    ],
    [
      'an expression of a masked column',
      {
        op: 'expression',
        expression: { type: 'field', field: 'state.region' },
        comparison: 'gt',
        value: 4321,
      },
      { access: { scoped: true, maskedColumns: ['state.region'] } },
    ],
    ['a field by its alias', { op: 'eq', field: 'ssn', value: 'A-111' }, {}],
    [
      'a column masked by its alias',
      { op: 'eq', field: 'state.name', value: 'A-222' },
      { access: { scoped: true, maskedColumns: ['name'] } },
    ],
    [
      'a path under a masked joined column',
      { op: 'eq', field: 'crm.tier.code', value: 'A-333' },
      {
        access: {
          scoped: true,
          joinMasks: [{ source: 'crm', columns: ['crm.tier'] }],
        },
      },
    ],
  ])('mask %s', (_what, filter, overrides) => {
    const text = JSON.stringify(
      summarized({
        metrics: [declared(filter)],
        ...overrides,
      } as Partial<QueryModelDescriptor>),
    );
    expect(text).not.toMatch(/[LUCQA]-\d{3}|7123|4321/);
    expect(text).toContain('"withheld":true');
  });

  it('keep a search over the search fields as declared where none is withheld', () => {
    const [only] = summarized({
      metrics: [declared({ op: 'search', query: 'plain words', fields: [] })],
    } as Partial<QueryModelDescriptor>);
    expect(JSON.stringify(only)).toContain('plain words');
  });

  it('mask a search over every search field where the model offers none for it', () => {
    // A protected column is left out of the search fields, and no mode is
    // offered for a search that names none, since it would read that column.
    const text = JSON.stringify(
      summarized({
        metrics: [declared({ op: 'search', query: 'Jane Doe', fields: [] })],
        record: {
          ...TEST_DESCRIPTOR.record,
          search: { modes: [], fields: ['state.name'] },
        },
        access: { scoped: true, maskedColumns: ['state.holderName'] },
      } as Partial<QueryModelDescriptor>),
    );
    expect(text).not.toContain('Jane Doe');
  });

  it('keep a condition on a plain field as declared', () => {
    const [only] = summarized({
      metrics: [metric('state.name', 'Ada')],
    } as Partial<QueryModelDescriptor>);
    expect(JSON.stringify(only)).toContain('Ada');
  });
});
