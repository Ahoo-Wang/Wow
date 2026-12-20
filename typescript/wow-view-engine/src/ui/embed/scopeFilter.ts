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

import { FilterOperator } from '@ahoo-wang/wow-client/dsl';
import {
  isFilterGroupOperator,
  type FilterLeaf,
  type FilterTree,
  type FilterValue,
} from '../../model/index.js';

/**
 * Locked outer scope accepted by L1 direct-embed components (`<QuickAnalysis />`,
 * `<QuickTable />`):
 * - a full {@link FilterTree} (`{ op: 'and', children: [...] }`),
 * - a single {@link FilterLeaf} (`{ field, operator, value }`), or
 * - a plain field-to-value equality map (`{ customer_id: 'C-1' }`).
 *
 * A value that is `undefined` is not known yet (a customer the page is still
 * loading): the embed queries nothing until it is. To narrow by nothing,
 * leave the field out.
 */
export type QuickScopeFilter =
  FilterTree | FilterLeaf | Readonly<Record<string, FilterValue | undefined>>;

/**
 * Builds a single-leaf equality {@link FilterTree} for `scopeFilter`,
 * equivalent to `{ op: 'and', children: [{ field, operator: 'eq', value }] }`.
 */
export function scopeEquals(field: string, value: FilterValue): FilterTree {
  return {
    op: 'and',
    children: [{ field, operator: FilterOperator.EQ, value }],
  };
}

function isFilterTree(input: QuickScopeFilter): input is FilterTree {
  const candidate = input as Record<string, unknown>;
  return (
    typeof candidate.op === 'string' &&
    isFilterGroupOperator(candidate.op) &&
    Array.isArray(candidate.children)
  );
}

function isFilterLeaf(input: QuickScopeFilter): input is FilterLeaf {
  const candidate = input as Record<string, unknown>;
  if (
    typeof candidate.field !== 'string' ||
    typeof candidate.operator !== 'string' ||
    !('value' in candidate)
  ) {
    return false;
  }
  const keys = Object.keys(candidate);
  return (
    keys.length === 3 &&
    keys.every(key => key === 'field' || key === 'operator' || key === 'value')
  );
}

/**
 * The fields of `input` whose value is given as `undefined`: the scope is not
 * known yet, and the view over it would be wider than the page says.
 */
export function unknownScopeFields(
  input: QuickScopeFilter | null | undefined,
): readonly string[] {
  if (!input) return [];
  if (isFilterTree(input))
    return [
      ...new Set(
        input.children.flatMap(node =>
          unknownScopeFields(node as QuickScopeFilter),
        ),
      ),
    ];
  if (typeof (input as Partial<FilterLeaf>).operator === 'string')
    return 'value' in input && input.value === undefined
      ? [(input as FilterLeaf).field]
      : [];
  return Object.entries(input)
    .filter(([, value]) => value === undefined)
    .map(([field]) => field);
}

/**
 * Normalizes a {@link QuickScopeFilter} shorthand (`FilterTree`, `FilterLeaf`,
 * or plain equality record) into a {@link FilterTree} (or `null` when empty).
 */
export function normalizeScopeFilter(
  input: QuickScopeFilter | null | undefined,
): FilterTree | null {
  if (!input) return null;
  if (isFilterTree(input)) return input;
  if (isFilterLeaf(input)) {
    return { op: 'and', children: [input] };
  }
  const children: FilterLeaf[] = [];
  for (const [field, value] of Object.entries(input)) {
    if (value === undefined) continue;
    children.push({ field, operator: FilterOperator.EQ, value });
  }
  return children.length > 0 ? { op: 'and', children } : null;
}
