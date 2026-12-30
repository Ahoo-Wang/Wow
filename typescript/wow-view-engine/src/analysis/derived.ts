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

import { trendLine } from './trend.js';
import type {
  AggregationDateUnitName,
  AnalysisViewConfig,
  DerivedKind,
  DerivedSeries,
  RecordData,
} from '../model/index.js';
import { AggregationDateUnits, SortDirections } from '../model/index.js';
import type { CartesianData } from './cartesian.js';
import { isPercentStacked } from './chartOptions.js';
import { partGroup, timeGroup } from './timeAxis.js';
import { isAdditiveMetric } from './additive.js';
import {
  hasEmptyBucket,
  isPrevious,
  previousCompanion,
  serverLineAlias,
  serverLineMetrics,
  serverLineValues,
} from './serverLines.js';
import { narrowsGroups } from './top.js';
import { carriedBeside } from './askedBeside.js';
import {
  absenceReader,
  measuresExactText,
  projectedNull,
} from './chartRows.js';
import {
  companionAliases,
  currenciesAcross,
  currencyUnseen,
} from './currency.js';

/**
 * Why a derived series cannot be computed over this result. A line the
 * source did not compute (D87) is computed here over the rows that came
 * back, and over rows that are not the whole axis it is silently wrong. A
 * wrong line is worse than none, so the kernel draws none and says why:
 *
 * - `split`: a split draws a series per value, and a computed line over one
 *   of them in the foreground's dashes could not say which it follows.
 * - `not-time`: the x is no time dimension; a category has no before — for
 *   a trend and a moving average.
 * - `not-sorted`: a running total or share along categories is a Pareto
 *   only in the order of the metric it follows (D38): the result must be
 *   sorted by that metric first, or it is a sum in an order nobody chose.
 * - `shares`: the chart is stacked to 100%, its axis a scale of shares; a
 *   running total of shares is nothing.
 * - `narrowed`: 「只保留」 dropped groups by their numbers.
 * - `cut-short`: the rows are the first N groups of more.
 * - `hidden`: the source leaves out the groups of few records (#10806), and
 *   a running total or share would lack what they hold.
 * - `holes`: the axis has a gap nobody can put a number on — a bucket the
 *   rows lack that is not known to be empty, or buckets the zone could not
 *   step (`CartesianData.timeline` absent).
 * - `not-additive`: a running total of an average is no total of anything,
 *   and a line that adds amounts across rows in different currencies — a
 *   running total, a share, a moving average, a trend over money whose
 *   currency each record holds, a yen day beside a dollar day — adds what
 *   does not add (`currenciesAcross`); so does a running line along groups
 *   that overlap (`CartesianData.overlapping`).
 * - `negative`: a running share over negative group values has a net whole,
 *   so its shares pass 100% or turn negative and do not hold (#8122).
 * - `too-few`: fewer measured points than the line needs (two for a trend,
 *   the window for a moving average).
 * - `unsupported`: an earlier period's value (D88) the source does not
 *   compute — its descriptor lists no `PREVIOUS`, or a year back over weeks.
 */
export type DerivedGap =
  | 'split'
  | 'not-time'
  | 'not-sorted'
  | 'shares'
  | 'narrowed'
  | 'cut-short'
  | 'hidden'
  | 'holes'
  | 'not-additive'
  | 'negative'
  | 'too-few'
  | 'unsupported';

/** One computed line, as the drawing takes it: a value per point or none. */
export interface DerivedLine {
  /** Unique among the chart's series keys and derived keys. */
  key: string;
  kind: DerivedKind;
  /** The metric alias of the series it is computed from. */
  metric: string;
  /** A moving average's window, as used. */
  window?: number;
  values: (number | null)[];
}

/**
 * A moving average's window when the analyst gave none: a week of days, a
 * month of weeks, a quarter of months — the period the unit's noise evens
 * out over — and three buckets of anything else.
 */
const DEFAULT_WINDOW: Partial<Record<AggregationDateUnitName, number>> = {
  [AggregationDateUnits.DAY]: 7,
  [AggregationDateUnits.WEEK]: 4,
  [AggregationDateUnits.MONTH]: 3,
  [AggregationDateUnits.QUARTER]: 4,
  [AggregationDateUnits.HOUR]: 24,
};

