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
  AggregationDateUnitName,
  AnalysisDerivedExpression,
  AnalysisViewConfig,
  RecordData,
} from '../model/index.js';
import {
  AggregationExpressionOperators,
  AggregationMetricTypes,
  DerivedExpressionTypes,
  SortDirections,
} from '../model/index.js';
import {
  absenceReader,
  answeredEmpty,
  measure,
  metricReader,
  orNull,
  rowReader,
  type RowReader,
  wholeReader,
  UNMEASURED,
} from './chartRows.js';
import {
  appliedWindow,
  bucketSpan,
  knownWindow,
  forwardInTime,
  timeGroup,
  withoutHoles,
  type DateGroup,
} from './timeAxis.js';
import { bucketReach, metricReach } from './metricWindow.js';
import { isAdditiveMetric, measuresText, readsOffSums } from './additive.js';
import { previousCompanion, yearAgoAlias } from './serverLines.js';
import {
  amountCurrency,
  companionAliases,
  currenciesAcross,
  derivedOperands,
} from './currency.js';
import { companionReading, joinCurrencies } from '../model/currency.js';
import { isExactNumberText, measuredNumber } from '../model/values.js';
import { narrowsGroups } from './top.js';

/**
 * What a metric card draws: its value, its change, its target and its trend.
 */
export interface MetricCardData {
  type: 'metric';
  /**
   * The headline. A number, except for a moment (`momentMetrics`) a source
   * answered as text — the latest of a day kept as `2026-09-18` — which is
   * written out as its column reads it rather than dropped for not being
   * one; nothing is measured, compared or aimed at over a moment. A number
   * the source sent as its exact text is that text, as its column shows it
   * (#9149); what it is compared and aimed at with is its double.
   */
  value: number | string | null;
  /**
   * The headline against another metric. `unmatched` where the question's
   * dates cut either metric's own dates short, or miss one altogether
   * (`metricReach`): 「本月至今」 against 「上月同期」 under a filter of one
   * day is one day against nothing, and the delta is null rather than a
   * change that never happened.
   */
  compare?: {
    value: number | null;
    delta: number | null;
    unmatched?: true;
  };
  target?: number;
  /**
   * The sparkline's points; `filled` where the kernel filled a bucket the
   * rows lack with 0 rather than measured it (decisions.md D21, Q14).
   */
  trend?: { x: unknown; value: number | null; filled?: true }[];
  /**
   * Over a trend read as its last period (`MetricTrend.headline` left out or
   * `last`): which period the headline is, and how it moved from the one
   * before. Absent in the `whole` reading and without a trend.
   */
  period?: MetricPeriod;
  /**
   * The headline is the whole range, over a trend read as `whole`. Its
   * `value` is null where the totals row did not answer and the buckets are
   * not every group (cut by the limit, or 「只保留」 in force): the groups
   * left out hold what nobody put a number on.
   */
  whole?: true;
  /**
   * Over a trend read as its last period: the rows stopped at the view's
   * limit before the latest period, so which period is the latest — and
   * its number — is not known. The headline is null and no period is said,
   * rather than the last bucket that fitted read as the latest (2026-09-26
   * review: 400 days from 2025-01-01 headlined 2026-02-04). The limit is
   * the one the rows stopped at.
   */
  cut?: { limit: number };
  /**
   * Over a trend read as `whole`: the totals row did not answer and the
   * buckets are not every group (cut by the limit, or 「只保留」 in force),
   * so the whole has no number — `value` is null for that reason, not for
   * want of records.
   */
  wholeUnknown?: true;
}

/**
 * The period a trend card's headline is, as its bucket key — a key the
 * card prints the way its column does.
 */
