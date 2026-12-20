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
  aggregation,
  type AggregationExpression,
  type AggregationGroup,
  AggregationGroupType,
  type AggregationMetric,
  AggregationMetricType,
  type AggregationQuery,
  type HavingExpression,
  WindowFunction,
} from '@ahoo-wang/wow-client/dsl';
import { DeletionState } from '@ahoo-wang/wow-client/dsl';
import type { QueryModelDescriptor } from '@ahoo-wang/wow-client/dsl';
import {
  type FieldDescriptor,
  QueryFieldRoles,
} from '@ahoo-wang/wow-client/dsl';
import {
  type FilterExpression,
  FilterOperator,
  StringComparison,
  TimeUnit,
} from '@ahoo-wang/wow-client/dsl';
import { QuerySemanticTypes } from '@ahoo-wang/wow-client/dsl';
import type { FieldSort } from '@ahoo-wang/wow-client/dsl';
import type {
  ToolJsonObject,
  ToolJsonValue,
  ToolSchemaObject,
  WowTool,
} from '../core/contract.js';
import {
  buildEffectiveConfidentialPaths,
  validateAggregationInputs,
} from './aggregateValidation.js';
import {
  DEFAULT_MAX_OUTPUT_BYTES,
  toToolJsonValue,
  truncateListToBudget,
} from '../core/budget.js';
import {
  buildFieldLookup,
  buildFilterValidationFeedback,
  checkAggregatableField,
  collectExpressionFields,
  type FieldLookup,
  foldDeletionFilter,
  isPlainObject,
  parseDeletionState,
  parseModelTarget,
  supportsMissingKey,
  validateFilterExpression,
} from './descriptorValidation.js';
import {
  containsRedactedMarker,
  enrichClientError,
  formatBoundedList,
} from './errorHints.js';
import {
  confidentialPathsOf,
  REDACTED_VALUE,
  redactToolValue,
} from './redact.js';
import {
  formatClientError,
  type ListedModel,
  isAccessAllowed,
  modelAccessSubject,
  rejectForbiddenArgs,
  type ServiceRegistry,
  toolError,
  withUncheckedWarning,
} from './serviceRegistry.js';
import type {
  WowCatalogAccessSubject,
  WowModelTarget,
  WowVisualSuggestion,
} from './types.js';
import { ownValue } from '../core/ownKeys.js';

const DEFAULT_AGGREGATE_LIMIT = 50;
const HARD_AGGREGATE_LIMIT = 500;

const WOW_AGGREGATE_PARAMETERS: ToolSchemaObject = {
  type: 'object',
  additionalProperties: false,
  required: ['target', 'metrics'],
  properties: {
    service: {
      type: 'string',
      description: 'Optional logical service name in a multi-service setup.',
    },
    target: {
      type: 'object',
      additionalProperties: false,
      required: ['kind', 'context', 'name'],
      properties: {
        kind: { type: 'string', enum: ['snapshot', 'events', 'dataset'] },
        context: { type: 'string' },
        name: { type: 'string' },
      },
      description: 'Target snapshot, event stream, or dataset model.',
    },
    filter: {
      type: 'object',
      description:
        'Optional Wow V10 FilterExpression with lowercase kebab-case "op", e.g. { "op": "and", "operands": [{ "op": "eq", "field": "state.status", "value": "PAID" }, { "op": "in", "field": "state.region", "values": ["CN", "US"] }, { "op": "between", "field": "state.amount", "lowerBound": 100, "upperBound": 500 }] } (uses "operands", not "children"; "in"/"not-in" use "values" array; "between" uses "lowerBound" and "upperBound", not "value"; "before-today" requires "time": "00:00", or use "before-now").',
    },
    deletion: {
      type: 'string',
      enum: ['active', 'deleted', 'all'],
      description:
        'Optional V10 lowercase DeletionState folded into filter.deletion(...).',
    },
    elements: {
      type: 'array',
      maxItems: 5,
      items: {
        type: 'object',
        additionalProperties: false,
        required: ['path'],
        properties: {
          path: {
            type: 'string',
            description: 'Array field path to expand (e.g. "state.items").',
          },
          filter: {
            type: 'object',
            description: 'Optional element-scoped FilterExpression.',
          },
        },
      },
      description:
        'Optional array element expansion chain: [{ path, filter? }]. Element fields in groupBy/metrics are relative to path (do not repeat path prefix); root fields in groupBy require scope: "root".',
    },
    groupBy: {
      type: 'array',
      maxItems: 8,
      items: {
        type: 'object',
        additionalProperties: false,
        required: ['type', 'alias'],
        properties: {
          type: {
            type: 'string',
            enum: ['terms', 'histogram', 'date-histogram', 'date-part'],
          },
          alias: { type: 'string' },
          field: { type: 'string' },
          expression: { type: 'object' },
          scope: { type: 'string', enum: ['element', 'root'] },
          missingKey: { type: 'string' },
          interval: { type: 'number' },
          unit: {
            type: 'string',
            enum: [
              'year',
              'quarter',
              'month',
              'week',
              'day',
              'hour',
              'minute',
              'second',
            ],
          },
          part: {
            type: 'string',
            enum: [
              'day-of-week',
              'day-of-month',
              'hour-of-day',
              'month-of-year',
            ],
          },
          timeZone: { type: 'string' },
          dense: { type: 'boolean' },
        },
      },
      description:
        'Grouping definitions: terms ({ type, alias, field|expression, missingKey?, scope? }), histogram ({ type, alias, field|expression, interval, scope? }), date-histogram ({ type, alias, field, unit, timeZone?, dense?, scope? }), date-part ({ type, alias, field, part, timeZone?, dense?, scope? }).',
    },
    metrics: {
      type: 'array',
      minItems: 1,
      maxItems: 16,
      items: {
        type: 'object',
        additionalProperties: false,
        required: ['type', 'alias'],
        properties: {
          type: {
            type: 'string',
            enum: [
              'count',
              'numeric',
              'distinct-count',
              'percentile',
              'any',
              'first',
              'last',
              'derived',
            ],
          },
          alias: { type: 'string' },
          filter: { type: 'object' },
          function: {
            type: 'string',
            enum: ['sum', 'avg', 'min', 'max', 'stddev', 'variance'],
          },
          expression: { type: 'object' },
          percentile: { type: 'number' },
          field: {
            type: 'string',
            description:
              'Field path for "any", "first", and "last" metrics only (do NOT use on "numeric"; use expression: { type: "field", field }).',
          },
          orderBy: { type: 'string' },
        },
      },
      description:
        'Numeric metric example: { "type": "numeric", "function": "sum", "expression": { "type": "field", "field": "state.amount" }, "alias": "total" }. IMPORTANT: "numeric" metrics require expression: { "type": "field", "field": "<path>" } (do NOT pass a top-level "field" property). Metric definitions: count ({ type, alias, filter? }), numeric ({ type, function, expression, alias, filter? }), distinct-count ({ type, expression, alias, filter? }), percentile ({ type, expression, percentile, alias, filter? }), any ({ type, field, alias, filter? }), first|last ({ type, field, alias, orderBy?, filter? }), derived ({ type: "derived", alias, expression: { type: "binary", operator: "divide", left: { type: "metric-ref", metric }, right: { type: "metric-ref", metric } } }).',
    },
    having: {
      type: 'object',
      description: 'Optional post-aggregation HavingExpression.',
    },
    sort: {
      type: 'array',
      maxItems: 8,
      items: {
        type: 'object',
        additionalProperties: false,
        required: ['field', 'direction'],
        properties: {
          field: { type: 'string' },
          direction: { type: 'string', enum: ['asc', 'desc'] },
        },
      },
    },
    limit: {
      type: 'integer',
      minimum: 1,
      maximum: 500,
      description: 'Maximum grouped rows to return (defaults to 50).',
    },
    suggestChart: {
      type: 'boolean',
      description:
        'When true (default), includes a visualSuggestion with suggestedAnalysisConfig for interactive chart rendering.',
    },
  },
};

