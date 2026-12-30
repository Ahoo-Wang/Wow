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
  CHART_COLOR_SLOTS,
  type AnalysisViewConfig,
  type ChartType,
  type RecordData,
  AggregationGroupTypes,
} from '../model/index.js';
import {
  absenceReader,
  answeredEmpty,
  groupKeyText,
  metricReader,
  orNull,
  owns,
  OTHER_SERIES_KEY,
  seriesKey,
} from './chartRows.js';
import {
  alongPart,
  consecutive,
  forwardInTime,
  inNumberOrder,
  knownWindow,
  partGroup,
  partialBuckets,
  timeGroup,
  withoutHoles,
} from './timeAxis.js';
import { bucketReach } from './metricWindow.js';
import type { ShapeContext } from './chart.js';
import { deriveLines, type CartesianGap, type DerivedLine } from './derived.js';
import {
  placeLines,
  seriesExtremes,
  type PlacedLine,
  type SeriesExtremes,
} from './references.js';
import { peaksOnlyLabels } from './chartFamilies.js';
import { bySize, foldOther, splitFoldable } from './splitOther.js';
import { isAdditiveMetric } from './additive.js';
import { hasAnyCurrency, registerChartCurrencies } from './chartCurrencies.js';
import {
  amountCurrency,
  companionAliases,
  currenciesAcross,
  heldCurrency,
  registerCrossings,
} from './currency.js';

/**
 * What a bar, line, area or combo chart draws: the categories, each series'
 * values and the derived lines.
 * @experimental
 */
export interface CartesianData {
  type: 'cartesian';
  chart: ChartType;
  /**
   * One entry per x value, already pivoted when `splitBy` is configured.
   * `filled` names the series whose value here the kernel filled in rather
   * than measured — a day the rows lack, a split combination they lack —
   * so a drawing can tell a known 0 from a counted one (decisions.md D21,
   * Q14): it writes no label on it, and says why in the tooltip.
   */
  points: {
    x: unknown;
    values: Record<string, number | null>;
    filled?: string[];
  }[];
  /**
   * One entry per drawn line or bar. `key` is the record key of the points'
   * values and is injective over group values, so it may carry a type tag;
   * `label` is what a legend shows, the value as it prints. A pivoted series
   * also keeps the raw split `value`, for a UI to show as its field does.
   */
  series: {
    key: string;
    label: string;
    metric: string;
    value?: unknown;
    /**
     * The split's folded rest (D33 Q56): every split value past the seven
     * drawn, at each category the axis's whole less them (`foldOther`). No
     * group of the rows, so it names no value and no press follows it up.
     */
    other?: true;
  }[];
  /**
   * The x is a time axis whose points are its buckets one after another —
   * earliest first, no bucket skipped (`consecutive`), the missing value's
   * last — so two points side by side are a bucket and the one before it
   * (`bucketChange`). Absent where the axis is not time, or where a hole
   * could not be placed and the points may skip one.
   */
  timeline?: true;
  /**
   * The x runs a calendar part's whole cycle (`alongPart`) — the hours of a
   * day, the days of a week — in its own order: an axis read along, whose
   * names are written flat every few as a time axis's are, never slanted.
   */
  cycle?: true;
  /**
   * The x values whose period is not whole (`partialBuckets`, #9905): the
   * one still under way, and one the question's window cuts short. Drawn,
   * and read for nothing: no change against the period before, no average
   * or median, no extreme, no trend through them. Absent where none is.
   */
  partial?: unknown[];
  /**
   * The period still under way at the axis's end (`unfinishedBucket`): drawn
   * and marked, and left out of what the chart is read to say. Absent when
   * every period had ended, or when the question carries no `now`.
   */
  unfinished?: { at: unknown };
  /**
   * The spec's reference lines where the kernel placed them — a statistic
   * at the number it came to over the measured values (`placeLines`).
   * Absent when the spec has none.
   */
  references?: PlacedLine[];
  /**
   * The lines computed from a drawn metric over the time axis (D33 batch B):
   * a trend, a moving average, a running total. Absent when none is drawn.
   */
  derived?: DerivedLine[];
  /**
   * Each series' highest and lowest measured point, when the spec asks —
   * or when its bars, left to their default, write only those two
   * (`peaksOnlyLabels`).
   */
  extremes?: SeriesExtremes;
  /**
   * What the spec asked for that the kernel did not draw, each with why —
   * a running total over rows cut short, an average over a split (Q53).
   */
  gaps?: CartesianGap[];
  /**
   * More series than the palette has colours, drawn all the same, so some
   * wear one colour twice: a split whose metric does not add up has no rest
   * to fold into 「其他」 (D33 Q56), and the display page suggests another
   * reading. Absent where every series has a colour of its own.
   */
  crowded?: true;
  /**
   * The source leaves out the groups of few records
   * (`ShapeContext.hidesGroups`), so what the rows lack is not known: no
   * value here is `filled`, and a running line, which adds up every group,
   * is not drawn (`DerivedGap`, `hidden`). Absent where it leaves none out.
   */
  hidesGroups?: true;
  /**
   * The x's values overlap (`ShapeContext.overlapping`): a record counts at
   * several of them, so no running line adds them up (`derivedGap`). Absent
   * where each record is at one.
   */
  overlapping?: true;
  /**
   * The split's values overlap: a record counts in several series, so the
   * series at one x add up to no whole and nothing is said of their sum.
   * Absent where each record is in one, or the chart is not split.
   *
   * @experimental
   */
  splitOverlapping?: true;
}

