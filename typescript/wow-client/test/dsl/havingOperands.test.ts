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
 * A `having` operand is a finite number or a number's exact text in JSON's
 * number grammar (#9037), the grammar `filterNumbers` writes a filter's
 * operand unquoted in; each builder and `aggregation.query()` refuse any
 * other string where they refuse a number that is not finite.
 */

import { describe, expect, it } from 'vitest';
import {
  HavingExpressionType,
  aggregation,
  type HavingExpression,
} from '../../src/dsl.js';

const having = aggregation.having;
const PAST = '9007199254740993';

/** A query of a counted metric `m`, grouped, with `expression` as its having. */
function query(expression: HavingExpression) {
  return aggregation.query({
    groupBy: [aggregation.terms('state.status', 'status')],
    metrics: [aggregation.count('m')],
    having: expression,
  });
}

/** Strings that are no number's exact text: a locale's, grouped, signed, spaced, padded, named. */
const MALFORMED = [
  '',
  ' 1',
  '1 ',
  '+1',
  '01',
  '1.',
  '.5',
  '1,000',
  '1_000',
  '1,5',
  '0x10',
  '1e',
  'NaN',
  'Infinity',
  '-',
  '١',
];

describe("a having operand given as a number's exact text", () => {
  it('is kept as given by every operator, a range and a list', () => {
    for (const build of [
      having.eq,
      having.ne,
      having.gt,
      having.gte,
      having.lt,
      having.lte,
    ]) {
      expect(build('m', PAST)).toMatchObject({ value: PAST });
    }
    expect(having.between('m', '-1.5e3', PAST)).toEqual({
      type: HavingExpressionType.BETWEEN,
      metric: 'm',
      lower: '-1.5e3',
      upper: PAST,
    });
    expect(having.isIn('m', [1, PAST, '0', '-0.25'])).toEqual({
      type: HavingExpressionType.IN,
      metric: 'm',
      values: [1, PAST, '0', '-0.25'],
    });
    expect(() => query(having.gte('m', PAST))).not.toThrow();
  });

  it.each(MALFORMED)('is refused when it is no number: %j', text => {
    expect(() => having.gte('m', text)).toThrow(
      new TypeError(
        "having condition [m] value must be a number's exact text.",
      ),
    );
    expect(() => having.between('m', text, 1)).toThrow(
      new TypeError("having between [m] bounds must be numbers' exact texts."),
    );
    expect(() => having.isIn('m', [1, text])).toThrow(
      new TypeError("having in [m] values must be numbers' exact texts."),
    );
    // A hand-built tree is refused by aggregation.query() the same way.
    expect(() =>
      query({
        type: HavingExpressionType.CONDITION,
        metric: 'm',
        operator: 'gte',
        value: text,
      }),
    ).toThrow("having condition [m] value must be a number's exact text.");
    expect(() =>
      query({
        type: HavingExpressionType.BETWEEN,
        metric: 'm',
        lower: 1,
        upper: text,
      }),
    ).toThrow("having between [m] bounds must be numbers' exact texts.");
    expect(() =>
      query({ type: HavingExpressionType.IN, metric: 'm', values: [text] }),
    ).toThrow("having in [m] values must be numbers' exact texts.");
  });

  it("is refused past a double's range, as the service refuses it", () => {
    expect(() => having.gt('m', '1e400')).toThrow(
      new TypeError('having condition [m] value must be finite.'),
    );
    expect(() => having.between('m', '-1e400', 1)).toThrow(
      new TypeError('having between [m] bounds must be finite.'),
    );
    expect(() => having.isIn('m', ['1e400'])).toThrow(
      new TypeError('having in [m] values must be finite.'),
    );
  });

  it('orders a range in doubles, as the service does', () => {
    // 2^53 + 1 to 2^53 is one double: admitted, and it matches nothing.
    expect(() => having.between('m', PAST, '9007199254740992')).not.toThrow();
    expect(() =>
      query({
        type: HavingExpressionType.BETWEEN,
        metric: 'm',
        lower: PAST,
        upper: 9007199254740992,
      }),
    ).not.toThrow();
    expect(() => having.between('m', '2', 1)).toThrow(
      new TypeError(
        'having between [m] lower bound must not exceed upper bound.',
      ),
    );
  });

  it('refuses a number that is not finite, and a value that is neither, as before', () => {
    expect(() => having.eq('m', Number.NaN)).toThrow(
      new TypeError('having condition [m] value must be finite.'),
    );
    expect(() => having.eq('m', null as unknown as number)).toThrow(
      new TypeError('having condition [m] value must be finite.'),
    );
    expect(() => having.between('m', 1, Infinity)).toThrow(
      new TypeError('having between [m] bounds must be finite.'),
    );
    expect(() => having.isIn('m', [1, Number.NaN])).toThrow(
      new TypeError('having in [m] values must be finite.'),
    );
    expect(() => having.isIn('m', [])).toThrow(
      new TypeError('having in [m] values must not be empty.'),
    );
    // A list whose first item is a hole is empty to the builder, as before.
    const holed: number[] = [];
    holed[1] = 1;
    expect(() => having.isIn('m', holed)).toThrow(
      new TypeError('having in [m] values must not be empty.'),
    );
  });
});
