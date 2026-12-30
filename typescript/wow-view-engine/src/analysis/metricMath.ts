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

import type {
  AnalysisDerivedExpression,
  AnalysisViewConfig,
  RecordData,
} from '../model/index.js';
import {
  AggregationExpressionOperators,
  AggregationMetricTypes,
  DerivedExpressionTypes,
} from '../model/index.js';
import { companionReading, joinCurrencies } from '../model/currency.js';
import {
  doubleHolds,
  exactDecimalDiff,
  exactDecimalSum,
  finiteNumberOf,
  isExactNumberText,
  settleExact,
} from '../model/values.js';
import { isAdditiveMetric, readsOffSums } from './additive.js';
import {
  hasAnyCurrency,
  hasDistinctCurrencies,
  registerChartCurrencies,
} from './chartCurrencies.js';
import {
  metricReader,
  orNull,
  rowReader,
  type RowReader,
  UNMEASURED,
} from './chartRows.js';
import type { MetricCardData } from './metricCard.js';
import {
  amountCurrency,
  companionAliases,
  currenciesAcross,
  derivedOperands,
  heldCurrency,
  metricCurrencyReading,
} from './currency.js';
import { rowLike } from './derivedMoney.js';

/**
 * Registers per-datum currencies beside a shaped `MetricCardData`: the
 * headline's, the compared metric's, and each measured trend bucket's.
 */
export function withMetricCurrencies(
  data: MetricCardData,
  spec: NonNullable<AnalysisViewConfig['chart']['metric']>,
  config: AnalysisViewConfig,
  headline: RecordData,
  buckets: readonly RecordData[],
  measured: RowReader,
): MetricCardData {
  const codes = (codeOf: typeof heldCurrency) => ({
    headline:
      data.value === null ? undefined : codeOf(spec.metric, config, headline),
    compare:
      spec.compare && data.compare?.value !== null
        ? codeOf(spec.compare.metric, config, headline)
        : undefined,
    trend: spec.trend
      ? buckets.map(bucket =>
          orNull(measured(bucket, spec.metric)) === null
            ? undefined
            : codeOf(spec.metric, config, bucket),
        )
      : undefined,
  });
  const held = codes(heldCurrency);
  const onScale = [held.headline, ...(held.trend ?? [])];
  if (hasAnyCurrency([...onScale, held.compare])) {
    const { headline: code, compare, trend } = codes(amountCurrency);
    registerChartCurrencies(data, {
      type: 'metric',
      ...(code === undefined ? {} : { headline: code }),
      ...(compare === undefined ? {} : { compare }),
      ...(trend === undefined ? {} : { trend }),
      mixed: hasDistinctCurrencies(onScale),
    });
  }
  return data;
}

/**
 * Whether the dates cut two buckets alike: neither at all, or both from
 * the same distance into the bucket to the same length.
 */
export function sameCut(one: CutSpan, other: CutSpan): boolean {
  if (!one.span.clipped && !other.span.clipped) return true;
  return (
    one.span.from - one.whole.from === other.span.from - other.whole.from &&
    one.span.to - one.span.from === other.span.to - other.span.from
  );
}

interface CutSpan {
  span: { from: number; to: number; clipped?: true };
  whole: { from: number };
}

/** A measured value keeping its exact number text when the row holds one. */
export type ExactTerm = number | `${number}`;

/**
 * The value `read` measures on `row` for `alias`, keeping the row's exact
 * number text when it has one so card sums and deltas never round (#9149).
 */
export function exactMeasured(
  row: RecordData,
  alias: string,
  read: RowReader,
): ExactTerm | null {
  const measured = read(row, alias);
  if (measured === UNMEASURED) return null;
  const raw = row[alias];
  return isExactNumberText(raw) ? raw : measured;
}

/**
 * The buckets added up, per additive metric, and a ratio of sums computed
 * from those sums as the source computes it from a row's (D38) — never the
 * buckets' ratios added. A metric that is neither is left out, so it reads
 * as null rather than as a number that means nothing. So is a sum one of
 * whose buckets nothing measured — a sum of several currencies, a metric out
 * of the question's dates: the whole it would add up to is not known, and a
 * sum that read the bucket as 0 would be a number of something else. So is
 * a sum over buckets each in one currency but not the same one — a yen day
 * beside a dollar day (`currenciesAcross`): it adds what does not add. A
 * sum in one currency carries it beside itself, as a row the source
 * answered does, and a metric computed from sums in different currencies
 * has no number (`settleRow`). A bucket the source answered as empty is its
 * known 0 (`rowReader`). A bucket the metric's own dates miss adds nothing
 * to it (`bucketReach`): its records are not the metric's, so its whole is
 * the other buckets'.
 *
 * When any bucket holds an exact number text, the sum runs in exact decimal
 * arithmetic (`exactDecimalSum`): a total a double holds stays a `number`,
 * and one past double precision keeps its exact text rather than showing a
 * rounded figure (#9149).
 */
