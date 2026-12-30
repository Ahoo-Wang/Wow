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
  aggregation,
  AGGREGATION_LIMITS,
  type AggregationMetric,
  type FilterExpression,
} from '@ahoo-wang/wow-client/dsl';
import {
  type AnalysisDerivedExpression,
  type AnalysisMetric,
  type AnalysisViewConfig,
  type CurrencyReading,
  type DataViewDefinition,
  type FilterTree,
  type Issue,
  type RecordData,
  AggregationExpressionOperators,
  AggregationMetricTypes,
  DerivedExpressionTypes,
} from '../model/index.js';
import {
  companionReading,
  currencyCompanionAliases,
  joinCurrencies,
} from '../model/currency.js';
import { measuredNumber } from '../model/values.js';
import { issue, missingCurrencyFilter } from '../filter/index.js';
import { analysisScope, relativeName } from './capability.js';
import { derivedRefs } from './additive.js';
import { measuresExactText } from './chartRows.js';
import { currencyNames, metricsMoney } from './derivedMoney.js';
import {
  isCrossed,
  missingCurrencyCheck,
  PLAIN,
  rowMoneyOf,
  type MissingCurrencyCheck,
} from './formulaMoney.js';

/**
 * The metrics asked beside a metric of money whose currency each record
 * holds, so its answer can say whose money it is (capabilities.md 21, #10776):
 * how many currencies the records behind each row hold (`count`, a
 * `DISTINCT_COUNT` of the currency field), one of them (`code`, an `ANY`),
 * and, where a record may lack one (`checkMissing`), how many records hold
 * an amount without a currency (`missing`, a `COUNT`). One currency with
 * zero uncurrencied amounts is that currency; more than one means the row's
 * sum adds unlike amounts, and it is not shown as a number at all; one
 * currency alongside an uncurrencied amount leaves the currency unknown.
 *
 * They carry the metric's own condition, so a conditioned metric is told
 * about the records it counted, not the whole group.
 */
interface CurrencyCompanion extends MissingCurrencyCheck {
  /** The metric it tells about. */
  metric: string;
  /** The currency field, as the config spells a field. */
  field: string;
  /** How many times over it is in that currency (`RowMoney.power`). */
  power: number;
  /** Alias of the `ANY` of the currency field. */
  code: string;
  /** Alias of the `DISTINCT_COUNT` of the currency field. */
  count: string;
  /** Alias of the `COUNT` of records holding an amount and no currency. */
  missing: string;
}

/** The aliases of the companions of the metric `alias` (`currencyCompanions`). */
export function companionAliases(alias: string): {
  code: string;
  count: string;
  missing: string;
} {
  return currencyCompanionAliases(alias);
}

/**
 * The metrics of a config that are money in a currency each record holds,
 * with what tells their currency. A metric is one when its value is in the
 * unit of what it reads — a sum, an average, a smallest or largest, a
 * percentile, a value of one record — and that is a field whose `numeric` is
 * row-currency money and whose author declared no format of their own, or a
 * formula over such a field (`rowMoneyOf`). A count or a distinct count is
 * in no one's currency, and neither is a ratio of two amounts in one.
 *
 * Companions are asked only where the source can answer them all: on the
 * currency field both `DISTINCT_COUNT` and `ANY` in this scope, and the
 * `COUNT` a currency that may be empty asks for (`missingCurrencyCheck`),
 * and the metrics fit both the capability's `maxMetrics` and Wow's own
 * `MAX_METRICS` with them (after any per-group top-N rank metric). Where it
 * cannot, the metric is listed in `unchecked`: its currency cannot be told,
 * and a reader is told so rather than shown a sum that may add yen to
 * dollars or stamp an uncurrencied amount with another's currency. A formula
 * that combines two currencies within one record is listed there too: there
 * is no one currency to ask about (`currencyIssues` says which they are).
 */
