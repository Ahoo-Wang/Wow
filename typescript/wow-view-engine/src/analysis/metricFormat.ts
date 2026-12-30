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

import type { AggregationMetricType } from '@ahoo-wang/wow-client/dsl';
import {
  isDateCell,
  isValueMetric,
  numberFormatOf,
  type DateDiffUnitName,
  type AnalysisDerivedExpression,
  type AnalysisExpression,
  type AggregationFunctionName,
  type AnalysisMetric,
  type DerivedFormat,
  type FieldDefinition,
  type NumberFormat,
  AggregationExpressionOperators,
  AggregationExpressionTypes,
  AggregationFunctions,
  AggregationMetricTypes,
  DateDiffUnits,
  DerivedExpressionTypes,
} from '../model/index.js';
import { metricsMoney } from './derivedMoney.js';
import { isCrossed, PLAIN } from './formulaMoney.js';

/**
 * Which summary a metric is, in one token.
 *
 * A `NUMERIC` metric names its function; every other metric type *is* its
 * function, so the two vocabularies are folded into one here — that is what
 * lets a column header, a format rule and a catalogue key all be chosen from
 * the same word.
 */
export type MetricFunction =
  | AggregationFunctionName
  | typeof AggregationMetricType.COUNT
  | typeof AggregationMetricType.DISTINCT_COUNT
  | typeof AggregationMetricType.PERCENTILE
  | typeof AggregationMetricType.FIRST
  | typeof AggregationMetricType.LAST
  | typeof AggregationMetricType.ANY
  | typeof AggregationMetricType.DERIVED;

export function metricFunctionOf(metric: AnalysisMetric): MetricFunction {
  return metric.type === AggregationMetricTypes.NUMERIC
    ? metric.function
    : metric.type;
}

/** A whole number: nothing counted is ever a fraction of one. */
const COUNTED: NumberFormat = { maximumFractionDigits: 0 };

/** Two decimals, which is where an average stops being an integer. */
const AVERAGED = { minimumFractionDigits: 2, maximumFractionDigits: 2 };

/**
 * How a metric's number prints, which is *not* how its field's own values
 * print.
 *
 * A field's `numberFormat` describes one stored value — an integer count of
 * items, an amount in yuan — and applying it to every aggregate of that field
 * said things the query never computed: the average of an integer column came
 * out as an integer, and a distinct count of amounts came out as money. What
 * the aggregate is decides instead:
 *
 * - `COUNT` and `DISTINCT_COUNT` count records, so they are whole numbers in
 *   nobody's currency;
 * - `AVG` and `STDDEV` are computed in the field's unit, so they keep the
 *   field's format — an average of money is still money — and take two
 *   decimals from it rather than the field's own precision;
 * - `VARIANCE` is in squared units, so it reads as a plain number with two
 *   decimals rather than in the field's currency or unit;
 * - `SUM`, `MIN`, `MAX` and `PERCENTILE` are values of the field, so they read
 *   exactly as the field does, and so does `ANY`, which *is* one of its values
 *   (of a date field they are no number at all — `readsAsItsField`);
 * - `DERIVED` is arithmetic over other metrics and belongs to no field at all,
 *   so it reads as its own `format` says (D38) — for which `field` stands
 *   for what its operands share (`derivedOperandFormat`), the currency a
 *   `currency` format left out — and without one, a plain number with two
 *   decimals.
 */
export function metricFormat(
  metric: AnalysisMetric,
  field?: Pick<FieldDefinition, 'numberFormat' | 'numeric'>,
): NumberFormat | undefined {
  const format = numberFormatOf(field);
  switch (metricFunctionOf(metric)) {
    case AggregationMetricTypes.COUNT:
    case AggregationMetricTypes.DISTINCT_COUNT:
      return COUNTED;
    case AggregationFunctions.AVG:
    case AggregationFunctions.STDDEV:
      return { ...format, ...AVERAGED };
    case AggregationFunctions.VARIANCE:
      return { ...AVERAGED };
    case AggregationMetricTypes.DERIVED:
      return metric.type === AggregationMetricTypes.DERIVED && metric.format
        ? derivedNumberFormat(metric.format, format)
        : { ...AVERAGED };
    default:
      return format;
  }
}