function validateAggregationAgainstDescriptor(
  query: AggregationQuery,
  descriptor: QueryModelDescriptor,
  lookup: FieldLookup,
): string[] {
  const issues: string[] = [];
  const innerScope =
    query.elements && query.elements.length > 0
      ? query.elements[query.elements.length - 1].path
      : undefined;

  for (const elem of query.elements ?? []) {
    if (elem.filter !== undefined) {
      issues.push(
        ...validateFilterExpression(elem.filter, descriptor, lookup, elem.path),
      );
    }
  }

  for (const group of query.groupBy ?? []) {
    const scope = group.scope === 'root' ? undefined : innerScope;
    if (typeof group.field === 'string') {
      const protectedIssue = checkAggregatableField(group.field, lookup, scope);
      if (protectedIssue) {
        issues.push(protectedIssue);
      } else {
        const desc = lookup.resolve(group.field, scope);
        if (desc) {
          const allowedGroups = desc.aggregate?.groups ?? [];
          if (!allowedGroups.includes(group.type)) {
            issues.push(
              `Group type "${group.type}" is not supported on field "${group.field}".`,
            );
          }
        }
      }
    }
    if ('expression' in group && group.expression !== undefined) {
      const groupFields: string[] = [];
      collectExpressionFields(group.expression, groupFields);
      for (const f of groupFields) {
        const protectedIssue = checkAggregatableField(f, lookup, scope);
        if (protectedIssue) issues.push(protectedIssue);
      }
    }
    if (
      group.type === AggregationGroupType.DATE_HISTOGRAM &&
      descriptor.analysis.dateUnits.length > 0 &&
      !descriptor.analysis.dateUnits.includes(group.unit)
    ) {
      issues.push(
        `Date unit "${group.unit}" is not supported. Allowed units: ${descriptor.analysis.dateUnits.join(', ')}.`,
      );
    }
    if (
      group.type === AggregationGroupType.DATE_PART &&
      descriptor.analysis.dateParts.length > 0 &&
      !descriptor.analysis.dateParts.includes(group.part)
    ) {
      issues.push(
        `Date part "${group.part}" is not supported. Allowed parts: ${descriptor.analysis.dateParts.join(', ')}.`,
      );
    }
  }

  for (const metric of query.metrics) {
    if (
      descriptor.analysis.metrics.length > 0 &&
      !descriptor.analysis.metrics.includes(metric.type)
    ) {
      issues.push(
        `Metric type "${metric.type}" is not supported by this model. Allowed metrics: ${descriptor.analysis.metrics.join(', ')}.`,
      );
    }
    if ('field' in metric && typeof metric.field === 'string') {
      const protectedIssue = checkAggregatableField(
        metric.field,
        lookup,
        innerScope,
      );
      if (protectedIssue) issues.push(protectedIssue);
    }
    if ('orderBy' in metric && typeof metric.orderBy === 'string') {
      const protectedIssue = checkAggregatableField(
        metric.orderBy,
        lookup,
        innerScope,
      );
      if (protectedIssue) issues.push(protectedIssue);
    }
    if ('expression' in metric) {
      const exprFields: string[] = [];
      collectExpressionFields(
        metric.expression as AggregationExpression,
        exprFields,
      );
      for (const f of exprFields) {
        const protectedIssue = checkAggregatableField(f, lookup, innerScope);
        if (protectedIssue) issues.push(protectedIssue);
      }
    }
    if (
      metric.type === AggregationMetricType.NUMERIC &&
      metric.expression.type === 'field'
    ) {
      const desc = lookup.resolve(metric.expression.field, innerScope);
      if (desc?.aggregate !== undefined) {
        const allowedFns = desc.aggregate.functions;
        if (!allowedFns.includes(metric.function)) {
          if (temporalInfoOf(desc).temporal) {
            issues.push(
              `Numeric function "${metric.function}" is not supported on temporal field "${metric.expression.field}". Use "first"/"last" metrics for earliest/latest timestamps, or "date-histogram" in groupBy.`,
            );
          } else if (allowedFns.length === 0) {
            issues.push(
              `Field "${metric.expression.field}" does not support numeric aggregation function "${metric.function}".`,
            );
          } else {
            issues.push(
              `Numeric function "${metric.function}" is not supported on field "${metric.expression.field}". Allowed functions: ${allowedFns.join(', ')}.`,
            );
          }
        }
      }
    }
    if (metric.type === AggregationMetricType.DERIVED) {
      const windows = descriptor.analysis.windows ?? [];
      const windowNames = collectDerivedWindows(metric.expression);
      for (const fn of windowNames) {
        if (!windows.includes(fn)) {
          issues.push(
            `Window function "${fn}" is not supported by this model.`,
          );
        }
      }
    }
    if ('filter' in metric && metric.filter !== undefined) {
      issues.push(
        ...validateFilterExpression(
          metric.filter,
          descriptor,
          lookup,
          innerScope,
          'metric-filter',
        ),
      );
    }
  }

  if (
    query.having !== undefined &&
    descriptor.analysis.having.metrics.length === 0
  ) {
    issues.push('This model does not support "having" clauses.');
  }

  return issues;
}

