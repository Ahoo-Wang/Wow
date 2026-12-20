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
  FilterOperators,
  type FieldDefinition,
  type FilterGroupOperator,
  type FilterNode,
} from '../model/index.js';
import { isFilterGroup } from '../filter/index.js';
import {
  normalizeFilterInput,
  normalizeQueryCondition,
} from './normalizeFilter.js';
import { isRecordObject } from './text.js';

const GROUP_OPS = new Set<string>([
  FilterOperators.AND,
  FilterOperators.OR,
  FilterOperators.NOR,
]);

const NESTS = ['children', 'operands', 'conditions'] as const;

/**
 * `input` with every group operator (`op` or `logic` of an object holding
 * `children`, `operands` or `conditions`) spelled as Wow spells it, in
 * lower case, at every depth: `NOR` is `nor` wherever it is written.
 */
export function lowerGroupOps(input: unknown): unknown {
  if (Array.isArray(input)) return input.map(lowerGroupOps);
  if (!isRecordObject(input)) return input;
  if (!NESTS.some(key => Array.isArray(input[key]))) return input;
  const out: Record<string, unknown> = { ...input };
  for (const key of ['op', 'logic'] as const) {
    const value = input[key];
    if (typeof value === 'string' && GROUP_OPS.has(value.toLowerCase()))
      out[key] = value.toLowerCase();
  }
  for (const key of NESTS) {
    if (Array.isArray(input[key])) out[key] = lowerGroupOps(input[key]);
  }
  return out;
}

/** Whether a filter input gives its conditions more than one way. */
export function isMixedShape(
  input: Readonly<Record<string, unknown>>,
): boolean {
  return NESTS.filter(key => input[key] !== undefined).length > 1;
}

/**
 * The operator of a filter group given as input, as Wow spells it, in any
 * case: `and` where none is given or the input is a leaf (whose `op` is its
 * comparison), `undefined` for one that is not and, or, nor, and for a
 * leaf given a group operator (`{ op: "nor", field, ... }`), whose sense
 * would be lost.
 */
export function groupOperatorOf(
  input: Readonly<Record<string, unknown>>,
): FilterGroupOperator | undefined {
  const raw = input.op ?? input.logic;
  const op = typeof raw === 'string' ? raw.toLowerCase() : raw;
  if (typeof input.field === 'string')
    return op === FilterOperators.NOR ? undefined : FilterOperators.AND;
  if (op === undefined) return FilterOperators.AND;
  // A leaf with no field (match-all, search, id, ...) is no group.
  if (!NESTS.some(key => input[key] !== undefined)) return FilterOperators.AND;
  return typeof op === 'string' && GROUP_OPS.has(op)
    ? (op as FilterGroupOperator)
    : undefined;
}

/** Why a filter group's operator is refused. */
export function unknownGroupOp(
  input: Readonly<Record<string, unknown>>,
): string {
  return typeof input.field === 'string'
    ? 'A condition cannot carry the group operator "nor": put it in a group, { op: "nor", children: [ ... ] }.'
    : `Filter group operator "${String(input.op ?? input.logic)}" is not one of and, or, nor.`;
}

/** Why a filter input could not be read. */
function unreadable(what: unknown): string {
  return `The filter could not be read as written: ${JSON.stringify(what).slice(0, 200)}. Nothing was changed.`;
}

/**
 * The conditions a filter input gives, as the view's filter nodes, or why
 * it cannot be read: a part that does not convert refuses the whole filter
 * rather than being dropped, and conditions given more than one way are
 * refused. A group operator is read by `groupOperatorOf`.
 */
export function readFilterNodes(
  input: Readonly<Record<string, unknown>>,
  fields: readonly FieldDefinition[],
): FilterNode[] | string {
  if (isMixedShape(input))
    return "Give a filter group's conditions one way: conditions, children or operands.";
  if (input.conditions !== undefined) {
    if (!Array.isArray(input.conditions)) return unreadable(input.conditions);
    const nodes: FilterNode[] = [];
    for (const item of input.conditions) {
      const read = isRecordObject(item)
        ? normalizeQueryCondition(item, fields)
        : null;
      if (read === null) return unreadable(item);
      nodes.push(...read);
    }
    return nodes;
  }
  if (typeof input.field === 'string' && typeof input.operator === 'string') {
    return normalizeQueryCondition(input, fields) ?? unreadable(input);
  }
  if (
    Array.isArray(input.children) ||
    Array.isArray(input.operands) ||
    typeof input.field === 'string' ||
    typeof input.op === 'string'
  ) {
    // `logic` is the operator's other name, for operands too.
    const asOp =
      input.op === undefined && typeof input.logic === 'string'
        ? { ...input, op: input.logic }
        : input;
    const normalized = normalizeFilterInput(asOp, fields);
    return isFilterGroup(normalized) ? normalized.children : unreadable(input);
  }
  return [];
}
