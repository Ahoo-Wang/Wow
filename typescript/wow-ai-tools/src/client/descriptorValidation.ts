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

import { DeletionState } from '@ahoo-wang/wow-client/dsl';
import type { QueryModelDescriptor } from '@ahoo-wang/wow-client/dsl';
import {
  type FieldDescriptor,
  QueryValueKind,
  QueryValueTypes,
  SensitivityLevel,
} from '@ahoo-wang/wow-client/dsl';
import {
  filter as filterBuilders,
  type FilterExpression,
  FilterOperator,
  SearchMode,
  StringComparison,
} from '@ahoo-wang/wow-client/dsl';
import { ComparisonOperator } from '@ahoo-wang/wow-client/dsl';
import type { FieldSort, SortDirection } from '@ahoo-wang/wow-client/dsl';
import type { ToolJsonObject } from '../core/contract.js';
import {
  formatAllowedOperators,
  formatBoundedList,
  suggestClosestNames,
} from './errorHints.js';
import { setOwnKey } from '../core/ownKeys.js';

const VALID_FILTER_OPS: ReadonlySet<string> = new Set(
  Object.values(FilterOperator),
);

const LOGICAL_OPS: ReadonlySet<string> = new Set([
  FilterOperator.AND,
  FilterOperator.OR,
  FilterOperator.NOR,
]);

const METADATA_VALUE_OPS: ReadonlySet<string> = new Set([
  FilterOperator.ID,
  FilterOperator.AGGREGATE_ID,
  FilterOperator.TENANT_ID,
  FilterOperator.OWNER_ID,
  FilterOperator.SPACE_ID,
]);

const METADATA_VALUES_OPS: ReadonlySet<string> = new Set([
  FilterOperator.IDS,
  FilterOperator.AGGREGATE_IDS,
]);

const LIST_VALUE_OPS: ReadonlySet<string> = new Set([
  FilterOperator.IN,
  FilterOperator.NOT_IN,
  FilterOperator.CONTAINS_ALL,
]);

const EQUALITY_OPS: ReadonlySet<string> = new Set([
  FilterOperator.EQ,
  FilterOperator.NE,
]);

const COMPARISON_OPS: ReadonlySet<string> = new Set([
  FilterOperator.GT,
  FilterOperator.GTE,
  FilterOperator.LT,
  FilterOperator.LTE,
]);

const STRING_OPS: ReadonlySet<string> = new Set([
  FilterOperator.CONTAINS,
  FilterOperator.STARTS_WITH,
  FilterOperator.ENDS_WITH,
]);

const SCALAR_VALUE_OPS: ReadonlySet<string> = new Set([
  ...EQUALITY_OPS,
  ...COMPARISON_OPS,
  ...STRING_OPS,
]);

const PRESENCE_OPS: ReadonlySet<string> = new Set([
  FilterOperator.IS_NULL,
  FilterOperator.IS_NOT_NULL,
  FilterOperator.EXISTS,
  FilterOperator.NOT_EXISTS,
  FilterOperator.IS_EMPTY,
  FilterOperator.IS_EMPTY_STRING,
  FilterOperator.IS_NOT_EMPTY_STRING,
]);

const CALENDAR_OPS: ReadonlySet<string> = new Set([
  FilterOperator.TODAY,
  FilterOperator.YESTERDAY,
  FilterOperator.TOMORROW,
  FilterOperator.THIS_WEEK,
  FilterOperator.LAST_WEEK,
  FilterOperator.NEXT_WEEK,
  FilterOperator.THIS_MONTH,
  FilterOperator.LAST_MONTH,
  FilterOperator.NEXT_MONTH,
  FilterOperator.THIS_YEAR,
  FilterOperator.LAST_YEAR,
  FilterOperator.NEXT_YEAR,
]);

const NOW_OPS: ReadonlySet<string> = new Set([
  FilterOperator.BEFORE_NOW,
  FilterOperator.AFTER_NOW,
]);

const FIELD_ONLY_OPS: ReadonlySet<string> = new Set([
  ...PRESENCE_OPS,
  ...CALENDAR_OPS,
  ...NOW_OPS,
]);

const DAYS_OPS: ReadonlySet<string> = new Set([
  FilterOperator.RECENT_DAYS,
  FilterOperator.EARLIER_DAYS,
]);

const VALID_STRING_COMPARISONS: ReadonlySet<string> = new Set(
  Object.values(StringComparison),
);

const VALID_SEARCH_MODES: ReadonlySet<string> = new Set(
  Object.values(SearchMode),
);

const VALID_COMPARISON_OPS: ReadonlySet<string> = new Set(
  Object.values(ComparisonOperator),
);

const LOCAL_TIME_PATTERN =
  /^([01][0-9]|2[0-3]):[0-5][0-9](?::[0-5][0-9](?:\.[0-9]{1,9})?)?$/;

const DURATION_PATTERN =
  /^[-+]?P(?=.*[0-9])(?:[-+]?[0-9]+D)?(?:T(?=[-+]?[0-9])(?:[-+]?[0-9]+H)?(?:[-+]?[0-9]+M)?(?:[-+]?[0-9]+(?:[.,][0-9]{0,9})?S)?)?$/i;

const MAX_JVM_INT = 2_147_483_647;

function isValidLocalTime(value: unknown): value is string {
  return typeof value === 'string' && LOCAL_TIME_PATTERN.test(value);
}

function isValidDuration(value: unknown): value is string {
  return typeof value === 'string' && DURATION_PATTERN.test(value);
}

