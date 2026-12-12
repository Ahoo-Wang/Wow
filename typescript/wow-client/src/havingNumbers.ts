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

import type { HavingExpressionType } from './dsl/aggregation/index.js';
import type { TextNumbers } from './exactJson.js';
import { isJsonNumber } from './jsonNumber.js';
import { recordNumbers } from './recordNumbers.js';

const CONDITION: HavingExpressionType = 'condition';
const BETWEEN: HavingExpressionType = 'between';
const IN: HavingExpressionType = 'in';
const LOGICAL: ReadonlySet<unknown> = new Set<HavingExpressionType>([
  'and',
  'or',
]);

/** The mark of an operand that goes on the wire as the number it spells. */
function exact(operand: unknown): true | undefined {
  return typeof operand === 'string' && isJsonNumber(operand)
    ? true
    : undefined;
}

/** The marks of each item of `items` by its index, those that mark something. */
function indexed(
  items: unknown,
  marks: (item: unknown) => TextNumbers | undefined,
): TextNumbers | undefined {
  return Array.isArray(items)
    ? recordNumbers(
        Object.fromEntries(
          items.map((item, index) => [String(index), marks(item)]),
        ),
      )
    : undefined;
}

/**
 * The marks of a query's `having` that write each operand given as a
 * number's exact text (`'9007199254740993'`) as the number it spells
 * (internal, #9037): a condition's `value`, a range's `lower` and `upper`,
 * each of a list's `values`, through `and` and `or`. Every metric a `having`
 * names is a number, so its operand always is, whatever the records' marks;
 * a `number` operand is written as `JSON.stringify` writes it. An operand
 * that is no JSON number is not marked, and stays a string: only
 * `stringifyJson`'s grammar is ever written unquoted. `undefined` when
 * nothing is marked.
 *
 * @param having - The query's `having`, as it is sent
 */
export function havingNumbers(having: unknown): TextNumbers | undefined {
  if (typeof having !== 'object' || having === null) return undefined;
  const expression = having as Record<string, unknown>;
  const { type } = expression;
  if (type === CONDITION)
    return recordNumbers({ value: exact(expression.value) });
  if (type === BETWEEN)
    return recordNumbers({
      lower: exact(expression.lower),
      upper: exact(expression.upper),
    });
  if (type === IN)
    return recordNumbers({ values: indexed(expression.values, exact) });
  if (LOGICAL.has(type))
    return recordNumbers({
      operands: indexed(expression.operands, havingNumbers),
    });
  return undefined;
}
