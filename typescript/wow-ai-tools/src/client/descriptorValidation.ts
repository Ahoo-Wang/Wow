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
  DeletionState,
  type FieldDescriptor,
  type FieldSort,
  filter as filterBuilders,
  type FilterExpression,
  FilterOperator,
  type QueryModelDescriptor,
  SensitivityLevel,
  type SortDirection,
} from '@ahoo-wang/wow-client/dsl';
import {
  collectExpressionFields,
  type FieldLookup,
  isNonBlankString,
  isPlainObject,
} from './fieldLookup.js';

export {
  buildFieldLookup,
  checkAggregatableField,
  collectExpressionFields,
  isArrayField,
  isPlainObject,
  parseModelTarget,
  supportsMissingKey,
  type FieldLookup,
} from './fieldLookup.js';

const LOGICAL_OPS: ReadonlySet<string> = new Set([
  FilterOperator.AND,
  FilterOperator.OR,
  FilterOperator.NOR,
]);

const VALID_DELETION_STATES: ReadonlySet<string> = new Set(
  Object.values(DeletionState),
);

const VALID_SORT_DIRECTIONS: ReadonlySet<string> = new Set(['asc', 'desc']);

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

/** Scope context controlling nested filter walks. */
export type FilterScopeKind =
  'element-match' | 'aggregation-element' | 'metric-filter';

function checkFilterableField(
  fieldPath: string,
  lookup: FieldLookup,
  scope: string | undefined,
  issues: string[],
  mode: 'filter' | 'search' = 'filter',
): void {
  if (lookup.isMasked(fieldPath, scope)) {
    issues.push(
      `Field "${fieldPath}" is masked by access policy and cannot be ${mode === 'search' ? 'searched' : 'filtered'}.`,
    );
    return;
  }
  const desc = lookup.resolve(fieldPath, scope);
  if (!desc) return;
  if (mode === 'search') {
    if (
      desc.sensitivity?.level === SensitivityLevel.CONFIDENTIAL ||
      desc.sensitivity?.comparable === false
    ) {
      issues.push(
        `Field "${fieldPath}" is protected (${desc.sensitivity.level}) and cannot be searched.`,
      );
    }
    return;
  }
  if (
    desc.sensitivity?.level === SensitivityLevel.CONFIDENTIAL ||
    desc.sensitivity?.comparable === false
  ) {
    issues.push(
      `Field "${fieldPath}" is protected (${desc.sensitivity.level}) and cannot be filtered.`,
    );
    return;
  }
  if (desc.filter.operators.length === 0) {
    issues.push(`Field "${fieldPath}" does not support filtering.`);
  }
}

/**
 * Minimal client-side filter preflight: verifies JSON container shapes,
 * enforces the descriptor's `maxFilterNodes` safety cap, and blocks masked,
 * confidential, non-comparable, and non-filterable fields before sending over
 * the wire. All semantic operator, type, calendar, and capability validation
 * is delegated to the authoritative Wow server (RFC 9457 `ProblemDetails`).
 */
export function validateFilterExpression(
  raw: unknown,
  descriptor: QueryModelDescriptor,
  lookup: FieldLookup,
  initialScope?: string,
  _scopeKind?: FilterScopeKind,
): string[] {
  const issues: string[] = [];
  let nodeCount = 0;

  function visit(node: unknown, scope: string | undefined): void {
    nodeCount += 1;
    if (nodeCount > descriptor.limits.maxFilterNodes) {
      if (nodeCount === descriptor.limits.maxFilterNodes + 1) {
        issues.push(
          `Filter exceeds descriptor maxFilterNodes limit (${descriptor.limits.maxFilterNodes}).`,
        );
      }
      return;
    }
    if (!isPlainObject(node)) {
      issues.push('Filter node must be a JSON object with an "op" property.');
      return;
    }
    const op = node.op;
    if (!isNonBlankString(op)) {
      issues.push('Filter node is missing a non-empty string "op" property.');
      return;
    }
    if (LOGICAL_OPS.has(op)) {
      if (!Array.isArray(node.operands) || node.operands.length === 0) {
        issues.push(
          `Logical filter "${op}" requires a non-empty "operands" array of child filters.`,
        );
        return;
      }
      for (const child of node.operands) visit(child, scope);
      return;
    }
    if (op === FilterOperator.NOT) {
      const inner = node.operand ?? node.filter;
      if (!isPlainObject(inner)) {
        issues.push('Filter "not" requires an "operand" filter object.');
        return;
      }
      visit(inner, scope);
      return;
    }
    if (op === FilterOperator.ELEMENT_MATCH) {
      if (!isNonBlankString(node.field)) {
        issues.push(
          'Filter "element-match" requires a non-empty "field" path.',
        );
        return;
      }
      checkFilterableField(node.field, lookup, scope, issues);
      if (!isPlainObject(node.predicate)) {
        issues.push(
          'Filter "element-match" requires a "predicate" filter object.',
        );
        return;
      }
      const nextScope = scope ? `${scope}.${node.field}` : node.field;
      visit(node.predicate, nextScope);
      return;
    }
    if (op === FilterOperator.SEARCH) {
      if (node.fields !== undefined) {
        if (!Array.isArray(node.fields)) {
          issues.push('Filter "search" "fields" must be an array of strings.');
          return;
        }
        for (const f of node.fields) {
          if (typeof f === 'string' && f.trim() !== '') {
            checkFilterableField(f, lookup, scope, issues, 'search');
          }
        }
      }
      return;
    }
    if (op === FilterOperator.EXPRESSION) {
      const exprFields: string[] = [];
      collectExpressionFields(node.expression, exprFields);
      for (const f of exprFields) {
        checkFilterableField(f, lookup, scope, issues);
      }
      return;
    }
    if (typeof node.field === 'string' && node.field.trim() !== '') {
      checkFilterableField(node.field, lookup, scope, issues);
    }
  }

  visit(raw, initialScope);
  return issues;
}

