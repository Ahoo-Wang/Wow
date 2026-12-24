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
  candlestickCurrencyAt,
  cartesianCurrencyAt,
  scatterCurrencyAt,
} from '../../analysis/chartCurrencies.js';
import type { CartesianData, ChartData } from '../../analysis/index.js';
import { trendLine } from '../../analysis/trend.js';
import type { ChartSpec } from '../../model/index.js';
import { partialPeriods } from './partialPeriods.js';
import type { ReadingContext } from './reading.js';

/*
 * The pieces every chart sentence is built from (`sentence.ts`): the
 * highest and the lowest of what was measured, as a sentence names them,
 * and which way a run of values went.
 */

/** One measured number of the chart, and what it is called. */
export interface Named {
  name: string;
  value: number | null;
  /** The column it prints as. */
  alias?: string;
  /** Row-specific currency when amounts cross currencies across rows (#8019). */
  currency?: string;
}

/** The highest and the lowest measured number; none without one. */
export function highLow(
  items: readonly Named[],
):
  | { high: Named & { value: number }; low: Named & { value: number } }
  | undefined {
  let high: (Named & { value: number }) | undefined;
  let low: (Named & { value: number }) | undefined;
  for (const item of items) {
    if (typeof item.value !== 'number') continue;
    const measured = { ...item, value: item.value };
    if (!high || measured.value > high.value) high = measured;
    if (!low || measured.value < low.value) low = measured;
  }
  return high && low ? { high, low } : undefined;
}

/** The two extremes as a sentence's parameters, each as its column prints. */
export function said(
  ctx: ReadingContext,
  { high, low }: NonNullable<ReturnType<typeof highLow>>,
) {
  return {
    high: high.name,
    highValue: ctx.label(high.alias, high.value, undefined, high.currency),
    low: low.name,
    lowValue: ctx.label(low.alias, low.value, undefined, low.currency),
  };
}

/**
 * Which way a run of values went, read along all of them: the least-squares
 * line through them, from where it starts to where it ends (`direction`).
 * One outlying first or last period no longer decides it. A period nothing
 * measured (null) is no point of the line: it keeps its place in the run,
 * so the periods either side stay as far apart as they are, and it pulls
 * the line nowhere — read as 0 it would bend it to the floor (#7900). With
 * fewer than two measured periods there is no line: a run with a period
 * nothing measured then went no way anyone can say (`uncertain`), not
 * 「总体持平」.
 */
export function fittedDirection(
  values: readonly (number | null)[],
): 'up' | 'down' | 'flat' | 'uncertain' {
  let first = -1;
  let last = -1;
  let count = 0;
  for (let i = 0; i < values.length; i += 1) {
    if (values[i] === null) continue;
    if (first < 0) first = i;
    last = i;
    count += 1;
  }
  if (count < 2) return count < values.length ? 'uncertain' : 'flat';
  const line = trendLine(
    values.map(value => value ?? 0),
    values.map(value => value !== null),
  );
  return direction(line[first], line[last]);
}

/**
 * Which way a line went from its first point to its last: up or down past a
 * twentieth of where it started, level otherwise.
 */
export function direction(from: number, to: number): 'up' | 'down' | 'flat' {
  const change = to - from;
  const scale = Math.abs(from) || Math.abs(to);
  if (scale === 0 || Math.abs(change) <= scale * 0.05) return 'flat';
  return change > 0 ? 'up' : 'down';
}

/** Whether `at` is the period still under way at the axis's end. */
export function ongoing(
  data: { unfinished?: { at: unknown } },
  at: unknown,
): boolean {
  return data.unfinished !== undefined && data.unfinished.at === at;
}

/**
 * The periods left out of a time-axis sentence (#10310): cut periods from
 * `AnalysisColumnView.cutPeriods` drawn on the axis, and the ongoing period.
 */
export function axisPartial(
  ctx: ReadingContext,
  alias: string | undefined,
  drawn: readonly unknown[],
  unfinished: { at: unknown } | undefined,
): { cut: unknown[]; open: unknown[]; excluded: ReadonlySet<unknown> } {
  const column = ctx.columns?.find(entry => entry.alias === alias);
  const drawnSet = new Set(drawn);
  const cut = (column?.cutPeriods ?? []).filter(at => drawnSet.has(at));
  const open = unfinished !== undefined ? [unfinished.at] : [];
  return { cut, open, excluded: new Set([...cut, ...open]) };
}

/**
 * 「2026年7月只取了其中一段，未计入。2026年9月还没结束，未计入。」: what a
 * time-axis sentence appends for the periods it left out.
 */
export function axisClauses(
  ctx: ReadingContext,
  cut: readonly unknown[],
  open: readonly unknown[],
  alias: string | undefined,
): string {
  return (
    notCounted(ctx, 'partial', cut, alias) +
    notCounted(ctx, 'unfinished', open, alias)
  );
}

/**
 * 「2026年7月只取了其中一段，未计入。2026年9月还没结束，未计入。」: the
 * periods a cartesian chart is read without, by why (`partialPeriods`).
 */
export function partialClauses(
  ctx: ReadingContext,
  data: CartesianData,
  alias: string | undefined,
): string {
  const { cut, open } = partialPeriods(data);
  const column = ctx.columns?.find(entry => entry.alias === alias);
  const drawn = new Set(data.points.map(point => point.x));
  const cutList = column?.cutPeriods
    ? column.cutPeriods.filter(at => drawn.has(at))
    : cut;
  return axisClauses(ctx, cutList, open, alias);
}

