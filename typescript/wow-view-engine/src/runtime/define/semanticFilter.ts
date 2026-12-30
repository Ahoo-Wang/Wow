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

import type { FilterExpression } from '@ahoo-wang/wow-client/dsl';
import {
  DEFAULT_RUNTIME_LIMITS,
  FilterOperators,
  isFilterGroupOperator,
  sameJson,
  StringComparisons,
  type DataViewDefinition,
  type FieldDefinition,
  type FilterGroup,
  type FilterLeaf,
  type FilterNode,
  type FilterOperatorName,
  type FilterTree,
  type FilterValue,
} from '../../model/index.js';
import {
  compileFilter,
  isFilterGroup,
  isPlainObject,
  validateFilter,
  type FieldKindRegistry,
} from '../../filter/index.js';

/**
 * A dataset's KPI may count only some records — 「已支付订单数」 is a count
 * with a filter — and says so in Wow's own filter expression, while a view
 * holds a filter tree. This reads the one as the other, or refuses to: a KPI
 * drawn without a part of its filter is a wrong number under its name, so
 * whatever a tree cannot say word for word makes the KPI one that a default
 * view leaves out (`synthesizeDefaultDatasetViews`).
 */

/** What one expression on one field may hold, whatever its operator. */
type LeafExpression = {
  op: FilterOperatorName;
  field?: unknown;
  value?: unknown;
  values?: unknown;
  lowerBound?: unknown;
  upperBound?: unknown;
};

/** The value a tree's leaf keeps, by the operator it is read off. */
const LEAF_VALUES: Partial<
  Record<FilterOperatorName, (from: LeafExpression) => unknown>
> = {
  ...operators(
    from => from.value,
    [
      FilterOperators.EQ,
      FilterOperators.NE,
      FilterOperators.GT,
      FilterOperators.GTE,
      FilterOperators.LT,
      FilterOperators.LTE,
      FilterOperators.CONTAINS,
      FilterOperators.STARTS_WITH,
      FilterOperators.ENDS_WITH,
    ],
  ),
  ...operators(
    from => from.values,
    [FilterOperators.IN, FilterOperators.NOT_IN, FilterOperators.CONTAINS_ALL],
  ),
  ...operators(
    from => [from.lowerBound, from.upperBound],
    [FilterOperators.BETWEEN],
  ),
  // The operator is the whole condition.
  ...operators(
    () => null,
    [
      FilterOperators.IS_NULL,
      FilterOperators.IS_NOT_NULL,
      FilterOperators.EXISTS,
      FilterOperators.NOT_EXISTS,
      FilterOperators.IS_EMPTY,
      FilterOperators.IS_EMPTY_STRING,
      FilterOperators.IS_NOT_EMPTY_STRING,
    ],
  ),
};

function operators(
  read: (from: LeafExpression) => unknown,
  names: readonly FilterOperatorName[],
): Partial<Record<FilterOperatorName, (from: LeafExpression) => unknown>> {
  return Object.fromEntries(names.map(name => [name, read]));
}

/**
 * `expression` as the tree that asks the same question of `definition`'s
 * fields: `undefined` where it narrows nothing, and `null` where no tree says
 * exactly that — an operator a leaf does not hold, a field the definition
 * does not have, a value its kind refuses, an option a leaf has no place for.
 *
 * A leaf is judged by what it compiles to (`compileFilter`), which has to be
 * the expression it was read off, so a difference nobody thought of here —
 * a search that ignores case where the KPI does not — is a refusal rather
 * than a guess.
 */
export function filterExpressionToTree(
  expression: FilterExpression | undefined,
  definition: Pick<DataViewDefinition, 'fields'>,
  kinds: FieldKindRegistry,
): FilterTree | undefined | null {
  if (expression === undefined) return undefined;
  const node = nodeOf(expression, definition.fields, kinds, 0);
  if (!node) return node;
  const tree: FilterTree = isFilterGroup(node)
    ? node
    : { op: FilterOperators.AND, children: [node] };
  return refused(definition.fields, tree, kinds) ? null : tree;
}

function refused(
  fields: readonly FieldDefinition[],
  tree: FilterTree,
  kinds: FieldKindRegistry,
): boolean {
  return validateFilter(fields, tree, kinds).some(
    found => found.severity === 'error',
  );
}

