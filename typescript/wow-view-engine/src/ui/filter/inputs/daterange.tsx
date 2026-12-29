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

import { zonedDay, zonedParts, zonedTime } from '../../../analysis/index.js';
import { hostTimeZone } from '../../../analysis/timeAxis.js';
import { CalendarIcon } from 'lucide-react';
import { useCallback, useLayoutEffect, useMemo, useRef, useState } from 'react';
import type { DateRange } from 'react-day-picker';
import { overlaid, type FilterValue } from '../../../model/index.js';
import {
  isValidTimeZone,
  writeValue,
  type AbsoluteDateTimeValue,
} from '../../../filter/index.js';
import { Button } from '../../components/button.js';
import { SurfaceCalendar } from './calendar.js';
import { TimeOfDay } from './time.js';
import { Popover, PopoverTrigger } from '../../components/popover.js';
import { PopoverContent } from '../../kit/popups.js';
import { onItsClock } from '../../kit/displayTime.js';
import { useViewMessages } from '../../kit/MessagesProvider.js';
import {
  displayValue,
  type DisplayContext,
} from '../../../runtime/reading/display.js';
import { useSurfaceDisplay } from '../../kit/ViewSurface.js';

/**
 * A day, or the two ends of a span of them, off a calendar — with the time
 * of day beside it where the field carries one.
 *
 * One component for both because a range is the same calendar with a second
 * bound: `dateRange` picks two, `date` picks one, and the trigger reads back
 * whichever it has. The time of day belongs to the same control rather than
 * to a second one: the calendar and the clock are two halves of one bound,
 * and either of them writes the whole value once (D17-1).
 */