/** Whether the metric `alias` names adds up, so a group of nothing is 0. */
function adds(config: AnalysisViewConfig, alias: string): boolean {
  return isAdditiveMetric(
    config.metrics.find(metric => metric.alias === alias),
  );
}

/**
 * A pivot fills every combination its rows lack: 0 for a metric that adds
 * when the combination is known to have had no records (`absenceReader`) —
 * 「华东 has no 已取消」 is a count of zero, and left out it drew as no data,
 * a stacked area of lone dots floating at the stack's height — and nothing
 * otherwise: an average of no records is no number, and a combination the
 * limit or 「只保留」 cut, or the source may have hidden (`hidesGroups`), is
 * not known to be empty. A time x runs without holes (`withoutHoles`), each
 * hole filled by the same rule — and out to the window its conditions pin
 * on the axis's field, when the question itself dropped none (`knownWindow`,
 * the trend card's rule): 「近 30 天」 with no records on the first five is
 * thirty days, the first five known zeros, not an axis that starts on the
 * sixth. A split fills each of its series there, one combination at a time,
 * as it does between the buckets. The spec's `missing: 'gap'` fills every
 * one of them with nothing instead; the holes still stand on the axis,
 * where their time is.
 */
export function shapeCartesian(
  type: ChartType,
  spec: NonNullable<AnalysisViewConfig['chart']['cartesian']>,
  config: AnalysisViewConfig,
  rows: readonly RecordData[],
  timeZone: string,
  context: ShapeContext,
  /** The totals row, when it ran: what vouches for a line's currency. */
  whole?: RecordData,
): CartesianData {
  const { cutShort = false, splitWhole, now, numericMetrics } = context;
  const { overlapping } = context;
  const hidesGroups = context.hidesGroups === true;
  const byX = new Map<unknown, Record<string, number | null>>();
  // A histogram the source filled itself (`dense`) answers an empty bucket
  // with counts 0 and value metrics null: a sum that read no records is a
  // known 0 there (`answeredEmpty`), filled and named so (Q14), as a hole
  // the kernel places itself is. Any other null is no number. Asked to leave
  // gaps, nothing is filled.
  const answered = spec.missing === 'gap' ? () => false : answeredEmpty(config);
  const read = metricReader(config, numericMetrics);
  const emptyAt = new Map<unknown, Set<string>>();
  const seriesKeys = new Map<
    string,
    { label: string; metric: string; value?: unknown }
  >();
  // Each series' row at each x, for what compares two points
  // (`registerCrossings`).
  const readOff = new Map<string, Map<string, RecordData>>();

  for (const row of rows) {
    const x = row[spec.x];
    const values = byX.get(x) ?? {};
    for (const series of spec.series) {
      // A pivot names each series by the split value; otherwise by the metric.
      const split = spec.splitBy === undefined ? undefined : row[spec.splitBy];
      const key = spec.splitBy === undefined ? series.metric : seriesKey(split);
      seriesKeys.set(key, {
        label: spec.splitBy === undefined ? series.metric : groupKeyText(split),
        metric: series.metric,
        ...(spec.splitBy === undefined ? {} : { value: split }),
      });
      values[key] = orNull(read(row, series.metric));
      const along = readOff.get(key) ?? new Map<string, RecordData>();
      readOff.set(key, along.set(seriesKey(x), row));
      if (answered(row, series.metric))
        emptyAt.set(x, (emptyAt.get(x) ?? new Set()).add(key));
    }
    byX.set(x, values);
  }

  const series = [...seriesKeys].map(([key, entry]) => ({ key, ...entry }));
  const absent = absenceReader(config, rows, hidesGroups);
  const additive = new Set(
    series.filter(entry => adds(config, entry.metric)).map(entry => entry.key),
  );
  // Asked to leave them empty (`missing: 'gap'`), nothing is filled at all:
  // the analyst knows the rows better than the rule, and a line broken where
  // they end is a drawing choice — the rows and the query are the same.
  const fills = spec.missing !== 'gap';
  // A bucket a metric's own dates miss counted nothing it names, records or
  // none: no known 0 of it there (`bucketReach`).
  const outAt = bucketReach(config, { now, timeZone });
  const missing = (
    entry: (typeof series)[number],
    x: unknown,
  ): number | null => {
    // The bucket's keys, the split's too: a date group may be the split.
    const at = {
      [spec.x]: x,
      ...(spec.splitBy === undefined ? {} : { [spec.splitBy]: entry.value }),
    };
    return fills &&
      additive.has(entry.key) &&
      !outAt(at).includes(entry.metric) &&
      absent(at)
      ? 0
      : null;
  };

  /** A point at `x`: the values measured, the rest filled and named so. */
  const pointAt = (
    x: unknown,
    values: Record<string, number | null>,
  ): CartesianData['points'][number] => {
    const filled: string[] = [];
    const drawn = Object.fromEntries(
      series.map(entry => {
        if (owns(values, entry.key)) {
          if (emptyAt.get(x)?.has(entry.key) !== true)
            return [entry.key, values[entry.key]];
          filled.push(entry.key);
          return [entry.key, 0];
        }
        const value = missing(entry, x);
        if (value !== null) filled.push(entry.key);
        return [entry.key, value];
      }),
    );
    return filled.length > 0
      ? { x, values: drawn, filled }
      : { x, values: drawn };
  };
  let points = [...byX].map(([x, values]) => pointAt(x, values));
  const axis = timeGroup(config, spec.x);
  const cycle = partGroup(config, spec.x);
  if (cycle)
    points = alongPart(
      points,
      point => point.x,
      cycle,
      x => pointAt(x, {}),
    );
  if (axis)
    points = withoutHoles(
      forwardInTime(points, point => point.x),
      point => point.x,
      axis,
      timeZone,
      x => pointAt(x, {}),
      knownWindow(axis, config, rows.length, now, timeZone, hidesGroups),
    );
  const shaped: CartesianData = {
    type: 'cartesian',
    chart: type,
    points,
    ...(axis && consecutive(points, point => point.x, axis, timeZone)
      ? { timeline: true as const }
      : {}),
    ...(cycle ? { cycle: true as const } : {}),
    series: splitOrder(config, spec, points, series),
    ...(hidesGroups ? { hidesGroups: true as const } : {}),
    ...(overlapping?.has(spec.x) ? { overlapping: true as const } : {}),
    ...(spec.splitBy !== undefined && overlapping?.has(spec.splitBy)
      ? { splitOverlapping: true as const }
      : {}),
  };
  // Past the palette, a split that may fold (`splitFoldable`: it adds up,
  // nothing kept by 「只保留」) folds its rest into 「其他」 where the axis's
  // whole is known (`foldOther`); anything else is drawn whole, and says
  // its colours repeat — a whole handed in for any other split included.
  const data =
    splitWhole && splitFoldable(config, overlapping)
      ? foldOther(shaped, config, splitWhole, numericMetrics, readOff)
      : shaped;
  const crowded = data.series.length > CHART_COLOR_SLOTS;
  // 「其他」 is each category's whole less the series kept: read off the
  // whole's row, which says its currencies as any row does.
  const wholeAt =
    data !== shaped && splitWhole
      ? new Map(splitWhole.map(row => [seriesKey(row[spec.x]), row] as const))
      : undefined;
  registerCrossings(data.points, {
    crosses(key, at) {
      const other = key === OTHER_SERIES_KEY;
      const metric = other
        ? spec.series[0]?.metric
        : seriesKeys.get(key)?.metric;
      const along = other ? wholeAt : readOff.get(key);
      const read = at.flatMap((x): RecordData[] => {
        const row = along?.get(seriesKey(x));
        return row === undefined ? [] : [row];
      });
      return (
        metric !== undefined &&
        currenciesAcross(metric, config, read, numericMetrics)
      );
    },
    earlierUnverified(key, before, at) {
      const metric = seriesKeys.get(key)?.metric;
      if (
        metric === undefined ||
        !rows.some(row => companionAliases(metric).count in row)
      )
        return false;
      if (before === undefined) return true;
      const along = readOff.get(key);
      const previous = heldCurrency(
        metric,
        config,
        along?.get(seriesKey(before)),
      );
      const current = heldCurrency(metric, config, along?.get(seriesKey(at)));
      return (
        previous === undefined || current === undefined || previous !== current
      );
    },
  });
  // On any time axis, a timeline or not: the lines and extremes read both.
  const partial = partialBuckets(config, spec.x, xs(data), timeZone, now);
  const marked = partial.length > 0 ? { ...data, partial } : data;
  const result: CartesianData = {
    ...marked,
    ...drawnOver(config, marked, cutShort, rows, whole, numericMetrics),
    ...(crowded ? { crowded: true as const } : {}),
  };
  const bySeries = new Map<string, (string | undefined)[]>();
  const heldBySeries = new Map<string, (string | undefined)[]>();
  for (const entry of result.series) {
    const along = entry.other === true ? wholeAt : readOff.get(entry.key);
    const codes = (codeOf: typeof heldCurrency) =>
      result.points.map(point =>
        point.filled?.includes(entry.key) ||
        typeof point.values[entry.key] !== 'number'
          ? undefined
          : codeOf(entry.metric, config, along?.get(seriesKey(point.x))),
      );
    const held = codes(heldCurrency);
    if (!hasAnyCurrency(held)) continue;
    heldBySeries.set(entry.key, held);
    bySeries.set(entry.key, codes(amountCurrency));
  }
  if (heldBySeries.size > 0)
    registerChartCurrencies(result, {
      type: 'cartesian',
      bySeries,
      heldBySeries,
    });
  return result;
}