/**
 * A derived metric's `format` as the number format it prints in. A currency
 * it leaves out is the one its operands are in (`operands`), and with none
 * the number is written without one rather than in a guessed currency —
 * validation has already said so (`analysis.derived.currency-unknown`).
 */
function derivedNumberFormat(
  format: DerivedFormat,
  operands?: NumberFormat,
): NumberFormat {
  const decimals = (fallback: number) => {
    const digits = format.decimals ?? fallback;
    return { minimumFractionDigits: digits, maximumFractionDigits: digits };
  };
  switch (format.style) {
    case 'percent':
      return { style: 'percent', ...decimals(1) };
    case 'currency': {
      const currency = format.currency ?? operands?.currency;
      return currency === undefined
        ? decimals(2)
        : { style: 'currency', currency, ...decimals(2) };
    }
    default:
      return decimals(2);
  }
}

type FormatUnit =
  { kind: 'pure' } | { kind: 'currency'; code: string } | { kind: 'mixed' };

/**
 * The currency a derived expression's value is in (D532 ③, #8024): amounts
 * in one currency added or subtracted, or scaled by a pure number, keep that
 * currency; two amounts in one currency divided yield a pure number (no
 * currency); differing currencies or none yield nothing. `formatOf` answers an
 * operand metric's own format by alias.
 */
export function derivedOperandFormat(
  expression: AnalysisDerivedExpression | undefined,
  formatOf: (alias: string) => NumberFormat | undefined,
): NumberFormat | undefined {
  const walk = (node: AnalysisDerivedExpression | undefined): FormatUnit => {
    if (!node || typeof node !== 'object') return { kind: 'pure' };
    if (node.type === DerivedExpressionTypes.METRIC_REF) {
      const format = formatOf(node.metric);
      return format?.style === 'currency' && format.currency
        ? { kind: 'currency', code: format.currency.toUpperCase() }
        : { kind: 'pure' };
    }
    if (node.type !== DerivedExpressionTypes.BINARY) return { kind: 'pure' };
    const left = walk(node.left);
    const right = walk(node.right);
    if (left.kind === 'mixed' || right.kind === 'mixed')
      return { kind: 'mixed' };
    if (left.kind === 'pure') return right;
    if (right.kind === 'pure') return left;
    if (left.code !== right.code) return { kind: 'mixed' };
    return node.operator === AggregationExpressionOperators.DIVIDE
      ? { kind: 'pure' }
      : left;
  };
  const unit = walk(expression);
  return unit.kind === 'currency'
    ? { style: 'currency', currency: unit.code }
    : undefined;
}

/**
 * Every metric's number format, by alias, in the order the metrics are
 * declared — so a derived metric reads its operands' formats, which come
 * before it: a summary of a field in the field's format, a formula in the
 * one its fields share (`formulaFormat`), a derived one as its own `format`
 * says over what its operands share. What two currencies are combined in
 * (`metricsMoney`) shares none, though only one of them is in a format: the
 * currency each record holds is in no field's.
 */
export function metricFormats(
  metrics: readonly AnalysisMetric[],
  fieldOf: (
    name: string,
  ) => Pick<FieldDefinition, 'numberFormat' | 'numeric'> | undefined,
): Map<string, NumberFormat | undefined> {
  const formats = new Map<string, NumberFormat | undefined>();
  const money = metricsMoney(metrics, fieldOf);
  for (const metric of metrics) {
    const name = metricFieldOf(metric);
    const field =
      name !== undefined
        ? fieldOf(name)
        : metric.type === AggregationMetricTypes.DERIVED
          ? {
              numberFormat: isCrossed(money.get(metric.alias) ?? PLAIN)
                ? undefined
                : derivedOperandFormat(metric.expression, alias =>
                    formats.get(alias),
                  ),
            }
          : metric.type === AggregationMetricTypes.NUMERIC ||
              metric.type === AggregationMetricTypes.PERCENTILE
            ? {
                numberFormat: formulaFormat(metric.expression, field =>
                  numberFormatOf(fieldOf(field)),
                ),
              }
            : undefined;
    formats.set(metric.alias, metricFormat(metric, field));
  }
  return formats;
}

