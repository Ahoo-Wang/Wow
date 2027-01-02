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

import { queryField } from '../field.js';
import { FilterOperator, PeriodUnit } from './operator.js';
import type {
  BeforeTodayFilter,
  DaysFilter,
  NowFilter,
  PeriodFilter,
  RelativeTimeFilterOptions,
} from './types.js';
import {
  requireLocalTime,
  requireDuration,
  validateDays,
  validatePeriodOffset,
  validatePeriodUnit,
  validateRelativeTimeOptions,
} from './validate.js';

function periodWindow<FIELDS extends string>(
  field: FIELDS,
  unit: PeriodUnit,
  offset: number,
  options: RelativeTimeFilterOptions,
): PeriodFilter<FIELDS> {
  validatePeriodUnit(unit);
  validatePeriodOffset(offset);
  return {
    ...validateRelativeTimeOptions(options),
    op: FilterOperator.PERIOD,
    field: queryField(field),
    unit,
    offset,
  };
}

function dayWindow<FIELDS extends string>(
  op: DaysFilter['op'],
  field: FIELDS,
  days: number,
  options: RelativeTimeFilterOptions,
): DaysFilter<FIELDS> {
  validateDays(op, days);
  return {
    ...validateRelativeTimeOptions(options),
    op,
    field: queryField(field),
    days,
  };
}

function nowRelative<FIELDS extends string>(
  op: NowFilter['op'],
  field: FIELDS,
  offset: string,
  options: RelativeTimeFilterOptions,
): NowFilter<FIELDS> {
  requireDuration(op, offset);
  return {
    ...validateRelativeTimeOptions(options),
    op,
    field: queryField(field),
    offset,
  };
}