/**
 * Minimal client-side sort preflight: validates JSON shape, `maxSortFields`
 * cap, and blocks masked/confidential/non-comparable fields. Capability checks
 * (paged/cursor sortability, duplicate fields) are handled by the server.
 */
export function validateSortList(
  raw: unknown,
  descriptor: QueryModelDescriptor,
  lookup: FieldLookup,
  _isCursor: boolean,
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
    if (!isPlainObject(item)) {
      issues.push(
        'Each sort entry must be an object with "field" and "direction".',
      );
      continue;
    }
    const field = item.field;
    const direction = item.direction;
    if (!isNonBlankString(field)) {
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
    if (lookup.isMasked(field)) {
      issues.push(
        `Field "${field}" is masked by access policy and cannot be sorted.`,
      );
      continue;
    }
    const fieldDesc = lookup.resolve(field);
    if (
      fieldDesc !== undefined &&
      (fieldDesc.sensitivity?.level === SensitivityLevel.CONFIDENTIAL ||
        fieldDesc.sensitivity?.comparable === false)
    ) {
      issues.push(
        `Field "${field}" is protected (${fieldDesc.sensitivity.level}) and cannot be sorted.`,
      );
      continue;
    }
    parsed.push({ field, direction: direction as SortDirection });
  }
  return issues.length > 0 ? { ok: false, issues } : { ok: true, sort: parsed };
}

/**
 * Validates and sanitizes a projection object against `lookup`, stripping
 * confidential/masked fields from `include` and rejecting empty-after-strip
 * projections. Field projectability (`not-projectable`) is validated by the
 * authoritative server and enriched by `enrichClientError`.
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
    } {
  if (raw === undefined) return { ok: true, projection: undefined };
  if (!isPlainObject(raw)) {
    return { ok: false, issues: ['"projection" must be an object.'] };
  }
  const issues: string[] = [];
  const unknownKeys = Object.keys(raw).filter(
    key => key !== 'include' && key !== 'exclude',
  );
  if (unknownKeys.length > 0) {
    issues.push(
      `Unsupported projection property "${unknownKeys.join('", "')}". Only "include" and "exclude" arrays are allowed.`,
    );
  }
  let include: string[] | undefined;
  let exclude: string[] | undefined;

  if (raw.include !== undefined) {
    if (
      !Array.isArray(raw.include) ||
      !raw.include.every(x => isNonBlankString(x))
    ) {
      issues.push(
        '"projection.include" must be an array of non-empty field paths.',
      );
    } else {
      include = [];
      let strippedConfidential = false;
      for (const path of raw.include as readonly string[]) {
        const desc = lookup.resolve(path);
        if (
          lookup.isMasked(path) ||
          desc?.sensitivity?.level === SensitivityLevel.CONFIDENTIAL
        ) {
          strippedConfidential = true;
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
  if (raw.exclude !== undefined) {
    if (
      !Array.isArray(raw.exclude) ||
      !raw.exclude.every(x => isNonBlankString(x))
    ) {
      issues.push(
        '"projection.exclude" must be an array of non-empty field paths.',
      );
    } else {
      exclude = [...(raw.exclude as readonly string[])];
    }
  }
  if (issues.length > 0) {
    return { ok: false, issues };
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

/** Builds concise remediation hints for a failed filter preflight check. */
export function buildFilterValidationFeedback(
  descriptor: QueryModelDescriptor,
): {
  readonly hints: readonly string[];
  readonly sampleFilterableFields?: readonly string[];
} {
  const sample = sampleFilterableFields(descriptor);
  return {
    hints: [
      sample.length > 0
        ? `Filter failed preflight; use accessible declared fields (${sample.join(', ')}) or inspect catalog_discover(action: "model_descriptor").`
        : 'Filter failed preflight; inspect accessible filterable fields via catalog_discover(action: "model_descriptor").',
    ],
    ...(sample.length > 0 ? { sampleFilterableFields: sample } : {}),
  };
}