export function summed(
  config: AnalysisViewConfig,
  rows: readonly RecordData[],
  outAt: (row: RecordData) => readonly string[],
  numericMetrics?: Iterable<string>,
): RecordData {
  const row = rowLike(rows[0]);
  const exactAliases = new Set<string>();
  const read = rowReader(config, numericMetrics);
  const direct = metricReader(config, numericMetrics);
  const byAlias = new Map(config.metrics.map(entry => [entry.alias, entry]));
  const metricOf = (alias: string) => byAlias.get(alias);
  // In declaration order, so a ratio reads operands already summed.
  for (const metric of config.metrics) {
    if (isAdditiveMetric(metric)) {
      const inReach = rows.filter(
        bucket => !outAt(bucket).includes(metric.alias),
      );
      const measured = inReach.filter(
        bucket => direct(bucket, metric.alias) !== UNMEASURED,
      );
      const companion = companionAliases(metric.alias);
      const mixedBucket = inReach.some(
        bucket => companionReading(bucket, companion)?.type === 'mixed',
      );
      if (
        mixedBucket ||
        currenciesAcross(metric.alias, config, measured, numericMetrics)
      ) {
        row[metric.alias] = null;
        // Mark the companion count as mixed so the card (`metricCard`) and any
        // derived metric reading this operand know why the value is withheld (#8052).
        row[companion.count] = 2;
        continue;
      }
      const { total, exact } = sumTerms(inReach, metric.alias, read);
      if (exact) exactAliases.add(metric.alias);
      row[metric.alias] = total;
      if (total !== null) {
        // Same in-reach measured buckets `currenciesAcross` checked above.
        const currency = joinCurrencies(
          measured
            .map(bucket => companionReading(bucket, companion))
            .filter(reading => reading !== undefined),
        );
        if (currency?.type === 'one') {
          row[companion.count] = 1;
          row[companion.code] = currency.code;
        }
      }
    } else if (
      metric.type === AggregationMetricTypes.DERIVED &&
      readsOffSums(metric, metricOf)
    ) {
      // Computed from operands in different currencies — dollars less yen
      // — it is no amount, as a row the source answered is not (`settleRow`).
      // Nor is it over a bucket the projection found to be none: a currency
      // no companion tells is beside no sum either (`tellCurrencies`).
      const own = companionAliases(metric.alias);
      if (rows.some(bucket => companionReading(bucket, own)?.type === 'mixed'))
        row[own.count] = 2;
      if (
        metricCurrencyReading(metric, byAlias, row)?.type === 'mixed' ||
        joinCurrencies(
          derivedOperands(metric, byAlias).map(alias =>
            companionReading(row, companionAliases(alias)),
          ),
        )?.type === 'mixed'
      ) {
        row[metric.alias] = null;
      } else {
        const result = evaluate(metric.expression, row, exactAliases);
        if (result?.exact) exactAliases.add(metric.alias);
        row[metric.alias] = result?.value ?? null;
      }
    }
  }
  return row;
}

function sumTerms(
  rows: readonly RecordData[],
  alias: string,
  read: RowReader,
): { total: ExactTerm | null; exact: boolean } {
  const terms: ExactTerm[] = [];
  let exact = false;
  for (const bucket of rows) {
    const term = exactMeasured(bucket, alias, read);
    if (term === null) return { total: null, exact: false };
    if (typeof term === 'string') exact = true;
    terms.push(term);
  }
  if (!exact) {
    return {
      total: terms.reduce<number>((sum, value) => sum + (value as number), 0),
      exact: false,
    };
  }
  return { total: settleExact(exactDecimalSum(terms)), exact: true };
}

function finiteOf(value: ExactTerm): number | null {
  const parsed =
    typeof value === 'number'
      ? Number.isFinite(value)
        ? value
        : undefined
      : finiteNumberOf(value);
  return parsed === undefined ? null : parsed;
}

function finiteResult(value: number): { value: number; exact: false } | null {
  return Number.isFinite(value) ? { value, exact: false } : null;
}

