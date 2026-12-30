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
  type RecordData,
} from '../model/index.js';
import {
  carryChartCurrencies,
  hasAnyCurrency,
  hasDistinctCurrencies,
  registerChartCurrencies,
  type ScatterPointCurrency,
} from './chartCurrencies.js';
import type {
  ChartData,
  HeatmapData,
  PieData,
  PieSlice,
  ScatterData,
  ShapeContext,
} from './chart.js';
import { amountCurrency } from './currency.js';
import {
  measuredRows,
  metricReader,
  orNull,
  seriesKey,
  type RowReader,
} from './chartRows.js';
import {
  alongPart,
  forwardInTime,
  knownWindow,
  partGroup,
  timeGroup,
  withoutHoles,
  type DateGroup,
} from './timeAxis.js';

/**
 * The shaping of the three families that have no file of their own — a
 * pie, a heatmap, a scatter — and what the time families share: the period
 * still under way, named on their data. `shapeChart` reaches each through
 * the family's row of `FAMILY_RULES` (`familyRules.ts`).
 */

/**
 * Composite key of a heatmap cell. The row key is length-prefixed rather than
 * separated by a character, because no character is barred from a group value
 * and a separator one of them held would split the pair somewhere else.
 */
function cellKey(y: unknown, x: unknown): string {
  const row = seriesKey(y);
  return `${row.length}:${row}${seriesKey(x)}`;
}

/** The chart's data, with the period still under way named when there is one. */
export function withUnfinished<
  T extends ChartData & { unfinished?: { at: unknown } },
>(data: T, find: (data: T) => { at: unknown } | undefined): T {
  const unfinished = find(data);
  return unfinished
    ? carryChartCurrencies(data, { ...data, unfinished })
    : data;
}

/**
 * A pie's slices, one per row with a number: a group nothing measured — a
 * sum the projection read as null, out of the question's dates or of
 * several currencies — is no slice, and is counted rather than drawn as 0
 * (`PieData.omitted`), as a map's region is. A number not above zero is
 * no part of a whole either: no slice, counted apart (`PieData.notAboveZero`),
 * as a treemap's tile is, so the shares are of the slices above zero in the
 * drawing and in whatever reads the shape (#9933).
 *
 * A pie folds its tail into "other" at `maxSlices`, and at the palette's size
 * when nothing says otherwise — and never past it. The palette holds
 * `CHART_COLOR_SLOTS` colours and a ninth slice would wear the first one
 * again: two wedges one colour, and a legend that cannot say which is which.
 * Folding is only a sum, which every pie can take: its metric adds up, or it
 * is no pie (`chart.pie.not-additive`, D33 Q56). Slices that overlap
 * (`overlapping`) have no such sum: they are all kept, and marked.
 *
 * A pie has no axis, so its slices keep the rows' order even over time;
 * once folded they go largest first, since "the rest" means the smallest.
 */
export function shapePie(
  spec: NonNullable<AnalysisViewConfig['chart']['pie']>,
  rows: readonly RecordData[],
  read: RowReader,
  overlapping = false,
): PieData {
  const measured = measuredRows(rows, [spec.value], read);
  const slices: PieSlice[] = measured.drawn
    .filter(({ values }) => values[0] > 0)
    .map(({ row, values }) => ({
      category: row[spec.category],
      value: values[0],
    }));
  const notAboveZero = measured.drawn.length - slices.length;
  const omitted = {
    ...withOmitted(measured.omitted),
    ...(notAboveZero > 0 ? { notAboveZero } : {}),
    ...(overlapping ? { overlapping: true as const } : {}),
  };
  const cap = Math.min(spec.maxSlices ?? CHART_COLOR_SLOTS, CHART_COLOR_SLOTS);
  if (overlapping || slices.length <= cap)
    return { type: 'pie', slices, ...omitted };

  const sorted = [...slices].sort((a, b) => b.value - a.value);
  const kept = sorted.slice(0, cap - 1);
  const other = sorted
    .slice(cap - 1)
    .reduce((total, slice) => total + slice.value, 0);
  return {
    type: 'pie',
    slices: [...kept, { category: null, value: other, other: true }],
    ...omitted,
  };
}

/**
 * The count of rows a family left out for want of a number, named only when
 * there are some: a shape every row measured reads as it always has.
 */
function withOmitted(omitted: number): { omitted?: number } {
  return omitted > 0 ? { omitted } : {};
}

/**
 * A time row or column runs without holes too, as any time axis does, and
 * out to the window its conditions pin when the result is whole
 * (`knownWindow`, as a cartesian axis); the cells of a bucket that had no
 * rows are empty, as every cell the query returned no row for is — a heatmap
 * draws "no group" as no cell, one combination at a time. Over a source that
 * hides small groups (`hidesGroups`) it runs to now without a lower bound
 * too, so a hidden latest day keeps its place.
 */
