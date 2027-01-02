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

import { epochUnitOf } from '@ahoo-wang/wow-view-engine/spi';
import { FilterOperators, PeriodUnits } from './wire.js';
import type {
  DataViewDefinition,
  FieldDefinition,
  FilterOperatorName,
  Issue,
} from '@ahoo-wang/wow-view-engine';
import {
  isDateTimeFilterValue,
  isPresenceOperator,
  isReferenceFilterValue,
  readInstant,
  type AbsoluteDateTimeValue,
} from '@ahoo-wang/wow-view-engine/spi';
import type {
  DateTimePreset,
  ReferenceFilterValue,
} from '@ahoo-wang/wow-view-engine';
import { ownValue } from '../core/ownKeys.js';
import { formatBoundedList, isRecordObject, toolError } from './text.js';
import type { ToolJsonObject } from '../core/contract.js';

const ISSUE_HINTS: Readonly<Record<string, string>> = {
  // Filter value hints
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
  'filter.value.required':
    'Provide a non-empty filter value matching the field kind and operator (inspect operators/options via view_inspect(include: ["schema"])).',
  'filter.value.expected-boolean':
    'Provide a boolean value (true or false) for this field.',
  'filter.value.expected-number':
    'Provide a finite JSON number value (not a quoted string) for this numeric field.',
  'filter.value.expected-number-list':
    'Provide an array of finite numbers for this operator (e.g. [10, 20]).',
  'filter.value.expected-number-range':
    'Provide a 2-element numeric [min, max] tuple for "between" (e.g. [0, 100]).',
  'filter.value.inverted-range':
    'Ensure the range lower bound is less than or equal to the upper bound.',
  'filter.value.expected-string':
    'Provide a string value for this string field.',
  'filter.value.expected-string-list':
    'Provide an array of strings for this operator (e.g. ["a", "b"]).',
  'filter.value.expected-option-list':
    'Provide an array of declared option values (e.g. ["PAID", "OPEN"]); check valid options via view_inspect(include: ["schema"]) or field_lookup_values.',
  'filter.value.unknown-option':
    'Use only declared option values for this enum field; inspect allowed options via view_inspect(include: ["schema"]) or field_lookup_values.',
  'filter.value.expected-reference-list':
    'Provide a ReferenceFilterValue { "items": [{ "id": "<id>", "label": "<label>" }] } or search valid IDs with field_lookup_values.',
  'filter.value.expected-predicate':
    'Operator "element-match" requires a nested FilterTree group over the array element fields: { "op": "and", "children": [{ "field": "<elemField>", "operator": "<op>", "value": <val> }] }.',
  'filter.value.expected-id':
    'Provide a non-empty string ID value for this metadata field.',
  'filter.value.expected-id-list':
    'Provide a non-empty array of string IDs for this metadata operator.',
  'filter.value.expected-deletion-state':
    'Provide a valid deletion state ("active", "deleted", or "all").',
  'filter.value.unknown-time-zone':
    'Provide a valid IANA time zone identifier such as "UTC" or "Asia/Shanghai".',
  'filter.value.relative-too-large':
    'Use a smaller positive relative time amount within the allowed window.',
  'filter.field.unknown':
    'Check the active view definition fields (via view_inspect or catalog_discover) and use only declared logical field names.',
  'filter.field.duplicate-in-group':
    'A field can appear only once as a direct condition in the same filter group (except one lower/upper bound pair under "and"). Combine multiple values with operator "in" (or a range with "between"), nest a subgroup for separate conditions, or replace the existing condition instead of duplicating the field.',
  'filter.operator.unsupported':
    'Use an operator listed in the field\'s "operators" array (inspect via view_inspect(include: ["schema"]) or catalog_discover(action: "view_schema")).',
  'filter.group.unknown-operator': 'Set group.op to "and", "or", or "nor".',
  'filter.node.invalid':
    'Each FilterTree node must be a group { "op": "and"|"or"|"nor", "children": [...] } or leaf { "field": "<name>", "operator": "<op>", "value": <val> }.',
  'filter.tree.too-deep':
    'Flatten nested filter groups to stay within the maximum filter depth.',
  'filter.tree.too-many-nodes':
    'Reduce the number of filter clauses or combine repeated equalities into an "in" clause.',

  // Config base hints
  'config.invalid':
    'Provide a plain JSON object matching RecordViewConfig or AnalysisViewConfig.',
  'config.filter.invalid':
    'Provide config.filter as a FilterTree group: { "op": "and" | "or", "children": [{ "field": "<field>", "operator": "<op>", "value": <value> }] } (or a Wow DSL FilterExpression).',
  'config.filterMode.unknown':
    'Set config.filterMode to "simple" or "advanced".',
  'config.filterMode.not-simple':
    'Set config.filterMode to "advanced" when using "or"/"nor" or nested filter groups, or flatten to a single "and" group for "simple".',
  'config.refresh.missing':
    'Set config.refresh to { "interval": null } (or a positive integer interval in seconds).',
  'config.refresh.not-an-integer':
    'Omit "refresh" or set { "interval": null } to disable auto-refresh (or pass a positive integer meeting the minimum interval).',
  'config.refresh.too-short':
    'Omit "refresh" or set { "interval": null } to disable auto-refresh (or pass a positive integer meeting the minimum interval).',
  'config.refresh.too-long':
    'Set config.refresh to { "interval": null } or a smaller integer interval within the allowed range.',
  'config.requires.invalid':
    'Omit "requires" from a config you write; on a saved view it cannot be read, and the view must be saved again by the application that wrote it.',
  'config.requires.unsupported':
    'Omit "requires" from a config you write; a saved view that requires features this version does not have can only be opened by a newer version of the application. Do not remove it from a saved view.',

  // Record config hints
  'record.capability.missing':
    'This definition does not support record views; use kind: "analysis" or pick another definition via catalog_discover.',
  'record.layout.unsupported':
    'Set layout to one of the supported layouts declared in view_inspect / catalog_discover(action: "view_schema") (e.g. "table", "card", or "kanban").',
  'record.filter.required':
    'This record view requires at least one executable filter condition; pass filter: { conditions: [{ field, operator, value }] }.',
  'record.pageSize.not-positive':
    'Set page.size (pageSize) to a positive integer >= 1.',
  'record.pageSize.too-large':
    "Reduce page.size (pageSize) to stay at or below the view's maxPageSize limit.",
  'record.sort.direction-invalid':
    'Set each sort entry\'s direction to "asc" or "desc".',
  'record.sort.not-sortable':
    'Sort only by fields with sortable: true (check view_inspect(include: ["schema"])).',
  'record.sort.duplicate':
    'Remove duplicate sort entries targeting the same field.',
  'record.sort.too-many':
    "Reduce the number of sort fields to stay within the definition's maxSortFields limit.",
  'record.field.unknown':
    'Use only declared logical field names from view_inspect(include: ["schema"]).',
  'record.field.not-a-column':
    'Use only displayable scalar/value fields as table columns or card fields.',
  'record.summary.unsupported':
    'Use a summary function supported by this field ("sum", "avg", "min", "max", or "count"); check catalog_discover(action: "view_schema").',
  'record.kanban.lane-sensitive':
    'Set kanban.laneField to an enum field that is not sensitive.',
  'record.kanban.lane-not-enum':
    'Set kanban.laneField to an enum field with declared options.',
  'record.kanban.missing':
    'Set record.kanban.laneField to a declared enum field when switching to layout: "kanban".',

  // Analysis & chart hints
  'chart.family.missing':
    'Provide the chart family sub-object matching chart.type (e.g. { "type": "bar", "cartesian": { "x": "<groupAlias>", "series": [{ "metric": "<metricAlias>" }] } }, { "type": "pie", "pie": { "category": "<groupAlias>", "value": "<metricAlias>" } }, or { "type": "metric", "metric": { "metric": "<metricAlias>" } }).',
  'chart.type.unknown':
    'Set chart.type to a supported chart type such as "bar", "line", "area", "pie", "heatmap", or "metric".',
  'chart.group.unknown':
    'Chart references a group alias not present in groups[]; align chart slots with declared group aliases or omit chart to auto-fit.',
  'chart.metric.unknown':
    'Chart references a metric alias not present in metrics[]; align chart slots with declared metric aliases or omit chart to auto-fit.',
  'analysis.capability.missing':
    'This definition does not support analysis views; use kind: "record" or pick another definition via catalog_discover.',
  'analysis.config.malformed':
    'Analysis config has a missing or malformed container/field. Expected shape: { "kind": "analysis", "groups": [{ "type": "terms", "field": "<field>", "alias": "<alias>" }], "metrics": [{ "type": "count", "alias": "count" } | { "type": "numeric", "function": "sum"|"avg"|"min"|"max", "expression": { "type": "field", "field": "<field>" }, "alias": "<alias>" }], "chart": { "type": "bar", "cartesian": { "x": "<groupAlias>", "series": [{ "metric": "<metricAlias>" }] } }, "table": { "columns": [] }, "sort": [] }.',
  'analysis.expression.malformed':
    'Provide a valid AggregationExpression object: { "type": "field", "field": "<field>" }, { "type": "constant", "value": 1 }, { "type": "binary", "operator": "add"|"subtract"|"multiply"|"divide", "left": <expr>, "right": <expr> }, or { "type": "date-diff", "from": "<timeField>", "to": "<timeField>", "unit": "second"|"minute"|"hour"|"day" }.',
  'analysis.function.unsupported':
    'Use a numeric aggregation function supported by this field (valid enum values: "sum", "avg", "min", "max", "stddev", "variance"). Call catalog_discover(action: "view_schema") to inspect each field\'s allowed aggregate functions.',
  'analysis.metric.type-unknown':
    'Set metric.type to one of: "count", "numeric", "distinct-count", "percentile", "any", "first", "last", or "derived".',
  'analysis.metrics.empty':
    'Provide at least one metric in metrics[], e.g. [{ "type": "count", "alias": "count" }] or [{ "type": "numeric", "function": "sum", "expression": { "type": "field", "field": "<field>" }, "alias": "total" }].',
  'analysis.group.unsupported':
    'Use a group type declared for this field in catalog_discover(action: "view_schema"): "terms", "histogram", "date-histogram", or "date-part".',
  'analysis.field.unknown':
    'Use only logical field names declared in this view definition (inspect with catalog_discover(action: "view_schema", definitionId: "<id>")).',
  'analysis.field.outside-scope':
    'Add the parent array path to analysis.elements[] first to group or aggregate fields inside nested arrays.',
  'analysis.alias.duplicate':
    'Every group and metric alias must be unique across groups[] and metrics[].',
  'analysis.alias.invalid':
    'Use a non-empty alphanumeric/underscore identifier for each group and metric alias.',
  'analysis.sort.unknown-alias':
    'Sort analysis results only by aliases declared in groups[] or metrics[].',
  'analysis.sort.requires-group':
    'Remove sort entries when groups[] is empty (sorting only applies to grouped results).',
  'analysis.having.requires-group':
    'Add at least one group in groups[] before using a having filter, or remove having.',
  'analysis.having.unknown-metric':
    'Reference only declared metric aliases from metrics[] inside having.',
  'analysis.limit.out-of-range':
    "Set analysis.limit to a positive integer within the definition's allowed limit bounds.",
  'analysis.top.malformed':
    'Set top to { "within": "<groupAlias>", "metric": "<metricAlias>", "count": <positiveInt>, "direction": "asc" | "desc" }.',
  'analysis.top.requires-groups':
    'Per-group top-N ranking requires at least two groups in groups[] (one outer group for "within" and one inner group to rank).',
};

