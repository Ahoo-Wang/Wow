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

/**
 * Whether a reader is withheld the values of the field at `path`.
 * @experimental
 */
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

/** What a walk is told besides which fields are withheld. */
export interface MaskOptions {
  /**
   * The fields a search that names none reads (the record's search fields),
   * where they are known; unknown, such a search is masked.
   */
  readonly searchFields?: readonly string[];
  /**
   * Whether the field a condition names is one the reader's source lists:
   * one it does not list cannot be judged, so its condition is masked.
   * Left out, every field counts as listed.
   */
  readonly listed?: (path: string) => boolean;
}

/** Whether `path`, or a field above it, is withheld; an index in it names no field. */
function underWithheld(path: string, withholds: WithholdsPath): boolean {
  const parts = path.split('.').filter(part => !/^\d+$/.test(part));
  return parts.some((_, at) => withholds(parts.slice(0, at + 1).join('.')));
}

/** Every `field` an aggregation expression names. */
function fieldsNamed(expression: unknown, into: string[] = []): string[] {
  if (Array.isArray(expression)) {
    for (const each of expression) fieldsNamed(each, into);
  } else if (isRecord(expression)) {
    if (typeof expression.field === 'string') into.push(expression.field);
    // A time difference names its two fields as `from` and `to`.
    for (const end of [expression.from, expression.to])
      if (typeof end === 'string') into.push(end);
    for (const value of Object.values(expression)) fieldsNamed(value, into);
  }
  return into;
}

/** Whether the condition `node`, read under the element path `base`, reaches a withheld field. */
function reachesWithheld(
  node: Record<string, unknown>,
  base: string,
  withholds: WithholdsPath,
  options: MaskOptions,
): boolean {
  const at = (field: string) => (base === '' ? field : `${base}.${field}`);
  const hidden = (field: unknown) =>
    typeof field === 'string' &&
    (underWithheld(at(field), withholds) ||
      (options.listed !== undefined && !options.listed(at(field))));
  switch (node.op) {
    case 'search': {
      const named = Array.isArray(node.fields) ? node.fields : [];
      if (named.length > 0) return named.some(hidden);
      // One that names none reads every search field of the record.
      return base !== '' || options.searchFields === undefined
        ? true
        : options.searchFields.some(field => underWithheld(field, withholds));
    }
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
  options: MaskOptions,
): ToolJsonValue {
  if (Array.isArray(said))
    return said.map(each => masked(each, withholds, base, options));
  if (!isRecord(said)) {
    if (typeof said === 'number') return Number.isFinite(said) ? said : null;
    return typeof said === 'string' || typeof said === 'boolean' ? said : null;
  }
  const condition = typeof said.op === 'string';
  const hides = condition && reachesWithheld(said, base, withholds, options);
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
      shown[key] = masked(
        value,
        withholds,
        key === 'predicate' ? inner : base,
        options,
      );
  }
  return shown;
}

/** `said` with every condition on a withheld path saying `withheld: true` in place of its operands. */
export function maskConditions(
  said: unknown,
  withholds: WithholdsPath,
  options: MaskOptions = {},
): ToolJsonValue {
  return masked(said, withholds, '', options);
}