const WINDOW_TYPES: ReadonlySet<string> = new Set(
  Object.values(WindowFunction),
);

function collectDerivedWindows(expr: unknown): string[] {
  if (!isPlainObject(expr)) return [];
  if (typeof expr.type === 'string' && WINDOW_TYPES.has(expr.type)) {
    return [expr.type];
  }
  if (expr.type === 'binary') {
    return [
      ...collectDerivedWindows(expr.left),
      ...collectDerivedWindows(expr.right),
    ];
  }
  return [];
}

function recommendChartType(
  groups: readonly AggregationGroup[],
  metrics: readonly AggregationMetric[],
  rowCount: number,
): string {
  if (groups.length === 0) {
    return 'metric';
  }
  const hasDateGroup = groups.some(
    g => g.type === AggregationGroupType.DATE_HISTOGRAM,
  );
  if (hasDateGroup) {
    return 'line';
  }
  if (groups.length === 1 && metrics.length === 1 && rowCount <= 6) {
    return 'pie';
  }
  if (groups.length >= 2 && metrics.length === 1) {
    return 'heatmap';
  }
  return 'bar';
}

const CALENDAR_OP_TO_PRESET: Readonly<Record<string, string>> = {
  [FilterOperator.TODAY]: 'today',
  [FilterOperator.YESTERDAY]: 'yesterday',
  [FilterOperator.TOMORROW]: 'tomorrow',
  [FilterOperator.THIS_WEEK]: 'thisWeek',
  [FilterOperator.LAST_WEEK]: 'lastWeek',
  [FilterOperator.NEXT_WEEK]: 'nextWeek',
  [FilterOperator.THIS_MONTH]: 'thisMonth',
  [FilterOperator.LAST_MONTH]: 'lastMonth',
  [FilterOperator.NEXT_MONTH]: 'nextMonth',
  [FilterOperator.THIS_YEAR]: 'thisYear',
  [FilterOperator.LAST_YEAR]: 'lastYear',
  [FilterOperator.NEXT_YEAR]: 'nextYear',
};

const PRESENCE_FILTER_OPS: ReadonlySet<string> = new Set([
  FilterOperator.IS_NULL,
  FilterOperator.IS_NOT_NULL,
  FilterOperator.EXISTS,
  FilterOperator.NOT_EXISTS,
  FilterOperator.IS_EMPTY,
  FilterOperator.IS_EMPTY_STRING,
  FilterOperator.IS_NOT_EMPTY_STRING,
  FilterOperator.BEFORE_NOW,
  FilterOperator.AFTER_NOW,
]);

function temporalInfoOf(fieldDesc: FieldDescriptor | undefined): {
  readonly temporal: boolean;
  readonly isSeconds: boolean;
  /** Whether the field holds instants (an epoch, an event time). */
  readonly instant: boolean;
  /** Whether the field holds days (the store's date type). */
  readonly days: boolean;
} {
  const none = { temporal: false, isSeconds: false, instant: false };
  if (!fieldDesc) return { ...none, days: false };
  const semType = fieldDesc.semantic?.type;
  if (
    semType === QuerySemanticTypes.TEMPORAL_DATE ||
    semType === QuerySemanticTypes.TEMPORAL_FORMATTED
  ) {
    return {
      ...none,
      temporal: true,
      days: semType === QuerySemanticTypes.TEMPORAL_DATE,
    };
  }
  if (semType === QuerySemanticTypes.TEMPORAL_EPOCH) {
    return {
      temporal: true,
      isSeconds: fieldDesc.semantic?.timeUnit === TimeUnit.SECONDS,
      instant: true,
      days: false,
    };
  }
  if (
    fieldDesc.role === QueryFieldRoles.EVENT_TIME ||
    fieldDesc.role === QueryFieldRoles.FIRST_EVENT_TIME
  ) {
    return { temporal: true, isSeconds: false, instant: true, days: false };
  }
  return { ...none, days: false };
}

/** A day written alone, `yyyy-MM-dd`. */
const DAY_ONLY = /^\d{4}-\d{2}-\d{2}$/;

/** An instant written with its offset, which every reader reads alike. */
const EXACT_INSTANT = /T.*(?:Z|[+-]\d{2}:?\d{2})$/i;

/**
 * Whether a view reads `bound` on a field as the service read it: on a
 * field of instants only an instant with its offset is (a day or a wall
 * time is read in the viewer's zone, the service's may differ).
 */
function sameBound(bound: string, instant: boolean): boolean {
  return !instant || EXACT_INSTANT.test(bound);
}

