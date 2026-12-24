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
  type FilterLeaf,
  type FilterNode,
  type FilterTree,
} from '../model/index.js';
import { matchTargetField } from '../model/fieldMatch.js';
import { isFilterLeaf } from '../filter/index.js';

/**
 * A filter carried onto another dataset, and what of it could not be.
 * @experimental
 */
export interface MappedFilter {
  /** The filter in the target's fields; `null` where nothing was carried. */
  readonly filter: FilterTree | null;
  /**
   * The source fields of the parts left behind. Conditions joined to them by
   * `or` or `nor` were left behind with them so carrying the filter never
   * narrows the answer.
   */
  readonly unmapped: readonly string[];
}

/**
 * The target field a source field is carried onto: the sole field referencing
 * the same aggregate, or the same-named one among several referencing it (none
 * when several share the reference and none shares the name), else the one of
 * the same name, of the same filter type.
 * @experimental
 */
export function targetFieldOf(
  source: FieldDefinition,
  targetFields: readonly FieldDefinition[],
): FieldDefinition | undefined {
  return matchTargetField(source, targetFields)?.field;
}

/**
 * `filter` carried onto another dataset's fields. A part that cannot be
 * carried (no target field, or one `admits` refuses as written there) is
 * left behind only where that widens the answer, never narrows it: a
 * condition of an `and` is dropped alone, and an `or` or a `nor` with any
 * part left behind is dropped whole. What is left behind is named.
 * @experimental
 */
export function mapFilterAcross(
  filter: FilterTree | null,
  sourceFields: readonly FieldDefinition[],
  targetFields: readonly FieldDefinition[],
  admits: (leaf: FilterLeaf) => boolean = () => true,
): MappedFilter {
  if (!filter) return { filter: null, unmapped: [] };
  const bySource = new Map(sourceFields.map(field => [field.name, field]));
  const unmapped: string[] = [];
  const carryLeaf = (leaf: FilterLeaf): FilterLeaf | null => {
    const source = bySource.get(leaf.field);
    const target = source ? targetFieldOf(source, targetFields) : undefined;
    if (!target) return null;
    const carried = { ...leaf, field: target.name };
    return admits(carried) ? carried : null;
  };
  const carry = (node: FilterNode): FilterNode | null => {
    if (isFilterLeaf(node)) {
      const carried = carryLeaf(node);
      if (!carried) unmapped.push(node.field);
      return carried;
    }
    // Under a `nor` a dropped part narrows the answer: it is carried
    // whole or not at all.
    if (node.op === FilterOperators.NOR) {
      const left = leavesOf(node).filter(leaf => carryLeaf(leaf) === null);
      if (left.length > 0) {
        unmapped.push(...left.map(leaf => leaf.field));
        return null;
      }
    }
    const children = node.children.map(carry);
    if (node.op !== FilterOperators.AND && children.some(c => c === null))
      return null;
    const kept = children.filter((c): c is FilterNode => c !== null);
    // An `and` that lost every part is left behind; one that had none is
    // carried as it is, no condition on either side.
    return kept.length === 0 &&
      node.op === FilterOperators.AND &&
      node.children.length > 0
      ? null
      : { op: node.op, children: kept };
  };
  const carried = carry(filter);
  const tree: FilterTree | null =
    carried === null
      ? null
      : isFilterLeaf(carried)
        ? { op: FilterOperators.AND, children: [carried] }
        : carried;
  return { filter: tree, unmapped: [...new Set(unmapped)] };
}

/** Every condition under `node`. */
function leavesOf(node: FilterNode): FilterLeaf[] {
  return isFilterLeaf(node)
    ? [node]
    : node.children.flatMap(child => leavesOf(child));
}
