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

const LOGICAL_OPS: ReadonlySet<string> = new Set([
  FilterOperator.AND,
  FilterOperator.OR,
  FilterOperator.NOR,
]);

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
        issues.push(
          `Logical filter "${op}" requires a non-empty "operands" array.`,
        );
        return;
      }
      for (const child of operands) {
        visit(child, scope);
      }
      return;
    }
    if (op === FilterOperator.ELEMENT_MATCH) {
      const field = expr.field;
      if (typeof field !== 'string' || field === '') {
        issues.push('Filter "element-match" requires a string "field".');
        return;
      }
      const elem = descriptor.elements.find(e => e.path === field);
      if (elem && !elem.filter) {
        issues.push(
          `Array field "${field}" does not allow element-match filtering.`,
        );
        return;
      }
      if (expr.predicate !== undefined) {
        visit(expr.predicate, field);
      }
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
    if (typeof expr.field === 'string' && expr.field !== '') {
      const fieldDesc = lookup.resolve(expr.field, scope);
      if (fieldDesc !== undefined) {
        if (
          fieldDesc.sensitivity?.level === SensitivityLevel.CONFIDENTIAL ||
          fieldDesc.sensitivity?.comparable === false
        ) {
          issues.push(
            `Field "${expr.field}" is protected (${fieldDesc.sensitivity.level}) and cannot be filtered.`,
          );
          return;
        }
        if (fieldDesc.filter.operators.length === 0) {
          issues.push(`Field "${expr.field}" does not support filtering.`);
        } else if (!fieldDesc.filter.operators.includes(op)) {
          issues.push(
            `Operator "${op}" is not supported on field "${expr.field}". Allowed operators: ${fieldDesc.filter.operators.join(', ')}.`,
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