/** Whether an ISO-8601 duration is zero (`PT0S`, `P0D`, `-PT0S`). */
function isZeroDuration(text: unknown): boolean {
  return (
    typeof text === 'string' &&
    /^[+-]?P(?:T)?(?:0+[YMWDHS]|T0+[HMS])*$/i.test(text) &&
    !/[1-9]/.test(text)
  );
}

function toIsoDateBound(raw: unknown, isSeconds: boolean): string | null {
  const scale = isSeconds ? 1000 : 1;
  if (typeof raw === 'number' && Number.isFinite(raw)) {
    const date = new Date(raw * scale);
    return Number.isNaN(date.getTime()) ? null : date.toISOString();
  }
  if (typeof raw === 'string') {
    const trimmed = raw.trim();
    if (trimmed === '') return null;
    if (/^-?\d+$/.test(trimmed)) {
      const date = new Date(Number(trimmed) * scale);
      return Number.isNaN(date.getTime()) ? null : date.toISOString();
    }
    if (!Number.isNaN(Date.parse(trimmed))) {
      return trimmed;
    }
  }
  return null;
}

/**
 * The view filter nodes `expr` means, or `null` where any part of it has no
 * view filter of the same meaning (match-none, search, an id or tenant
 * filter, a case-insensitive comparison, a strict bound on a day): a chart
 * of a broader filter would show other numbers than the aggregate (#9878).
 */
function convertFilterNode(
  expr: FilterExpression,
  lookup: FieldLookup,
  descriptor: QueryModelDescriptor,
  scope?: string,
): Record<string, unknown>[] | null {
  if (expr.op === FilterOperator.MATCH_ALL) {
    return [];
  }
  if (
    expr.op === FilterOperator.AND ||
    expr.op === FilterOperator.OR ||
    expr.op === FilterOperator.NOR
  ) {
    const children: Record<string, unknown>[] = [];
    for (const operand of expr.operands) {
      const converted = convertFilterNode(operand, lookup, descriptor, scope);
      if (converted === null) return null;
      // No condition (match-all, the active deletion default) is a
      // condition under or and nor: everything, or nothing.
      if (converted.length === 0 && expr.op !== FilterOperator.AND) return null;
      for (const node of converted) {
        if (
          expr.op === FilterOperator.AND &&
          node.op === FilterOperator.AND &&
          Array.isArray(node.children)
        ) {
          children.push(...(node.children as Record<string, unknown>[]));
        } else {
          children.push(node);
        }
      }
    }
    if (expr.op === FilterOperator.OR) {
      const merged: Record<string, unknown>[] = [];
      const inByField = new Map<string, Record<string, unknown>>();
      for (const child of children) {
        if (
          typeof child.field === 'string' &&
          child.operator === FilterOperator.IN &&
          Array.isArray(child.value)
        ) {
          const existing = inByField.get(child.field);
          if (existing) {
            const values = existing.value as unknown[];
            for (const v of child.value) {
              if (!values.includes(v)) values.push(v);
            }
            continue;
          }
          const copy = { ...child, value: [...child.value] };
          inByField.set(child.field, copy);
          merged.push(copy);
        } else {
          merged.push(child);
        }
      }
      if (merged.length === 1) return merged;
      return [{ op: expr.op, children: merged }];
    }
    if (expr.op === FilterOperator.AND && children.length === 0) {
      return [];
    }
    return [{ op: expr.op, children }];
  }
  if (expr.op === FilterOperator.DELETION) {
    if (expr.state === DeletionState.ACTIVE) {
      return [];
    }
    const deletedField = descriptor.fields.find(
      f => f.role === QueryFieldRoles.DELETED,
    );
    return [
      {
        field: deletedField?.path ?? 'deleted',
        operator: FilterOperator.DELETION,
        value: expr.state,
      },
    ];
  }
  if (expr.op === FilterOperator.ELEMENT_MATCH) {
    const predicate = toFilterTree(
      expr.predicate,
      lookup,
      descriptor,
      expr.field,
    );
    if (predicate === null) return null;
    return [
      {
        field: expr.field,
        operator: FilterOperator.ELEMENT_MATCH,
        value: predicate,
      },
    ];
  }
  if (!('field' in expr) || typeof expr.field !== 'string') {
    return null;
  }
  if (
    'stringComparison' in expr &&
    expr.stringComparison === StringComparison.CASE_INSENSITIVE
  ) {
    return null;
  }

  const field = expr.field;
  const fieldDesc = lookup.resolve(field, scope);
  const { temporal, isSeconds, instant, days } = temporalInfoOf(fieldDesc);
  const isEnum = Array.isArray(fieldDesc?.enum) && fieldDesc.enum.length > 0;

  if (
    (expr.op === FilterOperator.BEFORE_NOW ||
      expr.op === FilterOperator.AFTER_NOW) &&
    (!isZeroDuration(expr.offset) ||
      ('timeZone' in expr && expr.timeZone !== undefined))
  ) {
    // The view's before-now and after-now are at now itself.
    return null;
  }
  if (PRESENCE_FILTER_OPS.has(expr.op)) {
    return [{ field, operator: expr.op, value: null }];
  }
  // A calendar window or recent days is read in the query's zone, or UTC,
  // and a view's window in the viewer's: no view value holds the zone.
  if (
    ownValue(CALENDAR_OP_TO_PRESET, expr.op) !== undefined ||
    expr.op === FilterOperator.RECENT_DAYS
  ) {
    return null;
  }
  if (expr.op === FilterOperator.BETWEEN) {
    if (temporal) {
      const from = toIsoDateBound(expr.lowerBound, isSeconds);
      const to = toIsoDateBound(expr.upperBound, isSeconds);
      if (
        (from !== null && !sameBound(from, instant)) ||
        (to !== null && !sameBound(to, instant))
      ) {
        return null;
      }
      if (from !== null && to !== null) {
        return [
          {
            field,
            operator: FilterOperator.BETWEEN,
            value: { type: 'absolute', from, to },
          },
        ];
      }
    }
    return [
      {
        field,
        operator: FilterOperator.BETWEEN,
        value: [expr.lowerBound, expr.upperBound],
      },
    ];
  }
  if (
    expr.op === FilterOperator.IN ||
    expr.op === FilterOperator.NOT_IN ||
    expr.op === FilterOperator.CONTAINS_ALL
  ) {
    return [{ field, operator: expr.op, value: expr.values }];
  }
  if (expr.op === FilterOperator.EQ || expr.op === FilterOperator.NE) {
    if (expr.value === null) {
      return [
        {
          field,
          operator:
            expr.op === FilterOperator.EQ
              ? FilterOperator.IS_NULL
              : FilterOperator.IS_NOT_NULL,
          value: null,
        },
      ];
    }
    if (isEnum) {
      return [
        {
          field,
          operator:
            expr.op === FilterOperator.EQ
              ? FilterOperator.IN
              : FilterOperator.NOT_IN,
          value: [expr.value],
        },
      ];
    }
    if (temporal && expr.op === FilterOperator.EQ) {
      const bound = toIsoDateBound(expr.value, isSeconds);
      if (bound !== null && !sameBound(bound, instant)) return null;
      if (bound !== null) {
        return [
          {
            field,
            operator: FilterOperator.BETWEEN,
            value: { type: 'absolute', from: bound, to: bound },
          },
        ];
      }
    }
    return [{ field, operator: expr.op, value: expr.value }];
  }
  if (
    expr.op === FilterOperator.GT ||
    expr.op === FilterOperator.GTE ||
    expr.op === FilterOperator.LT ||
    expr.op === FilterOperator.LTE
  ) {
    if (temporal) {
      const inclusive = toIsoDateBound(expr.value, isSeconds);
      if (inclusive !== null && !sameBound(inclusive, instant)) return null;
      // A view compares a date by on-or-after and on-or-before only: a
      // strict bound is the next value the field can hold, or none.
      const bound =
        inclusive === null ||
        expr.op === FilterOperator.GTE ||
        expr.op === FilterOperator.LTE
          ? inclusive
          : nextBound(inclusive, expr.op === FilterOperator.GT, {
              isSeconds,
              instant,
              days,
            });
      if (inclusive !== null && bound === null) return null;
      if (bound !== null) {
        const mappedOp =
          expr.op === FilterOperator.GT || expr.op === FilterOperator.GTE
            ? FilterOperator.GTE
            : FilterOperator.LTE;
        return [
          {
            field,
            operator: mappedOp,
            value: { type: 'absolute', from: bound },
          },
        ];
      }
    }
    return [{ field, operator: expr.op, value: expr.value }];
  }
  if (
    expr.op === FilterOperator.CONTAINS ||
    expr.op === FilterOperator.STARTS_WITH ||
    expr.op === FilterOperator.ENDS_WITH
  ) {
    return [{ field, operator: expr.op, value: expr.value }];
  }
  return null;
}