/**
 * The format a formula's per-record number shares with the fields it is
 * computed from, or none.
 *
 * A formula summarises no one field, so `metricFormat` had nothing to go on
 * and 「金额 − 成本」 — money minus money — came out as a bare number beside
 * the ¥ of every other amount on screen (2026-09-23 audit). The rule is the
 * one a unit follows through arithmetic:
 *
 * - a sum or a difference of operands in **one** format is in that format —
 *   ¥ − ¥ is ¥ — and of two formats is in neither;
 * - a product or a quotient with a plain number (a `CONSTANT`) keeps the
 *   other side's format — ¥ × 1.13 is ¥, ¥ ÷ 2 is ¥ — unless the plain
 *   number is divided by it: 2 ÷ ¥ is no money;
 * - a product or a quotient of two fields is a new quantity — ¥ × ¥ is no
 *   money, ¥ ÷ ¥ is a ratio — and gets no format.
 *
 * `formatOf` answers a field's own format, `undefined` for a plain one.
 */
export function formulaFormat(
  expression: AnalysisExpression,
  formatOf: (field: string) => NumberFormat | undefined,
): NumberFormat | undefined {
  const read = reading(expression, formatOf);
  return read === SCALAR ? undefined : read.format;
}

/**
 * How a time between two moments prints: in its unit, to one decimal — an
 * hour and a half is 1.5 hours, and a tenth is as fine as a duration is
 * read on a dashboard.
 */
const DURATION_FORMATS: Readonly<Record<DateDiffUnitName, NumberFormat>> = {
  [DateDiffUnits.SECOND]: {
    style: 'unit',
    unit: 'second',
    maximumFractionDigits: 1,
  },
  [DateDiffUnits.MINUTE]: {
    style: 'unit',
    unit: 'minute',
    maximumFractionDigits: 1,
  },
  [DateDiffUnits.HOUR]: {
    style: 'unit',
    unit: 'hour',
    maximumFractionDigits: 1,
  },
  [DateDiffUnits.DAY]: { style: 'unit', unit: 'day', maximumFractionDigits: 1 },
};

/** A plain number: no unit of its own, and none taken from it. */
const SCALAR = 'scalar';

/** What an expression's value is measured in: a format, or a plain number. */
type Reading = typeof SCALAR | { format: NumberFormat | undefined };

const NO_FORMAT: Reading = { format: undefined };

function reading(
  expression: AnalysisExpression | undefined,
  formatOf: (field: string) => NumberFormat | undefined,
): Reading {
  if (!expression || typeof expression !== 'object') return NO_FORMAT;
  switch (expression.type) {
    case AggregationExpressionTypes.FIELD:
      return { format: formatOf(expression.field) };
    case AggregationExpressionTypes.CONSTANT:
      return SCALAR;
    // A time between two moments is in its unit: 「12.5 小时」.
    case AggregationExpressionTypes.DATE_DIFF:
      return { format: DURATION_FORMATS[expression.unit] };
    case AggregationExpressionTypes.BINARY: {
      const left = reading(expression.left, formatOf);
      const right = reading(expression.right, formatOf);
      if (left === SCALAR && right === SCALAR) return SCALAR;
      // A plain number beside a measured one scales it — 1.13 × ¥, ¥ ÷ 2 —
      // except as a dividend: 2 ÷ ¥ is no money.
      if (right === SCALAR) return left;
      if (left === SCALAR)
        return expression.operator === AggregationExpressionOperators.DIVIDE
          ? NO_FORMAT
          : right;
      // Two measured operands.
      if (
        expression.operator === AggregationExpressionOperators.ADD ||
        expression.operator === AggregationExpressionOperators.SUBTRACT
      )
        return sameFormat(left.format, right.format) ? left : NO_FORMAT;
      return NO_FORMAT;
    }
    default: {
      const exhaustive: never = expression;
      void exhaustive;
      return NO_FORMAT;
    }
  }
}

/** Whether two formats print a number alike: the same options, one by one. */
function sameFormat(
  a: NumberFormat | undefined,
  b: NumberFormat | undefined,
): boolean {
  if (a === undefined || b === undefined) return a === b;
  const keys = new Set([...Object.keys(a), ...Object.keys(b)]);
  return [...keys].every(
    key =>
      (a as Record<string, unknown>)[key] ===
      (b as Record<string, unknown>)[key],
  );
}

