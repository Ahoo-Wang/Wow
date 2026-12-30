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
 * The currency of a derived metric, followed through its operands by the
 * arithmetic a formula's fields follow (`formulaMoney.ts`): once over the
 * definition, where a currency is a field's name or a fixed code
 * (`metricsMoney`), and once per row, where each operand's companions say
 * which code it is (`tellCurrencies`).
 *
 * The companions a row carries tell only the operands whose currency each
 * record holds. An operand in a fixed currency, and a formula that already
 * combines two, have none, so to whoever reads the rows alone 「美元总额 −
 * 人民币手续费」 is dollars. The projection knows the fields: it works such a
 * metric's currency out and writes it beside the metric, under the aliases a
 * companion has, for every table, chart, card and file to read as they read
 * the source's. Nor do the rows tell how many times over a number is in its
 * currency, which only the fields do: the projection carries that on each row
 * too (`powerOn`).
 */

import {
  type AnalysisDerivedExpression,
  type AnalysisMetric,
  type CurrencyReading,
  type RecordData,
  AggregationMetricTypes,
  DerivedExpressionTypes,
} from '../model/index.js';
import {
  companionReading,
  currencyCompanionAliases,
} from '../model/currency.js';
import { derivedRefs } from './additive.js';
import {
  amountIn,
  combined,
  currenciesIn,
  isAmount,
  isCrossed,
  ONCE,
  PLAIN,
  powerAlone,
  usesOfMetric,
  type CurrencyPower,
  type MoneyFieldOf,
  type Uses,
} from './formulaMoney.js';

/** The currencies each metric's number is in, by alias (`metricsMoney`). */
export type MetricsMoney = ReadonlyMap<string, Uses>;

/**
 * The currencies of every metric, in the order they are declared, so a
 * derived one reads its operands', which come before it; one it names that
 * does not is a plain number here and a finding of validation's. Its own
 * `format` changes nothing: a rate is not told from a quantity, so an amount
 * times 7.2 is still in the amount's currency.
 */
export function metricsMoney(
  metrics: readonly AnalysisMetric[],
  fieldOf: MoneyFieldOf,
): MetricsMoney {
  const money = new Map<string, Uses>();
  for (const metric of metrics)
    money.set(
      metric.alias,
      metric.type === AggregationMetricTypes.DERIVED
        ? usesOfDerived(metric.expression, alias => money.get(alias))
        : usesOfMetric(metric, fieldOf),
    );
  return money;
}

/** The currencies a derived number is in, from those of each metric it reads. */
export function usesOfDerived(
  node: AnalysisDerivedExpression | undefined,
  usesOf: (alias: string) => Uses | undefined,
): Uses {
  if (!node || typeof node !== 'object') return PLAIN;
  if (node.type === DerivedExpressionTypes.METRIC_REF)
    return asOperand(usesOf(node.metric) ?? PLAIN);
  if (node.type !== DerivedExpressionTypes.BINARY) return PLAIN;
  return combined(
    node.operator,
    usesOfDerived(node.left, usesOf),
    usesOfDerived(node.right, usesOf),
  );
}

/**
 * A metric as another reads it: one that combines two currencies stays so,
 * whatever it is divided by, as its number is an amount in neither.
 */
function asOperand(uses: Uses): Uses {
  return isCrossed(uses)
    ? { held: uses.held, mixed: new Map([...uses.mixed, ...uses.held]) }
    : uses;
}

/**
 * The names a crossed metric's currencies are said by (`currencyIssues`):
 * the fields that hold one, then the fixed codes.
 */
export function currencyNames(uses: Uses): string[] {
  const all = currenciesIn(uses);
  return [
    ...all.filter(one => !one.fixed),
    ...all.filter(one => one.fixed),
  ].map(one => one.name);
}

/**
 * Whether a metric's one currency is the one each row's records hold, however
 * many times over it is in it.
 */
function heldPerRow(uses: Uses): boolean {
  return !isCrossed(uses) && currenciesIn(uses).some(one => !one.fixed);
}

/**
 * Whether a metric's number is an amount in the one currency each row's
 * records hold, so it may be written in it: not a square or an inverse of
 * amounts, which is in no currency anybody writes (`CurrencyPower`).
 */
export function inRowCurrency(uses: Uses): boolean {
  return heldPerRow(uses) && currenciesIn(uses).every(isAmount);
}

/** The one fixed currency a number is an amount in, by code, or none. */
export function inFixedCurrency(uses: Uses): string | undefined {
  const [one] = currenciesIn(uses);
  return !isCrossed(uses) && one?.fixed && isAmount(one) ? one.name : undefined;
}

/**
 * The derived metrics whose rows the companions alone do not tell the
 * currency of (`tellCurrencies`): those computed, however far down, from a
 * fixed currency or from a formula that combines two, beside a currency each
 * record holds or another fixed one. Amounts in one fixed currency alone are
 * written in it by their format and need no telling.
 */
