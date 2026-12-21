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

/**
 * Wow DSL conditions as an assistant may read them: the operands of every
 * condition on a withheld path replaced by `withheld: true`, field and
 * operator kept. One walk for every place conditions are handed on (a
 * definition's metrics, a descriptor's declared metrics), so each shape is
 * judged the same way wherever it appears.
 */

import type { ToolJsonValue } from './contract.js';

/** Whether a reader is withheld the values of the field at `path`. */
export type WithholdsPath = (path: string) => boolean;

/** The members of a condition that carry a value of its field. */
const OPERANDS: ReadonlySet<string> = new Set([
  'value',
  'values',
  'lowerBound',
  'upperBound',
  'days',
  'offset',
  'time',
]);

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

/** Whether `path`, or a field above it, is withheld. */
function underWithheld(path: string, withholds: WithholdsPath): boolean {
  const parts = path.split('.');
  return parts.some((_, at) => withholds(parts.slice(0, at + 1).join('.')));
}

/** Every `field` an aggregation expression names. */
function fieldsNamed(expression: unknown, into: string[] = []): string[] {
  if (Array.isArray(expression)) {
    for (const each of expression) fieldsNamed(each, into);
  } else if (isRecord(expression)) {
    if (typeof expression.field === 'string') into.push(expression.field);
    for (const value of Object.values(expression)) fieldsNamed(value, into);
  }
  return into;
}

/** Whether the condition `node`, read under the element path `base`, reaches a withheld field. */
function reachesWithheld(
  node: Record<string, unknown>,
  base: string,
  withholds: WithholdsPath,
): boolean {
  const at = (field: string) => (base === '' ? field : `${base}.${field}`);
  const hidden = (field: unknown) =>
    typeof field === 'string' && underWithheld(at(field), withholds);
  switch (node.op) {
    case 'search':
      // A search with no fields named reads every search field.
      return !Array.isArray(node.fields) || node.fields.some(hidden);
    case 'expression':
      return fieldsNamed(node.expression).some(hidden);
    default:
      return hidden(node.field);
  }
}

function masked(
  said: unknown,
  withholds: WithholdsPath,
  base: string,
): ToolJsonValue {
  if (Array.isArray(said))
    return said.map(each => masked(each, withholds, base));
  if (!isRecord(said)) {
    if (typeof said === 'number') return Number.isFinite(said) ? said : null;
    return typeof said === 'string' || typeof said === 'boolean' ? said : null;
  }
  const condition = typeof said.op === 'string';
  const hides = condition && reachesWithheld(said, base, withholds);
  // An element match's predicate names fields inside its array.
  const inner =
    said.op === 'element-match' && typeof said.field === 'string'
      ? base === ''
        ? said.field
        : `${base}.${said.field}`
      : base;
  const shown: Record<string, ToolJsonValue> = {};
  for (const [key, value] of Object.entries(said)) {
    if (value === undefined) continue;
    const operand =
      OPERANDS.has(key) ||
      (said.op === 'search' && key === 'query') ||
      (said.op === 'element-match' && key === 'predicate');
    if (hides && operand) shown.withheld = true;
    else
      shown[key] = masked(value, withholds, key === 'predicate' ? inner : base);
  }
  return shown;
}

/** `said` with every condition on a withheld path saying `withheld: true` in place of its operands. */
export function maskConditions(
  said: unknown,
  withholds: WithholdsPath,
): ToolJsonValue {
  return masked(said, withholds, '');
}
