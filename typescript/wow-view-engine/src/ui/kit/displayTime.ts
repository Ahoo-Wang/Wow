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
 * What a surface adds to how a time reads (`runtime/reading/time.ts`): the
 * short reading a table cell writes (`tableTime`), the clock a condition's
 * times are read on (`onItsClock`), and the two readings a file name and a
 * 「更新于」 line need (`isoDay`, `readingTime`) — every one through the same
 * cache of formatters (`format`), so a page of times builds each formatter
 * once.
 */

import { hostTimeZone } from '../../analysis/timeAxis.js';
import { resolveDateTimeRange } from '../../filter/index.js';
import { isValidTimeZone } from '../../filter/time.js';
import type {
  DisplayContext,
  DisplayField,
} from '../../runtime/reading/display.js';
import {
  format,
  formatter,
  gregorianYear,
  readTime,
} from '../../runtime/reading/time.js';

/**
 * Module-internal tag on `Surface`'s `display` object carrying the reactive
 * current calendar year (`useCalendarYear`): keeps `tableTime` in sync with
 * `Surface` under the React Compiler without a render-time `clock.now()`
 * read (#8206).
 */
export const CURRENT_YEAR = Symbol('currentYear');

/**
 * A time as a table cell writes it: short, and numeric where the language
 * writes it so — `09-17 21:19` in Chinese, `Sep 17, 9:19 PM` in English —
 * with the year only when it is not the current one (`2025-09-17 21:19`,
 * `Sep 17, 2025, 9:19 PM`), and the seconds only when the column asks for
 * them (`timePrecision: 'second'`). `undefined` for anything that is not a
 * moment read as a `datetime`, or a day that names no time of day, which
 * reads as `displayValue` says.
 *
 * The whole time, seconds and year included, is what `displayValue` says,
 * and the cell carries it as its title (second review R2-23: two columns of
 * 「2026年9月17日 21:19:08」 were 360px of a 1440px table).
 */
export function tableTime(
  value: unknown,
  field: DisplayField,
  context: DisplayContext,
): string | undefined {
  if (
    value === null ||
    value === undefined ||
    (field.cell ?? field.kind) !== 'datetime' ||
    field.dateUnit !== undefined ||
    field.datePart !== undefined ||
    (field.options !== undefined && field.options.length > 0)
  )
    return undefined;
  const time = readTime(value, context.timeZone, field.timeUnit);
  if (!time || time.dayOnly) return undefined;
  const currentYear =
    (context as { [CURRENT_YEAR]?: string })[CURRENT_YEAR] ??
    yearOf(context.clock?.now() ?? new Date(), context.timeZone);
  const thisYear = yearOf(time.date, time.timeZone) === currentYear;
  const seconds = field.timePrecision === 'second';
  if (writesNumeric(context.locale)) {
    const parts = numericParts(time.date, time.timeZone);
    const day = `${parts.month}-${parts.day}`;
    const clock = `${parts.hour}:${parts.minute}${seconds ? `:${parts.second}` : ''}`;
    return `${thisYear ? day : `${parts.year}-${day}`} ${clock}`;
  }
  return format(time.date, context.locale, {
    ...(thisYear ? {} : { year: 'numeric' }),
    month: 'short',
    day: 'numeric',
    hour: 'numeric',
    minute: '2-digit',
    ...(seconds ? { second: '2-digit' } : {}),
    timeZone: time.timeZone,
  });
}

/**
 * What a condition says of its dates, and whose clock it says them on where
 * that is not the surface's: 「9:00 AM ~ 11:59:59 AM China Time」. A date
 * pressed or brushed in a chart keeps the zone the chart was cut in, and the
 * rows beside it read on the surface's clock: unnamed, nine o'clock in
 * Shanghai stood in London over rows of two o'clock that do meet it. The
 * date control's button and the applied bar both say it through here. `at` is
 * one of the dates said, since a zone may once have gone by another name; the
 * name is the one it keeps through a clock change, true of both ends.
 */
export function onItsClock(
  said: string,
  at: unknown,
  timeZone: string | undefined,
  context: DisplayContext,
): string {
  const time = readTime(at, timeZone);
  if (
    !time ||
    timeZone === undefined ||
    timeZone === (context.timeZone ?? hostTimeZone())
  )
    return said;
  const name = formatter(context.locale, {
    timeZone,
    timeZoneName: 'shortGeneric',
  })
    .formatToParts(time.date)
    .find(part => part.type === 'timeZoneName');
  return name ? `${said} ${name.value}` : said;
}

/** The Gregorian year of a moment on a clock. */
export function yearOf(date: Date, timeZone: string | undefined): string {
  return format(date, 'en-US', gregorianYear(timeZone));
}

/**
 * Milliseconds from `now` until the start of the next local calendar day or
 * year in `timeZone` (the host's zone when omitted or invalid).
 */
export function msUntilNext(
  unit: 'day' | 'year',
  now: Date,
  timeZone: string | undefined,
): number {
  const zone =
    timeZone && isValidTimeZone(timeZone)
      ? timeZone
      : Intl.DateTimeFormat().resolvedOptions().timeZone;
  const preset = unit === 'day' ? 'tomorrow' : 'nextYear';
  const next = Date.parse(
    resolveDateTimeRange({ type: 'preset', preset }, now, zone).from,
  );
  return Math.max(1, next - now.getTime());
}

/**
 * Whether the language writes a short date in numbers: Chinese writes
 * 「09-17 21:19」 where English writes a month's name.
 */
function writesNumeric(locale: string | undefined): boolean {
  const resolved = formatter(locale, {}).resolvedOptions().locale;
  return resolved.split('-')[0] === 'zh';
}

/** A moment's calendar and clock fields, two digits each, on a 24-hour clock. */
function numericParts(
  date: Date,
  timeZone: string | undefined,
): Record<'year' | 'month' | 'day' | 'hour' | 'minute' | 'second', string> {
  const parts = formatter('en-US', {
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
    second: '2-digit',
    hourCycle: 'h23',
    calendar: 'gregory',
    timeZone,
  }).formatToParts(date);
  const part = (type: Intl.DateTimeFormatPartTypes) =>
    parts.find(one => one.type === type)?.value ?? '';
  return {
    year: part('year'),
    month: part('month'),
    day: part('day'),
    hour: part('hour'),
    minute: part('minute'),
    second: part('second'),
  };
}

/**
 * One day as `2026-09-20`, on the surface's clock.
 *
 * `en-CA` is what writes a date in that order whatever the host's language,
 * and the calendar is pinned to the Gregorian one: a file named for a Hijri
 * day would sort beside nothing and name a day the data is not filed under.
 * It is the zone the surface shows times in, so the day in the file's name is
 * the day its rows read as.
 */
export function isoDay(date: Date, context: DisplayContext): string {
  return format(date, 'en-CA', {
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
    calendar: 'gregory',
    timeZone: context.timeZone,
  });
}

/**
 * When something was read, as a reader glances at it (「更新于 10:32」): the
 * time of day on the surface's clock, in its language, and the date before
 * it once that was not today — a board left open overnight must not pass
 * yesterday's numbers off as this morning's.
 */
export function readingTime(
  at: Date,
  now: Date | string,
  context: DisplayContext,
): string {
  const today =
    isoDay(at, context) ===
    (typeof now === 'string' ? now : isoDay(now, context));
  return format(at, context.locale, {
    ...(today ? {} : { dateStyle: 'medium' }),
    timeStyle: 'short',
    timeZone: context.timeZone,
  });
}