function isValidDays(value: unknown): value is number {
  return (
    typeof value === 'number' &&
    Number.isInteger(value) &&
    value >= 1 &&
    value <= MAX_JVM_INT
  );
}

function isFiniteScalar(value: unknown): boolean {
  return (
    typeof value === 'string' ||
    typeof value === 'boolean' ||
    (typeof value === 'number' && Number.isFinite(value))
  );
}

function isNonBlankString(value: unknown): value is string {
  return typeof value === 'string' && value.trim() !== '';
}

function requiresFieldName(op: string): boolean {
  return (
    LIST_VALUE_OPS.has(op) ||
    SCALAR_VALUE_OPS.has(op) ||
    FIELD_ONLY_OPS.has(op) ||
    op === FilterOperator.BETWEEN ||
    op === FilterOperator.BEFORE_TODAY ||
    DAYS_OPS.has(op)
  );
}

function describeUnknownFilterOp(op: string): {
  readonly issue: string;
  readonly hint: string;
} {
  const lower = op.toLowerCase();
  if (lower === 'not') {
    const msg =
      'Wow V10 has no "not" filter operator; use "nor" with a non-empty "operands" array, e.g. { "op": "nor", "operands": [{ "op": "eq", "field": "state.status", "value": "CANCELLED" }] }.';
    return { issue: msg, hint: msg };
  }
  if (lower === 'all') {
    const msg = 'Unknown filter op "all"; use { "op": "match-all" } instead.';
    return { issue: msg, hint: msg };
  }
  if (lower === 'none') {
    const msg = 'Unknown filter op "none"; use { "op": "match-none" } instead.';
    return { issue: msg, hint: msg };
  }
  if (lower === 'deleted') {
    const msg =
      'Unknown filter op "deleted"; use { "op": "deletion", "state": "deleted" } (state: "active" | "deleted" | "all").';
    return { issue: msg, hint: msg };
  }
  const normalized = lower.replace(/_/g, '-');
  if (VALID_FILTER_OPS.has(normalized)) {
    const msg = `Filter op "${op}" must use lowercase kebab-case "${normalized}".`;
    return { issue: msg, hint: msg };
  }
  const closest = suggestClosestNames(op, [...VALID_FILTER_OPS], 5);
  const suggestion =
    closest.length > 0
      ? ` Closest valid operators: ${closest.join(', ')}.`
      : '';
  return {
    issue: `Unknown filter operator "${op}".${suggestion}`,
    hint: `Use a valid lowercase kebab-case V10 filter operator (e.g. eq, in, between, and, or, nor, element-match).${suggestion}`,
  };
}

const VALID_DELETION_STATES: ReadonlySet<string> = new Set(
  Object.values(DeletionState),
);

const VALID_SORT_DIRECTIONS: ReadonlySet<string> = new Set(['asc', 'desc']);

/** Lookup index built from a {@link QueryModelDescriptor}'s declared fields, aliases, and masked columns. */
export interface FieldLookup {
  resolve(path: string, scope?: string): FieldDescriptor | undefined;
  isMasked(path: string, scope?: string): boolean;
}

/** Builds a field lookup table resolving canonical paths, aliases, and masked columns. */
export function buildFieldLookup(
  descriptor: QueryModelDescriptor,
): FieldLookup {
  const byPath = new Map<string, FieldDescriptor>();
  const masked = new Set<string>(descriptor.access?.maskedColumns ?? []);
  for (const field of descriptor.fields) {
    byPath.set(field.path, field);
    for (const alias of field.aliases) {
      byPath.set(alias, field);
    }
    if (
      masked.has(field.path) ||
      field.aliases.some(alias => masked.has(alias))
    ) {
      masked.add(field.path);
      for (const alias of field.aliases) {
        masked.add(alias);
      }
    }
  }
  return {
    resolve(path: string, scope?: string): FieldDescriptor | undefined {
      if (scope !== undefined) {
        const scoped = byPath.get(`${scope}.${path}`);
        if (scoped !== undefined) return scoped;
      }
      return byPath.get(path);
    },
    isMasked(path: string, scope?: string): boolean {
      if (scope !== undefined && masked.has(`${scope}.${path}`)) {
        return true;
      }
      return masked.has(path);
    },
  };
}

/** Validates whether `value` is a valid lowercase V10 {@link DeletionState}. */
export function parseDeletionState(
  value: unknown,
):
  | { readonly ok: true; readonly state: DeletionState | undefined }
  | { readonly ok: false; readonly issue: string } {
  if (value === undefined) return { ok: true, state: undefined };
  if (typeof value === 'string' && VALID_DELETION_STATES.has(value)) {
    return { ok: true, state: value as DeletionState };
  }
  return {
    ok: false,
    issue: `Invalid deletion state "${String(value)}". Expected one of: active, deleted, all.`,
  };
}

/**
 * Folds an optional lowercase {@link DeletionState} into a V10
 * {@link FilterExpression} via `filter.deletion(...)`.
 */
export function foldDeletionFilter(
  base: FilterExpression | undefined,
  deletion: DeletionState | undefined,
): FilterExpression | undefined {
  if (deletion === undefined) return base;
  const deletionExpr = filterBuilders.deletion(deletion);
  if (base === undefined) return deletionExpr;
  return filterBuilders.and([base, deletionExpr]);
}

/** Recursively collects all field paths referenced by an `AggregationExpression`. */
export function collectExpressionFields(expr: unknown, out: string[]): void {
  if (!isPlainObject(expr)) return;
  if (expr.type === 'field' && typeof expr.field === 'string') {
    out.push(expr.field);
    return;
  }
  if (expr.type === 'date-diff') {
    if (typeof expr.from === 'string') out.push(expr.from);
    if (typeof expr.to === 'string') out.push(expr.to);
    return;
  }
  if (expr.type === 'binary') {
    collectExpressionFields(expr.left, out);
    collectExpressionFields(expr.right, out);
  }
}

