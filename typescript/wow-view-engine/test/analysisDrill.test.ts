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
  bucketRange,
  drillFilter,
  drillGroups,
  focusOn,
  groupFor,
  narrowsTo,
  splitBy,
} from '../src/analysis/index.js';
import { drillConditions } from './fixtures/drill.js';
import { bucketStart } from '../src/analysis/buckets.js';
import {
  builtinFieldKindRegistry,
  describeFilter,
  stringFieldKind,
  validateFilter,
  withFieldKinds,
  type FieldKind,
} from '../src/filter/index.js';
import type {
  AggregationDateUnitName,
  AnalysisGroup,
  AggregationGroupTypeName,
  FieldDefinition,
  FilterLeaf,
  FilterNode,
  FilterTree,
} from '../src/model/index.js';
import { analysisConfig } from './fixtures.js';
import {
  AggregationDateUnit,
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  FilterOperator,
  SortDirection,
} from '@ahoo-wang/wow-client/dsl';

const SHANGHAI = 'Asia/Shanghai';
const NEW_YORK = 'America/New_York';
/**
 * Santiago's clocks go from 00:00 straight to 01:00 on 7 September 2025, so
 * that day has no midnight: Wow's day bucket of it starts at the first
 * instant it has, 01:00 -03:00 (`DateBuckets`: "a midnight a transition
 * skips begins at the transition").
 */
const SANTIAGO = 'America/Santiago';
/** 6 September 2025, 00:00 -04:00. */
const SANTIAGO_SEP_6 = Date.parse('2025-09-06T04:00:00.000Z');
/** 7 September 2025, 01:00 -03:00: the first instant of the day. */
const SANTIAGO_SEP_7 = Date.parse('2025-09-07T04:00:00.000Z');

/** Midnight of a wall-clock day in a zone, as an epoch instant. */
function midnight(day: string, timeZone: string): number {
  const utc = Date.parse(`${day}T00:00:00Z`);
  // The zone's offset at that moment, read the way the kernel reads it.
  const parts = new Intl.DateTimeFormat('en-US', {
    timeZone,
    hourCycle: 'h23',
    hour: '2-digit',
    minute: '2-digit',
  }).formatToParts(new Date(utc));
  const hour = Number(parts.find(part => part.type === 'hour')?.value);
  const minute = Number(parts.find(part => part.type === 'minute')?.value);
  // At UTC midnight the zone reads `hour:minute` past (or before) its own
  // midnight; step back by that much.
  const ahead = hour * 60 + minute;
  const offset = ahead >= 12 * 60 ? ahead - 24 * 60 : ahead;
  return utc - offset * 60_000;
}

const DAY = 24 * 3_600_000;

describe('bucketRange', () => {
  it('advances clock units by their length', () => {
    const start = Date.parse('2026-09-18T09:00:00Z');
    expect(bucketRange(AggregationDateUnit.HOUR, start, SHANGHAI)).toEqual({
      from: start,
      to: start + 3_600_000,
    });
    expect(bucketRange(AggregationDateUnit.MINUTE, start, SHANGHAI).to).toBe(
      start + 60_000,
    );
    expect(bucketRange(AggregationDateUnit.SECOND, start, SHANGHAI).to).toBe(
      start + 1000,
    );
  });

  it('advances a day on the wall clock of the zone the bucket was cut in', () => {
    const start = midnight('2026-09-18', SHANGHAI);
    expect(bucketRange(AggregationDateUnit.DAY, start, SHANGHAI)).toEqual({
      from: start,
      to: midnight('2026-09-19', SHANGHAI),
    });
    expect(bucketRange(AggregationDateUnit.WEEK, start, SHANGHAI).to).toBe(
      midnight('2026-09-25', SHANGHAI),
    );
  });

  it('advances a month, a quarter and a year on the calendar', () => {
    const start = midnight('2026-01-31', SHANGHAI);
    // `Date.UTC` carries the 31st of a 28-day month into March, which is
    // one month later by the calendar's own arithmetic.
    expect(bucketRange(AggregationDateUnit.MONTH, start, SHANGHAI).to).toBe(
      midnight('2026-03-03', SHANGHAI),
    );
    const quarter = midnight('2026-04-01', SHANGHAI);
    expect(bucketRange(AggregationDateUnit.QUARTER, quarter, SHANGHAI).to).toBe(
      midnight('2026-07-01', SHANGHAI),
    );
    expect(bucketRange(AggregationDateUnit.YEAR, quarter, SHANGHAI).to).toBe(
      midnight('2027-04-01', SHANGHAI),
    );
  });

  it('keeps a day that crosses a daylight-saving change as long as the calendar says', () => {
    // New York falls back on 2026-11-01: that day has 25 hours.
    const start = midnight('2026-11-01', NEW_YORK);
    const range = bucketRange(AggregationDateUnit.DAY, start, NEW_YORK);
    expect(range.to - range.from).toBe(DAY + 3_600_000);
    // And springs forward on 2026-03-08: 23 hours.
    const spring = midnight('2026-03-08', NEW_YORK);
    expect(
      bucketRange(AggregationDateUnit.DAY, spring, NEW_YORK).to - spring,
    ).toBe(DAY - 3_600_000);
  });

  // Santiago falls back from 00:00 to 23:00 on 5 April 2026: the 4th has 25
  // hours, its last one read twice, and the 5th starts at 00:00 -04:00.
  it('ends a day whose last hour repeats at the midnight after it', () => {
    const from = Date.parse('2026-04-04T03:00:00.000Z');
    expect(bucketRange(AggregationDateUnit.DAY, from, SANTIAGO)).toEqual({
      from,
      to: Date.parse('2026-04-05T04:00:00.000Z'),
    });
  });

  // Amman falls back from 01:00 +03:00 to 00:00 +02:00 on 29 October 2021:
  // midnight itself repeats east of Greenwich, so the 28th ends at the first
  // reading (21:00Z) and the 29th runs 25 hours from 21:00Z to 22:00Z (#10811).
  it('ends and starts days at the first reading of a repeated midnight east of Greenwich', () => {
    const oct28 = Date.parse('2021-10-27T21:00:00.000Z');
    const oct29 = Date.parse('2021-10-28T21:00:00.000Z');
    const oct30 = Date.parse('2021-10-29T22:00:00.000Z');
    expect(bucketRange(AggregationDateUnit.DAY, oct28, 'Asia/Amman')).toEqual({
      from: oct28,
      to: oct29,
    });
    expect(bucketRange(AggregationDateUnit.DAY, oct29, 'Asia/Amman')).toEqual({
      from: oct29,
      to: oct30,
    });
  });

  // #6903: the next day's midnight is skipped, so the day lasts until the
  // transition, the first instant of the next.
  it.each([
    [SANTIAGO, SANTIAGO_SEP_6, SANTIAGO_SEP_7],
    // Havana springs from 00:00 to 01:00 on 9 March 2025.
    [
      'America/Havana',
      Date.parse('2025-03-08T05:00:00.000Z'),
      Date.parse('2025-03-09T05:00:00.000Z'),
    ],
  ])(
    'ends a day before a skipped midnight at the transition (%s)',
    (zone, from, to) => {
      expect(bucketRange(AggregationDateUnit.DAY, from, zone)).toEqual({
        from,
        to,
      });
    },
  );
});

