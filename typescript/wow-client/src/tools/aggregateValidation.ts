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
  type AggregationElement,
  AggregationExpressionOperator,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  type AggregationQuery,
  DateDiffUnit,
  DerivedExpressionType,
  HavingExpressionType,
} from '../dsl/aggregation/index.js';
import {
  collectExpressionFields,
  type FieldLookup,
  isPlainObject,
} from './descriptorValidation.js';
import { isSensitiveKey } from './redact.js';

const ELEMENT_ALLOWED_KEYS: readonly string[] = ['path', 'filter'];

const GROUP_ALLOWED_KEYS: Readonly<Record<string, readonly string[]>> = {
  [AggregationGroupType.TERMS]: [
    'type',
    'alias',
    'field',
    'expression',
    'missingKey',
    'scope',
  ],
  [AggregationGroupType.HISTOGRAM]: [
    'type',
    'alias',
    'field',
    'expression',
    'interval',
    'scope',
  ],
  [AggregationGroupType.DATE_HISTOGRAM]: [
    'type',
    'alias',
    'field',
    'unit',
    'timeZone',
    'dense',
    'scope',
  ],
  [AggregationGroupType.DATE_PART]: [
    'type',
    'alias',
    'field',
    'part',
    'timeZone',
    'dense',
    'scope',
  ],
};

const METRIC_ALLOWED_KEYS: Readonly<Record<string, readonly string[]>> = {
  [AggregationMetricType.COUNT]: ['type', 'alias', 'filter'],
  [AggregationMetricType.NUMERIC]: [
    'type',
    'alias',
    'function',
    'expression',
    'filter',
  ],
  [AggregationMetricType.DISTINCT_COUNT]: [
    'type',
    'alias',
    'expression',
    'filter',
  ],
  [AggregationMetricType.PERCENTILE]: [
    'type',
    'alias',
    'expression',
    'percentile',
    'filter',
  ],
  [AggregationMetricType.ANY]: ['type', 'alias', 'field', 'filter'],
  [AggregationMetricType.FIRST]: [
    'type',
    'alias',
    'field',
    'orderBy',
    'filter',
  ],
  [AggregationMetricType.LAST]: ['type', 'alias', 'field', 'orderBy', 'filter'],
  [AggregationMetricType.DERIVED]: ['type', 'alias', 'expression'],
};

const VALID_GROUP_TYPES = Object.keys(GROUP_ALLOWED_KEYS).join('", "');
const VALID_METRIC_TYPES = Object.keys(METRIC_ALLOWED_KEYS).join('", "');

const VALID_NUMERIC_FUNCTIONS: ReadonlySet<string> = new Set(
  Object.values(AggregationFunction),
);
const VALID_BINARY_OPS: ReadonlySet<string> = new Set(
  Object.values(AggregationExpressionOperator),
);
const VALID_DATE_DIFF_UNITS: ReadonlySet<string> = new Set(
  Object.values(DateDiffUnit),
);
const VALID_DERIVED_METRIC_TYPES: ReadonlySet<string> = new Set([
  DerivedExpressionType.METRIC_REF,
  DerivedExpressionType.TOTAL,
  DerivedExpressionType.RUNNING,
  DerivedExpressionType.PREVIOUS,
  DerivedExpressionType.RANK,
]);
const VALID_HAVING_TYPES: ReadonlySet<string> = new Set(
  Object.values(HavingExpressionType),
);

const NUMERIC_METRIC_EXAMPLE =
  '{ "type": "numeric", "function": "sum", "expression": { "type": "field", "field": "state.amount" }, "alias": "total" }';
const DERIVED_METRIC_EXAMPLE =
  '{ "type": "derived", "alias": "rate", "expression": { "type": "binary", "operator": "divide", "left": { "type": "metric-ref", "metric": "paid" }, "right": { "type": "metric-ref", "metric": "total" } } }';
const AGGREGATION_EXPR_HINT =
  'Aggregation expression must be an object: { "type": "field", "field": "state.amount" }, { "type": "constant", "value": 1 }, { "type": "binary", "operator": "add"|"subtract"|"multiply"|"divide", "left": <expr>, "right": <expr> }, or { "type": "date-diff", "from": "<field>", "to": "<field>", "unit": "second"|"minute"|"hour"|"day" }.';
