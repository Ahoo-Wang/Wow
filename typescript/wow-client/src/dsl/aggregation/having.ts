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

import { isJsonNumber } from '../../exactJson.js';
import { constantName } from '../constantName.js';
import { ComparisonOperator } from './types.js';

/**
 * The kind of a {@link HavingExpression} node, sent as its `type`.
 *
 * @experimental
 */
export const HavingExpressionType = {
  /** A metric compared with a number; `aggregation.having.eq` … `lte`. */
  CONDITION: 'condition',
  /** A metric within bounds, inclusive; `aggregation.having.between`. */
  BETWEEN: 'between',
  /** A metric equal to one of the numbers; `aggregation.having.isIn`. */
  IN: 'in',
  /**
   * A metric without a value, or with one when `negated`;
   * `aggregation.having.isNull`, `isNotNull`.
   */
  IS_NULL: 'is-null',
  /** All operands hold; `aggregation.having.and`. */
  AND: 'and',
  /** At least one operand holds; `aggregation.having.or`. */
  OR: 'or',
} as const;

/**
 * A {@link HavingExpressionType} value.
 *
 * @experimental
 */
export type HavingExpressionType =
  (typeof HavingExpressionType)[keyof typeof HavingExpressionType];

/**
 * Filters grouped results by metric aliases, before sorting/limit; never an
 * `ANY`, `FIRST` or `LAST` metric. An operand (`value`, `lower`, `upper`,
 * each of `values`) is a finite `number`, or a number's exact text in JSON's
 * number grammar (`'9007199254740993'`), which goes on the wire as the number
 * it spells: a metric the service computes exactly meets that number, so a
 * `MAX` read as its digits past 2^53 can be filtered by them (#9037).
 *
 * @experimental
 */
export type HavingExpression =
  | {
      type: typeof HavingExpressionType.CONDITION;
      metric: string;
      operator: ComparisonOperator;
      value: number | string;
    }
  | {
      type: typeof HavingExpressionType.BETWEEN;
      metric: string;
      lower: number | string;
      upper: number | string;
    }
  | {
      type: typeof HavingExpressionType.IN;
      metric: string;
      values: [number | string, ...(number | string)[]];
    }
  | {
      type: typeof HavingExpressionType.IS_NULL;
      metric: string;
      negated?: boolean;
    }
  | {
      type: typeof HavingExpressionType.AND | typeof HavingExpressionType.OR;
      operands: [HavingExpression, ...HavingExpression[]];
    };

/**
 * The builders of a `having` expression, `aggregation.having.*`: conditions on
 * the metric columns of the grouped rows, and their `and`/`or`. Mirrors
 * Kotlin's `HavingDsl` (`wow-query`, `AggregationQueryDsl.kt`).
 *
 * Each builder checks its own numbers, each a finite `number` or a number's
 * exact text in JSON's number grammar, and throws a `TypeError` with the
 * message Wow answers; `aggregation.query()` checks what spans the query:
 * that `metric` names a declared, non-ANY metric, and that the query groups.
 *
 * @experimental
 */
export interface HavingDsl {
  /**
   * `metric = value`. `{ type: 'condition', metric, operator: 'eq', value }`.
   *
   * @param metric - The alias of a metric of the same query.
   * @param value - A finite number, or a number's exact text
   *   (`'9007199254740993'`), sent as the number it spells.
   * @throws TypeError when `value` is a number that is not finite, or a
   *   string that is not a number's exact text in JSON's number grammar.
   * @example
   * ```typescript
   * aggregation.having.eq('orders', 1);
   * ```
   */
  eq(metric: string, value: number | string): HavingExpression;
  /** `metric ≠ value`. `{ type: 'condition', operator: 'ne', … }`. */
  ne(metric: string, value: number | string): HavingExpression;
  /**
   * `metric > value`. `{ type: 'condition', operator: 'gt', … }`.
   *
   * @example
   * ```typescript
   * aggregation.having.gt('revenue', 100);
   * ```
   */
  gt(metric: string, value: number | string): HavingExpression;
  /** `metric ≥ value`. `{ type: 'condition', operator: 'gte', … }`. */
  gte(metric: string, value: number | string): HavingExpression;
  /** `metric < value`. `{ type: 'condition', operator: 'lt', … }`. */
  lt(metric: string, value: number | string): HavingExpression;
  /** `metric ≤ value`. `{ type: 'condition', operator: 'lte', … }`. */
  lte(metric: string, value: number | string): HavingExpression;
  /**
   * `lower ≤ metric ≤ upper`. `{ type: 'between', metric, lower, upper }`.
   *
   * @throws TypeError when a bound is a number that is not finite or a
   *   string that is not a number's exact text, or when `lower` exceeds
   *   `upper` as doubles.
   * @example
   * ```typescript
   * aggregation.having.between('revenue', 10, 1000);
   * ```
   */
  between(
    metric: string,
    lower: number | string,
    upper: number | string,
  ): HavingExpression;
  /**
   * `metric` is one of `values`. `{ type: 'in', metric, values }` with a
   * copy of `values`.
   *
   * @throws TypeError when `values` is empty, or holds a number that is not
   *   finite or a string that is not a number's exact text.
   * @example
   * ```typescript
   * aggregation.having.isIn('orders', [2, 3]);
   * ```
   */
  isIn(metric: string, values: readonly (number | string)[]): HavingExpression;
  /**
   * `metric` has no value in the row. `{ type: 'is-null', metric }`.
   *
   * @example
   * ```typescript
   * aggregation.having.isNull('averageOrder');
   * ```
   */
  isNull(metric: string): HavingExpression;
  /** `metric` has a value. `{ type: 'is-null', metric, negated: true }`. */
  isNotNull(metric: string): HavingExpression;
  /**
   * All of `operands` hold. `{ type: 'and', operands }` with a copy of
   * `operands`.
   *
   * @throws TypeError when `operands` is empty.
   * @example
   * ```typescript
   * aggregation.having.and([
   *   aggregation.having.gt('orders', 1),
   *   aggregation.having.isNotNull('revenue'),
   * ]);
   * ```
   */
  and(operands: readonly HavingExpression[]): HavingExpression;
  /**
   * At least one of `operands` holds. `{ type: 'or', operands }` with a copy
   * of `operands`.
   *
   * @throws TypeError when `operands` is empty.
   */
  or(operands: readonly HavingExpression[]): HavingExpression;
}

