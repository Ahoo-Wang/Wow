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
import {
  DeletionState,
  FilterOperator,
  TimeUnit,
} from '@ahoo-wang/wow-client/dsl';
import type { FieldDefinition } from '@ahoo-wang/wow-view-engine';
import {
  coerceDateBound,
  coerceDateTimeValue,
  validationIssueHint,
} from '../../src/view/normalizeDateValue.js';
import {
  normalizeFilterInput,
  normalizeQueryCondition,
} from '../../src/view/normalizeFilter.js';

const FIELDS: readonly FieldDefinition[] = [
  { name: 'id', label: 'ID', kind: 'string', sortable: true },
  { name: 'warehouse', label: 'Warehouse', kind: 'string' },
  {
    name: 'status',
    label: 'Status',
    kind: 'enum',
    options: [
      { value: 'NEW', label: 'New' },
      { value: 'PAID', label: 'Paid' },
      { value: 'CANCELLED', label: 'Cancelled' },
    ],
  },
  { name: 'amount', label: 'Amount', kind: 'number', sortable: true },
  { name: 'createdAt', label: 'Created At', kind: 'datetime' },
  {
    name: 'orderDate',
    label: 'Order Date',
    kind: 'date',
    temporal: { type: 'date' },
  },
  {
    name: 'epochSec',
    label: 'Epoch Sec',
    kind: 'datetime',
    temporal: { type: 'epoch', timeUnit: TimeUnit.SECONDS },
  },
  {
    name: 'customerId',
    label: 'Customer',
    kind: 'reference',
    remote: 'customers',
  },
  { name: 'q', label: 'Search', kind: 'search' },
  { name: 'docId', label: 'Doc ID', kind: 'documentId' },
  { name: 'deleted', label: 'Deleted', kind: 'deletion' },
  {
    name: 'lineItems',
    label: 'Line Items',
    kind: 'elementMatch',
    elements: [
      { name: 'sku', label: 'SKU', kind: 'string' },
      { name: 'shippedAt', label: 'Shipped At', kind: 'datetime' },
    ],
  },
];