const DERIVED_EXPR_HINT = `Derived expression example: ${DERIVED_METRIC_EXAMPLE}. Supported types: "metric-ref" ({ type, metric }), "constant" ({ type, value }), "binary" ({ type, operator: "add"|"subtract"|"multiply"|"divide", left, right }), or window ("total"|"running"|"previous"|"rank" with "metric").`;
const METRIC_SCOPE_HINT =
  '"scope" is only supported on groupBy items (e.g. { "type": "terms", "field": "...", "scope": "root", "alias": "..." }), not on metrics or metrics[].expression. Remove "scope" from metrics.';

function isNonEmptyString(value: unknown): value is string {
  return typeof value === 'string' && value.trim() !== '';
}

function scanNestedExpressionScope(
  value: unknown,
  label: string,
  issues: string[],
  hintSet: Set<string>,
  depth: number,
): void {
  if (depth > 8) return;
  if (Array.isArray(value)) {
    for (let i = 0; i < value.length; i += 1) {
      scanNestedExpressionScope(
        value[i],
        `${label}[${i}]`,
        issues,
        hintSet,
        depth + 1,
      );
    }
    return;
  }
  if (!isPlainObject(value)) return;
  if ('scope' in value) {
    issues.push(
      `${label} does not support property "scope" ("scope" is only valid on groupBy items).`,
    );
    hintSet.add(METRIC_SCOPE_HINT);
  }
  for (const [key, child] of Object.entries(value)) {
    if (key !== 'scope' && (Array.isArray(child) || isPlainObject(child))) {
      scanNestedExpressionScope(
        child,
        `${label}.${key}`,
        issues,
        hintSet,
        depth + 1,
      );
    }
  }
}

function validateAggregationExprShape(
  expr: unknown,
  label: string,
  issues: string[],
  hintSet: Set<string>,
  depth = 1,
): void {
  if (depth > 8) return;
  if (!isPlainObject(expr)) {
    issues.push(
      `${label} must be an AggregationExpression object with "type" ("field", "constant", "date-diff", or "binary").`,
    );
    hintSet.add(AGGREGATION_EXPR_HINT);
    return;
  }
  if ('scope' in expr) {
    issues.push(
      `${label} does not support property "scope" ("scope" is only valid on groupBy items).`,
    );
    hintSet.add(METRIC_SCOPE_HINT);
  }
  if (typeof expr.type !== 'string') {
    issues.push(
      `${label} must be an AggregationExpression object with "type" ("field", "constant", "date-diff", or "binary").`,
    );
    hintSet.add(AGGREGATION_EXPR_HINT);
    return;
  }
  if (expr.type === 'field') {
    if (!isNonEmptyString(expr.field)) {
      issues.push(
        `${label} (type "field") requires a non-empty string "field" (e.g. { "type": "field", "field": "state.amount" }).`,
      );
      hintSet.add(AGGREGATION_EXPR_HINT);
    }
    return;
  }
  if (expr.type === 'constant') {
    if (typeof expr.value !== 'number' || !Number.isFinite(expr.value)) {
      issues.push(
        `${label} (type "constant") requires a finite number "value".`,
      );
      hintSet.add(AGGREGATION_EXPR_HINT);
    }
    return;
  }
  if (expr.type === 'date-diff') {
    if (
      !isNonEmptyString(expr.from) ||
      !isNonEmptyString(expr.to) ||
      typeof expr.unit !== 'string' ||
      !VALID_DATE_DIFF_UNITS.has(expr.unit)
    ) {
      issues.push(
        `${label} (type "date-diff") requires string "from", string "to", and "unit" in [${[...VALID_DATE_DIFF_UNITS].join(', ')}].`,
      );
      hintSet.add(AGGREGATION_EXPR_HINT);
    }
    return;
  }
  if (expr.type === 'binary') {
    if (
      typeof expr.operator !== 'string' ||
      !VALID_BINARY_OPS.has(expr.operator)
    ) {
      issues.push(
        `${label} (type "binary") requires "operator" in ["add", "subtract", "multiply", "divide"].`,
      );
      hintSet.add(AGGREGATION_EXPR_HINT);
    }
    validateAggregationExprShape(
      expr.left,
      `${label}.left`,
      issues,
      hintSet,
      depth + 1,
    );
    validateAggregationExprShape(
      expr.right,
      `${label}.right`,
      issues,
      hintSet,
      depth + 1,
    );
    return;
  }
  issues.push(
    `${label}.type "${expr.type}" is not supported. Allowed expression types: "field", "constant", "date-diff", "binary".`,
  );
  hintSet.add(AGGREGATION_EXPR_HINT);
  for (const [key, child] of Object.entries(expr)) {
    if (key !== 'scope' && (Array.isArray(child) || isPlainObject(child))) {
      scanNestedExpressionScope(
        child,
        `${label}.${key}`,
        issues,
        hintSet,
        depth + 1,
      );
    }
  }
}