/**
 * The value next after (`later`) or before a bound, one step of the field
 * away: the adjacent day on a field of days, the adjacent millisecond or
 * second on a field of instants; `null` where no step is the same on every
 * reader (a day on a field of instants, any bound on another field).
 */
function nextBound(
  bound: string,
  later: boolean,
  field: {
    readonly isSeconds: boolean;
    readonly instant: boolean;
    readonly days: boolean;
  },
): string | null {
  if (field.days && DAY_ONLY.test(bound)) {
    const day = new Date(`${bound}T00:00:00Z`);
    day.setUTCDate(day.getUTCDate() + (later ? 1 : -1));
    return day.toISOString().slice(0, 10);
  }
  if (!field.instant || !EXACT_INSTANT.test(bound)) return null;
  const step = field.isSeconds ? 1000 : 1;
  return new Date(Date.parse(bound) + (later ? step : -step)).toISOString();
}

function toFilterTree(
  expr: FilterExpression | undefined,
  lookup: FieldLookup,
  descriptor: QueryModelDescriptor,
  scope?: string,
): Record<string, unknown> | null {
  if (!expr) return { op: FilterOperator.AND, children: [] };
  const nodes = convertFilterNode(expr, lookup, descriptor, scope);
  if (nodes === null) return null;
  if (nodes.length === 1 && Array.isArray(nodes[0].children)) {
    return nodes[0];
  }
  return { op: FilterOperator.AND, children: nodes };
}

function isSimpleFilterTree(tree: Record<string, unknown>): boolean {
  if (tree.op !== FilterOperator.AND || !Array.isArray(tree.children)) {
    return false;
  }
  return tree.children.every(child => {
    const node = child as Record<string, unknown>;
    if (!Array.isArray(node.children)) return true;
    return (
      node.op === FilterOperator.NOR &&
      node.children.length === 1 &&
      !Array.isArray((node.children[0] as Record<string, unknown>).children)
    );
  });
}

function buildSuggestedChart(
  chartType: string,
  groups: readonly AggregationGroup[],
  metrics: readonly AggregationMetric[],
): Record<string, unknown> {
  const firstMetric = metrics[0].alias;
  if (chartType === 'metric') {
    return { type: 'metric', metric: { metric: firstMetric } };
  }
  if (chartType === 'pie') {
    return {
      type: 'pie',
      pie: { category: groups[0].alias, value: firstMetric },
    };
  }
  if (chartType === 'heatmap') {
    return {
      type: 'heatmap',
      heatmap: { x: groups[0].alias, y: groups[1].alias, value: firstMetric },
    };
  }
  return {
    type: chartType,
    cartesian: {
      x: groups[0].alias,
      ...(groups.length >= 2 && metrics.length === 1
        ? { splitBy: groups[1].alias }
        : {}),
      series: metrics.map(metric => ({ metric: metric.alias })),
    },
  };
}

