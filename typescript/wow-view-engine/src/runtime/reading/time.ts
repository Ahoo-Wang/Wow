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

import {
  AggregationDateUnits,
  type AggregationDateUnitName,
  type EpochTimeUnit,
} from '../../model/index.js';
import { readInstant } from '../../filter/index.js';

/**
 * A time and the zone to show it in. An instant shows in `timeZone`. A
 * wall-clock string is read as if at UTC and shown in UTC, which prints it as
 * written whatever zone is in force: `2026-09-18` stays the 18th in Los
 * Angeles, and `09:30` stays 09:30 in a browser on another clock.
 *
 * `dayOnly` says the string carried no time of day, which is a meaning and
 * not a gap: a bound written as a calendar day stands for the whole of it.
 */
export function readTime(
  value: unknown,
  timeZone: string | undefined,
  unit?: EpochTimeUnit,
): { date: Date; timeZone: string | undefined; dayOnly?: true } | undefined {
  // The date kind's own reader, so what a cell shows and what the record
  // kernel calls a column's earliest are the same reading of the same value.
  const instant = readInstant(value, unit);
  if (!instant) return undefined;
  const date = new Date(instant.ms);
  if (!instant.wallClock) return { date, timeZone };
  return instant.dayOnly
    ? { date, timeZone: 'UTC', dayOnly: true }
    : { date, timeZone: 'UTC' };
}

/**
 * A bucket key as the bucket it starts: a day, a month, a quarter.
 *
 * Years, quarters and months are cut on the Gregorian calendar, so they are
 * named in it whatever calendar the language would pick: a Persian or a Hijri
 * month would name a period the bucket does not cover. The quarter is counted in digits a
 * number can be read from, not in the language's numerals.
 */
export function bucket(
  date: Date,
  unit: AggregationDateUnitName,
  timeZone: string | undefined,
  locale: string | undefined,
): string {
  switch (unit) {
    case AggregationDateUnits.YEAR:
      return format(date, locale, gregorianYear(timeZone));
    case AggregationDateUnits.QUARTER: {
      const month = Number(
        format(date, 'en-US', { month: 'numeric', timeZone }),
      );
      const quarter = Math.floor((month - 1) / 3) + 1;
      return `${format(date, locale, gregorianYear(timeZone))} Q${quarter}`;
    }
    case AggregationDateUnits.MONTH:
      return format(date, locale, {
        ...gregorianYear(timeZone),
        month: 'long',
      });
    case AggregationDateUnits.WEEK:
    case AggregationDateUnits.DAY:
      return format(date, locale, { dateStyle: 'medium', timeZone });
    case AggregationDateUnits.HOUR:
    case AggregationDateUnits.MINUTE:
      return format(date, locale, {
        dateStyle: 'medium',
        timeStyle: 'short',
        timeZone,
      });
    case AggregationDateUnits.SECOND:
      return format(date, locale, {
        dateStyle: 'medium',
        timeStyle: 'medium',
        timeZone,
      });
  }
}

export function gregorianYear(
  timeZone: string | undefined,
): Intl.DateTimeFormatOptions {
  return { year: 'numeric', calendar: 'gregory', timeZone };
}

export function format(
  date: Date,
  locale: string | undefined,
  options: Intl.DateTimeFormatOptions,
): string {
  return formatter(locale, options).format(date);
}

const formatters = new Map<string, Intl.DateTimeFormat>();

/**
 * A formatter per locale and options, built once: a table formats every cell
 * of a page, and building one is the expensive part. A bad setting never
 * leaves the value unshown. An unknown language gives way first, since a time
 * on the wrong clock is wrong where one in the runtime's language is only
 * foreign; then an unknown zone; and the runtime's own is the last resort.
 */
export function formatter(
  locale: string | undefined,
  options: Intl.DateTimeFormatOptions,
): Intl.DateTimeFormat {
  const key = JSON.stringify([locale ?? null, options]);
  let found = formatters.get(key);
  if (!found) {
    const anyZone = { ...options, timeZone: undefined };
    found =
      build(locale, options) ??
      build(undefined, options) ??
      build(locale, anyZone) ??
      new Intl.DateTimeFormat(undefined, anyZone);
    formatters.set(key, found);
  }
  return found;
}

function build(
  locale: string | undefined,
  options: Intl.DateTimeFormatOptions,
): Intl.DateTimeFormat | undefined {
  try {
    return new Intl.DateTimeFormat(locale, options);
  } catch {
    return undefined;
  }
}
