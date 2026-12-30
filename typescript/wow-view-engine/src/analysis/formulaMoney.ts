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
  currencyPathOf,
  isValueMetric,
  numberFormatOf,
  type AggregationExpressionOperatorName,
  type AnalysisExpression,
  type AnalysisMetric,
  type DataViewDefinition,
  type FieldDefinition,
  AggregationExpressionOperators,
  AggregationExpressionTypes,
  AggregationFunctions,
  AggregationMetricTypes,
} from '../model/index.js';
import type { AnalysisScope } from './capability.js';
import { allowsMetricFilterField } from './metricFilterField.js';

/**
 * How many times over a number is in a currency: 1 for an amount, 2 for an
 * amount times an amount or a variance of amounts, −1 for a count per amount.
 * The lowest and the highest of its terms, which differ in a sum of unlike
 * ones, such as an amount plus its square. Only a number whose every term is
 * at 1 (`isAmount`) is written in the currency; at any other power it still
 * adds and compares with its like in one currency alone.
 */
export interface CurrencyPower {
  readonly low: number;
  readonly high: number;
}

/** An amount: once over, every term alike. */
export const ONCE: CurrencyPower = { low: 1, high: 1 };

/** In no currency, or in no one of them. */
export const NEVER: CurrencyPower = { low: 0, high: 0 };

/** Whether a number is an amount: once over in its currency, and no more. */
export function isAmount({ low, high }: CurrencyPower): boolean {
  return low === 1 && high === 1;
}

/**
 * The power of a currency on both sides once `operator` puts them together:
 * a product adds them, a quotient takes them away, a sum has the terms of both.
 */
export function powerAfter(
  operator: AggregationExpressionOperatorName,
  left: CurrencyPower,
  right: CurrencyPower,
): CurrencyPower {
  switch (operator) {
    case AggregationExpressionOperators.MULTIPLY:
      return { low: left.low + right.low, high: left.high + right.high };
    case AggregationExpressionOperators.DIVIDE:
      return { low: left.low - right.high, high: left.high - right.low };
    default:
      return {
        low: Math.min(left.low, right.low),
        high: Math.max(left.high, right.high),
      };
  }
}

/** Whether a metric's number is in the square of the unit it reads. */
function isSquared(metric: AnalysisMetric): boolean {
  return (
    metric.type === AggregationMetricTypes.NUMERIC &&
    metric.function === AggregationFunctions.VARIANCE
  );
}

/**
 * How many times over a metric that is in a currency is in it, as far as it
 * says without its fields: once, a variance twice. A product or a quotient of
 * two fields is not to be told, since either may be a plain quantity: it has
 * every power it may be in, so it is neither written as an amount nor
 * cancelled by one.
 */
export function powerAlone(metric: AnalysisMetric): CurrencyPower {
  const { low, high } = powersOf(measuredBy(metric));
  // Being in a currency at all, it is in it no zero times.
  const power =
    low === 0 && high === 0
      ? ONCE
      : { low: low === 0 ? 1 : low, high: high === 0 ? -1 : high };
  return isSquared(metric)
    ? powerAfter(AggregationExpressionOperators.MULTIPLY, power, power)
    : power;
}

/** The powers a formula may be in, each of its fields being money or not. */
function powersOf(expression: AnalysisExpression | undefined): CurrencyPower {
  if (!expression || typeof expression !== 'object') return NEVER;
  if (expression.type === AggregationExpressionTypes.FIELD)
    return { low: 0, high: 1 };
  return expression.type === AggregationExpressionTypes.BINARY
    ? powerAfter(
        expression.operator,
        powersOf(expression.left),
        powersOf(expression.right),
      )
    : NEVER;
}

/**
 * What a metric's number has to do with money whose currency each record
 * holds (`rowMoneyOf`): 「单价 × 数量」 is in the record's currency, as
 * 「单价」 is, and adding it up over records in several currencies adds
 * unlike amounts just the same.
 */
export interface RowMoney extends CurrencyPower {
  /**
   * Every field the number is computed from, as the config spells a field:
   * a record that lacks one of them adds nothing to the metric.
   */
  readonly operands: readonly string[];
  /** The fields holding its currencies, as the config spells a field. */
  readonly currencies: readonly string[];
  /** The fixed currencies it is computed with beside them, by ISO 4217 code. */
  readonly fixed: readonly string[];
  /**
   * Whether one record's own number already combines different currencies —
   * two currency fields, one and a fixed currency, or two fixed ones (then
   * `currencies` is empty) — so no grouping separates them. It is in no one
   * of them, so its power is 0.
   */
  readonly crossed: boolean;
}

/** One currency in a value, with the powers its terms hold it in. */
export interface CurrencyUse extends CurrencyPower {
  /** The currency field, or the code of a fixed currency. */
  readonly name: string;
  readonly fixed: boolean;
}

