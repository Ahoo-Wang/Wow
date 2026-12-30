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
  type FilterOperatorName,
  AggregationExpressionOperators,
  AggregationExpressionTypes,
  AggregationMetricTypes,
  FilterOperators,
} from '../model/index.js';
import type { AnalysisScope } from './capability.js';
import { allowsMetricFilterField } from './metricFilterField.js';

/**
 * What a metric's number has to do with money whose currency each record
 * holds (`rowMoneyOf`): 「单价 × 数量」 is in the record's currency, as
 * 「单价」 is, and adding it up over records in several currencies adds
 * unlike amounts just the same.
 */
export interface RowMoney {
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
   * How many times over it is in its one currency: 1 for an amount, 2 for
   * an amount times an amount, −1 for a count per amount. Only at 1 is it
   * written in that currency. A sum of terms that differ in it (an amount
   * plus its square) is never at 1, and `crossed` money is in none: 0.
   */
  readonly power: number;
  /**
   * Whether one record's own number already combines different currencies —
   * two currency fields, one and a fixed currency, or two fixed ones (then
   * `currencies` is empty) — so no grouping separates them.
   */
  readonly crossed: boolean;
}

/** One currency in a value, with the powers its terms hold it in. */
export interface CurrencyUse {
  /** The currency field, or the code of a fixed currency. */
  readonly name: string;
  readonly fixed: boolean;
  readonly low: number;
  readonly high: number;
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
 * so is whatever ends up in two.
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
  const [{ low, high }] = all;
  return {
    operands: [...operands],
    currencies,
    fixed: all.filter(one => one.fixed).map(one => one.name),
    power: crossed ? 0 : high === 1 ? low : high,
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
 * A source offers `IS_NULL` and `IS_NOT_NULL` only on a field that may be
 * empty, and refuses a query that asks them of another, such as a `NOT NULL`
 * column. So a currency that is never empty needs no count, and an operand
 * that never is, no condition. A currency field that offers no operator at
 * all takes no condition, which says nothing of whether it may be empty. A
 * source that hides the groups of few records (`hidesGroups`) judges the
 * records behind every metric's condition, and would hide each group whose
 * amounts all have a currency.
 */
export function missingCurrencyCheck(
  definition: DataViewDefinition,
  scope: Pick<AnalysisScope, 'aggregations' | 'fields'>,
  { operands, currencies: [currency] }: RowMoney,
): MissingCurrencyCheck | null {
  const operatorsOf = (name: string) => scope.fields.get(name)?.operators;
  // Left out, a field takes its kind's operators, these two among them.
  const offers = (name: string, operator: FilterOperatorName) =>
    operatorsOf(name)?.includes(operator) ?? true;
  if (operatorsOf(currency)?.length === 0) return null;
  if (!offers(currency, FilterOperators.IS_NULL))
    return { checkMissing: false, nullableOperands: [] };
  const { analysis } = definition;
  if (analysis?.count !== true || analysis.hidesGroups === true) return null;
  const nullableOperands = operands.filter(name =>
    offers(name, FilterOperators.IS_NOT_NULL),
  );
  return [currency, ...nullableOperands].every(name =>
    allowsMetricFilterField(definition, scope, name),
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
  return usesOf(measuredBy(metric), fieldOf, operands);
}

/** The currencies of a value, each once, those a sum mixed first. */
export function currenciesIn({ held, mixed }: Uses): CurrencyUse[] {
  return [...new Map([...mixed, ...held]).values()];
}

/** Whether a value combines different currencies (`RowMoney.crossed`). */
export function isCrossed({ held, mixed }: Uses): boolean {
  return mixed.size > 0 || held.size > 1;
}

/** What a metric reads per record, where its value is in that number's unit. */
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
  switch (operator) {
    case AggregationExpressionOperators.MULTIPLY:
      return scaled(left, right, 1);
    case AggregationExpressionOperators.DIVIDE:
      return scaled(left, right, -1);
    default:
      return summed(left, right);
  }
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
  { low, high }: Pick<CurrencyUse, 'low' | 'high'> = { low: 1, high: 1 },
): Uses {
  const use: CurrencyUse = { name, fixed, low, high };
  // A field may be named as a code is, so the two are told apart.
  return { held: new Map([[`${fixed ? '=' : ''}${name}`, use]]), mixed: NONE };
}

/** `left × right` (`sign` 1) or `left ÷ right` (−1): powers add up, or cancel. */
function scaled(left: Uses, right: Uses, sign: 1 | -1): Uses {
  const held = new Map(left.held);
  for (const [key, use] of right.held) {
    const at = held.get(key);
    const low = (at?.low ?? 0) + (sign === 1 ? use.low : -use.high);
    const high = (at?.high ?? 0) + (sign === 1 ? use.high : -use.low);
    if (low === 0 && high === 0) held.delete(key);
    else held.set(key, { ...use, low, high });
  }
  return { held, mixed: new Map([...left.mixed, ...right.mixed]) };
}

/** `left + right` or `left − right`: one currency stays, two are mixed. */
function summed(left: Uses, right: Uses): Uses {
  const mixed = new Map([...left.mixed, ...right.mixed]);
  if (left.held.size === 0) return { held: right.held, mixed };
  if (right.held.size === 0) return { held: left.held, mixed };
  const held = new Map(left.held);
  for (const [key, use] of right.held) {
    const at = held.get(key) ?? use;
    held.set(key, {
      ...use,
      low: Math.min(at.low, use.low),
      high: Math.max(at.high, use.high),
    });
  }
  const alike = held.size === left.held.size && held.size === right.held.size;
  if (!alike) for (const [key, use] of held) mixed.set(key, use);
  return { held, mixed };
}