/**
 * Whether a declared field is array/multi-valued based on its `kind`,
 * `descriptor.elements`, or a union with `aggregate.inMetricFilter === false`.
 */
export function isArrayField(
  field: FieldDescriptor,
  elementPaths?: ReadonlySet<string>,
): boolean {
  if (field.kind === QueryValueKind.ARRAY) return true;
  if (elementPaths !== undefined && elementPaths.has(field.path)) return true;
  return (
    field.kind === QueryValueKind.UNION &&
    field.aggregate?.inMetricFilter === false
  );
}

/**
 * Whether a declared field supports `terms.missingKey` (a single-valued string
 * field whose aggregate descriptor does not explicitly disallow `missingKey`).
 */
export function supportsMissingKey(
  field: FieldDescriptor,
  elementPaths?: ReadonlySet<string>,
): boolean {
  if (field.aggregate?.missingKey === false) return false;
  if (isArrayField(field, elementPaths)) return false;
  return (
    field.kind === QueryValueKind.SCALAR &&
    field.types.length === 1 &&
    field.types[0] === QueryValueTypes.STRING
  );
}

/** Scope context controlling which operators are permitted inside nested filter expressions. */
export type FilterScopeKind =
  'element-match' | 'aggregation-element' | 'metric-filter';

interface FilterAnalysisResult {
  readonly issues: string[];
  readonly hints: readonly string[];
  readonly allowedOperators?: Readonly<Record<string, readonly string[]>>;
  readonly sampleFilterableFields?: readonly string[];
}

function validateTimeZoneOption(
  expr: Record<string, unknown>,
  op: string,
  issues: string[],
  hints: string[],
): void {
  if (expr.timeZone !== undefined && !isNonBlankString(expr.timeZone)) {
    const msg = `Filter "${op}" "timeZone" must be a non-blank string (e.g. "UTC" or "Asia/Shanghai").`;
    issues.push(msg);
    hints.push(msg);
  }
}