describe('bucketStart', () => {
  // Thursday 2026-09-17, 15:42:07.500 in Shanghai.
  const at = Date.parse('2026-09-17T07:42:07.500Z');

  it('finds the start of the bucket any moment falls in, as Wow cuts it', () => {
    const starts = (
      [
        AggregationDateUnit.SECOND,
        AggregationDateUnit.MINUTE,
        AggregationDateUnit.HOUR,
        AggregationDateUnit.DAY,
      ] as AggregationDateUnitName[]
    ).map(unit => new Date(bucketStart(unit, at, SHANGHAI)).toISOString());
    expect(starts).toEqual([
      '2026-09-17T07:42:07.000Z',
      '2026-09-17T07:42:00.000Z',
      '2026-09-17T07:00:00.000Z',
      '2026-09-16T16:00:00.000Z',
    ]);
    // A week from its Monday; a month, quarter and year from their first day.
    expect(bucketStart(AggregationDateUnit.WEEK, at, SHANGHAI)).toBe(
      midnight('2026-09-14', SHANGHAI),
    );
    expect(bucketStart(AggregationDateUnit.MONTH, at, SHANGHAI)).toBe(
      midnight('2026-09-01', SHANGHAI),
    );
    expect(bucketStart(AggregationDateUnit.QUARTER, at, SHANGHAI)).toBe(
      midnight('2026-07-01', SHANGHAI),
    );
    expect(bucketStart(AggregationDateUnit.YEAR, at, SHANGHAI)).toBe(
      midnight('2026-01-01', SHANGHAI),
    );
    // A Sunday is the last day of its week, not the first of the next.
    const sunday = Date.parse('2026-09-20T12:00:00Z');
    expect(bucketStart(AggregationDateUnit.WEEK, sunday, 'UTC')).toBe(
      Date.parse('2026-09-14T00:00:00Z'),
    );
  });

  // #5517: New York's clocks go back at 2026-11-01 02:00 EDT, so 01:00–01:59
  // is read twice — 05:00Z (EDT) and 06:00Z (EST). An hour's bucket holds
  // the moment it was asked about, whichever of the two it is.
  it.each([
    [
      'the first repeated hour',
      '2026-11-01T05:30:00.000Z',
      '2026-11-01T05:00:00.000Z',
    ],
    [
      'the second repeated hour',
      '2026-11-01T06:30:00.000Z',
      '2026-11-01T06:00:00.000Z',
    ],
    [
      'an ordinary hour',
      '2026-11-01T07:30:00.000Z',
      '2026-11-01T07:00:00.000Z',
    ],
  ])('cuts %s at the top of that hour', (_, moment, start) => {
    const ms = Date.parse(moment);
    const found = bucketStart(AggregationDateUnit.HOUR, ms, NEW_YORK);
    expect(new Date(found).toISOString()).toBe(start);
    const { from, to } = bucketRange(AggregationDateUnit.HOUR, found, NEW_YORK);
    expect(from).toBeLessThanOrEqual(ms);
    expect(to).toBeGreaterThan(ms);
  });

  it('cuts an hour of a zone half an hour off UTC at its own top', () => {
    // 2026-09-22 10:40 in Kolkata (UTC+05:30) is in the 10:00 bucket, 04:30Z.
    const ms = Date.parse('2026-09-22T05:10:00.000Z');
    expect(
      new Date(
        bucketStart(AggregationDateUnit.HOUR, ms, 'Asia/Kolkata'),
      ).toISOString(),
    ).toBe('2026-09-22T04:30:00.000Z');
  });

  it('starts a day whose midnight is skipped at the transition (#6903)', () => {
    const noon = Date.parse('2025-09-07T15:00:00.000Z');
    expect(bucketStart(AggregationDateUnit.DAY, noon, SANTIAGO)).toBe(
      SANTIAGO_SEP_7,
    );
    expect(
      bucketStart(AggregationDateUnit.DAY, SANTIAGO_SEP_7 - 1, SANTIAGO),
    ).toBe(SANTIAGO_SEP_6);
    // The month that holds it still starts on the 1st.
    expect(bucketStart(AggregationDateUnit.MONTH, noon, SANTIAGO)).toBe(
      Date.parse('2025-09-01T04:00:00.000Z'),
    );
  });

  it('starts a day whose midnight repeats east of Greenwich at the first reading (#10811)', () => {
    const firstMidnightHour = Date.parse('2021-10-28T21:30:00.000Z');
    expect(
      bucketStart(AggregationDateUnit.DAY, firstMidnightHour, 'Asia/Amman'),
    ).toBe(Date.parse('2021-10-28T21:00:00.000Z'));
  });

  it('is where bucketRange starts from', () => {
    for (const unit of [
      AggregationDateUnit.DAY,
      AggregationDateUnit.WEEK,
      AggregationDateUnit.MONTH,
    ] as AggregationDateUnitName[]) {
      const start = bucketStart(unit, at, NEW_YORK);
      const { to } = bucketRange(unit, start, NEW_YORK);
      expect(start).toBeLessThanOrEqual(at);
      expect(to).toBeGreaterThan(at);
      expect(bucketStart(unit, to, NEW_YORK)).toBe(to);
    }
  });

  it('keeps year 0001 instead of reading it as 1901 (#10568)', () => {
    // 0001-01-03 is Wednesday of ISO week 1 (Monday was 0001-01-01);
    // Date.UTC(1, ...) maps year 1 to 1901 (where 1901-01-03 was Thursday).
    const at0001 = Date.parse('0001-01-03T12:00:00.000Z');
    const dayStart = Date.parse('0001-01-03T00:00:00.000Z');
    const weekStart = Date.parse('0001-01-01T00:00:00.000Z');
    expect(bucketStart(AggregationDateUnit.DAY, at0001, 'UTC')).toBe(dayStart);
    expect(bucketRange(AggregationDateUnit.DAY, dayStart, 'UTC')).toEqual({
      from: dayStart,
      to: Date.parse('0001-01-04T00:00:00.000Z'),
    });
    expect(bucketStart(AggregationDateUnit.WEEK, at0001, 'UTC')).toBe(
      weekStart,
    );
    expect(bucketRange(AggregationDateUnit.WEEK, weekStart, 'UTC')).toEqual({
      from: weekStart,
      to: Date.parse('0001-01-08T00:00:00.000Z'),
    });
  });
});