/** The window a moving average over this config's x runs over. @experimental */
export function movingWindow(
  config: AnalysisViewConfig,
  derived: Pick<DerivedSeries, 'window'>,
): number {
  if (derived.window !== undefined) return derived.window;
  const x = config.chart.cartesian?.x;
  const unit = timeGroup(config, x)?.unit;
  return (unit && DEFAULT_WINDOW[unit]) ?? 3;
}

/** A derived series' key: its kind, its metric and — averaged — its window. */
function derivedKey(
  derived: Pick<DerivedSeries, 'kind' | 'metric'>,
  window?: number,
): string {
  return `\u0002${derived.kind}:${window ?? ''}:${derived.metric}`;
}

/**
 * Why `derived` cannot be drawn over `data`, or `undefined` when it can.
 * `cutShort` is whether the rows are the first groups of more (`truncated`
 * or `atLimit`). The reasons are checked in the order a reader fixes them:
 * the chart's shape first, then the question, then what came back.
 *
 * `server` is the line Wow computed over every group (D87), by x: neither
 * 「只保留」 nor a cut is a reason; a running line draws across missing
 * buckets (holding its last value only when known empty, `readServerLine`),
 * and a moving average needs a row at every point.
 */
export function derivedGap(
  config: AnalysisViewConfig,
  data: CartesianData,
  derived: Pick<DerivedSeries, 'kind' | 'metric' | 'window'>,
  cutShort: boolean,
  server?: ReadonlyMap<unknown, number | null>,
): DerivedGap | undefined {
  const spec = config.chart.cartesian;
  if (spec?.splitBy !== undefined) return 'split';
  const running = isRunning(derived.kind);
  const time = timeGroup(config, spec?.x) !== undefined;
  if (!time) {
    if (!running) return 'not-time';
    // Along categories, the order is the result's own: the one it is
    // sorted in, which must be the metric's for the running line to mean
    // "the first N groups make up this much" (D38). A calendar part
    // (`DATE_PART`) always stands in its cycle's order, never the metric's.
    if (
      partGroup(config, spec?.x) !== undefined ||
      config.sort[0]?.alias !== derived.metric
    )
      return 'not-sorted';
  }
  if (spec && isPercentStacked(spec, data.chart)) return 'shares';
  // An earlier period is the source's alone: each point is the bucket's own.
  if (isPrevious(derived.kind)) return server ? undefined : 'unsupported';
  if (!server && narrowsGroups(config)) return 'narrowed';
  if (!server && cutShort) return 'cut-short';
  if (!server && running && data.hidesGroups) return 'hidden';
  const values = data.points.map(point => point.values[derived.metric]);
  const unmeasured = values.some(value => typeof value !== 'number');
  const holes = server
    ? !running &&
      (data.points.some(point => !server.has(point.x)) || unmeasured)
    : (time && data.timeline !== true) || unmeasured;
  if (holes) return 'holes';
  const of = config.metrics.find(metric => metric.alias === derived.metric);
  if (running && (data.overlapping || !isAdditiveMetric(of)))
    return 'not-additive';
  // A Pareto running share ("the first N groups make up this much") holds only
  // when every group part is non-negative; a negative part makes the whole a
  // net amount whose running shares can exceed 100% or turn negative (#8122).
  // When every group is on screen, `values` already holds any negative part;
  // when rows are narrowed or cut short, a hidden negative part shows up in a
  // server-computed share leaving [0, 1].
  if (
    derived.kind === 'cumulative-share' &&
    (values.some(value => typeof value === 'number' && value < 0) ||
      (server !== undefined &&
        (narrowsGroups(config) || cutShort) &&
        [...server.values()].some(
          value => typeof value === 'number' && (value < 0 || value > 1 + 1e-9),
        )))
  )
    return 'negative';
  const needs =
    derived.kind === 'moving-average' ? movingWindow(config, derived) : 2;
  // A trend is fitted through the whole periods alone (#9905).
  const fitted =
    derived.kind === 'trend'
      ? data.points.filter(point => !data.partial?.includes(point.x))
      : values;
  return fitted.length < needs ? 'too-few' : undefined;
}

/** Whether a derived kind runs along the axis, adding up as it goes. */
export function isRunning(kind: DerivedKind): boolean {
  return kind === 'cumulative' || kind === 'cumulative-share';
}

/**
 * The derived line's values over a whole series — `derivedGap` said there
 * is no hole, so every value is a number. A moving average has none before
 * its window fills: a mean of fewer points is another statistic, and
 * drawing it would bend the line's start toward whatever came first.
 */
