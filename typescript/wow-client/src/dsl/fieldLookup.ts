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

import type { QueryModelDescriptor } from './descriptor.js';
import {
  type DynamicFieldDescriptor,
  type FieldAggregateDescriptor,
  type FieldDescriptor,
  QueryValueKind,
  type SensitivityDescriptor,
  SensitivityLevel,
  sensitivityLevelOf,
} from './fieldDescriptor.js';
import type { QuerySemanticType } from './semanticTypes.js';

const KEY_SEGMENT = '{key}';

/**
 * A resolved field of a {@link QueryModelDescriptor}, whether declared in
 * `fields` or matched by one or more `dynamic` map patterns.
 *
 * @experimental
 */
export interface ModelField extends Omit<FieldDescriptor, 'project'> {
  /** Whether a projection may select it; absent for a dynamic key. */
  readonly project?: boolean;
  /** `true` when resolved from `descriptor.dynamic` rather than `descriptor.fields`. */
  readonly dynamic: boolean;
  /**
   * `true` when `descriptor.access.maskedColumns` masks this path, one of its
   * aliases, or an enclosing ancestor path.
   */
  readonly masked: boolean;
}

/**
 * Indexed field and sensitivity lookup built once from a
 * {@link QueryModelDescriptor}.
 *
 * Resolves canonical paths, direct and chained enclosing-prefix aliases,
 * dynamic `{key}` patterns (respecting per-slot `excludedKeys` and conservative
 * multi-pattern merging with strictest sensitivity), inherited ancestor
 * sensitivity, and `access.maskedColumns` (including masked ancestors).
 *
 * @experimental
 */
