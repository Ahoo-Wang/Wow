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
 * Day and period boundary resolution across daylight-saving transitions on
 * both sides of Greenwich: repeated last hours, repeated midnights, mid-night
 * fall-backs and spring-forwards, and skipped midnights (#10811).
 */

import { AggregationDateUnit } from '@ahoo-wang/wow-client/dsl';
import dayjs from 'dayjs';
import utc from 'dayjs/plugin/utc.js';
import { describe, expect, it } from 'vitest';
import {
  anchorWall,
  invertedInEveryZone,
  periodOf,
  resolveDateTimeBound,
  resolveDateTimeRange,
} from '../src/filter/time.js';
import { filterContext as context } from './fixtures/filter.js';

dayjs.extend(utc);

describe('day and period bounds across clock changes (#10811)', () => {
  const days: readonly [string, string, string, string][] = [
    // Last hour of the day repeats (west and east of Greenwich).
    [
      'America/Santiago',
      '2026-04-04',
      '2026-04-04T03:00:00.000Z',
      '2026-04-05T03:59:59.999Z',
    ],
    [
      'America/Santiago',
      '2026-04-05',
      '2026-04-05T04:00:00.000Z',
      '2026-04-06T03:59:59.999Z',
    ],
    [
      'Asia/Beirut',
      '2026-10-24',
      '2026-10-23T21:00:00.000Z',
      '2026-10-24T21:59:59.999Z',
    ],
    // Midnight itself repeats (east and west of Greenwich).
    [
      'Asia/Amman',
      '2021-10-28',
      '2021-10-27T21:00:00.000Z',
      '2021-10-28T20:59:59.999Z',
    ],
    [
      'Asia/Amman',
      '2021-10-29',
      '2021-10-28T21:00:00.000Z',
      '2021-10-29T21:59:59.999Z',
    ],
    [
      'America/Havana',
      '2026-10-31',
      '2026-10-31T04:00:00.000Z',
      '2026-11-01T03:59:59.999Z',
    ],
    [
      'America/Havana',
      '2026-11-01',
      '2026-11-01T04:00:00.000Z',
      '2026-11-02T04:59:59.999Z',
    ],
    // Mid-night fall-back and spring-forward (US and EU).
    [
      'America/New_York',
      '2026-11-01',
      '2026-11-01T04:00:00.000Z',
      '2026-11-02T04:59:59.999Z',
    ],
    [
      'America/New_York',
      '2026-03-08',
      '2026-03-08T05:00:00.000Z',
      '2026-03-09T03:59:59.999Z',
    ],
    [
      'Europe/Berlin',
      '2026-10-25',
      '2026-10-24T22:00:00.000Z',
      '2026-10-25T22:59:59.999Z',
    ],
    [
      'Europe/Berlin',
      '2026-03-29',
      '2026-03-28T23:00:00.000Z',
      '2026-03-29T21:59:59.999Z',
    ],
    // Skipped midnight (spring-forward at 00:00).
    [
      'America/Santiago',
      '2026-09-05',
      '2026-09-05T04:00:00.000Z',
      '2026-09-06T03:59:59.999Z',
    ],
    [
      'America/Santiago',
      '2026-09-06',
      '2026-09-06T04:00:00.000Z',
      '2026-09-07T02:59:59.999Z',
    ],
  ];

  it.each(days)(
    'resolves %s %s to its exact first and last millisecond',
    (zone, day, from, to) => {
      const value = { type: 'absolute' as const, from: day, to: day };
      expect(resolveDateTimeRange(value, context.now, zone)).toEqual({
        from,
        to,
      });
      expect(
        resolveDateTimeBound(
          { type: 'absolute', from: day },
          context.now,
          zone,
          'start',
        ),
      ).toBe(from);
      expect(
        resolveDateTimeBound(
          { type: 'absolute', from: day },
          context.now,
          zone,
          'end',
        ),
      ).toBe(to);
      expect(periodOf(day, day, zone)).toBe(AggregationDateUnit.DAY);
    },
  );

  it('keeps relative windows and presets aligned on repeated last-hour and midnight days', () => {
    const at = (
      value: Parameters<typeof resolveDateTimeRange>[0],
      iso: string,
      zone: string,
    ) => resolveDateTimeRange(value, new Date(iso), zone);
    const santiagoApr4 = {
      from: '2026-04-04T03:00:00.000Z',
      to: '2026-04-05T03:59:59.999Z',
    };
    const ammanOct28 = {
      from: '2021-10-27T21:00:00.000Z',
      to: '2021-10-28T20:59:59.999Z',
    };
    const ammanOct29 = {
      from: '2021-10-28T21:00:00.000Z',
      to: '2021-10-29T21:59:59.999Z',
    };

    expect(
      at(
        { type: 'preset', preset: 'yesterday' },
        '2026-04-05T15:00:00.000Z',
        'America/Santiago',
      ),
    ).toEqual(santiagoApr4);
    expect(
      at(
        { type: 'preset', preset: 'today' },
        '2026-04-04T15:00:00.000Z',
        'America/Santiago',
      ),
    ).toEqual(santiagoApr4);
    expect(
      at(
        { type: 'relative', amount: 1, unit: 'day' },
        '2026-04-04T15:00:00.000Z',
        'America/Santiago',
      ),
    ).toEqual(santiagoApr4);

    expect(
      at(
        { type: 'preset', preset: 'today' },
        '2021-10-28T12:00:00.000Z',
        'Asia/Amman',
      ),
    ).toEqual(ammanOct28);
    expect(
      at(
        { type: 'preset', preset: 'tomorrow' },
        '2021-10-28T12:00:00.000Z',
        'Asia/Amman',
      ),
    ).toEqual(ammanOct29);
    expect(
      at(
        { type: 'relative', amount: 1, unit: 'day', direction: 'future' },
        '2021-10-28T12:00:00.000Z',
        'Asia/Amman',
      ),
    ).toEqual(ammanOct28);
    expect(
      at(
        { type: 'preset', preset: 'today' },
        '2021-10-29T12:00:00.000Z',
        'Asia/Amman',
      ),
    ).toEqual(ammanOct29);

    // Damascus 2001-09-30 is Sunday, end of September and end of Q3, with a
    // repeated 23:00 hour: week, month and quarter presets all reach 21:59:59.999Z.
    for (const preset of ['thisWeek', 'thisMonth', 'thisQuarter'] as const) {
      expect(
        at(
          { type: 'preset', preset },
          '2001-09-30T12:00:00.000Z',
          'Asia/Damascus',
        ).to,
      ).toBe('2001-09-30T21:59:59.999Z');
    }
  });

  it.each([
    ['Asia/Amman', '2021-10-29T00:00:00', '2021-10-28T21:00:00.000Z'],
    ['Europe/London', '2026-10-25T01:30:00', '2026-10-25T00:30:00.000Z'],
    ['Europe/Berlin', '2026-10-25T02:30:00', '2026-10-25T00:30:00.000Z'],
    ['America/New_York', '2026-11-01T01:30:00', '2026-11-01T05:30:00.000Z'],
    ['America/Santiago', '2026-04-04T23:30:00', '2026-04-05T02:30:00.000Z'],
  ])(
    'anchors a repeated wall clock to its first reading on either side of Greenwich (%s %s)',
    (zone, wall, expected) => {
      expect(anchorWall(dayjs.utc(wall), zone).toISOString()).toBe(expected);
    },
  );

  it('judges inversion against the real end of a fall-back day', () => {
    expect(
      invertedInEveryZone(
        '2026-04-05T03:30:00.000Z',
        '2026-04-04',
        'America/Santiago',
      ),
    ).toBe(false);
    expect(
      invertedInEveryZone(
        '2021-10-28T21:30:00.000Z',
        '2021-10-28',
        'Asia/Amman',
      ),
    ).toBe(true);
  });
});