const ISSUE_PREFIX_HINTS: readonly (readonly [string, string])[] = [
  [
    'filter.value.',
    'Adjust the filter value to match the field kind and operator shown by view_inspect(include: ["schema"]).',
  ],
  [
    'filter.',
    'Check filter field names, operators, and FilterTree structure ({ "op": "and"|"or", "children": [{ "field", "operator", "value" }] }) against view_inspect(include: ["schema"]).',
  ],
  [
    'config.',
    'Provide valid base view config fields (filter, filterMode: "simple"|"advanced", refresh: { "interval": null }).',
  ],
  [
    'record.sort.',
    'Set sort entries to [{ "field": "<sortableField>", "direction": "asc"|"desc" }] using sortable fields from view_inspect(include: ["schema"]).',
  ],
  [
    'record.kanban.',
    'Configure record.kanban with a valid declared enum lane field from view_inspect(include: ["schema"]).',
  ],
  [
    'record.',
    'Adjust record view fields, layout, pageSize, columns, or summaries to match catalog_discover(action: "view_schema").',
  ],
  [
    'analysis.having.',
    'Check having syntax and metric aliases against analysis.metrics[] and analysis capabilities in view_inspect(include: ["schema"]).',
  ],
  [
    'analysis.sort.',
    'Set analysis sort entries to declared group/metric aliases with direction "asc" or "desc" (respecting metricSort capability).',
  ],
  [
    'analysis.top.',
    'Configure analysis.top with valid within (group alias), metric (metric alias), positive count, and direction ("asc"|"desc") when supported.',
  ],
  [
    'analysis.group.',
    'Check group type, field, unit/part/interval, and capability flags via catalog_discover(action: "view_schema").',
  ],
  [
    'analysis.element',
    'Declare valid nested array paths from analysis.elements in catalog_discover(action: "view_schema") and provide non-empty element filters when specified.',
  ],
  [
    'analysis.derived.',
    'Reference declared non-moment metric aliases and valid format/decimals/currency in derived metrics.',
  ],
  [
    'analysis.',
    'Inspect supported analysis fields, group types, metrics, and limits via catalog_discover(action: "view_schema") or view_inspect(include: ["schema"]).',
  ],
  [
    'chart.',
    'Switch chart.type to one of fitCharts.compatible (or omit chart to auto-fit) and align chart slot aliases with groups[] and metrics[].',
  ],
];