/** The currencies an expression's value is in, by currency. */
export interface Uses {
  readonly held: ReadonlyMap<string, CurrencyUse>;
  /** The currencies a sum or a difference mixed: no division undoes that. */
  readonly mixed: ReadonlyMap<string, CurrencyUse>;
}

const NONE: ReadonlyMap<string, CurrencyUse> = new Map();

/** A plain number: a constant, a time between two moments, a quantity. */
export const PLAIN: Uses = { held: NONE, mixed: NONE };

/** What tells a field's currency, by the field's name as a config spells it. */
export type MoneyFieldOf = (
  name: string,
) => Pick<FieldDefinition, 'numberFormat' | 'numeric'> | undefined;

/**
 * The money of `metric` whose currency each record holds, or `null` where
 * its number is in no record's currency: a count, a distinct count, a
 * derived metric (its operands say), a field in no currency, a number in one
 * fixed currency alone, and a formula whose currency cancels out — 「单价 ÷
 * 成本」, both in one record's currency, is a ratio whichever it is.
 *
 * A formula is followed as a unit is through arithmetic: a product adds the
 * powers of a currency and a quotient takes them away; a sum keeps the
 * currency of its terms, a plain number beside an amount counting as an
 * amount in the same one. Terms in different currencies are `crossed`, and
 * so is whatever ends up in two. A variance is in the square of its formula.
 */
export function rowMoneyOf(
  metric: AnalysisMetric,
  fields: ReadonlyMap<string, FieldDefinition>,
): RowMoney | null {
  const operands = new Set<string>();
  const uses = usesOfMetric(metric, name => fields.get(name), operands);
  const all = currenciesIn(uses);
  const currencies = all.filter(one => !one.fixed).map(one => one.name);
  const crossed = isCrossed(uses);
  if (currencies.length === 0 && !crossed) return null;
  const { low, high } = crossed ? NEVER : all[0];
  return {
    operands: [...operands],
    currencies,
    fixed: all.filter(one => one.fixed).map(one => one.name),
    low,
    high,
    crossed,
  };
}

/** How the records holding an amount and no currency are told of a metric. */
export interface MissingCurrencyCheck {
  /** Whether they are counted: not where every record holds a currency. */
  readonly checkMissing: boolean;
  /** The operands a record may lack, which that count asks to be held. */
  readonly nullableOperands: readonly string[];
}

/**
 * How to tell the records that hold an amount of `money` and no currency, or
 * `null` where the source cannot: they are counted by a metric with a
 * condition of its own, on the currency field and the operands.
 *
 * Whether a field may be empty is the source's to say, and it says it of the
 * path (`DefinitionNarrowing.nonNull`), not by the operators a host offers
 * there. A field without `IS_NULL` may well be empty: a host cuts `operators`
 * to keep a filter menu short, and a source that turns its expensive operators
 * off drops the check from every field. One declared non-null may read `null`
 * as well, as a masked column does, and the source then grants a presence
 * check on it. So only a currency declared non-null that is granted none needs
 * no count, and only such an operand no condition, which a `NOT NULL` column
 * would refuse the whole query for. Any other may be empty, every field of a
 * source that describes nothing included.
 *
 * The count cannot be asked where one of those fields takes no check for null
 * (`DefinitionNarrowing.presenceDenied`) or no condition of a metric's own.
 * Nor can it of a source that hides the groups of few records
 * (`hidesGroups`): that one judges the records behind every metric's
 * condition, and would hide each group whose amounts all have a currency.
 *
 * `money` names each field by its full path, an element's as well, which is
 * how `scope` and the narrowing's lists name it too.
 */
export function missingCurrencyCheck(
  definition: DataViewDefinition,
  scope: Pick<AnalysisScope, 'aggregations' | 'fields'>,
  { operands, currencies: [currency] }: RowMoney,
): MissingCurrencyCheck | null {
  const { analysis, narrowing } = definition;
  const nonNull = new Set(narrowing?.nonNull);
  if (nonNull.has(currency))
    return { checkMissing: false, nullableOperands: [] };
  if (analysis?.count !== true || analysis.hidesGroups === true) return null;
  const denied = new Set(narrowing?.presenceDenied);
  const nullableOperands = operands.filter(name => !nonNull.has(name));
  return [currency, ...nullableOperands].every(
    name =>
      !denied.has(name) && allowsMetricFilterField(definition, scope, name),
  )
    ? { checkMissing: true, nullableOperands }
    : null;
}

/**
 * Every currency the number of `metric` is in, the one fixed currency
 * included that `rowMoneyOf` answers `null` for: beside another metric's
 * currency it counts (`metricsMoney`). A derived metric reads no field and
 * is in none here. `operands` is given every field the number is read from.
 */
