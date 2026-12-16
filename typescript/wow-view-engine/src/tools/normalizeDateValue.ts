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
  epochUnitOf,
  FilterOperators,
  type FieldDefinition,
  type FilterOperatorName,
} from '../model/index.js';
import {
  isDateTimeFilterValue,
  isPresenceOperator,
  isReferenceFilterValue,
  readInstant,
  type AbsoluteDateTimeValue,
  type DateTimePreset,
  type ReferenceFilterValue,
} from '../filter/index.js';
import { isRecordObject } from './text.js';

const ISSUE_HINTS: Readonly<Record<string, string>> = {
  'filter.value.expected-date':
    'Use a DateTimeFilterValue object, e.g. { "type": "absolute", "from": "2026-09-17T00:00:00Z", "to": "2026-09-18T23:59:59Z" }, { "type": "relative", "amount": 7, "unit": "day", "direction": "past" }, or { "type": "preset", "preset": "lastMonth" }.',
  'filter.value.unparsable-date':
    'Provide a valid ISO-8601 date or timestamp in { "type": "absolute", "from": "2026-09-17T00:00:00Z", "to": "2026-09-18T23:59:59Z" }.',
  'filter.value.expected-duration':
    'Operator "expression" compares elapsed time between two time fields using DurationFilterValue: { "from": "<timeField>", "comparison": "gt", "value": 30, "unit": "day" } (units: "second" | "minute" | "hour" | "day"; comparisons: "gt" | "gte" | "lt" | "lte" | "eq" | "ne"). To filter a single date/datetime field by a time range, use operator "between" (or "gte"/"lte") with DateTimeFilterValue: { "type": "relative", "amount": 30, "unit": "day", "direction": "past" }, { "type": "preset", "preset": "lastMonth" }, or { "type": "absolute", "from": "2026-09-17T00:00:00Z", "to": "2026-09-18T23:59:59Z" }.',
  'filter.value.duration-same-time':
    'DurationFilterValue.from must name a different date/datetime field from the target field. To filter a single time field by a date range, use operator "between" (or "gte"/"lte") with DateTimeFilterValue.',
  'filter.value.duration-from-unknown':
    'DurationFilterValue.from must name an existing date/datetime field declared in the view definition (check view_inspect).',
  'filter.value.duration-from-not-time':
    'DurationFilterValue.from must reference a field whose kind is "date" or "datetime".',
  'filter.field.unknown':
    'Check the active view definition fields (via view_inspect or catalog_discover) and use only declared logical field names.',
  'config.filter.invalid':
    'Provide config.filter as a FilterTree group: { "op": "and" | "or", "children": [{ "field": "<field>", "operator": "<op>", "value": <value> }] } (or a Wow DSL FilterExpression).',
  'config.filterMode.unknown':
    'Set config.filterMode to "simple" or "advanced".',
  'config.refresh.missing':
    'Set config.refresh to { "interval": null } (or a positive integer interval in seconds).',
  'chart.family.missing':
    'Provide the chart family sub-object matching chart.type (e.g. { "type": "bar", "cartesian": { "x": "<groupAlias>", "series": [{ "metric": "<metricAlias>" }] } }, { "type": "pie", "pie": { "category": "<groupAlias>", "value": "<metricAlias>" } }, or { "type": "metric", "metric": { "metric": "<metricAlias>" } }).',
  'chart.type.unknown':
    'Set chart.type to a supported chart type such as "bar", "line", "area", "pie", "heatmap", or "metric".',
};

/** Returns a concise self-correcting schema hint for common LLM validation issue codes. */
export function validationIssueHint(code: string): string | undefined {
  return ISSUE_HINTS[code];
}

/** Mapping from Wow DSL calendar filter operators to view-engine `DateTimePreset` names. */
export const CALENDAR_OP_TO_PRESET: Readonly<Record<string, DateTimePreset>> = {
  [FilterOperators.TODAY]: 'today',
  [FilterOperators.YESTERDAY]: 'yesterday',
  [FilterOperators.TOMORROW]: 'tomorrow',
  [FilterOperators.THIS_WEEK]: 'thisWeek',
  [FilterOperators.LAST_WEEK]: 'lastWeek',
  [FilterOperators.NEXT_WEEK]: 'nextWeek',
  [FilterOperators.THIS_MONTH]: 'thisMonth',
  [FilterOperators.LAST_MONTH]: 'lastMonth',
  [FilterOperators.NEXT_MONTH]: 'nextMonth',
  [FilterOperators.THIS_YEAR]: 'thisYear',
  [FilterOperators.LAST_YEAR]: 'lastYear',
  [FilterOperators.NEXT_YEAR]: 'nextYear',
};