const FIELDS: FieldDefinition[] = [
  { name: 'warehouse', label: 'Warehouse', kind: 'string' },
  {
    name: 'status',
    label: 'Status',
    kind: 'enum',
    options: [
      { value: 'PENDING', label: 'Pending' },
      { value: 'SHIPPED', label: 'Shipped' },
    ],
  },
  { name: 'customer', label: 'Customer', kind: 'reference', remote: 'c' },
  { name: 'amount', label: 'Amount', kind: 'number' },
  { name: 'createdAt', label: 'Created', kind: 'datetime' },
  { name: 'tags', label: 'Tags', kind: 'array' },
];
const context = { timeZone: SHANGHAI };

describe('drillConditions', () => {
  it('turns a TERMS group into the operator its kind understands', () => {
    const config = analysisConfig({
      groups: [
        {
          alias: 'warehouse',
          field: 'warehouse',
          type: AggregationGroupType.TERMS,
        },
        { alias: 'status', field: 'status', type: AggregationGroupType.TERMS },
        {
          alias: 'customer',
          field: 'customer',
          type: AggregationGroupType.TERMS,
        },
      ],
    });
    expect(
      drillConditions(
        config,
        FIELDS,
        builtinFieldKindRegistry,
        { warehouse: 'CN', status: 'PENDING', customer: 'c-1' },
        context,
      ),
    ).toEqual([
      { field: 'warehouse', operator: FilterOperator.EQ, value: 'CN' },
      { field: 'status', operator: FilterOperator.IN, value: ['PENDING'] },
      {
        field: 'customer',
        operator: FilterOperator.IN,
        value: { items: [{ id: 'c-1', label: 'c-1' }] },
      },
    ]);
  });

  it('reads the sentinel bucket, and a missing value, as no value', () => {
    const config = analysisConfig({
      groups: [
        {
          alias: 'warehouse',
          field: 'warehouse',
          type: AggregationGroupType.TERMS,
          missingKey: '(empty)',
        },
      ],
    });
    const asked = (warehouse: unknown) =>
      drillConditions(
        config,
        FIELDS,
        builtinFieldKindRegistry,
        { warehouse },
        context,
      );
    expect(asked('(empty)')).toEqual([
      { field: 'warehouse', operator: FilterOperator.IS_NULL, value: null },
    ]);
    expect(asked(null)).toEqual([
      { field: 'warehouse', operator: FilterOperator.IS_NULL, value: null },
    ]);
  });

  it('keeps the empty string under EQ for a kind that takes it for a value', () => {
    const code: FieldKind = {
      ...stringFieldKind,
      id: 'code',
      isBlank: ({ value }) => value === null,
      validate: () => [],
    };
    expect(
      drillConditions(
        analysisConfig({
          groups: [
            { alias: 'g', field: 'code', type: AggregationGroupType.TERMS },
          ],
        }),
        [{ name: 'code', label: 'Code', kind: 'code' }],
        withFieldKinds(builtinFieldKindRegistry, [code]),
        { g: '' },
        context,
      ),
    ).toEqual([{ field: 'code', operator: FilterOperator.EQ, value: '' }]);
  });

  it('reads a wall-clock DATE_HISTOGRAM key in the bucket zone rather than UTC midnight (#8061)', () => {
    const config = analysisConfig({
      groups: [
        {
          alias: 'day',
          field: 'createdAt',
          type: AggregationGroupType.DATE_HISTOGRAM,
          unit: AggregationDateUnit.DAY,
        },
      ],
    });
    expect(
      drillConditions(
        config,
        FIELDS,
        builtinFieldKindRegistry,
        { day: '2026-01-10' },
        { timeZone: 'America/Los_Angeles' },
      ),
    ).toEqual([
      {
        field: 'createdAt',
        operator: FilterOperator.BETWEEN,
        value: {
          type: 'absolute',
          // 2026-01-10 00:00:00..23:59:59.999 in America/Los_Angeles (UTC-8), not Jan 9.
          from: '2026-01-10T08:00:00.000Z',
          to: '2026-01-11T07:59:59.999Z',
          timeZone: 'America/Los_Angeles',
        },
      },
    ]);
  });

  it('turns a HISTOGRAM group into its half-open interval', () => {
    const config = analysisConfig({
      groups: [
        {
          alias: 'band',
          field: 'amount',
          type: AggregationGroupType.HISTOGRAM,
          interval: 500,
        },
      ],
    });
    expect(
      drillConditions(
        config,
        FIELDS,
        builtinFieldKindRegistry,
        { band: 1000 },
        context,
      ),
    ).toEqual([
      { field: 'amount', operator: FilterOperator.GTE, value: 1000 },
      { field: 'amount', operator: FilterOperator.LT, value: 1500 },
    ]);
  });

  it('turns a DATE_HISTOGRAM group into the bucket, closed a millisecond short (K1)', () => {
    const config = analysisConfig({
      groups: [
        {
          alias: 'month',
          field: 'createdAt',
          type: AggregationGroupType.DATE_HISTOGRAM,
          unit: AggregationDateUnit.MONTH,
          timeZone: SHANGHAI,
        },
      ],
    });
    const start = midnight('2026-09-01', SHANGHAI);
    expect(
      drillConditions(
        config,
        FIELDS,
        builtinFieldKindRegistry,
        { month: start },
        { timeZone: NEW_YORK },
      ),
    ).toEqual([
      {
        field: 'createdAt',
        operator: FilterOperator.BETWEEN,
        value: {
          type: 'absolute',
          from: new Date(start).toISOString(),
          to: new Date(midnight('2026-10-01', SHANGHAI) - 1).toISOString(),
          timeZone: SHANGHAI,
        },
      },
    ]);
  });

  it('drills a day to the whole of it, up to the first instant of the next, past a skipped midnight (#6903)', () => {
    const config = analysisConfig({
      groups: [
        {
          alias: 'day',
          field: 'createdAt',
          type: AggregationGroupType.DATE_HISTOGRAM,
          unit: AggregationDateUnit.DAY,
          timeZone: SANTIAGO,
        },
      ],
    });
    expect(
      drillConditions(
        config,
        FIELDS,
        builtinFieldKindRegistry,
        { day: SANTIAGO_SEP_6 },
        { timeZone: 'UTC' },
      ),
    ).toEqual([
      {
        field: 'createdAt',
        operator: FilterOperator.BETWEEN,
        value: {
          type: 'absolute',
          from: new Date(SANTIAGO_SEP_6).toISOString(),
          // 23:59:59.999 -04:00, the last moment of the 6th.
          to: new Date(SANTIAGO_SEP_7 - 1).toISOString(),
          timeZone: SANTIAGO,
        },
      },
    ]);
  });

  it("cuts in the engine's zone when the group names none", () => {
    const config = analysisConfig({
      groups: [
        {
          alias: 'day',
          field: 'createdAt',
          type: AggregationGroupType.DATE_HISTOGRAM,
          unit: AggregationDateUnit.DAY,
        },
      ],
    });
    const start = midnight('2026-09-18', NEW_YORK);
    const [leaf] = drillConditions(
      config,
      FIELDS,
      builtinFieldKindRegistry,
      { day: String(start) },
      { timeZone: NEW_YORK },
    )!;
    expect(leaf).toMatchObject({
      operator: FilterOperator.BETWEEN,
      value: {
        to: new Date(midnight('2026-09-19', NEW_YORK) - 1).toISOString(),
        timeZone: NEW_YORK,
      },
    });
  });

  it('says nothing for a bucket key it cannot read back', () => {
    // The key comes off the result with the row. A band key that is not a
    // finite number, or a date bucket that is not an instant, cannot be
    // turned back into the interval it stood for — and a drill that guessed
    // would open a records view under conditions nobody asked for. One
    // unreadable group takes the whole row's conditions with it: a
    // half-written drill is narrower than the row it came from.
    const band = analysisConfig({
      groups: [
        {
          alias: 'band',
          field: 'amount',
          type: AggregationGroupType.HISTOGRAM,
          interval: 500,
        },
        {
          alias: 'warehouse',
          field: 'warehouse',
          type: AggregationGroupType.TERMS,
        },
      ],
    });
    for (const key of ['1000', Number.NaN, Number.POSITIVE_INFINITY, null])
      expect(
        drillConditions(
          band,
          FIELDS,
          builtinFieldKindRegistry,
          { band: key, warehouse: 'CN' },
          context,
        ),
      ).toBeNull();

    const month = analysisConfig({
      groups: [
        {
          alias: 'month',
          field: 'createdAt',
          type: AggregationGroupType.DATE_HISTOGRAM,
          unit: AggregationDateUnit.MONTH,
        },
      ],
    });
    for (const key of ['last month', null, {}])
      expect(
        drillConditions(
          month,
          FIELDS,
          builtinFieldKindRegistry,
          { month: key },
          context,
        ),
      ).toBeNull();
  });

  // Over an array the definition holds, see elementDrill.test.ts (D38).
  it('says nothing over an array the definition does not hold, or an unknown field', () => {
    expect(
      drillConditions(
        analysisConfig({ elements: [{ path: 'items' }] }),
        FIELDS,
        builtinFieldKindRegistry,
        { warehouse: 'CN' },
        context,
      ),
    ).toBeNull();
    expect(
      drillConditions(
        analysisConfig({
          groups: [
            {
              alias: 'ghost',
              field: 'ghost',
              type: AggregationGroupType.TERMS,
            },
          ],
        }),
        FIELDS,
        builtinFieldKindRegistry,
        { ghost: 'x' },
        context,
      ),
    ).toBeNull();
  });
});