export function AbsoluteDate({
  value,
  onChange,
  label,
  disabled,
  invalid,
  range,
  withTime,
  edge = 'start',
  oneDay = false,
}: {
  value: AbsoluteDateTimeValue;
  onChange(value: FilterValue): void;
  label: string;
  disabled?: boolean;
  /** Whether the condition this date belongs to has been refused. */
  invalid?: boolean;
  range: boolean;
  withTime: boolean;
  /** Which edge of a stored two-bound value a single-bound control shows (`'end'` for `LTE`). */
  edge?: 'start' | 'end';
  /**
   * One whole day, as a one-day filter holds it: the day picked is both
   * ends (`DashboardField.oneDay`), never 「from this day on」.
   */
  oneDay?: boolean;
}) {
  const messages = useViewMessages();
  const surface = useSurfaceDisplay();
  // The kernel reads a bound without an offset, which is what `put` writes,
  // in the zone the condition names and in the surface's only without one
  // (`resolveDateTimeRange`). So both ends are shown in that zone as well:
  // shown on the surface's clock, an edit moved them by the hours between
  // the two zones (#10673). A zone nobody knows is the validator's to
  // refuse; the condition is still drawn, for it to be put right.
  const display =
    value.timeZone !== undefined && isValidTimeZone(value.timeZone)
      ? { ...surface, timeZone: value.timeZone }
      : surface;
  const blank = messages.label('label.date.pick');
  // A stored `LTE` holding both ends is read and shown by its `to`, matching
  // `resolveDateTimeBound` and the applied bar (#10842).
  const startStored =
    range || oneDay || edge !== 'end' ? value.from : (value.to ?? value.from);
  const from = readBound(startStored, withTime, display.timeZone);
  const to = readBound(value.to, withTime, display.timeZone);

  /**
   * One submission for the whole control, whichever half moved. An end whose
   * day and time are the ones read stays as it is stored: a wall clock cannot
   * say which of the two it was in the hour a clock set back reads twice, so
   * written back from the boxes it moved by that hour, and the button read
   * the same. A bound with no day is no bound — a calendar with nothing left
   * on it blanks the leaf rather than leaving the pill asking something the
   * user has just taken back.
   */
  const put = (next: { from?: DayTime; to?: DayTime }) => {
    const start = next.from ?? from;
    const end = next.to ?? to;
    if (start.day === '') {
      onChange(null);
      return;
    }
    onChange(
      writeValue(
        range
          ? onOneClock(
              overlaid(value, {
                from: storeBound(start, from, value.from),
                to: end.day === '' ? undefined : storeBound(end, to, value.to),
              }),
              display.timeZone,
            )
          : oneDay
            ? overlaid(value, {
                from: storeBound(start),
                to: storeBound(start),
              })
            : overlaid(value, {
                from: storeBound(start, from, startStored),
                to: undefined,
              }),
      ),
    );
  };

  // The registry's calendar draws its parts as components made anew on each
  // of its renders, so every render of it is a fresh calendar: the day under
  // the pointer and the focus inside the grid gone. A board renders often —
  // its panels answering, a refresh — so the calendar is held to its own
  // inputs: the days picked, and a pick that reads the latest bounds.
  const pickRange = (selected: DateRange | undefined) =>
    put({
      from: { ...from, day: dayOf(selected?.from) },
      to: { ...to, day: dayOf(selected?.to) },
    });
  // One day picked is the whole answer where there is no time to set: the
  // calendar closes and the keyboard is back on this control, rather than
  // left inside a grid the board's next render took away (R2-41).
  const [open, setOpen] = useState(false);
  const pickDay = (selected: Date | undefined) => {
    put({ from: { ...from, day: dayOf(selected) } });
    if (!withTime && selected !== undefined) setOpen(false);
  };
  const picks = useRef({ range: pickRange, day: pickDay });
  useLayoutEffect(() => {
    picks.current = { range: pickRange, day: pickDay };
  });
  const onRange = useCallback(
    (selected: DateRange | undefined) => picks.current.range(selected),
    [],
  );
  const onDay = useCallback(
    (selected: Date | undefined) => picks.current.day(selected),
    [],
  );
  const days = useMemo(
    () => ({ from: parseDay(from.day), to: parseDay(to.day) }),
    [from.day, to.day],
  );
  const day = useMemo(() => parseDay(from.day), [from.day]);
  // The month the calendar opens on: the value's own, so a day picked in
  // March is shown in March and not wherever today happens to be. Given as
  // the starting month only, so the user still pages freely; with nothing
  // picked the library opens on today.
  const opensOn = range ? (days.from ?? days.to) : day;
  // What the trigger shows. A range of one day is that day: 「9月21日 –
  // 9月21日」 said it twice, and read as a span.
  const shown = onItsClock(
    formatDate(startStored, withTime, blank, display) +
      (range && !(value.from !== '' && value.to === value.from)
        ? ` – ${formatDate(value.to, withTime, blank, display)}`
        : ''),
    startStored,
    display.timeZone,
    surface,
  );

  return (
    <Popover open={open} onOpenChange={setOpen}>
      <PopoverTrigger
        // No wider than what holds it: two dates, with their times or a zone,
        // outgrow a phone's strip, and the button then ran under the negation
        // and the ✕ beside it. Its text gives way; the name below still says
        // the whole of it.
        render={
          <Button
            variant="outline"
            size="sm"
            disabled={disabled}
            className="fve:max-w-full fve:min-w-0"
          />
        }
        // The field, then what the button shows: a name of the field alone
        // left out the value a reader sees on it, and the name has to hold
        // the visible text (WCAG 2.5.3) — 「创建时间：9月21日 – 9月28日」.
        aria-label={messages.label('label.date.picked', {
          field: label,
          value: shown,
        })}
        aria-invalid={invalid}
      >
        <CalendarIcon data-icon="inline-start" />
        <span className="fve:truncate">{shown}</span>
      </PopoverTrigger>
      {/* Base UI gives a popover `role="dialog"`, and a dialog with no name
          is one axe reports and a screen reader announces as nothing at all.
          The control's own name is the right one: the calendar and the clock
          in here are two halves of that one value. */}
      {/* Sized by what is in it, with a floor. `w-auto` alone gave the
          popover the calendar's own 212px — narrower than the 235px trigger
          that opened it — and the clock under it was laid out in what a grid
          of day numbers happened to leave: 「起始时刻」 wrapped mid-word in
          48px and the hint ran to three lines. The floor is the calendar's
          own width (7 cells plus its padding), so nothing below it is sized
          by the grid above it. */}
      <PopoverContent
        className="fve:w-auto fve:min-w-[17rem] fve:p-0"
        aria-label={label}
      >
        {range ? (
          <SurfaceCalendar
            mode="range"
            autoFocus
            selected={days}
            defaultMonth={opensOn}
            onSelect={onRange}
          />
        ) : (
          <SurfaceCalendar
            mode="single"
            autoFocus
            selected={day}
            defaultMonth={opensOn}
            onSelect={onDay}
          />
        )}
        {withTime && (
          <TimeOfDay
            range={range}
            disabled={disabled}
            from={from}
            to={to}
            onFrom={time => put({ from: { ...from, time } })}
            onTo={time => put({ to: { ...to, time } })}
            onClear={() =>
              put({ from: { ...from, time: '' }, to: { ...to, time: '' } })
            }
          />
        )}
      </PopoverContent>
    </Popover>
  );
}

/**
 * One bound as the two controls hold it: the calendar day, and the time of
 * day when the bound names one. An empty `time` is the interval reading —
 * the whole day — and not midnight.
 */
interface DayTime {
  /** `2026-01-31`, or `''` while nothing is picked. */
  day: string;
  /**
   * `15:30`, or `''` when the bound names only a day. The boxes show the
   * hour and the minute, and a time typed in them ends there; until one is
   * typed, the seconds that are stored stay on it (`23:59:59.999`), so a
   * change of the day leaves them be (#9962).
   */
  time: string;
}

/**
 * A day and a time with no offset: `2026-01-31`, `2026-01-31T15:30`,
 * `2026-01-31T15:30:00.250`. Its dashes sit between the date's fields, never
 * before a trailing `HH:mm`, so it is never an offset. Seconds of zero say
 * nothing the minute does not, and are not read.
 */
const WALL_CLOCK =
  /^(\d{4}-\d{2}-\d{2})(?:[T ](\d{2}:\d{2})(?::00(?:\.0+)?|(:\d{2}(?:\.\d+)?))?)?$/;

