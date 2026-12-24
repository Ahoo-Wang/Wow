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
import { marksNumberAt } from './numberPaths.js';
import {
  exactOperand,
  indexedNumbers,
  recordNumbers,
} from './recordNumbers.js';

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
  if (LOGICAL.has(op))
    return recordNumbers({
      operands: indexedNumbers(expression.operands, operand =>
        filterNumbers(operand, records, prefix),
      ),
    });
  if (typeof field !== 'string') return undefined;
  if (op === ELEMENT_MATCH)
    return recordNumbers({
      predicate: filterNumbers(
        expression.predicate,
        records,
        `${prefix}${field}.`,
      ),
    });
  if (!marksNumberAt(records, `${prefix}${field}`)) return undefined;
  if (ONE_OPERAND.has(op))
    return recordNumbers({ value: exactOperand(expression.value) });
  if (OPERAND_LIST.has(op))
    return recordNumbers({
      values: indexedNumbers(expression.values, exactOperand),
    });
  if (op === BETWEEN)
    return recordNumbers({
      lowerBound: exactOperand(expression.lowerBound),
      upperBound: exactOperand(expression.upperBound),
    });
  return undefined;
}
