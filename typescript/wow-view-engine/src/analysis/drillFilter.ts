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

import type {
  FilterLeaf,
  FilterNode,
  FilterTree,
  FilterValue,
} from '../model/index.js';
import { FilterOperators } from '../model/index.js';
import {
  isDateTimeFilterValue,
  isFilterGroup,
  isFilterLeaf,
  isSimpleTree,
  markComposedSides,
  resolveDateTimeRange,
  sameFilterTree,
} from '../filter/index.js';

/**
 * How a drilled group's conditions join the conditions it was drilled
 * under (`drillFilter`), and whether a view still narrows to them
 * (`narrowsTo`).
 */

/**
 * The filter a drilled view opens under: the analysis view's own conditions
 * with the row's added, flattened into one "all of" group when the analysis
 * filter was one — so the record view opens in simple mode wherever the
 * analysis view was in it — and nested under it otherwise.
 *
 * A group holds one condition per field
 * (`filter.field.duplicate-in-group`), and a row's range is on the field the
 * analysis was often already scoped by — the day of a stretch of days, a
 * status among the statuses asked about — or on the field another of the
 * added conditions is on: a month beside a day of it, a board's filter
 * beside the group pressed. All of them hold (`joined`).
 */
export function drillFilter(
  applied: FilterTree,
  conditions: readonly FilterNode[],
): FilterTree {
  if (isSimpleTree(applied))
    return { op: 'and', children: joined(applied.children, conditions) };
  const children = joined([applied], conditions);
  return markComposedSides({ op: 'and', children }, children.keys());
}

/**
 * The children of an "all of" that held `own` and takes `added` as well, no
 * field twice among them. A second condition on a field goes into an "all
 * of" of its own beside the first — the one way a tree asks two things of
 * one field — which is exact, and read in the editor's advanced mode.
 *
 * Nothing is dropped, but for one: a stretch of time in `own` that holds the
 * whole stretch added gives its place to it, which then says the same
 * records in one condition. An added one never does, to another added one:
 * the view opened is named by each of them (`narrowsTo`).
 *
 * The two bounds of one number band, `GTE` and the `LT` after it, are one
 * question in two conditions, which a group admits: they stay side by side.
 */
export function joined(
  own: readonly FilterNode[],
  added: readonly FilterNode[],
): FilterNode[] {
  const children: FilterNode[] = [...own];
  // What may give way: the conditions held before, each until one has.
  const before = new Set(own);
  let last: { bound: FilterLeaf; beside: FilterNode[] } | undefined;
  for (const condition of added) {
    let beside = children;
    if (last && closesBand(last.bound, condition)) beside = last.beside;
    else if (isFieldLeaf(condition)) {
      const at = children.findIndex(
        child => isFieldLeaf(child) && child.field === condition.field,
      );
      const held = children[at];
      if (held && before.has(held) && holdsWhole(held, condition)) {
        before.delete(held);
        children[at] = condition;
        last = undefined;
        continue;
      }
      if (held) {
        beside = [];
        children.push({ op: 'and', children: beside });
      }
    }
    beside.push(condition);
    last = isFieldLeaf(condition) ? { bound: condition, beside } : undefined;
  }
  return children;
}

/**
 * A condition on a field's own value, of which a group holds one a field: a
 * time since another moment (`EXPRESSION`) asks about the gap instead.
 */
function isFieldLeaf(node: FilterNode): node is FilterLeaf {
  return isFilterLeaf(node) && node.operator !== FilterOperators.EXPRESSION;
}

/** Whether `next` is the upper bound of the band `bound` opens (`drillGroups`). */
function closesBand(bound: FilterLeaf, next: FilterNode): boolean {
  return (
    isFilterLeaf(next) &&
    next.field === bound.field &&
    bound.operator === FilterOperators.GTE &&
    next.operator === FilterOperators.LT
  );
}

/**
 * Whether `scope` holds every record `row` does, read without a clock: two
 * absolute stretches of time, each pinned to a zone or an offset, the one
 * inside the other. A relative or preset scope moves with the clock, and a
 * stretch in no zone waits for the runtime's; both stay beside the row.
 */
function holdsWhole(scope: FilterNode, row: FilterLeaf): boolean {
  if (
    !isFilterLeaf(scope) ||
    scope.operator !== FilterOperators.BETWEEN ||
    row.operator !== FilterOperators.BETWEEN
  )
    return false;
  const outer = pinnedStretch(scope.value);
  const inner = pinnedStretch(row.value);
  return (
    outer !== null &&
    inner !== null &&
    outer.from <= inner.from &&
    inner.to <= outer.to
  );
}

const OFFSET = /(?:Z|[+-]\d{2}:?\d{2})$/i;

function pinnedStretch(
  value: FilterValue,
): { from: number; to: number } | null {
  if (!isDateTimeFilterValue(value) || value.type !== 'absolute') return null;
  if (value.to === undefined) return null;
  const pinned =
    value.timeZone !== undefined ||
    (OFFSET.test(value.from) && OFFSET.test(value.to));
  if (!pinned) return null;
  // The zone only reads a bound without an offset; a pinned one has either.
  const range = resolveDateTimeRange(
    value,
    new Date(0),
    value.timeZone ?? 'UTC',
  );
  const from = Date.parse(range.from);
  const to = range.to === undefined ? NaN : Date.parse(range.to);
  return Number.isFinite(from) && Number.isFinite(to) ? { from, to } : null;
}

/**
 * Whether `filter` still narrows to the group `drillFilter` added: every one
 * of `conditions` is a conjunct of it — a child of its root "all of", or of
 * an "all of" inside that, which is where `drillFilter` puts them however
 * many times it has been over the tree. A condition taken off, edited or
 * negated since is not, and neither is one that now sits under an "any of":
 * the view is no longer that group, and the name that said so is stale.
 */
export function narrowsTo(
  filter: FilterTree,
  conditions: readonly FilterNode[],
): boolean {
  const conjuncts: FilterNode[] = [];
  const pending: FilterNode[] = [filter];
  while (pending.length > 0) {
    const node = pending.pop() as FilterNode;
    if (isFilterGroup(node) && node.op === 'and')
      pending.push(...node.children);
    else conjuncts.push(node);
  }
  return conditions.every(condition =>
    conjuncts.some(node => sameFilterTree(node, condition)),
  );
}
