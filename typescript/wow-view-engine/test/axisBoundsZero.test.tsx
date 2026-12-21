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
import type { CartesianData, ChartSpec } from '../src/index.js';
import { cartesianOption } from '../src/ui/charts/cartesianOption.js';
import type { CartesianContext } from '../src/ui/charts/cartesianPlan.js';
import { CHART_FALLBACK, type ChartTheme } from '../src/ui/charts/theme.js';
import { AnalysisChart, ViewSurface } from '../src/ui/index.js';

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
