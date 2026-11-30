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
  rangeSpan,
  recommendDateUnit,
  resultSpan,
} from '../src/analysis/index.js';
import type {
  AggregationDateUnitName,
  FilterTree,
} from '../src/model/index.js';
import {
  AggregationDateUnit,
  AggregationGroupType,
  ComparisonOperator,
  FilterOperator,
} from '@ahoo-wang/wow-client/dsl';

const DAY = 86_400_000;
const ALL: AggregationDateUnitName[] = [
  AggregationDateUnit.SECOND,
  AggregationDateUnit.MINUTE,
  AggregationDateUnit.HOUR,
  AggregationDateUnit.DAY,
  AggregationDateUnit.WEEK,
  AggregationDateUnit.MONTH,
  AggregationDateUnit.QUARTER,
  AggregationDateUnit.YEAR,
];
const now = new Date('2026-09-22T10:00:00Z');
const zone = 'Asia/Shanghai';

describe('recommendDateUnit', () => {
  it('picks the coarsest offered unit that still gives a handful of buckets', () => {
    // A year: months (12), not quarters (4).
    expect(recommendDateUnit(365 * DAY, ALL)).toBe(AggregationDateUnit.MONTH);
    // Two months: weeks (8), not months (2).
    expect(recommendDateUnit(60 * DAY, ALL)).toBe(AggregationDateUnit.WEEK);
    // A week: days.
    expect(recommendDateUnit(7 * DAY, ALL)).toBe(AggregationDateUnit.DAY);
    // A morning: minutes would be hundreds; hours are three, too few, so
    // it falls to minutes — the coarsest that still clears the bar.
    expect(recommendDateUnit(3 * 3_600_000, ALL)).toBe(
      AggregationDateUnit.MINUTE,
    );
    // Ten years: years.
    expect(recommendDateUnit(3650 * DAY, ALL)).toBe(AggregationDateUnit.YEAR);
  });

  it('stays within what the field offers', () => {
    expect(
      recommendDateUnit(365 * DAY, [
        AggregationDateUnit.DAY,
        AggregationDateUnit.MONTH,
      ]),
    ).toBe(AggregationDateUnit.MONTH);
    // Four quarters are too few buckets, so a year offered days or quarters
    // is cut by the day.
    expect(
      recommendDateUnit(365 * DAY, [
        AggregationDateUnit.DAY,
        AggregationDateUnit.QUARTER,
      ]),
    ).toBe(AggregationDateUnit.DAY);
    expect(
      recommendDateUnit(365 * DAY, [
        AggregationDateUnit.HOUR,
        AggregationDateUnit.DAY,
      ]),
    ).toBe(AggregationDateUnit.DAY);
    // Nothing offered cuts the span into enough buckets: the finest one.
    expect(
      recommendDateUnit(2 * DAY, [
        AggregationDateUnit.MONTH,
        AggregationDateUnit.YEAR,
      ]),
    ).toBe(AggregationDateUnit.MONTH);
  });

  it('starts at the first offered unit when there is no span to read', () => {
    expect(
      recommendDateUnit(null, [
        AggregationDateUnit.MONTH,
        AggregationDateUnit.DAY,
      ]),
    ).toBe(AggregationDateUnit.MONTH);
    expect(recommendDateUnit(0, [AggregationDateUnit.DAY])).toBe(
      AggregationDateUnit.DAY,
    );
    expect(recommendDateUnit(365 * DAY, [])).toBe(AggregationDateUnit.DAY);
  });
});

