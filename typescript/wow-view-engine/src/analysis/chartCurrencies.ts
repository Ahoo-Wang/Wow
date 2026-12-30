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

import type { BoxplotData, FiveNumbers } from './boxplot.js';
import type { CandlestickData, Ohlc } from './candlestick.js';
import type { CartesianData } from './cartesian.js';
import type { ChartData, HeatmapData, ScatterData } from './chart.js';
import type { FunnelData } from './funnel.js';
import type { MapData } from './map.js';
import type { MetricCardData } from './metricCard.js';
import type { ParallelData, RadarData } from './profiles.js';
import type { CalendarData, ThemeRiverData } from './timeCharts.js';

/** Per-point currency codes for a scatter chart's three numeric slots. */
export interface ScatterPointCurrency {
  x?: string;
  y?: string;
  size?: string;
}

/**
 * Per-datum currency tables kept beside shaped `ChartData` (#8019). A datum's
 * code is the currency it is written in (`amountCurrency`); whether marks on
 * one scale are `mixed` is asked of the currencies their numbers are in,
 * however many times over (`heldCurrency`): a square of dollars beside one of
 * yen has no code and is no more alike.
 */
export type ChartCurrencyMap =
  | {
      type: 'cartesian';
      /** Keyed by `series.key`, aligned with `CartesianData.points`. */
      bySeries: ReadonlyMap<string, readonly (string | undefined)[]>;
      /** As `bySeries`, what each number is in: `mixed` of the series drawn. */
      heldBySeries: ReadonlyMap<string, readonly (string | undefined)[]>;
    }
  | {
      type: 'heatmap';
      /** Aligned with `HeatmapData.cells[row][col]`. */
      cells: readonly (readonly (string | undefined)[])[];
      mixed: boolean;
    }
  | {
      type: 'calendar';
      /** Aligned with `CalendarData.days`. */
      days: readonly (string | undefined)[];
      mixed: boolean;
    }
  | {
      type: 'map';
      /** Aligned with `MapData.regions`. */
      regions: readonly (string | undefined)[];
      mixed: boolean;
    }
  | {
      type: 'scatter';
      /** Aligned with `ScatterData.points`. */
      points: readonly ScatterPointCurrency[];
      mixed: boolean;
    }
  | {
      type: 'profiles';
      /** `profiles[profileIndex][metricIndex]`, aligned with `RadarData`/`ParallelData`. */
      profiles: readonly (readonly (string | undefined)[])[];
      mixed: boolean;
    }
  | {
      type: 'boxplot';
      /** Aligned with `BoxplotData.boxes`. */
      boxes: readonly Partial<Record<keyof FiveNumbers, string>>[];
      mixed: boolean;
    }
  | {
      type: 'candlestick';
      /** Aligned with `CandlestickData.candles`. */
      candles: readonly Partial<Record<keyof Ohlc, string>>[];
      mixed: boolean;
    }
  | {
      type: 'funnel';
      /** Aligned with `FunnelData.stages`. */
      stages: readonly (string | undefined)[];
      mixed: boolean;
    }
  | {
      type: 'metric';
      /** Currency of the card's headline value, if known. */
      headline?: string;
      /** Currency of the compared metric's value, if known. */
      compare?: string;
      /** Aligned with `MetricCardData.trend`. */
      trend?: readonly (string | undefined)[];
      mixed: boolean;
    };

const CURRENCIES = new WeakMap<ChartData, ChartCurrencyMap>();

/** Internal theme-river flags kept beside shaped `ThemeRiverData`. */
export interface ThemeRiverMeta {
  /** Whether the folded 「其他」 at each time index mixes measured and guessed streams. */
  partial?: readonly boolean[];
  /** Whether any measured cell in the river was below zero. */
  negative?: true;
}

const RIVER_META = new WeakMap<ThemeRiverData, ThemeRiverMeta>();

/** Registers internal theme-river metadata beside a shaped `ThemeRiverData`. */
export function registerThemeRiverMeta(
  data: ThemeRiverData,
  meta: ThemeRiverMeta,
): void {
  RIVER_META.set(data, meta);
}