export function currencyCompanions(
  definition: DataViewDefinition,
  config: Pick<AnalysisViewConfig, 'metrics' | 'elements'> &
    Pick<Partial<AnalysisViewConfig>, 'top'>,
): { companions: CurrencyCompanion[]; unchecked: string[] } {
  const capability = definition.analysis;
  if (!capability) return { companions: [], unchecked: [] };
  const scope = analysisScope(definition, capability, config);
  const ceiling = Math.min(
    capability.limits?.maxMetrics ?? Number.POSITIVE_INFINITY,
    AGGREGATION_LIMITS.MAX_METRICS,
  );
  const room = ceiling - config.metrics.length - (config.top ? 1 : 0);
  const companions: CurrencyCompanion[] = [];
  const unchecked: string[] = [];
  let used = 0;
  for (const metric of config.metrics) {
    const money = rowMoneyOf(metric, scope.fields);
    if (money?.crossed) unchecked.push(metric.alias);
    if (!money || money.crossed) continue;
    const [field] = money.currencies;
    const aggregation = scope.aggregations.get(field);
    const check = missingCurrencyCheck(definition, scope, money);
    const slots = check?.checkMissing ? 3 : 2;
    if (
      check &&
      aggregation?.any === true &&
      aggregation.distinctCount === true &&
      used + slots <= room
    ) {
      used += slots;
      companions.push({
        metric: metric.alias,
        ...check,
        field,
        power: money.power,
        ...companionAliases(metric.alias),
      });
    } else unchecked.push(metric.alias);
  }
  return { companions, unchecked };
}

/**
 * The metrics of a config whose currency each record holds and that the
 * source is asked about (`currencyCompanions`): an earlier period of one
 * is asked with its companion's (`serverLineMetrics`).
 */
export function checkedMoney(
  definition: DataViewDefinition,
  config: Pick<AnalysisViewConfig, 'metrics' | 'elements'> &
    Pick<Partial<AnalysisViewConfig>, 'top'>,
): ReadonlySet<string> {
  return new Set(
    currencyCompanions(definition, config).companions.map(
      companion => companion.metric,
    ),
  );
}

/**
 * The companions of a config, compiled as metrics the query asks beside its
 * own: the currency field's `DISTINCT_COUNT` and `ANY`, plus, where it may
 * be empty (`checkMissing`), a `COUNT` of records holding an amount and no
 * currency (`missingCurrencyFilter`), each carrying the metric's own
 * condition.
 */
export function compileCompanionMetrics(
  config: Pick<AnalysisViewConfig, 'metrics'>,
  companions: readonly CurrencyCompanion[],
  compileTree: (tree: FilterTree) => FilterExpression,
  prefix: string,
): AggregationMetric[] {
  const byAlias = new Map(config.metrics.map(metric => [metric.alias, metric]));
  return companions.flatMap(companion => {
    const metric = byAlias.get(companion.metric);
    const tree =
      metric && 'filter' in metric ? (metric.filter ?? undefined) : undefined;
    const predicate = tree ? compileTree(tree) : undefined;
    const options = predicate === undefined ? {} : { filter: predicate };
    const currency = relativeName(companion.field, prefix);
    const told: AggregationMetric[] = [
      aggregation.distinctCount(
        aggregation.field(currency),
        companion.count,
        options,
      ),
      aggregation.any(currency, companion.code, options),
    ];
    if (!companion.checkMissing) return told;
    const held = companion.nullableOperands.map(name =>
      relativeName(name, prefix),
    );
    const missing = missingCurrencyFilter(held, currency, predicate);
    return [...told, aggregation.count(companion.missing, { filter: missing })];
  });
}

/**
 * The metrics a derived metric is computed from, by alias, all the way
 * down: GMV ÷ orders reads GMV's currency, and a ratio of a ratio reads
 * the operands of both.
 */
export function derivedOperands(
  metric: AnalysisMetric,
  byAlias: ReadonlyMap<string, AnalysisMetric>,
  seen: Set<string> = new Set(),
): string[] {
  if (metric.type !== AggregationMetricTypes.DERIVED) return [metric.alias];
  return derivedRefs(metric.expression).flatMap(ref => {
    const operand = byAlias.get(ref);
    if (!operand || seen.has(ref)) return [];
    seen.add(ref);
    return derivedOperands(operand, byAlias, seen);
  });
}

/**
 * Whether `metric` is money whose currency each record holds — its rows
 * carry the companions (`currencyCompanions`), its operands' for a derived
 * one — and `whole`, the totals row, does not vouch for one currency over
 * every group. Then a group the rows lack (cut by the limit, dropped by
 * 「只保留」 or the top N) may have added unlike amounts, which the
 * projection never saw to read as no number (`settleRow`); a line the
 * source computed across every group holds that sum (#7970).
 */
