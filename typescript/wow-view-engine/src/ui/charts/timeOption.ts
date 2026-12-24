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

import type { EChartsCoreOption } from 'echarts/core';
import {
  calendarCurrencyAt,
  hasNegativeThemeRiver,
  isThemeRiverPartial,
} from '../../analysis/chartCurrencies.js';
import type {
  AnalysisColumnView,
  CalendarData,
  ThemeRiverData,
} from '../../analysis/index.js';
import type { ChartSpec, RecordData } from '../../model/index.js';
import type { ColumnTitle, SeriesName, ToneOf, ValueLabel } from './family.js';
import { FADED_OPACITY } from './highlight.js';
import {
  color,
  colorOf,
  heldTones,
  OTHER_COLOR,
  pinnedColor,
} from './palette.js';
import { mixColor, type ChartTheme, chartText } from './theme.js';
import { tooltipFrame, tooltipHtml } from './tooltip.js';

/** What a calendar or a theme river reads besides its data. */
interface TimeContext {
  spec?: ChartSpec;
  label: ValueLabel;
  column: ColumnTitle;
  seriesName?: SeriesName;
  /**
   * The tone a split value's option gives it (`useToneOf`): a stream of a
   * toned value wears its tone's colour (`heldTones`), as a split series does.
   */
  toneOf?: ToneOf;
  /** The surface's language: the weekday and month names are its. */
  locale?: string;
  animate: boolean;
  pickable: boolean;
  /** The group a press set the board's filter to (D22 I): the rest faint. */
  highlight?: (row: RecordData) => boolean;
  /** 「其他」, as the chart says the folded rest. */
  other: string;
  /** 「—」, as the chart says a point it has no number for (#7949). */
  none?: string;
  /** 「只含有数值的组」, when a folded 「其他」 mixes measured and guessed streams. */
  measured?: string;
  /**
   * A period still under way as the chart names it: 「2026年9月（进行中）」
   * (second review R2-P1-7).
   */
  ongoing?: (period: string) => string;
  /** A period the question's dates cut short (#10310): 「2026年7月（只含一段）」. */
  cut?: (period: string) => string;
  /** A period both cut and under way (#10310): 「2026年9月（只含一段，进行中）」. */
  cutOngoing?: (period: string) => string;
  columns?: readonly AnalysisColumnView[];
}

/** A time as the chart names it, marked when cut short and/or under way. */
function timeName(
  context: Pick<
    TimeContext,
    'label' | 'ongoing' | 'cut' | 'cutOngoing' | 'columns'
  >,
  alias: string | undefined,
  at: unknown,
  unfinished: { at: unknown } | undefined,
): string {
  const name = context.label(alias, at);
  const isOngoing = unfinished !== undefined && unfinished.at === at;
  const isCut =
    context.columns
      ?.find(col => col.alias === alias)
      ?.cutPeriods?.includes(at) === true;
  if (isOngoing && isCut && context.cutOngoing) return context.cutOngoing(name);
  if (isOngoing && context.ongoing) return context.ongoing(name);
  if (isCut && context.cut) return context.cut(name);
  return name;
}

/** How strong the palest day is against the ground, as a heatmap's cell. */
const PALEST = 0.2;

/** Whether the surface reads Chinese: the calendar's own names follow it. */
const chinese = (locale: string | undefined) =>
  (locale ?? '').toLowerCase().startsWith('zh');

/**
 * A calendar heatmap as the library draws it: a block a year, weeks across
 * and weekdays down from Monday, a day's cell shaded from the palest step
 * of the first slot to the full slot by its number, the scale under the
 * blocks. A day the rows lack is left blank — no cell, as a heatmap does.
 */
/**
 * A calendar's day and month names, a step under the chart's text: 10 over
 * 12, small enough for a week's column.
 */
const SMALL = 5 / 6;

/**
 * The room either side of a river's axis: half its widest name — a day with
 * its year, 「2025年9月22日」, some 80px at the axis's size — and a little
 * air, since the library centres every name on its point and clips none.
 */
const RIVER_SIDE = 52;