export function untoldByCompanions(
  metrics: readonly AnalysisMetric[],
  money: MetricsMoney,
): ReadonlySet<string> {
  const silent = new Set<string>();
  const perRow = new Set<string>();
  const untold = new Set<string>();
  for (const metric of metrics) {
    const { alias } = metric;
    const uses = money.get(alias) ?? PLAIN;
    if (metric.type !== AggregationMetricTypes.DERIVED) {
      if (heldPerRow(uses)) perRow.add(alias);
      else if (currenciesIn(uses).length > 0) silent.add(alias);
      continue;
    }
    const refs = derivedRefs(metric.expression);
    if (refs.some(ref => perRow.has(ref))) perRow.add(alias);
    if (!refs.some(ref => silent.has(ref))) continue;
    silent.add(alias);
    if (perRow.has(alias) || isCrossed(uses)) untold.add(alias);
  }
  return untold;
}

/**
 * How many times over the metrics of a row are in the currency told beside
 * them, by alias, where that is not what the metric alone says
 * (`powerAlone`). Under a symbol, so it is no column of the row: it goes with
 * every copy of it and into no file or message.
 */
const POWERS = Symbol('currencyPowers');

interface PoweredRow extends RecordData {
  [POWERS]?: ReadonlyMap<string, CurrencyPower>;
}

/**
 * How many times over `metric` is in the currency told beside it on `row`:
 * as the projection found (`tellCurrencies`), or, on a row it told nothing
 * of, as the metric says by itself (`powerAlone`).
 */
export function powerOn(
  row: RecordData,
  metric: AnalysisMetric,
): CurrencyPower {
  return (row as PoweredRow)[POWERS]?.get(metric.alias) ?? powerAlone(metric);
}

/** An empty row whose metrics will be in the powers of `like`'s (`powerOn`). */
export function rowLike(like: RecordData | undefined): RecordData {
  const from: PoweredRow = like ?? {};
  const powers = from[POWERS];
  const row: PoweredRow = powers ? { [POWERS]: powers } : {};
  return row;
}

/**
 * `rows` with the currency of each metric of `untold` written beside it: how
 * many currencies its number combines on that row — 0 where it is in none,
 * or an operand's could not be read — and the one it is in. Each row carries
 * how many times over a metric is in it as well, where the metric alone says
 * otherwise (`powerOn`): `powers` holds those the source was asked about.
 * The rows themselves where there is nothing to tell.
 */
export function tellCurrencies(
  rows: readonly RecordData[],
  metrics: readonly AnalysisMetric[],
  money: MetricsMoney,
  untold: ReadonlySet<string>,
  powers: ReadonlyMap<string, CurrencyPower>,
): readonly RecordData[] {
  if (untold.size === 0)
    return powers.size === 0
      ? rows
      : rows.map(row => ({ ...row, [POWERS]: powers }));
  return rows.map(row => {
    const at = new Map(powers);
    const told: PoweredRow = { ...row };
    const here = new Map<string, Uses>();
    // How many currencies an operand's own records are in, by metric: no
    // code says which, and nothing it is computed into is an amount again.
    const several = new Map<string, number>();
    for (const metric of metrics) {
      const { alias } = metric;
      if (metric.type !== AggregationMetricTypes.DERIVED) {
        const read = operandOn(row, alias, money.get(alias) ?? PLAIN);
        here.set(alias, read.uses);
        several.set(alias, read.several);
        continue;
      }
      const uses = usesOfDerived(metric.expression, ref => here.get(ref));
      const most = derivedRefs(metric.expression).reduce(
        (count, ref) => Math.max(count, several.get(ref) ?? 0),
        0,
      );
      here.set(alias, uses);
      several.set(alias, most);
      if (!untold.has(alias)) continue;
      writeReading(told, alias, readingOf(uses, most));
      const [one = ONCE] = currenciesIn(uses);
      if (!isAmount(one)) at.set(alias, one);
    }
    if (at.size > 0) told[POWERS] = at;
    return told;
  });
}

/** The currency of one operand on `row`: by its code, as far as it is known. */
function operandOn(
  row: RecordData,
  alias: string,
  uses: Uses,
): { uses: Uses; several: number } {
  const currencies = currenciesIn(uses);
  // A formula across two currencies: its records may be in any of them.
  if (isCrossed(uses)) return { uses: PLAIN, several: currencies.length };
  const [one] = currencies;
  if (!one || one.fixed) return { uses, several: 0 };
  const reading = companionReading(row, currencyCompanionAliases(alias));
  if (reading?.type === 'mixed') return { uses: PLAIN, several: reading.count };
  // Not known: a currency of its own, which no other cancels or is alike to.
  return {
    uses: reading
      ? amountIn(reading.code, true, one)
      : amountIn(alias, false, one),
    several: 0,
  };
}

/** `mixed > unknown > one`, as every reading of a row is (`joinCurrencies`). */
function readingOf(uses: Uses, several: number): CurrencyReading | undefined {
  const all = currenciesIn(uses);
  const codes = all.filter(one => one.fixed);
  if (several > 0 || codes.length > 1)
    return { type: 'mixed', count: Math.max(several, codes.length) };
  return codes.length === 1 && all.length === 1
    ? { type: 'one', code: codes[0].name }
    : undefined;
}

/** Writes `reading` on `row` as the companions of `alias` would say it. */
function writeReading(
  row: RecordData,
  alias: string,
  reading: CurrencyReading | undefined,
): void {
  const { code, count } = currencyCompanionAliases(alias);
  row[count] =
    reading === undefined ? 0 : reading.type === 'mixed' ? reading.count : 1;
  if (reading?.type === 'one') row[code] = reading.code;
}
