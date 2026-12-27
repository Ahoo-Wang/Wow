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
  QueryValueKind,
  QueryValueTypes,
  type SensitivityDescriptor,
  SensitivityLevel,
  sensitivityLevelOf,
} from '@ahoo-wang/wow-client/dsl';
import type { FieldLookup, ModelField } from '@ahoo-wang/wow-client/spi';
import type { ToolJsonObject } from '../core/contract.js';
import { isSensitiveKey } from '../core/sensitiveKey.js';
import { isPlainObject as isCorePlainObject } from '../core/textUtils.js';

/** Checks whether a value is a non-empty, non-whitespace string. */
export function isNonBlankString(value: unknown): value is string {
  return typeof value === 'string' && value.trim().length > 0;
}

/**
 * Qualifies a field `path` written inside element `scope` into its full logical
 * path (matching Kotlin `absoluteLogicalField` in `QuerySchemaBindings.kt`,
 * which always prepends `scope`).
 */
export function scopedFieldPath(path: string, scope?: string): string {
  return scope === undefined ? path : `${scope}.${path}`;
}

/**
 * Resolves `path` in exact element `scope` (`undefined` for root) without
 * falling back to root fields when `scope` is supplied. Checks the appended
 * path first (matching server `absoluteLogicalField` when an element member
 * shares its parent array's name), then falls back to `path` as written only
 * when `path` is already prefixed by `scope + '.'`.
 */
export function resolveScopedField(
  lookup: FieldLookup,
  path: string,
  scope?: string,
): ModelField | undefined {
  const appended = scopedFieldPath(path, scope);
  const direct = lookup.resolve(appended, scope);
  if (direct !== undefined) return direct;
  if (scope !== undefined && path.startsWith(`${scope}.`)) {
    return lookup.resolve(path, scope);
  }
  return undefined;
}

/**
 * Resolves `path` in exact element `scope`, falling back to any-scope
 * `lookup.fieldAt(...)` strictly for sensitivity / protection checks so
 * addressing a protected element field at root (`state.items.card` with
 * `scope = undefined`) is still refused preflight without ever falling back
 * from an element scope to a root field. Checks the appended path first, then
 * `path` as written when `path` is already prefixed by `scope + '.'`.
 */
export function resolveFieldForProtection(
  lookup: FieldLookup,
  path: string,
  scope?: string,
): ModelField | undefined {
  const appended = scopedFieldPath(path, scope);
  const hit = lookup.resolve(appended, scope) ?? lookup.fieldAt(appended);
  if (hit !== undefined) return hit;
  if (scope !== undefined && path.startsWith(`${scope}.`)) {
    return lookup.resolve(path, scope) ?? lookup.fieldAt(path);
  }
  return undefined;
}

/**
 * Whether `path` in `scope` (or an enclosing ancestor) is masked by
 * `access.maskedColumns`. Checks the appended path first, then `path` as
 * written when `path` is already prefixed by `scope + '.'`.
 */
export function isScopedMasked(
  lookup: FieldLookup,
  path: string,
  scope?: string,
): boolean {
  if (lookup.isMasked(scopedFieldPath(path, scope))) return true;
  return (
    scope !== undefined && path.startsWith(`${scope}.`) && lookup.isMasked(path)
  );
}

/**
 * Whether `path` in `scope`, or a field or scope enclosing it, is named like a
 * credential (`isSensitiveKey`). Its values are redacted wherever they are
 * returned, so nothing may be asked by them either: a condition, an order or a
 * group on one would tell what the redaction keeps back.
 */
export function isSensitiveFieldPath(path: string, scope?: string): boolean {
  return scopedFieldPath(path, scope)
    .split('.')
    .some(segment => isSensitiveKey(segment));
}

/**
 * {@link isSensitiveFieldPath} of `path` as it is asked for, of the field it
 * stands for (`field`), or of any enclosing prefix that resolves through an
 * alias to a sensitive-named field (for example an undeclared child under an
 * aliased sensitive object).
 */