/** `filterExpressionToTree`, a node at a time. */
function nodeOf(
  expression: unknown,
  fields: readonly FieldDefinition[],
  kinds: FieldKindRegistry,
  depth: number,
): FilterNode | undefined | null {
  if (
    !isPlainObject(expression) ||
    // Deeper than any tree admitted: refused before it is walked.
    depth > DEFAULT_RUNTIME_LIMITS.maxFilterDepth
  )
    return null;
  const { op } = expression;
  if (op === FilterOperators.MATCH_ALL) return undefined;
  if (!isFilterGroupOperator(op))
    return leafOf(expression as LeafExpression, fields, kinds);
  if (!Array.isArray(expression.operands)) return null;
  const children: FilterNode[] = [];
  for (const operand of expression.operands) {
    const child = nodeOf(operand, fields, kinds, depth + 1);
    if (child === null) return null;
    if (child !== undefined) children.push(asSibling(child, children));
    // All of "everything and …" is what it says beside it; "everything or …"
    // is everything and "none of everything" nothing, which no tree says.
    else if (op !== FilterOperators.AND) return null;
  }
  if (children.length > 0) return { op, children };
  return op === FilterOperators.AND ? undefined : null;
}

/**
 * A condition as it stands beside `before`: a group's own leaves name a field
 * once (`validateFilter`), so the second on one field — 「城市为上海 或 城市为
 * 北京」 — goes into a group of its own, which asks the same.
 */
function asSibling(node: FilterNode, before: readonly FilterNode[]) {
  if (isFilterGroup(node)) return node;
  const named = before.some(
    other => !isFilterGroup(other) && other.field === node.field,
  );
  const alone: FilterGroup = { op: FilterOperators.AND, children: [node] };
  return named ? alone : node;
}

/** One condition as a leaf, or `null` where a leaf does not say it whole. */
function leafOf(
  expression: LeafExpression,
  fields: readonly FieldDefinition[],
  kinds: FieldKindRegistry,
): FilterLeaf | null {
  const read = LEAF_VALUES[expression.op];
  const { field } = expression;
  if (!read || typeof field !== 'string') return null;
  const leaf: FilterLeaf = {
    field,
    operator: expression.op,
    value: read(expression) as FilterValue,
  };
  const tree: FilterTree = { op: FilterOperators.AND, children: [leaf] };
  // A value the kind refuses may not be one its compiler can read.
  if (refused(fields, tree, kinds)) return null;
  const compiled = compiledLeaf(fields, tree, kinds);
  return compiled && sameJson(spelledOut(compiled), spelledOut(expression))
    ? leaf
    : null;
}

/**
 * What `tree` compiles to, or `null` where compiling it throws, as a host's
 * kind may. No operator a leaf is read off here is relative to a moment or a
 * zone, so which one it is compiled under decides nothing.
 */
function compiledLeaf(
  fields: readonly FieldDefinition[],
  tree: FilterTree,
  kinds: FieldKindRegistry,
): FilterExpression | null {
  try {
    return compileFilter(fields, tree, kinds, {
      now: new Date(0),
      timeZone: 'UTC',
    });
  } catch {
    return null;
  }
}

/** The operators whose case rule goes unsaid where it is the default. */
const TEXT_OPERATORS: ReadonlySet<unknown> = new Set([
  FilterOperators.CONTAINS,
  FilterOperators.STARTS_WITH,
  FilterOperators.ENDS_WITH,
]);

/**
 * An expression with what it leaves unsaid written out, so two that ask one
 * question are one JSON: a text match is case-sensitive unless it says
 * otherwise, and to equal a value is to be one of that value alone — the
 * way a field of options keeps it (`enumFieldKind`).
 */
function spelledOut(expression: object): object {
  const { op, value, ...rest } = expression as LeafExpression;
  if (op === FilterOperators.EQ && value !== null)
    return { ...rest, op: FilterOperators.IN, values: [value] };
  return TEXT_OPERATORS.has(op)
    ? { stringComparison: StringComparisons.CASE_SENSITIVE, ...expression }
    : expression;
}