function duplicateFieldHint(fields: readonly string[]): string {
  if (fields.length === 1) {
    return `Field "${fields[0]}" appears more than once in the same filter group. Combine multiple values with operator "in" (or a range with "between"), nest a subgroup for separate conditions, or replace the existing condition instead of duplicating the field in the same group.`;
  }
  const listed = fields.map(field => `"${field}"`).join(', ');
  return `Fields ${listed} appear more than once in the same filter group. Combine multiple values with operator "in" (or a range with "between"), nest a subgroup for separate conditions, or replace the existing conditions instead of duplicating a field in the same group.`;
}

/** Returns a concise self-correcting schema hint for validation issue codes. */
export function validationIssueHint(
  code: string,
  params?: Readonly<Record<string, unknown>>,
): string | undefined {
  if (
    code === 'filter.field.duplicate-in-group' &&
    typeof params?.field === 'string' &&
    params.field.length > 0
  ) {
    return duplicateFieldHint([params.field]);
  }
  const exact = ISSUE_HINTS[code];
  if (exact !== undefined) return exact;
  for (const [prefix, hint] of ISSUE_PREFIX_HINTS) {
    if (code.startsWith(prefix)) return hint;
  }
  return undefined;
}

/** Picks the top-level validation hint, aggregating conflicting field names for `filter.field.duplicate-in-group`. */
export function topValidationHint(
  errors: readonly Issue[],
  issuePayloads: readonly { readonly hint?: string }[],
  fallback: string,
): string {
  const dupFields = [
    ...new Set(
      errors
        .filter(found => found.code === 'filter.field.duplicate-in-group')
        .map(found => found.params?.field)
        .filter(
          (field): field is string =>
            typeof field === 'string' && field.length > 0,
        ),
    ),
  ];
  if (dupFields.length > 1) {
    return duplicateFieldHint(dupFields);
  }
  return issuePayloads.find(i => i.hint)?.hint ?? fallback;
}