export function derivedValues(
  values: readonly number[],
  kind: DerivedKind,
  window: number,
  whole?: readonly boolean[],
): (number | null)[] {
  switch (kind) {
    case 'cumulative': {
      let running = 0;
      return values.map(value => (running += value));
    }
    case 'cumulative-share': {
      // The whole is every group drawn — the rows are all of them, or
      // `derivedGap` would have said so. A whole of nothing has no shares.
      const whole = values.reduce((sum, value) => sum + value, 0);
      let running = 0;
      return values.map(value =>
        whole === 0 ? null : (running += value) / whole,
      );
    }
    case 'moving-average': {
      let sum = 0;
      return values.map((value, index) => {
        sum += value;
        if (index >= window) sum -= values[index - window];
        return index + 1 >= window ? sum / window : null;
      });
    }
    case 'trend':
      return trendLine(values, whole);
    case 'previous':
    case 'previous-year':
      // Outside the rows: only the source knows it (D88, `unsupported`).
      return values.map(() => null);
  }
}

/**
 * Why `derived` cannot be drawn, judged before the query that would compute
 * it (the options page's boxes): as `derivedGap`, but a line the source
 * would compute (`windows`) is judged as computed by it, over the rows on
 * screen (`rows`) and the totals row (`whole`), as `deriveLines` judges it
 * once computed.
 */
export function draftGap(
  config: AnalysisViewConfig,
  data: CartesianData,
  derived: Pick<DerivedSeries, 'kind' | 'metric' | 'window'>,
  cutShort: boolean,
  windows: readonly string[],
  rows: readonly RecordData[] = [],
  whole?: RecordData,
  maxMetrics?: number,
): DerivedGap | undefined {
  const spec = config.chart.cartesian;
  const { money, room } = carriedBeside(config, rows, maxMetrics);
  // Judge the candidate alongside the chart's other derived lines against both
  // `MAX_WINDOWS` and the query's remaining `maxMetrics` room (#8014).
  const existing = spec?.derived ?? [];
  const targetWindow =
    derived.kind === 'moving-average'
      ? movingWindow(config, derived)
      : undefined;
  const index = existing.findIndex(
    line =>
      line.kind === derived.kind &&
      line.metric === derived.metric &&
      (derived.kind !== 'moving-average' ||
        movingWindow(config, line) === targetWindow),
  );
  const candidate =
    index >= 0
      ? existing.map((line, at) => (at === index ? derived : line))
      : [...existing, derived];
  const alias = serverLineAlias(derived, targetWindow);
  const asked =
    spec !== undefined &&
    serverLineMetrics(
      windows,
      {
        ...config,
        chart: { ...config.chart, cartesian: { ...spec, derived: candidate } },
      },
      line => movingWindow(config, line),
      money,
      room,
    ).some(metric => metric.alias === alias);
  const served =
    asked && !hasEmptyBucket(config, rows, derived)
      ? new Map<unknown, number | null>(
          data.points
            .filter(point => !point.filled?.includes(derived.metric))
            .map(point => [point.x, null]),
        )
      : undefined;
  return lineGap(config, data, derived, cutShort, served, rows, whole);
}

/**
 * Why a line cannot be drawn, over the rows it would be read off: the
 * chart's and the result's reasons (`derivedGap`); a line that adds amounts
 * across rows in different currencies (`not-additive`); and a line the
 * source computed that holds a number nothing measured (`serverGap`).
 */
function lineGap(
  config: AnalysisViewConfig,
  data: CartesianData,
  derived: Pick<DerivedSeries, 'kind' | 'metric' | 'window'>,
  cutShort: boolean,
  server: ReadonlyMap<unknown, number | null> | undefined,
  rows: readonly RecordData[],
  whole: RecordData | undefined,
  numericMetrics?: Iterable<string>,
): DerivedGap | undefined {
  return (
    derivedGap(config, data, derived, cutShort, server) ??
    (!isPrevious(derived.kind) &&
    currenciesAcross(derived.metric, config, rows, numericMetrics)
      ? 'not-additive'
      : undefined) ??
    (server
      ? serverGap(config, data, derived, cutShort, rows, whole)
      : undefined)
  );
}

/** Whether `rows` carry the currency companions of the metric `alias`. */
function carriesCompanion(rows: readonly RecordData[], alias: string): boolean {
  const { count } = companionAliases(alias);
  return rows.some(row => count in row);
}

