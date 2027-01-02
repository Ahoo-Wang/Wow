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
 * `filter`'s time filters: calendar periods, days relative to today, and
 * instants relative to the server's now, with their zones and durations.
 * A filter carries no encoding: the server writes its bounds as the field
 * keeps time.
 */

import { filter, FilterOperator, PeriodUnit } from '../../../src/dsl.js';
import { describe, expect, it } from 'vitest';

describe('filter', () => {
  it.each([
    ['yesterday', filter.yesterday, PeriodUnit.DAY, -1],
    ['today', filter.today, PeriodUnit.DAY, 0],
    ['tomorrow', filter.tomorrow, PeriodUnit.DAY, 1],
    ['last week', filter.lastWeek, PeriodUnit.WEEK, -1],
    ['this week', filter.thisWeek, PeriodUnit.WEEK, 0],
    ['next week', filter.nextWeek, PeriodUnit.WEEK, 1],
    ['last month', filter.lastMonth, PeriodUnit.MONTH, -1],
    ['this month', filter.thisMonth, PeriodUnit.MONTH, 0],
    ['next month', filter.nextMonth, PeriodUnit.MONTH, 1],
    ['last year', filter.lastYear, PeriodUnit.YEAR, -1],
    ['this year', filter.thisYear, PeriodUnit.YEAR, 0],
    ['next year', filter.nextYear, PeriodUnit.YEAR, 1],
  ] as const)('builds %s filters', (_name, create, unit, offset) => {
    expect(create('createdAt')).toEqual({
      op: FilterOperator.PERIOD,
      field: 'createdAt',
      unit,
      offset,
    });
  });

  it('builds generic period filters with default and explicit offsets', () => {
    expect(filter.period('createdAt', PeriodUnit.DAY)).toEqual({
      op: FilterOperator.PERIOD,
      field: 'createdAt',
      unit: PeriodUnit.DAY,
      offset: 0,
    });
    expect(
      filter.period('createdAt', PeriodUnit.MONTH, -2, {
        timeZone: 'Asia/Shanghai',
      }),
    ).toEqual({
      op: FilterOperator.PERIOD,
      field: 'createdAt',
      unit: PeriodUnit.MONTH,
      offset: -2,
      timeZone: 'Asia/Shanghai',
    });
    expect(filter.period('createdAt', PeriodUnit.YEAR, 1000)).toEqual({
      op: FilterOperator.PERIOD,
      field: 'createdAt',
      unit: PeriodUnit.YEAR,
      offset: 1000,
    });
    expect(filter.period('createdAt', PeriodUnit.YEAR, -1000)).toEqual({
      op: FilterOperator.PERIOD,
      field: 'createdAt',
      unit: PeriodUnit.YEAR,
      offset: -1000,
    });
  });

  it('sends a zone only, the encoding being the field’s', () => {
    const options = {
      timeZone: 'UTC',
      datePattern: 'yyyy-MM-dd',
      timeUnit: 'seconds',
    } as never;
    expect(filter.today('createdAt', options)).toEqual({
      op: FilterOperator.PERIOD,
      field: 'createdAt',
      unit: PeriodUnit.DAY,
      offset: 0,
      timeZone: 'UTC',
    });
  });

  it.each<{
    name: string;
    create: () => unknown;
    expected: unknown;
  }>([
    {
      name: 'today',
      create: () => filter.today('createdAt'),
      expected: {
        op: FilterOperator.PERIOD,
        field: 'createdAt',
        unit: PeriodUnit.DAY,
        offset: 0,
      },
    },
    {
      name: 'today at the JVM boundary offset',
      create: () => filter.today('createdAt', { timeZone: '+18:00' }),
      expected: {
        op: FilterOperator.PERIOD,
        field: 'createdAt',
        unit: PeriodUnit.DAY,
        offset: 0,
        timeZone: '+18:00',
      },
    },
    {
      name: 'before today',
      create: () =>
        filter.beforeToday('createdAt', '09:30', { timeZone: 'UTC+05:30' }),
      expected: {
        op: FilterOperator.BEFORE_TODAY,
        field: 'createdAt',
        time: '09:30',
        timeZone: 'UTC+05:30',
      },
    },
    {
      name: 'recent days',
      create: () => filter.recentDays('createdAt', 7),
      expected: {
        op: FilterOperator.RECENT_DAYS,
        field: 'createdAt',
        days: 7,
      },
    },
    {
      name: 'earlier days',
      create: () => filter.earlierDays('createdAt', 30),
      expected: {
        op: FilterOperator.EARLIER_DAYS,
        field: 'createdAt',
        days: 30,
      },
    },
    {
      name: 'before now, with the zero offset by default',
      create: () => filter.beforeNow('timeoutAt'),
      expected: {
        op: FilterOperator.BEFORE_NOW,
        field: 'timeoutAt',
        offset: 'PT0S',
      },
    },
    {
      name: 'after now, looking back',
      create: () => filter.afterNow('createdAt', '-PT30M', { timeZone: 'UTC' }),
      expected: {
        op: FilterOperator.AFTER_NOW,
        field: 'createdAt',
        offset: '-PT30M',
        timeZone: 'UTC',
      },
    },
  ])('builds the $name wire shape', ({ create, expected }) => {
    expect(create()).toEqual(expected);
  });

  // Each of these java.time.Duration.parse accepts, and each of the refused
  // offsets further down it refuses (checked on JDK 21).
  it.each([
    'PT0S',
    '-PT30M',
    '+PT1H',
    'pt1h',
    'P1D',
    'P-1D',
    'P1DT2H',
    'PT1H30M',
    'PT-30M',
    '-PT-30M',
    'PT1.S',
    'PT1,5S',
    'PT0.000000001S',
  ])('accepts the JVM duration %s as an offset', offset => {
    expect(filter.afterNow('createdAt', offset)).toEqual({
      op: FilterOperator.AFTER_NOW,
      field: 'createdAt',
      offset,
    });
  });

  it.each([
    'P',
    'P1DT',
    'PT1',
    'PT.5S',
    'PT30M1H',
    'P1Y',
    'PT1.1234567890S',
    ' PT1S',
  ])('refuses %s, which a JVM Duration does not parse', offset => {
    expect(() => filter.beforeNow('createdAt', offset)).toThrow(
      'BEFORE_NOW offset must be an ISO-8601 duration such as PT0S or -PT30M.',
    );
  });

  it.each(['Z', 'UT', '+5', '+0530', '+05:30:15'])(
    'accepts the JVM zone ID %s',
    timeZone => {
      expect(filter.today('createdAt', { timeZone })).toEqual({
        op: FilterOperator.PERIOD,
        field: 'createdAt',
        unit: PeriodUnit.DAY,
        offset: 0,
        timeZone,
      });
    },
  );

  it('keeps builder-owned fields authoritative over structural options', () => {
    const options = {
      timeZone: 'UTC',
      op: FilterOperator.MATCH_NONE,
      field: 'ignored',
      unit: PeriodUnit.YEAR,
      time: '00:00',
      days: 99,
      offset: 'P9D',
    };
    const calendarFilters = [
      [PeriodUnit.DAY, 0, filter.today('createdAt', options)],
      [PeriodUnit.DAY, 1, filter.tomorrow('createdAt', options)],
      [PeriodUnit.WEEK, 0, filter.thisWeek('createdAt', options)],
      [PeriodUnit.WEEK, 1, filter.nextWeek('createdAt', options)],
      [PeriodUnit.WEEK, -1, filter.lastWeek('createdAt', options)],
      [PeriodUnit.MONTH, 0, filter.thisMonth('createdAt', options)],
      [PeriodUnit.MONTH, -1, filter.lastMonth('createdAt', options)],
    ] as const;

    calendarFilters.forEach(([unit, offset, expression]) => {
      expect(expression).toEqual({
        timeZone: 'UTC',
        op: FilterOperator.PERIOD,
        field: 'createdAt',
        unit,
        offset,
      });
    });
    expect(filter.beforeToday('createdAt', '09:30', options)).toEqual({
      timeZone: 'UTC',
      op: FilterOperator.BEFORE_TODAY,
      field: 'createdAt',
      time: '09:30',
    });
    expect(filter.recentDays('createdAt', 7, options)).toEqual({
      timeZone: 'UTC',
      op: FilterOperator.RECENT_DAYS,
      field: 'createdAt',
      days: 7,
    });
    expect(filter.earlierDays('createdAt', 30, options)).toEqual({
      timeZone: 'UTC',
      op: FilterOperator.EARLIER_DAYS,
      field: 'createdAt',
      days: 30,
    });
    expect(filter.beforeNow('createdAt', 'PT1H', options)).toEqual({
      timeZone: 'UTC',
      op: FilterOperator.BEFORE_NOW,
      field: 'createdAt',
      offset: 'PT1H',
    });
  });

  it('rejects malformed zone offsets with a validation error', () => {
    expect(() => filter.today('createdAt', { timeZone: '+invalid' })).toThrow(
      'timeZone is invalid: [+invalid].',
    );
  });

  it.each([
    [
      'invalid period unit',
      () => filter.period('createdAt', 'quarter' as PeriodUnit, 0),
    ],
    [
      'period offset above bound',
      () => filter.period('createdAt', PeriodUnit.DAY, 1001),
    ],
    [
      'period offset below bound',
      () => filter.period('createdAt', PeriodUnit.DAY, -1001),
    ],
    [
      'fractional period offset',
      () => filter.period('createdAt', PeriodUnit.DAY, 1.5),
    ],
    [
      'invalid before-today time',
      () => filter.beforeToday('createdAt', '25:00'),
    ],
    ['non-positive recent days', () => filter.recentDays('createdAt', 0)],
    [
      'offset that is not an ISO-8601 duration',
      () => filter.beforeNow('createdAt', '30 minutes'),
    ],
    [
      'offset in weeks, which a Duration does not take',
      () => filter.afterNow('createdAt', 'P1W'),
    ],
    [
      'offset with an empty time part',
      () => filter.afterNow('createdAt', 'PT'),
    ],
    [
      'non-string offset',
      () => Reflect.apply(filter.beforeNow, null, ['createdAt', 30]),
    ],
    ['fractional earlier days', () => filter.earlierDays('createdAt', 1.5)],
    [
      'days outside the JVM Int range',
      () => filter.recentDays('createdAt', 2_147_483_648),
    ],
    ['blank zone ID', () => filter.today('createdAt', { timeZone: ' ' })],
    [
      'zone offset outside the JVM range',
      () => filter.today('createdAt', { timeZone: '+23:59' }),
    ],
    [
      'zone offset beyond the JVM boundary minute',
      () => filter.today('createdAt', { timeZone: '+18:01' }),
    ],
  ])('rejects %s', (_name, create) => {
    expect(create).toThrow();
  });
});