describe('drillGroups', () => {
  /**
   * The same conditions, kept by the dimension they came from: a menu names
   * the group pressed one dimension at a time, and a bucket reads better as
   * its value than as the two instants that bound it.
   */
  it('keeps each dimension with its value and its own conditions', () => {
    const config = analysisConfig({
      groups: [
        {
          alias: 'warehouse',
          field: 'warehouse',
          type: AggregationGroupType.TERMS,
        },
        {
          alias: 'band',
          field: 'amount',
          type: AggregationGroupType.HISTOGRAM,
          interval: 500,
        },
      ],
    });
    const row = { warehouse: 'CN', band: 1000 };
    const drilled = drillGroups(
      config,
      FIELDS,
      builtinFieldKindRegistry,
      row,
      context,
    );
    expect(
      drilled?.map(entry => [entry.group.alias, entry.value, entry.conditions]),
    ).toEqual([
      [
        'warehouse',
        'CN',
        [{ field: 'warehouse', operator: FilterOperator.EQ, value: 'CN' }],
      ],
      [
        'band',
        1000,
        [
          { field: 'amount', operator: FilterOperator.GTE, value: 1000 },
          { field: 'amount', operator: FilterOperator.LT, value: 1500 },
        ],
      ],
    ]);
    // Flattened, they are `drillConditions` exactly.
    expect(drilled?.flatMap(entry => entry.conditions)).toEqual(
      drillConditions(config, FIELDS, builtinFieldKindRegistry, row, context),
    );
    expect(
      drillGroups(
        analysisConfig({
          groups: [
            {
              alias: 'gone',
              field: 'nowhere',
              type: AggregationGroupType.TERMS,
            },
          ],
        }),
        FIELDS,
        builtinFieldKindRegistry,
        row,
        context,
      ),
    ).toBeNull();
  });
});

