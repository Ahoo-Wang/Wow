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
  AnalysisViewConfig,
  CalendarData,
  CartesianData,
  ChartData,
} from '@ahoo-wang/wow-view-engine';
import { describe, expect, it } from 'vitest';
import {
  chartInsightsShown,
  extractChartInsights,
} from '../../src/view/insights.js';

const line = (extra: Partial<CartesianData> = {}): CartesianData => ({
  type: 'cartesian',
  chart: 'line',
  points: [
    { x: '2026-07', values: { orders: 40 } },
    { x: '2026-08', values: { orders: 300 } },
    { x: '2026-09', values: { orders: 90 } },
  ],
  series: [{ key: 'orders', label: 'Orders', metric: 'orders' }],
  timeline: true,
  ...extra,
});

describe('the periods a line’s insights were read without (#10247)', () => {
  it('names each one that is not whole, and the one under way', () => {
    expect(
      extractChartInsights(
        line({
          partial: ['2026-07', '2026-09'],
          unfinished: { at: '2026-09' },
        }),
      ),
    ).toMatchObject({
      partial: ['2026-07', '2026-09'],
      unfinished: { at: '2026-09' },
    });
  });

  it('names none where every period is whole', () => {
    expect(extractChartInsights(line())).toMatchObject({
      partial: [],
      unfinished: null,
    });
  });
});

type Mark =
  'omitted' | 'unmeasured' | 'uncertain' | 'unfinished' | 'totalUnmeasured';

/** The families whose data can carry `M`: one that starts to needs its row. */
type With<M extends Mark, C = ChartData> = C extends { type: infer T }
  ? M extends keyof C
    ? T
    : never
  : never;

const at = { at: '2026-09' };
const MARKED: { [M in Mark]: Record<With<M> & string, unknown> } = {
  omitted: {
    pie: 22,
    scatter: 22,
    treemap: 22,
    boxplot: 22,
    candlestick: 22,
    radar: 22,
    parallel: 22,
    sunburst: 22,
    tree: 22,
    sankey: 22,
    map: 22,
  },
  unmeasured: { treemap: 3, sunburst: 3, tree: 3, sankey: 3 },
  uncertain: { themeRiver: 4 },
  unfinished: { cartesian: at, calendar: at, themeRiver: at },
  totalUnmeasured: { waterfall: true },
};

/** Every list a family is told by, empty. */
const lists = Object.fromEntries(
  [
    ['points', 'series', 'slices', 'steps', 'boxes', 'tiles', 'candles'],
    ['metrics', 'profiles', 'nodes', 'links', 'days', 'streams', 'regions'],
  ]
    .flat()
    .map(name => [name, []]),
);
const shaped = (type: string, marks: object = {}) =>
  extractChartInsights({ ...lists, type, ...marks } as unknown as ChartData);

describe('what a chart says it leaves out (#10679)', () => {
  it.each(
    Object.entries(MARKED).flatMap(([mark, families]) =>
      Object.entries(families).map(
        ([type, value]) => [mark, type, value] as const,
      ),
    ),
  )('is told: %s of a %s', (mark, type, value) => {
    expect(shaped(type, { [mark]: value })).toMatchObject({ [mark]: value });
  });

  it('is no member where the chart does not say it', () => {
    const insights = shaped('treemap', { omitted: 0 });
    expect(insights).toHaveProperty('omitted', 0);
    expect(insights).not.toHaveProperty('unmeasured');
  });

  it('counts the series and the stages past those it lists', () => {
    const many = Array.from({ length: 12 }, (_, i) => ({
      key: `s${i}`,
      label: `S${i}`,
      metric: 'orders',
      value: i,
    }));
    const lines = extractChartInsights(line({ series: many }));
    expect(lines?.series).toHaveLength(10);
    expect(lines?.seriesCount).toBe(12);
    const funnel = extractChartInsights({ type: 'funnel', stages: many });
    expect(funnel?.stages).toHaveLength(10);
    expect(funnel?.stageCount).toBe(12);
  });
});