function validateDerivedExprShape(
  expr: unknown,
  label: string,
  issues: string[],
  hintSet: Set<string>,
  depth = 1,
): void {
  if (depth > 8) return;
  if (!isPlainObject(expr)) {
    issues.push(
      `${label} must be a DerivedExpression object with "type" ("metric-ref", "constant", "binary", "total", "running", "previous", or "rank").`,
    );
    hintSet.add(DERIVED_EXPR_HINT);
    return;
  }
  if ('scope' in expr) {
    issues.push(
      `${label} does not support property "scope" ("scope" is only valid on groupBy items).`,
    );
    hintSet.add(METRIC_SCOPE_HINT);
  }
  if (typeof expr.type !== 'string') {
    issues.push(
      `${label} must be a DerivedExpression object with "type" ("metric-ref", "constant", "binary", "total", "running", "previous", or "rank").`,
    );
    hintSet.add(DERIVED_EXPR_HINT);
    return;
  }
  if (VALID_DERIVED_METRIC_TYPES.has(expr.type)) {
    if (!isNonEmptyString(expr.metric)) {
      issues.push(
        `${label} (type "${expr.type}") requires a non-empty string "metric" referencing an earlier metric alias (e.g. { "type": "${expr.type}", "metric": "total" }).`,
      );
      hintSet.add(DERIVED_EXPR_HINT);
    }
    return;
  }
  if (expr.type === 'constant') {
    if (typeof expr.value !== 'number' || !Number.isFinite(expr.value)) {
      issues.push(
        `${label} (type "constant") requires a finite number "value".`,
      );
      hintSet.add(DERIVED_EXPR_HINT);
    }
    return;
  }
  if (expr.type === 'binary') {
    if (
      typeof expr.operator !== 'string' ||
      !VALID_BINARY_OPS.has(expr.operator)
    ) {
      const opNote = 'op' in expr ? ' (use "operator", not "op")' : '';
      issues.push(
        `${label} (type "binary") requires "operator" in ["add", "subtract", "multiply", "divide"]${opNote}.`,
      );
      hintSet.add(DERIVED_EXPR_HINT);
    }
    validateDerivedExprShape(
      expr.left,
      `${label}.left`,
      issues,
      hintSet,
      depth + 1,
    );
    validateDerivedExprShape(
      expr.right,
      `${label}.right`,
      issues,
      hintSet,
      depth + 1,
    );
    return;
  }
  issues.push(
    `${label}.type "${expr.type}" is not supported for derived metrics.`,
  );
  hintSet.add(DERIVED_EXPR_HINT);
  for (const [key, child] of Object.entries(expr)) {
    if (key !== 'scope' && (Array.isArray(child) || isPlainObject(child))) {
      scanNestedExpressionScope(
        child,
        `${label}.${key}`,
        issues,
        hintSet,
        depth + 1,
      );
    }
  }
}