export function calendarOption(
  data: CalendarData,
  context: TimeContext,
  theme: ChartTheme,
): EChartsCoreOption {
  const { spec, label, column, locale, animate, pickable, highlight } = context;
  const calendar = spec?.calendar;
  const fill = theme.resolve(
    colorOf(spec, 0, ...(calendar?.value ? [calendar.value] : [])),
  );
  const palest = mixColor(theme.ground, fill, PALEST);
  const zh = chinese(locale);
  const anyLit = highlight
    ? data.days.some(day => highlight({ [calendar?.date ?? '']: day.at }))
    : false;
  const high = data.high === data.low ? data.low + 1 : data.high;
  return {
    animation: animate,
    animationDuration: 300,
    textStyle: chartText(theme),
    tooltip: {
      ...tooltipFrame(theme),
      trigger: 'item',
      // A series is a year, so a datum is found by its id, not its place.
      formatter: ({ data: datum }: { data?: { id?: unknown } }) => {
        const at = dayOf(datum);
        const day = at === undefined ? undefined : data.days[at];
        return day
          ? tooltipHtml(
              timeName(context, calendar?.date, day.at, data.unfinished),
              [
                {
                  color: mixColor(
                    palest,
                    fill,
                    (day.value - data.low) / (high - data.low),
                  ),
                  name: column(calendar?.value) ?? '',
                  value: label(
                    calendar?.value,
                    day.value,
                    undefined,
                    at === undefined ? undefined : calendarCurrencyAt(data, at),
                  ),
                },
              ],
            )
          : '';
      },
    },
    visualMap: {
      type: 'continuous',
      min: data.low,
      max: high,
      calculable: false,
      orient: 'horizontal',
      left: 'center',
      bottom: 0,
      itemHeight: 120,
      itemWidth: 10,
      inRange: { color: [palest, fill] },
      text: [
        label(calendar?.value, data.high, true),
        label(calendar?.value, data.low, true),
      ],
      textStyle: { color: theme.axis.color, fontSize: theme.text.labelSize },
      formatter: (at: number) => label(calendar?.value, at, true),
    },
    // The frame's height shared among the years, the scale under them: a
    // year's block fits whatever the panel's size, its cells as big as
    // that leaves them.
    calendar: data.years.map((year, index) => ({
      top: `${6 + index * (78 / data.years.length)}%`,
      height: `${78 / data.years.length - 6}%`,
      left: 40,
      right: 8,
      cellSize: ['auto', 'auto'],
      range: String(year),
      orient: 'horizontal',
      splitLine: { lineStyle: { ...theme.grid } },
      itemStyle: {
        color: theme.ground,
        borderColor: theme.grid.color,
        borderWidth: 0.5,
      },
      yearLabel: {
        show: data.years.length > 1,
        color: theme.axis.color,
        fontSize: theme.text.size,
      },
      dayLabel: {
        firstDay: 1,
        nameMap: zh ? 'ZH' : 'EN',
        color: theme.axis.color,
        fontSize: theme.text.size * SMALL,
      },
      monthLabel: {
        nameMap: zh ? 'ZH' : 'EN',
        color: theme.axis.color,
        fontSize: theme.text.size * SMALL,
      },
    })),
    series: data.years.map((year, index) => ({
      type: 'heatmap',
      id: `y${year}`,
      coordinateSystem: 'calendar',
      calendarIndex: index,
      cursor: pickable ? 'pointer' : 'default',
      data: data.days
        .map((day, at) => ({ day, at }))
        .filter(({ day }) => day.date.startsWith(`${year}-`))
        .map(({ day, at }) => ({
          value: [day.date, day.value],
          id: `d${at}`,
          // The day under way is outlined in dashes: its number so far
          // is no day's (R2-P1-7).
          ...(anyLit && !highlight?.({ [calendar?.date ?? '']: day.at })
            ? { itemStyle: { opacity: FADED_OPACITY } }
            : data.unfinished?.at === day.at
              ? {
                  itemStyle: {
                    borderType: 'dashed',
                    borderColor: theme.foreground,
                    borderWidth: 1.5,
                  },
                }
              : {}),
        })),
    })),
  };
}

/** The day a datum is (`d{n}`), by its place in `CalendarData.days`. */
export function dayOf(datum: { id?: unknown } | undefined): number | undefined {
  return typeof datum?.id === 'string' && datum.id.startsWith('d')
    ? Number(datum.id.slice(1))
    : undefined;
}

/** One drawn stream: its key, its name as the legend says it, its colour. */
interface DrawnStream {
  key: string;
  name: string;
  color: string;
  other: boolean;
}

