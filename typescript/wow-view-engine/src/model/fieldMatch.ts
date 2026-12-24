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

import { sameFilterType } from './dashboard.js';
import type { FieldDefinition, FieldReference } from './field.js';

/**
 * Whether two aggregate references name the exact same `contextName.aggregateName` entity.
 * @experimental
 */
export function sameEntityReference(
  a: FieldReference | undefined,
  b: FieldReference | undefined,
): boolean {
  return (
    a !== undefined &&
    b !== undefined &&
    a.contextName === b.contextName &&
    a.aggregateName === b.aggregateName
  );
}

/** How a target field was matched from another dataset or dashboard filter. */
export interface FieldMatch {
  readonly field: FieldDefinition;
  readonly by: 'reference' | 'name';
}

/**
 * Matches one field among `candidates` (already filtered to type-compatible
 * targets) using one rule across cross-dataset drill, filter carry-over, and
 * dashboard auto-wiring:
 *
 * 1. When `references` are given, collect every candidate referencing one of
 *    them (`sameEntityReference`):
 *    - A single match wins even under another name (e.g. `customer_id` -> `buyer_id`).
 *    - Several matches are disambiguated by the first name in `names` that
 *      appears among them (e.g. `seller_id` picks `seller_id` over `buyer_id`).
 *    - Several matches with none matching `names` is ambiguous and returns
 *      `undefined` rather than guessing the first one.
 * 2. When no candidate matches by reference (or `references` is empty), fall
 *    back to the first name in `names` found in `candidates`.
 */
export function matchCompatibleField(
  candidates: readonly FieldDefinition[],
  names: readonly string[],
  references: readonly FieldReference[] = [],
): FieldMatch | undefined {
  if (references.length > 0) {
    const byReference = candidates.filter(candidate =>
      references.some(ref => sameEntityReference(ref, candidate.reference)),
    );
    if (byReference.length === 1) {
      return { field: byReference[0], by: 'reference' };
    }
    if (byReference.length > 1) {
      const disambiguated = firstNamed(byReference, names);
      return disambiguated
        ? { field: disambiguated, by: 'reference' }
        : undefined;
    }
  }
  const byName = firstNamed(candidates, names);
  return byName ? { field: byName, by: 'name' } : undefined;
}

/**
 * Matches `source` against `targetFields` of the same filter type using
 * {@link matchCompatibleField}.
 */
export function matchTargetField(
  source: FieldDefinition,
  targetFields: readonly FieldDefinition[],
): FieldMatch | undefined {
  const compatible = targetFields.filter(candidate =>
    sameFilterType(source.kind, candidate.kind),
  );
  return matchCompatibleField(
    compatible,
    [source.name],
    source.reference ? [source.reference] : [],
  );
}

function firstNamed(
  candidates: readonly FieldDefinition[],
  names: readonly string[],
): FieldDefinition | undefined {
  for (const name of names) {
    const found = candidates.find(candidate => candidate.name === name);
    if (found) return found;
  }
  return undefined;
}
