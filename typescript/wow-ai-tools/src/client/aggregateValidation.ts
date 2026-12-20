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
  AggregationDatePart,
  AggregationDateUnit,
  type AggregationElement,
  AggregationExpressionOperator,
  AggregationFunction,
  AggregationGroupScope,
  AggregationGroupType,
  AggregationMetricType,
  type AggregationQuery,
  ComparisonOperator,
  DateDiffUnit,
  DerivedExpressionType,
  HavingExpressionType,
  RunningFunction,
} from '@ahoo-wang/wow-client/dsl';
const JSON_NUMBER_RE = /^-?(?:0|[1-9]\d*)(?:\.\d+)?(?:[eE][+-]?\d+)?$/;
function isJsonNumber(text: string): boolean {
  return JSON_NUMBER_RE.test(text);
}
import {
  collectExpressionFields,
  type FieldLookup,
  isPlainObject,
} from './descriptorValidation.js';
import { isSensitiveKey } from '../core/sensitiveKey.js';
import { ownValue } from '../core/ownKeys.js';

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
const VALID_DATE_UNITS: ReadonlySet<string> = new Set(
  Object.values(AggregationDateUnit),
);
const VALID_DATE_PARTS: ReadonlySet<string> = new Set(
  Object.values(AggregationDatePart),
);
const VALID_GROUP_SCOPES: ReadonlySet<string> = new Set(
  Object.values(AggregationGroupScope),
);
const VALID_COMPARISON_OPS: ReadonlySet<string> = new Set(
  Object.values(ComparisonOperator),
);
const VALID_RUNNING_FUNCTIONS: ReadonlySet<string> = new Set(
  Object.values(RunningFunction),
);
const VALID_SORT_DIRECTIONS: ReadonlySet<string> = new Set(['asc', 'desc']);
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

function normalizeKebab(value: string): string {
  return value
    .replace(/([a-z0-9])([A-Z])/g, '$1-$2')
    .replace(/_/g, '-')
    .toLowerCase();
}

function isHavingOperand(value: unknown): value is number | string {
  if (typeof value === 'number') return Number.isFinite(value);
  return (
    typeof value === 'string' &&
    isJsonNumber(value) &&
    Number.isFinite(Number(value))
  );
}

function isPositiveInt(value: unknown): value is number {
  return typeof value === 'number' && Number.isInteger(value) && value >= 1;
}

const NUMERIC_METRIC_EXAMPLE =
  '{ "type": "numeric", "function": "sum", "expression": { "type": "field", "field": "state.amount" }, "alias": "total" }';
const DERIVED_METRIC_EXAMPLE =
  '{ "type": "derived", "alias": "rate", "expression": { "type": "binary", "operator": "divide", "left": { "type": "metric-ref", "metric": "paid" }, "right": { "type": "metric-ref", "metric": "total" } } }';
const AGGREGATION_EXPR_HINT =
  'Aggregation expression must be an object: { "type": "field", "field": "state.amount" }, { "type": "constant", "value": 1 }, { "type": "binary", "operator": "add"|"subtract"|"multiply"|"divide", "left": <expr>, "right": <expr> }, or { "type": "date-diff", "from": "<field>", "to": "<field>", "unit": "second"|"minute"|"hour"|"day" }.';
const DERIVED_EXPR_HINT = `Derived expression example: ${DERIVED_METRIC_EXAMPLE}. Supported types: "metric-ref" ({ type, metric }), "constant" ({ type, value }), "binary" ({ type, operator: "add"|"subtract"|"multiply"|"divide", left, right }), or window ("total"|"running"|"previous"|"rank" with "metric").`;
const METRIC_SCOPE_HINT =
  '"scope" is only supported on groupBy items (e.g. { "type": "terms", "field": "...", "scope": "root", "alias": "..." }), not on metrics or metrics[].expression. Remove "scope" from metrics.';
