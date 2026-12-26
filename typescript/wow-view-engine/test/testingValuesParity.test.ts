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
  AggregationExpressionOperator,
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  FilterOperator,
  SortDirection,
  type AggregationMetric,
  type AggregationQuery,
} from '@ahoo-wang/wow-client/dsl';
import {
  exactDecimalAverage,
  exactDecimalBucket,
  settleExact,
} from '../src/model/values.js';
import { metricOf } from '../src/testing/metrics.js';
import {
  compareCodePoints,
  compareValues,
  exactHeldNumber,
  isExactNumberColumn,
  orderValueOf,
  sortKeyOf,
  tieOrder,
  valuesAt,
} from '../src/testing/values.js';
import { memoryRecords } from './fixtures/wowTck.js';

describe('testing value traversal, ordering, and exact-number helpers (#10459)', () => {
  it('descends through arrays by numeric index and object elements while skipping primitives and nulls', () => {
    const doc = {
      items: [
        null,
        42,
        ['nested'],
        { sku: 'a', qty: 1 },
        { other: true },
        { sku: 'b', qty: 2 },
      ],
      leaf: null,
      scalar: 7,
    };

    expect(valuesAt(doc, 'items.3.sku')).toEqual(['a']);
    expect(valuesAt(doc, 'items.sku')).toEqual(['a', 'b']);
    expect(valuesAt(doc, 'items.99.sku')).toEqual([]);
    expect(valuesAt(doc, 'leaf.nested')).toEqual([]);
    expect(valuesAt(doc, 'scalar.nested')).toEqual([]);
  });

  it('extracts order values across null, exact numbers, non-finite numbers, ISO dates, plain text, booleans, and objects', () => {
    expect(orderValueOf({ a: null }, 'a')).toBeNull();
    expect(orderValueOf({}, 'a')).toBeNull();
    expect(orderValueOf({ a: Number.NaN }, 'a')).toBeNull();
    expect(orderValueOf({ a: Number.POSITIVE_INFINITY }, 'a')).toBeNull();
    expect(orderValueOf({ a: 42 }, 'a')).toBe(42);
    expect(orderValueOf({ a: '9007199254740993' }, 'a', true)).toBe(
      '9007199254740993',
    );
    expect(orderValueOf({ a: 'plain' }, 'a', true)).toBe('plain');
    expect(orderValueOf({ a: '2026-01-02T03:04:05Z' }, 'a')).toBe(
      Date.parse('2026-01-02T03:04:05Z'),
    );
    expect(orderValueOf({ a: '2026-01-02Tnot-a-time' }, 'a')).toBe(
      '2026-01-02Tnot-a-time',
    );
    expect(orderValueOf({ a: true }, 'a')).toBe(true);
    expect(orderValueOf({ a: false }, 'a')).toBe(false);
    expect(orderValueOf({ a: { nested: 1 } }, 'a')).toBeNull();
  });

  it('identifies exact-held numbers and exact-number columns across scalars and arrays', () => {
    expect(exactHeldNumber(Number.NaN)).toBeNull();
    expect(exactHeldNumber(Number.POSITIVE_INFINITY)).toBeNull();
    expect(exactHeldNumber(12)).toBe(12);
    expect(exactHeldNumber('10')).toBeNull();
    expect(exactHeldNumber('10.5')).toBeNull();
    expect(exactHeldNumber('0.1234567890123456789')).toBe(
      '0.1234567890123456789',
    );
    expect(exactHeldNumber('9007199254740993')).toBe('9007199254740993');

    expect(
      isExactNumberColumn([['9007199254740993', null], undefined, 1]),
    ).toBe(true);
    expect(isExactNumberColumn([['9007199254740993', '1001']])).toBe(false);
    expect(isExactNumberColumn([null, undefined, 5])).toBe(false);
  });

  it('orders BSON types, booleans, arrays, objects, and code points consistently', () => {
    expect(compareValues(null, undefined)).toBe(0);
    expect(compareValues(null, 1)).toBeLessThan(0);
    expect(compareValues(1, '1')).toBeLessThan(0);
    expect(compareValues('z', { a: 1 })).toBeLessThan(0);
    expect(compareValues({ a: 1 }, [1])).toBeLessThan(0);
    expect(compareValues([1], false)).toBeLessThan(0);

    expect(compareValues(false, true)).toBeLessThan(0);
    expect(compareValues(true, true)).toBe(0);
    expect(compareValues(true, false)).toBeGreaterThan(0);

    expect(compareValues([1, 2], [1, 3])).toBeLessThan(0);
    expect(compareValues([1], [1, 2])).toBeLessThan(0);
    expect(compareValues([1, 2], [1, 2])).toBe(0);

    expect(compareValues({ a: 1 }, { b: 1 })).toBeLessThan(0);
    expect(compareValues({ a: 1 }, { a: 2 })).toBeLessThan(0);
    expect(compareValues({ a: 1 }, { a: 1, b: 2 })).toBeLessThan(0);
    expect(compareValues({ a: 1 }, { a: 1 })).toBe(0);

    // Supplemental plane (surrogate pair) sorts after BMP U+E000..U+FFFF.
    expect(compareCodePoints('\uE000', '\u{10000}')).toBeLessThan(0);
  });

  it('handles non-string key fields in tieOrder and multi-element sortKeyOf cleanly', () => {
    const first = { aggregateId: 1, tenantId: null, version: 1 };
    const second = { aggregateId: 2, tenantId: null, version: 1 };
    const rootOf = new Map();
    expect(tieOrder(first, second, rootOf)).toBeLessThan(0);
    expect(tieOrder(first, first, rootOf)).toBe(0);

    expect(sortKeyOf({ tags: [3, 1, 2] }, 'tags', true)).toBe(1);
    expect(sortKeyOf({ tags: [1, 3, 2] }, 'tags', false)).toBe(3);
    expect(sortKeyOf({ tags: [3, null, 1] }, 'tags', true)).toBeNull();
    expect(sortKeyOf({ tags: [null] }, 'tags', false)).toBeNull();
  });
});