describe('drillFilter', () => {
  const added = [
    { field: 'warehouse', operator: FilterOperator.EQ, value: 'CN' } as const,
  ];

  it('flattens the row into a simple analysis filter', () => {
    const applied: FilterTree = {
      op: 'and',
      children: [
        { field: 'status', operator: FilterOperator.IN, value: ['PENDING'] },
      ],
    };
    expect(drillFilter(applied, added)).toEqual({
      op: 'and',
      children: [...applied.children, ...added],
    });
  });

  it('nests an advanced analysis filter under the row', () => {
    const applied: FilterTree = {
      op: 'or',
      children: [
        { field: 'status', operator: FilterOperator.IN, value: ['PENDING'] },
        { field: 'status', operator: FilterOperator.IN, value: ['SHIPPED'] },
      ],
    };
    expect(drillFilter(applied, added)).toEqual({
      op: 'and',
      children: [applied, ...added],
    });
  });
});

describe('narrowsTo', () => {
  const group: FilterNode[] = [
    { field: 'warehouse', operator: FilterOperator.EQ, value: 'CN' },
    { field: 'status', operator: FilterOperator.IN, value: ['PENDING'] },
  ];
  const own: FilterNode = {
    field: 'amount',
    operator: FilterOperator.GT,
    value: 10,
  };

  it('holds while every condition of the group is still a conjunct', () => {
    const simple = drillFilter({ op: 'and', children: [own] }, group);
    expect(narrowsTo(simple, group)).toBe(true);
    // Nested by an advanced range, then again by a board's filters: still
    // all of them, however deep the "all of" goes.
    const advanced: FilterTree = {
      op: 'or',
      children: [
        own,
        { field: 'amount', operator: FilterOperator.LT, value: 0 },
      ],
    };
    const twice = drillFilter(drillFilter(advanced, group), [own]);
    expect(narrowsTo(twice, group)).toBe(true);
    expect(narrowsTo({ op: 'and', children: [] }, [])).toBe(true);
  });

  it('stops holding once a condition is taken off, edited or negated', () => {
    const [warehouse, status] = group;
    expect(narrowsTo({ op: 'and', children: [own, status] }, group)).toBe(
      false,
    );
    expect(
      narrowsTo(
        {
          op: 'and',
          children: [
            { field: 'warehouse', operator: FilterOperator.EQ, value: 'US' },
            status,
          ],
        },
        group,
      ),
    ).toBe(false);
    expect(
      narrowsTo(
        { op: 'and', children: [{ op: 'nor', children: [warehouse] }, status] },
        group,
      ),
    ).toBe(false);
  });

  it('does not count a condition under "any of": that no longer narrows', () => {
    const [warehouse, status] = group;
    expect(
      narrowsTo(
        {
          op: 'and',
          children: [{ op: 'or', children: [warehouse, own] }, status],
        },
        group,
      ),
    ).toBe(false);
  });
});