function validateHavingShape(
  expr: unknown,
  label: string,
  issues: string[],
  hintSet: Set<string>,
  depth = 1,
): void {
  if (depth > 8) return;
  if (
    !isPlainObject(expr) ||
    typeof expr.type !== 'string' ||
    !VALID_HAVING_TYPES.has(expr.type)
  ) {
    issues.push(
      `${label} must be a HavingExpression object with "type" in ["condition", "between", "in", "is-null", "and", "or"].`,
    );
    hintSet.add(
      'Example having: { "type": "condition", "metric": "total", "operator": "gt", "value": 100 }.',
    );
    return;
  }
  if (expr.type === 'and' || expr.type === 'or') {
    if (!Array.isArray(expr.operands) || expr.operands.length === 0) {
      issues.push(
        `${label} (type "${expr.type}") requires a non-empty "operands" array.`,
      );
      hintSet.add(
        'Example compound having: { "type": "and", "operands": [{ "type": "condition", "metric": "total", "operator": "gt", "value": 0 }] }.',
      );
      return;
    }
    for (let i = 0; i < expr.operands.length; i += 1) {
      validateHavingShape(
        expr.operands[i],
        `${label}.operands[${i}]`,
        issues,
        hintSet,
        depth + 1,
      );
    }
  }
}

/** Result of client-side key validation for `wow_aggregate` `elements`, `groupBy`, and `metrics`. */
export type AggregateInputValidationResult =
  | {
      readonly ok: true;
      readonly elements: AggregationElement[] | undefined;
    }
  | {
      readonly ok: false;
      readonly issues: readonly string[];
      readonly hints: readonly string[];
    };

function collectFilterFieldPaths(expr: unknown, out: string[]): void {
  if (!isPlainObject(expr)) return;
  if (typeof expr.field === 'string' && expr.field.trim() !== '') {
    out.push(expr.field);
  }
  if (Array.isArray(expr.operands)) {
    for (const child of expr.operands) collectFilterFieldPaths(child, out);
  }
  if (expr.predicate !== undefined) {
    collectFilterFieldPaths(expr.predicate, out);
  }
}

function checkRelativeElementFields(
  paths: readonly string[],
  elementPath: string,
  label: string,
  issues: string[],
  hintSet: Set<string>,
): void {
  const prefix = `${elementPath}.`;
  for (const field of paths) {
    if (field.startsWith(prefix)) {
      const relative = field.slice(prefix.length);
      issues.push(
        `${label} field "${field}" must be relative to active elements path "${elementPath}" (use "${relative}" instead of "${field}").`,
      );
      hintSet.add(
        `Fields under active elements path "${elementPath}" must be relative (e.g. "${relative}", not "${field}"). To reference a root field in groupBy, set scope: "root".`,
      );
    }
  }
}

/**
 * Validates `elements[]`, `groupBy[]`, and `metrics[]` objects client-side
 * before calling `aggregation.query()` or sending HTTP requests, rejecting
 * undocumented keys with self-correcting allowed-key hints.
 */