describe('calendar extrema parity with unfinished periods', () => {
  const calendar = (extra: Partial<CalendarData> = {}): CalendarData => ({
    type: 'calendar',
    days: [
      { at: '2026-09-16', date: '2026-09-16', value: 120 },
      { at: '2026-09-17', date: '2026-09-17', value: 340 },
      { at: '2026-09-18', date: '2026-09-18', value: 15 },
    ],
    years: [2026],
    low: 15,
    high: 340,
    ...extra,
  });

  it('computes min and max across all days when every period is complete', () => {
    expect(extractChartInsights(calendar())).toMatchObject({
      type: 'calendar',
      dayCount: 3,
      years: [2026],
      min: 15,
      max: 340,
    });
  });

  it('excludes the unfinished period from calendar min and max while keeping dayCount and unfinished mark', () => {
    expect(
      extractChartInsights(
        calendar({
          unfinished: { at: '2026-09-18' },
        }),
      ),
    ).toMatchObject({
      type: 'calendar',
      dayCount: 3,
      years: [2026],
      unfinished: { at: '2026-09-18' },
      min: 120,
      max: 340,
    });
  });

  it('excludes an unfinished period that would otherwise be the calendar max', () => {
    expect(
      extractChartInsights(
        calendar({
          days: [
            { at: '2026-09-16', date: '2026-09-16', value: 120 },
            { at: '2026-09-17', date: '2026-09-17', value: 200 },
            { at: '2026-09-18', date: '2026-09-18', value: 999 },
          ],
          low: 120,
          high: 999,
          unfinished: { at: '2026-09-18' },
        }),
      ),
    ).toMatchObject({
      type: 'calendar',
      dayCount: 3,
      min: 120,
      max: 200,
    });
  });

  it('returns null min and max when all calendar periods are unfinished', () => {
    expect(
      extractChartInsights({
        type: 'calendar',
        days: [{ at: '2026-09-18', date: '2026-09-18', value: 15 }],
        years: [2026],
        low: 15,
        high: 15,
        unfinished: { at: '2026-09-18' },
      }),
    ).toMatchObject({
      type: 'calendar',
      dayCount: 1,
      years: [2026],
      unfinished: { at: '2026-09-18' },
      min: null,
      max: null,
    });
  });

  it('withholds calendar min, max, and unfinished when the date range is withheld by a board', () => {
    const config = {
      kind: 'analysis',
      groups: [{ type: 'date-histogram', field: 'createdAt', alias: 'day' }],
      metrics: [{ type: 'count', alias: 'orders' }],
      chart: {
        type: 'calendar',
        calendar: { date: 'day', value: 'orders' },
      },
    } as unknown as AnalysisViewConfig;
    const shown = chartInsightsShown(
      calendar({ unfinished: { at: '2026-09-18' } }),
      config,
      () => false,
      { config, withheld: new Set(['createdAt']) },
    );
    expect(shown).toMatchObject({
      type: 'calendar',
      dayCount: 3,
      years: [2026],
    });
    expect(shown).not.toHaveProperty('min');
    expect(shown).not.toHaveProperty('max');
    expect(shown).not.toHaveProperty('unfinished');
  });

  it('excludes clipped boundary days (cutPeriods) alongside unfinished periods, matching calendarSentence', () => {
    const config = {
      kind: 'analysis',
      groups: [{ type: 'date-histogram', field: 'createdAt', alias: 'day' }],
      metrics: [{ type: 'count', alias: 'orders' }],
      chart: {
        type: 'calendar',
        calendar: { date: 'day', value: 'orders' },
      },
    } as unknown as AnalysisViewConfig;
    const chartData = calendar({
      days: [
        { at: '2026-07-19', date: '2026-07-19', value: 10 },
        { at: '2026-07-20', date: '2026-07-20', value: 200 },
        { at: '2026-07-21', date: '2026-07-21', value: 300 },
        { at: '2026-07-22', date: '2026-07-22', value: 5 },
      ],
      low: 5,
      high: 300,
      unfinished: { at: '2026-07-22' },
    });

    const shown = chartInsightsShown(
      chartData,
      config,
      () => false,
      undefined,
      [{ alias: 'day', cutPeriods: ['2026-07-19'] }],
    );
    expect(shown).toMatchObject({
      type: 'calendar',
      dayCount: 4,
      min: 200,
      max: 300,
    });

    // When all days are either cut or unfinished, min and max degrade to null.
    const allExcluded = chartInsightsShown(
      calendar({
        days: [
          { at: '2026-07-19', date: '2026-07-19', value: 10 },
          { at: '2026-07-22', date: '2026-07-22', value: 5 },
        ],
        low: 5,
        high: 10,
        unfinished: { at: '2026-07-22' },
      }),
      config,
      () => false,
      undefined,
      [{ alias: 'day', cutPeriods: ['2026-07-19'] }],
    );
    expect(allExcluded).toMatchObject({
      type: 'calendar',
      dayCount: 2,
      min: null,
      max: null,
    });
  });
});