/** Formats validation error issues into a structured `validation_failed` tool error with per-issue and top-level hints. */
export function buildAdHocValidationError(
  def: DataViewDefinition,
  errors: readonly Issue[],
): ToolJsonObject {
  const analysisFields = def.analysis
    ? def.analysis.fields.map(entry => entry.field)
    : def.fields.map(f => f.name);
  const issuePayloads = errors.map(found => {
    let hint: string | undefined;
    if (
      found.code === 'analysis.config.malformed' &&
      found.path[0] === 'table'
    ) {
      hint =
        'Omit "table" to use defaults, or set "table": { "columns": [{ "alias": "<group-or-metric-alias>" }] }.';
    } else if (
      found.code === 'analysis.config.malformed' &&
      found.path[0] === 'sort'
    ) {
      hint =
        'AnalysisViewConfig.sort entries use "alias" (not "field"): [{ "alias": "<group-or-metric-alias>", "direction": "asc" | "desc" }].';
    } else if (
      found.code === 'analysis.field.unknown' &&
      analysisFields.length > 0
    ) {
      hint = `Use only declared analysis fields for "${def.id}": ${formatBoundedList(analysisFields)}.`;
    } else {
      hint = validationIssueHint(found.code, found.params);
    }
    return {
      severity: found.severity,
      code: found.code,
      path: found.path.join('.'),
      ...(hint ? { hint } : {}),
    };
  });
  return toolError(
    'validation_failed',
    'Ad-hoc view config failed validation.',
    {
      issues: issuePayloads,
      hint: topValidationHint(
        errors,
        issuePayloads,
        `Inspect valid fields and capabilities via catalog_discover(action: "view_schema", definitionId: "${def.id}") before retrying.`,
      ),
    },
  );
}