function analyzeFilterExpression(
  raw: unknown,
  descriptor: QueryModelDescriptor,
  lookup: FieldLookup,
  initialScope?: string,
  initialScopeKind?: FilterScopeKind,
): FilterAnalysisResult {
  const issues: string[] = [];
  const hints: string[] = [];
  const push = (msg: string): void => {
    issues.push(msg);
    hints.push(msg);
  };
  const allowedOperators: Record<string, readonly string[]> = {};
  const filterableAll = descriptor.fields
    .filter(f => isAccessibleField(f) && f.filter.operators.length > 0)
    .map(f => f.path);
  const elementPaths = new Set(descriptor.elements.map(e => e.path));
  const isDisallowedInMetricFilter = (field: FieldDescriptor): boolean =>
    isArrayField(field, elementPaths) ||
    field.aggregate?.inMetricFilter === false;
  const rejectMetricFilterArrayField = (fieldName: string): void => {
    issues.push(
      `Array/collection field "${fieldName}" cannot be used inside a metric's "filter".`,
    );
    hints.push(
      `Metric filters only support single-valued scalar fields; move array field "${fieldName}" predicates to top-level "filter" (e.g. "element-match", "is-empty", or "nor" over "is-empty") or "elements[].filter", or filter on a scalar field instead.`,
    );
  };
  let nodeCount = 0;
  const maxNodes = descriptor.limits.maxFilterNodes;

  const visit = (
    node: unknown,
    scope: string | undefined = initialScope,
    scopeKind: FilterScopeKind | undefined = initialScopeKind,
  ): void => {
    nodeCount += 1;
    if (maxNodes !== null && nodeCount > maxNodes) {
      issues.push(
        `Filter exceeds descriptor maxFilterNodes limit (${maxNodes}).`,
      );
      return;
    }
    if (!isPlainObject(node)) {
      issues.push(
        'Filter expression must be a JSON object with an "op" field.',
      );
      return;
    }
    const expr = node as Record<string, unknown>;
    const op = expr.op;
    if (!isNonBlankString(op)) {
      issues.push('Filter expression is missing a valid string "op".');
      return;
    }
    if (!VALID_FILTER_OPS.has(op)) {
      const unknown = describeUnknownFilterOp(op);
      issues.push(unknown.issue);
      hints.push(unknown.hint);
      return;
    }
    if (op === FilterOperator.MATCH_ALL || op === FilterOperator.MATCH_NONE) {
      if ('field' in expr || 'value' in expr) {
        push(`Filter "${op}" takes no "field"/"value"; use { "op": "${op}" }.`);
      }
      return;
    }
    if (LOGICAL_OPS.has(op)) {
      const operands = expr.operands;
      if (!Array.isArray(operands) || operands.length === 0) {
        if ('children' in expr) {
          issues.push(
            `Logical filter "${op}" in wow_query/wow_aggregate uses "operands" (not "children"), e.g. { "op": "${op}", "operands": [{ "op": "eq", "field": "state.status", "value": "PAID" }] }.`,
          );
          hints.push(
            `wow_query/wow_aggregate logical filters use "operands" (not view_query's "children"), e.g. { "op": "${op}", "operands": [{ "op": "eq", "field": "state.status", "value": "PAID" }] }.`,
          );
        } else if ('operand' in expr) {
          push(
            `Logical filter "${op}" uses "operands" array (not "operand"), e.g. { "op": "${op}", "operands": [{ "op": "eq", "field": "state.status", "value": "PAID" }] }.`,
          );
        } else {
          const ex = `{ "op": "${op}", "operands": [{ "op": "eq", "field": "state.status", "value": "PAID" }] }`;
          issues.push(
            `Logical filter "${op}" requires a non-empty "operands" array (e.g. ${ex}).`,
          );
          hints.push(
            `Logical filter "${op}" requires a non-empty "operands" array: ${ex}.`,
          );
        }
        return;
      }
      for (const child of operands) {
        visit(child, scope, scopeKind);
      }
      return;
    }
    if (METADATA_VALUE_OPS.has(op)) {
      if (
        scopeKind === 'element-match' ||
        scopeKind === 'aggregation-element'
      ) {
        push(`Root filter "${op}" cannot be used inside ${scopeKind}.`);
        return;
      }
      if ('field' in expr) {
        push(
          `Filter "${op}" takes no "field"; use { "op": "${op}", "value": "<id>" }.`,
        );
      }
      if (typeof expr.value !== 'string') {
        push(
          `Filter "${op}" requires string "value" (e.g. { "op": "${op}", "value": "id-1" }).`,
        );
      }
      return;
    }
    if (METADATA_VALUES_OPS.has(op)) {
      if (
        scopeKind === 'element-match' ||
        scopeKind === 'aggregation-element'
      ) {
        push(`Root filter "${op}" cannot be used inside ${scopeKind}.`);
        return;
      }
      if ('field' in expr) {
        push(
          `Filter "${op}" takes no "field"; use { "op": "${op}", "values": ["id-1"] }.`,
        );
      }
      if (
        !Array.isArray(expr.values) ||
        expr.values.length === 0 ||
        !expr.values.every(v => typeof v === 'string')
      ) {
        push(
          `Filter "${op}" requires a non-empty string array "values" (not "value"), e.g. { "op": "${op}", "values": ["id-1", "id-2"] }.`,
        );
      }
      return;
    }
    if (op === FilterOperator.DELETION) {
      if (
        scopeKind === 'element-match' ||
        scopeKind === 'aggregation-element'
      ) {
        push(`Root filter "deletion" cannot be used inside ${scopeKind}.`);
        return;
      }
      if (
        typeof expr.state !== 'string' ||
        !VALID_DELETION_STATES.has(expr.state)
      ) {
        push(
          'Filter "deletion" requires lowercase "state" in ["active", "deleted", "all"] (e.g. { "op": "deletion", "state": "active" }).',
        );
      }
      return;
    }
    if (op === FilterOperator.ELEMENT_MATCH) {
      if (scopeKind === 'metric-filter') {
        push(
          'Filter "element-match" cannot be used inside a metric\'s "filter"; move it to top-level "filter" or "elements[].filter".',
        );
        return;
      }
      const field = expr.field;
      const sampleElemField = isNonBlankString(field)
        ? field
        : (descriptor.elements.find(e => e.filter)?.path ?? '<arrayField>');
      const elemExample = `{ "op": "element-match", "field": "${sampleElemField}", "predicate": { "op": "eq", "field": "<relativeField>", "value": ... } }`;
      if (!isNonBlankString(field)) {
        issues.push(
          `Filter "element-match" requires a non-empty string "field" and a "predicate" filter object (e.g. ${elemExample}).`,
        );
        hints.push(`Use ${elemExample}.`);
        return;
      }
      const elem = descriptor.elements.find(e => e.path === field);
      if (elem && !elem.filter) {
        issues.push(
          `Array field "${field}" does not allow element-match filtering.`,
        );
        const allowed = descriptor.elements
          .filter(e => e.filter)
          .map(e => e.path);
        hints.push(
          allowed.length > 0
            ? `Element-match filtering is only enabled on: ${formatBoundedList(allowed)}.`
            : 'This model does not support element-match filtering on array fields.',
        );
        return;
      }
      if (!isPlainObject(expr.predicate)) {
        const typoNote =
          'filter' in expr ? ' (use "predicate", not "filter")' : '';
        issues.push(
          `Filter "element-match" on field "${field}" requires a "predicate" filter object${typoNote}. Use ${elemExample}.`,
        );
        hints.push(`Use ${elemExample}${typoNote}.`);
        return;
      }
      if (!isNonBlankString(expr.predicate.op)) {
        hints.push(`Use ${elemExample}.`);
      }
      visit(expr.predicate, field, 'element-match');
      return;
    }
    if (op === FilterOperator.SEARCH) {
      if (scopeKind === 'aggregation-element') {
        push(
          'Filter "search" is not allowed inside elements[].filter; use top-level filter or "contains"/"eq".',
        );
        return;
      }
      if (scopeKind === 'metric-filter') {
        push(
          'Filter "search" is not allowed inside a metric\'s "filter"; move it to top-level "filter" or use "contains"/"eq".',
        );
        return;
      }
      if (!isNonBlankString(expr.query)) {
        push(
          `Filter "search" requires a non-blank string "query"${'value' in expr ? ' (not "value")' : ''}, e.g. { "op": "search", "query": "keyword" }.`,
        );
      }
      if (
        expr.mode !== undefined &&
        (typeof expr.mode !== 'string' || !VALID_SEARCH_MODES.has(expr.mode))
      ) {
        push(
          `Filter "search" "mode" must be "terms" or "phrase" (got "${String(expr.mode)}").`,
        );
      }
      const fields = expr.fields;
      if (fields !== undefined) {
        if (!Array.isArray(fields) || !fields.every(isNonBlankString)) {
          push(
            'Filter "search" "fields" must be an array of non-empty field paths.',
          );
        } else {
          for (const f of fields) {
            const desc = lookup.resolve(f, scope);
            if (
              desc?.sensitivity?.level === SensitivityLevel.CONFIDENTIAL ||
              desc?.sensitivity?.comparable === false
            ) {
              issues.push(
                `Field "${f}" is protected (${desc.sensitivity.level}) and cannot be searched.`,
              );
            }
          }
        }
      }
      if (
        scopeKind === 'element-match' &&
        (!Array.isArray(fields) || fields.length === 0)
      ) {
        push(
          'Filter "search" inside "element-match" requires a non-empty "fields" array.',
        );
      }
      return;
    }
    if (op === FilterOperator.EXPRESSION) {
      if (scopeKind === 'element-match') {
        push('Filter "expression" cannot be used inside "element-match".');
        return;
      }
      if (!isPlainObject(expr.expression)) {
        push(
          'Filter "expression" requires { "expression", "comparison", "value" } (e.g. { "op": "expression", "expression": { "type": "date-diff", "from": "a", "to": "b", "unit": "hour" }, "comparison": "gt", "value": 24 }).',
        );
      }
      if (
        typeof expr.comparison !== 'string' ||
        !VALID_COMPARISON_OPS.has(expr.comparison)
      ) {
        push(
          `Filter "expression" requires lowercase "comparison" in ["eq", "ne", "gt", "gte", "lt", "lte"]${'operator' in expr ? ' (not "operator")' : ''}.`,
        );
      }
      if (typeof expr.value !== 'number' || !Number.isFinite(expr.value)) {
        push('Filter "expression" requires a finite numeric "value".');
      }
      const exprFields: string[] = [];
      collectExpressionFields(expr.expression, exprFields);
      if (isPlainObject(expr.expression) && exprFields.length === 0) {
        push('Filter "expression" must reference at least one field.');
      }
      for (const f of exprFields) {
        const desc = lookup.resolve(f, scope);
        if (
          desc?.sensitivity?.level === SensitivityLevel.CONFIDENTIAL ||
          desc?.sensitivity?.comparable === false
        ) {
          issues.push(
            `Field "${f}" is protected (${desc.sensitivity.level}) and cannot be referenced in an expression filter.`,
          );
        } else if (
          scopeKind === 'metric-filter' &&
          desc !== undefined &&
          isDisallowedInMetricFilter(desc)
        ) {
          rejectMetricFilterArrayField(f);
        }
      }
      return;
    }
    const hasField = isNonBlankString(expr.field);
    if (requiresFieldName(op) && !hasField) {
      const defaultField =
        op === FilterOperator.BEFORE_TODAY ||
        DAYS_OPS.has(op) ||
        CALENDAR_OPS.has(op) ||
        NOW_OPS.has(op)
          ? 'firstEventTime'
          : op === FilterOperator.BETWEEN
            ? 'state.amount'
            : 'state.status';
      const sampleField = filterableAll[0] ?? defaultField;
      const shapeSuffix = LIST_VALUE_OPS.has(op)
        ? ', "values": ["A", "B"]'
        : SCALAR_VALUE_OPS.has(op)
          ? ', "value": "ACTIVE"'
          : op === FilterOperator.BETWEEN
            ? ', "lowerBound": 0, "upperBound": 100'
            : op === FilterOperator.BEFORE_TODAY
              ? ', "time": "00:00"'
              : DAYS_OPS.has(op)
                ? ', "days": 7'
                : '';
      issues.push(
        `Filter "${op}" requires a non-empty string "field" (e.g. { "op": "${op}", "field": "${defaultField}"${shapeSuffix} }).`,
      );
      hints.push(
        `Include a non-empty "field": { "op": "${op}", "field": "${sampleField}"${shapeSuffix} }.`,
      );
      return;
    }
    const sampleField = expr.field as string;
    if (LIST_VALUE_OPS.has(op)) {
      if (
        !Array.isArray(expr.values) ||
        expr.values.length === 0 ||
        !expr.values.every(isFiniteScalar)
      ) {
        issues.push(
          'value' in expr
            ? `Filter "${op}" uses "values": [...] (non-empty array) instead of "value", e.g. { "op": "${op}", "field": "${sampleField}", "values": ["A", "B"] }.`
            : `Filter "${op}" requires a non-empty "values" array of non-null scalars (not "value"), e.g. { "op": "${op}", "field": "${sampleField}", "values": ["A", "B"] }.`,
        );
        hints.push(
          `Use "values": [...] (non-empty array) instead of "value" for "${op}": { "op": "${op}", "field": "${sampleField}", "values": ["A", "B"] }.`,
        );
      }
    } else if (EQUALITY_OPS.has(op)) {
      if (
        expr.value === undefined ||
        (expr.value !== null && !isFiniteScalar(expr.value))
      ) {
        push(
          `Filter "${op}" on field "${sampleField}" requires a "value" (scalar or null), e.g. { "op": "${op}", "field": "${sampleField}", "value": "ACTIVE" }.`,
        );
      }
    } else if (COMPARISON_OPS.has(op)) {
      if (!isFiniteScalar(expr.value)) {
        push(
          `Filter "${op}" on field "${sampleField}" requires a "value" (non-null scalar), e.g. { "op": "${op}", "field": "${sampleField}", "value": 100 }.`,
        );
      }
    } else if (STRING_OPS.has(op)) {
      if (typeof expr.value !== 'string') {
        push(
          `Filter "${op}" on field "${sampleField}" requires a "value" (string), e.g. { "op": "${op}", "field": "${sampleField}", "value": "abc" }.`,
        );
      }
      if ('ignoreCase' in expr) {
        push(
          `Filter "${op}" uses "stringComparison": "case-insensitive" (not "ignoreCase").`,
        );
      } else if (
        expr.stringComparison !== undefined &&
        (typeof expr.stringComparison !== 'string' ||
          !VALID_STRING_COMPARISONS.has(expr.stringComparison))
      ) {
        push(
          `Filter "${op}" "stringComparison" must be "case-sensitive" or "case-insensitive".`,
        );
      }
    } else if (op === FilterOperator.BETWEEN) {
      if (
        !isFiniteScalar(expr.lowerBound) ||
        !isFiniteScalar(expr.upperBound) ||
        'value' in expr ||
        'from' in expr ||
        'to' in expr ||
        'min' in expr ||
        'max' in expr
      ) {
        issues.push(
          `Filter "between" on field "${sampleField}" requires both "lowerBound" and "upperBound" (not "value"), e.g. { "op": "between", "field": "${sampleField}", "lowerBound": 0, "upperBound": 100 }.`,
        );
        hints.push(
          `Use "lowerBound" and "upperBound" (not "value") with "between": { "op": "between", "field": "${sampleField}", "lowerBound": 0, "upperBound": 100 }.`,
        );
      }
    } else if (op === FilterOperator.BEFORE_TODAY) {
      if (!isValidLocalTime(expr.time)) {
        const hint = `Use { "op": "before-today", "field": "${sampleField}", "time": "00:00" } (24-hour HH:mm or HH:mm:ss), or use { "op": "before-now", "field": "${sampleField}" } for anything before the current instant.`;
        issues.push(
          `Filter "before-today" on field "${sampleField}" requires a 24-hour "time" string (HH:mm or HH:mm:ss). ${hint}`,
        );
        hints.push(hint);
      }
      validateTimeZoneOption(expr, op, issues, hints);
    } else if (DAYS_OPS.has(op)) {
      if (!isValidDays(expr.days)) {
        issues.push(
          `Filter "${op}" on field "${sampleField}" requires a positive number "days"${'value' in expr ? ' (not "value")' : ''} (e.g. { "op": "${op}", "field": "${sampleField}", "days": 7 }).`,
        );
        hints.push(
          `Use { "op": "${op}", "field": "${sampleField}", "days": 7 } with a positive number of days.`,
        );
      }
      validateTimeZoneOption(expr, op, issues, hints);
    } else if (NOW_OPS.has(op)) {
      if ('value' in expr) {
        push(
          `Filter "${op}" takes no "value"; use { "op": "${op}", "field": "${sampleField}" } (optional ISO-8601 "offset", e.g. "-PT30M").`,
        );
      }
      if (expr.offset !== undefined && !isValidDuration(expr.offset)) {
        push(
          `Filter "${op}" "offset" must be an ISO-8601 duration such as "PT0S" or "-PT30M".`,
        );
      }
      validateTimeZoneOption(expr, op, issues, hints);
    } else {
      if ('value' in expr) {
        push(
          `Filter "${op}" takes no "value"; use { "op": "${op}", "field": "${sampleField}" }.`,
        );
      }
      if (CALENDAR_OPS.has(op)) {
        validateTimeZoneOption(expr, op, issues, hints);
      }
    }

    const fieldName = expr.field as string;
    const fieldDesc = lookup.resolve(fieldName, scope);
    if (fieldDesc !== undefined) {
      if (
        fieldDesc.sensitivity?.level === SensitivityLevel.CONFIDENTIAL ||
        fieldDesc.sensitivity?.comparable === false
      ) {
        issues.push(
          `Field "${fieldName}" is protected (${fieldDesc.sensitivity.level}) and cannot be filtered.`,
        );
        return;
      }
      if (
        scopeKind === 'metric-filter' &&
        isDisallowedInMetricFilter(fieldDesc)
      ) {
        rejectMetricFilterArrayField(fieldName);
        return;
      }
      if (fieldDesc.filter.operators.length === 0) {
        issues.push(`Field "${fieldName}" does not support filtering.`);
        const closest = suggestClosestNames(fieldName, filterableAll);
        if (closest.length > 0) {
          hints.push(
            `Pick a filterable field instead of "${fieldName}". Sample filterable fields: ${closest.join(', ')}.`,
          );
        }
      } else if (!fieldDesc.filter.operators.includes(op)) {
        issues.push(
          `Operator "${op}" is not supported on field "${fieldName}". Allowed operators: ${formatAllowedOperators(fieldDesc.filter.operators)}.`,
        );
        setOwnKey(
          allowedOperators,
          fieldName,
          fieldDesc.filter.operators.slice(0, 20),
        );
        hints.push(
          `Use an allowed operator for "${fieldName}": ${formatAllowedOperators(fieldDesc.filter.operators)}.`,
        );
      }
    }
  };

  visit(raw);
  const sample = filterableAll.slice(0, 10);
  if (hints.length === 0) {
    hints.push(
      sample.length > 0
        ? `Check filter shape ({ op, field, value } or { op: "and"|"or", operands: [...] }). Sample filterable fields: ${sample.join(', ')}.`
        : 'Call catalog_discover(action: "model_descriptor") to inspect supported filter operators and fields.',
    );
  }
  return {
    issues,
    hints: [...new Set(hints)],
    ...(Object.keys(allowedOperators).length > 0 ? { allowedOperators } : {}),
    ...(sample.length > 0 ? { sampleFilterableFields: sample } : {}),
  };
}