function buildVisualSuggestion(
  target: WowModelTarget,
  admitted: AggregationQuery,
  lookup: FieldLookup,
  descriptor: QueryModelDescriptor,
  rowCount: number,
  resolveDefinitionId?: (target: WowModelTarget) => string | null,
): WowVisualSuggestion | undefined {
  const groups = admitted.groupBy ?? [];
  const recommendedChartType = recommendChartType(
    groups,
    admitted.metrics,
    rowCount,
  );
  const definitionId = resolveDefinitionId ? resolveDefinitionId(target) : null;
  const filterTree = toFilterTree(admitted.filter, lookup, descriptor);
  const innerScope =
    admitted.elements && admitted.elements.length > 0
      ? admitted.elements[admitted.elements.length - 1].path
      : undefined;
  const elements = admitted.elements?.map(elem =>
    elem.filter !== undefined
      ? {
          ...elem,
          filter: toFilterTree(elem.filter, lookup, descriptor, elem.path),
        }
      : elem,
  );
  const metrics = admitted.metrics.map(metric =>
    'filter' in metric && metric.filter !== undefined
      ? {
          ...metric,
          filter: toFilterTree(metric.filter, lookup, descriptor, innerScope),
        }
      : metric,
  );
  // A filter a view cannot hold to the same meaning gives no suggestion.
  if (
    filterTree === null ||
    elements?.some(elem => elem.filter === null) === true ||
    metrics.some(metric => 'filter' in metric && metric.filter === null)
  ) {
    return undefined;
  }
  const suggestedAnalysisConfig = toToolJsonValue({
    kind: 'analysis',
    filter: filterTree,
    filterMode: isSimpleFilterTree(filterTree) ? 'simple' : 'advanced',
    refresh: { interval: null },
    ...(elements ? { elements } : {}),
    groups,
    metrics,
    ...(admitted.having ? { having: admitted.having } : {}),
    sort: admitted.sort
      ? admitted.sort.map(entry => ({
          alias: entry.field,
          direction: entry.direction,
        }))
      : [],
    ...(admitted.limit !== undefined ? { limit: admitted.limit } : {}),
    layout: 'chart',
    table: { columns: [] },
    chart: buildSuggestedChart(recommendedChartType, groups, admitted.metrics),
  }) as ToolJsonObject;

  return {
    definitionId,
    recommendedChartType,
    suggestedAnalysisConfig,
  };
}

function normalizeGroupByMissingKeys(
  rawGroupBy: unknown,
  lookup: FieldLookup,
  descriptor: QueryModelDescriptor,
  innerScope: string | undefined,
): {
  readonly groupBy: unknown;
  readonly warnings: readonly string[];
} {
  if (!Array.isArray(rawGroupBy) || rawGroupBy.length === 0) {
    return { groupBy: rawGroupBy, warnings: [] };
  }
  const elementPaths = new Set(descriptor.elements.map(e => e.path));
  const warnings: string[] = [];
  let changed = false;
  const normalized = rawGroupBy.map((rawGroup, i) => {
    if (
      !isPlainObject(rawGroup) ||
      rawGroup.type !== AggregationGroupType.TERMS ||
      rawGroup.missingKey === undefined ||
      typeof rawGroup.field !== 'string' ||
      rawGroup.field.trim() === ''
    ) {
      return rawGroup;
    }
    const scope = rawGroup.scope === 'root' ? undefined : innerScope;
    const desc = lookup.resolve(rawGroup.field, scope);
    if (desc === undefined || supportsMissingKey(desc, elementPaths)) {
      return rawGroup;
    }
    changed = true;
    const rest: Record<string, unknown> = { ...rawGroup };
    delete rest.missingKey;
    warnings.push(
      `Ignored groupBy[${i}].missingKey for field "${rawGroup.field}": missingKey is only supported on single-valued string fields.`,
    );
    return rest;
  });
  return {
    groupBy: changed ? normalized : rawGroupBy,
    warnings,
  };
}

/**
 * Builds the read-only `wow_aggregate` tool for ad-hoc aggregations with
 * visual chart suggestions.
 */
