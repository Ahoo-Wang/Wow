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
 * A stack with a part missing at a point stands at the sum of the parts
 * measured (#9934): the drawing is kept, the tooltip lists the missing part
 * as a dash, and a note says a stack has a missing part.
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

/** March has no number for the north. */
const months: CartesianData = {
  type: 'cartesian',
  chart: 'bar',
  points: [
    { x: 'Feb', values: { north: 20, south: 50, west: 30 } },
    { x: 'Mar', values: { south: 50, west: 30 } },
  ],
  series: [
    { key: 'north', label: 'north', metric: 'sales', value: 'north' },
    { key: 'south', label: 'south', metric: 'sales', value: 'south' },
    { key: 'west', label: 'west', metric: 'sales', value: 'west' },
  ],
};

const spec = (stack?: string): ChartSpec => ({
  type: 'bar',
  cartesian: {
    x: 'month',
    splitBy: 'region',
    series: [{ metric: 'sales', ...(stack ? { stack } : {}) }],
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

const tooltipAt = (chart: ChartSpec, index: number): string =>
  (cartesianOption(months, context(chart), theme) as Loose).tooltip.formatter([
    { dataIndex: index },
  ]);

describe('a stack with a part missing', () => {
  it('lists the missing part in the tooltip as a dash', () => {
    const html = tooltipAt(spec('total'), 1);
    expect(html).toContain('north');
    expect(html).toContain('—');
    expect(html).toContain('50');
  });

  it('lists nothing missing where the stack is whole', () => {
    expect(tooltipAt(spec('total'), 0)).not.toContain('—');
  });

  it('lists no dash for a series in no stack', () => {
    const html = tooltipAt(spec(), 1);
    expect(html).not.toContain('north');
    expect(html).not.toContain('—');
  });

  it('is said in a note over the chart, and only when stacked', async () => {
    const notes = async (chart: ChartSpec) => {
      const { container } = render(
        <ViewSurface>
          <AnalysisChart data={months} spec={chart} />
        </ViewSurface>,
      );
      await waitFor(() =>
        expect(container.querySelector('[data-chart]')).not.toBeNull(),
      );
      const text = container.textContent ?? '';
      cleanup();
      return text;
    };
    expect(await notes(spec('total'))).toContain(
      'Some stacks are missing a part',
    );
    expect(await notes(spec())).not.toContain('missing a part');
  });
});
