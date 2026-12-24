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
import {
  DEFAULT_STRING_COMPARISON,
  FilterOperators,
  type FilterOperatorName,
} from '../../model/index.js';
import { issue, readValue, type FieldKind } from '../fieldKind.js';
import { isNonBlankString } from '../values.js';
import { BLANK_TEXT, OPERATOR_TEXT } from '../operatorWords.js';
import {
  compilePresence,
  describePresenceParts,
  isPresenceOperator,
  PRESENCE_OPERATORS,
} from './presence.js';

const MULTI_VALUE: readonly FilterOperatorName[] = [
  FilterOperators.IN,
  FilterOperators.NOT_IN,
];

function isEmptyStringOperator(operator: FilterOperatorName): boolean {
  return (
    operator === FilterOperators.IS_EMPTY_STRING ||
    operator === FilterOperators.IS_NOT_EMPTY_STRING
  );
}

const shownText = (value: string): string =>
  value === '' ? BLANK_TEXT : value;

export const stringFieldKind: FieldKind = {
  id: 'string',
  operators: [
    FilterOperators.EQ,
    FilterOperators.NE,
    FilterOperators.CONTAINS,
    FilterOperators.STARTS_WITH,
    FilterOperators.ENDS_WITH,
    FilterOperators.IN,
    FilterOperators.NOT_IN,
    FilterOperators.IS_EMPTY_STRING,
    FilterOperators.IS_NOT_EMPTY_STRING,
    ...PRESENCE_OPERATORS,
  ],
  defaultOperator: FilterOperators.EQ,
  singleString: true,

  emptyValue(operator) {
    if (MULTI_VALUE.includes(operator)) return [];
    return '';
  },

  isBlank({ value, operator }) {
    if (
      isPresenceOperator(operator) ||
      operator === FilterOperators.IS_EMPTY_STRING ||
      operator === FilterOperators.IS_NOT_EMPTY_STRING
    )
      return false;
    if (value === null || value === undefined) return true;
    if (typeof value === 'string') return value.trim().length === 0;
    if (Array.isArray(value)) return value.length === 0;
    return false;
  },

  validate({ value, operator, path }) {
    if (isPresenceOperator(operator) || isEmptyStringOperator(operator))
      return [];

    if (MULTI_VALUE.includes(operator)) {
      if (!Array.isArray(value) || !value.every(isNonBlankString))
        return [issue('filter.value.expected-string-list', path)];
      if (value.length === 0) return [issue('filter.value.required', path)];
      return [];
    }

    if (!isNonBlankString(value))
      return [issue('filter.value.expected-string', path)];
    return [];
  },

  compile({ leaf, field }): FilterExpression {
    const presence = compilePresence(field.name, leaf.operator);
    if (presence) return presence;

    const name = field.name;
    // Text matching is a search, so it ignores case unless the definition
    // says the field's case carries meaning.
    const comparison = field.stringComparison ?? DEFAULT_STRING_COMPARISON;
    switch (leaf.operator) {
      case FilterOperators.IS_EMPTY_STRING:
        return filter.isEmptyString(name);
      case FilterOperators.IS_NOT_EMPTY_STRING:
        return filter.isNotEmptyString(name);
      case FilterOperators.IN:
        return filter.isIn(name, leaf.value as string[]);
      case FilterOperators.NOT_IN:
        return filter.notIn(name, leaf.value as string[]);
      case FilterOperators.NE:
        return filter.ne(name, leaf.value as string);
      case FilterOperators.CONTAINS:
        return filter.contains(name, leaf.value as string, comparison);
      case FilterOperators.STARTS_WITH:
        return filter.startsWith(name, leaf.value as string, comparison);
      case FilterOperators.ENDS_WITH:
        return filter.endsWith(name, leaf.value as string, comparison);
      default:
        return filter.eq(name, leaf.value as string);
    }
  },

  editor(operator) {
    if (isPresenceOperator(operator) || isEmptyStringOperator(operator))
      return { input: 'none' };
    return { input: 'text', multiple: MULTI_VALUE.includes(operator) };
  },

  describe({ leaf, field }) {
    const presence = describePresenceParts(leaf.operator, field);
    if (presence) return presence;
    if (isEmptyStringOperator(leaf.operator))
      return {
        text: `${field.label} ${OPERATOR_TEXT[leaf.operator]}`,
        value: { kind: 'none' },
      };
    if (Array.isArray(leaf.value)) {
      const values = readValue<string[]>(leaf.value);
      return {
        text: `${field.label} ${OPERATOR_TEXT[leaf.operator]} ${values.map(shownText).join(', ')}`,
        value: { kind: 'list', values },
      };
    }
    // Not text: no condition this kind can read, so name only the field.
    if (typeof leaf.value !== 'string')
      return { text: field.label, value: { kind: 'blank' } };
    return {
      text: `${field.label} ${OPERATOR_TEXT[leaf.operator]} ${shownText(leaf.value)}`,
      value: { kind: 'text', value: leaf.value },
    };
  },
};
