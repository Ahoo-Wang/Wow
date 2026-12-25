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
  type QueryModelDescriptor,
  SensitivityLevel,
} from '@ahoo-wang/wow-client/dsl';

import type { ToolJsonValue } from '../core/contract.js';
import { maskConditions, type WithholdsPath } from '../core/maskConditions.js';
import { buildFieldLookup } from './fieldLookup.js';

export {
  FORBIDDEN_OVERRIDE_KEYS,
  REDACTED_VALUE,
  findForbiddenOverrideKeys,
  redactToolValue,
} from '../core/redact.js';

/**
 * Collects all logical field paths (and their aliases) marked confidential or
 * masked by `descriptor`.
 */
export function confidentialPathsOf(
  descriptor: QueryModelDescriptor,
): ReadonlySet<string> {
  const paths = new Set<string>();
  const { isMasked } = buildFieldLookup(descriptor);
  for (const field of descriptor.fields) {
    if (
      field.sensitivity?.level === SensitivityLevel.CONFIDENTIAL ||
      isMasked(field.path)
    ) {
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
 * Whether `descriptor` withholds from a reader the values of the field at a
 * path: a field it gives a sensitivity (both levels mask the value in every
 * query result) or a column its access masks, a joined one included, each
 * by its path or any of its aliases.
 */
function withholdsOf(descriptor: QueryModelDescriptor): WithholdsPath {
  const lookup = buildFieldLookup(descriptor);
  const joined = new Set(
    (descriptor.access?.joinMasks ?? []).flatMap(join => join.columns),
  );
  return path => {
    const field = lookup.resolve(path);
    const names = field ? [field.path, ...field.aliases] : [path];
    return (
      lookup.isMasked(path) ||
      field?.sensitivity !== undefined ||
      names.some(name => joined.has(name))
    );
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
