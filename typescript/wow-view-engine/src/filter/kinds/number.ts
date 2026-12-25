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
import type { FilterOperatorName } from '../../model/index.js';
import { issue, readValue, type FieldKind } from '../fieldKind.js';
import { OPERATOR_TEXT } from '../operatorWords.js';
import {
  isNumberRange,
  isOrderedRange,
  readNumber,
  type NumberValue,
} from '../values.js';
import {
  compilePresence,
  describePresenceParts,
  isPresenceOperator,
  PRESENCE_OPERATORS,
} from './presence.js';
import { FilterOperators } from '../../model/index.js';

const MULTI_VALUE: readonly FilterOperatorName[] = [
  FilterOperators.IN,
  FilterOperators.NOT_IN,
];

export const numberFieldKind: FieldKind = {
  id: 'number',
  operators: [
    FilterOperators.EQ,
    FilterOperators.NE,
    FilterOperators.GT,
    FilterOperators.GTE,
    FilterOperators.LT,
    FilterOperators.LTE,
    FilterOperators.BETWEEN,
    FilterOperators.IN,
    FilterOperators.NOT_IN,
    ...PRESENCE_OPERATORS,
  ],
  defaultOperator: FilterOperators.EQ,

  emptyValue(operator) {
    if (MULTI_VALUE.includes(operator)) return [];
    // `0` and `[0, 0]` are real conditions, and a row the user has only just
    // added has not asked for either.
    return null;
  },

  validate({ value, operator, path, field }) {
    if (isPresenceOperator(operator)) return [];

    const valid = (item: unknown) => readNumber(item, field) !== undefined;
    if (operator === FilterOperators.BETWEEN) {
      if (!isNumberRange(value) || !value.every(valid))
        return [issue('filter.value.expected-number-range', path)];
      // Two numbers the wrong way round is the same mistake a date range
      // makes, and it reads as the same sentence.
      if (!isOrderedRange(value))
        return [issue('filter.value.inverted-range', path)];
      return [];
    }

    if (MULTI_VALUE.includes(operator)) {
      if (!Array.isArray(value) || !value.every(valid))
        return [issue('filter.value.expected-number-list', path)];
      if (value.length === 0) return [issue('filter.value.required', path)];
      return [];
    }

    if (!valid(value)) return [issue('filter.value.expected-number', path)];
    return [];
  },

  // Each number goes as `readNumber` reads it (#9015): a value a double
  // holds is the `number`, whatever it was held as — a group key `'42'`
  // pressed on a board, a text a board's filter handed a field the source
  // reads as doubles — and one it cannot hold keeps its digits on a field
  // the source reads exactly, which wow-client writes as the number.
  compile({ leaf, field }): FilterExpression {
    const presence = compilePresence(field.name, leaf.operator);
    if (presence) return presence;

    const name = field.name;
    const one = (value: unknown) => readNumber(value, field) as NumberValue;
    const each = (value: unknown) => (value as unknown[]).map(one);
    switch (leaf.operator) {
      case FilterOperators.BETWEEN: {
        const [lower, upper] = each(leaf.value);
        return filter.between(name, lower, upper);
      }
      case FilterOperators.IN:
        return filter.isIn(name, each(leaf.value));
      case FilterOperators.NOT_IN:
        return filter.notIn(name, each(leaf.value));
      case FilterOperators.NE:
        return filter.ne(name, one(leaf.value));
      case FilterOperators.GT:
        return filter.gt(name, one(leaf.value));
      case FilterOperators.GTE:
        return filter.gte(name, one(leaf.value));
      case FilterOperators.LT:
        return filter.lt(name, one(leaf.value));
      case FilterOperators.LTE:
        return filter.lte(name, one(leaf.value));
      default:
        return filter.eq(name, one(leaf.value));
    }
  },

  editor(operator, field) {
    if (isPresenceOperator(operator)) return { input: 'none' };
    const exact =
      field.exactNumbers === 'integer' || field.exactNumbers === 'decimal'
        ? { exactNumbers: field.exactNumbers }
        : {};
    if (operator === FilterOperators.BETWEEN)
      return { input: 'number', range: true, ...exact };
    return {
      input: 'number',
      multiple: MULTI_VALUE.includes(operator),
      ...exact,
    };
  },

  // A summary line describes what is in force, and a value this kind cannot
  // read is not in force. Saying only the field's name is honest; "Qty o ~ o"
  // — which is what a string spread into two bounds reads as — is not.
  describe({ leaf, field }) {
    const presence = describePresenceParts(leaf.operator, field);
    if (presence) return presence;
    // What is in force, as it goes on the wire: a value past what a double
    // holds as its digits on a field read exactly, never rounded (#9015).
    const shown = (value: unknown) => readNumber(value, field);
    if (leaf.operator === FilterOperators.BETWEEN) {
      if (!isNumberRange(leaf.value))
        return { text: field.label, value: { kind: 'blank' } };
      const [lower, upper] = leaf.value.map(shown);
      if (lower === undefined || upper === undefined)
        return { text: field.label, value: { kind: 'blank' } };
      return {
        text: `${field.label} ${lower} ~ ${upper}`,
        value: { kind: 'range', from: lower, to: upper },
      };
    }
    if (Array.isArray(leaf.value)) {
      const values = readValue<unknown[]>(leaf.value).map(
        value => (shown(value) ?? value) as string | number,
      );
      return {
        text: `${field.label} ${OPERATOR_TEXT[leaf.operator]} ${values.join(', ')}`,
        value: { kind: 'list', values },
      };
    }
    const value = shown(leaf.value);
    if (value === undefined)
      return { text: field.label, value: { kind: 'blank' } };
    return {
      text: `${field.label} ${OPERATOR_TEXT[leaf.operator]} ${value}`,
      value: { kind: 'text', value },
    };
  },
};