describe('exact decimal average, bucket, and settleExact edge cases (#10459)', () => {
  it('handles empty, invalid, zero, negative, and repeating rounding in exactDecimalAverage', () => {
    expect(exactDecimalAverage([])).toBeNull();
    expect(exactDecimalAverage([Number.NaN])).toBeNull();
    expect(exactDecimalAverage([0, 0])).toBe('0');
    expect(exactDecimalAverage([1, 2])).toBe('1.5');
    expect(exactDecimalAverage([-1, -2])).toBe('-1.5');
    // Remainder above half rounds up (half-to-even rounding).
    expect(exactDecimalAverage([2, 0, 0])).toBe(`0.${'6'.repeat(33)}7`);
    // Remainder below half rounds down.
    expect(exactDecimalAverage([1, 0, 0])).toBe(`0.${'3'.repeat(34)}`);

    expect(settleExact(null)).toBeNull();
    expect(settleExact('1.5')).toBe(1.5);
    expect(settleExact('9007199254740993')).toBe('9007199254740993');
    expect(settleExact('not-a-number' as `${number}`)).toBeNull();
  });

  it('handles invalid intervals, zero, negative floors, small decimals, and overflow in exactDecimalBucket', () => {
    expect(exactDecimalBucket(10, 0)).toBeNull();
    expect(exactDecimalBucket(10, -5)).toBeNull();
    expect(exactDecimalBucket(10, Number.NaN)).toBeNull();
    expect(exactDecimalBucket('bad' as `${number}`, 10)).toBeNull();
    expect(exactDecimalBucket(0, 10)).toBe('0');
    expect(exactDecimalBucket(-1, 10)).toBe('-10');
    expect(exactDecimalBucket(-10, 10)).toBe('-10');
    expect(exactDecimalBucket('0.005', 0.002)).toBe('0.004');
    // Current memorySource Double-range limit (Kotlin preserves arbitrary-precision buckets like 1e400).
    expect(exactDecimalBucket('1e309' as `${number}`, 1)).toBeNull();
  });
});

