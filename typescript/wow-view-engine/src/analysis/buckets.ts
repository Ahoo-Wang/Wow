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

import type { AggregationDateUnit } from '@ahoo-wang/wow-client/dsl';
import type { AggregationDateUnitName } from '../model/index.js';
import { AggregationDateUnits } from '../model/index.js';

/*
 * Date-histogram buckets as instants: where one starts and ends in a zone,
 * and what a zone's wall clock shows. Drilling, the time axis and the
 * granularity all cut time here, so it is a leaf none of them owns.
 */

/** The instant a bucket starts, and the instant the next one does. */
export interface BucketRange {
  from: number;
  to: number;
}

const MS = {
  [AggregationDateUnits.SECOND]: 1000,
  [AggregationDateUnits.MINUTE]: 60_000,
  [AggregationDateUnits.HOUR]: 3_600_000,
} as const;
const DAY_MS = 24 * MS[AggregationDateUnits.HOUR];

/**
 * The bucket a date-histogram key names: `[from, to)` in epoch milliseconds,
 * where `to` is the next bucket's start in `timeZone`.
 *
 * Calendar units advance on the zone's wall clock — a month is the same day
 * of the next month, a week is seven days later — so a bucket that crosses a
 * daylight-saving change is as long as the calendar says, not 24 hours.
 * Clock units advance by their length; Wow cuts hours on the wall clock too,
 * which agrees except across the one hour a year that repeats or is skipped.
 */
export function bucketRange(
  unit: AggregationDateUnitName,
  start: number,
  timeZone: string,
): BucketRange {
  switch (unit) {
    case AggregationDateUnits.SECOND:
    case AggregationDateUnits.MINUTE:
    case AggregationDateUnits.HOUR:
      return { from: start, to: start + MS[unit] };
    default: {
      const wall = zonedParts(start, timeZone);
      // A day whose midnight was skipped starts at the transition, 01:00
      // say; the next starts at its own date's midnight, not at 01:00 too.
      const top =
        bucketStart(unit, start, timeZone) === start
          ? { ...wall, hour: 0, minute: 0, second: 0 }
          : wall;
      return { from: start, to: zonedToUtc(advance(top, unit), timeZone) };
    }
  }
}

/**
 * The start of the bucket of `unit` that holds `ms`, cut in `timeZone` the
 * way Wow cuts a date histogram: a calendar unit on the zone's wall clock —
 * a week from its Monday — an hour on the wall-clock hour, a minute and a
 * second by their length. The inverse of `bucketRange`'s question: that
 * one is given a bucket's start, this one any moment inside it.
 */
export function bucketStart(
  unit: AggregationDateUnitName,
  ms: number,
  timeZone: string,
): number {
  if (
    unit === AggregationDateUnits.SECOND ||
    unit === AggregationDateUnits.MINUTE
  )
    return Math.floor(ms / MS[unit]) * MS[unit];
  const wall = zonedParts(ms, timeZone);
  // An hour is cut back from the moment itself, by what its wall clock shows
  // past the hour, so it keeps that moment's offset: through `zonedToUtc`
  // the 01:00 read twice the night the clocks go back always named the
  // first one, and a moment in the second sat in a bucket that ended before
  // it (#5517). A zone half an hour off UTC is cut at its own top too.
  if (unit === AggregationDateUnits.HOUR)
    return (
      ms -
      wall.minute * MS[AggregationDateUnits.MINUTE] -
      wall.second * MS[AggregationDateUnits.SECOND] -
      (((ms % 1000) + 1000) % 1000)
    );
  const top = { ...wall, minute: 0, second: 0 };
  switch (unit) {
    case AggregationDateUnits.DAY:
      return zonedToUtc({ ...top, hour: 0 }, timeZone);
    case AggregationDateUnits.WEEK: {
      const weekday = new Date(
        Date.UTC(wall.year, wall.month - 1, wall.day),
      ).getUTCDay();
      // Monday is day 0 of an ISO week; Sunday is its sixth.
      const back = (weekday + 6) % 7;
      return zonedToUtc({ ...top, hour: 0, day: wall.day - back }, timeZone);
    }
    case AggregationDateUnits.MONTH:
      return zonedToUtc({ ...top, hour: 0, day: 1 }, timeZone);
    case AggregationDateUnits.QUARTER:
      return zonedToUtc(
        {
          ...top,
          hour: 0,
          day: 1,
          month: Math.floor((wall.month - 1) / 3) * 3 + 1,
        },
        timeZone,
      );
    case AggregationDateUnits.YEAR:
      return zonedToUtc({ ...top, hour: 0, day: 1, month: 1 }, timeZone);
  }
}

/** The calendar fields of a moment on one zone's clock. */
export interface WallClock {
  year: number;
  month: number;
  day: number;
  hour: number;
  minute: number;
  second: number;
}

