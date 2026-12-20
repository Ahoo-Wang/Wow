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

/**
 * An axis of shares holds every share drawn on it (#7901): 0 to 100%, and
 * past either end only as far as a share drawn on it goes. A 100% stack of
 * a metric that can go negative (refunds against takings) keeps each part's
 * sign — the positive parts stack up from 0, the negative ones down — and a
 * running share passes 100% where a part of the whole is negative. Pinned
 * at 0 to 100%, the negative share was not drawn while the tooltip and the
 * reading table said it.
 */

import { describe, expect, it } from 'vitest';
import {
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  SortDirection,
} from '@ahoo-wang/wow-client/dsl';
import type {
  AnalysisViewConfig,
  CartesianData,
  CartesianSpec,
  ChartSpec,
  RecordData,
} from '../src/index.js';
import { withPercentStack } from '../src/analysis/chartOptions.js';
import { shapeChart } from '../src/analysis/chart.js';
import {
  cartesianOption,
  type CartesianContext,
} from '../src/ui/charts/cartesianOption.js';
import { cartesianPlan } from '../src/ui/charts/cartesianPlan.js';
import { LARGE_FROM } from '../src/ui/charts/cartesianZoom.js';
import { readChart } from '../src/ui/charts/reading.js';
import { CHART_FALLBACK, type ChartTheme } from '../src/ui/charts/theme.js';
import { defaultMessages, formatMessage } from '../src/ui/kit/messages.js';

// The option is the library's loose shape; the tests read into it freely.
// eslint-disable-next-line @typescript-eslint/no-explicit-any
type Loose = Record<string, any>;

const theme: ChartTheme = {
  ...CHART_FALLBACK,
  palette: ['p1', 'p2', 'p3', 'p4', 'p5', 'p6', 'p7', 'p8'],
  foreground: 'fg',
  muted: 'muted',
  axis: { color: 'muted' },
  grid: { ...CHART_FALLBACK.grid, color: 'rule' },
  ground: 'ground',
  text: { ...CHART_FALLBACK.text, family: 'Geist' },
  key: 'test',
  resolve: color => color,
};

/** Takings in, refunds out, summed: CN's refunds are a sixth of its parts. */
const signed = (chart: 'bar' | 'area' = 'bar'): CartesianData => ({
  type: 'cartesian',
  chart,
  points: [
    { x: 'CN', values: { in: 5, out: -1 } },
    { x: 'US', values: { in: 3, out: 0 } },
  ],
  series: [
    { key: 'in', label: 'in', metric: 'orders', value: 'in' },
    { key: 'out', label: 'out', metric: 'orders', value: 'out' },
  ],
});

const split: CartesianSpec = {
  x: 'wh',
  splitBy: 'st',
  series: [{ metric: 'orders' }],
};

const context = (
  cartesian: CartesianSpec,
  type: 'bar' | 'area' = 'bar',
  locale = 'en',
): CartesianContext => ({
  spec: { type, cartesian } as ChartSpec,
  label: (alias, value) => `${alias}=${String(value)}`,
  column: () => undefined,
  locale,
  animate: false,
  pickable: false,
});

const percent = (overrides: Partial<CartesianSpec> = {}, type = 'bar') =>
  withPercentStack({ ...split, ...overrides }, true, type as 'bar');

const option = (data: CartesianData, ctx: CartesianContext) =>
  cartesianOption(data, ctx, theme) as Loose;

/** Every number an axis's series draw, each beside the axis's bounds. */
function outside(drawn: Loose, axis: Loose, index = 0): number[] {
  return drawn.series
    .filter((series: Loose) => (series.yAxisIndex ?? 0) === index)
    .flatMap((series: Loose) => series.data)
    .filter((value: unknown): value is number => typeof value === 'number')
    .filter((value: number) => value < axis.min || value > axis.max);
}