/**
 * The one field a metric summarises, when it has one: a value metric
 * (`ANY`, `FIRST`, `LAST`) names it, and the
 * three expression-carrying kinds through a `FIELD` expression. A formula, a
 * count and a derived metric summarise no single field.
 */
export function metricFieldOf(metric: AnalysisMetric): string | undefined {
  if (isValueMetric(metric)) return metric.field;
  if (
    metric.type === AggregationMetricTypes.NUMERIC ||
    metric.type === AggregationMetricTypes.DISTINCT_COUNT ||
    metric.type === AggregationMetricTypes.PERCENTILE
  )
    return metric.expression?.type === AggregationExpressionTypes.FIELD
      ? metric.expression.field
      : undefined;
  return undefined;
}

/**
 * Whether a metric's value is one of its field's own values, on the field's
 * own scale — its smallest, its largest, a percentile of it, any one of it —
 * and so reads as the field reads a value: a date as a date, a code as the
 * label the definition gave it. A sum, an average, a deviation and a count
 * are new numbers the query computed, and read as numbers whatever they were
 * computed from.
 */
export function readsAsItsField(metric: AnalysisMetric): boolean {
  if (metricFieldOf(metric) === undefined) return false;
  switch (metricFunctionOf(metric)) {
    case AggregationFunctions.MIN:
    case AggregationFunctions.MAX:
    case AggregationMetricTypes.PERCENTILE:
    case AggregationMetricTypes.FIRST:
    case AggregationMetricTypes.LAST:
    case AggregationMetricTypes.ANY:
      return true;
    default:
      return false;
  }
}

/**
 * The metrics whose value is a moment — the earliest, the latest, a
 * percentile or any one of a date field — by alias.
 *
 * A moment is not a quantity. It has no zero a bar could grow from, no share
 * of a whole a slice could take, nothing two of which add up to; so a chart
 * measures quantities only, and a moment is read where a value is written out
 * — the table, its totals row, a card's headline. `fields` is the analysis
 * scope's (`analysisScope(...).fields`), which is how an element field is
 * found under its path.
 * @experimental
 */
export function momentMetrics(
  metrics: readonly AnalysisMetric[],
  fields: ReadonlyMap<string, Pick<FieldDefinition, 'kind' | 'cell'>>,
): Set<string> {
  const moments = new Set<string>();
  for (const metric of metrics) {
    if (!readsAsItsField(metric)) continue;
    const name = metricFieldOf(metric);
    const field = name === undefined ? undefined : fields.get(name);
    if (field && isDateCell(field.cell ?? field.kind))
      moments.add(metric.alias);
  }
  return moments;
}

/**
 * The `ANY`, `FIRST` and `LAST` metrics whose field is a number
 * (`FieldDefinition.kind === 'number'`), by alias (#9152): their exact
 * number text is measured by its double just like a numeric function's,
 * while a string field's digits stay unmeasured.
 */
export function numericValueMetrics(
  metrics: readonly AnalysisMetric[],
  fields: ReadonlyMap<string, Pick<FieldDefinition, 'kind'>>,
): Set<string> {
  const numeric = new Set<string>();
  for (const metric of metrics) {
    if (!isValueMetric(metric)) continue;
    const name = metricFieldOf(metric);
    if (name !== undefined && fields.get(name)?.kind === 'number')
      numeric.add(metric.alias);
  }
  return numeric;
}

/**
 * Whether a metric is computed in its field's own exact decimals
 * (`FieldDefinition.exactNumbers`, #9137): a `MIN`, `MAX` or `SUM` of a plain
 * field keeps that field's exactness (`'integer'` for whole numbers past 2^53,
 * `'decimal'` for decimals), matching `wow-client`'s `rowNumbers`. Any other
 * metric — a count, an average, a deviation, a percentile, a formula or a
 * derived metric — returns `undefined`.
 */
