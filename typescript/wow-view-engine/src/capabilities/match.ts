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
  SensitivityLevel,
  sensitivityLevelOf,
  type DynamicFieldDescriptor,
  type EnumValueDescriptor,
  type FieldAggregateDescriptor,
  type FieldDescriptor,
  type FieldSortDescriptor,
  type QueryFieldRole,
  type QueryModelDescriptor,
  type QuerySemanticType,
  type SensitivityDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import { canonicalFieldPath } from '../model/index.js';

/**
 * What a descriptor says about one path a definition names, whether a field
 * of its own (`fields`) or a key under a dynamic pattern (`dynamic`).
 */
export interface DescribedField {
  /** The path the source knows the field by, where it was named by an alias. */
  canonical?: string;
  /** The structural shape of its value (`FieldDescriptor.kind`), when every matched entry agrees. */
  kind?: FieldDescriptor['kind'];
  /**
   * The value types it holds: a field's own, or every type the patterns it
   * falls under hold, since its values are of one of them. Empty where the
   * descriptor names none, as a hand-written descriptor may.
   */
  types: readonly string[];
  /** Every operator the path admits on its own. */
  operators: ReadonlySet<string>;
  sort: FieldSortDescriptor;
  /** Absent when the path cannot be aggregated at all. */
  aggregate?: FieldAggregateDescriptor;
  semantic?: QuerySemanticType;
  /** Whether a projection may select it; absent for a dynamic key. */
  project?: boolean;
  /**
   * `false` for a protected field whose raw value may not be compared: it
   * lists no operators and no paged sort (#3519, `PROTECTED_COMPARISON`).
   */
  comparable?: boolean;
  /**
   * Set when the value is sensitive and cannot be aggregated (`sensitivity`,
   * unless `sensitivity.aggregatable === true`): never grouped or measured.
   */
  sensitive?: true;
  /** Full sensitivity descriptor, when the field declares one. */
  sensitivity?: SensitivityDescriptor;
  /** Explicit exact-number hint carried on `FieldDescriptor.exactNumber`. */
  exactNumber?: boolean;
  /** Logical field group carried on `FieldDescriptor.group`. */
  group?: string;
  /** Plain-language description carried on `FieldDescriptor.description`. */
  description?: string;
  /** System field role carried on `FieldDescriptor.role`. */
  role?: QueryFieldRole;
  /** Set when the field is deprecated: still queryable, better avoided. */
  deprecated?: { message?: string };
  enum?: readonly EnumValueDescriptor[];
}

/** The segment a dynamic pattern writes in place of a map's key. */
const KEY_SEGMENT = '{key}';

/**
 * The descriptor's entry for a path, or `null` when it lists none.
 *
 * A root field (`scope` absent) is a field without a `scope` of the same
 * path, and failing that the dynamic patterns it falls under — a key the
 * pattern excludes (#3477) is a field of its own, so it never matches. A
 * pattern says how a concrete key under it is filtered, sorted and
 * aggregated, and what its values mean, as a field does: a key under a
 * pattern of epoch times is a time. The service describes each pattern once
 * (#3489), so a key matches at most one; should two ever match, each admits
 * its operators on its own, and the key gets their union, but a sort, an
 * aggregation or a meaning is one the server resolves for the key, so the
 * key keeps only what every pattern grants (`commonSort`, `commonAggregate`,
 * `commonSemantic`). A field
 * inside an element (`scope`: the array's path) is the descriptor's field of
 * that path in that scope; dynamic patterns never describe one.
 */
export function describedField(
  descriptor: QueryModelDescriptor,
  path: string,
  scope?: string,
): DescribedField | null {
  let field: FieldDescriptor | undefined = descriptor.fields.find(
    entry => entry.path === path && entry.scope === scope,
  );
  let resolved = path;
  if (!field) {
    // An alias — on the field itself or on a renamed enclosing object or array
    // (#3519, #10666) — resolves to its canonical path, as the server does.
    resolved = canonicalFieldPath(path, descriptorAliases(descriptor));
    if (resolved !== path)
      field = descriptor.fields.find(
        entry => entry.path === resolved && entry.scope === scope,
      );
  }
  if (field) {
    const sensitivity = field.sensitivity;
    const confidential =
      sensitivity !== undefined &&
      sensitivityLevelOf(sensitivity.level) === SensitivityLevel.CONFIDENTIAL;
    const held =
      sensitivity !== undefined &&
      (confidential || sensitivity.comparable !== true);
    return {
      ...(field.path === path ? {} : { canonical: field.path }),
      ...(field.kind === undefined ? {} : { kind: field.kind }),
      types: field.types ?? [],
      operators: held ? new Set() : new Set(field.filter.operators),
      sort: held ? { paged: false, cursor: false } : field.sort,
      project: field.project,
      ...(sensitivity
        ? {
            comparable: !held,
            ...(!confidential && sensitivity.aggregatable === true
              ? {}
              : { sensitive: true as const }),
            sensitivity,
          }
        : {}),
      ...(field.exactNumber === undefined
        ? {}
        : { exactNumber: field.exactNumber }),
      ...(field.group === undefined ? {} : { group: field.group }),
      ...(field.description === undefined
        ? {}
        : { description: field.description }),
      ...(field.role === undefined ? {} : { role: field.role }),
      ...(field.deprecated
        ? {
            deprecated:
              field.deprecated.message === undefined
                ? {}
                : { message: field.deprecated.message },
          }
        : {}),
      ...(field.aggregate ? { aggregate: field.aggregate } : {}),
      ...(field.semantic ? { semantic: field.semantic } : {}),
      ...(field.enum ? { enum: field.enum } : {}),
    };
  }
  if (scope !== undefined) return null;

  const matched = dynamicFieldsOf(descriptor, resolved);
  if (matched.length === 0) return null;
  const kind = commonKind(matched);
  const aggregate = commonAggregate(matched);
  const semantic = commonSemantic(matched);
  return {
    ...(resolved === path ? {} : { canonical: resolved }),
    ...(kind === undefined ? {} : { kind }),
    types: [...new Set(matched.flatMap(entry => entry.types ?? []))],
    operators: new Set(matched.flatMap(entry => entry.filter.operators)),
    sort: commonSort(matched),
    ...(aggregate ? { aggregate } : {}),
    ...(semantic ? { semantic } : {}),
  };
}