function advance(
  wall: WallClock,
  unit: Exclude<
    AggregationDateUnitName,
    | typeof AggregationDateUnit.SECOND
    | typeof AggregationDateUnit.MINUTE
    | typeof AggregationDateUnit.HOUR
  >,
): WallClock {
  switch (unit) {
    case AggregationDateUnits.DAY:
      return { ...wall, day: wall.day + 1 };
    case AggregationDateUnits.WEEK:
      return { ...wall, day: wall.day + 7 };
    case AggregationDateUnits.MONTH:
      return { ...wall, month: wall.month + 1 };
    case AggregationDateUnits.QUARTER:
      return { ...wall, month: wall.month + 3 };
    case AggregationDateUnits.YEAR:
      return { ...wall, year: wall.year + 1 };
  }
}

/**
 * What a clock in `timeZone` shows at `ms`, as the instant that wall-clock
 * time is at UTC — the axis a wall-clock bucket key (`2026-09-18`) is read on.
 */
export function wallClockAt(ms: number, timeZone: string): number {
  return zonedToUtc(zonedParts(ms, timeZone), 'UTC');
}

/**
 * One wall-clock reader per zone, kept for the life of the page. Building an
 * `Intl.DateTimeFormat` costs far more than asking one: a result of ten
 * thousand days reads the clock three times a bucket, and a reader built for
 * each reading spent seconds there — three in Chromium, more in WebKit.
 */
const wallClocks = new Map<string, Intl.DateTimeFormat>();

function wallClockOf(timeZone: string): Intl.DateTimeFormat {
  let found = wallClocks.get(timeZone);
  if (!found) {
    found = new Intl.DateTimeFormat('en-US', {
      timeZone,
      hourCycle: 'h23',
      year: 'numeric',
      month: '2-digit',
      day: '2-digit',
      hour: '2-digit',
      minute: '2-digit',
      second: '2-digit',
    });
    wallClocks.set(timeZone, found);
  }
  return found;
}

/**
 * The calendar fields of `ms` on `timeZone`'s clock — the one reading every
 * caller that needs a zone's day or time asks, on the reader kept per zone
 * above (the same question used to be asked five ways, each building its own
 * formatter on every call).
 */
export function zonedParts(ms: number, timeZone: string): WallClock {
  const parts = wallClockOf(timeZone).formatToParts(new Date(ms));
  const read = (type: Intl.DateTimeFormatPartTypes) =>
    Number(parts.find(part => part.type === type)?.value ?? '0');
  return {
    year: read('year'),
    month: read('month'),
    day: read('day'),
    hour: read('hour'),
    minute: read('minute'),
    second: read('second'),
  };
}

/** `YYYY-MM-DD` of `ms` on `timeZone`'s clock. */
export function zonedDay(ms: number, timeZone: string): string {
  const { year, month, day } = zonedParts(ms, timeZone);
  return `${String(year).padStart(4, '0')}-${pad2(month)}-${pad2(day)}`;
}

/** `HH:mm` of `ms` on `timeZone`'s clock. */
export function zonedTime(ms: number, timeZone: string): string {
  const { hour, minute } = zonedParts(ms, timeZone);
  return `${pad2(hour)}:${pad2(minute)}`;
}

function pad2(part: number): string {
  return String(part).padStart(2, '0');
}

/**
 * The instant a wall-clock time in `timeZone` names. `Date.UTC` carries an
 * overflowing day or month into the next, which is what `advance` relies on.
 * Offsets are probed 24 hours either side so a repeated hour keeps its earlier
 * reading on either side of Greenwich. A time a transition skips settles at
 * the transition, as Wow's `DateBuckets` cuts it: neither offset reads the
 * wall clock back, so it is taken in the offset before the change, which moves
 * it forward by the gap (00:00 in America/Santiago on 7 September 2025 is
 * 01:00 -03:00).
 */
function zonedToUtc(wall: WallClock, timeZone: string): number {
  const asUtc = Date.UTC(
    wall.year,
    wall.month - 1,
    wall.day,
    wall.hour,
    wall.minute,
    wall.second,
  );
  const offsetAt = (ms: number) => {
    const there = zonedParts(ms, timeZone);
    return (
      Date.UTC(
        there.year,
        there.month - 1,
        there.day,
        there.hour,
        there.minute,
        there.second,
      ) - ms
    );
  };
  const before = offsetAt(asUtc - DAY_MS);
  const after = offsetAt(asUtc + DAY_MS);
  const earlier = asUtc - before;
  if (before === after || offsetAt(earlier) === before) return earlier;
  const later = asUtc - after;
  if (offsetAt(later) === after) return later;
  // A skipped time: take the offset before the transition, moving forward by
  // the gap, matching DateBuckets.
  return earlier;
}