describe('memory source filter, metric, expression histogram, and tie-sort branches (#10459)', () => {
  it('evaluates non-numeric comparison and BETWEEN fallbacks and equal-key sorting', async () => {
    const source = memoryRecords([
      {
        aggregateId: 'a',
        tenantId: 't1',
        version: 1,
        state: { flag: true, rank: 1 },
      },
      {
        aggregateId: 'b',
        tenantId: 't1',
        version: 1,
        state: { flag: false, rank: 1 },
      },
    ]);

    const gtFalse = await source.paged({
      filter: {
        op: FilterOperator.GT,
        field: 'state.flag',
        value: false,
      },
      sort: [{ field: 'state.rank', direction: SortDirection.ASC }],
    });
    expect(gtFalse.list.map(r => r.aggregateId)).toEqual(['a']);

    const betweenBool = await source.paged({
      filter: {
        op: FilterOperator.BETWEEN,
        field: 'state.flag',
        lowerBound: false,
        upperBound: true,
      },
      sort: [{ field: 'state.rank', direction: SortDirection.ASC }],
    });
    expect(betweenBool.list.map(r => r.aggregateId)).toEqual(['a', 'b']);
  });

  it('evaluates expression histograms (including zero, null, and overflow) and metric error/overflow paths', async () => {
    const source = memoryRecords([
      {
        aggregateId: 'z',
        tenantId: 't1',
        version: 1,
        state: { a: 0, b: 0 },
      },
      {
        aggregateId: 'n',
        tenantId: 't1',
        version: 1,
        state: { a: null, b: 1 },
      },
      {
        aggregateId: 'negOverflow',
        tenantId: 't1',
        version: 1,
        state: { a: -1.1e308, b: 0 },
      },
    ]);

    const query: AggregationQuery = {
      groupBy: [
        {
          type: AggregationGroupType.HISTOGRAM,
          alias: 'bucket',
          interval: 1e308,
          expression: {
            type: AggregationExpressionType.BINARY,
            operator: AggregationExpressionOperator.ADD,
            left: { type: AggregationExpressionType.FIELD, field: 'state.a' },
            right: { type: AggregationExpressionType.FIELD, field: 'state.b' },
          },
        },
      ],
      metrics: [
        {
          type: AggregationMetricType.COUNT,
          alias: 'rows',
        },
        {
          type: AggregationMetricType.NUMERIC,
          function: AggregationFunction.SUM,
          alias: 'sumExpr',
          expression: {
            type: AggregationExpressionType.BINARY,
            operator: AggregationExpressionOperator.ADD,
            left: { type: AggregationExpressionType.FIELD, field: 'state.a' },
            right: { type: AggregationExpressionType.FIELD, field: 'state.b' },
          },
        },
      ],
    };

    const result = await source.aggregate(query);
    // `n` yields null from evaluated(); `negOverflow` overflows floor(-1.1e308 / 1e308) * 1e308 to -Infinity -> null.
    expect(result.rows).toHaveLength(2);
    expect(result.rows).toEqual(
      expect.arrayContaining([
        { bucket: 0, rows: 1, sumExpr: 0 },
        { bucket: null, rows: 2, sumExpr: -1.1e308 },
      ]),
    );

    const units = [{ a: 1 }];
    const rootOf = new Map();
    // Pre-existing memorySource behavior: non-finite numeric expression sums settle to null
    // (diverges from Kotlin's InMemoryAggregation.numeric, which rejects non-finite sums).
    expect(
      metricOf(
        {
          type: AggregationMetricType.NUMERIC,
          function: AggregationFunction.SUM,
          alias: 'overflowSum',
          expression: {
            type: AggregationExpressionType.BINARY,
            operator: AggregationExpressionOperator.ADD,
            left: { type: AggregationExpressionType.FIELD, field: 'a' },
            right: { type: AggregationExpressionType.CONSTANT, value: 0 },
          },
        },
        [{ a: 1e308 }, { a: 1e308 }],
        rootOf,
      ),
    ).toBeNull();

    expect(() =>
      metricOf(
        {
          type: 'unknown' as AggregationMetricType,
          alias: 'badMetric',
        } as unknown as AggregationMetric,
        units,
        rootOf,
      ),
    ).toThrow('The memory source does not compute badMetric.');

    expect(() =>
      metricOf(
        {
          type: AggregationMetricType.NUMERIC,
          function: 'unknownFn' as AggregationFunction,
          alias: 'badFn',
          expression: { type: AggregationExpressionType.FIELD, field: 'a' },
        },
        units,
        rootOf,
      ),
    ).toThrow('The memory source does not compute unknownFn.');
  });
});
