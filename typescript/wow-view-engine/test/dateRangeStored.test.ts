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
 * An absolute date range is refused as inverted only where the bounds the
 * compiler sends end before they start, in every zone it could be read in
 * (#7987). A field of days is sent the day each bound falls on, and a
 * field kept in epoch seconds the second: two bounds inside one day, or one
 * second, are one stretch there, however their instants are ordered.
 */

import { FilterOperator, TimeUnit } from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it } from 'vitest';
import {
  builtinFieldKindRegistry,
  compileFilter,
} from '../src/filter/index.js';
import type { DateTimeFilterValue } from '../src/filter/values.js';
import type { FieldDefinition } from '../src/model/index.js';

const DAYS: FieldDefinition = {
  name: 'dueDate',
  label: 'Due date',
  kind: 'date',
  temporal: { type: 'date' },
};

const SECONDS: FieldDefinition = {
  name: 'eventTime',
  label: 'Event time',
  kind: 'datetime',
  temporal: { type: 'epoch', timeUnit: TimeUnit.SECONDS },
};

const MILLISECONDS: FieldDefinition = {
  name: 'createdAt',
  label: 'Created',
  kind: 'datetime',
};

/** A datetime field the store keeps as dates: sent the instant itself. */
const DATETIME_OF_DAYS: FieldDefinition = {
  name: 'bookedAt',
  label: 'Booked at',
  kind: 'datetime',
  temporal: { type: 'date' },
};

const codes = (field: FieldDefinition, value: DateTimeFilterValue) =>
  builtinFieldKindRegistry
    .get(field.kind)!
    .validate({
      value,
      operator: FilterOperator.BETWEEN,
      field,
      kinds: builtinFieldKindRegistry,
      path: [],
    })
    .map(found => found.code);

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

const INVERTED = ['filter.value.inverted-range'];

interface Row {
  name: string;
  field: FieldDefinition;
  value: DateTimeFilterValue;
  expected: string[];
}

/** Each fails on `main`, which compared the instants and refused it. */
const ROWS: Row[] = [
  {
    name: 'a field of days, two times of one day the wrong way round',
    field: DAYS,
    value: absolute('2026-01-01T08:00', '2026-01-01T07:00'),
    expected: [],
  },
  {
    name: 'a field of days, two instants of one day in the pinned zone',
    field: DAYS,
    // 11:00 and 10:00 on the 1st in Shanghai.
    value: absolute('2026-01-01T03:00Z', '2026-01-01T02:00Z', 'Asia/Shanghai'),
    expected: [],
  },
  {
    name: 'a field of days, two fixed instants one day at UTC though not at either clock end',
    field: DAYS,
    value: absolute('2026-01-01T13:00Z', '2026-01-01T09:00Z'),
    expected: [],
  },
  {
    name: 'a field of days, two fixed instants one day only five and four hours west of UTC',
    field: DAYS,
    value: absolute('2026-01-02T03:30Z', '2026-01-01T05:00Z'),
    expected: [],
  },
  {
    name: 'a field of days, two fixed instants one day only in zones half an hour off',
    field: DAYS,
    // The 2nd from 00:15 to 23:30 in Kolkata; two days at every whole hour.
    value: absolute('2026-01-02T18:00Z', '2026-01-01T18:45Z'),
    expected: [],
  },
  {
    name: 'a field of epoch seconds, two instants of one second',
    field: SECONDS,
    value: absolute('2026-01-01T08:00:00.500Z', '2026-01-01T08:00:00.200Z'),
    expected: [],
  },
  {
    name: 'a field of epoch seconds, two wall-clock instants of one second',
    field: SECONDS,
    value: absolute('2026-01-01T08:00:00.900', '2026-01-01T08:00:00.000'),
    expected: [],
  },
];

/** What holds beside them: refused as before, or a range as before. */
const GUARDS: Row[] = [
  {
    name: 'a field of days, a day the wrong way round',
    field: DAYS,
    value: absolute('2026-01-02T00:00', '2026-01-01T23:59'),
    expected: INVERTED,
  },
  {
    name: 'a field of days, a day the wrong way round in the pinned zone',
    field: DAYS,
    // The 2nd at 00:30 and the 1st at 23:30 in Shanghai.
    value: absolute('2026-01-01T16:30Z', '2026-01-01T15:30Z', 'Asia/Shanghai'),
    expected: INVERTED,
  },
  {
    name: 'a field of days, two fixed instants a whole day apart',
    field: DAYS,
    value: absolute('2026-01-02T09:00Z', '2026-01-01T09:00Z'),
    expected: INVERTED,
  },
  {
    name: 'a field of days, a range',
    field: DAYS,
    value: absolute('2026-01-01T07:00', '2026-01-01T08:00'),
    expected: [],
  },
  {
    name: 'a field of epoch seconds, the second before',
    field: SECONDS,
    value: absolute('2026-01-01T08:00:01.100Z', '2026-01-01T08:00:00.900Z'),
    expected: INVERTED,
  },
  {
    name: 'a field of epoch milliseconds, two instants of one second',
    field: MILLISECONDS,
    value: absolute('2026-01-01T08:00:00.500Z', '2026-01-01T08:00:00.200Z'),
    expected: INVERTED,
  },
  {
    name: 'a datetime field kept as dates, sent the instants themselves',
    field: DATETIME_OF_DAYS,
    value: absolute('2026-01-01T08:00', '2026-01-01T07:00'),
    expected: INVERTED,
  },
];

/** Whole-hour zones across the clock, ends included, and a few others. */
const ZONES = [
  ...Array.from({ length: 27 }, (_, index) => {
    const hours = index - 12;
    // The `Etc/` names count the other way round.
    return hours === 0
      ? 'UTC'
      : `Etc/GMT${hours < 0 ? '+' : '-'}${Math.abs(hours)}`;
  }),
  'America/Los_Angeles',
  'America/New_York',
  'Asia/Shanghai',
  'Asia/Kolkata',
  'Asia/Kathmandu',
  'Pacific/Chatham',
];

/** Whether the compiler, in `zone`, sends bounds that end before they start. */
function sentInvertedIn(
  field: FieldDefinition,
  value: DateTimeFilterValue,
  timeZone: string,
): boolean {
  const sent = compileFilter(
    [field],
    {
      op: 'and',
      children: [
        {
          field: field.name,
          operator: FilterOperator.BETWEEN,
          value: value as never,
        },
      ],
    },
    builtinFieldKindRegistry,
    { now: new Date(0), timeZone },
  ) as { lowerBound: string | number; upperBound: string | number };
  return sent.upperBound < sent.lowerBound;
}

describe('an absolute range compared as the field stores it (#7987)', () => {
  it.each(ROWS.map(row => [row.name, row] as const))('%s', (_name, row) => {
    expect(codes(row.field, row.value)).toEqual(row.expected);
  });

  it.each(GUARDS.map(row => [row.name, row] as const))(
    'still: %s',
    (_name, row) => {
      expect(codes(row.field, row.value)).toEqual(row.expected);
    },
  );

  it('refuses exactly what every zone sends the wrong way round', () => {
    for (const row of [...ROWS, ...GUARDS]) {
      const value = row.value;
      if (value.type !== 'absolute') continue;
      const zones = value.timeZone === undefined ? ZONES : [value.timeZone];
      const refused = codes(row.field, value).includes(INVERTED[0]!);
      expect([
        row.name,
        zones.every(zone => sentInvertedIn(row.field, value, zone)),
      ]).toEqual([row.name, refused]);
    }
  });
});