export function createWowAggregateTool(
  registry: ServiceRegistry,
  options?: {
    readonly maxOutputBytes?: number;
    readonly resolveDefinitionId?: (target: WowModelTarget) => string | null;
    readonly canAccess?: (subject: WowCatalogAccessSubject) => boolean;
  },
): WowTool {
  const maxBytes = options?.maxOutputBytes ?? DEFAULT_MAX_OUTPUT_BYTES;

  return {
    name: 'wow_aggregate',
    title: 'Run Wow Aggregation',
    description:
      'Execute ad-hoc V10 aggregations over snapshots, event streams, or datasets with descriptor validation, exact-number handling, and suggested chart configuration.',
    domain: 'wow',
    safety: 'read',
    risk: 'safe',
    parameters: WOW_AGGREGATE_PARAMETERS,
    async execute(args, ctx): Promise<ToolJsonValue> {
      const forbidden = rejectForbiddenArgs(args);
      if (forbidden) return toToolJsonValue(forbidden);

      const targetParsed = parseModelTarget(args.target);
      if (!targetParsed.ok) {
        return toToolJsonValue(
          toolError('invalid_arguments', targetParsed.message, {
            hints: [
              'Call catalog_discover(action: "list") to get canonical { kind, context, name } target coordinates.',
            ],
          }),
        );
      }
      const target = targetParsed.target;

      if (!Array.isArray(args.metrics) || args.metrics.length === 0) {
        const usedAggregations = 'aggregations' in args;
        return toToolJsonValue(
          toolError(
            'invalid_arguments',
            usedAggregations
              ? 'wow_aggregate uses "metrics" (not "aggregations") as a non-empty array of V10 AggregationMetric definitions.'
              : '"metrics" must be a non-empty array of V10 AggregationMetric definitions.',
            {
              hints: [
                usedAggregations
                  ? 'Rename "aggregations" to "metrics", e.g. [{ "type": "count", "alias": "count" }] or [{ "type": "numeric", "function": "sum", "expression": { "type": "field", "field": "state.amount" }, "alias": "total" }].'
                  : 'Provide at least one metric, e.g. [{ "type": "count", "alias": "count" }] or [{ "type": "numeric", "function": "sum", "expression": { "type": "field", "field": "state.amount" }, "alias": "total" }].',
              ],
            },
          ),
        );
      }

      const serviceResolved = registry.resolve(
        typeof args.service === 'string' ? args.service : undefined,
      );
      if (!serviceResolved.ok) {
        return toToolJsonValue(serviceResolved.error);
      }
      const serviceName = serviceResolved.name;
      if (
        !isAccessAllowed(
          options?.canAccess,
          modelAccessSubject(serviceName, target),
        )
      ) {
        return toToolJsonValue(
          toolError(
            'forbidden',
            `Access denied to ${target.kind} model "${target.context}.${target.name}" in service "${serviceName}".`,
            {
              hints: [
                'Caller lacks access to this model; do not retry the same call. Check catalog_discover(action: "list") for accessible models.',
              ],
            },
          ),
        );
      }

      let activeDescriptor: QueryModelDescriptor | undefined;
      let listed: Pick<ListedModel, 'unchecked'> = {};
      try {
        const model = await registry.findModel(
          serviceName,
          target.kind,
          target.context,
          target.name,
          ctx.signal,
        );
        listed = model;
        const descriptor = await registry.describe(
          serviceName,
          model,
          ctx.signal,
        );
        activeDescriptor = descriptor;
        const lookup = buildFieldLookup(descriptor);
        const confidential = confidentialPathsOf(descriptor);

        const deletionParsed = parseDeletionState(args.deletion);
        if (!deletionParsed.ok) {
          return toToolJsonValue(
            toolError('validation_failed', deletionParsed.issue, {
              hints: ['Set "deletion" to "active", "deleted", or "all".'],
            }),
          );
        }

        if (args.filter !== undefined) {
          const filterIssues = validateFilterExpression(
            args.filter,
            descriptor,
            lookup,
          );
          if (filterIssues.length > 0) {
            const feedback = buildFilterValidationFeedback(
              args.filter,
              descriptor,
              lookup,
            );
            return toToolJsonValue(
              toolError('validation_failed', filterIssues.join(' '), {
                details: {
                  issues: filterIssues,
                  ...(feedback.allowedOperators
                    ? { allowedOperators: feedback.allowedOperators }
                    : {}),
                  ...(feedback.sampleFilterableFields
                    ? {
                        sampleFilterableFields: feedback.sampleFilterableFields,
                      }
                    : {}),
                },
                hints: feedback.hints,
              }),
            );
          }
        }

        const effectiveFilter = foldDeletionFilter(
          args.filter as FilterExpression | undefined,
          deletionParsed.state,
        );

        if (
          args.limit !== undefined &&
          (typeof args.limit !== 'number' ||
            !Number.isInteger(args.limit) ||
            args.limit < 1)
        ) {
          return toToolJsonValue(
            toolError(
              'validation_failed',
              `Invalid limit "${String(args.limit)}". Expected a positive integer >= 1.`,
              {
                hints: [
                  `Set "limit" to a positive integer (1..${Math.min(HARD_AGGREGATE_LIMIT, descriptor.limits.aggregation.maxLimit)}).`,
                ],
              },
            ),
          );
        }
        const maxAllowedLimit = Math.min(
          HARD_AGGREGATE_LIMIT,
          descriptor.limits.aggregation.maxLimit,
        );
        const requestedLimit =
          typeof args.limit === 'number' ? args.limit : DEFAULT_AGGREGATE_LIMIT;
        const clampedLimit = Math.max(
          1,
          Math.min(maxAllowedLimit, requestedLimit),
        );

        const inputValidation = validateAggregationInputs(
          args.elements,
          args.groupBy,
          args.metrics,
          args.having,
          args.sort,
        );
        if (!inputValidation.ok) {
          return toToolJsonValue(
            toolError('validation_failed', inputValidation.issues.join(' '), {
              details: { issues: [...inputValidation.issues] },
              hints: [...inputValidation.hints],
            }),
          );
        }
        const sanitizedElements = inputValidation.elements;
        const normalizedMetrics = inputValidation.metrics;
        const normalizationWarnings = inputValidation.warnings;

        for (let i = 0; i < (sanitizedElements?.length ?? 0); i += 1) {
          const elem = sanitizedElements![i];
          if (elem.filter !== undefined) {
            const elemFilterIssues = validateFilterExpression(
              elem.filter,
              descriptor,
              lookup,
              elem.path,
              'aggregation-element',
            );
            if (elemFilterIssues.length > 0) {
              const feedback = buildFilterValidationFeedback(
                elem.filter,
                descriptor,
                lookup,
                elem.path,
                'aggregation-element',
              );
              return toToolJsonValue(
                toolError(
                  'validation_failed',
                  `elements[${i}].filter: ${elemFilterIssues.join(' ')}`,
                  {
                    details: {
                      issues: elemFilterIssues,
                      ...(feedback.allowedOperators
                        ? { allowedOperators: feedback.allowedOperators }
                        : {}),
                    },
                    hints: feedback.hints,
                  },
                ),
              );
            }
          }
        }

        const innerScope =
          sanitizedElements && sanitizedElements.length > 0
            ? sanitizedElements[sanitizedElements.length - 1].path
            : undefined;
        for (let i = 0; i < normalizedMetrics.length; i += 1) {
          const metricObj = normalizedMetrics[i] as Record<string, unknown>;
          if (metricObj.filter !== undefined) {
            const metricFilterIssues = validateFilterExpression(
              metricObj.filter,
              descriptor,
              lookup,
              innerScope,
              'metric-filter',
            );
            if (metricFilterIssues.length > 0) {
              const feedback = buildFilterValidationFeedback(
                metricObj.filter,
                descriptor,
                lookup,
                innerScope,
                'metric-filter',
              );
              return toToolJsonValue(
                toolError(
                  'validation_failed',
                  `metrics[${i}].filter: ${metricFilterIssues.join(' ')}`,
                  {
                    details: {
                      issues: metricFilterIssues,
                      ...(feedback.allowedOperators
                        ? { allowedOperators: feedback.allowedOperators }
                        : {}),
                    },
                    hints: feedback.hints,
                  },
                ),
              );
            }
          }
        }

        const { groupBy: sanitizedGroupBy, warnings: missingKeyWarnings } =
          normalizeGroupByMissingKeys(
            args.groupBy,
            lookup,
            descriptor,
            innerScope,
          );
        const allNormalizationWarnings = [
          ...normalizationWarnings,
          ...missingKeyWarnings,
        ];

        const candidate: AggregationQuery = {
          ...(effectiveFilter === undefined ? {} : { filter: effectiveFilter }),
          ...(sanitizedElements ? { elements: sanitizedElements } : {}),
          ...(Array.isArray(sanitizedGroupBy) && sanitizedGroupBy.length > 0
            ? { groupBy: sanitizedGroupBy as unknown as AggregationGroup[] }
            : {}),
          metrics: normalizedMetrics as unknown as [
            AggregationMetric,
            ...AggregationMetric[],
          ],
          ...(args.having !== undefined
            ? { having: args.having as unknown as HavingExpression }
            : {}),
          ...(Array.isArray(args.sort) && args.sort.length > 0
            ? { sort: args.sort as unknown as FieldSort[] }
            : {}),
          limit: clampedLimit,
        };

        let admitted: AggregationQuery;
        try {
          admitted = aggregation.query(candidate);
        } catch (error) {
          return toToolJsonValue(
            toolError(
              'validation_failed',
              error instanceof Error ? error.message : String(error),
              {
                hints: [
                  'Ensure metric/group aliases are unique and follow V10 lowercase kebab-case type names. Example numeric metric: { "type": "numeric", "function": "sum", "expression": { "type": "field", "field": "state.amount" }, "alias": "total" }.',
                ],
              },
            ),
          );
        }

        const descriptorIssues = validateAggregationAgainstDescriptor(
          admitted,
          descriptor,
          lookup,
        );
        if (descriptorIssues.length > 0) {
          const aggregatableFields = descriptor.fields
            .filter(
              f =>
                f.sensitivity?.aggregatable !== false &&
                ((f.aggregate?.groups.length ?? 0) > 0 ||
                  (f.aggregate?.functions.length ?? 0) > 0),
            )
            .map(f => f.path);
          return toToolJsonValue(
            toolError('validation_failed', descriptorIssues.join(' '), {
              details: { issues: descriptorIssues },
              hints: [
                aggregatableFields.length > 0
                  ? `Call catalog_discover(action: "model_descriptor") to inspect field-level aggregate capabilities. Sample aggregatable fields: ${formatBoundedList(aggregatableFields)}.`
                  : 'Call catalog_discover(action: "model_descriptor") to inspect allowed group types, metric types, and aggregatable fields.',
              ],
            }),
          );
        }

        const client = registry
          .queryClientOf(serviceName, model)
          .withDescriptor(descriptor);
        const result = await client.aggregate(admitted, { signal: ctx.signal });
        const effectiveConfidential = buildEffectiveConfidentialPaths(
          admitted,
          confidential,
          lookup,
        );
        const rows = result.rows.map(
          row =>
            redactToolValue(
              toToolJsonValue(row),
              effectiveConfidential,
            ) as ToolJsonObject,
        );
        const visualSuggestion =
          args.suggestChart !== false
            ? buildVisualSuggestion(
                target,
                admitted,
                lookup,
                descriptor,
                rows.length,
                options?.resolveDefinitionId,
              )
            : undefined;

        const { payload } = truncateListToBudget(
          rows,
          (sliced, outputTruncated) => {
            const warnings: string[] = [...allNormalizationWarnings];
            if (outputTruncated) {
              warnings.push(
                'Output was truncated to fit the response byte budget. Narrow filter, reduce groupBy cardinality, or lower limit.',
              );
            } else if (rows.length >= clampedLimit) {
              warnings.push(
                `Result reached limit (${clampedLimit}); additional groups may exist. Add sort or raise limit (up to ${maxAllowedLimit}) to inspect more.`,
              );
            }
            if (containsRedactedMarker(sliced, REDACTED_VALUE)) {
              warnings.push(
                'Some field values were redacted as [REDACTED] due to sensitivity or access policy.',
              );
            }
            if (args.suggestChart !== false && visualSuggestion === undefined) {
              warnings.push(
                'No chart is suggested: the filter holds a condition an analysis view cannot hold to the same meaning (for example match-none, search, an id, tenant, owner or space filter, a calendar window or an offset from now, a case-insensitive comparison, or a time written without its offset), so a chart of it would show other numbers than these rows.',
              );
            }
            return {
              ok: true,
              service: serviceName,
              target,
              rowCount: rows.length,
              truncated: outputTruncated || rows.length >= clampedLimit,
              rows: sliced,
              ...(visualSuggestion === undefined
                ? {}
                : {
                    visualSuggestion: toToolJsonValue(
                      visualSuggestion,
                    ) as ToolJsonObject,
                  }),
              outputTruncated,
              ...(warnings.length > 0 ? { warnings } : {}),
            };
          },
          maxBytes,
        );
        return withUncheckedWarning(payload, model);
      } catch (error) {
        return withUncheckedWarning(
          toToolJsonValue(
            enrichClientError(formatClientError(error, ctx.signal), {
              descriptor: activeDescriptor,
            }),
          ) as ToolJsonObject,
          listed,
        );
      }
    },
  };
}
