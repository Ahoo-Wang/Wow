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
 * A bar's length, and a stacked area's band, is its value only from zero
 * (#9935): on a side that carries one, a saved minimum above zero or maximum
 * below zero is not used, and the chart says so. Lines, a log scale and a
 * bound that keeps zero in view keep theirs.
 */

import { cleanup, render, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it } from 'vitest';
import type { CartesianData, ChartSpec, ScatterData } from '../src/index.js';
import { cartesianOption } from '../src/ui/charts/cartesianOption.js';
import type { CartesianContext } from '../src/ui/charts/cartesianPlan.js';
import { CHART_FALLBACK, type ChartTheme } from '../src/ui/charts/theme.js';
import { AnalysisChart, ViewSurface, zhCN } from '../src/ui/index.js';

afterEach(cleanup);

// The option is the library's loose shape; the tests read into it freely.
// eslint-disable-next-line @typescript-eslint/no-explicit-any
type Loose = Record<string, any>;

const theme: ChartTheme = {
  ...CHART_FALLBACK,
  palette: [],
  foreground: 'rgb(10, 10, 10)',
  muted: 'rgb(115, 115, 115)',
  axis: { color: 'rgb(115, 115, 115)' },
  grid: { ...CHART_FALLBACK.grid, color: 'rgb(229, 229, 229)' },
  ground: 'rgb(255, 255, 255)',
  text: { ...CHART_FALLBACK.text, family: 'sans-serif' },
  key: 't',
  resolve: () => 'rgb(30, 60, 160)',
};

const data = (chart: CartesianData['chart']): CartesianData => ({
  type: 'cartesian',
  chart,
  points: [
    { x: 'a', values: { m: 520, n: 300 } },
    { x: 'b', values: { m: 540, n: 200 } },
    { x: 'c', values: { m: 1000, n: 100 } },
  ],
  series: [
    { key: 'm', label: 'm', metric: 'm', value: 'm' },
    { key: 'n', label: 'n', metric: 'n', value: 'n' },
  ],
});

const spec = (
  type: ChartSpec['type'],
  left: { min?: number; max?: number; scale?: 'log' },
  stack?: string,
): ChartSpec => ({
  type,
  cartesian: {
    x: 'x',
    series: [
      { metric: 'm', ...(stack ? { stack } : {}) },
      { metric: 'n', ...(stack ? { stack } : {}) },
    ],
    yAxis: { left },
    ...(type === 'bar'
      ? { referenceLines: [{ axis: 'left', value: 300, label: 'floor' }] }
      : {}),
  },
});

const context = (chart: ChartSpec): CartesianContext => ({
  spec: chart,
  label: (_alias, value) => String(value),
  column: alias => alias,
  locale: 'en',
  animate: false,
  pickable: false,
});

const leftAxis = (
  type: CartesianData['chart'],
  chart: ChartSpec,
): { min?: unknown; max?: unknown } => {
  const option = cartesianOption(data(type), context(chart), theme) as Loose;
  const axes = option.yAxis as Loose[];
  return axes[0] as { min?: unknown; max?: unknown };
};

describe('a saved bound that would cut a bar or a stacked area', () => {
  it('is not used on a bar chart, above zero or below it', () => {
    expect(leftAxis('bar', spec('bar', { min: 500 })).min ?? 0).toBe(0);
    expect(leftAxis('bar', spec('bar', { max: -10 })).max).not.toBe(-10);
  });

  it('is not used under a stacked area, and is under a lone area or a line', () => {
    expect(leftAxis('area', spec('area', { min: 500 }, 'all')).min ?? 0).toBe(
      0,
    );
    expect(leftAxis('area', spec('area', { min: 500 })).min).toBe(500);
    expect(leftAxis('line', spec('line', { min: 500 })).min).toBe(500);
  });

  it('is used where it keeps zero in view, or on a log scale', () => {
    expect(
      leftAxis('bar', spec('bar', { min: -100, max: 2000 })),
    ).toMatchObject({ min: -100, max: 2000 });
    expect(leftAxis('bar', spec('bar', { min: 10, scale: 'log' })).min).toBe(
      10,
    );
  });

  it('is said over the chart, and a reference line inside the drawn range is no longer said to fall outside', async () => {
    const { container } = render(
      <ViewSurface>
        <AnalysisChart data={data('bar')} spec={spec('bar', { min: 500 })} />
      </ViewSurface>,
    );
    const text = await waitFor(() => {
      expect(container.querySelector('[data-chart]')).not.toBeNull();
      return container.textContent ?? '';
    });
    expect(text).toContain(
      'Left axis keeps zero in view: bars and stacked areas are measured from it, so its minimum is not used.',
    );
    expect(text).not.toContain('falls outside the axis range');
  });
});

const renderChart = async (
  chartData: CartesianData | ScatterData,
  chartSpec: ChartSpec,
  messages?: typeof zhCN,
): Promise<string[]> => {
  const { container } = render(
    <ViewSurface messages={messages}>
      <AnalysisChart data={chartData} spec={chartSpec} />
    </ViewSurface>,
  );
  await waitFor(() => {
    expect(container.querySelector('[data-chart]')).not.toBeNull();
  });
  return [...container.querySelectorAll('[data-slot="chart-gap-note"]')].map(
    node => node.textContent ?? '',
  );
};

const singleSeries = (
  chart: CartesianData['chart'],
  values: readonly number[],
  extra?: Partial<CartesianData>,
): CartesianData => ({
  type: 'cartesian',
  chart,
  points: values.map((value, index) => ({
    x: String.fromCharCode(97 + index),
    values: { m: value },
  })),
  series: [{ key: 'm', label: 'm', metric: 'm', value: 'm' }],
  ...extra,
});

const singleSpec = (
  type: ChartSpec['type'],
  cartesian: Partial<NonNullable<ChartSpec['cartesian']>>,
): ChartSpec => ({
  type,
  cartesian: {
    x: 'x',
    series: [{ metric: 'm' }],
    ...cartesian,
  },
});

const OUTSIDE = 'part of what is drawn lies outside the range that was set.';

describe('marks past an axis bound in use (#10670)', () => {
  it('says so over a bar past a maximum', async () => {
    const notes = await renderChart(
      singleSeries('bar', [400, 600, 1000]),
      singleSpec('bar', { yAxis: { left: { max: 800 } } }),
    );
    expect(notes).toContain(`Left axis: ${OUTSIDE}`);
  });

  it('says so over a stacked area whose sum passes a maximum', async () => {
    // Each series stays at or under 1000, while their stack reaches 1100.
    const notes = await renderChart(
      data('area'),
      spec('area', { max: 1050 }, 'all'),
    );
    expect(notes).toContain(`Left axis: ${OUTSIDE}`);
  });

  it('says so over an average line past a maximum', async () => {
    const notes = await renderChart(
      singleSeries('line', [400, 600], {
        references: [
          { axis: 'left', statistic: 'average', metric: 'm', value: 900 },
        ],
      }),
      singleSpec('line', {
        yAxis: { left: { max: 800 } },
        referenceLines: [{ axis: 'left', statistic: 'average', metric: 'm' }],
      }),
    );
    expect(notes).toContain(`Left axis: ${OUTSIDE}`);
  });

  it('says so over a target band past a maximum', async () => {
    const notes = await renderChart(
      singleSeries('line', [400, 600]),
      singleSpec('line', {
        yAxis: { left: { max: 800 } },
        referenceBands: [{ axis: 'left', from: 500, to: 1000 }],
      }),
    );
    expect(notes).toContain(`Left axis: ${OUTSIDE}`);
  });

  it('says so over a line below a minimum', async () => {
    const notes = await renderChart(
      singleSeries('line', [400, 700, 900]),
      singleSpec('line', { yAxis: { left: { min: 500 } } }),
    );
    expect(notes).toContain(`Left axis: ${OUTSIDE}`);
  });

  it('says so per axis over a scatter point past either bound', async () => {
    const scatter: ScatterData = {
      type: 'scatter',
      points: [
        { category: 'a', x: 10, y: 200 },
        { category: 'b', x: 50, y: 900 },
      ],
    };
    const pastX = await renderChart(scatter, {
      type: 'scatter',
      scatter: {
        category: 'c',
        x: 'x',
        y: 'y',
        xAxis: { max: 40 },
        yAxis: { min: 100, max: 1000 },
      },
    });
    expect(pastX).toEqual([`Horizontal axis: ${OUTSIDE}`]);
    cleanup();

    const pastY = await renderChart(scatter, {
      type: 'scatter',
      scatter: {
        category: 'c',
        x: 'x',
        y: 'y',
        xAxis: { min: 0, max: 60 },
        yAxis: { min: 300 },
      },
    });
    expect(pastY).toEqual([`Vertical axis: ${OUTSIDE}`]);
  });

  it('stays quiet when all marks lie inside the bounds, including a line chart above 0', async () => {
    // Trap: plan.reach starts from 0, which must not falsely report a line
    // chart from 600 to 900 with a minimum of 500.
    const trapNotes = await renderChart(
      singleSeries('line', [600, 750, 900]),
      singleSpec('line', { yAxis: { left: { min: 500 } } }),
    );
    expect(trapNotes).toEqual([]);
    cleanup();

    const insideCartesian = await renderChart(
      singleSeries('bar', [400, 600, 800]),
      singleSpec('bar', {
        yAxis: { left: { min: 0, max: 1000 } },
        referenceBands: [{ axis: 'left', from: 200, to: 900 }],
      }),
    );
    expect(insideCartesian).toEqual([]);
    cleanup();

    const insideScatter = await renderChart(
      {
        type: 'scatter',
        points: [
          { category: 'a', x: 600, y: 700 },
          { category: 'b', x: 800, y: 900 },
        ],
      },
      {
        type: 'scatter',
        scatter: {
          category: 'c',
          x: 'x',
          y: 'y',
          xAxis: { min: 500, max: 1000 },
          yAxis: { min: 500, max: 1000 },
        },
      },
    );
    expect(insideScatter).toEqual([]);
  });

  it('covers negative stacks, derived lines, dual axes, and log-axis bounds', async () => {
    // Negative stack whose sum drops below min.
    const negStack: CartesianData = {
      type: 'cartesian',
      chart: 'area',
      points: [
        { x: 'a', values: { m: 0, n: -100 } },
        { x: 'b', values: { m: -200, n: -400 } },
      ],
      series: [
        { key: 'm', label: 'm', metric: 'm', value: 'm' },
        { key: 'n', label: 'n', metric: 'n', value: 'n' },
      ],
    };
    const negNotes = await renderChart(
      negStack,
      spec('area', { min: -500 }, 'all'),
    );
    expect(negNotes).toContain(`Left axis: ${OUTSIDE}`);
    cleanup();

    // Derived line past a bound on the right axis while left stays inside.
    const derivedNotes = await renderChart(
      singleSeries('line', [100, 200], {
        derived: [
          {
            key: 'd0',
            kind: 'cumulative',
            metric: 'm',
            values: [100, 300],
          },
        ],
      }),
      singleSpec('line', {
        yAxis: { left: { min: 0, max: 250 }, right: { max: 250 } },
        derived: [{ kind: 'cumulative', metric: 'm' }],
      }),
    );
    expect(derivedNotes).toEqual([`Right axis: ${OUTSIDE}`]);
    cleanup();

    // Log axis uses positive bounds and ignores non-positive ones.
    const logCut = await renderChart(
      singleSeries('line', [10, 100, 1000]),
      singleSpec('line', { yAxis: { left: { scale: 'log', min: 20 } } }),
    );
    expect(logCut).toEqual([`Left axis: ${OUTSIDE}`]);
    cleanup();

    const logIgnoredNonPos = await renderChart(
      singleSeries('line', [10, 100, 1000]),
      singleSpec('line', { yAxis: { left: { scale: 'log', min: 0 } } }),
    );
    expect(logIgnoredNonPos).toEqual([]);
  });

  it('does not falsely warn when a stacked sum hits a bound with IEEE-754 float drift', async () => {
    // 6/30 + 23/30 + 1/30 === 1.0000000000000002 in IEEE-754 (cartesianPlan.ts).
    const percentStackData: CartesianData = {
      type: 'cartesian',
      chart: 'bar',
      points: [{ x: 'a', values: { m: 6, n: 23, p: 1 } }],
      series: [
        { key: 'm', label: 'm', metric: 'm', value: 'm' },
        { key: 'n', label: 'n', metric: 'n', value: 'n' },
        { key: 'p', label: 'p', metric: 'p', value: 'p' },
      ],
    };
    const percentNotes = await renderChart(percentStackData, {
      type: 'bar',
      cartesian: {
        x: 'x',
        percentStack: true,
        series: [
          { metric: 'm', stack: 'all' },
          { metric: 'n', stack: 'all' },
          { metric: 'p', stack: 'all' },
        ],
        yAxis: { left: { min: 0, max: 1 } },
      },
    });
    expect(percentNotes).toEqual([]);
    cleanup();

    // 0.1 + 0.2 === 0.30000000000000004 and -0.1 + -0.2 === -0.30000000000000004.
    const decimalStackData: CartesianData = {
      type: 'cartesian',
      chart: 'bar',
      points: [
        { x: 'a', values: { m: 0.1, n: 0.2 } },
        { x: 'b', values: { m: -0.1, n: -0.2 } },
      ],
      series: [
        { key: 'm', label: 'm', metric: 'm', value: 'm' },
        { key: 'n', label: 'n', metric: 'n', value: 'n' },
      ],
    };
    const decimalNotes = await renderChart(decimalStackData, {
      type: 'bar',
      cartesian: {
        x: 'x',
        series: [
          { metric: 'm', stack: 'all' },
          { metric: 'n', stack: 'all' },
        ],
        yAxis: { left: { min: -0.3, max: 0.3 } },
      },
    });
    expect(decimalNotes).toEqual([]);
  });

  it('says it in Chinese too', async () => {
    const notes = await renderChart(
      singleSeries('bar', [400, 1000]),
      singleSpec('bar', { yAxis: { left: { max: 800 } } }),
      zhCN,
    );
    expect(notes).toContain('左轴：部分画出的内容超出了设定的范围。');
  });
});