describe('rangeSpan', () => {
  const tree = (children: FilterTree['children']): FilterTree => ({
    op: 'and',
    children,
  });

  it('reads a between as its two ends, on the zone’s clock', () => {
    const span = rangeSpan(
      tree([
        {
          field: 'createdAt',
          operator: FilterOperator.BETWEEN,
          value: { type: 'absolute', from: '2026-01-01', to: '2026-01-31' },
        },
      ]),
      'createdAt',
      now,
      zone,
    );
    // The last day is read at its end, so the window is 31 whole days.
    expect(span).toBeCloseTo(31 * DAY, -3);
  });

  it('runs a lower bound to now, and reads no span from an upper bound alone', () => {
    const since = rangeSpan(
      tree([
        {
          field: 'createdAt',
          operator: FilterOperator.GTE,
          value: { type: 'absolute', from: '2026-09-15' },
        },
      ]),
      'createdAt',
      now,
      zone,
    );
    expect(since).toBeGreaterThan(6 * DAY);
    expect(since).toBeLessThan(8 * DAY);
    expect(
      rangeSpan(
        tree([
          {
            field: 'createdAt',
            operator: FilterOperator.LTE,
            value: { type: 'absolute', from: '2026-09-15' },
          },
        ]),
        'createdAt',
        now,
        zone,
      ),
    ).toBeNull();
  });

  it('narrows by every anded condition on the field and ignores the rest', () => {
    const span = rangeSpan(
      tree([
        {
          field: 'createdAt',
          operator: FilterOperator.GTE,
          value: { type: 'absolute', from: '2026-01-01' },
        },
        {
          field: 'createdAt',
          operator: FilterOperator.LT,
          value: { type: 'absolute', from: '2026-03-01' },
        },
        // Another field, and a relative window on this one under an OR:
        // neither is a bound.
        {
          field: 'shippedAt',
          operator: FilterOperator.GTE,
          value: { type: 'absolute', from: '2025-01-01' },
        },
        {
          op: 'or',
          children: [
            {
              field: 'createdAt',
              operator: FilterOperator.GTE,
              value: { type: 'relative', amount: 1, unit: 'day' },
            },
          ],
        },
      ]),
      'createdAt',
      now,
      zone,
    );
    expect(span).toBeCloseTo(59 * DAY, -3);
  });

  it('resolves a relative window against now', () => {
    const span = rangeSpan(
      tree([
        {
          field: 'createdAt',
          operator: FilterOperator.BETWEEN,
          value: { type: 'relative', amount: 30, unit: 'day' },
        },
      ]),
      'createdAt',
      now,
      zone,
    );
    expect(span).toBeCloseTo(30 * DAY, -3);
    expect(recommendDateUnit(span, ALL)).toBe(AggregationDateUnit.DAY);
  });

  it('reads a strict lower bound from the far end of the day it names', () => {
    // "After the 15th" starts where the 15th ends; "on or after the 15th"
    // takes the day whole, so the two differ by exactly that day. Neither
    // operator is one the built-in date editor offers — an injected scope
    // filter or a host's own kind writes them — but a span read off the
    // applied range has to count them all the same.
    const after = (
      operator: typeof FilterOperator.GT | typeof FilterOperator.GTE,
    ) =>
      rangeSpan(
        tree([
          {
            field: 'createdAt',
            operator,
            value: { type: 'absolute', from: '2026-09-15' },
          },
        ]),
        'createdAt',
        now,
        zone,
      );
    expect(after(ComparisonOperator.GT)).toBeGreaterThan(0);
    expect(
      after(ComparisonOperator.GTE)! - after(ComparisonOperator.GT)!,
    ).toBeCloseTo(DAY, -3);
  });

  it('reads nothing from a date condition that pins neither end', () => {
    // An equality on a date is a condition, not a window: it says which
    // records are in, and nothing about where the range starts or stops.
    // Taken for a bound it would read as a span of zero — a granularity
    // recommendation off a window nobody drew.
    expect(
      rangeSpan(
        tree([
          {
            field: 'createdAt',
            operator: FilterOperator.EQ,
            value: { type: 'absolute', from: '2026-09-15' },
          },
        ]),
        'createdAt',
        now,
        zone,
      ),
    ).toBeNull();
  });

  it('reads nothing from a range with no condition on the field', () => {
    expect(rangeSpan(tree([]), 'createdAt', now, zone)).toBeNull();
    expect(
      rangeSpan(
        tree([
          { field: 'createdAt', operator: FilterOperator.IS_NULL, value: null },
        ]),
        'createdAt',
        now,
        zone,
      ),
    ).toBeNull();
  });
});

describe('resultSpan', () => {
  const groups = [
    {
      type: AggregationGroupType.DATE_HISTOGRAM,
      field: 'createdAt',
      alias: 'm',
      unit: AggregationDateUnit.MONTH,
    },
  ] as const;

  it('spans from the first bucket’s start to the last bucket’s end', () => {
    const span = resultSpan(
      [
        { m: '2026-03-01T00:00:00+08:00', n: 1 },
        { m: '2026-01-01T00:00:00+08:00', n: 2 },
        { m: '2026-05-01T00:00:00+08:00', n: 3 },
      ],
      groups,
      'createdAt',
      zone,
    );
    // January through May: five months.
    expect(span).toBeCloseTo(151 * DAY, -3);
    expect(recommendDateUnit(span, ALL)).toBe(AggregationDateUnit.WEEK);
  });

  it('reads nothing without a time dimension on the field, or without rows', () => {
    expect(resultSpan([], groups, 'createdAt', zone)).toBeNull();
    expect(
      resultSpan([{ m: '2026-01-01', n: 1 }], groups, 'shippedAt', zone),
    ).toBeNull();
    expect(
      resultSpan(
        [{ wh: 'CN', n: 1 }],
        [{ type: AggregationGroupType.TERMS, field: 'createdAt', alias: 'wh' }],
        'createdAt',
        zone,
      ),
    ).toBeNull();
  });
});
