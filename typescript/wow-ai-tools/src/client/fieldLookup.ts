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
  type DynamicFieldDescriptor,
  type FieldAggregateDescriptor,
  type FieldDescriptor,
  type QueryModelDescriptor,
  QueryValueKind,
  QueryValueTypes,
  type SensitivityDescriptor,
  SensitivityLevel,
  sensitivityLevelOf,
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

const KEY_SEGMENT = '{key}';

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
    sensitivityLevelOf(sensitivity.level) === SensitivityLevel.CONFIDENTIAL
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
    sensitivityLevelOf(sensitivity.level) !== SensitivityLevel.CONFIDENTIAL
  );
}

/**
 * Whether `sensitivity` admits aggregation (grouping, metrics, metric
 * filters): refused unless `aggregatable === true` and the fail-closed level
 * is not `confidential`.
 */
export function isSensitivityAggregatable(
  sensitivity: SensitivityDescriptor | undefined,
): boolean {
  if (sensitivity === undefined) return true;
  return (
    sensitivity.aggregatable === true &&
    sensitivityLevelOf(sensitivity.level) !== SensitivityLevel.CONFIDENTIAL
  );
}

function matchAliasPrefix(
  field: string,
  aliases: ReadonlyMap<string, string>,
  used: ReadonlySet<string> | undefined,
): { readonly key: string; readonly next: string } | undefined {
  if (!used?.has(field)) {
    const direct = aliases.get(field);
    if (direct !== undefined) return { key: field, next: direct };
  }
  let end = field.lastIndexOf('.');
  while (end > 0) {
    const prefix = field.slice(0, end);
    if (!used?.has(prefix)) {
      const target = aliases.get(prefix);
      if (target !== undefined) {
        return { key: prefix, next: `${target}${field.slice(end)}` };
      }
    }
    end = field.lastIndexOf('.', end - 1);
  }
  return undefined;
}

function canonicalizePath(
  path: string,
  aliases: ReadonlyMap<string, string>,
): string {
  if (aliases.size === 0) return path;
  let current = path;
  let used: Set<string> | undefined;
  for (;;) {
    const matched = matchAliasPrefix(current, aliases, used);
    if (!matched) return current;
    used ??= new Set();
    used.add(matched.key);
    current = matched.next;
  }
}

function matchesDynamicPattern(
  pattern: string,
  path: string,
  excluded: readonly (readonly string[])[] | undefined,
): boolean {
  const want = pattern.split('.');
  const have = path.split('.');
  if (want.length !== have.length) return false;
  let slot = 0;
  for (let i = 0; i < want.length; i += 1) {
    if (want[i] === KEY_SEGMENT) {
      const slotExcluded = excluded?.[slot];
      slot += 1;
      if (slotExcluded?.includes(have[i])) return false;
    } else if (want[i] !== have[i]) {
      return false;
    }
  }
  return true;
}

function toDynamicFieldDescriptor(
  path: string,
  matched: readonly DynamicFieldDescriptor[],
): FieldDescriptor {
  const first = matched[0];
  if (matched.length === 1) {
    return {
      path,
      types: first.types,
      kind: first.kind,
      nullable: first.nullable,
      ...(first.semantic ? { semantic: first.semantic } : {}),
      project: true,
      filter: first.filter,
      sort: first.sort,
      ...(first.aggregate ? { aggregate: first.aggregate } : {}),
      aliases: [],
    };
  }
  const rest = matched.slice(1);
  const firstSem = first.semantic ? JSON.stringify(first.semantic) : '';
  const semantic =
    firstSem &&
    rest.every(e => e.semantic && JSON.stringify(e.semantic) === firstSem)
      ? first.semantic
      : undefined;
  const agg0 = first.aggregate;
  const aggregate: FieldAggregateDescriptor | undefined =
    agg0 && rest.every(e => e.aggregate)
      ? {
          groups: agg0.groups.filter(g =>
            rest.every(e => e.aggregate!.groups.includes(g)),
          ),
          functions: agg0.functions.filter(f =>
            rest.every(e => e.aggregate!.functions.includes(f)),
          ),
          missingKey: matched.every(e => e.aggregate!.missingKey),
          distinctCount: matched.every(e => e.aggregate!.distinctCount),
          percentile: matched.every(e => e.aggregate!.percentile),
          any: matched.every(e => e.aggregate!.any),
          firstLast: matched.every(e => e.aggregate!.firstLast),
          expressionInput: matched.every(e => e.aggregate!.expressionInput),
          inMetricFilter: matched.every(e => e.aggregate!.inMetricFilter),
        }
      : undefined;
  return {
    path,
    types: [...new Set(matched.flatMap(e => e.types))],
    kind: rest.every(e => e.kind === first.kind)
      ? first.kind
      : QueryValueKind.UNKNOWN,
    nullable: matched.some(e => e.nullable),
    ...(semantic ? { semantic } : {}),
    project: true,
    filter: {
      operators: [...new Set(matched.flatMap(e => e.filter.operators))],
    },
    sort: {
      paged: matched.every(e => e.sort.paged),
      cursor: matched.every(e => e.sort.cursor),
    },
    ...(aggregate ? { aggregate } : {}),
    aliases: [],
  };
}

