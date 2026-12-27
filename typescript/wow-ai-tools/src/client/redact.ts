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

import type { QueryModelDescriptor } from '@ahoo-wang/wow-client/dsl';
import { type FieldLookup, fieldLookupOf } from '@ahoo-wang/wow-client/spi';

import type { ToolJsonValue } from '../core/contract.js';
import { maskConditions, type WithholdsPath } from '../core/maskConditions.js';
import { isConfidentialSensitivity } from './fieldLookup.js';

export {
  type ConfidentialPathMatcher,
  FORBIDDEN_OVERRIDE_KEYS,
  REDACTED_VALUE,
  findForbiddenOverrideKeys,
  redactToolValue,
} from '../core/redact.js';

/**
 * Collects all logical field paths (and their aliases) redacted on tool rows:
 * every field with a sensitivity level other than `'display'` (a sensitivity
 * level a reader does not know is read as `confidential`), plus every column
 * in `access.maskedColumns` (and any field/alias under a masked column).
 */
export function confidentialPathsOf(
  descriptor: QueryModelDescriptor,
): ReadonlySet<string> {
  const paths = new Set<string>();
  const { isMasked } = fieldLookupOf(descriptor);
  for (const field of descriptor.fields) {
    if (isConfidentialSensitivity(field.sensitivity) || isMasked(field.path)) {
      paths.add(field.path);
      for (const alias of field.aliases) {
        paths.add(alias);
      }
    }
  }
  for (const masked of descriptor.access?.maskedColumns ?? []) {
    paths.add(masked);
  }
  return paths;
}

/**
 * Path predicate for row/record redaction covering static confidential fields,
 * masked columns, and dynamic `{key}` confidential patterns (at any scope).
 */
export function confidentialPathMatcherOf(
  descriptor: QueryModelDescriptor,
  lookup: FieldLookup = fieldLookupOf(descriptor),
): (path: string) => boolean {
  const staticPaths = confidentialPathsOf(descriptor);
  const cache = new Map<string, boolean>();
  return (path: string): boolean => {
    const cached = cache.get(path);
    if (cached !== undefined) return cached;
    let verdict = staticPaths.has(path) || lookup.isMasked(path);
    if (!verdict) {
      const field = lookup.fieldAt(path);
      verdict =
        field !== undefined && isConfidentialSensitivity(field.sensitivity);
    }
    cache.set(path, verdict);
    return verdict;
  };
}

/**
 * Whether `descriptor` withholds from a reader the values of the field at a
 * path: a field it gives a sensitivity (both levels mask the value in every
 * query result) or a column its access masks, each by its path or any of its
 * aliases (at any scope via `fieldAt`).
 */
function withholdsOf(descriptor: QueryModelDescriptor): WithholdsPath {
  const lookup = fieldLookupOf(descriptor);
  return path => {
    const field = lookup.fieldAt(path);
    return lookup.isMasked(path) || field?.sensitivity !== undefined;
  };
}

/**
 * The business metrics `descriptor` declares, as a reader may see them:
 * each condition on a field the descriptor withholds keeps its field and
 * operator and says `withheld: true` in place of its value, as a view
 * definition's metrics do (`maskConditions`).
 */
export function readableMetrics(
  descriptor: QueryModelDescriptor,
): ToolJsonValue | undefined {
  const { metrics } = descriptor;
  return metrics === undefined
    ? undefined
    : maskConditions(metrics, withholdsOf(descriptor), {
        // The search fields leave out a column the reader may not compare,
        // and say so by offering no mode for a search that names none:
        // then that search reads it, so it is masked.
        ...(descriptor.record.search?.modes.length
          ? { searchFields: descriptor.record.search.fields }
          : {}),
      });
}
