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
 * Values of the built-in kinds. Each one stores what the user meant, not what
 * the query will contain: a relative range stays relative until compilation.
 */

import {
  ANALYSIS_DATE_DIFF_UNITS,
  ComparisonOperators,
  compareNumbers,
  doubleHolds,
  finiteNumberOf,
  isExactNumberText,
  type DateDiffUnitName,
  type FieldDefinition,
} from '../model/index.js';

/**
 * One number of a `number` condition: a `number`, or a number's exact text
 * (`isExactNumberText`), as a source that reads the field exactly sent it
 * or as it was typed (#9015). A text a double holds is read as the number;
 * only one it cannot hold is kept as text (`readNumber`).
 */
export type NumberValue = number | `${number}`;

/** Inclusive bounds of a `BETWEEN`. */
export type NumberRange = [NumberValue, NumberValue];

export type BooleanFilterValue = boolean;

export type EnumFilterValue = (string | number)[];

/**
 * One selected item of a `reference` condition.
 * @experimental
 */
export interface ReferenceItem {
  id: string | number;
  /** Snapshot of the label, so reopening a view needs no lookup. */
  label: string;
}

/**
 * Stored value of a `reference` condition: the selected items and their label snapshots.
 * @experimental
 */
export interface ReferenceFilterValue {
  items: ReferenceItem[];
}

/** @experimental */
export type DateTimeFilterValue =
  AbsoluteDateTimeValue | RelativeDateTimeValue | PresetDateTimeValue;

/**
 * ISO 8601 instants or dates; `to` is omitted for an open upper bound.
 * @experimental
 */
export interface AbsoluteDateTimeValue {
  type: 'absolute';
  from: string;
  to?: string;
  /** Overrides the runtime zone for this condition only. */
  timeZone?: string;
}

/**
 * A window measured from the evaluation moment: "the last 7 days", or "the
 * next 7 days". Both are ordinary business questions — one asks what
 * happened, the other what is due — and only the direction differs.
 * @experimental
 */
export interface RelativeDateTimeValue {
  type: 'relative';
  amount: number;
  unit: RelativeDateUnit;
  /** Which side of now the window lies on; the past when unsaid. */
  direction?: RelativeDateDirection;
}

/**
 * Which way a relative date range runs from now.
 * @experimental
 */
export type RelativeDateDirection = 'past' | 'future';

/**
 * How far a relative window may reach, in any unit.
 *
 * A `Date` holds about 273,000 years either side of the epoch; beyond that
 * dayjs yields an invalid instant and `toISOString` throws. 100,000 years is
 * safely inside that in the largest unit, and in the smallest, 100,000 hours
 * is eleven years, so no unit is cut short of anything a person would ask.
 * The shape check admits any positive integer; the kind's `validate` applies
 * this bound and reports it by name.
 */
export const MAX_RELATIVE_DATE_AMOUNT = 100_000;

const RELATIVE_DATE_DIRECTIONS: readonly RelativeDateDirection[] = [
  'past',
  'future',
];

/**
 * The unit of a relative date range.
 * @experimental
 */
export type RelativeDateUnit =
  'hour' | 'day' | 'week' | 'month' | 'quarter' | 'year';

export const RELATIVE_DATE_UNITS: readonly RelativeDateUnit[] = [
  'hour',
  'day',
  'week',
  'month',
  'quarter',
  'year',
];

/**
 * A named calendar window, resolved against the evaluation moment.
 * @experimental
 */
export interface PresetDateTimeValue {
  type: 'preset';
  preset: DateTimePreset;
}

/**
 * Named calendar windows, in three directions. The set was previously only
 * the current period plus yesterday, which left "last month" as inexpressible
 * as "next week" — both of them ordinary things to ask a business system.
 *
 * And each period so far (D38): `monthToDate` is 「本月至今」, the month's
 * first moment to now, and `lastMonthToDate` 「上月同期（至今）」, last
 * month's first moment to the same moment of it — "this month against the
 * same days of last month" without two absolute dates that go stale.
 *
 * `dayBeforeYesterday` is 「前天」 (D39), the day a daily board is read on
 * after 「昨日」.
 * @experimental
 */
