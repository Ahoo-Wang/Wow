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
 * What a date condition says of its value in the applied bar: the English
 * phrase, and the parts `/ui` words it from.
 */

import type { Dayjs } from 'dayjs';
import {
  AggregationDateUnits,
  FilterOperators,
  type AggregationDateUnitName,
  type FilterOperatorName,
} from '../../model/index.js';
import type { FilterSummaryValue } from '../describe.js';
import {
  anchorWall,
  DATE_ONLY,
  isValidTimeZone,
  periodOf,
  resolveDateTimeBound,
  wallIn,
  type RangeEdge,
} from '../time.js';
import type {
  AbsoluteDateTimeValue,
  DateTimeFilterValue,
  RelativeDateTimeValue,
} from '../values.js';

/** The window a value names, as a phrase and as parts: for `BETWEEN`. */
export function describeWindow(value: DateTimeFilterValue): DescribedValue {
  switch (value.type) {
    case 'absolute':
      // An upper edge nobody gave is not a range with one side missing: the
      // compiler emits `filter.gte(from)`, so the condition in force is a
      // `GTE` and the summary says the operator that actually ran. `from` is
      // never missing — `isDateTimeFilterValue` refuses a value without one,
      // so that shape reaches `describe` as unreadable rather than as a
      // range with a hole in it.
      return value.to === undefined
        ? {
            text: `from ${edgeWords(value, 'start')}`,
            operator: FilterOperators.GTE,
            value: { kind: 'text', value: value.from, ...ownZone(value) },
          }
        : {
            text: edgeWords(value, 'start', 'end'),
            value: rangeParts(value.from, value.to, ownZone(value)),
          };
    case 'relative':
      // Reading "last 7 days" beside a query that ran forwards would be worse
      // than saying nothing: the summary bar is where a user checks what is
      // actually in force.
      return {
        text: `${value.direction === 'future' ? 'next' : 'last'} ${unitsOf(value)}`,
        value: relativeParts(value, 'window'),
      };
    case 'preset':
      return {
        text: describePreset(value),
        value: { kind: 'preset', preset: value.preset },
      };
  }
}

/**
 * The zone a condition names, as a part of its summary: the clock its bounds
 * are read out on. None where it names none, or one nobody knows, which the
 * validator refuses and no clock can be read in.
 */
function ownZone({ timeZone }: AbsoluteDateTimeValue): { timeZone?: string } {
  return timeZone !== undefined && isValidTimeZone(timeZone)
    ? { timeZone }
    : {};
}

/**
 * The edges of an absolute value in English. Where the condition names its
 * zone, that is said, and each edge is the moment the query compares with, on
 * that zone's clock: of a range pressed in a chart one end may be typed since
 * and the other still the `…Z` it was, and as stored 「10:00 ~ 03:59Z」 ends
 * before it begins. The offset tells apart the two readings of an hour that a
 * clock set back runs through twice. Whole days are said as days.
 */
function edgeWords(
  value: AbsoluteDateTimeValue,
  ...edges: readonly RangeEdge[]
): string {
  const { timeZone } = ownZone(value);
  const stored = edges.map(edge => storedEdge(value, edge));
  if (timeZone === undefined) return stored.join(' ~ ');
  const said = stored.every(text => DATE_ONLY.test(text))
    ? stored
    : edges.map(edge =>
        onClock(
          resolveDateTimeBound(value, new Date(0), timeZone, edge),
          timeZone,
        ),
      );
  return `${said.join(' ~ ')} (${timeZone})`;
}

/** The bound as stored: the one date for either edge, when it has only one. */
function storedEdge(value: AbsoluteDateTimeValue, edge: RangeEdge): string {
  return edge === 'start' ? value.from : (value.to ?? value.from);
}

/** An instant on a zone's clock, `2026-09-01T11:59:59.999+08:00`. */
function onClock(instant: string, timeZone: string): string {
  const ms = Date.parse(instant);
  const wall = Number.isNaN(ms) ? undefined : wallIn(ms, timeZone);
  // Text that names no moment is the validator's to report, and the last
  // instants a `Date` holds have no time on a clock ahead of theirs.
  if (!wall?.isValid()) return instant;
  const offset = wall.valueOf() - ms;
  const clock = wall.toISOString().replace(/(?:(?::00)?\.000)?Z$/, '');
  const ahead = new Date(Math.abs(offset)).toISOString().slice(11, 16);
  return `${clock}${offset < 0 ? '-' : '+'}${ahead}`;
}

/**
 * Two bounds, the one period they are exactly, or the whole periods they
 * run over — which only a range that says its zone can be: without one,
 * whose calendar the day is on is the engine's to say at compile time, and
 * this reading has no engine.
 */
function rangeParts(
  from: string,
  to: string,
  { timeZone }: { timeZone?: string },
): FilterSummaryValue {
  if (timeZone === undefined) return { kind: 'range', from, to };
  const unit = periodOf(from, to, timeZone);
  if (unit !== null) return { kind: 'period', unit, from, timeZone };
  const stretch = stretchOf(from, to, timeZone);
  return stretch === null
    ? { kind: 'range', from, to, timeZone }
    : { kind: 'periods', ...stretch, from, timeZone };
}