/**
 * The order a chart's series read in — the legend from its first entry, a
 * stack from the bottom up — and so the order the palette hands its slots
 * out in. Unsplit, the series are the spec's, in the order the analyst
 * dragged them to (`SeriesList`). Split, it is the engine's, never the
 * order a source answered the rows in (Wow answers groups in the query's
 * sort and then by each group alias, which is by key):
 *
 * - a split along a scale keeps the scale's order: time forward
 *   (`DATE_HISTOGRAM`, so the first day is always the first colour), a
 *   calendar part along its cycle (`DATE_PART`), bands low to high
 *   (`HISTOGRAM`) — a size order would scramble a sequence;
 * - any other split, a category, is ordered by size, the largest first
 *   (`bySize`, `seriesSizes`); a fold past the palette puts 「其他」 last.
 *
 * The axis is untouched either way — a category axis keeps the rows' order,
 * as does the table, which is the view's (`config.sort`).
 */
function splitOrder(
  config: AnalysisViewConfig,
  spec: NonNullable<AnalysisViewConfig['chart']['cartesian']>,
  points: CartesianData['points'],
  series: CartesianData['series'],
): CartesianData['series'] {
  const split = spec.splitBy;
  if (split === undefined) return series;
  if (timeGroup(config, split))
    return forwardInTime(series, entry => entry.value);
  const group = config.groups.find(one => one.alias === split);
  if (
    group?.type === AggregationGroupTypes.DATE_PART ||
    group?.type === AggregationGroupTypes.HISTOGRAM
  )
    return inNumberOrder(series, entry => entry.value);
  const metric = series[0]?.metric;
  return bySize(
    { points, series },
    metric !== undefined && adds(config, metric),
  );
}