function hasPathOrAncestor(path: string, set: ReadonlySet<string>): boolean {
  if (set.has(path)) return true;
  let end = path.lastIndexOf('.');
  while (end > 0) {
    if (set.has(path.slice(0, end))) return true;
    end = path.lastIndexOf('.', end - 1);
  }
  return false;
}

/**
 * Builds a field lookup table resolving canonical paths, direct and enclosing
 * prefix aliases, dynamic `{key}` patterns (respecting `excludedKeys`), and
 * masked columns (including ancestor paths).
 */
export function buildFieldLookup(
  descriptor: QueryModelDescriptor,
): FieldLookup {
  const byPath = new Map<string, FieldDescriptor>();
  const aliases = new Map<string, string>();
  const dynamic = descriptor.dynamic ?? [];
  const masked = new Set<string>(descriptor.access?.maskedColumns ?? []);

  for (const field of descriptor.fields) {
    byPath.set(field.path, field);
    for (const alias of field.aliases) {
      byPath.set(alias, field);
      aliases.set(alias, field.path);
    }
  }
  for (const col of descriptor.access?.maskedColumns ?? []) {
    const canonical = canonicalizePath(col, aliases);
    if (canonical !== col) masked.add(canonical);
  }
  for (const field of descriptor.fields) {
    if (
      hasPathOrAncestor(field.path, masked) ||
      field.aliases.some(alias => hasPathOrAncestor(alias, masked))
    ) {
      masked.add(field.path);
      for (const alias of field.aliases) {
        masked.add(alias);
      }
    }
  }

  const ancestorSensitivity = (
    canonical: string,
  ): SensitivityDescriptor | undefined => {
    let end = canonical.lastIndexOf('.');
    while (end > 0) {
      const ancestor = byPath.get(canonical.slice(0, end));
      if (ancestor?.sensitivity !== undefined) return ancestor.sensitivity;
      end = canonical.lastIndexOf('.', end - 1);
    }
    return undefined;
  };

  const resolveDynamic = (canonical: string): FieldDescriptor | undefined => {
    if (dynamic.length === 0) return undefined;
    const matched = dynamic.filter(entry =>
      matchesDynamicPattern(entry.pattern, canonical, entry.excludedKeys),
    );
    if (matched.length === 0) return undefined;
    const desc = toDynamicFieldDescriptor(canonical, matched);
    const inherited = ancestorSensitivity(canonical);
    return inherited === undefined ? desc : { ...desc, sensitivity: inherited };
  };

  const resolveCandidate = (candidate: string): FieldDescriptor | undefined => {
    const direct = byPath.get(candidate);
    if (direct !== undefined) return direct;
    const canonical = canonicalizePath(candidate, aliases);
    if (canonical !== candidate) {
      const aliased = byPath.get(canonical);
      if (aliased !== undefined) return aliased;
    }
    return resolveDynamic(canonical);
  };

  const isCandidateMasked = (candidate: string): boolean => {
    if (hasPathOrAncestor(candidate, masked)) return true;
    const canonical = canonicalizePath(candidate, aliases);
    return canonical !== candidate && hasPathOrAncestor(canonical, masked);
  };

  return {
    resolve(path: string, scope?: string): FieldDescriptor | undefined {
      if (scope !== undefined) {
        const scoped = resolveCandidate(`${scope}.${path}`);
        if (scoped !== undefined) return scoped;
      }
      return resolveCandidate(path);
    },
    isMasked(path: string, scope?: string): boolean {
      if (scope !== undefined && isCandidateMasked(`${scope}.${path}`)) {
        return true;
      }
      return isCandidateMasked(path);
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
  if (!isSensitivityAggregatable(desc.sensitivity)) {
    return `Field "${path}" is protected (${desc.sensitivity!.level}) and cannot be aggregated.`;
  }
  return undefined;
}

/** Validates a JSON value is a plain object (non-null, non-array). */
export function isPlainObject(value: unknown): value is ToolJsonObject {
  return isCorePlainObject(value);
}
