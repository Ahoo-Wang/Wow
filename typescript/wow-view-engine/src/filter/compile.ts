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

import { filter, type FilterExpression } from '@ahoo-wang/wow-client/dsl';
import {
  FilterOperators,
  type FieldDefinition,
  type FilterGroup,
  type FilterNode,
  type FilterTree,
} from '../model/index.js';
import { isBlankLeafValue, type FieldKindRegistry } from './fieldKind.js';
import { readFilter } from './read.js';
import { configRequiresIssues } from './requires.js';
import { isFilterGroup, isFilterNode } from './tree.js';

/**
 * The tree with what narrows nothing taken out: the blank leaves
 * `compileFilter` skips, and the groups that leaves nothing in. Two trees
 * that differ only there ask the same question — a condition added and not
 * yet filled in is not an edit of the view (R2-100). A leaf over a field or
 * kind this definition does not know is kept: what it says is not this
 * function's to judge.
 */
export function withoutBlankLeaves(
  fields: readonly FieldDefinition[],
  tree: FilterTree,
  kinds: FieldKindRegistry,
): FilterTree {
  const byName = new Map(fields.map(field => [field.name, field]));
  const prune = (group: FilterGroup): FilterGroup => {
    const children: FilterNode[] = [];
    for (const child of group.children) {
      if (isFilterGroup(child)) {
        const kept = prune(child);
        if (kept.children.length > 0) children.push(kept);
        continue;
      }
      const field = isFilterNode(child) ? byName.get(child.field) : undefined;
      const kind = field && kinds.get(field.kind);
      if (
        field &&
        kind &&
        isBlankLeafValue(child.value, child.operator, field, kind, kinds)
      )
        continue;
      children.push(child);
    }
    return children.length === group.children.length &&
      children.every((child, at) => child === group.children[at])
      ? group
      : { ...group, children };
  };
  return prune(tree);
}

/** A data view's config with its blank conditions out (`withoutBlankLeaves`). */
export function askedConfig<C extends { filter: FilterTree }>(
  config: C,
  fields: readonly FieldDefinition[],
  kinds: FieldKindRegistry,
): C {
  if (configRequiresIssues(config).length > 0 || !isFilterGroup(config.filter))
    return config;
  return {
    ...config,
    filter: withoutBlankLeaves(fields, config.filter, kinds),
  };
}

/**
 * When a filter is evaluated, and in which zone. Relative conditions are
 * resolved here rather than by the backend, so a compilation is reproducible.
 * @experimental
 */
export interface FilterCompileContext {
  now: Date;
  timeZone: string;
}

/**
 * Compiles an admitted tree into a Wow filter expression.
 *
 * Only `validateFilter` decides what is admissible; this function assumes the
 * tree passed it and throws if a field or kind is missing, which is a
 * programming error rather than a user-visible issue. An entry that is not a
 * node at all is skipped rather than thrown on, the way a blank leaf is: the
 * validator has already refused the tree, and a compiler that threw on the
 * same input would only turn one report into a crash.
 * @experimental
 */
export function compileFilter(
  fields: readonly FieldDefinition[],
  tree: FilterTree,
  kinds: FieldKindRegistry,
  context: FilterCompileContext,
): FilterExpression {
  const byName = new Map(fields.map(field => [field.name, field]));
  // Each leaf as its kind reads it, as `validateFilter` admitted it.
  const read = readFilter(fields, tree, kinds);
  const compiled = isFilterGroup(read)
    ? compileGroup(read, byName, kinds, context)
    : null;
  // An empty tree means "no condition", which Wow spells as MATCH_ALL.
  return compiled ?? filter.matchAll();
}

/**
 * Matches records holding an amount (`IS_NOT_NULL`) yet no currency
 * (`IS_NULL`), intersected with `predicate` when present (#10776). An amount
 * a formula computes is held where every field it reads is (`amount` as a
 * list): a record lacking one adds nothing, whatever its currency. A field
 * that is never empty is left out of the list, as its source refuses the
 * check; the currency's alone is then the whole filter. Flattens an `AND`
 * predicate so it adds leaves rather than a nested group.
 */
export function missingCurrencyFilter(
  amount: string | readonly string[],
  currency: string,
  predicate?: FilterExpression,
): FilterExpression {
  const held = typeof amount === 'string' ? [amount] : amount;
  const checks: FilterExpression[] = [
    ...held.map(field => filter.isNotNull(field)),
    filter.isNull(currency),
  ];
  if (!predicate || predicate.op === FilterOperators.MATCH_ALL)
    return checks.length === 1 ? checks[0] : filter.and(checks);
  if (predicate.op === FilterOperators.AND)
    return filter.and([...checks, ...predicate.operands]);
  return filter.and([...checks, predicate]);
}

function compileNode(
  node: FilterNode,
  fields: ReadonlyMap<string, FieldDefinition>,
  kinds: FieldKindRegistry,
  context: FilterCompileContext,
): FilterExpression | null {
  if (isFilterGroup(node)) return compileGroup(node, fields, kinds, context);

  const field = fields.get(node.field);
  if (!field)
    throw new Error(`Filter references an undeclared field: ${node.field}`);
  const kind = kinds.get(field.kind);
  if (!kind)
    throw new Error(`Filter uses an unregistered field kind: ${field.kind}`);

  // An unfinished condition narrows nothing. Returning null drops it the way
  // an empty group is dropped, so a half-written row never reaches the server
  // as `amount = 0` or "created today".
  if (isBlankLeafValue(node.value, node.operator, field, kind, kinds))
    return null;

  return kind.compile({
    leaf: node,
    field,
    kinds,
    now: context.now,
    timeZone: context.timeZone,
  });
}

function compileGroup(
  group: FilterGroup,
  fields: ReadonlyMap<string, FieldDefinition>,
  kinds: FieldKindRegistry,
  context: FilterCompileContext,
): FilterExpression | null {
  const operands: FilterExpression[] = [];
  for (const child of group.children) {
    if (!isFilterNode(child)) continue;
    const compiled = compileNode(child, fields, kinds, context);
    // Empty groups carry no condition; Wow rejects empty AND/OR operands.
    if (compiled) operands.push(compiled);
  }
  // An empty group carries no condition, whatever its operator: `and` and
  // `or` over nothing are vacuous, and so is "none of nothing".
  if (operands.length === 0) return null;
  // A lone operand is its own conjunction and its own disjunction — but not
  // its own negation, so `nor` keeps its wrapper or it would compile to the
  // exact condition it was meant to exclude.
  if (operands.length === 1 && group.op !== 'nor') return operands[0];
  if (group.op === 'nor') return filter.nor(operands);
  return group.op === 'or' ? filter.or(operands) : filter.and(operands);
}