/**
 * Whether a folded 「其他」 point marked `guessed` still carries a measured
 * sum from at least one folded stream (so it reads its measured sum marked
 * partial rather than 「—」).
 */
export function isThemeRiverPartial(
  data: ThemeRiverData,
  timeIndex: number,
  streamIndex: number,
): boolean {
  if (
    data.streams[streamIndex]?.other !== true ||
    data.guessed?.[timeIndex]?.[streamIndex] !== true
  )
    return false;
  const meta = RIVER_META.get(data);
  if (meta) return meta.partial?.[timeIndex] === true;
  return (data.values[timeIndex]?.[streamIndex] ?? 0) !== 0;
}

/**
 * Whether a theme river holds any negative value, either in its drawn
 * `values` or in a folded stream before folding — bands cannot have negative
 * width.
 */
export function hasNegativeThemeRiver(data: ThemeRiverData): boolean {
  if (RIVER_META.get(data)?.negative === true) return true;
  return data.values.some(row => row.some(value => value < 0));
}

/** Whether `codes` holds at least one known currency code. */
export function hasAnyCurrency(codes: Iterable<string | undefined>): boolean {
  for (const code of codes) {
    if (code !== undefined) return true;
  }
  return false;
}

/** Whether `codes` holds two or more distinct currency codes. */
export function hasDistinctCurrencies(
  codes: Iterable<string | undefined>,
): boolean {
  let first: string | undefined;
  for (const code of codes) {
    if (code === undefined) continue;
    if (first === undefined) first = code;
    else if (code !== first) return true;
  }
  return false;
}

/** Registers per-datum currencies beside a shaped `ChartData`. */
export function registerChartCurrencies(
  data: ChartData,
  map: ChartCurrencyMap,
): void {
  CURRENCIES.set(data, map);
}

/** Carries registered currencies when `to` is a shallow copy of `from` (e.g. `sayAll`, `withUnfinished`, `withoutHidden`). */
export function carryChartCurrencies<T extends ChartData>(
  from: ChartData,
  to: T,
): T {
  if (from !== to) {
    const map = CURRENCIES.get(from);
    if (map) CURRENCIES.set(to, map);
    if (from.type === 'themeRiver' && to.type === 'themeRiver') {
      const meta = RIVER_META.get(from);
      if (meta) RIVER_META.set(to, meta);
    }
  }
  return to;
}

/**
 * Whether the drawn values of `data` include amounts in different currencies
 * on the same metric/scale, so the chart should note that amounts are in
 * different currencies. For cartesian charts, evaluates only currently visible
 * `data.series` grouped by metric so hiding a series updates the note.
 */
export function hasMixedChartCurrencies(data: ChartData): boolean {
  const map = CURRENCIES.get(data);
  if (!map) return false;
  if (map.type !== 'cartesian') return map.mixed;
  if (data.type !== 'cartesian') return false;
  const byMetric = new Map<string, Set<string>>();
  for (const entry of data.series) {
    const codes = map.heldBySeries.get(entry.key);
    if (!codes) continue;
    let seen = byMetric.get(entry.metric);
    if (!seen) {
      seen = new Set();
      byMetric.set(entry.metric, seen);
    }
    for (const code of codes) {
      if (code !== undefined) {
        seen.add(code);
        if (seen.size > 1) return true;
      }
    }
  }
  return false;
}

/** The currency of cartesian series `seriesKey` at point `index`, if known. */
export function cartesianCurrencyAt(
  data: CartesianData,
  seriesKey: string,
  index: number,
): string | undefined {
  const map = CURRENCIES.get(data);
  return map?.type === 'cartesian'
    ? map.bySeries.get(seriesKey)?.[index]
    : undefined;
}

/**
 * The shared currency of a bar stack at point `index`: returns the single
 * currency when every measured member at `index` has the same currency, else
 * `undefined`.
 */
