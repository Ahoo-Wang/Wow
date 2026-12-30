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

import {
  FilterOperator,
  HavingExpressionType,
  QueryValueTypes,
} from '@ahoo-wang/wow-client/dsl';
import type { FieldLookup, ModelField } from '@ahoo-wang/wow-client/spi';
import { toToolJsonValue } from '../core/budget.js';
import type { ToolJsonObject } from '../core/contract.js';
import { elementScopesOf, innerElementScope } from '../core/elementScope.js';
import { LOGICAL_OPS } from './descriptorValidation.js';
import { isWide, roundedIssue } from './exactNumbers.js';
import {
  isPlainObject,
  resolveFieldForProtection,
  scopedFieldPath,
} from './fieldLookup.js';
import { toolError } from './registryErrors.js';

/**
 * The JSON numbers a query compares with, judged before they are sent: a
 * model's went through the host's `JSON.parse`, which may have lost digits, and
 * a condition on another number answers another question without a word. Which
 * may have is read from the field a condition is on; every metric a `having`
 * names is an exact number.
 */

/** Why a number of a query is not sent. */
interface OperandIssue {
  readonly text: string;
  /** What to send instead. */
  readonly hint: string;
}

/** The most a whole JSON number may be and still be the one that was written. */
const WIDEST = Number.MAX_SAFE_INTEGER;

/** What the descriptions of a query's conditions say of the numbers in them. */
export const EXACT_OPERANDS = `On int64/bigint/decimal fields and in having, pass the digits as a string ("19.90"). A JSON number is refused unless it is a whole number up to ${WIDEST}. Fields marked exactNumber: false take plain numbers.`;

const DIGITS_HINT = `Pass the digits as a string, such as "19.90", in having and on int64, bigint and decimal fields. A JSON number is taken there only when it is a whole number up to ${WIDEST}.`;

const EXPRESSION_HINT = `Keep the numbers of an expression within ${WIDEST}, or put the condition on the field itself.`;

const UNKNOWN_HINT =
  'Call catalog_discover(action: "model_descriptor") for the types of the field, and compare it with a value of one of them.';

const WHOLE_HINT =
  'Compare a field of whole numbers with a whole number: for a bound between two of them give the nearest, such as gte 2 for gt 1.5.';

const FINITE_HINT =
  'Give a finite number, or leave the condition out: no text stands for one that is not.';

/** The types of `having` over others, their `operands`. */
const LOGICAL_HAVING: ReadonlySet<unknown> = new Set([
  HavingExpressionType.AND,
  HavingExpressionType.OR,
]);

/**
 * Why `value` is not sent where it is NaN or an infinity, from a host's own
 * code or from digits too many for a double (`1e999`): JSON would carry it as
 * `null`, which is another condition.
 */
function finiteIssue(value: unknown, what: string): OperandIssue | undefined {
  return typeof value === 'number' && !Number.isFinite(value)
    ? {
        text: `${what} is not a finite number, and JSON has no way to send it.`,
        hint: FINITE_HINT,
      }
    : undefined;
}

/** Whether `field` holds numbers whose digits a double may not hold, and no text. */
function isExactField(field: ModelField): boolean {
  if (field.exactNumber !== undefined) return field.exactNumber;
  return (
    !field.types.includes(QueryValueTypes.STRING) &&
    (field.types.includes(QueryValueTypes.INTEGER) ||
      field.types.includes(QueryValueTypes.DECIMAL))
  );
}

/** Why `value`, compared with `field`, which the query names `path`, is not sent. */
function fieldIssue(
  value: unknown,
  field: ModelField | undefined,
  path: string,
): OperandIssue | undefined {
  if (typeof value !== 'number' || Number.isSafeInteger(value))
    return undefined;
  if (!Number.isFinite(value))
    return finiteIssue(value, `The number compared with field "${path}"`);
  if (field !== undefined && isExactField(field)) {
    const whole = Number.isInteger(value);
    // A fraction on whole numbers has lost nothing: it is of the wrong type,
    // and its digits as a string would be refused as well.
    return whole || field.types.includes(QueryValueTypes.DECIMAL)
      ? { text: roundedIssue(path, whole), hint: DIGITS_HINT }
      : {
          text: `Field "${path}" takes a whole number, and is compared with a fraction.`,
          hint: WHOLE_HINT,
        };
  }
  if (field?.exactNumber === false || !isWide(value)) return undefined;
  return field?.types.length === 1 && field.types[0] === QueryValueTypes.STRING
    ? { text: roundedIssue(path, true, 'text'), hint: DIGITS_HINT }
    : {
        text: `The number compared with field "${path}" is beyond ${WIDEST} and may have lost digits already, and the field is not known to hold numbers alone.`,
        hint: UNKNOWN_HINT,
      };
}

/** Why a number of an expression, which a service computes in doubles, is not sent. */
function doubleIssue(value: unknown, what: string): OperandIssue | undefined {
  return typeof value === 'number' && isWide(value)
    ? {
        text: `${what} is beyond ${WIDEST}: a service computes an expression in double precision, where it may be another number.`,
        hint: EXPRESSION_HINT,
      }
    : finiteIssue(value, what);
}