/**
 * What a chart draws over its marks, from the marks' own numbers: the
 * reference lines placed, the derived lines computed, the extremes found,
 * and what could not be. Each member only where the spec asked for it.
 */
function drawnOver(
  config: AnalysisViewConfig,
  data: CartesianData,
  cutShort: boolean,
  rows: readonly RecordData[],
  whole: RecordData | undefined,
  numericMetrics?: readonly string[],
): Partial<CartesianData> {
  const spec = config.chart.cartesian;
  if (!spec) return {};
  const placed = placeLines(spec, data, config, rows, numericMetrics);
  const derived = deriveLines(
    config,
    data,
    cutShort,
    rows,
    whole,
    numericMetrics,
  );
  // Asked for, or what a long row of bars writes in place of a number
  // over each (`peaksOnlyLabels`): the drawing decides which it draws.
  const extremes =
    spec.extremes === true || peaksOnlyLabels(config.chart, data.points.length)
      ? seriesExtremes(data)
      : {};
  const gaps = [...placed.gaps, ...derived.gaps];
  return {
    ...(placed.lines.length > 0 ? { references: placed.lines } : {}),
    ...(derived.lines.length > 0 ? { derived: derived.lines } : {}),
    ...(Object.keys(extremes).length > 0 ? { extremes } : {}),
    ...(gaps.length > 0 ? { gaps } : {}),
  };
}

/** The x of every point, in order. */
function xs(data: CartesianData): unknown[] {
  return data.points.map(point => point.x);
}