export function currencyUnseen(
  metric: string,
  config: Pick<AnalysisViewConfig, 'metrics'>,
  rows: readonly RecordData[],
  whole: RecordData | undefined,
): boolean {
  const byAlias = new Map(config.metrics.map(entry => [entry.alias, entry]));
  const companions = config.metrics
    .filter(entry => entry.alias === metric)
    .flatMap(entry => derivedOperands(entry, byAlias))
    .map(companionAliases)
    .filter(companion => rows.some(row => companion.count in row));
  return companions.some(
    companion => companionReading(whole, companion)?.type !== 'one',
  );
}

type ExpressionUnit =
  | { kind: 'pure' }
  | {
      kind: 'amount';
      reading: CurrencyReading | undefined;
      readings: readonly CurrencyReading[];
    };

/**
 * The currency readings of `metric` on `row`, following its expression
 * (D532 ③, #8024): `reading` is the strict single-row reading
 * (`mixed > unknown > one`), while `readings` collects each surviving amount
 * operand's known currency so cross-row checks still catch one operand
 * crossing currencies beside an unread sibling. A derived metric computed
 * with a currency no companion tells — a fixed one, a formula across two —
 * reads what the projection wrote beside it (`tellCurrencies`).
 */
export function metricCurrencyUnit(
  metric: AnalysisMetric,
  byAlias: ReadonlyMap<string, AnalysisMetric>,
  row: RecordData | undefined,
): {
  reading: CurrencyReading | undefined;
  readings: readonly CurrencyReading[];
} {
  const unit = metricUnit(metric, byAlias, row, new Set());
  return unit.kind === 'amount'
    ? { reading: unit.reading, readings: unit.readings }
    : { reading: undefined, readings: [] };
}

/** The single-row currency reading of `metric` on `row` (`metricCurrencyUnit`). */
export function metricCurrencyReading(
  metric: AnalysisMetric,
  byAlias: ReadonlyMap<string, AnalysisMetric>,
  row: RecordData | undefined,
): CurrencyReading | undefined {
  return metricCurrencyUnit(metric, byAlias, row).reading;
}

function metricUnit(
  metric: AnalysisMetric,
  byAlias: ReadonlyMap<string, AnalysisMetric>,
  row: RecordData | undefined,
  seen: ReadonlySet<string>,
): ExpressionUnit {
  const companion = companionAliases(metric.alias);
  if (row !== undefined && companion.count in row) {
    const reading = companionReading(row, companion);
    return {
      kind: 'amount',
      reading,
      readings: reading === undefined ? [] : [reading],
    };
  }
  if (metric.type !== AggregationMetricTypes.DERIVED) return { kind: 'pure' };
  const inside = new Set(seen).add(metric.alias);
  return expressionUnit(metric.expression, byAlias, row, inside);
}

function expressionUnit(
  node: AnalysisDerivedExpression | undefined,
  byAlias: ReadonlyMap<string, AnalysisMetric>,
  row: RecordData | undefined,
  seen: ReadonlySet<string>,
): ExpressionUnit {
  if (!node || typeof node !== 'object') return { kind: 'pure' };
  if (node.type === DerivedExpressionTypes.METRIC_REF) {
    const operand = byAlias.get(node.metric);
    if (!operand || seen.has(node.metric)) return { kind: 'pure' };
    return metricUnit(operand, byAlias, row, seen);
  }
  if (node.type !== DerivedExpressionTypes.BINARY) return { kind: 'pure' };
  const left = expressionUnit(node.left, byAlias, row, seen);
  const right = expressionUnit(node.right, byAlias, row, seen);
  if (left.kind === 'pure' && right.kind === 'pure') return { kind: 'pure' };
  if (left.kind === 'pure') return right;
  if (right.kind === 'pure') return left;
  if (
    node.operator === AggregationExpressionOperators.DIVIDE &&
    left.reading?.type === 'one' &&
    right.reading?.type === 'one' &&
    left.reading.code === right.reading.code
  )
    return { kind: 'pure' };
  return {
    kind: 'amount',
    reading: joinCurrencies([left.reading, right.reading]),
    readings: [...left.readings, ...right.readings],
  };
}

/**
 * Whether `metric`'s expression yields an amount in its operands' currency
 * (D532 ③, #8024), given the set of non-derived metrics that carry row money:
 * a ratio of two amounts is a pure number, while amounts added or subtracted,
 * scaled by a pure number, or combined in a way the engine cannot tell stay
 * amounts.
 */
export function isMoneyExpression(
  metric: AnalysisMetric,
  byAlias: ReadonlyMap<string, AnalysisMetric>,
  moneyMetrics: ReadonlySet<string>,
  seen: ReadonlySet<string> = new Set(),
): boolean {
  if (metric.type !== AggregationMetricTypes.DERIVED)
    return moneyMetrics.has(metric.alias);
  const inside = new Set(seen).add(metric.alias);
  return expressionIsMoney(metric.expression, byAlias, moneyMetrics, inside);
}