const ROW = [
  { field: 'warehouse', operator: FilterOperator.EQ, value: 'CN' } as const,
];

describe('focusOn', () => {
  it('adds the row to the range and leaves everything else alone', () => {
    const config = analysisConfig({
      filter: {
        op: 'and',
        children: [
          { field: 'status', operator: FilterOperator.IN, value: ['PENDING'] },
        ],
      },
    });

    expect(focusOn(config, ROW)).toEqual({
      filter: {
        op: 'and',
        children: [
          { field: 'status', operator: FilterOperator.IN, value: ['PENDING'] },
          ...ROW,
        ],
      },
      // A row's conditions flatten into the simple tree they were added to.
      filterMode: 'simple',
    });
  });

  it('keeps an advanced range advanced, because the row nests under it', () => {
    const config = analysisConfig({
      filterMode: 'advanced',
      filter: {
        op: 'or',
        children: [
          { field: 'status', operator: FilterOperator.IN, value: ['PENDING'] },
          { field: 'status', operator: FilterOperator.IN, value: ['SHIPPED'] },
        ],
      },
    });

    expect(focusOn(config, ROW).filterMode).toBe('advanced');
  });
});

describe('splitBy', () => {
  const status: AnalysisGroup = {
    type: AggregationGroupType.TERMS,
    field: 'status',
    alias: 'status_group',
  };

  /**
   * The same question, of this one group, by another dimension: the range
   * narrows to the row and the dimension replaces the one the row is of —
   * "warehouse CN, by status", never "warehouse and status".
   */
  it('replaces the dimensions and narrows the range to the row', () => {
    const patch = splitBy(analysisConfig(), ROW, status);

    expect(patch.groups).toEqual([status]);
    expect(patch.filter).toEqual({ op: 'and', children: [...ROW] });
  });

  /**
   * Sort entries name aliases, table columns name aliases, and a chart's
   * slots name them too: the alias the old dimension carried is gone, so a
   * patch that kept any of the three would be refused by `validateAnalysis`
   * the moment it ran.
   */
  it('lets go of what named the dimension that is gone', () => {
    const config = analysisConfig({
      sort: [{ alias: 'warehouse', direction: SortDirection.DESC }],
      table: { columns: [{ alias: 'warehouse' }], totals: true },
    });

    const patch = splitBy(config, ROW, status);

    expect(patch.sort).toEqual([]);
    // The table's own settings stay; only its columns are re-chosen.
    expect(patch.table).toEqual({ columns: [], totals: true });
    // The chart's family is re-fitted to the dimension now in force.
    expect(patch.chart).toEqual({
      type: 'bar',
      cartesian: { x: 'status_group', series: [{ metric: 'orders' }] },
    });
  });

  const province: AnalysisGroup = {
    type: AggregationGroupType.TERMS,
    field: 'province',
    alias: 'province',
  };
  const gmv = {
    alias: 'gmv',
    type: AggregationMetricType.NUMERIC,
    function: AggregationFunction.SUM,
    expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
  } as const;
  const byProvince = analysisConfig({
    groups: [province],
    metrics: [{ alias: 'orders', type: AggregationMetricType.COUNT }, gmv],
    chart: {
      type: 'map',
      map: { region: 'province', value: 'gmv', map: 'china' },
    },
  });

  /**
   * A map's regions are names its geography has areas for: a province
   * split by status is not a map of statuses. The split draws what a result
   * by status reads best as — bars — as picking bars in the picker would:
   * a family never drawn draws every metric.
   */
  it('draws a map split by another dimension as the chart that fits it', () => {
    const patch = splitBy(byProvince, ROW, status);

    expect(patch.chart.type).toBe('bar');
    expect(patch.chart.cartesian).toEqual({
      x: 'status_group',
      series: [{ metric: 'orders' }, { metric: 'gmv' }],
    });
    // The host's map stays in the spec for a switch back.
    expect(patch.chart.map?.map).toBe('china');
  });

  it('keeps the map when the split is by the field it shades', () => {
    const other: AnalysisGroup = { ...province, alias: 'province_group' };

    const patch = splitBy(byProvince, ROW, other);

    expect(patch.chart).toEqual({
      type: 'map',
      map: { region: 'province_group', value: 'gmv', map: 'china' },
    });
  });

  /** A split over time reads best as a line, as a new result of that shape. */
  it('draws a map split by a date as a line', () => {
    const daily: AnalysisGroup = {
      type: AggregationGroupType.DATE_HISTOGRAM,
      field: 'createdAt',
      alias: 'day',
      unit: AggregationDateUnit.DAY,
    };

    const patch = splitBy(byProvince, ROW, daily);

    expect(patch.chart.type).toBe('line');
    expect(patch.chart.cartesian?.x).toBe('day');
    expect(patch.chart.cartesian?.series).toContainEqual({ metric: 'gmv' });
  });

  /** A funnel's stages are the old dimension's values in their order. */
  it('draws a funnel of stages split by another dimension as bars', () => {
    const config = analysisConfig({
      groups: [
        { type: AggregationGroupType.TERMS, field: 'stage', alias: 'stage' },
      ],
      chart: {
        type: 'funnel',
        funnel: {
          stages: {
            from: 'group',
            category: 'stage',
            value: 'orders',
            order: ['visited', 'carted', 'paid'],
          },
        },
      },
    });

    const patch = splitBy(config, ROW, status);

    expect(patch.chart.type).toBe('bar');
    expect(patch.chart.cartesian?.x).toBe('status_group');
  });

  /** A calendar needs days, a candlestick a date: neither takes a status. */
  it('draws a calendar or a candlestick split by a category as bars', () => {
    const daily: AnalysisGroup = {
      type: AggregationGroupType.DATE_HISTOGRAM,
      field: 'createdAt',
      alias: 'day',
      unit: AggregationDateUnit.DAY,
    };
    const calendar = analysisConfig({
      groups: [daily],
      metrics: [gmv],
      chart: { type: 'calendar', calendar: { date: 'day', value: 'gmv' } },
    });
    const candlestick = analysisConfig({
      groups: [daily],
      metrics: [gmv],
      chart: { type: 'candlestick' },
    });

    expect(splitBy(calendar, ROW, status).chart.type).toBe('bar');
    expect(splitBy(candlestick, ROW, status).chart.type).toBe('bar');
  });

  /** A calendar split by another day field still has its days. */
  it('keeps a calendar split by another day', () => {
    const calendar = analysisConfig({
      groups: [
        {
          type: AggregationGroupType.DATE_HISTOGRAM,
          field: 'createdAt',
          alias: 'day',
          unit: AggregationDateUnit.DAY,
        },
      ],
      metrics: [gmv],
      chart: { type: 'calendar', calendar: { date: 'day', value: 'gmv' } },
    });
    const shipped: AnalysisGroup = {
      type: AggregationGroupType.DATE_HISTOGRAM,
      field: 'shippedAt',
      alias: 'shipped_day',
      unit: AggregationDateUnit.DAY,
    };

    const patch = splitBy(calendar, ROW, shipped);

    expect(patch.chart).toEqual({
      type: 'calendar',
      calendar: { date: 'shipped_day', value: 'gmv' },
    });
  });
});