/** Adds what is wrong with the constants of `expression`, at `path`, to `issues`. */
function visitExpression(
  expression: unknown,
  path: string,
  issues: (OperandIssue | undefined)[],
): void {
  if (!isPlainObject(expression)) return;
  if (expression.type === 'constant')
    issues.push(doubleIssue(expression.value, `The constant at "${path}"`));
  visitExpression(expression.left, `${path}.left`, issues);
  visitExpression(expression.right, `${path}.right`, issues);
}

function visitFilter(
  node: unknown,
  lookup: FieldLookup,
  scope: string | undefined,
  issues: (OperandIssue | undefined)[],
): void {
  if (!isPlainObject(node)) return;
  const { op, field } = node;
  // By `op`, as it is read: `operands` beside a comparison are none of its.
  if (LOGICAL_OPS.has(op)) {
    if (!Array.isArray(node.operands)) return;
    for (const operand of node.operands)
      visitFilter(operand, lookup, scope, issues);
  } else if (op === 'not') {
    visitFilter(node.operand ?? node.filter, lookup, scope, issues);
  } else if (op === FilterOperator.EXPRESSION) {
    issues.push(doubleIssue(node.value, 'The "value" of an expression filter'));
    visitExpression(node.expression, 'expression', issues);
  } else if (typeof field === 'string') {
    if (op === FilterOperator.ELEMENT_MATCH) {
      const within = scopedFieldPath(field, scope);
      visitFilter(node.predicate, lookup, within, issues);
      return;
    }
    const known = resolveFieldForProtection(lookup, field, scope);
    const operands = [
      node.value,
      ...(Array.isArray(node.values) ? node.values : []),
      node.lowerBound,
      node.upperBound,
    ];
    for (const operand of operands)
      issues.push(fieldIssue(operand, known, field));
  }
}

function visitHaving(
  node: unknown,
  path: string,
  issues: (OperandIssue | undefined)[],
): void {
  if (!isPlainObject(node)) return;
  if (LOGICAL_HAVING.has(node.type)) {
    if (!Array.isArray(node.operands)) return;
    node.operands.forEach((operand, index) =>
      visitHaving(operand, `${path}.operands[${index}]`, issues),
    );
    return;
  }
  const operands: readonly (readonly [string, unknown])[] = [
    ['value', node.value],
    ['lower', node.lower],
    ['upper', node.upper],
    ...(Array.isArray(node.values)
      ? node.values.map((value, index) => [`values[${index}]`, value] as const)
      : []),
  ];
  for (const [name, value] of operands) {
    if (typeof value === 'number' && !Number.isSafeInteger(value))
      issues.push(
        finiteIssue(value, `The number at "${path}.${name}"`) ?? {
          text: roundedIssue(`${path}.${name}`, Number.isInteger(value)),
          hint: DIGITS_HINT,
        },
      );
  }
}

/** The refusal of a query for `issues`, each said once, or `undefined` for none. */
function refusalOf(
  issues: readonly (OperandIssue | undefined)[],
): ToolJsonObject | undefined {
  const found = issues.filter(issue => issue !== undefined);
  if (found.length === 0) return undefined;
  const texts = [...new Set(found.map(issue => issue.text))];
  return toToolJsonValue(
    toolError('validation_failed', texts.join(' '), {
      details: { issues: texts },
      hints: [...new Set(found.map(issue => issue.hint))],
    }),
  ) as ToolJsonObject;
}

/**
 * Why a query of `filter` is not sent, where a number it compares with may
 * have lost digits. The access checks go first: a protected field is refused
 * for what it is, whatever it is compared with.
 */
export function filterNumberRefusal(
  filter: unknown,
  lookup: FieldLookup,
): ToolJsonObject | undefined {
  const issues: (OperandIssue | undefined)[] = [];
  visitFilter(filter, lookup, undefined, issues);
  return refusalOf(issues);
}

/** The parts of an aggregation that hold numbers, as they were given. */
export interface AggregateNumbers {
  readonly filter: unknown;
  readonly elements: readonly { path: string; filter?: unknown }[] | undefined;
  readonly groupBy: unknown;
  readonly metrics: readonly unknown[];
  readonly having: unknown;
}

/** {@link filterNumberRefusal} of a whole aggregation: its conditions, its expressions and its `having`. */
export function aggregateNumberRefusal(
  { filter, elements, groupBy, metrics, having }: AggregateNumbers,
  lookup: FieldLookup,
): ToolJsonObject | undefined {
  const issues: (OperandIssue | undefined)[] = [];
  const scopes = elementScopesOf(elements);
  const inner = innerElementScope(elements);
  visitFilter(filter, lookup, undefined, issues);
  elements?.forEach((element, index) =>
    visitFilter(element.filter, lookup, scopes[index], issues),
  );
  for (const [name, parts] of [
    ['groupBy', groupBy],
    ['metrics', metrics],
  ] as const) {
    if (!Array.isArray(parts)) continue;
    parts.forEach((part, index) => {
      if (!isPlainObject(part)) return;
      visitFilter(part.filter, lookup, inner, issues);
      visitExpression(part.expression, `${name}[${index}].expression`, issues);
    });
  }
  visitHaving(having, 'having', issues);
  return refusalOf(issues);
}