describe('normalizeConfig helpers (coerceDateTimeValue, normalizeFilterInput, validationIssueHint)', () => {
  it('coerces ISO date strings, epoch ms/s, [from, to] tuples, and untyped { from, to? } objects while preserving valid DateTimeFilterValues and leaving unparseable inputs untouched', () => {
    const createdAtField = FIELDS.find(f => f.name === 'createdAt')!;
    const epochSecField = FIELDS.find(f => f.name === 'epochSec')!;
    const statusField = FIELDS.find(f => f.name === 'status')!;

    expect(coerceDateTimeValue('NEW', FilterOperator.IN, statusField)).toBe(
      'NEW',
    );
    expect(
      coerceDateTimeValue(null, FilterOperator.IS_NULL, createdAtField),
    ).toBeNull();
    expect(
      coerceDateTimeValue(null, FilterOperator.BEFORE_NOW, createdAtField),
    ).toBeNull();
    expect(coerceDateTimeValue('', FilterOperator.GTE, createdAtField)).toBe(
      '',
    );
    const alreadyValid = { type: 'preset', preset: 'lastMonth' };
    expect(
      coerceDateTimeValue(alreadyValid, FilterOperator.BETWEEN, createdAtField),
    ).toBe(alreadyValid);
    expect(
      coerceDateTimeValue('2026-09-17', FilterOperator.GTE, createdAtField),
    ).toEqual({ type: 'absolute', from: '2026-09-17' });
    expect(
      coerceDateTimeValue(
        ['2026-09-01', '2026-09-30'],
        FilterOperator.BETWEEN,
        createdAtField,
      ),
    ).toEqual({ type: 'absolute', from: '2026-09-01', to: '2026-09-30' });
    expect(
      coerceDateTimeValue(
        ['2026-09-01'],
        FilterOperator.BETWEEN,
        createdAtField,
      ),
    ).toEqual(['2026-09-01']);
    expect(
      coerceDateTimeValue(
        ['bad-start', '2026-09-30'],
        FilterOperator.BETWEEN,
        createdAtField,
      ),
    ).toEqual(['bad-start', '2026-09-30']);

    const secVal = Math.floor(Date.UTC(2026, 8, 17, 0, 0, 0) / 1000);
    expect(
      coerceDateTimeValue(secVal, FilterOperator.GTE, epochSecField),
    ).toEqual({ type: 'absolute', from: '2026-09-17T00:00:00.000Z' });
    expect(
      coerceDateTimeValue(String(secVal), FilterOperator.GTE, epochSecField),
    ).toEqual({ type: 'absolute', from: '2026-09-17T00:00:00.000Z' });

    expect(
      coerceDateTimeValue(
        { from: '2026-09-01', to: '2026-09-30', timeZone: 'UTC' },
        FilterOperator.BETWEEN,
        createdAtField,
      ),
    ).toEqual({
      type: 'absolute',
      from: '2026-09-01',
      to: '2026-09-30',
      timeZone: 'UTC',
    });
    // A zone that is no name is kept, for validation to refuse.
    expect(
      coerceDateTimeValue(
        { from: '2026-09-01', timeZone: 8 },
        FilterOperator.GTE,
        createdAtField,
      ),
    ).toEqual({ type: 'absolute', from: '2026-09-01', timeZone: 8 });
    expect(
      coerceDateTimeValue(
        { from: '2026-09-01', timeZone: null },
        FilterOperator.GTE,
        createdAtField,
      ),
    ).toEqual({ type: 'absolute', from: '2026-09-01' });
    expect(
      coerceDateTimeValue(
        { from: 'not-a-date' },
        FilterOperator.GTE,
        createdAtField,
      ),
    ).toEqual({ from: 'not-a-date' });
    expect(
      coerceDateTimeValue('not-a-date', FilterOperator.GTE, createdAtField),
    ).toBe('not-a-date');
    expect(coerceDateTimeValue('   ', FilterOperator.GTE, createdAtField)).toBe(
      '   ',
    );
    expect(
      coerceDateTimeValue(
        { type: 'relative', amount: 30, unit: 'days', direction: 'past' },
        FilterOperator.BETWEEN,
        createdAtField,
      ),
    ).toEqual({ type: 'relative', amount: 30, unit: 'day', direction: 'past' });
    expect(
      coerceDateTimeValue(
        { type: 'relative', amount: -5, unit: 'days' },
        FilterOperator.BETWEEN,
        createdAtField,
      ),
    ).toEqual({ type: 'relative', amount: -5, unit: 'days' });
    expect(coerceDateTimeValue(1e20, FilterOperator.GTE, createdAtField)).toBe(
      1e20,
    );
    expect(coerceDateTimeValue(true, FilterOperator.GTE, createdAtField)).toBe(
      true,
    );
  });

  it('normalizes Wow DSL FilterExpression trees, FilterTrees, nested elementMatch, metadata/search/deletion, and preserves malformed inputs', () => {
    expect(
      normalizeFilterInput({ op: FilterOperator.MATCH_ALL }, FIELDS),
    ).toEqual({ op: FilterOperator.AND, children: [] });

    expect(
      normalizeFilterInput(
        {
          op: FilterOperator.AND,
          operands: [
            {
              op: FilterOperator.AND,
              operands: [
                { op: FilterOperator.EQ, field: 'status', value: 'PAID' },
              ],
            },
            { op: FilterOperator.NE, field: 'status', value: 'CANCELLED' },
            { op: FilterOperator.EQ, field: 'warehouse', value: null },
            { op: FilterOperator.NE, field: 'warehouse', value: null },
            { op: FilterOperator.EQ, field: 'customerId', value: 'c1' },
            { op: FilterOperator.NE, field: 'customerId', value: 'c2' },
            {
              op: FilterOperator.IN,
              field: 'customerId',
              values: ['c1', 'c2'],
            },
            {
              op: FilterOperator.EQ,
              field: 'orderDate',
              value: '2026-09-17',
            },
            {
              op: FilterOperator.GT,
              field: 'createdAt',
              value: '2026-09-01',
            },
            {
              op: FilterOperator.LT,
              field: 'createdAt',
              value: '2026-09-30',
            },
            {
              op: FilterOperator.BETWEEN,
              field: 'amount',
              lowerBound: 10,
              upperBound: 200,
            },
            { op: FilterOperator.GT, field: 'amount', value: 5 },
            {
              op: FilterOperator.CONTAINS,
              field: 'warehouse',
              value: 'C',
            },
            { op: FilterOperator.IS_NULL, field: 'warehouse' },
            {
              op: FilterOperator.PERIOD,
              field: 'createdAt',
              unit: 'month',
              offset: 0,
            },
            { op: FilterOperator.RECENT_DAYS, field: 'createdAt', days: 7 },
            { op: FilterOperator.SEARCH, query: 'hello' },
            { op: FilterOperator.ID, value: 'doc-1' },
            { op: FilterOperator.IDS, values: ['doc-1', 'doc-2'] },
            { op: FilterOperator.DELETION, state: DeletionState.DELETED },
            {
              op: FilterOperator.ELEMENT_MATCH,
              field: 'lineItems',
              predicate: {
                op: FilterOperator.GTE,
                field: 'shippedAt',
                value: '2026-09-18',
              },
            },
          ],
        },
        FIELDS,
      ),
    ).toMatchObject({
      op: FilterOperator.AND,
      children: expect.arrayContaining([
        { field: 'status', operator: FilterOperator.IN, value: ['PAID'] },
        {
          field: 'status',
          operator: FilterOperator.NOT_IN,
          value: ['CANCELLED'],
        },
        { field: 'warehouse', operator: FilterOperator.IS_NULL, value: null },
        {
          field: 'warehouse',
          operator: FilterOperator.IS_NOT_NULL,
          value: null,
        },
        {
          field: 'customerId',
          operator: FilterOperator.IN,
          value: { items: [{ id: 'c1', label: 'c1' }] },
        },
        {
          field: 'customerId',
          operator: FilterOperator.NOT_IN,
          value: { items: [{ id: 'c2', label: 'c2' }] },
        },
        {
          field: 'orderDate',
          operator: FilterOperator.BETWEEN,
          value: { type: 'absolute', from: '2026-09-17', to: '2026-09-17' },
        },
        // Strict bounds keep their meaning by the adjacent day (#9913).
        {
          field: 'createdAt',
          operator: FilterOperator.GTE,
          value: { type: 'absolute', from: '2026-09-02' },
        },
        {
          field: 'createdAt',
          operator: FilterOperator.LTE,
          value: { type: 'absolute', from: '2026-09-29' },
        },
        { field: 'amount', operator: FilterOperator.BETWEEN, value: [10, 200] },
        { field: 'amount', operator: FilterOperator.GT, value: 5 },
        { field: 'warehouse', operator: FilterOperator.CONTAINS, value: 'C' },
        {
          field: 'createdAt',
          operator: FilterOperator.BETWEEN,
          value: { type: 'preset', preset: 'thisMonth' },
        },
        {
          field: 'createdAt',
          operator: FilterOperator.BETWEEN,
          value: {
            type: 'relative',
            amount: 7,
            unit: 'day',
            direction: 'past',
          },
        },
        { field: 'q', operator: FilterOperator.SEARCH, value: 'hello' },
        { field: 'docId', operator: FilterOperator.ID, value: 'doc-1' },
        {
          field: 'docId',
          operator: FilterOperator.IDS,
          value: ['doc-1', 'doc-2'],
        },
        {
          field: 'deleted',
          operator: FilterOperator.DELETION,
          value: DeletionState.DELETED,
        },
        {
          field: 'lineItems',
          operator: FilterOperator.ELEMENT_MATCH,
          value: {
            op: FilterOperator.AND,
            children: [
              {
                field: 'shippedAt',
                operator: FilterOperator.GTE,
                value: { type: 'absolute', from: '2026-09-18' },
              },
            ],
          },
        },
      ]),
    });

    const minimalFields = FIELDS.filter(
      f =>
        f.kind !== 'deletion' && f.kind !== 'search' && f.kind !== 'documentId',
    );
    expect(
      normalizeFilterInput(
        {
          op: FilterOperator.AND,
          children: [
            {
              op: FilterOperator.OR,
              children: [
                {
                  field: 'createdAt',
                  operator: FilterOperator.GTE,
                  value: '2026-09-17',
                },
              ],
            },
            {
              field: 'otherDeleted',
              operator: FilterOperator.DELETION,
              value: DeletionState.ACTIVE,
            },
            {
              field: 'otherDeleted',
              operator: FilterOperator.DELETION,
              value: DeletionState.DELETED,
            },
            {
              field: 'lineItems',
              operator: FilterOperator.ELEMENT_MATCH,
              value: {
                op: FilterOperator.AND,
                children: [
                  {
                    field: 'shippedAt',
                    operator: FilterOperator.GTE,
                    value: '2026-09-18',
                  },
                ],
              },
            },
            { op: FilterOperator.EQ, field: 'warehouse', value: 'CN' },
            { op: 'unsupported-op', field: 'warehouse', value: 'X' },
            null,
          ],
        },
        minimalFields,
      ),
    ).toMatchObject({
      op: FilterOperator.AND,
      children: expect.arrayContaining([
        {
          field: 'otherDeleted',
          operator: FilterOperator.DELETION,
          value: DeletionState.DELETED,
        },
        { field: 'warehouse', operator: FilterOperator.EQ, value: 'CN' },
        { op: 'unsupported-op', field: 'warehouse', value: 'X' },
        null,
      ]),
    });

    expect(
      normalizeFilterInput(
        {
          op: FilterOperator.AND,
          children: [
            {
              field: 'wrongName',
              operator: FilterOperator.DELETION,
              value: DeletionState.DELETED,
            },
          ],
        },
        FIELDS,
      ),
    ).toEqual({
      op: FilterOperator.AND,
      children: [
        {
          field: 'deleted',
          operator: FilterOperator.DELETION,
          value: DeletionState.DELETED,
        },
      ],
    });

    expect(
      normalizeFilterInput(
        { op: FilterOperator.DELETION, state: DeletionState.ACTIVE },
        minimalFields,
      ),
    ).toEqual({ op: FilterOperator.AND, children: [] });
    expect(
      normalizeFilterInput(
        { op: FilterOperator.DELETION, state: DeletionState.DELETED },
        minimalFields,
      ),
    ).toEqual({
      op: FilterOperator.AND,
      children: [
        {
          field: 'deleted',
          operator: FilterOperator.DELETION,
          value: DeletionState.DELETED,
        },
      ],
    });

    const badLogical = { op: FilterOperator.AND, operands: 'not-array' };
    expect(normalizeFilterInput(badLogical, FIELDS)).toBe(badLogical);
    const badOperand = { op: FilterOperator.AND, operands: ['bad'] };
    expect(normalizeFilterInput(badOperand, FIELDS)).toBe(badOperand);
    const badChildOp = {
      op: FilterOperator.AND,
      operands: [{ op: 'unknown-xyz', field: 'warehouse' }],
    };
    expect(normalizeFilterInput(badChildOp, FIELDS)).toBe(badChildOp);
    const noSearchField = { op: FilterOperator.SEARCH, query: 'abc' };
    expect(normalizeFilterInput(noSearchField, minimalFields)).toBe(
      noSearchField,
    );
    const noMetaField = { op: FilterOperator.ID, value: '1' };
    expect(normalizeFilterInput(noMetaField, minimalFields)).toBe(noMetaField);
    const badElemMatch = {
      op: FilterOperator.ELEMENT_MATCH,
      field: 'lineItems',
      predicate: 'bad',
    };
    expect(normalizeFilterInput(badElemMatch, FIELDS)).toBe(badElemMatch);
    expect(
      normalizeFilterInput(
        {
          op: FilterOperator.EQ,
          field: 'customerId',
          value: { notAnId: true },
        },
        FIELDS,
      ),
    ).toEqual({
      op: FilterOperator.AND,
      children: [
        {
          field: 'customerId',
          operator: FilterOperator.EQ,
          value: { notAnId: true },
        },
      ],
    });
    expect(
      normalizeFilterInput(
        {
          op: FilterOperator.IN,
          field: 'customerId',
          values: [{ id: 'c1', label: 'C1' }],
        },
        FIELDS,
      ),
    ).toEqual({
      op: FilterOperator.AND,
      children: [
        {
          field: 'customerId',
          operator: FilterOperator.IN,
          value: [{ id: 'c1', label: 'C1' }],
        },
      ],
    });
    expect(
      normalizeFilterInput(
        {
          op: FilterOperator.IN,
          field: 'customerId',
          values: { items: [{ id: 'c1', label: 'C1' }] },
        },
        FIELDS,
      ),
    ).toEqual({
      op: FilterOperator.AND,
      children: [
        {
          field: 'customerId',
          operator: FilterOperator.IN,
          value: { items: [{ id: 'c1', label: 'C1' }] },
        },
      ],
    });
    expect(normalizeFilterInput('invalid-filter', FIELDS)).toBe(
      'invalid-filter',
    );
    expect(
      normalizeFilterInput(
        {
          op: FilterOperator.OR,
          operands: [
            { op: FilterOperator.EQ, field: 'warehouse', value: 'CN' },
            { op: FilterOperator.EQ, field: 'warehouse', value: 'US' },
          ],
        },
        FIELDS,
      ),
    ).toEqual({
      op: FilterOperator.OR,
      children: [
        { field: 'warehouse', operator: FilterOperator.EQ, value: 'CN' },
        { field: 'warehouse', operator: FilterOperator.EQ, value: 'US' },
      ],
    });
    expect(
      normalizeFilterInput(
        {
          op: FilterOperator.AND,
          operands: [{ op: FilterOperator.MATCH_ALL }],
        },
        FIELDS,
      ),
    ).toEqual({ op: FilterOperator.AND, children: [] });

    // Unknown field BETWEEN & non-field op
    expect(
      normalizeFilterInput(
        {
          op: FilterOperator.BETWEEN,
          field: 'unknownField',
          lowerBound: 1,
          upperBound: 2,
        },
        FIELDS,
      ),
    ).toEqual({
      op: FilterOperator.AND,
      children: [
        {
          field: 'unknownField',
          operator: FilterOperator.BETWEEN,
          value: [1, 2],
        },
      ],
    });

    expect(validationIssueHint('filter.value.expected-date')).toContain(
      '"type": "absolute"',
    );
    expect(validationIssueHint('filter.value.unparsable-date')).toContain(
      'ISO-8601',
    );
    expect(validationIssueHint('config.filter.invalid')).toContain(
      'FilterTree',
    );
    expect(validationIssueHint('config.filterMode.unknown')).toContain(
      '"simple"',
    );
    expect(validationIssueHint('config.refresh.missing')).toContain(
      '"interval": null',
    );
    expect(validationIssueHint('chart.family.missing')).toContain('cartesian');
    expect(validationIssueHint('chart.type.unknown')).toContain('chart.type');
    expect(validationIssueHint('filter.field.unknown')).toContain(
      'view_inspect',
    );
    expect(validationIssueHint('unknown.code')).toBeUndefined();

    // Direct normalizeQueryCondition coverage: recent-days (days/value/invalid), calendar ops, op-style FilterExpression, unknown shape
    expect(
      normalizeQueryCondition(
        {
          field: 'createdAt',
          operator: FilterOperator.RECENT_DAYS,
          days: 30,
        },
        FIELDS,
      ),
    ).toEqual([
      {
        field: 'createdAt',
        operator: FilterOperator.BETWEEN,
        value: { type: 'relative', amount: 30, unit: 'day', direction: 'past' },
      },
    ]);
    expect(
      normalizeQueryCondition(
        {
          field: 'createdAt',
          operator: FilterOperator.RECENT_DAYS,
          value: 14,
        },
        FIELDS,
      ),
    ).toEqual([
      {
        field: 'createdAt',
        operator: FilterOperator.BETWEEN,
        value: { type: 'relative', amount: 14, unit: 'day', direction: 'past' },
      },
    ]);
    expect(
      normalizeQueryCondition(
        {
          field: 'createdAt',
          operator: FilterOperator.RECENT_DAYS,
          value: 'bad',
        },
        FIELDS,
      ),
    ).toEqual([
      {
        field: 'createdAt',
        operator: FilterOperator.RECENT_DAYS,
        value: 'bad',
      },
    ]);
    expect(
      normalizeQueryCondition(
        {
          field: 'createdAt',
          operator: FilterOperator.PERIOD,
          unit: 'month',
          offset: 0,
        },
        FIELDS,
      ),
    ).toEqual([
      {
        field: 'createdAt',
        operator: FilterOperator.BETWEEN,
        value: { type: 'preset', preset: 'thisMonth' },
      },
    ]);
    expect(
      normalizeQueryCondition(
        { op: FilterOperator.RECENT_DAYS, field: 'createdAt', days: 30 },
        FIELDS,
      ),
    ).toEqual([
      {
        field: 'createdAt',
        operator: FilterOperator.BETWEEN,
        value: { type: 'relative', amount: 30, unit: 'day', direction: 'past' },
      },
    ]);
    // A condition that cannot be read is said so (null), never dropped.
    expect(
      normalizeQueryCondition({ op: 'unsupported-op', field: 'x' }, FIELDS),
    ).toBeNull();
    expect(normalizeQueryCondition({ invalid: true }, FIELDS)).toBeNull();
  });

  it('refuses ambiguous short numeric date text while keeping numeric epochs, second-precision fields, and ISO timestamps working', () => {
    const createdAtField = FIELDS.find(f => f.name === 'createdAt')!;
    const epochSecField = FIELDS.find(f => f.name === 'epochSec')!;

    for (const shortText of [
      '2026',
      '202609',
      '20260918',
      '0',
      '-2026',
      '12345',
    ]) {
      expect(coerceDateBound(shortText, createdAtField), shortText).toBeNull();
      expect(coerceDateBound(shortText, epochSecField), shortText).toBeNull();
      expect(
        coerceDateTimeValue(shortText, FilterOperator.GTE, createdAtField),
        shortText,
      ).toBe(shortText);
    }

    // Also refuse ambiguous 10-digit second-like text on a millisecond field, while keeping 10-digit text on second-precision fields.
    expect(coerceDateBound('1789603200', createdAtField)).toBeNull();
    expect(coerceDateBound('1789603200', epochSecField)).toBe(
      '2026-09-17T00:00:00.000Z',
    );
    expect(coerceDateBound('1789603200000', createdAtField)).toBe(
      '2026-09-17T00:00:00.000Z',
    );

    // Valid numeric epochs and ISO timestamps continue working.
    expect(coerceDateBound(0, createdAtField)).toBe('1970-01-01T00:00:00.000Z');
    expect(coerceDateBound(1789603200000, createdAtField)).toBe(
      '2026-09-17T00:00:00.000Z',
    );
    expect(coerceDateBound(1789603200, epochSecField)).toBe(
      '2026-09-17T00:00:00.000Z',
    );
    expect(coerceDateBound('2026-09-17', createdAtField)).toBe('2026-09-17');
    expect(coerceDateBound('2026-09-17T00:00:00Z', createdAtField)).toBe(
      '2026-09-17T00:00:00Z',
    );

    // Strict order expression on ambiguous short numeric text is refused rather than silently coerced,
    // while valid precision-appropriate epoch strings are accepted for both gt and lt.
    expect(
      normalizeQueryCondition(
        { op: FilterOperator.GT, field: 'createdAt', value: '2026' },
        FIELDS,
      ),
    ).toBeNull();
    expect(
      normalizeQueryCondition(
        { op: FilterOperator.LT, field: 'epochSec', value: '2026' },
        FIELDS,
      ),
    ).toBeNull();
    expect(
      normalizeQueryCondition(
        { op: FilterOperator.GT, field: 'epochSec', value: '12345678' },
        FIELDS,
      ),
    ).toBeNull();
    expect(
      normalizeQueryCondition(
        { op: FilterOperator.GT, field: 'createdAt', value: '1789603200' },
        FIELDS,
      ),
    ).toBeNull();
    expect(
      normalizeQueryCondition(
        { op: FilterOperator.GT, field: 'epochSec', value: '1789603200' },
        FIELDS,
      ),
    ).toEqual([
      {
        field: 'epochSec',
        operator: FilterOperator.GTE,
        value: { type: 'absolute', from: '2026-09-17T00:00:00.000Z' },
      },
    ]);
    expect(
      normalizeQueryCondition(
        { op: FilterOperator.LT, field: 'epochSec', value: '1789603200' },
        FIELDS,
      ),
    ).toEqual([
      {
        field: 'epochSec',
        operator: FilterOperator.LTE,
        value: { type: 'absolute', from: '2026-09-17T00:00:00.000Z' },
      },
    ]);
    expect(
      normalizeQueryCondition(
        { op: FilterOperator.GT, field: 'createdAt', value: '1789603200000' },
        FIELDS,
      ),
    ).toEqual([
      {
        field: 'createdAt',
        operator: FilterOperator.GTE,
        value: { type: 'absolute', from: '2026-09-17T00:00:00.000Z' },
      },
    ]);
    expect(
      normalizeQueryCondition(
        { op: FilterOperator.LT, field: 'createdAt', value: '1789603200000' },
        FIELDS,
      ),
    ).toEqual([
      {
        field: 'createdAt',
        operator: FilterOperator.LTE,
        value: { type: 'absolute', from: '2026-09-17T00:00:00.000Z' },
      },
    ]);
    expect(
      normalizeQueryCondition(
        { op: FilterOperator.GTE, field: 'createdAt', value: '2026' },
        FIELDS,
      ),
    ).toEqual([
      { field: 'createdAt', operator: FilterOperator.GTE, value: '2026' },
    ]);
    expect(
      normalizeQueryCondition(
        { op: FilterOperator.EQ, field: 'createdAt', value: '2026' },
        FIELDS,
      ),
    ).toEqual([
      { field: 'createdAt', operator: FilterOperator.EQ, value: '2026' },
    ]);
    expect(
      normalizeFilterInput(
        {
          op: FilterOperator.BETWEEN,
          field: 'createdAt',
          lowerBound: '2026',
          upperBound: '2027',
        },
        FIELDS,
      ),
    ).toEqual({
      op: FilterOperator.AND,
      children: [
        {
          field: 'createdAt',
          operator: FilterOperator.BETWEEN,
          value: ['2026', '2027'],
        },
      ],
    });
  });
});