/**
 * A line the source computed (D87, D88), by x, as `rows` carry it. An
 * earlier period of money whose currency each record holds reads a bucket
 * the companions were never asked over, so its own companion comes beside
 * it (`previousCompanion`): a point whose bucket holds several currencies
 * has no number, and a line without its companion is one the source did
 * not compute.
 */
function servedLine(
  rows: readonly RecordData[],
  x: string,
  derived: Pick<DerivedSeries, 'kind' | 'metric'>,
  window: number | undefined,
  text: boolean,
): Map<unknown, number | null> | undefined {
  const alias = serverLineAlias(derived, window);
  const server = serverLineValues(rows, x, alias, text);
  if (
    !server ||
    !isPrevious(derived.kind) ||
    !carriesCompanion(rows, derived.metric)
  )
    return server;
  const counts = serverLineValues(rows, x, previousCompanion(alias), false);
  if (!counts) return undefined;
  return new Map(
    [...server].map(([at, value]) => [
      at,
      (counts.get(at) ?? 0) > 1 ? null : value,
    ]),
  );
}

/**
 * Whether a line the source computed (D87, D88) holds a number the
 * projection read as null in `rows` (`projectedNull`: out of the question's
 * dates, several currencies). The source computed the line from the number
 * it gave, and the hidden metric is never nulled (#7967). A running total
 * past such a row holds it, and so does every share and a moving average
 * over it. The period after it holds it as its previous one, so the last
 * point's own null reaches no point (a row the axis does not show counts:
 * which point follows it is not known). A year ago is records the
 * projection never read: what it declared of this year's says nothing of
 * them.
 */
function readsProjectedNull(
  derived: Pick<DerivedSeries, 'kind' | 'metric'>,
  data: CartesianData,
  rows: readonly RecordData[],
  x: string | undefined,
): boolean {
  if (derived.kind === 'previous-year') return false;
  const nulled = rows.filter(row => projectedNull(row, derived.metric));
  if (derived.kind !== 'previous') return nulled.length > 0;
  const last = data.points[data.points.length - 1]?.x;
  return nulled.some(row => x === undefined || row[x] !== last);
}

/**
 * Whether every point of a line the source computed over rows cut short
 * reads only rows that are kept: the cut keeps the first groups in the
 * order the line runs — time ascending along a timeline, the metric's
 * order along categories (`derivedGap` asks it of a running line) — so a
 * running total, a moving average or a previous period at a kept point
 * reads kept rows alone. A share reads the whole, which the cut lacks; the
 * first point's previous period is the one before the rows, cut or not.
 *
 * Along categories it vouches on the source's contract, not on the rows:
 * groups with equal values at the cut's edge stand in the same order in the
 * result and in the window only because a source orders the result by the
 * query's effective sort (Wow's `AggregationQuery.effectiveSort`: the sort,
 * then every group it does not name, ascending) and a running window by its
 * field, then by the groups ascending (Wow's `GroupWindows`), as `/testing`
 * does (`aggregate.ts`). A host's source that orders ties otherwise is
 * outside what this vouches for.
 */
function readsKept(
  config: AnalysisViewConfig,
  derived: Pick<DerivedSeries, 'kind' | 'metric'>,
): boolean {
  if (derived.kind === 'cumulative-share') return false;
  const x = config.chart.cartesian?.x;
  const first = config.sort[0];
  return timeGroup(config, x) !== undefined
    ? first?.alias === x && first.direction === SortDirections.ASC
    : first?.alias === derived.metric;
}

/**
 * Why a line the source computed over every group (D87) holds a number
 * nothing measured, or `undefined` when it holds none: a number the
 * projection read as null in `rows` (`readsProjectedNull`, `holes`); or,
 * over rows that are not every group — narrowed, or cut short where a
 * point reads a row the cut dropped (`readsKept`) — money whose currency
 * each record holds and that `whole` does not vouch is in one
 * (`currencyUnseen`): a group the rows lack may add unlike amounts, which
 * the line holds and nothing read (`narrowed`, `cut-short`). A year ago is
 * records neither the rows nor `whole` read, cut or not, so neither
 * vouches for them here.
 */
