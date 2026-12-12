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

import type { FilterOperator } from './dsl/filter/operator.js';
import type { TextNumbers } from './exactJson.js';
import { isJsonNumber } from './jsonNumber.js';
import { marksNumberAt } from './numberPaths.js';

/** The operators whose one operand is `value`. */
export const ONE_OPERAND: ReadonlySet<string> = new Set<FilterOperator>([
  'eq',
  'ne',
  'gt',
  'gte',
  'lt',
  'lte',
]);

/** The operators whose operands are `values`. */
export const OPERAND_LIST: ReadonlySet<string> = new Set<FilterOperator>([
  'in',
  'not-in',
  'contains-all',
]);

/** The operators over other expressions, their `operands`. */
export const LOGICAL: ReadonlySet<string> = new Set<FilterOperator>([
  'and',
  'or',
  'nor',
]);

/** The operator whose `predicate` reads the fields of an array's element. */
export const ELEMENT_MATCH: FilterOperator = 'element-match';

/** The operator whose operands are `lowerBound` and `upperBound`. */
export const BETWEEN: FilterOperator = 'between';

/** An operand that goes on the wire as the number it spells. */
function exact(operand: unknown): boolean {
  return typeof operand === 'string' && isJsonNumber(operand);
}

/** `marks` of the members named, those that are given. */
function members(
  entries: readonly (readonly [string, TextNumbers | undefined])[],
): TextNumbers | undefined {
  const marked = entries.filter(
    (entry): entry is readonly [string, TextNumbers] => entry[1] !== undefined,
  );
  return marked.length === 0 ? undefined : Object.fromEntries(marked);
}

/**
 * The marks of a query's filter that write its operands as exact numbers
 * (internal, #7320): an operand of a comparison (`value`, each of
 * `values`, `BETWEEN`'s bounds), through `and`, `or`, `nor` and an
 * `element-match`'s predicate, on a field the records' marks read as exact
 * text, when the operand is such a text. A key a record was read with
 * (`'9007199254740993'`) then goes back as the number the server compares
 * the field with, where it went as a string the server refused. An
 * operand that is no JSON number is not marked, and stays a string: only
 * {@link stringifyJson}'s grammar is ever written unquoted, and it checks
 * it again. `undefined` when nothing is marked.
 *
 * @param filter - The query's filter, as it is sent
 * @param records - The marks of the records the query reads
 * @param prefix - The path of the element a predicate's fields are of
 */
export function filterNumbers(
  filter: unknown,
  records: TextNumbers | undefined,
  prefix = '',
): TextNumbers | undefined {
  if (records === undefined || typeof filter !== 'object' || filter === null)
    return undefined;
  const expression = filter as Record<string, unknown>;
  const { op, field } = expression;
  if (typeof op !== 'string') return undefined;
  if (LOGICAL.has(op) && Array.isArray(expression.operands)) {
    const operands = members(
      expression.operands.map(
        (operand, index) =>
          [String(index), filterNumbers(operand, records, prefix)] as const,
      ),
    );
    return operands === undefined ? undefined : { operands };
  }
  if (typeof field !== 'string') return undefined;
  if (op === ELEMENT_MATCH) {
    const predicate = filterNumbers(
      expression.predicate,
      records,
      `${prefix}${field}.`,
    );
    return predicate === undefined ? undefined : { predicate };
  }
  if (!marksNumberAt(records, `${prefix}${field}`)) return undefined;
  if (ONE_OPERAND.has(op))
    return exact(expression.value) ? { value: true } : undefined;
  if (OPERAND_LIST.has(op) && Array.isArray(expression.values)) {
    const values = members(
      expression.values.map(
        (operand, index) =>
          [String(index), exact(operand) ? true : undefined] as const,
      ),
    );
    return values === undefined ? undefined : { values };
  }
  if (op === BETWEEN)
    return members([
      ['lowerBound', exact(expression.lowerBound) ? true : undefined],
      ['upperBound', exact(expression.upperBound) ? true : undefined],
    ]);
  return undefined;
}
