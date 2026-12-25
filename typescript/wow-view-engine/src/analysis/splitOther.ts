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
  type DataViewDefinition,
  type RecordData,
  type RuntimeLimits,
} from '../model/index.js';
import { isPlainObject } from '../filter/index.js';
import type { CartesianData } from './cartesian.js';
import { chartFamilyOf } from './chartSkeleton.js';
import {
  metricReader,
  orNull,
  OTHER_SERIES_KEY,
  seriesKey,
} from './chartRows.js';
import {
  exactDecimalDiff,
  exactDecimalSum,
  finiteNumberOf,
  isExactNumberText,
} from '../model/values.js';
import { limitBounds } from './limitBounds.js';
import { isAdditiveMetric } from './additive.js';
import { narrowsGroups } from './top.js';

/**
 * A split into more series than the palette has colours (D33 Q56, which
 * settles Q9). Past `CHART_COLOR_SLOTS` two series would wear one colour and
 * a legend could not tell them apart, so a split whose metric adds up draws
 * its seven largest series and one grey 「其他」 for the rest — the pie's
 * 「其他」, the same colour and the same meaning. The rest is not the sum of
 * the series the rows hold past the seventh: the limit may have cut some
 * away. It is the whole of each category, from one more query grouped by
 * the axis alone (`splitWholeConfig`), less the seven kept. A metric that
 * does not add up has no rest to subtract, and is drawn whole, its colours
 * repeating; the display page says so (`CartesianData.crowded`).
 *
 * Internal to the package: the runtime asks `foldsSplit` and runs the query,
 * `shapeCartesian` folds, and `/ui` reads what they left on the data.
 */

/**
 * Whether a config's chart may fold its split at all, whatever the rows: a
 * cartesian chart split by a dimension, its one metric adding up — a rest
 * of averages is no average of anything — and no 「只保留」, since a having
 * drops groups by their numbers, so the axis's whole would count groups the
 * split never had. The one rule both the runtime (`foldsSplit`, whether to
 * ask for the whole) and the kernel (`shapeCartesian`, whether to fold a
 * whole it was handed) read.
 */
export function splitFoldable(config: AnalysisViewConfig): boolean {
  const spec = config.chart.cartesian;
  if (
    chartFamilyOf(config.chart.type) !== 'cartesian' ||
    !isPlainObject(spec) ||
    !Array.isArray(spec.series)
  )
    return false;
  const metric = spec.series[0]?.metric;
  if (
    spec.splitBy === undefined ||
    metric === undefined ||
    spec.series.length !== 1
  )
    return false;
  if (narrowsGroups(config)) return false;
  return isAdditiveMetric(config.metrics.find(one => one.alias === metric));
}

/**
 * Whether a config's chart folds its split over these rows: it may
 * (`splitFoldable`), and the rows hold more split values than colours.
 * @experimental
 */
export function foldsSplit(
  config: AnalysisViewConfig,
  rows: readonly RecordData[],
): boolean {
  const split = config.chart.cartesian?.splitBy;
  if (split === undefined || !splitFoldable(config)) return false;
  const values = new Set(rows.map(row => seriesKey(row[split])));
  return values.size > CHART_COLOR_SLOTS;
}

/**
 * The question the rest is measured by: the same range and metrics, grouped
 * by the chart's axis alone, every category of it asked for — up to the
 * ceiling a query may ask (`limitBounds`: the definition's `maxLimit`, the
 * runtime's `maxAnalysisRows`, Wow's own), since a category the rows
 * draw and this one cut would have no rest — and in no particular order,
 * since it is read by key.
 */
export function splitWholeConfig(
  definition: DataViewDefinition,
  config: AnalysisViewConfig,
  limits?: Pick<RuntimeLimits, 'maxAnalysisRows'>,
): AnalysisViewConfig {
  const x = config.chart.cartesian?.x;
  const ceiling = limitBounds(definition.analysis, limits).max;
  return {
    ...config,
    groups: config.groups.filter(group => group.alias === x),
    sort: config.sort.filter(entry => entry.alias === x),
    // On the ceiling, so no probe row is asked past it (`analysisProbeLimit`).
    limit: ceiling,
    layout: 'table',
    table: { ...config.table, totals: false },
  };
}