/**
 * Validates an untrusted V10 `FilterExpression` against `descriptor`,
 * returning a list of human-readable issues (empty when valid).
 */
export function validateFilterExpression(
  raw: unknown,
  descriptor: QueryModelDescriptor,
  lookup: FieldLookup,
  initialScope?: string,
  scopeKind?: FilterScopeKind,
): string[] {
  return analyzeFilterExpression(
    raw,
    descriptor,
    lookup,
    initialScope,
    scopeKind,
  ).issues;
}

/**
 * Validates sort clauses against `descriptor` for paged/list or cursor queries.
 */
export function validateSortList(
  raw: unknown,
  descriptor: QueryModelDescriptor,
  lookup: FieldLookup,
  isCursor: boolean,
):
  | { readonly ok: true; readonly sort: readonly FieldSort[] | undefined }
  | { readonly ok: false; readonly issues: readonly string[] } {
  if (raw === undefined) return { ok: true, sort: undefined };
  if (!Array.isArray(raw)) {
    return {
      ok: false,
      issues: ['"sort" must be an array of { field, direction }.'],
    };
  }
  const issues: string[] = [];
  if (raw.length > descriptor.limits.maxSortFields) {
    issues.push(
      `Sort exceeds descriptor maxSortFields limit (${descriptor.limits.maxSortFields}).`,
    );
  }
  const parsed: FieldSort[] = [];
  const seenFields = new Set<string>();
  for (const item of raw) {
    if (item === null || typeof item !== 'object' || Array.isArray(item)) {
      issues.push(
        'Each sort entry must be an object with "field" and "direction".',
      );
      continue;
    }
    const rec = item as Record<string, unknown>;
    const field = rec.field;
    const direction = rec.direction;
    if (typeof field !== 'string' || field.trim() === '') {
      issues.push('Sort entry is missing a non-empty string "field".');
      continue;
    }
    if (
      typeof direction !== 'string' ||
      !VALID_SORT_DIRECTIONS.has(direction)
    ) {
      if ('order' in rec) {
        issues.push(
          `Sort entry for field "${field}" uses "direction" ("asc" | "desc"), not "order".`,
        );
      } else if (
        typeof direction === 'string' &&
        VALID_SORT_DIRECTIONS.has(direction.toLowerCase())
      ) {
        issues.push(
          `Invalid sort direction "${direction}" for field "${field}". Must be lowercase "${direction.toLowerCase()}" ("asc" or "desc").`,
        );
      } else {
        issues.push(
          `Invalid sort direction "${String(direction)}" for field "${field}". Expected "asc" or "desc".`,
        );
      }
      continue;
    }
    if (seenFields.has(field)) {
      issues.push(`Duplicate sort field "${field}".`);
      continue;
    }
    seenFields.add(field);
    const fieldDesc = lookup.resolve(field);
    if (fieldDesc !== undefined) {
      if (
        fieldDesc.sensitivity?.level === SensitivityLevel.CONFIDENTIAL ||
        fieldDesc.sensitivity?.comparable === false
      ) {
        issues.push(
          `Field "${field}" is protected (${fieldDesc.sensitivity.level}) and cannot be sorted.`,
        );
        continue;
      }
      if (isCursor ? !fieldDesc.sort.cursor : !fieldDesc.sort.paged) {
        issues.push(
          `Field "${field}" does not support ${isCursor ? 'cursor' : 'paged'} sorting.`,
        );
        continue;
      }
    }
    parsed.push({ field, direction: direction as SortDirection });
  }
  return issues.length > 0 ? { ok: false, issues } : { ok: true, sort: parsed };
}