export function metricExactNumbers(
  metric: AnalysisMetric,
  fieldOf: (name: string) => Pick<FieldDefinition, 'exactNumbers'> | undefined,
): FieldDefinition['exactNumbers'] {
  if (metric.type !== AggregationMetricTypes.NUMERIC) return undefined;
  if (
    metric.function !== AggregationFunctions.MIN &&
    metric.function !== AggregationFunctions.MAX &&
    metric.function !== AggregationFunctions.SUM
  )
    return undefined;
  const name = metricFieldOf(metric);
  const exact = name === undefined ? undefined : fieldOf(name)?.exactNumbers;
  return exact === 'integer' || exact === 'decimal' ? exact : undefined;
}

/**
 * What a metric's number is a quantity of, as one token: two metrics with
 * the same token can share a scale, two with different ones cannot — a
 * count of orders drawn on the scale of their amount lies flat along zero.
 *
 * Read off what the metric is, never off its values (the chart layer that
 * uses it sees no rows): its function and the format its number prints in
 * (`metricFormat`), which carries the field's declared unit.
 *
 * - `COUNT` and `DISTINCT_COUNT` count things: `count`;
 * - `DERIVED` is arithmetic over other metrics — a ratio, a difference —
 *   whose unit only its own `format` declares: a value in that unit, else
 *   `derived`;
 * - everything else is a function of a field, and the token is its scale
 *   and its unit. A sum is a total (`total:`); an average, a bound, a
 *   percentile, a deviation and any one value are on the scale of a single
 *   value (`value:`) — a sum and an average of the same amount are both
 *   money, a hundred times apart; a variance is in the square of the unit
 *   (`square:`). The unit is the declared currency, percent or unit.
 *
 * A number with no declared unit is a quantity of its own: `own` — the
 * field it measures, or a formula's alias — stands in for the unit. Two
 * plain numbers were once one measure because nothing said they differed,
 * and the weight in kilograms and the count of parcels shared a scale on
 * which one of them lay flat along zero (2026-09-23 audit); nothing says
 * they are alike either, and the one field is the only sameness known —
 * its sum with and without a condition still share an axis. A derived
 * metric is likewise its own.
 */
export function metricMeasure(
  fn: MetricFunction | undefined,
  format: NumberFormat | undefined,
  own: string,
): string {
  switch (fn) {
    case AggregationMetricTypes.COUNT:
    case AggregationMetricTypes.DISTINCT_COUNT:
      return 'count';
    case AggregationMetricTypes.DERIVED: {
      // Declared a unit (D38), a derived number is a value in it — two
      // rates in percent share a scale; declared none, it is its own.
      const unit = unitOf(format);
      return unit === undefined ? `derived:${own}` : `value:${unit}`;
    }
    default: {
      const scale =
        fn === AggregationFunctions.SUM
          ? 'total'
          : fn === AggregationFunctions.VARIANCE
            ? 'square'
            : 'value';
      return `${scale}:${unitOf(format) ?? `own:${own}`}`;
    }
  }
}

/** The unit a format declares: a currency, percent or a unit; none else. */
function unitOf(format: NumberFormat | undefined): string | undefined {
  switch (format?.style) {
    case 'currency':
      return `currency:${(format.currency ?? '').toUpperCase()}`;
    case 'percent':
      return 'percent';
    case 'unit':
      return `unit:${format.unit ?? ''}`;
    default:
      return undefined;
  }
}

/**
 * `metricMeasure` of every metric, by alias, from the definition: each
 * metric's format as `metricFormat` reads it off its one field. `fields`
 * is the analysis scope's, as `momentMetrics` takes it.
 */
export function metricMeasures(
  metrics: readonly AnalysisMetric[],
  fields: ReadonlyMap<
    string,
    Pick<FieldDefinition, 'numberFormat' | 'numeric'>
  >,
): Map<string, string> {
  // The formats the result table's columns take (`projectAnalysis`), so the
  // editor's picker and the drawn chart put the same metrics on one axis.
  const formats = metricFormats(metrics, name => fields.get(name));
  return new Map(
    metrics.map(metric => {
      const name = metricFieldOf(metric);
      return [
        metric.alias,
        metricMeasure(
          metricFunctionOf(metric),
          formats.get(metric.alias),
          name ?? metric.alias,
        ),
      ];
    }),
  );
}