/**
 * How big each of `data`'s series is (`data.series`' order), the one measure
 * a split's series are ranked by — for the order a legend reads and a stack
 * builds in (`bySize`), and for which seven a fold keeps (`foldOther`):
 *
 * - the series' own metric: a split draws exactly one
 *   (`chart.splitBy.needs-one-series`), so every series of it measures the
 *   same thing and the sizes compare;
 * - the numbers it measured — a value the kernel filled in (`filled`) is a
 *   known 0 or nothing, never a size — each by its absolute value: a bar
 *   under the axis is as big as one over it, and a channel that lost ¥1M is
 *   not smaller than one that broke even (a profit, a net change);
 * - added up where the metric adds up (`additive`): a total is how much of
 *   the whole the series holds; otherwise their mean, since a total of
 *   averages grows with how many categories a series turns up in, not with
 *   how big its numbers are.
 *
 * Computed from the drawn points, so the order is the engine's own and does
 * not rest on the order a source answers groups in.
 */
function seriesSizes(
  data: Pick<CartesianData, 'points' | 'series'>,
  additive: boolean,
): number[] {
  return data.series.map(entry => {
    let total = 0;
    let count = 0;
    for (const point of data.points) {
      const value = point.values[entry.key];
      if (typeof value !== 'number' || point.filled?.includes(entry.key))
        continue;
      total += Math.abs(value);
      count += 1;
    }
    return additive || count === 0 ? total : total / count;
  });
}

/**
 * A split's series, the largest first (`seriesSizes`): what a reader looks
 * for first is the biggest, and a stack reads from the bottom up, so the
 * biggest sits at its base and heads the legend — the palette's first
 * colour goes to it. Series of one size keep the order they came in.
 */
export function bySize(
  data: Pick<CartesianData, 'points' | 'series'>,
  additive: boolean,
): CartesianData['series'] {
  const sizes = seriesSizes(data, additive);
  return data.series
    .map((entry, index) => ({ entry, index }))
    .sort((a, b) => sizes[b.index] - sizes[a.index] || a.index - b.index)
    .map(({ entry }) => entry);
}

/**
 * `data` with its series past the palette folded: the seven largest
 * (`seriesSizes`), in the order they were drawn, then 「其他」 —
 * at each category the axis's whole (`whole`, rows of `splitWholeConfig`)
 * less the seven. Where that cannot be known — a kept value not measured,
 * a category the whole did not answer — the rest is drawn as nothing,
 * never as a guess; a category every series of which the kernel filled in
 * as known to be empty is 0, filled in too.
 */