export type DateTimePreset =
  | 'today'
  | 'yesterday'
  | 'dayBeforeYesterday'
  | 'tomorrow'
  | 'thisWeek'
  | 'lastWeek'
  | 'nextWeek'
  | 'thisMonth'
  | 'lastMonth'
  | 'nextMonth'
  | 'thisQuarter'
  | 'lastQuarter'
  | 'nextQuarter'
  | 'thisYear'
  | 'lastYear'
  | 'nextYear'
  | 'weekToDate'
  | 'lastWeekToDate'
  | 'monthToDate'
  | 'lastMonthToDate'
  | 'quarterToDate'
  | 'lastQuarterToDate'
  | 'yearToDate'
  | 'lastYearToDate';

export const DATE_TIME_PRESETS: readonly DateTimePreset[] = [
  'today',
  'yesterday',
  'dayBeforeYesterday',
  'tomorrow',
  'thisWeek',
  'lastWeek',
  'nextWeek',
  'thisMonth',
  'lastMonth',
  'nextMonth',
  'thisQuarter',
  'lastQuarter',
  'nextQuarter',
  'thisYear',
  'lastYear',
  'nextYear',
  'weekToDate',
  'lastWeekToDate',
  'monthToDate',
  'lastMonthToDate',
  'quarterToDate',
  'lastQuarterToDate',
  'yearToDate',
  'lastYearToDate',
];

export function isPlainObject(
  value: unknown,
): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

export function isFiniteNumber(value: unknown): value is number {
  return typeof value === 'number' && Number.isFinite(value);
}

export function isNonEmptyString(value: unknown): value is string {
  return typeof value === 'string' && value.length > 0;
}

/**
 * A string that still says something once trimmed. Whitespace is nothing
 * typed, so wherever a blank value is "not asked yet" a whitespace one is too.
 */
export function isNonBlankString(value: unknown): value is string {
  return typeof value === 'string' && value.trim().length > 0;
}

/**
 * Turns an untrusted config value into text for an issue parameter without
 * throwing on objects that have no primitive conversion (such as
 * `{ toString: 1, valueOf: 1 }` or `Object.create(null)`).
 */
export function safeText(value: unknown): string {
  if (typeof value === 'string') return value;
  try {
    return String(value);
  } catch {
    return Object.prototype.toString.call(value);
  }
}

/** A finite `number` or a number's exact text: `NumberValue`. */
export function isNumberValue(value: unknown): value is NumberValue {
  return isFiniteNumber(value) || isExactNumberText(value);
}

/**
 * A number of a condition on `field` as it goes on the wire: the `number`
 * a double holds, or its exact text where the field is read exactly and a
 * double would round it (`FieldDefinition.exactNumbers`), which the source
 * writes as the number it spells. On any other field a text is the
 * `number` it reads as, the one a typed value always was. `undefined` for
 * a value that is no number (#9015).
 */
export function readNumber(
  value: unknown,
  field: Pick<FieldDefinition, 'exactNumbers'>,
): NumberValue | undefined {
  if (isFiniteNumber(value)) return value;
  if (!isExactNumberText(value)) return undefined;
  return isExactField(field) && !doubleHolds(value)
    ? value
    : finiteNumberOf(value);
}

/** Whether the source reads `field`'s numbers exactly. */
export function isExactField(
  field: Pick<FieldDefinition, 'exactNumbers'>,
): boolean {
  return field.exactNumbers === 'integer' || field.exactNumbers === 'decimal';
}