export interface MetricPeriod {
  /** The bucket the headline is. */
  at: unknown;
  /**
   * The part of `at` the headline covers, where the question's own dates
   * cut the bucket short — a month under a filter of one day is that day,
   * under 「过去 7 天」 those seven days — as instants `[from, to)` to be
   * read in `zone`. Absent where the headline is the whole bucket, which
   * its key names. The card names this span, never the bucket: a month
   * label over one day's number is the wrong period (2026-09-26 review).
   */
  span?: { from: number; to: number; zone: string };
  /** The date unit the buckets are cut in, so the card can name one. */
  unit: AggregationDateUnitName;
  /**
   * `at` had not ended when the question was asked either — it is the only
   * bucket there was — so the headline is the period so far.
   */
  unfinished?: true;
  /**
   * The latest bucket, left out of the headline because it had not ended
   * when the question was asked: a day half over compared with a whole one
   * reads as a fall every morning.
   */
  skipped?: unknown;
  /**
   * What `change` measures against (D90): the period right before — left
   * out, the default — or the same period a year earlier, which Wow
   * computed over the range shifted back a year. Against the year before
   * there is no `previous` and never `unmatched`: the shift keeps the cut.
   */
  against?: 'previous-year';
  /**
   * The period right before `at` and its value; absent when the trend holds
   * no bucket just before it (the range starts at `at`).
   */
  previous?: { at: unknown; value: number | null };
  /**
   * The headline against `previous`, or the same period a year earlier:
   * the difference, and the difference as a share of the earlier value —
   * null when either number is missing or the two are amounts in different
   * currencies, or the share when the earlier value is 0. Absent where
   * there is nothing to measure against.
   */
  change?: { delta: number; ratio: number | null } | null;
  /**
   * There is a period right before `at`, but the question's dates cut one
   * of the two short and not the other the same way — nine days of this
   * month against the whole of the last — so the two are not compared and
   * `previous` and `change` are absent. A change across unequal spans reads
   * as a fall, or a rise, that never happened.
   */
  unmatched?: true;
}

/**
 * Without a trend the query is ungrouped, so its one row is the headline.
 *
 * With one, the rows are the buckets of the sparkline, and the headline is
 * what `MetricTrend.headline` says it is. Read as its last period — the
 * default — it is the last bucket that had ended when the question was
 * asked, beside its change from the bucket before (`lastPeriod`). Read as
 * the whole, it is the totals row when its query ran — the ungrouped
 * aggregation, right for any metric — and otherwise the buckets added up,
 * which validation admits only for a metric read off sums: one that adds,
 * or a ratio of sums, divided from the summed operands (D38). Added up only
 * when they are every group: a group the limit cut or 「只保留」 dropped
 * would count as 0 in the sum, which it is not known to be
 * (`absenceReader`), so there the whole has no number.
 *
 * Compare and target read the same span as the headline: the same period's
 * row, or the whole. So a comparison with another metric is this period's
 * against that metric's this period, and a target is a goal for one period.
 */