const SORT_EXAMPLE_HINT =
  'Example sort: [{ "field": "total", "direction": "desc" }] (referencing a groupBy or metric alias).';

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
    if (
      (expr.type === DerivedExpressionType.TOTAL ||
        expr.type === DerivedExpressionType.RUNNING ||
        expr.type === DerivedExpressionType.RANK) &&
      expr.within !== undefined &&
      (!Array.isArray(expr.within) || !expr.within.every(isNonEmptyString))
    ) {
      issues.push(
        `${label}.within must be an array of non-empty group alias strings.`,
      );
      hintSet.add(DERIVED_EXPR_HINT);
    }
    if (expr.type === DerivedExpressionType.RUNNING) {
      const order = expr.order;
      if (
        !isPlainObject(order) ||
        !isNonEmptyString(order.field) ||
        typeof order.direction !== 'string' ||
        !VALID_SORT_DIRECTIONS.has(order.direction)
      ) {
        issues.push(
          `${label} (type "running") requires "order": { "field": "<groupOrMetricAlias>", "direction": "asc" | "desc" }.`,
        );
        hintSet.add(DERIVED_EXPR_HINT);
      }
      if (expr.frame !== undefined && !isPositiveInt(expr.frame)) {
        issues.push(`${label}.frame must be a positive integer.`);
      }
      if (
        expr.function !== undefined &&
        (typeof expr.function !== 'string' ||
          !VALID_RUNNING_FUNCTIONS.has(expr.function))
      ) {
        issues.push(`${label}.function must be "sum" or "avg".`);
      }
    } else if (expr.type === DerivedExpressionType.PREVIOUS) {
      if (!isNonEmptyString(expr.along)) {
        issues.push(
          `${label} (type "previous") requires a non-empty string "along" referencing a date-histogram group alias.`,
        );
        hintSet.add(DERIVED_EXPR_HINT);
      }
      if (expr.shift !== undefined && !isPositiveInt(expr.shift)) {
        issues.push(`${label}.shift must be a positive integer.`);
      }
      if (
        expr.period !== undefined &&
        (typeof expr.period !== 'string' || !VALID_DATE_UNITS.has(expr.period))
      ) {
        issues.push(
          `${label}.period must be one of: ${[...VALID_DATE_UNITS].join(', ')}.`,
        );
      }
    } else if (
      expr.type === DerivedExpressionType.RANK &&
      expr.direction !== undefined &&
      (typeof expr.direction !== 'string' ||
        !VALID_SORT_DIRECTIONS.has(expr.direction))
    ) {
      issues.push(`${label}.direction must be "asc" or "desc".`);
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

interface HavingValidationContext {
  readonly hasGroups: boolean;
  readonly metricAliases: ReadonlySet<string>;
  readonly groupAliases: ReadonlySet<string>;
  readonly nonNumericAliases: ReadonlySet<string>;
}

const HAVING_CONDITION_HINT =
  'Example having: { "type": "condition", "metric": "total", "operator": "gt", "value": 100 }.';

function checkHavingMetricRef(
  expr: Record<string, unknown>,
  label: string,
  issues: string[],
  hintSet: Set<string>,
  ctx: HavingValidationContext,
): void {
  if (!isNonEmptyString(expr.metric)) {
    const typo =
      'field' in expr || 'alias' in expr
        ? ' (use "metric", not "field" or "alias")'
        : '';
    issues.push(
      `${label} requires a non-empty string "metric" referencing a declared numeric metric alias${typo}.`,
    );
    hintSet.add(HAVING_CONDITION_HINT);
    return;
  }
  if (ctx.metricAliases.size > 0 && !ctx.metricAliases.has(expr.metric)) {
    if (ctx.groupAliases.has(expr.metric)) {
      issues.push(
        `${label}.metric "${expr.metric}" references a groupBy alias, but "having" only filters metric aliases.`,
      );
      hintSet.add(
        `Filter group fields via top-level "filter"; use "having" only with declared numeric metric aliases (${[...ctx.metricAliases].join(', ')}).`,
      );
    } else {
      issues.push(
        `${label}.metric "${expr.metric}" must reference a declared metric alias (${[...ctx.metricAliases].join(', ')}).`,
      );
      hintSet.add(
        `Set having.metric to a declared numeric metric alias: ${[...ctx.metricAliases].join(', ')}.`,
      );
    }
  } else if (ctx.nonNumericAliases.has(expr.metric)) {
    issues.push(
      `${label}.metric "${expr.metric}" cannot reference an "any", "first", or "last" metric.`,
    );
    hintSet.add(
      'having only accepts numeric metrics (count, numeric, distinct-count, percentile, derived).',
    );
  }
}

function validateHavingShape(
  expr: unknown,
  label: string,
  issues: string[],
  hintSet: Set<string>,
  ctx: HavingValidationContext,
  depth = 1,
): void {
  if (depth > 8) return;
  if (depth === 1 && !ctx.hasGroups) {
    issues.push('"having" requires at least one entry in "groupBy".');
    hintSet.add(
      'Add at least one "groupBy" dimension when using "having", or use top-level "filter" to filter records before aggregation.',
    );
  }
  if (
    !isPlainObject(expr) ||
    typeof expr.type !== 'string' ||
    !VALID_HAVING_TYPES.has(expr.type)
  ) {
    issues.push(
      `${label} must be a HavingExpression object with "type" in ["condition", "between", "in", "is-null", "and", "or"].`,
    );
    hintSet.add(HAVING_CONDITION_HINT);
    return;
  }
  if (
    expr.type === HavingExpressionType.AND ||
    expr.type === HavingExpressionType.OR
  ) {
    if (!Array.isArray(expr.operands) || expr.operands.length === 0) {
      const typo =
        'children' in expr ? ' (use "operands", not "children")' : '';
      issues.push(
        `${label} (type "${expr.type}") requires a non-empty "operands" array${typo}.`,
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
        ctx,
        depth + 1,
      );
    }
    return;
  }
  checkHavingMetricRef(expr, label, issues, hintSet, ctx);
  if (expr.type === HavingExpressionType.CONDITION) {
    if (
      typeof expr.operator !== 'string' ||
      !VALID_COMPARISON_OPS.has(expr.operator)
    ) {
      const typo = 'op' in expr ? ' (use "operator", not "op")' : '';
      issues.push(
        `${label} (type "condition") requires lowercase "operator" in ["eq", "ne", "gt", "gte", "lt", "lte"]${typo}.`,
      );
      hintSet.add(HAVING_CONDITION_HINT);
    }
    if (!isHavingOperand(expr.value)) {
      issues.push(
        `${label} (type "condition") requires a finite numeric "value".`,
      );
      hintSet.add(HAVING_CONDITION_HINT);
    }
  } else if (expr.type === HavingExpressionType.BETWEEN) {
    if (!isHavingOperand(expr.lower) || !isHavingOperand(expr.upper)) {
      const typo =
        'lowerBound' in expr || 'upperBound' in expr
          ? ' (use "lower" and "upper", not "lowerBound"/"upperBound")'
          : '';
      issues.push(
        `${label} (type "between") requires finite numeric "lower" and "upper"${typo}.`,
      );
      hintSet.add(
        'Example having between: { "type": "between", "metric": "total", "lower": 10, "upper": 1000 }.',
      );
    } else if (Number(expr.lower) > Number(expr.upper)) {
      issues.push(
        `${label} (type "between") "lower" (${expr.lower}) must not exceed "upper" (${expr.upper}).`,
      );
      hintSet.add('Ensure having "lower" <= "upper".');
    }
  } else if (expr.type === HavingExpressionType.IN) {
    if (
      !Array.isArray(expr.values) ||
      expr.values.length === 0 ||
      !expr.values.every(isHavingOperand)
    ) {
      const typo = 'value' in expr ? ' (use "values" array, not "value")' : '';
      issues.push(
        `${label} (type "in") requires a non-empty numeric "values" array${typo}.`,
      );
      hintSet.add(
        'Example having in: { "type": "in", "metric": "count", "values": [1, 2, 3] }.',
      );
    }
  } else if (
    expr.type === HavingExpressionType.IS_NULL &&
    expr.negated !== undefined &&
    typeof expr.negated !== 'boolean'
  ) {
    issues.push(`${label} (type "is-null") "negated" must be a boolean.`);
    hintSet.add(
      'Example having is-null: { "type": "is-null", "metric": "avgAmount", "negated": true }.',
    );
  }
}

/** Result of client-side key validation for `wow_aggregate` `elements`, `groupBy`, and `metrics`. */
export type AggregateInputValidationResult =
  | {
      readonly ok: true;
      readonly elements: AggregationElement[] | undefined;
      readonly metrics: readonly unknown[];
      readonly warnings: readonly string[];
    }
  | {
      readonly ok: false;
      readonly issues: readonly string[];
      readonly hints: readonly string[];
    };

function normalizeNumericMetrics(rawMetrics: readonly unknown[]): {
  readonly metrics: readonly unknown[];
  readonly warnings: readonly string[];
} {
  const warnings: string[] = [];
  let changed = false;
  const normalized = rawMetrics.map((rawMetric, i) => {
    if (
      !isPlainObject(rawMetric) ||
      rawMetric.type !== AggregationMetricType.NUMERIC ||
      rawMetric.expression !== undefined ||
      typeof rawMetric.field !== 'string' ||
      rawMetric.field.trim().length === 0
    ) {
      return rawMetric;
    }
    changed = true;
    const { field, ...rest } = rawMetric;
    const trimmedField = field.trim();
    warnings.push(
      `Normalized metrics[${i}] (type "numeric"): moved top-level "field" ("${trimmedField}") to expression: { type: "field", field: "${trimmedField}" }. Prefer the expression form directly.`,
    );
    return {
      ...rest,
      expression: { type: 'field', field: trimmedField },
    };
  });
  return {
    metrics: changed ? normalized : rawMetrics,
    warnings,
  };
}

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
  const { metrics: normalizedMetrics, warnings } =
    normalizeNumericMetrics(rawMetrics);
  let sanitizedElements: AggregationElement[] | undefined;

  if (rawElements !== undefined && !Array.isArray(rawElements)) {
    issues.push(
      '"elements" must be an array of { "path", "filter"? } objects.',
    );
    hintSet.add('Pass elements as an array, e.g. [{ "path": "state.items" }].');
  } else if (Array.isArray(rawElements) && rawElements.length > 0) {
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

  if (rawGroupBy !== undefined && !Array.isArray(rawGroupBy)) {
    issues.push(
      '"groupBy" must be an array of group definitions (e.g. [{ "type": "terms", "field": "state.status", "alias": "status" }]).',
    );
    hintSet.add(
      `Pass groupBy as an array with "type" in ["${VALID_GROUP_TYPES}"] and "alias".`,
    );
  } else if (Array.isArray(rawGroupBy) && rawGroupBy.length > 0) {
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
      const allowed = ownValue(GROUP_ALLOWED_KEYS, rawGroup.type);
      if (!allowed) {
        const normalized = normalizeKebab(rawGroup.type);
        if (ownValue(GROUP_ALLOWED_KEYS, normalized)) {
          issues.push(
            `groupBy[${i}].type "${rawGroup.type}" must use lowercase kebab-case "${normalized}".`,
          );
          hintSet.add(
            `Use groupBy[].type "${normalized}" instead of "${rawGroup.type}".`,
          );
        } else {
          issues.push(
            `groupBy[${i}].type "${rawGroup.type}" is not supported. Allowed group types: "${VALID_GROUP_TYPES}".`,
          );
          hintSet.add(`groupBy[] allowed types: "${VALID_GROUP_TYPES}".`);
        }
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
        if (
          rawGroup.type === AggregationGroupType.DATE_HISTOGRAM &&
          unknownKeys.includes('interval')
        ) {
          hintSet.add(
            `date-histogram uses "unit" (${[...VALID_DATE_UNITS].join('|')}), not "interval".`,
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
        rawGroup.scope !== undefined &&
        (typeof rawGroup.scope !== 'string' ||
          !VALID_GROUP_SCOPES.has(rawGroup.scope))
      ) {
        issues.push(
          `groupBy[${i}].scope "${String(rawGroup.scope)}" must be "element" or "root".`,
        );
        hintSet.add('Set groupBy[].scope to "element" or "root" (or omit it).');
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
          rawGroup.type === AggregationGroupType.TERMS &&
          rawGroup.missingKey !== undefined &&
          !isNonEmptyString(rawGroup.missingKey)
        ) {
          issues.push(`groupBy[${i}].missingKey must be a non-blank string.`);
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
        if (
          typeof rawGroup.unit !== 'string' ||
          !VALID_DATE_UNITS.has(rawGroup.unit)
        ) {
          issues.push(
            `groupBy[${i}] (type "date-histogram") requires "unit" in [${[...VALID_DATE_UNITS].join(', ')}] (got "${String(rawGroup.unit)}").`,
          );
          hintSet.add(
            'Example date-histogram group: { "type": "date-histogram", "field": "firstEventTime", "unit": "day", "alias": "day" }.',
          );
        }
        if (
          rawGroup.timeZone !== undefined &&
          !isNonEmptyString(rawGroup.timeZone)
        ) {
          issues.push(`groupBy[${i}].timeZone must be a non-blank string.`);
        }
        if (
          rawGroup.dense !== undefined &&
          typeof rawGroup.dense !== 'boolean'
        ) {
          issues.push(`groupBy[${i}].dense must be a boolean.`);
        }
      } else if (rawGroup.type === AggregationGroupType.DATE_PART) {
        if (!isNonEmptyString(rawGroup.field)) {
          issues.push(
            `groupBy[${i}] (type "date-part") requires a non-empty string "field".`,
          );
        }
        if (
          typeof rawGroup.part !== 'string' ||
          !VALID_DATE_PARTS.has(rawGroup.part)
        ) {
          issues.push(
            `groupBy[${i}] (type "date-part") requires "part" in [${[...VALID_DATE_PARTS].join(', ')}] (got "${String(rawGroup.part)}").`,
          );
          hintSet.add(
            'Example date-part group: { "type": "date-part", "field": "firstEventTime", "part": "day-of-week", "alias": "weekday" }.',
          );
        }
        if (
          rawGroup.timeZone !== undefined &&
          !isNonEmptyString(rawGroup.timeZone)
        ) {
          issues.push(`groupBy[${i}].timeZone must be a non-blank string.`);
        }
        if (
          rawGroup.dense !== undefined &&
          typeof rawGroup.dense !== 'boolean'
        ) {
          issues.push(`groupBy[${i}].dense must be a boolean.`);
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

  for (let i = 0; i < normalizedMetrics.length; i += 1) {
    const rawMetric = normalizedMetrics[i];
    if (!isPlainObject(rawMetric) || typeof rawMetric.type !== 'string') {
      issues.push(
        `metrics[${i}] must be an object with a valid string "type" ("${VALID_METRIC_TYPES}") and "alias".`,
      );
      hintSet.add(
        `metrics[] requires "type" in ["${VALID_METRIC_TYPES}"] and "alias" (e.g. { "type": "count", "alias": "count" } or ${NUMERIC_METRIC_EXAMPLE}).`,
      );
      continue;
    }
    const allowed = ownValue(METRIC_ALLOWED_KEYS, rawMetric.type);
    if (!allowed) {
      const normalized = normalizeKebab(rawMetric.type);
      if (VALID_NUMERIC_FUNCTIONS.has(normalized)) {
        const sampleField = isNonEmptyString(rawMetric.field)
          ? rawMetric.field
          : 'state.amount';
        const sampleAlias = isNonEmptyString(rawMetric.alias)
          ? rawMetric.alias
          : normalized;
        issues.push(
          `metrics[${i}].type "${rawMetric.type}" is a numeric function, not a metric type; use { "type": "numeric", "function": "${normalized}", "expression": { "type": "field", "field": "${sampleField}" }, "alias": "${sampleAlias}" }.`,
        );
        hintSet.add(
          `Wrap numeric functions in type "numeric": { "type": "numeric", "function": "${normalized}", "expression": { "type": "field", "field": "${sampleField}" }, "alias": "${sampleAlias}" }.`,
        );
      } else if (ownValue(METRIC_ALLOWED_KEYS, normalized)) {
        issues.push(
          `metrics[${i}].type "${rawMetric.type}" must use lowercase kebab-case "${normalized}".`,
        );
        hintSet.add(
          `Use metrics[].type "${normalized}" instead of "${rawMetric.type}".`,
        );
      } else if (normalized === 'top-hits') {
        issues.push(
          `metrics[${i}].type "${rawMetric.type}" is not supported; use "first", "last", or "any" to fetch a representative field value per group.`,
        );
        hintSet.add(
          'Use { "type": "first" | "last" | "any", "field": "<field>", "alias": "<alias>" } instead of "top-hits".',
        );
      } else {
        issues.push(
          `metrics[${i}].type "${rawMetric.type}" is not supported. Allowed metric types: "${VALID_METRIC_TYPES}".`,
        );
        hintSet.add(`metrics[] allowed types: "${VALID_METRIC_TYPES}".`);
      }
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
      if (
        (rawMetric.type === AggregationMetricType.FIRST ||
          rawMetric.type === AggregationMetricType.LAST) &&
        rawMetric.orderBy !== undefined &&
        !isNonEmptyString(rawMetric.orderBy)
      ) {
        issues.push(
          `metrics[${i}].orderBy must be a non-empty string field path.`,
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

  const groupAliases: string[] = [];
  const metricAliases: string[] = [];
  const nonNumericAliases = new Set<string>();
  if (Array.isArray(rawGroupBy)) {
    for (const rawGroup of rawGroupBy) {
      if (isPlainObject(rawGroup) && isNonEmptyString(rawGroup.alias)) {
        groupAliases.push(rawGroup.alias);
      }
    }
  }
  for (const rawMetric of normalizedMetrics) {
    if (isPlainObject(rawMetric) && isNonEmptyString(rawMetric.alias)) {
      metricAliases.push(rawMetric.alias);
      if (
        rawMetric.type === AggregationMetricType.ANY ||
        rawMetric.type === AggregationMetricType.FIRST ||
        rawMetric.type === AggregationMetricType.LAST
      ) {
        nonNumericAliases.add(rawMetric.alias);
      }
    }
  }
  const declaredAliases = [...groupAliases, ...metricAliases];
  const declaredAliasSet = new Set(declaredAliases);
  const hasGroups = Array.isArray(rawGroupBy) && rawGroupBy.length > 0;

  if (rawHaving !== undefined) {
    validateHavingShape(rawHaving, 'having', issues, hintSet, {
      hasGroups,
      metricAliases: new Set(metricAliases),
      groupAliases: new Set(groupAliases),
      nonNumericAliases,
    });
  }

  if (rawSort !== undefined) {
    if (!Array.isArray(rawSort)) {
      issues.push('"sort" must be an array of { "field", "direction" }.');
      hintSet.add(SORT_EXAMPLE_HINT);
    } else {
      if (rawSort.length > 0 && !hasGroups) {
        issues.push('"sort" requires at least one entry in "groupBy".');
        hintSet.add(
          'Add at least one "groupBy" dimension when sorting aggregation rows, or omit "sort".',
        );
      }
      const seenSortFields = new Set<string>();
      for (let i = 0; i < rawSort.length; i += 1) {
        const entry = rawSort[i];
        if (!isPlainObject(entry)) {
          issues.push(
            `sort[${i}] must be { "field": "<alias>", "direction": "asc" | "desc" }.`,
          );
          hintSet.add(SORT_EXAMPLE_HINT);
          continue;
        }
        const badField = !isNonEmptyString(entry.field);
        const badDirection =
          typeof entry.direction !== 'string' ||
          !VALID_SORT_DIRECTIONS.has(entry.direction);
        if (badField || badDirection) {
          if (badField && 'alias' in entry) {
            issues.push(
              `sort[${i}] uses "field" (not "alias") to reference an aggregation alias, e.g. { "field": "${String(entry.alias)}", "direction": "desc" }.`,
            );
          } else if (badDirection && 'order' in entry) {
            issues.push(
              `sort[${i}] uses "direction" ("asc" | "desc"), not "order".`,
            );
          } else if (
            badDirection &&
            typeof entry.direction === 'string' &&
            VALID_SORT_DIRECTIONS.has(entry.direction.toLowerCase())
          ) {
            issues.push(
              `sort[${i}].direction "${entry.direction}" must be lowercase "${entry.direction.toLowerCase()}" ("asc" or "desc").`,
            );
          } else {
            issues.push(
              `sort[${i}] must be { "field": "<alias>", "direction": "asc" | "desc" }.`,
            );
          }
          hintSet.add(SORT_EXAMPLE_HINT);
        } else if (seenSortFields.has(entry.field as string)) {
          issues.push(
            `sort[${i}].field "${entry.field as string}" is duplicated.`,
          );
          hintSet.add('List each sort alias at most once in "sort".');
        } else {
          seenSortFields.add(entry.field as string);
          if (
            declaredAliases.length > 0 &&
            !declaredAliasSet.has(entry.field as string)
          ) {
            issues.push(
              `sort[${i}].field "${entry.field as string}" must reference a declared groupBy or metric alias (not a raw field path). Available aliases: ${declaredAliases.join(', ')}.`,
            );
            hintSet.add(
              `Set sort[].field to one of the declared groupBy/metric aliases: ${declaredAliases.join(', ')}.`,
            );
          }
        }
      }
    }
  }

  if (issues.length > 0) {
    return { ok: false, issues, hints: [...hintSet] };
  }
  return {
    ok: true,
    elements: sanitizedElements,
    metrics: normalizedMetrics,
    warnings,
  };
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
