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

import type { ToolJsonObject } from '../core/contract.js';
import { FilterOperators } from './wire.js';
import type {
  FieldDefinition,
  FilterGroupOperator,
  FilterNode,
} from '@ahoo-wang/wow-view-engine';
import {
  isBlankLeafValue,
  isFilterGroup,
  isFilterLeaf,
} from '@ahoo-wang/wow-view-engine/spi';
import type { FieldKindRegistry } from '@ahoo-wang/wow-view-engine';
import {
  normalizeFilterInput,
  normalizeQueryCondition,
} from './normalizeFilter.js';
import { GROUP_OPS, NESTS } from './filterInputShape.js';
import { isRecordObject, toolError } from './text.js';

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

/** Formats a refused filter input as a tool error payload. */
export function filterRefusal(refused: string): ToolJsonObject {
  return toolError('invalid_arguments', refused, {
    hint: 'Give the filter as { op, conditions: [{ field, operator, value }] }, op being "and", "or" or "nor".',
  });
}

/** Why a filter input could not be read. */
function unreadable(what: unknown): string {
  let written: string;
  try {
    written = String(JSON.stringify(what) ?? what);
  } catch {
    written = String(what);
  }
  return `The filter could not be read as written: ${written.slice(0, 200)}. Nothing was changed.`;
}

/**
 * The conditions a filter input gives, as the view's filter nodes, or why
 * it cannot be read: a part that does not convert refuses the whole filter
 * rather than being dropped (its shape is `filterShapeRefusal`'s to judge
 * first). A group operator is read by `groupOperatorOf`; a group with no
 * conditions is no condition.
 */
export function readFilterNodes(
  input: Readonly<Record<string, unknown>>,
  fields: readonly FieldDefinition[],
): FilterNode[] | string {
  if (input.conditions !== undefined) {
    if (!Array.isArray(input.conditions)) return unreadable(input.conditions);
    const nodes: FilterNode[] = [];
    for (const item of input.conditions) {
      const read = isRecordObject(item)
        ? normalizeQueryCondition(
            item,
            fields,
            groupOperatorOf(input) === FilterOperators.AND,
          )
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
    // A bare group (`{ op: "or" }`) gives no condition, as it did before.
    if (
      GROUP_OPS.has(String(asOp.op).toLowerCase()) &&
      !NESTS.some(key => input[key] !== undefined)
    )
      return [];
    const normalized = normalizeFilterInput(asOp, fields);
    return isFilterGroup(normalized) ? normalized.children : unreadable(input);
  }
  return [];
}

/**
 * Why a filter, as normalized, holds a condition with no value, which the
 * kernel would take as no condition and match every record by: refused
 * instead (`eq` with no value, `in` an empty list, `contains ""`, ...).
 * Element-match predicates are judged on their element fields; a condition
 * on a field the definition does not have is validation's to report.
 */
export function blankConditionRefusal(
  filter: unknown,
  fields: readonly FieldDefinition[],
  kinds: FieldKindRegistry,
): string | undefined {
  if (!isFilterGroup(filter)) return undefined;
  const byName = new Map(fields.map(field => [field.name, field]));
  for (const node of filter.children) {
    if (!isFilterLeaf(node)) {
      const nested = blankConditionRefusal(node, fields, kinds);
      if (nested) return nested;
      continue;
    }
    const field = byName.get(node.field);
    const kind = field ? kinds.get(field.kind) : undefined;
    if (!field || !kind) continue;
    if (isBlankLeafValue(node.value, node.operator, field, kind, kinds))
      return `The condition on "${node.field}" (${node.operator}) has no value, and would match every record: give its value, or leave the condition out. Nothing was changed.`;
    if (isFilterGroup(node.value)) {
      const nested = blankConditionRefusal(
        node.value,
        field.elements ?? [],
        kinds,
      );
      if (nested) return nested;
    }
  }
  return undefined;
}
