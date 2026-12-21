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

import { REDACTED_VALUE } from '../core/redact.js';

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
  for (const field of descriptor.fields) {
    if (field.sensitivity?.level === SensitivityLevel.CONFIDENTIAL) {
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
 * The field paths whose values `descriptor` withholds from a reader: every
 * field it gives a sensitivity (both levels mask the value in every query
 * result), with its aliases, and every column its access masks, a joined
 * one included.
 */
function withheldPathsOf(
  descriptor: QueryModelDescriptor,
): ReadonlySet<string> {
  const paths = new Set<string>();
  for (const field of descriptor.fields) {
    if (field.sensitivity === undefined) continue;
    paths.add(field.path);
    for (const alias of field.aliases) paths.add(alias);
  }
  for (const masked of descriptor.access?.maskedColumns ?? [])
    paths.add(masked);
  for (const join of descriptor.access?.joinMasks ?? [])
    for (const column of join.columns) paths.add(column);
  return paths;
}

/** `node` with the value of each condition on a path of `withheld` masked. */
function maskedConditions(
  node: unknown,
  withheld: ReadonlySet<string>,
): unknown {
  if (Array.isArray(node))
    return node.map(each => maskedConditions(each, withheld));
  if (typeof node !== 'object' || node === null) return node;
  const { field } = node as { field?: unknown };
  const masks = typeof field === 'string' && withheld.has(field);
  return Object.fromEntries(
    Object.entries(node).map(([key, value]) => [
      key,
      masks && (key === 'value' || key === 'values')
        ? REDACTED_VALUE
        : maskedConditions(value, withheld),
    ]),
  );
}

/**
 * The business metrics `descriptor` declares, as a reader may see them: a
 * condition of a metric on a field the descriptor withholds keeps its field
 * and operator, and its value is masked.
 */
export function readableMetrics(
  descriptor: QueryModelDescriptor,
): QueryModelDescriptor['metrics'] {
  const { metrics } = descriptor;
  if (metrics === undefined) return undefined;
  const withheld = withheldPathsOf(descriptor);
  return withheld.size === 0
    ? metrics
    : (metrics.map(each => maskedConditions(each, withheld)) as typeof metrics);
}
