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
 * An absolute date range is refused as inverted only where it ends before
 * it starts in every zone it could be read in (#7902). The validator reads
 * each bound as the compiler does — a date alone on `to` is that day's last
 * millisecond — and, the runtime's zone not known to it, in every zone:
 * the zone the condition pins, or else both ends of the clock.
 */

import { FilterOperator } from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it } from 'vitest';
import type { FieldDefinition } from '../src/index.js';
import { dateTimeFieldKind } from '../src/filter/kinds/dateTime.js';
import { builtinFieldKindRegistry } from '../src/filter/kinds/index.js';
import { resolveDateTimeRange } from '../src/filter/time.js';
import type { DateTimeFilterValue } from '../src/filter/values.js';

const FIELD: FieldDefinition = {
  name: 'createdAt',
  label: 'Created',
  kind: 'datetime',
};

const codes = (value: DateTimeFilterValue) =>
  dateTimeFieldKind
    .validate({
      value,
      operator: FilterOperator.BETWEEN,
      field: FIELD,
      kinds: builtinFieldKindRegistry,
      path: [],
    })
    .map(found => found.code);

/** Zones across the clock, the ends among them. */
const ZONES = [
  'Etc/GMT+12',
  'America/Los_Angeles',
  'UTC',
  'Asia/Shanghai',
  'Pacific/Kiritimati',
];

/** Whether the compiler, in `zone`, sends a range that ends before it starts. */
const invertedIn = (value: DateTimeFilterValue, zone: string) => {
  try {
    const range = resolveDateTimeRange(value, new Date(0), zone);
    return (
      range.to !== undefined && Date.parse(range.to) < Date.parse(range.from!)
    );
  } catch {
    // A bound past what a `Date` holds: the compiler sends nothing there.
    return false;
  }
};

const absolute = (
  from: string,
  to: string,
  timeZone?: string,
): DateTimeFilterValue => ({
  type: 'absolute',
  from,
  to,
  ...(timeZone === undefined ? {} : { timeZone }),
});

interface Row {
  name: string;
  value: DateTimeFilterValue;
  expected: string[];
}

/** Each fails on `main`, which refused it as inverted. */
const ROWS: Row[] = [
  {
    name: 'a start with a time of day and a date-only end on the same day',
    value: absolute('2026-01-01T08:00', '2026-01-01'),
    expected: [],
  },
  {
    name: 'and the same with the condition’s own zone',
    value: absolute('2026-01-01T08:00', '2026-01-01', 'Asia/Shanghai'),
    expected: [],
  },
  {
    name: 'a wall-clock start beside a fixed end, inverted in some zones only',
    value: absolute('2026-01-01T08:00', '2025-12-31T20:00Z'),
    expected: [],
  },
  {
    name: 'and the same pinned to a zone that reads it as a range',
    value: absolute(
      '2026-01-01T08:00',
      '2025-12-31T20:00Z',
      'Pacific/Kiritimati',
    ),
    expected: [],
  },
  {
    name: 'an unknown zone is said before the range is read in it',
    value: absolute('2026-02-01', '2026-01-01', 'Mars/Olympus'),
    expected: ['filter.value.unknown-time-zone'],
  },
];

/** What holds beside them: what stays refused, and what is a range. */
const GUARDS: Row[] = [
  {
    name: 'a fixed start before a wall-clock end, a range everywhere',
    value: absolute('2026-01-01T00:00Z', '2026-01-01T08:00'),
    expected: [],
  },
  {
    name: 'a fixed start a wall-clock end passes only far east',
    value: absolute('2026-01-01T20:00Z', '2026-01-01T08:00'),
    expected: [],
  },
  {
    name: 'a fixed start a wall-clock end passes in every zone',
    value: absolute('2026-01-02T09:00Z', '2026-01-01T08:00'),
    expected: ['filter.value.inverted-range'],
  },
  {
    name: 'a wall-clock start only fourteen hours east reads as a range',
    value: absolute('2026-01-01T08:00', '2025-12-31T18:30Z'),
    expected: [],
  },
  {
    name: 'one instant, both bounds alike',
    value: absolute('2026-01-01T08:00', '2026-01-01T08:00'),
    expected: [],
  },
  {
    name: 'an open end, after a start later than any now',
    value: { type: 'absolute', from: '2999-01-01T08:00' },
    expected: [],
  },
  {
    name: 'an end at the last instant a Date holds, which no clock end can move',
    value: absolute('2026-01-01', '+275760-09-12T15:00'),
    expected: [],
  },
  {
    name: 'a range a spring-forward gap inverts, in some zones only',
    value: absolute('2026-03-08T02:30', '2026-03-08T03:15'),
    expected: [],
  },
  {
    name: 'and the same pinned to a zone whose gap inverts it',
    value: absolute('2026-03-08T02:30', '2026-03-08T03:15', 'America/New_York'),
    expected: ['filter.value.inverted-range'],
  },
  {
    name: 'two days the wrong way round',
    value: absolute('2026-02-01', '2026-01-01'),
    expected: ['filter.value.inverted-range'],
  },
  {
    name: 'a time of day after a date-only end, the day after',
    value: absolute('2026-01-02T08:00', '2026-01-01'),
    expected: ['filter.value.inverted-range'],
  },
  {
    name: 'a range some zones invert, pinned to one that does',
    value: absolute('2026-01-01T08:00', '2025-12-31T20:00Z', 'UTC'),
    expected: ['filter.value.inverted-range'],
  },
  {
    name: 'two fixed instants the wrong way round',
    value: absolute('2026-01-01T08:00Z', '2026-01-01T07:00+00:00'),
    expected: ['filter.value.inverted-range'],
  },
];

describe('an absolute range refused as inverted only where every zone inverts it (#7902)', () => {
  it.each(ROWS.map(row => [row.name, row] as const))('%s', (_name, row) => {
    expect(codes(row.value)).toEqual(row.expected);
  });

  it.each(GUARDS.map(row => [row.name, row] as const))(
    'still: %s',
    (_name, row) => {
      expect(codes(row.value)).toEqual(row.expected);
    },
  );

  it('agrees with what the compiler sends: refused where every zone inverts it, kept where one does not', () => {
    for (const row of [...ROWS, ...GUARDS]) {
      const value = row.value;
      if (
        value.type !== 'absolute' ||
        value.to === undefined ||
        row.expected[0] === 'filter.value.unknown-time-zone'
      )
        continue;
      const zones = value.timeZone === undefined ? ZONES : [value.timeZone];
      const refused = codes(value).includes('filter.value.inverted-range');
      expect([row.name, zones.every(zone => invertedIn(value, zone))]).toEqual([
        row.name,
        refused,
      ]);
    }
  });
});
