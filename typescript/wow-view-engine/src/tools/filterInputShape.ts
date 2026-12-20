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

import { FilterOperators } from '../model/index.js';
import { isRecordObject } from './text.js';

const GROUP_OPS = new Set<string>([
  FilterOperators.AND,
  FilterOperators.OR,
  FilterOperators.NOR,
]);

/** The keys a filter group gives its conditions under. */
export const NESTS = ['children', 'operands', 'conditions'] as const;

/**
 * The filters nested in a filter input's object: its conditions, and an
 * element-match condition's predicate.
 */
function nestedFilters(input: Readonly<Record<string, unknown>>): unknown[] {
  const nested: unknown[] = [];
  for (const key of NESTS) {
    if (Array.isArray(input[key])) nested.push(...(input[key] as unknown[]));
  }
  if (
    input.op === FilterOperators.ELEMENT_MATCH ||
    input.operator === FilterOperators.ELEMENT_MATCH
  ) {
    nested.push(input.predicate, input.value);
  }
  return nested;
}

/**
 * `input` with every group operator (`op` or `logic` of an object holding
 * `children`, `operands` or `conditions`) spelled as Wow spells it, in
 * lower case, at every depth, element-match predicates included: `NOR` is
 * `nor` wherever it is written.
 */
export function lowerGroupOps(input: unknown): unknown {
  if (Array.isArray(input)) {
    const lowered = input.map(lowerGroupOps);
    return lowered.some((item, at) => item !== input[at]) ? lowered : input;
  }
  if (!isRecordObject(input)) return input;
  const out: Record<string, unknown> = { ...input };
  let changed = false;
  const set = (key: string, value: unknown) => {
    if (value === input[key]) return;
    out[key] = value;
    changed = true;
  };
  if (NESTS.some(key => Array.isArray(input[key]))) {
    for (const key of ['op', 'logic'] as const) {
      const value = input[key];
      if (typeof value === 'string' && GROUP_OPS.has(value.toLowerCase()))
        set(key, value.toLowerCase());
    }
    for (const key of NESTS) {
      if (Array.isArray(input[key])) set(key, lowerGroupOps(input[key]));
    }
  }
  if (
    input.op === FilterOperators.ELEMENT_MATCH ||
    input.operator === FilterOperators.ELEMENT_MATCH
  ) {
    for (const key of ['predicate', 'value'] as const) {
      set(key, lowerGroupOps(input[key]));
    }
  }
  // What it does not change is given back as it is.
  return changed ? out : input;
}

/**
 * Why a filter input cannot be read as one meaning, at any depth: a group
 * that gives its conditions more than one way (`conditions`, `children`,
 * `operands`), that also names a field, or whose `op` and `logic` differ;
 * and an `in` with an empty list, which the kernel would read as no
 * condition. `undefined` where none of these is found.
 */
export function filterShapeRefusal(input: unknown): string | undefined {
  const pending: unknown[] = [input];
  while (pending.length > 0) {
    const next = pending.pop();
    if (Array.isArray(next)) {
      pending.push(...(next as unknown[]));
      continue;
    }
    if (!isRecordObject(next)) continue;
    const given = NESTS.filter(key => next[key] !== undefined);
    if (given.length > 1)
      return "Give a filter group's conditions one way: conditions, children or operands.";
    if (given.length === 1 && typeof next.field === 'string')
      return `A filter group cannot also name a field ("${next.field}"): put that condition among its ${given[0]}.`;
    if (
      typeof next.op === 'string' &&
      typeof next.logic === 'string' &&
      next.op.toLowerCase() !== next.logic.toLowerCase()
    )
      return `A filter group gives its operator twice ("${next.op}" and "${next.logic}"): give op or logic.`;
    const list = next.values ?? next.value;
    if (
      (next.operator ?? next.op) === FilterOperators.IN &&
      Array.isArray(list) &&
      list.length === 0
    )
      return `"in" on "${String(next.field)}" needs at least one value: an empty list matches no record.`;
    pending.push(...nestedFilters(next));
  }
  return undefined;
}

/** Why the filters of analysis elements or metrics cannot be read, if so. */
export function entryFiltersShapeRefusal(
  ...lists: readonly unknown[]
): string | undefined {
  for (const list of lists) {
    if (!Array.isArray(list)) continue;
    for (const entry of list as unknown[]) {
      if (!isRecordObject(entry)) continue;
      const refused = filterShapeRefusal(entry.filter);
      if (refused) return refused;
    }
  }
  return undefined;
}
