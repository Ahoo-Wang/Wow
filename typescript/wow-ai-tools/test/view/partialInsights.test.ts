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
import type { CartesianData, ChartData } from '@ahoo-wang/wow-view-engine';
import { describe, expect, it } from 'vitest';
import { extractChartInsights } from '../../src/view/insights.js';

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