describe('a 100% stack whose parts do not all go the same way', () => {
  it('draws the negative share below 0, on an axis that holds it', () => {
    const drawn = option(signed(), context(percent()));
    const axis = drawn.yAxis[0];
    // The refund's share of |5| + |-1| is drawn as -1/6, as before.
    expect(drawn.series[1].data[0]).toBeCloseTo(-1 / 6, 12);
    expect(drawn.series[0].data[0]).toBeCloseTo(5 / 6, 12);
    // The axis runs from below the lowest share to the whole, in steps of
    // a quarter.
    expect([axis.min, axis.max, axis.interval]).toEqual([-0.25, 1, 0.25]);
    expect(outside(drawn, axis)).toEqual([]);
  });

  it('does the same for areas', () => {
    const drawn = option(signed('area'), context(percent({}, 'area'), 'area'));
    const axis = drawn.yAxis[0];
    expect(axis.min).toBeLessThanOrEqual(-1 / 6);
    expect(axis.max).toBe(1);
    expect(outside(drawn, axis)).toEqual([]);
  });

  it('does the same for bars laid on their side, along the value axis', () => {
    const drawn = option(
      signed(),
      context(percent({ orientation: 'horizontal' })),
    );
    const axis = drawn.xAxis.find((one: Loose) => one.type === 'value');
    expect(axis.min).toBeLessThanOrEqual(-1 / 6);
    expect(axis.max).toBe(1);
    expect(outside(drawn, axis)).toEqual([]);
  });

  it('reaches -100% where every part is negative', () => {
    const data: CartesianData = {
      ...signed(),
      points: [
        { x: 'CN', values: { in: -2, out: -3 } },
        { x: 'US', values: { in: 3, out: 1 } },
      ],
    };
    const drawn = option(data, context(percent()));
    const axis = drawn.yAxis[0];
    expect([axis.min, axis.max]).toEqual([-1, 1]);
    expect(outside(drawn, axis)).toEqual([]);
  });

  it('keeps a stack of positive parts at 0 to 100%', () => {
    // The mirror: nothing below 0, nothing past the whole, nothing moves.
    const data: CartesianData = {
      ...signed(),
      points: [
        { x: 'CN', values: { in: 5, out: 1 } },
        { x: 'US', values: { in: 3, out: 0 } },
      ],
    };
    const axis = option(data, context(percent())).yAxis[0];
    expect([axis.min, axis.max]).toEqual([0, 1]);
  });

  it('keeps a whole whose shares add up to a hair over it at 100%', () => {
    // 6/30 + 23/30 + 1/30 adds up to 1.0000000000000002 as floats: read as
    // more than the whole, the owned scale stepped up to 125%.
    const three = (values: Record<string, number>): CartesianData => ({
      type: 'cartesian',
      chart: 'bar',
      points: [{ x: 'CN', values }],
      series: ['a', 'b', 'c'].map(key => ({
        key,
        label: key,
        metric: 'orders',
        value: key,
      })),
    });
    const up = option(three({ a: 6, b: 23, c: 1 }), context(percent()));
    expect([up.yAxis[0].min, up.yAxis[0].max]).toEqual([0, 1]);
    const down = option(three({ a: -6, b: -23, c: -1 }), context(percent()));
    expect(down.yAxis[0].min).toBe(-1);
  });

  it('holds what is drawn when a part is hidden or has no number', () => {
    // Hidden through the legend, the refund is the whole stack it shares.
    const hidden = option(signed(), {
      ...context(percent()),
      hidden: new Set(['in']),
    }).yAxis[0];
    expect(hidden.min).toBe(-1);
    // CN's refund unmeasured: CN has no whole to share, and US is positive.
    const data: CartesianData = {
      ...signed(),
      points: [
        { x: 'CN', values: { in: 5, out: null } },
        { x: 'US', values: { in: 3, out: 0 } },
      ],
    };
    const missing = option(data, context(percent())).yAxis[0];
    expect([missing.min, missing.max]).toEqual([0, 1]);
  });

  it('holds the negative share in large mode, where bars are one path', () => {
    const points = Array.from({ length: LARGE_FROM + 1 }, (_each, index) => ({
      x: `w${index}`,
      values: index === 0 ? { in: 5, out: -1 } : { in: 3, out: 1 },
    }));
    const drawn = option({ ...signed(), points }, context(percent()));
    const axis = drawn.yAxis[0];
    expect(drawn.series[1].large).toBe(true);
    expect(axis.min).toBeLessThanOrEqual(-1 / 6);
    expect(outside(drawn, axis)).toEqual([]);
  });

  it('holds the negative share where a log scale is asked and refused', () => {
    const drawn = option(
      signed(),
      context(percent({ yAxis: { left: { scale: 'log' } } })),
    );
    const axis = drawn.yAxis[0];
    expect(axis.type).toBe('value');
    // And the chart says why it is drawn linear.
    expect(
      cartesianPlan(
        signed(),
        context(percent({ yAxis: { left: { scale: 'log' } } })),
      ).logRefused,
    ).toEqual(['left']);
    expect(axis.min).toBeLessThanOrEqual(-1 / 6);
    expect(outside(drawn, axis)).toEqual([]);
  });

  it('writes the ticks below 0 as signed percentages, in en and zh-CN', () => {
    for (const locale of ['en', 'zh-CN']) {
      const axis = option(signed(), context(percent(), 'bar', locale)).yAxis[0];
      expect(axis.axisLabel.formatter(-0.25)).toBe('-25%');
      expect(axis.axisLabel.formatter(1)).toBe('100%');
    }
  });

  it('says in the tooltip and the reading table the share it draws', () => {
    const drawn = option(signed(), context(percent()));
    const html: string = drawn.tooltip.formatter([{ dataIndex: 0 }]);
    expect(html).toContain('orders=5 · 83.3%');
    expect(html).toContain('orders=-1 · -16.7%');
    const reading = readChart(signed(), context(percent()).spec, {
      messages: {
        label: (key, params) =>
          formatMessage(defaultMessages, key as never, params),
        say: value => value,
        issue: () => '',
        issues: () => '',
      },
      label: (alias, value) => `${alias}=${String(value)}`,
      column: () => undefined,
      locale: 'en',
    });
    expect(reading.rows[0]).toEqual([
      'wh=CN',
      'orders=5 · 83.3%',
      'orders=-1 · -16.7%',
    ]);
  });
});

