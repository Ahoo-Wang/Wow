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

import type { HavingExpressionType } from '@ahoo-wang/wow-client/dsl';
import { isNumberValue } from '../filter/index.js';
import type { AnalysisHavingExpression } from '../model/index.js';
import { ComparisonOperators, HavingExpressionTypes } from '../model/index.js';

/**
 * 「只保留」 (D20 屏 B; Wow `having`): the grouped rows kept, said as rows of
 * one comparison each — 「金额总和 大于 10,000」 — all of which must hold.
 * Wow's having is a small expression language (conditions, ranges, sets,
 * null checks, and/or trees); the tray offers the one shape an analyst
 * reaches for, a conjunction of comparisons, and reads any other shape a
 * stored config holds as "not editable here" rather than flattening it
 * into something it is not.
 */

/**
 * The comparisons one row may make: the model's, never listed again.
 * @experimental
 */
export type HavingOperator = Extract<
  AnalysisHavingExpression,
  { type: typeof HavingExpressionType.CONDITION }
>['operator'];

/**
 * Every comparison, in the order the select lists them. A `Record` over the
 * operator type rather than an array, so an operator Wow adds is a compile
 * error here until it is given a place — not a choice the tray silently
 * never offers.
 */
const HAVING_OPERATOR_ORDER: Record<HavingOperator, true> = {
  [ComparisonOperators.GT]: true,
  [ComparisonOperators.GTE]: true,
  [ComparisonOperators.LT]: true,
  [ComparisonOperators.LTE]: true,
  [ComparisonOperators.EQ]: true,
  [ComparisonOperators.NE]: true,
};

export const HAVING_OPERATORS = Object.keys(
  HAVING_OPERATOR_ORDER,
) as readonly HavingOperator[];

/**
 * One row of the editor: keep the groups whose metric compares so.
 * @experimental
 */
export interface HavingRow {
  metric: string;
  operator: HavingOperator;
  /** `null` while the row is being filled in. */
  value: number | string | null;
}

const CONDITION_KNOWN_MEMBERS = new Set([
  'type',
  'metric',
  'operator',
  'value',
]);
const AND_KNOWN_MEMBERS = new Set(['type', 'operands']);

const ROW_EXTRAS = new WeakMap<HavingRow, Record<string, unknown>>();
const GROUP_EXTRAS = new WeakMap<
  readonly HavingRow[],
  Record<string, unknown>
>();

function unknownMembers(
  node: object,
  known: ReadonlySet<string>,
): Record<string, unknown> | undefined {
  const entries = Object.entries(node).filter(([key]) => !known.has(key));
  return entries.length === 0 ? undefined : Object.fromEntries(entries);
}

/** Unknown members carried on a having condition row from a newer engine. */
export function havingRowExtras(
  row: HavingRow,
): Record<string, unknown> | undefined {
  return ROW_EXTRAS.get(row);
}

/** Unknown members carried on a having `AND` root from a newer engine. */
export function havingGroupExtras(
  rows: readonly HavingRow[],
): Record<string, unknown> | undefined {
  return GROUP_EXTRAS.get(rows);
}

/**
 * The rows a having expression is made of, or `null` when it is a shape the
 * rows cannot say: a range, a set, a null check, an OR anywhere. A stored
 * config may hold those; the editor then shows the expression is there
 * and offers to clear it, but does not pretend to edit it.
 */
export function havingRows(
  having: AnalysisHavingExpression | undefined,
): HavingRow[] | null {
  if (!having) return [];
  if (having.type === HavingExpressionTypes.CONDITION) {
    if (!isNumberValue(having.value)) return null;
    const row: HavingRow = {
      metric: having.metric,
      operator: having.operator,
      value: having.value,
    };
    const extra = unknownMembers(having, CONDITION_KNOWN_MEMBERS);
    if (extra) ROW_EXTRAS.set(row, extra);
    return [row];
  }
  if (having.type !== HavingExpressionTypes.AND) return null;
  const rows: HavingRow[] = [];
  for (const operand of having.operands) {
    const inner = havingRows(operand);
    if (inner === null || operand.type === HavingExpressionTypes.AND)
      return null;
    rows.push(...inner);
  }
  const groupExtra = unknownMembers(having, AND_KNOWN_MEMBERS);
  if (groupExtra) GROUP_EXTRAS.set(rows, groupExtra);
  return rows;
}

/**
 * The expression the rows say: one condition on its own, several under
 * one AND, none at all as no having. A row still being filled in — no
 * value yet — is written as a condition on `NaN` is not: it is left out
 * of the query and kept only by the editor, so the config on disk is
 * always one Wow accepts.
 */
export function withHavingRows<R extends HavingRow = HavingRow>(
  rows: readonly R[],
  extras?: {
    group?: Record<string, unknown>;
    row?: (row: R) => Record<string, unknown> | undefined;
  },
): AnalysisHavingExpression | undefined {
  const complete = rows.filter(
    (row): row is R & { value: number | string } => row.value !== null,
  );
  const conditions: AnalysisHavingExpression[] = complete.map(row => ({
    ...(extras?.row?.(row) ?? ROW_EXTRAS.get(row)),
    type: HavingExpressionTypes.CONDITION,
    metric: row.metric,
    operator: row.operator,
    value: row.value,
  }));
  if (conditions.length === 0) return undefined;
  if (conditions.length === 1) return conditions[0];
  return {
    ...(extras?.group ?? GROUP_EXTRAS.get(rows)),
    type: HavingExpressionTypes.AND,
    operands: conditions as [
      AnalysisHavingExpression,
      ...AnalysisHavingExpression[],
    ],
  };
}