export function metricCard(
  spec: NonNullable<AnalysisViewConfig['chart']['metric']>,
  config: AnalysisViewConfig,
  rows: readonly RecordData[],
  totals: RecordData | undefined,
  context: MetricContext,
): MetricCardData {
  const trend = spec.trend;
  const axis = trend && timeGroup(config, trend.x);
  // The sparkline is a time axis too, and validation holds `trend.x` to a
  // date bucket.
  const buckets = trend ? trendRows(trend.x, axis, config, rows, context) : [];
  const whole = trend?.headline === 'whole';
  const cut =
    trend &&
    !whole &&
    context.cutShort === true &&
    !latestFirst(config, trend.x);
  const lastBefore =
    trend && axis && !whole && !cut
      ? lastPeriod(spec.metric, trend.x, axis, buckets, config, {
          ...context,
          window: askedWindow(config, axis.field, context),
        })
      : undefined;
  const last =
    lastBefore && trend?.against === 'previous-year'
      ? yearAgo(spec.metric, lastBefore, config)
      : lastBefore;
  const wholeUnknown =
    trend !== undefined &&
    !cut &&
    (whole || !axis) &&
    totals === undefined &&
    !everyGroup(config, context);
  const headline: RecordData = !trend
    ? (rows[0] ?? {})
    : cut
      ? {}
      : whole || !axis
        ? (totals ??
          (wholeUnknown
            ? {}
            : summed(config, rows, bucketReach(config, context))))
        : (last?.row ?? {});

  // A bucket as a mark reads it: a number's exact text by its double where
  // the metric's value is a number (#9149).
  const measured = metricReader(config);
  // The ungrouped answer — the one row without a trend, the totals row
  // over one — reads an additive metric it answered null over no records
  // as its known 0 (`answeredEmpty`).
  const read: RowReader = !trend
    ? rowReader(config)
    : totals !== undefined && headline === totals
      ? wholeReader(config)
      : measured;
  const value = orNull(read(headline, spec.metric));
  const compare = spec.compare
    ? orNull(read(headline, spec.compare.metric))
    : null;
  const reach = spec.compare
    ? metricReach(config, context)
    : new Map<string, unknown>();
  const unmatched =
    spec.compare !== undefined &&
    (reach.has(spec.metric) || reach.has(spec.compare.metric));
  const written = headline[spec.metric];
  return {
    type: 'metric',
    // A number's exact text is shown as it came; a text that is no number
    // (a moment) is shown too, measured or not.
    value:
      value !== null && isExactNumberText(written)
        ? written
        : (value ?? (typeof written === 'string' ? written : null)),
    ...(spec.compare
      ? {
          compare: unmatched
            ? { value: compare, delta: null, unmatched: true as const }
            : {
                value: compare,
                // Two amounts in different currencies have no difference.
                delta: apartIn(
                  config,
                  headline,
                  spec.metric,
                  spec.compare.metric,
                )
                  ? null
                  : deltaOf(value, compare, spec.compare.mode),
              },
        }
      : {}),
    ...(spec.target === undefined ? {} : { target: spec.target }),
    ...(trend
      ? {
          trend: buckets.map(bucket => {
            const value = orNull(measured(bucket, spec.metric));
            return FILLED.get(bucket)?.has(spec.metric) === true &&
              value !== null
              ? { x: bucket[trend.x], value, filled: true as const }
              : { x: bucket[trend.x], value };
          }),
        }
      : {}),
    ...(last ? { period: last.period } : {}),
    ...(trend && whole ? { whole: true as const } : {}),
    ...(cut ? { cut: { limit: config.limit } } : {}),
    ...(wholeUnknown ? { wholeUnknown: true as const } : {}),
  };
}

/**
 * Whether the rows are every group there is: none cut by the limit, none
 * dropped by 「只保留」.
 */
function everyGroup(
  config: AnalysisViewConfig,
  context: MetricContext,
): boolean {
  return context.cutShort !== true && !narrowsGroups(config);
}

/**
 * Whether the rows run latest first on the trend's axis — the view sorted
 * by it descending before anything else — so a limit cuts the earliest
 * buckets off and the latest is always among the rows. Any other order,
 * cut short, may have left the latest out.
 */
function latestFirst(config: AnalysisViewConfig, x: string): boolean {
  const first = Array.isArray(config.sort) ? config.sort[0] : undefined;
  return first?.alias === x && first.direction === SortDirections.DESC;
}

/**
 * What the question's own conditions pin on the axis's field, read when it
 * was asked; nothing without that moment.
 */
function askedWindow(
  config: AnalysisViewConfig,
  field: string,
  context: MetricContext,
): { from: number | null; to: number | null } | undefined {
  return context.now
    ? appliedWindow(config.filter, field, context.now, context.timeZone)
    : undefined;
}

/** What a card is shaped against beside its rows. */
interface MetricContext {
  timeZone: string;
  /** When the question was asked; every bucket has ended when left out. */
  now: Date | undefined;
  /** The rows are the first groups of more (`ShapeContext.cutShort`). */
  cutShort?: boolean;
}

/**
 * The metrics `trendRows` filled in, by the row they were filled in: a
 * bucket the result lacks, or one the source answered as empty
 * (`answeredEmpty`). A sparkline point drawn from one is filled, not
 * measured.
 */
const FILLED = new WeakMap<RecordData, ReadonlySet<string>>();

/**
 * The trend's buckets, earliest first and without holes as every time axis
 * runs: a quiet day is a dip to 0, not a line drawn straight past it. A
 * hole is a row of its own, each metric 0 where it adds and the bucket is
 * known to have had no records (`absenceReader`), nothing otherwise — so a
 * hole read as the headline's period says the number it draws.
 *
 * The run reaches out to the card's own window (`knownWindow`), not only
 * between the buckets that came back: a card over 「近 7 天」 is seven days,
 * and with orders on the last day alone the six before it are six known
 * zeros — the one right before is what 「较前一日」 compares with (D39).
 */
