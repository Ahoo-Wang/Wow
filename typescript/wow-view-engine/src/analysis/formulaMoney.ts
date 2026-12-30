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
  type AnalysisExpression,
  type AnalysisMetric,
  type FieldDefinition,
  AggregationExpressionOperators,
  AggregationExpressionTypes,
  AggregationMetricTypes,
} from '../model/index.js';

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
interface CurrencyUse {
  /** The currency field, or the code of a fixed currency. */
  readonly name: string;
  readonly fixed: boolean;
  readonly low: number;
  readonly high: number;
}

/** The currencies an expression's value is in, by currency. */
interface Uses {
  readonly held: ReadonlyMap<string, CurrencyUse>;
  /** The currencies a sum or a difference mixed: no division undoes that. */
  readonly mixed: ReadonlyMap<string, CurrencyUse>;
}

const NONE: ReadonlyMap<string, CurrencyUse> = new Map();

/** A plain number: a constant, a time between two moments, a quantity. */
const PLAIN: Uses = { held: NONE, mixed: NONE };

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
  const { held, mixed } = usesOf(measuredBy(metric), fields, operands);
  const all = [...new Map([...mixed, ...held]).values()];
  const currencies = all.filter(one => !one.fixed).map(one => one.name);
  const crossed = mixed.size > 0 || all.length > 1;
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
  fields: ReadonlyMap<string, FieldDefinition>,
  operands: Set<string>,
): Uses {
  // A stored formula may lack a side: validation says so, this reads on.
  if (!expression || typeof expression !== 'object') return PLAIN;
  switch (expression.type) {
    case AggregationExpressionTypes.FIELD:
      operands.add(expression.field);
      return usesOfField(expression.field, fields.get(expression.field));
    case AggregationExpressionTypes.DATE_DIFF:
      operands.add(expression.from).add(expression.to);
      return PLAIN;
    case AggregationExpressionTypes.BINARY: {
      const left = usesOf(expression.left, fields, operands);
      const right = usesOf(expression.right, fields, operands);
      switch (expression.operator) {
        case AggregationExpressionOperators.MULTIPLY:
          return scaled(left, right, 1);
        case AggregationExpressionOperators.DIVIDE:
          return scaled(left, right, -1);
        default:
          return summed(left, right);
      }
    }
    default:
      return PLAIN;
  }
}

function usesOfField(name: string, field: FieldDefinition | undefined): Uses {
  if (!field) return PLAIN;
  const path = currencyPathOf(field, name);
  if (path !== undefined) return amountIn(path, false);
  const format = numberFormatOf(field);
  return format?.style === 'currency' && format.currency
    ? amountIn(format.currency.toUpperCase(), true)
    : PLAIN;
}

function amountIn(name: string, fixed: boolean): Uses {
  const use: CurrencyUse = { name, fixed, low: 1, high: 1 };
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