export function validateAggregationInputs(
  rawElements: unknown,
  rawGroupBy: unknown,
  rawMetrics: readonly unknown[],
  rawHaving?: unknown,
  rawSort?: unknown,
): AggregateInputValidationResult {
  const issues: string[] = [];
  const hintSet = new Set<string>();
  let sanitizedElements: AggregationElement[] | undefined;

  if (Array.isArray(rawElements) && rawElements.length > 0) {
    const allowedSet = new Set(ELEMENT_ALLOWED_KEYS);
    const built: AggregationElement[] = [];
    for (let i = 0; i < rawElements.length; i += 1) {
      const rawElem = rawElements[i];
      if (
        !isPlainObject(rawElem) ||
        typeof rawElem.path !== 'string' ||
        rawElem.path.trim() === ''
      ) {
        issues.push(
          `elements[${i}] must be an object with a non-empty string "path" (and optional "filter").`,
        );
        hintSet.add(
          `elements[] allowed keys: ${ELEMENT_ALLOWED_KEYS.join(', ')} (e.g. { "path": "state.items", "filter"?: FilterExpression }).`,
        );
        continue;
      }
      const unknownKeys = Object.keys(rawElem).filter(
        key => !allowedSet.has(key),
      );
      if (unknownKeys.length > 0) {
        issues.push(
          `elements[${i}] contains unsupported property "${unknownKeys.join('", "')}". Allowed keys: ${ELEMENT_ALLOWED_KEYS.join(', ')} (do not copy capability metadata such as "aggregations").`,
        );
        hintSet.add(
          `elements[] allowed keys: ${ELEMENT_ALLOWED_KEYS.join(', ')} (e.g. { "path": "state.items", "filter"?: FilterExpression }).`,
        );
        continue;
      }
      built.push(rawElem as unknown as AggregationElement);
    }
    sanitizedElements = built;
    for (let i = 0; i < built.length; i += 1) {
      if (built[i].filter !== undefined) {
        const filterFields: string[] = [];
        collectFilterFieldPaths(built[i].filter, filterFields);
        checkRelativeElementFields(
          filterFields,
          built[i].path,
          `elements[${i}].filter`,
          issues,
          hintSet,
        );
      }
    }
  }

  const activeElementPath =
    sanitizedElements && sanitizedElements.length > 0
      ? sanitizedElements[sanitizedElements.length - 1].path
      : undefined;

  if (Array.isArray(rawGroupBy) && rawGroupBy.length > 0) {
    for (let i = 0; i < rawGroupBy.length; i += 1) {
      const rawGroup = rawGroupBy[i];
      if (!isPlainObject(rawGroup) || typeof rawGroup.type !== 'string') {
        issues.push(
          `groupBy[${i}] must be an object with a valid string "type" ("${VALID_GROUP_TYPES}") and "alias".`,
        );
        hintSet.add(
          `groupBy[] requires "type" in ["${VALID_GROUP_TYPES}"] and "alias" (e.g. { "type": "terms", "field": "state.status", "alias": "status" }).`,
        );
        continue;
      }
      const allowed = GROUP_ALLOWED_KEYS[rawGroup.type];
      if (!allowed) {
        issues.push(
          `groupBy[${i}].type "${rawGroup.type}" is not supported. Allowed group types: "${VALID_GROUP_TYPES}".`,
        );
        hintSet.add(`groupBy[] allowed types: "${VALID_GROUP_TYPES}".`);
        continue;
      }
      const allowedSet = new Set(allowed);
      const unknownKeys = Object.keys(rawGroup).filter(
        key => !allowedSet.has(key),
      );
      if (unknownKeys.length > 0) {
        issues.push(
          `groupBy[${i}] (type "${rawGroup.type}") contains unsupported property "${unknownKeys.join('", "')}". Allowed keys for "${rawGroup.type}": ${allowed.join(', ')}.`,
        );
        if (unknownKeys.includes('size')) {
          hintSet.add(
            'groupBy[] does not accept "size"; use the top-level "limit" parameter instead.',
          );
        }
        hintSet.add(
          `groupBy[] "${rawGroup.type}" allowed keys: ${allowed.join(', ')}.`,
        );
      }
      if (!isNonEmptyString(rawGroup.alias)) {
        issues.push(`groupBy[${i}] requires a non-empty string "alias".`);
        hintSet.add(
          'Example groupBy entry: { "type": "terms", "field": "state.status", "alias": "status" }.',
        );
      }
      if (
        rawGroup.type === AggregationGroupType.TERMS ||
        rawGroup.type === AggregationGroupType.HISTOGRAM
      ) {
        const hasField = rawGroup.field !== undefined;
        const hasExpr = rawGroup.expression !== undefined;
        if (hasField === hasExpr) {
          issues.push(
            `groupBy[${i}] (type "${rawGroup.type}") requires exactly one of "field" or "expression".`,
          );
          hintSet.add(
            `Example "${rawGroup.type}" group: { "type": "${rawGroup.type}", "field": "state.status", "alias": "group"${rawGroup.type === AggregationGroupType.HISTOGRAM ? ', "interval": 100' : ''} }.`,
          );
        } else if (hasField && !isNonEmptyString(rawGroup.field)) {
          issues.push(`groupBy[${i}].field must be a non-empty string.`);
        } else if (hasExpr) {
          validateAggregationExprShape(
            rawGroup.expression,
            `groupBy[${i}].expression`,
            issues,
            hintSet,
          );
        }
        if (
          rawGroup.type === AggregationGroupType.HISTOGRAM &&
          (typeof rawGroup.interval !== 'number' ||
            !Number.isFinite(rawGroup.interval) ||
            rawGroup.interval <= 0)
        ) {
          issues.push(
            `groupBy[${i}] (type "histogram") requires a positive finite number "interval".`,
          );
          hintSet.add(
            'Example histogram group: { "type": "histogram", "field": "state.amount", "interval": 100, "alias": "bucket" }.',
          );
        }
      } else if (rawGroup.type === AggregationGroupType.DATE_HISTOGRAM) {
        if (!isNonEmptyString(rawGroup.field)) {
          issues.push(
            `groupBy[${i}] (type "date-histogram") requires a non-empty string "field".`,
          );
        }
        if (!isNonEmptyString(rawGroup.unit)) {
          issues.push(
            `groupBy[${i}] (type "date-histogram") requires a non-empty string "unit" (e.g. "day", "week", "month").`,
          );
          hintSet.add(
            'Example date-histogram group: { "type": "date-histogram", "field": "firstEventTime", "unit": "day", "alias": "day" }.',
          );
        }
      } else if (rawGroup.type === AggregationGroupType.DATE_PART) {
        if (!isNonEmptyString(rawGroup.field)) {
          issues.push(
            `groupBy[${i}] (type "date-part") requires a non-empty string "field".`,
          );
        }
        if (!isNonEmptyString(rawGroup.part)) {
          issues.push(
            `groupBy[${i}] (type "date-part") requires a non-empty string "part" ("day-of-week", "day-of-month", "hour-of-day", or "month-of-year").`,
          );
          hintSet.add(
            'Example date-part group: { "type": "date-part", "field": "firstEventTime", "part": "day-of-week", "alias": "weekday" }.',
          );
        }
      }
      if (activeElementPath && rawGroup.scope !== 'root') {
        const groupFields: string[] = [];
        if (isNonEmptyString(rawGroup.field)) groupFields.push(rawGroup.field);
        if (rawGroup.expression !== undefined) {
          collectExpressionFields(rawGroup.expression, groupFields);
        }
        checkRelativeElementFields(
          groupFields,
          activeElementPath,
          `groupBy[${i}]`,
          issues,
          hintSet,
        );
      }
    }
  }

  for (let i = 0; i < rawMetrics.length; i += 1) {
    const rawMetric = rawMetrics[i];
    if (!isPlainObject(rawMetric) || typeof rawMetric.type !== 'string') {
      issues.push(
        `metrics[${i}] must be an object with a valid string "type" ("${VALID_METRIC_TYPES}") and "alias".`,
      );
      hintSet.add(
        `metrics[] requires "type" in ["${VALID_METRIC_TYPES}"] and "alias" (e.g. { "type": "count", "alias": "count" } or ${NUMERIC_METRIC_EXAMPLE}).`,
      );
      continue;
    }
    const allowed = METRIC_ALLOWED_KEYS[rawMetric.type];
    if (!allowed) {
      issues.push(
        `metrics[${i}].type "${rawMetric.type}" is not supported. Allowed metric types: "${VALID_METRIC_TYPES}".`,
      );
      hintSet.add(`metrics[] allowed types: "${VALID_METRIC_TYPES}".`);
      continue;
    }
    const allowedSet = new Set(allowed);
    const unknownKeys = Object.keys(rawMetric).filter(
      key => !allowedSet.has(key),
    );
    if (unknownKeys.length > 0) {
      issues.push(
        `metrics[${i}] (type "${rawMetric.type}") contains unsupported property "${unknownKeys.join('", "')}". Allowed keys for "${rawMetric.type}": ${allowed.join(', ')}.`,
      );
      if (unknownKeys.includes('scope')) {
        hintSet.add(METRIC_SCOPE_HINT);
      }
      if (
        (rawMetric.type === AggregationMetricType.NUMERIC ||
          rawMetric.type === AggregationMetricType.DISTINCT_COUNT ||
          rawMetric.type === AggregationMetricType.PERCENTILE) &&
        unknownKeys.includes('field')
      ) {
        hintSet.add(
          `Metric type "${rawMetric.type}" does not take a top-level "field"; wrap it in "expression": ${NUMERIC_METRIC_EXAMPLE}.`,
        );
      } else if (!unknownKeys.includes('scope') || unknownKeys.length > 1) {
        hintSet.add(
          `metrics[] "${rawMetric.type}" allowed keys: ${allowed.join(', ')}.`,
        );
      }
    }
    if (!isNonEmptyString(rawMetric.alias)) {
      issues.push(`metrics[${i}] requires a non-empty string "alias".`);
      hintSet.add(
        `Example metrics: { "type": "count", "alias": "count" } or ${NUMERIC_METRIC_EXAMPLE}.`,
      );
    }
    if (rawMetric.type === AggregationMetricType.NUMERIC) {
      if (
        typeof rawMetric.function !== 'string' ||
        !VALID_NUMERIC_FUNCTIONS.has(rawMetric.function)
      ) {
        issues.push(
          `metrics[${i}] (type "numeric") requires "function" in ["sum", "avg", "min", "max", "stddev", "variance"].`,
        );
        hintSet.add(`Example numeric metric: ${NUMERIC_METRIC_EXAMPLE}.`);
      }
      validateAggregationExprShape(
        rawMetric.expression,
        `metrics[${i}].expression`,
        issues,
        hintSet,
      );
      if (!isPlainObject(rawMetric.expression)) {
        hintSet.add(`Example numeric metric: ${NUMERIC_METRIC_EXAMPLE}.`);
      }
    } else if (rawMetric.type === AggregationMetricType.DISTINCT_COUNT) {
      validateAggregationExprShape(
        rawMetric.expression,
        `metrics[${i}].expression`,
        issues,
        hintSet,
      );
    } else if (rawMetric.type === AggregationMetricType.PERCENTILE) {
      validateAggregationExprShape(
        rawMetric.expression,
        `metrics[${i}].expression`,
        issues,
        hintSet,
      );
      if (
        typeof rawMetric.percentile !== 'number' ||
        !Number.isFinite(rawMetric.percentile) ||
        rawMetric.percentile <= 0 ||
        rawMetric.percentile >= 100
      ) {
        issues.push(
          `metrics[${i}] (type "percentile") requires a finite "percentile" number strictly between 0 and 100 (e.g. 95).`,
        );
      }
    } else if (
      rawMetric.type === AggregationMetricType.ANY ||
      rawMetric.type === AggregationMetricType.FIRST ||
      rawMetric.type === AggregationMetricType.LAST
    ) {
      if (!isNonEmptyString(rawMetric.field)) {
        issues.push(
          `metrics[${i}] (type "${rawMetric.type}") requires a non-empty string "field".`,
        );
        hintSet.add(
          `Example "${rawMetric.type}" metric: { "type": "${rawMetric.type}", "field": "state.name", "alias": "sampleName" }.`,
        );
      }
    } else if (rawMetric.type === AggregationMetricType.DERIVED) {
      validateDerivedExprShape(
        rawMetric.expression,
        `metrics[${i}].expression`,
        issues,
        hintSet,
      );
    }
    if (activeElementPath && rawMetric.type !== AggregationMetricType.DERIVED) {
      const metricFields: string[] = [];
      if (isNonEmptyString(rawMetric.field)) metricFields.push(rawMetric.field);
      if (isNonEmptyString(rawMetric.orderBy)) {
        metricFields.push(rawMetric.orderBy);
      }
      if (rawMetric.expression !== undefined) {
        collectExpressionFields(rawMetric.expression, metricFields);
      }
      if (rawMetric.filter !== undefined) {
        collectFilterFieldPaths(rawMetric.filter, metricFields);
      }
      checkRelativeElementFields(
        metricFields,
        activeElementPath,
        `metrics[${i}]`,
        issues,
        hintSet,
      );
    }
  }

  if (rawHaving !== undefined) {
    validateHavingShape(rawHaving, 'having', issues, hintSet);
  }

  const declaredAliases: string[] = [];
  if (Array.isArray(rawGroupBy)) {
    for (const rawGroup of rawGroupBy) {
      if (isPlainObject(rawGroup) && isNonEmptyString(rawGroup.alias)) {
        declaredAliases.push(rawGroup.alias);
      }
    }
  }
  for (const rawMetric of rawMetrics) {
    if (isPlainObject(rawMetric) && isNonEmptyString(rawMetric.alias)) {
      declaredAliases.push(rawMetric.alias);
    }
  }
  const declaredAliasSet = new Set(declaredAliases);

  if (rawSort !== undefined) {
    if (!Array.isArray(rawSort)) {
      issues.push('"sort" must be an array of { "field", "direction" }.');
      hintSet.add(
        'Example sort: [{ "field": "total", "direction": "desc" }] (referencing a groupBy or metric alias).',
      );
    } else {
      for (let i = 0; i < rawSort.length; i += 1) {
        const entry = rawSort[i];
        if (
          !isPlainObject(entry) ||
          !isNonEmptyString(entry.field) ||
          (entry.direction !== 'asc' && entry.direction !== 'desc')
        ) {
          issues.push(
            `sort[${i}] must be { "field": "<alias>", "direction": "asc" | "desc" }.`,
          );
          hintSet.add(
            'Example sort: [{ "field": "total", "direction": "desc" }] (referencing a groupBy or metric alias).',
          );
        } else if (
          declaredAliases.length > 0 &&
          !declaredAliasSet.has(entry.field)
        ) {
          issues.push(
            `sort[${i}].field "${entry.field}" must reference a declared groupBy or metric alias (not a raw field path). Available aliases: ${declaredAliases.join(', ')}.`,
          );
          hintSet.add(
            `Set sort[].field to one of the declared groupBy/metric aliases: ${declaredAliases.join(', ')}.`,
          );
        }
      }
    }
  }

  if (issues.length > 0) {
    return { ok: false, issues, hints: [...hintSet] };
  }
  return { ok: true, elements: sanitizedElements };
}

