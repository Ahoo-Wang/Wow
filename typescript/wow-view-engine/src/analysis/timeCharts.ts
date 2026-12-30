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
  type CalendarSpec,
  type RecordData,
  type ThemeRiverSpec,
} from '../model/index.js';
import { readInstant } from '../filter/index.js';
import {
  absenceReader,
  metricReader,
  OTHER_SERIES_KEY,
  rowReader,
  seriesKey,
  UNMEASURED,
  type Measured,
} from './chartRows.js';
import { canReadTimeZone, zonedDay } from './buckets.js';
import { forwardInTime, timeGroup, withoutHoles } from './timeAxis.js';
import {
  hasAnyCurrency,
  hasDistinctCurrencies,
  registerChartCurrencies,
  registerThemeRiverMeta,
} from './chartCurrencies.js';
import { amountCurrency, heldCurrency } from './currency.js';
import { bucketReach } from './metricWindow.js';

/** One day of a calendar: its bucket, its date in the zone, its number. */
export interface CalendarDay {
  /** The bucket key the row carried: what a press drills. */
  at: unknown;
  /** The day as the calendar places it, `YYYY-MM-DD` in the bucket's zone. */
  date: string;
  value: number;
}

/**
 * What a calendar heatmap draws: one value per day, a block per year.
 * @experimental
 */
export interface CalendarData {
  type: 'calendar';
  /** The measured days, earliest first; a day no row holds is no cell. */
  days: CalendarDay[];
  /** The years the days fall in, earliest first: one calendar each. */
  years: number[];
  /** The smallest and the largest measured number: the colour scale's ends. */
  low: number;
  high: number;
  /**
   * The period still under way at the axis's end (`unfinishedBucket`): drawn
   * and marked, and left out of what the chart is read to say. Absent when
   * every period had ended, or when the question carries no `now`.
   */
  unfinished?: { at: unknown };
}

/**
 * A calendar heatmap's days: each row a day of the one daily dimension, its
 * date written in the zone its bucket was cut in, earliest first. A day the
 * rows lack is no cell — a calendar draws "no group" as nothing, as a
 * heatmap does — so the colour scale's ends are measured days only, never a
 * 0 written in. A day the source answered empty (`dense`) is its known 0
 * (`rowReader`); a day nobody measured is no cell.
 */
export function shapeCalendar(
  spec: CalendarSpec,
  config: AnalysisViewConfig,
  rows: readonly RecordData[],
  timeZone: string,
  numericMetrics?: readonly string[],
): CalendarData {
  const group = timeGroup(config, spec.date);
  const read = rowReader(config, numericMetrics);
  const days: CalendarDay[] = [];
  const currencies: (string | undefined)[] = [];
  const held: (string | undefined)[] = [];
  for (const row of forwardInTime(rows, entry => entry[spec.date])) {
    const value = read(row, spec.value);
    const instant = readInstant(row[spec.date]);
    if (value === UNMEASURED || !instant) continue;
    const zone = instant.wallClock ? 'UTC' : (group?.timeZone ?? timeZone);
    if (!canReadTimeZone(zone)) continue;
    days.push({ at: row[spec.date], date: zonedDay(instant.ms, zone), value });
    currencies.push(amountCurrency(spec.value, config, row));
    held.push(heldCurrency(spec.value, config, row));
  }
  const values = days.map(day => day.value);
  const data: CalendarData = {
    type: 'calendar',
    days,
    years: [...new Set(days.map(day => Number(day.date.slice(0, 4))))],
    low: values.length > 0 ? Math.min(...values) : 0,
    high: values.length > 0 ? Math.max(...values) : 0,
  };
  if (hasAnyCurrency(held)) {
    registerChartCurrencies(data, {
      type: 'calendar',
      days: currencies,
      mixed: hasDistinctCurrencies(held),
    });
  }
  return data;
}

/** One stream of a theme river: a split value, or the folded rest. */
export interface RiverStream {
  key: string;
  /** The split value it stands for; left out on the folded 「其他」. */
  value?: unknown;
  other?: true;
}

/**
 * What a theme river draws: each stream's values over time.
 * @experimental
 */
export interface ThemeRiverData {
  type: 'themeRiver';
  /** The time axis, earliest first and without holes. */
  times: unknown[];
  /** Largest first; past the palette the smallest folded into one 「其他」. */
  streams: RiverStream[];
  /** `values[time][stream]`: a number at every point, which a river needs. */
  values: number[][];
  /**
   * How many points were written in as 0 with no number to say so: no row
   * and nothing to say the group was empty — rows cut short, groups kept by
   * 「只保留」, a source that hides small groups — or a row whose number
   * nothing measured (#7900). A river cannot leave a hole, so the drawing
   * says how many it guessed.
   */
  uncertain: number;
  /**
   * Which points `uncertain` counts: `guessed[time][stream]` is set where
   * the river drew a 0 it had no number for, a folded 「其他」 that adds
   * one in included — so the words beside the river (its tooltip, its
   * reading table) can say 「—」 where nothing was measured and show the
   * measured sum marked partial where a folded 「其他」 mixes measured and
   * guessed streams (#7949, #9940). Absent when no point was guessed.
   */
  guessed?: boolean[][];
  /**
   * The period still under way at the axis's end (`unfinishedBucket`): drawn
   * and marked, and left out of what the chart is read to say. Absent when
   * every period had ended, or when the question carries no `now`.
   */
  unfinished?: { at: unknown };
}