function expressionIsMoney(
  node: AnalysisDerivedExpression | undefined,
  byAlias: ReadonlyMap<string, AnalysisMetric>,
  moneyMetrics: ReadonlySet<string>,
  seen: ReadonlySet<string>,
): boolean {
  if (!node || typeof node !== 'object') return false;
  if (node.type === DerivedExpressionTypes.METRIC_REF) {
    const operand = byAlias.get(node.metric);
    if (!operand || seen.has(node.metric)) return false;
    return isMoneyExpression(operand, byAlias, moneyMetrics, seen);
  }
  if (node.type !== DerivedExpressionTypes.BINARY) return false;
  const left = expressionIsMoney(node.left, byAlias, moneyMetrics, seen);
  const right = expressionIsMoney(node.right, byAlias, moneyMetrics, seen);
  if (!left && !right) return false;
  if (node.operator === AggregationExpressionOperators.DIVIDE && left && right)
    return false;
  return true;
}

/**
 * Whether the rows that measured `metric` are in different currencies:
 * money whose currency each record holds, each row in one currency, yet
 * not all in the same one — a yen day beside a dollar day. No row is a sum
 * of unlike amounts (`settleRow`), but a line that adds across the rows is.
 * A derived ratio of two amounts in one currency is a pure number (D532 ③)
 * and never crosses currencies across rows.
 */
export function currenciesAcross(
  metric: string,
  config: Pick<AnalysisViewConfig, 'metrics'>,
  rows: readonly RecordData[],
  numericMetrics?: Iterable<string>,
): boolean {
  const byAlias = new Map(config.metrics.map(entry => [entry.alias, entry]));
  const entry = byAlias.get(metric);
  if (!entry) return false;
  const text = measuresExactText(entry, numericMetrics);
  const measured = rows.filter(
    row => measuredNumber(row[metric], text) !== undefined,
  );
  // A row whose currency nobody could read (its records hold none) says
  // nothing either way; it must not hide a yen day beside a dollar day.
  return (
    joinCurrencies(
      measured.flatMap(row => metricCurrencyUnit(entry, byAlias, row).readings),
    )?.type === 'mixed'
  );
}

/**
 * The one currency `metric`'s amount on `row` is in — following its
 * expression for a derived metric (D532 ③) — or none: a pure number, several
 * currencies, or none anybody could read. What compares two amounts read off
 * different rows or metrics (a funnel's stages, a card's delta) asks it of
 * each.
 */
export function amountCurrency(
  metric: string,
  config: Pick<AnalysisViewConfig, 'metrics'>,
  row: RecordData | undefined,
): string | undefined {
  const byAlias = new Map(config.metrics.map(entry => [entry.alias, entry]));
  const entry = byAlias.get(metric);
  const reading = entry && metricCurrencyReading(entry, byAlias, row);
  return reading?.type === 'one' ? reading.code : undefined;
}

/**
 * Per drawn points (`CartesianData.points`, kept by every copy of the data
 * that spreads it): whether a series' amounts at some points of the axis
 * are in different currencies (`currenciesAcross` over the rows they were
 * read off), and whether an earlier-period change (`previous`,
 * `previous-year`) lacks verified matching currencies (#8010). Kept beside
 * the points rather than on them, since the shape is public and frozen.
 */
interface PointCurrencies {
  crosses(key: string, at: readonly unknown[]): boolean;
  earlierUnverified(key: string, before: unknown, at: unknown): boolean;
}

const CROSSINGS = new WeakMap<object, PointCurrencies>();

/** Registers what `crossesCurrencies` and `earlierCurrencyUnverified` answer for `points`. */
export function registerCrossings(
  points: object,
  currencies: PointCurrencies,
): void {
  CROSSINGS.set(points, currencies);
}

/**
 * Whether series `key`'s amounts at the points `at` (their `x`) are in
 * different currencies; false where nothing registered says so (no money,
 * or points no projection drew).
 */
export function crossesCurrencies(
  points: object,
  key: string,
  at: readonly unknown[],
): boolean {
  return CROSSINGS.get(points)?.crosses(key, at) === true;
}