describe('the bounds of an axis of shares, from one place', () => {
  /**
   * Two metrics a side, each side stacked to 100%. The panel stacks onto
   * one axis (`withStacked`), but a spec written so is admitted, and each
   * side stacks its own.
   */
  const sided: CartesianData = {
    type: 'cartesian',
    chart: 'bar',
    points: [
      { x: 'CN', values: { a: 3, b: -1, c: 1, d: -3 } },
      { x: 'US', values: { a: 1, b: 1, c: 2, d: 2 } },
    ],
    series: ['a', 'b', 'c', 'd'].map(key => ({
      key,
      label: key,
      metric: key,
      value: key,
    })),
  };
  const twoSides = (overrides: Partial<CartesianSpec> = {}): CartesianSpec => ({
    x: 'wh',
    series: [
      { metric: 'a', stack: 'all' },
      { metric: 'b', stack: 'all' },
      { metric: 'c', axis: 'right', stack: 'all' },
      { metric: 'd', axis: 'right', stack: 'all' },
    ],
    percentStack: true,
    ...overrides,
  });

  it('lines two sides up, each holding its own shares', () => {
    const drawn = option(sided, context(twoSides()));
    const [left, right] = drawn.yAxis;
    // Left: -1/4 is its lowest share; right: -3/4.
    expect(left.min).toBeLessThanOrEqual(-0.25);
    expect(right.min).toBeLessThanOrEqual(-0.75);
    expect(left.max).toBeGreaterThanOrEqual(1);
    expect(right.max).toBeGreaterThanOrEqual(1);
    expect(outside(drawn, left, 0)).toEqual([]);
    expect(outside(drawn, right, 1)).toEqual([]);
    // One set of gridlines: the same count of steps, zero on one line.
    const steps = (axis: Loose) => (axis.max - axis.min) / axis.interval;
    expect(steps(left)).toBeCloseTo(steps(right), 9);
    expect(-left.min / left.interval).toBeCloseTo(
      -right.min / right.interval,
      9,
    );
  });

  it('beside a bound the analyst set, rounds the reach out to a tenth', () => {
    // A bound on the right side hands the scales to the library; the left
    // side of shares still holds its shares, at round ticks.
    const cartesian = twoSides({ yAxis: { right: { max: 1 } } });
    const drawn = option(sided, context(cartesian));
    const left = drawn.yAxis[0];
    expect([left.min, left.max]).toEqual([-0.3, 1]);
    expect(outside(drawn, left, 0)).toEqual([]);
    // The right side keeps the analyst's top, and its own floor.
    expect(drawn.yAxis[1].max).toBe(1);
    expect(drawn.yAxis[1].min).toBe(-0.8);
  });

  it('gives the plan the same span the option writes', () => {
    for (const cartesian of [
      twoSides(),
      twoSides({ yAxis: { right: { max: 1 } } }),
    ]) {
      const ctx = context(cartesian);
      const plan = cartesianPlan(sided, ctx);
      const drawn = option(sided, ctx);
      for (const [index, side] of (['left', 'right'] as const).entries())
        expect(plan.span(side)).toEqual({
          min: drawn.yAxis[index].min,
          max: drawn.yAxis[index].max,
        });
    }
  });

  it('beside a bound the analyst set, keeps positive parts at 0 to 100%', () => {
    // The mirror where the library scales the chart.
    const positive: CartesianData = {
      ...sided,
      points: [
        { x: 'CN', values: { a: 3, b: 1, c: 1, d: 3 } },
        { x: 'US', values: { a: 1, b: 1, c: 2, d: 2 } },
      ],
    };
    const cartesian = twoSides({ yAxis: { right: { max: 1 } } });
    const left = option(positive, context(cartesian)).yAxis[0];
    expect([left.min, left.max]).toEqual([0, 1]);
    expect(cartesianPlan(positive, context(cartesian)).span('left')).toEqual({
      min: 0,
      max: 1,
    });
  });

  it('answers as before for an axis that is not of shares', () => {
    // Stacked by value beside the analyst's top: the span is the bound and
    // the marks' lowest stack, as on main.
    const cartesian: CartesianSpec = {
      ...split,
      series: [{ metric: 'orders', stack: 'all' }],
      yAxis: { left: { max: 10 } },
    };
    expect(cartesianPlan(signed(), context(cartesian)).span('left')).toEqual({
      min: -1,
      max: 10,
    });
  });

  it('keeps a bound the analyst set on the axis of shares itself', () => {
    const drawn = option(
      signed(),
      context(percent({ yAxis: { left: { min: 0 } } })),
    );
    const axis = drawn.yAxis[0];
    expect([axis.min, axis.max]).toEqual([0, 1]);
  });

  it('is not stretched by a constant reference line, which is no share', () => {
    const drawn = option(
      signed(),
      context(percent({ referenceLines: [{ value: 2, axis: 'left' }] })),
    );
    const axis = drawn.yAxis[0];
    expect(axis.max).toBe(1);
    expect(axis.min).toBeLessThanOrEqual(-1 / 6);
  });

  it('flags constant reference lines that fall outside the axis bounds (#8123)', () => {
    const onShares = cartesianPlan(
      signed(),
      context(
        percent({
          referenceLines: [
            { value: 0.5, axis: 'left', label: 'Half' },
            { value: 2, axis: 'left', label: 'Too high' },
            { value: -0.5, axis: 'left' },
          ],
        }),
      ),
    );
    expect(onShares.linesOutside.map(line => line.value)).toEqual([2, -0.5]);

    const onBounded = cartesianPlan(
      signed(),
      context({
        ...split,
        yAxis: { left: { min: 0, max: 10 } },
        referenceLines: [
          { value: 5, axis: 'left' },
          { value: 15, axis: 'left', label: 'Ceiling' },
          { value: -1, axis: 'left' },
        ],
      }),
    );
    expect(onBounded.linesOutside.map(line => line.value)).toEqual([15, -1]);

    const onUnbounded = cartesianPlan(
      signed(),
      context({
        ...split,
        referenceLines: [{ value: 200, axis: 'left' }],
      }),
    );
    expect(onUnbounded.linesOutside).toEqual([]);
  });
});