const PLURAL_RELATIVE_UNIT: Readonly<Record<string, string>> = {
  hours: 'hour',
  days: 'day',
  weeks: 'week',
  months: 'month',
  quarters: 'quarter',
  years: 'year',
};

const EPOCH_DIGITS = /^-?\d+$/;

/** Returns true when `field` is a calendar date or instant datetime field. */
export function isDateField(field: FieldDefinition): boolean {
  return field.kind === 'date' || field.kind === 'datetime';
}

/** Parses an ISO date/timestamp string or epoch number into a bound string, or `null`. */
export function coerceDateBound(
  raw: unknown,
  field: FieldDefinition,
): string | null {
  const unit = epochUnitOf(field);
  if (typeof raw === 'number' && Number.isFinite(raw)) {
    const instant = readInstant(raw, unit);
    return instant !== undefined ? new Date(instant.ms).toISOString() : null;
  }
  if (typeof raw === 'string') {
    const trimmed = raw.trim();
    if (trimmed === '') return null;
    const instant = readInstant(trimmed, unit);
    if (instant === undefined) return null;
    if (EPOCH_DIGITS.test(trimmed)) {
      return new Date(instant.ms).toISOString();
    }
    return trimmed;
  }
  return null;
}

/**
 * Coerces plain ISO date strings, epoch timestamps, `[from, to]` tuples,
 * plural relative units, and untyped `{ from, to? }` objects on `date`/`datetime`
 * fields into valid `DateTimeFilterValue` objects. Unparseable values are left
 * untouched so validation reports `filter.value.expected-date` with a hint.
 */
export function coerceDateTimeValue(
  value: unknown,
  operator: FilterOperatorName,
  field: FieldDefinition,
): unknown {
  if (!isDateField(field)) return value;
  if (
    isPresenceOperator(operator) ||
    operator === FilterOperators.BEFORE_NOW ||
    operator === FilterOperators.AFTER_NOW ||
    operator === FilterOperators.EXPRESSION
  ) {
    return value;
  }
  if (
    value === null ||
    value === undefined ||
    value === '' ||
    isDateTimeFilterValue(value)
  ) {
    return value;
  }
  if (Array.isArray(value)) {
    if (value.length === 2) {
      const from = coerceDateBound(value[0], field);
      const to = coerceDateBound(value[1], field);
      if (from !== null && to !== null) {
        return { type: 'absolute', from, to } satisfies AbsoluteDateTimeValue;
      }
    }
    return value;
  }
  if (
    isRecordObject(value) &&
    value.type === 'relative' &&
    typeof value.unit === 'string' &&
    value.unit in PLURAL_RELATIVE_UNIT
  ) {
    const normalized = { ...value, unit: PLURAL_RELATIVE_UNIT[value.unit] };
    return isDateTimeFilterValue(normalized) ? normalized : value;
  }
  if (isRecordObject(value) && value.type === undefined && 'from' in value) {
    const from = coerceDateBound(value.from, field);
    const to =
      value.to !== undefined ? coerceDateBound(value.to, field) : undefined;
    if (from !== null && (value.to === undefined || to !== null)) {
      return {
        type: 'absolute',
        from,
        ...(to !== undefined && to !== null ? { to } : {}),
        ...(typeof value.timeZone === 'string'
          ? { timeZone: value.timeZone }
          : {}),
      } satisfies AbsoluteDateTimeValue;
    }
    return value;
  }
  const single = coerceDateBound(value, field);
  if (single !== null) {
    return { type: 'absolute', from: single } satisfies AbsoluteDateTimeValue;
  }
  return value;
}

/** Converts a raw reference ID, array of IDs, or existing `ReferenceFilterValue`. */
export function toReferenceValue(raw: unknown): ReferenceFilterValue | null {
  if (isReferenceFilterValue(raw)) return raw;
  const list = Array.isArray(raw) ? raw : [raw];
  const items: { id: string | number; label: string }[] = [];
  for (const item of list) {
    if (typeof item === 'string' || typeof item === 'number') {
      items.push({ id: item, label: String(item) });
    } else {
      return null;
    }
  }
  return { items };
}