/** The periods left out for one reason, in a sentence; nothing for none. */
function notCounted(
  ctx: ReadingContext,
  why: 'partial' | 'unfinished',
  periods: readonly unknown[],
  alias: string | undefined,
): string {
  if (periods.length === 0) return '';
  const names = periods.map(at => ctx.label(alias, at));
  if (names.length === 1)
    return ctx.messages.label(`label.chart.sentence.${why}`, {
      [why === 'partial' ? 'periods' : 'period']: names[0],
    });
  return ctx.messages.label(`label.chart.sentence.${why}.several`, {
    // They run on one after another: a month of days ahead is a span, not
    // thirty names.
    periods:
      names.length > 3
        ? ctx.messages.label('label.chart.period.range', {
            from: names[0],
            to: names[names.length - 1],
          })
        : names.join(ctx.messages.label('label.filter.join')),
  });
}

/**
 * One whole period beside others that are not (#10247), each series' number
 * in it: it is no 「组」, and no number is its own highest and lowest.
 * Nothing where none was measured in it.
 */
export function oneWhole(
  ctx: ReadingContext,
  data: CartesianData,
  alias: string | undefined,
  at: unknown,
  seriesName: (entry: CartesianData['series'][number]) => string,
): string {
  const index = data.points.findIndex(point => point.x === at);
  const point = data.points[index];
  const readings = data.series.flatMap(entry => {
    const value = point?.values[entry.key];
    if (typeof value !== 'number' || point.filled?.includes(entry.key))
      return [];
    const text = ctx.label(
      entry.metric,
      value,
      undefined,
      cartesianCurrencyAt(data, entry.key, index),
    );
    return [data.series.length > 1 ? `${seriesName(entry)} ${text}` : text];
  });
  return readings.length === 0
    ? ''
    : ctx.messages.label('label.chart.sentence.whole-one', {
        period: ctx.label(alias, at),
        readings: readings.join(ctx.messages.label('label.filter.join')),
      });
}

/**
 * Where the chart stands at one point: these series added up — nothing
 * where any of them has no number there, which is no point of the trend
 * rather than the parts that were measured, or 0 (`fittedDirection`). A
 * filled part is a known 0 and adds as one.
 */
export function standing(
  values: Readonly<Record<string, number | null>>,
  series: readonly { key: string }[],
): number | null {
  const parts = series.map(entry => values[entry.key]);
  return parts.length > 0 &&
    parts.every((value): value is number => typeof value === 'number')
    ? parts.reduce((sum, value) => sum + value, 0)
    : null;
}

/** A candlestick: its span, where it opened and closed, its high and its low. */
export function candlestickSentence(
  data: Extract<ChartData, { type: 'candlestick' }>,
  spec: ChartSpec | undefined,
  ctx: ReadingContext,
): string | undefined {
  const candlestick = spec?.candlestick;
  const first = data.candles[0];
  const lastIndex = data.candles.length - 1;
  const last = data.candles[lastIndex];
  if (!first || !last) return undefined;
  let highIndex = 0;
  let lowIndex = 0;
  for (let index = 1; index < data.candles.length; index += 1) {
    if (data.candles[index].high > data.candles[highIndex].high)
      highIndex = index;
    if (data.candles[index].low < data.candles[lowIndex].low) lowIndex = index;
  }
  const value = (
    slot: 'open' | 'high' | 'low' | 'close',
    at: number,
    index: number,
  ) =>
    ctx.label(
      candlestick?.[slot],
      at,
      undefined,
      candlestickCurrencyAt(data, index, slot),
    );
  return ctx.messages.label('label.chart.sentence.candlestick', {
    count: data.candles.length,
    first: ctx.label(candlestick?.x, first.x),
    last: ctx.label(candlestick?.x, last.x),
    open: value('open', first.open, 0),
    close: value('close', last.close, lastIndex),
    high: value('high', data.candles[highIndex].high, highIndex),
    low: value('low', data.candles[lowIndex].low, lowIndex),
  });
}

/** A scatter: how many points, and the span each axis's metric runs over. */
export function scatterSentence(
  data: Extract<ChartData, { type: 'scatter' }>,
  spec: ChartSpec | undefined,
  ctx: ReadingContext,
): string | undefined {
  const scatter = spec?.scatter;
  if (data.points.length === 0) return undefined;
  const span = (which: 'x' | 'y') => {
    const alias = scatter?.[which];
    let lowIndex = 0;
    let highIndex = 0;
    for (let index = 1; index < data.points.length; index += 1) {
      if (data.points[index][which] < data.points[lowIndex][which])
        lowIndex = index;
      if (data.points[index][which] > data.points[highIndex][which])
        highIndex = index;
    }
    return {
      name:
        ctx.column(alias) ?? ctx.messages.label(`label.chart.column.${which}`),
      low: ctx.label(
        alias,
        data.points[lowIndex][which],
        undefined,
        scatterCurrencyAt(data, lowIndex, which),
      ),
      high: ctx.label(
        alias,
        data.points[highIndex][which],
        undefined,
        scatterCurrencyAt(data, highIndex, which),
      ),
    };
  };
  const x = span('x');
  const y = span('y');
  return ctx.messages.label('label.chart.sentence.scatter', {
    count: data.points.length,
    x: x.name,
    xLow: x.low,
    xHigh: x.high,
    y: y.name,
    yLow: y.low,
    yHigh: y.high,
  });
}