function serverGap(
  config: AnalysisViewConfig,
  data: CartesianData,
  derived: Pick<DerivedSeries, 'kind' | 'metric'>,
  cutShort: boolean,
  rows: readonly RecordData[],
  whole: RecordData | undefined,
): DerivedGap | undefined {
  const x = config.chart.cartesian?.x;
  if (readsProjectedNull(derived, data, rows, x)) return 'holes';
  // Each point's earlier bucket is read with its own currencies
  // (`servedLine`), cut or narrowed alike.
  if (isPrevious(derived.kind)) return undefined;
  const narrowed = narrowsGroups(config);
  if (!narrowed && (!cutShort || readsKept(config, derived))) return undefined;
  if (!currencyUnseen(derived.metric, config, rows, whole)) return undefined;
  return narrowed ? 'narrowed' : 'cut-short';
}

/**
 * Each asked-for line computed, or the reason it is not (`shapeCartesian`).
 * A line Wow computed (D87) is read off `rows`, where it is a hidden metric;
 * `whole` is the totals row, when it ran (`serverGap`).
 */
export function deriveLines(
  config: AnalysisViewConfig,
  data: CartesianData,
  cutShort: boolean,
  rows: readonly RecordData[] = [],
  whole?: RecordData,
  numericMetrics?: Iterable<string>,
): { lines: DerivedLine[]; gaps: CartesianGap[] } {
  const lines: DerivedLine[] = [];
  const gaps: CartesianGap[] = [];
  const spec = config.chart.cartesian;
  if (!spec?.derived?.length) return { lines, gaps };
  const absent = absenceReader(config, rows, data.hidesGroups === true);
  const empty = (at: unknown) => absent({ [spec.x]: at });
  for (const derived of spec.derived) {
    const window =
      derived.kind === 'moving-average'
        ? movingWindow(config, derived)
        : undefined;
    // A line of a metric that is a number reads its exact text (#9149, #9152).
    const of = config.metrics.find(metric => metric.alias === derived.metric);
    const server =
      derived.kind === 'trend' || hasEmptyBucket(config, rows, derived)
        ? undefined
        : servedLine(
            rows,
            spec.x,
            derived,
            window,
            measuresExactText(of, numericMetrics),
          );
    // What the projection declares of a metric it declares of the lines
    // the source drew from it: the hole the kernel's own running line and
    // moving average would refuse (#7967).
    const gap = lineGap(
      config,
      data,
      derived,
      cutShort,
      server,
      rows,
      whole,
      numericMetrics,
    );
    if (gap) {
      gaps.push({
        kind: derived.kind,
        metric: derived.metric,
        gap,
        ...(gap === 'cut-short' ? { limit: config.limit } : {}),
      });
      continue;
    }
    const values = server
      ? readServerLine(data, server, derived.kind, window ?? 0, empty)
      : derivedValues(
          data.points.map(point => point.values[derived.metric] as number),
          derived.kind,
          window ?? 0,
          data.points.map(point => !data.partial?.includes(point.x)),
        );
    lines.push({
      key: derivedKey(derived, window),
      kind: derived.kind,
      metric: derived.metric,
      ...(window === undefined ? {} : { window }),
      values,
    });
  }
  return { lines, gaps };
}

/**
 * A line Wow computed: a running line holds its last value only where a
 * missing bucket is known empty (`absenceReader`), else `null` (#10769);
 * a moving average is `null` until its window fills.
 */
function readServerLine(
  data: CartesianData,
  server: ReadonlyMap<unknown, number | null>,
  kind: DerivedKind,
  window: number,
  knownEmpty: (x: unknown) => boolean,
): (number | null)[] {
  let last: number | null = 0;
  return data.points.map((point, index) => {
    if (isPrevious(kind)) return server.get(point.x) ?? null;
    if (kind === 'moving-average')
      return index + 1 >= window ? (server.get(point.x) ?? null) : null;
    if (server.has(point.x)) last = server.get(point.x) ?? null;
    else if (!knownEmpty(point.x)) last = null;
    return last;
  });
}

/**
 * Something the spec asked the chart to draw that the kernel left out, and
 * why: a derived line (`DerivedGap`), or a statistic reference line over a
 * split, over a chart of shares, over no measured value, or — an average —
 * over rows in different currencies (`not-additive`, `placeLines`).
 */
export type CartesianGap =
  | {
      kind: DerivedKind;
      metric: string;
      gap: DerivedGap;
      /** The groups the result was cut at, for `cut-short`. */
      limit?: number;
    }
  | {
      kind: 'average' | 'median';
      metric: string;
      gap: 'split' | 'shares' | 'none-measured' | 'not-additive';
    };
