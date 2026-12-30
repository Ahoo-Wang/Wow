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
  type DeletionState,
  type FieldDescriptor,
  type FieldSort,
  filter as filterBuilders,
  type FilterExpression,
  FilterOperator,
  type QueryModelDescriptor,
  type SortDirection,
} from '@ahoo-wang/wow-client/dsl';
import type { FieldLookup } from '@ahoo-wang/wow-client/spi';
import {
  collectExpressionFields,
  isConfidentialSensitivity,
  isNonBlankString,
  isPlainObject,
  isScopedMasked,
  isSensitiveField,
  isSensitiveFieldPath,
  isSensitivityAggregationFilterable,
  isSensitivityComparable,
  resolveFieldForProtection,
} from './fieldLookup.js';

export {
  checkAggregatableField,
  collectExpressionFields,
  isArrayField,
  isPlainObject,
  supportsMissingKey,
} from './fieldLookup.js';
export type { FieldLookup } from '@ahoo-wang/wow-client/spi';

/** The operators over other filters, their `operands`. */
export const LOGICAL_OPS: ReadonlySet<unknown> = new Set([
  FilterOperator.AND,
  FilterOperator.OR,
  FilterOperator.NOR,
]);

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

function checkFilterableField(
  fieldPath: string,
  lookup: FieldLookup,
  scope: string | undefined,
  issues: string[],
  mode: 'filter' | 'search' = 'filter',
  aggregation = false,
): void {
  const asked = mode === 'search' ? 'searched' : 'filtered';
  if (isScopedMasked(lookup, fieldPath, scope)) {
    issues.push(
      `Field "${fieldPath}" is masked by access policy and cannot be ${asked}.`,
    );
    return;
  }
  const desc = resolveFieldForProtection(lookup, fieldPath, scope);
  const admitted = aggregation
    ? isSensitivityAggregationFilterable(desc?.sensitivity)
    : isSensitivityComparable(desc?.sensitivity);
  if (!admitted) {
    issues.push(
      `Field "${fieldPath}" is protected (${desc!.sensitivity!.level}) and cannot be ${asked}.`,
    );
    return;
  }
  if (isSensitiveField(desc, fieldPath, scope, lookup)) {
    issues.push(`Field "${fieldPath}" is sensitive and cannot be ${asked}.`);
    return;
  }
  if (mode === 'filter' && desc?.filter.operators.length === 0) {
    issues.push(`Field "${fieldPath}" does not support filtering.`);
  }
}

/**
 * Minimal client-side filter preflight: verifies JSON container shapes,
 * enforces the descriptor's `maxFilterNodes` safety cap, and blocks masked,
 * sensitive-named, confidential, non-comparable, and non-filterable fields
 * before sending over the wire. All semantic operator, type, calendar, and
 * capability validation is delegated to the authoritative Wow server
 * (RFC 9457 `ProblemDetails`).
 */