/**
 * Validates and sanitizes a projection object against `descriptor`, stripping
 * confidential fields from `include` and rejecting unprojectable declared fields.
 */
export function validateProjection(
  raw: unknown,
  lookup: FieldLookup,
):
  | {
      readonly ok: true;
      readonly projection:
        | {
            readonly include?: readonly string[];
            readonly exclude?: readonly string[];
          }
        | undefined;
    }
  | {
      readonly ok: false;
      readonly issues: readonly string[];
      readonly nonProjectableFields?: readonly string[];
    } {
  if (raw === undefined) return { ok: true, projection: undefined };
  if (raw === null || typeof raw !== 'object' || Array.isArray(raw)) {
    return { ok: false, issues: ['"projection" must be an object.'] };
  }
  const obj = raw as ToolJsonObject;
  const issues: string[] = [];
  const nonProjectable: string[] = [];
  const unknownKeys = Object.keys(obj).filter(
    key => key !== 'include' && key !== 'exclude',
  );
  if (unknownKeys.length > 0) {
    issues.push(
      `Unsupported projection property "${unknownKeys.join('", "')}". Only "include" and "exclude" arrays are allowed.`,
    );
  }
  let include: string[] | undefined;
  let exclude: string[] | undefined;

  if (obj.include !== undefined) {
    if (
      !Array.isArray(obj.include) ||
      !obj.include.every(x => isNonBlankString(x))
    ) {
      issues.push(
        '"projection.include" must be an array of non-empty field paths.',
      );
    } else {
      include = [];
      let strippedConfidential = false;
      for (const path of obj.include as readonly string[]) {
        const desc = lookup.resolve(path);
        if (desc?.sensitivity?.level === SensitivityLevel.CONFIDENTIAL) {
          strippedConfidential = true;
          continue;
        }
        if (desc && !desc.project) {
          nonProjectable.push(path);
          issues.push(`Field "${path}" cannot be projected.`);
          continue;
        }
        include.push(path);
      }
      if (strippedConfidential && include.length === 0 && issues.length === 0) {
        issues.push(
          '"projection.include" has no remaining non-confidential fields after stripping confidential fields.',
        );
      }
    }
  }
  if (obj.exclude !== undefined) {
    if (
      !Array.isArray(obj.exclude) ||
      !obj.exclude.every(x => isNonBlankString(x))
    ) {
      issues.push(
        '"projection.exclude" must be an array of non-empty field paths.',
      );
    } else {
      exclude = [];
      for (const path of obj.exclude as readonly string[]) {
        const desc = lookup.resolve(path);
        if (desc && !desc.project) {
          nonProjectable.push(path);
          issues.push(`Field "${path}" cannot be projected.`);
          continue;
        }
        exclude.push(path);
      }
    }
  }
  if (issues.length > 0) {
    const uniqueNonProjectable = [...new Set(nonProjectable)];
    return {
      ok: false,
      issues,
      ...(uniqueNonProjectable.length > 0
        ? { nonProjectableFields: uniqueNonProjectable }
        : {}),
    };
  }
  const projection = {
    ...(include && include.length > 0 ? { include } : {}),
    ...(exclude && exclude.length > 0 ? { exclude } : {}),
  };
  return {
    ok: true,
    projection: Object.keys(projection).length > 0 ? projection : undefined,
  };
}

