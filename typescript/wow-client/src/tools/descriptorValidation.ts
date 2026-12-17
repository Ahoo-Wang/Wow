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

import { DeletionState } from '../dsl/deletionState.js';
import type { QueryModelDescriptor } from '../dsl/descriptor.js';
import {
  type FieldDescriptor,
  SensitivityLevel,
} from '../dsl/fieldDescriptor.js';
import {
  filter as filterBuilders,
  type FilterExpression,
  FilterOperator,
} from '../dsl/filter/index.js';
import type { FieldSort, SortDirection } from '../dsl/sort.js';
import type { ToolJsonObject } from '../dsl/toolContract.js';
import {
  formatAllowedOperators,
  formatBoundedList,
  suggestClosestNames,
} from './errorHints.js';

const LOGICAL_OPS: ReadonlySet<string> = new Set([
  FilterOperator.AND,
  FilterOperator.OR,
  FilterOperator.NOR,
]);

const LIST_VALUE_OPS: ReadonlySet<string> = new Set([
  FilterOperator.IN,
  FilterOperator.NOT_IN,
  FilterOperator.CONTAINS_ALL,
]);

const SCALAR_VALUE_OPS: ReadonlySet<string> = new Set([
  FilterOperator.EQ,
  FilterOperator.NE,
  FilterOperator.GT,
  FilterOperator.GTE,
  FilterOperator.LT,
  FilterOperator.LTE,
  FilterOperator.CONTAINS,
  FilterOperator.STARTS_WITH,
  FilterOperator.ENDS_WITH,
]);

