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
  type FieldDescriptor,
  type QueryModelDescriptor,
  QueryValueKind,
  QueryValueTypes,
  SensitivityLevel,
} from '@ahoo-wang/wow-client/dsl';
import type { ToolJsonObject } from '../core/contract.js';
import { isPlainObject as isCorePlainObject } from '../core/textUtils.js';

/** Checks whether a value is a non-empty, non-whitespace string. */
export function isNonBlankString(value: unknown): value is string {
  return typeof value === 'string' && value.trim().length > 0;
}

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
  return isCorePlainObject(value);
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
  if (!isNonBlankString(context)) {
    return { ok: false, message: 'target.context must be a non-empty string.' };
  }
  if (!isNonBlankString(name)) {
    return { ok: false, message: 'target.name must be a non-empty string.' };
  }
  return { ok: true, target: { kind, context, name } };
}