export interface FieldLookup {
  /**
   * Resolves a full logical `path` in an exact `scope` (`undefined` for root,
   * or an element array's path). Never falls back to a root field when `scope`
   * is supplied, and never matches a field whose declared `scope` differs from
   * `scope`.
   */
  resolve(path: string, scope?: string): ModelField | undefined;
  /**
   * Resolves a full logical `path` in any scope (root, any element scope, or a
   * dynamic pattern) — intended for response/row redaction where the caller
   * inspects a path without an active element scope.
   */
  fieldAt(path: string): ModelField | undefined;
  /**
   * Whether `path` (canonicalized through aliases, or any enclosing ancestor of
   * it) is masked by `descriptor.access.maskedColumns`.
   */
  isMasked(path: string): boolean;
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

function hasPathOrAncestor(path: string, set: ReadonlySet<string>): boolean {
  if (set.has(path)) return true;
  let end = path.lastIndexOf('.');
  while (end > 0) {
    if (set.has(path.slice(0, end))) return true;
    end = path.lastIndexOf('.', end - 1);
  }
  return false;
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

function normalizeSensitivity(
  sensitivity: SensitivityDescriptor,
): SensitivityDescriptor {
  const level =
    sensitivityLevelOf(sensitivity.level) ?? SensitivityLevel.CONFIDENTIAL;
  const comparable =
    level === SensitivityLevel.DISPLAY && sensitivity.comparable === true;
  const aggregationFilterable =
    comparable && sensitivity.aggregationFilterable === true;
  const aggregatable =
    sensitivity.aggregatable === undefined
      ? undefined
      : level === SensitivityLevel.DISPLAY && sensitivity.aggregatable === true;
  return {
    level,
    comparable,
    aggregationFilterable,
    ...(aggregatable === undefined ? {} : { aggregatable }),
    ...(sensitivity.mask ? { mask: sensitivity.mask } : {}),
  };
}

function mergeSensitivities(
  items: readonly (SensitivityDescriptor | undefined)[],
): SensitivityDescriptor | undefined {
  let acc: SensitivityDescriptor | undefined;
  for (const raw of items) {
    if (raw === undefined) continue;
    const next = normalizeSensitivity(raw);
    if (acc === undefined) {
      acc = next;
      continue;
    }
    const level =
      acc.level === SensitivityLevel.CONFIDENTIAL ||
      next.level === SensitivityLevel.CONFIDENTIAL
        ? SensitivityLevel.CONFIDENTIAL
        : SensitivityLevel.DISPLAY;
    const comparable =
      level === SensitivityLevel.DISPLAY && acc.comparable && next.comparable;
    const aggregationFilterable =
      comparable &&
      acc.aggregationFilterable === true &&
      next.aggregationFilterable === true;
    const aggregatable =
      acc.aggregatable === false || next.aggregatable === false
        ? false
        : level === SensitivityLevel.DISPLAY &&
            acc.aggregatable === true &&
            next.aggregatable === true
          ? true
          : undefined;
    const mask = acc.mask ?? next.mask;
    acc = {
      level,
      comparable,
      aggregationFilterable,
      ...(aggregatable === undefined ? {} : { aggregatable }),
      ...(mask === undefined ? {} : { mask }),
    };
  }
  return acc;
}

function isProtectedSensitivity(
  sensitivity: SensitivityDescriptor | undefined,
): boolean {
  return (
    sensitivity !== undefined &&
    (sensitivity.level !== SensitivityLevel.DISPLAY || !sensitivity.comparable)
  );
}

function toDynamicModelField(
  path: string,
  matched: readonly DynamicFieldDescriptor[],
  inherited: SensitivityDescriptor | undefined,
  masked: boolean,
  scope?: string,
): ModelField {
  const sensitivity = mergeSensitivities([
    ...matched.map(entry => entry.sensitivity),
    inherited,
  ]);
  const blocked = isProtectedSensitivity(sensitivity);
  const first = matched[0];
  if (matched.length === 1) {
    return {
      path,
      types: first.types,
      kind: first.kind,
      nullable: first.nullable,
      ...(first.semantic ? { semantic: first.semantic } : {}),
      ...(sensitivity ? { sensitivity } : {}),
      filter: blocked ? { operators: [] } : first.filter,
      sort: blocked ? { paged: false, cursor: false } : first.sort,
      ...(blocked || !first.aggregate ? {} : { aggregate: first.aggregate }),
      ...(scope !== undefined ? { scope } : {}),
      aliases: [],
      dynamic: true,
      masked,
    };
  }
  const rest = matched.slice(1);
  const firstSem = first.semantic ? JSON.stringify(first.semantic) : '';
  const semantic: QuerySemanticType | undefined =
    firstSem &&
    rest.every(e => e.semantic && JSON.stringify(e.semantic) === firstSem)
      ? first.semantic
      : undefined;
  const agg0 = first.aggregate;
  const aggregate: FieldAggregateDescriptor | undefined =
    !blocked && agg0 && rest.every(e => e.aggregate)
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
    ...(sensitivity ? { sensitivity } : {}),
    filter: blocked
      ? { operators: [] }
      : {
          operators: [...new Set(matched.flatMap(e => e.filter.operators))],
        },
    sort: blocked
      ? { paged: false, cursor: false }
      : {
          paged: matched.every(e => e.sort.paged),
          cursor: matched.every(e => e.sort.cursor),
        },
    ...(aggregate ? { aggregate } : {}),
    ...(scope !== undefined ? { scope } : {}),
    aliases: [],
    dynamic: true,
    masked,
  };
}

/**
 * Builds a reusable {@link FieldLookup} index for `descriptor`.
 *
 * @experimental
 */
export function fieldLookupOf(descriptor: QueryModelDescriptor): FieldLookup {
  const byPath = new Map<string, FieldDescriptor>();
  const aliases = new Map<string, string>();
  const dynamic = descriptor.dynamic ?? [];
  const masked = new Set<string>(descriptor.access?.maskedColumns ?? []);

  for (const field of descriptor.fields) {
    byPath.set(field.path, field);
    for (const alias of field.aliases ?? []) {
      aliases.set(alias, field.path);
    }
  }
  for (const col of descriptor.access?.maskedColumns ?? []) {
    const canonical = canonicalizePath(col, aliases);
    if (canonical !== col) masked.add(canonical);
  }
  for (const field of descriptor.fields) {
    const fieldAliases = field.aliases ?? [];
    if (
      hasPathOrAncestor(field.path, masked) ||
      fieldAliases.some(alias => hasPathOrAncestor(alias, masked))
    ) {
      masked.add(field.path);
      for (const alias of fieldAliases) {
        masked.add(alias);
      }
    }
  }

  const isMasked = (path: string): boolean => {
    if (hasPathOrAncestor(path, masked)) return true;
    const canonical = canonicalizePath(path, aliases);
    return canonical !== path && hasPathOrAncestor(canonical, masked);
  };

  const toStaticModelField = (field: FieldDescriptor): ModelField => ({
    ...field,
    aliases: field.aliases ?? [],
    dynamic: false,
    masked: isMasked(field.path),
  });

  const ancestorSensitivity = (
    canonical: string,
  ): SensitivityDescriptor | undefined => {
    const found: SensitivityDescriptor[] = [];
    let end = canonical.lastIndexOf('.');
    while (end > 0) {
      const ancestor = byPath.get(canonical.slice(0, end));
      if (ancestor?.sensitivity !== undefined) found.push(ancestor.sensitivity);
      end = canonical.lastIndexOf('.', end - 1);
    }
    return mergeSensitivities(found);
  };

  const resolveStatic = (path: string): FieldDescriptor | undefined => {
    const direct = byPath.get(path);
    if (direct !== undefined) return direct;
    const canonical = canonicalizePath(path, aliases);
    return canonical === path ? undefined : byPath.get(canonical);
  };

  const elementScopes = (descriptor.elements ?? [])
    .map(element => canonicalizePath(element.path, aliases))
    .sort((a, b) => b.length - a.length);

  const scopeOfPattern = (pattern: string): string | undefined => {
    const canonicalPattern = canonicalizePath(pattern, aliases);
    for (const elementScope of elementScopes) {
      if (canonicalPattern.startsWith(`${elementScope}.`)) return elementScope;
    }
    return undefined;
  };

  const dynamicEntries = dynamic.map(entry => ({
    entry,
    scope: scopeOfPattern(entry.pattern),
  }));

  const resolveDynamic = (
    path: string,
    canonical: string,
    exactScope: string | undefined,
    filterByScope: boolean,
  ): ModelField | undefined => {
    if (dynamicEntries.length === 0) return undefined;
    const matched = dynamicEntries.filter(
      item =>
        (!filterByScope || item.scope === exactScope) &&
        matchesDynamicPattern(
          item.entry.pattern,
          canonical,
          item.entry.excludedKeys,
        ),
    );
    if (matched.length === 0) return undefined;
    const firstScope = matched[0].scope;
    const resolvedScope = filterByScope
      ? exactScope
      : matched.every(item => item.scope === firstScope)
        ? firstScope
        : undefined;
    return toDynamicModelField(
      canonical,
      matched.map(item => item.entry),
      ancestorSensitivity(canonical),
      isMasked(path) || isMasked(canonical),
      resolvedScope,
    );
  };

  return {
    resolve(path: string, scope?: string): ModelField | undefined {
      const canonicalScope =
        scope === undefined ? undefined : canonicalizePath(scope, aliases);
      const hit = resolveStatic(path);
      if (hit !== undefined) {
        return hit.scope === canonicalScope
          ? toStaticModelField(hit)
          : undefined;
      }
      return resolveDynamic(
        path,
        canonicalizePath(path, aliases),
        canonicalScope,
        true,
      );
    },
    fieldAt(path: string): ModelField | undefined {
      const hit = resolveStatic(path);
      if (hit !== undefined) return toStaticModelField(hit);
      return resolveDynamic(
        path,
        canonicalizePath(path, aliases),
        undefined,
        false,
      );
    },
    isMasked,
  };
}

const descriptorLookupCache = new WeakMap<QueryModelDescriptor, FieldLookup>();

/**
 * Convenience single-shot wrapper around {@link fieldLookupOf} for resolving
 * one full logical `path` in an exact `scope` (`undefined` for root).
 * Reuses a cached index per `descriptor` reference.
 *
 * @experimental
 */
export function resolveModelField(
  descriptor: QueryModelDescriptor,
  path: string,
  scope?: string,
): ModelField | undefined {
  let lookup = descriptorLookupCache.get(descriptor);
  if (lookup === undefined) {
    lookup = fieldLookupOf(descriptor);
    descriptorLookupCache.set(descriptor, lookup);
  }
  return lookup.resolve(path, scope);
}