function collectDerivedMetricRefs(expr: unknown, out: string[]): void {
  if (!isPlainObject(expr)) return;
  if (typeof expr.metric === 'string') {
    out.push(expr.metric);
    return;
  }
  if (expr.type === 'binary') {
    collectDerivedMetricRefs(expr.left, out);
    collectDerivedMetricRefs(expr.right, out);
  }
}

function isProtectedSourcePath(
  path: string,
  confidential: ReadonlySet<string>,
  lookup: FieldLookup,
  scope?: string,
): boolean {
  if (lookup.isMasked(path, scope)) return true;
  if (confidential.has(path)) return true;
  if (scope !== undefined && confidential.has(`${scope}.${path}`)) return true;
  if (path.split('.').some(segment => isSensitiveKey(segment))) return true;
  const desc = lookup.resolve(path, scope);
  return desc !== undefined && confidential.has(desc.path);
}

/**
 * Expands `confidential` paths with every group/metric/derived alias whose
 * underlying source field is confidential, masked, or sensitive-named so
 * aliased aggregation rows cannot leak plaintext values.
 */
export function buildEffectiveConfidentialPaths(
  admitted: AggregationQuery,
  confidential: ReadonlySet<string>,
  lookup: FieldLookup,
): ReadonlySet<string> {
  const effective = new Set<string>(confidential);
  const innerScope =
    admitted.elements && admitted.elements.length > 0
      ? admitted.elements[admitted.elements.length - 1].path
      : undefined;

  const hasProtectedSource = (
    paths: readonly string[],
    scope?: string,
  ): boolean =>
    paths.some(path =>
      isProtectedSourcePath(path, confidential, lookup, scope),
    );

  for (const group of admitted.groupBy ?? []) {
    const scope = group.scope === 'root' ? undefined : innerScope;
    const sourceFields: string[] = [];
    if (typeof group.field === 'string') {
      sourceFields.push(group.field);
    }
    if ('expression' in group && group.expression !== undefined) {
      collectExpressionFields(group.expression, sourceFields);
    }
    if (hasProtectedSource(sourceFields, scope)) {
      effective.add(group.alias);
    }
  }

  for (const metric of admitted.metrics) {
    if (metric.type === AggregationMetricType.DERIVED) {
      const refs: string[] = [];
      collectDerivedMetricRefs(metric.expression, refs);
      if (refs.some(ref => effective.has(ref))) {
        effective.add(metric.alias);
      }
      continue;
    }
    const sourceFields: string[] = [];
    if ('field' in metric && typeof metric.field === 'string') {
      sourceFields.push(metric.field);
    }
    if ('orderBy' in metric && typeof metric.orderBy === 'string') {
      sourceFields.push(metric.orderBy);
    }
    if ('expression' in metric && metric.expression !== undefined) {
      collectExpressionFields(metric.expression, sourceFields);
    }
    if (hasProtectedSource(sourceFields, innerScope)) {
      effective.add(metric.alias);
    }
  }

  return effective;
}