export function foldOther(
  data: CartesianData,
  config: AnalysisViewConfig,
  whole: readonly RecordData[],
  numericMetrics?: Iterable<string>,
  readOff?: ReadonlyMap<string, ReadonlyMap<string, RecordData>>,
): CartesianData {
  const x = config.chart.cartesian?.x;
  const metric = data.series[0]?.metric;
  if (
    x === undefined ||
    metric === undefined ||
    data.series.length <= CHART_COLOR_SLOTS
  )
    return data;
  // By the measure the legend is ordered by (`bySize`), so the seven kept
  // are the seven the order puts first. The kernel folds only a metric that
  // adds up (`splitFoldable`); read from the metric all the same, so a
  // caller of this alone never ranks averages by their sum.
  const sizes = seriesSizes(
    data,
    isAdditiveMetric(config.metrics.find(one => one.alias === metric)),
  );
  const kept = new Set(
    data.series
      .map((_, index) => index)
      .sort((a, b) => sizes[b] - sizes[a] || a - b)
      .slice(0, CHART_COLOR_SLOTS - 1),
  );
  const series = data.series.filter((_, index) => kept.has(index));
  const keys = new Set(series.map(entry => entry.key));
  const read = metricReader(config, numericMetrics);
  // A whole the row holds as an exact number text is kept as that text, so
  // the rest is the decimal it stands for (#9906).
  const totals = new Map(
    whole.map(row => {
      const measured = orNull(read(row, metric));
      const raw = row[metric];
      return [
        seriesKey(row[x]),
        measured !== null && isExactNumberText(raw) ? raw : measured,
      ] as const;
    }),
  );
  const points = data.points.map(point => {
    const values: Record<string, number | null> = {};
    for (const entry of series) values[entry.key] = point.values[entry.key];
    // Known to have had no records in every series — each one's 0 filled
    // in by the kernel — the rest is 0 too. A series nothing measured there
    // (null, and no word that it was empty) leaves the rest unknown, as a
    // kept value not measured does: drawn as nothing, never as a 0.
    const empty = data.series.every(
      entry => point.filled?.includes(entry.key) === true,
    );
    const total = totals.get(seriesKey(point.x));
    const xKey = seriesKey(point.x);
    const parts = series.map(entry => {
      const value = point.values[entry.key];
      if (typeof value !== 'number') return value;
      if (point.filled?.includes(entry.key) === true) return value;
      const raw = readOff?.get(entry.key)?.get(xKey)?.[metric];
      return isExactNumberText(raw) ? raw : value;
    });
    values[OTHER_SERIES_KEY] = empty
      ? 0
      : (typeof total === 'number' || isExactNumberText(total)) &&
          parts.every(
            part => typeof part === 'number' || isExactNumberText(part),
          )
        ? remainder(total, parts)
        : null;
    const filled = [
      ...(point.filled ?? []).filter(key => keys.has(key)),
      ...(empty ? [OTHER_SERIES_KEY] : []),
    ];
    return filled.length > 0
      ? { x: point.x, values, filled }
      : { x: point.x, values };
  });
  return {
    ...data,
    points,
    series: [
      ...series,
      { key: OTHER_SERIES_KEY, label: '', metric, other: true },
    ],
  };
}

/**
 * What the whole leaves once the parts are taken from it, as the decimal it
 * stands for: the difference in exact decimals over the numbers as written
 * — the whole's exact text where the row holds one — and never cut to a
 * number of digits, so an amount of eleven digits keeps its cents (#9906).
 * A whole that is itself a double's sum still carries that sum's residue,
 * relative to the numbers it came from: three parts that make up
 * ¥1,234,567.89 left -3.49e-11, and the recommended bar chart drew
 * 「-¥0.0000000000349」 with its axis pushed below zero (the second review,
 * R2-19). A rest within that residue — a few units in the last place of
 * the largest number in the sum — is nothing; fifty under 98,765,432,109.87
 * is fifty.
 */
function finiteTerm(value: number | `${number}`): number | undefined {
  return typeof value === 'number'
    ? Number.isFinite(value)
      ? value
      : undefined
    : finiteNumberOf(value);
}

function remainder(
  total: number | `${number}`,
  parts: readonly (number | `${number}`)[],
): number | null {
  // In exact decimals over the numbers as written — the row's exact text
  // where it has one — so an amount of eleven digits keeps its cents and
  // nothing is left of a double's residue to clamp (#9906).
  const taken = exactDecimalSum(parts);
  const exact = taken === null ? null : exactDecimalDiff(total, taken);
  const whole = finiteTerm(total);
  let rest: number | undefined;
  if (exact !== null) {
    rest = finiteNumberOf(exact);
    if (rest === undefined) return null;
  } else {
    if (whole === undefined) return null;
    let left = whole;
    for (const part of parts) {
      const value = finiteTerm(part);
      if (value === undefined) return null;
      left -= value;
    }
    if (!Number.isFinite(left)) return null;
    rest = left;
  }
  // A whole the row holds as exact text carries no residue. One a double
  // sum gave carries that sum's: a few units in the last place of the
  // largest number in it, never a rest anyone measured (#9906).
  if (typeof total === 'string' || whole === undefined) return rest;
  let scale = Math.abs(whole);
  for (const part of parts) {
    const value = finiteTerm(part);
    if (value === undefined) return rest;
    scale = Math.max(scale, Math.abs(value));
  }
  return Math.abs(rest) <= scale * Number.EPSILON * (parts.length + 1)
    ? 0
    : rest;
}