/** Checks whether a descriptor field can be safely referenced in aggregations. */
export function checkAggregatableField(
  path: string,
  lookup: FieldLookup,
  scope?: string,
): string | undefined {
  if (lookup.isMasked(path, scope)) {
    return `Field "${path}" is masked by access policy and cannot be aggregated.`;
  }
  const desc = lookup.resolve(path, scope);
  if (!desc) return undefined;
  if (
    desc.sensitivity?.level === SensitivityLevel.CONFIDENTIAL ||
    desc.sensitivity?.aggregatable === false
  ) {
    return `Field "${path}" is protected (${desc.sensitivity.level}) and cannot be aggregated.`;
  }
  return undefined;
}

/** Validates a JSON value is a plain object (non-null, non-array). */
export function isPlainObject(value: unknown): value is ToolJsonObject {
  return value !== null && typeof value === 'object' && !Array.isArray(value);
}

/** Parses and validates a `target: { kind, context, name }` input argument. */
export function parseModelTarget(raw: unknown):
  | {
      readonly ok: true;
      readonly target: {
        readonly kind: 'snapshot' | 'events' | 'dataset';
        readonly context: string;
        readonly name: string;
      };
    }
  | { readonly ok: false; readonly message: string } {
  if (!isPlainObject(raw)) {
    return {
      ok: false,
      message: '"target" must be an object with { kind, context, name }.',
    };
  }
  const kind = raw.kind;
  const context = raw.context;
  const name = raw.name;
  if (kind !== 'snapshot' && kind !== 'events' && kind !== 'dataset') {
    return {
      ok: false,
      message: `Invalid target.kind "${String(kind)}". Expected "snapshot", "events", or "dataset".`,
    };
  }
  if (typeof context !== 'string' || context.trim() === '') {
    return { ok: false, message: 'target.context must be a non-empty string.' };
  }
  if (typeof name !== 'string' || name.trim() === '') {
    return { ok: false, message: 'target.name must be a non-empty string.' };
  }
  return { ok: true, target: { kind, context, name } };
}