export function usesOfMetric(
  metric: AnalysisMetric,
  fieldOf: MoneyFieldOf,
  operands: Set<string> = new Set(),
): Uses {
  const uses = usesOf(measuredBy(metric), fieldOf, operands);
  return isSquared(metric)
    ? combined(AggregationExpressionOperators.MULTIPLY, uses, uses)
    : uses;
}

/** The currencies of a value, each once, those a sum mixed first. */
export function currenciesIn({ held, mixed }: Uses): CurrencyUse[] {
  return [...new Map([...mixed, ...held]).values()];
}

/** Whether a value combines different currencies (`RowMoney.crossed`). */
export function isCrossed({ held, mixed }: Uses): boolean {
  return mixed.size > 0 || held.size > 1;
}

/**
 * What a metric reads per record, where its value is in that number's unit or
 * in its square (`isSquared`).
 */
function measuredBy(metric: AnalysisMetric): AnalysisExpression | undefined {
  if (isValueMetric(metric))
    return { type: AggregationExpressionTypes.FIELD, field: metric.field };
  return metric.type === AggregationMetricTypes.NUMERIC ||
    metric.type === AggregationMetricTypes.PERCENTILE
    ? metric.expression
    : undefined;
}

function usesOf(
  expression: AnalysisExpression | undefined,
  fieldOf: MoneyFieldOf,
  operands: Set<string>,
): Uses {
  // A stored formula may lack a side: validation says so, this reads on.
  if (!expression || typeof expression !== 'object') return PLAIN;
  switch (expression.type) {
    case AggregationExpressionTypes.FIELD:
      operands.add(expression.field);
      return usesOfField(expression.field, fieldOf(expression.field));
    case AggregationExpressionTypes.DATE_DIFF:
      operands.add(expression.from).add(expression.to);
      return PLAIN;
    case AggregationExpressionTypes.BINARY:
      return combined(
        expression.operator,
        usesOf(expression.left, fieldOf, operands),
        usesOf(expression.right, fieldOf, operands),
      );
    default:
      return PLAIN;
  }
}

/**
 * What currencies `left` and `right` are in once `operator` puts them
 * together: the one arithmetic the fields of a formula and the operands of
 * a derived metric follow.
 */
export function combined(
  operator: AggregationExpressionOperatorName,
  left: Uses,
  right: Uses,
): Uses {
  return operator === AggregationExpressionOperators.MULTIPLY ||
    operator === AggregationExpressionOperators.DIVIDE
    ? scaled(operator, left, right)
    : summed(operator, left, right);
}

function usesOfField(name: string, field: ReturnType<MoneyFieldOf>): Uses {
  if (!field) return PLAIN;
  const path = currencyPathOf({ ...field, name });
  if (path !== undefined) return amountIn(path, false);
  const format = numberFormatOf(field);
  return format?.style === 'currency' && format.currency
    ? amountIn(format.currency.toUpperCase(), true)
    : PLAIN;
}

/** A value in one currency alone: an amount in it, or in the powers given. */
export function amountIn(
  name: string,
  fixed: boolean,
  { low, high }: CurrencyPower = ONCE,
): Uses {
  const use: CurrencyUse = { name, fixed, low, high };
  // A field may be named as a code is, so the two are told apart.
  return { held: new Map([[`${fixed ? '=' : ''}${name}`, use]]), mixed: NONE };
}

/** `left × right` or `left ÷ right`: powers add up, or cancel. */
function scaled(
  operator: AggregationExpressionOperatorName,
  left: Uses,
  right: Uses,
): Uses {
  const held = new Map(left.held);
  for (const [key, use] of right.held) {
    const { low, high } = powerAfter(operator, held.get(key) ?? NEVER, use);
    if (low === 0 && high === 0) held.delete(key);
    else held.set(key, { ...use, low, high });
  }
  return { held, mixed: new Map([...left.mixed, ...right.mixed]) };
}

/** `left + right` or `left − right`: one currency stays, two are mixed. */
function summed(
  operator: AggregationExpressionOperatorName,
  left: Uses,
  right: Uses,
): Uses {
  const mixed = new Map([...left.mixed, ...right.mixed]);
  if (left.held.size === 0) return { held: right.held, mixed };
  if (right.held.size === 0) return { held: left.held, mixed };
  const held = new Map(left.held);
  for (const [key, use] of right.held)
    held.set(key, {
      ...use,
      ...powerAfter(operator, held.get(key) ?? use, use),
    });
  const alike = held.size === left.held.size && held.size === right.held.size;
  if (!alike) for (const [key, use] of held) mixed.set(key, use);
  return { held, mixed };
}