/**
 * The shape of a `BETWEEN` value: two finite numbers, in whichever order they
 * were typed. Either may be a number's exact text (`NumberValue`).
 *
 * Order is a separate question deliberately. Folding it in here made `[5, 1]`
 * report "enter a range of two numbers" — which it is — where a date saying
 * the same thing reports that the range starts after it ends. Two bounds the
 * user can see and one message they can act on.
 */
export function isNumberRange(value: unknown): value is NumberRange {
  return (
    Array.isArray(value) && value.length === 2 && value.every(isNumberValue)
  );
}

/**
 * Whether a range's lower bound really is the lower one, compared as the
 * decimals they are: two bounds past 2^53 a double reads as one are told
 * apart (#9015).
 */
export function isOrderedRange(range: NumberRange): boolean {
  return compareNumbers(range[0], range[1]) <= 0;
}

/** @experimental */
export function isReferenceFilterValue(
  value: unknown,
): value is ReferenceFilterValue {
  if (!isPlainObject(value) || !Array.isArray(value.items)) return false;
  return value.items.every(
    item =>
      isPlainObject(item) &&
      (typeof item.id === 'string' || isFiniteNumber(item.id)) &&
      typeof item.label === 'string',
  );
}

/**
 * Reports whether `value` is a structured date-time filter value.
 * @experimental
 */
export function isDateTimeFilterValue(
  value: unknown,
): value is DateTimeFilterValue {
  if (!isPlainObject(value)) return false;
  switch (value.type) {
    case 'absolute':
      return (
        isNonEmptyString(value.from) &&
        (value.to === undefined || isNonEmptyString(value.to)) &&
        (value.timeZone === undefined || isNonEmptyString(value.timeZone))
      );
    case 'relative':
      return (
        isFiniteNumber(value.amount) &&
        Number.isInteger(value.amount) &&
        value.amount > 0 &&
        RELATIVE_DATE_UNITS.includes(value.unit as RelativeDateUnit) &&
        (value.direction === undefined ||
          RELATIVE_DATE_DIRECTIONS.includes(
            value.direction as RelativeDateDirection,
          ))
      );
    case 'preset':
      return DATE_TIME_PRESETS.includes(value.preset as DateTimePreset);
    default:
      return false;
  }
}

/**
 * A time since another moment (N3): the leaf's field is the later moment,
 * `from` the earlier one, and the condition compares the time between them
 * — 「发货时间 距 付款时间 > 48 小时」 — in `unit`, a day being 24 hours. A
 * record missing either moment never matches, as Wow's `EXPRESSION` filter
 * reads it.
 */
export interface DurationFilterValue {
  from: string;
  comparison: ComparisonOperatorName;
  value: number;
  unit: DateDiffUnitName;
}

/**
 * A comparison a time since another moment may make.
 * @experimental
 */
export type ComparisonOperatorName = 'gt' | 'gte' | 'lt' | 'lte' | 'eq' | 'ne';

/** The comparisons a time since another moment may make, in the order offered. */
export const DURATION_COMPARISONS = [
  ComparisonOperators.GT,
  ComparisonOperators.GTE,
  ComparisonOperators.LT,
  ComparisonOperators.LTE,
  ComparisonOperators.EQ,
  ComparisonOperators.NE,
] as const satisfies readonly ComparisonOperatorName[];

/** Whether a stored value reads as a whole `DurationFilterValue`. */
export function isDurationFilterValue(
  value: unknown,
): value is DurationFilterValue {
  if (value === null || typeof value !== 'object' || Array.isArray(value))
    return false;
  const candidate = value as Partial<DurationFilterValue>;
  return (
    typeof candidate.from === 'string' &&
    candidate.from !== '' &&
    (DURATION_COMPARISONS as readonly unknown[]).includes(
      candidate.comparison,
    ) &&
    typeof candidate.value === 'number' &&
    Number.isFinite(candidate.value) &&
    (ANALYSIS_DATE_DIFF_UNITS as readonly unknown[]).includes(candidate.unit)
  );
}