const FIELD_ONLY_OPS: ReadonlySet<string> = new Set([
  FilterOperator.IS_NULL,
  FilterOperator.IS_NOT_NULL,
  FilterOperator.EXISTS,
  FilterOperator.NOT_EXISTS,
  FilterOperator.IS_EMPTY,
  FilterOperator.IS_EMPTY_STRING,
  FilterOperator.IS_NOT_EMPTY_STRING,
  FilterOperator.BEFORE_NOW,
  FilterOperator.AFTER_NOW,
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

const DAYS_OPS: ReadonlySet<string> = new Set([
  FilterOperator.RECENT_DAYS,
  FilterOperator.EARLIER_DAYS,
]);

const LOCAL_TIME_PATTERN =
  /^([01][0-9]|2[0-3]):[0-5][0-9](?::[0-5][0-9](?:\.[0-9]{1,9})?)?$/;

const MAX_JVM_INT = 2_147_483_647;

function isValidLocalTime(value: unknown): value is string {
  return typeof value === 'string' && LOCAL_TIME_PATTERN.test(value);
}

function isValidDays(value: unknown): value is number {
  return (
    typeof value === 'number' &&
    Number.isInteger(value) &&
    value >= 1 &&
    value <= MAX_JVM_INT
  );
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
 * Validates an untrusted V10 `FilterExpression` against `descriptor`,
 * returning a list of human-readable issues (empty when valid).
 */
export function validateFilterExpression(
  raw: unknown,
  descriptor: QueryModelDescriptor,
  lookup: FieldLookup,
  initialScope?: string,
): string[] {
  const issues: string[] = [];
  let nodeCount = 0;
  const maxNodes = descriptor.limits.maxFilterNodes;

  const visit = (
    node: unknown,
    scope: string | undefined = initialScope,
  ): void => {
    nodeCount += 1;
    if (maxNodes !== null && nodeCount > maxNodes) {
      issues.push(
        `Filter exceeds descriptor maxFilterNodes limit (${maxNodes}).`,
      );
      return;
    }
    if (node === null || typeof node !== 'object' || Array.isArray(node)) {
      issues.push(
        'Filter expression must be a JSON object with an "op" field.',
      );
      return;
    }
    const expr = node as Record<string, unknown>;
    const op = expr.op;
    if (typeof op !== 'string' || op.trim() === '') {
      issues.push('Filter expression is missing a valid string "op".');
      return;
    }
    if (LOGICAL_OPS.has(op)) {
      const operands = expr.operands;
      if (!Array.isArray(operands) || operands.length === 0) {
        if ('children' in expr) {
          issues.push(
            `Logical filter "${op}" in wow_query/wow_aggregate uses "operands" (not "children"), e.g. { "op": "${op}", "operands": [{ "op": "eq", "field": "state.status", "value": "PAID" }] }.`,
          );
        } else {
          issues.push(
            `Logical filter "${op}" requires a non-empty "operands" array (e.g. { "op": "${op}", "operands": [{ "op": "eq", "field": "state.status", "value": "PAID" }] }).`,
          );
        }
        return;
      }
      for (const child of operands) {
        visit(child, scope);
      }
      return;
    }
    if (op === FilterOperator.ELEMENT_MATCH) {
      const field = expr.field;
      if (typeof field !== 'string' || field.trim() === '') {
        issues.push(
          'Filter "element-match" requires a non-empty string "field" and a "predicate" filter object (e.g. { "op": "element-match", "field": "<arrayField>", "predicate": { "op": "eq", "field": "<relativeField>", "value": ... } }).',
        );
        return;
      }
      const elem = descriptor.elements.find(e => e.path === field);
      if (elem && !elem.filter) {
        issues.push(
          `Array field "${field}" does not allow element-match filtering.`,
        );
        return;
      }
      if (!isPlainObject(expr.predicate)) {
        issues.push(
          `Filter "element-match" on field "${field}" requires a "predicate" filter object. Use { "op": "element-match", "field": "${field}", "predicate": { "op": "eq", "field": "<relativeField>", "value": ... } }.`,
        );
        return;
      }
      visit(expr.predicate, field);
      return;
    }
    if (op === FilterOperator.SEARCH) {
      const fields = expr.fields;
      if (Array.isArray(fields)) {
        for (const f of fields) {
          if (typeof f !== 'string') continue;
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
      return;
    }
    if (op === FilterOperator.EXPRESSION) {
      const exprFields: string[] = [];
      collectExpressionFields(expr.expression, exprFields);
      for (const f of exprFields) {
        const desc = lookup.resolve(f, scope);
        if (
          desc?.sensitivity?.level === SensitivityLevel.CONFIDENTIAL ||
          desc?.sensitivity?.comparable === false
        ) {
          issues.push(
            `Field "${f}" is protected (${desc.sensitivity.level}) and cannot be referenced in an expression filter.`,
          );
        }
      }
      return;
    }
    const hasField = typeof expr.field === 'string' && expr.field.trim() !== '';
    if (requiresFieldName(op) && !hasField) {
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
        `Filter "${op}" requires a non-empty string "field" (e.g. { "op": "${op}", "field": "state.status"${shapeSuffix} }).`,
      );
      return;
    }
    if (
      LIST_VALUE_OPS.has(op) &&
      (!Array.isArray(expr.values) || expr.values.length === 0)
    ) {
      const sampleField = hasField ? (expr.field as string) : 'state.status';
      issues.push(
        'value' in expr
          ? `Filter "${op}" uses "values": [...] (non-empty array) instead of "value", e.g. { "op": "${op}", "field": "${sampleField}", "values": ["A", "B"] }.`
          : `Filter "${op}" requires a non-empty "values" array (not "value"), e.g. { "op": "${op}", "field": "${sampleField}", "values": ["A", "B"] }.`,
      );
    } else if (SCALAR_VALUE_OPS.has(op) && expr.value === undefined) {
      issues.push(
        `Filter "${op}" on field "${expr.field as string}" requires a "value" property.`,
      );
    } else if (
      op === FilterOperator.BETWEEN &&
      (expr.lowerBound === undefined ||
        expr.lowerBound === null ||
        expr.upperBound === undefined ||
        expr.upperBound === null ||
        'value' in expr)
    ) {
      const sampleField = expr.field as string;
      issues.push(
        `Filter "between" on field "${sampleField}" requires both "lowerBound" and "upperBound" (not "value"), e.g. { "op": "between", "field": "${sampleField}", "lowerBound": 0, "upperBound": 100 }.`,
      );
    } else if (
      op === FilterOperator.BEFORE_TODAY &&
      !isValidLocalTime(expr.time)
    ) {
      const sampleField = expr.field as string;
      issues.push(
        `Filter "before-today" on field "${sampleField}" requires a 24-hour "time" string (HH:mm or HH:mm:ss). Use { "op": "before-today", "field": "${sampleField}", "time": "00:00" } (24-hour HH:mm or HH:mm:ss), or use { "op": "before-now", "field": "${sampleField}" } for anything before the current instant.`,
      );
    } else if (DAYS_OPS.has(op) && !isValidDays(expr.days)) {
      const sampleField = expr.field as string;
      issues.push(
        `Filter "${op}" on field "${sampleField}" requires a positive number "days" (e.g. { "op": "${op}", "field": "${sampleField}", "days": 7 }).`,
      );
    }
    if (hasField) {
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
        if (fieldDesc.filter.operators.length === 0) {
          issues.push(`Field "${fieldName}" does not support filtering.`);
        } else if (!fieldDesc.filter.operators.includes(op)) {
          issues.push(
            `Operator "${op}" is not supported on field "${fieldName}". Allowed operators: ${formatAllowedOperators(fieldDesc.filter.operators)}.`,
          );
        }
      }
    }
  };

  visit(raw);
  return issues;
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
    if (typeof field !== 'string' || field === '') {
      issues.push('Sort entry is missing a non-empty string "field".');
      continue;
    }
    if (
      typeof direction !== 'string' ||
      !VALID_SORT_DIRECTIONS.has(direction)
    ) {
      issues.push(
        `Invalid sort direction "${String(direction)}" for field "${field}". Expected "asc" or "desc".`,
      );
      continue;
    }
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
  | { readonly ok: false; readonly issues: readonly string[] } {
  if (raw === undefined) return { ok: true, projection: undefined };
  if (raw === null || typeof raw !== 'object' || Array.isArray(raw)) {
    return { ok: false, issues: ['"projection" must be an object.'] };
  }
  const obj = raw as ToolJsonObject;
  const issues: string[] = [];
  let include: string[] | undefined;
  let exclude: string[] | undefined;

  if (obj.include !== undefined) {
    if (
      !Array.isArray(obj.include) ||
      !obj.include.every(x => typeof x === 'string')
    ) {
      issues.push('"projection.include" must be an array of field paths.');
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
      !obj.exclude.every(x => typeof x === 'string')
    ) {
      issues.push('"projection.exclude" must be an array of field paths.');
    } else {
      exclude = [...(obj.exclude as readonly string[])];
    }
  }
  if (issues.length > 0) return { ok: false, issues };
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
): {
  readonly hints: readonly string[];
  readonly allowedOperators?: Readonly<Record<string, readonly string[]>>;
  readonly sampleFilterableFields?: readonly string[];
} {
  const allowedOperators: Record<string, readonly string[]> = {};
  const hints: string[] = [];
  const filterableAll = descriptor.fields
    .filter(f => isAccessibleField(f) && f.filter.operators.length > 0)
    .map(f => f.path);

  const inspect = (node: unknown, scope?: string): void => {
    if (!isPlainObject(node)) return;
    const op = node.op;
    if (typeof op !== 'string') return;
    if (LOGICAL_OPS.has(op)) {
      if (!Array.isArray(node.operands) || node.operands.length === 0) {
        hints.push(
          'children' in node
            ? `wow_query/wow_aggregate logical filters use "operands" (not view_query's "children"), e.g. { "op": "${op}", "operands": [{ "op": "eq", "field": "state.status", "value": "PAID" }] }.`
            : `Logical filter "${op}" requires a non-empty "operands" array: { "op": "${op}", "operands": [{ "op": "eq", "field": "state.status", "value": "PAID" }] }.`,
        );
        return;
      }
      for (const child of node.operands) inspect(child, scope);
      return;
    }
    if (op === FilterOperator.ELEMENT_MATCH) {
      const hasElemField =
        typeof node.field === 'string' && node.field.trim() !== '';
      const sampleElemField = hasElemField
        ? (node.field as string)
        : (descriptor.elements.find(e => e.filter)?.path ?? '<arrayField>');
      if (!hasElemField) {
        hints.push(
          `Use { "op": "element-match", "field": "${sampleElemField}", "predicate": { "op": "eq", "field": "<relativeField>", "value": ... } }.`,
        );
        return;
      }
      const elem = descriptor.elements.find(e => e.path === node.field);
      if (elem && !elem.filter) {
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
      if (
        !isPlainObject(node.predicate) ||
        typeof node.predicate.op !== 'string' ||
        node.predicate.op.trim() === ''
      ) {
        hints.push(
          `Use { "op": "element-match", "field": "${sampleElemField}", "predicate": { "op": "eq", "field": "<relativeField>", "value": ... } }.`,
        );
        return;
      }
      inspect(node.predicate, node.field as string);
      return;
    }
    if (
      LIST_VALUE_OPS.has(op) &&
      (!Array.isArray(node.values) || node.values.length === 0)
    ) {
      const f =
        typeof node.field === 'string' && node.field.trim() !== ''
          ? node.field
          : (filterableAll[0] ?? 'state.status');
      hints.push(
        `Use "values": [...] (non-empty array) instead of "value" for "${op}": { "op": "${op}", "field": "${f}", "values": ["A", "B"] }.`,
      );
    }
    if (
      op === FilterOperator.BETWEEN &&
      (node.lowerBound === undefined ||
        node.lowerBound === null ||
        node.upperBound === undefined ||
        node.upperBound === null ||
        'value' in node)
    ) {
      const f =
        typeof node.field === 'string' && node.field.trim() !== ''
          ? node.field
          : (filterableAll[0] ?? 'state.amount');
      hints.push(
        `Use "lowerBound" and "upperBound" (not "value") with "between": { "op": "between", "field": "${f}", "lowerBound": 0, "upperBound": 100 }.`,
      );
    }
    if (op === FilterOperator.BEFORE_TODAY && !isValidLocalTime(node.time)) {
      const f =
        typeof node.field === 'string' && node.field.trim() !== ''
          ? node.field
          : (filterableAll[0] ?? 'firstEventTime');
      hints.push(
        `Use { "op": "before-today", "field": "${f}", "time": "00:00" } (24-hour HH:mm or HH:mm:ss), or use { "op": "before-now", "field": "${f}" } for anything before the current instant.`,
      );
    }
    if (DAYS_OPS.has(op) && !isValidDays(node.days)) {
      const f =
        typeof node.field === 'string' && node.field.trim() !== ''
          ? node.field
          : (filterableAll[0] ?? 'firstEventTime');
      hints.push(
        `Use { "op": "${op}", "field": "${f}", "days": 7 } with a positive number of days.`,
      );
    }
    if (typeof node.field === 'string' && node.field !== '') {
      const desc = lookup.resolve(node.field, scope);
      if (desc && desc.filter.operators.length > 0) {
        if (!desc.filter.operators.includes(op)) {
          allowedOperators[node.field] = desc.filter.operators.slice(0, 20);
          hints.push(
            `Use an allowed operator for "${node.field}": ${formatAllowedOperators(desc.filter.operators)}.`,
          );
        }
      } else if (desc && desc.filter.operators.length === 0) {
        const closest = suggestClosestNames(node.field, filterableAll);
        if (closest.length > 0) {
          hints.push(
            `Pick a filterable field instead of "${node.field}". Sample filterable fields: ${closest.join(', ')}.`,
          );
        }
      }
    }
  };

  inspect(raw);
  const sample = filterableAll.slice(0, 10);
  if (hints.length === 0) {
    hints.push(
      sample.length > 0
        ? `Check filter shape ({ op, field, value } or { op: "and"|"or", operands: [...] }). Sample filterable fields: ${sample.join(', ')}.`
        : 'Call catalog_discover(action: "model_descriptor") to inspect supported filter operators and fields.',
    );
  }
  return {
    hints: [...new Set(hints)],
    ...(Object.keys(allowedOperators).length > 0 ? { allowedOperators } : {}),
    ...(sample.length > 0 ? { sampleFilterableFields: sample } : {}),
  };
}