/**
 * The periods a stretch may run over, coarsest first, as dayjs steps them.
 * A week is left out: seven days from any midnight are a week (`periodOf`),
 * so a stretch of them is a stretch of days, and reads as one.
 */
const STRETCH_UNITS = [
  [AggregationDateUnits.YEAR, 1, 'year'],
  [AggregationDateUnits.QUARTER, 3, 'month'],
  [AggregationDateUnits.MONTH, 1, 'month'],
  [AggregationDateUnits.DAY, 1, 'day'],
] as const;

/**
 * Whether a range runs over whole periods of one unit, more than one of
 * them — the first one's start to the last one's end — and where the last
 * one starts: what a brushed stretch of a date axis opens its records under
 * (D33 Q52), which reads as 「9月1日 ～ 9月3日」 rather than as two instants
 * to the millisecond. Stepped on the zone's wall clock, as a bucket is, so a
 * stretch across a clock change is still whole days. `null` for anything
 * else, one period included (`periodOf` says that one).
 */
function stretchOf(
  from: string,
  to: string,
  timeZone: string,
): { unit: AggregationDateUnitName; last: string } | null {
  const value = { type: 'absolute', from, to, timeZone } as const;
  const epoch = new Date(0);
  const start = Date.parse(
    resolveDateTimeBound(value, epoch, timeZone, 'start'),
  );
  const end = Date.parse(resolveDateTimeBound(value, epoch, timeZone, 'end'));
  if (Number.isNaN(start) || Number.isNaN(end) || end <= start) return null;
  const wall = (ms: number) => wallIn(ms, timeZone);
  const inZone = (time: Dayjs) => anchorWall(time, timeZone).valueOf();
  for (const [unit, step, by] of STRETCH_UNITS) {
    const last = inZone(wall(end + 1).subtract(step, by));
    const firstEnd = inZone(wall(start).add(step, by)) - 1;
    if (last <= start || firstEnd >= end) continue;
    if (
      periodOf(
        new Date(start).toISOString(),
        new Date(firstEnd).toISOString(),
        timeZone,
      ) === unit &&
      periodOf(
        new Date(last).toISOString(),
        new Date(end).toISOString(),
        timeZone,
      ) === unit
    )
      return { unit, last: new Date(last).toISOString() };
  }
  return null;
}

/** The English phrase a bound or a window reads as, and the parts behind it. */
interface DescribedValue {
  text: string;
  value: FilterSummaryValue;
  /** Set where the condition in force is not the one the leaf spells. */
  operator?: FilterOperatorName;
}

function relativeParts(
  value: DateTimeFilterValue & { type: 'relative' },
  bound: 'window' | 'instant',
): FilterSummaryValue {
  return {
    kind: 'relative',
    amount: value.amount,
    unit: value.unit,
    direction: value.direction ?? 'past',
    bound,
  };
}

/** The far edge of a relative window, as `describeBound` says it. */
function boundWords(value: DateTimeFilterValue & { type: 'relative' }): string {
  const future = value.direction === 'future';
  if (value.unit === 'hour')
    return `${unitsOf(value)} ${future ? 'ahead' : 'ago'}`;
  return `the ${future ? 'end of the next' : 'start of the last'} ${unitsOf(value)}`;
}

/**
 * The one instant a single-bound operator compares against, as a phrase.
 * It follows `resolveDateTimeBound`: a relative value stands on its window's
 * far edge — "on or after the start of the last 7 days" — where "last 7
 * days" would read as the window the query does not run over.
 */
export function describeBound(
  value: DateTimeFilterValue,
  operator: FilterOperatorName,
): DescribedValue {
  const side =
    operator === FilterOperators.GTE ? 'on or after' : 'on or before';
  switch (value.type) {
    case 'absolute': {
      // The bound the operator asks for: a range's lower edge for `GTE`, its
      // upper one for `LTE`.
      const edge = operator === FilterOperators.GTE ? 'start' : 'end';
      return {
        text: `${side} ${edgeWords(value, edge)}`,
        value: {
          kind: 'text',
          value: storedEdge(value, edge),
          ...ownZone(value),
        },
      };
    }
    case 'relative':
      // Not the window `BETWEEN` asks for: `resolveDateTimeBound` stands on
      // its far edge, and "in the last 7 days" would name a span the query
      // never ran over. A window of days or longer is whole days (D39), so
      // that edge is the start of the last seven days, not the moment seven
      // days ago, and says so (#9921); hours are a distance from now.
      return {
        text: `${side} ${boundWords(value)}`,
        value: relativeParts(value, 'instant'),
      };
    case 'preset':
      return {
        text: `${side} ${describePreset(value)}`,
        value: { kind: 'preset', preset: value.preset },
      };
  }
}

/** `nextQuarter` is a key, not a phrase, and there are fifteen of them. */
function describePreset(value: DateTimeFilterValue & { type: 'preset' }) {
  return value.preset.replace(/([a-z])([A-Z])/g, '$1 $2').toLowerCase();
}

/**
 * The amount with its unit, counted as English counts it: 「1 day」,
 * 「7 days」. The kernel's `text` is plain English; the surface words it
 * through its catalogue (`label.relative.*`).
 */
function unitsOf(value: RelativeDateTimeValue): string {
  return `${value.amount} ${value.unit}${value.amount === 1 ? '' : 's'}`;
}