/**
 * A theme river's streams over time: the one date dimension forward and
 * without holes, a stream per value of the other dimension, each point its
 * row's number. A point the rows lack is 0 — a stream cannot break — and is
 * counted as `uncertain` unless the group is known to have had no records
 * (`absenceReader`); so is a row whose number nothing measured (an average
 * of no records, a sum the projection could not put one number on): drawn
 * 0 where the stream cannot break, and counted, never read as a 0 (#7900),
 * and marked where (`guessed`). Past the palette the smallest streams are
 * folded into
 * one grey 「其他」, their numbers added — the metric adds up, or the river
 * refuses it, and every row of the folded streams is on hand.
 */
export function shapeThemeRiver(
  spec: ThemeRiverSpec,
  config: AnalysisViewConfig,
  rows: readonly RecordData[],
  timeZone: string,
  /** When the question was asked: the moment its conditions resolved at. */
  now?: Date,
  numericMetrics?: readonly string[],
  hidesGroups = false,
): ThemeRiverData {
  const group = timeGroup(config, spec.x);
  const same = (key: unknown) => key;
  let times = forwardInTime(
    [
      ...new Map(
        rows.map(row => [seriesKey(row[spec.x]), row[spec.x]]),
      ).values(),
    ],
    same,
  );
  if (group) times = withoutHoles(times, same, group, timeZone, same);
  const known = absenceReader(config, rows, hidesGroups);
  // A bucket the metric's own dates miss is no known 0 (`bucketReach`).
  const outAt = bucketReach(config, { now, timeZone });
  const totals = new Map<string, { value: unknown; total: number }>();
  const cells = new Map<string, Measured>();
  const read = metricReader(config, numericMetrics);
  let negative = false;
  for (const row of rows) {
    const key = seriesKey(row[spec.splitBy]);
    const value = read(row, spec.value);
    const entry = totals.get(key) ?? { value: row[spec.splitBy], total: 0 };
    // What ranks a stream is what it measured: a point with no number
    // weighs nothing, as it is drawn.
    if (value !== UNMEASURED) {
      if (value < 0) negative = true;
      entry.total += value;
    }
    totals.set(key, entry);
    cells.set(`${seriesKey(row[spec.x])}\u0000${key}`, value);
  }
  const ranked = [...totals.entries()].sort((a, b) => b[1].total - a[1].total);
  const folds = ranked.length > CHART_COLOR_SLOTS;
  const kept = folds ? ranked.slice(0, CHART_COLOR_SLOTS - 1) : ranked;
  const rest = folds ? ranked.slice(CHART_COLOR_SLOTS - 1) : [];
  let uncertain = 0;
  /** A point's number, or the 0 a stream is drawn at and whether guessed. */
  const at = (
    time: unknown,
    key: string,
    value: unknown,
  ): { value: number; guessed: boolean } => {
    const cell = cells.get(`${seriesKey(time)}\u0000${key}`);
    if (cell === UNMEASURED) {
      uncertain += 1;
      return { value: 0, guessed: true };
    }
    if (cell !== undefined) return { value: cell, guessed: false };
    const at = { [spec.x]: time, [spec.splitBy]: value };
    const guessed = !known(at) || outAt(at).includes(spec.value);
    if (guessed) uncertain += 1;
    return { value: 0, guessed };
  };
  const partial: boolean[] = [];
  const points = times.map(time => {
    const row = kept.map(([key, entry]) => at(time, key, entry.value));
    if (folds) {
      const folded = rest.reduce(
        (sum, [key, entry]) => {
          const point = at(time, key, entry.value);
          return {
            value: sum.value + point.value,
            guessed: sum.guessed || point.guessed,
            measured: sum.measured || !point.guessed,
          };
        },
        { value: 0, guessed: false, measured: false },
      );
      partial.push(folded.guessed && folded.measured);
      row.push({ value: folded.value, guessed: folded.guessed });
    }
    return row;
  });
  const values = points.map(row => row.map(point => point.value));
  const data: ThemeRiverData = {
    type: 'themeRiver',
    times,
    streams: [
      ...kept.map(([key, entry]) => ({ key, value: entry.value })),
      ...(folds ? [{ key: OTHER_SERIES_KEY, other: true as const }] : []),
    ],
    values,
    uncertain,
    ...(uncertain > 0
      ? { guessed: points.map(row => row.map(point => point.guessed)) }
      : {}),
  };
  const hasPartial = partial.some(Boolean);
  if (hasPartial || negative) {
    registerThemeRiverMeta(data, {
      ...(hasPartial ? { partial } : {}),
      ...(negative ? { negative: true as const } : {}),
    });
  }
  return data;
}