describe('groupFor', () => {
  const warehouse: FieldDefinition = {
    name: 'warehouse',
    label: 'Warehouse',
    kind: 'string',
  };
  const createdAt: FieldDefinition = {
    name: 'createdAt',
    label: 'Created',
    kind: 'datetime',
  };
  const amount: FieldDefinition = {
    name: 'amount',
    label: 'Amount',
    kind: 'number',
  };

  /**
   * The dimension a field becomes when a group is split by it, under the
   * alias the editor's own picker would have given it: a split reads as if
   * the user had chosen the field there, which is what makes it savable.
   */
  it('groups by value where the capability offers it, sentinel and all', () => {
    expect(
      groupFor(
        warehouse,
        {
          groups: [
            AggregationGroupType.TERMS,
            AggregationGroupType.DATE_HISTOGRAM,
          ],
          dateUnits: [],
        },
        builtinFieldKindRegistry.get('string'),
      ),
    ).toEqual({
      type: AggregationGroupType.TERMS,
      field: 'warehouse',
      alias: 'warehouse_group',
      // One string per record, so the records with none have a bucket.
      missingKey: '(empty)',
    });
  });

  it('buckets a date by the finest unit the capability offers', () => {
    expect(
      groupFor(createdAt, {
        groups: [AggregationGroupType.DATE_HISTOGRAM],
        dateUnits: [AggregationDateUnit.MONTH],
      }),
    ).toEqual({
      type: AggregationGroupType.DATE_HISTOGRAM,
      field: 'createdAt',
      alias: 'createdAt_group',
      unit: AggregationDateUnit.MONTH,
    });
    // A capability that names the group but no unit still has to bucket.
    expect(
      groupFor(createdAt, {
        groups: [AggregationGroupType.DATE_HISTOGRAM],
        dateUnits: [],
      }),
    ).toMatchObject({ unit: AggregationDateUnit.DAY });
  });

  it('falls back to a band of values', () => {
    expect(
      groupFor(amount, {
        groups: [AggregationGroupType.HISTOGRAM],
        dateUnits: [],
      }),
    ).toEqual({
      type: AggregationGroupType.HISTOGRAM,
      field: 'amount',
      alias: 'amount_group',
      interval: 1,
    });
  });
});

/**
 * Whether a record satisfies every leaf, reading only the operators a drill
 * writes. An operator it does not know fails the test rather than passing
 * a record it cannot judge.
 */
function selects(
  conditions: readonly FilterNode[],
  record: Record<string, unknown>,
): boolean {
  return conditions.every(node => {
    const { field, operator, value } = node as FilterLeaf;
    const actual = record[field];
    switch (operator) {
      case FilterOperator.EQ:
        return actual === value;
      case FilterOperator.IN:
        return Array.isArray(value)
          ? value.includes(actual as never)
          : (value as { items: { id: unknown }[] }).items.some(
              item => item.id === actual,
            );
      case FilterOperator.IS_NULL:
        return actual === null || actual === undefined;
      // As a list's field compiles it: an empty list, or none.
      case FilterOperator.IS_EMPTY:
        return !Array.isArray(actual) || actual.length === 0;
      case FilterOperator.IS_EMPTY_STRING:
        return actual === '';
      case FilterOperator.GTE:
        return typeof actual === 'number' && actual >= (value as number);
      case FilterOperator.LT:
        return typeof actual === 'number' && actual < (value as number);
      case FilterOperator.BETWEEN: {
        const { from, to } = value as { from: string; to: string };
        return (
          typeof actual === 'number' &&
          actual >= Date.parse(from) &&
          actual <= Date.parse(to)
        );
      }
      default:
        throw new Error(`the drill wrote ${operator}, which this cannot read`);
    }
  });
}