/** Validates `adHoc.kind` against `adHoc.config.kind`, returning a self-correcting error when invalid. */
export function validateAdHocKindMatch(
  adHocKind: unknown,
  configKind: unknown,
): ToolJsonObject | null {
  if (
    adHocKind !== undefined &&
    adHocKind !== 'record' &&
    adHocKind !== 'analysis'
  ) {
    const printedKind =
      typeof adHocKind === 'string' ? adHocKind : JSON.stringify(adHocKind);
    return toolError(
      'invalid_arguments',
      `Invalid adHoc.kind "${printedKind}"; expected "record" or "analysis".`,
      {
        adHocKind: printedKind,
        hint: 'Set adHoc.kind to "record" or "analysis" to match adHoc.config.',
      },
    );
  }
  if (
    typeof adHocKind === 'string' &&
    typeof configKind === 'string' &&
    adHocKind !== configKind
  ) {
    return toolError(
      'invalid_arguments',
      `adHoc.kind ("${adHocKind}") does not match adHoc.config.kind ("${configKind}").`,
      {
        adHocKind,
        configKind,
        hint: `Align adHoc.kind and adHoc.config.kind: set both to "${adHocKind}" or both to "${configKind}".`,
      },
    );
  }
  return null;
}

const PERIOD_PRESETS: Readonly<
  Record<string, Readonly<Record<number, DateTimePreset>>>
> = {
  [PeriodUnits.DAY]: {
    [-2]: 'dayBeforeYesterday',
    [-1]: 'yesterday',
    0: 'today',
    1: 'tomorrow',
  },
  [PeriodUnits.WEEK]: {
    [-1]: 'lastWeek',
    0: 'thisWeek',
    1: 'nextWeek',
  },
  [PeriodUnits.MONTH]: {
    [-1]: 'lastMonth',
    0: 'thisMonth',
    1: 'nextMonth',
  },
  [PeriodUnits.YEAR]: {
    [-1]: 'lastYear',
    0: 'thisYear',
    1: 'nextYear',
  },
};

/** Whether `unit` is a valid Wow `PeriodUnit` wire string. */
export function isPeriodUnit(unit: unknown): boolean {
  return (
    typeof unit === 'string' && ownValue(PERIOD_PRESETS, unit) !== undefined
  );
}

/**
 * Maps a Wow `period` filter's `unit` and `offset` (default `0`) to its
 * view-engine `DateTimePreset`, or `undefined` when no preset holds that window.
 */
export function periodToPreset(
  unit: unknown,
  offset: unknown = 0,
): DateTimePreset | undefined {
  if (typeof unit !== 'string') return undefined;
  const presets = ownValue(PERIOD_PRESETS, unit);
  if (presets === undefined) return undefined;
  const resolved = offset === undefined ? 0 : offset;
  if (typeof resolved !== 'number' || !Number.isInteger(resolved)) {
    return undefined;
  }
  return ownValue(presets, String(resolved));
}

const PLURAL_RELATIVE_UNIT: Readonly<Record<string, string>> = {
  hours: 'hour',
  days: 'day',
  weeks: 'week',
  months: 'month',
  quarters: 'quarter',
  years: 'year',
};

const EPOCH_DIGITS = /^-?\d+$/;
const MIN_EPOCH_TEXT_DIGITS = {
  seconds: 9,
  milliseconds: 12,
} as const;

/**
 * Whether a trimmed digit-only string has enough digits to be an unambiguous
 * epoch timestamp for `unit` (9+ for seconds, 12+ for milliseconds), refusing
 * short numeric text such as `"2026"`.
 */
export function isValidEpochText(
  trimmed: string,
  unit: 'seconds' | 'milliseconds' | undefined,
): boolean {
  if (!EPOCH_DIGITS.test(trimmed)) return false;
  const digits = trimmed.startsWith('-') ? trimmed.slice(1) : trimmed;
  const minDigits =
    unit === 'seconds'
      ? MIN_EPOCH_TEXT_DIGITS.seconds
      : MIN_EPOCH_TEXT_DIGITS.milliseconds;
  return digits.length >= minDigits;
}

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
    if (EPOCH_DIGITS.test(trimmed)) {
      if (!isValidEpochText(trimmed, unit)) return null;
      const instant = readInstant(trimmed, unit);
      return instant !== undefined ? new Date(instant.ms).toISOString() : null;
    }
    const instant = readInstant(trimmed, unit);
    return instant !== undefined ? trimmed : null;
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
        // Any other zone than a name is validation's to refuse.
        ...(value.timeZone === undefined || value.timeZone === null
          ? {}
          : { timeZone: value.timeZone as string }),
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