export function cartesianStackCurrencyAt(
  data: CartesianData,
  members: readonly { key: string }[],
  index: number,
): string | undefined {
  const map = CURRENCIES.get(data);
  if (map?.type !== 'cartesian') return undefined;
  const point = data.points[index];
  if (!point) return undefined;
  let shared: string | undefined;
  for (const member of members) {
    if (point.filled?.includes(member.key)) continue;
    if (typeof point.values[member.key] !== 'number') continue;
    const code = map.bySeries.get(member.key)?.[index];
    if (code === undefined) return undefined;
    if (shared === undefined) shared = code;
    else if (code !== shared) return undefined;
  }
  return shared;
}

/** The currency of heatmap cell `(row, col)`, if known. */
export function heatmapCurrencyAt(
  data: HeatmapData,
  row: number,
  col: number,
): string | undefined {
  const map = CURRENCIES.get(data);
  return map?.type === 'heatmap' ? map.cells[row]?.[col] : undefined;
}

/** The currency of calendar day `index`, if known. */
export function calendarCurrencyAt(
  data: CalendarData,
  index: number,
): string | undefined {
  const map = CURRENCIES.get(data);
  return map?.type === 'calendar' ? map.days[index] : undefined;
}

/** The currency of map region `index`, if known. */
export function mapCurrencyAt(
  data: MapData,
  index: number,
): string | undefined {
  const map = CURRENCIES.get(data);
  return map?.type === 'map' ? map.regions[index] : undefined;
}

/** The currency of scatter point `index`'s `slot` (`x`, `y`, or `size`), if known. */
export function scatterCurrencyAt(
  data: ScatterData,
  index: number,
  slot: keyof ScatterPointCurrency,
): string | undefined {
  const map = CURRENCIES.get(data);
  return map?.type === 'scatter' ? map.points[index]?.[slot] : undefined;
}

/** The currency of radar/parallel profile `profileIndex` on `metricIndex`, if known. */
export function profileCurrencyAt(
  data: RadarData | ParallelData,
  profileIndex: number,
  metricIndex: number,
): string | undefined {
  const map = CURRENCIES.get(data);
  return map?.type === 'profiles'
    ? map.profiles[profileIndex]?.[metricIndex]
    : undefined;
}

/** The currency of boxplot `boxIndex` for `slot`, if known. */
export function boxplotCurrencyAt(
  data: BoxplotData,
  boxIndex: number,
  slot: keyof FiveNumbers,
): string | undefined {
  const map = CURRENCIES.get(data);
  return map?.type === 'boxplot' ? map.boxes[boxIndex]?.[slot] : undefined;
}

/** The currency of candlestick `candleIndex` for `slot`, if known. */
export function candlestickCurrencyAt(
  data: CandlestickData,
  candleIndex: number,
  slot: keyof Ohlc,
): string | undefined {
  const map = CURRENCIES.get(data);
  return map?.type === 'candlestick'
    ? map.candles[candleIndex]?.[slot]
    : undefined;
}

/** The currency of funnel stage `index`, if known. */
export function funnelCurrencyAt(
  data: FunnelData,
  index: number,
): string | undefined {
  const map = CURRENCIES.get(data);
  return map?.type === 'funnel' ? map.stages[index] : undefined;
}

/** The currency of a metric card's headline value, if known. */
export function metricHeadlineCurrency(
  data: MetricCardData,
): string | undefined {
  const map = CURRENCIES.get(data);
  return map?.type === 'metric' ? map.headline : undefined;
}

/** The currency of a metric card's compared metric, if known. */
export function metricCompareCurrency(
  data: MetricCardData,
): string | undefined {
  const map = CURRENCIES.get(data);
  return map?.type === 'metric' ? map.compare : undefined;
}

/** The currency of metric card trend point `index`, if known. */
export function metricTrendCurrencyAt(
  data: MetricCardData,
  index: number,
): string | undefined {
  const map = CURRENCIES.get(data);
  return map?.type === 'metric' ? map.trend?.[index] : undefined;
}