function trendRows(
  x: string,
  axis: DateGroup | undefined,
  config: AnalysisViewConfig,
  rows: readonly RecordData[],
  context: MetricContext,
): RecordData[] {
  const { timeZone } = context;
  const forward = forwardInTime(rows, row => row[x]);
  if (!axis) return forward;
  // A histogram the source filled (`dense`) answers an empty bucket with
  // counts 0 and value metrics null: known empty unless the projection
  // wrote the null, so what adds is 0 there too, filled — the cartesian
  // projection's reading (`answeredEmpty`).
  if (axis.dense === true) {
    const empty = answeredEmpty(config);
    return forward.map(row => knownEmpty(row, config, empty));
  }
  const absent = absenceReader(config, rows);
  const outAt = bucketReach(config, context);
  return withoutHoles(
    forward,
    row => row[x],
    axis,
    timeZone,
    key => {
      const empty = absent({ [x]: key });
      // Nor where the metric's own dates miss the bucket (`bucketReach`).
      const out = outAt({ [x]: key });
      const hole: RecordData = { [x]: key };
      const filled = new Set<string>();
      for (const metric of config.metrics) {
        const zero =
          empty && isAdditiveMetric(metric) && !out.includes(metric.alias);
        hole[metric.alias] = zero ? 0 : null;
        if (zero) filled.add(metric.alias);
      }
      FILLED.set(hole, filled);
      return hole;
    },
    knownWindow(axis, config, rows.length, context.now, timeZone),
  );
}

/** `row` with every metric the source answered as empty read as a filled 0. */
function knownEmpty(
  row: RecordData,
  config: AnalysisViewConfig,
  answered: (row: RecordData, alias: string) => boolean,
): RecordData {
  const empty = config.metrics
    .map(metric => metric.alias)
    .filter(alias => answered(row, alias));
  if (empty.length === 0) return row;
  const filled: RecordData = { ...row };
  for (const alias of empty) filled[alias] = 0;
  FILLED.set(filled, new Set(empty));
  return filled;
}

/**
 * The last period of a trend: the latest bucket that had ended when the
 * question was asked, and its change from the bucket right before it.
 *
 * A period still under way is left out of the headline, because it is not
 * yet the number it will be: today compared with yesterday at nine in the
 * morning reads as a fall every morning, and a card that cries wolf is one
 * nobody reads. It still draws on the sparkline, and the card says it was
 * left out (`skipped`). Only when no bucket had ended — the range holds
 * just the current one — is the headline the period so far (`unfinished`).
 *
 * A period is the part of its bucket the question's dates hold
 * (`bucketSpan` with the `window`): a month under a filter of one day is
 * that day, over when the day is, and named by it (`span`). Two periods
 * are compared only when the dates cut neither short, or cut both to the
 * same length at the same place in their buckets — never nine days
 * against a month (`unmatched`).
 *
 * The bucket before counts only when it is the period right before — the
 * one whose end is the headline's start. `withoutHoles` puts it there
 * unless it could not place the holes, and then the neighbour in the rows
 * may be days earlier, which is no "previous period".
 */
