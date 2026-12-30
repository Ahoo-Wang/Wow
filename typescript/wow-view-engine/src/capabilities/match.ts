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
  type EnumValueDescriptor,
  type FieldAggregateDescriptor,
  type FieldDescriptor,
  type FieldSortDescriptor,
  type QueryFieldRole,
  type QueryModelDescriptor,
  type QuerySemanticType,
  type SensitivityDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import { resolveModelField } from '@ahoo-wang/wow-client/spi';

/**
 * What a descriptor says about one path a definition names, whether a field
 * of its own (`fields`) or a key under a dynamic pattern (`dynamic`).
 */
export interface DescribedField {
  /** The path the source knows the field by, where it was named by an alias. */
  canonical?: string;
  /** The structural shape of its value (`FieldDescriptor.kind`). */
  kind?: FieldDescriptor['kind'];
  /**
   * The value types it holds: a field's own, or every type the patterns it
   * falls under hold, since its values are of one of them. Empty where the
   * descriptor names none, as a hand-written descriptor may.
   */
  types: readonly string[];
  /** Whether it may hold `null`; one a hand-written descriptor leaves out may. */
  nullable: boolean;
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

/**
 * The descriptor's entry for a path in an exact `scope` (`undefined` for root),
 * or `null` when it lists none. Delegates all path, alias, dynamic-pattern,
 * exclusion, and sensitivity resolution to `@ahoo-wang/wow-client/spi`.
 */
export function describedField(
  descriptor: QueryModelDescriptor,
  path: string,
  scope?: string,
): DescribedField | null {
  const field = resolveModelField(descriptor, path, scope);
  if (!field) return null;
  const sensitivity = field.sensitivity;
  const confidential =
    sensitivity !== undefined &&
    sensitivityLevelOf(sensitivity.level) !== SensitivityLevel.DISPLAY;
  const held =
    sensitivity !== undefined &&
    (confidential || sensitivity.comparable !== true);
  return {
    ...(field.path === path ? {} : { canonical: field.path }),
    ...(field.kind === undefined ? {} : { kind: field.kind }),
    types: field.types ?? [],
    nullable: field.nullable !== false,
    operators: held ? new Set() : new Set(field.filter.operators),
    sort: held ? { paged: false, cursor: false } : field.sort,
    ...(field.project === undefined ? {} : { project: field.project }),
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