export function validateFilterExpression(
  raw: unknown,
  descriptor: QueryModelDescriptor,
  lookup: FieldLookup,
  initialScope?: string,
  options?: { readonly aggregation?: boolean },
): string[] {
  const aggregation = options?.aggregation === true;
  const issues: string[] = [];
  const maxNodes = descriptor.limits.maxFilterNodes;
  let nodeCount = 0;

  function visit(node: unknown, scope: string | undefined): void {
    nodeCount += 1;
    if (maxNodes !== null && nodeCount > maxNodes) {
      if (nodeCount === maxNodes + 1) {
        issues.push(
          `Filter exceeds descriptor maxFilterNodes limit (${maxNodes}).`,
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
    if (op === 'not') {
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
      checkFilterableField(
        node.field,
        lookup,
        scope,
        issues,
        'filter',
        aggregation,
      );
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
      if (node.fields !== undefined && !Array.isArray(node.fields)) {
        issues.push('Filter "search" "fields" must be an array of strings.');
        return;
      }
      const named = Array.isArray(node.fields)
        ? node.fields.filter(
            (f): f is string => typeof f === 'string' && f.trim() !== '',
          )
        : [];
      if (named.length === 0) {
        // Model-wide search covers every field indexed on the store, so any
        // non-comparable, sensitive-named or masked field in the descriptor
        // rules it out.
        const allows = aggregation
          ? isSensitivityAggregationFilterable
          : isSensitivityComparable;
        const hasIncomparable =
          descriptor.fields.some(
            entry =>
              !allows(entry.sensitivity) || isSensitiveFieldPath(entry.path),
          ) ||
          (descriptor.dynamic ?? []).some(
            entry =>
              !allows(entry.sensitivity) || isSensitiveFieldPath(entry.pattern),
          ) ||
          (descriptor.access?.maskedColumns?.length ?? 0) > 0;
        if (hasIncomparable) {
          issues.push(
            'Model-wide search is unavailable because the model contains protected or masked fields; name searchable fields explicitly.',
          );
        }
        return;
      }
      for (const f of named) {
        checkFilterableField(f, lookup, scope, issues, 'search', aggregation);
      }
      return;
    }
    if (op === FilterOperator.EXPRESSION) {
      const exprFields: string[] = [];
      collectExpressionFields(node.expression, exprFields);
      for (const f of exprFields) {
        checkFilterableField(f, lookup, scope, issues, 'filter', aggregation);
      }
      return;
    }
    if (typeof node.field === 'string' && node.field.trim() !== '') {
      checkFilterableField(
        node.field,
        lookup,
        scope,
        issues,
        'filter',
        aggregation,
      );
    }
  }

  visit(raw, initialScope);
  return issues;
}

/**
 * Descriptor-level sort preflight: enforces `maxSortFields`, non-blank field
 * names, and blocks masked/confidential/non-comparable fields after schema
 * validation.
 */
export function validateSortList(
  raw: unknown,
  descriptor: QueryModelDescriptor,
  lookup: FieldLookup,
):
  | { readonly ok: true; readonly sort: readonly FieldSort[] | undefined }
  | { readonly ok: false; readonly issues: readonly string[] } {
  if (raw === undefined) return { ok: true, sort: undefined };
  const list = raw as readonly { field: string; direction: SortDirection }[];
  const issues: string[] = [];
  if (list.length > descriptor.limits.maxSortFields) {
    issues.push(
      `Sort exceeds descriptor maxSortFields limit (${descriptor.limits.maxSortFields}).`,
    );
  }
  const parsed: FieldSort[] = [];
  for (const { field, direction } of list) {
    if (!isNonBlankString(field)) {
      issues.push('Sort entry is missing a non-empty string "field".');
      continue;
    }
    if (lookup.isMasked(field)) {
      issues.push(
        `Field "${field}" is masked by access policy and cannot be sorted.`,
      );
      continue;
    }
    const fieldDesc = resolveFieldForProtection(lookup, field);
    if (
      fieldDesc !== undefined &&
      !isSensitivityComparable(fieldDesc.sensitivity)
    ) {
      issues.push(
        `Field "${field}" is protected (${fieldDesc.sensitivity!.level}) and cannot be sorted.`,
      );
      continue;
    }
    if (isSensitiveField(fieldDesc, field, undefined, lookup)) {
      issues.push(`Field "${field}" is sensitive and cannot be sorted.`);
      continue;
    }
    parsed.push({ field, direction });
  }
  return issues.length > 0 ? { ok: false, issues } : { ok: true, sort: parsed };
}

/**
 * Validates non-blank field names and strips confidential/masked fields from
 * `projection.include` after schema validation, rejecting empty-after-strip
 * projections.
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
  const input = raw as {
    readonly include?: readonly string[];
    readonly exclude?: readonly string[];
  };
  const issues: string[] = [];
  let include: string[] | undefined;
  let exclude: string[] | undefined;

  if (input.include !== undefined) {
    if (!input.include.every(x => isNonBlankString(x))) {
      issues.push(
        '"projection.include" must be an array of non-empty field paths.',
      );
    } else {
      include = [];
      let strippedConfidential = false;
      for (const path of input.include) {
        const desc = lookup.fieldAt(path);
        if (
          lookup.isMasked(path) ||
          isSensitiveField(desc, path, undefined, lookup) ||
          isConfidentialSensitivity(desc?.sensitivity)
        ) {
          strippedConfidential = true;
          continue;
        }
        include.push(path);
      }
      if (strippedConfidential && include.length === 0) {
        issues.push(
          '"projection.include" has no remaining non-confidential fields after stripping confidential fields.',
        );
      }
    }
  }
  if (input.exclude !== undefined) {
    if (!input.exclude.every(x => isNonBlankString(x))) {
      issues.push(
        '"projection.exclude" must be an array of non-empty field paths.',
      );
    } else {
      exclude = [...input.exclude];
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
    isSensitivityComparable(field.sensitivity) &&
    !isSensitiveFieldPath(field.path)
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
      f =>
        !isConfidentialSensitivity(f.sensitivity) &&
        !isSensitiveFieldPath(f.path) &&
        f.project,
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