export function isSensitiveField(
  field: Pick<ModelField, 'path'> | undefined,
  path: string,
  scope?: string,
  lookup?: FieldLookup,
): boolean {
  if (
    isSensitiveFieldPath(path, scope) ||
    (field !== undefined && isSensitiveFieldPath(field.path))
  ) {
    return true;
  }
  if (!lookup) return false;
  const candidates =
    scope !== undefined && path.startsWith(`${scope}.`)
      ? [scopedFieldPath(path, scope), path]
      : [scopedFieldPath(path, scope)];
  for (const candidate of candidates) {
    let end = candidate.lastIndexOf('.');
    while (end > 0) {
      const prefix = candidate.slice(0, end);
      const ancestor = lookup.fieldAt(prefix);
      if (ancestor !== undefined && isSensitiveFieldPath(ancestor.path)) {
        return true;
      }
      end = candidate.lastIndexOf('.', end - 1);
    }
  }
  return false;
}

/**
 * Whether `sensitivity` is confidential under the fail-closed rule: any
 * sensitivity level other than `'display'` (a sensitivity level a reader does
 * not know is read as `confidential`).
 */
export function isConfidentialSensitivity(
  sensitivity: SensitivityDescriptor | undefined,
): boolean {
  return (
    sensitivity !== undefined &&
    sensitivityLevelOf(sensitivity.level) !== SensitivityLevel.DISPLAY
  );
}

/**
 * Whether `sensitivity` admits raw-value comparison (filtering, searching,
 * sorting): refused unless `comparable === true` and the fail-closed level is
 * not `confidential`.
 */
export function isSensitivityComparable(
  sensitivity: SensitivityDescriptor | undefined,
): boolean {
  if (sensitivity === undefined) return true;
  return (
    sensitivity.comparable === true &&
    sensitivityLevelOf(sensitivity.level) === SensitivityLevel.DISPLAY
  );
}

/**
 * Whether `sensitivity` admits raw-value comparison inside an aggregation
 * filter (root, element, or metric filter): refused unless the fail-closed
 * level is `'display'`, `comparable === true`, and either
 * `aggregationFilterable === true` or `aggregatable === true` (absent
 * `aggregationFilterable` counts as `false`).
 */
export function isSensitivityAggregationFilterable(
  sensitivity: SensitivityDescriptor | undefined,
): boolean {
  if (sensitivity === undefined) return true;
  return (
    sensitivityLevelOf(sensitivity.level) === SensitivityLevel.DISPLAY &&
    sensitivity.comparable === true &&
    (sensitivity.aggregationFilterable === true ||
      sensitivity.aggregatable === true)
  );
}

/**
 * Whether `sensitivity` admits aggregation (grouping, metrics, orderBy):
 * refused unless `aggregatable === true` and the fail-closed level is not
 * `confidential`.
 */
export function isSensitivityAggregatable(
  sensitivity: SensitivityDescriptor | undefined,
): boolean {
  if (sensitivity === undefined) return true;
  return (
    sensitivity.aggregatable === true &&
    sensitivityLevelOf(sensitivity.level) === SensitivityLevel.DISPLAY
  );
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
  field: Pick<ModelField, 'path' | 'kind' | 'aggregate'>,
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
  field: Pick<ModelField, 'path' | 'kind' | 'types' | 'aggregate'>,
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

/** Checks whether a descriptor field can be safely referenced in aggregations. */
export function checkAggregatableField(
  path: string,
  lookup: FieldLookup,
  scope?: string,
): string | undefined {
  if (isScopedMasked(lookup, path, scope)) {
    return `Field "${path}" is masked by access policy and cannot be aggregated.`;
  }
  const desc = resolveFieldForProtection(lookup, path, scope);
  if (desc && !isSensitivityAggregatable(desc.sensitivity)) {
    return `Field "${path}" is protected (${desc.sensitivity!.level}) and cannot be aggregated.`;
  }
  if (isSensitiveField(desc, path, scope, lookup)) {
    return `Field "${path}" is sensitive and cannot be aggregated.`;
  }
  return undefined;
}

/** Validates a JSON value is a plain object (non-null, non-array). */
export function isPlainObject(value: unknown): value is ToolJsonObject {
  return isCorePlainObject(value);
}