/** A derived expression over one row's numbers; null where one is missing, non-finite, or a divisor is 0. */
function evaluate(
  expression: AnalysisDerivedExpression,
  row: RecordData,
  exactAliases: ReadonlySet<string>,
): { value: ExactTerm; exact: boolean } | null {
  switch (expression.type) {
    case DerivedExpressionTypes.METRIC_REF: {
      const value = row[expression.metric];
      return typeof value === 'number' || isExactNumberText(value)
        ? { value, exact: exactAliases.has(expression.metric) }
        : null;
    }
    case DerivedExpressionTypes.CONSTANT:
      return { value: expression.value, exact: false };
    case DerivedExpressionTypes.BINARY: {
      const left = evaluate(expression.left, row, exactAliases);
      const right = evaluate(expression.right, row, exactAliases);
      if (left === null || right === null) return null;
      const exact = left.exact || right.exact;
      switch (expression.operator) {
        case AggregationExpressionOperators.ADD: {
          if (exact) {
            const value = settleExact(
              exactDecimalSum([left.value, right.value]),
            );
            return value === null ? null : { value, exact: true };
          }
          const a = finiteOf(left.value);
          const b = finiteOf(right.value);
          return a === null || b === null ? null : finiteResult(a + b);
        }
        case AggregationExpressionOperators.SUBTRACT: {
          if (exact) {
            const value = settleExact(
              exactDecimalDiff(left.value, right.value),
            );
            return value === null ? null : { value, exact: true };
          }
          const a = finiteOf(left.value);
          const b = finiteOf(right.value);
          return a === null || b === null ? null : finiteResult(a - b);
        }
        case AggregationExpressionOperators.MULTIPLY: {
          const a = finiteOf(left.value);
          const b = finiteOf(right.value);
          return a === null || b === null ? null : finiteResult(a * b);
        }
        case AggregationExpressionOperators.DIVIDE: {
          const a = finiteOf(left.value);
          const divisor = finiteOf(right.value);
          return a === null || divisor === null || divisor === 0
            ? null
            : finiteResult(a / divisor);
        }
        default:
          return null;
      }
    }
    default:
      return null;
  }
}

/** Whether metrics `a` and `b` on `row` are money in different currencies. */
export function apartIn(
  config: Pick<AnalysisViewConfig, 'metrics'>,
  row: RecordData,
  a: string,
  b: string,
): boolean {
  const one = heldCurrency(a, config, row);
  const other = heldCurrency(b, config, row);
  return one !== undefined && other !== undefined && one !== other;
}

/**
 * The change from `was` to `value`; null where either is missing, or when
 * exact-text inputs produce a difference a double cannot hold (#9149).
 */
export function changeOf(
  value: ExactTerm | null,
  was: ExactTerm | null,
): { delta: number; ratio: number | null } | null {
  if (value === null || was === null) return null;
  if (typeof value === 'number' && typeof was === 'number') {
    const delta = value - was;
    if (!Number.isFinite(delta)) return null;
    const ratio = was === 0 ? null : delta / Math.abs(was);
    return {
      delta,
      ratio: ratio !== null && Number.isFinite(ratio) ? ratio : null,
    };
  }
  const diff = exactDecimalDiff(value, was);
  if (diff === null || !doubleHolds(diff)) return null;
  const delta = Number(diff);
  const base = finiteOf(was);
  const ratio = base === null || base === 0 ? null : delta / Math.abs(base);
  return {
    delta,
    ratio: ratio !== null && Number.isFinite(ratio) ? ratio : null,
  };
}

/** The headline's difference from what it is compared with, by `mode`. */
export function deltaOf(
  value: ExactTerm | null,
  compare: ExactTerm | null,
  mode: 'delta' | 'percent',
): number | null {
  if (value === null || compare === null) return null;
  if (typeof value === 'number' && typeof compare === 'number') {
    const diff = value - compare;
    if (!Number.isFinite(diff)) return null;
    if (mode === 'delta') return diff;
    // By the comparison's size, as a period change is (`changeOf`): a loss of
    // 50 against a planned loss of 100 beat the plan by half of it, +50%.
    if (compare === 0) return null;
    const ratio = diff / Math.abs(compare);
    return Number.isFinite(ratio) ? ratio : null;
  }
  const diff = exactDecimalDiff(value, compare);
  if (diff === null) return null;
  if (mode === 'delta') return doubleHolds(diff) ? Number(diff) : null;
  const numerator = finiteOf(diff);
  const base = finiteOf(compare);
  if (numerator === null || base === null || base === 0) return null;
  const ratio = numerator / Math.abs(base);
  return Number.isFinite(ratio) ? ratio : null;
}