/** Every stream of a theme river, as the legend and the tooltip name them. */
export function drawnStreams(
  data: ThemeRiverData,
  {
    spec,
    label,
    seriesName,
    other,
    toneOf,
  }: Pick<TimeContext, 'spec' | 'label' | 'seriesName' | 'other' | 'toneOf'>,
): DrawnStream[] {
  const split = spec?.themeRiver?.splitBy;
  const tones = heldTones(
    data.streams.map(stream =>
      stream.other ? undefined : toneOf?.(split, stream.value),
    ),
  );
  return data.streams.map((stream, index) => ({
    key: stream.key,
    name: stream.other ? other : (seriesName ?? label)(split, stream.value),
    color: stream.other
      ? OTHER_COLOR
      : (pinnedColor(spec, stream.key) ?? tones[index] ?? color(index)),
    other: stream.other === true,
  }));
}

/**
 * A theme river as the library draws it: the time axis along the bottom,
 * each stream a band as wide as its number at every bucket, stacked round a
 * centre line so the whole reads as one river and each stream's swell as
 * its own. The streams are in the kernel's order, largest first, the folded
 * 「其他」 grey and last. A point is drawn at every bucket (a river cannot
 * break); the tooltip reads every stream at the bucket under the pointer,
 * and 「—」 at a point drawn at 0 with no number (`guessed`).
 */
export function themeRiverOption(
  data: ThemeRiverData,
  context: TimeContext,
  theme: ChartTheme,
): EChartsCoreOption {
  if (hasNegativeThemeRiver(data)) return {};
  const { spec, label, animate, pickable, highlight } = context;
  const river = spec?.themeRiver;
  const streams = drawnStreams(data, context);
  const fills = streams.map(stream => theme.resolve(stream.color));
  const lit = (at: number) =>
    !highlight ||
    streams[at]?.other === true ||
    data.times.some(time =>
      highlight({
        [river?.x ?? '']: time,
        [river?.splitBy ?? '']: data.streams[at]?.value,
      }),
    );
  const anyLit = highlight
    ? streams.some((_stream, at) => !streams[at]?.other && lit(at))
    : false;
  return {
    animation: animate,
    animationDuration: 300,
    textStyle: chartText(theme),
    color: fills.map((fill, at) =>
      anyLit && !lit(at) ? mixColor(theme.ground, fill, FADED_OPACITY) : fill,
    ),
    tooltip: {
      ...tooltipFrame(theme),
      trigger: 'axis',
      axisPointer: {
        type: 'line',
        lineStyle: {
          color: theme.muted,
          type: 'dashed',
          width: theme.grid.width,
        },
      },
      formatter: (params: { value?: [number, number, string] }[]) => {
        const at = params[0]?.value?.[0];
        if (at === undefined) return '';
        return tooltipHtml(
          timeName(context, river?.x, data.times[at], data.unfinished),
          streams.map((stream, index) => {
            const guessed = data.guessed?.[at]?.[index] === true;
            const partial = guessed && isThemeRiverPartial(data, at, index);
            return {
              color: fills[index] ?? '',
              name: stream.name,
              // A point drawn at 0 for want of a number reads as none;
              // a folded 「其他」 with a measured part reads that sum, marked partial.
              value:
                guessed && !partial
                  ? (context.none ?? '—')
                  : label(river?.value, data.values[at]?.[index] ?? 0),
              ...(partial && context.measured
                ? { note: context.measured }
                : {}),
            };
          }),
        );
      },
    },
    singleAxis: {
      type: 'value',
      min: 0,
      max: Math.max(0, data.times.length - 1),
      minInterval: 1,
      // Half the widest name either side: a name is centred on its week,
      // and 24px let 「2025年9月22日」 run off the panel's left edge as
      // 「5年9月22日」, and the last one off the right (Storybook review P2).
      left: RIVER_SIDE,
      right: RIVER_SIDE,
      top: 16,
      bottom: 32,
      axisLine: { lineStyle: { ...theme.grid } },
      axisTick: { show: false },
      splitLine: { show: false },
      axisLabel: {
        color: theme.axis.color,
        hideOverlap: true,
        formatter: (at: number) =>
          Number.isInteger(at)
            ? timeName(context, river?.x, data.times[at], data.unfinished)
            : '',
      },
      axisPointer: { label: { show: false } },
    },
    series: [
      {
        type: 'themeRiver',
        cursor: pickable ? 'pointer' : 'default',
        emphasis: { focus: 'self' },
        label: { show: false },
        data: data.times.flatMap((_time, at) =>
          streams.map((stream, index) => [
            at,
            data.values[at]?.[index] ?? 0,
            stream.key,
          ]),
        ),
      },
    ],
  };
}