function isAccessibleField(field: FieldDescriptor): boolean {
  return (
    field.sensitivity?.level !== SensitivityLevel.CONFIDENTIAL &&
    field.sensitivity?.comparable !== false
  );
}

/** Returns up to `max` declared filterable, non-confidential field paths. */
export function sampleFilterableFields(
  descriptor: QueryModelDescriptor,
  max = 10,
): readonly string[] {
  return descriptor.fields
    .filter(f => isAccessibleField(f) && f.filter.operators.length > 0)
    .map(f => f.path)
    .slice(0, max);
}

/** Returns up to `max` declared sortable, non-confidential field paths for paged or cursor mode. */
export function sampleSortableFields(
  descriptor: QueryModelDescriptor,
  isCursor: boolean,
  max = 10,
): readonly string[] {
  return descriptor.fields
    .filter(
      f => isAccessibleField(f) && (isCursor ? f.sort.cursor : f.sort.paged),
    )
    .map(f => f.path)
    .slice(0, max);
}

/** Returns up to `max` declared projectable, non-confidential field paths. */
export function sampleProjectableFields(
  descriptor: QueryModelDescriptor,
  max = 10,
): readonly string[] {
  return descriptor.fields
    .filter(
      f => f.sensitivity?.level !== SensitivityLevel.CONFIDENTIAL && f.project,
    )
    .map(f => f.path)
    .slice(0, max);
}

/**
 * Extracts structured remediation `hints` and bounded `allowedOperators` details
 * from a failed filter expression validation against `descriptor`.
 */
export function buildFilterValidationFeedback(
  raw: unknown,
  descriptor: QueryModelDescriptor,
  lookup: FieldLookup,
  initialScope?: string,
  scopeKind?: FilterScopeKind,
): {
  readonly hints: readonly string[];
  readonly allowedOperators?: Readonly<Record<string, readonly string[]>>;
  readonly sampleFilterableFields?: readonly string[];
} {
  const result = analyzeFilterExpression(
    raw,
    descriptor,
    lookup,
    initialScope,
    scopeKind,
  );
  return {
    hints: result.hints,
    ...(result.allowedOperators
      ? { allowedOperators: result.allowedOperators }
      : {}),
    ...(result.sampleFilterableFields
      ? { sampleFilterableFields: result.sampleFilterableFields }
      : {}),
  };
}