function lastPeriod(
  metric: string,
  x: string,
  axis: DateGroup,
  buckets: readonly RecordData[],
  config: Pick<AnalysisViewConfig, 'metrics'>,
  context: MetricContext & {
    window: { from: number | null; to: number | null } | undefined;
  },
): { row: RecordData; period: MetricPeriod } | undefined {
  const timed = buckets.flatMap(row => {
    const whole = bucketSpan(axis, row[x], context.timeZone);
    const span = bucketSpan(
      axis,
      row[x],
      context.timeZone,
      context.now,
      context.window,
    );
    return span && whole ? [{ row, span, whole }] : [];
  });
  if (timed.length === 0) return undefined;
  let ended = timed.length - 1;
  while (ended >= 0 && !timed[ended].span.ended) ended -= 1;
  const index = ended === -1 ? timed.length - 1 : ended;
  const at = timed[index];
  const before = timed[index - 1];
  const adjacent =
    before && before.whole.to === at.whole.from ? before : undefined;
  const matched = adjacent && sameCut(adjacent, at) ? adjacent : undefined;
  const read = metricReader(config);
  const value = orNull(read(at.row, metric));
  const was = matched ? orNull(read(matched.row, metric)) : null;
  // A dollar month after a yen month: each is an amount, their difference
  // is none.
  const across =
    matched !== undefined &&
    currenciesAcross(metric, config, [matched.row, at.row]);
  const { span } = at;
  return {
    row: at.row,
    period: {
      at: at.row[x],
      ...(span.clipped
        ? { span: { from: span.from, to: span.to, zone: span.zone } }
        : {}),
      unit: axis.unit,
      ...(ended === -1 ? { unfinished: true as const } : {}),
      ...(index < timed.length - 1
        ? { skipped: timed[timed.length - 1].row[x] }
        : {}),
      ...(adjacent && !matched ? { unmatched: true as const } : {}),
      ...(matched
        ? {
            previous: { at: matched.row[x], value: was },
            change: across ? null : changeOf(value, was),
          }
        : {}),
    },
  };
}

/**
 * The last period measured against the same period a year earlier (D90)
 * rather than the one before (`cardLineMetrics`). Over row-currency money
 * (`companionAliases`), `PREVIOUS` counts the year-ago bucket's currencies
 * without naming which currency it was, so no change is computed (`null`,
 * #8010).
 */
function yearAgo(
  metric: string,
  last: { row: RecordData; period: MetricPeriod },
  config: Pick<AnalysisViewConfig, 'metrics'>,
): { row: RecordData; period: MetricPeriod } {
  const { row } = last;
  // The period before is not what this period is measured against.
  const period: MetricPeriod = { ...last.period };
  delete period.previous;
  delete period.change;
  delete period.unmatched;
  const alias = yearAgoAlias(metric);
  // The year-ago value is the metric's own, under another alias.
  const text = measuresText(config.metrics.find(one => one.alias === metric));
  const read = (key: string) => measuredNumber(row[key], text) ?? null;
  const value = read(metric);
  const counted = previousCompanion(alias);
  const money = companionAliases(metric).count in row;
  const was =
    !(alias in row) || (money && !(counted in row))
      ? undefined
      : money
        ? null
        : read(alias);
  return {
    row,
    period: {
      ...period,
      against: 'previous-year',
      ...(was === undefined ? {} : { change: changeOf(value, was) }),
    },
  };
}

/** The change from `was` to `value`; null where either is missing. */
function changeOf(
  value: number | null,
  was: number | null,
): MetricPeriod['change'] {
  return value === null || was === null
    ? null
    : {
        delta: value - was,
        ratio: was === 0 ? null : (value - was) / Math.abs(was),
      };
}

/**
 * Whether the dates cut two buckets alike: neither at all, or both from
 * the same distance into the bucket to the same length.
 */