export function shapeHeatmap(
  spec: NonNullable<AnalysisViewConfig['chart']['heatmap']>,
  config: AnalysisViewConfig,
  rows: readonly RecordData[],
  timeZone: string,
  now?: Date,
  valueOrder?: ShapeContext['valueOrder'],
  numericMetrics?: readonly string[],
  hidesGroups?: boolean,
): HeatmapData {
  let xs: unknown[] = [];
  let ys: unknown[] = [];
  const cells = new Map<string, number | null>();
  const cellCurrencies = new Map<string, string | undefined>();
  const read = metricReader(config, numericMetrics);

  for (const row of rows) {
    const x = row[spec.x];
    const y = row[spec.y];
    if (!xs.includes(x)) xs.push(x);
    if (!ys.includes(y)) ys.push(y);
    const key = cellKey(y, x);
    const value = orNull(read(row, spec.value));
    cells.set(key, value);
    if (value !== null) {
      cellCurrencies.set(key, amountCurrency(spec.value, config, row));
    }
  }
  // Columns run left to right and rows top to bottom, so either one over
  // time reads forward; the cells follow, being looked up by key.
  const across = timeGroup(config, spec.x);
  const down = timeGroup(config, spec.y);
  const same = (key: unknown) => key;
  const window = (axis: DateGroup) =>
    knownWindow(axis, config, rows.length, now, timeZone, hidesGroups);
  if (across)
    xs = withoutHoles(
      forwardInTime(xs, same),
      same,
      across,
      timeZone,
      same,
      window(across),
    );
  if (down)
    ys = withoutHoles(
      forwardInTime(ys, same),
      same,
      down,
      timeZone,
      same,
      window(down),
    );
  // A calendar part runs its whole cycle: 星期 × 时段 is seven rows of
  // twenty-four columns whichever hours had orders.
  const cycleAcross = partGroup(config, spec.x);
  const cycleDown = partGroup(config, spec.y);
  if (cycleAcross) xs = alongPart(xs, same, cycleAcross, same);
  if (cycleDown) ys = alongPart(ys, same, cycleDown, same);
  // A category whose field lists its values runs in the host's order: city
  // tiers 一线 to 三线及以下 down the rows, not in whichever order the sort
  // first met them — a matrix is read along its rows and columns, not from
  // its biggest cell.
  if (!across && !cycleAcross) xs = inListedOrder(xs, valueOrder?.[spec.x]);
  if (!down && !cycleDown) ys = inListedOrder(ys, valueOrder?.[spec.y]);

  const data: HeatmapData = {
    type: 'heatmap',
    xs,
    ys,
    cells: ys.map(y => xs.map(x => cells.get(cellKey(y, x)) ?? null)),
    ...(across || cycleAcross ? { xAlong: true as const } : {}),
  };
  const currencyGrid = ys.map(y =>
    xs.map(x => cellCurrencies.get(cellKey(y, x))),
  );
  const flatCurrencies = currencyGrid.flat();
  if (hasAnyCurrency(flatCurrencies)) {
    registerChartCurrencies(data, {
      type: 'heatmap',
      cells: currencyGrid,
      mixed: hasDistinctCurrencies(flatCurrencies),
    });
  }
  return data;
}

/**
 * `keys` with those `listed` first, in the listed order, and the rest — a
 * value the host never listed, the group of rows that had none — after them
 * as they came. A key matches a listed value as itself or, being a yes or a
 * no, as its word (`'true'`, `'false'`).
 */
function inListedOrder(
  keys: unknown[],
  listed: readonly (string | number)[] | undefined,
): unknown[] {
  if (!listed || listed.length === 0) return keys;
  const rank = (key: unknown) => {
    const at = listed.indexOf(
      (typeof key === 'boolean' ? String(key) : key) as string | number,
    );
    return at < 0 ? listed.length : at;
  };
  return keys
    .map((key, index) => ({ key, index, rank: rank(key) }))
    .sort((a, b) => a.rank - b.rank || a.index - b.index)
    .map(({ key }) => key);
}

/**
 * A scatter's points, one per row whose numbers place it — and size it, when
 * the spec asks for a size. A row that lacks one of them — an average over
 * no record, a metric the projection read as null — is no point: drawn at 0
 * it would claim a measurement at the one place every reader takes as
 * "zero". It is counted instead (`ScatterData.omitted`), as a boxplot counts
 * a row that lacks one of its five numbers.
 */
export function shapeScatter(
  spec: NonNullable<AnalysisViewConfig['chart']['scatter']>,
  rows: readonly RecordData[],
  read: RowReader,
  config?: Pick<AnalysisViewConfig, 'metrics'>,
): ScatterData {
  const measured = measuredRows(
    rows,
    spec.size === undefined ? [spec.x, spec.y] : [spec.x, spec.y, spec.size],
    read,
  );
  const data: ScatterData = {
    type: 'scatter',
    points: measured.drawn.map(({ row, values: [x, y, size] }) => ({
      category: row[spec.category],
      x,
      y,
      ...(spec.size === undefined ? {} : { size }),
    })),
    ...withOmitted(measured.omitted),
  };
  if (config) {
    const points: ScatterPointCurrency[] = measured.drawn.map(({ row }) => {
      const x = amountCurrency(spec.x, config, row);
      const y = amountCurrency(spec.y, config, row);
      const size =
        spec.size === undefined
          ? undefined
          : amountCurrency(spec.size, config, row);
      return {
        ...(x === undefined ? {} : { x }),
        ...(y === undefined ? {} : { y }),
        ...(size === undefined ? {} : { size }),
      };
    });
    const xs = points.map(point => point.x);
    const ys = points.map(point => point.y);
    const sizes = points.map(point => point.size);
    if (hasAnyCurrency(xs) || hasAnyCurrency(ys) || hasAnyCurrency(sizes)) {
      registerChartCurrencies(data, {
        type: 'scatter',
        points,
        mixed:
          hasDistinctCurrencies(xs) ||
          hasDistinctCurrencies(ys) ||
          hasDistinctCurrencies(sizes),
      });
    }
  }
  return data;
}