/** Alias → canonical path map built from every field of `descriptor`. */
function descriptorAliases(
  descriptor: QueryModelDescriptor,
): Record<string, string> {
  const aliases: Record<string, string> = {};
  for (const entry of descriptor.fields)
    for (const alias of entry.aliases ?? []) aliases[alias] = entry.path;
  return aliases;
}

/**
 * The structural shape every matched pattern declares; absent when one says
 * nothing or two disagree.
 */
function commonKind(
  matched: readonly DynamicFieldDescriptor[],
): FieldDescriptor['kind'] | undefined {
  const first = matched[0].kind;
  return matched.every(entry => entry.kind === first) ? first : undefined;
}

/**
 * What every matched pattern says its values mean; absent when one says
 * nothing or two say different things, since the key's values are one of
 * them and the engine cannot tell which.
 */
function commonSemantic(
  matched: readonly DynamicFieldDescriptor[],
): QuerySemanticType | undefined {
  const [first, ...rest] = matched.map(entry => entry.semantic);
  if (!first) return undefined;
  const same = JSON.stringify(first);
  return rest.every(each => each && JSON.stringify(each) === same)
    ? first
    : undefined;
}

/** The sorts every matched pattern grants. */
function commonSort(
  matched: readonly DynamicFieldDescriptor[],
): FieldSortDescriptor {
  return {
    paged: matched.every(entry => entry.sort.paged),
    cursor: matched.every(entry => entry.sort.cursor),
  };
}

/**
 * The aggregation every matched pattern grants: the groups and functions
 * they all list, each flag where they all set it; absent when one of them
 * cannot be aggregated at all.
 */
function commonAggregate(
  matched: readonly DynamicFieldDescriptor[],
): FieldAggregateDescriptor | undefined {
  const [first, ...rest] = matched.map(entry => entry.aggregate);
  if (!first || rest.some(each => !each)) return undefined;
  const others = rest as FieldAggregateDescriptor[];
  const flag = (key: AggregateFlag) =>
    first[key] && others.every(each => each[key]);
  return {
    groups: first.groups.filter(group =>
      others.every(each => each.groups.includes(group)),
    ),
    functions: first.functions.filter(fn =>
      others.every(each => each.functions.includes(fn)),
    ),
    missingKey: flag('missingKey'),
    distinctCount: flag('distinctCount'),
    percentile: flag('percentile'),
    any: flag('any'),
    firstLast: flag('firstLast'),
    expressionInput: flag('expressionInput'),
    inMetricFilter: flag('inMetricFilter'),
  };
}

type AggregateFlag = Exclude<
  keyof FieldAggregateDescriptor,
  'groups' | 'functions'
>;

/**
 * The dynamic patterns a root path falls under; a key a pattern excludes
 * is a field of its own, so it matches none.
 */
export function dynamicFieldsOf(
  descriptor: QueryModelDescriptor,
  path: string,
): DynamicFieldDescriptor[] {
  return descriptor.dynamic.filter(entry =>
    matchesPattern(entry.pattern, path, entry.excludedKeys ?? []),
  );
}

function matchesPattern(
  pattern: string,
  path: string,
  excluded: readonly (readonly string[])[],
): boolean {
  const want = pattern.split('.');
  const have = path.split('.');
  if (want.length !== have.length) return false;
  let slot = 0;
  return want.every((segment, index) => {
    if (segment !== KEY_SEGMENT) return segment === have[index];
    const slotExcluded = excluded[slot++] ?? [];
    return !slotExcluded.includes(have[index]);
  });
}