function sameCut(one: CutSpan, other: CutSpan): boolean {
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

/**
 * How long after the question was asked a trend card's headline stops
 * being its last period, in milliseconds — or undefined when it never
 * will: no trend, a card read as the whole, or no bucket under way.
 *
 * The card skips the period still under way when it is asked (`lastPeriod`),
 * and that is a statement about a moment: at midnight today is over, the
 * headline should be today and the day under way tomorrow. A page left open
 * across it went on saying yesterday (2026-09-23 audit) — the rows are the
 * ones asked for then, today's only partly counted, so the card cannot just
 * move along them. The runtime asks again when this has run out
 * (`RuntimeStoreHost.expiresAt`), and the answer is the card of the new day.
 */
export function periodRollover(
  config: AnalysisViewConfig,
  rows: readonly RecordData[],
  context: { timeZone: string; now: Date },
): number | undefined {
  const spec = config.chart.type === 'metric' ? config.chart.metric : undefined;
  const trend = spec?.trend;
  if (!trend || trend.headline === 'whole') return undefined;
  const axis = timeGroup(config, trend.x);
  if (!axis) return undefined;
  const buckets = trendRows(trend.x, axis, config, rows, context);
  const window = askedWindow(config, axis.field, context);
  for (let index = buckets.length - 1; index >= 0; index -= 1) {
    const span = bucketSpan(
      axis,
      buckets[index][trend.x],
      context.timeZone,
      context.now,
      window,
    );
    if (span) return span.left;
  }
  return undefined;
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
 * has no number (`settleRow`). A
 * bucket the source answered as empty is its known 0 (`rowReader`). A
 * bucket the metric's own dates miss adds nothing to it (`bucketReach`):
 * its records are not the metric's, so its whole is the other buckets'.
 */
function summed(
  config: AnalysisViewConfig,
  rows: readonly RecordData[],
  outAt: (row: RecordData) => readonly string[],
): RecordData {
  const row: RecordData = {};
  const read = rowReader(config);
  const byAlias = new Map(config.metrics.map(entry => [entry.alias, entry]));
  const metricOf = (alias: string) => byAlias.get(alias);
  // In declaration order, so a ratio reads operands already summed.
  for (const metric of config.metrics) {
    if (isAdditiveMetric(metric)) {
      const inReach = rows.filter(
        bucket => !outAt(bucket).includes(metric.alias),
      );
      const measured = inReach.filter(
        bucket =>
          measuredNumber(bucket[metric.alias], measuresText(metric)) !==
          undefined,
      );
      if (currenciesAcross(metric.alias, config, measured)) {
        row[metric.alias] = null;
        continue;
      }
      const total = inReach.reduce<number | null>((sum, bucket) => {
        const value = read(bucket, metric.alias);
        return sum === null || value === UNMEASURED ? null : sum + value;
      }, 0);
      row[metric.alias] = total;
      if (total !== null) {
        // Same in-reach measured buckets `currenciesAcross` checked above.
        const companion = companionAliases(metric.alias);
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
    )
      // Computed from operands in different currencies — dollars less yen
      // — it is no amount, as a row the source answered is not (`settleRow`).
      row[metric.alias] =
        joinCurrencies(
          derivedOperands(metric, byAlias).map(alias =>
            companionReading(row, companionAliases(alias)),
          ),
        )?.type === 'mixed'
          ? null
          : evaluate(metric.expression, row);
  }
  return row;
}

/** A derived expression over one row's numbers; null where one is missing or a divisor is 0. */
function evaluate(
  expression: AnalysisDerivedExpression,
  row: RecordData,
): number | null {
  switch (expression.type) {
    case DerivedExpressionTypes.METRIC_REF:
      return orNull(measure(row, expression.metric));
    case DerivedExpressionTypes.CONSTANT:
      return expression.value;
    case DerivedExpressionTypes.BINARY: {
      const left = evaluate(expression.left, row);
      const right = evaluate(expression.right, row);
      if (left === null || right === null) return null;
      switch (expression.operator) {
        case AggregationExpressionOperators.ADD:
          return left + right;
        case AggregationExpressionOperators.SUBTRACT:
          return left - right;
        case AggregationExpressionOperators.MULTIPLY:
          return left * right;
        case AggregationExpressionOperators.DIVIDE:
          return right === 0 ? null : left / right;
        default:
          return null;
      }
    }
    default:
      return null;
  }
}

/** Whether metrics `a` and `b` on `row` are amounts in different currencies. */
function apartIn(
  config: Pick<AnalysisViewConfig, 'metrics'>,
  row: RecordData,
  a: string,
  b: string,
): boolean {
  const one = amountCurrency(a, config, row);
  const other = amountCurrency(b, config, row);
  return one !== undefined && other !== undefined && one !== other;
}

function deltaOf(
  value: number | null,
  compare: number | null,
  mode: 'delta' | 'percent',
): number | null {
  if (value === null || compare === null) return null;
  if (mode === 'delta') return value - compare;
  // By the comparison's size, as a period change is (`changeOf`): a loss of
  // 50 against a planned loss of 100 beat the plan by half of it, +50%.
  return compare === 0 ? null : (value - compare) / Math.abs(compare);
}