/**
 * Whether `operand` is a finite number, or a number's exact text in JSON's
 * number grammar (the one grammar a marked string goes on the wire unquoted
 * in) within a double's range, which the service's admission keeps.
 */
function isOperand(operand: unknown): boolean {
  return typeof operand === 'string'
    ? isJsonNumber(operand) && Number.isFinite(Number(operand))
    : Number.isFinite(operand);
}

/** Whether `operand` is a string that is no number's exact text. */
function malformedText(operand: unknown): boolean {
  return typeof operand === 'string' && !isJsonNumber(operand);
}

/**
 * Checks a condition's operand, as its builder and `aggregation.query()` do
 * (internal): a finite number or a number's exact text.
 */
export function requireConditionValue(metric: string, value: unknown): void {
  if (!isOperand(value)) {
    throw new TypeError(
      malformedText(value)
        ? `having condition [${metric}] value must be a number's exact text.`
        : `having condition [${metric}] value must be finite.`,
    );
  }
}

/**
 * Checks a range's bounds, as its builder and `aggregation.query()` do
 * (internal): each a finite number or a number's exact text, `lower` not
 * past `upper` as doubles.
 */
export function requireBetweenBounds(
  metric: string,
  lower: unknown,
  upper: unknown,
): void {
  if (!isOperand(lower) || !isOperand(upper)) {
    throw new TypeError(
      malformedText(lower) || malformedText(upper)
        ? `having between [${metric}] bounds must be numbers' exact texts.`
        : `having between [${metric}] bounds must be finite.`,
    );
  }
  // In doubles, as the service's admission orders them: an exact order
  // would refuse a range it admits (2^53 + 1 to 2^53, one double).
  if (Number(lower) > Number(upper)) {
    throw new TypeError(
      `having between [${metric}] lower bound must not exceed upper bound.`,
    );
  }
}

/**
 * Checks a list's values, as its builder and `aggregation.query()` do
 * (internal): at least one, each a finite number or a number's exact text.
 */
export function requireInValues(
  metric: string,
  values: readonly unknown[],
): void {
  if (values.length === 0) {
    throw new TypeError(`having in [${metric}] values must not be empty.`);
  }
  if (!values.every(isOperand)) {
    throw new TypeError(
      values.some(malformedText)
        ? `having in [${metric}] values must be numbers' exact texts.`
        : `having in [${metric}] values must be finite.`,
    );
  }
}

function condition(
  operator: ComparisonOperator,
  metric: string,
  value: number | string,
): HavingExpression {
  requireConditionValue(metric, value);
  return { type: HavingExpressionType.CONDITION, metric, operator, value };
}

function logical(
  type: typeof HavingExpressionType.AND | typeof HavingExpressionType.OR,
  operands: readonly HavingExpression[],
): HavingExpression {
  const [first, ...rest] = operands;
  if (first === undefined) {
    throw new TypeError(
      `having ${constantName(type)} operands must not be empty.`,
    );
  }
  return { type, operands: [first, ...rest] };
}

export const havingDsl: HavingDsl = {
  eq: (metric, value) => condition(ComparisonOperator.EQ, metric, value),
  ne: (metric, value) => condition(ComparisonOperator.NE, metric, value),
  gt: (metric, value) => condition(ComparisonOperator.GT, metric, value),
  gte: (metric, value) => condition(ComparisonOperator.GTE, metric, value),
  lt: (metric, value) => condition(ComparisonOperator.LT, metric, value),
  lte: (metric, value) => condition(ComparisonOperator.LTE, metric, value),
  between(metric, lower, upper) {
    requireBetweenBounds(metric, lower, upper);
    return { type: HavingExpressionType.BETWEEN, metric, lower, upper };
  },
  isIn(metric, values) {
    requireInValues(metric, values);
    // requireInValues refuses an empty list.
    const [first, ...rest] = values as readonly [
      number | string,
      ...(number | string)[],
    ];
    return { type: HavingExpressionType.IN, metric, values: [first, ...rest] };
  },
  isNull: metric => ({ type: HavingExpressionType.IS_NULL, metric }),
  isNotNull: metric => ({
    type: HavingExpressionType.IS_NULL,
    metric,
    negated: true,
  }),
  and: operands => logical(HavingExpressionType.AND, operands),
  or: operands => logical(HavingExpressionType.OR, operands),
};

/** The builders of the query's `having`. */
export const havingBuilders = {
  /**
   * The builders of the query's `having`: conditions on the metric columns of
   * the grouped rows (`eq`, `ne`, `gt`, `gte`, `lt`, `lte`, `between`, `isIn`,
   * `isNull`, `isNotNull`) and their `and`/`or`. See `HavingDsl`.
   *
   * @example
   * ```typescript
   * aggregation.query({
   *   groupBy: [aggregation.terms('state.status', 'status')],
   *   metrics: [aggregation.count('orders')],
   *   having: aggregation.having.gt('orders', 10),
   * });
   * ```
   */
  having: havingDsl,
};