/**
 * A stored bound as the controls read it.
 *
 * A wall-clock string is taken field by field: `new Date('2026-01-31')`
 * reads it as UTC midnight, which west of Greenwich is the evening of the
 * 30th. An instant that names its own offset — what this editor used to
 * store, what a press on a chart's date writes, and what a host's own config
 * may hold — is shown on the clock of `zone`, so the day and the time are the
 * ones the user sees beside it.
 *
 * A field that carries no time of day has none whatever its stored string
 * says: there is no control for it, so keeping one would write it back
 * invisibly, and a plain date field would come out of this editor asking for
 * midnight instead of for the day.
 */
export function readBound(
  text: string | undefined,
  withTime: boolean,
  zone: string | undefined,
): DayTime {
  if (!text) return { day: '', time: '' };
  const wall = WALL_CLOCK.exec(text);
  const read = wall
    ? {
        day: wall[1],
        time: `${wall[2] ?? ''}${wall[3] ?? ''}`,
      }
    : instantAt(text, zone);
  return withTime ? read : { day: read.day, time: '' };
}

/**
 * An instant that names its own offset, on the clock of the condition's own
 * zone or else the surface's — the zone the trigger beside it reads the same
 * instant in (`formatDate`). Read on the browser's, a view pinned to
 * `Asia/Shanghai` showed a London reader the London hour in the boxes and
 * the Shanghai hour on the trigger, and a time edited there went back as a
 * Shanghai wall clock eight hours off (R2-103). Without a zone of its own
 * the surface's clock is the browser's.
 */
function instantAt(text: string, zone = hostTimeZone()): DayTime {
  const parsed = new Date(text);
  const ms = parsed.getTime();
  if (Number.isNaN(ms)) return { day: '', time: '' };
  const minute = zonedTime(ms, zone);
  const past = `${pad(zonedParts(ms, zone).second)}.${pad(parsed.getMilliseconds(), 3)}`;
  return {
    day: zonedDay(ms, zone),
    time: past === '00.000' ? minute : `${minute}:${past}`,
  };
}

/**
 * A bound as stored: the day the user pointed at, and the time beside it
 * when one was given, both from the local calendar fields and with no
 * offset. It names a time on a clock rather than a moment, which is what
 * lets the kernel resolve it in the runtime's or the condition's zone. A time
 * still the one `read` from `stored`, on the same day, is `stored` itself; a
 * bound that shows no time is its day, whatever time is stored.
 *
 * `toISOString()` pinned local midnight to UTC with a `Z`, which the kernel
 * rightly takes as one fixed moment — no zone ever applied, no interval
 * reading for an empty time, and a range's last day fell off the end.
 */
function storeBound(bound: DayTime, read?: DayTime, stored?: string): string {
  if (bound.time === '') return bound.day;
  return stored && bound.day === read?.day && bound.time === read.time
    ? stored
    : `${bound.day}T${bound.time}`;
}

/**
 * A range whose one end is an instant, kept as stored, and whose other is a
 * time on a clock, with the `zone` its boxes were read in beside them where it
 * named none. An instant is one moment for everybody: with the other end on
 * each reader's own clock, the range was of another length for each of them,
 * and turned around for some.
 */
function onOneClock(
  value: AbsoluteDateTimeValue,
  zone = hostTimeZone(),
): AbsoluteDateTimeValue {
  const { from, to, timeZone } = value;
  return timeZone === undefined &&
    to !== undefined &&
    WALL_CLOCK.test(from) !== WALL_CLOCK.test(to)
    ? { ...value, timeZone: zone }
    : value;
}

/** A stored day as the `Date` the calendar selects by. */
function parseDay(day: string): Date | undefined {
  if (day === '') return undefined;
  const [year, month, date] = day.split('-').map(Number);
  return new Date(year, month - 1, date);
}

function dayOf(date?: Date): string {
  if (!date) return '';
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}`;
}

function pad(part: number, digits = 2): string {
  return String(part).padStart(digits, '0');
}

/**
 * A bound as the trigger reads it back.
 *
 * It formats the value **as stored** rather than the `Date` the calendar
 * holds, and through the surface's own formatter: `toLocaleString()` takes
 * the browser's language and the browser's clock, so the same condition read
 * one way in the picker and another in the applied bar, the pill's summary
 * and the table cell beside it — a view pinned to `Asia/Shanghai` showed a
 * London reader the London hour of the moment they had just picked in
 * Shanghai. `displayValue` is the one rule for both shapes stored here: an
 * instant reads in the zone the boxes read it in, as the applied bar reads
 * it (`FilterSummaryValue`), and a bare `2026-01-31` reads as the 31st on
 * every clock there is.
 */
function formatDate(
  stored: string | undefined,
  withTime: boolean,
  blank: string,
  display: DisplayContext,
): string {
  if (!stored) return blank;
  return (
    displayValue(
      stored,
      { cell: withTime ? 'datetime' : 'date', timePrecision: 'minute' },
      display,
    ) ?? blank
  );
}