/**
 * Whether a change from an earlier-period line (`previous` or
 * `previous-year`) to series `key` at `at` cannot verify that both periods
 * share one currency (`before` is the previous point's `x` only when the
 * line is `previous` on a consecutive timeline, else `undefined`). False
 * for metrics that are not row-currency money or points no projection drew.
 */
export function earlierCurrencyUnverified(
  points: object,
  key: string,
  before: unknown,
  at: unknown,
): boolean {
  return CROSSINGS.get(points)?.earlierUnverified(key, before, at) === true;
}

/** Readings of several companions, joined: see `joinCurrencies`. */
export function companionsReading(
  row: RecordData | undefined,
  companions: readonly Pick<CurrencyCompanion, 'code' | 'count'>[],
): CurrencyReading | undefined {
  return joinCurrencies(
    companions.map(companion => companionReading(row, companion)),
  );
}

/**
 * The codes a result says about its money beside the rows
 * (`currencyIssues`): drawn beside the result they are about, with the offer
 * to group by the currency field where that would answer them.
 */
export const CURRENCY_ISSUE_CODES: readonly string[] = [
  'analysis.result.mixed-currency',
  'analysis.metric.currency-unchecked',
  'analysis.metric.currency-crossed',
];

/**
 * What a result says about its money: each metric some of whose rows are
 * in several currencies — blank there, and why (`analysis.result.mixed-currency`)
 * — and each whose currency the source could not be asked for
 * (`analysis.metric.currency-unchecked`), whose sums may add unlike
 * amounts unseen. Both name the currency field (`field`, and the raw
 * `currencyField` a screen offers to group by), because grouping by it is
 * what separates the amounts. A result already grouped by it is in one
 * currency per row and says nothing: its companions tell each row's.
 *
 * A formula that combines two currencies within one record is said whatever
 * the grouping (`analysis.metric.currency-crossed`), naming both (`field`
 * and `otherCurrency`, a field or a fixed code) and offering nothing: no
 * group of records makes a yen less a dollar an amount. So is a derived
 * metric that combines two (`metricsMoney`), or reads one that does: a row
 * known to hold both has no number (`settleRow`), one whose currency nobody
 * could read has one nobody can vouch for.
 */
export function currencyIssues(
  definition: DataViewDefinition,
  config: Pick<AnalysisViewConfig, 'metrics' | 'elements' | 'groups'> &
    Pick<Partial<AnalysisViewConfig>, 'top'>,
  rows: readonly RecordData[],
): Issue[] {
  const { companions, unchecked } = currencyCompanions(definition, config);
  const index = new Map(
    config.metrics.map((metric, at) => [metric.alias, at] as const),
  );
  const grouped = (field: string) =>
    config.groups.some(group => group.field === field);
  const found: Issue[] = [];
  const omitted: string[] = [];
  for (const companion of companions) {
    // Grouped by its currency, every row is in one; the whole under
    // 「合计」 still holds them all and says so in its own cell.
    if (grouped(companion.field)) continue;
    if (rows.length > 0 && !rows.some(row => companion.count in row)) {
      omitted.push(companion.metric);
      continue;
    }
    if (!rows.some(row => companionReading(row, companion)?.type === 'mixed'))
      continue;
    found.push(
      issue(
        'analysis.result.mixed-currency',
        ['metrics', index.get(companion.metric) ?? 0],
        {
          metric: companion.metric,
          field: companion.field,
          currencyField: companion.field,
        },
        'warning',
      ),
    );
  }
  const capability = definition.analysis;
  if (!capability) return found;
  const { fields } = analysisScope(definition, capability, config);
  const money = metricsMoney(config.metrics, name => fields.get(name));
  const derived = config.metrics
    .filter(metric => metric.type === AggregationMetricTypes.DERIVED)
    .map(metric => metric.alias)
    .filter(alias => isCrossed(money.get(alias) ?? PLAIN));
  for (const alias of [...unchecked, ...omitted, ...derived]) {
    const at = ['metrics', index.get(alias) ?? 0];
    const uses = money.get(alias) ?? PLAIN;
    const [currency, other] = currencyNames(uses);
    if (isCrossed(uses))
      found.push(
        issue(
          'analysis.metric.currency-crossed',
          at,
          { metric: alias, field: currency, otherCurrency: other },
          'warning',
        ),
      );
    else if (currency !== undefined && !grouped(currency))
      found.push(
        issue(
          'analysis.metric.currency-unchecked',
          at,
          { metric: alias, field: currency, currencyField: currency },
          'warning',
        ),
      );
  }
  return found;
}