describe('a running share past 100%', () => {
  const pareto: AnalysisViewConfig = {
    filter: { op: 'and', children: [] },
    filterMode: 'simple',
    refresh: { interval: null },
    kind: 'analysis',
    groups: [
      { type: AggregationGroupType.TERMS, field: 'buyer', alias: 'buyer' },
    ],
    metrics: [
      {
        type: AggregationMetricType.NUMERIC,
        alias: 'paid',
        function: AggregationFunction.SUM,
        expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
      },
    ],
    sort: [{ alias: 'paid', direction: SortDirection.DESC }],
    limit: 100,
    layout: 'chart',
    table: { columns: [] },
    chart: {
      type: 'bar',
      cartesian: {
        x: 'buyer',
        series: [{ metric: 'paid' }],
        derived: [{ kind: 'cumulative-share', metric: 'paid' }],
      },
    },
  };
  // C was refunded more than it paid: the first two make up 80 of 70.
  const rows: RecordData[] = [
    { buyer: 'A', paid: 50 },
    { buyer: 'B', paid: 30 },
    { buyer: 'C', paid: -10 },
  ];

  it('refuses a running share over negative parts via derivedGap (#8122) while sharesReach still guards a pre-shaped share axis', () => {
    const shaped = shapeChart(pareto, rows, undefined, {
      timeZone: 'UTC',
      cutShort: false,
    }) as CartesianData;
    expect(shaped.derived).toBeUndefined();
    expect(shaped.gaps).toEqual([
      { kind: 'cumulative-share', metric: 'paid', gap: 'negative' },
    ]);

    const data: CartesianData = {
      ...shaped,
      derived: [
        {
          key: 'cumulative-share:paid',
          kind: 'cumulative-share',
          metric: 'paid',
          values: [50 / 70, 80 / 70, 1],
        },
      ],
    };
    const ctx: CartesianContext = {
      spec: pareto.chart,
      label: (_alias, value) => String(value),
      column: alias => alias,
      locale: 'en',
      animate: false,
      pickable: false,
    };
    expect(cartesianPlan(data, ctx).sharesOn('right')).toBe(true);
    const drawn = option(data, ctx);
    const right = drawn.yAxis[1];
    expect(right.max).toBeGreaterThanOrEqual(80 / 70);
    // Its zero stands on the line the refund's bar hangs from.
    expect(right.min).toBeLessThan(0);
    expect(outside(drawn, right, 1)).toEqual([]);
  });
});