describe('a dimension groupFor builds, drilled back', () => {
  const byName = new Map(FIELDS.map(field => [field.name, field]));
  const hour = Date.parse('2026-09-18T09:00:00Z');

  /**
   * One case per group type a field can take, with the bucket key a result
   * row carries for it and records on both sides of that bucket's edges:
   * `inside` are the records Wow counted into the row, `outside` the ones it
   * did not — a neighbouring bucket, or the missing value when the key names
   * a value. The dimension is built by `groupFor`, so the default each type
   * starts with (the sentinel bucket, the unit band, the unit) is the one
   * under test.
   */
  const cases: {
    name: string;
    field: string;
    type: AggregationGroupTypeName;
    unit?: AggregationDateUnitName;
    key: unknown;
    inside: unknown[];
    outside: unknown[];
  }[] = [
    {
      name: 'a string by value',
      field: 'warehouse',
      type: AggregationGroupType.TERMS,
      key: 'CN',
      inside: ['CN'],
      outside: ['US', '', null, undefined],
    },
    {
      name: 'the empty string',
      field: 'warehouse',
      type: AggregationGroupType.TERMS,
      key: '',
      inside: [''],
      outside: ['CN', null, undefined],
    },
    {
      name: "a list's missing values",
      field: 'tags',
      type: AggregationGroupType.TERMS,
      key: null,
      inside: [[], null, undefined],
      outside: [['new']],
    },
    {
      name: "a string's sentinel bucket",
      field: 'warehouse',
      type: AggregationGroupType.TERMS,
      key: '(empty)',
      inside: [null, undefined],
      outside: ['CN'],
    },
    {
      name: 'an enum by value',
      field: 'status',
      type: AggregationGroupType.TERMS,
      key: 'PENDING',
      inside: ['PENDING'],
      outside: ['SHIPPED', null],
    },
    {
      name: 'a reference by value',
      field: 'customer',
      type: AggregationGroupType.TERMS,
      key: 'c-1',
      inside: ['c-1'],
      outside: ['c-2', null],
    },
    {
      // A reference carries no sentinel, so Wow hands the missing group
      // back under a null key.
      name: "a reference's missing values",
      field: 'customer',
      type: AggregationGroupType.TERMS,
      key: null,
      inside: [null, undefined],
      outside: ['c-1'],
    },
    {
      name: 'a number by value',
      field: 'amount',
      type: AggregationGroupType.TERMS,
      key: 42,
      inside: [42],
      outside: [41, 43, null],
    },
    {
      name: 'a number by band',
      field: 'amount',
      type: AggregationGroupType.HISTOGRAM,
      key: 3,
      inside: [3, 3.5, 3.999],
      outside: [2.999, 4, null],
    },
    {
      name: 'a date by hour',
      field: 'createdAt',
      type: AggregationGroupType.DATE_HISTOGRAM,
      unit: AggregationDateUnit.HOUR,
      key: hour,
      inside: [hour, hour + 3_599_999],
      outside: [hour - 1, hour + 3_600_000, null],
    },
    ...(
      [
        [AggregationDateUnit.DAY, '2026-09-18', '2026-09-19'],
        [AggregationDateUnit.WEEK, '2026-09-14', '2026-09-21'],
        [AggregationDateUnit.MONTH, '2026-09-01', '2026-10-01'],
        [AggregationDateUnit.QUARTER, '2026-07-01', '2026-10-01'],
        [AggregationDateUnit.YEAR, '2026-01-01', '2027-01-01'],
      ] as const
    ).map(([unit, start, next]) => {
      const from = midnight(start, SHANGHAI);
      const to = midnight(next, SHANGHAI);
      return {
        name: `a date by ${unit.toLowerCase()}`,
        field: 'createdAt',
        type: AggregationGroupType.DATE_HISTOGRAM,
        unit,
        key: from,
        inside: [from, to - 1],
        outside: [from - 1, to, null],
      };
    }),
  ];

  it.each(cases)(
    'selects exactly the bucket of $name',
    ({ field: name, type, unit, key, inside, outside }) => {
      const field = byName.get(name)!;
      const group = groupFor(
        field,
        { groups: [type], dateUnits: unit ? [unit] : [] },
        builtinFieldKindRegistry.get(field.kind),
      );
      const conditions = drillConditions(
        analysisConfig({ groups: [group] }),
        FIELDS,
        builtinFieldKindRegistry,
        { [group.alias]: key },
        context,
      );

      expect(conditions).not.toBeNull();
      // The filter admits every one of them and drops none as not filled in.
      const tree: FilterTree = { op: 'and', children: conditions! };
      expect(validateFilter(FIELDS, tree, builtinFieldKindRegistry)).toEqual(
        [],
      );
      // Each says what it asks, in the menu, the title and the applied bar:
      // the field's name alone is how a condition nobody can read is said.
      const said = describeFilter(FIELDS, tree, builtinFieldKindRegistry);
      expect(said).not.toHaveLength(0);
      for (const { text } of said) expect(text.trim()).not.toBe(field.label);
      for (const value of inside)
        expect(selects(conditions!, { [name]: value })).toBe(true);
      for (const value of outside)
        expect(selects(conditions!, { [name]: value })).toBe(false);
    },
  );
});