/** The filters on a time field: calendar periods, days relative to today, and instants relative to the server's now. */
export const timeFilters = {
  /**
   * Matches times within the calendar `unit` shifted by `offset` from today
   * (`0` is current, `-1` previous, `1` next), as the half-open range
   * `[start, end)` in the configured time zone. Weeks start on Monday.
   *
   * @param field - Query field path, e.g. `state.status`.
   * @param unit - Calendar unit: `'day'`, `'week'`, `'month'` or `'year'`.
   * @param offset - Integer period offset from `-1000` to `1000`; defaults to `0`.
   * @param options - Optional `timeZone`; see {@link RelativeTimeFilterOptions}.
   * @returns `{ op: 'period', field, unit, offset }`, plus `timeZone` when set.
   * @throws TypeError If `unit` is not a {@link PeriodUnit}, `offset` is not an
   *   integer between `-1000` and `1000`, `field` is not a valid query field
   *   path, or `timeZone` is blank or an invalid UTC offset.
   * @example
   * ```typescript
   * filter.period('state.createTime', PeriodUnit.MONTH, -2, { timeZone: 'Asia/Shanghai' });
   * ```
   */
  period<FIELDS extends string>(
    field: FIELDS,
    unit: PeriodUnit,
    offset = 0,
    options: RelativeTimeFilterOptions = {},
  ): PeriodFilter<FIELDS> {
    return periodWindow(field, unit, offset, options);
  },
  /**
   * Matches times within today, as the half-open range `[start, end)` in the
   * configured time zone.
   *
   * @param field - Query field path, e.g. `state.status`.
   * @param options - Optional `timeZone`; see {@link RelativeTimeFilterOptions}.
   * @returns `{ op: 'period', field, unit: 'day', offset: 0 }`, plus `timeZone` when set.
   * @throws TypeError If `field` is not a valid query field path, or `timeZone` is
   *   blank or an invalid UTC offset.
   * @example
   * ```typescript
   * filter.today('state.createTime', { timeZone: 'Asia/Shanghai' });
   * ```
   */
  today<FIELDS extends string>(
    field: FIELDS,
    options: RelativeTimeFilterOptions = {},
  ): PeriodFilter<FIELDS> {
    return periodWindow(field, PeriodUnit.DAY, 0, options);
  },
  /**
   * Matches times earlier than today at the local time `time`
   * (`field < today at time`) in the configured time zone.
   *
   * @param field - Query field path, e.g. `state.status`.
   * @param time - 24-hour local time: `HH:mm`, `HH:mm:ss` or `HH:mm:ss.S` with
   *   1 to 9 fraction digits.
   * @param options - Optional `timeZone`; see {@link RelativeTimeFilterOptions}.
   * @returns `{ op: 'before-today', field, time }`, plus `timeZone` when set.
   * @throws TypeError If `time` is not a string in one of the formats above,
   *   `field` is not a valid query field path, or `timeZone` is blank or an
   *   invalid UTC offset.
   * @example
   * ```typescript
   * filter.beforeToday('state.createTime', '12:00');
   * ```
   */
  beforeToday<FIELDS extends string>(
    field: FIELDS,
    time: string,
    options: RelativeTimeFilterOptions = {},
  ): BeforeTodayFilter<FIELDS> {
    const localTime = requireLocalTime(time);
    return {
      ...validateRelativeTimeOptions(options),
      op: FilterOperator.BEFORE_TODAY,
      field: queryField(field),
      time: localTime,
    };
  },
  /**
   * Matches times within tomorrow, as the half-open range `[start, end)` in the
   * configured time zone.
   *
   * @param field - Query field path, e.g. `state.status`.
   * @param options - Optional `timeZone`; see {@link RelativeTimeFilterOptions}.
   * @returns `{ op: 'period', field, unit: 'day', offset: 1 }`, plus `timeZone` when set.
   * @throws TypeError If `field` is not a valid query field path, or `timeZone` is
   *   blank or an invalid UTC offset.
   * @example
   * ```typescript
   * filter.tomorrow('state.createTime');
   * ```
   */
  tomorrow<FIELDS extends string>(
    field: FIELDS,
    options: RelativeTimeFilterOptions = {},
  ): PeriodFilter<FIELDS> {
    return periodWindow(field, PeriodUnit.DAY, 1, options);
  },
  /**
   * Matches times within the current Monday-start week, as the half-open range `[start, end)` in the
   * configured time zone.
   *
   * @param field - Query field path, e.g. `state.status`.
   * @param options - Optional `timeZone`; see {@link RelativeTimeFilterOptions}.
   * @returns `{ op: 'period', field, unit: 'week', offset: 0 }`, plus `timeZone` when set.
   * @throws TypeError If `field` is not a valid query field path, or `timeZone` is
   *   blank or an invalid UTC offset.
   * @example
   * ```typescript
   * filter.thisWeek('state.createTime');
   * ```
   */
  thisWeek<FIELDS extends string>(
    field: FIELDS,
    options: RelativeTimeFilterOptions = {},
  ): PeriodFilter<FIELDS> {
    return periodWindow(field, PeriodUnit.WEEK, 0, options);
  },
  /**
   * Matches times within the next Monday-start week, as the half-open range `[start, end)` in the
   * configured time zone.
   *
   * @param field - Query field path, e.g. `state.status`.
   * @param options - Optional `timeZone`; see {@link RelativeTimeFilterOptions}.
   * @returns `{ op: 'period', field, unit: 'week', offset: 1 }`, plus `timeZone` when set.
   * @throws TypeError If `field` is not a valid query field path, or `timeZone` is
   *   blank or an invalid UTC offset.
   * @example
   * ```typescript
   * filter.nextWeek('state.createTime');
   * ```
   */
  nextWeek<FIELDS extends string>(
    field: FIELDS,
    options: RelativeTimeFilterOptions = {},
  ): PeriodFilter<FIELDS> {
    return periodWindow(field, PeriodUnit.WEEK, 1, options);
  },
  /**
   * Matches times within the previous Monday-start week, as the half-open range `[start, end)` in the
   * configured time zone.
   *
   * @param field - Query field path, e.g. `state.status`.
   * @param options - Optional `timeZone`; see {@link RelativeTimeFilterOptions}.
   * @returns `{ op: 'period', field, unit: 'week', offset: -1 }`, plus `timeZone` when set.
   * @throws TypeError If `field` is not a valid query field path, or `timeZone` is
   *   blank or an invalid UTC offset.
   * @example
   * ```typescript
   * filter.lastWeek('state.createTime');
   * ```
   */
  lastWeek<FIELDS extends string>(
    field: FIELDS,
    options: RelativeTimeFilterOptions = {},
  ): PeriodFilter<FIELDS> {
    return periodWindow(field, PeriodUnit.WEEK, -1, options);
  },
  /**
   * Matches times within the current calendar month, as the half-open range `[start, end)` in the
   * configured time zone.
   *
   * @param field - Query field path, e.g. `state.status`.
   * @param options - Optional `timeZone`; see {@link RelativeTimeFilterOptions}.
   * @returns `{ op: 'period', field, unit: 'month', offset: 0 }`, plus `timeZone` when set.
   * @throws TypeError If `field` is not a valid query field path, or `timeZone` is
   *   blank or an invalid UTC offset.
   * @example
   * ```typescript
   * filter.thisMonth('state.createTime');
   * ```
   */
  thisMonth<FIELDS extends string>(
    field: FIELDS,
    options: RelativeTimeFilterOptions = {},
  ): PeriodFilter<FIELDS> {
    return periodWindow(field, PeriodUnit.MONTH, 0, options);
  },
  /**
   * Matches times within the previous calendar month, as the half-open range `[start, end)` in the
   * configured time zone.
   *
   * @param field - Query field path, e.g. `state.status`.
   * @param options - Optional `timeZone`; see {@link RelativeTimeFilterOptions}.
   * @returns `{ op: 'period', field, unit: 'month', offset: -1 }`, plus `timeZone` when set.
   * @throws TypeError If `field` is not a valid query field path, or `timeZone` is
   *   blank or an invalid UTC offset.
   * @example
   * ```typescript
   * filter.lastMonth('state.createTime');
   * ```
   */
  lastMonth<FIELDS extends string>(
    field: FIELDS,
    options: RelativeTimeFilterOptions = {},
  ): PeriodFilter<FIELDS> {
    return periodWindow(field, PeriodUnit.MONTH, -1, options);
  },
  /**
   * Matches times within yesterday, as the half-open range `[start, end)` in the
   * configured time zone.
   *
   * @param field - Query field path, e.g. `state.status`.
   * @param options - Optional `timeZone`; see {@link RelativeTimeFilterOptions}.
   * @returns `{ op: 'period', field, unit: 'day', offset: -1 }`, plus `timeZone` when set.
   * @throws TypeError If `field` is not a valid query field path, or `timeZone` is
   *   blank or an invalid UTC offset.
   * @example
   * ```typescript
   * filter.yesterday('state.createTime');
   * ```
   */
  yesterday<FIELDS extends string>(
    field: FIELDS,
    options: RelativeTimeFilterOptions = {},
  ): PeriodFilter<FIELDS> {
    return periodWindow(field, PeriodUnit.DAY, -1, options);
  },
  /**
   * Matches times within the next calendar month, as the half-open range `[start, end)` in the
   * configured time zone.
   *
   * @param field - Query field path, e.g. `state.status`.
   * @param options - Optional `timeZone`; see {@link RelativeTimeFilterOptions}.
   * @returns `{ op: 'period', field, unit: 'month', offset: 1 }`, plus `timeZone` when set.
   * @throws TypeError If `field` is not a valid query field path, or `timeZone` is
   *   blank or an invalid UTC offset.
   * @example
   * ```typescript
   * filter.nextMonth('state.createTime');
   * ```
   */
  nextMonth<FIELDS extends string>(
    field: FIELDS,
    options: RelativeTimeFilterOptions = {},
  ): PeriodFilter<FIELDS> {
    return periodWindow(field, PeriodUnit.MONTH, 1, options);
  },
  /**
   * Matches times within the previous calendar year, as the half-open range `[start, end)` in the
   * configured time zone.
   *
   * @param field - Query field path, e.g. `state.status`.
   * @param options - Optional `timeZone`; see {@link RelativeTimeFilterOptions}.
   * @returns `{ op: 'period', field, unit: 'year', offset: -1 }`, plus `timeZone` when set.
   * @throws TypeError If `field` is not a valid query field path, or `timeZone` is
   *   blank or an invalid UTC offset.
   * @example
   * ```typescript
   * filter.lastYear('state.createTime');
   * ```
   */
  lastYear<FIELDS extends string>(
    field: FIELDS,
    options: RelativeTimeFilterOptions = {},
  ): PeriodFilter<FIELDS> {
    return periodWindow(field, PeriodUnit.YEAR, -1, options);
  },
  /**
   * Matches times within the current calendar year, as the half-open range `[start, end)` in the
   * configured time zone.
   *
   * @param field - Query field path, e.g. `state.status`.
   * @param options - Optional `timeZone`; see {@link RelativeTimeFilterOptions}.
   * @returns `{ op: 'period', field, unit: 'year', offset: 0 }`, plus `timeZone` when set.
   * @throws TypeError If `field` is not a valid query field path, or `timeZone` is
   *   blank or an invalid UTC offset.
   * @example
   * ```typescript
   * filter.thisYear('state.createTime', { timeZone: 'Asia/Shanghai' });
   * ```
   */
  thisYear<FIELDS extends string>(
    field: FIELDS,
    options: RelativeTimeFilterOptions = {},
  ): PeriodFilter<FIELDS> {
    return periodWindow(field, PeriodUnit.YEAR, 0, options);
  },
  /**
   * Matches times within the next calendar year, as the half-open range `[start, end)` in the
   * configured time zone.
   *
   * @param field - Query field path, e.g. `state.status`.
   * @param options - Optional `timeZone`; see {@link RelativeTimeFilterOptions}.
   * @returns `{ op: 'period', field, unit: 'year', offset: 1 }`, plus `timeZone` when set.
   * @throws TypeError If `field` is not a valid query field path, or `timeZone` is
   *   blank or an invalid UTC offset.
   * @example
   * ```typescript
   * filter.nextYear('state.createTime');
   * ```
   */
  nextYear<FIELDS extends string>(
    field: FIELDS,
    options: RelativeTimeFilterOptions = {},
  ): PeriodFilter<FIELDS> {
    return periodWindow(field, PeriodUnit.YEAR, 1, options);
  },
  /**
   * Matches times from the start of the day `days - 1` days ago until the end
   * of today. `recentDays(field, 7)` covers today and the six previous days.
   *
   * @param field - Query field path, e.g. `state.status`.
   * @param days - Number of calendar days, including today; an integer from
   *   1 to 2147483647.
   * @param options - Optional `timeZone`; see {@link RelativeTimeFilterOptions}.
   * @returns `{ op: 'recent-days', field, days }`, plus `timeZone` when set.
   * @throws TypeError If `days` is not an integer from 1 to 2147483647,
   *   `field` is not a valid query field path, or `timeZone` is blank or an
   *   invalid UTC offset.
   * @example
   * ```typescript
   * filter.recentDays('state.createTime', 7);
   * ```
   */
  recentDays<FIELDS extends string>(
    field: FIELDS,
    days: number,
    options: RelativeTimeFilterOptions = {},
  ): DaysFilter<FIELDS> {
    return dayWindow(FilterOperator.RECENT_DAYS, field, days, options);
  },
  /**
   * Matches times before the start of the day `days - 1` days ago, that is,
   * before the window that `recentDays` covers with the same `days`.
   *
   * @param field - Query field path, e.g. `state.status`.
   * @param days - Number of calendar days, including today; an integer from
   *   1 to 2147483647.
   * @param options - Optional `timeZone`; see {@link RelativeTimeFilterOptions}.
   * @returns `{ op: 'earlier-days', field, days }`, plus `timeZone` when set.
   * @throws TypeError If `days` is not an integer from 1 to 2147483647,
   *   `field` is not a valid query field path, or `timeZone` is blank or an
   *   invalid UTC offset.
   * @example
   * ```typescript
   * filter.earlierDays('state.createTime', 7);
   * ```
   */
  earlierDays<FIELDS extends string>(
    field: FIELDS,
    days: number,
    options: RelativeTimeFilterOptions = {},
  ): DaysFilter<FIELDS> {
    return dayWindow(FilterOperator.EARLIER_DAYS, field, days, options);
  },
  /**
   * Matches times strictly before the server's `now + offset`
   * (`field < now + offset`). The server reads its clock once per query,
   * so a saved query never depends on the client's clock, and the moment is
   * encoded the way the query schema says the field stores time: an epoch in
   * its unit, or text in its pattern, in the zone `timeZone` names.
   *
   * Needs a Wow server of 9.2.0 or later; an earlier one refuses `BEFORE_NOW`.
   *
   * @param field - Query field path, e.g. `state.timeoutAt`.
   * @param offset - ISO-8601 duration added to now, as
   *   `java.time.Duration.parse` reads it: days, hours, minutes and seconds,
   *   each optionally signed, e.g. `PT0S`, `-PT30M` or `P1DT2H`. A negative
   *   offset looks back. Defaults to `PT0S`, now itself.
   * @param options - Optional `timeZone`; see {@link RelativeTimeFilterOptions}.
   * @returns `{ op: 'before-now', field, offset }`, plus `timeZone` when set.
   * @throws TypeError If `offset` is not an ISO-8601 duration in that
   *   grammar, `field` is not a valid query field path, or `timeZone` is blank
   *   or an invalid UTC offset.
   * @example
   * ```typescript
   * // Timed out: the deadline has passed.
   * filter.beforeNow('state.timeoutAt');
   * ```
   */
  beforeNow<FIELDS extends string>(
    field: FIELDS,
    offset = 'PT0S',
    options: RelativeTimeFilterOptions = {},
  ): NowFilter<FIELDS> {
    return nowRelative(FilterOperator.BEFORE_NOW, field, offset, options);
  },
  /**
   * Matches times strictly after the server's `now + offset`
   * (`field > now + offset`). The server reads its clock once per query,
   * so a saved query never depends on the client's clock, and the moment is
   * encoded the way the query schema says the field stores time: an epoch in
   * its unit, or text in its pattern, in the zone `timeZone` names.
   *
   * Needs a Wow server of 9.2.0 or later; an earlier one refuses `AFTER_NOW`.
   *
   * @param field - Query field path, e.g. `state.timeoutAt`.
   * @param offset - ISO-8601 duration added to now, as
   *   `java.time.Duration.parse` reads it: days, hours, minutes and seconds,
   *   each optionally signed, e.g. `PT0S`, `-PT30M` or `P1DT2H`. A negative
   *   offset looks back. Defaults to `PT0S`, now itself.
   * @param options - Optional `timeZone`; see {@link RelativeTimeFilterOptions}.
   * @returns `{ op: 'after-now', field, offset }`, plus `timeZone` when set.
   * @throws TypeError If `offset` is not an ISO-8601 duration in that
   *   grammar, `field` is not a valid query field path, or `timeZone` is blank
   *   or an invalid UTC offset.
   * @example
   * ```typescript
   * // Created in the last 30 minutes.
   * filter.afterNow('state.createTime', '-PT30M');
   * ```
   */
  afterNow<FIELDS extends string>(
    field: FIELDS,
    offset = 'PT0S',
    options: RelativeTimeFilterOptions = {},
  ): NowFilter<FIELDS> {
    return nowRelative(FilterOperator.AFTER_NOW, field, offset, options);
  },
};