describe('a log axis under a stack, a band or a derived line (#9936)', () => {
  const stacked: CartesianData = {
    type: 'cartesian',
    chart: 'bar',
    points: [{ x: 'CN', values: { a: 600, b: 600 } }],
    series: [
      { key: 'a', label: 'a', metric: 'a' },
      { key: 'b', label: 'b', metric: 'b' },
    ],
  };
  const spec = (overrides: Partial<CartesianSpec> = {}): CartesianSpec => ({
    x: 'country',
    series: [
      { metric: 'a', stack: 'all' },
      { metric: 'b', stack: 'all' },
    ],
    yAxis: { left: { scale: 'log' } },
    ...overrides,
  });

  it('reaches the top of the stack', () => {
    const axis = option(stacked, context(spec())).yAxis[0];
    expect(axis.type).toBe('log');
    expect(axis.max).toBeGreaterThanOrEqual(1200);
  });

  it('reaches a band over the marks', () => {
    const axis = option(
      stacked,
      context(
        spec({
          series: [{ metric: 'a' }, { metric: 'b' }],
          referenceBands: [{ axis: 'left', from: 1000, to: 5000 }],
        }),
      ),
    ).yAxis[0];
    expect(axis.type).toBe('log');
    expect(axis.max).toBeGreaterThanOrEqual(5000);
  });
});
